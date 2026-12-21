package ai.updraft.app.service

import ai.updraft.app.ui.Brand
import ai.updraft.app.ui.Ui
import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The camera pill: a black capsule wrapped around the front camera that shows what Wani is
 * doing. It ripples when it hears "Hey Wani", grows to show the words as they are spoken,
 * spins while working and ends on a ✓ or ✗. Phones without a punch-hole get it top-centre.
 *
 * Display only (touches pass straight through): stop with the bubble or Volume Down.
 * All methods must be called on the main thread.
 */
class CameraPill(private val service: AccessibilityService) {

    enum class Mode { HIDDEN, LISTENING, WORKING, DONE, FAILED }

    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: PillView? = null
    private val collapse = Runnable { hide() }

    val mode: Mode get() = view?.mode ?: Mode.HIDDEN

    fun attach() {
        if (view != null) return
        val v = PillView(service)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            Ui.px(service, 230),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "Wani pill"
        }
        v.visibility = View.GONE
        wm.addView(v, params)
        view = v
    }

    fun detach() {
        view?.let { v -> v.removeCallbacks(collapse); runCatching { wm.removeView(v) } }
        view = null
    }

    /** Listening for a command. [wake]: it was the wake word, so ripple. */
    fun listen(wake: Boolean) = update(Mode.LISTENING, "") { if (wake) it.ripple() }

    /** The words heard so far (live), shown under the camera. */
    fun words(text: String) {
        val v = view ?: return
        if (v.mode == Mode.LISTENING || v.mode == Mode.WORKING) v.setText(text)
    }

    /** Working; [text] is the progress line (null keeps what's shown, e.g. the command). */
    fun working(text: String?) = update(Mode.WORKING, text)

    /** The task ended: ✓ or ✗ with [text], then the pill tucks away. */
    fun finish(ok: Boolean, text: String) = update(if (ok) Mode.DONE else Mode.FAILED, text) { v ->
        v.postDelayed(collapse, (1800L + text.length * 45L).coerceIn(2800L, 6500L))
    }

    fun hide() {
        val v = view ?: return
        v.removeCallbacks(collapse)
        v.setMode(Mode.HIDDEN)
    }

    fun setLevel(level: Float) { view?.level = level }

    /** Out of the way for screenshots, without losing state. */
    fun setHidden(hidden: Boolean) {
        val v = view ?: return
        v.alpha = if (hidden) 0f else 1f
    }

    private inline fun update(mode: Mode, text: String?, extra: (PillView) -> Unit = {}) {
        val v = view ?: return
        v.removeCallbacks(collapse)
        if (text != null) v.setText(text)
        v.setMode(mode)
        extra(v)
    }

    // ---- the view ----------------------------------------------------------------------------

    private class PillView(context: Context) : View(context) {
        private fun dp(v: Float) = v * resources.displayMetrics.density

        var mode = Mode.HIDDEN
            private set
        @Volatile var level = 0f
        private var shownLevel = 0f

        private var text = ""
        private var layout: StaticLayout? = null

        // Where the camera is (screen px), or a stand-in at the top centre.
        private val camera = RectF()
        private var hasHole = false

        // Animated geometry: the pill morphs from its current size to the target.
        private var w = 0f; private var h = 0f; private var fade = 0f
        private var fromW = 0f; private var fromH = 0f; private var fromFade = 0f
        private var toW = 0f; private var toH = 0f; private var toFade = 0f
        private var morph = 1f
        private val morpher = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            interpolator = PathInterpolator(0.2f, 1.25f, 0.3f, 1f) // a little springy, like a bubble
            addUpdateListener { morph = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (mode == Mode.HIDDEN) visibility = GONE
                }
            })
        }

        private var rippleStart = -1L
        private var iconStart = 0L

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = dp(15.5f); typeface = Ui.font(600)
        }
        private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(13f); typeface = Ui.font(700); letterSpacing = 0.01f
        }
        private val rect = RectF()

        private val rowH get() = max(dp(36f), if (hasHole) camera.height() + dp(12f) else 0f)
        private val wideW get() = min(width - dp(20f), dp(400f))

        fun setText(t: String) {
            if (t == text) return
            text = t
            layout = null
            retarget()
        }

        fun setMode(m: Mode) {
            val was = mode
            mode = m
            if (m != Mode.HIDDEN) visibility = VISIBLE
            if (m != was) iconStart = SystemClock.uptimeMillis()
            retarget()
        }

        fun ripple() {
            rippleStart = SystemClock.uptimeMillis()
            invalidate()
        }

        private fun textLayout(): StaticLayout? {
            if (text.isBlank() || width == 0) return null
            layout?.let { return it }
            val tw = (wideW - dp(36f)).toInt().coerceAtLeast(1)
            val lines = if (mode == Mode.DONE || mode == Mode.FAILED) 3 else 2
            // Live words: show the newest part when it's long.
            val shown = if (mode == Mode.LISTENING && text.length > 90) "…" + text.takeLast(88) else text
            return StaticLayout.Builder.obtain(shown, 0, shown.length, textPaint, tw)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(lines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setLineSpacing(0f, 1.12f)
                .build().also { layout = it }
        }

        private fun retarget() {
            locateCamera()
            val l = textLayout()
            val (tw, th, tf) = when {
                mode == Mode.HIDDEN -> Triple(collapsedW(), collapsedH(), 0f)
                l == null && mode == Mode.LISTENING -> Triple(min(wideW, dp(236f)), rowH, 1f)
                l == null -> Triple(min(wideW, dp(280f)), rowH, 1f)
                else -> Triple(wideW, rowH + l.height + dp(14f), 1f)
            }
            if (abs(tw - toW) < 0.5f && abs(th - toH) < 0.5f && tf == toFade && w != 0f) { invalidate(); return }
            fromW = w; fromH = h; fromFade = fade
            if (fromW == 0f) { fromW = collapsedW(); fromH = collapsedH() }
            toW = tw; toH = th; toFade = tf
            morph = 0f
            morpher.cancel()
            morpher.duration = if (mode == Mode.HIDDEN) 300 else 420
            morpher.interpolator = if (mode == Mode.HIDDEN) DecelerateInterpolator() else PathInterpolator(0.2f, 1.25f, 0.3f, 1f)
            morpher.start()
        }

        private fun collapsedW() = if (hasHole) camera.width() + dp(10f) else dp(36f)
        private fun collapsedH() = if (hasHole) camera.height() + dp(10f) else dp(20f)

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            locateCamera(insets)
            return super.onApplyWindowInsets(insets)
        }

        override fun onSizeChanged(nw: Int, nh: Int, ow: Int, oh: Int) {
            layout = null
            locateCamera()
            if (mode != Mode.HIDDEN) retarget()
        }

        private fun locateCamera(insets: WindowInsets? = rootWindowInsets) {
            val cutout = insets?.displayCutout
            // The exact hole outline where available; the bounding rect includes a wide margin.
            val exact = if (android.os.Build.VERSION.SDK_INT >= 31) cutout?.cutoutPath?.let { p ->
                RectF().also { p.computeBounds(it, true) }.takeIf { it.top < dp(60f) && !it.isEmpty }
            } else null
            val hole = exact ?: cutout?.boundingRectTop?.takeIf { !it.isEmpty }?.let { RectF(it) }
            // Only a small punch-hole / pill camera; a wide notch gets the plain top-centre pill.
            hasHole = hole != null && hole.height() < dp(60f) && hole.width() < width * 0.3f
            if (hasHole && hole != null) {
                camera.set(hole)
            } else {
                val top = dp(10f)
                camera.set(width / 2f - dp(10f), top, width / 2f + dp(10f), top + dp(16f))
            }
        }

        override fun onDraw(canvas: Canvas) {
            val t = morph
            w = fromW + (toW - fromW) * t
            h = fromH + (toH - fromH) * t
            fade = (fromFade + (toFade - fromFade) * min(1f, t * 1.6f)).coerceIn(0f, 1f)
            if (fade <= 0.01f && mode == Mode.HIDDEN) return

            // Centred on the camera, but kept on screen (some phones put the camera to one side);
            // the top row is level with the camera and the pill hangs down from there.
            val margin = dp(8f)
            val left = (camera.centerX() - w / 2).coerceIn(margin, max(margin, width - margin - w))
            val pillTop = if (hasHole) camera.centerY() - min(h, rowH) / 2 else camera.top - dp(4f)
            rect.set(left, pillTop, left + w, pillTop + h)
            val cx = rect.centerX()
            val radius = min(rowH, h) / 2

            val now = SystemClock.uptimeMillis()
            var animating = morpher.isRunning
            drawRipple(canvas, now, radius).also { if (it) animating = true }

            fill.alpha = (255 * fade).toInt()
            canvas.drawRoundRect(rect, radius, radius, fill)

            // Content fades in once the pill is mostly open.
            val content = ((fade - 0.4f) / 0.6f).coerceIn(0f, 1f) * if (mode == Mode.HIDDEN) 0f else 1f
            if (content > 0f && w > collapsedW() + dp(40f)) {
                val rowMid = rect.top + min(h, rowH) / 2
                val (iconX, sideX) = rowSlots()
                labelEnd = if (hasHole && camera.left > iconX) camera.left - dp(10f) else sideX - dp(18f)
                val a = (255 * content).toInt()
                when (mode) {
                    Mode.LISTENING -> {
                        Brand.drawIcon(canvas, iconX, rowMid, dp(26f), tile = true)
                        drawLabel(canvas, "Listening", iconX + dp(20f), rowMid, Brand.THERMAL_LIGHT, a)
                        drawWave(canvas, sideX, rowMid, a, now); animating = true
                    }
                    Mode.WORKING -> {
                        Brand.drawIcon(canvas, iconX, rowMid, dp(26f), tile = true)
                        drawLabel(canvas, "Working", iconX + dp(20f), rowMid, Brand.MIST, a)
                        drawSpinner(canvas, sideX, rowMid, a, now); animating = true
                    }
                    Mode.DONE, Mode.FAILED -> {
                        val ok = mode == Mode.DONE
                        val p = ((now - iconStart) / 380f).coerceIn(0f, 1f)
                        drawResult(canvas, iconX, rowMid, ok, p, a)
                        drawLabel(canvas, if (ok) "Done" else "Didn't work", iconX + dp(20f), rowMid, if (ok) RESULT_GOOD else Brand.CORAL, a)
                        if (p < 1f) animating = true
                    }
                    Mode.HIDDEN -> Unit
                }
                textLayout()?.let { l ->
                    if (h > rowH + dp(8f)) {
                        canvas.save()
                        canvas.clipRect(rect)
                        textPaint.alpha = a
                        canvas.translate(cx - l.width / 2f, rect.top + rowH + dp(1f))
                        l.draw(canvas)
                        canvas.restore()
                    }
                }
            }
            if (animating) postInvalidateOnAnimation()
        }

        private var labelEnd = 0f

        /**
         * Centres of the left icon and the right indicator in the top row, both kept clear of the
         * camera: a camera near the left end pushes the icon to its right, and the same on the right.
         */
        private fun rowSlots(): Pair<Float, Float> {
            val r = dp(13f)
            val gap = dp(8f)
            var icon = rect.left + rowH / 2 + dp(2f)
            var side = rect.right - rowH / 2 - dp(2f)
            if (hasHole) {
                if (icon + r + gap > camera.left && icon - r - gap < camera.right) icon = camera.right + gap + r
                if (side + r + gap > camera.left && side - r - gap < camera.right) side = camera.left - gap - r
            }
            return icon to side
        }

        /** Short state word next to the icon, kept clear of the camera hole and the indicator. */
        private fun drawLabel(canvas: Canvas, label: String, x: Float, y: Float, color: Int, alpha: Int) {
            val room = labelEnd - x
            if (room < dp(40f)) return
            labelPaint.color = color
            labelPaint.alpha = alpha
            val shown = TextUtils.ellipsize(label, labelPaint, room, TextUtils.TruncateAt.END).toString()
            canvas.drawText(shown, x, y - (labelPaint.ascent() + labelPaint.descent()) / 2, labelPaint)
        }

        /** Expanding thermal rings around the pill, from the wake word. */
        private fun drawRipple(canvas: Canvas, now: Long, radius: Float): Boolean {
            if (rippleStart < 0) return false
            val age = now - rippleStart
            if (age > 1100) { rippleStart = -1; return false }
            for (ring in 0..1) {
                val p = ((age - ring * 220) / 800f).coerceIn(0f, 1f)
                if (p <= 0f || p >= 1f) continue
                val grow = dp(26f) * DecelerateInterpolator(1.6f).getInterpolation(p)
                stroke.strokeWidth = dp(2.5f) * (1 - p) + dp(0.5f)
                stroke.color = Brand.THERMAL_LIGHT
                stroke.alpha = (200 * (1 - p)).toInt()
                val r = RectF(rect.left - grow, rect.top - grow, rect.right + grow, rect.bottom + grow)
                canvas.drawRoundRect(r, radius + grow, radius + grow, stroke)
            }
            return true
        }

        /** Five bars that follow the voice. */
        private fun drawWave(canvas: Canvas, cx: Float, cy: Float, alpha: Int, now: Long) {
            shownLevel += (level - shownLevel) * 0.35f
            val bars = 5
            val gap = dp(4.6f)
            stroke.strokeWidth = dp(2.8f)
            stroke.shader = null
            for (i in 0 until bars) {
                val phase = now / 160.0 + i * 1.3
                val idle = 0.18f + 0.12f * ((sin(phase) + 1) / 2).toFloat()
                val talk = shownLevel * (0.45f + 0.55f * ((sin(phase * 1.7 + i) + 1) / 2).toFloat())
                val half = dp(9f) * max(idle, min(1f, talk * 1.6f + idle * 0.5f))
                val x = cx + (i - (bars - 1) / 2f) * gap
                stroke.color = if (i % 2 == 0) Brand.THERMAL_LIGHT else Brand.THERMAL
                stroke.alpha = alpha
                canvas.drawLine(x, cy - half, x, cy + half, stroke)
            }
        }

        private fun drawSpinner(canvas: Canvas, cx: Float, cy: Float, alpha: Int, now: Long) {
            val r = dp(8f)
            stroke.strokeWidth = dp(2.6f)
            stroke.color = Color.WHITE
            stroke.alpha = alpha / 6
            canvas.drawCircle(cx, cy, r, stroke)
            stroke.color = Brand.THERMAL_LIGHT
            stroke.alpha = alpha
            val start = (now % 900) / 900f * 360f
            val sweep = 70f + 50f * sin(now / 300.0).toFloat()
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, start, sweep, false, stroke)
        }

        /** A coloured disc with a ✓ or ✗ that draws itself in. */
        private fun drawResult(canvas: Canvas, cx: Float, cy: Float, ok: Boolean, p: Float, alpha: Int) {
            val pop = DecelerateInterpolator(2f).getInterpolation(min(1f, p * 1.4f))
            val r = dp(11f) * (0.6f + 0.4f * pop)
            dot.color = if (ok) RESULT_GOOD else Brand.CORAL
            dot.alpha = alpha
            canvas.drawCircle(cx, cy, r, dot)
            stroke.color = Color.WHITE
            stroke.alpha = alpha
            stroke.strokeWidth = dp(2.4f)
            val s = dp(4.6f)
            val draw = ((p - 0.25f) / 0.75f).coerceIn(0f, 1f)
            if (draw <= 0f) return
            if (ok) {
                // Two legs of the tick, drawn in order.
                val a1 = min(1f, draw / 0.4f)
                val a2 = ((draw - 0.4f) / 0.6f).coerceIn(0f, 1f)
                val x0 = cx - s; val y0 = cy
                val x1 = cx - s * 0.25f; val y1 = cy + s * 0.75f
                val x2 = cx + s * 1.05f; val y2 = cy - s * 0.8f
                canvas.drawLine(x0, y0, x0 + (x1 - x0) * a1, y0 + (y1 - y0) * a1, stroke)
                if (a2 > 0) canvas.drawLine(x1, y1, x1 + (x2 - x1) * a2, y1 + (y2 - y1) * a2, stroke)
            } else {
                val k = s * 0.85f
                val a1 = min(1f, draw / 0.5f)
                val a2 = ((draw - 0.5f) / 0.5f).coerceIn(0f, 1f)
                canvas.drawLine(cx - k, cy - k, cx - k + 2 * k * a1, cy - k + 2 * k * a1, stroke)
                if (a2 > 0) canvas.drawLine(cx + k, cy - k, cx + k - 2 * k * a2, cy - k + 2 * k * a2, stroke)
            }
        }

        private companion object {
            /** Brand green, a touch brighter so it reads on black. */
            val RESULT_GOOD = Color.rgb(0x2F, 0xC9, 0x84)
        }
    }
}
