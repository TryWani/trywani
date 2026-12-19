package ai.updraft.app.llm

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
) : ModelClient {
    /** Set once the model tells us it doesn't accept our thinking level. */
    @Volatile private var thinkingUnsupported = false

    override val name: String get() = "gemini/$model"

    override fun complete(system: String, user: String): String = try {
        request(system, user, if (thinkingUnsupported) null else thinkingLevel)
    } catch (e: ModelException) {
        if (thinkingLevel != null && !thinkingUnsupported && e.message.orEmpty().contains("hinking")) {
            thinkingUnsupported = true
            request(system, user, null)
        } else throw e
    }

    private fun request(system: String, user: String, thinking: String?): String {
        val config = JSONObject()
            .put("responseMimeType", "application/json")
            .put("temperature", 0.2)
            .put("maxOutputTokens", 1024)
        if (thinking != null) config.put("thinkingConfig", JSONObject().put("thinkingLevel", thinking))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(
                JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))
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
    }
}
