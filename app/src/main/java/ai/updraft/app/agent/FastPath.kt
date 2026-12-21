package ai.updraft.app.agent

/**
 * Commands simple enough to run without asking the model at all ("open YouTube", "new tab",
 * "torch on", "search youtube for lofi"). They finish in well under a second instead of
 * several model round trips; [Instant] carries them out.
 *
 * Only the leading command is handled here. If the command goes on ("open YouTube and play
 * lofi"), the first part runs instantly and the full goal is left to the [Agent], which then
 * starts from the right screen.
 */
object FastPath {

    sealed interface Plan {
        /** Non-null when the agent should carry on with the full goal afterwards. */
        val rest: String?

        /** Open [app]. */
        data class OpenApp(val app: String, override val rest: String?) : Plan
        /** Open [url] (null = a blank new tab) in a new browser tab. */
        data class NewTab(val url: String?, override val rest: String?) : Plan
        data class YouTubeSearch(val query: String, override val rest: String?) : Plan
        data class WebSearch(val query: String, override val rest: String?) : Plan
        data class Torch(val on: Boolean, override val rest: String? = null) : Plan
        data class Volume(val change: VolumeChange, override val rest: String? = null) : Plan
        /** home / back / recents / notifications / quicksettings / screenshot / lock */
        data class Global(val name: String, override val rest: String? = null) : Plan
        data class Timer(val seconds: Int, override val rest: String? = null) : Plan
        data class Alarm(val hour: Int, val minute: Int, override val rest: String? = null) : Plan
        /** Several instant steps in a row ("open chrome and open a new tab"). */
        data class Chain(val steps: List<Plan>) : Plan { override val rest: String? get() = null }
    }

    enum class VolumeChange { UP, DOWN, MUTE, MAX }

    private val POLITE = Regex("""^(ok(ay)?\s+|hey\s+)?((?:wa+h?\s*-?\s*n(?:ee|i|ie|y)|wan+(?:ee|i|ie|y)|va+ni)[,.!]?\s*)?(please\s+|can you\s+|could you\s+)?""")
    /** "…please", "…for me", "…thanks" at the end: polite, not part of what to open. */
    private val POLITE_END = Regex("""[,\s]+(?:please|for me|thanks|thank you|now|right now)$""")
    private val OPEN_EN = Regex("""^(open|launch|start|go to)\s+(?:the\s+)?(?:app\s+)?(.+?)(?:\s+app)?$""")
    // Hindi / Hinglish: "youtube kholo", "youtube open karo", "youtube chalao"
    private val OPEN_HI = Regex("""^(.+?)\s+(?:app\s+)?(kholo|khol do|open karo|open kar do|chalao|chala do|खोलो|खोल दो)$""")
    private val THEN = Regex("""\s*(?:,|\band\b|\bthen\b|\baur\b|\bphir\b)\s+""")

    private val NEW_TAB = Regex("""^(?:open\s+)?(?:a\s+)?new\s+(?:chrome\s+|browser\s+)?tab(?:\s+in\s+(?:chrome|the browser))?(?:\s+(?:with|for|and go to)\s+(.+))?$""")
    private val URL = Regex("""^(?:https?://)?[a-z0-9-]+(\.[a-z0-9-]+)+(/\S*)?$""")
    private val YT_SEARCH = Regex("""^(?:search\s+(?:on\s+)?youtube\s+for\s+|youtube\s+(?:search|par|pe|me)\s+)(.+)$""")
    private val YT_PLAY = Regex("""^(?:play|search(?:\s+for)?)\s+(.+?)\s+(?:on|in)\s+youtube$""")
    private val YT_PLAY_HI = Regex("""^youtube\s+(?:pe|par|me)\s+(.+?)\s+(?:chalao|lagao|bajao|dikhao|search karo)$""")
    private val WEB_SEARCH = Regex("""^(?:google|search(?:\s+the\s+web)?\s+for|search|look up)\s+(.+)$""")
    private val TORCH = Regex("""^(?:turn|switch)\s+(on|off)\s+(?:the\s+)?(?:flash\s*light|torch)$|^(?:the\s+)?(?:flash\s*light|torch)\s+(on|off|jalao|band karo|bujhao)$""")
    private val VOLUME = Regex("""^(?:turn\s+(?:the\s+)?volume\s+(up|down)|volume\s+(up|down|max|full)|(mute)(?:\s+the\s+(?:phone|volume|sound))?|(?:make it\s+)?(louder|quieter|softer)|max(?:imum)?\s+volume)$""")
    private val TIMER = Regex("""^(?:set\s+(?:a\s+)?)?timer\s+(?:for\s+)?(\d+)\s*(sec(?:ond)?s?|min(?:ute)?s?|hours?|hrs?)$|^(?:set\s+(?:a\s+)?)?(\d+)\s*(sec(?:ond)?s?|min(?:ute)?s?|hours?|hrs?)\s+timer$""")
    private val ALARM = Regex("""^(?:set\s+(?:an?\s+|in\s+|and\s+)?)?alarm\s+(?:for\s+|at\s+)?(\d{1,2})(?:[:\s](\d{2}))?(?:\s*o'?\s?clock)?\s*(am|pm|a\.?m\.?|p\.?m\.?)?$""")

