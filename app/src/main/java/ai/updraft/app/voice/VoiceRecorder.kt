package ai.updraft.app.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Push-to-talk recorder: 16 kHz mono 16-bit PCM, returned as a WAV file in memory.
 * [onLevel] gets a 0..1 loudness value ~20x/second for the mic animation.
 */
class VoiceRecorder(private val onLevel: (Float) -> Unit = {}) {
    @Volatile private var recording = false
    private var worker: Thread? = null
    private val pcm = ByteArrayOutputStream()
    @Volatile var peak = 0
        private set

    @SuppressLint("MissingPermission") // checked by the caller
    fun start(): Boolean {
        if (recording) return true
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return false
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 4,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }
        pcm.reset()
        peak = 0
        recording = true
        rec.startRecording()
        worker = thread(name = "updraft-mic") {
            val buf = ShortArray(RATE / 20) // 50 ms
            val bytes = ByteBuffer.allocate(buf.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            try {
                while (recording && pcm.size() < MAX_BYTES) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var max = 0
                    bytes.clear()
                    for (i in 0 until n) { bytes.putShort(buf[i]); max = maxOf(max, abs(buf[i].toInt())) }
                    synchronized(pcm) { pcm.write(bytes.array(), 0, n * 2) }
                    peak = maxOf(peak, max)
                    onLevel((max / 12000f).coerceIn(0f, 1f))
                }
            } finally {
                runCatching { rec.stop() }
                rec.release()
            }
        }
        return true
    }

    /** Stops and returns the recording as WAV, or null if it was too short to be speech. */
    fun stop(): ByteArray? {
        if (!recording) return null
        recording = false
        worker?.join(1000)
        worker = null
        val data = synchronized(pcm) { pcm.toByteArray() }
        if (data.size < RATE * 2 * MIN_SECONDS) return null
        return wav(data)
    }

    val isRecording: Boolean get() = recording

    companion object {
        const val RATE = 16_000
        private const val MAX_BYTES = RATE * 2 * 30 // 30 seconds
        private const val MIN_SECONDS = 0.3

        /**
         * How much of a WAV clip is actual voice: the number of 50 ms frames loud enough to be
         * speech. Below a few frames there is nothing to transcribe - and transcription models
         * happily invent a plausible command ("call mom") out of silence, so we must not ask.
         */
        fun speechFrames(wav: ByteArray, threshold: Int = SPEECH_LEVEL): Int {
            val samples = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val frame = RATE / 20
            var loud = 0
            var i = 0
            while (i < samples.limit()) {
                var max = 0
                val end = minOf(i + frame, samples.limit())
                for (j in i until end) max = maxOf(max, abs(samples.get(j).toInt()))
                if (max >= threshold) loud++
                i = end
            }
            return loud
        }

        /** Peak amplitude (of 32767) that counts as someone talking near the phone. */
        const val SPEECH_LEVEL = 1800
        /** At least this many loud 50 ms frames (~0.25 s of voice) before we transcribe. */
        const val MIN_SPEECH_FRAMES = 5

        fun wav(pcm: ByteArray, rate: Int = RATE): ByteArray {
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
                putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(pcm.size)
            }
            return header.array() + pcm
        }
    }
}
