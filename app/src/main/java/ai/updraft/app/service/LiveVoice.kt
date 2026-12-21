package ai.updraft.app.service

import ai.updraft.app.agent.TaskResult
import ai.updraft.app.llm.GeminiLive
import ai.updraft.app.voice.AudioOut
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import ai.updraft.app.SafeLog

/**
 * Conversation mode: one Gemini Live session, opened the moment "Hey Wani" is heard.
 *
 * The user's voice streams in while they talk. Gemini answers questions itself, out loud, in
 * the language it was asked, and hands phone work to our agent
 * through a single tool, so every action still goes through Wani's screen reading, learned
 * shortcuts and safety confirmations. Instant commands never get here (the on-device path
 * is faster); if Live fails, the caller falls back to the classic path.
 *
 * Full duplex: the mic stays open while a reply plays, so the user can cut in ("no, the other
 * Amit"). Whoever notices first, our [bargeIn] or the server's interrupted, silences the reply;
 * audio of the cut reply still on its way is dropped, and its turnComplete isn't taken as the
 * end of the next one. After a reply the session stays open a few seconds for a follow-up.
 */
class LiveVoice(apiKey: String, private val host: Host, private val onDead: (LiveVoice, String?) -> Unit = { _, _ -> }) : GeminiLive.Listener {

    interface Host {
        /** Run a phone task off the main thread; [done] gets the result. */
        fun runLiveTask(goal: String, done: (TaskResult) -> Unit)
        fun liveHeard(text: String)
        fun liveSaying(text: String)
        /** Assistant audio is about to play: listen for the user talking over it (not to our own voice). */
        fun liveSpeaking()
        /** The server heard the user over the reply and stopped it: their words are the next turn. */
        fun liveInterrupted()
        /** The reply has been heard: listen a few seconds for a follow-up ([askedQuestion]: a bit longer). */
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
    /** Our reply is playing (from its first chunk until it was heard or cut off). */
    @Volatile private var speaking = false
    @Volatile private var speakingSince = 0L
    /** The server is still sending the current reply (first audio until turnComplete). */
    @Volatile private var generating = false
    /** We cut the reply off before the server did: drop the rest of it as it arrives. */
    @Volatile private var dropStale = false
    @Volatile private var staleChunks = 0
    /** The cut reply's turnComplete may still come; it isn't the end of the next reply. */
    @Volatile private var swallowTurnEnd = false
    @Volatile private var bargedAt = 0L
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
        synchronized(heardText) { heardText.setLength(0) }
        saying.setLength(0)
        fallback = onFail
        speechEndAt = SystemClock.elapsedRealtime()
        live.endAudio()
        // Still connecting: the clock for an answer starts once the session is up.
        if (live.ready) main.postDelayed(watchdog, NO_ANSWER_MS) else waitingForReady = true
    }

    private val heardText = StringBuilder()
    @Volatile private var lastHeardAt = 0L
    /** Only Live's transcript is wanted (an instant command runs on the phone): don't act or speak. */
    @Volatile private var transcriptOnly = false
    @Volatile private var responded = false

