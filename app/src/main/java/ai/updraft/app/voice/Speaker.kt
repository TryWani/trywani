package ai.updraft.app.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/** Speaks short replies with the phone's built-in text-to-speech. */
class Speaker(context: Context) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(context.applicationContext, this)
    @Volatile private var ready = false

    override fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        if (ready) tts.language = Locale.getDefault()
    }

    fun say(text: String) {
        if (ready && text.isNotBlank()) tts.speak(text.take(300), TextToSpeech.QUEUE_FLUSH, null, "updraft")
    }

    fun silence() { if (ready) tts.stop() }

    fun shutdown() = tts.shutdown()
}
