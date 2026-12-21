package ai.updraft.app.service

import ai.updraft.app.ui.Brand
import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The live voice surface: an ink pill that grows out of the front camera's punch-hole, like a
 * "dynamic island". It shows that Wani is listening, the words as they are heard, what it is
 * doing, and how the task ended, then shrinks back into the camera.
 *
 * Never touchable (it sits over the status bar, where people pull down notifications); Stop
 * stays on the bubble and the volume key. All methods must be called on the main thread.
 */
class VoiceIsland(private val service: AccessibilityService) {

    enum class State { HIDDEN, LISTENING, WORKING, DONE, FAILED }

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dp = service.resources.displayMetrics.density
    private var view: IslandView? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val collapse = Runnable { set(State.HIDDEN, "") }

    fun attach() {
        if (view != null) return
        val v = IslandView(service)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            px(190),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
        v.camera = findCamera()
        wm.addView(v, params)
        view = v
    }

    fun detach() {
        main.removeCallbacks(collapse)
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }

    /** "Hey Wani" heard: open up and show we're listening. */
    fun listening() = set(State.LISTENING, "Go ahead…", placeholder = true)

    /**
     * The user is talking. Their words are never shown: an on-device transcript is a rough draft
     * (the cloud fixes names and accents), and watching it change reads as slow and wrong.
     * The pill just listens, with the level wave.
     */
    @Suppress("UNUSED_PARAMETER")
    fun heard(text: String) = set(State.LISTENING, "Listening…", placeholder = true)

    /** What Wani is doing now. */
    fun working(text: String) = set(State.WORKING, text)

    /** How it ended; shrinks back into the camera after a moment. */
    fun finished(text: String, ok: Boolean) {
        set(if (ok) State.DONE else State.FAILED, text)
        main.postDelayed(collapse, if (ok) 2_600 else 4_000)
    }

    fun hide() = set(State.HIDDEN, "")

    fun setLevel(level: Float) { view?.targetLevel = level }

    /** For screenshots: gone from the screen, state kept. */
    fun setHidden(hidden: Boolean) { view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE }

    val state: State get() = view?.state ?: State.HIDDEN

    private fun set(state: State, text: String, placeholder: Boolean = false) {
        main.removeCallbacks(collapse)
        view?.show(state, text, placeholder)
    }

    /** Where the front camera is: the top cutout, or the top centre on phones without one. */
    private fun findCamera(): RectF {
        val metrics = wm.currentWindowMetrics
        val screenW = metrics.bounds.width().toFloat()
        val cut = metrics.windowInsets.displayCutout?.boundingRectTop?.takeIf { !it.isEmpty }
        val statusBar = metrics.windowInsets.getInsets(WindowInsets.Type.statusBars()).top.toFloat()
        // Notches and very wide cutouts would make a huge pill: treat them like no cutout.
        return if (cut != null && cut.width() < screenW * 0.25f) {
            RectF(cut)
        } else {
            val h = if (statusBar > 0) statusBar * 0.7f else px(24).toFloat()
            val top = max(0f, (statusBar - h) / 2)
            RectF(screenW / 2 - h / 2, top, screenW / 2 + h / 2, top + h)
        }
    }

    private fun px(v: Int) = (v * dp).toInt()

    // ---- drawing ---------------------------------------------------------------

