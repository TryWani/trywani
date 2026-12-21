package ai.updraft.app.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

/**
 * Wani's look: misty blue-grey surfaces, warm orange "thermal" gradients, ink-navy pills.
 * The mascot is a friendly cursor with eyes, the same one that points at what Wani is about
 * to touch on screen.
 */
object Brand {
    // ---- palette --------------------------------------------------------------------------
    /** App background: cool morning mist. */
    val MIST_BG = Color.rgb(0xD5, 0xE0, 0xE6)
    val MIST_DEEP = Color.rgb(0xC3, 0xD2, 0xDA)
    /** Frosted card on the mist. */
    val FROST = Color.argb(0x9C, 0xFF, 0xFF, 0xFF)
    val FROST_LINE = Color.argb(0xB0, 0xFF, 0xFF, 0xFF)
    /** Text and primary pills. */
    val INK = Color.rgb(0x10, 0x15, 0x1B)
    val INK_SOFT = Color.rgb(0x55, 0x61, 0x6B)
    val INK_FAINT = Color.argb(0x14, 0x10, 0x15, 0x1B)
    /** Floating overlays (they sit on top of any app, so they stay dark). */
    val INK_GLASS = Color.argb(0xF2, 0x12, 0x17, 0x1E)
    val GHOST = Color.argb(0x26, 0xFF, 0xFF, 0xFF)
    val CLOUD = Color.rgb(0xF7, 0xF8, 0xF9)
    val MIST = Color.rgb(0x9A, 0xA4, 0xAD)

    /** The thermal gradient from the app icon. */
    val THERMAL_LIGHT = Color.rgb(0xFF, 0x8A, 0x2A)
    val THERMAL = Color.rgb(0xFF, 0x6A, 0x14)
    val THERMAL_DEEP = Color.rgb(0xFF, 0x55, 0x00)
    /** Softer coral for big washes (hero, recording bar). */
    val CORAL = Color.rgb(0xFF, 0x7E, 0x5A)
    val PEACH = Color.rgb(0xFF, 0xE2, 0xCC)
    val GOOD = Color.rgb(0x1F, 0xA8, 0x6B)

    fun thermalShader(x0: Float, y0: Float, x1: Float, y1: Float) =
        LinearGradient(x0, y0, x1, y1, THERMAL_LIGHT, THERMAL_DEEP, Shader.TileMode.CLAMP)

    // ---- mascot ---------------------------------------------------------------------------
    // From updraft-icon-orange.svg: a cursor (tip at 0,0) with two eyes, ~122 x 188 units.
    private val CURSOR = Path().apply {
        moveTo(0f, 0f); lineTo(0f, 172f); lineTo(40f, 135f); lineTo(64f, 188f)
        lineTo(91f, 176f); lineTo(68f, 124f); lineTo(122f, 124f); close()
    }
    /** Right-hand side of the cursor gets a warm peach shade. */
    private val SHADE_CLIP = Path().apply {
        moveTo(-20f, -47f); lineTo(240f, 564f); lineTo(600f, 564f); lineTo(600f, -47f); close()
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val oval = RectF()

    private fun cursorBody(canvas: Canvas, body: Int, shade: Int?, outline: Int?, outlineWidth: Float) {
        if (outline != null) {
            paint.style = Paint.Style.FILL_AND_STROKE
            paint.color = outline
            paint.strokeWidth = outlineWidth
            canvas.drawPath(CURSOR, paint)
        }
        paint.style = Paint.Style.FILL_AND_STROKE
        paint.strokeWidth = 12f
        paint.color = body
        canvas.drawPath(CURSOR, paint)
        if (shade != null) {
            canvas.save()
            canvas.clipPath(SHADE_CLIP)
            paint.color = shade
            canvas.drawPath(CURSOR, paint)
            canvas.restore()
        }
        paint.style = Paint.Style.FILL
        for ((x, y) in listOf(24.5f to 98.3f, 53.9f to 85.7f)) {
            paint.color = Color.rgb(0x15, 0x14, 0x13)
            oval.set(x - 7.5f, y - 9.5f, x + 7.5f, y + 9.5f)
            canvas.drawOval(oval, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(x + 1f, y - 4.3f, 2.4f, paint)
        }
    }

    /**
     * The mascot as an on-screen pointer: tip exactly at (0,0) of the current canvas, with an ink
     * outline so it stays visible on light and dark apps alike. [size] is its height in px.
     */
    fun drawPointer(canvas: Canvas, size: Float) {
        canvas.save()
        val s = size / 188f
        canvas.scale(s, s)
        canvas.rotate(-8f)
        cursorBody(canvas, Color.WHITE, PEACH, INK, 30f)
        canvas.restore()
    }

    /**
     * The mascot alone (white cursor with eyes, tilted as in the app icon), centred on
     * ([cx], [cy]) and [size] px tall.
     */
    fun drawMascot(canvas: Canvas, cx: Float, cy: Float, size: Float, tilt: Float = 23.07f, outline: Int? = null) {
        canvas.save()
        val s = size / 210f
        canvas.translate(cx, cy)
        canvas.scale(s, s)
        canvas.rotate(tilt)
        canvas.translate(-61f, -94f)
        cursorBody(canvas, Color.WHITE, PEACH, outline, 26f)
        canvas.restore()
    }

    /** The app icon: thermal tile, two rising arcs, the mascot. Centred, [size] px square. */
    fun drawIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, tile: Boolean = true) {
        canvas.save()
        canvas.translate(cx - size / 2, cy - size / 2)
        val s = size / 512f
        canvas.scale(s, s)
        if (tile) {
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(0f, 0f, 307f, 512f, THERMAL_LIGHT, THERMAL_DEEP, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(0f, 0f, 512f, 512f, 116f, 116f, paint)
            paint.shader = null
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 18f
        paint.color = Color.argb(0x73, 0xFF, 0xFF, 0xFF)
        oval.set(256f - 140f, 308f - 140f, 256f + 140f, 308f + 140f)
        canvas.drawArc(oval, 35f, 110f, false, paint)
        paint.color = Color.WHITE
        oval.set(256f - 100f, 308f - 100f, 256f + 100f, 308f + 100f)
        canvas.drawArc(oval, 35f, 110f, false, paint)
        canvas.save()
        canvas.translate(256f, 72f)
        canvas.rotate(23.07f)
        canvas.scale(1.4f, 1.4f)
        cursorBody(canvas, Color.WHITE, PEACH, null, 0f)
        canvas.restore()
        canvas.restore()
    }
}
