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
 * A click-through layer drawn above every app with Wani's cursor, showing what it touches.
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

    /** The task is over: the cursor stays where it is and stops rocking. */
    fun end() { view?.end() }

    /** For screenshots: the model shouldn't see our own pointer. */
    fun setHidden(hidden: Boolean) { view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE }

    /**
     * Wani's cursor: the mascot as a pointer that glides to each target, then ripples orange
     * where it touches. One moving pointer is easier to follow than boxes flashing around.
     */
    companion object {
        /** Cursor travel time. The touch is sent ~halfway through: the glide eases out, so the
         *  pointer is already almost there, and a tap never waits for an animation to finish. */
        const val GLIDE_MS = 170L
    }

    /**
     * Wani's cursor: the logo as a pointer that glides to each target and rings where it
     * touches. While it waits it rocks gently around its tip, so it reads as alive, not stuck
     * (idle motion after Joyride's CursorIdle, MIT, see THIRD_PARTY_NOTICES).
     */
    private class TargetView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val size = 30 * density
        private val ripple = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Brand.THERMAL }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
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
            duration = 360
            addUpdateListener { rippleT = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { rippleT = -1f; invalidate() }
            })
        }
        /** The cursor never leaves the screen: after a task it just rests where it last acted. */
        private val hide = Runnable { session = false; restingSince = now(); invalidate() }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            // First layout: show it right away. Rotation: keep it on screen.
            if (x < 0 || oldw <= 0) { x = w * 0.5f; y = h * 0.62f }
            x = x.coerceIn(size * 0.5f, w - size * 0.5f)
            y = y.coerceIn(size * 0.5f, h - size * 1.5f)
            visible = true
            invalidate()
        }

        /** True while a task runs: no auto-hide, and the idle rocking while it thinks. */
        private var session = false
        /** Rocking fades out on a move and back in once the cursor has rested a moment. */
        private var restingSince = 0L
        private val idle = object : Runnable {
            override fun run() {
                if (!session || !visible) return
                invalidate()
                postOnAnimation(this)
            }
        }

        fun begin() {
            removeCallbacks(hide)
            session = true
            if (!visible || x < 0) { x = width * 0.5f; y = height * 0.62f }
            visible = true
            restingSince = now()
            removeCallbacks(idle)
            postOnAnimation(idle)
            invalidate()
        }

        fun end() {
            session = false
            removeCallbacks(hide)
            postDelayed(hide, 300)
        }

        fun show(rect: Rect, label: String) {
            // The overlay window starts at the screen origin, so screen coords map directly.
            val loc = IntArray(2).also(::getLocationOnScreen)
            val tx = rect.exactCenterX() - loc[0]
            val ty = rect.exactCenterY() - loc[1]
            this.label = if (label == "tap" || label == "hold") "" else label
            if (!visible || x < 0) { x = width * 0.5f; y = height * 0.62f }
            visible = true
            val fx = x; val fy = y
            move.cancel()
            move.removeAllUpdateListeners()
            move.removeAllListeners()
            move.addUpdateListener {
                val t = it.animatedValue as Float
                x = fx + (tx - fx) * t
                y = fy + (ty - fy) * t
                invalidate()
            }
            move.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { restingSince = now(); tap.start() }
            })
            restingSince = Long.MAX_VALUE
            move.start()
            // Always on screen; outside a task it just stops rocking.
            removeCallbacks(hide)
        }

        /** Degrees of idle rock: two sines (4.8 s period), eased in after the cursor comes to rest. */
        private fun rock(): Float {
            if (!session || move.isRunning || restingSince == Long.MAX_VALUE) return 0f
            val t = now()
            val strength = smooth(((t - restingSince - REST_MS) / FADE_IN_MS).coerceIn(0f, 1f))
            val phase = (t % PERIOD_MS) * (2 * Math.PI / PERIOD_MS)
            return (strength * (-3.5 * kotlin.math.sin(phase) - 0.75 * kotlin.math.sin(2 * phase))).toFloat()
        }

        override fun onDraw(canvas: Canvas) {
            if (!visible) return
            if (rippleT >= 0f) {
                // Press: an ink-edged white ring tightens onto the point, the orange ripple spreads out.
                val a = (255 * (1f - rippleT)).toInt()
                val r = (27 - 12 * rippleT) * density
                ring.alpha = a; ring.color = Brand.INK; ring.alpha = a; ring.strokeWidth = 5 * density
                canvas.drawCircle(x, y, r, ring)
                ring.color = Color.WHITE; ring.alpha = a; ring.strokeWidth = 3 * density
                canvas.drawCircle(x, y, r, ring)
                ripple.alpha = a
                ripple.strokeWidth = 3 * density
                canvas.drawCircle(x, y, (6 + 26 * rippleT) * density, ripple)
            }
            val angle = -28f + rock()
            // Soft drop shadow: the pointer drawn once, offset and dark, under the real one.
            canvas.save()
            canvas.translate(x + 1.2f * density, y + 2f * density)
            canvas.rotate(angle)
            canvas.saveLayerAlpha(-size, -size, size * 2, size * 2, 70)
            Brand.drawPointer(canvas, size)
            canvas.restore()
            canvas.restore()
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(angle)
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

        private fun now() = android.os.SystemClock.uptimeMillis()
        private fun smooth(v: Float) = v * v * (3 - 2 * v)

        companion object {
            private const val PERIOD_MS = 4800L
            private const val REST_MS = 240L
            private const val FADE_IN_MS = 480f
        }
    }
}
