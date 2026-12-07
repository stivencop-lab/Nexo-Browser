package com.nexo.browser

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/**
 * Preferencia de intensidad de vidrio (`GlassIntensity`), almacenada en `SharedPreferences`
 * fuera del hilo principal para evitar lecturas en disco durante el arranque (PERF-21).
 * Migra automáticamente cualquier archivo heredado de DataStore (`nexo_glass.preferences_pb`).
 */
internal object GlassPreferences {
    private const val PREFS = "nexo_glass"
    private const val KEY_INTENSITY = "intensity"
    private val io = Executors.newSingleThreadExecutor { task ->
        Thread(task, "NexoGlassPrefs").apply { isDaemon = true }
    }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val listeners = LinkedHashSet<() -> Unit>()
    @Volatile private var started = false
    @Volatile private var revision = 0L
    @Volatile var intensity = GlassIntensity.BALANCED
        private set

    fun initialize(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        io.execute {
            runCatching {
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                var stored = prefs.getString(KEY_INTENSITY, null)
                if (stored == null) {
                    val migrated = migrateLegacyDataStore(app)
                    if (migrated != null) {
                        stored = migrated.name
                        prefs.edit().putString(KEY_INTENSITY, stored).apply()
                    }
                }
                val value = parse(stored)
                if (revision == 0L) {
                    main.post {
                        if (revision == 0L) publish(value)
                    }
                }
            }.onFailure { error ->
                Log.w("NexoGlass", "Could not load the glass setting", error)
            }
        }
    }

    fun set(context: Context, value: GlassIntensity) {
        revision++
        publish(value)
        val app = context.applicationContext
        io.execute {
            runCatching {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_INTENSITY, value.name)
                    .apply()
            }.onFailure { error ->
                Log.w("NexoGlass", "Could not save the glass setting", error)
            }
        }
    }

    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }

    private fun publish(value: GlassIntensity) {
        if (intensity == value) return
        intensity = value
        listeners.toList().forEach { it() }
    }

    private fun parse(value: String?): GlassIntensity =
        GlassIntensity.entries.firstOrNull { it.name == value } ?: GlassIntensity.BALANCED

    /**
     * Migración única desde el antiguo `datastore/nexo_glass.preferences_pb` sin depender de
     * `androidx.datastore`: el archivo solo guardaba la clave `"intensity"` y un nombre de [GlassIntensity].
     */
    internal fun extractLegacyIntensity(bytes: ByteArray): GlassIntensity? {
        if (bytes.isEmpty() || bytes.size > 4096) return null
        val text = String(bytes, Charsets.ISO_8859_1)
        val keyIdx = text.indexOf(KEY_INTENSITY)
        if (keyIdx < 0) return null
        val tail = text.substring(keyIdx + KEY_INTENSITY.length)
        return GlassIntensity.entries.firstOrNull { entry -> tail.contains(entry.name) }
    }

    private fun migrateLegacyDataStore(app: Context): GlassIntensity? {
        val dir = File(app.filesDir, "datastore")
        val legacy = File(dir, "nexo_glass.preferences_pb")
        if (!legacy.isFile || legacy.length() !in 1..4096) return null
        val extracted = runCatching { extractLegacyIntensity(legacy.readBytes()) }.getOrNull()
        runCatching {
            legacy.delete()
            if (dir.isDirectory && dir.list().isNullOrEmpty()) dir.delete()
        }
        return extracted
    }
}
