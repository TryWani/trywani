package ai.updraft.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRulesTest {

    @Test fun `wake phrase must end what was heard`() {
        assertTrue(HandsFree.isWakePhrase("hey updraft"))
        assertTrue(HandsFree.isWakePhrase("hey up draft"))
        assertTrue(HandsFree.isWakePhrase("updraft"))
        // Said straight into the command: the rest shows up as [unk].
        assertTrue(HandsFree.isWakePhrase("updraft [unk]"))
        assertTrue(HandsFree.isWakePhrase("[unk] [unk] up draft"))
    }

    @Test fun `near misses and background words do not wake`() {
        // Heard from the background sentence "...send the draft to the team..." in testing.
        assertFalse(HandsFree.isWakePhrase("[unk] draft the [unk]"))
        assertFalse(HandsFree.isWakePhrase("[unk] drafted"))
        assertFalse(HandsFree.isWakePhrase("draft"))
        assertFalse(HandsFree.isWakePhrase("update"))
        assertFalse(HandsFree.isWakePhrase("hey up"))
        assertFalse(HandsFree.isWakePhrase(""))
    }

    @Test fun `unfinished sentences wait for more`() {
        assertTrue(HandsFree.endsUnfinished("Open WhatsApp and message Amit that"))
        assertTrue(HandsFree.endsUnfinished("Set a timer for"))
        assertTrue(HandsFree.endsUnfinished("Search for biryani and,"))
        assertFalse(HandsFree.endsUnfinished("Open YouTube."))
        assertFalse(HandsFree.endsUnfinished("Turn on the flashlight"))
        assertFalse(HandsFree.endsUnfinished(""))
    }

    @Test fun `second stage wake check accepts accents and rejects other speech`() {
        assertTrue(SpeechToText.soundsLikeWake("Hey updraft."))
        assertTrue(SpeechToText.soundsLikeWake("Hey, uptra."))       // real on-device output
        assertTrue(SpeechToText.soundsLikeWake("Hey, up to wrap."))  // real on-device output
        assertTrue(SpeechToText.soundsLikeWake(""))                  // unsure = let it through
        assertFalse(SpeechToText.soundsLikeWake("We should finish the quarterly report before Friday."))
        assertFalse(SpeechToText.soundsLikeWake("That doesn't actually have that level of power."))
    }

    @Test fun `wake word is stripped from the command`() {
        assertEquals("open YouTube", SpeechToText.withoutWakeWord("Hey Updraft, open YouTube"))
        assertEquals("Open settings", SpeechToText.withoutWakeWord("8. Open settings"))
    }
}
