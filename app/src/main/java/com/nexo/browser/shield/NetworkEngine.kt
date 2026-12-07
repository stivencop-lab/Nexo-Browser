package com.nexo.browser.shield

import com.google.re2j.Pattern
import java.util.concurrent.atomic.AtomicLong

/**
 * Motor de reglas de red de PhantomShield en Kotlin: traducción fiel de
 * `background/network-engine.js` (mismo subconjunto ABP, mismos índices y
 * mismas decisiones), para evaluarlo en el interceptor de red sin pasar
 * por JavaScript en cada petición.
 *
 * Se construye en un hilo (listas) y después solo se lee desde varios hilos
 * de red de Chromium: un motor nuevo sustituye al anterior entero.
 */
internal class NetworkEngine {
    internal class Rule(
        key: String,
        flags: Set<String>,
        domainOption: String?,
        val plain: Boolean,
        val isException: Boolean,
        val domainAnchor: Boolean,
        val leftAnchor: Boolean,
        val rightAnchor: Boolean,
        val pattern: String,
        val simpleDomain: String?
    ) {
        var key: String? = key
        var raw: String? = null
        var category: FilterLists.ListCategory = FilterLists.ListCategory.GENERAL
        val trackingOnly: Boolean get() = category == FilterLists.ListCategory.TRACKING
        @Volatile var regex: Pattern? = null
        @Volatile var dead = false

        val includeTypeMask: Int
        val excludeTypeMask: Int
        val metaFlags: Int
        val includedDomains: Array<String>?
        val excludedDomains: Array<String>?

        val important: Boolean get() = (metaFlags and FLAG_IMPORTANT) != 0
        val popup: Boolean get() = (metaFlags and FLAG_POPUP) != 0
        val onlyPopup: Boolean get() = (metaFlags and FLAG_ONLY_POPUP) != 0

        init {
            var inc = 0
            var exc = 0
            var meta = 0
            for (flag in flags) {
                when (flag) {
                    "third-party" -> meta = meta or FLAG_THIRD_PARTY
                    "~third-party" -> meta = meta or FLAG_FIRST_PARTY
                    "important" -> meta = meta or FLAG_IMPORTANT
                    else -> {
                        val neg = flag.startsWith("~")
                        val base = if (neg) flag.substring(1) else flag
                        val bit = typeBit(base)
                        if (bit != 0) {
                            if (neg) exc = exc or bit else inc = inc or bit
                            if (!neg && base == "popup") meta = meta or FLAG_POPUP
                        }
                    }
                }
            }
            if ((meta and FLAG_POPUP) != 0 && inc == typeBit("popup")) {
                meta = meta or FLAG_ONLY_POPUP
            }
            includeTypeMask = inc
            excludeTypeMask = exc
            metaFlags = meta

            if (domainOption != null) {
                var incList: ArrayList<String>? = null
                var excList: ArrayList<String>? = null
                for (rawDomain in domainOption.split('|')) {
                    val domain = rawDomain.trim().lowercase()
                    if (domain.isEmpty()) continue
                    if (domain.startsWith("~")) {
                        (excList ?: ArrayList<String>(2).also { excList = it }).add(domain.substring(1))
                    } else {
                        (incList ?: ArrayList<String>(2).also { incList = it }).add(domain)
                    }
                }
                includedDomains = incList?.toTypedArray()
                excludedDomains = excList?.toTypedArray()
            } else {
                includedDomains = null
                excludedDomains = null
            }
        }
    }

    private class Node {
        var children: HashMap<String, Node>? = null
        var rules: ArrayList<Rule>? = null

        fun childOrCreate(label: String): Node {
            val map = children ?: HashMap<String, Node>(2).also { children = it }
            return map.getOrPut(label) { Node() }
        }

        fun addRule(rule: Rule) {
            val list = rules ?: ArrayList<Rule>(1).also { rules = it }
            list.add(rule)
        }
    }

