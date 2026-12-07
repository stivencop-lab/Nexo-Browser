package com.nexo.browser

import android.app.Activity
import android.content.Context
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.FrameMetrics
import org.json.JSONArray
import com.nexo.browser.engine.EngineSession

/**
 * Mediciones de rendimiento en el propio teléfono, para comparar versiones
 * con las mismas páginas y condiciones (Ajustes › Avanzado). Guarda las
 * últimas 50 muestras de cada tipo; nada sale del teléfono.
 *  - arranque: inicio del proceso → primer fotograma de Nexo (ms)
 *  - carga: inicio → fin de carga de cada página (ms)
 *  - memoria: montón Java + nativo del proceso principal al terminar una carga (MB)
 *  - fluidez: % de fotogramas de más de 17 ms en ventanas de 120 fotogramas
 */
object PerfLog {
    private const val FILE = "nexo_perf"
    private const val MAX = 50
    val KINDS = listOf("arranque" to "ms", "carga" to "ms", "memoria" to "MB", "fluidez" to "% lentos")

    private val pageStarts = java.util.WeakHashMap<EngineSession, Long>()
    private val frameListeners = java.util.WeakHashMap<Activity, android.view.Window.OnFrameMetricsAvailableListener>()
    private val pending = java.util.concurrent.ConcurrentHashMap<String, MutableList<Double>>()
    private val flushScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var startupRecorded = false
    private val frameThread by lazy { HandlerThread("NexoFrames").apply { start() } }
    private val io by lazy { java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "NexoPerfIo").apply { isDaemon = true } } }

    fun record(context: Context, kind: String, value: Double) {
        if (!value.isFinite()) return
        val app = context.applicationContext
        val list = pending.computeIfAbsent(kind) { java.util.Collections.synchronizedList(ArrayList(16)) }
        synchronized(list) {
            list.add(value)
            if (list.size > MAX) list.removeAt(0)
        }
        if (flushScheduled.compareAndSet(false, true)) {
            io.schedule({ flushNow(app) }, 15L, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun flushNow(app: Context) {
        flushScheduled.set(false)
        val snapshot = HashMap<String, List<Double>>()
        for ((kind, list) in pending) {
            val drained = synchronized(list) {
                if (list.isEmpty()) emptyList() else ArrayList(list).also { list.clear() }
            }
            if (drained.isNotEmpty()) snapshot[kind] = drained
        }
        if (snapshot.isEmpty()) return
        runCatching {
            val prefs = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            for ((kind, additions) in snapshot) {
                val arr = runCatching { JSONArray(prefs.getString(kind, "[]")) }.getOrDefault(JSONArray())
                for (v in additions) arr.put(v)
                while (arr.length() > MAX) arr.remove(0)
                editor.putString(kind, arr.toString())
            }
            editor.apply()
        }
    }

    fun values(context: Context, kind: String): List<Double> {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(kind, "[]")
        val list = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        val out = (0 until list.length()).map { list.optDouble(it) }.filter { !it.isNaN() }.toMutableList()
        pending[kind]?.let { buf -> synchronized(buf) { out.addAll(buf) } }
        return if (out.size > MAX) out.takeLast(MAX) else out
    }

    fun clear(context: Context) {
        pending.clear()
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** Mediana y p95 de una lista (puro, probado en la JVM). */
    fun summary(values: List<Double>): Pair<Double, Double>? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        fun at(q: Double) = sorted[((sorted.size - 1) * q).toInt().coerceIn(0, sorted.size - 1)]
        return at(0.5) to at(0.95)
    }

    fun report(context: Context): String = buildString {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
        append("Nexo ").append(version).append(" · ").append(android.os.Build.MODEL)
            .append(" · Android ").append(android.os.Build.VERSION.RELEASE).append('\n')
        for ((kind, unit) in KINDS) {
            val values = values(context, kind)
            val stats = summary(values)
            append(kind).append(": ")
            if (stats == null) append("sin datos\n")
            else append("n=").append(values.size).append(" · mediana ").append("%.1f".format(stats.first))
                .append(" · p95 ").append("%.1f".format(stats.second)).append(' ').append(unit).append('\n')
        }
        append("motor: ").append(com.nexo.browser.engine.cefrium.EngineDiagnostics.countersSummary())
    }.trimEnd()

    /** Arranque hasta el primer fotograma y fluidez continua de la ventana principal. */
    fun attach(activity: Activity) {
        detach(activity)
        val decor = activity.window.decorView
        if (!startupRecorded) {
            decor.viewTreeObserver.addOnDrawListener(object : android.view.ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    if (startupRecorded) return
                    startupRecorded = true
                    val ms = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
                    decor.post { runCatching { decor.viewTreeObserver.removeOnDrawListener(this) } }
                    record(activity, "arranque", ms.toDouble())
                }
            })
        }
        var frames = 0
        var slow = 0
        val app = activity.applicationContext
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000.0
            frames++
            if (total > 17.0) slow++
            if (frames >= 120) {
                record(app, "fluidez", slow * 100.0 / frames)
                frames = 0; slow = 0
            }
        }
        runCatching {
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(frameThread.looper))
            synchronized(frameListeners) { frameListeners[activity] = listener }
        }
    }

    /** Retira el observador de fotogramas al destruir la Activity para evitar fugas. */
    fun detach(activity: Activity) {
        val listener = synchronized(frameListeners) { frameListeners.remove(activity) } ?: return
        runCatching { activity.window.removeOnFrameMetricsAvailableListener(listener) }
        val app = activity.applicationContext
        io.execute { flushNow(app) }
    }

    fun onPageStart(session: EngineSession) { pageStarts[session] = SystemClock.elapsedRealtime() }

    fun onPageStop(context: Context, session: EngineSession, success: Boolean) {
        val start = pageStarts.remove(session) ?: return
        if (!success) return
        record(context, "carga", (SystemClock.elapsedRealtime() - start).toDouble())
        val runtime = Runtime.getRuntime()
        val mb = ((runtime.totalMemory() - runtime.freeMemory()) + Debug.getNativeHeapAllocatedSize()) / (1024.0 * 1024.0)
        record(context, "memoria", mb)
    }
}
