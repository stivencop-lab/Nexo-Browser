package com.nexo.browser.extensions.nxr

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Almacenamiento `chrome.storage.local` aislado por extensión NXR y particionado por origen.
 *
 * Seguridad crítica sobre Cefrium:
 * - NXR ejecuta los content scripts de terceros en el mundo JS principal de la página visitada
 *   (los mundos aislados de Cefrium 0.23.0 solo existen para scripts de document_start y NXR
 *   aún no los usa), así que el script comparte ese mundo con la página.
 * - Para impedir que un sitio malicioso (`evil.com`) lea o corrompa datos guardados por la misma
 *   extensión en otro sitio (`bank.com`), las operaciones procedentes de content scripts se
 *   particionan estrictamente por `(extId, originHost)` bajo `origins/<sha256(host)>.json`.
 * - Cuota agregada estricta (4 MB totales por extensión entre todos sus orígenes, máximo 2048 claves).
 * - `storage.local` y `storage.sync` son áreas separadas (como en Chrome): borrar una no toca la otra.
 * - Las escrituras devuelven los cambios reales (`oldValue`/`newValue`) para `storage.onChanged`.
 * - Nunca accede a `SecretStore`, `BrowserPrefs` ni al almacenamiento de otras extensiones.
 * Puro sobre [File]: probado en la JVM.
 */
class NxrStorage(private val rootDir: File) {
    private val lock = NxrPackageInstaller.mutationLock

    private fun extDir(extId: String): File = File(rootDir, sanitizeId(extId))

    private fun storageFile(extId: String, originHost: String? = null, area: String = AREA_LOCAL): File {
        val base = extDir(extId)
        val cleanOrigin = originHost?.let { sanitizeOriginHost(it) }
        val sync = checkArea(area) == AREA_SYNC
        return if (cleanOrigin == null) {
            File(base, if (sync) SYNC_FILE else STORAGE_FILE)
        } else {
            val hash = sha256Hex(cleanOrigin).take(24)
            File(File(base, ORIGINS_DIR), if (sync) "$hash$SYNC_SUFFIX" else "$hash.json")
        }
    }

