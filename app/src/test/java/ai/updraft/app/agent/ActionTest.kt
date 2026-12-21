package ai.updraft.app.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class ActionTest {
    @Test fun `an action fused with its done claim is split`() {
        assertEquals(listOf("tap 6", "done Dark mode is off"), Action.splitFused("tap 6 done Dark mode is off"))
        assertEquals(listOf("set 13 100", "done"), Action.splitFused("set 13 100 done"))
    }

    @Test fun `everything else is left alone`() {
        assertEquals(listOf("tap 6"), Action.splitFused("tap 6"))
        assertEquals(listOf("type 3 done"), Action.splitFused("type 3 done"))
        assertEquals(listOf("done Wi-Fi is off"), Action.splitFused("done Wi-Fi is off"))
        assertEquals(listOf("open Settings done"), Action.splitFused("open Settings done"))
    }
}
