package ai.updraft.app

import ai.updraft.app.agent.Shortcuts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ActivityLogTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun entry(i: Int) = ActivityLog.Entry(
        timeMs = 1_766_300_000_000 + i, goal = "goal $i", source = "typed", ok = i % 2 == 0,
        message = "done \"$i\"", durationMs = 1_500, steps = 3, actions = listOf("tap Wi-Fi", "open Settings"),
    )

    @Test fun `one JSON line per task with every field`() {
        val file = File(tmp.root, "activity.jsonl")
        ActivityLog(file).append(entry(0))
        val lines = file.readLines()
        assertEquals(1, lines.size)
        val o = JSONObject(lines[0])
        assertEquals("2025-12-21T06:53:20Z", o.getString("time"))
        assertEquals("goal 0", o.getString("goal"))
        assertEquals("typed", o.getString("source"))
        assertTrue(o.getBoolean("ok"))
        assertEquals("done \"0\"", o.getString("message"))
        assertEquals(1500L, o.getLong("ms"))
        assertEquals(3, o.getInt("steps"))
        assertEquals("open Settings", o.getJSONArray("actions").getString(1))
    }

    @Test fun `recent is newest first and round-trips`() {
        val log = ActivityLog(File(tmp.root, "a.jsonl"))
        repeat(5) { log.append(entry(it)) }
        val recent = log.recent(3)
        assertEquals(listOf("goal 4", "goal 3", "goal 2"), recent.map { it.goal })
        assertEquals(entry(4), recent[0])
        assertTrue(ActivityLog(File(tmp.root, "missing.jsonl")).recent(20).isEmpty())
    }

    @Test fun `rotation keeps about the last maxLines`() {
        val file = File(tmp.root, "a.jsonl")
        val log = ActivityLog(file, maxLines = 20)
        repeat(100) { log.append(entry(it)) }
        val lines = file.readLines()
        assertTrue(lines.size in 20..22)
        assertEquals("goal 99", JSONObject(lines.last()).getString("goal"))
        assertFalse(File(tmp.root, "a.jsonl.tmp").exists())
    }

    @Test fun `a broken line doesn't hide the others`() {
        val file = File(tmp.root, "a.jsonl")
        val log = ActivityLog(file)
        log.append(entry(1))
        file.appendText("{not json\n")
        log.append(entry(2))
        assertEquals(listOf("goal 2", "goal 1"), log.recent(20).map { it.goal })
    }

    @Test fun `actions say what was done, not what was typed`() {
        val steps = listOf(
            Shortcuts.Step("tap", label = "Wi-Fi"),
            Shortcuts.Step("type", label = "Search", text = "my secret"),
            Shortcuts.Step("scroll"),
        )
        assertEquals(listOf("tap Wi-Fi", "type Search", "scroll"), ActivityLog.describe(steps))
    }
}
