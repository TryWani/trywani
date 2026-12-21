package ai.updraft.app.voice

import ai.updraft.app.voice.TranscriptCheck.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

/** Real transcripts from the phone (2026-12-21 voice test), and what we must decide for each. */
class TranscriptCheckTest {
    private fun verdict(text: String, speechMs: Int) = TranscriptCheck.judge(text, speechMs).verdict

    @Test fun `clear commands are trusted`() {
        assertEquals(Verdict.GOOD, verdict("Open YouTube.", 750))
        assertEquals(Verdict.GOOD, verdict("Set a timer for 5 minutes.", 1550))
        assertEquals(Verdict.GOOD, verdict("Open WhatsApp and message Amit Rai that I will be coming today by around 2", 4300))
    }

    @Test fun `a looping hallucination is doubted`() {
        val loop = "In open water, mouseboard leaves are still open. This is the way of the GPS. This is the way of the GPS. This is the way of the GPS."
        assertEquals(Verdict.DOUBTFUL, verdict(loop, 9000))
    }

    @Test fun `far too many words for the speech is doubted`() {
        assertEquals(Verdict.DOUBTFUL, verdict("This is the first time I have seen this and if you are not able to do it", 1500))
    }

    @Test fun `a sentence from a split second of speech is doubted`() {
        // Real: "open YouTube" from across the room came out as this, with 400 ms of loud speech.
        assertEquals(Verdict.DOUBTFUL, verdict("Putting you to I'm not so good at that. Mm-hmm.", 400))
    }

    @Test fun `long rambles are doubted`() {
        val ramble = (1..30).joinToString(" ") { "word$it" }
        assertEquals(Verdict.DOUBTFUL, verdict(ramble, 9000))
    }

    @Test fun `noise fragments are empty`() {
        assertEquals(Verdict.EMPTY, verdict("Okay", 400))
        assertEquals(Verdict.EMPTY, verdict("Yes.", 300))
        assertEquals(Verdict.EMPTY, verdict("", 0))
    }

    @Test fun `numbers alone are doubted`() {
        // Real: background noise during a task came out as this and cancelled the task.
        assertEquals(Verdict.DOUBTFUL, verdict("1222 1222 1222 122", 850))
    }
}
