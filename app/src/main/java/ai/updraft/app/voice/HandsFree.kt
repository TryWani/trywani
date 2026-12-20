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
 *    the speaker stops talking, then hand the clip to [Listener.onCommand].
 *  - [Mode.PAUSED]: audio is read and thrown away (while we speak, so we don't hear ourselves).
 *
 * Callbacks run on the mic thread; keep them short.
 */
class HandsFree(
    private val context: Context,
    private val listener: Listener,
    /** Exact phrases worth recognizing offline, e.g. "open youtube" for every installed app. */
    private val quickPhrases: () -> List<String> = { emptyList() },
) {

    interface Listener {
        fun onWake()
        /** [quickText] is the offline recognizer's guess (English only, may be rough). */
        fun onCommand(wav: ByteArray, quickText: String)
        /** Live words while the user is talking, for the on-screen transcript. */
        fun onPartial(text: String)
        /** Command mode ended without speech (timeout or cancel). */
        fun onNoCommand()
        fun onLevel(level: Float)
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
        // Full-vocabulary recognizer for the command itself: gives a live transcript and lets
        // simple commands ("open YouTube") run without waiting for the cloud.
        val dictation = Recognizer(model, RATE.toFloat())
        var lastPartial = ""
        var lastWakeHeard = ""
        // Same audio against a closed list of phrases ("open chrome"): far more accurate for
        // those, and anything else comes out as [unk] so we know to ask the cloud instead.
        var phrases: Recognizer? = null
        fun freshPhrases() {
            phrases?.close()
            val list = quickPhrases().map { it.lowercase().replace(Regex("[^a-z ]"), " ").replace(Regex(" +"), " ").trim() }
                .filter { it.isNotEmpty() }.distinct()
            phrases = if (list.isEmpty()) null
                else Recognizer(model, RATE.toFloat(), org.json.JSONArray(list + "[unk]").toString())
        }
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

        try {
            while (running) {
                pendingMode?.let { next ->
                    pendingMode = null
                    mode = next
                    wake.reset(); dictation.reset(); lastPartial = ""
                    if (next == Mode.COMMAND) freshPhrases()
                    command.reset(); heardSpeech = false; loudFrames = 0; quietMs = 0; commandMs = 0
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
                        val text = if (wake.acceptWaveForm(frame, n)) wake.result else wake.partialResult
                        val said = JSONObject(text).let { it.optString("text").ifEmpty { it.optString("partial") } }
                        if (said.isNotEmpty() && said != lastWakeHeard && said != "[unk]") {
                            lastWakeHeard = said
                            Log.i(TAG, "wake listener heard: \"$said\" (peak $peak, noise ${noise.toInt()})")
                        }
                        if (WAKE_WORDS.any { said.contains(it) }) {
                            Log.i(TAG, "wake word: \"$said\"")
                            wake.reset(); dictation.reset(); lastPartial = ""
                            freshPhrases()
                            mode = Mode.COMMAND
                            commandTimeoutMs = FIRST_TURN_TIMEOUT_MS
                            command.reset(); heardSpeech = false; loudFrames = 0; quietMs = 0; commandMs = 0
                            listener.onWake()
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
                        phrases?.acceptWaveForm(frame, n)
                        if (!dictation.acceptWaveForm(frame, n)) {
                            val partial = JSONObject(dictation.partialResult).optString("partial")
                            if (partial.isNotEmpty() && partial != lastPartial) { lastPartial = partial; listener.onPartial(partial) }
                        }

                        // The first moments are the tail of "…draft" (the wake word fires while it is
                        // still being said) and our own "ding": recorded, but not counted as the command.
                        val loud = commandMs > WAKE_TAIL_MS && peak >= maxOf(VoiceRecorder.SPEECH_LEVEL.toFloat(), noise * 3)
                        if (loud) { loudFrames++; quietMs = 0 } else quietMs += FRAME_MS
                        if (loudFrames >= 3) heardSpeech = true

                        val finished = heardSpeech && quietMs >= END_OF_SPEECH_MS
                        val gaveUp = !heardSpeech && commandMs >= commandTimeoutMs
                        if (finished || commandMs >= MAX_COMMAND_MS) {
                            mode = Mode.PAUSED // the service decides what comes next
                            val rough = JSONObject(dictation.finalResult).optString("text")
                            val exact = phrases?.let { JSONObject(it.finalResult).optString("text") }.orEmpty()
                            // Trust the phrase list only if the whole utterance was one known phrase.
                            // A leading [unk] is usually the tail of "Hey Updraft"; anything after the
                            // phrase means there's more to the command, so that goes to the cloud.
                            val core = exact.split(' ').dropWhile { it == "[unk]" }.joinToString(" ")
                            val quick = if (core.isNotEmpty() && "[unk]" !in core) core else ""
                            Log.i(TAG, "command audio ${commandMs}ms (${if (finished) "silence after speech" else "hit max length"}), noise ${noise.toInt()}, dictation: \"$rough\", phrase: \"$exact\"")
                            debugDump?.invoke(VoiceRecorder.wav(command.toByteArray()))
                            listener.onCommand(VoiceRecorder.wav(command.toByteArray()), quick)
                        } else if (gaveUp) {
                            Log.i(TAG, "command: gave up after ${commandMs}ms, no speech (loud frames $loudFrames, noise ${noise.toInt()}, last peak $peak, partial \"$lastPartial\")")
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
            wake.close()
            dictation.close()
            phrases?.close()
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
        /** Silence after speech that ends a command. Short = snappy; too short cuts people off. */
        private const val END_OF_SPEECH_MS = 1200
        private const val FIRST_TURN_TIMEOUT_MS = 5_000
        private const val FOLLOW_UP_TIMEOUT_MS = 6_000
        private const val MAX_COMMAND_MS = 15_000
        private const val WAKE_TAIL_MS = 600
        private const val ASSET_DIR = "vosk-en"
        private const val MODEL_VERSION = "small-en-us-0.15"
        private val WAKE_WORDS = listOf("updraft", "up draft")
        /** A tiny grammar keeps false wakes down: anything else is "[unk]". */
        private const val WAKE_GRAMMAR = """["hey updraft", "updraft", "hey up draft", "up draft", "[unk]"]"""
    }
}
