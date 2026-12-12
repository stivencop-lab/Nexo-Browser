package com.nexo.browser

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** Acción de una hoja: icono, texto y si está activa (resaltada). */
data class SheetAction(
    val icon: Int,
    val label: String,
    val active: Boolean = false,
    val danger: Boolean = false,
    val subtitle: String? = null,
    val checked: Boolean? = null,
    val onClick: () -> Unit
)

/**
 * Hojas inferiores Nexo UI 7.0 «Liquid Craft»: lámina de radio superior continuo 34dp,
 * desenfoque real de lo que hay detrás (API 31+), apertura con muelle, tarjetas agrupadas
 * r:22 sin bordes, iconos desnudos y divisores inset. Soporta cabecera y pie fijos (Nexo AI).
 */
object NexoSheets {
    /** Listas agrupadas: tarjeta r:22 sin borde, iconos desnudos y divisores inset (sin rótulos). */
    fun actionGroups(activity: Activity, groups: List<MenuSections.Group>, dismiss: () -> Unit): View =
        NexoUi.column(activity, horizontalDp = NexoUi.Tokens.SHEET_PADDING).apply {
            val p = ThemeManager.palette(activity)
            val cardBg = groupFill(p)
            groups.forEachIndexed { index, group ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ThemeManager.rounded(activity, cardBg, NexoUi.Tokens.RADIUS_CARD)
                    clipToOutline = true
                    contentDescription = group.title
                    NexoGlass.paperShadow(this, p)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (index > 0) topMargin = dp(activity, 10f)
                    }
                }
                group.actions.forEachIndexed { idx, action ->
                    if (idx > 0) card.addView(NexoUi.insetDivider(activity))
                    card.addView(NexoUi.actionRow(activity, action.icon, action.label, action.subtitle, action.danger) {
                        dismiss(); action.onClick()
                    })
                }
                addView(card)
            }
        }

    private fun dp(activity: Activity, value: Float): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    /** Relleno de tarjetas agrupadas dentro de una hoja (un escalón sobre la hoja). */
    fun groupFill(p: BrowserPalette): Int = if (p.isDark) p.surfaceContainerHigh else p.surfaceContainerLowest

    /** Lámina de la hoja: cristal líquido translúcido con radio superior de 34dp y borde especular. */
    private fun sheetBackground(activity: Activity): GradientDrawable {
        val p = ThemeManager.palette(activity)
        val radius = dp(activity, NexoUi.Tokens.RADIUS_SHEET).toFloat()
        val intensity = GlassPreferences.intensity
        val blurActive = NexoGlass.isCrossWindowBlurAvailable(activity)
        val baseColor = when {
            p.isAmoled -> 0xFF0C0C10.toInt()
            p.isDark -> p.surfaceContainerLow
            else -> p.background
        }
        val alpha = if (blurActive) {
            if (p.isDark) intensity.sheetAlphaDark else intensity.sheetAlphaLight
        } else {
            if (p.isDark) (intensity.sheetAlphaDark + 22).coerceAtMost(246)
            else (intensity.sheetAlphaLight + 18).coerceAtMost(248)
        }
        val rimAlpha = when {
            p.isAmoled -> (52 * intensity.sheenStrength).toInt().coerceIn(28, 96)
            p.isDark -> (38 * intensity.sheenStrength).toInt().coerceIn(22, 82)
            else -> (170 * intensity.sheenStrength).toInt().coerceIn(120, 225)
        }
        return GradientDrawable().apply {
            setColor(ColorUtils.setAlphaComponent(baseColor, alpha))
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
            setStroke(dp(activity, 1f).coerceAtLeast(1), ColorUtils.setAlphaComponent(Color.WHITE, rimAlpha))
        }
    }

    private fun dragHandle(activity: Activity): View {
        val p = ThemeManager.palette(activity)
        val handleColor = ColorUtils.setAlphaComponent(p.muted, 96)
        return View(activity).apply {
            background = ThemeManager.rounded(activity, handleColor, 3f)
            contentDescription = "Arrastra hacia abajo para cerrar"
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36f), dp(activity, 5f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(activity, 10f)
            }
        }
    }

    /**
     * Muestra [content] en una hoja anclada abajo con esquinas superiores de
     * 28dp. Se cierra tocando fuera, con Atrás o arrastrándola hacia abajo.
     */
    fun show(activity: Activity, content: View): Dialog {
        val p = ThemeManager.palette(activity)
        val dialog = Dialog(activity)
        WindowPrivacy.inherit(dialog.window, activity.window)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val sheet = DragDismissLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = sheetBackground(activity)
            setPadding(0, dp(activity, 10f), 0, dp(activity, 16f))
        }
        sheet.addView(dragHandle(activity))

        val scroll = MaxHeightScrollView(activity, (activity.resources.displayMetrics.heightPixels * 0.84f).toInt()).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(content)
        }
        sheet.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        sheet.scrollable = scroll
        sheet.dimWindow = dialog.window
        sheet.onDismiss = { if (dialog.isShowing) runCatching { dialog.dismiss() } }

        var reservedHeight = 0
        fun resizeScroll(hostHeight: Int) {
            val height = hostHeight.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
            val available = height - reservedHeight - dp(activity, 64f)
            scroll.limitHeight(available.coerceAtLeast(0))
        }
        dialog.setContentView(sheet)
        ViewCompat.setOnApplyWindowInsetsListener(sheet) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val bottom = maxOf(safe.bottom, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
            sheet.setPadding(safe.left, safe.top + dp(activity, 10f), safe.right, dp(activity, 16f) + bottom)
            reservedHeight = safe.top + bottom
            resizeScroll(activity.window.decorView.height)
            WindowInsetsCompat.CONSUMED
        }
        configureAndShow(activity, dialog, sheet, p, onHostResize = { _, height -> resizeScroll(height) })
        return dialog
    }

    /** Controlador de hoja adaptable de 3 estados (Minimizado / Parcial / Expandido) con panel lateral opcional. */
    class AdaptiveSheetHandle(
        val dialog: Dialog,
        val scrollView: ScrollView,
        private val sheetLayout: DragDismissLayout,
        private val applyRatio: (Float, Boolean) -> Unit,
        private val drawerControl: ((Boolean) -> Unit)? = null,
        private val drawerOpenState: () -> Boolean = { false }
    ) {
        var isExpanded: Boolean = false
            private set

        val isDrawerOpen: Boolean
            get() = drawerOpenState()

        fun setExpanded(expanded: Boolean, animated: Boolean = true) {
            isExpanded = expanded
            applyRatio(if (expanded) 0.94f else 0.66f, animated)
        }

        fun openDrawer() {
            drawerControl?.invoke(true)
        }

        fun closeDrawer() {
            drawerControl?.invoke(false)
        }

        fun toggleDrawer() {
            drawerControl?.invoke(!drawerOpenState())
        }

        fun dismissAnimated() {
            if (drawerOpenState()) closeDrawer()
            sheetLayout.dismissAnimated()
        }
    }

    /**
     * Hoja moderna con cabecera fija, cuerpo desplazable y pie fijo (adaptada al teclado),
     * ideal para experiencias conversacionales como Nexo AI.
     */
    fun showFixed(
        activity: Activity,
        headerView: View,
        bodyContent: View,
        footerView: View? = null,
        heightRatio: Float = 0.86f
    ): Pair<Dialog, ScrollView> {
        val handle = showAdaptiveFixed(
            activity = activity,
            headerView = headerView,
            bodyContent = bodyContent,
            footerView = footerView,
            initialExpanded = heightRatio >= 0.85f
        )
        return handle.dialog to handle.scrollView
    }

    /**
     * Hoja adaptable de 3 estados (Minimizado → Panel parcial → Pantalla expandida) con gestos
     * bidireccionales, animaciones suaves y panel lateral izquierdo opcional (historial y modos de Nexo AI).
     */
    fun showAdaptiveFixed(
        activity: Activity,
        headerView: View,
        bodyContent: View,
        footerView: View? = null,
        initialExpanded: Boolean = false,
        onExpandGesture: (() -> Unit)? = null,
        leftDrawerView: View? = null
    ): AdaptiveSheetHandle {
        val p = ThemeManager.palette(activity)
        val dialog = Dialog(activity)
        WindowPrivacy.inherit(dialog.window, activity.window)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        var activeRatio = if (initialExpanded) 0.94f else 0.66f
        var lastSafeTop = 0
        var lastBottom = 0
        var heightAnimator: android.animation.ValueAnimator? = null

        val screenH = activity.resources.displayMetrics.heightPixels
        val initialBodyPx = ((screenH * activeRatio).toInt() - dp(activity, 150f)).coerceAtLeast(dp(activity, 200f))

        val sheet = DragDismissLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = sheetBackground(activity)
            setPadding(0, dp(activity, 10f), 0, dp(activity, 8f))
            baseDim = if (p.isDark) 0.5f else 0.28f
        }
        sheet.addView(dragHandle(activity))
        sheet.addView(headerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val scroll = MaxHeightScrollView(activity, initialBodyPx).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isFillViewport = true
            addView(bodyContent, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        sheet.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (footerView != null) {
            sheet.addView(footerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        fun computeTargetBodyHeight(ratio: Float): Int {
            val decorH = activity.window.decorView.height.takeIf { it > 0 } ?: screenH
            val usable = (decorH - lastSafeTop - lastBottom).coerceAtLeast(0)
            val chromeAllowance = dp(activity, if (footerView != null) 168f else 108f)
            return ((usable * ratio).toInt() - chromeAllowance).coerceAtLeast(dp(activity, 150f)).coerceAtMost(usable)
        }

        var activeSpring: androidx.dynamicanimation.animation.SpringAnimation? = null

        fun applyRatio(ratio: Float, animated: Boolean) {
            activeRatio = ratio
            val targetH = computeTargetBodyHeight(ratio)
            heightAnimator?.cancel()
            activeSpring?.cancel()
            activeSpring = null
            val startH = scroll.currentMaxHeight()
            if (!animated || !android.animation.ValueAnimator.areAnimatorsEnabled() || kotlin.math.abs(targetH - startH) < 8) {
                scroll.limitHeight(targetH, exact = true)
                return
            }
            // Muelle Liquid Craft sobre la altura (sin curvas accelerate/decelerate).
            heightAnimator = null
            val holder = androidx.dynamicanimation.animation.FloatValueHolder(startH.toFloat())
            activeSpring = androidx.dynamicanimation.animation.SpringAnimation(holder).apply {
                spring = androidx.dynamicanimation.animation.SpringForce(targetH.toFloat())
                    .setStiffness(NexoMotion.STIFFNESS).setDampingRatio(NexoMotion.DAMPING)
                addUpdateListener { _, value, _ -> scroll.limitHeight(value.toInt(), exact = true) }
                start()
            }
        }

        sheet.scrollable = scroll
        sheet.dimWindow = dialog.window
        sheet.onDismiss = { if (dialog.isShowing) runCatching { dialog.dismiss() } }
        sheet.onExpandUp = onExpandGesture

        // Contenedor opcional para panel lateral izquierdo integrado dentro de la hoja redondeada.
        var drawerOpen = false
        var drawerControlFn: ((Boolean) -> Unit)? = null
        var drawerContainerRef: android.widget.FrameLayout? = null

        val contentRoot: View = if (leftDrawerView != null) {
            val sheetWidth = minOf(activity.resources.displayMetrics.widthPixels, dp(activity, UiLayout.SHEET_MAX_DP.toFloat()))
            val drawerWidth = minOf(dp(activity, 304f), (sheetWidth * 0.82f).toInt()).coerceAtLeast(dp(activity, 240f))
            val topR = dp(activity, NexoUi.Tokens.RADIUS_SHEET).toFloat()
            val innerR = dp(activity, 24f).toFloat()

            val scrim = View(activity).apply {
                background = GradientDrawable().apply {
                    setColor(if (p.isDark) 0x99000000.toInt() else 0x55000000)
                    cornerRadii = floatArrayOf(topR, topR, topR, topR, 0f, 0f, 0f, 0f)
                }
                alpha = 0f
                visibility = View.GONE
                isClickable = true
                isFocusable = true
                contentDescription = "Cerrar panel lateral"
            }

            val drawerBg = GradientDrawable().apply {
                setColor(if (p.isDark) p.surfaceContainer else p.surface)
                cornerRadii = floatArrayOf(topR, topR, innerR, innerR, 0f, 0f, 0f, 0f)
                setStroke(dp(activity, 0.75f).coerceAtLeast(1), ThemeManager.hairline(p))
            }

            var dragStartX = 0f
            var dragStartY = 0f
            var draggingDrawer = false
            val touchSlop = android.view.ViewConfiguration.get(activity).scaledTouchSlop

            val drawerContainer = object : android.widget.FrameLayout(activity) {
                override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
                    when (ev.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            dragStartX = ev.rawX
                            dragStartY = ev.rawY
                            draggingDrawer = false
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val dx = ev.rawX - dragStartX
                            val dy = ev.rawY - dragStartY
                            if (dx < -touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.4f) {
                                draggingDrawer = true
                                return true
                            }
                        }
                    }
                    return super.onInterceptTouchEvent(ev)
                }

                override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
                    if (!draggingDrawer) return super.onTouchEvent(ev)
                    when (ev.actionMasked) {
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val dx = (ev.rawX - dragStartX).coerceAtMost(0f)
                            translationX = dx
                            val progress = (1f + dx / drawerWidth.toFloat()).coerceIn(0f, 1f)
                            scrim.alpha = progress
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                            draggingDrawer = false
                            val dx = ev.rawX - dragStartX
                            drawerControlFn?.invoke(dx > -drawerWidth * 0.28f)
                        }
                    }
                    return true
                }

                override fun performClick(): Boolean = super.performClick()
            }.apply {
                background = drawerBg
                clipToOutline = true
                elevation = dp(activity, 12f).toFloat()
                visibility = View.GONE
                translationX = -drawerWidth.toFloat()
                isClickable = true
                addView(leftDrawerView, android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ))
            }
            drawerContainerRef = drawerContainer

            val setDrawerOpen: (Boolean) -> Unit = { open ->
                drawerOpen = open
                if (open) {
                    scrim.visibility = View.VISIBLE
                    drawerContainer.visibility = View.VISIBLE
                    NexoMotion.spring(scrim, androidx.dynamicanimation.animation.DynamicAnimation.ALPHA, 1f)
                    NexoMotion.spring(drawerContainer, androidx.dynamicanimation.animation.DynamicAnimation.TRANSLATION_X, 0f)
                } else {
                    NexoMotion.spring(scrim, androidx.dynamicanimation.animation.DynamicAnimation.ALPHA, 0f) {
                        if (!drawerOpen) scrim.visibility = View.GONE
                    }
                    NexoMotion.spring(drawerContainer, androidx.dynamicanimation.animation.DynamicAnimation.TRANSLATION_X, -drawerWidth.toFloat()) {
                        if (!drawerOpen) drawerContainer.visibility = View.GONE
                    }
                }
            }
            drawerControlFn = setDrawerOpen
            scrim.setOnClickListener { setDrawerOpen(false) }

            dialog.setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                    event.action == android.view.KeyEvent.ACTION_UP &&
                    drawerOpen
                ) {
                    setDrawerOpen(false)
                    true
                } else false
            }

            android.widget.FrameLayout(activity).apply {
                addView(sheet, android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                addView(scrim, android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ))
                addView(drawerContainer, android.widget.FrameLayout.LayoutParams(
                    drawerWidth, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START
                ))
            }
        } else {
            sheet
        }

        dialog.setContentView(contentRoot)
        ViewCompat.setOnApplyWindowInsetsListener(contentRoot) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            lastSafeTop = safe.top
            lastBottom = maxOf(safe.bottom, ime)
            sheet.setPadding(safe.left, safe.top + dp(activity, 10f), safe.right, dp(activity, 8f) + lastBottom)
            drawerContainerRef?.setPadding(safe.left, safe.top + dp(activity, 10f), 0, dp(activity, 8f) + lastBottom)
            applyRatio(activeRatio, false)
            WindowInsetsCompat.CONSUMED
        }
        configureAndShow(activity, dialog, sheet, p, insetsRoot = contentRoot, onHostResize = { newSheetWidth, _ ->
            drawerContainerRef?.let { dc ->
                val nextDrawerW = minOf(dp(activity, 304f), (newSheetWidth * 0.82f).toInt()).coerceAtLeast(dp(activity, 240f))
                if (dc.layoutParams?.width != nextDrawerW) {
                    dc.layoutParams = (dc.layoutParams ?: android.widget.FrameLayout.LayoutParams(nextDrawerW, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)).apply {
                        width = nextDrawerW
                    }
                    if (!drawerOpen) dc.translationX = -nextDrawerW.toFloat()
                }
            }
            applyRatio(activeRatio, false)
        })
        scroll.limitHeight(computeTargetBodyHeight(activeRatio), exact = true)
        return AdaptiveSheetHandle(dialog, scroll, sheet, ::applyRatio, drawerControlFn, { drawerOpen })
    }

    private fun configureAndShow(
        activity: Activity,
        dialog: Dialog,
        sheet: DragDismissLayout,
        p: BrowserPalette,
        insetsRoot: View = sheet,
        onHostResize: ((sheetWidth: Int, hostHeight: Int) -> Unit)? = null
    ) {
        fun computeSheetWidth(): Int {
            val hostW = activity.window.decorView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
            return minOf(hostW, dp(activity, UiLayout.SHEET_MAX_DP.toFloat()))
        }
        val sheetWidth = computeSheetWidth()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(sheetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setWindowAnimations(0)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(if (p.isDark) 0.5f else 0.28f)
            @Suppress("DEPRECATION")
            navigationBarColor = Color.TRANSPARENT
            WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = !p.isDark
                isAppearanceLightNavigationBars = !p.isDark
            }
        }
        dialog.setCanceledOnTouchOutside(true)
        NexoGlass.blurBehind(dialog, activity)
        dialog.show()
        dialog.window?.setLayout(sheetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        ViewCompat.requestApplyInsets(insetsRoot)
        // Reajustar ancho/altura si cambia el tamaño de ventana (pantalla dividida, plegables o rotación).
        val hostDecor = activity.window.decorView
        var lastHostW = hostDecor.width
        var lastHostH = hostDecor.height
        val resizeListener = View.OnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l
            val h = b - t
            if (w <= 0 || h <= 0 || (w == lastHostW && h == lastHostH)) return@OnLayoutChangeListener
            lastHostW = w
            lastHostH = h
            if (!dialog.isShowing) return@OnLayoutChangeListener
            val updatedW = computeSheetWidth()
            dialog.window?.setLayout(updatedW, ViewGroup.LayoutParams.WRAP_CONTENT)
            onHostResize?.invoke(updatedW, h)
            ViewCompat.requestApplyInsets(insetsRoot)
        }
        hostDecor.addOnLayoutChangeListener(resizeListener)
        insetsRoot.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                hostDecor.removeOnLayoutChangeListener(resizeListener)
                v.removeOnAttachStateChangeListener(this)
            }
        })
        sheet.animateEnter()
    }

    /** Encabezado de hoja: título, subtítulo y píldora de estado opcionales. */
    fun header(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        badge: String? = null,
        badgeTone: NexoUi.Tone = NexoUi.Tone.ACCENT
    ): View {
        val p = ThemeManager.palette(activity)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20f), dp(activity, 4f), dp(activity, 20f), dp(activity, 12f))
            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(activity).apply {
                text = title
                textSize = 20f
                letterSpacing = -0.025f
                setTextColor(p.text)
                typeface = NexoUi.semiBold(activity)
                isAccessibilityHeading = true
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (!badge.isNullOrBlank()) {
                topRow.addView(NexoUi.statusPill(activity, badge, badgeTone), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(activity, 8f) })
            }
            addView(topRow)
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(activity).apply {
                    text = subtitle
                    textSize = 12.5f
                    typeface = NexoUi.regular(activity)
                    setTextColor(p.muted)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, dp(activity, 2f), 0, 0)
                })
            }
        }
    }

    /**
     * Píldoras táctiles de sesión (Nueva · Privada · Burner): icono desnudo y una sola palabra,
     * sin subtítulos. Radio concéntrico: 34 (hoja) − 12 (padding) = 22.
     */
    fun primaryActions(activity: Activity, actions: List<SheetAction>, dismiss: () -> Unit): View {
        val p = ThemeManager.palette(activity)
        val tileBg = groupFill(p)
        val radius = NexoUi.Tokens.inner(NexoUi.Tokens.RADIUS_SHEET, NexoUi.Tokens.SHEET_PADDING)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(activity, NexoUi.Tokens.SHEET_PADDING), 0, dp(activity, NexoUi.Tokens.SHEET_PADDING), dp(activity, 10f))
            actions.forEachIndexed { index, action ->
                val cell = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    minimumHeight = dp(activity, 76f)
                    setPadding(dp(activity, 8f), dp(activity, 12f), dp(activity, 8f), dp(activity, 12f))
                    background = ThemeManager.ripple(activity, ThemeManager.rounded(activity, tileBg, radius), radius)
                    NexoGlass.paperShadow(this, p)
                    isClickable = true; isFocusable = true
                    contentDescription = listOfNotNull(action.label, action.subtitle).joinToString(". ")
                    setOnClickListener { NexoMotion.pulse(this, 0.96f); dismiss(); action.onClick() }
                    addView(ImageView(activity).apply {
                        setImageResource(action.icon)
                        imageTintList = ColorStateList.valueOf(if (action.danger) p.danger else p.text)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(activity, 20f), dp(activity, 20f)).apply { bottomMargin = dp(activity, 8f) })
                    addView(TextView(activity).apply {
                        text = action.label
                        textSize = 13f
                        gravity = Gravity.CENTER
                        typeface = NexoUi.medium(activity)
                        setTextColor(p.text)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    })
                }
                addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = dp(activity, 8f)
                })
            }
        }
    }

    /** Cuadrícula de acciones tonales; evita elementos huérfanos en filas de 4 en móviles estándar. */
    fun grid(
        activity: Activity,
        actions: List<SheetAction>,
        columns: Int = 4,
        dismiss: () -> Unit
    ): View {
        val p = ThemeManager.palette(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 12f), 0, dp(activity, 12f), 0)
        }

        val available = minOf(activity.resources.configuration.screenWidthDp, UiLayout.SHEET_MAX_DP) - 32
        val fontScale = activity.resources.configuration.fontScale
        val computed = UiLayout.actionColumns(available.toFloat(), fontScale)
        val count = if (columns == 4 && actions.size == 4 && available >= 320 && fontScale <= 1.15f) {
            4
        } else {
            minOf(columns, computed)
        }

        val idleBg = groupFill(p)

        actions.chunked(count).forEach { rowActions ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = count.toFloat()
            }
            rowActions.forEach { action ->
                // Activo = píldora de tinta sólida (máximo contraste), nunca un recuadro de color.
                val tint = when {
                    action.danger -> p.danger
                    action.active -> p.background
                    else -> p.text
                }
                val cellBg = if (action.active) p.text else idleBg

                val cell = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    minimumHeight = dp(activity, 64f)
                    setPadding(dp(activity, 4f), dp(activity, 11f), dp(activity, 4f), dp(activity, 10f))
                    background = ThemeManager.ripple(activity, ThemeManager.rounded(activity, cellBg, 18f), 18f)
                    isClickable = true
                    isFocusable = true
                    contentDescription = action.label
                    isSelected = action.checked ?: action.active
                    action.checked?.let { checked ->
                        ViewCompat.setAccessibilityDelegate(this, object : androidx.core.view.AccessibilityDelegateCompat() {
                            override fun onInitializeAccessibilityNodeInfo(host: View, info: androidx.core.view.accessibility.AccessibilityNodeInfoCompat) {
                                super.onInitializeAccessibilityNodeInfo(host, info)
                                info.isCheckable = true
                                info.isChecked = checked
                            }
                        })
                    }
                    setOnClickListener {
                        dismiss()
                        action.onClick()
                    }
                }
                cell.addView(ImageView(activity).apply {
                    setImageResource(action.icon)
                    imageTintList = ColorStateList.valueOf(tint)
                    scaleType = ImageView.ScaleType.CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(activity, 20f), dp(activity, 20f))
                })
                cell.addView(TextView(activity).apply {
                    text = action.label
                    textSize = 12f
                    typeface = NexoUi.medium(activity)
                    gravity = Gravity.CENTER
                    setTextColor(when {
                        action.danger -> p.danger
                        action.active -> p.background
                        else -> p.muted
                    })
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(activity, 2f), dp(activity, 6f), dp(activity, 2f), 0)
                })
                row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(activity, 4f), dp(activity, 4f), dp(activity, 4f), dp(activity, 4f))
                })
            }
            root.addView(row)
        }
        return root
    }

    /** Lista vertical de acciones con icono a la izquierda. */
    fun list(
        activity: Activity,
        actions: List<SheetAction>,
        dismiss: () -> Unit
    ): View {
        val p = ThemeManager.palette(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 8f), 0, dp(activity, 8f), 0)
        }
        actions.forEach { action ->
            val color = if (action.danger) p.danger else if (action.active) p.accent else p.text
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(activity, 52f)
                setPadding(dp(activity, 16f), dp(activity, 9f), dp(activity, 16f), dp(activity, 9f))
                background = ThemeManager.ripple(activity, null, 16f)
                isClickable = true
                isFocusable = true
                contentDescription = action.label
                setOnClickListener {
                    dismiss()
                    action.onClick()
                }
            }
            row.addView(ImageView(activity).apply {
                setImageResource(action.icon)
                imageTintList = ColorStateList.valueOf(if (action.danger) p.danger else if (action.active) p.accent else p.muted)
                layoutParams = LinearLayout.LayoutParams(dp(activity, 20f), dp(activity, 20f)).apply {
                    marginEnd = dp(activity, 16f)
                }
            })
            row.addView(TextView(activity).apply {
                text = action.label
                textSize = 15f
                typeface = NexoUi.medium(activity)
                setTextColor(color)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(row)
        }
        return root
    }

    fun column(activity: Activity, vararg views: View): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            views.forEach { addView(it) }
        }
}

/** ScrollView con altura máxima o fija animable para hojas adaptables de 3 estados. */
internal class MaxHeightScrollView(context: android.content.Context, private var maxHeight: Int) : ScrollView(context) {
    private var exactMode: Boolean = false
    fun currentMaxHeight(): Int = maxHeight
    fun limitHeight(value: Int, exact: Boolean = false) {
        if (value != maxHeight || exact != exactMode) {
            maxHeight = value
            exactMode = exact
            requestLayout()
        }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = View.MeasureSpec.getSize(heightMeasureSpec)
        // EXACTLY 0 es válido si el teclado deja espacio solo para las acciones fijas.
        val limit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) maxHeight
            else minOf(size, maxHeight)
        val mode = if (exactMode) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST
        super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, mode))
    }
}
