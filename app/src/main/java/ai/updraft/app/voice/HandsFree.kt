package ai.updraft.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import ai.updraft.app.SafeLog
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Future
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Hands-free voice: one microphone stream that is always open while Wani is on.
 *
 *  - [Mode.WAKE]: an offline recognizer (Vosk) only listens for "Hey Wani". Nothing leaves
 *    the phone in this mode.
 *  - [Mode.COMMAND]: after the wake word (or a bubble tap, or a follow-up turn) we record until
 *    the speaker stops talking. The audio streams into on-device Moonshine as it arrives, so the
 *    text is ready the moment they stop; then [Listener.onCommand] gets clip + text.
 *  - [Mode.DUPLEX]: a conversation reply is playing. The mic stays open so the user can talk
 *    over it: [BargeIn] tells their voice from our own echo, sends what may be the user to the
 *    cloud, and on clear speech stops playback ([Listener.onBargeIn]) and starts a new command.
 *  - [Mode.PAUSED]: audio is read and thrown away.
 *
 * Echo: the platform echo canceller is attached to our one VOICE_RECOGNITION stream (kept for
 * every mode: it is what the wake word and speech-to-text were tuned on). We don't switch to
 * VOICE_COMMUNICATION while replies play: that means tearing down and reopening the mic right
 * when the user may start talking, and on some phones it changes audio routing and volume.
 * Where the canceller is weak, [BargeIn] just needs a louder voice: it fails towards "keep
 * talking", never towards hearing ourselves.
 *
 * Callbacks run on the mic thread; keep them short.
 */
