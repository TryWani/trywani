package ai.updraft.app.voice

import ai.moonshine.voice.JNI
import ai.moonshine.voice.Transcript
import ai.moonshine.voice.TranscriberOption
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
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

    @Volatile var ready = false
        private set
    @Volatile var loadError: String? = null
        private set

    /** Loads the model in the background and warms it up, so the first command is as fast as later ones. */
    fun load(): Future<*> = worker.submit {
        try {
            val started = SystemClock.elapsedRealtime()
            val dir = unpackModel()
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
            val text = textOf(JNI.moonshineTranscribeStream(handle, stream, 0))
            lastPassMs = SystemClock.elapsedRealtime() - t0
            passes++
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
            Log.i(TAG, "moonshine final in ${now - requested}ms (queue ${t0 - requested}ms, decode ${now - t0}ms, $passes live passes, last ${lastPassMs}ms): \"$text\"")
            text
        }
    }

    /** Blocking variant of [finish] for the mic thread: never waits forever on the model. */
    fun finishText(timeoutMs: Long = 3000): String =
        runCatching { finish().get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrElse { Log.w(TAG, "moonshine final timed out"); "" }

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
                Log.i(TAG, "moonshine clip ${samples.size * 1000 / RATE}ms → ${SystemClock.elapsedRealtime() - t0}ms: \"$it\"")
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

    /** ONNX Runtime wants real files, so the model ships in assets and is copied out once per version. */
    private fun unpackModel(): File {
        val dir = File(context.noBackupFilesDir, ASSET_DIR)
        val stamp = File(dir, ".version")
        if (stamp.exists() && stamp.readText() == MODEL_VERSION) return dir
        dir.deleteRecursively()
        dir.mkdirs()
        for (name in context.assets.list(ASSET_DIR).orEmpty()) {
            context.assets.open("$ASSET_DIR/$name").use { input -> File(dir, name).outputStream().use { input.copyTo(it, 1 shl 16) } }
        }
        stamp.writeText(MODEL_VERSION)
        return dir
    }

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

        /** A lone leading fragment ("8.", "Aft,") before the real command: the tail end of "…draft". */
        private val STRAY_LEAD = Regex("""^\s*[\w']{1,8}[.,!?]\s+(?=\S+\s+\S)""")

        /** The wake word is often still being said when the command starts recording. */
        fun withoutWakeWord(text: String): String = text.replace(WAKE_PREFIX, "").replace(STRAY_LEAD, "").trim()

        /** Longest command clip worth acting on; past this it's a TV, a conversation, or noise. */
        const val MAX_CLIP_MS = 10_000

        /**
         * Why this transcript is noise and not a command, or null if it looks real. Speech models
         * fed noise or long chatter loop ("the the the", "I'm going to I'm going to…") or produce
         * more words than anyone can say in the time. Catching that here answers in milliseconds
         * instead of sending it to the cloud model and waiting ~10 s for a confused reply.
         */
        fun nonsense(text: String, clipMs: Int): String? {
            if (clipMs > MAX_CLIP_MS) return "over ${MAX_CLIP_MS / 1000}s of audio"
            val words = text.lowercase().split(Regex("""[^\p{L}\p{N}']+""")).filter { it.isNotEmpty() }
            if (words.size > MAX_WORDS) return "too long (${words.size} words)"
            // The clip includes the wake-word tail and the silence that ended it.
            val speechSec = ((clipMs - 1100).coerceAtLeast(1000)) / 1000.0
            if (words.size >= 8 && words.size / speechSec > MAX_WORDS_PER_SEC) return "too many words for the audio (${words.size} in ${"%.1f".format(speechSec)}s)"
            // The same word three times in a row ("no no no" is not a command either).
            for (i in 2 until words.size) if (words[i] == words[i - 1] && words[i] == words[i - 2]) return "repeats \"${words[i]}\""
            // A phrase of 2-5 words said three or more times.
            for (n in 2..5) {
                if (words.size < n * 3) break
                val counts = HashMap<String, Int>()
                for (i in 0..words.size - n) {
                    val key = words.subList(i, i + n).joinToString(" ")
                    if (counts.merge(key, 1, Int::plus)!! >= 3) return "repeats \"$key\""
                }
            }
            // Mostly the same few words over and over.
            if (words.size >= 12 && words.toSet().size * 3 < words.size) return "repetitive"
            return null
        }

        private const val MAX_WORDS = 45
        /** Fast talkers manage ~4 words a second; more than that is the model making things up. */
        private const val MAX_WORDS_PER_SEC = 6.0
    }
}
