package com.orvansi.codebridge.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.orvansi.codebridge.state.BridgePrefs
import com.orvansi.codebridge.state.BridgeState
import com.orvansi.codebridge.state.InjectionProgress
import com.orvansi.codebridge.vault.VaultStatus
import kotlin.math.abs

/**
 * Draggable pitch-black matte floating PASTE pill drawn with TYPE_ACCESSIBILITY_OVERLAY.
 * Requires zero SYSTEM_ALERT_WINDOW permission.
 */
class FloatingPasteOverlay(
    private val context: Context,
    private val prefs: BridgePrefs,
    private val onPasteClicked: () -> Unit,
    private val onCancelClicked: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootView: LinearLayout? = null
    private var backgroundDrawable: GradientDrawable? = null
    private var statusDot: View? = null
    private var progressBar: ProgressBar? = null
    private var titleLabel: TextView? = null
    private var badgeLabel: TextView? = null
    private var closeButton: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isAttached = false

    private var lastStatus: VaultStatus = VaultStatus.EMPTY
    private var lastForegroundPkg: String? = null
    private var lastProgress: InjectionProgress = InjectionProgress.Idle
    private var lastToast: String? = null

    fun render(
        vaultStatus: VaultStatus,
        foregroundPackage: String?,
        progress: InjectionProgress,
        toastMessage: String?,
        onlyShowInTermux: Boolean
    ) {
        lastStatus = vaultStatus
        lastForegroundPkg = foregroundPackage
        lastProgress = progress
        lastToast = toastMessage

        val isInTermux = foregroundPackage == BridgeState.TERMUX_PACKAGE
        val isStreaming = progress is InjectionProgress.Streaming || progress is InjectionProgress.TurboDispatched
        val shouldShow = when {
            toastMessage != null -> true
            isStreaming -> true
            !vaultStatus.isReady -> false
            onlyShowInTermux -> isInTermux
            else -> true
        }

        if (!shouldShow) {
            detach()
            return
        }

        ensureAttached()
        applyVisualState(isInTermux)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureAttached() {
        if (isAttached) return

        val saved = prefs.settings.value
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setColor(COLOR_SURFACE)
            setStroke(dp(1), COLOR_BORDER_IDLE)
        }
        backgroundDrawable = bg

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            elevation = dp(10).toFloat()
            setPadding(dp(12), dp(8), dp(8), dp(8))
        }

        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_EMERALD)
        }
        val dot = View(context).apply {
            background = dotBg
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            }
        }
        statusDot = dot
        container.addView(dot)

        val spinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                marginEnd = dp(8)
            }
        }
        progressBar = spinner
        container.addView(spinner)

        val textStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(10)
            }
        }

        val title = TextView(context).apply {
            text = "PASTE"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        titleLabel = title
        textStack.addView(title)

        val badge = TextView(context).apply {
            text = "Idle"
            setTextColor(COLOR_TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
        }
        badgeLabel = badge
        textStack.addView(badge)

        container.addView(textStack)

        val closeBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_CLOSE_BG)
        }
        val close = TextView(context).apply {
            text = "×"
            gravity = Gravity.CENTER
            background = closeBg
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            contentDescription = "Cancel or wipe buffered code"
            setOnClickListener { onCancelClicked() }
        }
        closeButton = close
        container.addView(close)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = saved.overlayX
            y = saved.overlayY
        }

        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val metrics = context.resources.displayMetrics
                        val maxX = (metrics.widthPixels - container.width).coerceAtLeast(0)
                        val maxY = (metrics.heightPixels - container.height).coerceAtLeast(0)
                        params.x = (initialX + dx).coerceIn(0, maxX)
                        params.y = (initialY + dy).coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(container, params)
                        } catch (_: IllegalArgumentException) {
                            // Overlay detached concurrently
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        prefs.setOverlayPosition(params.x, params.y)
                    } else {
                        onPasteClicked()
                    }
                    true
                }

                else -> false
            }
        }

        rootView = container
        layoutParams = params

        try {
            windowManager.addView(container, params)
            isAttached = true
        } catch (_: Throwable) {
            isAttached = false
        }
    }

    private fun applyVisualState(isInTermux: Boolean) {
        val bg = backgroundDrawable ?: return
        val dot = statusDot ?: return
        val spinner = progressBar ?: return
        val title = titleLabel ?: return
        val badge = badgeLabel ?: return
        val close = closeButton ?: return

        val dotDrawable = dot.background as? GradientDrawable

        when (val progress = lastProgress) {
            is InjectionProgress.Streaming -> {
                spinner.visibility = View.VISIBLE
                dot.visibility = View.GONE
                bg.setStroke(dp(1), COLOR_AMBER)
                title.text = "STREAM ${progress.percent}%"
                badge.text = "Tap × to stop"
                badge.setTextColor(COLOR_AMBER)
                close.visibility = View.VISIBLE
            }

            is InjectionProgress.TurboDispatched -> {
                spinner.visibility = View.VISIBLE
                dot.visibility = View.GONE
                bg.setStroke(dp(1), COLOR_AMBER)
                title.text = "TURBO"
                badge.text = "Termux injecting…"
                badge.setTextColor(COLOR_AMBER)
                close.visibility = View.VISIBLE
            }

            else -> {
                spinner.visibility = View.GONE
                dot.visibility = View.VISIBLE

                val toast = lastToast
                if (toast != null) {
                    val isErr = toast.contains("fail", ignoreCase = true) ||
                        toast.contains("error", ignoreCase = true) ||
                        toast.contains("no text", ignoreCase = true)
                    val accent = if (isErr) COLOR_RED else COLOR_EMERALD
                    dotDrawable?.setColor(accent)
                    bg.setStroke(dp(1), accent)
                    title.text = if (isErr) "NOTICE" else "BRIDGE"
                    badge.text = toast
                    badge.setTextColor(accent)
                    close.visibility = if (lastStatus.isReady) View.VISIBLE else View.GONE
                } else {
                    val strokeColor = if (isInTermux) COLOR_EMERALD else COLOR_BORDER_IDLE
                    dotDrawable?.setColor(if (isInTermux) COLOR_EMERALD else COLOR_TEXT_SECONDARY)
                    bg.setStroke(dp(if (isInTermux) 2 else 1), strokeColor)
                    title.text = if (isInTermux) "PASTE · TERMUX" else "PASTE"
                    badge.text = lastStatus.compactBadge()
                    badge.setTextColor(if (isInTermux) COLOR_EMERALD else COLOR_TEXT_MUTED)
                    close.visibility = View.VISIBLE
                }
            }
        }
    }

    fun detach() {
        val view = rootView ?: return
        if (isAttached) {
            try {
                windowManager.removeView(view)
            } catch (_: Throwable) {
                // Already removed
            }
            isAttached = false
        }
        rootView = null
        layoutParams = null
        backgroundDrawable = null
        statusDot = null
        progressBar = null
        titleLabel = null
        badgeLabel = null
        closeButton = null
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }

    companion object {
        private val COLOR_SURFACE = Color.parseColor("#EE09090B")
        private val COLOR_BORDER_IDLE = Color.parseColor("#3F3F46")
        private val COLOR_CLOSE_BG = Color.parseColor("#27272A")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#F4F4F5")
        private val COLOR_TEXT_SECONDARY = Color.parseColor("#D4D4D8")
        private val COLOR_TEXT_MUTED = Color.parseColor("#A1A1AA")
        private val COLOR_EMERALD = Color.parseColor("#22C55E")
        private val COLOR_AMBER = Color.parseColor("#F59E0B")
        private val COLOR_RED = Color.parseColor("#EF4444")
    }
}