    /**
     * Ends the turn and returns what Live heard, without letting it act or answer. Live's ear is
     * better than the on-device model for names and search words, and its transcript is usually
     * complete ~100-300 ms after the user stops. Null if it isn't there within [timeoutMs].
     */
    fun transcript(timeoutMs: Long): String? {
        if (!ready) return null
        transcriptOnly = true
        live.endAudio()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline && usable) {
            val have = synchronized(heardText) { heardText.isNotBlank() }
            // Done: it already answered (so the transcript is complete), or no new words for a moment.
            if (have && (responded || SystemClock.elapsedRealtime() - lastHeardAt > 180)) break
            Thread.sleep(20)
        }
        return synchronized(heardText) { heardText.toString().trim() }.ifEmpty { null }
    }

    /** The user talked over the reply and we heard it first: silence now, drop the rest of it. */
    fun bargeIn() {
        if (!speaking) return
        bargedAt = SystemClock.elapsedRealtime()
        if (generating) { dropStale = true; staleChunks = 0; swallowTurnEnd = true }
        Log.i(TAG, "live: reply cut off ${bargedAt - speakingSince}ms into playback${if (generating) ", still generating" else ""}")
        speaking = false
        out.stop()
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
        if (transcriptOnly || finished) { responded = true; return }
        firstAnswer("tool call")
        SafeLog.i(TAG, "live: task \"$goal\"")
        host.liveHeard(goal)
        host.runLiveTask(goal) { r ->
            if (!live.closed) live.toolResult(id, r.ok, r.message) else host.liveSayFallback(r.message)
        }
    }

    override fun onAudio(pcm24k: ByteArray) {
        if (transcriptOnly) { responded = true; return }
        if (finished) return
        if (dropStale) { staleChunks++; return }
        // New audio after a cut: the next reply has started.
        swallowTurnEnd = false
        generating = true
        if (!answered) firstAnswer("first audio")
        if (!speaking) {
            speaking = true
            speakingSince = SystemClock.elapsedRealtime()
            bargedAt = 0
            host.liveSpeaking()
        }
        out.play(pcm24k)
    }

    override fun onInterrupted() {
        val now = SystemClock.elapsedRealtime()
        Log.i(TAG, "live: server interrupted the reply, " + if (bargedAt > 0) "${now - bargedAt}ms after our local barge-in ($staleChunks stale chunks dropped)" else "${now - speakingSince}ms into playback")
        generating = false
        dropStale = false
        swallowTurnEnd = true
        bargedAt = 0
        if (!speaking) return
        speaking = false
        out.stop()
        host.liveInterrupted()
    }

    override fun onHeard(text: String) {
        synchronized(heardText) { heardText.append(text) }
        lastHeardAt = SystemClock.elapsedRealtime()
        host.liveHeard(text.trim())
    }

    override fun onSaying(text: String) {
        saying.append(text)
        host.liveSaying(saying.toString().trim())
    }

    override fun onReplyDone() {
        generating = false
        if (swallowTurnEnd) {
            Log.i(TAG, "live: end of the cut-off reply${if (dropStale) " ($staleChunks stale chunks dropped)" else ""}")
            swallowTurnEnd = false
            dropStale = false
            bargedAt = 0
            return
        }
        val asked = saying.toString().trimEnd().endsWith("?")
        out.whenDone {
            speaking = false
            host.liveTurnOver(asked)
        }
    }

    override fun onClosed(error: String?) {
        if (finished) return
        // A standby session the server dropped (idle limit, network change): get a new one.
        if (!used) { finished = true; out.release(); main.post { onDead(this, error) }; return }
        if (!answered && fallback != null) main.post { fail(error ?: "session closed") }
        else if (error != null) Log.w(TAG, "live: closed ($error)")
    }

    companion object {
        private const val TAG = "Updraft"
        private const val NO_ANSWER_MS = 6_000L

        private val SYSTEM = """
            You are Wani, a voice assistant that operates the user's Android phone, for people anywhere in the world.
            - Anything to be done on the phone (open apps, message or call someone, search, play, order, pay,
              change a setting, read what's on screen): call run_phone_task with a clear goal. Keep names,
              amounts and the exact message text (in the language it was said). Don't ask for confirmation
              first: the phone asks the user itself before anything is sent, paid or ordered.
            - Call run_phone_task the moment you know the task; say nothing before calling it.
            - After run_phone_task returns, say the result in one short sentence.
            - General questions: answer yourself in one short sentence.
            - Reply in the language the user spoke, whatever it is (or the mix they used).
            - Ask a question only if you truly can't act without the answer.
            - If what you heard isn't addressed to you (background talk, TV), stay silent.
        """.trimIndent()
    }
}
