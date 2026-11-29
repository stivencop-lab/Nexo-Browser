package com.nexo.browser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class HistoryEntry(
    val url: String,
    val title: String,
    val timestamp: Long
)

object HistoryStore {
    private const val FILE = "nexo_history"
    private const val KEY = "entries"
    private const val MAX = 500
    /** Las visitas seguidas se guardan juntas: una escritura cada ~1,5 s como mucho. */
    private const val WRITE_DELAY_MS = 1_500L

    private val io = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "NexoHistory").apply { isDaemon = true }
    }

    /** Contexto con una escritura pendiente (null: el disco ya tiene la caché). Protegido por `this`. */
    private var pendingWrite: Context? = null

    /** Copia en memoria: la página de inicio y cada carga no vuelven a leer el JSON. */
    @Volatile private var cache: List<HistoryEntry>? = null

    /** Cambia con cada modificación: el índice de sugerencias se reconstruye solo entonces. */
    @Volatile var version = 0L
        private set
    @Volatile private var index: Pair<Long, SuggestionIndex>? = null
    private var clearGeneration = 0L

    /** Índice en memoria de las mismas entradas; se reconstruye al cambiar el historial. */
    @Synchronized
    fun index(context: Context): SuggestionIndex {
        val entries = list(context)
        val current = version
        index?.takeIf { it.first == current }?.let { return it.second }
        return SuggestionIndex(entries).also { index = current to it }
    }

    /** Espera a que el historial pendiente quede en disco (transferencia de perfil, migración). */
    fun flush() { io.submit { writePending() }.get() }

    /** Guarda ya lo pendiente sin esperar (al pasar a segundo plano). */
    fun flushSoon() { io.execute { writePending() } }

    /** Lee el historial y prepara el índice de sugerencias fuera del hilo principal (al arrancar). */
    fun prewarm(context: Context) {
        val app = context.applicationContext
        io.execute { runCatching { index(app) } }
    }

    /** Se llama al terminar cada carga: no bloquear el hilo principal. */
    @Synchronized
    fun add(context: Context, rawUrl: String, title: String) {
        val app = context.applicationContext
        val generation = clearGeneration
        io.execute { addNow(app, rawUrl, title, generation) }
    }

    @Synchronized
    private fun addNow(context: Context, rawUrl: String, title: String, generation: Long) {
        if (clearGeneration != generation) return
        // Pages belonging to Nexo/extensions are tools, not browsing history.
        if (!UrlSafety.isWebUrl(rawUrl)) return

        // No guardar en disco tokens OAuth, ids de sesión, firmas, etc.
        val url = UrlSafety.forHistory(rawUrl)

        val items = list(context).toMutableList()
        items.removeAll { it.url == url }
        items.add(0, HistoryEntry(url, title.ifBlank { url }, System.currentTimeMillis()))
        save(context, items.take(MAX))
    }

    fun list(context: Context): List<HistoryEntry> {
        cache?.let { return it }
        return loadLocked(context)
    }

    @Synchronized
    private fun loadLocked(context: Context): List<HistoryEntry> {
        cache?.let { return it }
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY, "[]") ?: "[]"
        return parse(raw).also { cache = it; version++ }
    }

    /**
     * Lee el JSON guardado. Una entrada dañada se omite: antes vaciaba la lista entera y la
     * siguiente visita sobrescribía el historial completo con una sola entrada.
     */
    internal fun parse(raw: String): List<HistoryEntry> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(HistoryEntry(o.optString("url"), o.optString("title"), o.optLong("timestamp")))
            }
        }
            .filter { UrlSafety.isWebUrl(it.url) }
            // Entradas guardadas por versiones anteriores: sin credenciales al leerlas.
            .map { if (UrlSafety.forHistory(it.url) == it.url) it else it.copy(url = UrlSafety.forHistory(it.url)) }
    }

    /** Sustituye el historial completo (al traer los datos de la app anterior). */
    @Synchronized
    fun replaceAll(context: Context, entries: JSONArray): Boolean {
        val items = (0 until entries.length()).mapNotNull { i ->
            // Mismo saneamiento que al navegar: el historial importado no trae credenciales.
            entries.optJSONObject(i)?.let { HistoryEntry(UrlSafety.forHistory(it.optString("url")), it.optString("title"), it.optLong("timestamp")) }
        }.filter { UrlSafety.isWebUrl(it.url) }.distinctBy { it.url }.take(MAX)
        val written = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, JSONArray().apply {
            items.forEach { put(JSONObject().put("url", it.url).put("title", it.title).put("timestamp", it.timestamp)) }
        }.toString()).commit()
        if (written) { cache = items; version++ }
        return written
    }

    @Synchronized
    fun clear(context: Context, onDone: (Boolean) -> Unit = {}) {
        clearGeneration++
        cache = emptyList()
        version++
        val clearedVersion = version
        val app = context.applicationContext
        io.execute {
            val ok = synchronized(this) {
                version != clearedVersion || runCatching {
                    app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                        .edit().putString(KEY, "[]").commit()
                }.getOrDefault(false)
            }
            onDone(ok)
        }
    }

    /** Borra una sola entrada (mantener pulsado en Historial). */
    @Synchronized
    fun remove(context: Context, url: String) {
        val items = list(context).filterNot { it.url == url }
        save(context, items)
    }

    /**
     * Actualiza la copia en memoria y programa la escritura. Antes cada carga de página
     * reescribía el XML completo con `apply()` y Android esperaba esas escrituras en el hilo
     * principal al pausar la app; también se serializaba en el hilo principal al borrar una entrada.
     */
    private fun save(context: Context, items: List<HistoryEntry>) {
        cache = items; version++
        val first = pendingWrite == null
        pendingWrite = context.applicationContext
        if (first) io.schedule(::writePending, WRITE_DELAY_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Hilo de historial: escribe la caché actual si queda algo pendiente. */
    private fun writePending() {
        val (context, items) = synchronized(this) {
            val context = pendingWrite ?: return
            pendingWrite = null
            context to (cache ?: return)
        }
        val arr = JSONArray()
        items.forEach {
            arr.put(JSONObject().apply {
                put("url", it.url)
                put("title", it.title)
                put("timestamp", it.timestamp)
            })
        }
        // Escritura síncrona en este hilo: no deja trabajo pendiente para el hilo principal.
        synchronized(this) {
            // Un borrado o una sustitución completa posterior ya escribió su propia versión.
            if (pendingWrite != null || cache !== items) return
            context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).commit()
        }
    }
}
