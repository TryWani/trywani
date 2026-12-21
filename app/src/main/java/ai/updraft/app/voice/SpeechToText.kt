package ai.updraft.app.voice

import ai.moonshine.voice.JNI
import ai.moonshine.voice.Transcript
import ai.moonshine.voice.TranscriberOption
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import ai.updraft.app.SafeLog
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * On-device speech-to-text with Moonshine Tiny Streaming (English, MIT, ~45 MB in assets).
 * Nothing leaves the phone.
 *
 * Built for latency: audio is transcribed *while* the user is still talking (the model caches
 * its encoder and decoder state between passes), so when they stop only the last fraction of a
 * second is left to decode and the final text is ready almost at once.
 *
 * All model work runs on one dedicated thread, so the microphone loop never waits on it.
 * One session at a time: [begin] → [feed]… → [finish] (or [cancel]).
 */
class SpeechToText(private val context: Context) {

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); r.run() }, "updraft-stt")
    }

    // Only touched on the worker thread.
    private var handle = -1
    private var stream = -1
    private var pendingSamples = 0
    private var lastPassMs = 0L
    private var lastText = ""
    private var passes = 0
    private var keyterms = ""
    private var onPartial: (String) -> Unit = {}

    /** Feeds queued but not yet given to the model: lets a busy worker skip straight to the newest audio. */
    private val queuedFeeds = AtomicInteger(0)
    /** Bumped by [begin] and [cancel]; work queued for an older session is dropped. */
    private val session = AtomicInteger(0)

    /**
     * Voice activity from Moonshine's built-in Silero VAD, refreshed on every live pass: true once
     * the current line is complete (the speaker paused) and no new line has started. The mic loop
     * uses it to end a command sooner and to ignore steady background noise.
     */
    @Volatile var speechPaused = false
        private set
    /** Live passes since [begin], so callers know the VAD state is fresh. */
    @Volatile var livePasses = 0
        private set

    @Volatile var ready = false
        private set
    @Volatile var loadError: String? = null
        private set

    /** Loads the model in the background and warms it up, so the first command is as fast as later ones. */
    fun load(): Future<*> = worker.submit {
        try {
            val started = SystemClock.elapsedRealtime()
            val dir = unpackModel() ?: run {
                // First run without bundled models: commands go to the cloud until it's here.
                loadError = "model still downloading"
                Log.i(TAG, "moonshine: model not downloaded yet; on-device speech starts when it is")
                ModelStore.whenReady(context, ModelStore.MOONSHINE) { load() }
                return@submit
            }
            JNI.ensureLibraryLoaded()
            val list = mutableListOf<Any>(
                // We decide when to run passes ourselves (see feed); don't let the engine hold them back.
                TranscriberOption("transcription_interval", "0.1"),
                // We keep our own copy of the audio; don't copy it back out of the engine.
                TranscriberOption("return_audio_data", "false"),
            )
            // How hard app and contact names pull the transcript. Measured on 8 commands with ~100
            // names: 4 fixes some names and leaves everything else intact; 5+ starts turning
            // ordinary words into app names ("Clock Clock Clock"). Names the hints miss are
            // still caught by the model hearing the audio (see Agent).
            list += TranscriberOption("keyterm_boost", KEYTERM_BOOST)
            val options = list.toTypedArray()
            handle = JNI.moonshineLoadTranscriberFromFiles(dir.absolutePath, JNI.MOONSHINE_MODEL_ARCH_TINY_STREAMING, options)
            check(handle >= 0) { "Moonshine failed to load (${JNI.moonshineErrorToString(handle)})" }
            val loadedMs = SystemClock.elapsedRealtime() - started
            // Warm-up: the first inference pays for ONNX Runtime's lazy setup. Pay it now, not mid-command.
            val warm = SystemClock.elapsedRealtime()
            transcribeNow(FloatArray(RATE) { i -> (kotlin.math.sin(i * 0.05) * 0.05).toFloat() })
            ready = true
            loadError = null
            Log.i(TAG, "moonshine ready: loaded in ${loadedMs}ms, warm-up ${SystemClock.elapsedRealtime() - warm}ms")
        } catch (e: Throwable) {
            loadError = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "moonshine load failed", e)
        }
    }

    /** Words worth biasing towards (app names): applied from the next session on. */
    fun setKeyterms(terms: List<String>) {
        val joined = terms.asSequence().map { it.replace(",", " ").trim() }.filter { it.length in 2..40 }
            .distinct().take(MAX_KEYTERMS).joinToString(",")
        worker.execute {
            if (handle < 0 || joined == keyterms) return@execute
            keyterms = joined
            val rc = JNI.moonshineTranscriberSetKeyterms(handle, joined)
            Log.i(TAG, "moonshine keyterms: ${joined.count { it == ',' } + 1} terms (rc $rc)")
        }
    }

    /** Starts a new utterance. [partial] gets the live transcript (on the STT thread; keep it short). */
    fun begin(partial: (String) -> Unit = {}) {
        val id = session.incrementAndGet()
        worker.execute {
            if (id != session.get() || handle < 0) return@execute
            closeStream()
            stream = JNI.moonshineCreateStream(handle, 0)
            JNI.moonshineStartStream(handle, stream)
            pendingSamples = 0
            lastPassMs = 0
            lastText = ""
            passes = 0
            speechPaused = false
            livePasses = 0
            onPartial = partial
        }
    }

    /** Adds 16 kHz mono PCM to the current utterance. Cheap on the calling (mic) thread. */
    fun feed(pcm: ShortArray, count: Int) {
        if (!ready) return
        val samples = FloatArray(count) { pcm[it] / 32768f }
        val id = session.get()
        queuedFeeds.incrementAndGet()
        worker.execute {
            val behind = queuedFeeds.decrementAndGet()
            if (id != session.get() || stream < 0) return@execute
            JNI.moonshineAddAudioToStream(handle, stream, samples, RATE, 0)
            pendingSamples += count
            // A pass has to cover at least as much audio as the last one took to compute, so a
            // slow phone batches up instead of falling further behind. Skip it while newer audio
            // is already waiting: that pass would be stale before it finished.
            val due = maxOf(UPDATE_SAMPLES.toLong(), lastPassMs * RATE / 1000)
            if (behind > 0 || pendingSamples < due) return@execute
            pendingSamples = 0
            val t0 = SystemClock.elapsedRealtime()
            val transcript = JNI.moonshineTranscribeStream(handle, stream, 0)
            val text = textOf(transcript)
            lastPassMs = SystemClock.elapsedRealtime() - t0
            passes++
            val last = transcript?.lines?.lastOrNull()
            speechPaused = last != null && last.isComplete
            livePasses = passes
            if (text.isNotEmpty() && text != lastText) { lastText = text; onPartial(text) }
        }
    }

    /**
     * Ends the utterance and returns its final text (blank if nothing was said).
     * Only the audio since the last live pass is left to decode, so this is quick.
     */
    fun finish(): Future<String> {
        val id = session.get()
        val requested = SystemClock.elapsedRealtime()
        return worker.submit<String> {
            if (id != session.get() || stream < 0) return@submit ""
            val t0 = SystemClock.elapsedRealtime()
            JNI.moonshineStopStream(handle, stream)
            val text = textOf(JNI.moonshineTranscribeStream(handle, stream, JNI.MOONSHINE_FLAG_FORCE_UPDATE))
            closeStream()
            val now = SystemClock.elapsedRealtime()
            SafeLog.i(TAG, "moonshine final in ${now - requested}ms (queue ${t0 - requested}ms, decode ${now - t0}ms, $passes live passes, last ${lastPassMs}ms): \"$text\"")
            text
        }
    }

    /** Blocking variant of [finish] for the mic thread: never waits forever on the model. */
    fun finishText(timeoutMs: Long = 3000): String =
        runCatching { finish().get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrElse { Log.w(TAG, "moonshine final timed out"); "" }

    /**
     * Second-stage wake check: transcribes the ~1.5 s before the wake listener fired and looks for
     * something that sounds like "Wani". The first stage (a tiny grammar) is fast but also says
     * "hey wah knee" for random speech; this rejects that in ~50-150 ms, before we chime.
     * Returns true when unsure (model not ready, timeout): a missed wake is worse than a rare false one.
     */
    fun verifyWake(pcm: ShortArray): Future<Boolean> {
        val samples = FloatArray(pcm.size) { pcm[it] / 32768f }
        return worker.submit<Boolean> {
            if (handle < 0) return@submit true
            val t0 = SystemClock.elapsedRealtime()
            val heard = transcribeNow(samples)
            // Nothing intelligible in 1.5 s of quiet audio isn't a wake word: it's background
            // murmur (seen in testing: two false wakes, both heard as ""). Loud but unclear may
            // be an accent the tiny model can't spell, so that still passes.
            val peak = pcm.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
            val ok = if (heard.isBlank()) peak >= LOUD_UNCLEAR_WAKE else soundsLikeWake(heard)
            SafeLog.i(TAG, "wake check ${if (ok) "passed" else "REJECTED"} in ${SystemClock.elapsedRealtime() - t0}ms: \"$heard\"")
            ok
        }
    }

    /** Drops the current utterance. */
    fun cancel() {
        session.incrementAndGet()
        worker.execute { closeStream() }
    }

    /** Transcribes a whole 16 kHz mono WAV at once (debug bridge, tests). Blocking. */
    fun transcribeWav(wav: ByteArray): String {
        val pcm = java.nio.ByteBuffer.wrap(wav, 44, wav.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = FloatArray(pcm.limit()) { pcm.get(it) / 32768f }
        return worker.submit<String> {
            if (handle < 0) return@submit ""
            val t0 = SystemClock.elapsedRealtime()
            transcribeNow(samples).also {
                SafeLog.i(TAG, "moonshine clip ${samples.size * 1000 / RATE}ms → ${SystemClock.elapsedRealtime() - t0}ms: \"$it\"")
            }
        }.get(10, TimeUnit.SECONDS)
    }

    fun close() {
        session.incrementAndGet()
        worker.execute {
            closeStream()
            if (handle >= 0) JNI.moonshineFreeTranscriber(handle)
            handle = -1
            ready = false
        }
        worker.shutdown()
    }

    // ---- worker thread only ---------------------------------------------------

    private fun transcribeNow(samples: FloatArray): String {
        val s = JNI.moonshineCreateStream(handle, 0)
        try {
            JNI.moonshineStartStream(handle, s)
            var i = 0
            while (i < samples.size) {
                val n = minOf(UPDATE_SAMPLES, samples.size - i)
                JNI.moonshineAddAudioToStream(handle, s, samples.copyOfRange(i, i + n), RATE, 0)
                i += n
            }
            JNI.moonshineStopStream(handle, s)
            return textOf(JNI.moonshineTranscribeStream(handle, s, JNI.MOONSHINE_FLAG_FORCE_UPDATE))
        } finally {
            JNI.moonshineFreeStream(handle, s)
        }
    }

    private fun closeStream() {
        if (stream >= 0 && handle >= 0) {
            runCatching { JNI.moonshineStopStream(handle, stream) }
            JNI.moonshineFreeStream(handle, stream)
        }
        stream = -1
    }

    private fun textOf(t: Transcript?): String =
        t?.lines.orEmpty().mapNotNull { it.text?.trim()?.takeIf(String::isNotEmpty) }.joinToString(" ")

    /** ONNX Runtime wants real files: the model dir from the APK or the first-run download, or null if not here yet. */
    private fun unpackModel(): File? = ModelStore.dir(context, ModelStore.MOONSHINE)

    companion object {
        private const val TAG = "Updraft"
        const val RATE = 16_000
        /** Live passes every 200 ms of speech: the transcript keeps up, the final decode stays tiny. */
        private const val UPDATE_SAMPLES = RATE / 5
        private const val MAX_KEYTERMS = 200
        private const val KEYTERM_BOOST = "4"
        private const val ASSET_DIR = "moonshine-en"
        private const val MODEL_VERSION = "tiny-streaming-en/quantized_26_11_02"

        private val WAKE_PREFIX = Regex("""^\s*(?:(?:hey|hi|okay|ok)[,\s]+)?(?:wa+h?\s*-?\s*n(?:ee|i|ie|y)|wan+(?:ee|i|ie|y)|va+ni|wah?\s+knee|won\s+knee)\b[\s,.!?:;-]*""", RegexOption.IGNORE_CASE)

        /** A lone leading fragment ("8.", "Nee,") before the real command: the tail end of the wake word. */
        private val STRAY_LEAD = Regex("""^\s*[\w']{1,8}[.,!?]\s+(?=\S+\s+\S)""")

        /** Loose on purpose: accents vary, and the tiny model spells the name many ways. */
        /** Peak level above which an unclear wake clip still counts (someone spoke up at the phone). */
        private const val LOUD_UNCLEAR_WAKE = 6000

        /** Ways the tiny model spells "Wani": Wani, Wanee, Wanny, Vani, Vaani, Wah knee, Juani, Johnny… */
        private val WAKE_SOUNDS = Regex(
            """\b(?:w|v|wh|j|y)u?a+h?\s*-?\s*n+(?:i|ee|ie|y|ey|e)\b|\b(?:wah|wan|won|wa|va)\s+(?:knee|ni|nee)\b|\bwan(?:i|ee|ie|ny)|\bjohnn?y\b|\bwonn?(?:y|ie)\b|\bbonn?(?:y|ie)\b""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Did a short clip sound like the wake word? Lenient on purpose: accents vary and the tiny
         * model spells the name many ways ("Hey, uptra."). Empty = unsure, so yes.
         */
        fun soundsLikeWake(text: String): Boolean {
            val t = text.trim()
            if (t.isEmpty()) return true
            if (WAKE_SOUNDS.containsMatchIn(t)) return true
            // A few unclear words around a greeting ("Hey, after."): could be an accent; let it through.
            val words = t.split(Regex("""\s+""")).count { it.any(Char::isLetter) }
            return words <= 4 && Regex("""\b(hey|hi|hay|ok|okay)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)
        }

        /** The wake word is often still being said when the command starts recording. */
        fun withoutWakeWord(text: String): String = text.replace(WAKE_PREFIX, "").replace(STRAY_LEAD, "").trim()
    }
}
