package ai.updraft.app

import android.content.Context
import ai.updraft.app.llm.GeminiClient

/** Local settings. The key stays in app-private storage and is never logged. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("updraft", Context.MODE_PRIVATE)

    var geminiKey: String
        get() = sp.getString("gemini_key", "").orEmpty()
        set(v) = sp.edit().putString("gemini_key", v.trim()).apply()

    var geminiModel: String
        get() = sp.getString("gemini_model", null)?.takeIf { it.isNotBlank() } ?: GeminiClient.DEFAULT_MODEL
        set(v) = sp.edit().putString("gemini_model", v.trim()).apply()

    /** Strong model for the task plan and rescue steps; "off" turns both off. */
    var plannerModel: String
        get() = sp.getString("planner_model", null)?.takeIf { it.isNotBlank() } ?: GeminiClient.DEFAULT_STRONG_MODEL
        set(v) = sp.edit().putString("planner_model", v.trim()).apply()

    /** The user turned the always-on mic off (notification / tile). Survives restarts. */
    var micMuted: Boolean
        get() = sp.getBoolean("mic_muted", false)
        set(v) = sp.edit().putBoolean("mic_muted", v).apply()

    /** Conversation mode: voice goes to Gemini Live (natural spoken replies, Hindi/English). */
    var liveVoice: Boolean
        get() = sp.getBoolean("live_voice", true)
        set(v) = sp.edit().putBoolean("live_voice", v).apply()

    fun modelClient(): GeminiClient? =
        geminiKey.takeIf { it.isNotEmpty() }?.let { GeminiClient(it, geminiModel, strongModel = plannerModel) }
}
