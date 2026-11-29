package com.nexo.browser

import android.app.AlertDialog
import android.content.Context

/**
 * Al cerrar la última pestaña privada (o de una identidad Burner) con archivos descargados,
 * el usuario decide si pasan a Descargas o se borran. Antes quedaban en el disco sin aparecer
 * en ninguna lista de Nexo.
 */
internal object PrivateDownloadsPrompt {
    private const val MAX_NAMES = 3

    fun offer(context: Context, closed: DownloadStore.ClosedPrivateScope) {
        val app = context.applicationContext
        val cancelledNote = when (closed.cancelled) {
            0 -> null
            1 -> "Se canceló 1 descarga privada que seguía en curso."
            else -> "Se cancelaron ${closed.cancelled} descargas privadas que seguían en curso."
        }
        if (closed.files.isEmpty()) {
            cancelledNote?.let(TabManager::notifyMessage)
            return
        }
        // Sin pantalla donde preguntar, lo privado no se conserva.
        val activity = BrowserHosts.current()?.hostActivity
        if (activity == null) {
            DownloadStore.discardPrivateFiles(app, closed.files)
            return
        }
        val count = closed.files.size
        val names = closed.files.take(MAX_NAMES).joinToString("\n") { "• ${it.fileName}" } +
            if (count > MAX_NAMES) "\n• y ${count - MAX_NAMES} más" else ""
        val message = buildString {
            append(if (count == 1) "Descargaste un archivo en modo privado:" else "Descargaste $count archivos en modo privado:")
            append("\n\n").append(names)
            append("\n\nSi lo guardas aparecerá en Descargas como cualquier otra descarga. Si no, se borra del teléfono.")
            cancelledNote?.let { append("\n\n").append(it) }
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (count == 1) "Descarga privada" else "Descargas privadas")
            .setMessage(message)
            .setCancelable(false)
            .setNegativeButton("Borrar") { _, _ ->
                DownloadStore.discardPrivateFiles(app, closed.files)
                TabManager.notifyMessage(if (count == 1) "Descarga privada borrada" else "Descargas privadas borradas")
            }
            .setPositiveButton("Guardar en Descargas") { _, _ ->
                DownloadStore.keepPrivateFiles(app, closed.files) { kept ->
                    TabManager.notifyMessage(
                        when {
                            kept == count -> if (count == 1) "Guardado en Descargas" else "$count archivos guardados en Descargas"
                            kept == 0 -> "No se pudieron guardar las descargas privadas"
                            else -> "$kept de $count archivos guardados en Descargas"
                        }
                    )
                }
            }
            .create()
        WindowPrivacy.protect(dialog.window, true)
        dialog.show()
    }
}
