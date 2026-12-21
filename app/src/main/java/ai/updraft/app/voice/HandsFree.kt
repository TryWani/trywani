package ai.updraft.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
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
 * Hands-free voice: one microphone stream that is always open while Updraft is on.
 *
 *  - [Mode.WAKE]: an offline recognizer (Vosk) only listens for "Hey Updraft". Nothing leaves
 *    the phone in this mode.
 *  - [Mode.COMMAND]: after the wake word (or a bubble tap, or a follow-up turn) we record until
 *    the speaker stops talking. The audio streams into on-device Moonshine as it arrives, so the
 *    text is ready the moment they stop; then [Listener.onCommand] gets clip + text.
 *  - [Mode.PAUSED]: audio is read and thrown away (while we speak, so we don't hear ourselves).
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
        fun onError(message: String)
    }

    enum class Mode { WAKE, COMMAND, PAUSED }

    @Volatile var mode = Mode.PAUSED
        private set
    @Volatile private var running = false
    @Volatile private var commandTimeoutMs = FIRST_TURN_TIMEOUT_MS
    @Volatile private var pendingMode: Mode? = null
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
    fun listenForFollowUp() { commandTimeoutMs = FOLLOW_UP_TIMEOUT_MS; pendingMode = Mode.COMMAND }

    fun waitForWakeWord() { pendingMode = Mode.WAKE }
    fun pause() { pendingMode = Mode.PAUSED }

    // ---- the loop ----------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun loop() {
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val model = Model(unpackModel().absolutePath)
        val wake = Recognizer(model, RATE.toFloat(), WAKE_GRAMMAR)
        var lastWakeHeard = ""
        // Live words so far: the end-of-speech check looks at how the sentence ends.
        var partialText = ""
        // The command itself goes to Moonshine, streaming: live words while talking, final text
        // the moment the speaker stops.
        fun beginCommand() {
            partialText = ""
            stt.setKeyterms(listOf("Updraft") + keyterms())
            stt.begin { partial ->
                val clean = SpeechToText.withoutWakeWord(partial)
                partialText = clean
                if (clean.isNotEmpty()) listener.onPartial(clean)
            }
        }
        // The last ~1.5 s of audio while waiting for the wake word: the second-stage check
        // re-hears it before we commit.
        val ring = ShortArray(RATE * PREROLL_MS / 1000)
        var ringPos = 0
        var ringFilled = false
        fun recentAudio(): ShortArray =
            if (!ringFilled) ring.copyOf(ringPos) else ShortArray(ring.size) { ring[(ringPos + it) % ring.size] }
        // Wake fired, second stage still checking: we already record, but stay silent until it passes.
        var wakeCheck: Future<Boolean>? = null
        var wakeCheckMs = 0
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME * 2) * 4,
        )
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "microphone unavailable" }
        rec.startRecording()
        Log.i(TAG, "hands-free on (say \"Hey Updraft\")")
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

        try {
            while (running) {
                pendingMode?.let { next ->
                    pendingMode = null
                    if (mode == Mode.COMMAND) stt.cancel()
                    wakeCheck = null
                    mode = next
                    wake.reset()
                    if (next == Mode.COMMAND) beginCommand()
                    command.reset(); heardSpeech = false; loudFrames = 0; quietMs = 0; commandMs = 0; vadQuietMs = 0
                    Log.i(TAG, "mode → $next")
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
                    Mode.WAKE -> {
                        for (i in 0 until n) { ring[ringPos] = frame[i]; ringPos = (ringPos + 1) % ring.size; if (ringPos == 0) ringFilled = true }
                        val text = if (wake.acceptWaveForm(frame, n)) wake.result else wake.partialResult
                        val said = JSONObject(text).let { it.optString("text").ifEmpty { it.optString("partial") } }
                        if (said.isNotEmpty() && said != lastWakeHeard && said != "[unk]") {
                            lastWakeHeard = said
                            Log.i(TAG, "wake listener heard: \"$said\" (peak $peak, noise ${noise.toInt()})")
                        }
                        if (isWakePhrase(said)) {
                            Log.i(TAG, "wake word: \"$said\" (peak $peak, noise ${noise.toInt()})")
                            wake.reset()
                            // Stage 2 re-hears the last 1.5 s with the bigger model. Meanwhile we
                            // already record the command, so nothing said right after is lost.
                            wakeCheck = if (stt.ready) stt.verifyWake(recentAudio()) else null
                            wakeCheckMs = 0
                            ringPos = 0; ringFilled = false
                            beginCommand()
                            mode = Mode.COMMAND
                            commandTimeoutMs = FIRST_TURN_TIMEOUT_MS
                            command.reset(); heardSpeech = false; loudFrames = 0; quietMs = 0; commandMs = 0; vadQuietMs = 0
                            if (wakeCheck == null) listener.onWake()
                        } else if (peak < noise * 2) {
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
                            if (!check.isDone && wakeCheckMs < WAKE_CHECK_MAX_MS) return@let
                            wakeCheck = null
                            val passed = !check.isDone || runCatching { check.get() }.getOrDefault(true)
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
                        val loud = commandMs > WAKE_TAIL_MS && peak >= maxOf(VoiceRecorder.SPEECH_LEVEL.toFloat(), noise * 3)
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
                            Log.i(TAG, "command audio ${commandMs}ms ($how), speech ${loudFrames * FRAME_MS}ms, noise ${noise.toInt()}, heard on-device: \"$text\"")
                            val wav = VoiceRecorder.wav(command.toByteArray())
                            debugDump?.invoke(wav)
                            listener.onCommand(wav, text, loudFrames * FRAME_MS)
                        } else if (gaveUp) {
                            Log.i(TAG, "command: gave up after ${commandMs}ms, no speech (loud frames $loudFrames, noise ${noise.toInt()}, last peak $peak)")
                            stt.cancel()
                            mode = Mode.WAKE
                            wake.reset()
                            listener.onNoCommand()
                        }
                    }
                }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            if (mode == Mode.COMMAND) stt.cancel()
            wake.close()
            model.close()
            mode = Mode.PAUSED
            Log.i(TAG, "hands-free off")
        }
    }

    /** Vosk needs real files, so the model ships in assets and is copied out once per version. */
    private fun unpackModel(): File {
        val dir = File(context.noBackupFilesDir, "vosk-en")
        val stamp = File(dir, ".version")
        if (stamp.exists() && stamp.readText() == MODEL_VERSION) return dir
        dir.deleteRecursively()
        copyAssetDir(ASSET_DIR, dir)
        stamp.writeText(MODEL_VERSION)
        return dir
    }

    private fun copyAssetDir(path: String, out: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            out.parentFile?.mkdirs()
            context.assets.open(path).use { input -> out.outputStream().use { input.copyTo(it) } }
            return
        }
        out.mkdirs()
        for (child in children) copyAssetDir("$path/$child", File(out, child))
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
        private const val END_OF_SPEECH_MS = 700
        /** Silero VAD agrees the line is over: a shorter pause is enough. */
        private const val VAD_END_OF_SPEECH_MS = 450
        /** The sentence ends on "and", "to", "that"...: they are still thinking. */
        private const val UNFINISHED_SPEECH_MS = 1_400
        /** VAD heard no speech this long, whatever the energy says (background noise). */
        private const val VAD_ONLY_END_MS = 1_200
        private const val FIRST_TURN_TIMEOUT_MS = 5_000
        private const val FOLLOW_UP_TIMEOUT_MS = 6_000
        /** Commands are short; anything longer is almost always background talk. */
        private const val MAX_COMMAND_MS = 12_000
        private const val PREROLL_MS = 1_600
        /** Longest we wait for the second-stage wake check before trusting the first stage. */
        private const val WAKE_CHECK_MAX_MS = 700
        private const val WAKE_TAIL_MS = 600
        private const val ASSET_DIR = "vosk-en"
        private const val MODEL_VERSION = "small-en-us-0.15"
        /**
         * A tiny grammar keeps false wakes down: anything else is "[unk]". The decoys give
         * near-miss speech ("update", "after", "draft") somewhere else to go than "up draft".
         */
        private const val WAKE_GRAMMAR = """["hey updraft", "updraft", "hey up draft", "up draft", "okay updraft",
            "update", "upgrade", "uplift", "after", "draft", "drafted", "laughed", "aircraft", "hey", "okay", "up", "the", "a", "[unk]"]"""

        private val WAKE = Regex("""(?:^|\s)(?:hey |okay )?up ?draft(?: \[unk\]){0,2}$""")

        /**
         * The wake phrase has to end what was heard (a command said straight after it shows up as
         * one or two "[unk]"); "draft" alone or "up draft the" doesn't count.
         */
        fun isWakePhrase(said: String): Boolean = WAKE.containsMatchIn(said.trim())

        private val UNFINISHED = Regex(
            """\b(and|or|but|to|that|the|a|an|for|with|of|on|in|at|by|from|about|my|is|are|saying|say|tell|message|send|call|text|search|play|open|set|book|order|pay|like|if|so|then|also|please|um|uh|hmm)[\s,.…]*$""",
            RegexOption.IGNORE_CASE,
        )

        /** The words so far end mid-sentence ("message Amit that"), so a pause isn't the end. */
        fun endsUnfinished(text: String): Boolean = text.isNotBlank() && (UNFINISHED.containsMatchIn(text) || text.trimEnd().endsWith(","))
    }
}
