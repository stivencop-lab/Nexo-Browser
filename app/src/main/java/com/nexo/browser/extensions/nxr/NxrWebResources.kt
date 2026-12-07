package com.nexo.browser.extensions.nxr

import com.cefrium.CefriumContentRequest
import com.cefrium.CefriumContentResponse
import com.cefrium.CefriumContentServer
import com.cefrium.CefriumProfile
import com.nexo.browser.engine.cefrium.EngineDiagnostics
import com.nexo.browser.extensions.CrxPackage
import com.nexo.browser.extensions.ExtensionManifest
import com.nexo.browser.extensions.MatchPattern
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * `web_accessible_resources` de las extensiones NXR dentro de las páginas.
 *
 * En Chrome, `chrome.runtime.getURL("img/logo.png")` desde un content script da una
 * URL `chrome-extension://` que la página puede cargar (imágenes, fuentes, CSS, scripts
 * que la extensión inyecta en la página, JSON con `fetch`). Cefrium no tiene ese esquema:
 * Nexo sirve esos archivos en un origen HTTPS sintético por extensión
 * (`https://<hash>.nxr-war.nexo.invalid/<id>/<ruta>`) con el servidor de contenido de
 * Cefrium del perfil de la pestaña.
 *
 * Seguridad (más estricto que Chrome):
 * - Solo rutas declaradas en `web_accessible_resources`, para las páginas de sus `matches`.
 * - Solo para páginas donde la extensión está autorizada (permiso de sitio, pestañas
 *   privadas incluidas solo si el usuario lo permitió): un sitio cualquiera no puede
 *   sondear qué extensiones tiene instaladas el usuario.
 * - Sin cabecera `Origin`/`Referer` no se sirve nada; rutas canónicas (anti Zip Slip).
 */
internal object NxrWebResources {
    private const val HOST_SUFFIX = ".nxr-war.nexo.invalid"
    private const val MAX_FILE_BYTES = 16L * 1024L * 1024L
    private val served = ConcurrentHashMap.newKeySet<String>()

    fun origin(extId: String): String {
        val safeId = NxrStorage.sanitizeId(extId)
        return "https://" + CrxPackage.sha256Hex("war:$safeId".toByteArray()).take(32) + HOST_SUFFIX
    }

    /** Base de `chrome.runtime.getURL` en los content scripts de [extId]. */
    fun baseUrl(extId: String): String = origin(extId) + "/" + NxrStorage.sanitizeId(extId) + "/"

    /** Las hojas de estilo de las extensiones apuntan a sus recursos con `chrome-extension://__MSG_@@extension_id__/`. */
    fun rewriteCss(css: String, extId: String, base: String): String {
        if (!css.contains("extension://") && !css.contains("__MSG_@@extension_id__")) return css
        var out = css
        for (prefix in listOf(
            "chrome-extension://__MSG_@@extension_id__/",
            "moz-extension://__MSG_@@extension_id__/",
            "chrome-extension://$extId/",
            "moz-extension://$extId/"
        )) {
            out = out.replace(prefix, base, ignoreCase = true)
        }
        return out.replace("__MSG_@@extension_id__", extId)
    }

    /** ¿Declara [manifest] la ruta [path] como accesible para la página [requester]? */
    fun isAccessible(manifest: ExtensionManifest, path: String, requester: String): Boolean {
        val clean = ExtensionManifest.normalizePath(path) ?: return false
        val page = normalizeRequester(requester) ?: return false
        return manifest.webAccessibleResources.any { entry ->
            entry.resources.any { globMatches(it, clean) } &&
                entry.matches.any { pattern -> MatchPattern.parse(pattern)?.matches(page) == true }
        }
    }

    /** Comodines (asterisco) de `web_accessible_resources`, en tiempo lineal sin backtracking ReDoS. */
    internal fun globMatches(glob: String, path: String): Boolean {
        val g = glob.trim().trimStart('/')
        if (g.isEmpty()) return false
        var gi = 0
        var pi = 0
        var star = -1
        var match = 0
        while (pi < path.length) {
            when {
                gi < g.length && g[gi] == '*' -> {
                    star = gi++
                    match = pi
                }
                gi < g.length && g[gi] == path[pi] -> {
                    gi++
                    pi++
                }
                star >= 0 -> {
                    gi = star + 1
                    pi = ++match
                }
                else -> return false
            }
        }
        while (gi < g.length && g[gi] == '*') gi++
        return gi == g.length
    }

