package com.nexo.browser

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Spinner
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** Real View measurement and insets, independent of Gecko native startup or network. */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class UiThemeRegressionTest {
    private fun measure(view: View, widthDp: Int, heightDp: Int = 800) {
        val d = view.resources.displayMetrics.density
        view.measure(View.MeasureSpec.makeMeasureSpec((widthDp * d).toInt(), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((heightDp * d).toInt(), View.MeasureSpec.EXACTLY))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun capture(view: View, name: String) {
        val output = System.getProperty("nexo.shots") ?: return
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(output).mkdirs()
        File(output, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun views(parent: ViewGroup): Sequence<View> = sequence {
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            yield(child)
            if (child is ViewGroup) yieldAll(views(child))
        }
    }

    @Test fun homeToolsRespectPreferencesPrivateTabsAndLargeText() {
        RuntimeEnvironment.setFontScale(1.5f)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        val actions = mutableListOf<String>()
        val page = StartPageView(a, onOpen = {}, onPrivate = {}, onShield = {}, onExtensions = {}, onAction = { actions.add(it) })
        a.setContentView(page)
        page.visibility = View.VISIBLE
        fun tools() = views(page).filterIsInstance<android.widget.TextView>()
            .filter { it.text == "Nexo AI" || it.text == "Historial" }.toList()
        page.render(false)
        measure(page, 360)
        assertEquals(2, tools().size)
        tools().forEach {
            assertTrue(it.height >= NexoUi.dp(a, 48f))
            assertEquals(0, it.layout.getEllipsisCount(0))
            it.performClick()
        }
        assertEquals(listOf("ai", "history"), actions)
        capture(page, "home-large-text")
        page.render(true)
        assertTrue(tools().isEmpty())
        StartPageView.saveConfig(a, StartPageView.readConfig(a).copy(showTools = false))
        page.render(false)
        assertTrue(tools().isEmpty())
        controller.pause().stop().destroy()
    }

    @Test fun aiHomeDraftPreservesUserInputAndNewChatReturnsFromSettings() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        a.setContentView(FrameLayout(a))
        val ai = com.nexo.browser.ai.NexoAiController
        ai.initializeForTest(File(a.cacheDir, "home-draft.json"))
        // A screenshot suite may already have seeded web tabs in this process.
        val tab = TabManager.activeTab()
        val previousUrl = tab?.url
        try {
            tab?.url = BrowserPrefs.NEXO_HOME
            com.nexo.browser.ai.NexoAiSheet.show(a)
        } finally {
            if (tab != null && previousUrl != null) tab.url = previousUrl
        }
        ShadowLooper.idleMainLooper()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        val root = dialog.window!!.decorView as ViewGroup
        fun action(label: String) = views(root).firstOrNull { it.isShown && it.contentDescription?.startsWith(label) == true }
            ?: error("No se encontró la acción $label en Nexo AI")
        capture(root, "ai-home-drafts")
        val prompt = views(root).filterIsInstance<android.widget.EditText>().first { it.isShown }
        action("Redactar.").performClick()
        assertTrue(prompt.text.startsWith("Ayúdame a redactar"))
        prompt.setText("Mi borrador")
        action("Planificar.").performClick()
        assertEquals("Mi borrador", prompt.text.toString())
        assertTrue(ai.snapshot().activeConversation?.messages.isNullOrEmpty())
        action("Configurar Nexo AI.").performClick()
        ShadowLooper.idleMainLooper()
        assertFalse(prompt.isShown)
        action("Nuevo chat de Nexo AI").performClick()
        ShadowLooper.idleMainLooper()
        assertTrue(prompt.isShown)
        dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun settingsRespectAllModesAndTwoHundredPercentFont() {
        RuntimeEnvironment.setFontScale(2f)
        val app = RuntimeEnvironment.getApplication()
        for (mode in listOf(BrowserPrefs.THEME_LIGHT, BrowserPrefs.THEME_MIDNIGHT, BrowserPrefs.THEME_OLED, BrowserPrefs.THEME_SYSTEM)) {
            BrowserPrefs.setTheme(app, mode)
            val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
            val activity = controller.get()
            val root = activity.findViewById<View>(R.id.settingsRoot)
            measure(root, 360)
            val density = activity.resources.displayMetrics.density
            // UI 7.0: Tema y Acento son selectores en vivo; el antiguo Spinner queda oculto.
            assertEquals(View.GONE, activity.findViewById<Spinner>(R.id.themeSpinner).visibility)
            val themeSelector = activity.findViewById<View>(R.id.themeSegmented)
            assertTrue("Theme selector must keep 48dp targets", themeSelector.height >= 48 * density)
            val swatches = activity.findViewById<android.view.ViewGroup>(R.id.accentSwatches)
            assertEquals(BrowserPrefs.ACCENTS.size, swatches.childCount)
            for (i in 0 until swatches.childCount) {
                val sw = swatches.getChildAt(i)
                val lp = sw.layoutParams as android.view.ViewGroup.MarginLayoutParams
                assertTrue("Accent swatch touch area ≥ 48dp", sw.width + lp.marginEnd >= 48 * density - 1)
            }
            // Guardado automático: ya no existe un botón estático inferior.
            assertEquals(0, activity.resources.getIdentifier("saveSettingsButton", "id", activity.packageName))
            val visibleSpinner = activity.findViewById<Spinner>(R.id.searchSpinner)
            assertNotNull(visibleSpinner.selectedView)
            assertTrue("Spinner must grow with its text", visibleSpinner.height >= visibleSpinner.selectedView.measuredHeight)
            assertTrue(visibleSpinner.height >= 48 * density)
            for (buttonId in listOf(R.id.perfLogButton, R.id.transferProfileButton, R.id.checkUpdatesButton, R.id.resetSettingsButton)) {
                val btn = activity.findViewById<Button>(buttonId)
                assertNotNull(btn.background)
                assertFalse(btn.isAllCaps)
                assertTrue(btn.height >= 44 * activity.resources.displayMetrics.density)
            }
            val threeTiles = NexoSheets.primaryActions(activity, listOf(
                SheetAction(R.drawable.ic_nav_add, "Nueva pestaña") {},
                SheetAction(R.drawable.ic_menu_private, "Privada") {},
                SheetAction(R.drawable.ic_menu_burner, "Burner", subtitle = "Aislada + correo") {}
            )) {}
            measure(threeTiles, 360, 140)
            assertTrue(threeTiles.measuredHeight >= 76 * activity.resources.displayMetrics.density)
            assertTrue(ThemeManager.palette(activity).isDark == (mode != BrowserPrefs.THEME_LIGHT &&
                (mode != BrowserPrefs.THEME_SYSTEM || app.resources.configuration.uiMode and 0x30 == 0x20)))
            capture(root, "settings-$mode-font200")
            controller.pause().stop().destroy()
        }
    }

    @Test fun safeAreasCombineKeyboardAndCutoutOnce() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        ThemeManager.applyWindow(a)
        a.setContentView(FrameLayout(a))
        val content = a.findViewById<View>(android.R.id.content)
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 24, 0, 20))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(30, 0, 10, 0))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 200)).build()
        repeat(2) { ViewCompat.dispatchApplyWindowInsets(content, insets) }
        assertEquals(30, content.paddingLeft)
        assertEquals(10, content.paddingRight)
        assertEquals(24, content.paddingTop)
        assertEquals(200, content.paddingBottom)
        val closed = WindowInsetsCompat.Builder(insets).setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE).build()
        ViewCompat.dispatchApplyWindowInsets(content, closed)
        assertEquals(20, content.paddingBottom)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [29, 35]) fun webFitsBetweenRealControlsAndKeepsSystemSpaceWhenCollapsed() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        val root = a.layoutInflater.inflate(R.layout.activity_main, null)
        val frame = root.findViewById<PullRefreshLayout>(R.id.browserFrame)
        val top = root.findViewById<View>(R.id.topOverlay)
        val chrome = root.findViewById<View>(R.id.bottomChrome)
        val dock = root.findViewById<View>(R.id.browserDock)
        val status = NexoUi.dp(a, 38f)
        val nav = NexoUi.dp(a, 48f)
        fun layout(bottom: Int, hidden: Boolean = false, home: Boolean = false, fullscreen: Boolean = false) {
            // Primero se mide el cromo, después se aplican sus medidas al viewport.
            repeat(3) {
                frame.fitBrowserViewport(top, chrome, status, bottom, home, hidden, fullscreen)
                measure(root, 360)
            }
        }

        for (mode in listOf(View.GONE, View.VISIBLE)) {
            dock.visibility = mode
            for (bottom in listOf(nav, NexoUi.dp(a, 290f), nav)) {
                layout(bottom)
                assertEquals(status, frame.top)
                assertEquals(chrome.top, frame.bottom)
                assertTrue(chrome.paddingBottom >= bottom)
                assertTrue(frame.height > 0)
            }
        }
        dock.visibility = View.GONE
        layout(nav, hidden = true)
        assertEquals(root.height - nav, frame.bottom)
        root.findViewById<View>(R.id.findBar).visibility = View.VISIBLE
        layout(nav)
        assertEquals(top.bottom, frame.top)
        assertTrue(frame.top > status)
        layout(nav, home = true)
        assertEquals(0, frame.top)
        assertEquals(root.height, frame.bottom)
        assertEquals(status, frame.topInsetPx)
        layout(nav, fullscreen = true)
        assertEquals(0, frame.top)
        assertEquals(0, frame.topInsetPx)
        assertEquals(root.height, frame.bottom)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [29, 35]) fun suggestionsScrollWithoutPushingAddressBarBehindLandscapeKeyboard() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        val root = a.layoutInflater.inflate(R.layout.activity_main, null)
        val frame = root.findViewById<PullRefreshLayout>(R.id.browserFrame)
        val top = root.findViewById<View>(R.id.topOverlay)
        val chrome = root.findViewById<View>(R.id.bottomChrome)
        val stage = root.findViewById<View>(R.id.chromeStage)
        val panel = root.findViewById<ViewGroup>(R.id.omniboxSuggestions)
        val scroll = MaxHeightScrollView(a, NexoUi.dp(a, 280f))
        scroll.addView(View(a).apply { minimumHeight = NexoUi.dp(a, 460f) })
        panel.addView(scroll, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        panel.visibility = View.VISIBLE
        root.findViewById<View>(R.id.browserDock).visibility = View.GONE
        val status = NexoUi.dp(a, 24f)
        val ime = NexoUi.dp(a, 186f)
        repeat(3) {
            frame.fitBrowserViewport(top, chrome, status, ime, false, false, false)
            measure(root, 740, 360)
        }
        assertTrue(chrome.top >= status)
        assertTrue(scroll.height > 0 && scroll.canScrollVertically(1))
        assertTrue(stage.height >= NexoUi.dp(a, 56f))
        assertTrue(chrome.top + stage.bottom <= root.height - ime)
        assertEquals(chrome.top + stage.top, frame.bottom)
        controller.pause().stop().destroy()
    }

    @Test fun bottomSheetKeepsLastActionReachableWithKeyboardAndCutout() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        val content = View(a).apply { minimumHeight = NexoUi.dp(a, 1200f) }
        val dialog = NexoSheets.show(a, content)
        val scroll = content.parent as View
        val sheet = scroll.parent as View
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 48, 0, 96))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(60, 72, 0, 0))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 530)).build()
        repeat(2) { ViewCompat.dispatchApplyWindowInsets(sheet, insets) }
        measure(sheet, 360)
        assertEquals(60, sheet.paddingLeft)
        assertEquals(72 + NexoUi.dp(a, 10f), sheet.paddingTop)
        assertEquals(530 + NexoUi.dp(a, 16f), sheet.paddingBottom)
        assertTrue(scroll.bottom <= sheet.height - sheet.paddingBottom)
        assertTrue(scroll.height > 0 && scroll.canScrollVertically(1))
        scroll.scrollTo(0, content.height)
        assertEquals(content.height, scroll.scrollY + scroll.height)
        dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun tabListEndsAboveUndoAndKeyboardEvenAfterRotation() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        TabSwitcher.show(a) {}
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        val root = dialog.window!!.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val grid = views(root).filterIsInstance<androidx.recyclerview.widget.RecyclerView>().first()
        val undo = views(root).filterIsInstance<android.widget.TextView>().first { it.text == "Deshacer" }
        val add = views(root).first { it.contentDescription == "Abrir una nueva pestaña" }
        fun bounds(view: View) = android.graphics.Rect().also {
            view.getDrawingRect(it)
            root.offsetDescendantRectToMyCoords(view, it)
        }
        fun layout(width: Int, height: Int, keyboard: Int) {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 48, 0, 96))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard)).build()
            ViewCompat.dispatchApplyWindowInsets(root, insets)
            repeat(2) { measure(root, width, height) }
        }
        layout(360, 800, 0)
        val initialHeight = grid.height
        (undo.parent as View).visibility = View.VISIBLE
        layout(360, 800, 480)
        assertTrue(grid.height in 1 until initialHeight)
        assertTrue(bounds(grid).bottom <= bounds(undo).top)
        assertTrue(bounds(add).bottom <= root.height - 480)
        views(root).first { it.contentDescription == "Buscar pestañas" }.performClick()
        layout(740, 360, 380)
        assertTrue("La búsqueda debe dejar espacio a las pestañas al girar", grid.height > 0)
        assertTrue(bounds(grid).bottom <= root.height - 380)
        layout(740, 360, 0)
        assertTrue(add.isShown)
        assertTrue(bounds(add).bottom <= root.height - 96)
        dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun adaptiveSheetKeepsComposerAboveKeyboardInShortWindow() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        fun block(dp: Float) = android.widget.TextView(a).apply { minimumHeight = NexoUi.dp(a, dp) }
        val header = block(48f)
        val footer = block(56f)
        val (dialog, scroll) = NexoSheets.showFixed(a, header, block(600f), footer)
        val sheet = scroll.parent as View
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 48, 0, 96))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 328)).build()
        ViewCompat.dispatchApplyWindowInsets(sheet, insets)
        measure(sheet, 640, 360)
        assertTrue(header.top >= 48)
        assertTrue("El cuerpo debe seguir siendo desplazable", scroll.height > 0 && scroll.canScrollVertically(1))
        assertTrue(scroll.bottom <= footer.top)
        assertEquals(NexoUi.dp(a, 56f), footer.height)
        assertTrue(footer.bottom <= sheet.height - 328)
        dialog.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun tabletColumnAndSheetHaveBoundedWidths() {
        RuntimeEnvironment.setQualifiers("w1000dp-h900dp-xhdpi")
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        ThemeManager.applyWindow(a)
        val column = ContentColumn(a)
        measure(column, 1000)
        assertEquals((720 * a.resources.displayMetrics.density).toInt(), column.measuredWidth)
        val content = NexoUi.column(a).apply { addView(NexoUi.chip(a, "Portugués de Brasil", true) {}) }
        val sheet = NexoSheets.show(a, content)
        ShadowLooper.idleMainLooper()
        assertEquals((640 * a.resources.displayMetrics.density).toInt(), sheet.window!!.attributes.width)
        capture(sheet.window!!.decorView, "sheet-tablet")
        sheet.dismiss()
        controller.pause().stop().destroy()
    }

    @Test fun legacyAccentsMigrateAndPaletteIsCachedPerTheme() {
        val app = RuntimeEnvironment.getApplication()
        BrowserPrefs.setTheme(app, BrowserPrefs.THEME_LIGHT)
        // Un acento de UI 6.x (dinámico) se migra al Monocromo adulto de UI 7.0.
        BrowserPrefs.setAccent(app, "dynamic")
        assertEquals(BrowserPrefs.ACCENT_MONO, BrowserPrefs.accent(app))
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        assertEquals(BrowserColors.create(BrowserColors.MONOCHROME, false), ThemeManager.palette(a))
        assertSame(ThemeManager.palette(a), ThemeManager.palette(a))
        val key = ThemeManager.themeKey(a)
        BrowserPrefs.setTheme(app, BrowserPrefs.THEME_OLED)
        assertNotEquals(key, ThemeManager.themeKey(a))
        assertTrue(ThemeManager.palette(a).isAmoled)
        controller.pause().stop().destroy()
    }

    @Test fun miniPlayerHasItsOwnAccessibleAction() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        val mini = Button(a).apply { id = R.id.miniPlayerButton }
        CaptionsUi.styleChip(a, mini, false)
        assertEquals("Abrir mini reproductor", mini.contentDescription)
        controller.pause().stop().destroy()
    }

    @Test @Config(sdk = [29, 35]) fun nativeDialogAccentMatchesViewTokens() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val a = controller.get()
        for (mode in listOf(BrowserPrefs.THEME_LIGHT, BrowserPrefs.THEME_MIDNIGHT)) {
            BrowserPrefs.setTheme(app, mode)
            for (accent in BrowserPrefs.ACCENTS) {
                BrowserPrefs.setAccent(app, accent)
                ThemeManager.applyWindow(a)
                val value = android.util.TypedValue()
                assertTrue(a.theme.resolveAttribute(android.R.attr.colorAccent, value, true))
                val color = if (value.resourceId == 0) value.data else a.getColor(value.resourceId)
                assertEquals(ThemeManager.palette(a).accent, color)
            }
        }
        controller.pause().stop().destroy()
    }

    @Test fun systemModeFollowsAndroidWithoutReplacingTheSavedChoice() {
        val app = RuntimeEnvironment.getApplication()
        BrowserPrefs.setTheme(app, BrowserPrefs.THEME_SYSTEM)
        for (dark in listOf(true, false)) {
            RuntimeEnvironment.setQualifiers("w360dp-h800dp-" + (if (dark) "night" else "notnight") + "-xhdpi")
            val controller = Robolectric.buildActivity(Activity::class.java).setup()
            assertEquals(dark, ThemeManager.palette(controller.get()).isDark)
            assertEquals(BrowserPrefs.THEME_SYSTEM, BrowserPrefs.theme(app))
            controller.pause().stop().destroy()
        }
    }
}
