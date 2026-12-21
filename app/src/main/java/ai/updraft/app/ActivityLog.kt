package ai.updraft.app

import ai.updraft.app.agent.Shortcuts
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What Wani did, one JSON line per task in files/activity.jsonl, so the user can look back.
 * Only the goal, outcome and short action names: never screen content or typed text.
 * Kept to about [maxLines] lines; older ones are dropped.
 */
class ActivityLog(private val file: File, private val maxLines: Int = MAX_LINES) {

    constructor(context: Context) : this(File(context.filesDir, FILE_NAME))

    data class Entry(
        val timeMs: Long,
        val goal: String,
        /** voice, typed, instant or shortcut. */
        val source: String,
        val ok: Boolean,
        val message: String,
        val durationMs: Long,
        val steps: Int,
        val actions: List<String> = emptyList(),
    ) {
        fun toJson(): String = JSONObject().apply {
            put("time", java.time.Instant.ofEpochMilli(timeMs).toString())
            put("goal", goal)
            put("source", source)
            put("ok", ok)
            put("message", message)
            put("ms", durationMs)
            put("steps", steps)
            put("actions", JSONArray(actions))
        }.toString()

        companion object {
            fun fromJson(line: String): Entry {
                val o = JSONObject(line)
                val actions = o.optJSONArray("actions")
                return Entry(
                    timeMs = java.time.Instant.parse(o.getString("time")).toEpochMilli(),
                    goal = o.getString("goal"),
                    source = o.getString("source"),
                    ok = o.getBoolean("ok"),
                    message = o.getString("message"),
                    durationMs = o.getLong("ms"),
                    steps = o.getInt("steps"),
                    actions = List(actions?.length() ?: 0) { actions!!.getString(it) },
                )
            }
        }
    }

    fun append(entry: Entry) = synchronized(LOCK) {
        file.parentFile?.mkdirs()
        file.appendText(entry.toJson() + "\n")
        // Rotate with some slack, so we don't rewrite the file on every task.
        val lines = file.readLines()
        if (lines.size > maxLines + maxLines / 10) {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(lines.takeLast(maxLines).joinToString("\n", postfix = "\n"))
            // Replace in one step (File.renameTo won't overwrite on every platform).
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
    }

    /** The last [n] tasks, newest first. Unreadable lines are skipped. */
    fun recent(n: Int): List<Entry> = synchronized(LOCK) {
        if (!file.exists()) return emptyList()
        file.readLines().asReversed().asSequence()
            .mapNotNull { runCatching { Entry.fromJson(it) }.getOrNull() }
            .take(n).toList()
    }

    companion object {
        const val FILE_NAME = "activity.jsonl"
        const val MAX_LINES = 500
        private const val MAX_ACTIONS = 12
        private val LOCK = Any()

        /** "tap Wi-Fi", "scroll", "open Settings": what was done, without what was typed. */
        fun describe(steps: List<Shortcuts.Step>): List<String> = steps.take(MAX_ACTIONS).map { s ->
            listOfNotNull(s.verb, (s.label ?: s.name)?.take(40)?.takeIf { it.isNotBlank() }).joinToString(" ")
        }
    }
}
