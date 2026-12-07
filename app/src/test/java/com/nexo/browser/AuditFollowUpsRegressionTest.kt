package com.nexo.browser

import com.nexo.browser.shield.FilterLists
import com.nexo.browser.shield.ShieldDecision
import com.nexo.browser.shield.ShieldPolicy
import com.nexo.browser.shield.ShieldSettings
import com.nexo.browser.shield.ShieldStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pruebas de regresión JVM para los pendientes de auditoría:
 * - SEC-07: almacenamiento cifrado/aislado de `aiConfig.apiKey` en [ShieldStore].
 * - PS-04: etiquetado por categoría de listas descargadas (`easylist-cookie`, `nocoin-miners`).
 * - PERF-21: migración desde `nexo_glass.preferences_pb` sin dependencia de DataStore.
 */
class AuditFollowUpsRegressionTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun shieldStoreMigratesAndKeepsAiApiKeyOutOfPlaintextStorageJson() {
        val dir = temp.newFolder("shield_sec07")
        val legacyJson = JSONObject().put(
            "aiConfig",
            JSONObject()
                .put("enabled", true)
                .put("provider", "openai")
                .put("apiKey", "sk-legacy-secret-99999")
        )
        File(dir, "storage.json").writeText(legacyJson.toString())

        var vaultValue = ""
        val fakeVault = object : ShieldStore.KeyVault {
            override fun get(): String = vaultValue
            override fun set(value: String): Boolean {
                vaultValue = value.trim()
                return true
            }
        }

        val store = ShieldStore(dir, fakeVault)
        assertEquals("sk-legacy-secret-99999", vaultValue)
        val readBack = store.get("aiConfig").getJSONObject("aiConfig")
        assertEquals("sk-legacy-secret-99999", readBack.optString("apiKey"))

        // Actualizar únicamente la clave API debe notificar listeners y nunca escribir texto plano a disco
        var notifiedKey = ""
        store.addListener { changes ->
            notifiedKey = changes.optJSONObject("aiConfig")
                ?.optJSONObject("newValue")
                ?.optString("apiKey")
                .orEmpty()
        }
        store.set(
            JSONObject().put(
                "aiConfig",
                JSONObject()
                    .put("enabled", true)
                    .put("provider", "openai")
                    .put("apiKey", "sk-updated-secret-12345")
            )
        )
        assertEquals("sk-updated-secret-12345", vaultValue)
        assertEquals("sk-updated-secret-12345", notifiedKey)

        // Esperar al escritor de fondo y comprobar el disco
        Thread.sleep(150L)
        val diskText = File(dir, "storage.json").readText()
        assertFalse("storage.json no debe contener la clave antigua", diskText.contains("sk-legacy-secret-99999"))
        assertFalse("storage.json no debe contener la clave nueva", diskText.contains("sk-updated-secret-12345"))

        // Eliminar aiConfig o clearAll debe vaciar el almacén seguro
        store.remove(listOf("aiConfig"))
        assertEquals("", vaultValue)
    }

    @Test
    fun filterListCategoryTaggingAllowsGranularDisablingOfAnnoyancesAndMiners() {
        assertEquals(FilterLists.ListCategory.ANNOYANCES, FilterLists.categoryOf("easylist-cookie"))
        assertEquals(FilterLists.ListCategory.MINERS, FilterLists.categoryOf("nocoin-miners"))
        assertEquals(FilterLists.ListCategory.TRACKING, FilterLists.categoryOf("easyprivacy"))
        assertEquals(FilterLists.ListCategory.THREATS, FilterLists.categoryOf("ubo-badware"))
        assertEquals(FilterLists.ListCategory.GENERAL, FilterLists.categoryOf("easylist"))

        val bundled = FilterLists.Bundled(
            adDomains = listOf("ads.example.test"),
            trackerDomains = emptyList(),
            popupDomains = emptyList(),
            cosmeticRules = listOf("news.example##.ad-slot")
        )
        val texts = mapOf(
            "easylist-cookie" to """
                ||consent-banner.example^
                news.example##.cookie-wall-overlay
            """.trimIndent(),
            "nocoin-miners" to """
                ||hidden-miner.example^
                /cryptominer-worker.js
            """.trimIndent()
        )
        val built = FilterLists.build(bundled, texts)

        // Con todo activado: bloquea molestias, mineros y anuncios
        val allOn = ShieldSettings(annoyancesEnabled = true, cryptominerEnabled = true)
        assertEquals(
            ShieldDecision.Block,
            ShieldPolicy.decide(built.network, allOn, emptyList(), "https://consent-banner.example/sdk.js", "script", "news.example", "https://news.example/")
        )
        assertEquals(
            ShieldDecision.Block,
            ShieldPolicy.decide(built.network, allOn, emptyList(), "https://hidden-miner.example/m.js", "script", "news.example", "https://news.example/")
        )
        assertTrue(built.annoyanceCosmetic.forHost("news.example").selectors.contains(".cookie-wall-overlay"))
        assertFalse(built.cosmetic.forHost("news.example").selectors.contains(".cookie-wall-overlay"))

        // Al desactivar molestias y criptomineros: ambos dejan de bloquearse mientras anuncios generales siguen bloqueados
        val selectiveOff = ShieldSettings(annoyancesEnabled = false, cryptominerEnabled = false)
        assertEquals(
            ShieldDecision.Allow,
            ShieldPolicy.decide(built.network, selectiveOff, emptyList(), "https://consent-banner.example/sdk.js", "script", "news.example", "https://news.example/")
        )
        assertEquals(
            ShieldDecision.Allow,
            ShieldPolicy.decide(built.network, selectiveOff, emptyList(), "https://hidden-miner.example/m.js", "script", "news.example", "https://news.example/")
        )
        assertEquals(
            ShieldDecision.Block,
            ShieldPolicy.decide(built.network, selectiveOff, emptyList(), "https://ads.example.test/banner.js", "script", "news.example", "https://news.example/")
        )
    }

    @Test
    fun glassPreferencesExtractsLegacyDataStoreProtobufValue() {
        val fakePbSubtle = "\u000a\u0013\u000a\u0009intensity\u0012\u0008*\u0006SUBTLE".toByteArray(Charsets.ISO_8859_1)
        val fakePbMax = "\u000a\u0014\u000a\u0009intensity\u0012\u0009*\u0007MAXIMUM".toByteArray(Charsets.ISO_8859_1)
        assertEquals(GlassIntensity.SUBTLE, GlassPreferences.extractLegacyIntensity(fakePbSubtle))
        assertEquals(GlassIntensity.MAXIMUM, GlassPreferences.extractLegacyIntensity(fakePbMax))
        assertNull(GlassPreferences.extractLegacyIntensity(ByteArray(0)))
        assertNull(GlassPreferences.extractLegacyIntensity("unrelated-content".toByteArray()))
    }
}
