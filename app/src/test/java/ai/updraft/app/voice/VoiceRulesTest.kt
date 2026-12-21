package ai.updraft.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceRulesTest {

    @Test fun `wake phrase must end what was heard`() {
        // "Wani" isn't in the wake model's vocabulary; it comes out as "wah knee" and near spellings.
        assertTrue(HandsFree.isWakePhrase("hey wah knee"))
        assertTrue(HandsFree.isWakePhrase("hey wan knee"))
        assertTrue(HandsFree.isWakePhrase("okay won knee"))
        // Said straight into the command: the rest shows up as [unk].
        assertTrue(HandsFree.isWakePhrase("hey wah knee [unk]"))
        assertTrue(HandsFree.isWakePhrase("[unk] [unk] hey wah knee"))
    }

    @Test fun `near misses and background words do not wake`() {
        // A bare "Wani" (said in conversation, or on TV) needs its "hey".
        assertFalse(HandsFree.isWakePhrase("wah knee"))
        assertFalse(HandsFree.isWakePhrase("wah knee [unk]"))
        assertFalse(HandsFree.isWakePhrase("hey wah knee the [unk]"))
        assertFalse(HandsFree.isWakePhrase("knee"))
        assertFalse(HandsFree.isWakePhrase("hey"))
        assertFalse(HandsFree.isWakePhrase("one"))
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
        assertTrue(SpeechToText.soundsLikeWake("Hey Wani."))
        assertTrue(SpeechToText.soundsLikeWake("Hey, Wanny."))
        assertTrue(SpeechToText.soundsLikeWake("Hey Vani"))
        assertTrue(SpeechToText.soundsLikeWake("Hey, Johnny."))
        assertTrue(SpeechToText.soundsLikeWake("Hey wah knee"))
        assertTrue(SpeechToText.soundsLikeWake(""))                  // unsure = let it through
        assertFalse(SpeechToText.soundsLikeWake("We should finish the quarterly report before Friday."))
        assertFalse(SpeechToText.soundsLikeWake("That doesn't actually have that level of power."))
    }

    @Test fun `wake word is stripped from the command`() {
        assertEquals("open YouTube", SpeechToText.withoutWakeWord("Hey Wani, open YouTube"))
        assertEquals("Open settings", SpeechToText.withoutWakeWord("8. Open settings"))
    }
}
