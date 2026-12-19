package ai.updraft.app.agent

/**
 * Decides which actions need the user's explicit OK before they run.
 * Either signal is enough: the model flagging the step as risky, or the target's label
 * matching a consequential word. Only a real tap on Allow (or adb in debug builds) approves —
 * never the model, a timer or a synthetic event.
 */
object SafetyGate {
    private val RISKY_WORDS = listOf(
        "send", "pay", "buy", "purchase", "order", "checkout", "check out", "place order",
        "delete", "remove", "uninstall", "erase", "reset", "factory", "transfer", "withdraw",
        "confirm", "subscribe", "post", "publish", "share", "reply", "call", "book", "donate",
        "sign out", "log out", "logout", "unfriend", "block", "report", "accept", "approve",
    )
    private val WORD = RISKY_WORDS.map { Regex("(^|[^\\p{L}])${Regex.escape(it)}([^\\p{L}]|$)", RegexOption.IGNORE_CASE) }

    /** Returns a short human description of why this needs approval, or null if it can just run. */
    fun reasonToConfirm(action: Action, target: UiElement?, modelSaysRisky: Boolean): String? {
        val acts = action is Action.Tap || action is Action.LongPress || action is Action.TapAt
        if (!acts) return null
        val label = target?.label?.trim().orEmpty()
        // A risky word only counts when the target *is* that command: a button, or a short label
        // like "Send" / "Place order". A list row such as "Send to 555-1234 · 5551234" just picks
        // a contact, so it doesn't ask (the model can still flag it as risky).
        val head = label.substringBefore(" · ")
        val isCommand = target?.role in setOf("Button", "ImageButton") || head.split(Regex("\\s+")).size <= 2
        val hit = if (isCommand) WORD.indexOfFirst { it.containsMatchIn(head) } else -1
        return when {
            hit >= 0 -> "Tap “${label.take(40)}”?"
            modelSaysRisky -> if (label.isNotEmpty()) "Tap “${label.take(40)}”?" else "Do this step?"
            else -> null
        }
    }
}
