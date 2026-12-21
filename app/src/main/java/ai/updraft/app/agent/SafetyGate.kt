package ai.updraft.app.agent

import java.net.URI
import kotlin.math.abs

/**
 * Decides which actions need the user's explicit OK before they run.
 * Covers taps, coordinate taps, tap-like swipes, non-editable "type" fallbacks and deep links.
 * Only a real tap on Allow (or adb in debug builds) approves — never the model, a timer or a
 * synthetic event.
 */
object SafetyGate {
    val SAFE_LINK_SCHEMES = setOf("geo", "mailto", "sms", "smsto", "tel", "spotify")
    val SAFE_LINK_HOSTS = setOf(
        "wa.me",
        "www.youtube.com", "youtube.com", "m.youtube.com",
        "www.google.com", "maps.google.com", "play.google.com",
        "open.spotify.com",
    )

    private val PERMISSION_PACKAGES = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
    )

    private val RISKY_WORDS = listOf(
        // English
        "send", "send money", "pay", "pay now", "buy", "purchase", "order", "checkout",
        "check out", "place order", "delete", "remove", "uninstall", "erase", "reset",
        "factory", "wipe", "format", "transfer", "withdraw", "confirm", "subscribe",
        "post", "publish", "share", "reply", "forward", "call", "book", "donate",
        "sign out", "log out", "logout", "unfriend", "block", "report", "accept",
        "approve", "allow", "grant", "install", "submit", "authorize", "authorise",
        "revoke", "deactivate", "while using the app", "only this time",
        // Spanish
        "enviar", "pagar", "comprar", "pedir", "eliminar", "borrar", "desinstalar",
        "transferir", "confirmar", "publicar", "compartir", "llamar", "permitir",
        "instalar", "aceptar", "aprobar", "cerrar sesión", "bloquear",
        // Hindi / Hinglish
        "भेजें", "भेजो", "भुगतान", "खरीदें", "हटाएं", "डिलीट", "पुष्टि", "अनुमति",
        "इंस्टॉल", "bhejo", "bhejein",
    )
    private val WORD = RISKY_WORDS.map {
        Regex("(^|[^\\p{L}])${Regex.escape(it)}([^\\p{L}]|$)", RegexOption.IGNORE_CASE)
    }

    private val CANCEL_PHRASE = Regex(
        """^(cancel|deny|don'?t allow|do not allow|never allow|not now|back|no thanks|reject|decline)$""",
        RegexOption.IGNORE_CASE,
    )

    // Contact picker rows look like "Send to 555-1234 · 5551234": selecting a recipient isn't sending.
    private val CONTACT_PICKER_ROW = Regex("""^send to\s+.+""", RegexOption.IGNORE_CASE)

    private val RISKY_VIEW_ID = Regex(
        """(^|[_-])(send|pay|delete|remove|uninstall|transfer|checkout|confirm|publish|submit|purchase|order|block|logout|signout|approve|allow|install|grant|call)($|[_-])""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_ACTION_VIEW_ID = Regex(
        """(search|input|edit|text|bar|box|container|list)""",
        RegexOption.IGNORE_CASE,
    )

    private val SCHEME_PREFIX = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*):""")

    /** True for a swipe so short it behaves like a tap on Android. */
    fun isTapLikeSwipe(a: Action.Swipe): Boolean = abs(a.x1 - a.x2) <= 25 && abs(a.y1 - a.y2) <= 25

    /** Pure URI allowlist used by both Executor and Planner (JVM-testable without android.net.Uri). */
    fun isAllowedLink(uri: String): Boolean {
        val u = uri.trim()
        if (u.isEmpty() || u.any { it.isWhitespace() }) return false
        val scheme = SCHEME_PREFIX.find(u)?.groupValues?.get(1)?.lowercase() ?: return false
        val rest = u.substring(scheme.length + 1)
        if (rest.isEmpty()) return false
        return when (scheme) {
            in SAFE_LINK_SCHEMES -> true
            "market" -> u.startsWith("market://details?", ignoreCase = true) ||
                u.startsWith("market://search?", ignoreCase = true)
            "https" -> hostOf(u) != null
            else -> false
        }
    }

    /** True if opening [uri] should ask the user first (unknown https host or disallowed URI). */
    fun needsLinkConfirm(uri: String): Boolean {
        if (!isAllowedLink(uri)) return true
        val u = uri.trim()
        val scheme = SCHEME_PREFIX.find(u)?.groupValues?.get(1)?.lowercase() ?: return true
        if (scheme != "https") return false
        val host = hostOf(u) ?: return true
        return host !in SAFE_LINK_HOSTS
    }

    /** Returns the lowercase host of an https:// URI, or null if malformed. */
    fun hostOf(uri: String): String? = runCatching {
        URI(uri.trim()).host?.lowercase()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun linkLabel(uri: String): String =
        (hostOf(uri) ?: uri.trim()).take(40)

    /** Returns a short human description of why this needs approval, or null if it can just run. */
    fun reasonToConfirm(
        action: Action,
        target: UiElement?,
        modelSaysRisky: Boolean,
        sensitiveScreen: Boolean = false,
    ): String? {
        if (action is Action.Link) {
            return if (needsLinkConfirm(action.uri) || modelSaysRisky) {
                "Open link “${linkLabel(action.uri)}”?"
            } else null
        }

        val acts = when (action) {
            is Action.Tap, is Action.LongPress, is Action.TapAt, is Action.Point -> true
            // Executor.type falls back to tapping non-editable targets (e.g. search bar buttons).
            is Action.Type -> action.index != null && target != null && !target.editable
            is Action.Swipe -> isTapLikeSwipe(action) || modelSaysRisky
            else -> false
        }
        if (!acts) return null

        val label = target?.label?.trim().orEmpty()
        val isRawPoint = action is Action.Point || action is Action.TapAt || action is Action.Swipe
        if (target == null && isRawPoint) {
            return if (modelSaysRisky || sensitiveScreen) "Do this step?" else null
        }

        // System permission prompts and package installers: confirm anything except explicit deny/cancel.
        if (target != null && target.packageName in PERMISSION_PACKAGES && !CANCEL_PHRASE.matches(label)) {
            return if (label.isNotEmpty()) "Tap “${label.take(40)}”?" else "Do this step?"
        }

        val parts = label.split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
        val isButton = target?.role in setOf("Button", "ImageButton")
        val labelHit = parts.any { part ->
            val isCommand = isButton || (part.split(Regex("\\s+")).size <= 4 && !CONTACT_PICKER_ROW.matches(part))
            isCommand && !CANCEL_PHRASE.matches(part) && WORD.any { it.containsMatchIn(part) }
        }

        val viewIdName = target?.viewId?.substringAfter(":id/").orEmpty()
        val idHit = viewIdName.isNotEmpty() &&
            !NON_ACTION_VIEW_ID.containsMatchIn(viewIdName) &&
            RISKY_VIEW_ID.containsMatchIn(camelToSnake(viewIdName))

        return when {
            labelHit || idHit || modelSaysRisky -> if (label.isNotEmpty()) "Tap “${label.take(40)}”?" else "Do this step?"
            else -> null
        }
    }

    private fun camelToSnake(s: String): String =
        s.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
}
