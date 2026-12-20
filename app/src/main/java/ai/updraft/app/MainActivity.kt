package ai.updraft.app

import ai.updraft.app.ui.Brand
import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import ai.updraft.app.service.UpdraftService

/**
 * Temporary control panel: enable the service, set the model key, and give tasks by text.
 * The voice UI replaces this in step 3.
 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val pad = (16 * resources.displayMetrics.density).toInt()

        status = TextView(this).apply { textSize = 16f }
        val enable = Button(this).apply {
            text = "Open accessibility settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        val key = EditText(this).apply {
            hint = "Gemini API key (aistudio.google.com)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.geminiKey)
            setSingleLine()
        }
        val model = EditText(this).apply {
            hint = "Model"
            setText(prefs.geminiModel)
            setSingleLine()
        }
        val save = Button(this).apply {
            text = "Save"
            setOnClickListener {
                prefs.geminiKey = key.text.toString()
                prefs.geminiModel = model.text.toString()
                output.text = "Saved."
            }
        }

        val goal = EditText(this).apply {
            hint = "Ask Updraft… e.g. turn on dark mode"
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        val ask = Button(this).apply { text = "Go" }
        output = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }

        fun go() {
            val text = goal.text.toString().trim()
            if (text.isEmpty()) return
            val svc = UpdraftService.instance ?: run { output.text = "Turn on Updraft in accessibility settings first."; return }
            output.text = "Working… (press Volume Down or Stop to cancel)"
            // Leave the app so Updraft works on the phone, not on this screen.
            moveTaskToBack(true)
            svc.runTask(text) { r -> runOnUiThread { output.text = (if (r.ok) "✓ " else "✗ ") + r.message + "\n(${r.steps} steps)" } }
        }
        ask.setOnClickListener { go() }
        goal.setOnEditorActionListener { _, id, _ -> (id == EditorInfo.IME_ACTION_GO).also { if (it) go() } }

        // Brand: ink surface, cloud text, thermal only on the main action.
        status.setTextColor(Brand.MIST)
        output.setTextColor(Brand.CLOUD)
        for (f in listOf(key, model, goal)) { f.setTextColor(Brand.CLOUD); f.setHintTextColor(Brand.MIST) }
        for (b in listOf(enable, save)) styleButton(b, Brand.GHOST)
        styleButton(ask, Brand.THERMAL)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(LogoView(context), LinearLayout.LayoutParams(pad * 3, pad * 3))
            addView(TextView(context).apply {
                text = "updraft"; textSize = 30f; letterSpacing = -0.02f
                setTextColor(Brand.CLOUD); setTypeface(typeface, Typeface.BOLD)
                setPadding(pad / 2, 0, 0, 0)
            })
            setPadding(0, 0, 0, pad)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            addView(header)
            addView(status)
            addView(enable)
            addView(key)
            addView(model)
            addView(save)
            addView(goal)
            addView(ask)
            addView(output)
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(Brand.INK); addView(column) })
        window.statusBarColor = Brand.INK
        window.navigationBarColor = Brand.INK
    }

    private fun styleButton(b: Button, color: Int) {
        val r = 14 * resources.displayMetrics.density
        b.background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = r; setColor(color) }
        b.setTextColor(if (color == Brand.THERMAL) android.graphics.Color.WHITE else Brand.CLOUD)
        b.isAllCaps = false
        b.stateListAnimator = null
        b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
    }

    private class LogoView(context: android.content.Context) : android.view.View(context) {
        override fun onDraw(canvas: android.graphics.Canvas) {
            Brand.drawLogo(canvas, width / 2f, height / 2f, minOf(width, height).toFloat())
        }
    }

    override fun onResume() {
        super.onResume()
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        else UpdraftService.instance?.startHandsFree(listenNow = false)
        status.text = if (UpdraftService.instance != null) "● Service is on" else "○ Service is off — turn on Updraft in accessibility settings"
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Mic just allowed: turn on "Hey Updraft" right away.
        UpdraftService.instance?.startHandsFree(listenNow = false)
    }
}
