package com.nexo.browser

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider

class DownloadsActivity : Activity() {
    private lateinit var listView: ListView
    private var entries: List<DownloadEntry> = emptyList()
    // Descargas en curso, mostradas antes que las terminadas.
    private var running: List<ActiveDownload> = emptyList()
    private var runningKey = ""
    /** Filas mostradas: en curso primero y después las terminadas. */
    private val rows = ArrayList<ListRow>()
    private var entryRows: List<ListRow> = emptyList()
    private var listRevision = -1L
    private val adapter by lazy { ThemeManager.rowsAdapter(this, rows) }
    private var privateScope: String? = null
    private val progressListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyWindow(this)
        super.onCreate(savedInstanceState)
        privateScope = intent.getStringExtra(EXTRA_PRIVATE_SCOPE)
        WindowPrivacy.apply(window, privateScope != null)
        setContentView(R.layout.activity_list)

        listView = findViewById(R.id.listView)
        listView.emptyView = findViewById<TextView>(R.id.listEmpty).apply {
            setText(R.string.empty_downloads)
            ThemeManager.styleText(this@DownloadsActivity, this, muted = true)
        }
        findViewById<TextView>(R.id.listTitle).text = if (privateScope == null) "Descargas" else "Descargas privadas"

        findViewById<Button>(R.id.listAction).apply {
            // En privado los archivos solo se alcanzan desde esta lista: vaciarla también los borra.
            text = if (privateScope == null) "Limpiar lista" else "Borrar todo"
            setOnClickListener {
                if (entries.isEmpty()) return@setOnClickListener
                val title = if (privateScope == null) "¿Limpiar la lista de descargas?" else "¿Borrar todas las descargas privadas?"
                val msg = if (privateScope == null) {
                    "Se quitarán de esta lista sin borrar los archivos descargados del teléfono."
                } else {
                    "Se eliminarán definitivamente ${entries.size} archivos privados del almacenamiento."
                }
                AlertDialog.Builder(this@DownloadsActivity)
                    .setTitle(title)
                    .setMessage(msg)
                    .setNegativeButton("Cancelar", null)
                    .setPositiveButton(if (privateScope == null) "Limpiar" else "Borrar todo") { _, _ ->
                        DownloadStore.clearList(this@DownloadsActivity, privateScope)
                        refresh()
                    }
                    .create().also { dialog ->
                        WindowPrivacy.protect(dialog.window, privateScope != null)
                        dialog.show()
                    }
            }
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            running.getOrNull(position)?.let { confirmCancel(it); return@setOnItemClickListener }
            entries.getOrNull(position - running.size)?.let { open(it) }
        }

        listView.setOnItemLongClickListener { _, _, raw, _ ->
            val position = raw - running.size
            if (position !in entries.indices) return@setOnItemLongClickListener true
            showDownloadOptions(entries[position])
            true
        }

