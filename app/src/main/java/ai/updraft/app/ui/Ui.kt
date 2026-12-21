package ai.updraft.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.sin

/** Small building blocks shared by the app screen and the floating overlays. */
object Ui {
    fun dp(context: Context, v: Float): Float = v * context.resources.displayMetrics.density
    fun px(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    fun font(weight: Int): Typeface = Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), weight, false)

    fun rounded(color: Int, radius: Float, stroke: Int? = null, strokeWidth: Int = 0) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(color)
        if (stroke != null) setStroke(strokeWidth, stroke)
    }

    fun gradient(radius: Float, vararg colors: Int, orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR) =
        GradientDrawable(orientation, colors).apply { cornerRadius = radius }

    /** [base] with a press ripple clipped to it. */
    fun pressable(base: Drawable, rippleColor: Int = Color.argb(0x33, 0xFF, 0xFF, 0xFF)) =
        RippleDrawable(ColorStateList.valueOf(rippleColor), base, null)

    fun TextView.style(sizeSp: Float, weight: Int, color: Int, tracking: Float = 0f): TextView {
        textSize = sizeSp
        typeface = font(weight)
        setTextColor(color)
        letterSpacing = tracking
        includeFontPadding = false
        return this
    }
}

/**
 * The screen backdrop from the brand sample: cool mist with warm, blurred thermal glows in the
 * corners, like sunlight coming through morning haze.
 */
class GlowBackground : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        canvas.drawColor(Brand.MIST_BG)
        glow(canvas, -0.08f * w, -0.02f * h, 0.75f * maxOf(w, h * 0.6f), 0xD0)
        glow(canvas, 1.05f * w, 1.0f * h, 0.65f * maxOf(w, h * 0.6f), 0xB0)
    }

    private fun glow(canvas: Canvas, x: Float, y: Float, r: Float, alpha: Int) {
        paint.shader = RadialGradient(
            x, y, r,
            intArrayOf(Color.argb(alpha, 0xFF, 0x5E, 0x1A), Color.argb(alpha / 3, 0xFF, 0x8A, 0x5A), Color.argb(0, 0xFF, 0x8A, 0x5A)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(x, y, r, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.OPAQUE
}

/** The app icon (thermal tile + mascot), with a soft drop shadow. Gently floats when [floating]. */
class IconView(context: Context, private val floating: Boolean = false, private val tile: Boolean = true) : View(context) {
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(0x55, 0xC2, 0x40, 0x00)
        maskFilter = android.graphics.BlurMaskFilter(Ui.dp(context, 14f), android.graphics.BlurMaskFilter.Blur.NORMAL)
    }
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 3600; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (tile && w >= Ui.px(context, 72)) setLayerType(LAYER_TYPE_SOFTWARE, null)
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (floating) anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height) * if (tile) 0.82f else 1f
        val bob = if (floating) sin(t * 2 * PI).toFloat() * Ui.dp(context, 3f) else 0f
        val cx = width / 2f
        val cy = height / 2f + bob
        // Blurred shadow only where there's room for it (it would be clipped into a box on small icons).
        if (tile && width >= Ui.px(context, 72)) {
            val s = size * 0.86f
            canvas.drawRoundRect(cx - s / 2, cy - s / 2 + size * 0.1f, cx + s / 2, cy + s / 2 + size * 0.1f, s * 0.23f, s * 0.23f, shadow)
        }
        Brand.drawIcon(canvas, cx, cy, size, tile)
    }
}

/** Live-audio bars like the sample's recording pill. Idle = a slow breathing wave. */
class WaveView(context: Context, private val bars: Int = 22, var color: Int = Color.WHITE) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2400; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
        addUpdateListener { t = it.animatedValue as Float; invalidate() }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val gap = width.toFloat() / bars
        paint.strokeWidth = gap * 0.42f
        paint.color = color
        val mid = height / 2f
        for (i in 0 until bars) {
            val phase = t * 2 * PI + i * 0.55
            val shape = 0.25f + 0.75f * ((sin(phase) + 1) / 2).toFloat() * (0.4f + 0.6f * sin(i * 1.7).toFloat().let { it * it })
            val h = (height * 0.5f * shape).coerceAtLeast(paint.strokeWidth / 2)
            val x = gap * (i + 0.5f)
            canvas.drawLine(x, mid - h, x, mid + h, paint)
        }
    }
}

/** A small round status light. */
class DotView(context: Context, var color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        paint.color = color
        canvas.drawCircle(width / 2f, height / 2f, minOf(width, height) / 2f, paint)
    }
}
