package ai.updraft.app.llm

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

/** Google Gemini over plain HTTPS (generateContent). Works with a free AI Studio key. */
class GeminiClient(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    /** "minimal" | "low" | "medium" | "high", or null for the model default. Lower = faster. */
    private val thinkingLevel: String? = "minimal",
) : ModelClient, Transcriber {
    /** Set once the model tells us it doesn't accept our thinking level. */
    @Volatile private var thinkingUnsupported = false

    override val name: String get() = "gemini/$model"

    override fun complete(system: String, user: String): String =
        withThinkingFallback { request(system, JSONArray().put(JSONObject().put("text", user)), it) }

    /** Speech → text. Gemini hears the audio directly, so Hindi, Hinglish and mixed speech all work. */
    override fun transcribe(wav: ByteArray): String {
        val parts = JSONArray()
            .put(JSONObject().put("inlineData", JSONObject()
                .put("mimeType", "audio/wav")
                .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
            .put(JSONObject().put("text", "Transcribe this voice command."))
        val reply = withThinkingFallback { request(TRANSCRIBE_PROMPT, parts, it) }
        return runCatching { JSONObject(reply.substring(reply.indexOf('{'), reply.lastIndexOf('}') + 1)).optString("text") }
            .getOrDefault("").trim()
    }

    private fun withThinkingFallback(call: (String?) -> String): String = try {
        call(if (thinkingUnsupported) null else thinkingLevel)
    } catch (e: ModelException) {
        if (thinkingLevel != null && !thinkingUnsupported && e.message.orEmpty().contains("hinking")) {
            thinkingUnsupported = true
            call(null)
        } else throw e
    }

    private fun request(system: String, userParts: JSONArray, thinking: String?): String {
        val config = JSONObject()
            .put("responseMimeType", "application/json")
            .put("temperature", 0.2)
            .put("maxOutputTokens", 1024)
        if (thinking != null) config.put("thinkingConfig", JSONObject().put("thinkingLevel", thinking))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(
                JSONObject().put("role", "user").put("parts", userParts)
            ))
            .put("generationConfig", config)

        val url = URL("$BASE/models/${URLEncoder.encode(model, "UTF-8")}:generateContent")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text.take(300))
                throw ModelException("Gemini HTTP $code: $msg", retryable = code == 429 || code >= 500)
            }
            val candidate = JSONObject(text).optJSONArray("candidates")?.optJSONObject(0)
                ?: throw ModelException("Gemini returned no answer: ${text.take(300)}")
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            val out = buildString {
                for (i in 0 until parts.length()) {
                    val p = parts.getJSONObject(i)
                    if (!p.optBoolean("thought")) append(p.optString("text"))
                }
            }
            if (out.isBlank()) throw ModelException("Gemini returned an empty answer (${candidate.optString("finishReason")})")
            return out
        } catch (e: SocketTimeoutException) {
            throw ModelException("Gemini timed out", retryable = true)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        /**
         * Google's alias for the newest Flash-Lite. Answers in ~1s; full Flash took 20-60s per step
         * on the free tier (Dec 2026), which is unusable for a live agent. Override in settings.
         */
        const val DEFAULT_MODEL = "gemini-flash-lite-latest"

        private val TRANSCRIBE_PROMPT = """
            You transcribe short voice commands spoken to a phone assistant.
            Reply with JSON only: {"text": "<exactly what was said>"}.
            Keep the speaker's language (Hindi, Hinglish, English...); write Hindi in the script they'd type.
            If there is no clear speech (silence, noise), reply {"text": ""}. Never invent words.
        """.trimIndent()
    }
}
