package ai.updraft.app.agent

/**
 * When a step should go to the strong model instead of the fast one. The fast model is right
 * most of the time; these are the signs it is lost (the 27 s "Battery care" detour on a
 * Motorola hit "same screen again" after backing out). One rescue step costs a few seconds;
 * a wandering task costs ten steps.
 */
object Escalation {

    data class Signals(
        /** An action in the last batch failed. */
        val lastFailed: Boolean = false,
        /** Steps in a row whose actions changed nothing on screen. */
        val noEffectInARow: Int = 0,
        /** The last "done" was rejected by the verifier. */
        val doneRejected: Boolean = false,
        /** The screen now is one we already saw earlier in this task (we came back to it). */
        val screenSeenBefore: Boolean = false,
        /** The model itself asked for a screenshot: it can't make sense of the element list. */
        val modelAskedToLook: Boolean = false,
    )

    /** Why to escalate this step, or null to stay on the fast model. */
    fun reason(s: Signals): String? = when {
        s.doneRejected -> "done was rejected"
        s.lastFailed -> "an action failed"
        s.noEffectInARow >= 2 -> "no visible effect twice"
        s.screenSeenBefore -> "back on a screen seen before"
        s.modelAskedToLook -> "model asked for a screenshot"
        else -> null
    }

    /**
     * True if [screen] came up at an earlier step but isn't simply the previous screen again
     * (that case is "no effect", counted separately). [earlier]: screens seen before, oldest
     * first, not including [screen] itself.
     */
    fun <T> cameBack(screen: T, earlier: List<T>): Boolean =
        earlier.size >= 2 && earlier.last() != screen && screen in earlier.dropLast(1)
}
