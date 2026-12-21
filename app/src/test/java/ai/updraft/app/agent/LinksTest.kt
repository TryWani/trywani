package ai.updraft.app.agent

import ai.updraft.app.agent.FastPath.Plan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deep-link commands: a wrong match skips the model entirely, so the negatives matter most. */
class LinksTest {

    private fun plan(s: String) = FastPath.plan(s)

    @Test fun `call a name or a number`() {
        assertEquals(Plan.Call("amit"), plan("Call Amit."))
        assertEquals(Plan.Call("amit rai"), plan("please call Amit Rai"))
        assertEquals(Plan.Call("mom"), plan("call my mom"))
        assertEquals(Plan.Call("+919876543210"), plan("call +91 98765 43210"))
        assertEquals(Plan.Call("amit"), plan("Amit ko call karo"))
    }

    @Test fun `call phrases that are not a call`() {
        assertNull(plan("We should call the team later"))
        assertNull(plan("call the team later"))
        assertNull(plan("call me back"))
        assertNull(plan("call it a day"))
        assertNull(plan("call"))
        // Can't do more on screen after a call starts: the agent gets the whole thing.
        assertNull(plan("call Amit and tell him I'm late"))
    }

    @Test fun `sms keeps the message's case and never sends`() {
        val p = plan("Text Amit saying I'll be there at 5, bring the PDF and the charger") as Plan.Sms
        assertEquals("Amit", p.who)
        assertEquals("I'll be there at 5, bring the PDF and the charger", p.body)
        assertEquals(FastPath.SEND, p.rest)
        assertEquals(Plan.Sms("mom", "I'm home"), plan("send a text to my mom that I'm home"))
        assertEquals(Plan.Sms("Amit Rai", "running late"), plan("sms Amit Rai saying that running late"))
    }

    @Test fun `sms needs a name and a message`() {
        assertNull(plan("text me later"))
        assertNull(plan("text Amit"))
        assertNull(plan("message"))
        assertNull(plan("message Amit saying hi")) // no app named: SMS or WhatsApp is a guess
        assertNull(plan("text the whole team saying hi"))
    }

    @Test fun `whatsapp phrasings`() {
        assertEquals(Plan.WhatsApp("Amit", "I will be late"), plan("open WhatsApp and message Amit that I will be late"))
        assertEquals(Plan.WhatsApp("Amit", "hi"), plan("WhatsApp Amit saying hi"))
        assertEquals(Plan.WhatsApp("Priya", "see you soon"), plan("send a whatsapp message to Priya that see you soon"))
        assertEquals(Plan.WhatsApp("Amit", "I'm outside"), plan("message Amit on WhatsApp I'm outside"))
        assertEquals(Plan.WhatsApp("Amit", "main late hoon"), plan("whatsapp pe Amit ko message karo ki main late hoon"))
        assertEquals(FastPath.SEND, plan("WhatsApp Amit saying hi")!!.rest)
    }

    @Test fun `whatsapp without a recipient or message is the agent's`() {
        assertTrue(plan("open WhatsApp") is Plan.OpenApp)
        assertNull(plan("whatsapp Amit"))
        assertNull(plan("message him on whatsapp saying hi"))
        assertTrue(plan("open whatsapp and check my messages") is Plan.OpenApp)
    }

    @Test fun `email with subject and body`() {
        assertEquals(Plan.Email("Amit", "Lunch", "See you at one"), plan("email Amit about Lunch saying See you at one"))
        assertEquals(Plan.Email("amit@example.com", null, "hi"), plan("send an email to amit@example.com saying hi"))
        assertEquals(Plan.Email("amit@gmail.com", "the trip", null), plan("email amit at gmail dot com about the trip"))
    }

    @Test fun `email phrases that are not an email`() {
        assertNull(plan("email Amit"))
        assertNull(plan("email the report to Amit about the budget"))
        assertNull(plan("I'll email you about it"))
    }

    @Test fun `navigation and map searches`() {
        assertEquals(Plan.Navigate("the airport"), plan("Navigate to the airport"))
        assertEquals(Plan.Navigate("home"), plan("navigate home"))
        assertEquals(Plan.Navigate("central station"), plan("take me to Central Station"))
        assertEquals(Plan.MapSearch("coffee"), plan("find coffee near me"))
        assertEquals(Plan.MapSearch("petrol pump"), plan("where is the nearest petrol pump"))
        assertEquals(Plan.MapSearch("eiffel tower"), plan("show Eiffel Tower on the map"))
    }