        applyTheme()
    }

    override fun onResume() {
        super.onResume()
        DownloadStore.addListener(progressListener)
        refresh()
    }

    override fun onPause() {
        DownloadStore.removeListener(progressListener)
        super.onPause()
    }

    private fun confirmCancel(job: ActiveDownload) {
        AlertDialog.Builder(this)
            .setTitle("¿Cancelar la descarga?")
            .setMessage(job.fileName)
            .setNegativeButton("Seguir", null)
            .setPositiveButton("Cancelar descarga") { _, _ ->
                DownloadStore.cancel(job.id)
                Toast.makeText(this, "Cancelando…", Toast.LENGTH_SHORT).show()
            }
            .create().also { dialog ->
                WindowPrivacy.protect(dialog.window, privateScope != null)
                dialog.show()
            }
    }

    /**
     * Mientras hay descargas en curso se llama cada 800 ms. Antes volvía a leer y analizar la
     * lista guardada en cada aviso y creaba un adaptador nuevo, que re-inflaba todas las filas.
     * Ahora la lista terminada solo se lee cuando cambia y las filas se reciclan.
     */
    private fun refresh() {
        val revision = DownloadStore.revision
        val listChanged = revision != listRevision
        if (listChanged) {
            listRevision = revision
            entries = DownloadStore.list(this, privateScope)
            entryRows = entries.map {
                val ext = it.fileName.substringAfterLast('.', "").uppercase().take(4)
                val source = runCatching { android.net.Uri.parse(it.sourceUrl).host }
                    .getOrNull()
                    ?.removePrefix("www.")
                    .orEmpty()
                ListRow(
                    title = it.fileName,
                    subtitle = listOf(Formatter.formatShortFileSize(this, it.size), source)
                        .filter { part -> part.isNotBlank() }
                        .joinToString(" · "),
                    meta = android.text.format.DateFormat.format("dd/MM/yyyy · HH:mm", it.timestamp).toString(),
                    badge = ext.ifBlank { "↓" }
                )
            }
        }
        val active = DownloadStore.activeDownloads(privateScope)
        // Con descargas en curso las filas se actualizan con cada avance.
        val key = active.joinToString { it.id + ":" + it.received.get() + ":" + it.connections }
        if (listView.adapter != null && !listChanged && key == runningKey) return
        running = active
        runningKey = key
        findViewById<Button>(R.id.listAction).isEnabled = entries.isNotEmpty()
        rows.clear()
        running.mapTo(rows) { job ->
            ListRow(
                title = job.fileName,
                subtitle = DownloadStore.progressText(this, job).ifBlank { "Iniciando…" },
                meta = "Toca para cancelar",
                badge = if (job.percent >= 0) "${job.percent}%" else "↓",
                status = "Descargando",
                statusTone = NexoUi.Tone.INFO
            )
        }
        rows.addAll(entryRows)
        // El mismo adaptador conserva el desplazamiento y las vistas recicladas.
        if (listView.adapter == null) listView.adapter = adapter else adapter.notifyDataSetChanged()
    }

    private fun open(entry: DownloadEntry) {
        val file = DownloadStore.fileFor(this, entry)
        if (file == null) {
            Toast.makeText(this, "El archivo ya no existe", Toast.LENGTH_SHORT).show()
            return
        }
        val lowerName = file.name.lowercase()
        val isApkFile = lowerName.endsWith(".apk") || lowerName.endsWith(".apkm") || lowerName.endsWith(".xapk")
        val rawMime = entry.mimeType.ifBlank { "application/octet-stream" }
        val isApkMime = rawMime.equals("application/vnd.android.package-archive", ignoreCase = true)
        if (isApkFile || isApkMime) {
            val safeMime = if (isApkFile) "application/vnd.android.package-archive" else "application/octet-stream"
            if (!isApkFile) {
                launchFileView(file, safeMime)
                return
            }
            val origin = entry.sourceUrl.takeIf { it.isNotBlank() }?.let { UrlSafety.stripCredentials(it) } ?: "Origen desconocido"
            AlertDialog.Builder(this)
                .setTitle("Instalar paquete externo")
                .setMessage("Nexo no ha verificado la firma de «${entry.fileName}».\n\nOrigen: $origin\n\nInstálalo solo si confías en su procedencia.")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Continuar") { _, _ -> launchFileView(file, safeMime) }
                .create().also { dialog ->
                    WindowPrivacy.protect(dialog.window, privateScope != null)
                    dialog.show()
                }
            return
        }
        launchFileView(file, rawMime)
    }

    private fun launchFileView(file: java.io.File, mime: String) {
        runCatching {
            val uri = FileProvider.getUriForFile(
                this,
                "$packageName.files",
                file
            )

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            startActivity(intent)
        }.onFailure {
            Toast.makeText(
                this,
                "No se pudo abrir este archivo con una aplicación instalada",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showDownloadOptions(entry: DownloadEntry) {
        var sheet: android.app.Dialog? = null
        val dismiss = { sheet?.dismiss(); Unit }
        val actions = mutableListOf(
            SheetAction(R.drawable.ic_menu_open, "Abrir archivo") { open(entry) },
            SheetAction(R.drawable.ic_menu_share, "Compartir archivo") { share(entry) }
        )
        if (entry.sourceUrl.isNotBlank()) {
            actions += SheetAction(R.drawable.ic_menu_copy, "Copiar enlace de origen") {
                val clean = com.nexo.browser.shield.ShieldPolicy.stripTrackingParams(UrlSafety.stripCredentials(entry.sourceUrl))
                    ?: UrlSafety.stripCredentials(entry.sourceUrl)
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(ClipboardPrivacy.plainText("Origen de descarga", clean, sensitive = privateScope != null))
                Toast.makeText(this, "Enlace copiado", Toast.LENGTH_SHORT).show()
            }
        }
        actions += SheetAction(R.drawable.ic_menu_close, "Eliminar descarga", danger = true) {
            AlertDialog.Builder(this)
                .setTitle("Eliminar descarga")
                .setMessage(entry.fileName)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Eliminar") { _, _ ->
                    DownloadStore.remove(this, entry.id, privateScope)
                    refresh()
                }
                .create().also { dialog ->
                    WindowPrivacy.protect(dialog.window, privateScope != null)
                    dialog.show()
                }
        }
        val sizeStr = Formatter.formatShortFileSize(this, entry.size)
        sheet = NexoSheets.show(
            this,
            NexoSheets.column(
                this,
                NexoSheets.header(this, entry.fileName, sizeStr),
                NexoSheets.list(this, actions, dismiss)
            )
        )
        WindowPrivacy.protect(sheet?.window, privateScope != null)
    }

    companion object {
        internal const val EXTRA_PRIVATE_SCOPE = "privateDownloadScope"
    }

    private fun share(entry: DownloadEntry) {
        val file = DownloadStore.fileFor(this, entry)
        if (file == null) {
            Toast.makeText(this, "El archivo ya no existe", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = entry.mimeType.ifBlank { "application/octet-stream" }
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Compartir ${entry.fileName}"))
        }.onFailure {
            Toast.makeText(this, "No se pudo compartir este archivo", Toast.LENGTH_LONG).show()
        }
    }

    private fun applyTheme() {
        val p = ThemeManager.palette(this)
        findViewById<View>(R.id.listRoot).setBackgroundColor(p.background)
        ThemeManager.styleText(this, findViewById(R.id.listTitle))
        ThemeManager.styleButton(this, findViewById(R.id.listAction))
        ThemeManager.styleBackButton(this, findViewById(R.id.backButton))
    }
}
