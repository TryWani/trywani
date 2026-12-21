package ai.updraft.app

import ai.updraft.app.service.UpdraftService
import ai.updraft.app.ui.Brand
import ai.updraft.app.ui.DotView
import ai.updraft.app.ui.GlowBackground
import ai.updraft.app.ui.IconView
import ai.updraft.app.ui.Ui
import ai.updraft.app.ui.Ui.style
import ai.updraft.app.ui.WaveView
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Home screen: talk (or type) to Wani, finish setup, and see what it last did.
 * One column on phones; two columns (hero | controls) from 720dp wide (landscape, tablets).
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs

    private lateinit var statusDot: DotView
    private lateinit var statusText: TextView
    private lateinit var setupCard: LinearLayout
    private lateinit var setupProgress: TextView
    private lateinit var setupRows: LinearLayout
    private lateinit var resultCard: LinearLayout
    private lateinit var resultDot: DotView
    private lateinit var resultTitle: TextView
    private lateinit var resultText: TextView
    private lateinit var resultMeta: TextView
    private lateinit var goal: EditText
    private lateinit var keyState: TextView
    private lateinit var keyBody: LinearLayout
    private lateinit var keyChevron: TextView

    private fun px(v: Int) = Ui.px(this, v)
    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val wide = resources.configuration.screenWidthDp >= 720
        val gutter = px(if (wide) 28 else 18)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gutter, px(12), gutter, px(28))
        }
        content.addView(topBar(), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(18) })

        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        controls.addView(setupCard())
        controls.addView(typeCard())
        controls.addView(suggestions())
        controls.addView(resultCard())
        controls.addView(keyCard())
        controls.addView(footer())

        if (wide) {
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(hero(), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(20) })
                addView(controls, LinearLayout.LayoutParams(0, -2, 1f))
            })
        } else {
            content.addView(hero())
            content.addView(controls)
        }

        // Keep lines readable on big screens: cap the width and centre it.
        val maxWidth = px(if (wide) 1080 else 560)
        val frame = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec)
                val side = ((w - maxWidth) / 2).coerceAtLeast(0)
                content.setPadding(gutter + side, content.paddingTop, gutter + side, content.paddingBottom)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        frame.addView(content, FrameLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(frame)
        }
        // Content scrolls under the status bar; a mist fade keeps the clock and icons readable.
        val scrim = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(0xF2, 0xD5, 0xE0, 0xE6), Color.argb(0xC0, 0xD5, 0xE0, 0xE6), Color.argb(0, 0xD5, 0xE0, 0xE6)))
        }
        val root = FrameLayout(this).apply {
            background = GlowBackground()
            addView(scroll)
            addView(scrim, FrameLayout.LayoutParams(-1, 0, Gravity.TOP))
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            scroll.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            scroll.clipToPadding = false
            scrim.layoutParams = scrim.layoutParams.apply { height = bars.top + px(14) }
            insets
        }
        setContentView(root)
        edgeToEdge() // needs the decor view setContentView just made
    }

    private fun edgeToEdge() {
        window.setDecorFitsSystemWindows(false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(light, light)
    }

    // ---- sections ---------------------------------------------------------------------------

    private fun topBar() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(IconView(context), LinearLayout.LayoutParams(px(38), px(38)))
        addView(TextView(context).apply { text = "wani" }.style(22f, 800, Brand.INK, -0.03f),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = px(8) })
        statusDot = DotView(context, Brand.MIST)
        statusText = TextView(context).style(13f, 600, Brand.INK)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(Brand.FROST, dp(20f), Brand.FROST_LINE, px(1))
            setPadding(px(12), px(7), px(14), px(7))
            addView(statusDot, LinearLayout.LayoutParams(px(8), px(8)).apply { marginEnd = px(7) })
            addView(statusText)
        })
    }

    /** The big "talk" card, after the sample's recording screen: thermal wash, mascot, live pill. */
    private fun hero(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(0xF0, 0xFF, 0x7E, 0x5A), Color.argb(0x8C, 0xFF, 0xA0, 0x80), Color.argb(0x66, 0xFF, 0xFF, 0xFF)))
                .apply { cornerRadius = dp(32f); setStroke(px(1), Brand.FROST_LINE) }
            setPadding(px(22), px(30), px(22), px(22))
        }
        // Mascot with the "listening" pill tucked under it.
        val stage = FrameLayout(this)
        stage.addView(IconView(this, floating = true), FrameLayout.LayoutParams(px(132), px(132), Gravity.CENTER_HORIZONTAL or Gravity.TOP))
        stage.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(Brand.INK, dp(18f))
            elevation = dp(6f)
            setPadding(px(12), px(8), px(14), px(8))
            addView(DotView(context, Brand.THERMAL), LinearLayout.LayoutParams(px(7), px(7)).apply { marginEnd = px(7) })
            addView(TextView(context).apply { text = "“Hey Wani”" }.style(12.5f, 600, Color.WHITE),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = px(10) })
            addView(WaveView(context, 14, Brand.THERMAL_LIGHT), LinearLayout.LayoutParams(px(52), px(16)))
        }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = px(124) })
        card.addView(stage, LinearLayout.LayoutParams(-1, px(166)))

        card.addView(TextView(this).apply {
            text = "Say it.\nWani does it."
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.05f)
        }.style(30f, 800, Brand.INK, -0.03f), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(18) })
        card.addView(TextView(this).apply {
            text = "Talk to your phone like you'd ask a friend. Wani reads the screen and taps, types and scrolls for you."
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.25f)
        }.style(15f, 400, Brand.INK_SOFT), LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10); bottomMargin = px(22) })

        card.addView(pill("Tap to talk", Brand.INK, Color.WHITE, mic = true) { talk() }, LinearLayout.LayoutParams(-1, px(58)))
        card.addView(TextView(this).apply {
            text = "or just say “Hey Wani” from anywhere"
            gravity = Gravity.CENTER
        }.style(13f, 500, Brand.INK_SOFT), LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(12) })
        return card.withMargin(bottom = 14)
    }

    private fun setupCard(): View {
        setupProgress = TextView(this).style(13f, 600, Brand.THERMAL_DEEP)
        setupRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setupCard = card().apply {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { text = "Get set up" }.style(18f, 700, Brand.INK, -0.01f), LinearLayout.LayoutParams(0, -2, 1f))
                addView(setupProgress)
            })
            addView(setupRows, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })
        }
        return setupCard
    }

    private fun typeCard(): View {
        goal = EditText(this).apply {
            hint = "Type a command…"
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = null
            setHintTextColor(Brand.INK_SOFT)
            setPadding(px(18), 0, px(8), 0)
            style(16f, 500, Brand.INK)
            setOnEditorActionListener { _, id, _ -> (id == EditorInfo.IME_ACTION_GO).also { if (it) send() } }
        }
        val send = SendButton(this).apply {
            contentDescription = "Send"
            setOnClickListener { send() }
        }
        val field = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(Color.WHITE, dp(30f), Brand.FROST_LINE, px(1))
            elevation = dp(1f)
            setPadding(0, px(6), px(6), px(6))
            addView(goal, LinearLayout.LayoutParams(0, px(48), 1f))
            addView(send, LinearLayout.LayoutParams(px(48), px(48)))
        }
        return field.withMargin(bottom = 18)
    }

    private fun suggestions(): View {
        val flow = FlowLayout(this, px(8))
        for (s in SUGGESTIONS) {
            flow.addView(TextView(this).apply {
                text = s
                background = Ui.pressable(Ui.rounded(Brand.FROST, dp(18f), Brand.FROST_LINE, px(1)), Brand.INK_FAINT)
                setPadding(px(14), px(9), px(14), px(9))
                setOnClickListener { runCommand(s) }
            }.style(14f, 500, Brand.INK))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("Try saying"))
            addView(flow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
        }.withMargin(bottom = 18)
    }

    private fun resultCard(): View {
        resultDot = DotView(this, Brand.GOOD)
        resultTitle = TextView(this).style(13f, 600, Brand.INK_SOFT)
        resultText = TextView(this).apply { setLineSpacing(0f, 1.2f); setTextIsSelectable(true) }.style(17f, 600, Brand.INK, -0.01f)
        resultMeta = TextView(this).style(13f, 500, Brand.INK_SOFT)
        resultCard = card().apply {
            visibility = View.GONE
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(resultDot, LinearLayout.LayoutParams(px(8), px(8)).apply { marginEnd = px(8) })
                addView(resultTitle)
            })
            addView(resultText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })
            addView(resultMeta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })
        }
        return resultCard
    }

    private fun keyCard(): View {
        keyState = TextView(this).style(13f, 500, Brand.INK_SOFT)
        keyChevron = TextView(this).apply { text = "›" }.style(24f, 400, Brand.INK_SOFT)
        val key = field("Gemini API key", prefs.geminiKey, secret = true)
        val model = field("Model", prefs.geminiModel)
        keyBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(TextView(context).apply {
                text = "Used to plan taps on screen for bigger tasks. Your voice never leaves the phone. Get a free key at aistudio.google.com."
                setLineSpacing(0f, 1.2f)
            }.style(13f, 400, Brand.INK_SOFT), LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(12) })
            addView(key, LinearLayout.LayoutParams(-1, px(50)).apply { topMargin = px(12) })
            addView(model, LinearLayout.LayoutParams(-1, px(50)).apply { topMargin = px(8) })
            addView(pill("Save", Brand.INK, Color.WHITE) {
                prefs.geminiKey = key.text.toString().trim()
                prefs.geminiModel = model.text.toString().trim().ifEmpty { prefs.geminiModel }
                hideKeyboard(key)
                toggleKey(false)
                refresh()
                Toast.makeText(this@MainActivity, "Saved", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(-1, px(50)).apply { topMargin = px(12) })
        }
        return card().apply {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                setOnClickListener { toggleKey(keyBody.visibility != View.VISIBLE) }
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(context).apply { text = "AI model" }.style(16f, 700, Brand.INK))
                    addView(keyState, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(3) })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(keyChevron)
            })
            addView(keyBody)
        }
    }

    private fun footer() = TextView(this).apply {
        text = "Speech is understood on this phone. Wani asks before sending, paying or deleting, and Volume Down stops it at any time."
        gravity = Gravity.CENTER
        setLineSpacing(0f, 1.25f)
        setPadding(px(12), px(6), px(12), 0)
    }.style(12.5f, 400, Brand.INK_SOFT)

    // ---- state ------------------------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        else UpdraftService.instance?.startHandsFree(listenNow = false)
        refresh()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Mic just allowed: turn on "Hey Wani" right away.
        UpdraftService.instance?.startHandsFree(listenNow = false)
        UpdraftService.instance?.refreshSpeechHints()
        refresh()
    }

    private val serviceOn get() = UpdraftService.instance != null
    private val micOn get() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private val keyOn get() = prefs.geminiKey.isNotBlank()
    private val contactsOn get() = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private fun refresh() {
        val steps = listOf(
            Step("Turn on Wani", "Lets it see the screen and tap for you", serviceOn, "Turn on") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            Step("Allow the microphone", "So it can hear “Hey Wani”", micOn, "Allow") {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            },
            Step("Add an AI key", "Free from Google AI Studio", keyOn, "Add") { toggleKey(true) },
            Step("Learn your contacts' names", "So “call Amit Rai” comes out right. Names stay on your phone.", contactsOn, "Allow") {
                requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 2)
            },
        )
        val done = steps.count { it.done }
        setupCard.visibility = if (done == steps.size) View.GONE else View.VISIBLE
        setupProgress.text = "$done of ${steps.size}"
        setupRows.removeAllViews()
        steps.forEachIndexed { i, s -> setupRows.addView(setupRow(i + 1, s)) }

        val ready = serviceOn && micOn
        statusDot.color = if (ready) Brand.GOOD else Brand.THERMAL
        statusText.text = when {
            !serviceOn -> "Off"
            !micOn -> "Mic off"
            else -> "Listening"
        }
        statusDot.invalidate()
        keyState.text = if (keyOn) "Gemini · ${prefs.geminiModel} · connected" else "Not connected — tap to add a key"
        keyState.setTextColor(if (keyOn) Brand.INK_SOFT else Brand.THERMAL_DEEP)
    }

    private class Step(val title: String, val detail: String, val done: Boolean, val action: String, val onClick: () -> Unit)

    private fun setupRow(n: Int, s: Step) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, px(12), 0, 0)
        addView(TextView(context).apply {
            text = if (s.done) "✓" else "$n"
            gravity = Gravity.CENTER
            background = if (s.done) Ui.rounded(Brand.GOOD, dp(16f)) else Ui.rounded(Color.TRANSPARENT, dp(16f), Brand.INK_SOFT, px(1))
        }.style(13f, 700, if (s.done) Color.WHITE else Brand.INK), LinearLayout.LayoutParams(px(30), px(30)).apply { marginEnd = px(12) })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = s.title }.style(15f, 600, if (s.done) Brand.INK_SOFT else Brand.INK))
            addView(TextView(context).apply { text = s.detail }.style(12.5f, 400, Brand.INK_SOFT), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(3) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (!s.done) addView(pill(s.action, Brand.INK, Color.WHITE, small = true) { s.onClick() }, LinearLayout.LayoutParams(-2, px(36)))
    }

    private fun toggleKey(open: Boolean) {
        keyBody.visibility = if (open) View.VISIBLE else View.GONE
        keyChevron.animate().rotation(if (open) 90f else 0f).setDuration(160).start()
    }

    // ---- actions ----------------------------------------------------------------------------

    private fun talk() {
        val svc = UpdraftService.instance ?: run {
            Toast.makeText(this, "Turn on Wani first", Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); return
        }
        if (!micOn) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return }
        // Step aside so Wani acts on the phone, not on this screen; the bubble shows it's listening.
        moveTaskToBack(true)
        svc.startHandsFree(listenNow = true)
    }

    private fun send() {
        val text = goal.text.toString().trim()
        if (text.isEmpty()) return
        hideKeyboard(goal)
        goal.text.clear()
        runCommand(text)
    }

    private fun runCommand(text: String) {
        val svc = UpdraftService.instance ?: run {
            Toast.makeText(this, "Turn on Wani first", Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); return
        }
        showResult("Working on it", text, "Press Volume Down or Stop to cancel", Brand.THERMAL)
        // Leave the app so Wani works on the phone, not on this screen.
        moveTaskToBack(true)
        svc.runTask(text) { r ->
            runOnUiThread {
                showResult(if (r.ok) "Done" else "Didn't finish", r.message, "“$text” · ${r.steps} step${if (r.steps == 1) "" else "s"}",
                    if (r.ok) Brand.GOOD else Brand.THERMAL_DEEP)
            }
        }
    }

    private fun showResult(title: String, text: String, meta: String, dot: Int) {
        resultCard.visibility = View.VISIBLE
        resultTitle.text = title
        resultText.text = text
        resultMeta.text = meta
        resultDot.color = dot
        resultDot.invalidate()
    }

    private fun hideKeyboard(v: View) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
        v.clearFocus()
    }

    // ---- pieces -----------------------------------------------------------------------------

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.rounded(Brand.FROST, dp(26f), Brand.FROST_LINE, px(1))
        setPadding(px(20), px(18), px(20), px(20))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(14) }
    }

    private fun label(text: String) = TextView(this).apply { this.text = text.uppercase() }.style(12f, 700, Brand.INK_SOFT, 0.08f)

    private fun field(hint: String, value: String, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint
        setText(value)
        setSingleLine()
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        background = Ui.rounded(Color.WHITE, dp(16f), Brand.INK_FAINT, px(1))
        setPadding(px(16), 0, px(16), 0)
        setHintTextColor(Brand.INK_SOFT)
        style(15f, 500, Brand.INK)
    }

    private fun pill(text: String, bg: Int, fg: Int, small: Boolean = false, mic: Boolean = false, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = Ui.pressable(Ui.rounded(bg, dp(30f)))
            setPadding(px(if (small) 16 else 20), 0, px(if (small) 16 else 20), 0)
            isClickable = true
            isFocusable = true
            contentDescription = text
            setOnClickListener { onClick() }
        }
        if (mic) row.addView(MicGlyph(this), LinearLayout.LayoutParams(px(30), px(30)).apply { marginEnd = px(10) })
        row.addView(TextView(this).apply { this.text = text }.style(if (small) 14f else 16f, 600, fg))
        return row
    }

    private fun View.withMargin(bottom: Int) = apply {
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(bottom) }
    }

    /** Thermal circle with a white mic: the "talk" glyph. */
    private class MicGlyph(context: Context) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val c = w / 2
            p.style = Paint.Style.FILL
            p.shader = Brand.thermalShader(0f, 0f, w, w)
            canvas.drawCircle(c, c, c, p)
            p.shader = null
            p.color = Color.WHITE
            val u = w / 30f
            canvas.drawRoundRect(RectF(c - 3.6f * u, c - 8.5f * u, c + 3.6f * u, c + 2.5f * u), 3.6f * u, 3.6f * u, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.8f * u
            canvas.drawArc(RectF(c - 6.5f * u, c - 5f * u, c + 6.5f * u, c + 5.5f * u), 0f, 180f, false, p)
            canvas.drawLine(c, c + 5.5f * u, c, c + 8.5f * u, p)
        }
    }

    /** Round ink button with a thermal up-arrow. */
    private class SendButton(context: Context) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        init { isClickable = true; isFocusable = true; background = Ui.pressable(Ui.rounded(Brand.INK, 999f)) }
        override fun onDraw(canvas: Canvas) {
            val c = width / 2f; val u = width / 48f
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2.6f * u
            p.color = Brand.THERMAL_LIGHT
            canvas.drawLine(c, c + 8 * u, c, c - 8 * u, p)
            canvas.drawLine(c - 7 * u, c - 1 * u, c, c - 8 * u, p)
            canvas.drawLine(c + 7 * u, c - 1 * u, c, c - 8 * u, p)
        }
    }

    /** Wraps children onto new lines (suggestion chips). */
    private class FlowLayout(context: Context, private val gap: Int) : ViewGroup(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec)
            var x = 0; var y = 0; var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                c.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
                if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
                x += c.measuredWidth + gap
                rowH = maxOf(rowH, c.measuredHeight)
            }
            setMeasuredDimension(maxW, y + rowH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = r - l
            var x = 0; var y = 0; var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (x > 0 && x + c.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
                c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
                x += c.measuredWidth + gap
                rowH = maxOf(rowH, c.measuredHeight)
            }
        }
    }

    companion object {
        private val SUGGESTIONS = listOf(
            "Open YouTube", "Turn on dark mode", "Set a timer for 5 minutes",
            "How much storage is used?", "Turn on the flashlight", "Search the web for weather",
        )
    }
}
