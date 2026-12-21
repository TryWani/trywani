package ai.updraft.app.agent

/** Everything the agent can do on the phone. The model will emit these, one per line. */
sealed interface Action {
    data object Read : Action
    data class Tap(val index: Int) : Action
    data class LongPress(val index: Int) : Action
    data class TapAt(val x: Int, val y: Int) : Action
    /** Tap at a point on the screenshot, in 0-1000 coordinates (x across, y down). */
    data class Point(val x: Int, val y: Int) : Action
    /** Ask for a screenshot on the next turn. */
    data object Look : Action
    /** [index] null = type into whatever field has keyboard focus. */
    data class Type(val index: Int?, val text: String) : Action
    /** Sets a slider to [value] (in the slider's own range). */
    data class SetValue(val index: Int, val value: Float) : Action
    data class Scroll(val index: Int?, val forward: Boolean) : Action
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val ms: Long = 300) : Action
    data class Global(val name: String) : Action
    data class Open(val app: String) : Action
    /** Opens a deep link ("smsto:", "geo:", "https://wa.me/..."), in [pkg] if given. */
    data class Link(val uri: String, val pkg: String?) : Action
    data class Wait(val ms: Long) : Action
    data object ListApps : Action

    companion object {
        private val GLOBALS = setOf("back", "home", "recents", "notifications", "quicksettings")

        private val FUSED_DONE = Regex("""^((?!type\b)[a-z]+(?:\s+-?\d+(?:\.\d+)?)+)\s+(done(?:\s.*)?)$""", RegexOption.IGNORE_CASE)

        /**
         * "tap 6 done Dark mode is off": an action and its closing claim written as one line
         * (it happens). Split into ["tap 6", "done Dark mode is off"]; anything else is as is.
         * Only for number-only actions, so typing the word "done" is never split.
         */
        fun splitFused(line: String): List<String> =
            FUSED_DONE.matchEntire(line.trim())?.let { listOf(it.groupValues[1], it.groupValues[2]) } ?: listOf(line)

        /**
         * Parses one command line, e.g. `tap 14`, `type 3 hello`, `scroll down`, `open YouTube`.
         * Throws [IllegalArgumentException] with a readable message on bad input.
         */
        fun parse(line: String): Action {
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            val verb = parts[0].lowercase()
            val rest = parts.getOrElse(1) { "" }.trim()
            fun ints(n: Int): List<Int> {
                val nums = rest.split(Regex("\\s+")).filter { it.isNotEmpty() }.map {
                    it.toIntOrNull() ?: throw IllegalArgumentException("'$it' is not a number")
                }
                require(nums.size >= n) { "$verb needs $n number(s)" }
                return nums
            }
            return when (verb) {
                "read", "dump" -> Read
                "tap", "click" -> Tap(ints(1)[0])
                "longpress", "hold" -> LongPress(ints(1)[0])
                "point", "tapxy", "tapat" -> ints(2).let {
                    require(it[0] in 0..1000 && it[1] in 0..1000) { "point uses 0-1000 coordinates" }
                    Point(it[0], it[1])
                }
                "look", "screenshot" -> Look
                "type" -> {
                    require(rest.isNotEmpty()) { "type needs text" }
                    val (first, after) = rest.split(Regex("\\s+"), limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                    // "type 3 hello" targets element 3; "type hello" types into the focused field.
                    val idx = first.toIntOrNull()
                    if (idx != null && after.isNotEmpty()) Type(idx, after) else Type(null, rest)
                }
                "set" -> {
                    val parts = rest.split(Regex("\\s+"))
                    val idx = parts.getOrNull(0)?.toIntOrNull() ?: throw IllegalArgumentException("set needs an element number")
                    val v = parts.getOrNull(1)?.trimEnd('%')?.toFloatOrNull() ?: throw IllegalArgumentException("set needs a value")
                    SetValue(idx, v)
                }
                "scroll" -> {
                    val words = rest.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val index = words.firstOrNull()?.toIntOrNull()
                    val dir = words.lastOrNull { it.toIntOrNull() == null } ?: "down"
                    require(dir in setOf("down", "up", "forward", "back", "backward")) { "scroll direction must be up or down" }
                    Scroll(index, forward = dir == "down" || dir == "forward")
                }
                "swipe" -> ints(4).let {
                    require(it.take(4).all { v -> v in 0..1000 }) { "swipe uses 0-1000 coordinates" }
                    Swipe(it[0], it[1], it[2], it[3], it.getOrNull(4)?.toLong() ?: 300)
                }
                in GLOBALS -> Global(verb)
                "open", "launch" -> {
                    require(rest.isNotEmpty()) { "open needs an app name" }
                    Open(rest)
                }
                "link" -> {
                    // "link <uri> in <package>": a uri never contains spaces, so " in " splits cleanly.
                    val m = Regex("""^(\S+)(?:\s+in\s+([\w.]+))?$""").matchEntire(rest)
                        ?: throw IllegalArgumentException("use: link <uri> [in <package>]")
                    Link(m.groupValues[1], m.groupValues[2].ifEmpty { null })
                }
                "wait" -> Wait(ints(1)[0].toLong().coerceIn(0, 10_000))
                "apps" -> ListApps
                else -> throw IllegalArgumentException("unknown command '$verb'")
            }
        }
    }
}

data class ActionResult(val ok: Boolean, val message: String) {
    companion object {
        fun ok(msg: String) = ActionResult(true, msg)
        fun fail(msg: String) = ActionResult(false, msg)
    }
}
