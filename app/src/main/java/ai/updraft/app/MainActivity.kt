package ai.updraft.app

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

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            addView(TextView(context).apply { text = "Updraft"; textSize = 28f; setTypeface(typeface, Typeface.BOLD) })
            addView(status)
            addView(enable)
            addView(key)
            addView(model)
            addView(save)
            addView(goal)
            addView(ask)
            addView(output)
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        status.text = if (UpdraftService.instance != null) "● Service is on" else "○ Service is off — turn on Updraft in accessibility settings"
    }
}
