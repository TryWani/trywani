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
        assertNull(Planner.safeDeepLink("https://evil.example/collect?x=1"))
        assertNull(Planner.safeDeepLink("google.navigation:q=home"))
        assertNull(Planner.safeDeepLink("https://example.com/a b"))
    }

    @Test fun `plain settings requests open their page without the model`() {
        assertEquals("android.settings.DARK_THEME_SETTINGS", Planner.localLink("turn on dark mode"))
        assertEquals("android.settings.DARK_THEME_SETTINGS", Planner.localLink("Turn off dark theme."))
        assertEquals("android.intent.action.POWER_USAGE_SUMMARY", Planner.localLink("turn on battery saver"))
        assertEquals("android.settings.DEVICE_INFO_SETTINGS", Planner.localLink("open settings and tell me which Android version this phone has"))
        assertEquals("android.intent.action.POWER_USAGE_SUMMARY", Planner.localLink("open settings and tap battery"))
        assertEquals("android.settings.WIFI_SETTINGS", Planner.localLink("open wifi settings"))
        assertEquals("android.settings.DISPLAY_SETTINGS", Planner.localLink("set the screen brightness to maximum"))
        assertEquals("android.settings.INTERNAL_STORAGE_SETTINGS", Planner.localLink("how much storage is used on this phone?"))
    }

    @Test fun `spanish and hindi settings requests too`() {
        assertEquals("android.settings.WIFI_SETTINGS", Planner.localLink("abre los ajustes de wifi"))
        assertEquals("android.settings.DARK_THEME_SETTINGS", Planner.localLink("activa el modo oscuro"))
        assertEquals("android.settings.BLUETOOTH_SETTINGS", Planner.localLink("bluetooth on karo"))
        assertNull(Planner.localLink("YouTube kholo"))
    }

    @Test fun `anything about another app is left to the model`() {
        assertNull(Planner.localLink("search YouTube for wifi tips"))
        assertNull(Planner.localLink("text Amit that my battery is low"))
        assertNull(Planner.localLink("set a timer for 3 minutes"))
        assertNull(Planner.localLink("what is dark mode"))
    }
}
