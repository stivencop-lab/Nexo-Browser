package com.nexo.browser

import android.content.Context
import android.net.Uri
import com.nexo.browser.engine.EngineContextElement
import com.nexo.browser.engine.EngineDownload
import com.nexo.browser.engine.EngineLoadRequest
import com.nexo.browser.engine.EngineMedia
import com.nexo.browser.engine.EngineObserver
import com.nexo.browser.engine.EngineSession
import com.nexo.browser.engine.EngineSessionState
import com.nexo.browser.engine.Engines
import com.nexo.browser.engine.LoadDecision
import com.nexo.browser.engine.MediaEvent
import com.nexo.browser.engine.ProcessExit
import com.nexo.browser.engine.SessionParams
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

object TabManager {
    private const val PRIVATE_LIVE_LIMIT = 8
    private const val ISOLATION_UNAVAILABLE =
        "Este teléfono no puede abrir pestañas privadas ni Burner aisladas: el motor no admite perfiles separados " +
            "y compartirían cookies con las normales."
    interface Listener {
        fun onActiveTabChanged(tab: BrowserTab, session: EngineSession)
        fun onTabChanged(tab: BrowserTab)
        fun onProgress(tab: BrowserTab, progress: Int, loading: Boolean)
        fun onTabCountChanged(count: Int)
        fun onMessage(message: String)
        fun onContextElement(tab: BrowserTab, element: EngineContextElement)

        /** Un sitio pidió (o dejó) pantalla completa, p. ej. el botón de YouTube. */
        fun onFullScreenChanged(tab: BrowserTab, fullScreen: Boolean) = Unit

        /** Aviso justo antes de dejar una pestaña activa (para guardar su última miniatura). */
        fun onBeforeTabSwitch(leaving: BrowserTab) = Unit

        /** true mientras el usuario edita en un campo nativo (omnibox o buscar en página). */
        fun isNativeInputFocused(): Boolean = false
    }

    private val tabs = CopyOnWriteArrayList<BrowserTab>()
    private var appContext: Context? = null
    private var listener: Listener? = null
    private var initialized = false
    private var activeId: String? = null
    private val activationHistory = java.util.ArrayDeque<String>()
    private val freezer by lazy { TabFreezeManager(::freezeIdleTabs) }
    private val crashTimes = mutableMapOf<String, java.util.ArrayDeque<Long>>()
    internal fun isExtensionStoreUrl(url: String?): Boolean =
        com.nexo.browser.extensions.hub.ExtensionStoreResolver.isExtensionStoreUrl(url)

    fun initialize(context: Context) {
        appContext = context.applicationContext
        AppContext.initialize(context)
        ExtensionManager.initialize(context)
        TranslatorManager.initialize(context)

        if (!initialized) {
            Engines.current.initialize(context.applicationContext)
            initialized = true
            restoreOrCreate()
        }

        notifyActive()
    }

    fun attach(newListener: Listener?) {
        listener = newListener
        if (newListener != null && initialized) {
            notifyActive()
            newListener.onTabCountChanged(tabs.size)
        }
    }

    fun detach(target: Listener) {
        if (listener === target) listener = null
    }

    fun allTabs(): List<BrowserTab> = tabs.toList()

    /**
     * El motor puede aislar pestañas privadas y Burner. Si no, no se abren:
     * se avisa en vez de crear una pestaña "privada" que comparta datos.
     */
    fun isolatedTabsAvailable(): Boolean {
        val available = Engines.current.supportsIsolatedTabs(requireContext())
        if (!available) listener?.onMessage(ISOLATION_UNAVAILABLE)
        return available
    }

    fun activeTab(): BrowserTab? =
        tabs.firstOrNull { it.id == activeId } ?: tabs.firstOrNull()

    fun activeSession(): EngineSession? = activeTab()?.session

    internal fun desktopModeActive(): Boolean =
        (activeSession() as? com.nexo.browser.engine.cefrium.CefriumEngineSession)?.isDesktopPresentation()
            ?: (activeTab()?.desktopMode == true)

    internal fun rememberScroll(session: EngineSession, scrollY: Int) {
        activeTab()?.takeIf { it.session === session }?.lastScrollY = scrollY.coerceAtLeast(0)
    }

    fun liveSessions(): List<EngineSession> =
        tabs.mapNotNull { it.session }

    fun tabForSession(session: EngineSession): BrowserTab? =
        tabs.firstOrNull { it.session === session }

    private fun isSafeAppNavigationUrl(url: String): Boolean =
        UrlSafety.isAppNavigable(url)

    private fun normalizeMobileUrl(
        url: String,
        desktopMode: Boolean
    ): String {
        if (desktopMode) return url

        val parsed =
            runCatching { Uri.parse(url) }
                .getOrNull()
                ?: return url

        val host =
            parsed.host
                ?.lowercase()
                ?: return url

        val youtube =
            host == "youtube.com" ||
                host == "www.youtube.com" ||
                host == "m.youtube.com"

        if (!youtube) return url

        val builder =
            parsed.buildUpon()
                .authority("m.youtube.com")
                .clearQuery()

        parsed.queryParameterNames
            .forEach { name ->
                parsed.getQueryParameters(name)
                    .forEach { value ->
                        val desktopFlag =
                            name.equals(
                                "app",
                                ignoreCase = true
                            ) &&
                            value.equals(
                                "desktop",
                                ignoreCase = true
                            )

                        if (!desktopFlag) {
                            builder.appendQueryParameter(
                                name,
                                value
                            )
                        }
                    }
            }

        return builder.build().toString()
    }

    fun createTab(
        url: String,
        isPrivate: Boolean = false,
        activate: Boolean = true,
        groupName: String? = null,
        burnerId: String? = null,
        networkProfile: TabNetworkProfile? = null
    ): BrowserTab? {
        if ((isPrivate || burnerId != null) && !isolatedTabsAvailable()) return null
        val initialUrl =
            if (isSafeAppNavigationUrl(url)) {
                url
            } else {
                listener?.onMessage("Nexo bloqueó un esquema de URL no permitido.")
                BrowserPrefs.homePage(requireContext())
            }

        val sibling = burnerId?.let { id -> tabs.firstOrNull { it.burnerId == id } }
        val tab = BrowserTab(
            url = initialUrl,
            title = if (isPrivate) "Pestaña privada" else "Nueva pestaña",
            isPrivate = isPrivate || burnerId != null,
            desktopMode = appContext?.let { BrowserPrefs.desktopDefault(it) } == true,
            groupName = TabGroupRules.name(groupName),
            burnerId = burnerId,
            burnerSeed = sibling?.burnerSeed ?: java.security.SecureRandom().nextInt(),
            networkProfile = if (sibling != null) sibling.networkProfile else networkProfile
        )

        tabs += tab
        listener?.onTabCountChanged(tabs.size)
        persist()

        if (activate) switchTo(tab.id)
        return tab
    }

    /** Pestaña normal traída de un respaldo o espacio de trabajo: se añade al final sin abrir sesión Chromium hasta usarse. */
    fun importTab(
        url: String,
        title: String,
        groupName: String?,
        desktopMode: Boolean,
        pinned: Boolean = false
    ): BrowserTab? {
        if (!UrlSafety.isWebUrl(url)) return null
        val tab = BrowserTab(
            url = url,
            title = title.ifBlank { url },
            groupName = TabGroupRules.name(groupName),
            desktopMode = desktopMode,
            pinned = pinned
        )
        tabs += tab
        listener?.onTabCountChanged(tabs.size)
        persist()
        return tab
    }

