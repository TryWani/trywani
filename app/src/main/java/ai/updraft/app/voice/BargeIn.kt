package ai.updraft.app.voice

/**
 * Is the user talking over our reply, or is the mic just hearing our own voice?
 *
 * Pure: one 50 ms mic frame (its peak) in, the next [State] out. The echo canceller removes most
 * of our voice, but not all of it on every phone, so while we play a frame only counts as the
 * user when it is well above both the echo we have been hearing and the room noise, and only a
 * sustained run of such frames stops playback. Unsure always means "keep playing".
 */
object BargeIn {
    const val FRAME_MS = 50
    /** The user must be clearly loud this long before we stop talking. */
    const val SUSTAIN_MS = 250
    /** Loud this long: start sending the mic to Live, so the server can hear (and interrupt) too. */
    const val SEND_MS = 100
    /** The echo canceller adapts in the first moments of a reply: learn how loud we sound, never stop. */
    const val SETTLE_MS = 300
    /** Never below this peak (of 32767): twice what counts as speech when we are silent. */
    const val MIN_LEVEL = VoiceRecorder.SPEECH_LEVEL * 2
    /** How far above our own echo (and the room) the user has to be. */
    const val ECHO_MARGIN = 2.5f
    const val NOISE_MARGIN = 4f
    /**
     * Per frame: the echo level halves in about 1.7 s once our voice gets quieter (the canceller
     * converging). Slow, so a pause mid-reply doesn't drop the bar under the next sentence's echo.
     */
    private const val ECHO_DECAY = 0.98f

    data class State(
        /** How long our reply has been playing. */
        val playedMs: Int = 0,
        /** How loud our own voice comes back into the mic (after echo cancelling): recent peaks, slowly decaying. */
        val echo: Float = 0f,
        /** Leaky count of loud time: +50 ms per loud frame, -50 ms per quiet one. */
        val loudMs: Int = 0,
        /** Forward the mic to Live (it may be the user). */
        val sending: Boolean = false,
        val threshold: Float = MIN_LEVEL.toFloat(),
    ) {
        /** Stop playback: the user is talking. */
        val stop: Boolean get() = playedMs > SETTLE_MS && loudMs >= SUSTAIN_MS
    }

    fun threshold(echo: Float, noise: Float): Float =
        maxOf(MIN_LEVEL.toFloat(), echo * ECHO_MARGIN, noise * NOISE_MARGIN)

    fun step(s: State, peak: Int, noise: Float): State {
        val played = s.playedMs + FRAME_MS
        if (played <= SETTLE_MS) {
            // Every frame here is taken as echo: the user rarely talks over the first word.
            val echo = maxOf(peak.toFloat(), s.echo * ECHO_DECAY)
            return State(played, echo, 0, false, threshold(echo, noise))
        }
        val limit = threshold(s.echo, noise)
        val loud = peak >= limit
        val loudMs = if (loud) s.loudMs + FRAME_MS else maxOf(0, s.loudMs - FRAME_MS)
        // Only frames that aren't loud count as echo, so the user's voice doesn't raise the bar.
        val echo = if (loud) s.echo else maxOf(peak.toFloat(), s.echo * ECHO_DECAY)
        val sending = loudMs >= SEND_MS || (s.sending && loudMs > 0)
        return State(played, echo, loudMs, sending, limit)
    }
}
