package com.nexo.browser

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import com.nexo.browser.engine.EngineSession
import com.nexo.browser.engine.cefrium.CefriumEngineSession
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Traducción completa de páginas en el DOM con detección automática de idioma,
 * priorización del texto visible y restauración instantánea sin recargar.
 *
 * - Extracción de segmentos mediante retorno directo de `evaluateJavaScript` (sin exponer
 *   tokens por `cefriumQuery`).
 * - Aislamiento por generación de documento (`docGen`) y cancelación inmediata de llamadas
 *   OkHttp activas si la pestaña navega, recarga, restaura o se cierra.
 * - Aplicación progresiva por lotes para reducir latencia percibida en páginas largas.
 * - Cero envíos automáticos ni persistencia de dominios en pestañas privadas, Burner o proxy/Tor.
 */
object TranslatorManager {
    private const val SCRIPT_ASSET = "nexo/page-translator.js"
    private const val MAX_BATCH_ITEMS = 24
    private const val MAX_BATCH_CHARS = 4000
    private const val MAX_SEGMENTS = 400
    private const val EXTRACT_TIMEOUT_MS = 2500L
    private const val MAX_RESPONSE_BYTES = 512 * 1024
    private val QUICK_TARGETS = listOf("es", "en", "pt", "fr", "de", "it", "ja", "zh")

    /** Fase visible de la píldora superior de traducción para una sesión. */
    enum class Phase { IDLE, OFFERING, TRANSLATING, TRANSLATED, ERROR }

    data class PageState(
        val phase: Phase = Phase.IDLE,
        val sourceLang: String? = null,
        val targetLang: String = "es",
        val host: String? = null,
        val errorMessage: String? = null,
        val dismissed: Boolean = false
    )