    fun applyNetwork(id: String, profile: TabNetworkProfile?) {
        val tab = tabs.firstOrNull { it.id == id } ?: return
        val route = profile?.validated()
        val affected = tab.burnerId?.let { burner -> tabs.filter { it.burnerId == burner } } ?: listOf(tab)
        affected.forEach { candidate ->
            candidate.session?.let { session ->
                session.flushState()
                closeSession(session)
            }
            candidate.session = null
            candidate.networkProfile = route
            candidate.networkState = "Preparando ruta"
            candidate.isLoading = false
            BrowserMediaController.removeTab(candidate.id)
        }
        affected.firstOrNull { it.id == activeId }?.let { switchTo(it.id, rememberPrevious = false) }
        persist()
    }

    /** Coloca [id] junto a [targetId] (antes o después): reordenar arrastrando en el selector. */
    fun moveTab(id: String, targetId: String, after: Boolean) {
        if (id == targetId) return
        val tab = tabs.firstOrNull { it.id == id } ?: return
        if (tabs.none { it.id == targetId }) return
        tabs.remove(tab)
        val index = tabs.indexOfFirst { it.id == targetId }
        tabs.add(if (after) index + 1 else index, tab)
        persist()
    }

    fun moveToGroup(id: String, name: String?) {
        tabs.firstOrNull { it.id == id }?.let {
            it.groupName = TabGroupRules.name(name); listener?.onTabChanged(it); persist()
        }
    }

    fun renameGroup(old: String, name: String?, privateMode: Boolean) {
        tabs.filter { it.isPrivate == privateMode && it.groupName == old }.forEach { moveToGroup(it.id, name) }
    }

    /**
     * Fija o desfija una pestaña en el selector.
     * Las pestañas fijadas siguen sujetas a [trimSessions] cuando están en segundo plano
     * para no retener memoria de Chromium permanentemente.
     */
    fun togglePin(id: String): Boolean {
        val tab = tabs.firstOrNull { it.id == id } ?: return false
        tab.pinned = !tab.pinned
        listener?.onTabChanged(tab)
        persist()
        return tab.pinned
    }

    fun openOrSelectTab(url: String) {
        val privateMode = activeTab()?.isPrivate == true
        val existing = tabs.firstOrNull { it.url == url && it.isPrivate == privateMode }
        if (existing != null) {
            switchTo(existing.id)
        } else {
            createTab(url, privateMode, true)
        }
    }

    fun createSessionForExtension(
        url: String,
        activate: Boolean
    ): EngineSession {
        val tab = BrowserTab(
            id = UUID.randomUUID().toString(),
            url = if (UrlSafety.isExtensionTabUrl(url)) url else "about:blank",
            title = "Extensión",
            groupName = activeTab()?.groupName,
            burnerId = activeTab()?.burnerId,
            burnerSeed = activeTab()?.burnerSeed ?: java.security.SecureRandom().nextInt(),
            networkProfile = activeTab()?.networkProfile,
            isPrivate = activeTab()?.isPrivate ?: false
        )

        tabs += tab
        listener?.onTabCountChanged(tabs.size)

        val session = ensureSession(tab, loadUrl = false)

        if (activate) {
            switchTo(tab.id, loadUrl = false)
        } else {
            session.setActive(false)

            ExtensionManager.setTabActive(
                session,
                false
            )
        }

        persist()
        return session
    }

    fun switchTo(
        id: String,
        loadUrl: Boolean = true,
        rememberPrevious: Boolean = true
    ) {
        val target = tabs.firstOrNull { it.id == id } ?: return
        val old = activeTab()

        if (old?.id != target.id) {
            if (old != null) {
                listener?.onBeforeTabSwitch(old)
                old.inactiveSince = android.os.SystemClock.elapsedRealtime()
            }
            // No dejar una pestaña en segundo plano en pantalla completa.
            if (old?.isFullScreen == true) {
                old.isFullScreen = false
                runCatching { old.session?.exitFullScreen() }
            }

            old?.session?.let { session ->
                val backgroundEnabled = BrowserPrefs.backgroundMedia(requireContext())
                val keepMediaAlive =
                    backgroundEnabled &&
                        BrowserMediaController.shouldKeepAlive(old.id, 8_000L)

                session.setSuspendMediaWhenInactive(!backgroundEnabled)
                session.setFocused(false)
                ExtensionManager.setTabActive(session, false)
                session.setHighPriority(keepMediaAlive)
                if (keepMediaAlive && session is com.nexo.browser.engine.cefrium.CefriumEngineSession) {
                    session.keepAudioInBackground()
                } else {
                    session.setActive(keepMediaAlive)
                }
            }

            if (rememberPrevious && old != null) {
                activationHistory.remove(old.id)
                activationHistory.addLast(old.id)

                while (activationHistory.size > 30) {
                    activationHistory.removeFirst()
                }
            }
        }

        activeId = target.id
        target.inactiveSince = null
        target.isFrozen = false
        target.lastUsed = System.currentTimeMillis()

        val session = ensureSession(target, loadUrl)
        session.setHighPriority(true)
        session.setActive(true)
        if (!BrowserPrefs.isNexoHome(target.url) && listener?.isNativeInputFocused() != true) {
            session.setFocused(true)
        }

        ExtensionManager.setTabActive(
            session,
            true
        )

        listener?.onActiveTabChanged(target, session)
        listener?.onTabChanged(target)
        listener?.onTabCountChanged(tabs.size)

        trimSessions()
        val now = android.os.SystemClock.elapsedRealtime()
        freezer.schedule(nextFreezeDeadline(now))
        persist()
    }

    fun activateBySession(session: EngineSession) {
        tabForSession(session)?.let { switchTo(it.id, loadUrl = false) }
    }

    fun closeBySession(session: EngineSession) {
        tabForSession(session)?.let { closeTab(it.id) }
    }

    /** Pestaña cerrada que se puede reabrir (Deshacer en el selector o desde el menú). */
    class ClosedTab(
        val id: String,
        val url: String,
        val title: String,
        val isPrivate: Boolean,
        val groupName: String?,
        val desktopMode: Boolean,
        val pinned: Boolean,
        val sessionState: String?,
        val networkProfile: TabNetworkProfile?,
        val index: Int,
        val wasActive: Boolean,
        preview: android.graphics.Bitmap?,
        val closedAt: Long = android.os.SystemClock.elapsedRealtime()
    ) {
        /** Se suelta con presión de memoria: está fuera del presupuesto de la caché de miniaturas. */
        var preview: android.graphics.Bitmap? = preview
            internal set
    }

    private val recentlyClosed = java.util.ArrayDeque<ClosedTab>()
    private const val MAX_CLOSED = 10
    /** Las privadas solo se pueden reabrir durante unos segundos (para deshacer). */
    private const val PRIVATE_UNDO_MS = 15_000L

    private fun pruneClosed() {
        val now = android.os.SystemClock.elapsedRealtime()
        recentlyClosed.removeIf { it.isPrivate && now - it.closedAt > PRIVATE_UNDO_MS }
        while (recentlyClosed.size > MAX_CLOSED) recentlyClosed.removeFirst()
    }

