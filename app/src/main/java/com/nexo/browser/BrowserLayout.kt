package com.nexo.browser

import android.view.View
import android.widget.FrameLayout

/**
 * Cefrium no recibe los insets del sistema. Su viewport debe terminar antes de
 * los controles, incluso en páginas cortas o con botones CSS de posición fija.
 * Inicio, en cambio, reserva esos espacios en su propio contenido desplazable.
 */
internal fun PullRefreshLayout.fitBrowserViewport(
    topOverlay: View,
    bottomChrome: View,
    safeTop: Int,
    safeBottom: Int,
    startVisible: Boolean,
    chromeHidden: Boolean,
    immersive: Boolean
) {
    val top = if (immersive) 0 else safeTop
    val bottom = if (immersive) 0 else safeBottom
    // Limita el panel de sugerencias desde arriba sin desplazar la barra inferior.
    bottomChrome.setVerticalMargins(top, 0)
    val pad = if (immersive) 0 else bottom + (resources.displayMetrics.density * 2).toInt()
    if (bottomChrome.paddingBottom != pad) bottomChrome.setPadding(0, 0, 0, pad)
    if (topOverlay.paddingTop != top) topOverlay.setPadding(0, top, 0, 0)

    topInsetPx = if (startVisible) top else 0
    if (immersive || startVisible) {
        setVerticalMargins(0, 0)
        return
    }

    // Las sugerencias son temporales. No redimensionar la web con cada tecla.
    val stage = bottomChrome.findViewById<View>(R.id.chromeStage)
    val controls = if (chromeHidden) 0 else bottomChrome.height - stage.top
    val progress = topOverlay.findViewById<View>(R.id.pageProgress)
    val progressHeight = if (progress.visibility == View.VISIBLE) progress.height else 0
    val header = if (topOverlay.height > top + progressHeight) topOverlay.height else top
    setVerticalMargins(header, maxOf(bottom, controls))
}

private fun View.setVerticalMargins(top: Int, bottom: Int) {
    val params = layoutParams as FrameLayout.LayoutParams
    if (params.topMargin == top && params.bottomMargin == bottom) return
    params.topMargin = top
    params.bottomMargin = bottom
    layoutParams = params
}
