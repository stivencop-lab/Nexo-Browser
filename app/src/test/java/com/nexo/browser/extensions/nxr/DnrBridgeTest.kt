package com.nexo.browser.extensions.nxr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DnrBridgeTest {
    @get:Rule val folder = TemporaryFolder()

    private fun compile(rules: String, policy: NxrPermissions.Policy = NxrPermissions.Policy()): DnrBridge.Rules? {
        val root = folder.newFolder()
        val ext = NxrPackageInstaller.extensionDir(root, "test-extension")
        val files = NxrPackageInstaller.filesDir(root, "test-extension").apply { mkdirs() }
        files.resolve("manifest.json").writeText(
            """
            {"manifest_version":3,"name":"Test","version":"1","permissions":["declarativeNetRequest"],
             "declarative_net_request":{"rule_resources":[{"id":"default","enabled":true,"path":"rules.json"}]}}
            """.trimIndent()
        )
        files.resolve("rules.json").writeText(rules)
        NxrPermissions.writePolicy(ext, policy)
        return DnrBridge.compileExtension("test-extension", root)
    }

    private fun blocks(rules: DnrBridge.Rules, host: String, origin: String, site: String, kind: String, isPrivate: Boolean): Boolean {
        val request = requireNotNull(DnrBridge.Request.from("https://$host/", "https://$origin/", "https://$site/", kind, "GET"))
        return rules.blocks(request, isPrivate)
    }

    @Test fun blocksSubdomainsAndHonorsScopeAndAllowPriority() {
        val rules = requireNotNull(compile(
            """
            [{"id":1,"action":{"type":"block"},"condition":{"urlFilter":"||ads.example^","resourceTypes":["script"]}},
             {"id":2,"action":{"type":"allow"},"condition":{"requestDomains":["cdn.ads.example"],"initiatorDomains":["site.example"]}}]
            """.trimIndent(),
            NxrPermissions.Policy(deniedHosts = setOf("excluded.example"))
        ))
        assertTrue(blocks(rules, "video.ads.example", "site.example", "site.example", "script", false))
        assertTrue(blocks(rules, "cdn.ads.example", "other.example", "site.example", "script", false))
        assertFalse(blocks(rules, "cdn.ads.example", "site.example", "site.example", "script", false))
        assertFalse(blocks(rules, "ads.example.net", "site.example", "site.example", "script", false))
        assertFalse(blocks(rules, "ads.example", "site.example", "site.example", "image", false))
        assertFalse(blocks(rules, "ads.example", "site.example", "excluded.example", "script", false))
        assertFalse(blocks(rules, "ads.example", "site.example", "site.example", "script", true))
    }

    private val siteAccess = NxrPermissions.Policy(grantedHostPatterns = listOf("https://*.example/*"))

    private fun modify(
        rules: DnrBridge.Rules, url: String, initiator: String = "https://site.example/", kind: String = "script",
        isPrivate: Boolean = false
    ): DnrBridge.Change? {
        val request = requireNotNull(DnrBridge.Request.from(url, initiator, initiator, kind, "GET"))
        return rules.modify(request, isPrivate)
    }

    @Test fun upgradesSchemeWithoutHostAccessAndHonorsAllow() {
        val rules = requireNotNull(compile(
            """
            [{"id":1,"priority":1,"action":{"type":"upgradeScheme"},"condition":{"requestDomains":["plain.example"]}},
             {"id":2,"priority":2,"action":{"type":"allow"},"condition":{"requestDomains":["keep.plain.example"]}}]
            """.trimIndent()
        ))
        assertTrue(rules.hasModifiers)
        assertEquals("https://plain.example/a.js?x=1", modify(rules, "http://plain.example/a.js?x=1")?.redirectUrl)
        // Already HTTPS: nothing to do.
        assertNull(modify(rules, "https://plain.example/a.js"))
        // An allow rule of higher priority cancels it.
        assertNull(modify(rules, "http://keep.plain.example/a.js"))
    }

    @Test fun redirectNeedsHostAccessToRequestAndInitiator() {
        val json = """
            [{"id":1,"action":{"type":"redirect","redirect":{"url":"https://cdn.example/stub.js"}},
              "condition":{"urlFilter":"||ads.example^","resourceTypes":["script"]}}]
        """.trimIndent()
        val withoutAccess = requireNotNull(compile(json))
        assertNull(modify(withoutAccess, "https://ads.example/tag.js"))

        val withAccess = requireNotNull(compile(json, siteAccess))
        assertEquals("https://cdn.example/stub.js", modify(withAccess, "https://ads.example/tag.js")?.redirectUrl)
        // Initiator outside the granted hosts: no redirect.
        assertNull(modify(withAccess, "https://ads.example/tag.js", initiator = "https://other.org/"))
        // Private tabs only when the user allowed the extension there.
        assertNull(modify(withAccess, "https://ads.example/tag.js", isPrivate = true))
    }

    @Test fun transformRemovesTrackingParamsAndKeepsTheRest() {
        val rules = requireNotNull(compile(
            """
            [{"id":1,"action":{"type":"redirect","redirect":{"transform":{"queryTransform":{
                "removeParams":["utm_source","fbclid"],
                "addOrReplaceParams":[{"key":"lang","value":"es","replaceOnly":true}]}}}},
              "condition":{"requestDomains":["shop.example"],"resourceTypes":["main_frame"]}}]
            """.trimIndent(),
            siteAccess
        ))
        val change = modify(rules, "https://shop.example/item?id=7&utm_source=x&lang=en&fbclid=y", kind = "main_frame")
        assertEquals("https://shop.example/item?id=7&lang=es", change?.redirectUrl)
        // Nothing to remove or replace: the URL would not change, so no redirect.
        assertNull(modify(rules, "https://shop.example/item?id=7", kind = "main_frame"))
    }

    @Test fun extensionPathOnlyForSubresources() {
        val rules = requireNotNull(compile(
            """
            [{"id":1,"action":{"type":"redirect","redirect":{"extensionPath":"/web_accessible_resources/noop.js"}},
              "condition":{"requestDomains":["ads.example"]}}]
            """.trimIndent(),
            siteAccess
        ))
        val target = modify(rules, "https://ads.example/tag.js")?.redirectUrl
        assertEquals(NxrWebResources.baseUrl("test-extension") + "web_accessible_resources/noop.js", target)
        assertNull(modify(rules, "https://ads.example/", kind = "main_frame"))
        assertNull(modify(rules, "https://ads.example/frame", kind = "sub_frame"))
    }

    @Test fun modifyHeadersSetsAndRemovesButNeverTouchesProtectedHeaders() {
        val rules = requireNotNull(compile(
            """
            [{"id":1,"priority":2,"action":{"type":"modifyHeaders","requestHeaders":[
                {"header":"X-Requested-With","operation":"remove"},
                {"header":"DNT","operation":"set","value":"1"}]},
              "condition":{"requestDomains":["api.example"]}},
             {"id":2,"priority":1,"action":{"type":"modifyHeaders","requestHeaders":[
                {"header":"dnt","operation":"set","value":"0"}]},
              "condition":{"requestDomains":["api.example"]}},
             {"id":3,"action":{"type":"modifyHeaders","requestHeaders":[
                {"header":"Host","operation":"set","value":"evil.example"}]},
              "condition":{"requestDomains":["api.example"]}},
             {"id":4,"action":{"type":"modifyHeaders","requestHeaders":[
                {"header":"Sec-Fetch-Site","operation":"remove"}]},
              "condition":{"requestDomains":["api.example"]}},
             {"id":5,"action":{"type":"modifyHeaders","requestHeaders":[
                {"header":"X-Bad","operation":"set","value":"a\r\nInjected: 1"}]},
              "condition":{"requestDomains":["api.example"]}}]
            """.trimIndent(),
            siteAccess
        ))
        val headers = requireNotNull(modify(rules, "https://api.example/v1", kind = "xmlhttprequest")).headers
            .associate { it.name to it.value }
        // Higher priority wins for the same header; protected, sec-* and CRLF values are dropped.
        assertEquals(mapOf("x-requested-with" to null, "dnt" to "1"), headers)
    }

    @Test fun skipsASetWhoseExceptionsCannotBeEnforced() {
        assertNull(compile(
            """
            [{"id":1,"action":{"type":"block"},"condition":{"urlFilter":"||ads.example^"}},
             {"id":2,"action":{"type":"allow"},"condition":{"regexFilter":"^https://ads[.]example/allowed"}}]
            """.trimIndent()
        ))
    }
}
