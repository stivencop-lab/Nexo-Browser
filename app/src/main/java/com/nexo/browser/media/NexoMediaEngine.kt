package com.nexo.browser.media

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.nexo.browser.BrowserMediaController
import com.nexo.browser.LiveCaptions
import com.nexo.browser.MediaNotificationLayout
import com.nexo.browser.NexoSheets
import com.nexo.browser.NexoUi
import com.nexo.browser.PageBridge
import com.nexo.browser.R
import com.nexo.browser.TabManager
import com.nexo.browser.ThemeManager
import com.nexo.browser.Toastish
import com.nexo.browser.engine.EngineSession
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Nexo Media Engine: capa unificada de control multimedia avanzado y Reproductor Nexo
 * nativo HTML5 sobre cualquier `<video>` o reproductor embebido compatible.
 *
 * Incluye:
 * - Reproductor Nexo (modo cine): sustituye los controles del sitio sobre el video vivo
 *   (sin romper MSE/HLS/cookies) con barra interactiva, saltos ±10 s, silencio y bucle.
 * - Velocidad de reproducción (0.5x–2.5x), salto configurable (±5/10/15/30 s), play/pause.
 * - Gestos en pantalla completa (brillo, volumen, búsqueda horizontal, 2× al mantener) + bloqueo.
 * - Subtítulos inteligentes con desplazamiento temporal (`offsetMs`) sin alterar `video.currentTime`.
 * - Detección honesta de DRM/EME (informa limitaciones sin intentar eludir DRM).
 * - Preferencias por sitio persistidas y restauradas automáticamente al cambiar de video.
 */
object NexoMediaEngine {
    interface Listener {
        fun onMediaStateChanged(tabId: String)
    }

    data class MediaSnapshot(
        val tabId: String,
        val present: Boolean = false,
        val playing: Boolean = false,
        val playbackRate: Float = 1.0f,
        val currentTimeSec: Double = 0.0,
        val durationSec: Double = 0.0,
        val drmProtected: Boolean = false,
        val hasTextTracks: Boolean = false,
        val captionOffsetMs: Int = 0,
        val loop: Boolean = false,
        val bufferedAheadSec: Double = 0.0,
        /** `SystemClock.elapsedRealtime()` del informe: la página solo informa cambios. */
        val reportedAtMs: Long = 0L,
        val muted: Boolean = false,
        /** La página deja saltar a otra posición (rango `seekable` de más de 1 s). */
        val seekable: Boolean = true
    ) {
        /** Posición estimada ahora (extrapolada si se reproduce). */
        fun positionNow(nowMs: Long): Double {
            if (!playing || reportedAtMs <= 0L) return currentTimeSec
            val est = currentTimeSec + (nowMs - reportedAtMs).coerceAtLeast(0L) / 1000.0 * playbackRate
            return if (durationSec > 0) est.coerceAtMost(durationSec) else est
        }
    }

    data class TimedCue(val id: Int, val startSec: Double, val endSec: Double, val text: String)

    private val snapshots = ConcurrentHashMap<String, MediaSnapshot>()
    private val lastAppliedSite = ConcurrentHashMap<String, String>()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun snapshot(tabId: String?): MediaSnapshot? = tabId?.let { snapshots[it] }

    /**
     * Selecciona líneas activas aplicando un desplazamiento de subtítulos [offsetMs]
     * sin modificar jamás `video.currentTime`. Puro: probado en la JVM.
     */
    fun selectCuesAtTime(cues: List<TimedCue>, mediaTimeSec: Double, offsetMs: Int): List<TimedCue> {
        if (cues.isEmpty() || !mediaTimeSec.isFinite()) return emptyList()
        val shifted = (mediaTimeSec + MediaSitePrefs.clampOffsetMs(offsetMs) / 1000.0).coerceAtLeast(0.0)
        return cues.filter { shifted >= it.startSec && shifted < it.endSec }.take(4)
    }

    /** Formatea un desplazamiento temporal en segundos con signo (ej. "+0.50 s", "0.00 s"). */
    fun formatOffset(offsetMs: Int): String {
        val clamped = MediaSitePrefs.clampOffsetMs(offsetMs)
        val sec = clamped / 1000.0
        return when {
            clamped > 0 -> String.format(java.util.Locale.US, "+%.2f s", sec)
            clamped < 0 -> String.format(java.util.Locale.US, "%.2f s", sec)
            else -> "0.00 s"
        }
    }

    fun onVideoState(
        context: Context,
        tabId: String,
        session: EngineSession,
        host: String?,
        present: Boolean,
        playing: Boolean,
        playbackRate: Float,
        currentTimeSec: Double,
        durationSec: Double,
        drmProtected: Boolean,
        hasTextTracks: Boolean,
        loop: Boolean = false,
        bufferedAheadSec: Double = 0.0,
        muted: Boolean = false,
        seekable: Boolean = true
    ) {
        val prev = snapshots[tabId]
        val cleanRate = MediaSitePrefs.clampSpeed(playbackRate)
        val siteCfg = MediaSitePrefs.forSite(context, host)
        val next = MediaSnapshot(
            tabId = tabId,
            present = present,
            playing = playing,
            playbackRate = cleanRate,
            currentTimeSec = if (currentTimeSec.isFinite() && currentTimeSec >= 0.0) currentTimeSec else 0.0,
            durationSec = if (durationSec.isFinite() && durationSec >= 0.0) durationSec else 0.0,
            drmProtected = drmProtected,
            hasTextTracks = hasTextTracks,
            captionOffsetMs = siteCfg.captionOffsetMs,
            loop = loop,
            bufferedAheadSec = if (bufferedAheadSec.isFinite() && bufferedAheadSec > 0) bufferedAheadSec else 0.0,
            reportedAtMs = SystemClock.elapsedRealtime(),
            muted = muted,
            seekable = seekable
        )
        snapshots[tabId] = next

        // Aplicar preferencias guardadas del sitio una vez cuando aparece un video nuevo.
        val siteKey = MediaSitePrefs.normalizeHost(host)
        if (present && siteKey.isNotEmpty() && (prev == null || !prev.present || lastAppliedSite[tabId] != siteKey)) {
            lastAppliedSite[tabId] = siteKey
            if (siteCfg.speed != 1.0f && abs(cleanRate - siteCfg.speed) > 0.04f) {
                sendSpeed(session, siteCfg.speed)
            }
            if (siteCfg.captionOffsetMs != 0) {
                sendCaptionOffset(session, siteCfg.captionOffsetMs)
            }
        }
        if (listeners.isNotEmpty()) {
            main.post { listeners.forEach { it.onMediaStateChanged(tabId) } }
        }
    }

    fun resetTab(tabId: String) {
        snapshots.remove(tabId)
        lastAppliedSite.remove(tabId)
    }

    fun sendPlayPause(session: EngineSession?, command: String = "toggle"): Boolean =
        PageBridge.sendMediaCommand(session, JSONObject().put("action", command))

    fun sendSeekRelative(session: EngineSession?, deltaSeconds: Int): Boolean {
        if (deltaSeconds == 0) return false
        LiveCaptions.onVideoSeeked(session)
        val sent = PageBridge.sendMediaCommand(session, JSONObject().put("action", "seek_relative").put("delta", deltaSeconds))
        if (sent) applyOptimisticSeek(session) { snap, now -> snap.positionNow(now) + deltaSeconds }
        return sent
    }

    fun sendSpeed(session: EngineSession?, speed: Float): Boolean {
        val clamped = MediaSitePrefs.clampSpeed(speed)
        return PageBridge.sendMediaCommand(session, JSONObject().put("action", "set_speed").put("speed", clamped.toDouble()))
    }

    fun sendSeekTo(session: EngineSession?, seconds: Double): Boolean {
        if (!seconds.isFinite()) return false
        LiveCaptions.onVideoSeeked(session)
        val target = seconds.coerceAtLeast(0.0)
        val sent = PageBridge.sendMediaCommand(session, JSONObject().put("action", "seek_to").put("time", target))
        if (sent) applyOptimisticSeek(session) { _, _ -> target }
        return sent
    }

    /**
     * La página confirma el salto ~250 ms después (su informe va con retardo). Mientras tanto
     * la barra, el tiempo y los toques seguidos parten del destino y no de la posición vieja:
     * antes la barra volvía atrás un instante y los saltos seguidos se pisaban.
     */
    private fun applyOptimisticSeek(session: EngineSession?, target: (MediaSnapshot, Long) -> Double) {
        val tabId = session?.let { TabManager.tabForSession(it)?.id } ?: return
        val snap = snapshots[tabId]?.takeIf { it.present && it.seekable } ?: return
        val now = SystemClock.elapsedRealtime()
        snapshots[tabId] = snap.copy(
            currentTimeSec = optimisticSeekPosition(target(snap, now), snap.durationSec),
            reportedAtMs = now
        )
        if (listeners.isNotEmpty()) main.post { listeners.forEach { it.onMediaStateChanged(tabId) } }
    }

    /** Destino optimista acotado a [0, duración] (puro: probado en la JVM). */
    internal fun optimisticSeekPosition(target: Double, durationSec: Double): Double {
        val clean = if (target.isFinite()) target.coerceAtLeast(0.0) else 0.0
        return if (durationSec.isFinite() && durationSec > 0.0) clean.coerceAtMost(durationSec) else clean
    }

    /** Velocidad temporal mientras se mantiene pulsado (se deshace al soltar). */
    fun sendHoldSpeed(session: EngineSession?, active: Boolean, speed: Float = MediaGestures.HOLD_SPEED): Boolean =
        PageBridge.sendMediaCommand(session, JSONObject().put("action", "hold_speed").put("active", active).put("speed", speed.toDouble()))

    fun sendFit(session: EngineSession?, fit: MediaGestures.Fit): Boolean =
        PageBridge.sendMediaCommand(session, JSONObject().put("action", "set_fit").put("fit", fit.css))

