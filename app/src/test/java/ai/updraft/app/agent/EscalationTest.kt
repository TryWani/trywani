package ai.updraft.app.agent

import ai.updraft.app.agent.Escalation.Signals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a step goes to the strong model. */
class EscalationTest {

    @Test fun `a healthy step stays on the fast model`() {
        assertNull(Escalation.reason(Signals()))
        assertNull(Escalation.reason(Signals(noEffectInARow = 1)))
    }

    @Test fun `each sign of trouble escalates`() {
        assertNotNull(Escalation.reason(Signals(lastFailed = true)))
        assertNotNull(Escalation.reason(Signals(noEffectInARow = 2)))
        assertNotNull(Escalation.reason(Signals(doneRejected = true)))
        assertNotNull(Escalation.reason(Signals(screenSeenBefore = true)))
        assertNotNull(Escalation.reason(Signals(modelAskedToLook = true)))
    }

    @Test fun `a rejected done is reported first`() {
        assertEquals("done was rejected", Escalation.reason(Signals(doneRejected = true, lastFailed = true)))
    }

    @Test fun `coming back to an earlier screen`() {
        // Settings -> "Battery care" (wrong) -> back to Settings: the Motorola detour.
        assertTrue(Escalation.cameBack("settings", listOf("home", "settings", "battery care")))
    }

    @Test fun `the same screen as last step is no effect, not coming back`() {
        assertFalse(Escalation.cameBack("settings", listOf("home", "settings")))
        assertFalse(Escalation.cameBack("settings", listOf("settings")))
    }

    @Test fun `new screens are fine`() {
        assertFalse(Escalation.cameBack("battery", listOf("home", "settings")))
        assertFalse(Escalation.cameBack("home", emptyList()))
    }
}
