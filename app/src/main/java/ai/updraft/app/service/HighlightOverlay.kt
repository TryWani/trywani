package ai.updraft.app.service

import ai.updraft.app.ui.Brand
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.WindowManager

/**
 * A click-through layer drawn above every app with Updraft's cursor, showing what it touches.
 * Must be used from the main thread.
 */
class HighlightOverlay(private val service: AccessibilityService) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: TargetView? = null

    fun attach() {
        if (view != null) return
        val v = TargetView(service)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        wm.addView(v, params)
        view = v
    }

    fun detach() {
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }

    fun show(rect: Rect, label: String) {
        view?.show(rect, label)
    }

    /** A task started: the cursor comes on screen and stays (resting) until [end]. */
    fun begin() { view?.begin() }

    /** The task is over: the cursor leaves shortly after. */
    fun end() { view?.end() }

    /** For screenshots: the model shouldn't see our own pointer. */
    fun setHidden(hidden: Boolean) { view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE }

    /**
     * Updraft's cursor: the logo as a pointer that glides to each target, then ripples orange
     * where it touches. One moving pointer is easier to follow than boxes flashing around.
     */
    companion object {
        /** Cursor travel time; the executor waits about this long before touching. */
        const val GLIDE_MS = 180L
    }

    private class TargetView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val size = 34 * density
        private val ripple = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Brand.THERMAL }
        private val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Brand.INK }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Brand.CLOUD
            textSize = 12 * density
            isFakeBoldText = true
        }
        private var x = -1f
        private var y = -1f
        private var visible = false
        private var label = ""
        private var rippleT = -1f
        private val move = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = GLIDE_MS
            interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
        }
        private val tap = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320
            addUpdateListener { rippleT = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { rippleT = -1f; invalidate() }
            })
        }
        private val hide = Runnable { visible = false; session = false; invalidate() }
        /** True while a task runs: no auto-hide, and a gentle idle float while it thinks. */
        private var session = false
        private var idlePhase = 0f
        private val idle = object : Runnable {
            override fun run() {
                if (!session || !visible) return
                if (!move.isRunning) { idlePhase += 0.05f; invalidate() }
                postOnAnimation(this)
            }
        }

        fun begin() {
            removeCallbacks(hide)
            session = true
            if (!visible || x < 0) { x = width * 0.5f; y = height * 0.62f }
            visible = true
            removeCallbacks(idle)
            postOnAnimation(idle)
            invalidate()
        }

        fun end() {
            session = false
            removeCallbacks(hide)
            postDelayed(hide, 900)
        }

        fun show(rect: Rect, label: String) {
            // The overlay window starts at the screen origin, so screen coords map directly.
            val loc = IntArray(2).also(::getLocationOnScreen)
            val tx = rect.exactCenterX() - loc[0]
            val ty = rect.exactCenterY() - loc[1]
            this.label = if (label == "tap" || label == "hold") "" else label
            if (!visible || x < 0) { x = width * 0.5f; y = height * 0.6f }
            visible = true
            val fx = x; val fy = y
            move.removeAllUpdateListeners()
            move.removeAllListeners()
            move.addUpdateListener {
                val t = it.animatedValue as Float
                x = fx + (tx - fx) * t
                y = fy + (ty - fy) * t
                invalidate()
            }
            move.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { tap.start() }
            })
            move.start()
            // During a task the cursor stays until the task ends; a lone action (adb) fades after 4 s.
            removeCallbacks(hide)
            if (!session) postDelayed(hide, 4000)
        }

        override fun onDraw(canvas: Canvas) {
            if (!visible) return
            if (rippleT >= 0f) {
                ripple.alpha = (255 * (1f - rippleT)).toInt()
                ripple.strokeWidth = 3 * density
                canvas.drawCircle(x, y, (6 + 22 * rippleT) * density, ripple)
            }
            canvas.save()
            // Resting while the model thinks: a slow float, so it reads as "alive", not stuck.
            val bob = if (session && !move.isRunning && rippleT < 0f) kotlin.math.sin(idlePhase) * 3 * density else 0f
            canvas.translate(x, y + bob)
            canvas.rotate(-28f)
            Brand.drawPointer(canvas, size)
            canvas.restore()
            if (label.isNotEmpty()) {
                val pad = 6 * density
                val w = text.measureText(label) + pad * 2
                val h = text.textSize + pad * 1.5f
                val left = (x + 14 * density).coerceAtMost(width - w - 4 * density)
                val top = y + 22 * density
                val chipRect = RectF(left, top, left + w, top + h)
                canvas.drawRoundRect(chipRect, h / 2, h / 2, chip)
                canvas.drawText(label, chipRect.left + pad, chipRect.bottom - pad, text)
            }
        }
    }
}
