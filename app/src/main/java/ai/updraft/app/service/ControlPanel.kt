package ai.updraft.app.service

import ai.updraft.app.ui.Brand
import ai.updraft.app.ui.IconView
import ai.updraft.app.ui.Ui
import ai.updraft.app.ui.Ui.style
import ai.updraft.app.ui.WaveView
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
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
    private lateinit var wave: WaveView
    private lateinit var stop: Button
    private lateinit var confirmRow: LinearLayout
    private lateinit var question: TextView
    private var answer: ((Boolean) -> Unit)? = null

    fun attach() {
        if (root != null) return
        status = TextView(service).apply { maxLines = 3; setLineSpacing(0f, 1.15f) }.style(15f, 500, Brand.CLOUD)
        wave = WaveView(service, 12, Brand.THERMAL_LIGHT).apply { visibility = View.GONE }
        stop = pill("Stop", Brand.GHOST) { onStop() }
        val statusRow = row().apply {
            addView(IconView(service), LinearLayout.LayoutParams(px(34), px(34)).apply { marginEnd = px(12) })
            addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(wave, LinearLayout.LayoutParams(px(44), px(18)).apply { marginStart = px(8) })
            addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(38)).apply { marginStart = px(8) })
        }
        question = TextView(service).apply { setPadding(0, px(14), 0, px(12)); setLineSpacing(0f, 1.2f) }.style(16f, 600, Brand.CLOUD)
        confirmRow = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(question)
            addView(row().apply {
                addView(pill("Not now", Brand.GHOST) { reply(false) }, LinearLayout.LayoutParams(0, px(46), 1f))
                addView(View(service), LinearLayout.LayoutParams(px(10), 1))
                addView(pill("Allow", Brand.THERMAL) { android.util.Log.i("Updraft", "confirm: Allow tapped on screen"); reply(true) }.apply {
                    filterTouchesWhenObscured = true
                    // Reject synthetic accessibility clicks so another service can't approve for the user.
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                            if (action == AccessibilityNodeInfo.ACTION_CLICK || action == AccessibilityNodeInfo.ACTION_LONG_CLICK) return false
                            return super.performAccessibilityAction(host, action, args)
                        }
                    }
                }, LinearLayout.LayoutParams(0, px(46), 1f))
            })
        }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            filterTouchesWhenObscured = true
            setPadding(px(12), px(12), px(12), px(12))
            background = GradientDrawable().apply {
                cornerRadius = px(26).toFloat(); setColor(Brand.INK_GLASS)
                setStroke(px(1), Color.argb(0x1F, 0xFF, 0xFF, 0xFF))
            }
            elevation = px(8).toFloat()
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
        // Room for the card's shadow; capped width so it stays a card on tablets and in landscape.
        val maxWidth = px(560)
        val wrapper = object : LinearLayout(service) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val side = ((MeasureSpec.getSize(widthMeasureSpec) - maxWidth) / 2).coerceAtLeast(0) + px(12)
                setPadding(side, px(4), side, px(12))
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply { addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)) }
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
        // Live voice: show the bars while listening or while the words come in.
        wave.visibility = if (text.startsWith("Listening") || text.startsWith("“")) View.VISIBLE else View.GONE
        // Stop only makes sense while something is running.
        stop.visibility = if (isActive()) View.VISIBLE else View.GONE
        card.visibility = View.VISIBLE
    }

    /** Temporarily hide everything (e.g. for a screenshot) without losing state. */
    fun setHidden(hidden: Boolean) {
        val v = root?.parent as? View ?: return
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
        style(15f, 600, Color.WHITE)
        val shape = if (color == Brand.THERMAL) Ui.gradient(px(23).toFloat(), Brand.THERMAL_LIGHT, Brand.THERMAL_DEEP)
            else GradientDrawable().apply { cornerRadius = px(23).toFloat(); setColor(color) }
        background = Ui.pressable(shape)
        stateListAnimator = null
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(px(18), 0, px(18), 0)
        setOnClickListener { onClick() }
    }

    private fun px(v: Int) = (v * dp).toInt()
}
