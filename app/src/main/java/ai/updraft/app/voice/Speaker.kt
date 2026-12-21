package ai.updraft.app.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Speaks short replies with the phone's built-in text-to-speech. */
class Speaker(context: Context) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(context.applicationContext, this)
    @Volatile private var ready = false
    @Volatile private var onFinished: (() -> Unit)? = null

    override fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        if (!ready) return
        tts.language = Locale.getDefault()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) = finished()
            @Deprecated("Deprecated in Java") override fun onError(id: String?) = finished()
            override fun onError(id: String?, code: Int) = finished()
            override fun onStop(id: String?, interrupted: Boolean) = finished()
        })
    }

    private fun finished() {
        val callback = onFinished
        onFinished = null
        callback?.invoke()
    }

    /** Speaks [text]; [then] runs (on a TTS thread) when it's over, interrupted, or skipped. */
    fun say(text: String, then: (() -> Unit)? = null) {
        if (!ready || text.isBlank()) { then?.invoke(); return }
        onFinished = then
        tts.speak(text.take(300), TextToSpeech.QUEUE_FLUSH, null, "updraft")
    }

    /** Stops talking. [dropCallback]: the `then` of [say] must not run (something else takes over). */
    fun silence(dropCallback: Boolean = false) {
        if (dropCallback) onFinished = null
        if (ready) tts.stop()
    }

    fun shutdown() = tts.shutdown()
}
