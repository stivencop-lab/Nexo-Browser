package com.nexo.browser.extensions.nxr

import com.google.re2j.Pattern
import com.nexo.browser.extensions.ExtensionManifest
import com.nexo.browser.shield.UrlParts
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Static MV3 `declarativeNetRequest` rules, evaluated by PhantomShield's network interceptor.
 *
 * - `block` / `allow`: domain-scoped, in `shouldBlockRequest`.
 * - `upgradeScheme`, `redirect` and `modifyHeaders` (request headers): in
 *   `onBeforeSendRequest` (Cefrium 0.23.0), see [modify]. As in Chrome, `redirect` and
 *   `modifyHeaders` need host access to the request (and to its initiator); an `allow`
 *   rule of equal or higher priority cancels them.
 */
internal object DnrBridge {
    private const val PERMISSION = "declarativeNetRequest"
    private const val MAX_RULES = 30_000
    private const val MAX_GLOBAL_MODIFIERS = 1_024
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "NexoDnr").apply { isDaemon = true } }
    private val revision = AtomicLong()
    @Volatile private var extensions = emptyList<Rules>()
    @Volatile private var runtimeRoot: File? = null

    @Synchronized
    fun initialize(root: File) {
        if (runtimeRoot == root) return
        runtimeRoot = root
        extensions = emptyList()
        refresh(root)
    }

    @Synchronized
    fun refresh(root: File, changedId: String? = null) {
        if (runtimeRoot != root) return
        val ticket = revision.incrementAndGet()
        if (changedId != null) extensions = extensions.filterNot { it.id == changedId }
        worker.execute {
            if (ticket != revision.get()) return@execute
            val updated = NxrPackageInstaller.listInstalled(root).mapNotNull { ext ->
                runCatching { compileExtension(ext.id, root) }.getOrNull()
            }
            synchronized(DnrBridge) {
                if (ticket == revision.get()) extensions = updated
            }
        }
    }

    fun blocks(url: String, initiator: String, top: String, kind: String, method: String, isPrivate: Boolean): Boolean {
        val active = extensions
        if (active.isEmpty()) return false
        val request = Request.from(url, initiator, top, kind, method) ?: return false
        return active.any {
            if (!it.blocks(request, isPrivate)) false else {
                it.recordBlock()
                true
            }
        }
    }

    /**
     * Network thread, `onBeforeSendRequest`: the redirect and request-header changes the
     * installed extensions ask for, or null. The first extension with a redirect wins
     * (block already won in `shouldBlockRequest`); header changes merge, the first
     * extension to touch a header keeps it.
     */
    fun modify(url: String, initiator: String, top: String, kind: String, method: String, isPrivate: Boolean): Change? {
        val active = extensions
        if (active.isEmpty() || active.none { it.hasModifiers }) return null
        val request = Request.from(url, initiator, top, kind, method) ?: return null
        var redirect: String? = null
        val headers = LinkedHashMap<String, HeaderOp>()
        for (rules in active) {
            if (!rules.hasModifiers) continue
            val change = rules.modify(request, isPrivate) ?: continue
            if (redirect == null) redirect = change.redirectUrl
            for (op in change.headers) headers.putIfAbsent(op.name, op)
        }
        return if (redirect == null && headers.isEmpty()) null else Change(redirect, headers.values.toList())
    }

    /** What [modify] asks for: a redirect target and request headers to set (value) or remove (null). */
    internal class Change(val redirectUrl: String?, val headers: List<HeaderOp>)

    internal class HeaderOp(val name: String, val value: String?)

    fun ruleCount(id: String): Int = extensions.firstOrNull { it.id == id }?.compiledCount ?: 0
    fun hasBlocked(id: String): Boolean = extensions.firstOrNull { it.id == id }?.hasBlocked == true

    internal fun compileExtension(id: String, root: File): Rules? {
        val policy = NxrPermissions.readPolicy(NxrPackageInstaller.extensionDir(root, id))
        if (!policy.enabled) return null
        val files = NxrPackageInstaller.filesDir(root, id)
        val manifest = NxrPackageInstaller.readManifest(root, id) ?: return null
        if (manifest.manifestVersion != 3 || PERMISSION !in manifest.permissions) return null
        val blocks = mutableMapOf<String, MutableList<Rule>>()
        val allows = mutableMapOf<String, MutableList<Rule>>()
        val globalAllows = ArrayList<Rule>()
        val modifiers = mutableMapOf<String, MutableList<ModifyRule>>()
        val globalModifiers = ArrayList<ModifyRule>()
        var readRules = 0
        var indexed = 0
        var compiled = 0
        for (ref in manifest.dnrRulesets) {
            if (!ref.enabled) continue
            val path = ExtensionManifest.normalizePath(ref.path) ?: return null
            val file = File(files, path)
            if (!file.isFile || file.length() !in 1L..8_388_608L) return null
            val entries = JSONArray(file.readText())
            for (i in 0 until entries.length()) {
                if (++readRules > MAX_RULES) return null
                val entry = entries.optJSONObject(i) ?: return null
                val actionJson = entry.optJSONObject("action")
                val action = actionJson?.optString("type")
                if (action == "allowAllRequests") return null
                if (action == "redirect" || action == "upgradeScheme" || action == "modifyHeaders") {
                    // Unsupported conditions or targets: the rule is skipped (nothing is weakened).
                    val rule = Rule.compile(entry) ?: continue
                    val modifier = Modifier.compile(action, actionJson) ?: continue
                    val modifyRule = ModifyRule(rule, modifier)
                    val domains = rule.indexDomains
                    if (domains.isEmpty()) {
                        if (globalModifiers.size >= MAX_GLOBAL_MODIFIERS) continue
                        globalModifiers += modifyRule
                    } else {
                        indexed += domains.size
                        if (indexed > 200_000) return null
                        for (domain in domains) modifiers.getOrPut(domain) { ArrayList() }.add(modifyRule)
                    }
                    compiled++
                    continue
                }
                if (action != "block" && action != "allow") continue
                val rule = Rule.compile(entry)
                if (rule == null) {
                    // Skipping an exception could block traffic that the extension allows.
                    if (action == "allow") return null
                    continue
                }
                val domains = rule.indexDomains
                if (domains.isEmpty()) {
                    if (action != "allow") continue
                    if (globalAllows.size >= 512) return null
                    globalAllows += rule
                } else {
                    indexed += domains.size
                    if (indexed > 200_000) return null
                    val index = if (action == "allow") allows else blocks
                    for (domain in domains) index.getOrPut(domain) { ArrayList() }.add(rule)
                }
                compiled++
            }
        }
        return if (blocks.isEmpty() && modifiers.isEmpty() && globalModifiers.isEmpty()) null
        else Rules(id, policy, blocks, allows, globalAllows, compiled, modifiers, globalModifiers)
    }

    internal class Request private constructor(
        val url: String, val host: String, val origin: String?, val site: String,
        val type: String, val method: String, val initiatorUrl: String = ""
    ) {
        private var firstParty: Boolean? = null

        fun isFirstParty(): Boolean {
            firstParty?.let { return it }
            val result = origin != null && (host == origin || registrableHost(host) == registrableHost(origin))
            firstParty = result
            return result
        }

        companion object {
            fun from(url: String, initiator: String, top: String, type: String, method: String): Request? {
                val host = UrlParts.host(url)?.trimEnd('.') ?: return null
                return Request(url, host, UrlParts.host(initiator)?.trimEnd('.'), NxrPermissions.extractHost(top),
                    type, method.lowercase(Locale.ROOT), initiator)
            }

            private fun registrableHost(host: String): String = UrlParts.siteOf(host)
        }
    }

    internal class Rules(
        val id: String, private val policy: NxrPermissions.Policy, private val blocks: Map<String, List<Rule>>,
        private val allows: Map<String, List<Rule>>, private val globalAllows: List<Rule>, val compiledCount: Int,
        private val modifiers: Map<String, List<ModifyRule>> = emptyMap(),
        private val globalModifiers: List<ModifyRule> = emptyList()
    ) {
        @Volatile var hasBlocked = false
            private set

        val hasModifiers: Boolean = modifiers.isNotEmpty() || globalModifiers.isNotEmpty()

        fun recordBlock() { hasBlocked = true }

        private fun appliesTo(site: String, isPrivate: Boolean): Boolean =
            !(site.isEmpty() || site in policy.deniedHosts || isPrivate && !policy.allowInPrivate ||
                policy.restrictToAllowedHosts && site !in policy.allowedHostsOverride)

        /** Highest priority among the matching `allow` rules (0: none). */
        private fun allowPriority(request: Request): Int {
            var priority = 0
            for (suffix in suffixes(request.host)) {
                for (rule in allows[suffix].orEmpty()) {
                    if (rule.priority > priority && rule.matches(request)) priority = rule.priority
                }
            }
            for (rule in globalAllows) if (rule.priority > priority && rule.matches(request)) priority = rule.priority
            return priority
        }

        /** Host access, as Chrome asks for `redirect` and `modifyHeaders`: the request and, for subresources, its initiator. */
        private fun hasHostAccess(request: Request, isPrivate: Boolean): Boolean {
            if (!NxrPermissions.isAuthorizedForUrl(policy, request.url, isPrivate)) return false
            val initiator = request.initiatorUrl
            if (request.type == "main_frame" || !NxrPermissions.isWebHttpUrl(initiator)) return true
            return NxrPermissions.isAuthorizedForUrl(policy, initiator, isPrivate)
        }

        fun modify(request: Request, isPrivate: Boolean): Change? {
            if (!hasModifiers || !appliesTo(request.site, isPrivate)) return null
            val matching = ArrayList<ModifyRule>()
            for (suffix in suffixes(request.host)) {
                modifiers[suffix]?.forEach { if (it.rule.matches(request)) matching += it }
            }
            globalModifiers.forEach { if (it.rule.matches(request)) matching += it }
            if (matching.isEmpty()) return null
            val floor = allowPriority(request)
            val effective = matching.filter { it.rule.priority > floor }.distinct()
                // Higher priority first; on a tie, upgradeScheme before redirect, as in Chrome.
                .sortedWith(compareByDescending<ModifyRule> { it.rule.priority }.thenBy { it.modifier.rank })
            if (effective.isEmpty()) return null
            var hostAccess: Boolean? = null
            fun granted(): Boolean = hostAccess ?: hasHostAccess(request, isPrivate).also { hostAccess = it }
            var redirect: String? = null
            val headers = LinkedHashMap<String, HeaderOp>()
            for (candidate in effective) {
                when (val modifier = candidate.modifier) {
                    is Modifier.Upgrade -> if (redirect == null) redirect = modifier.target(request.url)
                    is Modifier.Redirect -> if (redirect == null && granted()) redirect = modifier.target(request, id)
                    is Modifier.Headers -> if (granted()) modifier.ops.forEach { headers.putIfAbsent(it.name, it) }
                }
            }
            if (redirect == request.url) redirect = null
            return if (redirect == null && headers.isEmpty()) null else Change(redirect, headers.values.toList())
        }

        fun blocks(request: Request, isPrivate: Boolean): Boolean {
            val site = request.site
            if (!appliesTo(site, isPrivate)) return false
            var priority = 0
            for (suffix in suffixes(request.host)) {
                for (rule in blocks[suffix].orEmpty()) {
                    if (rule.priority > priority && rule.matches(request)) priority = rule.priority
                }
            }
            if (priority == 0) return false
            for (suffix in suffixes(request.host)) {
                if (allows[suffix].orEmpty().any { it.priority >= priority && it.matches(request) }) return false
            }
            return globalAllows.none { it.priority >= priority && it.matches(request) }
        }
    }

    internal class Rule(
        val priority: Int,
        val indexDomains: Set<String>,
        private val filter: Pattern?,
        private val domains: Set<String>,
        private val excludedDomains: Set<String>,
        private val origins: Set<String>,
        private val excludedOrigins: Set<String>,
        private val types: Set<String>,
        private val excludedTypes: Set<String>,
        private val methods: Set<String>,
        private val excludedMethods: Set<String>,
        private val firstParty: Boolean?
    ) {
        fun matches(request: Request): Boolean =
            (types.isEmpty() || request.type in types) && request.type !in excludedTypes &&
                (methods.isEmpty() || request.method in methods) && request.method !in excludedMethods &&
                (domains.isEmpty() || domainMatches(request.host, domains)) &&
                !domainMatches(request.host, excludedDomains) &&
                (origins.isEmpty() || domainMatches(request.origin, origins)) &&
                !domainMatches(request.origin, excludedOrigins) &&
                (firstParty == null || request.origin != null && request.isFirstParty() == firstParty) &&
                (filter == null || filter.matcher(request.url).find())

        companion object {
            private val domainPattern = Regex("[a-z0-9_-]+(?:\\.[a-z0-9_-]+)*")
            private val eligibleHost = Regex("""^(?:\|\||\|https?://)([\w.-]+)(?:[/:?^|#]|$)""", RegexOption.IGNORE_CASE)
            private val simpleDomain = Regex("""^\|\|([\w.-]+)\^$""")
            private val supported = setOf("urlFilter", "requestDomains", "excludedRequestDomains",
                "initiatorDomains", "excludedInitiatorDomains", "resourceTypes", "excludedResourceTypes",
                "isUrlFilterCaseSensitive", "domainType", "requestMethods", "excludedRequestMethods")

            fun compile(entry: JSONObject): Rule? {
                val conditions = entry.optJSONObject("condition") ?: return null
                if (conditions.keys().asSequence().any { it !in supported }) return null
                val raw = if (conditions.has("urlFilter")) {
                    (conditions.opt("urlFilter") as? String)?.takeIf { it.length in 1..2048 } ?: return null
                } else null
                val domains = values(conditions, "requestDomains", ::parseDomain) ?: return null
                val scopedHost = raw?.let { eligibleHost.find(it)?.groupValues?.get(1) }?.let(::parseDomain)
                val matchCase = conditions.optBoolean("isUrlFilterCaseSensitive")
                val filter = if (raw == null || !matchCase && simpleDomain.matches(raw) && scopedHost != null) null else
                    compileFilter(raw, matchCase)
                val scope = if (scopedHost != null) setOf(scopedHost) else domains
                val priority = entry.optInt("priority", 1)
                if (priority < 1) return null
                val party = when (conditions.optString("domainType")) {
                    "" -> null
                    "firstParty" -> true
                    "thirdParty" -> false
                    else -> return null
                }
                return Rule(priority, scope, filter, domains,
                    values(conditions, "excludedRequestDomains", ::parseDomain) ?: return null,
                    values(conditions, "initiatorDomains", ::parseDomain) ?: return null,
                    values(conditions, "excludedInitiatorDomains", ::parseDomain) ?: return null,
                    values(conditions, "resourceTypes") { it } ?: return null,
                    values(conditions, "excludedResourceTypes") { it } ?: return null,
                    values(conditions, "requestMethods") { it } ?: return null,
                    values(conditions, "excludedRequestMethods") { it } ?: return null,
                    party)
            }

            private fun compileFilter(raw: String, matchCase: Boolean): Pattern {
                val pattern = buildString {
                    val domainAnchor = raw.startsWith("||")
                    val startAnchor = !domainAnchor && raw.startsWith('|')
                    val endAnchor = raw.endsWith('|') && raw.length > (if (domainAnchor) 2 else 1)
                    if (domainAnchor) append("""^https?://(?:[A-Za-z0-9_-]+\.)*""")
                    else if (startAnchor) append('^')
                    val start = if (domainAnchor) 2 else if (startAnchor) 1 else 0
                    val end = if (endAnchor) raw.length - 1 else raw.length
                    var literalStart = start
                    for (i in start until end) {
                        val c = raw[i]
                        if (c != '*' && c != '^') continue
                        append(Pattern.quote(raw.substring(literalStart, i)))
                        if (c == '*') append(".*") else append("(?:[^A-Za-z0-9_.%\\-]|$)")
                        literalStart = i + 1
                    }
                    append(Pattern.quote(raw.substring(literalStart, end)))
                    if (endAnchor) append('$')
                }
                return Pattern.compile(pattern, if (matchCase) 0 else Pattern.CASE_INSENSITIVE)
            }

            private fun values(json: JSONObject, name: String, parse: (String) -> String?): Set<String>? {
                if (!json.has(name)) return emptySet()
                val array = json.optJSONArray(name) ?: return null
                if (array.length() !in 1..65_536) return null
                val result = HashSet<String>()
                for (index in 0 until array.length()) {
                    val item = array.opt(index) as? String ?: return null
                    result.add(parse(item) ?: return null)
                }
                return result
            }

            private fun parseDomain(raw: String): String? =
                raw.lowercase(Locale.ROOT).takeIf { it.length <= 253 && domainPattern.matches(it) }

            private fun domainMatches(host: String?, domains: Set<String>): Boolean =
                host != null && domains.isNotEmpty() && suffixes(host).any { it in domains }
        }
    }

    internal class ModifyRule(val rule: Rule, val modifier: Modifier)

    /** `upgradeScheme`, `redirect` and `modifyHeaders` actions that Nexo can apply before a request is sent. */
    internal sealed class Modifier(val rank: Int) {
        object Upgrade : Modifier(0) {
            fun target(url: String): String? = when {
                url.startsWith("http://", ignoreCase = true) -> "https://" + url.substring(7)
                else -> null
            }
        }

        class Redirect(
            private val url: String?,
            private val extensionPath: String?,
            private val transform: JSONObject?
        ) : Modifier(1) {
            fun target(request: Request, extId: String): String? = when {
                url != null -> url
                // A web-accessible resource of the extension, served by NxrWebResources. A
                // frame cannot be sent there (it would show an error page): only subresources.
                extensionPath != null -> if (request.type == "main_frame" || request.type == "sub_frame") null
                    else NxrWebResources.baseUrl(extId) + extensionPath
                transform != null -> applyTransform(request.url, transform)
                else -> null
            }
        }

        class Headers(val ops: List<HeaderOp>) : Modifier(2)

        companion object {
            private val headerName = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}$")
            /** Headers the network stack owns: changing them breaks the request or the browser's guarantees. */
            private val protectedHeaders = setOf(
                "host", "content-length", "transfer-encoding", "connection", "keep-alive", "upgrade",
                "te", "trailer", "expect", "proxy-authorization", "proxy-connection"
            )

            fun compile(type: String, action: JSONObject): Modifier? = when (type) {
                "upgradeScheme" -> Upgrade
                "redirect" -> compileRedirect(action.optJSONObject("redirect") ?: return null)
                "modifyHeaders" -> compileHeaders(action)
                else -> null
            }

            private fun compileRedirect(redirect: JSONObject): Redirect? {
                val url = (redirect.opt("url") as? String)
                if (url != null) {
                    if (url.length > 2048 || !NxrPermissions.isWebHttpUrl(url) || UrlParts.host(url).isNullOrEmpty()) return null
                    return Redirect(url, null, null)
                }
                val path = redirect.opt("extensionPath") as? String
                if (path != null) {
                    if (!path.startsWith("/")) return null
                    return Redirect(null, ExtensionManifest.normalizePath(path) ?: return null, null)
                }
                val transform = redirect.optJSONObject("transform") ?: return null
                // regexSubstitution needs regexFilter, which these rules do not support.
                if (transform.has("username") || transform.has("password")) return null
                return Redirect(null, null, transform)
            }

            private fun compileHeaders(action: JSONObject): Headers? {
                val list = action.optJSONArray("requestHeaders") ?: return null
                if (list.length() !in 1..64) return null
                val ops = ArrayList<HeaderOp>()
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: return null
                    val name = (item.opt("header") as? String)?.takeIf { headerName.matches(it) }?.lowercase(Locale.ROOT) ?: return null
                    if (name in protectedHeaders || name.startsWith("sec-") || name.startsWith("proxy-")) return null
                    when (item.optString("operation")) {
                        "set" -> {
                            val value = item.opt("value") as? String ?: return null
                            if (value.length > 4096 || value.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
                            ops += HeaderOp(name, value)
                        }
                        "remove" -> ops += HeaderOp(name, null)
                        // append needs the header's current value, which the engine does not give.
                        else -> return null
                    }
                }
                return Headers(ops)
            }

            /** `redirect.transform`: scheme, host, port, path, query, fragment and queryTransform. */
            internal fun applyTransform(url: String, transform: JSONObject): String? {
                val parsed = url.toHttpUrlOrNull() ?: return null
                return runCatching {
                    val builder = parsed.newBuilder()
                    (transform.opt("scheme") as? String)?.let {
                        if (it != "http" && it != "https") return null
                        builder.scheme(it)
                    }
                    (transform.opt("host") as? String)?.let { builder.host(it) }
                    (transform.opt("port") as? String)?.let { port ->
                        if (port.isEmpty()) builder.port(okhttp3.HttpUrl.defaultPort(builder.build().scheme))
                        else builder.port(port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null)
                    }
                    (transform.opt("path") as? String)?.let { builder.encodedPath(if (it.startsWith("/")) it else "/$it") }
                    (transform.opt("query") as? String)?.let { query ->
                        builder.encodedQuery(query.removePrefix("?").takeIf { it.isNotEmpty() })
                    }
                    (transform.opt("fragment") as? String)?.let { fragment ->
                        builder.encodedFragment(fragment.removePrefix("#").takeIf { it.isNotEmpty() })
                    }
                    transform.optJSONObject("queryTransform")?.let { query ->
                        query.optJSONArray("removeParams")?.let { names ->
                            for (i in 0 until names.length()) (names.opt(i) as? String)?.let { builder.removeAllQueryParameters(it) }
                        }
                        query.optJSONArray("addOrReplaceParams")?.let { params ->
                            val current = builder.build()
                            for (i in 0 until params.length()) {
                                val param = params.optJSONObject(i) ?: continue
                                val key = param.opt("key") as? String ?: continue
                                val value = param.opt("value") as? String ?: continue
                                if (param.optBoolean("replaceOnly") && current.queryParameter(key) == null) continue
                                builder.setQueryParameter(key, value)
                            }
                        }
                    }
                    builder.build().toString()
                }.getOrNull()
            }
        }
    }

    private fun suffixes(host: String): Sequence<String> = generateSequence(host) { suffix ->
        val dot = suffix.indexOf('.')
        if (dot < 0) null else suffix.substring(dot + 1)
    }
}