    fun sendLoop(session: EngineSession?, loop: Boolean): Boolean =
        PageBridge.sendMediaCommand(session, JSONObject().put("action", "set_loop").put("loop", loop))

    fun sendMute(session: EngineSession?, muted: Boolean): Boolean =
        PageBridge.sendMediaCommand(session, JSONObject().put("action", "set_mute").put("muted", muted))

    fun sendToggleMute(session: EngineSession?): Boolean =
        PageBridge.sendMediaCommand(session, JSONObject().put("action", "toggle_mute"))

    /** Activa o desactiva el aislamiento de video del Reproductor Nexo (modo cine HTML5). */
    fun sendNexoPlayer(session: EngineSession?, active: Boolean, play: Boolean = false): Boolean =
        PageBridge.sendMediaCommand(
            session,
            JSONObject().put("action", "set_nexo_player").put("active", active).put("play", play)
        )

    fun sendCaptionOffset(session: EngineSession?, offsetMs: Int): Boolean {
        val clamped = MediaSitePrefs.clampOffsetMs(offsetMs)
        return PageBridge.sendMediaCommand(session, JSONObject().put("action", "set_caption_offset").put("offsetMs", clamped))
    }

    /** Hoja nativa de Nexo Media Engine: Reproductor Nexo, velocidad, salto, subtítulos y preferencias por sitio. */
    fun showSheet(activity: Activity, onCaptionsChanged: () -> Unit = {}) {
        val tab = TabManager.activeTab() ?: return
        val session = tab.session
        val host = MediaSitePrefs.normalizeHost(tab.url)
        val snap = snapshot(tab.id)
        var siteCfg = MediaSitePrefs.forSite(activity, host)
        lateinit var sheet: Dialog
        val body = NexoUi.column(activity)

        if (snap?.drmProtected == true) {
            body.addView(NexoUi.note(activity,
                "Contenido protegido por DRM/EME detectado: los controles básicos y PiP dependen de las políticas del sitio; " +
                    "la captura de audio por página no está disponible por diseño."))
        }

        // --- Entrada directa al Reproductor Nexo nativo ---
        val mainActivity = activity as? com.nexo.browser.MainActivity
        val hasVideo = snap?.present == true ||
            BrowserMediaController.isVideoPresent(tab.id) ||
            BrowserMediaController.isVideoPlaying(tab.id)
        if (mainActivity != null && hasVideo) {
            val activePlayer = mainActivity.isNexoPlayerActive()
            body.addView(
                NexoUi.button(
                    activity,
                    if (activePlayer) "Volver al reproductor web" else "Abrir en Reproductor Nexo",
                    primary = !activePlayer
                ) {
                    sheet.dismiss()
                    if (activePlayer) mainActivity.exitNexoPlayer(keepFullscreen = true)
                    else mainActivity.openNexoPlayer()
                },
                NexoUi.buttonParams(activity, 2f)
            )
            body.addView(NexoUi.note(activity,
                "Reemplaza los controles de la página por el reproductor nativo de Nexo con barra de progreso, saltos ±${siteCfg.seekStepSec} s, silencio y gestos."))
        }

        // --- Controles rápidos de reproducción ---
        body.addView(NexoUi.section(activity, "Control de reproducción"))
        val quickRow = NexoUi.chipRow(activity, listOf(
            NexoUi.chip(activity, "-${siteCfg.seekStepSec} s", false) {
                sendSeekRelative(session, -siteCfg.seekStepSec)
            },
            NexoUi.chip(activity, if (snap?.playing == true) "Pausar" else "Reproducir", true) {
                sendPlayPause(session, "toggle")
                sheet.dismiss()
            },
            NexoUi.chip(activity, "+${siteCfg.seekStepSec} s", false) {
                sendSeekRelative(session, siteCfg.seekStepSec)
            }
        ))
        body.addView(quickRow)
        if (snap?.present == true && snap.durationSec > 0) {
            val now = SystemClock.elapsedRealtime()
            val pos = snap.positionNow(now)
            body.addView(TextView(activity).apply {
                text = buildString {
                    append(MediaNotificationLayout.formatTime(pos))
                    append(" / ")
                    append(MediaNotificationLayout.formatTime(snap.durationSec))
                    if (snap.bufferedAheadSec >= 1) append(" · ${snap.bufferedAheadSec.toInt()} s en búfer")
                }
                textSize = 13f
                typeface = NexoUi.regular(activity)
                setTextColor(ThemeManager.palette(activity).muted)
                setPadding(0, NexoUi.dp(activity, 8f), 0, 0)
            })
        }
        body.addView(NexoUi.chipRow(activity, listOf(
            NexoUi.chip(activity, "Desde el inicio", false) { sendSeekTo(session, 0.0) },
            NexoUi.chip(activity, if (snap?.muted == true) "Activar sonido" else "Silenciar", snap?.muted == true) {
                sendMute(session, snap?.muted != true)
                sheet.dismiss()
            },
            NexoUi.chip(activity, if (snap?.loop == true) "Repetir: sí" else "Repetir: no", snap?.loop == true) {
                sendLoop(session, snap?.loop != true)
                sheet.dismiss()
            },
            NexoUi.chip(activity, "Mini video", false) {
                sheet.dismiss()
                mainActivity?.startMiniPlayer()
            }
        )), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = NexoUi.dp(activity, 8f) })

        // --- Velocidad ---
        body.addView(NexoUi.section(activity, "Velocidad de reproducción"))
        val speedHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var currentSpeed = snap?.playbackRate ?: siteCfg.speed
        fun renderSpeeds() {
            speedHolder.removeAllViews()
            speedHolder.addView(NexoUi.chipRow(activity, MediaSitePrefs.SPEEDS.map { spd ->
                val label = if (spd == 1.0f) "1x" else "${spd}x"
                NexoUi.chip(activity, label, abs(currentSpeed - spd) < 0.04f) {
                    currentSpeed = spd
                    sendSpeed(session, spd)
                    if (host.isNotEmpty()) {
                        siteCfg = siteCfg.copy(speed = spd)
                        MediaSitePrefs.saveSite(activity, host, siteCfg)
                    }
                    renderSpeeds()
                }
            }))
        }
        renderSpeeds()
        body.addView(speedHolder)

        // --- Salto personalizable ---
        body.addView(NexoUi.section(activity, "Salto rápido (adelantar / retroceder)"))
        val seekHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun renderSeekSteps() {
            seekHolder.removeAllViews()
            seekHolder.addView(NexoUi.chipRow(activity, MediaSitePrefs.SEEK_STEPS.map { sec ->
                NexoUi.chip(activity, "${sec} s", siteCfg.seekStepSec == sec) {
                    siteCfg = siteCfg.copy(seekStepSec = sec)
                    MediaSitePrefs.setDefaultSeekStep(activity, sec)
                    if (host.isNotEmpty()) MediaSitePrefs.saveSite(activity, host, siteCfg)
                    renderSeekSteps()
                }
            }))
        }
        renderSeekSteps()
        body.addView(seekHolder)

        // --- Desplazamiento y tipografía de subtítulos ---
        body.addView(NexoUi.section(activity, "Subtítulos inteligentes"))
        val captionsActive = LiveCaptions.isActive(session)
        if (mainActivity != null) {
            body.addView(NexoUi.actionRow(
                activity,
                R.drawable.ic_menu_translate,
                if (captionsActive) "Subtítulos en vivo · activos" else "Activar subtítulos en vivo (CC)",
                if (captionsActive) LiveCaptions.sourceLabel(session) else "Pistas, reproductor, Deepgram o captura universal de Android"
            ) {
                sheet.dismiss()
                mainActivity.openCaptionsFromMediaSheet()
            })
        }
        val offsetLabel = TextView(activity).apply {
            textSize = 13.5f
            setTextColor(ThemeManager.palette(activity).text)
        }
        fun renderOffset() {
            offsetLabel.text = "Desplazamiento temporal: ${formatOffset(siteCfg.captionOffsetMs)} (no altera la posición del video)"
        }
        renderOffset()
        body.addView(offsetLabel)
        body.addView(NexoUi.chipRow(activity, listOf(
            NexoUi.chip(activity, "-0.50 s", false) {
                siteCfg = siteCfg.copy(captionOffsetMs = MediaSitePrefs.clampOffsetMs(siteCfg.captionOffsetMs - 500))
                applyOffset(activity, host, session, siteCfg)
                renderOffset()
            },
            NexoUi.chip(activity, "-0.25 s", false) {
                siteCfg = siteCfg.copy(captionOffsetMs = MediaSitePrefs.clampOffsetMs(siteCfg.captionOffsetMs - 250))
                applyOffset(activity, host, session, siteCfg)
                renderOffset()
            },
            NexoUi.chip(activity, "0 s", siteCfg.captionOffsetMs == 0) {
                siteCfg = siteCfg.copy(captionOffsetMs = 0)
                applyOffset(activity, host, session, siteCfg)
                renderOffset()
            },
            NexoUi.chip(activity, "+0.25 s", false) {
                siteCfg = siteCfg.copy(captionOffsetMs = MediaSitePrefs.clampOffsetMs(siteCfg.captionOffsetMs + 250))
                applyOffset(activity, host, session, siteCfg)
                renderOffset()
            },
            NexoUi.chip(activity, "+0.50 s", false) {
                siteCfg = siteCfg.copy(captionOffsetMs = MediaSitePrefs.clampOffsetMs(siteCfg.captionOffsetMs + 500))
                applyOffset(activity, host, session, siteCfg)
                renderOffset()
            }
        )))

        val fontHolder = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var currentFont = MediaSitePrefs.captionFont(activity)
        val fonts = listOf(MediaSitePrefs.FONT_SANS to "Sans", MediaSitePrefs.FONT_SERIF to "Serif", MediaSitePrefs.FONT_MONO to "Monospace")
        fun renderFonts() {
            fontHolder.removeAllViews()
            fontHolder.addView(NexoUi.chipRow(activity, fonts.map { (id, label) ->
                NexoUi.chip(activity, label, currentFont == id) {
                    currentFont = id
                    MediaSitePrefs.setCaptionFont(activity, id)
                    onCaptionsChanged()
                    renderFonts()
                }
            }))
        }
        renderFonts()
        body.addView(fontHolder)

