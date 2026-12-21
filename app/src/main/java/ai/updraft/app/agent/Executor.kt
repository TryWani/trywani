package ai.updraft.app.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import ai.updraft.app.service.HighlightOverlay
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Carries out [Action]s. Must be called off the main thread (gestures block until done).
 *
 * Safety rules (adapted from Opensky's review rules, MIT):
 *  - targets come from the latest snapshot and are re-checked just before input;
 *    if the element moved or changed, we refuse instead of guessing.
 *  - no automatic retries of taps or typing.
 *  - [stopped] is checked before every input; once set, nothing else runs.
 */
class Executor(
    private val service: AccessibilityService,
    private val overlay: HighlightOverlay,
    /** Hides our own floating UI (true) / brings it back (false) around raw gestures. */
    private val ownUiHidden: (Boolean) -> Unit = {},
) {
    val stopped = AtomicBoolean(false)

    @Volatile var snapshot: ScreenSnapshot? = null
        private set

    private val main = Handler(Looper.getMainLooper())

    fun run(action: Action): ActionResult {
        if (stopped.get() && action !is Action.Read) return ActionResult.fail("stopped by user")
        return try {
            when (action) {
                Action.Read -> read()
                is Action.Tap -> tap(action.index, long = false)
                is Action.LongPress -> tap(action.index, long = true)
                is Action.TapAt -> tapAt(action.x, action.y)
                is Action.Point -> screenPoint(action).let { (x, y) -> tapAt(x, y) }
                Action.Look -> ActionResult.ok("screenshot next turn")
                is Action.Type -> type(action.index, action.text)
                is Action.Scroll -> scroll(action.index, action.forward)
                is Action.SetValue -> setValue(action.index, action.value)
                is Action.Swipe -> swipe(action)
                is Action.Global -> global(action.name)
                is Action.Open -> open(action.app)
                is Action.Link -> link(action.uri, action.pkg)
                is Action.Wait -> { Thread.sleep(action.ms); ActionResult.ok("waited ${action.ms}ms") }
                Action.ListApps -> ActionResult.ok(launchableApps().joinToString("\n") { "${it.first} (${it.second})" })
            }
        } catch (e: Exception) {
            ActionResult.fail("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun read(): ActionResult {
        val t = android.os.SystemClock.elapsedRealtime()
        val snap = ScreenReader.capture(service)
        android.util.Log.d("Updraft", "read: ${android.os.SystemClock.elapsedRealtime() - t}ms, ${snap.elements.size} elements (${snap.foregroundPackage})")
        snapshot = snap
        return ActionResult.ok(snap.toPrompt().trimEnd())
    }

    // ---- target resolution -------------------------------------------------

    private class Target(val element: UiElement, val node: AccessibilityNodeInfo)

    private fun resolve(index: Int): Target {
        val snap = snapshot ?: throw IllegalStateException("read the screen first")
        val element = snap.elements.getOrNull(index) ?: throw IllegalArgumentException("no element [$index] on screen")
        return try {
            check(snap, index, element)
        } catch (e: IllegalStateException) {
            refind(element) ?: throw e
        }
    }

    /**
     * The target moved (e.g. a page was still sliding in). If the fresh screen has exactly one
     * element with the same role, label and id, it is the same thing in a new place: use that.
     * Anything else (gone, relabeled, ambiguous) still refuses.
     */
    private fun refind(old: UiElement): Target? {
        if (old.label.isEmpty() && old.viewId == null) return null
        val fresh = ScreenReader.capture(service)
        val matches = fresh.elements.filter { it.role == old.role && it.label == old.label && it.viewId == old.viewId }
        val match = matches.singleOrNull() ?: return null
        // Deliberately keep [snapshot] as the model saw it: later actions in the same batch use
        // indices from that screen, and must not be silently re-pointed at the fresh one.
        return Target(match, fresh.nodes[match.index])
    }

    private fun check(snap: ScreenSnapshot, index: Int, element: UiElement): Target {
        val node = snap.nodes[index]
        // Re-check right before input: the screen may have changed since the model looked.
        if (!node.refresh()) throw IllegalStateException("[$index] is gone; read the screen again")
        val now = Rect().also(node::getBoundsInScreen)
        // Text fields change their own text as you type, so only their position is compared.
        val labelChanged = !node.isEditable &&
            ScreenReader.ownLabel(node).let { it.isNotEmpty() && !element.label.startsWith(it.take(80)) }
        if (now != element.bounds || labelChanged) {
            throw IllegalStateException("[$index] changed since the screen was read; read it again")
        }
        if (!node.isVisibleToUser) throw IllegalStateException("[$index] is no longer visible")
        return Target(element, node)
    }

    private fun checkNotStopped() {
        if (stopped.get()) throw IllegalStateException("stopped by user")
    }

    // ---- actions -----------------------------------------------------------

    private fun tap(index: Int, long: Boolean): ActionResult {
        val t = resolve(index)
        if (!t.element.enabled) return ActionResult.fail("[$index] is disabled")
        if (!long && Shortcuts.isVoiceButton(t.element.label, t.element.viewId)) {
            return ActionResult.fail("[$index] is voice search; not needed - type instead, results show as you type")
        }
        highlight(t.element.bounds, if (long) "hold" else "tap")
        checkNotStopped()
        // Prefer the semantic action on the node or its nearest clickable parent; it works even
        // when something is drawn on top. Fall back to a real touch at the centre.
        val actionId = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var n: AccessibilityNodeInfo? = t.node
        var hops = 0
        while (n != null && hops < 4) {
            val can = if (long) n.isLongClickable else n.isClickable
            if (can && n.performAction(actionId)) return ActionResult.ok("${if (long) "held" else "tapped"} [$index] ${t.element.label}")
            n = n.parent
            hops++
        }
        val b = t.element.bounds
        return if (gesture(b.centerX().toFloat(), b.centerY().toFloat(), duration = if (long) 700 else 60))
            ActionResult.ok("touched [$index] ${t.element.label}")
        else ActionResult.fail("tap on [$index] was not delivered")
    }

    /** Full display size in pixels (the screenshot covers exactly this). */
    fun displaySize(): Pair<Int, Int> {
        val wm = service.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        val b = wm.maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    /** 0-1000 screenshot coordinates → screen pixels. */
    fun screenPoint(p: Action.Point): Pair<Int, Int> {
        val (w, h) = displaySize()
        return (p.x * w / 1000) to (p.y * h / 1000)
    }

    private fun tapAt(x: Int, y: Int): ActionResult {
        highlight(Rect(x - 40, y - 40, x + 40, y + 40), "tap")
        checkNotStopped()
        return if (gesture(x.toFloat(), y.toFloat(), duration = 60)) ActionResult.ok("touched $x,$y")
        else ActionResult.fail("tap at $x,$y was not delivered")
    }

    private fun type(index: Int?, text: String): ActionResult {
        if (index == null) {
            // Often follows a tap that opens a search screen: give the field a moment to appear.
            val deadline = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < deadline) {
                val f = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (f != null && f.isEditable) break
                checkNotStopped()
                Thread.sleep(60)
            }
            val r = typeFocused(text)
            if (r.ok) return r
            // Nothing focused, but the screen has exactly one text box: that's the one.
            return editableOnScreen()?.takeIf { setText(it, text) }?.let { ActionResult.ok("typed into the text box") } ?: r
        }
        val t = resolve(index)
        if (!t.node.isEditable) {
            // Many apps (Swiggy, Zomato, Amazon, YouTube) show a search "bar" that is really a
            // button opening a search screen. Tap it, wait for the real field, then type there.
            // If the current screen already has text boxes, a box found right after the tap could
            // still be one of those; only trust "the lone box" when there were none before.
            val hadBoxes = snapshot?.elements?.any { it.editable } == true
            val tapped = tap(index, long = false)
            if (!tapped.ok) return ActionResult.fail("[$index] is not a text field")
            val deadline = System.currentTimeMillis() + 2500
            while (System.currentTimeMillis() < deadline) {
                checkNotStopped()
                Thread.sleep(60)
                val f = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (f != null && f.isEditable) {
                    val r = typeFocused(text)
                    return if (r.ok) ActionResult.ok("opened the search field and typed \"$text\"") else r
                }
                // Many search screens show their field without giving it input focus (or before
                // they do): type into it directly instead of waiting out the deadline.
                if (!hadBoxes) editableOnScreen()?.let { field ->
                    if (setText(field, text)) return ActionResult.ok("opened the search field and typed \"$text\"")
                }
            }
            val r = typeFocused(text)
            return if (r.ok) ActionResult.ok("opened the field and typed \"$text\"")
            else ActionResult.fail("tapped [$index] but no text field appeared")
        }
        highlight(t.element.bounds, "type")
        checkNotStopped()
        if (!t.node.isFocused) t.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (t.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            ActionResult.ok("typed into [$index]")
        else ActionResult.fail("could not type into [$index]")
    }

    /** The only visible, enabled text box in the app's window, or null if there are none or several. */
    private fun editableOnScreen(): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        val found = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 600 && found.size < 2) {
            val n = queue.removeFirst()
            if (n.isEditable && n.isEnabled && n.isVisibleToUser) found += n
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return found.singleOrNull()
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (!node.isFocused) node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Types into the field that has keyboard focus. Works even when the field is missing from the
     * accessibility tree (common in Compose/Flutter apps): first via the focused node, then via
     * the accessibility input method (Android 13+), which commits text like a keyboard would.
     */
    private fun typeFocused(text: String): ActionResult {
        checkNotStopped()
        val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return ActionResult.ok("typed into focused field")
        }
        // The keyboard connection only reaches a real text box when the keyboard is showing.
        val keyboardUp = service.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (keyboardUp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val connection = service.inputMethod?.currentInputConnection
            if (connection != null) {
                connection.commitText(text, 1, null)
                // We can't read the result back from the connection; check the focused box when it
                // is visible to accessibility, otherwise trust the keyboard and let the model see.
                Thread.sleep(150)
                val now = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.text?.toString()
                if (now != null && !now.contains(text)) return ActionResult.fail("typing didn't reach the text box")
                return ActionResult.ok("typed via keyboard connection")
            }
        }
        return ActionResult.fail("no text box has focus (keyboard is closed); tap the text box first (use look + point if it isn't listed)")
    }

    private fun setValue(index: Int, value: Float): ActionResult {
        val t = resolve(index)
        val range = t.node.rangeInfo ?: return ActionResult.fail("[$index] is not a slider")
        val v = value.coerceIn(range.min, range.max)
        highlight(t.element.bounds, "set ${v.toInt()}")
        checkNotStopped()
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, v) }
        if (!t.node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)) {
            return ActionResult.fail("slider [$index] did not accept a value")
        }
        t.node.refresh()
        return ActionResult.ok("slider [$index] now ${t.node.rangeInfo?.current ?: v}")
    }

    private fun scroll(index: Int?, forward: Boolean): ActionResult {
        val dir = if (forward) "down" else "up"
        val snap = snapshot
        val target = when {
            index != null -> resolve(index)
            snap != null -> snap.elements.withIndex()
                .filter { it.value.scrollable }
                .maxByOrNull { it.value.bounds.width() * it.value.bounds.height() }
                ?.let { resolve(it.index) }
            else -> null
        }
        checkNotStopped()
        if (target != null) {
            highlight(target.element.bounds, "scroll $dir")
            val semantic = if (forward) AccessibilityAction.ACTION_SCROLL_DOWN else AccessibilityAction.ACTION_SCROLL_UP
            val generic = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (target.node.performAction(semantic.id) || target.node.performAction(generic)) {
                return ActionResult.ok("scrolled $dir")
            }
        }
        // Fallback: a finger swipe across the middle of the target (or the screen).
        val area = target?.element?.bounds ?: screenRect()
        val x = area.centerX()
        val top = area.top + area.height() / 4
        val bottom = area.bottom - area.height() / 4
        val ok = if (forward) swipeGesture(x, bottom, x, top, 350) else swipeGesture(x, top, x, bottom, 350)
        return if (ok) ActionResult.ok("swiped $dir") else ActionResult.fail("scroll $dir failed")
    }

    private fun swipe(a: Action.Swipe): ActionResult {
        checkNotStopped()
        val (w, h) = displaySize()
        val ok = swipeGesture(a.x1 * w / 1000, a.y1 * h / 1000, a.x2 * w / 1000, a.y2 * h / 1000, a.ms)
        return if (ok) ActionResult.ok("swiped")
        else ActionResult.fail("swipe was not delivered")
    }

    private fun global(name: String): ActionResult {
        checkNotStopped()
        val id = when (name) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quicksettings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            else -> return ActionResult.fail("unknown global action $name")
        }
        return if (service.performGlobalAction(id)) ActionResult.ok(name) else ActionResult.fail("$name failed")
    }

    /**
     * Opens an app by (spoken) name. With [waitUntilShown] false it returns as soon as the launch
     * is sent - right for a plain "open YouTube", where nothing else needs the screen.
     */
    fun openApp(query: String, waitUntilShown: Boolean): ActionResult = try {
        open(query, waitUntilShown)
    } catch (e: Exception) {
        ActionResult.fail("${e.javaClass.simpleName}: ${e.message}")
    }

    private fun open(query: String, waitUntilShown: Boolean = true): ActionResult {
        checkNotStopped()
        val apps = launchableApps()
        val q = query.trim().lowercase()
        // Spoken names come with odd spacing ("you tube"), so compare letters and digits only.
        val n = FastPath.normalize(query)
        if (n.isEmpty()) return ActionResult.fail("no app name given")
        val match = apps.firstOrNull { it.second.lowercase() == q }
            ?: apps.firstOrNull { FastPath.normalize(it.first) == n }
            ?: apps.filter { FastPath.normalize(it.first).startsWith(n) }.minByOrNull { it.first.length }
            ?: apps.filter { FastPath.normalize(it.first).contains(n) }.minByOrNull { it.first.length }
            ?: return ActionResult.fail("no app called '$query'")
        val intent = service.packageManager.getLaunchIntentForPackage(match.second)
            ?: return ActionResult.fail("${match.first} can't be opened")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        // Settings resumes whatever page it was left on (seen: a vendor "Personalise" page, its own
        // search), and the agent then hunts for the main list. Always start Settings at the top.
        if (match.second == "com.android.settings") intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        service.startActivity(intent)
        if (!waitUntilShown) return ActionResult.ok("opened ${match.first}")
        // Wait (up to 5s) until the app is actually in front, so the next screen read shows it.
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            if (stopped.get()) return ActionResult.fail("stopped by user")
            // The active window can be a system strip (e.g. the mic dot), so look at app windows.
            val shown = service.windows.any { w ->
                w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                    w.root?.packageName?.toString() == match.second
            }
            if (shown) return ActionResult.ok("opened ${match.first}")
            Thread.sleep(50)
        }
        return ActionResult.ok("asked ${match.first} to open (still loading)")
    }

    /**
     * Opens a deep link. Messages and emails only open prefilled (the model still has to tap
     * Send, behind the safety gate), and tel: only dials, so nothing is sent or called silently.
     */
    private fun link(uri: String, pkg: String?): ActionResult {
        checkNotStopped()
        val u = Uri.parse(uri)
        val scheme = u.scheme?.lowercase() ?: return ActionResult.fail("link needs a full uri, like geo:0,0?q=cafe or https://...")
        // intent: uris can name any component, including ones that act without showing anything.
        if (scheme in setOf("intent", "javascript", "file", "content")) return ActionResult.fail("$scheme: links are not allowed")
        val intent = when (scheme) {
            "tel" -> Intent(Intent.ACTION_DIAL, u)
            "smsto", "sms", "mailto" -> Intent(Intent.ACTION_SENDTO, u).apply {
                // "smsto:123?body=hi": most SMS apps only read the body from the extra.
                if (scheme != "mailto") u.encodedQuery?.let { q ->
                    Regex("""(?:^|&)body=([^&]*)""").find(q)?.let { putExtra("sms_body", Uri.decode(it.groupValues[1])) }
                }
            }
            else -> Intent(Intent.ACTION_VIEW, u)
        }
        if (pkg != null) intent.setPackage(pkg)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val before = frontPackage()
        try {
            service.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            return ActionResult.fail(if (pkg != null) "$pkg can't open $uri (not installed?)" else "no app on this phone opens $uri")
        }
        // Wait (up to 3s) for the new screen, so the next read shows it.
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline) {
            if (stopped.get()) return ActionResult.fail("stopped by user")
            val now = frontPackage()
            if (now != null && now != before && (pkg == null || now == pkg)) return ActionResult.ok("opened $uri in $now")
            Thread.sleep(50)
        }
        return ActionResult.ok("asked to open $uri (still loading)")
    }

    private fun frontPackage(): String? = service.windows
        .firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
        ?.root?.packageName?.toString()

    /** Launcher labels of installed apps ("YouTube", "Chrome"...). */
    fun appNames(): List<String> = launchableApps().map { it.first }

    /** (label, package) of every app with a launcher icon. */
    private fun launchableApps(): List<Pair<String, String>> {
        val pm = service.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .filter { it.second != service.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    // ---- low-level input ---------------------------------------------------

    private fun gesture(x: Float, y: Float, duration: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatch(GestureDescription.StrokeDescription(path, 0, duration))
    }

    private fun swipeGesture(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long): Boolean {
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        return dispatch(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(50, 3000)))
    }

    private fun dispatch(stroke: GestureDescription.StrokeDescription): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper()) { "gestures must not run on the main thread" }
        val done = CountDownLatch(1)
        var completed = false
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription) { completed = true; done.countDown() }
            override fun onCancelled(g: GestureDescription) { done.countDown() }
        }
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        // A raw tap goes to whatever window is on top - including our own bubble and panel.
        ownUiHidden(true)
        try {
            if (!service.dispatchGesture(gesture, callback, main)) return false
            done.await(stroke.duration + 2000, TimeUnit.MILLISECONDS)
            return completed
        } finally {
            ownUiHidden(false)
        }
    }

    private fun highlight(rect: Rect, label: String) {
        main.post { overlay.show(rect, label) }
        Thread.sleep(HIGHLIGHT_LEAD_MS)
    }

    private fun screenRect(): Rect {
        val m = service.resources.displayMetrics
        return Rect(0, 0, m.widthPixels, m.heightPixels)
    }

    private companion object {
        /** Head start for the cursor before we act; the glide itself finishes in parallel. */
        /** The touch goes out ~halfway through the cursor's glide (it's ~90% there by then): taps
         *  never wait for an animation, yet the cursor doesn't visibly trail them. */
        const val HIGHLIGHT_LEAD_MS = 80L
    }
}
