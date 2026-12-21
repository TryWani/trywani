package ai.updraft.app.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Streams the assistant's spoken reply (PCM16 mono, 24 kHz) as it arrives. [whenDone] fires
 * once everything queued so far has actually been heard, so the mic can reopen without
 * hearing the tail of our own voice.
 */
class AudioOut(private val rate: Int = 24_000) {
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), rate / 2))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var framesWritten = 0L
    @Volatile private var onDone: (() -> Unit)? = null
    @Volatile private var running = true
    @Volatile var playing = false
        private set
    /** Bumped by [stop]: a chunk taken before the stop must not be written after it. */
    @Volatile private var cut = 0

    private val writer = thread(name = "updraft-audio-out", isDaemon = true) {
        while (running) {
            val gen = cut
            val chunk = queue.poll(60, TimeUnit.MILLISECONDS)
            if (chunk != null) {
                if (gen != cut) continue
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                playing = true
                track.write(chunk, 0, chunk.size)
                framesWritten += chunk.size / 2
                continue
            }
            val done = onDone ?: continue
            // Queue empty: wait until the speaker has played every frame we wrote.
            if (framesWritten == 0L || track.playbackHeadPosition.toLong() >= framesWritten - rate / 50) {
                onDone = null
                playing = false
                done()
            }
        }
    }

    fun play(pcm: ByteArray) { if (running) queue.put(pcm) }

    /** Calls [done] (on the audio thread) once all queued audio has been played. */
    fun whenDone(done: () -> Unit) { onDone = done }

    /** Cut the reply off now (stop, barge-in): whatever is queued or buffered is dropped. */
    fun stop() {
        cut++
        queue.clear()
        onDone = null
        playing = false
        runCatching { track.pause(); track.flush() }
        framesWritten = 0
        runCatching { track.stop() }
    }

    fun release() {
        running = false
        stop()
        writer.join(300)
        track.release()
    }
}
