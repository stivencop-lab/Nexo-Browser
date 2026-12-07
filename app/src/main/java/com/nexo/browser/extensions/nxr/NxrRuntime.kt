package com.nexo.browser.extensions.nxr

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import com.nexo.browser.ExtensionEntry
import com.nexo.browser.NexoSheets
import com.nexo.browser.NexoUi
import com.nexo.browser.TabManager
import com.nexo.browser.ThemeManager
import com.nexo.browser.Toastish
import com.nexo.browser.engine.cefrium.CefriumEngineSession
import com.nexo.browser.extensions.ExtensionCompatibility
import com.nexo.browser.extensions.ExtensionManifest
import com.nexo.browser.extensions.ExtensionMessages
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Runtime NXR (Nexo Extensions Runtime) sobre APIs públicas de Cefrium.
 *
 * Capacidades reales implementadas:
 * - Instalación y desinstalación limpia de paquetes `.crx`, `.xpi` y `.zip`.
 * - Inyección progresiva de `content_scripts` (`js` y `css`) en `document_start`/`document_end`
 *   y `document_idle` respetando `MatchPattern`, consentimiento por sitio y modo privado.
 * - `chrome.storage.local` aislado por extensión con cuota estricta.
 * - `chrome.runtime` (`id`, `getManifest`, `sendMessage`, `onMessage`) y `chrome.i18n`.
 * - Registro de errores por extensión y notificación transparente de APIs no soportadas.
 * - Estado de ciclo de vida honesto: Descargada / Instalada / Habilitada / Funcionando.
 *
 * Limitaciones honestas documentadas:
 * - Los service workers MV3 persistentes, `debugger`, `proxy`, `webRequestBlocking` de
 *   terceros y mundos V8 aislados a nivel de renderer no existen en la API pública de Cefrium.
 */
object NxrRuntime {
    private const val SHIM_ASSET = "nexo/nxr-runtime-shim.js"
    private const val ROOT_FOLDER = "nxr_extensions"
    private const val MAX_ERRORS_PER_EXT = 25
    private const val MAX_PAYLOAD_BYTES = 32 * 1024
    private const val RATE_WINDOW_MS = 10_000L
    private const val MAX_CALLS_PER_WINDOW = 30

    data class DiagnosticEntry(val timestampMs: Long, val source: String, val message: String)

    data class RuntimeStats(
        val injectionCount: Long = 0L,
        val lastInjectedAtMs: Long = 0L,
        val lastHost: String = ""
    )

    internal data class CapabilityGrant(
        val token: String,
        val sessionKey: Int,
        val extId: String,
        val originHost: String,
        val docGen: Long,
        val isPrivate: Boolean,
        val hasStoragePermission: Boolean
    )

    private class RateWindow {
        val timestamps = ArrayDeque<Long>()
    }

    @Volatile private var rootDir: File? = null
    @Volatile private var storage: NxrStorage? = null
    @Volatile private var shimSource: String? = null
    private val errors = ConcurrentHashMap<String, CopyOnWriteArrayList<DiagnosticEntry>>()
    private val runtimeStatsMap = ConcurrentHashMap<String, RuntimeStats>()
    private val grants = ConcurrentHashMap<String, CapabilityGrant>()
    private val panelTokens = ConcurrentHashMap<String, String>() // token -> extId
    private val actionNonces = ConcurrentHashMap<Pair<Int, String>, Pair<Long, String>>()
    private val injectedStages = ConcurrentHashMap<Int, Pair<Long, MutableSet<String>>>()
    private val rateWindows = ConcurrentHashMap<Pair<Int, String>, RateWindow>()
    private val documentStages = ConcurrentHashMap<Int, Pair<Long, Boolean>>()

    /** Respuesta pendiente de `tabs.sendMessage` (popup → página) o `runtime.sendMessage` (página → popup). */
    private class PendingReply(
        val extId: String,
        /** Quién debe responder: `tab:<sessionKey>` o `panel:<extId>`. */
        val responder: String,
        var remaining: Int,
        val done: (MessageReply) -> Unit
    ) {
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        var sawListener = false
        var timeout: Runnable? = null
    }
    private val pendingReplies = ConcurrentHashMap<String, PendingReply>()

    /** Hoja abierta de una extensión: entrega mensajes de sus content scripts a su `runtime.onMessage`. */
    internal class PanelReceiver(val panelToken: String, val nonce: String, val evaluate: (String) -> Unit)
    private val panelReceivers = ConcurrentHashMap<String, PanelReceiver>()

    /** Acciones de la hoja que solo la hoja sabe hacer (cerrar, cambiar de página). */
    interface PanelUi {
        fun close()
        fun openOptions(): Boolean
        fun openPage(path: String): Boolean
    }

    /** Planificador de las respuestas diferidas (hilo principal; inmediato en las pruebas JVM). */
    internal interface ReplyScheduler {
        fun post(task: Runnable)
        fun postDelayed(task: Runnable, delayMs: Long)
        fun cancel(task: Runnable)
    }
    @Volatile internal var replyScheduler: ReplyScheduler = object : ReplyScheduler {
        override fun post(task: Runnable) { main.post(task) }
        override fun postDelayed(task: Runnable, delayMs: Long) { main.postDelayed(task, delayMs) }
        override fun cancel(task: Runnable) { main.removeCallbacks(task) }
    }