        // --- Pantalla completa y gestos ---
        body.addView(NexoUi.section(activity, "Pantalla completa y gestos"))
        body.addView(NexoUi.switchRow(
            activity,
            "Usar Reproductor Nexo en pantalla completa",
            "Al ampliar un video, reemplaza los controles del sitio por el reproductor nativo de Nexo.",
            MediaSitePrefs.preferNexoPlayer(activity)
        ) { enabled ->
            MediaSitePrefs.setPreferNexoPlayer(activity, enabled)
        })
        body.addView(NexoUi.switchRow(
            activity,
            "Gestos de brillo y volumen",
            "Desliza verticalmente a la izquierda (brillo) o derecha (volumen) durante pantalla completa.",
            MediaSitePrefs.fullscreenGestures(activity)
        ) { enabled ->
            MediaSitePrefs.setFullscreenGestures(activity, enabled)
        })
        body.addView(NexoUi.note(activity,
            "Doble toque a los lados: ∓${siteCfg.seekStepSec} s · Arrastra en horizontal para buscar · Mantén pulsado para 2×."))
        body.addView(NexoUi.switchRow(
            activity,
            "Girar automáticamente",
            "Al entrar en pantalla completa, orienta la pantalla según el video (horizontal o vertical).",
            MediaSitePrefs.autoRotate(activity)
        ) { enabled ->
            MediaSitePrefs.setAutoRotate(activity, enabled)
        })

        if (host.isNotEmpty() && !siteCfg.isDefault()) {
            body.addView(NexoUi.button(activity, "Restablecer preferencias de $host") {
                MediaSitePrefs.clearSite(activity, host)
                sendSpeed(session, 1.0f)
                sendCaptionOffset(session, 0)
                sheet.dismiss()
                Toastish.show(activity, "Preferencias multimedia restablecidas para $host.")
            }, NexoUi.buttonParams(activity, 10f))
        }