    fun lastClosed(): ClosedTab? {
        pruneClosed()
        return recentlyClosed.peekLast()
    }

    /** Reabre la última pestaña cerrada (o [id]) con su historial cuando se conservó. */
    fun reopenClosed(id: String? = null, activate: Boolean = true): BrowserTab? {
        pruneClosed()
        val entry = (if (id == null) recentlyClosed.peekLast() else recentlyClosed.lastOrNull { it.id == id }) ?: return null
        if (entry.isPrivate && !isolatedTabsAvailable()) return null
        recentlyClosed.remove(entry)
        val tab = BrowserTab(
            id = entry.id.takeIf { candidate -> tabs.none { it.id == candidate } } ?: UUID.randomUUID().toString(),
            url = entry.url,
            title = entry.title,
            isPrivate = entry.isPrivate,
            groupName = entry.groupName,
            desktopMode = entry.desktopMode,
            pinned = entry.pinned,
            networkProfile = entry.networkProfile,
            sessionState = entry.sessionState
        )
        tabs.add(entry.index.coerceIn(0, tabs.size), tab)
        entry.preview?.takeIf { !entry.isPrivate }?.let { TabPreviewStore.restore(requireContext(), tab.id, it) }
        listener?.onTabCountChanged(tabs.size)
        persist()
        if (activate || entry.wasActive) switchTo(tab.id)
        return tab
    }

    /** Cierra varias pestañas en un solo lote sin crear ni activar sesiones intermedias. */
    fun closeTabs(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val idSet = ids.toHashSet()
        val removedList = tabs.filter { it.id in idSet }
        if (removedList.isEmpty()) return
        val wasActive = removedList.any { it.id == activeId }
        val firstRemovedIndex = tabs.indexOfFirst { it.id in idSet }.coerceAtLeast(0)
        val closedBurners = LinkedHashSet<String>()
        var closedStandardPrivate = false
        var privateScopeToClear: String? = null
        val ctx = requireContext()

        for (removed in removedList) {
            removed.session?.let { SitePermissionPrompts.cancelFor(it) }
            activationHistory.remove(removed.id)
            crashTimes.remove(removed.id)
            com.nexo.browser.shield.MalwareScan.forget(removed.id)
            removed.session?.let { session ->
                runCatching { ExtensionManager.setTabActive(session, false) }
                closeSession(session)
            }
            removed.session = null
            BrowserMediaController.removeTab(removed.id)
            tabs.remove(removed)
            if (removed.burnerId != null) closedBurners.add(removed.burnerId)
            else if (removed.isPrivate) {
                closedStandardPrivate = true
                if (privateScopeToClear == null) privateScopeToClear = SitePermissionStore.scope(removed)
            } else {
                TabPreviewStore.remove(ctx, removed.id)
            }
        }

        for (bId in closedBurners) {
            if (tabs.none { it.burnerId == bId }) {
                SitePermissionStore.clear(bId)
                PrivateDownloadsPrompt.offer(ctx, DownloadStore.closePrivateScope(bId))
                Engines.current.clearContextData(ctx, bId)
                BurnerMailbox.close(bId)
            }
        }
        if (closedStandardPrivate && tabs.none { it.isPrivate && it.burnerId == null }) {
            privateScopeToClear?.let {
                SitePermissionStore.clear(it)
                PrivateDownloadsPrompt.offer(ctx, DownloadStore.closePrivateScope(it))
            }
            Engines.current.onPrivateSessionEnded(ctx)
        }

        if (tabs.isEmpty()) {
            createTab(BrowserPrefs.homePage(ctx), false, true)
            return
        }
        if (wasActive) {
            val previous = activationHistory.lastOrNull { id -> tabs.any { it.id == id } }
            val next = previous?.let { id -> tabs.firstOrNull { it.id == id } }
                ?: tabs[firstRemovedIndex.coerceAtMost(tabs.lastIndex)]
            activationHistory.remove(next.id)
            switchTo(next.id, rememberPrevious = false)
        } else {
            listener?.onTabCountChanged(tabs.size)
            persist()
        }
    }

    fun closeTab(id: String) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return

        val removed = tabs[index]
        val wasActive = removed.id == activeId
        removed.session?.let { SitePermissionPrompts.cancelFor(it) }
        // Burner no se reabre: al cerrar su última pestaña se borran sus datos.
        if (removed.burnerId == null && !BrowserPrefs.isNexoHome(removed.url) && UrlSafety.isAppNavigable(removed.url)) {
            recentlyClosed.addLast(ClosedTab(
                removed.id, removed.url, removed.title, removed.isPrivate, removed.groupName,
                removed.desktopMode, removed.pinned, removed.sessionState.takeUnless { removed.isPrivate },
                removed.networkProfile?.takeIf { it.type != "invalid" }, index, wasActive,
                if (removed.isPrivate) null else TabPreviewStore.cached(removed.id)
            ))
            pruneClosed()
        }
        activationHistory.remove(id)
        crashTimes.remove(id)
        com.nexo.browser.shield.MalwareScan.forget(id)

        removed.session?.let { session ->
            runCatching {
                ExtensionManager.setTabActive(
                    session,
                    false
                )
            }
            closeSession(session)
        }
        removed.session = null
        BrowserMediaController.removeTab(removed.id)
        tabs.remove(removed)
        removed.burnerId?.let { id ->
            if (tabs.none { it.burnerId == id }) {
                SitePermissionStore.clear(id)
                PrivateDownloadsPrompt.offer(requireContext(), DownloadStore.closePrivateScope(id))
                Engines.current.clearContextData(requireContext(), id)
                BurnerMailbox.close(id)
            }
        }
        if (!removed.isPrivate) TabPreviewStore.remove(requireContext(), removed.id)
        // Última pestaña privada común (sin Burner): el motor borra sus datos.
        if (removed.isPrivate && removed.burnerId == null && tabs.none { it.isPrivate && it.burnerId == null }) {
            SitePermissionStore.scope(removed)?.let {
                SitePermissionStore.clear(it)
                PrivateDownloadsPrompt.offer(requireContext(), DownloadStore.closePrivateScope(it))
            }
            Engines.current.onPrivateSessionEnded(requireContext())
        }

        if (tabs.isEmpty()) {
            val c = requireContext()
            createTab(BrowserPrefs.homePage(c), false, true)
            return
        }

