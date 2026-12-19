package ai.updraft.app.service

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
 * A click-through layer drawn above every app that shows what Updraft is about to touch.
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

    private class TargetView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3 * density
            color = Color.rgb(56, 189, 248)
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(48, 56, 189, 248) }
        private val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(56, 189, 248) }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(8, 47, 73)
            textSize = 12 * density
            isFakeBoldText = true
        }
        private var target: RectF? = null
        private var label = ""
        private val clear = Runnable { target = null; invalidate() }

        fun show(rect: Rect, label: String) {
            // The overlay window starts at the screen origin, so screen coords map directly.
            val loc = IntArray(2).also(::getLocationOnScreen)
            target = RectF(rect).apply { offset(-loc[0].toFloat(), -loc[1].toFloat()) }
            this.label = label
            removeCallbacks(clear)
            postDelayed(clear, 700)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val r = target ?: return
            val radius = 10 * density
            canvas.drawRoundRect(r, radius, radius, fill)
            canvas.drawRoundRect(r, radius, radius, stroke)
            if (label.isNotEmpty()) {
                val pad = 6 * density
                val w = text.measureText(label) + pad * 2
                val h = text.textSize + pad * 1.5f
                val top = if (r.top - h - 4 * density > 0) r.top - h - 4 * density else r.bottom + 4 * density
                val chipRect = RectF(r.left, top, r.left + w, top + h)
                canvas.drawRoundRect(chipRect, h / 2, h / 2, chip)
                canvas.drawText(label, chipRect.left + pad, chipRect.bottom - pad, text)
            }
        }
    }
}