    interface Listener {
        fun onTranslationStateChanged(session: EngineSession)
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private fun worker(name: String, queued: Int) = ThreadPoolExecutor(
        1, 1, 15, TimeUnit.SECONDS, ArrayBlockingQueue(queued),
        { task -> Thread(task, name).apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    private val pages by lazy { worker("NexoPageTranslation", 2) }
    private val selections by lazy { worker("NexoSelectionTranslation", 2) }
    private val translatorDns = object : Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> {
            val clean = hostname.lowercase().trim('[', ']')
            return if (clean == "localhost" || clean == "127.0.0.1" || clean == "::1") {
                Dns.SYSTEM.lookup(hostname)
            } else {
                NativeImagePolicy.publicDns(Dns.SYSTEM).lookup(hostname)
            }
        }
    }
    private val http by lazy {
        com.nexo.browser.NexoHttp.newBuilder()
            .dns(translatorDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private fun readBounded(body: ResponseBody?): String {
        val stream = body?.byteStream() ?: return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_RESPONSE_BYTES) return ""
                out.write(buf, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    @Volatile private var scriptSource: String? = null
    private val translatedTargets = WeakHashMap<EngineSession, String>()
    private val pageStates = WeakHashMap<EngineSession, PageState>()
    private val activeJobs = ConcurrentHashMap<EngineSession, ActiveTranslation>()
    @Volatile private var listener: Listener? = null

    private val DETECT_LANG_SCRIPT = """
        (function(){
          try {
            var doc = document;
            var root = doc.documentElement;
            var lang = root ? String(root.getAttribute('lang') || root.lang || '').trim() : '';
            if (!lang && doc.querySelector) {
              var m = doc.querySelector('meta[http-equiv="content-language" i],meta[name="language" i],meta[property="og:locale" i]');
              if (m) lang = String(m.getAttribute('content') || '').split(',')[0].trim();
            }
            var skip = {SCRIPT:1,STYLE:1,NOSCRIPT:1,CODE:1,PRE:1,KBD:1,SAMP:1,VAR:1,TEXTAREA:1,INPUT:1,SELECT:1,OPTION:1,BUTTON:1,SVG:1,MATH:1,CANVAS:1,VIDEO:1,AUDIO:1};
            var chunks = [], chars = 0, limit = 550;
            function add(raw) {
              if (!raw || chars >= limit) return;
              var clean = String(raw).replace(/\s+/g, ' ').trim();
              if (clean.length < 3 || /^[\d\s.,:;!?/%+\-–—()[\]{}]+$/.test(clean)) return;
              var s = clean.slice(0, limit - chars);
              chunks.push(s);
              chars += s.length + 1;
            }
            if (doc.title) add(doc.title);
            var body = doc.body || root;
            if (body && chars < limit) {
              var stack = [body], visited = 0;
              while (stack.length && chars < limit && visited < 1200) {
                var n = stack.pop();
                visited++;
                if (n.nodeType === 1) {
                  if (skip[String(n.tagName || '').toUpperCase()]) continue;
                  if (n.getAttribute && n.getAttribute('translate') === 'no') continue;
                  if (n.classList && n.classList.contains('notranslate')) continue;
                  var kids = n.childNodes || [];
                  for (var i = kids.length - 1; i >= 0; i--) stack.push(kids[i]);
                } else if (n.nodeType === 3) {
                  add(n.nodeValue);
                }
              }
            }
            return JSON.stringify({ htmlLang: lang, sample: chunks.join(' ').trim() });
          } catch (_) {
            return null;
          }
        })();
    """.trimIndent()

    internal class ActiveTranslation(
        val docGen: Long,
        val targetLang: String,
        timeoutMs: Long = 70_000,
        val sourceLang: String? = null
    ) {
        private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        @Volatile private var worker: ThreadPoolExecutor? = null
        @Volatile private var task: FutureTask<Unit>? = null
        var extractionTimeout: Runnable? = null

        fun remainingMillis(): Long = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())

        fun submit(executor: ThreadPoolExecutor, work: () -> Unit): Boolean {
            val pending = FutureTask { work() }
            worker = executor
            task = pending
            if (cancelled.get()) return false
            return try {
                executor.execute(pending)
                if (cancelled.get()) executor.remove(pending)
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        }
        private val cancelled = AtomicBoolean(false)
        @Volatile private var call: Call? = null

        val isCancelled: Boolean get() = cancelled.get()

        fun attach(activeCall: Call) {
            call = activeCall
            val remaining = remainingMillis()
            if (cancelled.get() || remaining <= 0) activeCall.cancel()
            else activeCall.timeout().timeout(remaining.coerceAtMost(25_000), TimeUnit.MILLISECONDS)
        }

        fun cancel() {
            cancelled.set(true)
            extractionTimeout?.let { main.removeCallbacks(it) }
            extractionTimeout = null
            call?.cancel()
            task?.let {
                it.cancel(true)
                worker?.remove(it)
            }
        }
    }

    data class TextSegment(val id: Int, val text: String)

    internal data class ExtractionPayload(
        val segments: List<TextSegment>,
        val totalEligible: Int,
        val truncated: Boolean,
        val generation: Int
    )

    fun attach(value: Listener?) {
        listener = value
    }

    fun detach(target: Listener) {
        if (listener === target) listener = null
    }

    fun initialize(context: Context) {
        if (scriptSource == null) {
            scriptSource = runCatching {
                context.applicationContext.assets.open(SCRIPT_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull()
        }
    }

    fun isTranslated(session: EngineSession?): Boolean =
        session != null && synchronized(translatedTargets) { translatedTargets.containsKey(session) }

    fun stateOf(session: EngineSession?): PageState =
        if (session == null) PageState()
        else synchronized(pageStates) { pageStates[session] ?: PageState() }

    fun dismissBanner(session: EngineSession?) {
        if (session == null) return
        val updated = synchronized(pageStates) {
            val cur = pageStates[session] ?: return
            val next = cur.copy(dismissed = true)
            pageStates[session] = next
            next
        }
        if (updated.dismissed) notifyStateChanged(session)
    }

    private fun updateState(session: EngineSession, next: PageState) {
        val changed = synchronized(pageStates) {
            val prev = pageStates[session]
            if (prev == next) false else {
                if (next.phase == Phase.IDLE && !next.dismissed && next.sourceLang == null) {
                    pageStates.remove(session)
                } else {
                    pageStates[session] = next
                }
                true
            }
        }
        if (changed) notifyStateChanged(session)
    }

    private fun notifyStateChanged(session: EngineSession) {
        val currentListener = listener ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            currentListener.onTranslationStateChanged(session)
        } else {
            main.post { listener?.onTranslationStateChanged(session) }
        }
    }

    fun forget(session: EngineSession) {
        activeJobs.remove(session)?.cancel()
        synchronized(translatedTargets) { translatedTargets.remove(session) }
        val hadState = synchronized(pageStates) { pageStates.remove(session) != null }
        if (hadState) notifyStateChanged(session)
    }

    internal fun diagnosticsSummary(): String {
        val translatedCount = synchronized(translatedTargets) { translatedTargets.size }
        val activeCount = activeJobs.size
        return "sesiones traducidas=$translatedCount, traducciones activas=$activeCount"
    }

    internal fun parseExtraction(raw: String?): ExtractionPayload? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
        val json = runCatching {
            when (val parsed = JSONTokener(trimmed).nextValue()) {
                is JSONObject -> parsed
                is String -> {
                    val inner = parsed.trim()
                    if (inner.startsWith("{")) JSONObject(inner) else null
                }
                else -> null
            }
        }.getOrNull() ?: return null

        val arr = json.optJSONArray("segments")
        val segments = mutableListOf<TextSegment>()
        if (arr != null) {
            for (i in 0 until minOf(arr.length(), MAX_SEGMENTS)) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optInt("i", -1)
                val text = item.optString("t").trim()
                if (id >= 0 && text.isNotEmpty()) segments += TextSegment(id, text)
            }
        }
        val totalEligible = json.optInt("totalEligible", segments.size).coerceAtLeast(segments.size)
        val truncated = json.optBoolean("truncated", totalEligible > segments.size)
        val generation = json.optInt("generation", 0)
        return ExtractionPayload(segments, totalEligible, truncated, generation)
    }

    private fun parseLanguageSample(raw: String?): Pair<String, String>? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
        val json = runCatching {
            when (val parsed = JSONTokener(trimmed).nextValue()) {
                is JSONObject -> parsed
                is String -> {
                    val inner = parsed.trim()
                    if (inner.startsWith("{")) JSONObject(inner) else null
                }
                else -> null
            }
        }.getOrNull() ?: return null
        return json.optString("htmlLang") to json.optString("sample")
    }

    /** Divide segmentos en lotes respetando cantidad y caracteres máximos. Puro: probado en la JVM. */
    fun chunkSegments(
        segments: List<TextSegment>,
        maxItems: Int = MAX_BATCH_ITEMS,
        maxChars: Int = MAX_BATCH_CHARS
    ): List<List<TextSegment>> {
        if (segments.isEmpty()) return emptyList()
        val batches = mutableListOf<List<TextSegment>>()
        var current = mutableListOf<TextSegment>()
        var chars = 0
        for (seg in segments) {
            val clean = seg.text.replace('\n', ' ').trim()
            if (clean.isEmpty()) continue
            if (current.isNotEmpty() && (current.size >= maxItems || chars + clean.length > maxChars)) {
                batches += current
                current = mutableListOf()
                chars = 0
            }
            current += TextSegment(seg.id, clean)
            chars += clean.length
        }
        if (current.isNotEmpty()) batches += current
        return batches
    }

    /**
     * Idioma de destino para páginas y selecciones: prioriza «Idioma de traducción» de Ajustes
     * (`translator_target`) y cae al idioma de subtítulos o del sistema si no es válido.
     */
    fun resolveTargetLanguage(context: Context): String {
        val pagePref = BrowserPrefs.translatorTarget(context).trim()
        if (pagePref.isNotEmpty() && CaptionProtocol.TARGET_LANGUAGES.any { it.code == pagePref }) return pagePref
        val captionPref = BrowserPrefs.captionTranslateTo(context).trim()
        if (captionPref.isNotEmpty() && CaptionProtocol.TARGET_LANGUAGES.any { it.code == captionPref }) return captionPref
        val sys = Locale.getDefault().language.lowercase()
        return if (CaptionProtocol.TARGET_LANGUAGES.any { it.code == sys }) sys else "es"
    }

    /**
     * Inspecciona localmente el idioma de una página recién cargada (sin red) y decide
     * si mostrar la píldora flotante de traducción o traducir automáticamente si el sitio
     * tiene la regla «Traducir siempre». Nunca se ejecuta en pestañas privadas, Burner o proxy.
     */
    fun inspectSession(
        context: Context,
        session: EngineSession,
        url: String,
        isPrivate: Boolean,
        hasProxy: Boolean
    ) {
        if (isPrivate || hasProxy || BrowserPrefs.isNexoHome(url) || !UrlSafety.isWebUrl(url)) {
            updateState(session, PageState())
            return
        }
        val cefSession = session as? CefriumEngineSession ?: return
        val host = PageLanguageDetector.normalizeHost(url) ?: return
        if (isTranslated(session) || activeJobs.containsKey(session)) return
        val appContext = context.applicationContext
        val autoPrompt = BrowserPrefs.translatorAutoPrompt(appContext)
        val alwaysHost = BrowserPrefs.isTranslatorAlwaysHost(appContext, host)
        if (!autoPrompt && !alwaysHost) {
            updateState(session, PageState())
            return
        }
        val docGen = cefSession.documentGeneration()
        cefSession.evaluateJsonInMainFrame(DETECT_LANG_SCRIPT) { raw ->
            main.post {
                if (cefSession.documentGeneration() != docGen) return@post
                if (isTranslated(session) || activeJobs.containsKey(session)) return@post
                val (htmlLang, sample) = parseLanguageSample(raw) ?: run {
                    updateState(session, PageState())
                    return@post
                }
                val detected = PageLanguageDetector.detect(htmlLang, sample)
                val target = resolveTargetLanguage(appContext)
                if (detected == null || CaptionProtocol.sameLanguage(detected.language, target)) {
                    updateState(session, PageState())
                    return@post
                }
                if (BrowserPrefs.isTranslatorAlwaysHost(appContext, host)) {
                    translateSession(
                        appContext = appContext,
                        session = cefSession,
                        url = url,
                        isPrivate = false,
                        hasProxy = false,
                        targetOverride = target,
                        sourceLang = detected.language
                    ) { _, _ -> }
                    return@post
                }
                val existing = stateOf(session)
                val offer = PageLanguageDetector.shouldOffer(
                    detectedLang = detected.language,
                    targetLang = target,
                    host = host,
                    autoPromptEnabled = BrowserPrefs.translatorAutoPrompt(appContext),
                    neverHosts = BrowserPrefs.translatorNeverHosts(appContext),
                    neverLangs = BrowserPrefs.translatorNeverLanguages(appContext),
                    dismissedSession = existing.dismissed && existing.host == host
                )
                if (offer) {
                    updateState(
                        session,
                        PageState(
                            phase = Phase.OFFERING,
                            sourceLang = detected.language,
                            targetLang = target,
                            host = host,
                            dismissed = false
                        )
                    )
                } else {
                    updateState(session, PageState())
                }
            }
        }
    }

    /** Traduce la página activa in-situ o restaura el texto original si ya está traducida. */
    fun translateActive(context: Context, callback: (Boolean, String) -> Unit) {
        translateActive(context, targetOverride = null, sourceLang = null, callback = callback)
    }

    /**
     * Traduce la página activa a [targetOverride] (o al idioma configurado) usando [sourceLang]
     * cuando se conoce. Si ya está traducida al mismo destino, restaura el original; si cambia
     * de idioma destino, restaura y retraduce de forma transparente.
     */
    fun translateActive(
        context: Context,
        targetOverride: String? = null,
        sourceLang: String? = null,
        callback: (Boolean, String) -> Unit
    ) {
        val tab = TabManager.activeTab()
        val session = tab?.session as? CefriumEngineSession
        if (tab == null || session == null || BrowserPrefs.isNexoHome(tab.url)) {
            callback(false, "Abre una página web para traducirla.")
            return
        }
        val currentTarget = synchronized(translatedTargets) { translatedTargets[session] }
        if (currentTarget != null) {
            if (targetOverride == null || CaptionProtocol.sameLanguage(currentTarget, targetOverride)) {
                restoreActive(context, callback)
                return
            }
            // Cambio de idioma destino sobre una página ya traducida: restaurar antes de retraducir.
            val knownSource = sourceLang ?: stateOf(session).sourceLang
            restoreSession(session, keepOffering = false) {
                translateSession(
                    appContext = context.applicationContext,
                    session = session,
                    url = tab.url,
                    isPrivate = tab.isPrivate,
                    hasProxy = tab.networkProfile?.let { it.type != "direct" } == true,
                    targetOverride = targetOverride,
                    sourceLang = knownSource,
                    callback = callback
                )
            }
            return
        }
        val knownSource = sourceLang ?: stateOf(session).sourceLang
        translateSession(
            appContext = context.applicationContext,
            session = session,
            url = tab.url,
            isPrivate = tab.isPrivate,
            hasProxy = tab.networkProfile?.let { it.type != "direct" } == true,
            targetOverride = targetOverride,
            sourceLang = knownSource,
            callback = callback
        )
    }

    private fun translateSession(
        appContext: Context,
        session: CefriumEngineSession,
        url: String,
        isPrivate: Boolean,
        hasProxy: Boolean,
        targetOverride: String?,
        sourceLang: String?,
        callback: (Boolean, String) -> Unit
    ) {
        if (hasProxy) {
            callback(false, "La traducción en la nube está desactivada en pestañas con proxy o Tor para proteger tu ruta.")
            return
        }
        if (isPrivate) {
            callback(false, "La traducción en la nube está desactivada en pestañas privadas para no enviar contenido externo.")
            return
        }
        initialize(appContext)
        val sourceScript = scriptSource
        if (sourceScript == null) {
            callback(false, "No se pudo cargar el módulo de traducción.")
            return
        }
        val target = targetOverride?.takeIf { it.isNotBlank() } ?: resolveTargetLanguage(appContext)
        val host = PageLanguageDetector.normalizeHost(url)
        val docGen = session.documentGeneration()
        val job = ActiveTranslation(docGen = docGen, targetLang = target, sourceLang = sourceLang)
        activeJobs.put(session, job)?.cancel()
        updateState(
            session,
            PageState(
                phase = Phase.TRANSLATING,
                sourceLang = sourceLang,
                targetLang = target,
                host = host,
                dismissed = false
            )
        )

        val extractScript = """
            (function(){
              try {
                $sourceScript
                if (!window.__nexoPageTranslator && typeof window.__nexoCreatePageTranslator === 'function') {
                  window.__nexoPageTranslator = window.__nexoCreatePageTranslator(document, window);
                }
                if (!window.__nexoPageTranslator) return null;
                var meta = typeof window.__nexoPageTranslator.extractSegmentsWithMeta === 'function'
                  ? window.__nexoPageTranslator.extractSegmentsWithMeta()
                  : { segments: window.__nexoPageTranslator.extractSegments(), totalEligible: 0, truncated: false, generation: 0 };
                return JSON.stringify(meta);
              } catch (_) {
                return null;
              }
            })();
        """.trimIndent()

        val settled = AtomicBoolean(false)
        val timeout = Runnable {
            if (settled.compareAndSet(false, true)) {
                activeJobs.remove(session, job)
                job.cancel()
                val msg = "Tiempo agotado al leer el contenido de la página."
                updateState(session, PageState(Phase.ERROR, sourceLang, target, host, errorMessage = msg))
                callback(false, msg)
            }
        }
        job.extractionTimeout = timeout
        main.postDelayed(timeout, EXTRACT_TIMEOUT_MS)

        session.evaluateJsonInMainFrame(extractScript) { raw ->
            main.post {
                if (!settled.compareAndSet(false, true)) return@post
                main.removeCallbacks(timeout)
                job.extractionTimeout = null
                if (job.isCancelled || session.documentGeneration() != job.docGen) {
                    activeJobs.remove(session, job)
                    return@post
                }
                val extracted = parseExtraction(raw)
                if (extracted == null || extracted.segments.isEmpty()) {
                    activeJobs.remove(session, job)
                    val msg = "No se encontró texto traducible en esta página."
                    updateState(session, PageState(Phase.IDLE, sourceLang, target, host))
                    callback(false, msg)
                    return@post
                }
                runProgressiveTranslation(appContext, session, host, job, extracted, callback)
            }
        }
    }

    /** Restaura el contenido original de los nodos traducidos sin recargar la página. */
    fun restoreActive(@Suppress("UNUSED_PARAMETER") context: Context, callback: (Boolean, String) -> Unit) {
        val session = TabManager.activeTab()?.session as? CefriumEngineSession
        if (session == null) {
            callback(false, "No hay ninguna pestaña activa.")
            return
        }
        restoreSession(session, keepOffering = true) {
            callback(true, "Idioma original restaurado sin recargar.")
        }
    }

    private fun restoreSession(session: CefriumEngineSession, keepOffering: Boolean, onDone: () -> Unit) {
        val prev = stateOf(session)
        activeJobs.remove(session)?.cancel()
        synchronized(translatedTargets) { translatedTargets.remove(session) }
        val next = if (keepOffering && prev.sourceLang != null && !CaptionProtocol.sameLanguage(prev.sourceLang, prev.targetLang)) {
            PageState(Phase.OFFERING, prev.sourceLang, prev.targetLang, prev.host, dismissed = false)
        } else {
            PageState(Phase.IDLE, prev.sourceLang, prev.targetLang, prev.host)
        }
        updateState(session, next)
        session.evaluateInMainFrame(
            "(function(){try{if(window.__nexoPageTranslator)window.__nexoPageTranslator.restore();}catch(_){}})();"
        ) {
            onDone()
        }
    }

    private fun runProgressiveTranslation(
        appContext: Context,
        session: CefriumEngineSession,
        host: String?,
        job: ActiveTranslation,
        extracted: ExtractionPayload,
        callback: (Boolean, String) -> Unit
    ) {
        val batches = chunkSegments(extracted.segments)
        val jsGen = extracted.generation
        val accepted = job.submit(pages) {
            var appliedSegments = 0
            var failures = 0
            for (batch in batches) {
                if (job.isCancelled || session.documentGeneration() != job.docGen) {
                    activeJobs.remove(session, job)
                    return@submit
                }
                if (job.remainingMillis() <= 0) {
                    failures += batches.size
                    break
                }
                val lines = batch.map { it.text }
                val translated = translateBatch(appContext, lines, job.targetLang, job, job.sourceLang)
                if (job.isCancelled || session.documentGeneration() != job.docGen) {
                    activeJobs.remove(session, job)
                    return@submit
                }
                if (translated != null && translated.size == batch.size) {
                    val batchJson = JSONArray()
                    batch.forEachIndexed { idx, seg ->
                        batchJson.put(JSONObject().put("i", seg.id).put("t", translated[idx]))
                    }
                    val payload = batchJson.toString()
                    val applied = java.util.concurrent.CompletableFuture<Int>()
                    main.post {
                        if (applied.isCancelled || job.isCancelled || session.documentGeneration() != job.docGen) {
                            applied.complete(0)
                            return@post
                        }
                        val script = "(function(){return window.__nexoPageTranslator?.applyTranslations($payload,$jsGen) || 0;})();"
                        session.evaluateJsonInMainFrame(script) { raw ->
                            val count = raw?.toIntOrNull()?.coerceIn(0, extracted.segments.size) ?: 0
                            if (count > 0 && !applied.isCancelled && !job.isCancelled && session.documentGeneration() == job.docGen) {
                                synchronized(translatedTargets) { translatedTargets[session] = job.targetLang }
                            }
                            applied.complete(count)
                        }
                    }
                    val ms = job.remainingMillis().coerceIn(1L, 4000L)
                    appliedSegments += runCatching { applied.get(ms, TimeUnit.MILLISECONDS) }.getOrElse {
                        applied.cancel(false)
                        failures++
                        0
                    }
                } else {
                    failures++
                }
            }
            activeJobs.remove(session, job)
            if (job.isCancelled || session.documentGeneration() != job.docGen) return@submit

            main.post {
                if (job.isCancelled || session.documentGeneration() != job.docGen) return@post
                if (appliedSegments == 0) {
                    val msg = "No se pudo traducir la página. Revisa tu conexión o proveedor."
                    updateState(session, PageState(Phase.ERROR, job.sourceLang, job.targetLang, host, errorMessage = msg))
                    callback(false, msg)
                    return@post
                }
                synchronized(translatedTargets) { translatedTargets[session] = job.targetLang }
                updateState(
                    session,
                    PageState(
                        phase = Phase.TRANSLATED,
                        sourceLang = job.sourceLang,
                        targetLang = job.targetLang,
                        host = host,
                        dismissed = false
                    )
                )
                val label = CaptionProtocol.languageLabel(job.targetLang)
                val omitted = (extracted.totalEligible - extracted.segments.size).coerceAtLeast(0)
                val msg = when {
                    failures > 0 || appliedSegments < extracted.segments.size ->
                        "Página traducida parcialmente a $label ($appliedSegments bloques)."
                    extracted.truncated && omitted > 0 ->
                        "Página traducida a $label ($appliedSegments bloques; $omitted omitidos por límite)."
                    else -> "Página traducida a $label."
                }
                callback(true, msg)
            }
        }
        if (!accepted && activeJobs.remove(session, job)) {
            val msg = "Hay otras traducciones en curso. Intenta de nuevo."
            updateState(session, PageState(Phase.ERROR, job.sourceLang, job.targetLang, host, errorMessage = msg))
            callback(false, msg)
        }
    }

    /**
     * Hoja moderna Nexo UI 9.0 de opciones del traductor: cambio rápido de idioma destino,
     * proveedor (Google / DeepL / Nexo AI) y reglas «Traducir siempre» / «Nunca traducir».
     */
    fun showOptionsSheet(activity: Activity, session: EngineSession?) {
        if (activity.isFinishing || activity.isDestroyed) return
        val tab = TabManager.activeTab()
        val activeSession = session ?: tab?.session
        val state = stateOf(activeSession)
        val isPrivate = tab?.isPrivate == true
        val host = state.host ?: tab?.url?.let { PageLanguageDetector.normalizeHost(it) }
        val sourceLang = state.sourceLang
        var target = resolveTargetLanguage(activity)
        val translated = isTranslated(activeSession)

        lateinit var sheet: Dialog
        val body = NexoUi.column(activity)

        val targetRow = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun applyTarget(code: String) {
            if (code.isBlank()) return
            target = code
            BrowserPrefs.setTranslatorTarget(activity, code)
            sheet.dismiss()
            translateActive(activity, targetOverride = code, sourceLang = sourceLang) { ok, message ->
                activity.runOnUiThread {
                    if (!ok) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                }
            }
        }
        fun renderTargets() {
            targetRow.removeAllViews()
            val codes = (listOf(target) + QUICK_TARGETS).distinct()
            val chips = codes.map { code ->
                NexoUi.chip(activity, CaptionProtocol.languageLabel(code), code == target) { applyTarget(code) }
            } + NexoUi.chip(activity, "Más idiomas…", false) {
                CaptionsUi.pickLanguage(activity, target) { picked ->
                    if (picked.isNotBlank()) applyTarget(picked)
                }
            }
            targetRow.addView(NexoUi.chipRow(activity, chips))
        }

        body.addView(NexoUi.section(activity, "Traducir a"))
        body.addView(targetRow)
        renderTargets()

        val providerRow = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var provider = BrowserPrefs.translationProvider(activity)
        fun renderProviders() {
            providerRow.removeAllViews()
            providerRow.addView(
                NexoUi.chipRow(
                    activity,
                    listOf(
                        BrowserPrefs.TRANSLATE_GOOGLE to "Google",
                        BrowserPrefs.TRANSLATE_DEEPL to "DeepL",
                        BrowserPrefs.TRANSLATE_AI to "Nexo AI"
                    ).map { (value, label) ->
                        NexoUi.chip(activity, label, provider == value) {
                            provider = value
                            BrowserPrefs.setTranslationProvider(activity, value)
                            renderProviders()
                        }
                    }
                )
            )
        }
        body.addView(NexoUi.section(activity, "Motor de traducción"))
        body.addView(providerRow)
        renderProviders()

        if (!isPrivate && !host.isNullOrBlank()) {
            body.addView(NexoUi.section(activity, "Reglas para este sitio"))
            val rulesBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            fun renderRules() {
                rulesBox.removeAllViews()
                val alwaysOn = BrowserPrefs.isTranslatorAlwaysHost(activity, host)
                val neverHostOn = BrowserPrefs.isTranslatorNeverHost(activity, host)
                rulesBox.addView(
                    NexoUi.switchRow(
                        activity,
                        "Traducir siempre $host",
                        "Traduce automáticamente las páginas de este dominio",
                        alwaysOn
                    ) { on ->
                        BrowserPrefs.setTranslatorAlwaysHost(activity, host, on)
                        renderRules()
                        if (on && !isTranslated(activeSession)) {
                            sheet.dismiss()
                            translateActive(activity, targetOverride = target, sourceLang = sourceLang) { _, _ -> }
                        }
                    }
                )
                rulesBox.addView(
                    NexoUi.switchRow(
                        activity,
                        "Nunca traducir $host",
                        "No mostrar el aviso de traducción en este dominio",
                        neverHostOn
                    ) { on ->
                        BrowserPrefs.setTranslatorNeverHost(activity, host, on)
                        renderRules()
                        if (on && activeSession != null) {
                            dismissBanner(activeSession)
                            sheet.dismiss()
                        }
                    }
                )
                if (sourceLang != null) {
                    val srcLabel = CaptionProtocol.languageLabel(sourceLang)
                    val neverLangOn = BrowserPrefs.isTranslatorNeverLanguage(activity, sourceLang)
                    rulesBox.addView(
                        NexoUi.switchRow(
                            activity,
                            "Nunca traducir $srcLabel",
                            "Oculta la sugerencia automática para páginas en $srcLabel",
                            neverLangOn
                        ) { on ->
                            BrowserPrefs.setTranslatorNeverLanguage(activity, sourceLang, on)
                            renderRules()
                            if (on && activeSession != null) {
                                dismissBanner(activeSession)
                                sheet.dismiss()
                            }
                        }
                    )
                }
            }
            renderRules()
            body.addView(rulesBox)
        }

        body.addView(
            NexoUi.switchRow(
                activity,
                "Detectar otros idiomas automáticamente",
                "Muestra una píldora discreta arriba al abrir páginas en otro idioma",
                BrowserPrefs.translatorAutoPrompt(activity)
            ) { on ->
                BrowserPrefs.setTranslatorAutoPrompt(activity, on)
                if (!on && activeSession != null && stateOf(activeSession).phase == Phase.OFFERING) {
                    dismissBanner(activeSession)
                }
            }
        )

        body.addView(
            NexoUi.button(
                activity,
                if (translated) "Restaurar idioma original" else "Traducir página a ${CaptionProtocol.languageLabel(target)}",
                primary = !translated
            ) {
                sheet.dismiss()
                if (translated) {
                    restoreActive(activity) { _, msg ->
                        activity.runOnUiThread { Toastish.show(activity, msg) }
                    }
                } else {
                    translateActive(activity, targetOverride = target, sourceLang = sourceLang) { ok, msg ->
                        activity.runOnUiThread {
                            if (!ok) Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            NexoUi.buttonParams(activity, 12f)
        )

        val subtitle = buildString {
            if (sourceLang != null) {
                append(CaptionProtocol.languageLabel(sourceLang))
                append(" → ")
                append(CaptionProtocol.languageLabel(target))
            } else {
                append("Destino: ")
                append(CaptionProtocol.languageLabel(target))
            }
            if (!host.isNullOrBlank()) {
                append(" · ")
                append(host)
            }
        }
        sheet = NexoSheets.show(activity, NexoSheets.column(activity, NexoSheets.header(activity, "Traductor de páginas", subtitle), body))
    }

    private fun translateBatch(
        context: Context,
        lines: List<String>,
        target: String,
        job: ActiveTranslation,
        source: String? = null
    ): List<String>? {
        val provider = BrowserPrefs.translationProvider(context)
        if (provider == BrowserPrefs.TRANSLATE_DEEPL) {
            val key = BrowserPrefs.deeplKey(context)
            if (key.isNotBlank() && CaptionProtocol.deeplSupports(target)) {
                val res = translateWithDeepL(key, lines, target, job, source)
                if (res != null) return res
            }
        }
        if (!job.isCancelled && provider == BrowserPrefs.TRANSLATE_AI) {
            // «Una API para todo»: la conexión de Nexo AI si está configurada; si no, la propia.
            val conn = com.nexo.browser.ai.AiHub.translation(context)
            if (conn != null) {
                val res = translateWithAi(conn.provider, conn.endpoint, conn.model, conn.key, lines, target, job, source)
                if (res != null) return res
            }
        }
        return if (job.isCancelled) null else translateWithGoogle(lines, target, job, source)
    }

    private const val GOOGLE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    /**
     * Traduce un fragmento seleccionado por el usuario usando el proveedor e idioma destino
     * configurados en Nexo. Devuelve `(textoTraducido, mensajeError)` en el hilo principal.
     */
    private fun translateSnippet(
        context: Context,
        text: String,
        target: String,
        onResult: (translated: String?, error: String?) -> Unit
    ): ActiveTranslation {
        val appContext = context.applicationContext
        val paragraphs = text.split(Regex("""\n+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(text) }
        val job = ActiveTranslation(docGen = 0L, targetLang = target, timeoutMs = 25_000)
        val accepted = job.submit(selections) {
            if (job.isCancelled) return@submit
            val source = CaptionProtocol.inferScriptLanguage(text)
            val translated = translateBatch(appContext, paragraphs, target, job, source)
            main.post {
                if (job.isCancelled) return@post
                if (translated != null && translated.isNotEmpty()) {
                    onResult(translated.joinToString("\n\n"), null)
                } else {
                    onResult(null, "No se pudo traducir la selección. Revisa tu conexión o proveedor.")
                }
            }
        }
        if (!accepted) main.post { onResult(null, "Hay otras selecciones pendientes. Intenta de nuevo.") }
        return job
    }

    /** Hoja rápida Nexo UI 7.0 para traducir texto seleccionado directamente desde Chromium. */
    fun showSelectionSheet(activity: Activity, selectedText: String) {
        val clean = selectedText.trim().take(2000)
        if (clean.isEmpty() || activity.isFinishing || activity.isDestroyed) return
        val target = resolveTargetLanguage(activity)
        val targetLabel = CaptionProtocol.languageLabel(target)
        val p = ThemeManager.palette(activity)
        val dp = { v: Float -> NexoUi.dp(activity, v) }

        val body = NexoUi.column(activity, horizontalDp = NexoUi.Tokens.SHEET_PADDING)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeManager.rounded(activity, NexoSheets.groupFill(p), NexoUi.Tokens.RADIUS_CARD)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            NexoGlass.paperShadow(this, p)
        }
        val origView = android.widget.TextView(activity).apply {
            text = clean
            textSize = 13f
            typeface = NexoUi.regular(activity)
            setTextColor(p.muted)
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.25f)
        }
        val resultView = android.widget.TextView(activity).apply {
            text = "Traduciendo a $targetLabel…"
            textSize = 16f
            typeface = NexoUi.regular(activity)
            setTextColor(p.text)
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.35f)
            setPadding(0, dp(10f), 0, dp(4f))
        }
        card.addView(origView)
        card.addView(NexoUi.divider(activity, 8f))
        card.addView(resultView)
        body.addView(card)

        var translatedResult: String? = null
        lateinit var sheet: Dialog
        val copyBtn = NexoUi.actionRow(activity, R.drawable.ic_menu_copy, "Copiar traducción") {
            val out = translatedResult ?: return@actionRow
            val clipboard = activity.getSystemService(android.content.ClipboardManager::class.java)
            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Traducción", out))
            Toastish.show(activity, "Traducción copiada")
            sheet.dismiss()
        }.apply {
            isEnabled = false
            alpha = 0.45f
        }
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeManager.rounded(activity, NexoSheets.groupFill(p), NexoUi.Tokens.RADIUS_CARD)
            clipToOutline = true
            addView(copyBtn)
        }
        body.addView(actions, LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12f) })

        var pending: ActiveTranslation? = null
        lateinit var retryButton: View
        fun requestTranslation() {
            pending?.cancel()
            retryButton.visibility = View.GONE
            resultView.text = "Traduciendo a $targetLabel…"
            resultView.setTextColor(p.text)
            pending = translateSnippet(activity, clean, target) { translated, error ->
                if (activity.isFinishing || activity.isDestroyed || !sheet.isShowing) return@translateSnippet
                pending = null
                if (translated != null) {
                    translatedResult = translated
                    resultView.text = translated
                    copyBtn.isEnabled = true
                    copyBtn.alpha = 1f
                } else {
                    resultView.text = error ?: "No se pudo traducir la selección."
                    resultView.setTextColor(p.danger)
                    retryButton.visibility = View.VISIBLE
                }
            }
        }
        retryButton = NexoUi.button(activity, "Reintentar", primary = true) { requestTranslation() }
        body.addView(retryButton, NexoUi.buttonParams(activity, 10f))
        sheet = NexoSheets.show(activity, NexoSheets.column(activity, NexoSheets.header(activity, "Traducción ($targetLabel)"), body))
        sheet.setOnDismissListener { pending?.cancel() }
        requestTranslation()
    }

    private fun translateWithGoogle(
        lines: List<String>,
        target: String,
        job: ActiveTranslation,
        source: String? = null,
        depth: Int = 0
    ): List<String>? {
        val aligned = runCatching {
            val body = CaptionProtocol.googleBatchBody(lines, target)
                .toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url(CaptionProtocol.googleBatchUrl(source))
                .header("User-Agent", GOOGLE_UA)
                .header("Accept", "application/json, text/plain, */*")
                .post(body)
                .build()
            val call = http.newCall(req)
            job.attach(call)
            call.execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = readBounded(resp.body)
                CaptionProtocol.parseGoogleLines(raw, lines.size)
                    ?: if (lines.size == 1) CaptionProtocol.parseGoogle(raw)?.let { listOf(it) } else null
            }
        }.getOrNull()
        if (aligned != null || lines.size < 2 || depth >= 2 || job.isCancelled || job.remainingMillis() <= 0) return aligned
        val half = lines.size / 2
        val first = translateWithGoogle(lines.subList(0, half), target, job, source, depth + 1) ?: return null
        val second = translateWithGoogle(lines.subList(half, lines.size), target, job, source, depth + 1) ?: return null
        return first + second
    }

    private fun translateWithDeepL(
        key: String,
        lines: List<String>,
        target: String,
        job: ActiveTranslation,
        source: String? = null
    ): List<String>? = runCatching {
        val body = CaptionProtocol.deeplBatchBody(lines, target, source)
            .toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaType())
        val req = Request.Builder()
            .url(CaptionProtocol.deeplEndpoint(key))
            .header("Authorization", "DeepL-Auth-Key $key")
            .post(body)
            .build()
        val call = http.newCall(req)
        job.attach(call)
        call.execute().use { resp ->
            if (!resp.isSuccessful) return null
            CaptionProtocol.parseDeeplLines(readBounded(resp.body), lines.size)
        }
    }.getOrNull()

    private fun translateWithAi(
        provider: String,
        endpoint: String,
        model: String,
        key: String,
        lines: List<String>,
        target: String,
        job: ActiveTranslation,
        source: String? = null
    ): List<String>? = runCatching {
        val sourceName = CaptionProtocol.normalizeLangCode(source)?.let { CaptionProtocol.LANGUAGE_NAMES[it] }
        val reqSpec = CaptionProtocol.aiRequest(
            provider = provider,
            endpoint = endpoint,
            model = model,
            key = key,
            targetName = CaptionProtocol.LANGUAGE_NAMES[target] ?: target,
            lines = lines,
            context = emptyList(),
            sourceName = sourceName
        )
        if (!CaptionProtocol.isSafeKeyedEndpoint(reqSpec.url)) return null
        val builder = Request.Builder()
            .url(reqSpec.url)
            .post(reqSpec.body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        reqSpec.headers.forEach { (k, v) -> builder.header(k, v) }
        val call = http.newCall(builder.build())
        job.attach(call)
        call.execute().use { resp ->
            if (!resp.isSuccessful) return null
            CaptionProtocol.parseAiLines(readBounded(resp.body), lines.size)
        }
    }.getOrNull()
}
