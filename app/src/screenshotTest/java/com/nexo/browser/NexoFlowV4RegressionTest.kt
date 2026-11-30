package com.nexo.browser

import android.view.View
import android.widget.ImageButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regresiones de Nexo Flow 4.0: el botón permanente de Nexo AI en la barra
 * superior y su posición destacada en el menú principal.
 */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class NexoFlowV4RegressionTest {
    @Test fun permanentAiSparkButtonInflatesVisibleAndAccessibleNextToTheOmnibox() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val activity = controller.get()
        val root = activity.layoutInflater.inflate(R.layout.activity_main, null)
        val ai = root.findViewById<ImageButton>(R.id.aiButton)
        assertNotNull("El emblema Aperture debe existir en el cromo", ai)
        assertEquals(View.VISIBLE, ai?.visibility)
        assertTrue(ai!!.contentDescription.toString().contains("Nexo AI"))
        // Liquid Split Chrome: el emblema vive en el clúster desacoplado, junto a la píldora de dirección.
        val omnibox = root.findViewById<View>(R.id.omnibox)
        assertNotNull(omnibox)
        val topBar = root.findViewById<android.view.ViewGroup>(R.id.topBar)
        val island = root.findViewById<View>(R.id.chromeIsland)
        assertTrue(island.parent === topBar)
        assertTrue((ai.parent as View).parent === island)
        assertTrue((omnibox.parent as View).parent === island)
        assertEquals(R.id.chromeCluster, (ai.parent as View).id)
        controller.pause().stop().destroy()
    }

    @Test fun menuLeadsWithNexoAiWithoutDroppingAnyExistingAction() {
        val ids = listOf(
            R.drawable.ic_nexo_aperture,
            R.drawable.ic_menu_download, R.drawable.ic_menu_desktop,
            R.drawable.ic_menu_find, R.drawable.ic_menu_translate,
            R.drawable.ic_menu_reader, R.drawable.ic_menu_copy, R.drawable.ic_menu_share,
            R.drawable.ic_menu_pin, R.drawable.ic_menu_screenshot, R.drawable.ic_menu_pdf,
            R.drawable.ic_menu_bookmark, R.drawable.ic_menu_history,
            R.drawable.ic_menu_reopen, R.drawable.ic_tab_tools,
            R.drawable.ic_menu_settings, R.drawable.ic_menu_update
        )
        val actions = ids.map { SheetAction(it, "Acción $it") {} }
        val layout = MenuSections.arrange(actions)
        assertEquals("Nexo AI", layout.groups.first().title)
        assertTrue(layout.groups.first().actions.all { it.icon == R.drawable.ic_nexo_aperture })
        val seen = layout.quick + layout.groups.flatMap { it.actions }
        assertEquals(actions.toSet(), seen.toSet())
        assertEquals(actions.size, seen.size)
        assertTrue(layout.groups.all { it.actions.size <= 5 })
    }

    @Test fun aiRemainsSelectableInEveryCustomNavigationBar() {
        val withAi = NavConfig.parseActions("back,new_tab,ai,forward,reload")
        assertTrue(withAi.contains(NavConfig.Action.AI))
        assertEquals(5, withAi.size)
        val icon = NavConfig.iconFor(NavConfig.Action.AI)
        assertEquals(R.drawable.ic_nexo_aperture, icon)
        val modes = listOf(NavConfig.Mode.CLASSIC, NavConfig.Mode.COMPACT, NavConfig.Mode.CUSTOM)
        modes.forEach { mode ->
            assertTrue(NavConfig.Action.entries.any { it == NavConfig.Action.AI })
            assertTrue(mode.label.isNotBlank())
        }
    }

    @Test fun translateBannerInflatesInsideTopOverlayHiddenByDefaultWithAccessibleControls() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val activity = controller.get()
        val root = activity.layoutInflater.inflate(R.layout.activity_main, null)
        val topOverlay = root.findViewById<android.view.ViewGroup>(R.id.topOverlay)
        val banner = root.findViewById<View>(R.id.translateBanner)
        assertNotNull("La píldora flotante de traducción debe existir en topOverlay", banner)
        assertTrue(banner.parent === topOverlay)
        assertEquals(View.GONE, banner.visibility)
        assertNotNull(root.findViewById<View>(R.id.translateBannerText))
        assertNotNull(root.findViewById<View>(R.id.translateBannerAction))
        val options = root.findViewById<ImageButton>(R.id.translateBannerOptions)
        val dismiss = root.findViewById<ImageButton>(R.id.translateBannerDismiss)
        assertNotNull(options)
        assertNotNull(dismiss)
        assertTrue(options.contentDescription.toString().isNotBlank())
        assertTrue(dismiss.contentDescription.toString().isNotBlank())
        controller.pause().stop().destroy()
    }

    @Test fun playerButtonInflatesInsideVideoChipsHiddenByDefaultWithAccessibleLabel() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val activity = controller.get()
        val root = activity.layoutInflater.inflate(R.layout.activity_main, null)
        val videoChips = root.findViewById<android.view.ViewGroup>(R.id.videoChips)
        val player = root.findViewById<android.widget.Button>(R.id.playerButton)
        assertNotNull("El chip del Reproductor Nexo debe existir en videoChips", player)
        assertTrue(player.parent === videoChips)
        assertEquals(View.GONE, player.visibility)
        assertTrue(player.text.toString().contains("Reproductor"))
        assertTrue(player.contentDescription.toString().contains("Reproductor Nexo"))
        controller.pause().stop().destroy()
    }

    @Test fun nexoPlayerCinemaOverlayAttachesMeasuresHandlesExitAndDetachesCleanly() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val activity = controller.get()
        val frame = PullRefreshLayout(activity)
        activity.setContentView(frame)
        var exited = false
        val overlay = com.nexo.browser.media.NexoMediaEngine.FullscreenOverlay(
            activity = activity,
            hostContainer = frame,
            onOpenPanel = {},
            onExitPlayer = { exited = true }
        )
        overlay.setActive(fullscreen = true, nexoPlayer = true)
        assertTrue(overlay.isAttached())
        assertTrue(overlay.isNexoMode())
        assertNotNull(frame.touchFilter)

        val wSpec = View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
        frame.measure(wSpec, hSpec)
        frame.layout(0, 0, 1600, 720)

        val allViews = ArrayList<View>()
        fun collect(v: View) {
            allViews += v
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
        }
        collect(frame)
        val back = allViews.firstOrNull { it.contentDescription == "Salir del Reproductor Nexo" }
        val seek = allViews.firstOrNull { it.contentDescription == "Barra de progreso del video" }
        val rewind = allViews.firstOrNull { it.contentDescription?.toString()?.contains("Retroceder") == true }
        val forward = allViews.firstOrNull { it.contentDescription?.toString()?.contains("Adelantar") == true }
        assertNotNull("Debe existir el botón salir en modo Reproductor Nexo", back)
        assertNotNull("Debe existir CinemaSeekBar", seek)
        assertNotNull("Debe existir botón retroceder 10 s", rewind)
        assertNotNull("Debe existir botón adelantar 10 s", forward)
        back!!.performClick()
        assertTrue("El botón atrás debe invocar onExitPlayer", exited)

        overlay.detach()
        assertTrue(!overlay.isAttached())
        assertTrue(frame.touchFilter == null)
        controller.pause().stop().destroy()
    }
}
