package ai.updraft.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Deep links the planner suggests: only ones known to open the right screen. */
class PlannerTest {

    @Test fun `known settings pages pass`() {
        assertEquals("android.intent.action.POWER_USAGE_SUMMARY", Planner.safeDeepLink(" android.intent.action.POWER_USAGE_SUMMARY "))
        assertEquals("android.settings.WIFI_SETTINGS", Planner.safeDeepLink("android.settings.WIFI_SETTINGS"))
    }

    @Test fun `invented settings actions are dropped`() {
        // Models write this one often; it doesn't exist.
        assertNull(Planner.safeDeepLink("android.settings.BATTERY_SETTINGS"))
        assertNull(Planner.safeDeepLink("intent:#Intent;action=android.settings.SETTINGS;end"))
    }

    @Test fun `view links that only open or prefill pass`() {
        assertEquals("geo:0,0?q=Eiffel+Tower", Planner.safeDeepLink("geo:0,0?q=Eiffel+Tower"))
        assertEquals("https://wa.me/911234567890?text=hi", Planner.safeDeepLink("https://wa.me/911234567890?text=hi"))
        assertEquals("tel:12345", Planner.safeDeepLink("tel:12345"))
    }

    @Test fun `empty, bare scheme, odd schemes and spaces are dropped`() {
        assertNull(Planner.safeDeepLink(""))
        assertNull(Planner.safeDeepLink(null))
        assertNull(Planner.safeDeepLink("https://"))
        assertNull(Planner.safeDeepLink("http://example.com"))
        assertNull(Planner.safeDeepLink("google.navigation:q=home"))
        assertNull(Planner.safeDeepLink("https://example.com/a b"))
    }
}
