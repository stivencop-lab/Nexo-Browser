package com.nexo.browser

import android.content.Context
import com.nexo.browser.engine.Engines

/** Borrado de datos de navegación compartido por Ajustes y "Borrar datos al salir". */
object BrowsingData {
    fun clear(context: Context, onDone: (Boolean, String?) -> Unit = { _, _ -> }) {
        val app = context.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var remaining = 3
        var error: String? = null
        fun finish(ok: Boolean, message: String) {
            main.post {
                if (!ok && error == null) error = message
                if (--remaining == 0) onDone(error == null, error)
            }
        }
        Engines.current.clearAllData(app) { ok, message -> finish(ok, message ?: "Datos del motor") }
        HistoryStore.clear(app) { ok -> finish(ok, "Historial") }
        TabPreviewStore.clear(app) { ok -> finish(ok, "Miniaturas") }
        // Limpiar residuos locales por sitio y cachés de telemetría/iconos.
        runCatching { SiteZoomStore.clearAll(app) }
        runCatching { PerfLog.clear(app) }
        runCatching { java.io.File(app.cacheDir, "site-icons").deleteRecursively() }
        runCatching { app.getSharedPreferences("nexo_media_engine", Context.MODE_PRIVATE).edit().clear().apply() }
        runCatching { app.getSharedPreferences("nexo_site_permissions", Context.MODE_PRIVATE).edit().clear().apply() }
        runCatching { app.getSharedPreferences("nexo_malware_scan", Context.MODE_PRIVATE).edit().clear().apply() }
    }
}