        if (wasActive) {
            // Volver a la pestaña usada justo antes (p. ej. la que abrió esta
            // ventana); si no hay, a la vecina.
            val previous = activationHistory.lastOrNull { id -> tabs.any { it.id == id } }
            val next = previous?.let { id -> tabs.firstOrNull { it.id == id } }
                ?: tabs[index.coerceAtMost(tabs.lastIndex)]
            activationHistory.remove(next.id)
            switchTo(next.id, rememberPrevious = false)
        } else {
            listener?.onTabCountChanged(tabs.size)
            persist()
        }
    }

    fun navigate(url: String) {
        val tab = activeTab() ?: return

        if (!isSafeAppNavigationUrl(url)) {
            listener?.onMessage("Nexo bloqueó un esquema de URL no permitido.")
            return
        }

        val target =
            normalizeMobileUrl(
                url,
                tab.desktopMode
            )

        tab.url = target
        tab.navigationEpoch++
        // Los permisos pedidos por la página anterior ya no valen.
        tab.session?.let { SitePermissionPrompts.cancelFor(it) }
        tab.lastUsed = System.currentTimeMillis()

        if (tab.networkProfile == null && tab.burnerId == null) {
            Engines.current.speculativeConnect(requireContext(), target, tab.isPrivate)
        }
        // An explicit navigation must never restore an older history entry first.
        tab.sessionState = null
        val session = tab.session
        when {
            session == null -> {
                switchTo(tab.id, rememberPrevious = false)
                return
            }
            TabRouting.blocked(session) -> TabRouting.prepare(tab, session) { session.loadUrl(tab.url) }
            TabRouting.preparing(session) -> Unit // the pending route loads the latest tab.url
            else -> session.loadUrl(target)
        }
        listener?.onTabChanged(tab)
        persist()
    }

    /** [bypassCache]: recarga completa, sin usar la caché (pulsación larga en Recargar). */
    fun reload(bypassCache: Boolean = false) {
        val tab = activeTab() ?: return
        if (tab.session == null) {
            tab.sessionState = null
            switchTo(tab.id, rememberPrevious = false)
        } else {
            val session = tab.session ?: return
            when {
                TabRouting.blocked(session) -> TabRouting.prepare(tab, session) { session.loadUrl(tab.url) }
                !TabRouting.preparing(session) -> session.reload(bypassCache)
            }
        }
    }

    /** Pestaña vecina del mismo modo (normal o privado), para el gesto de la barra. */
    fun adjacentTabId(offset: Int): String? {
        val current = activeTab() ?: return null
        val same = tabs.filter { it.isPrivate == current.isPrivate }
        val index = same.indexOfFirst { it.id == current.id }
        return same.getOrNull(index + offset)?.id
    }

    fun notifyMessage(message: String) {
        listener?.onMessage(message)
    }

    /** Vuelve a dibujar la pestaña activa (p. ej. cuando su buzón Burner ya tiene dirección). */
    fun refreshActive() {
        activeTab()?.let { listener?.onTabChanged(it) }
    }

    fun canGoBackOrPrevious(): Boolean =
        activeTab()?.canGoBack == true ||
            activationHistory.any { id ->
                id != activeId && tabs.any { it.id == id }
            }

    fun goBackOrPrevious() {
        if (activeTab()?.canGoBack == true) {
            activeSession()?.goBack()
            return
        }

        while (activationHistory.isNotEmpty()) {
            val previousId = activationHistory.removeLast()

            if (
                previousId != activeId &&
                tabs.any { it.id == previousId }
            ) {
                switchTo(
                    previousId,
                    loadUrl = true,
                    rememberPrevious = false
                )
                return
            }
        }
    }

    /** Sale de la pantalla completa de la pestaña activa. Devuelve true si lo estaba. */
    fun exitFullScreen(): Boolean {
        val tab = activeTab()?.takeIf { it.isFullScreen } ?: return false
        tab.isFullScreen = false
        runCatching { tab.session?.exitFullScreen() }
        listener?.onFullScreenChanged(tab, false)
        return true
    }

    fun goBack() {
        activeSession()?.goBack()
    }

    fun goForward() {
        activeSession()?.goForward()
    }

    fun setDesktopMode(enabled: Boolean) {
        val tab = activeTab() ?: return
        if (desktopModeActive() == enabled) return
        tab.desktopMode = enabled

        tab.session?.setDesktopMode(enabled)

        val target =
            normalizeMobileUrl(
                tab.url,
                enabled
            )

        if (target.isNotBlank()) navigate(target)
        else {
            listener?.onTabChanged(tab)
            persist()
        }
    }

    fun prepareForPictureInPicture() {
        val tab =
            activeTab()
                ?: return

        tab.session?.let {
            session ->

            /*
             * PiP sigue siendo contenido visible: evitar que la sesión suspenda
             * medios como inactiva. Desde Cefrium 0.22.0, `browser.onPause()`
             * mantiene la página visible y reproduciendo en PiP nativamente;
             * no se invoca `setActive(true)`/`onResume()` aquí para no cancelar
             * la pausa diferida ni la recuperación de pantalla en Android 10.
             */
            session.setSuspendMediaWhenInactive(false)
            session.setHighPriority(true)
            ExtensionManager.setTabActive(session, true)
        }
    }

    fun prepareForBackground() {
        val tab =
            activeTab()
                ?: return

        val context =
            requireContext()

        val backgroundEnabled =
            BrowserPrefs.backgroundMedia(
                context
            )

        val keepMediaAlive =
            backgroundEnabled &&
            BrowserMediaController
                .shouldKeepAlive(
                    tab.id,
                    8_000L
                )

        tab.session?.let {
            session ->

            session.flushState()
            session.setFocused(false)

            /*
             * Si el usuario habilitó reproducción en segundo
             * plano no permitimos que el motor suspenda media.
             */
            session.setSuspendMediaWhenInactive(!backgroundEnabled)
            ExtensionManager.setTabActive(session, false)
            session.setHighPriority(keepMediaAlive)
            if (keepMediaAlive && session is com.nexo.browser.engine.cefrium.CefriumEngineSession) {
                session.keepAudioInBackground()
            } else {
                session.setActive(keepMediaAlive)
            }
        }

        if (keepMediaAlive) {
            MediaPlaybackService.sync(
                context
            )
        }

        persistNow()
    }

    fun resumeActive() {
        activeSession()?.let {
            session ->

            session.setHighPriority(true)
            session.setActive(true)

            ExtensionManager.setTabActive(
                session,
                true
            )
        }
    }

    fun closeAllSessionsKeepingState() {
        persistNow()

        tabs.forEach { tab ->
            tab.session?.let { closeSession(it) }
            tab.session = null
        }
    }

    private fun closeSession(session: EngineSession) {
        // Intentional closes must never call recovery or open another window.
        session.observer = null
        // Includes a killed/crashed session: stop capture before waiting for recovery.
        LiveCaptions.stop(session)
        TabRouting.forget(session)
        ExtensionManager.forgetSession(session)
        session.close()
    }

    fun reapplySettings() {
        val context = requireContext()
        val tracking = BrowserPrefs.trackingProtection(context)
        val suspendMedia = !BrowserPrefs.backgroundMedia(context)
        tabs.forEach {
            it.session?.setTrackingProtection(tracking)
            it.session?.setSuspendMediaWhenInactive(suspendMedia)
        }
        ExtensionManager.sendBrowserState(context)
        MediaPlaybackService.sync(context)
        trimSessions()
    }

    /** Sesión nueva, con sus delegados, todavía sin abrir. */
    private fun newSession(tab: BrowserTab): EngineSession {
        val context = requireContext()
        val session = Engines.current.createSession(
            context,
            SessionParams(
                isPrivate = tab.isPrivate,
                contextId = tab.burnerId,
                desktopMode = tab.desktopMode,
                suspendMediaWhenInactive = !BrowserPrefs.backgroundMedia(context),
                trackingProtection = BrowserPrefs.trackingProtection(context)
            )
        )
        tab.session = session
        session.observer = TabObserver(tab)
        return session
    }

    /** Enlaza extensiones cuando la sesión ya está abierta. */
    private fun bindOpenedSession(session: EngineSession) {
        ExtensionManager.bindSession(session)
    }

    private fun ensureSession(
        tab: BrowserTab,
        loadUrl: Boolean = true
    ): EngineSession {
        tab.session?.let { return it }

        val context = requireContext()
        val session = newSession(tab)
        if (tab.id != activeId) {
            val now = android.os.SystemClock.elapsedRealtime()
            tab.inactiveSince = now
            freezer.schedule(nextFreezeDeadline(now))
        }
        if (tab.networkProfile != null || tab.burnerId != null) TabRouting.reserve(session)
        Engines.current.open(context, session)
        bindOpenedSession(session)

        if (loadUrl) {
            val restored: EngineSessionState? =
                if (!tab.isLoading) {
                    tab.sessionState
                        ?.let { Engines.current.parseState(it) }
                        ?.takeIf { state -> TabNavigation.canRestore(tab.url, state.currentUri) }
                } else {
                    null
                }

            val target = tab.url
            val epoch = tab.navigationEpoch
            TabRouting.prepare(tab, session) {
                if(restored != null && tab.url == target && tab.navigationEpoch == epoch) session.restoreState(restored) else session.loadUrl(tab.url)
            }
        } else if(tab.networkProfile != null || tab.burnerId != null) {
            mainHandler.post {
                if(tab.session === session) TabRouting.prepare(tab,session) { session.loadUrl(tab.url) }
            }
        }
        return session
    }

    /**
     * Ventana nueva pedida por la página (target=_blank, window.open).
     * El motor exige devolver una sesión SIN abrir y con el mismo modo
     * privado que la que la pidió; el motor la abre y carga la URL.
     */
    private fun openWindowFrom(opener: BrowserTab, uri: String): EngineSession {
        val tab = BrowserTab(
            url = uri.takeIf { isSafeAppNavigationUrl(it) } ?: "about:blank",
            title = if (opener.isPrivate) "Pestaña privada" else "Nueva pestaña",
            isPrivate = opener.isPrivate,
            groupName = opener.groupName,
            burnerId = opener.burnerId,
            burnerSeed = opener.burnerSeed,
            networkProfile = opener.networkProfile,
            desktopMode = opener.desktopMode,
            isLoading = true
        )
        // Insertarla junto a la pestaña que la abrió.
        val openerIndex = tabs.indexOfFirst { it.id == opener.id }
        if (openerIndex >= 0) tabs.add(openerIndex + 1, tab) else tabs += tab

        val session = newSession(tab)
        if (tab.networkProfile != null || tab.burnerId != null) TabRouting.reserve(session)
        listener?.onTabCountChanged(tabs.size)
        switchTo(tab.id, loadUrl = false)
        whenOpen(session) {
            bindOpenedSession(it)
            if(tab.networkProfile != null || tab.burnerId != null) {
                val target = uri.ifBlank { "about:blank" }
                TabRouting.prepare(tab,session) { session.loadUrl(target) }
            }
        }
        return session
    }

    /** Ejecuta [action] en cuanto el motor haya abierto [session]. */
    private fun whenOpen(session: EngineSession, attempt: Int = 0, action: (EngineSession) -> Unit) {
        if (session.isOpen) {
            action(session)
            return
        }
        if (attempt >= 40 || tabs.none { it.session === session }) return
        mainHandler.postDelayed({ whenOpen(session, attempt + 1, action) }, 50L)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Eventos de la pestaña [tab] que llegan del motor. */
    private class TabObserver(private val tab: BrowserTab) : EngineObserver {
        private val newWindows = NewWindowPolicy()
        private var windowPrompt: android.app.AlertDialog? = null

        override fun onProcessExit(session: EngineSession, exit: ProcessExit) {
            recoverContentProcess(tab, session, if (exit == ProcessExit.KILL) "kill" else "crash")
        }

        override fun onFirstContentfulPaint(session: EngineSession) {
            // Keep recent crashes across first paint so a crash/reload loop stays bounded.
            val recent = crashTimes[tab.id]
            val now = System.currentTimeMillis()
            while (recent?.isNotEmpty() == true && now - recent.first() > 30000L) recent.removeFirst()
            if (recent?.isEmpty() == true) crashTimes.remove(tab.id)
        }

        override fun onTitle(session: EngineSession, title: String?) {
            if (TabRouting.preparing(session)) return
            if (!title.isNullOrBlank()) {
                tab.title = title
                BrowserMediaController.updateTabTitle(tab.id, title)
                persist()
                listener?.onTabChanged(tab)
            }
        }

        override fun onContextMenu(session: EngineSession, element: EngineContextElement) {
            if (tab.session === session && tab.id == activeId) listener?.onContextElement(tab, element)
        }

        override fun allowDownload(session: EngineSession, uri: String, name: String?, mimeType: String?): Boolean {
            if (tab.session !== session || TabRouting.preparing(session)) return false
            if (ExtensionManager.isRemoteExtensionPackage(uri)) {
                if (tab.burnerId != null || tab.networkProfile?.type?.let { it != "direct" } == true) {
                    listener?.onMessage("La instalación de extensiones usa una conexión independiente.")
                    return false
                }
                listener?.onMessage("Preparando instalación de extensión…")
                ExtensionManager.installUrl(requireContext(), uri) { _, message -> listener?.onMessage(message) }
                return false
            }

            val ctx = requireContext()
            if (com.nexo.browser.shield.MalwareScan.blocksDownload(ctx, tab, uri, name, mimeType)) {
                listener?.onMessage("Descarga bloqueada: el origen parece fraudulento y el archivo instala programas.")
                return false
            }
            if (com.nexo.browser.shield.MalwareScan.warnsDownload(ctx, tab, uri, name, mimeType)) {
                listener?.onMessage("Atención: estás descargando un instalador desde un origen con señales sospechosas.")
            }
            return true
        }

        override fun onDownload(session: EngineSession, download: EngineDownload) {
            if (tab.session !== session) {
                download.discard()
                return
            }
            DownloadStore.saveDownload(requireContext(), download, SitePermissionStore.scope(tab)) { _, message ->
                listener?.onMessage(message)
            }
        }

        override fun onCloseRequest(session: EngineSession) {
            closeTab(tab.id)
        }

        override fun onFullScreen(session: EngineSession, fullScreen: Boolean) {
            tab.isFullScreen = fullScreen
            if (tab.id == activeTab()?.id) {
                listener?.onFullScreenChanged(tab, fullScreen)
            }
        }

        override fun onMedia(session: EngineSession, event: MediaEvent, media: EngineMedia, title: String?) {
            when (event) {
                MediaEvent.ACTIVATED -> BrowserMediaController.onActivated(tab, media)
                MediaEvent.DEACTIVATED -> BrowserMediaController.onDeactivated(tab.id, media)
                MediaEvent.PLAY -> {
                    tab.sessionState = null
                    persist()
                    BrowserMediaController.onPlay(tab, media)
                }
                MediaEvent.PAUSE -> BrowserMediaController.onPause(tab.id, media)
                MediaEvent.STOP -> BrowserMediaController.onStop(tab.id, media)
                MediaEvent.METADATA -> BrowserMediaController.updateMetadata(tab.id, media, title)
            }
        }

        override fun onLocationChange(session: EngineSession, url: String?, hasUserGesture: Boolean) {
            if (tab.session !== session || TabRouting.preparing(session) || url == null || !isSafeAppNavigationUrl(url)) return
            if (tab.url != url) {
                // Un cambio solo de "#…" (reproductores, pestañas internas) no es otra página:
                // los subtítulos y la captura de Android siguen.
                // Otro sitio principal: su excepción de modo nocturno puede ser distinta.
                if (SuggestionIndex.hostOf(tab.url) != SuggestionIndex.hostOf(url)) {
                    mainHandler.post { ExtensionManager.sendBrowserState(AppContext.get()) }
                }
                val pathChanged = TabNavigation.changesDocument(tab.url, url)
                // El historial guardado describe la dirección anterior: se vuelve a emitir enseguida.
                tab.sessionState = null
                if (pathChanged) {
                    if (LiveCaptions.pageSuspended(session)) LiveCaptions.stop(session)
                    else PlaybackAudioCapture.cancel(session)
                    tab.navigationEpoch++
                    // Los permisos pedidos por la página anterior ya no valen.
                    tab.session?.let { SitePermissionPrompts.cancelFor(it) }
                    windowPrompt?.dismiss()
                }
                // Solo cambió el ancla (#…): mismo documento. Buscar en la página, los permisos
                // pendientes y la confirmación de ventana nueva siguen siendo de esta página.
                tab.url = url
                if (pathChanged) {
                    com.nexo.browser.shield.MalwareScan.onLocationChanged(requireContext(), tab, url)
                }
            } else {
                tab.url = url
            }
            persist()
            listener?.onTabChanged(tab)
        }

        override fun onLoadRequest(
            session: EngineSession,
            request: EngineLoadRequest,
            decide: (Boolean) -> Unit
        ): LoadDecision {
            if (tab.session !== session || tabs.none { it.id == tab.id }) return LoadDecision.DENY
            if (TabRouting.preparing(session)) return LoadDecision.DENY
            // tel:, mailto:, intent://, market:… los abre otra app.
            if (UrlSafety.isExternalAppUrl(request.uri)) {
                ExternalApps.open(
                    requireContext(),
                    request.uri,
                    request.hasUserGesture,
                    tab.isPrivate
                ) { fallback -> session.loadUrl(fallback) }
                return LoadDecision.DENY
            }

            if (ExtensionManager.isRemoteExtensionPackage(request.uri) && tab.networkProfile?.type?.let { it != "direct" } == true) {
                listener?.onMessage("La instalación de extensiones usa una conexión independiente. Desactiva la ruta para instalarla.")
                return LoadDecision.DENY
            }
            if (ExtensionManager.isRemoteExtensionPackage(request.uri)) {
                listener?.onMessage("Abriendo instalador de extensión…")
                ExtensionManager.installUrl(
                    requireContext(),
                    request.uri
                ) { _, message ->
                    listener?.onMessage(message)
                }
                return LoadDecision.DENY
            }

            if (request.opensNewWindow) {
                if (windowPrompt != null) return LoadDecision.DENY
                val now = android.os.SystemClock.elapsedRealtime()
                if (!newWindows.authorize(request.uri, request.hasUserGesture && tab.id == activeId, now)) return LoadDecision.DENY
                // Gesture flags also accompany stolen video taps. Require explicit consent
                // for cross-origin popups rather than opening advertising tabs automatically.
                if (TabNavigation.needsWindowConfirmation(tab.url, request.uri)) {
                    val activity = BrowserHosts.current()?.hostActivity ?: return LoadDecision.DENY
                    val epoch = tab.navigationEpoch
                    var answered = false
                    windowPrompt = android.app.AlertDialog.Builder(activity)
                        .setTitle("¿Abrir otra pestaña?")
                        .setMessage("La página quiere abrir ${Uri.parse(request.uri).host ?: "una ventana"}. Puedes cancelar y seguir en el reproductor.")
                        .setNegativeButton("Cancelar", null)
                        .setPositiveButton("Abrir") { _, _ ->
                            answered = true
                            val valid = tab.session === session && tab.id == activeId && tab.navigationEpoch == epoch &&
                                newWindows.authorize(request.uri,true,android.os.SystemClock.elapsedRealtime())
                            if (!valid) newWindows.cancel()
                            decide(valid)
                        }.setOnDismissListener {
                            windowPrompt = null
                            if (!answered) { newWindows.cancel(); decide(false) }
                        }.show()
                    // Continue the engine's original new-window request after consent so
                    // window.opener/postMessage login flows and private isolation survive.
                    return LoadDecision.PENDING
                }
                return LoadDecision.ALLOW
            }



            val target =
                normalizeMobileUrl(
                    request.uri,
                    tab.desktopMode
                )

            // Una ventana nueva se resuelve en onNewWindow: no
            // redirigir aquí o se cargaría en la pestaña actual.
            if (request.isDirectNavigation && target != request.uri) {
                tab.url = target
                tab.sessionState = null
                persist()
                session.loadUrl(target)
                return LoadDecision.DENY
            }

            return LoadDecision.DEFAULT
        }

        override fun onNewWindow(session: EngineSession, uri: String): EngineSession? {
            if (tab.session !== session || tabs.none { it.id == tab.id } || tab.id != activeId ||
                !newWindows.consume(uri, android.os.SystemClock.elapsedRealtime()) ||
                (!isSafeAppNavigationUrl(uri) && uri.isNotBlank())) return null
            return openWindowFrom(tab, uri)
        }

        override fun onCanGoBack(session: EngineSession, canGoBack: Boolean) {
            if(TabRouting.preparing(session)) return
            tab.canGoBack = canGoBack
            listener?.onTabChanged(tab)
        }

        override fun onCanGoForward(session: EngineSession, canGoForward: Boolean) {
            if(TabRouting.preparing(session)) return
            tab.canGoForward = canGoForward
            listener?.onTabChanged(tab)
        }

        override fun onStateChange(session: EngineSession, state: EngineSessionState) {
            if (
                tab.session === session && !TabRouting.preparing(session) && !tab.isPrivate &&
                TabNavigation.canRestore(tab.url, state.currentUri) &&
                !BrowserMediaController.isPlaying(tab.id)
            ) {
                tab.sessionState = state.serialize()
                persist()
            }
        }

        override fun onPageStart(session: EngineSession, url: String) {
            if (tab.session !== session) return
            if (TabRouting.preparing(session)) return
            if (!tab.isPrivate) PerfLog.onPageStart(session)
            windowPrompt?.dismiss()
            // Una página nueva no hereda los subtítulos (ni su consumo de Deepgram).
            if (LiveCaptions.isActive(session)) LiveCaptions.stop(session)
            tab.navigationEpoch++
            // Los permisos pedidos por la página anterior ya no valen.
            tab.session?.let { SitePermissionPrompts.cancelFor(it) }
            TranslatorManager.forget(session)
            PagePrompts.onPageStart(session)
            com.nexo.browser.shield.MalwareScan.forget(tab.id)
            BrowserMediaController.resetVideo(tab.id)
            tab.url = url
            tab.lastScrollY = 0
            tab.isLoading = true
            tab.loadProgress = 0
            tab.lastUsed = System.currentTimeMillis()
            com.nexo.browser.shield.MalwareScan.onNavigationStart(requireContext(), tab, url)
            persist()
            listener?.onTabChanged(tab)
            listener?.onProgress(tab, 0, true)
        }

        override fun onProgress(session: EngineSession, progress: Int) {
            if (tab.session !== session) return
            if(TabRouting.preparing(session)) return
            if (!tab.isLoading) return
            tab.loadProgress = progress.coerceIn(0, 100)
            listener?.onProgress(tab, tab.loadProgress, true)
        }

        override fun onPageStop(session: EngineSession, success: Boolean) {
            if (tab.session !== session) return
            if(TabRouting.preparing(session)) return
            if (!tab.isPrivate) PerfLog.onPageStop(requireContext(), session, success)
            tab.isLoading = false
            tab.loadProgress = 100
            val recovery = tab.recoverScroll
            if (recovery != null) {
                tab.recoverScroll = null
                if (success && recovery.first == tab.url) {
                    (session as? com.nexo.browser.engine.cefrium.CefriumEngineSession)?.restoreScroll(recovery.second)
                }
            }
            persist()
            listener?.onProgress(tab, 100, false)

            if (success) {
                // Protección local también en pestañas privadas/Burner (sin caché ni IA en la nube).
                com.nexo.browser.shield.MalwareScan.onPageLoaded(requireContext(), tab)
                // Detección local de idioma para sugerir traducción (nunca en privado/Burner/proxy).
                TranslatorManager.inspectSession(
                    context = requireContext(),
                    session = session,
                    url = tab.url,
                    isPrivate = tab.isPrivate,
                    hasProxy = tab.networkProfile?.let { it.type != "direct" } == true
                )
                if (!tab.isPrivate) {
                    HistoryStore.add(
                        requireContext(),
                        tab.url,
                        tab.title
                    )
                }
            }
        }
    }

    private fun recoverContentProcess(
        tab: BrowserTab,
        failedSession: EngineSession,
        reason: String
    ) {
        if (tab.session !== failedSession || tabs.none { it.id == tab.id }) return
        closeSession(failedSession)

        val currentUrl = tab.url

        tab.session = null
        tab.canGoBack = false
        tab.canGoForward = false
        // Un "kill" lo decide Android (no es culpa de la página): conservar el
        // historial y la posición. Tras un fallo real se carga la URL limpia.
        if (reason != "kill") {
            tab.sessionState = null
            if (tab.lastScrollY > 0) tab.recoverScroll = currentUrl to tab.lastScrollY
        }
        if (tab.isFullScreen) {
            tab.isFullScreen = false
            if (tab.id == activeId) listener?.onFullScreenChanged(tab, false)
        }
        tab.isLoading = false

        BrowserMediaController.removeTab(tab.id)

        val now = System.currentTimeMillis()
        val times = crashTimes.getOrPut(tab.id) {
            java.util.ArrayDeque()
        }

        while (
            times.isNotEmpty() &&
            now - times.first() > 30000L
        ) {
            times.removeFirst()
        }

        times.addLast(now)

        // Nunca mandar al usuario a Inicio por un kill/crash.
        tab.url = currentUrl
        persist()

        if (tab.id != activeId) return

        val attempts = times.size

        if (attempts > 3) {
            listener?.onMessage(
                "La página consumió demasiados recursos. " +
                    "Nexo conservó la URL; toca Recargar para intentarlo otra vez."
            )
            return
        }

        // Successful automatic recovery is quiet; repeated failures still explain what to do.
        android.util.Log.i("NexoEngine", "Recuperando proceso web: $reason")

        val delay =
            when (attempts) {
                1 -> 350L
                2 -> 900L
                else -> 1600L
            }

        android.os.Handler(
            android.os.Looper.getMainLooper()
        ).postDelayed(
            {
                if (
                    tab.id == activeId && tabs.any { it.id == tab.id } &&
                    tab.session == null
                ) {
                    runCatching {
                        switchTo(
                            tab.id,
                            loadUrl = true,
                            rememberPrevious = false
                        )
                    }.onFailure { error ->
                        android.util.Log.e(
                            "NexoEngine",
                            "No se pudo recuperar sesión: $reason",
                            error
                        )
                    }
                }
            },
            delay
        )
    }

    private fun canFreeze(tab: BrowserTab): Boolean =
        tab.id != activeId && !tab.isPrivate && tab.session != null && tab.inactiveSince != null

    private fun nextFreezeDeadline(now: Long): Long? =
        tabs.asSequence().filter(::canFreeze).map { tab ->
            val deadline = requireNotNull(tab.inactiveSince) + TabFreezeManager.IDLE_MS
            if (deadline <= now && isBusyForFreeze(tab)) now + TabFreezeManager.BUSY_RECHECK_MS else deadline
        }.minOrNull()

    private fun isBusyForFreeze(tab: BrowserTab): Boolean =
        tab.isLoading || BrowserMediaController.shouldKeepAlive(tab.id, 8_000L) ||
            tab.session?.let { LiveCaptions.usingDeviceAudio(it) } == true || downloading(tab)

    /** Cerrar la sesión de una pestaña que descarga con Chromium perdería el archivo. */
    private fun downloading(tab: BrowserTab): Boolean =
        (tab.session as? com.nexo.browser.engine.cefrium.CefriumEngineSession)?.hasActiveDownloads() == true

    private fun freezeIdleTabs(now: Long): Long? {
        var discarded = false
        for (tab in tabs) {
            if (!canFreeze(tab) || now - requireNotNull(tab.inactiveSince) < TabFreezeManager.IDLE_MS ||
                isBusyForFreeze(tab)) continue
            if (discardSession(tab)) discarded = true
        }
        if (discarded) persist()
        return nextFreezeDeadline(now)
    }

    private fun discardSession(tab: BrowserTab): Boolean {
        val session = tab.session ?: return false
        if (tab.id == activeId) return false
        if (!tab.isPrivate && !tab.isLoading) session.flushState()
        if (tab.session !== session || tab.id == activeId) return false
        if (tab.isLoading) tab.sessionState = null
        closeSession(session)
        tab.session = null
        tab.isLoading = false
        tab.loadProgress = 0
        tab.canGoBack = false
        tab.canGoForward = false
        tab.isFrozen = true
        listener?.onTabChanged(tab)
        return true
    }

    private fun trimSessions() {
        val maxLive = BrowserPrefs.maxLiveTabs(requireContext())
        val normalBg = tabs
            .filter {
                !it.isPrivate && it.id != activeId && it.session != null &&
                    !BrowserMediaController.isPlaying(it.id) && !downloading(it)
            }
            .sortedByDescending { it.lastUsed }
        val normalKeep = (maxLive - (if (activeTab()?.isPrivate == false) 1 else 0)).coerceAtLeast(0)
        var discarded = normalBg.drop(normalKeep).count(::discardSession)

        // Las privadas y Burner se recortan por separado para no cerrar nunca la última sesión
        // incógnito mientras existan pestañas privadas abiertas (evita borrar su perfil en memoria).
        val livePrivateCount = tabs.count { it.isPrivate && it.session != null }
        if (livePrivateCount > PRIVATE_LIVE_LIMIT) {
            val privateBg = tabs
                .filter {
                    it.isPrivate && it.id != activeId && it.session != null &&
                        !BrowserMediaController.isPlaying(it.id) && !downloading(it)
                }
                .sortedByDescending { it.lastUsed }
            val activeIsPrivate = activeTab()?.isPrivate == true
            val privateKeep = (PRIVATE_LIVE_LIMIT - if (activeIsPrivate) 1 else 0).coerceAtLeast(1)
            discarded += privateBg.drop(privateKeep).count(::discardSession)
        }
        if (discarded > 0) persist()
    }

    private fun restoreOrCreate() {
        val context = requireContext()

        val saved = TabStore.read(context)
        if (BrowserPrefs.restoreTabs(context)) {
            saved?.let { raw ->
                runCatching {
                    val array = JSONArray(raw)

                    for (i in 0 until array.length()) {
                        val o = array.optJSONObject(i) ?: continue
                        runCatching {
                            tabs += BrowserTab(
                                id = o.optString("id").ifBlank {
                                    UUID.randomUUID().toString()
                                },
                                url = o.optString(
                                    "url",
                                    BrowserPrefs.homePage(context)
                                ).let { restoredUrl ->
                                    val candidate =
                                        if (restoredUrl.startsWith("resource://android/assets/home/")) {
                                            BrowserPrefs.homePage(context)
                                        } else {
                                            restoredUrl
                                        }

                                    if (isSafeAppNavigationUrl(candidate)) {
                                        candidate
                                    } else {
                                        BrowserPrefs.homePage(context)
                                    }
                                },
                                title = o.optString("title", "Pestaña"),
                                isPrivate = false,
                                groupName = TabGroupRules.name(o.optString("groupName")),
                                networkProfile = if (o.has("network") && !o.isNull("network")) TabNetworkProfile.fromJson(o.optJSONObject("network")) ?: TabNetworkProfile(type = "invalid") else null,
                                desktopMode = o.optBoolean("desktopMode", false),
                                pinned = o.optBoolean("pinned", false),
                                lastUsed = o.optLong(
                                    "lastUsed",
                                    System.currentTimeMillis()
                                ),
                                isLoading =
                                    o.optBoolean(
                                        "loading",
                                        false
                                    ),
                                sessionState = o.optString("sessionState")
                                    .takeIf { it.isNotBlank() && it != "null" }
                            )
                        }
                    }

                    activeId = BrowserPrefs.activeTabId(context)
                        ?.takeIf { id -> tabs.any { it.id == id } }
                }
            }
        }

        if (tabs.isEmpty()) {
            val tab = BrowserTab(url = BrowserPrefs.homePage(context))
            tabs += tab
            activeId = tab.id
        }

        if (activeId == null) activeId = tabs.first().id

        activeTab()?.let { ensureSession(it) }
        persist()
    }

    private val persistHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val persistTask = Runnable { persistNow() }

    /*
     * Se llama en cada título, progreso o cambio de estado de sesión. Agrupar
     * las escrituras evita serializar todas las pestañas (con su historial)
     * decenas de veces por segundo en el hilo principal.
     */
    private fun persist() {
        persistHandler.removeCallbacks(persistTask)
        persistHandler.postDelayed(persistTask, 500L)
    }

    private class TabSnapshot(
        val id: String,
        val url: String,
        val title: String,
        val desktopMode: Boolean,
        val pinned: Boolean,
        val lastUsed: Long,
        val loading: Boolean,
        val sessionState: String,
        val groupName: String?,
        val network: JSONObject?
    )

    /** Escritura inmediata: al ir a segundo plano o cerrar sesiones. */
    fun persistNow() { persistWithResult() }

    internal fun persistWithResult(): java.util.concurrent.Future<Boolean>? {
        persistHandler.removeCallbacks(persistTask)
        val context = appContext ?: return null

        // Copia barata en el hilo principal; el JSON se arma en segundo plano.
        val snapshot = tabs.filterNot { it.isPrivate }.map { tab ->
            TabSnapshot(
                tab.id, tab.url, tab.title, tab.desktopMode, tab.pinned,
                tab.lastUsed, tab.isLoading, tab.sessionState ?: "", tab.groupName, tab.networkProfile?.json()
            )
        }

        val saved = TabStore.write(context) {
            val array = JSONArray()
            snapshot.forEach { tab ->
                array.put(
                    JSONObject().apply {
                        put("id", tab.id)
                        put("url", UrlSafety.stripCredentials(tab.url))
                        put("title", tab.title)
                        put("desktopMode", tab.desktopMode)
                        put("pinned", tab.pinned)
                        put("lastUsed", tab.lastUsed)
                        put("loading", tab.loading)
                        put("sessionState", tab.sessionState)
                        put("groupName", tab.groupName ?: "")
                        put("network", tab.network)
                    }
                )
            }
            array.toString()
        }

        val activeTabId = activeTab()?.takeUnless { it.isPrivate }?.id
        if (BrowserPrefs.activeTabId(context) != activeTabId) {
            BrowserPrefs.setActiveTabId(context, activeTabId)
        }
        return saved
    }

    /**
     * Android avisa que falta memoria: cerrar las sesiones de pestañas en
     * segundo plano (conservan URL e historial y se restauran al volver).
     * Las privadas se respetan: cerrarlas borraría su contenido.
     */
    /**
     * Solo una presión de memoria real descarta pestañas. TRIM_MEMORY_BACKGROUND
     * llega siempre que la app pasa a segundo plano (en Android 14+ es casi la
     * única señal) y descartar con ella reiniciaba las pestañas sin motivo.
     */
    fun onTrimMemory(level: Int) {
        if (!initialized) return
        TabPreviewStore.trimMemory(level)
        // Hasta 10 miniaturas de pestañas cerradas (para Deshacer) que la caché LRU no controla.
        if (MemoryPressure.cacheAction(level) == MemoryPressure.CacheAction.CLEAR) {
            recentlyClosed.forEach { it.preview = null }
        }
        val critical = level == 15 /* RUNNING_CRITICAL */ || level >= 80 /* COMPLETE */
        val realBackgroundPressure = !critical && level >= 40 /* TRIM_MEMORY_BACKGROUND */ && run {
            val am = appContext?.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            if (am == null) false else {
                val mi = android.app.ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                mi.lowMemory || (mi.threshold > 0L && mi.availMem < mi.threshold * 3L / 2L)
            }
        }
        if (!critical && !realBackgroundPressure) return
        val keepBg = if (critical) 0 else 2
        val discarded = tabs.filter {
            it.id != activeId && it.session != null && !it.isPrivate &&
                !BrowserMediaController.isPlaying(it.id) && !downloading(it)
        }.sortedByDescending { it.lastUsed }.drop(keepBg).count(::discardSession)
        if (discarded > 0) persist()
    }

    private fun notifyActive() {
        val tab = activeTab() ?: return
        val session = ensureSession(tab)
        listener?.onActiveTabChanged(tab, session)
        listener?.onTabChanged(tab)
    }

    /** true si MainActivity ya inicializó el gestor (Configuración puede abrirse antes al restaurar). */
    val isInitialized: Boolean get() = appContext != null

    private fun requireContext(): Context =
        requireNotNull(appContext) {
            "TabManager.initialize debe ejecutarse primero"
        }
}
