package ai.updraft.app.llm

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * One Gemini Live session (BidiGenerateContent over a WebSocket): we stream the user's voice in,
 * it streams spoken audio back, and calls [TOOL] when something has to be done on the phone.
 *
 * Message shapes and quirks measured against the live API (Dec 2026):
 *  - every server message arrives as a *binary* frame holding UTF-8 JSON;
 *  - 4-live / 3.8-live send turnComplete right after a toolCall: that is not the end of the
 *    spoken reply, which only comes after our toolResponse;
 *  - errors arrive as close code 1007 with the reason as text;
 *  - output audio is PCM16 mono at 24 kHz;
 *  - when its voice activity detection hears the user over a reply, it stops generating and
 *    sends serverContent.interrupted; audio already sent to us is ours to drop.
 *
 * Callbacks run on OkHttp's thread; keep them short.
 */
class GeminiLive(
    private val apiKey: String,
    private val listener: Listener,
    private val model: String = MODEL,
) {
    interface Listener {
        fun onReady()
        /** Do [goal] on the phone, then answer with [GeminiLive.toolResult] and the same [id]. */
        fun onToolCall(id: String, goal: String)
        fun onAudio(pcm24k: ByteArray)
        /** What the user said (arrives at the end of their speech). */
        fun onHeard(text: String)
        /** What the model is saying, as text. */
        fun onSaying(text: String)
        /** The model finished its spoken reply for this turn. */
        fun onReplyDone()
        /** The server heard the user talk over its reply and stopped it (barge-in). */
        fun onInterrupted()
        fun onClosed(error: String?)
    }

    @Volatile var ready = false
        private set
    @Volatile var closed = false
        private set
    private var ws: WebSocket? = null
    private val queued = ArrayList<String>()
    /** Between a toolCall and our toolResponse: the turnComplete in between isn't the reply's end. */
    @Volatile private var toolPending = false

    fun connect(system: String) {
        val request = Request.Builder().url(URL).header("x-goog-api-key", apiKey).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sent("setup (socket open)")
                webSocket.send(setup(system).toString())
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                finish(if (code == 1000) null else "closed $code: ${reason.take(200)}")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                finish(t.message ?: t.javaClass.simpleName)
        })
    }

    /** 16 kHz mono PCM from the mic. Queued until the session is ready. */
    fun sendAudio(pcm: ShortArray, count: Int) {
        if (closed) return
        val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) bytes.putShort(pcm[i])
        val msg = JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
            .put("data", Base64.encodeToString(bytes.array(), Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000"))).toString()
        audioFrames++
        send(msg)
    }

    /** The user stopped talking (our end-of-speech is ~150-350 ms quicker than the server's). */
    fun endAudio() = sent("audioStreamEnd after $audioFrames frames").let { send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString()) }

    private var audioFrames = 0
    private fun sent(what: String) { if (DEBUG) Log.d(TAG, "live → $what") }

    fun toolResult(id: String, ok: Boolean, result: String) {
        toolPending = false
        send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(JSONObject()
            .put("id", id).put("name", TOOL)
            .put("response", JSONObject().put("success", ok).put("result", result))))).toString())
    }

    fun close() {
        if (closed) return
        ws?.close(1000, null)
        finish(null)
    }

    private fun send(msg: String) {
        synchronized(queued) {
            if (!ready) { queued += msg; return }
        }
        ws?.send(msg)
    }

    private fun finish(error: String?) {
        if (closed) return
        closed = true
        ready = false
        if (error != null) Log.w(TAG, "live: $error")
        listener.onClosed(error)
    }

    private fun handle(text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (DEBUG) {
            val keys = msg.keys().asSequence().joinToString(",") { k -> if (k == "serverContent") "serverContent{" + msg.getJSONObject(k).keys().asSequence().joinToString(",") + "}" else k }
            Log.d(TAG, "live ← $keys")
        }
        if (msg.has("setupComplete")) {
            val pending = synchronized(queued) { ready = true; queued.toList().also { queued.clear() } }
            pending.forEach { ws?.send(it) }
            listener.onReady()
            return
        }
        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                if (call.optString("name") != TOOL) continue
                toolPending = true
                listener.onToolCall(call.optString("id"), call.optJSONObject("args")?.optString("goal").orEmpty())
            }
        }
        val content = msg.optJSONObject("serverContent") ?: return
        if (content.optBoolean("interrupted")) listener.onInterrupted()
        content.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let(listener::onHeard)
        content.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let(listener::onSaying)
        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.optBoolean("thought")) continue
                part.optJSONObject("inlineData")?.takeIf { it.optString("mimeType").startsWith("audio/pcm") }?.let {
                    listener.onAudio(Base64.decode(it.optString("data"), Base64.NO_WRAP))
                }
            }
        }
        if (content.optBoolean("turnComplete") && !toolPending) listener.onReplyDone()
    }

    private fun setup(system: String) = JSONObject().put("setup", JSONObject()
        .put("model", "models/$model")
        .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))
        .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", JSONArray().put(JSONObject()
            .put("name", TOOL)
            .put("description", "Does something on the user's Android phone: open apps, send messages, call, search, order, pay, change settings, read what is on screen. The phone itself asks the user before anything is sent, paid or ordered.")
            .put("parameters", JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject().put("goal", JSONObject().put("type", "STRING")
                    .put("description", "The task in English. Keep names, amounts and the exact message text (in the language it was said).")))
                .put("required", JSONArray().put("goal")))))))
        .put("inputAudioTranscription", JSONObject())
        .put("outputAudioTranscription", JSONObject()))

    companion object {
        private const val TAG = "Updraft"
        const val TOOL = "run_phone_task"
        /** Log message types both ways (never content). */
        @Volatile var DEBUG = false
        /** Fastest tool calls in our test (~0.1 s after speech), correct names, free-tier OK. */
        const val MODEL = "gemini-4-live"
        private const val URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private val client by lazy {
            OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
        }
    }
}
