package ai.updraft.app.voice

/**
 * Should we trust the on-device transcript, or have the cloud hear the audio again?
 *
 * The on-device model is English-only and tiny. On Hindi, Hinglish, strong accents or background
 * talk it doesn't fail quietly: it makes up fluent nonsense ("This is the way of the GPS. This is
 * the way of the GPS…"). These are the tell-tale signs, all cheap to check.
 */
object TranscriptCheck {

    enum class Verdict {
        /** Looks like a real command: safe to act on directly. */
        GOOD,
        /** Probably wrong: let the cloud model hear the audio. */
        DOUBTFUL,
        /** Nothing usable was said. */
        EMPTY,
    }

    data class Result(val verdict: Verdict, val reason: String)

    fun judge(text: String, speechMs: Int): Result {
        val words = text.lowercase().split(Regex("""[^\p{L}\p{N}']+""")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return Result(Verdict.EMPTY, "no words")
        // Only numbers ("1222 1222 1222"): noise, or a number said with nothing to do with it.
        if (words.all { w -> w.all { it.isDigit() } }) return Result(Verdict.DOUBTFUL, "numbers only")
        // Commands are short. Long text is someone else talking, or a hallucination.
        if (words.size > MAX_WORDS) return Result(Verdict.DOUBTFUL, "${words.size} words")
        // A repeated 3-word phrase is the classic speech-model loop.
        if (words.size >= 6) {
            val grams = words.windowed(3).map { it.joinToString(" ") }
            if (grams.size != grams.toSet().size) return Result(Verdict.DOUBTFUL, "repeats itself")
        }
        // People speak ~1.5-4.5 words a second. Far more words than speech time = made up;
        // far fewer = most of what was said wasn't understood (often another language).
        // A little slack for short clips ("Open YouTube" can count as under a second of loud speech).
        val secs = speechMs / 1000.0
        val most = 2 + secs * 6
        if (words.size > most) return Result(Verdict.DOUBTFUL, "${words.size} words in %.1f s of speech".format(secs))
        if (secs >= 2.5 && words.size / secs < 0.6) return Result(Verdict.DOUBTFUL, "too few words for the speech (%.1f/s)".format(words.size / secs))
        // Fragments the model emits for noise: "Yes.", "Okay", "Excuse me, shirt kind."
        if (words.size <= 2 && words.all { it in FILLER }) return Result(Verdict.EMPTY, "filler only")
        return Result(Verdict.GOOD, "ok")
    }

    private const val MAX_WORDS = 28
    private val FILLER = setOf("yes", "yeah", "no", "okay", "ok", "hmm", "um", "uh", "oh", "the", "a", "and", "so", "you", "thank", "thanks", "bye", "hello", "hi", "hey")
}
