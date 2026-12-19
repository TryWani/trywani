package ai.updraft.app

import android.content.Context
import ai.updraft.app.llm.GeminiClient
import ai.updraft.app.llm.ModelClient

/** Local settings. The key stays in app-private storage and is never logged. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("updraft", Context.MODE_PRIVATE)

    var geminiKey: String
        get() = sp.getString("gemini_key", "").orEmpty()
        set(v) = sp.edit().putString("gemini_key", v.trim()).apply()

    var geminiModel: String
        get() = sp.getString("gemini_model", null)?.takeIf { it.isNotBlank() } ?: GeminiClient.DEFAULT_MODEL
        set(v) = sp.edit().putString("gemini_model", v.trim()).apply()

    fun modelClient(): ModelClient? =
        geminiKey.takeIf { it.isNotEmpty() }?.let { GeminiClient(it, geminiModel) }
}
