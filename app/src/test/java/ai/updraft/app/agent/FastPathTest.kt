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

    @Test fun `open an app in Spanish`() {
        assertEquals(FastPath.Plan.OpenApp("youtube", null), FastPath.plan("abre YouTube"))
        assertEquals(FastPath.Plan.OpenApp("spotify", null), FastPath.plan("abrir la app de Spotify"))
        // Settings pages go to the deep links, not to an app called "los ajustes de wifi".
        assertEquals(null, (FastPath.plan("abre los ajustes de wifi") as? FastPath.Plan.OpenApp))
    }

    @Test fun `open settings then a page is that page`() {
        assertEquals(FastPath.Plan.SettingsPage("battery"), FastPath.plan("open settings and tap battery"))
        assertEquals(FastPath.Plan.SettingsPage("wifi"), FastPath.plan("Open settings, then go to Wi-Fi"))
        // Not a known page: the agent does it.
        assertEquals(FastPath.Plan.OpenApp("settings", "open settings and tap about phone"), FastPath.plan("open settings and tap about phone"))
    }

    @Test fun `brightness needs no model`() {
        assertEquals(FastPath.Plan.Brightness(100), FastPath.plan("set the screen brightness to maximum"))
        assertEquals(FastPath.Plan.Brightness(100), FastPath.plan("max brightness"))
        assertEquals(FastPath.Plan.Brightness(0), FastPath.plan("brightness to minimum"))
        assertEquals(FastPath.Plan.Brightness(40), FastPath.plan("Set brightness to 40%"))
        assertEquals(FastPath.Plan.Brightness(null, up = true), FastPath.plan("make the screen brighter"))
        assertEquals(FastPath.Plan.Brightness(null, up = false), FastPath.plan("dim the screen"))
        assertEquals(null, FastPath.plan("brightness to 400%"))
    }

    @Test fun `timers in digits and in words`() {
        assertEquals(300, (FastPath.plan("Set a timer for 5 minutes.") as Plan.Timer).seconds)
        assertEquals(1500, (FastPath.plan("set a timer for twenty five minutes") as Plan.Timer).seconds)
    }

    @Test fun `open then more work hands the rest to the agent`() {
        val plan = FastPath.plan("open WhatsApp and check my messages")
        assertTrue(plan is Plan.OpenApp)
        assertTrue(!plan!!.rest.isNullOrBlank())
    }

    @Test fun `statements are not commands`() {
        assertNull(FastPath.plan("We should finish the quarterly report before Friday."))
    }

    @Test fun `play store search is not a web search`() {
        assertEquals("a calculator app", (FastPath.plan("search the play store for a calculator app") as Plan.StoreSearch).query)
        assertEquals("whatsapp", (FastPath.plan("search google play for whatsapp") as Plan.StoreSearch).query)
    }

    @Test fun `searching inside another app goes to the agent`() {
        assertNull(FastPath.plan("search amazon for running shoes"))
        assertNull(FastPath.plan("search the netflix app for stranger things"))
        // The web stays instant.
        assertTrue(FastPath.plan("search the web for weather in Delhi") is Plan.WebSearch)
        assertTrue(FastPath.plan("search for cheap flights") is Plan.WebSearch)
    }
}