        val subtitle = buildString {
            if (host.isNotEmpty()) append(host).append(" · ")
            append(if (hasVideo) "Video detectado (${currentSpeed}x)" else "Sin video activo en esta pestaña")
        }
        sheet = NexoSheets.show(
            activity,
            NexoSheets.column(activity, NexoSheets.header(activity, "Nexo Media Engine", subtitle), body)
        )
    }

    private fun applyOffset(activity: Activity, host: String, session: EngineSession?, siteCfg: MediaSitePrefs.SiteConfig) {
        MediaSitePrefs.setDefaultCaptionOffsetMs(activity, siteCfg.captionOffsetMs)
        if (host.isNotEmpty()) MediaSitePrefs.saveSite(activity, host, siteCfg)
        sendCaptionOffset(session, siteCfg.captionOffsetMs)
    }

    /**
     * Capa unificada del reproductor en pantalla completa con dos modos:
     * - **Modo Reproductor Nexo (cine)**: sustituye los controles del sitio con barra superior
     *   translúcida, controles centrales (-10 s / Play-Pause / +10 s), barra de progreso
     *   interactiva con búfer y vista previa temporal, silencio, repetición y bloqueo.
     * - **Modo pantalla completa web**: mantiene los controles propios del sitio con gestos
     *   táctiles y acceso en un toque para pasar al Reproductor Nexo.
     *
     * Los toques pasan por [PullRefreshLayout.touchFilter] antes que la página; en modo Nexo
     * ningún toque accidental se filtra a anuncios o capas ocultas del sitio.
     */
    class FullscreenOverlay(
        private val activity: Activity,
        private val hostContainer: com.nexo.browser.PullRefreshLayout,
        private val onOpenPanel: () -> Unit,
        private val onExitPlayer: () -> Unit = {},
        private val onToggleCaptions: () -> Unit = {},
        private val onOpenPip: () -> Unit = {},
        private val onModeChanged: (Boolean) -> Unit = {},
        /** Los controles inferiores aparecen o se ocultan (los subtítulos se apartan de la barra). */
        private val onControlsChanged: () -> Unit = {}
    ) {
        constructor(
            activity: Activity,
            hostContainer: com.nexo.browser.PullRefreshLayout,
            onOpenPanel: () -> Unit
        ) : this(activity, hostContainer, onOpenPanel, {}, {}, {}, {}, {})
        private var overlayRoot: FrameLayout? = null
        private var topScrim: View? = null
        private var bottomScrim: View? = null

        // Barra superior del Reproductor Nexo
        private var topCinemaBar: LinearLayout? = null
        private var titleView: TextView? = null
        private var subtitleView: TextView? = null
        private var cinemaCcBtn: TextView? = null
        private var cinemaSpeedBtn: TextView? = null
        private var cinemaFitBtn: TextView? = null

        // Controles centrales del Reproductor Nexo (-10s / Play-Pause / +10s)
        private var centerCluster: LinearLayout? = null
        private var rewindBtn: FrameLayout? = null
        private var rewindIcon: ImageView? = null
        private var rewindStepBadge: TextView? = null
        private var playPauseBtn: FrameLayout? = null
        private var playPauseIcon: ImageView? = null
        private var forwardBtn: FrameLayout? = null
        private var forwardIcon: ImageView? = null
        private var forwardStepBadge: TextView? = null

        // Barra inferior del Reproductor Nexo (vista previa, barra de tiempo, acciones)
        private var bottomCinemaBar: LinearLayout? = null
        private var scrubPreviewPill: TextView? = null
        private var seekBar: CinemaSeekBar? = null
        private var timeLabel: TextView? = null
        private var muteBtn: ImageView? = null
        private var loopBtn: TextView? = null

        // Barra compacta para pantalla completa web (y botón Desbloquear cuando está bloqueado)
        private var webBarScroll: HorizontalScrollView? = null
        private var webControlsBar: LinearLayout? = null
        private var webNexoBtn: TextView? = null
        private var webCcBtn: TextView? = null
        private var webLockBtn: TextView? = null
        private var webFitBtn: TextView? = null
        private var webSpeedBtn: TextView? = null

        // HUD flotante para gestos (brillo, volumen, búsqueda, 2x, doble toque)
        private var hud: LinearLayout? = null
        private var hudText: TextView? = null
        private var hudLevel: LevelBar? = null
        private var sideHud: TextView? = null

        private var nexoMode = false
        private var controlsVisible = true
        private var locked = false
        private var scrubbingSeekBar = false
        private var fit = MediaGestures.Fit.CONTAIN
        private var savedOrientation: Int? = null
        private var savedBrightness: Float? = null

        // Estado optimista breve para respuesta instantánea al pulsar Play/Mute/Loop.
        private var optimisticPlaying: Boolean? = null
        private var optimisticPlayingUntil = 0L
        private var optimisticMuted: Boolean? = null
        private var optimisticMutedUntil = 0L
        private var optimisticLoop: Boolean? = null
        private var optimisticLoopUntil = 0L
        private var lastDurationSec = 0.0
        private var lastPositionSec = 0.0
        private var lastSeekStep = 10

        // Insets seguros (recortes de pantalla / barras del sistema en horizontal y vertical).
        private var safeTop = 0
        private var safeBottom = 0
        private var safeLeft = 0
        private var safeRight = 0

        private val tmpRootLoc = IntArray(2)
        private val tmpViewLoc = IntArray(2)

        private val hideHud = Runnable { hud?.visibility = View.GONE }
        private val hideSide = Runnable { sideHud?.visibility = View.GONE }
        private val hideControlsTask = Runnable { hideControlsNow() }
        private val tickRunnable = object : Runnable {
            override fun run() {
                if (overlayRoot == null) return
                syncState()
                main.postDelayed(this, 250L)
            }
        }
        private val mediaListener = object : Listener {
            override fun onMediaStateChanged(tabId: String) {
                if (overlayRoot != null && tabId == TabManager.activeTab()?.id) syncState()
            }
        }

        // Estado del gesto en curso.
        private enum class Mode { NONE, CONTROLS, LOCKED, SEEK_TAP, HOLD, BRIGHTNESS, VOLUME, SCRUB }
        private var mode = Mode.NONE
        private var startX = 0f
        private var startY = 0f
        private var startZone = MediaGestures.Zone.PAGE
        private var startBrightness = 0.5f
        private var startVolume = 0
        private var maxVolume = 15
        private var scrubDelta = 0
        private var lastTapUpMs = 0L
        private var lastTapZone: MediaGestures.Zone? = null
        private var chainUntilMs = 0L
        private var chainZone: MediaGestures.Zone? = null
        private var chainSeconds = 0
        private var pass: ((MotionEvent) -> Boolean)? = null
        private var downEvent: MotionEvent? = null
        private val longPress = Runnable { startHold() }
        private val audio by lazy { activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
        private val slop by lazy { ViewConfiguration.get(activity).scaledTouchSlop.toFloat() }

        fun isAttached(): Boolean = overlayRoot != null
        fun isNexoMode(): Boolean = nexoMode && overlayRoot != null

        /**
         * Alto (px) que ocupan ahora los controles inferiores del Reproductor Nexo. Los subtítulos
         * en vivo se colocan por encima: antes tapaban la barra de progreso y se quedaban sus toques.
         */
        fun bottomControlsInset(): Int {
            val bar = bottomCinemaBar ?: return 0
            if (!nexoMode || locked || !controlsVisible || bar.visibility != View.VISIBLE) return 0
            return bar.height.takeIf { it > 0 } ?: dp(110f)
        }

        fun setActive(fullscreen: Boolean, nexoPlayer: Boolean = false) {
            if (!fullscreen) {
                detach()
                return
            }
            if (overlayRoot == null) {
                nexoMode = nexoPlayer
                attach()
                return
            }
            if (nexoMode != nexoPlayer) {
                nexoMode = nexoPlayer
                locked = false
                controlsVisible = true
                applyModeLayout()
                syncState()
                scheduleAutoHide()
            } else {
                syncState()
            }
        }

        fun refreshState() {
            if (overlayRoot != null) syncState()
        }

        fun detach() {
            main.removeCallbacks(hideHud)
            main.removeCallbacks(hideSide)
            main.removeCallbacks(hideControlsTask)
            main.removeCallbacks(longPress)
            main.removeCallbacks(tickRunnable)
            removeListener(mediaListener)
            if (mode == Mode.HOLD) sendHoldSpeed(session(), false)
            if (fit != MediaGestures.Fit.CONTAIN) sendFit(session(), MediaGestures.Fit.CONTAIN)
            fit = MediaGestures.Fit.CONTAIN
            mode = Mode.NONE
            locked = false
            nexoMode = false
            controlsVisible = true
            scrubbingSeekBar = false
            optimisticPlaying = null
            optimisticMuted = null
            optimisticLoop = null
            downEvent?.recycle()
            downEvent = null
            if (hostContainer.touchFilter != null) hostContainer.touchFilter = null
            savedOrientation?.let { runCatching { activity.requestedOrientation = it } }
            savedOrientation = null
            savedBrightness?.let { orig ->
                runCatching {
                    val attrs = activity.window.attributes
                    attrs.screenBrightness = orig
                    activity.window.attributes = attrs
                }
            }
            savedBrightness = null
            overlayRoot?.let { (it.parent as? ViewGroup)?.removeView(it) }
            overlayRoot = null
            topScrim = null
            bottomScrim = null
            topCinemaBar = null
            titleView = null
            subtitleView = null
            cinemaCcBtn = null
            cinemaSpeedBtn = null
            cinemaFitBtn = null
            centerCluster = null
            rewindBtn = null
            rewindIcon = null
            rewindStepBadge = null
            playPauseBtn = null
            playPauseIcon = null
            forwardBtn = null
            forwardIcon = null
            forwardStepBadge = null
            bottomCinemaBar = null
            scrubPreviewPill = null
            seekBar = null
            timeLabel = null
            muteBtn = null
            loopBtn = null
            webBarScroll = null
            webControlsBar = null
            webNexoBtn = null
            webCcBtn = null
            webLockBtn = null
            webFitBtn = null
            webSpeedBtn = null
            hud = null
            hudText = null
            hudLevel = null
            sideHud = null
        }

        private fun dp(v: Float): Int = (v * activity.resources.displayMetrics.density).toInt()
        private fun dpF(v: Float): Float = v * activity.resources.displayMetrics.density

        private fun session(): EngineSession? = TabManager.activeTab()?.session

        private fun gesturesOn() = MediaSitePrefs.fullscreenGestures(activity)

        /** Acento optimizado sobre fondo negro puro de cine (garantiza legibilidad en cualquier tema). */
        private fun cinemaAccent(): Int {
            val raw = ThemeManager.palette(activity).accent
            return if (ColorUtils.calculateLuminance(raw) < 0.30) {
                ColorUtils.blendARGB(raw, Color.WHITE, 0.42f)
            } else raw
        }

        private fun frostedCircle(fill: Int, stroke: Int, strokeDp: Float = 1f): RippleDrawable {
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(fill)
                setStroke(dp(strokeDp).coerceAtLeast(1), stroke)
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            return RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), bg, mask)
        }

        private fun frostedCapsule(fill: Int, stroke: Int, radiusDp: Float = 22f): GradientDrawable =
            GradientDrawable().apply {
                setColor(fill)
                cornerRadius = dpF(radiusDp)
                setStroke(dp(1f).coerceAtLeast(1), stroke)
            }

        private fun pillRipple(fill: Int? = null, stroke: Int? = null, radiusDp: Float = 18f): RippleDrawable {
            val content = if (fill != null || stroke != null) {
                GradientDrawable().apply {
                    setColor(fill ?: Color.TRANSPARENT)
                    cornerRadius = dpF(radiusDp)
                    if (stroke != null) setStroke(dp(1f).coerceAtLeast(1), stroke)
                }
            } else null
            val mask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dpF(radiusDp)
            }
            return RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), content, mask)
        }

        private fun attach() {
            val accent = cinemaAccent()
            val root = FrameLayout(activity).apply {
                // Los toques pasan por hostContainer.touchFilter; solo los controles visibles consumen toques.
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }

            // 1. Degradados cinematográficos superior e inferior (solo en modo Nexo).
            val tScrim = View(activity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0xD8000000.toInt(), 0x6A000000, 0x00000000)
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            root.addView(tScrim, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(124f), Gravity.TOP
            ))

            val bScrim = View(activity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(0xEA000000.toInt(), 0x86000000.toInt(), 0x00000000)
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            root.addView(bScrim, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(176f), Gravity.BOTTOM
            ))

            // 2. HUD central (brillo, volumen, arrastre temporal, 2x) y HUD lateral (doble toque).
            val pill = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                visibility = View.GONE
                setPadding(dp(18f), dp(12f), dp(18f), dp(12f))
                background = frostedCapsule(0xDE0E1015.toInt(), 0x29FFFFFF, 22f)
            }
            val hudLabel = TextView(activity).apply {
                setTextColor(Color.WHITE)
                textSize = 15f
                gravity = Gravity.CENTER
                typeface = NexoUi.medium(activity)
            }
            val level = LevelBar(activity, accent).apply { visibility = View.GONE }
            pill.addView(hudLabel)
            pill.addView(level, LinearLayout.LayoutParams(dp(146f), dp(4.5f)).apply { topMargin = dp(10f) })

            val side = TextView(activity).apply {
                visibility = View.GONE
                setTextColor(Color.WHITE)
                textSize = 15.5f
                gravity = Gravity.CENTER
                typeface = NexoUi.semiBold(activity)
                setPadding(dp(20f), dp(14f), dp(20f), dp(14f))
                background = frostedCapsule(0xA60E1015.toInt(), 0x30FFFFFF, 28f)
            }

            // 3. Controles centrales del Reproductor Nexo: -10 s · Play/Pause · +10 s.
            val center = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                clipChildren = false
                clipToPadding = false
            }

            fun buildSeekCircle(forward: Boolean): Triple<FrameLayout, ImageView, TextView> {
                val container = FrameLayout(activity).apply {
                    background = frostedCircle(0x73101218, 0x33FFFFFF, 1f)
                    isClickable = true
                    isFocusable = true
                    contentDescription = if (forward) "Adelantar 10 segundos" else "Retroceder 10 segundos"
                }
                val icon = ImageView(activity).apply {
                    setImageResource(if (forward) R.drawable.ic_media_forward_10 else R.drawable.ic_media_replay_10)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                }
                val badge = TextView(activity).apply {
                    setTextColor(Color.WHITE)
                    textSize = 10f
                    typeface = NexoUi.bold(activity)
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                container.addView(icon, FrameLayout.LayoutParams(dp(30f), dp(30f), Gravity.CENTER))
                container.addView(badge, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
                ).apply { topMargin = dp(2f) })
                container.setOnClickListener {
                    pulseButton(container)
                    triggerButtonSeek(forward)
                }
                return Triple(container, icon, badge)
            }

            val (rwBtn, rwIcon, rwBadge) = buildSeekCircle(forward = false)
            val (fwBtn, fwIcon, fwBadge) = buildSeekCircle(forward = true)

            val playBtn = FrameLayout(activity).apply {
                background = frostedCircle(0x9E101218.toInt(), 0x52FFFFFF, 1.4f)
                isClickable = true
                isFocusable = true
                contentDescription = "Reproducir o pausar"
            }
            val playIco = ImageView(activity).apply {
                setImageResource(R.drawable.ic_pip_pause)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            playBtn.addView(playIco, FrameLayout.LayoutParams(dp(36f), dp(36f), Gravity.CENTER))
            playBtn.setOnClickListener {
                pulseButton(playBtn)
                togglePlayPause()
            }

            center.addView(rwBtn, LinearLayout.LayoutParams(dp(56f), dp(56f)))
            center.addView(playBtn, LinearLayout.LayoutParams(dp(76f), dp(76f)).apply {
                marginStart = dp(28f)
                marginEnd = dp(28f)
            })
            center.addView(fwBtn, LinearLayout.LayoutParams(dp(56f), dp(56f)))
            root.addView(center, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))

            // 4. Barra superior del Reproductor Nexo (Salir + Título + cápsula de utilidades).
            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isSoundEffectsEnabled = false
                setOnClickListener { scheduleAutoHide() }
            }
            val backBtn = ImageView(activity).apply {
                setImageResource(R.drawable.ic_nav_back)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = "Salir del Reproductor Nexo"
                background = frostedCircle(0x78101218, 0x2EFFFFFF, 1f)
                isClickable = true
                isFocusable = true
                setOnClickListener { onExitPlayer() }
            }
            topBar.addView(backBtn, LinearLayout.LayoutParams(dp(48f), dp(48f)))

            val titleCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12f), 0, dp(10f), 0)
            }
            val titleTxt = TextView(activity).apply {
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = NexoUi.semiBold(activity)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subTxt = TextView(activity).apply {
                setTextColor(0xC2FFFFFF.toInt())
                textSize = 11.5f
                typeface = NexoUi.medium(activity)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                text = "Reproductor Nexo"
            }
            titleCol.addView(titleTxt)
            titleCol.addView(subTxt)
            topBar.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            fun compactTextBtn(label: String, desc: String, onClick: () -> Unit): TextView = TextView(activity).apply {
                text = label
                contentDescription = desc
                setTextColor(Color.WHITE)
                textSize = 12.5f
                typeface = NexoUi.semiBold(activity)
                gravity = Gravity.CENTER
                minWidth = dp(48f)
                minHeight = dp(48f)
                setPadding(dp(10f), 0, dp(10f), 0)
                background = pillRipple(radiusDp = 18f)
                setOnClickListener {
                    onClick()
                    scheduleAutoHide()
                }
            }

            fun compactIconBtn(iconRes: Int, desc: String, onClick: () -> Unit): ImageView = ImageView(activity).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = desc
                background = pillRipple(radiusDp = 20f)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onClick()
                    scheduleAutoHide()
                }
            }

            val topActionsScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
            }
            val topActions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4f), dp(2f), dp(4f), dp(2f))
                background = frostedCapsule(0x88101218.toInt(), 0x26FFFFFF, 22f)
            }
            val cCcBtn = compactTextBtn("CC", "Subtítulos en vivo") { onToggleCaptions() }
            val cPipBtn = compactIconBtn(R.drawable.ic_pip, "Abrir mini reproductor") { onOpenPip() }
            val cSpeedBtn = compactTextBtn(speedLabel(), "Velocidad de reproducción") { cycleSpeed() }
            val cFitBtn = compactTextBtn(fit.label, "Ajuste de imagen") { cycleFit() }
            val cRotateBtn = compactTextBtn("Girar", "Girar la pantalla") { rotate() }
            val cLockBtn = compactIconBtn(R.drawable.ic_lock, "Bloquear pantalla") { toggleLock() }
            val cMoreBtn = compactIconBtn(R.drawable.ic_menu_settings, "Más opciones multimedia") {
                if (!locked) onOpenPanel()
            }
            topActions.addView(cCcBtn)
            topActions.addView(cPipBtn, LinearLayout.LayoutParams(dp(48f), dp(48f)))
            topActions.addView(cSpeedBtn)
            topActions.addView(cFitBtn)
            topActions.addView(cRotateBtn)
            topActions.addView(cLockBtn, LinearLayout.LayoutParams(dp(48f), dp(48f)))
            topActions.addView(cMoreBtn, LinearLayout.LayoutParams(dp(48f), dp(48f)))
            topActionsScroll.addView(topActions)
            topBar.addView(topActionsScroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            root.addView(topBar, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP
            ))

            // 5. Barra inferior del Reproductor Nexo: burbuja de vista previa + CinemaSeekBar + tiempo y controles.
            val bottomBar = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isSoundEffectsEnabled = false
                setOnClickListener { scheduleAutoHide() }
            }

            val previewPill = TextView(activity).apply {
                visibility = View.GONE
                setTextColor(Color.WHITE)
                textSize = 13.5f
                typeface = NexoUi.mono(activity)
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
                background = frostedCapsule(0xE8101218.toInt(), 0x38FFFFFF, 16f)
            }
            bottomBar.addView(previewPill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(4f)
            })

            val barSeek = CinemaSeekBar(activity, accent).apply {
                setPadding(dp(14f), 0, dp(14f), 0)
                onScrubStart = { progress ->
                    scrubbingSeekBar = true
                    main.removeCallbacks(hideControlsTask)
                    updateScrubPreview(progress)
                }
                onScrubMove = { progress ->
                    updateScrubPreview(progress)
                }
                onScrubEnd = { progress ->
                    scrubbingSeekBar = false
                    scrubPreviewPill?.visibility = View.GONE
                    val target = MediaGestures.timeAtProgress(progress, lastDurationSec)
                    lastPositionSec = target
                    sendSeekTo(session(), target)
                    updateTimeLabel(target, lastDurationSec)
                    scheduleAutoHide()
                }
                onScrubCancel = {
                    scrubbingSeekBar = false
                    scrubPreviewPill?.visibility = View.GONE
                    scheduleAutoHide()
                }
                onBlockedTap = {
                    if (lastDurationSec <= 0.0) showHud("En directo: no hay una posición a la que saltar") else showNotSeekable()
                    scheduleAutoHide()
                }
            }
            bottomBar.addView(barSeek, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48f)
            ))

            val metaRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), 0, dp(10f), 0)
            }
            val tLabel = TextView(activity).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                typeface = NexoUi.mono(activity)
                fontFeatureSettings = "tnum"
                text = "0:00 / 0:00"
            }
            metaRow.addView(tLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val muteControl = compactIconBtn(R.drawable.ic_menu_volume_on, "Silenciar o activar sonido") {
                toggleMute()
            }
            val loopControl = compactTextBtn("Repetir", "Repetir video en bucle") {
                toggleLoop()
            }
            val webSwitchBtn = compactTextBtn("Web", "Cambiar al reproductor de la página") {
                switchToWebPlayer()
            }.apply {
                background = pillRipple(fill = 0x4D101218, stroke = 0x2EFFFFFF, radiusDp = 16f)
            }

            metaRow.addView(muteControl, LinearLayout.LayoutParams(dp(48f), dp(48f)))
            metaRow.addView(loopControl, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48f)
            ).apply { marginStart = dp(4f) })
            metaRow.addView(webSwitchBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48f)
            ).apply { marginStart = dp(6f) })

            bottomBar.addView(metaRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            root.addView(bottomBar, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            ))

            // 6. Barra compacta para pantalla completa web (y modo bloqueado).
            val wScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
            }
            val wBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
                background = frostedCapsule(0xCC101114.toInt(), 0x26FFFFFF, 24f)
            }
            fun webBarButton(label: String, description: String, accentPill: Boolean = false, onClick: () -> Unit): TextView = TextView(activity).apply {
                text = label
                contentDescription = description
                setTextColor(Color.WHITE)
                textSize = 12.5f
                typeface = if (accentPill) NexoUi.semiBold(activity) else NexoUi.medium(activity)
                gravity = Gravity.CENTER
                minWidth = dp(48f)
                minHeight = dp(48f)
                setPadding(dp(12f), 0, dp(12f), 0)
                background = if (accentPill) {
                    pillRipple(
                        fill = ColorUtils.setAlphaComponent(accent, 210),
                        stroke = 0x44FFFFFF,
                        radiusDp = 19f
                    )
                } else {
                    pillRipple(radiusDp = 20f)
                }
                setOnClickListener {
                    onClick()
                    if (!locked) scheduleAutoHide()
                }
            }
            val wNexoBtn = webBarButton("Reproductor Nexo", "Usar el reproductor nativo de Nexo", accentPill = true) {
                switchToNexoPlayer()
            }.apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_menu_play, 0, 0, 0)
                compoundDrawablePadding = dp(5f)
                compoundDrawableTintList = ColorStateList.valueOf(Color.WHITE)
            }
            val wCcBtn = webBarButton("CC", "Subtítulos en vivo") { onToggleCaptions() }
            val wLockBtn = webBarButton("Bloquear", "Bloquear los toques") { toggleLock() }
            val wRotateBtn = webBarButton("Girar", "Girar la pantalla") { rotate() }
            val wFitBtn = webBarButton(fit.label, "Ajuste de imagen") { cycleFit() }
            val wSpeedBtn = webBarButton(speedLabel(), "Velocidad de reproducción") { cycleSpeed() }
            val wPanelBtn = webBarButton("Más", "Abrir el panel multimedia") { if (!locked) onOpenPanel() }
            listOf(wNexoBtn, wCcBtn, wLockBtn, wRotateBtn, wFitBtn, wSpeedBtn, wPanelBtn).forEach { wBar.addView(it) }
            wScroll.addView(wBar)
            root.addView(wScroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
            ))
            // Los HUD van arriba de todo para que los avisos de brillo/volumen/salto no queden tapados.
            root.addView(pill, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))
            root.addView(side, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START
            ))

            overlayRoot = root
            hud = pill
            hudText = hudLabel
            hudLevel = level
            sideHud = side
            topScrim = tScrim
            bottomScrim = bScrim
            topCinemaBar = topBar
            titleView = titleTxt
            subtitleView = subTxt
            cinemaCcBtn = cCcBtn
            cinemaSpeedBtn = cSpeedBtn
            cinemaFitBtn = cFitBtn
            centerCluster = center
            rewindBtn = rwBtn
            rewindIcon = rwIcon
            rewindStepBadge = rwBadge
            playPauseBtn = playBtn
            playPauseIcon = playIco
            forwardBtn = fwBtn
            forwardIcon = fwIcon
            forwardStepBadge = fwBadge
            bottomCinemaBar = bottomBar
            scrubPreviewPill = previewPill
            seekBar = barSeek
            timeLabel = tLabel
            muteBtn = muteControl
            loopBtn = loopControl
            webBarScroll = wScroll
            webControlsBar = wBar
            webNexoBtn = wNexoBtn
            webCcBtn = wCcBtn
            webLockBtn = wLockBtn
            webFitBtn = wFitBtn
            webSpeedBtn = wSpeedBtn

            // Respetar recortes de cámara y gestos del sistema tanto en vertical como en horizontal.
            ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
                safeTop = bars.top
                safeBottom = bars.bottom
                safeLeft = bars.left
                safeRight = bars.right
                applySafeInsets()
                insets
            }
            root.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                if ((r - l) != (oldR - oldL) || (b - t) != (oldB - oldT)) {
                    applySafeInsets()
                    onControlsChanged()
                }
            }

            // Colocar justo debajo de captionView para que los subtítulos en vivo queden nítidos encima.
            val caption = hostContainer.findViewById<View>(R.id.captionView)
            val insertIdx = if (caption != null) hostContainer.indexOfChild(caption).coerceAtLeast(0) else hostContainer.childCount
            hostContainer.addView(
                root,
                insertIdx,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            ViewCompat.requestApplyInsets(root)
            applySafeInsets()
            hostContainer.touchFilter = { event, passThrough -> onTouch(event, passThrough) }
            addListener(mediaListener)

            controlsVisible = true
            applyModeLayout()
            syncState()
            autoRotate()
            scheduleAutoHide()
            main.removeCallbacks(tickRunnable)
            main.postDelayed(tickRunnable, 250L)
        }

        private fun applySafeInsets() {
            val padSideL = maxOf(dp(14f), safeLeft + dp(8f))
            val padSideR = maxOf(dp(14f), safeRight + dp(8f))
            val padTop = maxOf(dp(14f), safeTop + dp(8f))
            val padBottom = maxOf(dp(14f), safeBottom + dp(8f))

            topCinemaBar?.setPadding(padSideL, padTop, padSideR, dp(8f))
            bottomCinemaBar?.setPadding(padSideL, dp(6f), padSideR, padBottom)
            (webBarScroll?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = padTop
                lp.marginStart = padSideL
                lp.marginEnd = padSideR
                webBarScroll?.layoutParams = lp
            }
        }

        private fun applyModeLayout() {
            val showCinema = nexoMode && controlsVisible && !locked
            val showWeb = (!nexoMode || locked) && controlsVisible

            topScrim?.visibility = if (showCinema) View.VISIBLE else View.GONE
            bottomScrim?.visibility = if (showCinema) View.VISIBLE else View.GONE
            topCinemaBar?.visibility = if (showCinema) View.VISIBLE else View.GONE
            centerCluster?.visibility = if (showCinema) View.VISIBLE else View.GONE
            bottomCinemaBar?.visibility = if (showCinema) View.VISIBLE else View.GONE
            if (!showCinema) scrubPreviewPill?.visibility = View.GONE

            webBarScroll?.visibility = if (showWeb) View.VISIBLE else View.GONE
            webControlsBar?.let { bar ->
                for (i in 0 until bar.childCount) {
                    val child = bar.getChildAt(i)
                    child.visibility = if (!locked || child === webLockBtn) View.VISIBLE else View.GONE
                }
            }
            webLockBtn?.text = if (locked) "Desbloquear" else "Bloquear"
            webLockBtn?.contentDescription = if (locked) "Desbloquear los toques" else "Bloquear los toques"
            // Tras medir la barra: los subtítulos se recolocan por encima de ella (o bajan al ocultarla).
            overlayRoot?.post { if (overlayRoot != null) onControlsChanged() }
        }

        private fun setControlsVisible(visible: Boolean, animate: Boolean = true) {
            if (controlsVisible == visible && (!visible || overlayRoot != null)) {
                if (visible) scheduleAutoHide()
                return
            }
            controlsVisible = visible
            if (visible) {
                applyModeLayout()
                val targets = activeControlViews()
                if (animate && !NexoUi.reducedMotion(activity)) {
                    targets.forEach { v ->
                        v.animate().cancel()
                        v.alpha = 0f
                        v.animate().alpha(1f).setDuration(170L).start()
                    }
                } else {
                    targets.forEach { it.alpha = 1f }
                }
                syncState()
                main.removeCallbacks(tickRunnable)
                main.postDelayed(tickRunnable, 250L)
                scheduleAutoHide()
            } else {
                main.removeCallbacks(hideControlsTask)
                main.removeCallbacks(tickRunnable)
                val targets = activeControlViews()
                if (animate && !NexoUi.reducedMotion(activity) && targets.isNotEmpty()) {
                    var remaining = targets.size
                    targets.forEach { v ->
                        v.animate().cancel()
                        v.animate().alpha(0f).setDuration(180L).withEndAction {
                            v.alpha = 1f
                            remaining--
                            if (remaining <= 0 && !controlsVisible) applyModeLayout()
                        }.start()
                    }
                } else {
                    applyModeLayout()
                }
            }
        }

        private fun activeControlViews(): List<View> =
            if (nexoMode && !locked) {
                listOfNotNull(topScrim, bottomScrim, topCinemaBar, centerCluster, bottomCinemaBar)
            } else {
                listOfNotNull(webBarScroll)
            }

        private fun hideControlsNow() {
            if (scrubbingSeekBar) return
            if (nexoMode && !locked && !resolvedPlaying()) return
            setControlsVisible(false, animate = true)
        }

        private fun scheduleAutoHide() {
            main.removeCallbacks(hideControlsTask)
            if (!controlsVisible || scrubbingSeekBar) return
            if (nexoMode && !locked && !resolvedPlaying()) return
            val delay = if (locked) 2800L else 3800L
            main.postDelayed(hideControlsTask, delay)
        }

        // ---------------------------------------------------------------- sincronización de estado

        private fun resolvedPlaying(): Boolean {
            val now = SystemClock.uptimeMillis()
            optimisticPlaying?.let { if (now < optimisticPlayingUntil) return it }
            val tab = TabManager.activeTab() ?: return false
            val snap = snapshot(tab.id)
            if (snap?.present == true) return snap.playing
            return BrowserMediaController.isVideoPlaying(tab.id) || BrowserMediaController.isPlaying(tab.id)
        }

        private fun resolvedMuted(): Boolean {
            val now = SystemClock.uptimeMillis()
            optimisticMuted?.let { if (now < optimisticMutedUntil) return it }
            return snapshot(TabManager.activeTab()?.id)?.muted == true
        }

        private fun resolvedLoop(): Boolean {
            val now = SystemClock.uptimeMillis()
            optimisticLoop?.let { if (now < optimisticLoopUntil) return it }
            return snapshot(TabManager.activeTab()?.id)?.loop == true
        }

        private fun syncState() {
            val tab = TabManager.activeTab() ?: return
            val snap = snapshot(tab.id)
            val details = BrowserMediaController.mediaDetails(tab.id)
            val nowElapsed = SystemClock.elapsedRealtime()
            val playing = resolvedPlaying()
            val muted = resolvedMuted()
            val loop = resolvedLoop()
            val accent = cinemaAccent()

            // Título y subtítulo del Reproductor Nexo
            val rawTitle = tab.title.takeIf { it.isNotBlank() && it != tab.url }
                ?: details?.artist?.takeIf { it.isNotBlank() }
                ?: MediaSitePrefs.normalizeHost(tab.url).ifBlank { "Video" }
            if (titleView?.text?.toString() != rawTitle) titleView?.text = rawTitle

            val duration = when {
                snap != null && snap.present && snap.durationSec > 0 -> snap.durationSec
                details != null && details.durationSec > 0 -> details.durationSec
                else -> 0.0
            }
            val pos = when {
                snap != null && snap.present -> snap.positionNow(nowElapsed)
                details != null -> details.positionAt(nowElapsed, playing)
                else -> 0.0
            }
            val bufferedAhead = if (snap != null && snap.present) snap.bufferedAheadSec else 0.0
            lastDurationSec = duration
            if (!scrubbingSeekBar) lastPositionSec = pos

            val sub = buildString {
                append("Reproductor Nexo")
                if (duration <= 0.0 && (snap?.present == true || playing)) append(" · EN VIVO")
                if (snap?.drmProtected == true) append(" · DRM")
            }
            if (subtitleView?.text?.toString() != sub) subtitleView?.text = sub

            // Icono central Play / Pause (ligero ajuste óptico del triángulo Play)
            playPauseIcon?.let { ico ->
                ico.setImageResource(if (playing) R.drawable.ic_pip_pause else R.drawable.ic_pip_play)
                ico.translationX = if (playing) 0f else dpF(2f)
            }
            playPauseBtn?.contentDescription = if (playing) "Pausar" else "Reproducir"

            // Paso de salto dinámico (-5/-10/-15/-30 s)
            val step = MediaSitePrefs.forSite(activity, tab.url).seekStepSec
            if (step != lastSeekStep) {
                lastSeekStep = step
                updateSeekStepIcons(step)
            }

            // Barra de tiempo interactiva
            if (!scrubbingSeekBar) {
                seekBar?.setState(
                    progress = if (duration > 0.0) (pos / duration).toFloat() else 1f,
                    buffered = if (duration > 0.0) ((pos + bufferedAhead) / duration).toFloat() else 1f,
                    seekable = duration > 0.0 && canSeekNow()
                )
                updateTimeLabel(pos, duration)
            }

            // Silencio
            muteBtn?.setImageResource(if (muted) R.drawable.ic_menu_volume_off else R.drawable.ic_menu_volume_on)
            muteBtn?.imageTintList = ColorStateList.valueOf(if (muted) accent else Color.WHITE)
            muteBtn?.contentDescription = if (muted) "Activar sonido" else "Silenciar"

            // Bucle
            loopBtn?.let { btn ->
                btn.setTextColor(if (loop) Color.WHITE else 0xD4FFFFFF.toInt())
                btn.background = if (loop) {
                    pillRipple(fill = ColorUtils.setAlphaComponent(accent, 185), stroke = 0x44FFFFFF, radiusDp = 16f)
                } else {
                    pillRipple(radiusDp = 16f)
                }
            }

            // CC activo
            val ccOn = LiveCaptions.isActive(tab.session)
            fun styleCc(btn: TextView?) {
                btn ?: return
                btn.background = if (ccOn) {
                    pillRipple(fill = ColorUtils.setAlphaComponent(accent, 210), stroke = 0x44FFFFFF, radiusDp = 18f)
                } else {
                    pillRipple(radiusDp = 18f)
                }
            }
            styleCc(cinemaCcBtn)
            styleCc(webCcBtn)

            // Velocidad y ajuste
            val sLabel = speedLabel()
            if (cinemaSpeedBtn?.text?.toString() != sLabel) cinemaSpeedBtn?.text = sLabel
            if (webSpeedBtn?.text?.toString() != sLabel) webSpeedBtn?.text = sLabel
            if (cinemaFitBtn?.text?.toString() != fit.label) cinemaFitBtn?.text = fit.label
            if (webFitBtn?.text?.toString() != fit.label) webFitBtn?.text = fit.label
        }

        private fun updateSeekStepIcons(step: Int) {
            val isTen = step == 10
            rewindIcon?.setImageResource(if (isTen) R.drawable.ic_media_replay_10 else R.drawable.ic_pip_replay)
            forwardIcon?.setImageResource(if (isTen) R.drawable.ic_media_forward_10 else R.drawable.ic_pip_forward)
            rewindStepBadge?.visibility = if (isTen) View.GONE else View.VISIBLE
            forwardStepBadge?.visibility = if (isTen) View.GONE else View.VISIBLE
            rewindStepBadge?.text = step.toString()
            forwardStepBadge?.text = step.toString()
            rewindBtn?.contentDescription = "Retroceder $step segundos"
            forwardBtn?.contentDescription = "Adelantar $step segundos"
        }

        private fun updateTimeLabel(posSec: Double, durSec: Double) {
            timeLabel?.text = if (durSec > 0.0) {
                "${MediaNotificationLayout.formatTime(posSec)} / ${MediaNotificationLayout.formatTime(durSec)}"
            } else {
                "● EN VIVO"
            }
        }

        private fun updateScrubPreview(progress: Float) {
            val target = MediaGestures.timeAtProgress(progress, lastDurationSec)
            val delta = (target - lastPositionSec).roundToInt()
            val sign = if (delta >= 0) "+" else "−"
            scrubPreviewPill?.text = buildString {
                append(MediaNotificationLayout.formatTime(target))
                if (lastDurationSec > 0.0) append(" / ").append(MediaNotificationLayout.formatTime(lastDurationSec))
                if (delta != 0) append("  ").append(sign).append(abs(delta)).append(" s")
            }
            scrubPreviewPill?.visibility = View.VISIBLE
            updateTimeLabel(target, lastDurationSec)
        }

        // ---------------------------------------------------------------- acciones del reproductor

        private fun togglePlayPause() {
            val next = !resolvedPlaying()
            optimisticPlaying = next
            optimisticPlayingUntil = SystemClock.uptimeMillis() + 650L
            sendPlayPause(session(), if (next) "play" else "pause")
            syncState()
            if (next) scheduleAutoHide() else main.removeCallbacks(hideControlsTask)
        }

        private fun toggleMute() {
            val next = !resolvedMuted()
            optimisticMuted = next
            optimisticMutedUntil = SystemClock.uptimeMillis() + 650L
            sendMute(session(), next)
            syncState()
            showHud(if (next) "Silenciado" else "Sonido activado")
        }

        private fun toggleLoop() {
            val next = !resolvedLoop()
            optimisticLoop = next
            optimisticLoopUntil = SystemClock.uptimeMillis() + 650L
            sendLoop(session(), next)
            syncState()
            showHud(if (next) "Repetir activado" else "Repetir desactivado")
        }

        /** El video de la página admite saltos (sin informe de la página se intenta igualmente). */
        private fun canSeekNow(): Boolean {
            val snap = snapshot(TabManager.activeTab()?.id) ?: return true
            return !snap.present || snap.seekable
        }

        private fun showNotSeekable() {
            showHud("Este video no permite adelantar ni retroceder")
        }

        private fun triggerButtonSeek(forward: Boolean) {
            if (!canSeekNow()) {
                showNotSeekable()
                scheduleAutoHide()
                return
            }
            val step = MediaSitePrefs.forSite(activity, TabManager.activeTab()?.url).seekStepSec
            val delta = if (forward) step else -step
            sendSeekRelative(session(), delta)
            val target = MediaGestures.scrubTarget(lastPositionSec, delta, lastDurationSec)
            lastPositionSec = target
            if (lastDurationSec > 0.0) {
                seekBar?.setState((target / lastDurationSec).toFloat(), 0f, true)
                updateTimeLabel(target, lastDurationSec)
            }
            showSideSeekBadge(forward, step)
            scheduleAutoHide()
        }

        private fun switchToNexoPlayer() {
            if (nexoMode) return
            nexoMode = true
            locked = false
            controlsVisible = true
            sendNexoPlayer(session(), true)
            applyModeLayout()
            syncState()
            onModeChanged(true)
            showHud("Reproductor Nexo")
            scheduleAutoHide()
        }

        private fun switchToWebPlayer() {
            if (!nexoMode) return
            nexoMode = false
            locked = false
            controlsVisible = true
            sendNexoPlayer(session(), false)
            applyModeLayout()
            syncState()
            onModeChanged(false)
            scheduleAutoHide()
        }

        private fun pulseButton(view: View) {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            if (NexoUi.reducedMotion(activity)) return
            view.animate().cancel()
            view.scaleX = 0.90f
            view.scaleY = 0.90f
            view.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
        }

        // ---------------------------------------------------------------- gestos

        private fun onTouch(event: MotionEvent, passThrough: (MotionEvent) -> Boolean): Boolean {
            val root = overlayRoot ?: return passThrough(event)
            pass = passThrough
            val now = SystemClock.uptimeMillis()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    main.removeCallbacks(longPress)
                    downEvent?.recycle()
                    downEvent = MotionEvent.obtain(event)
                    startX = event.x
                    startY = event.y
                    scrubDelta = 0
                    if (onControls(event)) {
                        mode = Mode.CONTROLS
                        return passThrough(event)
                    }
                    if (locked) {
                        mode = Mode.LOCKED
                        setControlsVisible(true, animate = true)
                        return true
                    }
                    mode = Mode.NONE
                    // En Reproductor Nexo no hay barras web que proteger: los gestos cubren toda la pantalla.
                    val zoneY = if (nexoMode) root.height * 0.5f else event.y
                    startZone = MediaGestures.zone(event.x, zoneY, root.width, root.height)
                    if (gesturesOn()) {
                        if (MediaGestures.continuesSeek(startZone, now, lastTapUpMs, lastTapZone, chainUntilMs, chainZone)) {
                            mode = Mode.SEEK_TAP
                            if (nexoMode && controlsVisible) setControlsVisible(false, animate = false)
                            seekTap(startZone, now)
                            return true
                        }
                        val lp = activity.window.attributes
                        startBrightness = if (lp.screenBrightness in 0.02f..1.0f) lp.screenBrightness else systemBrightness()
                        maxVolume = (audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                        startVolume = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                        if (startZone != MediaGestures.Zone.PAGE) main.postDelayed(longPress, MediaGestures.LONG_PRESS_MS)
                    }
                    // En modo Nexo el toque nunca pasa a la página oculta (evita anuncios o clics accidentales).
                    return if (nexoMode) true else passThrough(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    when (mode) {
                        Mode.CONTROLS -> return passThrough(event)
                        Mode.LOCKED, Mode.SEEK_TAP, Mode.HOLD -> return true
                        Mode.BRIGHTNESS, Mode.VOLUME, Mode.SCRUB -> {
                            updateDrag(event, root)
                            return true
                        }
                        Mode.NONE -> {
                            val dx = event.x - startX
                            val dy = startY - event.y
                            if (abs(dx) > slop || abs(dy) > slop) main.removeCallbacks(longPress)
                            if (!gesturesOn()) return if (nexoMode) true else passThrough(event)
                            val drag = MediaGestures.drag(startZone, dx, dy, slop)
                            if (drag == MediaGestures.Drag.NONE) return if (nexoMode) true else passThrough(event)
                            mode = when (drag) {
                                MediaGestures.Drag.BRIGHTNESS -> Mode.BRIGHTNESS
                                MediaGestures.Drag.VOLUME -> Mode.VOLUME
                                else -> Mode.SCRUB
                            }
                            if (!nexoMode) cancelPage(event)
                            updateDrag(event, root)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    val ended = mode
                    mode = Mode.NONE
                    when (ended) {
                        Mode.CONTROLS -> return passThrough(event)
                        Mode.NONE -> {
                            if (event.actionMasked == MotionEvent.ACTION_UP) {
                                lastTapUpMs = now
                                lastTapZone = startZone
                                if (nexoMode) {
                                    setControlsVisible(!controlsVisible, animate = true)
                                    return true
                                }
                                setControlsVisible(true, animate = true)
                            }
                            return if (nexoMode) true else passThrough(event)
                        }
                        Mode.SCRUB -> if (event.actionMasked == MotionEvent.ACTION_UP && scrubDelta != 0) {
                            if (canSeekNow()) sendSeekRelative(session(), scrubDelta) else showNotSeekable()
                        }
                        Mode.HOLD -> {
                            sendHoldSpeed(session(), false)
                            showHud("Velocidad normal")
                        }
                        Mode.SEEK_TAP -> {
                            lastTapUpMs = 0L
                            chainUntilMs = now + MediaGestures.SEEK_CHAIN_MS
                        }
                        else -> Unit
                    }
                    return true
                }
                else -> return if (mode == Mode.CONTROLS || (!nexoMode && mode == Mode.NONE)) passThrough(event) else true
            }
        }

        /** El reproductor web pierde el gesto en curso (deja de arrastrar su barra, etc.). */
        private fun cancelPage(event: MotionEvent) {
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            runCatching { pass?.invoke(cancel) }
            cancel.recycle()
        }

        private fun hitInRoot(view: View?, event: MotionEvent): Boolean {
            val root = overlayRoot ?: return false
            if (view == null || view.visibility != View.VISIBLE || view.alpha <= 0.05f || view.width <= 0 || view.height <= 0) {
                return false
            }
            root.getLocationInWindow(tmpRootLoc)
            view.getLocationInWindow(tmpViewLoc)
            val left = (tmpViewLoc[0] - tmpRootLoc[0]).toFloat()
            val top = (tmpViewLoc[1] - tmpRootLoc[1]).toFloat()
            return event.x >= left && event.x <= left + view.width && event.y >= top && event.y <= top + view.height
        }

        private fun onControls(event: MotionEvent): Boolean {
            // Permitir arrastrar los subtítulos en vivo también sobre el reproductor.
            val caption = hostContainer.findViewById<View>(R.id.captionView)
            if (hitInRoot(caption, event)) return true
            if (!controlsVisible) return false
            if (locked || !nexoMode) return hitInRoot(webBarScroll, event)
            return hitInRoot(topCinemaBar, event) ||
                hitInRoot(bottomCinemaBar, event) ||
                hitInRoot(rewindBtn, event) ||
                hitInRoot(playPauseBtn, event) ||
                hitInRoot(forwardBtn, event)
        }

        private fun systemBrightness(): Float =
            runCatching {
                android.provider.Settings.System.getInt(activity.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
            }.getOrDefault(0.5f).coerceIn(0.02f, 1f)

        private fun updateDrag(event: MotionEvent, root: View) {
            val dx = event.x - startX
            val dy = startY - event.y
            when (mode) {
                Mode.BRIGHTNESS -> {
                    val fraction = dy / (root.height * 0.6f).coerceAtLeast(180f)
                    val next = MediaGestures.brightness(startBrightness, fraction)
                    val attrs = activity.window.attributes
                    if (savedBrightness == null) savedBrightness = attrs.screenBrightness
                    attrs.screenBrightness = next
                    activity.window.attributes = attrs
                    showHud("Brillo ${(next * 100).roundToInt()} %", next)
                }
                Mode.VOLUME -> {
                    val am = audio ?: return
                    val fraction = dy / (root.height * 0.6f).coerceAtLeast(180f)
                    val next = MediaGestures.volume(startVolume, fraction, maxVolume)
                    if (next != am.getStreamVolume(AudioManager.STREAM_MUSIC)) {
                        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0) }
                    }
                    showHud(if (next == 0) "Silencio" else "Volumen ${next * 100 / maxVolume} %", next / maxVolume.toFloat())
                }
                Mode.SCRUB -> {
                    val tabId = TabManager.activeTab()?.id
                    val snap = snapshot(tabId)
                    val duration = snap?.durationSec?.takeIf { it > 0 } ?: lastDurationSec
                    scrubDelta = MediaGestures.scrubSeconds(dx, root.width, duration)
                    val current = snap?.positionNow(SystemClock.elapsedRealtime()) ?: lastPositionSec
                    val target = MediaGestures.scrubTarget(current, scrubDelta, duration)
                    val sign = if (scrubDelta >= 0) "+" else "−"
                    val label = buildString {
                        append(MediaNotificationLayout.formatTime(target))
                        if (duration > 0) append(" / ").append(MediaNotificationLayout.formatTime(duration))
                        append("\n").append(sign).append(abs(scrubDelta)).append(" s")
                    }
                    showHud(label, if (duration > 0) (target / duration).toFloat() else null)
                }
                else -> Unit
            }
        }

        private fun seekTap(zone: MediaGestures.Zone, now: Long) {
            if (!canSeekNow()) {
                showNotSeekable()
                return
            }
            val step = MediaSitePrefs.forSite(activity, TabManager.activeTab()?.url).seekStepSec
            val forward = zone == MediaGestures.Zone.RIGHT
            chainSeconds = if (now < chainUntilMs && chainZone == zone) chainSeconds + step else step
            chainZone = zone
            chainUntilMs = now + MediaGestures.SEEK_CHAIN_MS
            sendSeekRelative(session(), if (forward) step else -step)
            showSideSeekBadge(forward, chainSeconds)
        }

        private fun showSideSeekBadge(forward: Boolean, seconds: Int) {
            val side = sideHud ?: return
            side.text = if (forward) "$seconds s  ››" else "‹‹  $seconds s"
            (side.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.gravity = Gravity.CENTER_VERTICAL or if (forward) Gravity.END else Gravity.START
                lp.marginStart = dp(32f)
                lp.marginEnd = dp(32f)
                side.layoutParams = lp
            }
            side.visibility = View.VISIBLE
            side.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            main.removeCallbacks(hideSide)
            main.postDelayed(hideSide, MediaGestures.SEEK_CHAIN_MS + 150L)
        }

        private fun startHold() {
            if (mode != Mode.NONE || locked) return
            mode = Mode.HOLD
            if (!nexoMode) downEvent?.let { cancelPage(it) }
            sendHoldSpeed(session(), true)
            overlayRoot?.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            showHud("2×  ››", null, sticky = true)
        }

        // ---------------------------------------------------------------- controles

        private fun toggleLock() {
            locked = !locked
            controlsVisible = true
            applyModeLayout()
            showHud(if (locked) "Pantalla bloqueada" else "Pantalla desbloqueada")
            scheduleAutoHide()
        }

        private fun rotate() {
            if (activity.isInMultiWindowMode) {
                showHud("Rotación gestionada por pantalla dividida")
                return
            }
            if (savedOrientation == null) savedOrientation = activity.requestedOrientation
            val landscape = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            activity.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        private fun autoRotate() {
            if (activity.isInMultiWindowMode || !MediaSitePrefs.autoRotate(activity)) return
            val tab = TabManager.activeTab() ?: return
            val (w, h) = BrowserMediaController.videoAspect(tab.id)
            if (w <= 0 || h <= 0) return
            val wanted = when {
                w > h * 1.05f -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                h > w * 1.05f -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                else -> return
            }
            savedOrientation = activity.requestedOrientation
            activity.requestedOrientation = wanted
        }

        private fun cycleFit() {
            fit = fit.next()
            cinemaFitBtn?.text = fit.label
            webFitBtn?.text = fit.label
            sendFit(session(), fit)
            showHud(when (fit) {
                MediaGestures.Fit.CONTAIN -> "Imagen completa"
                MediaGestures.Fit.COVER -> "Rellenar pantalla (recorta)"
                MediaGestures.Fit.FILL -> "Estirar a la pantalla"
            })
        }

        private fun speedLabel(): String {
            val rate = snapshot(TabManager.activeTab()?.id)?.playbackRate ?: 1f
            return if (abs(rate - rate.roundToInt()) < 0.01f) "${rate.roundToInt()}×" else "${rate}×"
        }

        private fun cycleSpeed() {
            val current = snapshot(TabManager.activeTab()?.id)?.playbackRate ?: 1f
            val steps = listOf(1f, 1.25f, 1.5f, 2f, 0.75f)
            val idx = steps.indexOfFirst { abs(it - current) < 0.04f }
            val next = steps[(idx + 1).mod(steps.size)]
            sendSpeed(session(), next)
            val label = if (abs(next - next.roundToInt()) < 0.01f) "${next.roundToInt()}×" else "${next}×"
            cinemaSpeedBtn?.text = label
            webSpeedBtn?.text = label
            showHud("Velocidad $label")
        }

        private fun showHud(text: String, level: Float? = null, sticky: Boolean = false) {
            val pill = hud ?: return
            hudText?.text = text
            hudLevel?.let { bar ->
                bar.visibility = if (level != null) View.VISIBLE else View.GONE
                if (level != null) bar.setLevel(level)
            }
            pill.visibility = View.VISIBLE
            main.removeCallbacks(hideHud)
            if (!sticky) main.postDelayed(hideHud, 1100L)
        }
    }

    /**
     * Barra de progreso interactiva de precisión para el Reproductor Nexo:
     * muestra pista translúcida, tramo en búfer, progreso con acento y tirador que se expande al arrastrar.
     */
    private class CinemaSeekBar(context: Context, accentColor: Int) : View(context) {
        private val density = context.resources.displayMetrics.density
        private var progress = 0f
        private var buffered = 0f
        private var seekable = true
        private var dragging = false

        var onScrubStart: ((Float) -> Unit)? = null
        var onScrubMove: ((Float) -> Unit)? = null
        var onScrubEnd: ((Float) -> Unit)? = null
        var onScrubCancel: (() -> Unit)? = null
        /** Toque en la barra cuando el video no deja saltar (directo o servidor sin rangos). */
        var onBlockedTap: (() -> Unit)? = null

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x47FFFFFF }
        private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x7AFFFFFF }
        private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x3DFFFFFF }
        private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x45000000 }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        init {
            isClickable = true
            isFocusable = true
            contentDescription = "Barra de progreso del video"
        }

        fun setState(progress: Float, buffered: Float, seekable: Boolean) {
            if (dragging) return
            this.seekable = seekable
            this.progress = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
            this.buffered = if (buffered.isFinite()) buffered.coerceIn(this.progress, 1f) else this.progress
            invalidate()
        }

        override fun performClick(): Boolean = super.performClick()

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!seekable) {
                if (event.actionMasked == MotionEvent.ACTION_UP) onBlockedTap?.invoke()
                return event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragging = true
                    progress = MediaGestures.seekBarProgress(event.x, paddingStart.toFloat(), paddingEnd.toFloat(), width)
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    onScrubStart?.invoke(progress)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return false
                    progress = MediaGestures.seekBarProgress(event.x, paddingStart.toFloat(), paddingEnd.toFloat(), width)
                    onScrubMove?.invoke(progress)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) return false
                    dragging = false
                    progress = MediaGestures.seekBarProgress(event.x, paddingStart.toFloat(), paddingEnd.toFloat(), width)
                    performClick()
                    onScrubEnd?.invoke(progress)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return false
                    dragging = false
                    onScrubCancel?.invoke()
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            val left = paddingStart.toFloat()
            val right = (width - paddingEnd).toFloat()
            val usable = (right - left).coerceAtLeast(1f)
            val cy = height / 2f
            val trackH = (if (dragging) 6f else 3.8f) * density
            val radius = trackH / 2f
            val top = cy - radius
            val bottom = cy + radius

            // Pista base
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, trackPaint)

            // Tramo en búfer
            if (seekable && buffered > 0f) {
                val bx = left + usable * buffered
                canvas.drawRoundRect(left, top, bx, bottom, radius, radius, bufferPaint)
            }

            // Progreso reproducido
            val px = left + usable * (if (seekable) progress else 1f)
            if (px > left) {
                canvas.drawRoundRect(left, top, px, bottom, radius, radius, playedPaint)
            }

            // Tirador táctil
            val thumbR = (if (dragging) 9.5f else 6.5f) * density
            if (dragging) {
                canvas.drawCircle(px, cy, 15f * density, haloPaint)
            }
            canvas.drawCircle(px, cy, thumbR + 1.2f * density, thumbShadowPaint)
            canvas.drawCircle(px, cy, thumbR, thumbPaint)
        }
    }

    /** Barra de nivel del HUD (brillo, volumen, posición). */
    private class LevelBar(context: Context, accentColor: Int) : View(context) {
        private var level = 0f
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4DFFFFFF }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }

        fun setLevel(value: Float) {
            level = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, track)
            if (level > 0f) canvas.drawRoundRect(0f, 0f, width * level, height.toFloat(), r, r, fill)
        }
    }
}
