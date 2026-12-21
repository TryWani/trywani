package ai.updraft.app.service

import ai.updraft.app.ui.Brand
import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * Always-on floating bubble on the right edge. Say "Hey Wani" or tap it to talk; while a
 * task runs, tapping it stops the task. Drag vertically to move it.
 * All methods must be called on the main thread.
 */
class MicBubble(
    private val service: AccessibilityService,
    private val listener: Listener,
) {
    interface Listener {
        /** Idle: start listening. Listening: cancel. Working: stop. */
        fun onTap()
    }

    enum class State { IDLE, LISTENING, WORKING }

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dp = service.resources.displayMetrics.density
    private var view: BubbleView? = null
    private lateinit var params: WindowManager.LayoutParams

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        if (view != null) return
        val v = BubbleView(service)
        val size = (68 * dp).toInt()
        params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.END or Gravity.TOP
            x = (8 * dp).toInt()
            y = (service.resources.displayMetrics.heightPixels * 0.55f).toInt()
        }
        var downY = 0f
        var startY = 0
        var dragging = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; startY = params.y; dragging = false; true }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(e.rawY - downY) > 12 * dp) dragging = true
                    if (dragging) {
                        params.y = (startY + (e.rawY - downY)).toInt()
                        wm.updateViewLayout(v, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> { if (!dragging) listener.onTap(); true }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        v.contentDescription = "Wani: tap to talk"
        wm.addView(v, params)
        view = v
    }

    fun detach() {
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }

    fun setHidden(hidden: Boolean) {
        val v = view ?: return
        v.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        passTouches(v, hidden)
    }

    /** Hidden overlays must also let touches through, or our own taps land on them. */
    private fun passTouches(v: View, through: Boolean) {
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        lp.flags = if (through) lp.flags or flag else lp.flags and flag.inv()
        runCatching { wm.updateViewLayout(v, lp) }
    }

    fun setState(state: State) {
        view?.let {
            it.state = state
            it.contentDescription = when (state) {
                State.IDLE -> "Wani: tap to talk"
                State.LISTENING -> "Wani is listening"
                State.WORKING -> "Stop Wani"
            }
            it.invalidate()
        }
    }

    /** 0..1 microphone loudness while listening. */
    fun setLevel(level: Float) {
        view?.level = level
        view?.postInvalidateOnAnimation()
    }

    private class BubbleView(context: Context) : View(context) {
        var state = State.IDLE
        var level = 0f
        private val dp = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp }
        private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeCap = Paint.Cap.ROUND }
        private var spin = 0f
        private val spinner = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1000; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { spin = it.animatedValue as Float; if (state == State.WORKING) invalidate() }
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); spinner.start() }
        override fun onDetachedFromWindow() { spinner.cancel(); super.onDetachedFromWindow() }

        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(0x66, 0x40, 0x18, 0x00)
            maskFilter = android.graphics.BlurMaskFilter(5 * dp, android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = width / 2f - 8 * dp
            when (state) {
                State.IDLE -> {
                    // The app icon as an orb: thermal gradient, arcs and the mascot.
                    canvas.drawCircle(cx, cy + 2 * dp, r, shadow)
                    fill.shader = Brand.thermalShader(cx - r, cy - r, cx + r * 0.3f, cy + r)
                    canvas.drawCircle(cx, cy, r, fill)
                    fill.shader = null
                    Brand.drawIcon(canvas, cx, cy + r * 0.04f, r * 1.75f, tile = false)
                }
                State.LISTENING -> {
                    // Thermal = "I'm listening"; the halo and bars follow your voice.
                    fill.color = Color.argb(80, 0xFF, 0x6A, 0x14)
                    canvas.drawCircle(cx, cy, r * (0.86f + 0.16f * level), fill)
                    canvas.drawCircle(cx, cy + 2 * dp, r * 0.8f, shadow)
                    fill.shader = Brand.thermalShader(cx - r, cy - r, cx + r * 0.3f, cy + r)
                    canvas.drawCircle(cx, cy, r * 0.8f, fill)
                    fill.shader = null
                    drawWave(canvas, cx, cy)
                }
                State.WORKING -> {
                    canvas.drawCircle(cx, cy + 2 * dp, r, shadow)
                    fill.color = Brand.INK_GLASS
                    canvas.drawCircle(cx, cy, r, fill)
                    ring.shader = Brand.thermalShader(cx - r, cy - r, cx + r, cy + r)
                    ring.strokeCap = Paint.Cap.ROUND
                    canvas.drawArc(RectF(cx - r + 4 * dp, cy - r + 4 * dp, cx + r - 4 * dp, cy + r - 4 * dp), spin, 110f, false, ring)
                    fill.color = Brand.CLOUD // stop square
                    val s = 7 * dp
                    canvas.drawRoundRect(RectF(cx - s, cy - s, cx + s, cy + s), 2.5f * dp, 2.5f * dp, fill)
                }
            }
        }

        private val bars = floatArrayOf(0.35f, 0.7f, 1f, 0.6f, 0.3f)

        private fun drawWave(canvas: Canvas, cx: Float, cy: Float) {
            icon.style = Paint.Style.STROKE
            icon.strokeWidth = 3 * dp
            val gap = 5 * dp
            val amp = 0.35f + 0.65f * level.coerceIn(0f, 1f)
            for ((i, b) in bars.withIndex()) {
                val x = cx + (i - 2) * gap
                val h = (3 * dp + 9 * dp * b * amp)
                canvas.drawLine(x, cy - h, x, cy + h, icon)
            }
        }

        @Suppress("unused")
        private fun drawMic(canvas: Canvas, cx: Float, cy: Float) {
            icon.style = Paint.Style.FILL
            val w = 6 * dp
            canvas.drawRoundRect(RectF(cx - w, cy - 12 * dp, cx + w, cy + 4 * dp), w, w, icon)
            icon.style = Paint.Style.STROKE
            icon.strokeWidth = 2.2f * dp
            val arc = Path().apply { addArc(RectF(cx - 10 * dp, cy - 8 * dp, cx + 10 * dp, cy + 10 * dp), 0f, 180f) }
            canvas.drawPath(arc, icon)
            canvas.drawLine(cx, cy + 10 * dp, cx, cy + 15 * dp, icon)
        }
    }
}
