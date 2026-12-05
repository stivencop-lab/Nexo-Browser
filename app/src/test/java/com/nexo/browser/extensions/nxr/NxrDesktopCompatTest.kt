package com.nexo.browser.extensions.nxr

import com.nexo.browser.extensions.ExtensionCompatibility
import com.nexo.browser.extensions.ExtensionManifest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Compatibilidad con extensiones de escritorio: áreas de storage, recursos web y mensajes popup ↔ página. */
class NxrDesktopCompatTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val previousScheduler = NxrRuntime.replyScheduler

    @After
    fun restoreScheduler() {
        NxrRuntime.replyScheduler = previousScheduler
    }

    private fun immediateScheduler(timeouts: MutableList<Runnable> = mutableListOf()) = object : NxrRuntime.ReplyScheduler {
        override fun post(task: Runnable) = task.run()
        override fun postDelayed(task: Runnable, delayMs: Long) { timeouts += task }
        override fun cancel(task: Runnable) { timeouts.remove(task) }
    }

    private fun buildZip(name: String, files: Map<String, String>): File {
        val file = temp.newFile(name)
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((entryName, text) in files) {
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(text.toByteArray())
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun storageSyncAndLocalAreSeparateAndReportRealChanges() {
        val storage = NxrStorage(temp.newFolder("areas"))
        val first = storage.set("ext", JSONObject().put("theme", "dark"), originHost = "example.com")
        assertEquals("dark", first.getJSONObject("theme").getString("newValue"))
        assertFalse(first.getJSONObject("theme").has("oldValue"))

        val second = storage.set("ext", JSONObject().put("theme", "light").put("n", 1), originHost = "example.com")
        assertEquals("dark", second.getJSONObject("theme").getString("oldValue"))
        assertEquals("light", second.getJSONObject("theme").getString("newValue"))

        // El mismo valor no es un cambio; "1" (texto) sí lo es frente a 1 (número).
        assertEquals(0, storage.set("ext", JSONObject().put("theme", "light"), originHost = "example.com").length())
        assertEquals(1, storage.set("ext", JSONObject().put("n", "1"), originHost = "example.com").length())

        storage.set("ext", JSONObject().put("theme", "sync"), originHost = "example.com", area = NxrStorage.AREA_SYNC)
        assertEquals("light", storage.get("ext", "theme", originHost = "example.com").getString("theme"))
        assertEquals("sync", storage.get("ext", "theme", originHost = "example.com", area = NxrStorage.AREA_SYNC).getString("theme"))

        val cleared = storage.clear("ext", originHost = "example.com", area = NxrStorage.AREA_SYNC)
        assertEquals("sync", cleared.getJSONObject("theme").getString("oldValue"))
        assertEquals("light", storage.get("ext", "theme", originHost = "example.com").getString("theme"))

        val removed = storage.remove("ext", JSONArray().put("theme").put("missing"), originHost = "example.com")
        assertEquals(setOf("theme"), removed.keys().asSequence().toSet())
        assertTrue(storage.bytesInUse("ext", null, originHost = "example.com") > 0)

        // Borrar todo `local` (desinstalación de datos desde el panel) no toca `sync`.
        storage.set("ext", JSONObject().put("k", 1), originHost = "other.example", area = NxrStorage.AREA_SYNC)
        storage.clear("ext")
        assertFalse(storage.get("ext", "n", originHost = "example.com").has("n"))
        assertEquals(1, storage.get("ext", "k", originHost = "other.example", area = NxrStorage.AREA_SYNC).getInt("k"))
        assertNotNull(runCatching { storage.get("ext", null, area = "managed") }.exceptionOrNull())
    }

    @Test
    fun webAccessibleResourcesFollowTheirGlobsAndMatches() {
        val manifest = ExtensionManifest.parse(
            """
            {
              "manifest_version": 3, "name": "WAR", "version": "1.0",
              "web_accessible_resources": [
                { "resources": ["img/*.png", "inject.js"], "matches": ["https://*.example.com/*"] },
                { "resources": ["fonts/*"], "matches": ["<all_urls>"] }
              ]
            }
            """.trimIndent()
        )
        assertTrue(NxrWebResources.isAccessible(manifest, "img/logo.png", "https://www.example.com"))
        assertTrue(NxrWebResources.isAccessible(manifest, "/inject.js", "https://app.example.com/page?q=1"))
        assertFalse(NxrWebResources.isAccessible(manifest, "img/logo.svg", "https://www.example.com/"))
        assertFalse(NxrWebResources.isAccessible(manifest, "inject.js", "https://evil.test/"))
        assertTrue(NxrWebResources.isAccessible(manifest, "fonts/a/b.woff2", "https://evil.test/"))
        assertFalse(NxrWebResources.isAccessible(manifest, "manifest.json", "https://www.example.com/"))
        assertFalse(NxrWebResources.isAccessible(manifest, "../secret.png", "https://www.example.com/"))
        assertFalse(NxrWebResources.isAccessible(manifest, "img/logo.png", "null"))

        assertTrue(NxrWebResources.globMatches("*", "a/b.c"))
        assertFalse(NxrWebResources.globMatches("img/*.png", "img/x.png.js"))
        assertEquals("https://a.example/", NxrWebResources.normalizeRequester("https://a.example"))
        assertNull(NxrWebResources.normalizeRequester("chrome-extension://abc"))

        val base = NxrWebResources.baseUrl("demo@ext")
        assertTrue(base.startsWith("https://") && base.contains(".nxr-war.nexo.invalid/demo_ext/") || base.endsWith("/demo@ext/"))
        val css = NxrWebResources.rewriteCss(
            "a{background:url(chrome-extension://__MSG_@@extension_id__/img/a.png)} b{content:'__MSG_@@extension_id__'}",
            "demo@ext",
            base
        )
        assertTrue(css.contains("url(${base}img/a.png)"))
        assertTrue(css.contains("'demo@ext'"))
    }

    @Test
    fun extensionPagesOpenInsideThePanelAndWebPagesInATab() {
        val id = "demo@ext"
        assertEquals("options.html", NxrRuntime.extensionPagePath(id, "options.html"))
        assertEquals("pages/o.html", NxrRuntime.extensionPagePath(id, "chrome-extension://abcdef/pages/o.html"))
        assertEquals("o.html", NxrRuntime.extensionPagePath(id, "https://h.nxr-ui.nexo.invalid/demo_ext/o.html".replace("demo_ext", NxrStorage.sanitizeId(id))))
        assertNull(NxrRuntime.extensionPagePath(id, "https://example.com/o.html"))
        assertNull(NxrRuntime.extensionPagePath(id, "javascript:alert(1)"))
        assertNull(NxrRuntime.extensionPagePath(id, "../../etc/passwd"))
    }

    @Test
    fun tabQueryFiltersTheSingleVisibleTab() {
        val tab = JSONObject().put("id", 5).put("active", true).put("pinned", false).put("incognito", false)
            .put("status", "complete").put("url", "https://example.com/a")
        assertTrue(NxrRuntime.tabMatchesQuery(tab, JSONObject().put("active", true).put("currentWindow", true), "https://example.com/a"))
        assertFalse(NxrRuntime.tabMatchesQuery(tab, JSONObject().put("active", false), "https://example.com/a"))
        assertFalse(NxrRuntime.tabMatchesQuery(tab, JSONObject().put("pinned", true), "https://example.com/a"))
        assertTrue(NxrRuntime.tabMatchesQuery(tab, JSONObject().put("url", "https://example.com/*"), "https://example.com/a"))
        assertFalse(NxrRuntime.tabMatchesQuery(tab, JSONObject().put("url", JSONArray().put("https://other.test/*")), "https://example.com/a"))
        // Sin permiso para ver la URL, un filtro por URL no puede revelarla.
        val hidden = JSONObject(tab.toString()).apply { remove("url") }
        assertFalse(NxrRuntime.tabMatchesQuery(hidden, JSONObject().put("url", "https://example.com/*"), "https://example.com/a"))
    }

    @Test
    fun tabsPermissionIsLimitedNotUnsupported() {
        val manifest = ExtensionManifest.parse(
            """{ "manifest_version": 3, "name": "T", "version": "1.0", "permissions": ["tabs", "storage"],
                 "content_scripts": [{ "matches": ["https://example.com/*"], "js": ["c.js"] }] }"""
        )
        val report = ExtensionCompatibility.evaluate(manifest)
        assertTrue("tabs" in report.limited)
        assertFalse("tabs" in report.unsupported)
    }

    @Test
    fun contentScriptMessagesReachTheOpenPopupAndItsReplyComesBack() {
        val root = temp.newFolder("nxr_msg")
        NxrRuntime.initializeForTest(root, "/* shim */")
        NxrRuntime.replyScheduler = immediateScheduler()
        val pkg = buildZip(
            "msg.zip",
            mapOf(
                "manifest.json" to """
                    { "manifest_version": 3, "name": "Msg", "version": "1.0", "permissions": ["storage"],
                      "host_permissions": ["https://example.com/*"],
                      "action": { "default_popup": "popup.html" },
                      "content_scripts": [{ "matches": ["https://example.com/*"], "js": ["c.js"] }],
                      "browser_specific_settings": { "gecko": { "id": "msg@ext.test" } } }
                """.trimIndent(),
                "c.js" to "void 0;",
                "popup.html" to "<html></html>"
            )
        )
        val installed = NxrPackageInstaller.install(root, pkg, listOf("https://example.com/*"), enableAfterInstall = true)
        val grant = NxrRuntime.issueGrant(7001, installed.id, "https://example.com/app", 1L, false, true)
        fun pageMessage(kind: String, payload: JSONObject, done: ((NxrRuntime.MessageReply) -> Unit)? = null) =
            NxrRuntime.onPageMessage(7001, 1L, false, "https://example.com", true, kind,
                payload.put("extId", installed.id).put("token", grant.token), done)

        // Sin popup abierto ni service worker: como Chrome sin receptor.
        val alone = pageMessage("nxr_message", JSONObject().put("message", JSONObject().put("type", "PING")), done = {})
        assertEquals(NxrRuntime.NO_RECEIVER, alone.error)

        val panelToken = NxrRuntime.issuePanelToken(installed.id)
        val evaluated = mutableListOf<String>()
        NxrRuntime.registerPanelReceiver(installed.id, NxrRuntime.PanelReceiver(panelToken, "nonce42") { evaluated += it })
        var delivered: NxrRuntime.MessageReply? = null
        val pending = pageMessage("nxr_message", JSONObject().put("message", JSONObject().put("type", "PING")), done = { delivered = it })
        assertSame(NxrRuntime.PENDING, pending)
        val script = evaluated.single()
        assertTrue(script.contains("nxr-panel:nonce42"))
        assertFalse("el token de la página nunca viaja al popup", script.contains(grant.token))
        val replyId = Regex("\"replyId\":\"([0-9a-f]+)\"").find(script)!!.groupValues[1]

        // Solo la hoja de esta extensión puede responder.
        val forged = pageMessage("nxr_reply", JSONObject().put("replyId", replyId).put("response", "falso"))
        assertNotNull(forged.error)
        assertNull(delivered)

        val ack = NxrRuntime.onPanelMessage(
            installed.id, panelToken, "nxr_reply",
            JSONObject().put("extId", installed.id).put("token", panelToken).put("replyId", replyId)
                .put("response", JSONObject().put("pong", true))
        )
        assertNull(ack.error)
        assertTrue((delivered!!.result as JSONObject).getJSONObject("response").getBoolean("pong"))

        // Una segunda respuesta al mismo mensaje se ignora.
        val again = NxrRuntime.onPanelMessage(
            installed.id, panelToken, "nxr_reply",
            JSONObject().put("extId", installed.id).put("token", panelToken).put("replyId", replyId).put("response", 2)
        )
        assertNotNull(again.error)

        // Al cerrar el popup, lo pendiente termina sin receptor.
        var closed: NxrRuntime.MessageReply? = null
        pageMessage("nxr_message", JSONObject().put("message", "hola"), done = { closed = it })
        NxrRuntime.unregisterPanelReceiver(installed.id, panelToken)
        assertEquals(NxrRuntime.NO_RECEIVER, closed?.error)

        // tabs.sendMessage sin pestaña activa ni content script: error de conexión inmediato.
        val tabMessage = NxrRuntime.onPanelMessage(
            installed.id, panelToken, "nxr_tab_message",
            JSONObject().put("extId", installed.id).put("token", panelToken).put("tabId", 1).put("message", "x"),
            done = {}
        )
        assertEquals(NxrRuntime.NO_RECEIVER, tabMessage.error)
        val noTabs = NxrRuntime.onPanelMessage(
            installed.id, panelToken, "nxr_tabs",
            JSONObject().put("extId", installed.id).put("token", panelToken).put("op", "query")
        )
        assertEquals(0, (noTabs.result as JSONArray).length())
    }

    @Test
    fun contentScriptsGetWebAccessibleBaseUrl() {
        val bundle = NxrRuntime.buildJsBundleScript(
            shim = "/* shim */",
            extId = "demo@ext.test",
            token = "tok",
            actionNonce = "n1",
            manifestSummary = JSONObject().put("name", "Demo"),
            localeMap = JSONObject(),
            scripts = listOf("c.js" to "void 0;"),
            resourceBase = NxrWebResources.baseUrl("demo@ext.test")
        )
        assertTrue(bundle.contains("baseUrl:\"https://"))
        assertTrue(bundle.contains(".nxr-war.nexo.invalid"))
    }
}