    private fun readAll(extId: String, originHost: String? = null, area: String = AREA_LOCAL): JSONObject {
        val file = storageFile(extId, originHost, area)
        if (!file.isFile) return JSONObject()
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) JSONObject() else JSONObject(raw)
        }.getOrDefault(JSONObject())
    }

    private fun writeAll(extId: String, data: JSONObject, originHost: String? = null, area: String = AREA_LOCAL) {
        val serialized = data.toString()
        val newBytes = serialized.toByteArray(Charsets.UTF_8).size
        val file = storageFile(extId, originHost, area)
        val currentFileBytes = if (file.isFile) file.length() else 0L
        val totalOtherBytes = (totalByteSizeUnlocked(extId) - currentFileBytes).coerceAtLeast(0L)
        require(totalOtherBytes + newBytes <= MAX_STORAGE_BYTES) {
            "Cuota de almacenamiento excedida (máximo ${MAX_STORAGE_BYTES / 1024} KB por extensión)."
        }
        require(data.length() <= MAX_KEYS) {
            "Demasiadas claves en storage.local (máximo $MAX_KEYS)."
        }
        com.nexo.browser.writeAtomicFile(file, serialized.toByteArray(Charsets.UTF_8))
    }

    private fun totalByteSizeUnlocked(extId: String): Long {
        val base = extDir(extId)
        var total = listOf(STORAGE_FILE, SYNC_FILE).sumOf { name -> File(base, name).takeIf { it.isFile }?.length() ?: 0L }
        val origins = File(base, ORIGINS_DIR)
        if (origins.isDirectory) {
            origins.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".json")) total += f.length()
            }
        }
        return total
    }

    /** Lee `null` (todo), un `String`, un `JSONArray` de claves o un `JSONObject` con valores por defecto. */
    fun get(extId: String, keys: Any?, originHost: String? = null, area: String = AREA_LOCAL): JSONObject = synchronized(lock) {
        val all = readAll(extId, originHost, area)
        when (keys) {
            null, JSONObject.NULL -> JSONObject(all.toString())
            is String -> JSONObject().apply {
                if (all.has(keys)) put(keys, all.get(keys))
            }
            is JSONArray -> JSONObject().apply {
                for (i in 0 until minOf(keys.length(), MAX_KEYS)) {
                    val k = keys.optString(i).takeIf { it.isNotEmpty() } ?: continue
                    if (all.has(k)) put(k, all.get(k))
                }
            }
            is JSONObject -> JSONObject().apply {
                val it = keys.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    put(k, if (all.has(k)) all.get(k) else keys.get(k))
                }
            }
            else -> JSONObject()
        }
    }

    /** Guarda [values]; devuelve los cambios reales `{clave: {oldValue?, newValue}}` (los iguales no cuentan). */
    fun set(extId: String, values: JSONObject, originHost: String? = null, area: String = AREA_LOCAL): JSONObject = synchronized(lock) {
        val all = readAll(extId, originHost, area)
        val changes = JSONObject()
        val it = values.keys()
        while (it.hasNext()) {
            val key = it.next()
            require(key.length <= MAX_KEY_LENGTH) { "Clave demasiado larga." }
            val value = values.get(key)
            val valueSize = value.toString().toByteArray(Charsets.UTF_8).size
            require(valueSize <= MAX_VALUE_BYTES) { "Valor demasiado grande para storage.local." }
            val previous = all.opt(key)
            if (previous == null || encoded(previous) != encoded(value)) {
                changes.put(key, JSONObject().apply {
                    if (previous != null) put("oldValue", previous)
                    put("newValue", value)
                })
            }
            all.put(key, value)
        }
        if (changes.length() > 0) writeAll(extId, all, originHost, area)
        changes
    }

    /** Borra [keys]; devuelve `{clave: {oldValue}}` de las que existían. */
    fun remove(extId: String, keys: Any?, originHost: String? = null, area: String = AREA_LOCAL): JSONObject = synchronized(lock) {
        val all = readAll(extId, originHost, area)
        val changes = JSONObject()
        val list = when (keys) {
            is String -> listOf(keys)
            is JSONArray -> (0 until keys.length()).map { keys.optString(it) }
            else -> emptyList()
        }
        for (k in list) {
            if (k.isEmpty()) continue
            val old = all.remove(k) ?: continue
            changes.put(k, JSONObject().put("oldValue", old))
        }
        if (changes.length() > 0) writeAll(extId, all, originHost, area)
        changes
    }

    /**
     * Vacía el área [area]: de un origen, o (sin [originHost]) la global y la de todos los
     * orígenes. Devuelve las claves borradas del almacén indicado como `{clave: {oldValue}}`.
     */
    fun clear(extId: String, originHost: String? = null, area: String = AREA_LOCAL): JSONObject = synchronized(lock) {
        val before = readAll(extId, originHost, area)
        val changes = JSONObject()
        before.keys().forEach { k -> changes.put(k, JSONObject().put("oldValue", before.get(k))) }
        storageFile(extId, originHost, area).delete()
        if (originHost == null) {
            val sync = checkArea(area) == AREA_SYNC
            File(extDir(extId), ORIGINS_DIR).listFiles()?.forEach { f ->
                val isSyncFile = f.name.endsWith(SYNC_SUFFIX)
                if (f.isFile && f.name.endsWith(".json") && isSyncFile == sync) f.delete()
            }
        }
        changes
    }

    /** Bytes que ocupan [keys] (o todo el área) serializadas, para `getBytesInUse`. */
    fun bytesInUse(extId: String, keys: Any?, originHost: String? = null, area: String = AREA_LOCAL): Long = synchronized(lock) {
        val selected = if (keys == null || keys == JSONObject.NULL) readAll(extId, originHost, area) else get(extId, keys, originHost, area)
        var total = 0L
        selected.keys().forEach { k -> total += k.toByteArray(Charsets.UTF_8).size + encoded(selected.get(k)).toByteArray(Charsets.UTF_8).size }
        total
    }

    fun byteSize(extId: String): Long = synchronized(lock) {
        totalByteSizeUnlocked(extId)
    }

    companion object {
        internal const val STORAGE_FILE = "storage_local.json"
        internal const val SYNC_FILE = "storage_sync.json"
        internal const val SYNC_SUFFIX = ".sync.json"
        internal const val ORIGINS_DIR = "origins"
        const val AREA_LOCAL = "local"
        const val AREA_SYNC = "sync"
        const val MAX_STORAGE_BYTES = 4 * 1024 * 1024
        const val MAX_VALUE_BYTES = 512 * 1024
        const val MAX_KEYS = 2048
        const val MAX_KEY_LENGTH = 128

        fun sanitizeId(extId: String): String {
            val clean = extId.trim().lowercase().replace(Regex("[^a-z0-9._@-]"), "_")
            require(clean.isNotEmpty() && clean != "." && clean != ".." && !clean.contains("..")) {
                "Identificador de extensión no válido."
            }
            return clean.take(96)
        }

        internal fun sanitizeOriginHost(originHost: String): String {
            val clean = originHost.trim().lowercase().removePrefix("www.").trimEnd('.')
            require(clean.isNotEmpty() && clean.length <= 253 && !clean.contains('/') && !clean.contains("..")) {
                "Origen no válido para almacenamiento NXR."
            }
            return clean
        }

        /** Área de almacenamiento válida; cualquier otra cosa es un error del llamante. */
        fun checkArea(area: String): String {
            require(area == AREA_LOCAL || area == AREA_SYNC) { "Área de almacenamiento no válida." }
            return area
        }

        /** Forma JSON canónica de un valor (distingue "1" de 1) para detectar cambios reales. */
        private fun encoded(value: Any?): String = JSONArray().put(value ?: JSONObject.NULL).toString()

        private fun sha256Hex(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
