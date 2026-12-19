package ai.updraft.app.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Floating panel shown while a task runs: a status line, a Stop button, and the
 * Allow / Deny card for risky steps. Touchable, so it sits at the top edge to stay out of
 * the way of bottom navigation. All methods must be called on the main thread.
 */
class ControlPanel(
    private val service: AccessibilityService,
    private val isActive: () -> Boolean,
    private val onStop: () -> Unit,
) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dp = service.resources.displayMetrics.density
    private var root: LinearLayout? = null
    private lateinit var status: TextView
    private lateinit var stop: Button
    private lateinit var confirmRow: LinearLayout
    private lateinit var question: TextView
    private var answer: ((Boolean) -> Unit)? = null

    fun attach() {
        if (root != null) return
        status = TextView(service).apply { setTextColor(Color.WHITE); textSize = 14f }
        stop = pill("Stop", Color.rgb(239, 68, 68)) { onStop() }
        val statusRow = row().apply {
            addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(stop)
        }
        question = TextView(service).apply { setTextColor(Color.WHITE); textSize = 16f; setPadding(0, px(8), 0, px(8)) }
        confirmRow = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(question)
            addView(row().apply {
                addView(pill("Deny", Color.rgb(71, 85, 105)) { reply(false) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(View(service), LinearLayout.LayoutParams(px(10), 1))
                addView(pill("Allow", Color.rgb(34, 197, 94)) { reply(true) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(10), px(10), px(10))
            background = GradientDrawable().apply { cornerRadius = px(20).toFloat(); setColor(Color.argb(235, 15, 23, 42)) }
            addView(statusRow)
            addView(confirmRow)
            visibility = View.GONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP
            horizontalMargin = 0f
            y = px(36)
        }
        val wrapper = LinearLayout(service).apply { setPadding(px(12), 0, px(12), 0); addView(card) }
        wm.addView(wrapper, params)
        root = card
    }

    fun detach() {
        root?.let { card -> runCatching { wm.removeView(card.parent as View) } }
        root = null
        answer?.invoke(false)
        answer = null
    }

    fun show(text: String) {
        val card = root ?: return
        status.text = text
        // Stop only makes sense while something is running.
        stop.visibility = if (isActive()) View.VISIBLE else View.GONE
        card.visibility = View.VISIBLE
    }

    fun hide() {
        root?.visibility = View.GONE
        confirmRow.takeIf { root != null }?.visibility = View.GONE
    }

    /** Shows Allow / Deny. [onAnswer] gets true only from a real tap on Allow. */
    fun ask(text: String, onAnswer: (Boolean) -> Unit) {
        answer?.invoke(false)
        answer = onAnswer
        question.text = text
        confirmRow.visibility = View.VISIBLE
        root?.visibility = View.VISIBLE
    }

    /** Used by the stop button, the debug bridge and teardown. */
    fun reply(allowed: Boolean) {
        val cb = answer ?: return
        answer = null
        confirmRow.visibility = View.GONE
        cb(allowed)
    }

    private fun row() = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun pill(label: String, color: Int, onClick: () -> Unit) = Button(service).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply { cornerRadius = px(18).toFloat(); setColor(color) }
        minHeight = px(40); minimumHeight = px(40)
        setPadding(px(16), 0, px(16), 0)
        setOnClickListener { onClick() }
    }

    private fun px(v: Int) = (v * dp).toInt()
}
