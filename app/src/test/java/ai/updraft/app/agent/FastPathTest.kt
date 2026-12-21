package ai.updraft.app.agent

import ai.updraft.app.agent.FastPath.Plan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Instant commands: these must never need the model (or the network). */
class FastPathTest {

    @Test fun `open an app, as the on-device model writes it`() {
        assertEquals("youtube", (FastPath.plan("Open YouTube.") as Plan.OpenApp).app)
    }

    @Test fun `timers in digits and in words`() {
        assertEquals(300, (FastPath.plan("Set a timer for 5 minutes.") as Plan.Timer).seconds)
        assertEquals(1500, (FastPath.plan("set a timer for twenty five minutes") as Plan.Timer).seconds)
    }

    @Test fun `open then more work hands the rest to the agent`() {
        val plan = FastPath.plan("open WhatsApp and message Amit that I will be late")
        assertTrue(plan is Plan.OpenApp)
        assertTrue(!plan!!.rest.isNullOrBlank())
    }

    @Test fun `statements are not commands`() {
        assertNull(FastPath.plan("We should finish the quarterly report before Friday."))
    }
}