    /** `Origin` (sin ruta) o `Referer` como URL web con ruta; null si no es http(s). */
    internal fun normalizeRequester(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (!NxrPermissions.isWebHttpUrl(value)) return null
        val afterScheme = value.substringAfter("://")
        return if (afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' } < 0) "$value/" else value
    }

    /** Sirve los recursos de [extId] en el perfil de una pestaña (una vez por perfil). */
    fun ensureServed(profile: CefriumProfile, rootDir: File, extId: String, isPrivate: Boolean) {
        val safeId = NxrStorage.sanitizeId(extId)
        val key = runCatching { profile.name }.getOrDefault("?") + "|" + safeId
        if (!served.add(key)) return
        runCatching { profile.registerContentServer(origin(safeId), Server(rootDir, safeId, isPrivate)) }
            .onFailure {
                served.remove(key)
                EngineDiagnostics.log("NXR: recursos web de la extensión no servidos", it)
            }
    }

    fun mimeFor(path: String): String = when (path.substringAfterLast('.').lowercase()) {
        "html", "htm" -> "text/html"
        "js", "mjs" -> "application/javascript"
        "css" -> "text/css"
        "json", "map" -> "application/json"
        "txt" -> "text/plain"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        "ico" -> "image/x-icon"
        "avif" -> "image/avif"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "otf" -> "font/otf"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "wasm" -> "application/wasm"
        else -> "application/octet-stream"
    }

    private class Server(
        private val rootDir: File,
        private val extId: String,
        private val isPrivate: Boolean
    ) : CefriumContentServer {
        @Volatile private var cached: Pair<Long, ExtensionManifest?>? = null

        private fun manifest(): ExtensionManifest? {
            val revision = NxrPackageInstaller.catalogRevision.get()
            cached?.takeIf { it.first == revision }?.let { return it.second }
            return NxrPackageInstaller.readManifest(rootDir, extId).also { cached = revision to it }
        }

        private fun header(request: CefriumContentRequest, name: String): String? =
            runCatching { request.getHeader(name) }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: runCatching {
                    request.headers?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
                }.getOrNull()?.takeIf { it.isNotBlank() }

        override fun serve(request: CefriumContentRequest): CefriumContentResponse {
            val rawPath = request.path.orEmpty().removePrefix("/").substringBefore('?').substringBefore('#')
            val slash = rawPath.indexOf('/')
            if (slash <= 0 || rawPath.substring(0, slash) != extId) return notFound()
            val relPath = ExtensionManifest.normalizePath(rawPath.substring(slash + 1)) ?: return notFound()
            val requester = normalizeRequester(header(request, "Origin")) ?: normalizeRequester(header(request, "Referer"))
                ?: return notFound()
            val extDir = NxrPackageInstaller.extensionDir(rootDir, extId)
            if (!extDir.isDirectory) return notFound()
            val policy = NxrPermissions.readPolicy(extDir)
            if (!NxrPermissions.isAuthorizedForUrl(policy, requester, isPrivate)) return notFound()
            val manifest = manifest() ?: return notFound()
            if (!isAccessible(manifest, relPath, requester)) return notFound()
            val baseDir = NxrPackageInstaller.filesDir(rootDir, extId)
            val target = File(baseDir, relPath)
            val canonicalBase = runCatching { baseDir.canonicalPath + File.separator }.getOrNull() ?: return notFound()
            val canonicalTarget = runCatching { target.canonicalPath }.getOrNull() ?: return notFound()
            if (!target.isFile || !canonicalTarget.startsWith(canonicalBase) || target.length() > MAX_FILE_BYTES) {
                return notFound()
            }
            val bytes = runCatching { target.readBytes() }.getOrNull() ?: return notFound()
            val requesterOrigin = requester.substringBefore("://") + "://" +
                requester.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            return CefriumContentResponse(mimeFor(relPath), ByteArrayInputStream(bytes))
                .setCharset("utf-8")
                .setContentLength(bytes.size.toLong())
                .setHeader("Cache-Control", "no-store")
                .setHeader("X-Content-Type-Options", "nosniff")
                .setHeader("Content-Security-Policy", "default-src 'self'; script-src 'self'; object-src 'none'")
                .setHeader("Access-Control-Allow-Origin", requesterOrigin)
                .setHeader("Vary", "Origin, Referer")
                .setHeader("Cross-Origin-Resource-Policy", "cross-origin")
        }

        private fun notFound(): CefriumContentResponse =
            CefriumContentResponse("text/plain", ByteArrayInputStream(ByteArray(0))).setStatus(404, "Not Found")
    }
}
