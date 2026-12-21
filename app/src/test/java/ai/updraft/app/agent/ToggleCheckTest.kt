package ai.updraft.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToggleCheckTest {
    @Test fun wantedState() {
        assertEquals(false, ToggleCheck.wanted("turn off dark mode"))
        assertEquals(true, ToggleCheck.wanted("turn on wifi"))
        assertEquals(true, ToggleCheck.wanted("activa el wifi"))
        assertEquals(false, ToggleCheck.wanted("desactiva el bluetooth"))
        assertEquals(null, ToggleCheck.wanted("open dark mode settings"))
    }

    @Test fun flippedToAskedStateOnNamedRow() {
        assertTrue(ToggleCheck.confirms("turn off dark mode", wasOn = true, isOn = false, rowText = "Use Dark theme"))
        assertTrue(ToggleCheck.confirms("turn on wifi", wasOn = false, isOn = true, rowText = "Use Wi‑Fi"))
        assertTrue(ToggleCheck.confirms("activa el wifi", wasOn = false, isOn = true, rowText = "Use Wi-Fi"))
    }

    @Test fun refusesWhenUnclear() {
        // Didn't flip, wrong direction, or a different row (schedule instead of the main switch).
        assertFalse(ToggleCheck.confirms("turn off dark mode", wasOn = true, isOn = true, rowText = "Use Dark theme"))
        assertFalse(ToggleCheck.confirms("turn off dark mode", wasOn = false, isOn = true, rowText = "Use Dark theme"))
        assertFalse(ToggleCheck.confirms("turn off bluetooth", wasOn = true, isOn = false, rowText = "Airplane mode"))
        assertFalse(ToggleCheck.confirms("open dark mode", wasOn = true, isOn = false, rowText = "Use Dark theme"))
    }

    @Test fun simpleToggleOnly() {
        assertTrue(ToggleCheck.simple("turn off wifi"))
        assertFalse(ToggleCheck.simple("turn off wifi and open maps"))
        assertFalse(ToggleCheck.simple("open wifi settings"))
    }
}