    private inner class IslandView(context: Context) : View(context) {
        var camera = RectF()
        var state = State.HIDDEN
        var targetLevel = 0f

        private var text = ""
        private var placeholder = false
        private val shape = RectF()       // current pill
        private val from = RectF()
        private val to = RectF()
        private var contentAlpha = 0f
        private var level = 0f
        private var phase = 0f
        private var layout: StaticLayout? = null

        private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Brand.INK }
        private val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Brand.THERMAL; strokeCap = Paint.Cap.ROUND }
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Brand.CLOUD; textSize = 15 * dp }
        private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Brand.MIST; textSize = 12 * dp; isFakeBoldText = true }

        private val morph = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            // Fast out, soft landing with a hint of overshoot: the "island" feel.
            interpolator = PathInterpolator(0.3f, 1.25f, 0.4f, 1f)
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                shape.set(lerp(from.left, to.left, t), lerp(from.top, to.top, t), lerp(from.right, to.right, t), lerp(from.bottom, to.bottom, t))
                invalidate()
            }
        }

        // Continuous ticking only while visible: level bars, spinner.
        private val ticker = object : Runnable {
            override fun run() {
                if (state == State.HIDDEN && shape.width() <= camera.width() + 1) return
                phase += 0.016f
                level += (targetLevel - level) * 0.35f
                val wantAlpha = if (state == State.HIDDEN) 0f else 1f
                contentAlpha += (wantAlpha - contentAlpha) * 0.25f
                invalidate()
                postOnAnimation(this)
            }
        }

        fun show(next: State, newText: String, isPlaceholder: Boolean) {
            val changedShape = next != state || newText != text
            state = next
            text = newText
            placeholder = isPlaceholder
            relayout()
            if (changedShape) animateTo(targetShape())
            removeCallbacks(ticker)
            postOnAnimation(ticker)
        }

        private fun relayout() {
            val width = (expandedWidth() - px(36)).toInt().coerceAtLeast(1)
            if (text.isEmpty()) { layout = null; return }
            var shown = text
            var l = build(shown, width)
            // Live speech: keep the newest words, drop the oldest ("…message Amit that I will").
            while (l.lineCount > MAX_LINES && shown.contains(' ')) {
                shown = "…" + shown.substringAfter(' ').trimStart('…')
                l = build(shown, width)
            }
            layout = l
        }

        private fun build(s: String, width: Int) =
            StaticLayout.Builder.obtain(s, 0, s.length, textPaint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.1f)
                .build()

        private fun expandedWidth(): Float = min(service.resources.displayMetrics.widthPixels - px(24).toFloat(), px(400).toFloat())

        /** Row 1 straddles the camera; the text sits below it. */
        private fun targetShape(): RectF {
            if (state == State.HIDDEN) return RectF(camera)
            val w = expandedWidth()
            val cx = camera.centerX()
            val left = (cx - w / 2).coerceIn(px(12).toFloat(), service.resources.displayMetrics.widthPixels - px(12) - w)
            // Hug the camera, but never past the screen edge (the corners would be cut off).
            val top = max(px(4).toFloat(), camera.top - px(6))
            val row = camera.height() + px(12)
            val textH = layout?.height?.toFloat() ?: 0f
            val bottom = top + row + (if (textH > 0) textH + px(12) else 0f)
            return RectF(left, top, left + w, bottom)
        }

        private fun animateTo(target: RectF) {
            morph.cancel()
            if (shape.isEmpty) shape.set(camera)
            from.set(shape)
            to.set(target)
            morph.start()
        }

        override fun onDraw(canvas: Canvas) {
            if (shape.isEmpty) return
            if (state == State.HIDDEN && shape.width() <= camera.width() + 1) return
            val r = min(shape.height() / 2, px(26).toFloat())
            canvas.drawRoundRect(shape, r, r, pill)
            val a = (contentAlpha * 255).toInt().coerceIn(0, 255)
            if (a < 8) return
            val rowCy = camera.centerY()
            val side = px(16).toFloat()

            // Left of the camera: the mark, and a small state label.
            run {
                // The app icon (thermal tile + mascot), faded in with the rest of the content.
                val cx = shape.left + side + px(10); val r = px(13).toFloat()
                canvas.saveLayerAlpha(cx - r, rowCy - r, cx + r, rowCy + r, a)
                Brand.drawIcon(canvas, cx, rowCy, px(24).toFloat(), tile = true)
                canvas.restore()
            }
            labelPaint.alpha = a
            val label = when (state) {
                State.LISTENING -> "LISTENING"
                State.WORKING -> "WORKING"
                State.DONE -> "DONE"
                State.FAILED -> "STOPPED"
                State.HIDDEN -> ""
            }
            val labelX = shape.left + side + px(28)
            if (labelX + labelPaint.measureText(label) < camera.left - px(8)) {
                canvas.drawText(label, labelX, rowCy + labelPaint.textSize * 0.36f, labelPaint)
            }

            // Right of the camera: live level, spinner, or the result.
            val rx = shape.right - side - px(14)
            accent.alpha = a
            when (state) {
                State.LISTENING -> drawBars(canvas, rx, rowCy)
                State.WORKING -> drawSpinner(canvas, rx, rowCy)
                State.DONE -> drawCheck(canvas, rx, rowCy)
                State.FAILED -> drawCross(canvas, rx, rowCy)
                State.HIDDEN -> Unit
            }

            // The words.
            layout?.let { l ->
                textPaint.color = if (placeholder) Brand.MIST else Brand.CLOUD
                textPaint.alpha = a
                canvas.save()
                canvas.translate(shape.left + px(18), camera.bottom + px(10))
                canvas.clipRect(0f, 0f, shape.width() - px(36), shape.bottom - camera.bottom - px(10))
                l.draw(canvas)
                canvas.restore()
            }
        }

        private fun drawBars(c: Canvas, cx: Float, cy: Float) {
            accent.strokeWidth = px(3).toFloat()
            val maxH = px(16).toFloat()
            for (i in 0 until 4) {
                val wobble = (sin(phase * 9 + i * 1.3f) + 1) / 2
                val h = max(px(3).toFloat(), maxH * (0.25f + 0.75f * level) * (0.45f + 0.55f * wobble))
                val x = cx - px(10) + i * px(7)
                c.drawLine(x, cy - h / 2, x, cy + h / 2, accent)
            }
        }

        private fun drawSpinner(c: Canvas, cx: Float, cy: Float) {
            accent.style = Paint.Style.STROKE
            accent.strokeWidth = px(2.5f).toFloat()
            val rr = px(8).toFloat()
            val start = (phase * 400) % 360
            c.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, start, 260f, false, accent)
            accent.style = Paint.Style.FILL
        }

        private fun drawCheck(c: Canvas, cx: Float, cy: Float) {
            accent.strokeWidth = px(3).toFloat()
            c.drawLine(cx - px(7), cy, cx - px(2), cy + px(5), accent)
            c.drawLine(cx - px(2), cy + px(5), cx + px(8), cy - px(6), accent)
        }

        private fun drawCross(c: Canvas, cx: Float, cy: Float) {
            val p = Paint(accent).apply { color = Brand.MIST; alpha = accent.alpha; strokeWidth = px(3).toFloat() }
            c.drawLine(cx - px(6), cy - px(6), cx + px(6), cy + px(6), p)
            c.drawLine(cx + px(6), cy - px(6), cx - px(6), cy + px(6), p)
        }

        private fun withAlpha(color: Int, a: Int) = (color and 0x00FFFFFF) or (a shl 24)
        private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
        private fun px(v: Float) = (v * dp)
    }

    companion object {
        private const val MAX_LINES = 3
    }
}
