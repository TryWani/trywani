package ai.updraft.app.agent

/**
 * Confirms "turn X on/off" without a model call: the switch that was tapped now shows the
 * asked state, and its row names what the request named. Anything unclear returns false
 * and the model check runs as before (a wrong "done" is the worst outcome).
 */
object ToggleCheck {

    private val OFF = Regex("""\b(?:off|disable|deactivate|stop|desactiva\w*|apaga\w*|quita\w*|band|bandh)\b""")
    private val ON = Regex("""\b(?:on|enable|activate|start|activa\w*|enciende|enciénde\w*|pon\w*|chalu|chaalu)\b""")
    private val FILLER = setOf(
        "turn", "switch", "toggle", "the", "please", "mode", "setting", "settings", "enable", "disable",
        "activate", "deactivate", "and", "for", "phone", "kar", "karo", "kardo", "do", "el", "la", "los", "las", "modo",
    )

    private val MORE = Regex("""[,;]|\b(?:and|then|after|also|aur|phir|y|luego|después)\b""")

    /** One thing to switch, nothing after it ("turn off wifi", not "turn off wifi and open maps"). */
    fun simple(goal: String): Boolean = wanted(goal) != null && !MORE.containsMatchIn(goal.lowercase())

    /** true = the request wants it on, false = off, null = can't tell (both or neither). */
    fun wanted(goal: String): Boolean? {
        val g = goal.lowercase()
        val off = OFF.containsMatchIn(g)
        val on = ON.containsMatchIn(g)
        return if (off == on) null else on
    }

    /** The content words of the request ("dark", "wifi"), in a form that matches "Wi‑Fi", "Dark theme". */
    fun words(goal: String): List<String> = goal.lowercase().split(Regex("""[^\p{L}\p{N}-]+"""))
        .map { it.replace("-", "") }
        .filter { it.length >= 3 && it !in FILLER && !OFF.matches(it) && !ON.matches(it) }

    fun names(goal: String, rowText: String): Boolean {
        val row = rowText.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), "")
        return words(goal).any { w -> row.contains(w) || (w.length >= 5 && row.contains(w.dropLast(1))) }
    }

    /** One switch, before and after: true when it flipped to the asked state on a row named like the request. */
    fun confirms(goal: String, wasOn: Boolean, isOn: Boolean, rowText: String): Boolean {
        val want = wanted(goal) ?: return false
        return wasOn != isOn && isOn == want && names(goal, rowText)
    }
}
