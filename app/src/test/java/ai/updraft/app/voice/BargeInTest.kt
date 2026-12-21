package ai.updraft.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInTest {

    private val noise = 300f

    /** Runs frame peaks through [BargeIn.step]; returns the time (ms of playback) it stopped, or -1. */
    private fun run(peaks: List<Int>, start: BargeIn.State = BargeIn.State(echo = noise)): Pair<Int, BargeIn.State> {
        var s = start
        for (p in peaks) {
            s = BargeIn.step(s, p, noise)
            if (s.stop) return s.playedMs to s
        }
        return -1 to s
    }

    /** Our own voice coming back through the echo canceller: varies, sometimes peaks. */
    private fun echo(ms: Int, level: Int) = List(ms / BargeIn.FRAME_MS) { i -> level / 2 + (i * 7919 % level) }

    @Test fun `own echo at moderate level does not barge in`() {
        val (stopped, s) = run(echo(6_000, 2_000))
        assertEquals(-1, stopped)
        assertFalse(s.sending)
    }

    @Test fun `loud echo from the first word does not barge in`() {
        // No useful echo cancelling on this phone: our voice comes back at 9000.
        assertEquals(-1, run(echo(6_000, 9_000)).first)
    }

    @Test fun `a short echo burst after a pause does not barge in`() {
        // Reply, a 1 s gap (echo level decays), then the next sentence a bit louder for 200 ms.
        val peaks = echo(2_000, 2_000) + List(20) { 200 } + List(4) { 4_500 } + echo(2_000, 2_000)
        assertEquals(-1, run(peaks).first)
    }

    @Test fun `real speech over playback does`() {
        // 1 s of reply, then the user says "no, the other Amit" at arm's length.
        val peaks = echo(1_000, 1_500) + List(20) { i -> if (i % 6 == 5) 2_000 else 8_000 }
        val (stopped, s) = run(peaks)
        assertTrue("should stop", stopped > 0)
        // Within ~300 ms of them starting.
        assertTrue("stopped at $stopped", stopped <= 1_000 + 300)
        assertTrue(s.sending)
    }

    @Test fun `speech with a gap between words still barges in`() {
        val peaks = echo(1_000, 1_500) + listOf(8_000, 8_000, 1_000, 8_000, 8_000, 8_000, 8_000, 8_000)
        assertTrue(run(peaks).first > 0)
    }

    @Test fun `a cough or a tap is not enough`() {
        val peaks = echo(1_000, 1_500) + listOf(12_000, 12_000, 12_000, 12_000) + echo(1_000, 1_500)
        val (stopped, s) = run(peaks)
        assertEquals(-1, stopped)
        // ...but it was sent to Live in case it was a word; that ends once it's quiet again.
        assertFalse(s.sending)
    }

    @Test fun `never stops while the canceller settles`() {
        // The user (or a loud first word) right as playback starts.
        val (stopped, _) = run(List(BargeIn.SETTLE_MS / BargeIn.FRAME_MS) { 10_000 })
        assertEquals(-1, stopped)
    }

    @Test fun `sending starts before stopping`() {
        val start = run(echo(1_000, 1_000)).second
        val s1 = BargeIn.step(start, 8_000, noise)
        val s2 = BargeIn.step(s1, 8_000, noise)
        assertFalse(s1.sending)
        assertTrue(s2.sending)
        assertFalse(s2.stop)
    }

    @Test fun `threshold respects echo, noise and the floor`() {
        assertEquals(BargeIn.MIN_LEVEL.toFloat(), BargeIn.threshold(echo = 100f, noise = 100f))
        assertEquals(10_000f, BargeIn.threshold(echo = 4_000f, noise = 100f))
        assertEquals(8_000f, BargeIn.threshold(echo = 100f, noise = 2_000f))
    }

    @Test fun `full wake phrase is needed while speaking`() {
        assertTrue(HandsFree.isFullWakePhrase("hey wah knee"))
        assertTrue(HandsFree.isFullWakePhrase("okay wan knee [unk]"))
        assertFalse(HandsFree.isFullWakePhrase("wah knee"))
        assertFalse(HandsFree.isFullWakePhrase("the wah knee"))
    }
}
