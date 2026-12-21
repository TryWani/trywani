package ai.updraft.app.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** One thing on screen the model can refer to by [index]. */
data class UiElement(
    val index: Int,
    val role: String,
    val label: String,
    val viewId: String?,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val focused: Boolean,
    val enabled: Boolean,
    /** For sliders: "current (min-max)", e.g. "72 (0-100)". */
    val value: String? = null,
    val packageName: String,
    /** Display size, to express positions in 0-1000 coordinates. */
    val screenW: Int = 1,
    val screenH: Int = 1,
) {
    /** Identity used to check the target is still the same thing just before acting. */
    val fingerprint: String get() = "$role|$viewId|$label|${bounds.flattenToString()}"

    fun toLine(): String = buildString {
        append('[').append(index).append("] ").append(role)
        if (label.isNotEmpty()) append(" \"").append(label).append('"')
        viewId?.substringAfter(":id/")?.let { append(" #").append(it) }
        // 0-1000 across / down, the same scale the model uses on screenshots.
        append(" @").append(bounds.centerX() * 1000 / screenW).append(',').append(bounds.centerY() * 1000 / screenH)
        val flags = buildList {
            value?.let { add("value $it") }
            if (clickable) add("tap")
            if (editable) add("edit")
            if (scrollable) add("scroll")
            if (checkable) add(if (checked) "on" else "off")
            if (focused) add("focused")
            if (!enabled) add("disabled")
        }
        if (flags.isNotEmpty()) append(" {").append(flags.joinToString(",")).append('}')
    }
}

/**
 * A frozen reading of the screen. Element indices are only valid for this snapshot;
 * the executor re-checks each target against its fingerprint before acting.
 */
class ScreenSnapshot(
    val foregroundPackage: String?,
    val elements: List<UiElement>,
    internal val nodes: List<AccessibilityNodeInfo>,
    val keyboardOpen: Boolean = false,
    /** Human name of the foreground app, e.g. "Settings". */
    val foregroundLabel: String? = null,
    /** A banking/password/... app ([Sensitive]): values in [elements] are masked. */
    val sensitive: Boolean = false,
    val takenAtMs: Long = System.currentTimeMillis(),
) {
    fun toPrompt(): String = buildString {
        append("app: ")
        if (foregroundLabel != null) append(foregroundLabel).append(" (").append(foregroundPackage).append(')')
        else append(foregroundPackage ?: "unknown")
        if (sensitive) append(" (sensitive: values hidden)")
        if (keyboardOpen) append(" (keyboard open)")
        append('\n')
        elements.forEach { append(it.toLine()).append('\n') }
    }
}

object ScreenReader {
    private const val MAX_LABEL = 80
    private const val MAX_ELEMENTS = 300
    /** A tappable ancestor this many levels up still owns a text node's words (as before: 6). */
    private const val ANCESTOR_HOPS = 6
    private const val NO_CLICKABLE_ANCESTOR = 99