class HandsFree(
    private val context: Context,
    private val listener: Listener,
    /** On-device speech-to-text for the command (Moonshine). */
    private val stt: SpeechToText,
    /** Words to bias recognition towards, e.g. installed app names. */
    private val keyterms: () -> List<String> = { emptyList() },
) {

    interface Listener {
        fun onWake()
        /**
         * [text]: the on-device transcript (blank if nothing intelligible was said).
         * [speechMs]: how much of the clip was actual speech, to judge the transcript.
         */
        fun onCommand(wav: ByteArray, text: String, speechMs: Int)
        /** Live words while the user is talking, for the on-screen transcript. */
        fun onPartial(text: String)
        /** Command mode ended without speech (timeout or cancel). */
        fun onNoCommand()
        fun onLevel(level: Float)
        /** Every mic frame of a command (16 kHz), for streaming it to the cloud as it's spoken. */
        fun onFrame(pcm: ShortArray, count: Int) {}
        /**
         * The user talked over our reply ([reason]: "local VAD" or "server interrupted"): stop
         * playing now; a new command follows. False: there is no conversation any more (it was
         * stopped), so this isn't a turn: back to the wake word.
         */
        fun onBargeIn(reason: String): Boolean = false
        fun onError(message: String)
    }

    enum class Mode { WAKE, COMMAND, DUPLEX, PAUSED }

    @Volatile var mode = Mode.PAUSED
        private set
    @Volatile private var running = false
    @Volatile private var commandTimeoutMs = FIRST_TURN_TIMEOUT_MS
    @Volatile private var pendingMode: Mode? = null
    @Volatile private var pendingStrict = false
    /** Waiting for the wake word while our text-to-speech talks: only a clear "Hey Wani" counts. */
    @Volatile private var strictWake = false
    /** Live cut its reply short because it heard the user (handled on the mic thread). */
    @Volatile private var serverBarge = false
    private var thread: Thread? = null

    val isRunning: Boolean get() = running

    /** Debug builds: 16 kHz mono PCM to play into the loop instead of the mic (tests). */
    @Volatile private var injected: ShortArray? = null
    private var injectedPos = 0

    /** Debug builds: receives every command recording, to inspect what the mic actually got. */
    var debugDump: ((ByteArray) -> Unit)? = null

    fun inject(pcm: ShortArray) { injectedPos = 0; injected = pcm }

    @SuppressLint("MissingPermission") // the service checks RECORD_AUDIO first
    fun start() {
        if (running) return
        running = true
        thread = thread(name = "updraft-handsfree", isDaemon = true) {
            try {
                loop()
            } catch (e: Throwable) {
                Log.e(TAG, "hands-free stopped", e)
                listener.onError(e.message ?: e.javaClass.simpleName)
            } finally {
                running = false
            }
        }
    }

    fun shutdown() {
        running = false
        thread?.join(1500)
        thread = null
    }

    /** Start listening for a command right now (wake word heard, bubble tapped). */
    fun listenNow() { commandTimeoutMs = FIRST_TURN_TIMEOUT_MS; pendingMode = Mode.COMMAND }

    /** After we answered: give the user a few seconds to follow up without the wake word. */
    fun listenForFollowUp(timeoutMs: Int = FOLLOW_UP_TIMEOUT_MS) { commandTimeoutMs = timeoutMs; pendingMode = Mode.COMMAND }

    /** [whileSpeaking]: our text-to-speech is talking, so its own words must not wake us. */
    fun waitForWakeWord(whileSpeaking: Boolean = false) { pendingStrict = whileSpeaking; pendingMode = Mode.WAKE; refreshKeyterms() }

    /**
     * Speech hints (app and contact names) for the next command. Loading them into Moonshine
     * takes ~0.8 s when they changed, so it happens here, between commands, and never between
     * "Hey Wani" and the user's first word.
     */
    fun refreshKeyterms() {
        Thread({ runCatching { stt.setKeyterms(listOf("Wani") + keyterms()) } }, "updraft-keyterms").apply { isDaemon = true }.start()
    }
    fun pause() { pendingMode = Mode.PAUSED }

    /** A conversation reply starts playing: keep listening, so the user can interrupt it. */
    fun duplex() { pendingMode = Mode.DUPLEX }

    /** The server heard the user over its reply and stopped it: treat it as a barge-in. */
    fun interrupted() { serverBarge = true }

    // ---- the loop ----------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun loop() {
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val model = Model((unpackModel() ?: return).absolutePath)
        refreshKeyterms()
        val wake = Recognizer(model, RATE.toFloat(), WAKE_GRAMMAR)
        var lastWakeHeard = ""
        // Live words so far: the end-of-speech check looks at how the sentence ends.
        var partialText = ""
        // The command itself goes to Moonshine, streaming: live words while talking, final text
        // the moment the speaker stops.
        fun beginCommand() {
            partialText = ""
            stt.begin { partial ->
                val clean = SpeechToText.withoutWakeWord(partial)
                partialText = clean
                if (clean.isNotEmpty()) listener.onPartial(clean)
            }
        }
        // The last ~1.5 s of audio while waiting for the wake word: the second-stage check
        // re-hears it before we commit.
        // While a reply plays it holds what the user said before we were sure it was them.
        val ring = ShortArray(RATE * PREROLL_MS / 1000)
        var ringPos = 0
        var ringFilled = false
        fun recentAudio(ms: Int = PREROLL_MS): ShortArray {
            val len = minOf(if (ringFilled) ring.size else ringPos, RATE * ms / 1000)
            return ShortArray(len) { ring[(ringPos - len + it + ring.size) % ring.size] }
        }
        // Wake fired, second stage still checking: we already record, but stay silent until it passes.
        var wakeCheck: Future<Boolean>? = null
        var wakeCheckMs = 0
        var wakeCheckStrict = false
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME * 2) * 4,
        )
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "microphone unavailable" }
        // Echo cancelling on all the time (with nothing playing it changes nothing). Noise
        // suppression only while we talk: it can clip word onsets the wake word needs.
        val aec = if (AcousticEchoCanceler.isAvailable()) runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { setEnabled(true) } }.getOrNull() else null
        val ns = if (NoiseSuppressor.isAvailable()) runCatching { NoiseSuppressor.create(rec.audioSessionId)?.apply { setEnabled(false) } }.getOrNull() else null
        Log.i(TAG, "echo canceller ${if (aec != null) "on (${aec.enabled})" else "unavailable"}, noise suppressor ${if (ns != null) "ready" else "unavailable"}")
        rec.startRecording()
        Log.i(TAG, "hands-free on (say \"Hey Wani\")")
        if (pendingMode == null && mode == Mode.PAUSED) pendingMode = Mode.WAKE

        val frame = ShortArray(FRAME)
        val bytes = ByteBuffer.allocate(FRAME * 2).order(ByteOrder.LITTLE_ENDIAN)
        val command = ByteArrayOutputStream()
        var noise = 400f          // running estimate of background loudness
        var heardSpeech = false
        var loudFrames = 0
        var quietMs = 0
        var commandMs = 0
        var vadQuietMs = 0
        // Start of a command that isn't counted as speech (the wake word's tail and our "ding").
        var skipMs = WAKE_TAIL_MS
        var duplex = BargeIn.State()
        var duplexLoudest = 0

        fun record(pcm: ShortArray, count: Int) {
            for (i in 0 until count) { command.write(pcm[i].toInt() and 0xFF); command.write(pcm[i].toInt() shr 8 and 0xFF) }
        }

        // The user talks over our reply: stop it and record them as the next command, starting
        // from just before we were sure (the ring), so their first word isn't lost.
        fun bargeIn(reason: String, peak: Int) {
            Log.i(TAG, "barge-in ($reason): ${duplex.playedMs}ms into the reply, user loud ${duplex.loudMs}ms, peak $peak, threshold ${duplex.threshold.toInt()}, echo ${duplex.echo.toInt()}")
            serverBarge = false
            runCatching { ns?.setEnabled(false) }
            if (!listener.onBargeIn(reason)) {
                Log.i(TAG, "barge-in ignored: no conversation open")
                mode = Mode.WAKE
                wake.reset()
                return
            }
            beginCommand()
            mode = Mode.COMMAND
            commandTimeoutMs = FIRST_TURN_TIMEOUT_MS
            command.reset(); quietMs = 0; commandMs = 0; vadQuietMs = 0
            heardSpeech = true; loudFrames = duplex.loudMs / FRAME_MS; skipMs = 0
            val earlier = recentAudio(BARGE_PREROLL_MS)
            record(earlier, earlier.size)
            stt.feed(earlier, earlier.size)
            // Usually Live has heard it already (we started sending at the first loud frames).
            if (!duplex.sending) listener.onFrame(earlier, earlier.size)
        }

        try {
            while (running) {
                pendingMode?.let { next ->
                    pendingMode = null
                    if (mode == Mode.COMMAND) stt.cancel()
                    if (mode == Mode.DUPLEX) Log.i(TAG, "reply over, no barge-in: played ${duplex.playedMs}ms, echo ${duplex.echo.toInt()}, loudest $duplexLoudest, threshold ${duplex.threshold.toInt()}")
                    wakeCheck = null
                    mode = next
                    strictWake = next == Mode.WAKE && pendingStrict
                    serverBarge = false
                    duplex = BargeIn.State(echo = noise); duplexLoudest = 0
                    runCatching { ns?.setEnabled(next == Mode.DUPLEX || strictWake) }
                    wake.reset()
                    if (next == Mode.COMMAND) beginCommand()
                    command.reset(); heardSpeech = false; loudFrames = 0; quietMs = 0; commandMs = 0; vadQuietMs = 0; skipMs = WAKE_TAIL_MS
                    Log.i(TAG, "mode → $next${if (strictWake) " (while speaking)" else ""}")
                }
                var n = rec.read(frame, 0, FRAME)
                if (n <= 0) continue
                injected?.let { fake ->
                    // Replace the mic frame with the next frame of the test clip (then silence).
                    for (i in 0 until n) frame[i] = if (injectedPos + i < fake.size) fake[injectedPos + i] else 0
                    injectedPos += n
                    if (injectedPos >= fake.size + RATE * 2) injected = null
                }
                var peak = 0
                for (i in 0 until n) peak = maxOf(peak, abs(frame[i].toInt()))

                when (mode) {
                    Mode.PAUSED -> Unit
                    Mode.DUPLEX -> {
                        for (i in 0 until n) { ring[ringPos] = frame[i]; ringPos = (ringPos + 1) % ring.size; if (ringPos == 0) ringFilled = true }
                        val was = duplex
                        duplex = BargeIn.step(duplex, peak, noise)
                        duplexLoudest = maxOf(duplexLoudest, peak)
                        if (duplex.stop) bargeIn("local VAD", peak)
                        else if (serverBarge && duplex.loudMs == 0) {
                            // The server heard "speech" our mic didn't (background, TV, our echo).
                            // End the reply quietly instead of recording noise as a new command:
                            // that once cancelled a running task with "1222 1222 1222".
                            Log.i(TAG, "server interrupted, but no speech here (peak $peak, echo ${duplex.echo.toInt()}): ending the reply")
                            serverBarge = false
                            mode = Mode.WAKE
                            wake.reset()
                            listener.onNoCommand()
                        }
                        else if (serverBarge) bargeIn("server interrupted", peak)
                        else if (duplex.sending) {
                            // Maybe the user: let Live hear it too, from a little before it got loud.
                            if (!was.sending) recentAudio(SEND_PREROLL_MS).let { listener.onFrame(it, it.size) }
                            else listener.onFrame(frame, n)
                        }
                    }
                    Mode.WAKE -> {
                        for (i in 0 until n) { ring[ringPos] = frame[i]; ringPos = (ringPos + 1) % ring.size; if (ringPos == 0) ringFilled = true }
                        val text = if (wake.acceptWaveForm(frame, n)) wake.result else wake.partialResult
                        val said = JSONObject(text).let { it.optString("text").ifEmpty { it.optString("partial") } }
                        if (said.isNotEmpty() && said != lastWakeHeard && said != "[unk]") {
                            lastWakeHeard = said
                            SafeLog.i(TAG, "wake listener heard: \"$said\" (peak $peak, noise ${noise.toInt()})")
                        }
                        // While our voice plays: only the full "Hey Wani", and only if stage 2 agrees.
                        val strictMiss = strictWake && (!isFullWakePhrase(said) || !stt.ready)
                        if (isWakePhrase(said) && strictMiss) {
                            Log.i(TAG, "wake word ignored while speaking: \"$said\" (peak $peak)")
                            wake.reset()
                        } else if (isWakePhrase(said)) {
                            Log.i(TAG, "wake word: \"$said\" (peak $peak, noise ${noise.toInt()})${if (strictWake) " while speaking" else ""}")
                            wake.reset()
                            // Stage 2 re-hears the last 1.5 s with the bigger model. Meanwhile we
                            // already record the command, so nothing said right after is lost.
                            wakeCheck = if (stt.ready) stt.verifyWake(recentAudio()) else null
                            wakeCheckMs = 0
                            wakeCheckStrict = strictWake
                            ringPos = 0; ringFilled = false
                            beginCommand()
                            mode = Mode.COMMAND
                            commandTimeoutMs = FIRST_TURN_TIMEOUT_MS
                            command.reset(); heardSpeech = false; loudFrames = 0; quietMs = 0; commandMs = 0; vadQuietMs = 0; skipMs = WAKE_TAIL_MS
                            if (wakeCheck == null) listener.onWake()
                        } else if (peak < noise * 2 && !strictWake) { // our own voice isn't room noise
                            noise = noise * 0.95f + peak * 0.05f
                        }
                    }
                    Mode.COMMAND -> {
                        bytes.clear()
                        for (i in 0 until n) bytes.putShort(frame[i])
                        command.write(bytes.array(), 0, n * 2)
                        commandMs += FRAME_MS
                        listener.onLevel((peak / 12000f).coerceIn(0f, 1f))
                        stt.feed(frame, n)

                        wakeCheck?.let { check ->
                            wakeCheckMs += FRAME_MS
                            if (!check.isDone && wakeCheckMs < if (wakeCheckStrict) STRICT_WAKE_CHECK_MAX_MS else WAKE_CHECK_MAX_MS) return@let
                            wakeCheck = null
                            // Normally a slow check is trusted; over our own voice only a clear yes counts.
                            val passed = if (wakeCheckStrict) check.isDone && runCatching { check.get() }.getOrDefault(false)
                                else !check.isDone || runCatching { check.get() }.getOrDefault(true)
                            if (!passed) Log.i(TAG, "wake word rejected by the second check${if (wakeCheckStrict) " (while speaking)" else ""}")
                            if (passed) {
                                listener.onWake()
                                // Words said while the check ran are already recorded: send those too.
                                val said = command.toByteArray()
                                val earlier = ShortArray((said.size - n * 2).coerceAtLeast(0) / 2)
                                ByteBuffer.wrap(said, 0, earlier.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(earlier)
                                if (earlier.isNotEmpty()) listener.onFrame(earlier, earlier.size)
                            } else {
                                // Not the wake word after all: back to waiting, without a sound.
                                stt.cancel()
                                mode = Mode.WAKE
                                wake.reset()
                                command.reset()
                            }
                        }
                        if (mode != Mode.COMMAND || wakeCheck != null) continue
                        listener.onFrame(frame, n)

                        // The first moments are the tail of "…draft" (the wake word fires while it is
                        // still being said) and our own "ding": recorded, but not counted as the command.
                        val loud = commandMs > skipMs && peak >= maxOf(VoiceRecorder.SPEECH_LEVEL.toFloat(), noise * 3)
                        if (loud) { loudFrames++; quietMs = 0 } else quietMs += FRAME_MS
                        if (loudFrames >= 3) heardSpeech = true

                        // End of speech: energy says "quiet", Silero VAD (inside Moonshine) says the
                        // line is complete, and the words so far say whether the sentence is done.
                        // "message Amit that" + pause waits longer than "open YouTube" + pause.
                        val vadDone = stt.speechPaused && stt.livePasses > 0
                        if (vadDone) vadQuietMs += FRAME_MS else vadQuietMs = 0
                        val unfinished = endsUnfinished(partialText)
                        val needQuiet = when {
                            unfinished -> UNFINISHED_SPEECH_MS
                            vadDone -> VAD_END_OF_SPEECH_MS
                            else -> END_OF_SPEECH_MS
                        }
                        // Steady background noise (fan, TV) keeps the energy up forever; when the
                        // VAD has heard no speech for a while, the command is over anyway.
                        val finished = heardSpeech && (quietMs >= needQuiet || (!unfinished && vadQuietMs >= VAD_ONLY_END_MS))
                        val gaveUp = !heardSpeech && commandMs >= commandTimeoutMs
                        if (finished || commandMs >= MAX_COMMAND_MS) {
                            mode = Mode.PAUSED // the service decides what comes next
                            val text = SpeechToText.withoutWakeWord(stt.finishText())
                            val how = when { !finished -> "hit max length"; quietMs >= needQuiet -> "quiet ${quietMs}ms${if (unfinished) ", sentence unfinished" else if (vadDone) ", VAD done" else ""}"; else -> "VAD: no speech for ${vadQuietMs}ms" }
                            SafeLog.i(TAG, "command audio ${commandMs}ms ($how), speech ${loudFrames * FRAME_MS}ms, noise ${noise.toInt()}, heard on-device: \"$text\"")
                            val wav = VoiceRecorder.wav(command.toByteArray())
                            debugDump?.invoke(wav)
                            listener.onCommand(wav, text, loudFrames * FRAME_MS)
                        } else if (gaveUp) {
                            Log.i(TAG, "command: gave up after ${commandMs}ms, no speech (loud frames $loudFrames, noise ${noise.toInt()}, last peak $peak)")
                            stt.cancel()
                            mode = Mode.WAKE
                            strictWake = false
                            wake.reset()
                            listener.onNoCommand()
                        }
                    }
                }
            }
        } finally {
            runCatching { rec.stop() }
            aec?.release()
            ns?.release()
            rec.release()
            if (mode == Mode.COMMAND) stt.cancel()
            wake.close()
            model.close()
            mode = Mode.PAUSED
            Log.i(TAG, "hands-free off")
        }
    }

    /**
     * Vosk needs real files: the model dir from the APK, or the first-run download. Voice waits for
     * it (typed commands don't); null if we were shut down first.
     */
    private fun unpackModel(): File? {
        ModelStore.dir(context, ModelStore.VOSK)?.let { return it }
        listener.onError("speech models still downloading")
        return ModelStore.await(context, ModelStore.VOSK) { running }
    }

    companion object {
        private const val TAG = "Updraft"
        const val RATE = 16_000
        private const val FRAME_MS = 50
        private const val FRAME = RATE * FRAME_MS / 1000
        /**
         * Silence after speech that ends a command: the one delay we can't transcribe away, since
         * the user might still be mid-sentence. Short = snappy; too short cuts people off.
         */
        private const val END_OF_SPEECH_MS = 600
        /** Silero VAD agrees the line is over: a shorter pause is enough. */
        private const val VAD_END_OF_SPEECH_MS = 350
        /** The sentence ends on "and", "to", "that"...: they are still thinking. */
        private const val UNFINISHED_SPEECH_MS = 1_000
        /** VAD heard no speech this long, whatever the energy says (background noise). */
        private const val VAD_ONLY_END_MS = 1_200
        private const val FIRST_TURN_TIMEOUT_MS = 5_000
        private const val FOLLOW_UP_TIMEOUT_MS = 6_000
        /** Conversation mode: after any reply, this long to follow up without the wake word. */
        const val CONVERSATION_FOLLOW_UP_MS = 5_000
        /** Commands are short; anything longer is almost always background talk. */
        private const val MAX_COMMAND_MS = 12_000
        private const val PREROLL_MS = 1_600
        /** Longest we wait for the second-stage wake check before trusting the first stage. */
        private const val WAKE_CHECK_MAX_MS = 700
        private const val WAKE_TAIL_MS = 600
        /** Over our own voice the check gets more time, and must actually say yes. */
        private const val STRICT_WAKE_CHECK_MAX_MS = 1_500
        /** Sent to Live when the user may have started talking over our reply. */
        private const val SEND_PREROLL_MS = 300
        /** Recorded into the command on a barge-in: from just before they got loud. */
        private const val BARGE_PREROLL_MS = 500
        private const val ASSET_DIR = "vosk-en"
        private const val MODEL_VERSION = "small-en-us-0.15"
        /**
         * "Wani" isn't in the small model's vocabulary; it reliably comes out as "wah knee" (or
         * "wan knee" / "won knee"). Only the full phrase wakes it ("Hey Wani", "Okay Wani"): a bare
         * "Wani" in conversation or on TV doesn't. The bare form and the decoys ("one", "want",
         * "money", "knee") give near-miss speech somewhere else to go than the wake phrase.
         */
        private const val WAKE_GRAMMAR = """["hey wah knee", "hey wan knee", "hey won knee", "okay wah knee", "okay wan knee",
            "wah knee", "wan knee", "won knee", "one", "want", "wanna", "money", "honey", "johnny", "knee", "any",
            "hey", "okay", "the", "a", "[unk]"]"""

        private val WAKE = Regex("""(?:^|\s)(?:hey|okay) w(?:ah|an|on) knee(?: \[unk\]){0,2}$""")

        /**
         * The wake phrase has to end what was heard (a command said straight after it shows up as
         * one or two "[unk]"), and needs its "hey"/"okay": "wah knee" alone doesn't count.
         */
        fun isWakePhrase(said: String): Boolean = WAKE.containsMatchIn(said.trim())

        /** The bar while our own voice is playing. The same full phrase as [isWakePhrase]. */
        fun isFullWakePhrase(said: String): Boolean = isWakePhrase(said)

        private val UNFINISHED = Regex(
            """\b(and|or|but|to|that|the|a|an|for|with|of|on|in|at|by|from|about|my|is|are|saying|say|tell|message|send|call|text|search|play|open|set|book|order|pay|like|if|so|then|also|please|um|uh|hmm)[\s,.…]*$""",
            RegexOption.IGNORE_CASE,
        )

        /** The words so far end mid-sentence ("message Amit that"), so a pause isn't the end. */
        fun endsUnfinished(text: String): Boolean = text.isNotBlank() && (UNFINISHED.containsMatchIn(text) || text.trimEnd().endsWith(","))
    }
}
