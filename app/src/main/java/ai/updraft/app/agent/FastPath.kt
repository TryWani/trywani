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
    /** Plans that carry the user's own words (a query, a name, a message): worth the cloud's ear. */
    fun carriesWords(p: Plan): Boolean = when (p) {
        is Plan.YouTubeSearch, is Plan.WebSearch, is Plan.Call, is Plan.Sms, is Plan.WhatsApp, is Plan.Email,
        is Plan.Navigate, is Plan.MapSearch, is Plan.StoreSearch, is Plan.Spotify, is Plan.Event -> true
        is Plan.Chain -> p.steps.any(::carriesWords)
        else -> false
    }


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
        /** Screen brightness: [percent] 0-100, or a step [up]/down when [percent] is null. */
        data class Brightness(val percent: Int?, val up: Boolean = true, override val rest: String? = null) : Plan
        /** home / back / recents / notifications / quicksettings / screenshot / lock */
        data class Global(val name: String, override val rest: String? = null) : Plan
        data class Timer(val seconds: Int, override val rest: String? = null) : Plan
        data class Alarm(val hour: Int, val minute: Int, override val rest: String? = null) : Plan
        /** Call [who] (a contact name or a number). */
        data class Call(val who: String, override val rest: String? = null) : Plan
        /** Opens a prefilled SMS; never sends it. The agent taps Send, behind the [SafetyGate]. */
        data class Sms(val who: String, val body: String, override val rest: String? = SEND) : Plan
        /** Opens a prefilled WhatsApp chat; never sends it (same as [Sms]). */
        data class WhatsApp(val who: String, val body: String, override val rest: String? = SEND) : Plan
        /** [who] is a contact name or an email address. */
        data class Email(val who: String, val subject: String?, val body: String?, override val rest: String? = SEND_EMAIL) : Plan
        data class Navigate(val place: String, override val rest: String? = null) : Plan
        /** Shows [query] on the map ("coffee near me"). */
        data class MapSearch(val query: String, override val rest: String? = null) : Plan
        /** Play Store search results for an app. */
        data class StoreSearch(val query: String, override val rest: String? = null) : Plan
        data class Spotify(val query: String, override val rest: String?) : Plan
        /** Opens the new-event editor; [day] is "today", "tomorrow" or a weekday. */
        data class Event(val title: String, val day: String, val hour: Int, val minute: Int, override val rest: String? = SAVE_EVENT) : Plan
        /** Opens a settings page. Only opens it: "turn on wifi" stays with the agent. */
        data class SettingsPage(val page: String, override val rest: String? = null) : Plan
        /** Several instant steps in a row ("open chrome and open a new tab"). */
        data class Chain(val steps: List<Plan>) : Plan { override val rest: String? get() = null }
    }

    enum class VolumeChange { UP, DOWN, MUTE, MAX }

    const val SEND = "tap Send to send the message"
    const val SEND_EMAIL = "tap Send to send the email"
    const val SAVE_EVENT = "tap Save to add the event"

    private val POLITE = Regex("""^(ok(ay)?\s+|hey\s+)?((?:wa+h?\s*-?\s*n(?:ee|i|ie|y)|wan+(?:ee|i|ie|y)|va+ni)[,.!]?\s*)?(please\s+|can you\s+|could you\s+)?""")
    /** "…please", "…for me", "…thanks" at the end: polite, not part of what to open. */
    private val POLITE_END = Regex("""[,\s]+(?:please|for me|thanks|thank you|now|right now)$""")
    private val OPEN_EN = Regex("""^(open|launch|start|go to)\s+(?:the\s+)?(?:app\s+)?(.+?)(?:\s+app)?$""")
    // Spanish / Portuguese: "abre YouTube", "abrir la app de Spotify", "abra o WhatsApp".
    private val OPEN_ES = Regex("""^(?:abre|abrir|ábreme|abreme|abra|inicia|lanza)\s+(?:la\s+app\s+(?:de\s+)?|la\s+aplicación\s+(?:de\s+)?|el\s+|la\s+|o\s+|a\s+)?(.+?)$""")
    // Hindi / Hinglish: "youtube kholo", "youtube open karo", "youtube chalao"
    private val OPEN_HI = Regex("""^(.+?)\s+(?:app\s+)?(kholo|khol do|open karo|open kar do|chalao|chala do|खोलो|खोल दो)$""")
    private val POLITE_ANY_CASE = Regex(POLITE.pattern, RegexOption.IGNORE_CASE)
    private val POLITE_END_ANY_CASE = Regex(POLITE_END.pattern, RegexOption.IGNORE_CASE)
    // "open settings and tap battery": that is just the Battery page, opened directly.
    private val SETTINGS_THEN = Regex("""^(?:open|go\s+to|launch)\s+(?:the\s+)?settings(?:\s+app)?\s*(?:,|\band\b|\bthen\b)\s*(?:then\s+)?(?:tap|open|go\s+to|select|click|choose)(?:\s+on)?\s+(?:the\s+)?(.+?)(?:\s+(?:option|section|page|settings|menu))?$""")
    private val THEN = Regex("""\s*(?:,|\band\b|\bthen\b|\baur\b|\bphir\b)\s+""")

    private val NEW_TAB = Regex("""^(?:open\s+)?(?:a\s+)?new\s+(?:chrome\s+|browser\s+)?tab(?:\s+in\s+(?:chrome|the browser))?(?:\s+(?:with|for|and go to)\s+(.+))?$""")
    private val URL = Regex("""^(?:https?://)?[a-z0-9-]+(\.[a-z0-9-]+)+(/\S*)?$""")
    private val YT_SEARCH = Regex("""^(?:search\s+(?:on\s+)?youtube\s+for\s+|youtube\s+(?:search|par|pe|me)\s+)(.+)$""")
    private val YT_PLAY = Regex("""^(?:play|search(?:\s+for)?)\s+(.+?)\s+(?:on|in)\s+youtube$""")
    private val YT_PLAY_HI = Regex("""^youtube\s+(?:pe|par|me)\s+(.+?)\s+(?:chalao|lagao|bajao|dikhao|search karo)$""")
    private val STORE_SEARCH = Regex("""^(?:search|look)\s+(?:the\s+)?(?:play\s*store|google\s+play|app\s+store)\s+for\s+(.+)$""")
    /** "search amazon for shoes": a search inside some app, not the web. The agent does those. */
    private val IN_APP_SEARCH = Regex("""^search\s+(?:the\s+|on\s+|in\s+)?(?!the\s+web\b|web\b|internet\b|google\b|online\b)[\w.'-]+(?:\s+[\w.'-]+)?(?:\s+app)?\s+for\s+.+$""")
    private val WEB_SEARCH = Regex("""^(?:google|search(?:\s+the\s+web)?\s+for|search|look up)\s+(.+)$""")
    private val TORCH = Regex("""^(?:turn|switch)\s+(on|off)\s+(?:the\s+)?(?:flash\s*light|torch)$|^(?:the\s+)?(?:flash\s*light|torch)\s+(on|off|jalao|band karo|bujhao)$""")
    // "brightness to max", "set the screen brightness to 40%", "make the screen brighter", "dim the screen".
    private val BRIGHTNESS = Regex("""^(?:(?:turn|set|put|make|change)\s+)?(?:the\s+)?(?:screen\s+|display\s+|phone\s+)?brightness\s+(?:all\s+the\s+way\s+)?(?:to\s+|at\s+)?(?:the\s+)?(max|maximum|full|highest|min|minimum|lowest|up|down|higher|lower|(\d{1,3})\s*(?:%|percent))$|^(max|maximum|full|min|minimum|lowest)\s+(?:screen\s+)?brightness$|^(?:make\s+)?(?:the\s+)?(?:screen|display|phone)\s+(brighter|dimmer|darker)$|^(brighten|dim)\s+(?:the\s+)?(?:screen|display)$""")
    private val VOLUME = Regex("""^(?:turn\s+(?:the\s+)?volume\s+(up|down)|volume\s+(up|down|max|full)|(mute)(?:\s+the\s+(?:phone|volume|sound))?|(?:make it\s+)?(louder|quieter|softer)|max(?:imum)?\s+volume)$""")
    private val TIMER = Regex("""^(?:set\s+(?:a\s+)?)?timer\s+(?:for\s+)?(\d+)\s*(sec(?:ond)?s?|min(?:ute)?s?|hours?|hrs?)$|^(?:set\s+(?:a\s+)?)?(\d+)\s*(sec(?:ond)?s?|min(?:ute)?s?|hours?|hrs?)\s+timer$""")
    private val ALARM = Regex("""^(?:set\s+(?:an?\s+|in\s+|and\s+)?)?alarm\s+(?:for\s+|at\s+)?(\d{1,2})(?:[:\s](\d{2}))?(?:\s*o'?\s?clock)?\s*(am|pm|a\.?m\.?|p\.?m\.?)?$""")

    // Commands carrying free text (a message, a place) are matched on the whole command, case
    // kept, before it is split at "and": "text Amit saying bread and milk" is one message.
    private val I = setOf(RegexOption.IGNORE_CASE)
    private val SAY = """(?:saying|that says|to say|and say|that)"""
    private val WA = """whats\s?app"""
    private val SMS = Regex("""^(?:send\s+(?:an?\s+)?(?:text(?:\s+message)?|sms)\s+to|text|sms)\s+(.+?)\s+$SAY\s+(.+)$""", I)
    private val WHATSAPP = listOf(
        // "whatsapp Amit saying hi", "send a whatsapp message to Amit that hi"
        Regex("""^(?:send\s+(?:an?\s+)?)?$WA(?:\s+message)?\s+(?:to\s+)?(.+?)\s+$SAY\s+(.+)$""", I),
        // "message Amit on WhatsApp (saying) hi"
        Regex("""^(?:send\s+(?:an?\s+)?message\s+to|message|msg|text)\s+(.+?)\s+on\s+$WA\s+(?:$SAY\s+)?(.+)$""", I),
        // "open WhatsApp and message Amit that hi"
        Regex("""^(?:open\s+$WA\s+(?:and|then)|on\s+$WA)\s+(?:send\s+(?:an?\s+)?message\s+to|message|msg|text|tell)\s+(.+?)\s+$SAY\s+(.+)$""", I),
        // "whatsapp pe Amit ko message karo ki ..."
        Regex("""^$WA\s+(?:pe|par)\s+(.+?)\s+ko\s+(?:message|msg)\s+(?:karo|kar do|bhejo|bhej do)\s+(?:ki\s+)?(.+)$""", I),
    )
    private val EMAIL = Regex("""^(?:send\s+(?:an?\s+)?)?e-?mail\s+(?:to\s+)?(.+?)(?:\s+(?:about|with\s+(?:the\s+)?subject|subject)\s+(.+?))?(?:\s+(?:saying|that says|with\s+(?:the\s+)?body|body|and say)\s+(.+))?$""", I)
    private val NAVIGATE = Regex("""^(?:navigate|get directions|show directions|give me directions|directions|take me|drive me|guide me)\s+to\s+(.+)$|^navigate\s+(?!to\b)(.+)$""")
    private val MAP = listOf(
        Regex("""^(?:find|show(?:\s+me)?|search(?:\s+for)?|look\s+for|where\s+(?:is|are))\s+(?:an?\s+|the\s+|some\s+)?(.+?)\s+(?:near\s+me|nearby|near\s+here|around\s+me|close\s+to\s+me)$"""),
        Regex("""^(?:find|show(?:\s+me)?|where\s+is|where'?s)\s+the\s+(?:nearest|closest)\s+(.+)$"""),
        Regex("""^(?:show(?:\s+me)?|find|locate)\s+(.+?)\s+on\s+(?:the\s+|a\s+)?(?:google\s+)?maps?$"""),
    )
    private val SPOTIFY = Regex("""^(?:play|put on|search(?:\s+for)?)\s+(.+?)\s+(?:on|in)\s+spotify$|^spotify\s+(?:pe|par|me)\s+(.+?)\s+(?:chalao|lagao|bajao)$""")
    private const val WEEKDAYS = "monday|tuesday|wednesday|thursday|friday|saturday|sunday"
    private val EVENT = Regex("""^(?:add|create|schedule|set up|make)\s+(?:an?\s+)?(?:new\s+)?(event|meeting|appointment)(?:\s+(?:called|titled|named|for))?(?:\s+(.+?))?(?:\s+(?:to|in|on)\s+my\s+calendar)?\s+(today|tomorrow|on\s+(?:$WEEKDAYS))\s+at\s+(.+?)(?:\s+(?:to|in|on)\s+my\s+calendar)?$""", I)
    private val TIME = Regex("""^(\d{1,2})(?:[:.\s](\d{2}))?\s*(am|pm|a\.m\.?|p\.m\.?)?$""")
    private val CALL = Regex("""^(?:call|phone|ring|dial)\s+(?:up\s+)?(.+)$""")
    private val CALL_HI = Regex("""^(.+?)\s+ko\s+(?:call|phone)\s+(?:karo|kar do|lagao|laga do)$""")
    private val SETTINGS = Regex("""^(?:open|show(?:\s+me)?|go\s+to|launch)\s+(?:the\s+|my\s+)?(.+?)\s+settings?$|^(.+?)\s+settings?\s+(?:kholo|khol do|open karo)$""")
    private val SETTINGS_PAGES = mapOf(
        "wifi" to "wifi", "wi-fi" to "wifi", "wi fi" to "wifi", "bluetooth" to "bluetooth",
        "display" to "display", "screen" to "display", "battery" to "battery",
        "sound" to "sound", "sounds" to "sound", "volume" to "sound", "location" to "location", "gps" to "location",
        "notification" to "notification", "notifications" to "notification",
        "app" to "app", "apps" to "app", "application" to "app",
    )
    private val NUMBER = Regex("""^\+?[\d\s().-]{3,}$""")
    private val ADDRESS = Regex("""^[\w.+-]+@[\w-]+(\.[\w-]+)+$""")
    private val SPOKEN_ADDRESS = Regex("""^([\w.+-]+) at ([\w-]+(?: dot [\w-]+)+)$""", I)
    /** Words that show the "name" is really part of a sentence ("call it a day", "text me later"). */
    private val NOT_A_NAME = setOf(
        "me", "it", "him", "her", "them", "us", "you", "everyone", "everybody", "someone", "somebody",
        "the", "a", "an", "this", "that", "these", "those", "back", "later", "tomorrow", "today", "tonight",
        "now", "again", "on", "at", "in", "for", "from", "to", "and", "or", "about", "off", "up", "out", "with",
    )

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
        val original = command.trim()
            .trimEnd('.', '!', '?', '।')
            .replace(POLITE_ANY_CASE, "")
            .trim()
            .replace(POLITE_END_ANY_CASE, "")
            .trim()
        val text = original.lowercase()
        if (text.isEmpty()) return null
        freeText(original)?.let { return it }
        SETTINGS_THEN.matchEntire(text)?.let { m -> SETTINGS_PAGES[m.groupValues[1]]?.let { return Plan.SettingsPage(it) } }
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

    /** Commands whose last part is free text; [s] still has its original case. */
    private fun freeText(s: String): Plan? {
        SMS.matchEntire(s)?.let { m -> return who(m.groupValues[1])?.let { Plan.Sms(it, body(m.groupValues[2]) ?: return null) } }
        for (r in WHATSAPP) r.matchEntire(s)?.let { m ->
            return who(m.groupValues[1])?.let { Plan.WhatsApp(it, body(m.groupValues[2]) ?: return null) }
        }
        EMAIL.matchEntire(s)?.let { m ->
            val subject = m.groupValues[2].trim().ifEmpty { null }
            val body = body(m.groupValues[3])
            if (subject == null && body == null) return null
            return who(m.groupValues[1])?.let { Plan.Email(it, subject, body) }
        }
        EVENT.matchEntire(s)?.let { m -> return event(m) }
        val text = s.lowercase()
        // A place or song that runs on ("... and play music") is a longer goal: leave it to the agent.
        fun one(q: String) = q.trim().takeIf { it.isNotEmpty() && !THEN.containsMatchIn(it) }
        NAVIGATE.matchEntire(text)?.let { m ->
            val place = one(m.groupValues[1].ifEmpty { m.groupValues[2] }) ?: return null
            return if (Regex("""\b(settings?|screen|app|tab|page)\b""").containsMatchIn(place)) null else Plan.Navigate(place)
        }
        for (r in MAP) r.matchEntire(text)?.let { m -> return one(m.groupValues[1])?.let { Plan.MapSearch(it) } }
        SPOTIFY.matchEntire(text)?.let { m ->
            val q = one(m.groupValues[1].ifEmpty { m.groupValues[2] }) ?: return null
            return Plan.Spotify(q, "play the first result for \"$q\" on Spotify")
        }
        return null
    }

    /** A contact name (1-3 words), a phone number or an email address; null if it is none of these. */
    private fun who(raw: String): String? {
        var s = raw.trim().replace(Regex("""^my\s+""", RegexOption.IGNORE_CASE), "")
        SPOKEN_ADDRESS.matchEntire(s)?.let { m -> s = m.groupValues[1] + "@" + m.groupValues[2].replace(" dot ", ".") }
        if (ADDRESS.matches(s)) return s
        if (NUMBER.matches(s)) return s.filter { it.isDigit() || it == '+' }.takeIf { it.count(Char::isDigit) >= 3 }
        val words = s.split(Regex("""\s+"""))
        if (words.size !in 1..3) return null
        if (words.any { w -> w.lowercase() in NOT_A_NAME || !w.all { it.isLetter() || it == '.' || it == '-' || it == '\'' } }) return null
        return s
    }

    private fun body(raw: String) = raw.trim().removePrefix("that ").trim().ifEmpty { null }

    private fun event(m: MatchResult): Plan? {
        val (kind, rawTitle, rawDay, rawTime) = m.destructured
        val time = parseTime(numbersAsDigits(rawTime.lowercase().trim())) ?: return null
        val kindName = kind.lowercase().replaceFirstChar { it.uppercase() }
        var title = rawTitle.trim()
        // "add a meeting with Amit" → "Meeting with Amit"
        if (title.isEmpty() || title.lowercase().startsWith("with ")) title = "$kindName $title".trim()
        return Plan.Event(title, rawDay.lowercase().removePrefix("on").trim(), time.first, time.second)
    }

    /** "3 pm", "3:30 pm", "15:30", "noon"; a bare "3" could be morning or afternoon, so null. */
    fun parseTime(s: String): Pair<Int, Int>? {
        if (s == "noon" || s == "12 noon") return 12 to 0
        if (s == "midnight") return 0 to 0
        val m = TIME.matchEntire(s) ?: return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        val ampm = m.groupValues[3]
        if (min > 59) return null
        when {
            ampm.isEmpty() -> if (h !in 13..23) return null
            h !in 1..12 -> return null
            ampm.startsWith("p") && h < 12 -> h += 12
            ampm.startsWith("a") && h == 12 -> h = 0
        }
        return h to min
    }

    /** Days from today (Calendar.DAY_OF_WEEK [today], Sunday = 1) to [day]; a weekday is always ahead. */
    fun daysAhead(day: String, today: Int): Int = when (day) {
        "today" -> 0
        "tomorrow" -> 1
        else -> ((WEEKDAYS.split('|').indexOf(day) + 2 - today + 7) % 7).let { if (it == 0) 7 else it }
    }

    private fun single(head: String, rest: String?): Plan? {
        GLOBALS[head]?.let { return Plan.Global(it, rest) }
        SETTINGS.matchEntire(head)?.let { m ->
            SETTINGS_PAGES[m.groupValues[1].ifEmpty { m.groupValues[2] }]?.let { return Plan.SettingsPage(it, rest) }
        }
        // A call can't be followed by more steps on screen ("call Amit and tell him ..."), so only alone.
        (CALL.matchEntire(head) ?: CALL_HI.matchEntire(head))?.let { m ->
            return if (rest == null) who(m.groupValues[1])?.let { Plan.Call(it) } else null
        }
        NEW_TAB.matchEntire(head)?.let { m -> return Plan.NewTab(m.groupValues[1].ifBlank { null }?.let(::urlOrSearch), rest) }
        TORCH.matchEntire(head)?.let { m ->
            val w = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return Plan.Torch(w == "on" || w == "jalao", rest)
        }
        BRIGHTNESS.matchEntire(head)?.let { m ->
            val g = m.groupValues
            val w = g[1].ifEmpty { g[3] }.ifEmpty { g[4] }.ifEmpty { g[5] }
            return when {
                g[2].isNotEmpty() -> g[2].toInt().takeIf { it <= 100 }?.let { Plan.Brightness(it, rest = rest) }
                w in setOf("max", "maximum", "full", "highest") -> Plan.Brightness(100, rest = rest)
                w in setOf("min", "minimum", "lowest") -> Plan.Brightness(0, rest = rest)
                w in setOf("up", "higher", "brighter", "brighten") -> Plan.Brightness(null, up = true, rest = rest)
                else -> Plan.Brightness(null, up = false, rest = rest)
            }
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
            ?: OPEN_ES.matchEntire(head)?.groupValues?.get(1)?.takeUnless { Regex("""ajustes|configuraci|config\b""").containsMatchIn(it) }
        if (open != null) {
            if (URL.matches(open)) return Plan.NewTab(asUrl(open), rest)
            // "open the settings for wifi" is not an app name; keep it to a couple of words.
            if (open.split(' ').size <= 3) return Plan.OpenApp(open.trim(), rest)
        }
        STORE_SEARCH.matchEntire(head)?.let { return Plan.StoreSearch(it.groupValues[1].trim(), rest) }
        if (IN_APP_SEARCH.matches(head)) return null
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
