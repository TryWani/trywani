package ai.updraft.app.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path

/**
 * Updraft's look (docs/brand/brand-board.html): UI is always ink-black and quiet so it never
 * blends into the app underneath; the orange "thermal" shows only where Updraft is pointing,
 * listening or asking.
 */
object Brand {
    val INK = Color.rgb(0x0C, 0x0D, 0x10)
    val INK_GLASS = Color.argb(240, 0x0C, 0x0D, 0x10)
    val CLOUD = Color.rgb(0xF6, 0xF5, 0xF1)
    val THERMAL = Color.rgb(0xFF, 0x6A, 0x3D)
    val MIST = Color.rgb(0x9A, 0x9A, 0xA3)
    /** Quiet secondary button on ink. */
    val GHOST = Color.argb(0x24, 0xFF, 0xFF, 0xFF)

    // Logo A ("Lift"): a pointer that is also a rising arrow, over a warm swoosh. 100x100 units.
    private val ARROW = Path().apply { moveTo(50f, 16f); lineTo(73f, 66f); quadTo(50f, 55f, 27f, 66f); close() }
    private val SWOOSH = Path().apply { moveTo(26f, 82f); quadTo(50f, 70f, 74f, 82f) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }

    /**
     * The mark as an on-screen pointer: tip exactly at (0,0) of the current canvas, with an ink
     * outline so it stays visible on light and dark apps alike.
     */
    fun drawPointer(canvas: Canvas, size: Float) {
        canvas.save()
        // The arrow's tip is at (50,16) in logo units; move it to the origin.
        canvas.scale(size / 100f, size / 100f)
        canvas.translate(-50f, -16f)
        paint.style = Paint.Style.FILL_AND_STROKE
        paint.color = INK
        paint.strokeWidth = 16f
        canvas.drawPath(ARROW, paint)
        paint.color = CLOUD
        paint.strokeWidth = 6f
        canvas.drawPath(ARROW, paint)
        paint.style = Paint.Style.STROKE
        paint.color = INK
        paint.strokeWidth = 15f
        canvas.drawPath(SWOOSH, paint)
        paint.color = THERMAL
        paint.strokeWidth = 8f
        canvas.drawPath(SWOOSH, paint)
        canvas.restore()
    }

    /** Draws the mark centred on ([cx], [cy]), [size] px square. */
    fun drawLogo(canvas: Canvas, cx: Float, cy: Float, size: Float, arrow: Int = CLOUD, swoosh: Int? = THERMAL) {
        canvas.save()
        canvas.translate(cx - size / 2, cy - size / 2)
        canvas.scale(size / 100f, size / 100f)
        paint.color = arrow
        paint.style = Paint.Style.FILL_AND_STROKE
        paint.strokeWidth = 7f
        canvas.drawPath(ARROW, paint)
        if (swoosh != null) {
            paint.color = swoosh
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 8f
            canvas.drawPath(SWOOSH, paint)
        }
        canvas.restore()
    }
}