    private var screenW = 1
    private var screenH = 1
    /** Package -> sensitive, decided once with its app name (needs the PackageManager). */
    private val sensitivePackages = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val ultraSensitivePackages = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun capture(service: AccessibilityService): ScreenSnapshot {
        val wm = service.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        val display = wm.maximumWindowMetrics.bounds
        screenW = display.width().coerceAtLeast(1)
        screenH = display.height().coerceAtLeast(1)
        val elements = ArrayList<UiElement>()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val ownPackage = service.packageName

        // Top-most windows first so dialogs/keyboards come before what they cover.
        val windows = service.windows
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .sortedByDescending { it.layer }
        // The keyboard is skipped: we type with ACTION_SET_TEXT, and its ~40 keys would drown
        // the real content. We only note that it is open.
        val keyboardOpen = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        // Small system strips (status bar, the green "microphone in use" dot that is always on
        // while "Hey Wani" listens) are noise; big system windows (notification shade) stay.
        val minSystemHeight = screenH * 0.15
        val contentWindows = windows.filter { w ->
            w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                !(w.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                    Rect().also(w::getBoundsInScreen).height() < minSystemHeight)
        }
        val roots = contentWindows.mapNotNull(::rootOf).toMutableList()
        // While an app restarts (e.g. after a theme change) its window can be missing from the
        // list for a moment; the active window is the best stand-in.
        if (roots.none { it.packageName != null && it.packageName.toString() != ownPackage && it.window?.type == AccessibilityWindowInfo.TYPE_APPLICATION }) {
            service.rootInActiveWindow?.let { active -> if (roots.none { it == active }) roots.add(active) }
        }

        val foreground = contentWindows
            .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName != ownPackage }
            ?.root?.packageName?.toString()
        // Decide which apps are sensitive before reading them: [ownLabel] masks their values.
        roots.forEach { r -> r.packageName?.toString()?.let { isSensitive(service, it) } }
        var anySensitive = false
        for (root in roots) {
            val pkg = root.packageName?.toString() ?: continue
            if (pkg == ownPackage) continue
            if (isSensitive(service, pkg)) anySensitive = true
            walk(root, elements, nodes, NO_CLICKABLE_ANCESTOR)
            if (elements.size >= MAX_ELEMENTS) break
        }
        // Window list can lag during transitions; fall back to the active window.
        if (elements.isEmpty()) service.rootInActiveWindow?.takeIf { it.packageName != ownPackage }?.let { active ->
            active.packageName?.toString()?.let { pkg -> if (isSensitive(service, pkg)) anySensitive = true }
            walk(active, elements, nodes, NO_CLICKABLE_ANCESTOR)
        }
        if (elements.size < 2) {
            android.util.Log.w("Updraft", "read: ${elements.size} elements; windows=" + windows.joinToString { w ->
                val r = w.root
                "${w.type}/${w.layer}/${r?.packageName}/vis=${r?.isVisibleToUser}/kids=${r?.childCount}"
            })
        }
        val label = foreground?.let { appLabel(service, it) }
        val sensitive = anySensitive || (foreground != null && isSensitive(service, foreground))
        return ScreenSnapshot(foreground, elements, nodes, keyboardOpen = keyboardOpen, foregroundLabel = label, sensitive = sensitive)
    }

    /** Is a sensitive app showing (including split screen or system overlays)? Then no screenshots. */
    fun sensitiveOnScreen(service: AccessibilityService): Boolean {
        val windowSensitive = service.windows.any { w ->
            w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                w.root?.packageName?.toString()?.let { isSensitive(service, it) } == true
        }
        if (windowSensitive) return true
        val activePkg = service.rootInActiveWindow?.packageName?.toString()
        return activePkg != null && isSensitive(service, activePkg)
    }

    private fun isSensitive(service: AccessibilityService, pkg: String): Boolean {
        val label = appLabel(service, pkg)
        ultraSensitivePackages.getOrPut(pkg) { Sensitive.isUltraSensitive(pkg, label) }
        return sensitivePackages.getOrPut(pkg) { Sensitive.isSensitive(pkg, label) }
    }

    private fun appLabel(service: AccessibilityService, pkg: String): String? = runCatching {
        val pm = service.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()

    // Bulk prefetch (getRoot/getChild with FLAG_PREFETCH_DESCENDANTS_HYBRID) was tried: the first
    // read after a screen change got slower (~130 -> ~280 ms), it fetches subtrees we skip.
    private fun rootOf(w: AccessibilityWindowInfo): AccessibilityNodeInfo? = w.root
    private fun childOf(node: AccessibilityNodeInfo, i: Int): AccessibilityNodeInfo? = node.getChild(i)

    /**
     * [hopsToClickable]: levels up to the nearest tappable ancestor (or more than [ANCESTOR_HOPS]).
     * Passed down instead of walking up through getParent() for every text node.
     */
    private fun walk(node: AccessibilityNodeInfo, out: MutableList<UiElement>, nodes: MutableList<AccessibilityNodeInfo>, hopsToClickable: Int) {
        if (out.size >= MAX_ELEMENTS) return
        val bounds = Rect().also(node::getBoundsInScreen)
        // Some apps (React Native, e.g. Swiggy) mark container nodes "not visible" while their
        // children are on screen, so only skip the node itself, never its whole subtree.
        if (node.isVisibleToUser && bounds.width() > 0 && bounds.height() > 0) {
            val actionable = node.isClickable || node.isLongClickable || node.isEditable ||
                node.isScrollable || node.isCheckable || node.rangeInfo != null
            val ownText = ownLabel(node)
            // Keep things you can act on, plus plain text that gives context.
            // Text inside a tappable parent is folded into that parent's label instead.
            if (actionable || (ownText.isNotEmpty() && hopsToClickable > ANCESTOR_HOPS)) {
                val label = if (ownText.isNotEmpty()) ownText else descendantText(node)
                val nodePkg = node.packageName?.toString().orEmpty()
                val hideValue = sensitivePackages[nodePkg] ?: Sensitive.isSensitive(nodePkg)
                out += UiElement(
                    index = out.size,
                    role = role(node),
                    label = label.take(MAX_LABEL),
                    viewId = node.viewIdResourceName,
                    bounds = bounds,
                    clickable = node.isClickable || node.isLongClickable,
                    editable = node.isEditable,
                    scrollable = node.isScrollable,
                    checkable = node.isCheckable,
                    checked = node.isChecked,
                    focused = node.isFocused,
                    enabled = node.isEnabled,
                    value = if (hideValue) null else node.rangeInfo?.let { r -> "${num(r.current)} (${num(r.min)}-${num(r.max)})" },
                    packageName = nodePkg,
                    screenW = screenW,
                    screenH = screenH,
                )
                nodes += node
            }
        }
        val childHops = if (node.isClickable || node.isLongClickable) 1 else (hopsToClickable + 1).coerceAtMost(NO_CLICKABLE_ANCESTOR)
        for (i in 0 until node.childCount) childOf(node, i)?.let { walk(it, out, nodes, childHops) }
    }

    internal fun ownLabel(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return Sensitive.HIDDEN
        val text = listOfNotNull(node.text, node.contentDescription, node.hintText.takeIf { node.text.isNullOrEmpty() })
            .map { it.toString().replace('\n', ' ').trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val pkg = node.packageName?.toString() ?: return text
        if (pkg == "com.android.systemui") return Sensitive.maskCodes(text)
        val ultra = ultraSensitivePackages[pkg] ?: Sensitive.isUltraSensitive(pkg)
        if (ultra) {
            if (node.isEditable) return Sensitive.HIDDEN
            return if (!node.isClickable && !node.isLongClickable) Sensitive.HIDDEN else Sensitive.mask(text)
        }
        val sensitive = sensitivePackages[pkg] ?: Sensitive.isSensitive(pkg)
        if (!sensitive) return text
        // Sensitive app: keep what a thing is, hide what it holds. The executor re-checks
        // targets through here too, so masked labels still match when acting.
        return if (node.isEditable && !node.text.isNullOrEmpty()) Sensitive.HIDDEN else Sensitive.mask(text)
    }

    private fun descendantText(node: AccessibilityNodeInfo, depth: Int = 0): String {
        if (depth > 4) return ""
        val parts = ArrayList<String>()
        for (i in 0 until node.childCount) {
            val child = childOf(node, i) ?: continue
            val text = ownLabel(child).ifEmpty { descendantText(child, depth + 1) }
            if (text.isNotEmpty()) parts += text
            if (parts.size == 3) break
        }
        return parts.joinToString(" · ")
    }


    private fun num(f: Float): String = if (f == f.toLong().toFloat()) f.toLong().toString() else "%.1f".format(f)

    private fun role(node: AccessibilityNodeInfo): String {
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"
        return when {
            node.rangeInfo != null -> "Slider"
            node.isEditable -> "Input"
            node.isCheckable && cls.contains("Switch") -> "Switch"
            node.isCheckable -> "Checkbox"
            cls.contains("Button") -> "Button"
            cls.contains("Image") -> if (node.isClickable) "ImageButton" else "Image"
            cls.contains("RecyclerView") || cls.contains("ListView") || cls.contains("ScrollView") -> "List"
            cls.contains("TextView") -> if (node.isClickable) "Button" else "Text"
            else -> cls
        }
    }
}
