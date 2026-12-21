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
    /** The stronger model for planning and rescue steps (see [strong]); null = none. */
    private val strongModel: String? = null,
) : ModelClient, Transcriber {
    /** Set once the model tells us it doesn't accept our thinking level. */
    @Volatile private var thinkingUnsupported = false

    override val name: String get() = "gemini/$model"

    /**
     * Client for the strong model: plans tasks and rescues steps where the fast one is lost.
     * Thinking helps here and costs well under a second on Flash-Lite. On a 429 it falls back
     * to the fast models like every request, so a rate limit never makes a rescue fail.
     */
    fun strong(): GeminiClient? = strongModel?.takeIf { it.isNotBlank() && it != "off" }
        ?.let { GeminiClient(apiKey, it, thinkingLevel = "medium") }

    override fun complete(system: String, user: String, imageJpeg: ByteArray?, audioWav: ByteArray?): String {
        val parts = JSONArray()
        if (audioWav != null) {
            parts.put(JSONObject().put("inlineData", JSONObject()
                .put("mimeType", "audio/wav")
                .put("data", Base64.encodeToString(audioWav, Base64.NO_WRAP))))
        }
        if (imageJpeg != null) {
            parts.put(JSONObject().put("inlineData", JSONObject()
                .put("mimeType", "image/jpeg")
                .put("data", Base64.encodeToString(imageJpeg, Base64.NO_WRAP))))
        }
        parts.put(JSONObject().put("text", user))
        return withThinkingFallback { request(system, parts, it) }
    }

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

    /**
     * Second opinion on a voice command the on-device model got wrong (Hindi, accent, names).
     * [guess]: the on-device transcript, as a hint. Returns what was said, and whether it was
     * said *to the assistant* (not background talk). One short call, no thinking: ~1 s.
     */
    fun hear(wav: ByteArray, guess: String): Heard {
        val parts = JSONArray()
            .put(JSONObject().put("inlineData", JSONObject()
                .put("mimeType", "audio/wav")
                .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
            .put(JSONObject().put("text", if (guess.isBlank()) "Transcribe this." else "Transcribe this. (A weak on-device recognizer guessed: \"$guess\" - often wrong.)"))
        val reply = withThinkingFallback { request(HEAR_PROMPT, parts, it) }
        val json = runCatching { JSONObject(reply.substring(reply.indexOf('{'), reply.lastIndexOf('}') + 1)) }.getOrNull()
            ?: return Heard("", false)
        return Heard(json.optString("text").trim(), json.optBoolean("for_assistant", true))
    }

    data class Heard(val text: String, val forAssistant: Boolean)

    private fun withThinkingFallback(call: (String?) -> String): String = try {
        call(if (thinkingUnsupported) null else thinkingLevel)
    } catch (e: ModelException) {
        if (thinkingLevel != null && !thinkingUnsupported && e.message.orEmpty().contains("hinking")) {
            thinkingUnsupported = true
            call(null)
        } else throw e
    }

    /**
     * Rate limits are per model, so on a 429 we park that model for the time the server asks
     * and move to the next similar model. Only when all of them are parked do we give up and
     * let the caller wait (with [ModelException.retryAfterMs]).
     */
    private fun request(system: String, userParts: JSONArray, thinking: String?): String {
        val kind = latencyKey(userParts, thinking)
        // A call past ~1.6x its usual *fast* time is stuck in a queue (same request: 1 s or 11 s on
        // the free tier), not thinking: ask again early. [typicalMs] tracks the fast calls, so slow
        // ones can't push the hedge out (they had: 4 s waits before re-asking a 1 s call).
        val hedgeAfter = ((typicalMs[kind] ?: 1200L) * 16 / 10).coerceIn(1400L, 3500L)
        val results = java.util.concurrent.LinkedBlockingQueue<Result<String>>()
        fun launch(order: List<String>, name: String) = Thread({
            results.put(runCatching { requestAny(order, system, userParts, thinking) })
        }, name).apply { isDaemon = true }.start()
        val order = (listOf(model) + FALLBACK_MODELS).distinct()
        launch(order, "updraft-gemini")
        // Tail latency: now and then one call hangs for 20-45 s while the same request answers
        // in ~1 s when sent again. If this one is well past its usual time, ask a second model
        // too and take whichever answers first. Costs a duplicate call only on the slow ones.
        val first = results.poll(hedgeAfter, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (first != null) return first.getOrThrow()
        android.util.Log.i("Updraft", "gemini: no answer from $model in ${hedgeAfter}ms, asking again in parallel")
        launch(order.drop(1) + order.first(), "updraft-gemini-hedge")
        var launched = 2
        var failure: Result<String>? = null
        var waited = hedgeAfter
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            // Still nothing a while later: a third model, on its own queue.
            val r = if (launched == 2) results.poll(hedgeAfter, java.util.concurrent.TimeUnit.MILLISECONDS)
                else results.poll(deadline - System.currentTimeMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
            if (r == null) {
                if (launched == 2) {
                    waited += hedgeAfter
                    android.util.Log.i("Updraft", "gemini: still nothing after ${waited}ms, a third try")
                    launch(order.drop(2) + order.take(2), "updraft-gemini-hedge2")
                    launched = 3
                }
                continue
            }
            if (r.isSuccess) return r.getOrThrow()
            failure = r
            // Every try failed: give up with the error.
            if (--launched == 0) break
        }
        return (failure ?: Result.failure(ModelException("no answer in 30 s"))).getOrThrow()
    }

    /** Calls of the same shape take about as long: text only vs with media, thinking or not. */
    private fun latencyKey(userParts: JSONArray, thinking: String?): String {
        val media = (0 until userParts.length()).any { userParts.optJSONObject(it)?.has("inlineData") == true }
        return "$model|$thinking|${if (media) "media" else "text"}"
    }

    private fun requestAny(models: List<String>, system: String, userParts: JSONArray, thinking: String?): String {
        var lastError: ModelException? = null
        for (m in models) {
            val until = cooldownUntil[m] ?: 0L
            if (System.currentTimeMillis() < until) continue
            try {
                val t = System.currentTimeMillis()
                val out = requestModel(m, system, userParts, thinking)
                // Capped: one hung call must not push the hedge out for the calls after it.
                val ms = (System.currentTimeMillis() - t).coerceAtMost(4000)
                val key = latencyKey(userParts, thinking)
                // The usual *fast* time: quick to follow faster calls, slow to drift up on queued ones.
                typicalMs[key] = typicalMs[key]?.let { if (ms < it) (it + ms) / 2 else it + (ms - it) / 10 } ?: minOf(ms, 2000)
                return out
            } catch (e: ModelException) {
                if (e.rateLimited) {
                    cooldownUntil[m] = System.currentTimeMillis() + (e.retryAfterMs ?: 20_000)
                    lastError = e
                    continue
                }
                throw e
            }
        }
        val soonest = models.minOf { cooldownUntil[it] ?: 0L } - System.currentTimeMillis()
        throw ModelException(lastError?.message ?: "All models are rate limited", retryable = true, retryAfterMs = soonest.coerceAtLeast(1000))
    }

    private fun requestModel(model: String, system: String, userParts: JSONArray, thinking: String?): String {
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
            readTimeout = 25_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        val sentAt = System.currentTimeMillis()
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text.take(300))
                if (code == 429) throw RateLimited("Gemini rate limit on $model", retryDelayMs(text))
                // "This model is currently experiencing high demand": another model answers now,
                // waiting for this one costs seconds per step.
                if (code == 503) throw RateLimited("Gemini is overloaded ($model)", 30_000)
                throw ModelException("Gemini HTTP $code: $msg", retryable = code >= 500)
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
            JSONObject(text).optJSONObject("usageMetadata")?.let { u ->
                android.util.Log.i("Updraft", "gemini $model: ${System.currentTimeMillis() - sentAt}ms, in ${u.optInt("promptTokenCount")} " +
                    "(cached ${u.optInt("cachedContentTokenCount")}), out ${u.optInt("candidatesTokenCount")}, thoughts ${u.optInt("thoughtsTokenCount")}")
            }
            return out
        } catch (e: SocketTimeoutException) {
            conn.disconnect()
            throw ModelException("Gemini timed out", retryable = true)
        } catch (e: java.io.IOException) {
            conn.disconnect()
            // DNS hiccups, dropped connections, Wi-Fi switching: worth another try.
            throw ModelException("Can't reach Gemini (${e.javaClass.simpleName}). Check the internet connection.", retryable = true)
        }
        // No disconnect() on success: the body was read to the end, so the connection goes back
        // to the keep-alive pool and the next step skips the TCP + TLS handshake (~0.3-0.6s).
    }

    /**
     * Opens (or refreshes) the HTTPS connection to Gemini in the background with a tiny GET, so
     * the first real call of a task skips DNS + TCP + TLS (~0.3-0.8 s on mobile networks).
     * Call it the moment a task becomes likely: the wake word, a tap on the mic.
     */
    fun warm() {
        val now = System.currentTimeMillis()
        if (now - lastWarm < 20_000) return
        lastWarm = now
        Thread({
            runCatching {
                val conn = (URL("$BASE/models/${URLEncoder.encode(model, "UTF-8")}").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000; readTimeout = 5_000
                    setRequestProperty("x-goog-api-key", apiKey)
                }
                val t = System.currentTimeMillis()
                // Read to the end so the connection goes back to the pool for the next call.
                (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() }
                android.util.Log.i("Updraft", "gemini warm: ${System.currentTimeMillis() - t}ms")
            }
        }, "updraft-warm").apply { isDaemon = true }.start()
    }

    private class RateLimited(message: String, retryAfterMs: Long?) : ModelException(message, true, retryAfterMs)
    private val ModelException.rateLimited get() = this is RateLimited

    /** Reads google.rpc.RetryInfo ("18s") from an error body. */
    private fun retryDelayMs(body: String): Long? = runCatching {
        val details = JSONObject(body).getJSONObject("error").getJSONArray("details")
        (0 until details.length()).firstNotNullOfOrNull { i ->
            details.getJSONObject(i).optString("retryDelay").takeIf { it.endsWith("s") }
                ?.dropLast(1)?.toDoubleOrNull()?.let { (it * 1000).toLong() }
        }
    }.getOrNull()

    companion object {
        /** Model -> epoch ms until which it is rate limited. Shared by all clients in the process. */
        private val cooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
        @Volatile private var lastWarm = 0L
        /** Recent typical latency (ms) per call shape, see [latencyKey]: when to send a hedge. */
        private val typicalMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** Similar fast models with separate free-tier quotas, tried in order on a 429. */
        private val FALLBACK_MODELS = listOf("gemini-flash-lite-latest", "gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite-preview")

        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        /**
         * Google's alias for the newest Flash-Lite. Answers in ~1s; full Flash took 20-60s per step
         * on the free tier (Dec 2026), which is unusable for a live agent. Override in settings.
         */
        const val DEFAULT_MODEL = "gemini-flash-lite-latest"

        /**
         * Planner / rescue model (run with more thinking, see [strong]). Measured Dec 2026 on a
         * free key: Flash-Lite with thinking planned well in ~1.4 s (always valid JSON); Flash
         * took 25-50 s, Pro and the gemini-4 models were rate limited (no free quota) or 2-9 s.
         * With a paid key a bigger model can be set in settings.
         */
        const val DEFAULT_STRONG_MODEL = "gemini-flash-lite-latest"

        private val HEAR_PROMPT = """
            You hear a short voice command spoken to "Wani", a phone assistant. Speakers can be from anywhere and use any language.
            Reply with JSON only: {"text": "<what was said>", "for_assistant": true|false}.
            - Leave out the wake word "Hey Wani".
            - Write it the way the speaker would type it (mixed-language speech like Hinglish or Spanglish: as typed, e.g. "YouTube kholo").
            - Spell names of people, apps and places correctly ("Amit Rai", "WhatsApp", "Swiggy").
            - for_assistant = false if it is background conversation, TV, music, or someone talking to another person.
            - No clear speech: {"text": "", "for_assistant": false}. Never invent words.
        """.trimIndent()

        private val TRANSCRIBE_PROMPT = """
            You transcribe short voice commands spoken to a phone assistant.
            Reply with JSON only: {"text": "<exactly what was said>"}.
            Keep the speaker's language, whatever it is; write it the way they'd type it.
            Leave out the wake word ("Hey Wani") if it is there. Spell names as a phone contact would.
            If there is no clear speech (silence, noise), reply {"text": ""}. Never invent words.
        """.trimIndent()
    }
}