    private var domainTrie = Node()
    private val tokenIndex = HashMap<String, MutableList<Rule>>()
    private val exceptionDomainTrie = Node()
    private val exceptionTokenIndex = HashMap<String, MutableList<Rule>>()
    private val globalExceptionRules = ArrayList<Rule>()
    internal val plainDomains = HashSet<String>()
    private val plainTrackers = HashSet<String>()
    private val plainAnnoyances = HashSet<String>()
    private val plainMiners = HashSet<String>()
    private val plainThreats = HashSet<String>()
    private val popupRules = ArrayList<Rule>()
    private val popupExceptions = ArrayList<Rule>()
    private val importantRules = ArrayList<Rule>()
    private var importantTrie: Node? = null
    private val badFilters = HashSet<String>()
    internal var ruleKeys: HashSet<String>? = HashSet()
        private set
    private var ruleTotal = 0

    private val blocked = AtomicLong(0)

    fun ruleCount(): Int = ruleTotal

    /** Clave normalizada (opciones ordenadas, sin `badfilter`), como `ruleKey` en JS. */
    fun ruleKey(raw: String): String {
        val text = raw.trim()
        val index = text.indexOf('$')
        if (index == -1) return text.lowercase()
        val options = text.substring(index + 1).split(',').map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != "badfilter" }.sorted()
        return (text.substring(0, index) + if (options.isNotEmpty()) "$" + options.joinToString(",") else "").lowercase()
    }

    fun addBadFilter(raw: String): Boolean {
        if (!BADFILTER.containsMatchIn(raw)) return false
        badFilters.add(ruleKey(raw))
        return true
    }

    /** Libera índices temporales usados solo durante la carga de listas. */
    fun finalizeRules() {
        ruleKeys = null
        badFilters.clear()
    }

    fun init(adDomains: List<String>, trackerDomains: List<String>, popupDomains: List<String>): Int {
        var added = 0
        fun addDomains(domains: List<String>, tracking: Boolean) {
            for (entry in domains) {
                if (entry.isBlank()) continue
                val source = entry.trim()
                val rule = createRule(if (source.startsWith("@@")) source else "||$source^")
                if (addRule(rule, tracking)) added++
            }
        }
        addDomains(adDomains, false)
        addDomains(trackerDomains, true)
        addDomains(popupDomains, false)
        return added
    }

    private class Options(val flags: MutableSet<String> = HashSet(), var domain: String? = null) {
        val keys: List<String> get() = flags.toList() + listOfNotNull(domain?.let { "domain" })
    }

    private fun parseOptions(text: String, extraKeys: MutableList<String>): Options {
        val options = Options()
        if (text.isEmpty()) return options
        for (rawOption in text.split(',')) {
            val option = rawOption.trim().lowercase()
            if (option.isEmpty()) continue
            val separator = option.indexOf('=')
            if (separator == -1) {
                when (option) {
                    "1p" -> options.flags.add("~third-party")
                    "~1p" -> options.flags.add("third-party")
                    else -> {
                        val negative = if (option.startsWith("~")) "~" else ""
                        val base = if (negative.isNotEmpty()) option.substring(1) else option
                        val alias = OPTION_ALIASES[base]
                        options.flags.add(if (alias != null) (if (alias.startsWith("~")) alias else negative + alias) else option)
                    }
                }
            } else {
                val key = option.substring(0, separator)
                val value = option.substring(separator + 1)
                if (key == "domain" || key == "from") options.domain = value else extraKeys.add(key)
            }
        }
        return options
    }

    fun createRule(rawString: String?): Rule? {
        var raw = rawString?.trim() ?: return null
        if (raw.isEmpty() || raw.length > 4096 || raw.startsWith("!") || raw.startsWith("[")) return null
        if (BADFILTER.containsMatchIn(raw)) return null
        if ("##" in raw || "#@#" in raw || "#?#" in raw) return null

        val optionIndex = raw.indexOf('$')
        val optionText = if (optionIndex == -1) "" else raw.substring(optionIndex + 1)
        var body = if (optionIndex == -1) raw else raw.substring(0, optionIndex)
        val extraKeys = ArrayList<String>()
        val options = parseOptions(optionText, extraKeys)

        for (key in options.keys + extraKeys) {
            val baseKey = key.removePrefix("~")
            val supported = baseKey in REQUEST_TYPES || key == "third-party" || key == "~third-party" ||
                key == "domain" || key == "important" || key == "all"
            if (baseKey in UNSUPPORTED_OPTIONS || !supported) return null
        }

        val isException = body.startsWith("@@")
        if (isException) body = body.substring(2)
        val domainAnchor = body.startsWith("||")
        if (domainAnchor) body = body.substring(2)
        val leftAnchor = !domainAnchor && body.startsWith("|")
        if (leftAnchor) body = body.substring(1)
        val rightAnchor = body.endsWith("|")
        if (rightAnchor) body = body.substring(0, body.length - 1)
        if (body.isEmpty() || (body.startsWith("/") && body.endsWith("/"))) return null

        val hasOptions = options.flags.isNotEmpty() || options.domain != null
        var simpleDomain: String? = null
        if (domainAnchor) {
            SIMPLE_DOMAIN.matchEntire(body)?.let { match ->
                val domain = match.groupValues[1].lowercase().trim('.')
                if (!isValidHostname(domain)) return null
                simpleDomain = domain
            }
        }
        if (simpleDomain == null && domainAnchor) {
            val boundary = body.indexOfFirst { it == '/' || it == '^' }
            val host = if (boundary == -1) body else body.substring(0, boundary)
            if (!isValidHostname(host.replace('*', 'a'))) return null
        }
        return Rule(
            key = ruleKey(raw),
            flags = options.flags,
            domainOption = options.domain,
            plain = !hasOptions,
            isException = isException,
            domainAnchor = domainAnchor,
            leftAnchor = leftAnchor,
            rightAnchor = rightAnchor,
            pattern = body,
            simpleDomain = simpleDomain
        ).also { it.raw = raw }
    }

    private fun test(rule: Rule, url: String): Boolean {
        if (rule.dead) return false
        val regex = rule.regex ?: try {
            compilePattern(rule).also { rule.regex = it }
        } catch (_: Exception) {
            rule.dead = true
            return false
        }
        return regex.matcher(url).find()
    }

    internal fun isCompiled(rule: Rule): Boolean = rule.regex != null

    private fun compilePattern(rule: Rule): Pattern {
        fun escapePart(value: String): String = buildString {
            for (char in value) {
                when (char) {
                    '*' -> append(".*")
                    '^' -> append("(?:[^a-z0-9_.%-]|$)")
                    '\\', '$', '.', '+', '?', '(', ')', '[', ']', '{', '}', '|' -> append('\\').append(char)
                    else -> append(char)
                }
            }
        }
        val expression = if (rule.domainAnchor) {
            val boundary = rule.pattern.indexOfFirst { it == '/' || it == '^' }
            val host = if (boundary == -1) rule.pattern else rule.pattern.substring(0, boundary)
            val rest = if (boundary == -1) "" else rule.pattern.substring(boundary)
            require(isValidHostname(host.replace('*', 'a'))) { "Invalid host" }
            // RE2J guarantees linear-time matching without backtracking (no lookahead needed).
            val suffix = when {
                rest.isEmpty() -> "(?:[:/?#]|$)"
                rest.startsWith("^") -> "(?:[:/?#]|$)" + escapePart(rest.substring(1))
                else -> escapePart(rest)
            }
            "^[a-z][a-z0-9+.-]*://(?:[^./?#]+\\.)*" + escapePart(host) + suffix
        } else {
            (if (rule.leftAnchor) "^" else "") + escapePart(rule.pattern) + (if (rule.rightAnchor) "$" else "")
        }
        return Pattern.compile(expression, Pattern.CASE_INSENSITIVE)
    }

    fun addRule(
        rule: Rule?,
        tracking: Boolean = false,
        category: FilterLists.ListCategory = if (tracking) FilterLists.ListCategory.TRACKING else FilterLists.ListCategory.GENERAL
    ): Boolean {
        if (rule == null || rule.pattern.isEmpty()) return false
        val ruleKeyVal = rule.key
        if (badFilters.isNotEmpty() && ruleKeyVal != null && ruleKeyVal in badFilters) return false
        rule.key = null
        val effectiveCat = if (rule.isException) FilterLists.ListCategory.GENERAL else category
        rule.category = effectiveCat
        val raw = (rule.raw ?: return false).lowercase()
        val key = when (effectiveCat) {
            FilterLists.ListCategory.GENERAL -> raw
            FilterLists.ListCategory.TRACKING -> "tracker:$raw"
            FilterLists.ListCategory.ANNOYANCES -> "annoyance:$raw"
            FilterLists.ListCategory.MINERS -> "miner:$raw"
            FilterLists.ListCategory.THREATS -> "threat:$raw"
        }
        val keys = ruleKeys ?: HashSet<String>().also { ruleKeys = it }
        if (!keys.add(key)) return false
        rule.raw = null

        if (rule.onlyPopup) {
            (if (rule.isException) popupExceptions else popupRules).add(rule)
            ruleTotal++
            return true
        }
        if (!rule.isException && rule.important) {
            val domain = rule.simpleDomain
            if (domain != null) insert(domain, rule, importantTrie ?: Node().also { importantTrie = it })
            else importantRules.add(rule)
            ruleTotal++
            return true
        }
        if (!rule.isException && rule.simpleDomain != null && rule.plain) {
            val bucket = when (effectiveCat) {
                FilterLists.ListCategory.TRACKING -> plainTrackers
                FilterLists.ListCategory.ANNOYANCES -> plainAnnoyances
                FilterLists.ListCategory.MINERS -> plainMiners
                FilterLists.ListCategory.THREATS -> plainThreats
                FilterLists.ListCategory.GENERAL -> plainDomains
            }
            bucket.add(rule.simpleDomain)
            ruleTotal++
            return true
        }
        val stored = store(rule)
        if (stored) ruleTotal++
        return stored
    }

    private fun tokensOf(pattern: String): List<String> =
        pattern.split(NON_WORD).filter { it.length >= 4 }.sortedByDescending { it.length }

    private fun store(rule: Rule): Boolean {
        val domain = rule.simpleDomain
        if (rule.isException) {
            if (domain != null) {
                insert(domain, rule, exceptionDomainTrie)
                return true
            }
            val tokens = tokensOf(rule.pattern)
            if (tokens.isEmpty()) {
                globalExceptionRules.add(rule)
                return true
            }
            exceptionTokenIndex.getOrPut(tokens[0].lowercase()) { ArrayList(1) }.add(rule)
            return true
        }
        if (domain != null) {
            insert(domain, rule, domainTrie)
            return true
        }
        val tokens = tokensOf(rule.pattern)
        if (tokens.isEmpty()) return false
        tokenIndex.getOrPut(tokens[0].lowercase()) { ArrayList(1) }.add(rule)
        return true
    }

    private fun insert(domain: String, rule: Rule, root: Node) {
        var node = root
        var end = domain.length
        while (end > 0) {
            val dot = domain.lastIndexOf('.', end - 1)
            val part = domain.substring(dot + 1, end)
            node = node.childOrCreate(part)
            end = dot
        }
        node.addRule(rule)
    }

    private fun hostnameMatches(hostname: String, ruleDomain: String): Boolean =
        hostname == ruleDomain || hostname.endsWith(".$ruleDomain")

    fun isThirdPartyRequest(url: String?, documentUrl: String?): Boolean {
        if (url.isNullOrEmpty() || documentUrl.isNullOrEmpty()) return true
        val a = UrlParts.host(url) ?: return true
        val b = UrlParts.host(documentUrl) ?: return true
        return UrlParts.siteOf(a) != UrlParts.siteOf(b)
    }

    private fun matchOptions(rule: Rule, mappedTypeBit: Int, isThirdParty: Boolean, documentDomain: String): Boolean {
        val meta = rule.metaFlags
        if ((meta and FLAG_THIRD_PARTY) != 0 && !isThirdParty) return false
        if ((meta and FLAG_FIRST_PARTY) != 0 && isThirdParty) return false
        val inc = rule.includeTypeMask
        val exc = rule.excludeTypeMask
        if (mappedTypeBit == 0) {
            if ((inc or exc) != 0) return false
        } else {
            if (inc != 0 && (inc and mappedTypeBit) == 0) return false
            if ((exc and mappedTypeBit) != 0) return false
        }
        val excluded = rule.excludedDomains
        if (excluded != null) {
            for (d in excluded) if (hostnameMatches(documentDomain, d)) return false
        }
        val included = rule.includedDomains
        if (included != null) {
            var matched = false
            for (d in included) {
                if (hostnameMatches(documentDomain, d)) { matched = true; break }
            }
            if (!matched) return false
        }
        return true
    }

    private fun mapRequestTypeBit(type: String): Int = when (type) {
        "main_frame" -> BIT_DOCUMENT
        "sub_frame" -> BIT_SUBDOCUMENT
        "script" -> BIT_SCRIPT
        "image" -> BIT_IMAGE
        "stylesheet" -> BIT_STYLESHEET
        "xmlhttprequest" -> BIT_XHR
        "media" -> BIT_MEDIA
        "font" -> BIT_FONT
        "object" -> BIT_OBJECT
        "ping", "beacon" -> BIT_PING
        "websocket" -> BIT_WEBSOCKET
        "popup" -> BIT_POPUP
        UNKNOWN -> 0
        else -> BIT_OTHER
    }

    private inline fun anyDomainRule(hostname: String, root: Node?, predicate: (Rule) -> Boolean): Boolean {
        var node = root ?: return false
        var end = hostname.length
        while (end > 0) {
            val dot = hostname.lastIndexOf('.', end - 1)
            val part = hostname.substring(dot + 1, end)
            node = node.children?.get(part) ?: break
            val list = node.rules
            if (list != null) {
                for (i in 0 until list.size) {
                    if (predicate(list[i])) return true
                }
            }
            end = dot
        }
        return false
    }

    private fun categoryEnabled(
        category: FilterLists.ListCategory,
        tracking: Boolean,
        annoyances: Boolean,
        miners: Boolean
    ): Boolean = when (category) {
        FilterLists.ListCategory.GENERAL, FilterLists.ListCategory.THREATS -> true
        FilterLists.ListCategory.TRACKING -> tracking
        FilterLists.ListCategory.ANNOYANCES -> annoyances
        FilterLists.ListCategory.MINERS -> miners
    }

    private fun matchesPlainDomain(
        hostname: String,
        tracking: Boolean,
        annoyances: Boolean = true,
        miners: Boolean = true
    ): Boolean {
        if (plainDomains.isEmpty() && plainThreats.isEmpty() &&
            (!tracking || plainTrackers.isEmpty()) &&
            (!annoyances || plainAnnoyances.isEmpty()) &&
            (!miners || plainMiners.isEmpty())
        ) return false
        var candidate = hostname
        while (candidate.isNotEmpty()) {
            if (candidate in plainDomains ||
                candidate in plainThreats ||
                (tracking && candidate in plainTrackers) ||
                (annoyances && candidate in plainAnnoyances) ||
                (miners && candidate in plainMiners)
            ) return true
            val dot = candidate.indexOf('.')
            if (dot == -1) return false
            candidate = candidate.substring(dot + 1)
        }
        return false
    }

    /** Extrae tokens alfanuméricos >= 4 caracteres sin compilar/ejecutar Regex.split. */
    private fun urlTokens(url: String): List<String> {
        val len = url.length
        val out = ArrayList<String>(8)
        var seen: HashSet<String>? = null
        var start = -1
        for (i in 0..len) {
            val isWord = if (i < len) {
                val c = url[i]
                (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'
            } else false
            if (isWord) {
                if (start < 0) start = i
            } else if (start >= 0) {
                if (i - start >= 4) {
                    val token = url.substring(start, i).lowercase()
                    if (out.size < 8) {
                        if (token !in out) out.add(token)
                    } else {
                        val set = seen ?: HashSet<String>(16).apply { addAll(out); seen = this }
                        if (set.add(token)) out.add(token)
                    }
                }
                start = -1
            }
        }
        return out
    }

    fun shouldBlock(
        url: String?,
        requestType: String,
        documentUrl: String?,
        countBlocked: Boolean = true,
        tracking: Boolean = true,
        annoyances: Boolean = true,
        miners: Boolean = true
    ): Boolean {
        if (url.isNullOrEmpty()) return false
        val hostname = UrlParts.host(url) ?: return false
        val documentDomain = if (documentUrl.isNullOrEmpty()) "" else UrlParts.host(documentUrl) ?: return false
        val isThirdParty = isThirdPartyRequest(url, documentUrl)
        val typeBit = mapRequestTypeBit(requestType)

        if (requestType == "popup") {
            for (i in 0 until popupExceptions.size) {
                val rule = popupExceptions[i]
                if (categoryEnabled(rule.category, tracking, annoyances, miners) &&
                    matchOptions(rule, BIT_POPUP, isThirdParty, documentDomain) &&
                    (if (rule.simpleDomain != null) hostnameMatches(hostname, rule.simpleDomain) else test(rule, url))
                ) return false
            }
            for (i in 0 until popupRules.size) {
                val rule = popupRules[i]
                if (categoryEnabled(rule.category, tracking, annoyances, miners) &&
                    matchOptions(rule, BIT_POPUP, isThirdParty, documentDomain) &&
                    (if (rule.simpleDomain != null) hostnameMatches(hostname, rule.simpleDomain) else test(rule, url))
                ) return true
            }
        }

        // `$important` gana a cualquier excepción (opciones O(1) antes de regex RE2J).
        if (importantTrie != null && anyDomainRule(hostname, importantTrie) { rule ->
                categoryEnabled(rule.category, tracking, annoyances, miners) &&
                    matchOptions(rule, typeBit, isThirdParty, documentDomain) &&
                    (rule.simpleDomain != null || test(rule, url))
            }) {
            if (countBlocked) recordBlocked()
            return true
        }
        for (i in 0 until importantRules.size) {
            val rule = importantRules[i]
            if (categoryEnabled(rule.category, tracking, annoyances, miners) &&
                matchOptions(rule, typeBit, isThirdParty, documentDomain) &&
                (rule.simpleDomain != null || test(rule, url))
            ) {
                if (countBlocked) recordBlocked()
                return true
            }
        }

        // Excepciones: iteración directa sin copiar globalExceptionRules a un LinkedHashSet por petición.
        for (i in 0 until globalExceptionRules.size) {
            val rule = globalExceptionRules[i]
            if (matchOptions(rule, typeBit, isThirdParty, documentDomain) &&
                (rule.simpleDomain != null || test(rule, url))
            ) return false
        }
        if (anyDomainRule(hostname, exceptionDomainTrie) { rule ->
                matchOptions(rule, typeBit, isThirdParty, documentDomain) &&
                    (rule.simpleDomain != null || test(rule, url))
            }) {
            return false
        }

        val tokens = urlTokens(url)
        for (i in 0 until tokens.size) {
            val exList = exceptionTokenIndex[tokens[i]] ?: continue
            for (j in 0 until exList.size) {
                val rule = exList[j]
                if (matchOptions(rule, typeBit, isThirdParty, documentDomain) &&
                    (rule.simpleDomain != null || test(rule, url))
                ) return false
            }
        }

        if (matchesPlainDomain(hostname, tracking, annoyances, miners)) {
            if (countBlocked) recordBlocked()
            return true
        }

        if (anyDomainRule(hostname, domainTrie) { rule ->
                categoryEnabled(rule.category, tracking, annoyances, miners) &&
                    matchOptions(rule, typeBit, isThirdParty, documentDomain)
            }) {
            if (countBlocked) recordBlocked()
            return true
        }

        for (i in 0 until tokens.size) {
            val rules = tokenIndex[tokens[i]] ?: continue
            for (j in 0 until rules.size) {
                val rule = rules[j]
                if (categoryEnabled(rule.category, tracking, annoyances, miners) &&
                    matchOptions(rule, typeBit, isThirdParty, documentDomain) &&
                    test(rule, url)
                ) {
                    if (countBlocked) recordBlocked()
                    return true
                }
            }
        }

        if (hostname == "googlevideo.com" || hostname.endsWith(".googlevideo.com")) {
            if ("adformat=" in url || "ad_type=" in url || "ctier=A" in url) {
                if (countBlocked) recordBlocked()
                return true
            }
        }
        return false
    }

    fun isDomainBlocked(hostname: String?): Boolean {
        val normalized = hostname.orEmpty().lowercase().removeSuffix(".")
        if (!isValidHostname(normalized)) return false
        return matchesPlainDomain(normalized, tracking = true) || anyDomainRule(normalized, domainTrie) { true }
    }

    fun recordBlocked(amount: Long = 1) { blocked.addAndGet(amount.coerceAtLeast(1)) }
    fun resetBlockedCount() = blocked.set(0)
    fun setBlockedCount(value: Long) = blocked.set(value.coerceAtLeast(0))
    fun getBlockedCount(): Long = blocked.get()

    companion object {
        const val UNKNOWN = "unknown"

        private const val BIT_DOCUMENT = 1 shl 0
        private const val BIT_SUBDOCUMENT = 1 shl 1
        private const val BIT_SCRIPT = 1 shl 2
        private const val BIT_IMAGE = 1 shl 3
        private const val BIT_STYLESHEET = 1 shl 4
        private const val BIT_XHR = 1 shl 5
        private const val BIT_MEDIA = 1 shl 6
        private const val BIT_FONT = 1 shl 7
        private const val BIT_OBJECT = 1 shl 8
        private const val BIT_PING = 1 shl 9
        private const val BIT_WEBSOCKET = 1 shl 10
        private const val BIT_OTHER = 1 shl 11
        private const val BIT_POPUP = 1 shl 12

        private const val FLAG_THIRD_PARTY = 1 shl 0
        private const val FLAG_FIRST_PARTY = 1 shl 1
        private const val FLAG_IMPORTANT = 1 shl 2
        private const val FLAG_POPUP = 1 shl 3
        private const val FLAG_ONLY_POPUP = 1 shl 4

        private fun typeBit(name: String): Int = when (name) {
            "document" -> BIT_DOCUMENT
            "subdocument" -> BIT_SUBDOCUMENT
            "script" -> BIT_SCRIPT
            "image" -> BIT_IMAGE
            "stylesheet" -> BIT_STYLESHEET
            "xmlhttprequest" -> BIT_XHR
            "media" -> BIT_MEDIA
            "font" -> BIT_FONT
            "object" -> BIT_OBJECT
            "ping" -> BIT_PING
            "websocket" -> BIT_WEBSOCKET
            "other" -> BIT_OTHER
            "popup" -> BIT_POPUP
            else -> 0
        }

        val REQUEST_TYPES = setOf(
            "document", "subdocument", "script", "image", "stylesheet",
            "xmlhttprequest", "media", "font", "object", "ping", "websocket", "other", "popup"
        )
        private val UNSUPPORTED_OPTIONS = setOf(
            "csp", "elemhide", "generichide", "genericblock",
            "removeparam", "redirect", "redirect-rule", "replace", "urltransform",
            "match-case", "strict1p", "strict3p"
        )
        private val OPTION_ALIASES = mapOf(
            "popunder" to "popup", "1p" to "~third-party", "3p" to "third-party", "css" to "stylesheet",
            "frame" to "subdocument", "img" to "image", "xhr" to "xmlhttprequest",
            "doc" to "document", "fetch" to "xmlhttprequest"
        )
        private val COMMON_TWO_PART_SUFFIXES = setOf(
            "co.uk", "org.uk", "ac.uk", "com.au", "net.au", "org.au",
            "com.br", "com.co", "com.mx", "co.jp", "co.kr", "co.nz",
            "com.ar", "com.pe", "com.ve", "com.ec"
        )
        internal val BADFILTER = Regex("""\$(?:[^,]*,)*badfilter(?:,|$)""", RegexOption.IGNORE_CASE)
        private val SIMPLE_DOMAIN = Regex("""([a-z0-9.-]+)\^?""", RegexOption.IGNORE_CASE)
        private val NON_WORD = Regex("""\W+""")
        private val LABEL = Regex("""[a-z0-9*](?:[a-z0-9*-]*[a-z0-9*])?""", RegexOption.IGNORE_CASE)
        private val IPV4 = Regex("""\d+(?:\.\d+){3}""")

        fun isValidHostname(hostname: String): Boolean =
            hostname.isNotEmpty() && hostname.length <= 253 &&
                hostname.split('.').all { it.isNotEmpty() && it.length <= 63 && LABEL.matches(it) }

        fun siteKey(hostname: String): String {
            val normalized = hostname.lowercase().removeSuffix(".")
            if (normalized.isEmpty() || IPV4.matches(normalized) || ':' in normalized) return normalized
            val labels = normalized.split('.')
            if (labels.size <= 2) return normalized
            val lastTwo = labels.takeLast(2).joinToString(".")
            return if (lastTwo in COMMON_TWO_PART_SUFFIXES) labels.takeLast(3).joinToString(".") else lastTwo
        }
    }
}