    /** Respuesta que llegará más tarde por el `done` de la consulta. */
    internal val PENDING = MessageReply(result = "__nxr_pending__")
    internal const val NO_RECEIVER = "Could not establish connection. Receiving end does not exist."
    private const val REPLY_TIMEOUT_MS = 120_000L
    private val injectionIo = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "NexoExtensionScripts").apply { isDaemon = true }
    }
    private data class InjectionEntry(
        val ext: NxrPackageInstaller.InstalledExtension,
        val policy: NxrPermissions.Policy,
        val manifest: ExtensionManifest,
        val localeMap: JSONObject
    )
    private data class InjectionCatalog(val dir: File, val revision: Long, val entries: List<InjectionEntry>)
    private var injectionCatalog: InjectionCatalog? = null
    private const val MAX_INJECTION_CHARS = 32 * 1024 * 1024
    private var initializedDir: File? = null
    private val random = java.security.SecureRandom()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    private fun nextSecretHex(bytes: Int = 32): String {
        val buf = ByteArray(bytes)
        random.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    fun initialize(context: Context) {
        val dir = File(context.applicationContext.filesDir, ROOT_FOLDER)
        if (initializedDir == dir) return
        dir.mkdirs()
        NxrPackageInstaller.cleanupOrphanDirs(dir)
        rootDir = dir
        storage = NxrStorage(dir)
        DnrBridge.initialize(dir)
        if (shimSource == null) {
            shimSource = runCatching {
                context.applicationContext.assets.open(SHIM_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()
        }
        initializedDir = dir
    }

    /** Inicializa con un directorio personalizado (usado en pruebas JVM). */
    internal fun initializeForTest(dir: File, shim: String) {
        dir.mkdirs()
        NxrPackageInstaller.cleanupOrphanDirs(dir)
        rootDir = dir
        storage = NxrStorage(dir)
        shimSource = shim
        errors.clear()
        runtimeStatsMap.clear()
        grants.clear()
        panelTokens.clear()
        actionNonces.clear()
        injectedStages.clear()
        documentStages.clear()
        NxrPackageInstaller.catalogRevision.incrementAndGet()
        rateWindows.clear()
    }

    fun rootDirectory(context: Context): File {
        return rootDir ?: File(context.applicationContext.filesDir, ROOT_FOLDER).also {
            it.mkdirs()
            NxrPackageInstaller.cleanupOrphanDirs(it)
            rootDir = it
            if (storage == null) storage = NxrStorage(it)
        }
    }

    fun installed(context: Context? = null): List<NxrPackageInstaller.InstalledExtension> {
        val dir = rootDir ?: context?.let { rootDirectory(it) } ?: return emptyList()
        return NxrPackageInstaller.listInstalled(dir)
    }

    fun extensionEntries(context: Context? = null): List<ExtensionEntry> {
        val dir = rootDir ?: context?.let { rootDirectory(it) } ?: return emptyList()
        return NxrPackageInstaller.listInstalled(dir).map { ext ->
            val policy = NxrPermissions.readPolicy(NxrPackageInstaller.extensionDir(dir, ext.id))
            ExtensionEntry(ext.id, ext.name, policy.enabled, null)
        }
    }

    fun policyFor(extId: String): NxrPermissions.Policy {
        val dir = rootDir ?: return NxrPermissions.Policy(enabled = false)
        return NxrPermissions.readPolicy(NxrPackageInstaller.extensionDir(dir, extId))
    }

    fun runtimeStats(extId: String): RuntimeStats? = runtimeStatsMap[extId]

    internal fun recordInjection(extId: String, host: String, nowMs: Long = System.currentTimeMillis()) {
        runtimeStatsMap.compute(extId) { _, prev ->
            RuntimeStats(
                injectionCount = (prev?.injectionCount ?: 0L) + 1L,
                lastInjectedAtMs = nowMs,
                lastHost = host
            )
        }
    }

    /**
     * Devuelve el estado real y honesto del ciclo de vida de [extId]:
     * - [ExtensionCompatibility.LifecycleState.DOWNLOADED] si no está instalada.
     * - [ExtensionCompatibility.LifecycleState.INSTALLED] si está instalada pero desactivada.
     * - [ExtensionCompatibility.LifecycleState.ENABLED] si está habilitada pero aún no ha inyectado código en esta sesión.
     * - [ExtensionCompatibility.LifecycleState.RUNNING] solo cuando está habilitada y ha inyectado realmente CSS/JS en una pestaña.
     */
    fun lifecycleState(extId: String, context: Context? = null): ExtensionCompatibility.LifecycleState {
        val dir = rootDir ?: context?.let { rootDirectory(it) } ?: return ExtensionCompatibility.LifecycleState.DOWNLOADED
        val extDir = NxrPackageInstaller.extensionDir(dir, extId)
        if (!extDir.isDirectory) return ExtensionCompatibility.LifecycleState.DOWNLOADED
        val policy = NxrPermissions.readPolicy(extDir)
        if (!policy.enabled) return ExtensionCompatibility.LifecycleState.INSTALLED
        val stats = runtimeStatsMap[extId]
        return if (stats != null && stats.injectionCount > 0L || DnrBridge.hasBlocked(extId)) {
            ExtensionCompatibility.LifecycleState.RUNNING
        } else {
            ExtensionCompatibility.LifecycleState.ENABLED
        }
    }

    fun setEnabled(context: Context, extId: String, enabled: Boolean): Boolean {
        val dir = rootDirectory(context)
        val extDir = NxrPackageInstaller.extensionDir(dir, extId)
        if (!extDir.isDirectory) return false
        synchronized(NxrPackageInstaller.mutationLock) {
            if (!extDir.isDirectory) return false
            val updated = NxrPermissions.readPolicy(extDir).copy(enabled = enabled)
            NxrPermissions.writePolicy(extDir, updated)
            NxrPackageInstaller.catalogRevision.incrementAndGet()
        }
        DnrBridge.refresh(dir, extId)
        if (!enabled) {
            revokeGrantsForExtension(extId)
            runtimeStatsMap.remove(extId)
        }
        return true
    }

    fun setAllowInPrivate(context: Context, extId: String, allow: Boolean): Boolean {
        val dir = rootDirectory(context)
        val extDir = NxrPackageInstaller.extensionDir(dir, extId)
        if (!extDir.isDirectory) return false
        synchronized(NxrPackageInstaller.mutationLock) {
            if (!extDir.isDirectory) return false
            val updated = NxrPermissions.readPolicy(extDir).copy(allowInPrivate = allow)
            NxrPermissions.writePolicy(extDir, updated)
            NxrPackageInstaller.catalogRevision.incrementAndGet()
        }
        DnrBridge.refresh(dir, extId)
        if (!allow) revokeGrantsForExtension(extId, onlyPrivate = true)
        return true
    }

    fun setHostAllowed(context: Context, extId: String, host: String, allowed: Boolean): Boolean {
        val dir = rootDirectory(context)
        val extDir = NxrPackageInstaller.extensionDir(dir, extId)
        if (!extDir.isDirectory) return false
        val normalized = host.lowercase().removePrefix("www.").trim()
        if (normalized.isEmpty()) return false
        synchronized(NxrPackageInstaller.mutationLock) {
            if (!extDir.isDirectory) return false
            val current = NxrPermissions.readPolicy(extDir)
            val next = if (allowed) {
                current.copy(
                    deniedHosts = current.deniedHosts - normalized,
                    allowedHostsOverride = current.allowedHostsOverride + normalized
                )
            } else {
                current.copy(
                    deniedHosts = current.deniedHosts + normalized,
                    allowedHostsOverride = current.allowedHostsOverride - normalized
                )
            }
            NxrPermissions.writePolicy(extDir, next)
            NxrPackageInstaller.catalogRevision.incrementAndGet()
        }
        DnrBridge.refresh(dir, extId)
        if (!allowed) revokeGrantsForExtension(extId, originHost = normalized)
        return true
    }

    fun uninstall(context: Context, extId: String): Boolean {
        val dir = rootDirectory(context)
        if (!NxrPackageInstaller.uninstall(dir, extId)) return false
        revokeGrantsForExtension(extId)
        errors.remove(extId)
        runtimeStatsMap.remove(extId)
        DnrBridge.refresh(dir, extId)
        return true
    }

    /** Revoca inmediatamente las capacidades activas de [extId] (total, privadas o de un host). */
    internal fun revokeGrantsForExtension(
        extId: String,
        originHost: String? = null,
        onlyPrivate: Boolean = false
    ) {
        val cleanHost = originHost?.lowercase()?.removePrefix("www.")?.trim()
        val it = grants.entries.iterator()
        while (it.hasNext()) {
            val g = it.next().value
            if (g.extId != extId) continue
            if (onlyPrivate && !g.isPrivate) continue
            if (cleanHost != null && g.originHost != cleanHost) continue
            it.remove()
        }
        if (cleanHost == null && !onlyPrivate) {
            actionNonces.keys.removeIf { it.second == extId }
            panelTokens.entries.removeIf { it.value == extId }
        }
        val prefix = "$extId:"
        if (injectedStages.values.none { (_, marks) -> synchronized(marks) { marks.any { it.startsWith(prefix) } } }) return
        main.post {
            val id = JSONObject.quote(extId)
            var requiresReload = false
            for (session in TabManager.liveSessions().filterIsInstance<CefriumEngineSession>()) {
                if (onlyPrivate && !session.isPrivate) continue
                if (cleanHost != null && NxrPermissions.extractHost(session.currentLocationUrl().orEmpty()) != cleanHost) continue
                val key = session.sessionUid.toInt()
                val markers = injectedStages[key]?.takeIf { it.first == session.documentGeneration() }?.second ?: continue
                synchronized(markers) {
                    if (markers.any { it.startsWith(prefix) && it.endsWith(":js") }) requiresReload = true
                    markers.removeIf { it.startsWith(prefix) && it.endsWith(":css") }
                }
                actionNonces.remove(key to extId)
                session.evaluateInMainFrame(
                    "document.querySelectorAll('style[data-nxr-extension]').forEach(function(el) {" +
                        "if (el.getAttribute('data-nxr-extension') === $id) el.remove(); });"
                ) {}
            }
            if (requiresReload) TabManager.notifyMessage("Recarga las páginas afectadas para reiniciar los scripts de la extensión.")
        }
    }

    /** Emite un token de capacidad efímero ligado estrictamente a `(sessionKey, extId, originHost, docGen)`. */
    internal fun issueGrant(
        sessionKey: Int,
        extId: String,
        url: String,
        docGen: Long,
        isPrivate: Boolean,
        hasStoragePermission: Boolean
    ): CapabilityGrant {
        val host = NxrPermissions.extractHost(url)
        val token = nextSecretHex(32)
        val grant = CapabilityGrant(
            token = token,
            sessionKey = sessionKey,
            extId = extId,
            originHost = host,
            docGen = docGen,
            isPrivate = isPrivate,
            hasStoragePermission = hasStoragePermission
        )
        grants[token] = grant
        return grant
    }

    internal fun onNewDocument(session: CefriumEngineSession) {
        clearSessionGrants(session.sessionUid.toInt())
    }

    internal fun forgetSession(session: CefriumEngineSession) {
        clearSessionGrants(session.sessionUid.toInt())
    }

    internal fun clearSessionGrants(sessionKey: Int) {
        // Las respuestas que debía dar el documento anterior ya no llegarán.
        pendingReplies.entries.filter { it.value.responder == "tab:$sessionKey" }.forEach { (id, pending) ->
            settleReply(id, pending, MessageReply(error = NO_RECEIVER))
        }
        grants.entries.removeIf { it.value.sessionKey == sessionKey }
        actionNonces.keys.removeIf { it.first == sessionKey }
        injectedStages.remove(sessionKey)
        documentStages.remove(sessionKey)
        rateWindows.keys.removeIf { it.first == sessionKey }
    }

    fun loadIcon(context: Context, extId: String, maxSizePx: Int): Bitmap? {
        val dir = rootDirectory(context)
        val meta = NxrPackageInstaller.listInstalled(dir).firstOrNull { it.id == extId } ?: return null
        val path = meta.iconPath ?: return null
        val file = File(NxrPackageInstaller.filesDir(dir, extId), path)
        if (!file.isFile || file.length() > 4 * 1024 * 1024) return null
        return runCatching {
            val decoded = BitmapFactory.decodeFile(file.absolutePath) ?: return null
            if (maxSizePx > 0 && (decoded.width > maxSizePx || decoded.height > maxSizePx)) {
                Bitmap.createScaledBitmap(decoded, maxSizePx, maxSizePx, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else decoded
        }.getOrNull()
    }

    fun diagnostics(extId: String): List<DiagnosticEntry> = errors[extId]?.toList() ?: emptyList()

    fun diagnosticsSummary(): String {
        val count = rootDir?.let { NxrPackageInstaller.listInstalled(it).size } ?: 0
        val totalErrors = errors.values.sumOf { it.size }
        return "instaladas=$count · grants=${grants.size} · errores=$totalErrors"
    }

    fun clearDiagnostics(extId: String) {
        errors.remove(extId)
    }

    fun recordError(extId: String, source: String, message: String) {
        val list = errors.getOrPut(extId) { CopyOnWriteArrayList() }
        list.add(DiagnosticEntry(System.currentTimeMillis(), source.take(40), message.take(300)))
        while (list.size > MAX_ERRORS_PER_EXT) {
            list.removeAt(0)
        }
    }

    // --- Inyección de content scripts en pestañas Cefrium ---

    fun onDocumentAvailable(session: CefriumEngineSession, url: String?) {
        val key = session.sessionUid.toInt()
        val generation = session.documentGeneration()
        documentStages.compute(key) { _, previous -> previous?.takeIf { it.first == generation } ?: (generation to false) }
        if (!url.isNullOrBlank()) queueInjection(session, url, idle = false, documentStart = true)
    }

    fun onDocumentIdle(session: CefriumEngineSession, url: String?) {
        if (url.isNullOrBlank()) return
        documentStages[session.sessionUid.toInt()] = session.documentGeneration() to true
        queueInjection(session, url, idle = true)
    }

    /** Los cambios de ruta SPA pueden ampliar coincidencias dentro de un documento listo. */
    fun onUrlChanged(session: CefriumEngineSession, url: String?) {
        if (url.isNullOrBlank()) return
        val stage = documentStages[session.sessionUid.toInt()] ?: return
        if (stage.first == session.documentGeneration()) queueInjection(session, url, idle = stage.second)
    }

    fun injectActiveTabIfMatching(extId: String) {
        val tab = TabManager.activeTab() ?: return
        val session = tab.session as? CefriumEngineSession ?: return
        val url = session.currentLocationUrl() ?: tab.url
        val stage = documentStages[session.sessionUid.toInt()] ?: return
        if (stage.first == session.documentGeneration()) queueInjection(session, url, stage.second, extId)
    }

    /** Marca `(sessionKey, docGen, marker)` como inyectado; devuelve false si ya se ejecutó en este documento. */
    internal fun markStageInjected(sessionKey: Int, docGen: Long, marker: String): Boolean {
        val current = injectedStages.compute(sessionKey) { _, prev ->
            if (prev == null || prev.first != docGen) {
                docGen to java.util.Collections.synchronizedSet(HashSet())
            } else prev
        } ?: return false
        return current.second.add(marker)
    }

    private fun catalog(dir: File, revision: Long): List<InjectionEntry> {
        injectionCatalog?.takeIf { it.dir == dir && it.revision == revision }?.let { return it.entries }
        val entries = NxrPackageInstaller.listInstalled(dir).mapNotNull { ext ->
            val policy = NxrPermissions.readPolicy(NxrPackageInstaller.extensionDir(dir, ext.id))
            if (!policy.enabled) return@mapNotNull null
            val manifest = NxrPackageInstaller.readManifest(dir, ext.id) ?: return@mapNotNull null
            InjectionEntry(ext, policy, manifest, buildLocaleJson(dir, ext.id, manifest))
        }
        injectionCatalog = InjectionCatalog(dir, revision, entries)
        return entries
    }

    private fun queueInjection(
        session: CefriumEngineSession,
        url: String,
        idle: Boolean,
        onlyExtId: String? = null,
        documentStart: Boolean = false
    ) {
        val dir = rootDir ?: return
        val shim = shimSource ?: return
        if (!NxrPermissions.isWebHttpUrl(url)) return
        val sessionKey = session.sessionUid.toInt()
        val generation = session.documentGeneration()
        val revision = NxrPackageInstaller.catalogRevision.get()
        injectionIo.execute {
            if (session.documentGeneration() != generation || revision != NxrPackageInstaller.catalogRevision.get()) return@execute
            val host = NxrPermissions.extractHost(url)
            val expectedUrl = JSONObject.quote(url)
            val stageLimit = if (idle) ExtensionManifest.RunAt.DOCUMENT_IDLE else ExtensionManifest.RunAt.DOCUMENT_END

            for (stage in ExtensionManifest.RunAt.entries.takeWhile { it <= stageLimit }) {
                if (stage == ExtensionManifest.RunAt.DOCUMENT_START && !documentStart) continue
                var budget = MAX_INJECTION_CHARS
                for ((ext, policy, manifest, localeMap) in catalog(dir, revision)) {
                    if (onlyExtId != null && ext.id != onlyExtId) continue
                    if (!NxrPermissions.isAuthorizedForUrl(policy, url, session.isPrivate)) continue
                    val hasStorage = "storage" in manifest.permissions || "unlimitedStorage" in manifest.permissions
                    val manifestSummary = JSONObject()
                        .put("manifest_version", manifest.manifestVersion)
                        .put("name", ext.name)
                        .put("version", manifest.version)
                        .put("description", ext.description)
                        .put("permissions", JSONArray(manifest.permissions))
                        .put("host_permissions", JSONArray(manifest.hostPermissions))
                        .put("rulesets", JSONArray(manifest.dnrRulesets.filter { it.enabled }.map { it.id }))
                    manifest.contentScripts.forEachIndexed { index, script ->
                        if (script.runAt != stage || !script.matcher.matches(url)) return@forEachIndexed
                        if (budget <= 0 || session.documentGeneration() != generation) return@forEachIndexed
                        val marker = "${ext.id}:${stage.name}:$index"
                        val marks = injectedStages[sessionKey]?.takeIf { it.first == generation }?.second
                        val cssPaths = script.css.takeUnless { marks?.contains("$marker:css") == true }.orEmpty()
                        val jsPaths = script.js.takeUnless { marks?.contains("$marker:js") == true }.orEmpty()
                        val sources = mutableMapOf<String, String>()
                        for (path in (cssPaths + jsPaths).distinct()) {
                            val text = NxrPackageInstaller.readPackagedText(dir, ext.id, path) ?: continue
                            budget -= text.length
                            if (budget < 0) {
                                recordError(ext.id, "content_scripts", "Límite de contenido por documento superado.")
                                return@forEachIndexed
                            }
                            sources[path] = text
                        }
                        if (sources.isEmpty()) return@forEachIndexed
                        val resourceBase = NxrWebResources.baseUrl(ext.id)
                        val css = cssPaths.mapNotNull { path ->
                            sources[path]?.let { buildCssInjectionScript(ext.id, path, NxrWebResources.rewriteCss(it, ext.id, resourceBase)) }
                        }
                        val js = jsPaths.mapNotNull { path -> sources[path]?.let { path to it } }
                        val grant = if (js.isNotEmpty()) issueGrant(sessionKey, ext.id, url, generation, session.isPrivate, hasStorage) else null
                        val bundle = grant?.let {
                            val nonce = actionNonces.compute(sessionKey to ext.id) { _, previous ->
                                previous?.takeIf { it.first == generation } ?: (generation to nextSecretHex(16))
                            }!!.second
                            buildJsBundleScript(shim, ext.id, it.token, nonce, manifestSummary, localeMap, js, resourceBase)
                        }
                        main.post {
                            if (session.documentGeneration() != generation || session.currentLocationUrl() != url ||
                                revision != NxrPackageInstaller.catalogRevision.get()
                            ) {
                                grant?.let { grants.remove(it.token) }
                                return@post
                            }
                            val styles = css.takeIf {
                                it.isNotEmpty() && markStageInjected(sessionKey, generation, "$marker:css")
                            }.orEmpty()
                            val runJs = bundle != null && markStageInjected(sessionKey, generation, "$marker:js")
                            if (!runJs && grant != null) grants.remove(grant.token)
                            val payloads = if (runJs) styles + requireNotNull(bundle) else styles
                            if (payloads.isNotEmpty() && manifest.webAccessibleResources.isNotEmpty()) {
                                NxrWebResources.ensureServed(session.profile, dir, ext.id, session.isPrivate)
                            }
                            for (payload in payloads) {
                                session.evaluateInMainFrame("if (location.href === new URL($expectedUrl).href) {\n$payload\n}") {}
                            }
                            if (payloads.isNotEmpty()) recordInjection(ext.id, if (session.isPrivate) "[privada]" else host)
                        }
                    }
                }
            }
        }
    }

    /** Construye el script seguro que inyecta CSS de una extensión mediante `textContent`. */
    internal fun buildCssInjectionScript(extId: String, cssPath: String, cssText: String): String {
        val key = JSONObject.quote("$extId:$cssPath")
        val owner = JSONObject.quote(extId)
        val content = JSONObject.quote(cssText)
        return """
            (function(){
              try {
                var key = $key;
                for (var style of document.querySelectorAll('style[data-nxr-css]')) {
                  if (style.getAttribute('data-nxr-css') === key) return;
                }
                var el = document.createElement('style');
                el.setAttribute('data-nxr-css', key);
                el.setAttribute('data-nxr-extension', $owner);
                el.textContent = $content;
                (document.head || document.documentElement).appendChild(el);
              } catch (_) {}
            })();
        """.trimIndent()
    }

    /**
     * Envuelve los content scripts de una extensión en un cierre con `chrome`/`browser`
     * acotado al token efímero de capacidad. Nunca escribe tokens ni tablas en `window`.
     *
     * Todos los archivos `js` de una misma entrada `content_scripts` comparten el mismo ámbito
     * léxico (igual que Chromium), y no se fuerza `'use strict'` sobre código de terceros
     * para evitar fallos en bundles MV2/MV3 minificados.
     * Las acciones del usuario se despachan mediante un `CustomEvent` con [actionNonce] independiente
     * del token de capacidad.
     */
    internal fun buildJsBundleScript(
        shim: String,
        extId: String,
        token: String,
        actionNonce: String,
        manifestSummary: JSONObject,
        localeMap: JSONObject,
        scripts: List<Pair<String, String>>,
        resourceBase: String? = null
    ): String {
        val sb = StringBuilder()
        sb.append("(function(){\n")
        sb.append("var __scope = (function(){\n'use strict';\n")
        sb.append(shim).append("\n")
        sb.append("return createNxrScope({")
            .append("extId:").append(JSONObject.quote(extId))
            .append(",token:").append(JSONObject.quote(token))
        if (resourceBase != null) sb.append(",baseUrl:").append(JSONObject.quote(resourceBase))
        sb.append(",manifest:").append(manifestSummary.toString())
            .append(",messages:").append(localeMap.toString())
            .append("});\n})();\n")
        // Canal de acciones independiente del token de capacidad (cero propiedades en window).
        sb.append("if(typeof window!=='undefined'&&typeof window.addEventListener==='function'){")
            .append("window.addEventListener(").append(JSONObject.quote("nxr-act:$actionNonce"))
            .append(",function(ev){try{if(ev&&ev.detail)__scope.dispatchIncoming(ev.detail);}catch(_){}});}\n")
        val bundleLabel = scripts.joinToString(",") { it.first }.take(120).ifBlank { "content_scripts" }
        sb.append("(function(chrome,browser){\ntry{\n")
        for ((index, pair) in scripts.withIndex()) {
            if (index > 0) sb.append("\n;\n")
            sb.append(pair.second).append("\n")
        }
        sb.append("}catch(__nxrErr){__scope.reportError(")
            .append(JSONObject.quote(bundleLabel))
            .append(",__nxrErr);}\n")
            .append("})(__scope.chrome,__scope.browser);\n")
        sb.append("})();")
        return sb.toString()
    }

    private fun buildLocaleJson(rootDir: File, extId: String, manifest: ExtensionManifest): JSONObject {
        val out = JSONObject()
        val localeTag = Locale.getDefault().toLanguageTag()
        val messages = ExtensionMessages.load("", manifest.defaultLocale, localeTag) { folder ->
            NxrPackageInstaller.readPackagedText(rootDir, extId, "_locales/$folder/messages.json")
        }
        // Extraer claves si hay un messages.json localizado para chrome.i18n.getMessage.
        val candidates = listOfNotNull(
            localeTag.replace('-', '_'),
            localeTag.substringBefore('-'),
            manifest.defaultLocale
        ).distinct()
        for (folder in candidates) {
            val raw = NxrPackageInstaller.readPackagedText(rootDir, extId, "_locales/$folder/messages.json") ?: continue
            runCatching {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!out.has(k)) {
                        val localized = messages.localize("__MSG_${k}__")
                        if (localized.isNotBlank()) out.put(k, localized)
                    }
                }
            }
        }
        return out
    }

    // --- Mensajes entrantes desde el canal de página (PageChannel) ---

    data class MessageReply(val result: Any? = null, val error: String? = null)

    private fun checkRateLimit(sessionKey: Int, extId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val win = rateWindows.getOrPut(sessionKey to extId) { RateWindow() }
        synchronized(win) {
            while (win.timestamps.isNotEmpty() && nowMs - win.timestamps.first() > RATE_WINDOW_MS) {
                win.timestamps.removeFirst()
            }
            if (win.timestamps.size >= MAX_CALLS_PER_WINDOW) return false
            win.timestamps.addLast(nowMs)
            return true
        }
    }

    /**
     * Valida y ejecuta un mensaje `nxr_storage`, `nxr_message`, `nxr_reply` o `nxr_error`.
     * Requiere marco principal, token de capacidad efímero válido para `(sessionKey, extId, originHost, docGen)`,
     * límite de tamaño y tasa, autorización vigente de origen y permiso `"storage"` cuando aplica.
     *
     * Con [done], un `runtime.sendMessage` con la hoja de la extensión abierta devuelve [PENDING]
     * y la respuesta de la hoja llega después por [done].
     */
    fun onPageMessage(
        sessionKey: Int,
        docGen: Long,
        isPrivate: Boolean,
        origin: String,
        isMainFrame: Boolean,
        kind: String,
        payload: JSONObject?,
        done: ((MessageReply) -> Unit)? = null
    ): MessageReply {
        if (!isMainFrame || payload == null) return MessageReply(error = "Contexto no autorizado.")
        if (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            return MessageReply(error = "Carga útil NXR demasiado grande.")
        }
        val token = payload.optString("token")
        if (token.isEmpty()) return MessageReply(error = "Token NXR no válido.")
        val grant = grants[token] ?: return MessageReply(error = "Token NXR no válido o revocado.")

        val extId = payload.optString("extId").takeIf { it.isNotBlank() }
            ?: return MessageReply(error = "Extensión no especificada.")
        val originHost = NxrPermissions.extractHost(origin)
        if (grant.sessionKey != sessionKey ||
            grant.docGen != docGen ||
            grant.extId != extId ||
            grant.isPrivate != isPrivate ||
            grant.originHost != originHost
        ) {
            return MessageReply(error = "Capacidad NXR no coincide con el contexto actual.")
        }

        val dir = rootDir ?: return MessageReply(error = "NXR no inicializado.")
        val extDir = NxrPackageInstaller.extensionDir(dir, extId)
        if (!extDir.isDirectory) return MessageReply(error = "Extensión no instalada.")
        val policy = NxrPermissions.readPolicy(extDir)
        if (!NxrPermissions.isAuthorizedForUrl(policy, origin, isPrivate)) {
            grants.remove(token)
            return MessageReply(error = "Sin permiso para este origen.")
        }
        if (!checkRateLimit(sessionKey, extId)) {
            recordError(extId, "rate_limit", "Demasiadas llamadas NXR en ${RATE_WINDOW_MS / 1000} s.")
            return MessageReply(error = "Límite de frecuencia NXR excedido.")
        }

        return when (kind) {
            "nxr_storage" -> {
                if (!grant.hasStoragePermission) {
                    recordError(extId, "storage.local", "Permiso 'storage' no declarado en manifest.json.")
                    return MessageReply(error = "La extensión no declara el permiso 'storage'.")
                }
                val reply = handleStorage(extId, grant.originHost, payload)
                notifyPanelStorage(extId, grant.originHost, payload, reply)
                reply
            }
            "nxr_error" -> {
                recordError(extId, payload.optString("source", "script"), payload.optString("message", "Error"))
                MessageReply(result = true)
            }
            "nxr_reply" -> completeReply(payload, responder = "tab:$sessionKey", extId = extId)
            "nxr_message" -> {
                val msg = payload.opt("message")
                // La hoja abierta de la extensión (popup/opciones) es el único receptor posible.
                val receiver = panelReceivers[extId]
                if (receiver != null && done != null && payload.optString("port").isEmpty()) {
                    val sender = JSONObject().put("id", extId).put("frameId", 0)
                        .put("url", origin).put("origin", originOf(origin))
                    tabInfoForSession(sessionKey)?.let { sender.put("tab", it) }
                    val replyId = registerReply(extId, "panel:$extId", receivers = 1, done = done)
                    val envelope = JSONObject().put("__nxrEnvelope", 1).put("message", msg ?: JSONObject.NULL)
                        .put("replyId", replyId).put("sender", sender)
                    receiver.evaluate(panelDispatchScript(receiver.nonce, envelope))
                    return PENDING
                }
                // Sin service worker de fondo: como Chrome sin receptor (y queda en el diagnóstico).
                val type = (msg as? JSONObject)?.optString("type").orEmpty()
                    .ifEmpty { (msg as? JSONObject)?.optString("action").orEmpty() }
                recordError(
                    extId,
                    "runtime.sendMessage",
                    if (type.isNotEmpty()) "Mensaje «${type.take(60)}» sin receptor (sin service worker de fondo en Cefrium)."
                    else "Mensaje sin receptor (sin service worker de fondo en Cefrium)."
                )
                MessageReply(error = NO_RECEIVER)
            }
            else -> MessageReply(error = "Operación NXR desconocida.")
        }
    }

    private fun originOf(url: String): String {
        val scheme = url.substringBefore("://", "")
        if (scheme.isEmpty()) return ""
        val rest = url.substringAfter("://")
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        return "$scheme://" + if (end >= 0) rest.substring(0, end) else rest
    }

    /** Pestaña de Nexo de [sessionKey] al estilo `tabs.Tab` (id = sesión), o null. */
    private fun tabInfoForSession(sessionKey: Int): JSONObject? = runCatching {
        val tab = TabManager.allTabs().firstOrNull {
            (it.session as? CefriumEngineSession)?.sessionUid?.toInt() == sessionKey
        } ?: return null
        tabJson(tab, sessionKey, includeUrl = true)
    }.getOrNull()

    /** Pestaña activa (sin pestañas, p. ej. en pruebas JVM, null). */
    private fun activeTabOrNull(): com.nexo.browser.BrowserTab? = runCatching { TabManager.activeTab() }.getOrNull()

    private fun tabJson(tab: com.nexo.browser.BrowserTab, tabId: Int, includeUrl: Boolean): JSONObject {
        val active = TabManager.activeTab()?.id == tab.id
        return JSONObject()
            .put("id", tabId)
            .put("index", TabManager.allTabs().indexOf(tab).coerceAtLeast(0))
            .put("windowId", 1)
            .put("active", active)
            .put("highlighted", active)
            .put("selected", active)
            .put("pinned", tab.pinned)
            .put("incognito", tab.isPrivate)
            .put("discarded", tab.session == null)
            .put("autoDiscardable", true)
            .put("audible", false)
            .put("mutedInfo", JSONObject().put("muted", false))
            .put("groupId", -1)
            .put("status", if (tab.isLoading) "loading" else "complete")
            .apply {
                if (includeUrl) {
                    put("url", tab.url)
                    put("title", tab.title)
                }
            }
    }

    /** Registra una respuesta pendiente que deben dar [receivers] destinatarios de [responder]. */
    private fun registerReply(extId: String, responder: String, receivers: Int, done: (MessageReply) -> Unit): String {
        val id = nextSecretHex(16)
        val pending = PendingReply(extId, responder, receivers.coerceAtLeast(1), done)
        pendingReplies[id] = pending
        val timeout = Runnable {
            // Chrome tampoco responde a quien deja el canal abierto sin contestar: cerrarlo sin respuesta.
            settleReply(id, pending, MessageReply(result = JSONObject()))
        }
        pending.timeout = timeout
        replyScheduler.postDelayed(timeout, REPLY_TIMEOUT_MS)
        return id
    }

    private fun settleReply(id: String, pending: PendingReply, reply: MessageReply) {
        if (!pending.settled.compareAndSet(false, true)) return
        pendingReplies.remove(id, pending)
        pending.timeout?.let { replyScheduler.cancel(it) }
        replyScheduler.post { runCatching { pending.done(reply) } }
    }

    /** `nxr_reply` de [responder]: la respuesta de un oyente `onMessage`, o que ninguno respondió. */
    private fun completeReply(payload: JSONObject, responder: String, extId: String): MessageReply {
        val id = payload.optString("replyId")
        val pending = pendingReplies[id]
        if (id.isEmpty() || pending == null || pending.extId != extId || pending.responder != responder) {
            return MessageReply(error = "Respuesta NXR no esperada.")
        }
        if (payload.optBoolean("none", false)) {
            val finished = synchronized(pending) {
                if (payload.optBoolean("listener", false)) pending.sawListener = true
                pending.remaining -= 1
                pending.remaining <= 0
            }
            if (finished) {
                // Hubo oyente pero no respondió: Chrome entrega `undefined`; sin oyente, error de conexión.
                settleReply(id, pending, if (pending.sawListener) MessageReply(result = JSONObject()) else MessageReply(error = NO_RECEIVER))
            }
        } else {
            settleReply(id, pending, MessageReply(result = JSONObject().put("response", payload.opt("response") ?: JSONObject.NULL)))
        }
        return MessageReply(result = true)
    }

    private fun panelDispatchScript(nonce: String, envelope: JSONObject): String {
        val eventName = JSONObject.quote("nxr-panel:$nonce")
        return "(function(){try{window.dispatchEvent(new CustomEvent($eventName,{detail:$envelope}));}catch(_){}})();"
    }

    /** La hoja abierta de [extId] se entera de los cambios de almacenamiento de sus content scripts. */
    private fun notifyPanelStorage(extId: String, originHost: String, payload: JSONObject, reply: MessageReply) {
        val receiver = panelReceivers[extId] ?: return
        val changes = (reply.result as? JSONObject)?.optJSONObject("changes")?.takeIf { it.length() > 0 } ?: return
        val tab = activeTabOrNull() ?: return
        if (NxrPermissions.extractHost(tab.url) != originHost) return
        val envelope = JSONObject().put("__nxrEnvelope", 1).put(
            "storage",
            JSONObject().put("area", payload.optString("area", NxrStorage.AREA_LOCAL)).put("changes", changes)
        )
        replyScheduler.post { receiver.evaluate(panelDispatchScript(receiver.nonce, envelope)) }
    }

    /** Registra la hoja abierta de [extId] como receptor de `runtime.sendMessage` de sus content scripts. */
    internal fun registerPanelReceiver(extId: String, receiver: PanelReceiver) {
        panelReceivers[extId] = receiver
    }

    internal fun unregisterPanelReceiver(extId: String, panelToken: String) {
        panelReceivers.computeIfPresent(extId) { _, current -> current.takeUnless { it.panelToken == panelToken } }
        pendingReplies.entries.filter { it.value.responder == "panel:$extId" }.forEach { (id, pending) ->
            settleReply(id, pending, MessageReply(error = NO_RECEIVER))
        }
    }

    /** Emite un token efímero para la interfaz HTML (`popup`/`options`) de [extId] en [NxrExtensionPanel]. */
    internal fun issuePanelToken(extId: String): String {
        val token = nextSecretHex(32)
        panelTokens[token] = extId
        return token
    }

    internal fun revokePanelToken(token: String) {
        panelTokens.remove(token)
    }

    /** Construye el script `document_start` que expone `chrome`/`browser` dentro de [NxrExtensionPanel]. */
    internal fun buildExtensionUiBootScript(
        context: Context,
        extId: String,
        panelToken: String,
        baseUrl: String,
        incomingNonce: String? = null
    ): String? {
        initialize(context)
        val dir = rootDir ?: return null
        val shim = shimSource ?: return null
        val ext = NxrPackageInstaller.listInstalled(dir).firstOrNull { it.id == extId } ?: return null
        val manifest = NxrPackageInstaller.readManifest(dir, extId) ?: return null
        val localeMap = buildLocaleJson(dir, extId, manifest)
        val manifestSummary = JSONObject()
            .put("manifest_version", manifest.manifestVersion)
            .put("name", ext.name)
            .put("version", manifest.version)
            .put("description", ext.description)
            .put("permissions", org.json.JSONArray(manifest.permissions.sorted()))
            .put("host_permissions", org.json.JSONArray(NxrPermissions.requestedHostPatterns(manifest)))
            .put("rulesets", org.json.JSONArray(manifest.dnrRulesets.filter { it.enabled }.map { it.id }))
        return buildString {
            append("(function(){\n'use strict';\n")
            append(shim).append("\n")
            append("var __scope = createNxrScope({")
                .append("extId:").append(JSONObject.quote(extId))
                .append(",token:").append(JSONObject.quote(panelToken))
                .append(",baseUrl:").append(JSONObject.quote(baseUrl))
                .append(",panel:true")
                .append(",manifest:").append(manifestSummary.toString())
                .append(",messages:").append(localeMap.toString())
                .append("});\n")
            append("window.chrome = __scope.chrome; window.browser = __scope.browser;\n")
            if (incomingNonce != null) {
                // Mensajes de sus content scripts (runtime.sendMessage) y cambios de almacenamiento.
                append("window.addEventListener(").append(JSONObject.quote("nxr-panel:$incomingNonce"))
                    .append(",function(ev){try{if(ev&&ev.detail)__scope.dispatchIncoming(ev.detail);}catch(_){}});\n")
            }
            append("})();")
        }
    }

    /**
     * Maneja los mensajes de [NxrExtensionPanel]: `nxr_storage`, `nxr_message`, `nxr_error`,
     * `nxr_tabs`, `nxr_tab_message`, `nxr_reply`, `nxr_open` y `nxr_close`. Con [done], un
     * `tabs.sendMessage` devuelve [PENDING] y la respuesta del content script llega por [done].
     */
    internal fun onPanelMessage(
        extId: String,
        panelToken: String,
        kind: String,
        payload: JSONObject?,
        originHost: String? = null,
        ui: PanelUi? = null,
        done: ((MessageReply) -> Unit)? = null
    ): MessageReply {
        if (payload == null) return MessageReply(error = "Carga útil vacía.")
        if (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            return MessageReply(error = "Carga útil NXR demasiado grande.")
        }
        val token = payload.optString("token")
        if (token != panelToken || panelTokens[token] != extId) {
            return MessageReply(error = "Token de panel NXR no válido.")
        }
        val dir = rootDir ?: return MessageReply(error = "NXR no inicializado.")
        val extDir = NxrPackageInstaller.extensionDir(dir, extId)
        if (!extDir.isDirectory) {
            panelTokens.remove(token)
            return MessageReply(error = "Extensión no instalada.")
        }
        val policy = NxrPermissions.readPolicy(extDir)
        if (!policy.enabled) {
            panelTokens.remove(token)
            return MessageReply(error = "Extensión desactivada.")
        }
        if (!checkRateLimit(-1, extId)) {
            recordError(extId, "rate_limit", "Demasiadas llamadas NXR desde el panel.")
            return MessageReply(error = "Límite de frecuencia NXR excedido.")
        }
        val activeHost = originHost ?: runCatching {
            val tab = TabManager.activeTab() ?: return@runCatching null
            if (!NxrPermissions.isAuthorizedForUrl(policy, tab.url, tab.isPrivate)) return@runCatching null
            NxrPermissions.extractHost(tab.url).takeIf { it.isNotEmpty() }
        }.getOrNull()
        return when (kind) {
            "nxr_storage" -> {
                val manifest = NxrPackageInstaller.readManifest(dir, extId)
                val hasStoragePerm = manifest != null &&
                    ("storage" in manifest.permissions || "unlimitedStorage" in manifest.permissions)
                if (!hasStoragePerm) {
                    recordError(extId, "storage.local", "Permiso 'storage' no declarado en manifest.json.")
                    return MessageReply(error = "La extensión no declara el permiso 'storage'.")
                }
                val reply = handleStorage(extId, activeHost, payload)
                // Como en Chrome, los content scripts de la pestaña ven los cambios del popup (storage.onChanged).
                val changes = (reply.result as? JSONObject)?.optJSONObject("changes")
                if (activeHost != null && changes != null && changes.length() > 0) {
                    val envelope = JSONObject().put("__nxrEnvelope", 1).put(
                        "storage",
                        JSONObject().put("area", payload.optString("area", NxrStorage.AREA_LOCAL)).put("changes", changes)
                    )
                    main.post { dispatchMessageToActiveTab(extId, envelope) }
                }
                reply
            }
            "nxr_error" -> {
                recordError(extId, payload.optString("source", "panel"), payload.optString("message", "Error"))
                MessageReply(result = true)
            }
            "nxr_message" -> {
                val msg = payload.opt("message")
                val delivered = dispatchMessageToActiveTab(extId, msg)
                MessageReply(result = JSONObject().put("ok", true).put("nxr", true).put("delivered", delivered))
            }
            "nxr_reply" -> completeReply(payload, responder = "panel:$extId", extId = extId)
            "nxr_tabs" -> panelTabs(extId, policy, payload)
            "nxr_tab_message" -> {
                if (done == null) return MessageReply(error = NO_RECEIVER)
                sendToActiveTab(extId, policy, payload.optInt("tabId", -1), payload.opt("message"), done)
            }
            "nxr_open" -> panelOpen(extId, payload, ui)
            "nxr_close" -> {
                ui?.let { main.post { it.close() } }
                MessageReply(result = true)
            }
            else -> MessageReply(error = "Operación NXR desconocida.")
        }
    }

    /** `tabs.query` del panel: la pestaña activa (con URL y título si la extensión puede verla). */
    private fun panelTabs(extId: String, policy: NxrPermissions.Policy, payload: JSONObject): MessageReply {
        val tab = activeTabOrNull()
        val session = tab?.session as? CefriumEngineSession
        if (tab == null || session == null || (tab.isPrivate && !policy.allowInPrivate)) {
            return MessageReply(result = org.json.JSONArray())
        }
        val tabId = session.sessionUid.toInt()
        if (payload.optString("op") == "reload") {
            if (!NxrPermissions.isAuthorizedForUrl(policy, tab.url, tab.isPrivate)) {
                return MessageReply(error = "Sin permiso para recargar esta pestaña.")
            }
            main.post { TabManager.reload() }
            return MessageReply(result = true)
        }
        // Abrir el popup concede activeTab en Chrome; con permiso de host o `tabs` también se ve la URL.
        val manifest = rootDir?.let { NxrPackageInstaller.readManifest(it, extId) }
        val canSeeUrl = NxrPermissions.isAuthorizedForUrl(policy, tab.url, tab.isPrivate) ||
            (manifest != null && ("activeTab" in manifest.permissions || "tabs" in manifest.permissions) && NxrPermissions.isWebHttpUrl(tab.url))
        val info = tabJson(tab, tabId, includeUrl = canSeeUrl)
        val query = payload.optJSONObject("query") ?: JSONObject()
        if (!tabMatchesQuery(info, query, tab.url)) return MessageReply(result = org.json.JSONArray())
        return MessageReply(result = org.json.JSONArray().put(info))
    }

    /** Filtros de `tabs.query` que afectan a la única pestaña que el panel puede ver. */
    internal fun tabMatchesQuery(info: JSONObject, query: JSONObject, url: String): Boolean {
        for (flag in listOf("active", "highlighted", "pinned", "audible", "discarded")) {
            if (query.has(flag) && query.optBoolean(flag) != info.optBoolean(flag)) return false
        }
        if (query.has("currentWindow") && !query.optBoolean("currentWindow")) return false
        if (query.has("lastFocusedWindow") && !query.optBoolean("lastFocusedWindow")) return false
        if (query.has("incognito") && query.optBoolean("incognito") != info.optBoolean("incognito")) return false
        if (query.has("status") && query.optString("status") != info.optString("status")) return false
        if (query.has("windowId") && query.optInt("windowId") !in setOf(1, -2)) return false
        val patterns = when (val raw = query.opt("url")) {
            is String -> listOf(raw)
            is org.json.JSONArray -> (0 until raw.length()).map { raw.optString(it) }
            else -> emptyList()
        }
        if (patterns.isNotEmpty()) {
            if (!info.has("url")) return false
            if (patterns.none { com.nexo.browser.extensions.MatchPattern.parse(it)?.matches(url) == true }) return false
        }
        return true
    }

    /** `tabs.sendMessage` del panel a la pestaña activa, con la respuesta de su `onMessage`. */
    private fun sendToActiveTab(
        extId: String,
        policy: NxrPermissions.Policy,
        tabId: Int,
        message: Any?,
        done: (MessageReply) -> Unit
    ): MessageReply {
        val tab = activeTabOrNull() ?: return MessageReply(error = NO_RECEIVER)
        val session = tab.session as? CefriumEngineSession ?: return MessageReply(error = NO_RECEIVER)
        val sessionKey = session.sessionUid.toInt()
        if (tabId != sessionKey) return MessageReply(error = "No tab with id: $tabId.")
        if (!NxrPermissions.isAuthorizedForUrl(policy, tab.url, tab.isPrivate)) return MessageReply(error = NO_RECEIVER)
        // Cada entrada `content_scripts` con JS es un oyente posible: esperar la respuesta de todas.
        val generation = session.documentGeneration()
        val receivers = injectedStages[sessionKey]?.takeIf { it.first == generation }?.second?.let { marks ->
            synchronized(marks) { marks.count { it.startsWith("$extId:") && it.endsWith(":js") } }
        } ?: 0
        if (receivers == 0) return MessageReply(error = NO_RECEIVER)
        val replyId = registerReply(extId, "tab:$sessionKey", receivers, done)
        val envelope = JSONObject().put("__nxrEnvelope", 1)
            .put("message", message ?: JSONObject.NULL)
            .put("replyId", replyId)
            .put("sender", JSONObject().put("id", extId))
        if (!dispatchMessageToActiveTab(extId, envelope)) {
            pendingReplies[replyId]?.let { settleReply(replyId, it, MessageReply(error = NO_RECEIVER)) }
        }
        return PENDING
    }

    /** `tabs.create`/`tabs.update`/`openOptionsPage` desde el panel. */
    private fun panelOpen(extId: String, payload: JSONObject, ui: PanelUi?): MessageReply {
        if (payload.optBoolean("options")) {
            val opened = ui?.openOptions() == true
            return if (opened) MessageReply(result = true) else MessageReply(error = "La extensión no tiene página de opciones.")
        }
        val raw = payload.optString("url").trim()
        if (raw.isEmpty()) return MessageReply(error = "Falta la URL.")
        val path = extensionPagePath(extId, raw)
        if (path == null && NxrPermissions.isWebHttpUrl(raw)) {
            val replace = payload.optBoolean("replace")
            main.post {
                ui?.close()
                val active = TabManager.activeTab()
                if (replace) TabManager.navigate(raw)
                else TabManager.createTab(raw, isPrivate = active?.isPrivate == true && active.burnerId == null)
            }
            return MessageReply(result = JSONObject().put("id", -1).put("url", raw).put("active", true))
        }
        // Página propia de la extensión (`options.html`, `chrome.runtime.getURL(...)`): en el mismo panel.
        val clean = path ?: return MessageReply(error = "URL no permitida desde una extensión.")
        val opened = ui?.openPage(clean) == true
        return if (opened) MessageReply(result = JSONObject().put("id", -1).put("active", true)) else MessageReply(error = "No se pudo abrir $clean.")
    }

    /**
     * Ruta dentro del paquete si [raw] señala una página de la propia extensión: relativa,
     * `chrome-extension://…/ruta` o la URL sintética de Nexo (`https://….nexo.invalid/<id>/ruta`).
     */
    internal fun extensionPagePath(extId: String, raw: String): String? {
        val marker = "/${NxrStorage.sanitizeId(extId)}/"
        val candidate = when {
            raw.startsWith("chrome-extension://", ignoreCase = true) || raw.startsWith("moz-extension://", ignoreCase = true) ->
                raw.substringAfter("://").substringAfter('/', "")
            NxrPermissions.isWebHttpUrl(raw) -> {
                if (!NxrPermissions.extractHost(raw).endsWith(".nexo.invalid") || !raw.contains(marker)) return null
                raw.substringAfter(marker)
            }
            raw.contains(':') && raw.substringBefore(':').matches(Regex("[A-Za-z][A-Za-z0-9+.-]*")) -> return null
            else -> raw
        }
        return ExtensionManifest.normalizePath(candidate)
    }

    private fun handleStorage(extId: String, originHost: String?, payload: JSONObject): MessageReply {
        val store = storage ?: return MessageReply(error = "Almacenamiento NXR no inicializado.")
        return runCatching {
            val area = payload.optString("area", NxrStorage.AREA_LOCAL).ifEmpty { NxrStorage.AREA_LOCAL }
            NxrStorage.checkArea(area)
            when (payload.optString("op")) {
                "get" -> MessageReply(result = store.get(extId, payload.opt("keys"), originHost, area))
                "set" -> {
                    val values = payload.optJSONObject("values")
                        ?: return MessageReply(error = "Se esperaba un objeto en storage.$area.set.")
                    MessageReply(result = JSONObject().put("changes", store.set(extId, values, originHost, area)))
                }
                "remove" -> MessageReply(result = JSONObject().put("changes", store.remove(extId, payload.opt("keys"), originHost, area)))
                "clear" -> MessageReply(result = JSONObject().put("changes", store.clear(extId, originHost, area)))
                else -> MessageReply(error = "Operación de almacenamiento no válida.")
            }
        }.getOrElse { err ->
            recordError(extId, "storage", err.message ?: "Error de almacenamiento")
            MessageReply(error = err.message ?: "Error de almacenamiento")
        }
    }

    /** Reenvía un mensaje JSON desde el popup/opciones de [extId] a sus content scripts en la pestaña activa. */
    fun dispatchMessageToActiveTab(extId: String, message: Any?): Boolean {
        val tab = TabManager.activeTab() ?: return false
        val session = tab.session as? CefriumEngineSession ?: return false
        val policy = policyFor(extId)
        if (!NxrPermissions.isAuthorizedForUrl(policy, tab.url, tab.isPrivate)) return false
        val sessionKey = session.sessionUid.toInt()
        val docGen = session.documentGeneration()
        val slot = actionNonces[sessionKey to extId] ?: return false
        if (slot.first != docGen) return false
        val eventName = JSONObject.quote("nxr-act:${slot.second}")
        val detailJson = when (message) {
            is JSONObject -> message.toString()
            is org.json.JSONArray -> message.toString()
            is String -> JSONObject.quote(message)
            is Number, is Boolean -> message.toString()
            null, JSONObject.NULL -> "null"
            else -> JSONObject().put("type", "NXR_MESSAGE").toString()
        }
        val script = "(function(){try{window.dispatchEvent(new CustomEvent($eventName,{detail:$detailJson}));}catch(_){}})();"
        session.evaluateInMainFrame(script) {}
        return true
    }

    /** Envía un evento de acción al content script de [extId] en la pestaña activa mediante `CustomEvent` efímero. */
    fun dispatchActionToActiveTab(extId: String): Boolean {
        val tab = TabManager.activeTab() ?: return false
        return dispatchMessageToActiveTab(
            extId,
            JSONObject()
                .put("type", "NXR_ACTION_CLICKED")
                .put("url", tab.url)
                .put("title", tab.title)
        )
    }

    /** Hoja nativa de gestión y diagnóstico para una extensión instalada en NXR. */
    fun showExtensionSheet(
        activity: Activity,
        extId: String,
        onCheckUpdate: (() -> Unit)? = null,
        onChanged: () -> Unit = {}
    ) {
        val dir = rootDirectory(activity)
        val ext = NxrPackageInstaller.listInstalled(dir).firstOrNull { it.id == extId } ?: return
        val manifest = NxrPackageInstaller.readManifest(dir, ext.id)
        val policy = NxrPermissions.readPolicy(NxrPackageInstaller.extensionDir(dir, ext.id))
        val state = lifecycleState(ext.id, activity)
        val stats = runtimeStats(ext.id)
        val activeTab = TabManager.activeTab()
        val activeHost = activeTab?.url?.takeIf { NxrPermissions.isWebHttpUrl(it) }?.let { NxrPermissions.extractHost(it) }
        lateinit var sheet: Dialog
        val body = NexoUi.column(activity)

        // Estado real del ciclo de vida + firma criptográfica
        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, NexoUi.dp(activity, 8f))
        }
        val dnrRules = DnrBridge.ruleCount(ext.id)
        val stateTone = when (state) {
            ExtensionCompatibility.LifecycleState.RUNNING -> NexoUi.Tone.SUCCESS
            ExtensionCompatibility.LifecycleState.ENABLED -> NexoUi.Tone.INFO
            ExtensionCompatibility.LifecycleState.INSTALLED -> NexoUi.Tone.NEUTRAL
            ExtensionCompatibility.LifecycleState.DOWNLOADED -> NexoUi.Tone.WARNING
        }
        statusRow.addView(NexoUi.statusPill(activity, "Estado: ${state.label}", stateTone))
        statusRow.addView(
            NexoUi.statusPill(
                activity,
                if (ext.signatureVerified) "Firma CRX verificada" else "Sin firma CRX",
                if (ext.signatureVerified) NexoUi.Tone.SUCCESS else NexoUi.Tone.WARNING
            ),
            LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = NexoUi.dp(activity, 8f) }
        )
        body.addView(statusRow)
        if (dnrRules > 0) body.addView(NexoUi.note(activity, "Reglas DNR estáticas cargadas: $dnrRules"))

        if (stats != null && stats.injectionCount > 0L) {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
            body.addView(NexoUi.note(
                activity,
                "Ejecuciones reales en esta sesión: ${stats.injectionCount} · Último sitio: ${stats.lastHost} (${fmt.format(Date(stats.lastInjectedAtMs))})"
            ))
        } else if (policy.enabled && manifest?.contentScripts?.isNotEmpty() == true) {
            body.addView(NexoUi.note(
                activity,
                "Habilitada y lista: se inyectará automáticamente al abrir o recargar páginas coincidentes."
            ))
        }

        // Interfaces HTML reales de la extensión (popup y opciones en visor Cefrium aislado)
        val popupPage = manifest?.action?.popup
        val optionsPage = manifest?.optionsPage
        if (!popupPage.isNullOrBlank()) {
            body.addView(NexoUi.button(activity, "Abrir interfaz de ${ext.name}", primary = true) {
                sheet.dismiss()
                if (!NxrExtensionPanel.show(activity, ext.id, ext.name, popupPage)) {
                    Toastish.show(activity, "No se pudo abrir la interfaz HTML de ${ext.name}.")
                }
            }, NexoUi.buttonParams(activity, 6f))
        }
        if (!optionsPage.isNullOrBlank()) {
            body.addView(NexoUi.button(activity, "Abrir opciones de la extensión", primary = popupPage.isNullOrBlank()) {
                sheet.dismiss()
                if (!NxrExtensionPanel.show(activity, ext.id, "${ext.name} · Opciones", optionsPage)) {
                    Toastish.show(activity, "No se pudo abrir la página de opciones.")
                }
            }, NexoUi.buttonParams(activity, 6f))
        }

        body.addView(NexoUi.switchRow(
            activity,
            "Extensión activa",
            "Ejecuta sus content scripts autorizados al cargar páginas coincidentes.",
            policy.enabled
        ) { enabled ->
            setEnabled(activity, ext.id, enabled)
            if (enabled) injectActiveTabIfMatching(ext.id)
            onChanged()
        })

        body.addView(NexoUi.switchRow(
            activity,
            "Permitir en pestañas privadas",
            "Desactivado por defecto para proteger tu privacidad.",
            policy.allowInPrivate
        ) { allow ->
            setAllowInPrivate(activity, ext.id, allow)
            onChanged()
        })

        if (activeTab != null && !activeHost.isNullOrEmpty()) {
            val allowedHere = NxrPermissions.isAuthorizedForUrl(policy, activeTab.url, activeTab.isPrivate)
            body.addView(NexoUi.switchRow(
                activity,
                "Permitir en $activeHost",
                if (allowedHere) "Autorizada en este sitio." else "Bloqueada o sin permiso en este sitio.",
                allowedHere
            ) { allow ->
                setHostAllowed(activity, ext.id, activeHost, allow)
                if (allow) injectActiveTabIfMatching(ext.id)
                onChanged()
            })

            if (allowedHere) {
                body.addView(NexoUi.button(activity, "Ejecutar acción en esta pestaña", primary = popupPage.isNullOrBlank() && optionsPage.isNullOrBlank()) {
                    val sent = dispatchActionToActiveTab(ext.id)
                    sheet.dismiss()
                    Toastish.show(activity, if (sent) "Acción enviada a ${ext.name}." else "Recarga la pestaña para inicializar la extensión.")
                }, NexoUi.buttonParams(activity, 8f))
            }
        }

        // Procedencia y verificación criptográfica
        body.addView(NexoUi.section(activity, "Origen y verificación"))
        val provenance = buildString {
            appendLine("Fuente: ${ext.sourceInfo().originLabel()} · Formato: ${ext.sourceType} · Manifest V${ext.manifestVersion} · v${ext.version}")
            if (!ext.developer.isNullOrBlank()) appendLine("Desarrollador: ${ext.developer}")
            appendLine("ID: ${ext.id}")
            if (!ext.publicKeySha256.isNullOrBlank()) {
                append("Clave pública SHA-256: ${ext.publicKeySha256.take(16)}…${ext.publicKeySha256.takeLast(8)}")
            } else {
                append("Clave pública: paquete sin firma CRX (continuidad no aplicable).")
            }
        }.trim()
        body.addView(NexoUi.note(activity, provenance))

        // Permisos y alcance real (matriz de compatibilidad sobre Cefrium 0.23.0)
        body.addView(NexoUi.section(activity, "Permisos y compatibilidad (Cefrium 0.23.0)"))
        val info = buildString {
            if (ext.hostPermissions.isNotEmpty()) {
                appendLine("Sitios solicitados: ${ext.hostPermissions.take(6).joinToString(", ")}")
            }
            if (ext.permissions.isNotEmpty()) {
                appendLine("Permisos declarados: ${ext.permissions.joinToString(", ")}")
            }
            if (ext.limitedApis.isNotEmpty()) {
                appendLine("Con límites: ${ext.limitedApis.entries.joinToString("; ") { "${it.key} (${it.value})" }}")
            }
            if (ext.unsupportedApis.isNotEmpty()) {
                append("No soportado en Cefrium: ${ext.unsupportedApis.joinToString(", ")}")
            }
        }.trim().ifBlank { "Sin permisos privilegiados ni APIs restringidas." }
        body.addView(NexoUi.note(activity, info))

        if (onCheckUpdate != null) {
            body.addView(NexoUi.button(activity, "Buscar actualización", primary = false) {
                sheet.dismiss()
                onCheckUpdate()
            }, NexoUi.buttonParams(activity, 8f))
        }

        // Registro de errores recientes
        val logs = diagnostics(ext.id)
        body.addView(NexoUi.section(activity, "Registro de diagnóstico (${logs.size})"))
        if (logs.isEmpty()) {
            body.addView(NexoUi.note(activity, "Sin errores registrados en esta sesión."))
        } else {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
            val text = logs.takeLast(6).joinToString("\n") { entry ->
                "[${fmt.format(Date(entry.timestampMs))}] ${entry.source}: ${entry.message}"
            }
            body.addView(NexoUi.note(activity, text))
        }

        val usedKb = (storage?.byteSize(ext.id) ?: 0L) / 1024L
        body.addView(NexoUi.note(activity, "Almacenamiento aislado: $usedKb KB / ${NxrStorage.MAX_STORAGE_BYTES / 1024} KB"))

        body.addView(NexoUi.button(activity, "Desinstalar extensión", danger = true) {
            lateinit var confirmSheet: Dialog
            val confirmBody = NexoUi.column(activity)
            confirmBody.addView(NexoUi.note(activity, "Se borrarán sus archivos extraídos, permisos y todo su almacenamiento aislado en Nexo."))
            confirmBody.addView(NexoUi.button(activity, "Sí, desinstalar", danger = true) {
                uninstall(activity, ext.id)
                confirmSheet.dismiss()
                sheet.dismiss()
                onChanged()
                Toastish.show(activity, "${ext.name} desinstalada.")
            }, NexoUi.buttonParams(activity, 10f))
            confirmBody.addView(NexoUi.button(activity, "Cancelar", primary = false) {
                confirmSheet.dismiss()
            }, NexoUi.buttonParams(activity, 6f))
            confirmSheet = NexoSheets.show(
                activity,
                NexoSheets.column(activity, NexoSheets.header(activity, "¿Desinstalar ${ext.name}?", "Esta acción no se puede deshacer"), confirmBody)
            )
        }, NexoUi.buttonParams(activity, 12f))

        sheet = NexoSheets.show(
            activity,
            NexoSheets.column(activity, NexoSheets.header(activity, ext.name, ext.description.ifBlank { "Extensión NXR" }), body)
        )
    }
}