    private val GLOBALS = mapOf(
        "go home" to "home", "home" to "home", "home screen" to "home", "go to home screen" to "home", "go to the home screen" to "home",
        "go back" to "back", "back" to "back", "piche jao" to "back", "peeche jao" to "back",
        "recent apps" to "recents", "show recent apps" to "recents", "recents" to "recents",
        "show notifications" to "notifications", "open notifications" to "notifications", "notifications" to "notifications",
        "quick settings" to "quicksettings", "open quick settings" to "quicksettings",
        "take a screenshot" to "screenshot", "take screenshot" to "screenshot", "screenshot" to "screenshot",
        "lock the phone" to "lock", "lock phone" to "lock", "lock the screen" to "lock", "lock screen" to "lock",
    )

    fun plan(command: String): Plan? {
        val text = command.trim().lowercase()
            .trimEnd('.', '!', '?', '।')
            .replace(POLITE, "")
            .trim()
            .replace(POLITE_END, "")
            .trim()
        if (text.isEmpty()) return null
        val parts = text.split(THEN, limit = 2)
        val head = parts[0].trim()
        val more = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        // When there's more to do, the agent gets the whole command for context.
        val rest = more?.let { command.trim() }
        // Both halves instant? Run them back to back without the model.
        if (more != null) {
            val first = single(head, null)
            val second = more.split(THEN).map { single(it.trim(), null) }
            if (first != null && second.all { it != null }) return Plan.Chain(listOf(first) + second.filterNotNull())
        }
        return single(head, rest)
    }

    private fun single(head: String, rest: String?): Plan? {
        GLOBALS[head]?.let { return Plan.Global(it, rest) }
        NEW_TAB.matchEntire(head)?.let { m -> return Plan.NewTab(m.groupValues[1].ifBlank { null }?.let(::urlOrSearch), rest) }
        TORCH.matchEntire(head)?.let { m ->
            val w = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return Plan.Torch(w == "on" || w == "jalao", rest)
        }
        VOLUME.matchEntire(head)?.let { m ->
            val g = m.groupValues
            val change = when {
                g[1] == "up" || g[2] == "up" || g[4] == "louder" -> VolumeChange.UP
                g[1] == "down" || g[2] == "down" || g[4] == "quieter" || g[4] == "softer" -> VolumeChange.DOWN
                g[3] == "mute" -> VolumeChange.MUTE
                else -> VolumeChange.MAX
            }
            return Plan.Volume(change, rest)
        }
        // Speech-to-text writes numbers as words ("five minutes", "seven thirty").
        val numeric = numbersAsDigits(head)
        TIMER.matchEntire(numeric)?.let { m ->
            val g = m.groupValues
            val n = (g[1].ifEmpty { g[3] }).toInt()
            val unit = g[2].ifEmpty { g[4] }
            val secs = when { unit.startsWith("s") -> n; unit.startsWith("m") -> n * 60; else -> n * 3600 }
            return Plan.Timer(secs, rest)
        }
        ALARM.matchEntire(numeric)?.let { m ->
            var h = m.groupValues[1].toInt()
            val min = m.groupValues[2].ifEmpty { "0" }.toInt()
            val ampm = m.groupValues[3]
            if (ampm.startsWith("p") && h < 12) h += 12
            if (ampm.startsWith("a") && h == 12) h = 0
            if (h in 0..23 && min in 0..59) return Plan.Alarm(h, min, rest)
        }
        (YT_SEARCH.matchEntire(head) ?: YT_PLAY.matchEntire(head) ?: YT_PLAY_HI.matchEntire(head))?.let { m ->
            val q = m.groupValues[1].trim()
            // "play X": search instantly, then let the agent tap the video.
            val play = head.startsWith("play") || head.endsWith("chalao") || head.endsWith("lagao") || head.endsWith("bajao")
            return Plan.YouTubeSearch(q, rest ?: if (play) "play the first result for \"$q\" on YouTube" else null)
        }
        val open = OPEN_EN.matchEntire(head)?.groupValues?.get(2) ?: OPEN_HI.matchEntire(head)?.groupValues?.get(1)
        if (open != null) {
            if (URL.matches(open)) return Plan.NewTab(asUrl(open), rest)
            // "open the settings for wifi" is not an app name; keep it to a couple of words.
            if (open.split(' ').size <= 3) return Plan.OpenApp(open.trim(), rest)
        }
        WEB_SEARCH.matchEntire(head)?.let { m ->
            if (URL.matches(m.groupValues[1])) return Plan.NewTab(asUrl(m.groupValues[1]), rest)
            return Plan.WebSearch(m.groupValues[1].trim(), rest)
        }
        return null
    }

    private fun urlOrSearch(s: String): String =
        if (URL.matches(s.trim())) asUrl(s) else "https://www.google.com/search?q=" + java.net.URLEncoder.encode(s.trim(), "UTF-8")

    private fun asUrl(s: String): String {
        val t = s.trim().replace(" dot ", ".").replace(" ", "")
        return if (t.startsWith("http")) t else "https://$t"
    }

    private val UNITS = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
        .withIndex().associate { (i, w) -> w to i }
    private val TENS = mapOf("twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90)
    private val NUMBER_WORDS = Regex("""\b(?:(twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[\s-]+(one|two|three|four|five|six|seven|eight|nine))?|(zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen))\b""")

    /** "set a timer for twenty five minutes" → "set a timer for 25 minutes". */
    fun numbersAsDigits(text: String): String = text.replace(NUMBER_WORDS) { m ->
        val g = m.groupValues
        if (g[1].isNotEmpty()) (TENS.getValue(g[1]) + (UNITS[g[2]] ?: 0)).toString() else UNITS.getValue(g[3]).toString()
    }

    /** Letters and digits only, so "You Tube", "youtube" and "YouTube!" all match. */
    fun normalize(name: String): String = name.lowercase().filter { it.isLetterOrDigit() }
}