/** Partes de una URL sin `java.net.URI`, que rechaza muchas URL reales. */
internal object UrlParts {
    private val sites = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 512
    }

    fun siteOf(host: String): String {
        val value = host.lowercase().trimEnd('.').trim('[', ']')
        if (value.isEmpty() || ':' in value || value.all { it == '.' || it.isDigit() }) return value
        return synchronized(sites) {
            sites.getOrPut(value) {
                runCatching { okhttp3.HttpUrl.Builder().scheme("https").host(value).build().topPrivateDomain() }
                    .getOrNull() ?: value
            }
        }
    }

    /** Host en minúsculas (`null` si no es una URL con autoridad). */
    fun host(url: String): String? {
        val scheme = url.indexOf("://")
        if (scheme <= 0) return null
        val start = scheme + 3
        var end = url.length
        for (i in start until url.length) {
            val c = url[i]
            if (c == '/' || c == '?' || c == '#' || c == '\\') { end = i; break }
        }
        var authority = url.substring(start, end)
        authority = authority.substring(authority.lastIndexOf('@') + 1)
        val host = if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close == -1) return null
            authority.substring(1, close)
        } else {
            authority.substringBefore(':')
        }
        return host.lowercase()
    }

    /** Ruta (sin consulta ni fragmento). */
    fun path(url: String): String {
        val scheme = url.indexOf("://")
        if (scheme <= 0) return ""
        val slash = url.indexOf('/', scheme + 3)
        if (slash == -1) return "/"
        var end = url.length
        for (i in slash until url.length) if (url[i] == '?' || url[i] == '#') { end = i; break }
        return url.substring(slash, end)
    }
}
