package ai.updraft.app.service

import ai.updraft.app.agent.TaskResult
import ai.updraft.app.llm.GeminiLive
import ai.updraft.app.voice.AudioOut
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Conversation mode: one Gemini Live session, opened the moment "Hey Updraft" is heard.
 *
 * The user's voice streams in while they talk. Gemini answers questions itself, out loud, in
 * the language it was asked (Hindi, Hinglish, English), and hands phone work to our agent
 * through a single tool, so every action still goes through Updraft's screen reading, learned
 * shortcuts and safety confirmations. Instant commands never get here (the on-device path
 * is faster); if Live fails, the caller falls back to the classic path.
 */
class LiveVoice(apiKey: String, private val host: Host, private val onDead: (LiveVoice) -> Unit = {}) : GeminiLive.Listener {

    interface Host {
        /** Run a phone task off the main thread; [done] gets the result. */
        fun runLiveTask(goal: String, done: (TaskResult) -> Unit)
        fun liveHeard(text: String)
        fun liveSaying(text: String)
        /** Assistant audio is about to play: stop listening so we don't hear ourselves. */
        fun liveSpeaking()
        /** The reply has been heard. [askedQuestion]: listen for an answer without the wake word. */
        fun liveTurnOver(askedQuestion: Boolean)
        /** Say [text] another way (Live closed before it could). */
        fun liveSayFallback(text: String)
    }

    private val live = GeminiLive(apiKey, this)
    private val out = AudioOut()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var fallback: (() -> Unit)? = null
    @Volatile private var answered = false
    @Volatile private var speechEndAt = 0L
    private val saying = StringBuilder()
    @Volatile var finished = false
        private set

    /** Usable for this turn: not failed or closed. */
    val usable: Boolean get() = !finished && !live.closed

    /** Connected and set up: audio flows in real time from the first word. */
    val ready: Boolean get() = live.ready && usable

    /** Has carried a conversation (so it isn't a fresh standby any more). */
    @Volatile var used = false
        private set

    /** The wake word was heard: this session now carries the conversation. */
    fun claim() { used = true }

    fun start() {
        live.connect(SYSTEM)
    }

    /** A mic frame (16 kHz) while the user talks. */
    fun audio(pcm: ShortArray, count: Int) { if (usable) live.sendAudio(pcm, count) }

    /**
     * The user stopped talking: Live takes it from here. [onFail] runs the classic path if Live
     * doesn't answer (no tool call or audio within a few seconds, or the session dies).
     */
    fun endOfSpeech(onFail: () -> Unit) {
        answered = false
        saying.setLength(0)
        fallback = onFail
        speechEndAt = SystemClock.elapsedRealtime()
        live.endAudio()
        // Still connecting: the clock for an answer starts once the session is up.
        if (live.ready) main.postDelayed(watchdog, NO_ANSWER_MS) else waitingForReady = true
    }

    /** Not needed after all (instant command, stop, new wake word): close without a sound. */
    fun abandon() {
        finished = true
        main.removeCallbacks(watchdog)
        fallback = null
        out.release()
        live.close()
    }

    @Volatile private var waitingForReady = false

    private val watchdog = Runnable {
        if (!answered) fail("no answer in ${NO_ANSWER_MS}ms")
    }

    private fun fail(why: String) {
        Log.w(TAG, "live: $why, using the classic path")
        val f = fallback
        abandon()
        f?.invoke()
    }

    private fun firstAnswer(what: String) {
        if (answered) return
        answered = true
        main.removeCallbacks(watchdog)
        Log.i(TAG, "live: $what ${SystemClock.elapsedRealtime() - speechEndAt}ms after end of speech")
    }

    // ---- GeminiLive.Listener (OkHttp thread) ----

    override fun onReady() {
        Log.i(TAG, "live: session ready${if (used) "" else " (standby)"}")
        if (waitingForReady) { waitingForReady = false; main.postDelayed(watchdog, NO_ANSWER_MS) }
    }

    override fun onToolCall(id: String, goal: String) {
        firstAnswer("tool call")
        Log.i(TAG, "live: task \"$goal\"")
        host.liveHeard(goal)
        host.runLiveTask(goal) { r ->
            if (!live.closed) live.toolResult(id, r.ok, r.message) else host.liveSayFallback(r.message)
        }
    }

    override fun onAudio(pcm24k: ByteArray) {
        if (finished) return
        if (!answered) firstAnswer("first audio")
        if (!out.playing) host.liveSpeaking()
        out.play(pcm24k)
    }

    override fun onHeard(text: String) { host.liveHeard(text.trim()) }

    override fun onSaying(text: String) {
        saying.append(text)
        host.liveSaying(saying.toString().trim())
    }

    override fun onReplyDone() {
        val asked = saying.toString().trimEnd().endsWith("?")
        out.whenDone {
            host.liveTurnOver(asked)
            // Not on the audio thread: abandon() releases the player that is calling us.
            if (!asked) main.post { abandon() }
        }
    }

    override fun onClosed(error: String?) {
        if (finished) return
        // A standby session the server dropped (idle limit, network change): get a new one.
        if (!used) { finished = true; out.release(); main.post { onDead(this) }; return }
        if (!answered && fallback != null) main.post { fail(error ?: "session closed") }
        else if (error != null) Log.w(TAG, "live: closed ($error)")
    }

    companion object {
        private const val TAG = "Updraft"
        private const val NO_ANSWER_MS = 6_000L

        private val SYSTEM = """
            You are Updraft, a voice assistant that operates the user's Android phone. Most users are in India.
            - Anything to be done on the phone (open apps, message or call someone, search, play, order, pay,
              change a setting, read what's on screen): call run_phone_task with a clear goal. Keep names,
              amounts and the exact message text (in the language it was said). Don't ask for confirmation
              first: the phone asks the user itself before anything is sent, paid or ordered.
            - After run_phone_task returns, say the result in one short sentence.
            - General questions: answer yourself in one short sentence.
            - Reply in the user's language: Hindi, English or Hinglish, as they spoke.
            - Ask a question only if you truly can't act without the answer.
            - If what you heard isn't addressed to you (background talk, TV), stay silent.
        """.trimIndent()
    }
}