    @Test fun `navigation that is really something else`() {
        assertNull(plan("take me to wifi settings"))
        assertNull(plan("take me to the home screen"))
        assertNull(plan("navigate to the airport and play some music"))
        assertNull(plan("directions to marks and spencer")) // can't tell a name from a second step
        assertNull(plan("we need directions to the venue"))
    }

    @Test fun `spotify, falling back to youtube at run time`() {
        val p = plan("Play Arijit Singh on Spotify") as Plan.Spotify
        assertEquals("arijit singh", p.query)
        assertTrue(p.rest!!.contains("Spotify"))
        assertEquals("lofi", (plan("spotify pe lofi chalao") as Plan.Spotify).query)
        assertTrue(plan("play lofi on youtube") is Plan.YouTubeSearch)
    }

    @Test fun `calendar events with simple times`() {
        assertEquals(Plan.Event("Dentist", "tomorrow", 15, 0), plan("add an event Dentist tomorrow at 3 pm"))
        assertEquals(Plan.Event("Meeting with Amit", "friday", 10, 30), plan("Add a meeting with Amit on Friday at 10:30 am"))
        assertEquals(Plan.Event("Standup", "today", 9, 0), plan("schedule a meeting called Standup today at nine am"))
        assertEquals(Plan.Event("Meeting", "tomorrow", 17, 0), plan("add a meeting tomorrow at 17:00"))
    }

    @Test fun `calendar events with unclear times go to the agent`() {
        assertNull(plan("add a meeting tomorrow at 3")) // 3 am or pm?
        assertNull(plan("add a meeting tomorrow at teatime"))
        assertNull(plan("add a meeting next week"))
        assertNull(plan("add an event on the 5th at 3 pm"))
    }

    @Test fun `weekday offsets are always ahead`() {
        val monday = 2
        assertEquals(0, FastPath.daysAhead("today", monday))
        assertEquals(1, FastPath.daysAhead("tomorrow", monday))
        assertEquals(4, FastPath.daysAhead("friday", monday))
        assertEquals(7, FastPath.daysAhead("monday", monday))
        assertEquals(6, FastPath.daysAhead("sunday", monday))
    }

    @Test fun `open a settings page`() {
        assertEquals(Plan.SettingsPage("wifi"), plan("open wifi settings"))
        assertEquals(Plan.SettingsPage("wifi"), plan("Open Wi-Fi settings."))
        assertEquals(Plan.SettingsPage("bluetooth"), plan("go to bluetooth settings"))
        assertEquals(Plan.SettingsPage("notification"), plan("open notification settings"))
        assertEquals(Plan.SettingsPage("app"), plan("open app settings"))
        assertEquals(Plan.SettingsPage("battery"), plan("battery settings kholo"))
        // There's more to do: the page opens instantly and the agent flips the switch.
        assertTrue(plan("open display settings and turn on dark mode")!!.rest != null)
    }

    @Test fun `changing a setting is never just opening its page`() {
        assertNull(plan("turn on dark mode"))
        assertNull(plan("turn on wifi"))
        assertNull(plan("turn off bluetooth"))
        assertTrue(plan("open settings") is Plan.OpenApp)
    }

    @Test fun `contact matching`() {
        val names = listOf("Amit Rai", "Amit Shah", "Priya Sharma", "Mom", "Rahul", "Dr. Mehta")
        fun best(s: String) = Contacts.best(s, names)?.let { names[it.first] }
        assertEquals("Amit Rai", best("amit rai"))
        assertEquals("Amit Rai", best("Amit R"))
        assertEquals("Priya Sharma", best("priya"))
        assertEquals("Priya Sharma", best("sharma"))
        assertEquals("Mom", best("mummy"))
        assertEquals("Rahul", best("Rohul")) // misheard
        assertEquals("Dr. Mehta", best("mehta"))
        assertNull(best("amit")) // two Amits: never guess
        assertNull(best("john"))
        assertNull(best("dad"))
    }

    @Test fun `exact matches beat fuzzy ones and are sure`() {
        assertEquals(100, Contacts.best("rahul", listOf("Rahul", "Rahil"))!!.second)
        assertTrue(Contacts.best("rohul", listOf("Rahul"))!!.second < 90)
        assertEquals(2, Contacts.editDistance("rahul", "rahool"))
    }

    @Test fun `link action parses with an optional package`() {
        assertEquals(Action.Link("geo:0,0?q=coffee", null), Action.parse("link geo:0,0?q=coffee"))
        assertEquals(Action.Link("https://wa.me/919876543210?text=hi", "com.whatsapp"), Action.parse("link https://wa.me/919876543210?text=hi in com.whatsapp"))
    }
}
