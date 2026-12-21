package ai.updraft.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Picking the right app notes for a task, from the real asset files. */
class PlaybooksTest {

    private val books: Playbooks by lazy {
        // Unit tests run from the module directory.
        val dir = listOf(File("src/main/assets/playbooks"), File("app/src/main/assets/playbooks")).first { it.isDirectory }
        Playbooks(dir.listFiles()!!.sorted().mapNotNull { f ->
            val text = f.readText()
            val title = text.lines().first { it.startsWith("title:") }.removePrefix("title:").trim()
            Playbooks.parse(title, text)
        })
    }

    private fun titles(goal: String, pkg: String? = null) = books.pick(goal, pkg).map { it.title }

    @Test fun `every asset file parses, with a package and notes`() {
        val dir = listOf(File("src/main/assets/playbooks"), File("app/src/main/assets/playbooks")).first { it.isDirectory }
        assertEquals(dir.listFiles()!!.size, books.all.size)
        assertTrue(books.all.size >= 40)
        books.all.forEach { assertTrue(it.title, it.packages.isNotEmpty() && it.notes.isNotEmpty()) }
    }

    @Test fun `by app name in the goal`() {
        assertEquals("WhatsApp", titles("Send a WhatsApp message to Amit").first())
        assertEquals("Swiggy", titles("order a pizza on swiggy").first())
        assertEquals("X (Twitter)", titles("post hello on X").first())
    }

    @Test fun `a named app beats a task word`() {
        // "text" or "call" alone would point to Messages / Phone.
        assertEquals("WhatsApp", titles("video call Amit on WhatsApp").first())
        assertEquals(listOf("Telegram"), titles("send a text on telegram").take(1))
    }

    @Test fun `by task word when no app is named`() {
        assertEquals("Clock", titles("set an alarm for 6 am").first())
        assertEquals("Settings", titles("turn on dark mode").first())
    }

    @Test fun `by foreground package`() {
        assertEquals(listOf("Settings"), titles("tap the second item", "com.android.settings"))
        assertEquals(listOf("Amazon"), titles("add this to my cart", "in.amazon.mShop.android.shopping"))
    }

    @Test fun `named app first, then the app on screen, at most two`() {
        assertEquals(listOf("Spotify", "Settings"), titles("open spotify and play jazz", "com.android.settings"))
        assertTrue(titles("whatsapp telegram gmail spotify", "com.android.settings").size <= 2)
    }

    @Test fun `words match whole words only`() {
        // "keep" (the app) is not in "keep the screen on"; "x" is not in "xbox".
        assertTrue("Google Keep" !in titles("keep the screen on"))
        assertTrue(titles("open xbox").none { it.startsWith("X") })
    }

    @Test fun `nothing to pick`() {
        assertTrue(titles("what is two plus two").isEmpty())
        assertNull(books.forPrompt("what is two plus two", null))
    }

    @Test fun `settings notes warn about look-alikes and suggest search`() {
        val notes = books.forPrompt("open settings and tap battery", null)
        assertNotNull(notes)
        assertTrue(notes!!.contains("Battery care"))
        assertTrue(notes.contains("search", ignoreCase = true))
    }

    @Test fun `parse handles wrapped notes and ignores files without notes`() {
        val pb = Playbooks.parse("A", "names: a app\npackages: com.a\n- first\n  continued\n- second")!!
        assertEquals(listOf("first continued", "second"), pb.notes)
        assertNull(Playbooks.parse("B", "names: b\npackages: com.b\n"))
    }
}
