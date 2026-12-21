package ai.updraft.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * "Talk now": a short rising two-note chime and a light haptic tap. Played the moment the mic opens for a command, so people know when to start speaking.
 * The chime is synthesised once (no asset); it is short and quiet enough that the command
 * recorder ignores it (the first moments of a command are never counted as speech).
 */
class Cue(context: Context) {

    private val vibrator: Vibrator? =
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator?.takeIf { it.hasVibrator() }

    private val chime: AudioTrack? = runCatching { buildChime() }
        .onFailure { Log.w(TAG, "chime unavailable: ${it.message}") }.getOrNull()

    /** The mic is open: chime + haptic. [soft]: a follow-up turn, a lighter tap. */
    fun listening(soft: Boolean = false) {
        haptic(soft)
        chime?.let { t ->
            runCatching {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop()
                t.reloadStaticData()
                t.setVolume(if (soft) 0.55f else 0.85f)
                t.play()
            }
        }
    }

    private fun haptic(soft: Boolean) {
        val v = vibrator ?: return
        val effect = if (v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, if (soft) 0.5f else 0.9f)
                .compose()
        } else {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        }
        runCatching {
            // Accessibility usage: still allowed while another app is in front.
            if (Build.VERSION.SDK_INT >= 33) {
                v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ACCESSIBILITY))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY).build())
            }
        }
    }

    fun release() { chime?.release() }

    /** Two soft bell-like notes (C6 → G6), ~0.3 s, with a quick fade so nothing clicks. */
    private fun buildChime(): AudioTrack {
        val rate = 44_100
        val notes = listOf(0.000 to 1046.5, 0.085 to 1568.0)
        val total = (rate * 0.32).toInt()
        val pcm = ShortArray(total)
        for (i in 0 until total) {
            val t = i.toDouble() / rate
            var s = 0.0
            for ((start, f) in notes) {
                val dt = t - start
                if (dt < 0) continue
                val attack = min(1.0, dt / 0.006)
                val env = attack * exp(-dt * 13.0)
                // Fundamental plus a little octave and fifth above, for a bell-ish ring.
                s += env * (sin(2 * PI * f * dt) + 0.28 * sin(2 * PI * f * 2 * dt) + 0.10 * sin(2 * PI * f * 3 * dt))
            }
            val tail = min(1.0, (total - i) / (rate * 0.02)) // fade the last 20 ms
            pcm[i] = (s * tail * 0.22 * Short.MAX_VALUE).toInt().coerceIn(-32767, 32767).toShort()
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        track.write(pcm, 0, pcm.size)
        return track
    }

    private companion object { const val TAG = "Updraft" }
}
