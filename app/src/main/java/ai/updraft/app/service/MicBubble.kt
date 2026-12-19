package ai.updraft.app.service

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
 * Always-on floating mic on the right edge. Hold to talk, release to send.
 * While a task runs it turns into a stop button. Drag vertically to move it.
 * All methods must be called on the main thread.
 */
class MicBubble(
    private val service: AccessibilityService,
    private val listener: Listener,
) {
    interface Listener {
        fun onHoldStart()
        fun onHoldEnd()
        fun onStopTapped()
        fun isBusy(): Boolean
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
        val size = (64 * dp).toInt()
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
        var holding = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = e.rawY; startY = params.y; dragging = false; holding = false
                    if (!listener.isBusy()) {
                        holding = true
                        listener.onHoldStart()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    // Only an idle bubble (not recording) can be dragged.
                    if (!holding && kotlin.math.abs(e.rawY - downY) > 12 * dp) dragging = true
                    if (dragging) {
                        params.y = (startY + (e.rawY - downY)).toInt()
                        wm.updateViewLayout(v, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    when {
                        holding -> listener.onHoldEnd()
                        !dragging && listener.isBusy() -> listener.onStopTapped()
                    }
                    holding = false
                    true
                }
                else -> false
            }
        }
        v.contentDescription = "Updraft: hold to talk"
        wm.addView(v, params)
        view = v
    }

    fun detach() {
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }

    fun setState(state: State) {
        view?.let {
            it.state = state
            it.contentDescription = when (state) {
                State.IDLE -> "Updraft: hold to talk"
                State.LISTENING -> "Updraft is listening"
                State.WORKING -> "Stop Updraft"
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

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = width / 2f - 6 * dp
            when (state) {
                State.IDLE -> {
                    fill.color = Color.argb(230, 15, 23, 42)
                    canvas.drawCircle(cx, cy, r, fill)
                    drawMic(canvas, cx, cy)
                }
                State.LISTENING -> {
                    fill.color = Color.argb(90, 56, 189, 248)
                    canvas.drawCircle(cx, cy, r * (0.82f + 0.18f * level), fill)
                    fill.color = Color.rgb(14, 165, 233)
                    canvas.drawCircle(cx, cy, r * 0.8f, fill)
                    drawMic(canvas, cx, cy)
                }
                State.WORKING -> {
                    fill.color = Color.argb(235, 15, 23, 42)
                    canvas.drawCircle(cx, cy, r, fill)
                    ring.color = Color.rgb(56, 189, 248)
                    canvas.drawArc(RectF(cx - r + 3 * dp, cy - r + 3 * dp, cx + r - 3 * dp, cy + r - 3 * dp), spin, 100f, false, ring)
                    fill.color = Color.rgb(239, 68, 68) // stop square
                    val s = 8 * dp
                    canvas.drawRoundRect(RectF(cx - s, cy - s, cx + s, cy + s), 3 * dp, 3 * dp, fill)
                }
            }
        }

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
