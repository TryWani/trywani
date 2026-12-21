package ai.updraft.app.agent

import android.content.Context
import android.util.Log
import ai.updraft.app.SafeLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.hypot

/**
 * Learned shortcuts: every task the agent finishes is remembered as the exact taps and typing
 * that worked, keyed by what was asked. The next time the same kind of request comes in
 * ("add a Farmhouse pizza from Dominos on Swiggy" after a Margherita one), Wani replays
 * those steps directly - no model calls - and only hands over to the agent if a screen
 * looks different from last time. Each run that needed the agent re-teaches the shortcut.
 *
 * Text that was typed and also appears in the request becomes a slot, so one shortcut covers
 * every dish, restaurant, contact or amount that fits the same sentence.
 */
class Shortcuts(context: Context) {

    /** One remembered action. Targets are found again by what they are, not by index. */
    data class Step(
        val verb: String, // tap, hold, type, scroll, set, point, swipe, global, open
        val role: String? = null,
        val viewId: String? = null,
        val label: String? = null,
        val pkg: String? = null,
        /** Where the target was, 0-1000 across/down; breaks ties between look-alikes. */
        val cx: Int = -1,
        val cy: Int = -1,
        val text: String? = null,
        val forward: Boolean = true,
        val value: Float = 0f,
        val x: Int = 0, val y: Int = 0, val x2: Int = 0, val y2: Int = 0, val ms: Long = 300,
        val name: String? = null,
        val risky: Boolean = false,
    ) {
        val hasTarget get() = label != null || viewId != null

        fun toJson() = JSONObject().apply {
            put("v", verb)
            role?.let { put("role", it) }; viewId?.let { put("id", it) }; label?.let { put("label", it) }
            pkg?.let { put("pkg", it) }; put("cx", cx); put("cy", cy)
            text?.let { put("text", it) }; put("fwd", forward); put("val", value.toDouble())
            put("x", x); put("y", y); put("x2", x2); put("y2", y2); put("ms", ms)
            name?.let { put("name", it) }; put("risky", risky)
        }

        companion object {
            fun fromJson(o: JSONObject) = Step(
                verb = o.getString("v"),
                role = o.optString("role").ifEmpty { null }, viewId = o.optString("id").ifEmpty { null },
                label = if (o.has("label")) o.getString("label") else null, pkg = o.optString("pkg").ifEmpty { null },
                cx = o.optInt("cx", -1), cy = o.optInt("cy", -1),
                text = if (o.has("text")) o.getString("text") else null, forward = o.optBoolean("fwd", true),
                value = o.optDouble("val", 0.0).toFloat(),
                x = o.optInt("x"), y = o.optInt("y"), x2 = o.optInt("x2"), y2 = o.optInt("y2"), ms = o.optLong("ms", 300),
                name = o.optString("name").ifEmpty { null }, risky = o.optBoolean("risky"),
            )

            /** Turns an action the agent just ran (and the element it hit) into a step. */
            fun of(action: Action, target: UiElement?, risky: Boolean): Step? {
                fun on(verb: String, extra: Step.() -> Step = { this }) = target?.let {
                    Step(
                        verb, role = it.role, viewId = it.viewId, label = it.label, pkg = it.packageName,
                        cx = it.bounds.centerX() * 1000 / it.screenW, cy = it.bounds.centerY() * 1000 / it.screenH,
                        risky = risky,
                    ).extra()
                }
                return when (action) {
                    is Action.Tap -> on("tap")
                    is Action.LongPress -> on("hold")
                    is Action.Type -> if (action.index == null) Step("type", text = action.text, risky = risky)
                        else on("type") { copy(text = action.text) }
                    is Action.Scroll -> if (action.index == null) Step("scroll", forward = action.forward)
                        else on("scroll") { copy(forward = action.forward) }
                    is Action.SetValue -> on("set") { copy(value = action.value) }
                    is Action.Point -> Step("point", x = action.x, y = action.y, risky = risky)
                    is Action.TapAt -> Step("point", x = action.x, y = action.y, name = "px", risky = risky)
                    is Action.Swipe -> Step("swipe", x = action.x1, y = action.y1, x2 = action.x2, y2 = action.y2, ms = action.ms)
                    is Action.Global -> Step("global", name = action.name)
                    is Action.Open -> Step("open", name = action.app)
                    else -> null // read, look, wait, list apps: nothing to repeat
                }
            }
        }
    }

    data class Shortcut(
        /** Normalised request with {0}, {1}… where the slots were. */
        val template: String,
        /** Slot values as they were typed the first time. */
        val slots: List<String>,
        /** App opened before the steps, if the request started with "open X". */
        val startApp: String?,
        val steps: List<Step>,
        val message: String,
        val uses: Int = 0,
        val learnedAt: Long = System.currentTimeMillis(),
    )

    data class Match(val shortcut: Shortcut, val values: List<String>) {
        fun fill(s: String): String {
            var out = s
            shortcut.slots.forEachIndexed { i, old -> out = out.replace(old, values[i], ignoreCase = true) }
            return out
        }
        val message get() = fill(shortcut.message)
    }

    private val file = File(context.filesDir, "shortcuts.json")
    private val all = LinkedHashMap<String, Shortcut>()

    init { load() }

    @Synchronized fun count() = all.size

    @Synchronized fun match(goal: String): Match? {
        val g = norm(goal)
        if (g.isEmpty()) return null
        // Exact same request first, then the most-used template that fits.
        all[g]?.let { return Match(it, it.slots) }
        return all.values
            .sortedByDescending { it.uses }
            .firstNotNullOfOrNull { sc ->
                if (sc.slots.isEmpty() || !specific(sc.template)) return@firstNotNullOfOrNull null
                templateRegex(sc.template).matchEntire(g)?.let { m -> Match(sc, m.groupValues.drop(1).map { it.trim() }) }
            }
    }

    /** Remembers a task that just succeeded. Questions aren't saved: their answer changes. */
    @Synchronized fun learn(goal: String, startApp: String?, recordedSteps: List<Step>, message: String) {
        val steps = clean(recordedSteps)
        if (steps.isEmpty() || isQuestion(goal)) return
        var template = norm(goal)
        val slots = ArrayList<String>()
        for (t in steps.filter { it.verb == "type" }.mapNotNull { it.text }.distinct()) {
            val tn = norm(t)
            val at = Regex("(^| )" + Regex.escape(tn) + "( |$)").find(template) ?: continue
            if (tn.isEmpty() || tn.startsWith("{")) continue
            val start = at.range.first + at.groupValues[1].length
            template = template.substring(0, start) + "{${slots.size}}" + template.substring(start + tn.length)
            slots += t
        }
        // "{0}" alone (the whole request was what got typed, e.g. just a name) would match every
        // future request and replay these steps for all of them.
        if (!specific(template)) { Log.i(TAG, "not learned: \"$template\" is too vague"); return }
        val old = all[template]
        all.remove(template) // re-insert at the end: most recently learned last
        all[template] = Shortcut(template, slots, startApp, steps, message, uses = old?.uses ?: 0)
        while (all.size > MAX) all.remove(all.keys.first())
        save()
        SafeLog.i(TAG, "shortcut learned: \"$template\" (${steps.size} steps, slots $slots)")
    }

    @Synchronized fun used(m: Match) {
        all[m.shortcut.template]?.let { all[it.template] = it.copy(uses = it.uses + 1) }
        save()
    }

    @Synchronized fun forget(m: Match) {
        all.remove(m.shortcut.template)
        save()
    }

    @Synchronized fun describe(): String = if (all.isEmpty()) "no shortcuts yet" else
        all.values.joinToString("\n") { "${it.template}  [${it.steps.size} steps, used ${it.uses}x]" }

    private fun load() {
        runCatching {
            if (!file.exists()) return
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val stepsJ = o.getJSONArray("steps")
                val slotsJ = o.getJSONArray("slots")
                val sc = Shortcut(
                    template = o.getString("template"),
                    slots = (0 until slotsJ.length()).map { slotsJ.getString(it) },
                    startApp = o.optString("startApp").ifEmpty { null },
                    steps = (0 until stepsJ.length()).map { Step.fromJson(stepsJ.getJSONObject(it)) },
                    message = o.optString("message"),
                    uses = o.optInt("uses"),
                    learnedAt = o.optLong("learnedAt"),
                )
                all[sc.template] = sc
            }
        }.onFailure { Log.w(TAG, "couldn't load shortcuts", it) }
    }

    private fun save() {
        val arr = JSONArray()
        for (sc in all.values) arr.put(JSONObject().apply {
            put("template", sc.template)
            put("slots", JSONArray(sc.slots))
            sc.startApp?.let { put("startApp", it) }
            put("steps", JSONArray().apply { sc.steps.forEach { put(it.toJson()) } })
            put("message", sc.message)
            put("uses", sc.uses)
            put("learnedAt", sc.learnedAt)
        })
        val tmp = File(file.path + ".tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(file)
    }

    companion object {
        private const val TAG = "Updraft"
        private const val MAX = 300
        private val QUESTION = Regex("""^(what|whats|how|is|are|am|do|does|did|can|when|where|which|who|why|check|tell|show me|read|kya|kitna|kitne|kaun|kab)\b""")

        fun norm(s: String) = s.lowercase()
            .replace(Regex("""[^\p{L}\p{N}{} ]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        fun isQuestion(goal: String) = QUESTION.containsMatchIn(norm(goal))

        private val CLOSE = Regex("""^(close|skip|not now|maybe later|later|dismiss|no thanks|got it|×|✕|x)$""", RegexOption.IGNORE_CASE)
        private val CLOSE_ID = Regex("""^(close|dismiss|cross|skip)|_(close|dismiss|cross)(_|$)""", RegexOption.IGNORE_CASE)

        private val VOICE = Regex("""voice|microphone|\bmic\b|_mic|mic_""", RegexOption.IGNORE_CASE)
        private val DISMISS = Regex("""^(deny|don.?t allow|not now|cancel|no thanks|while using the app|only this time)$""", RegexOption.IGNORE_CASE)

        /** A mic button on its own - not a search bar whose combined label mentions voice. */
        fun isVoiceButton(label: String?, viewId: String?): Boolean {
            val id = viewId.orEmpty().substringAfter(":id/")
            if (id.isNotEmpty()) return VOICE.containsMatchIn(id)
            val l = label.orEmpty()
            return !l.contains('·') && l.length < 70 && VOICE.containsMatchIn(l)
        }

        /** Drops detours not worth repeating: a voice-search tap and the prompt it brought up. */
        fun clean(steps: List<Step>): List<Step> {
            val out = ArrayList<Step>()
            var skipDismiss = false
            for (s in steps) {
                if (s.verb == "tap" && isVoiceButton(s.label, s.viewId)) { skipDismiss = true; continue }
                if (skipDismiss && s.verb == "tap" && DISMISS.matches(s.label.orEmpty().trim())) { skipDismiss = false; continue }
                skipDismiss = false
                out += s
            }
            return out
        }

        /** Same label apart from numbers: prices, ratings, times and counts change. */
        fun shape(label: String) = label.lowercase().replace(Regex("""\d+([.,]\d+)*"""), "#")

        /** A template needs at least two fixed words, or it matches almost anything. */
        private fun specific(template: String) =
            template.replace(Regex("""\{\d+\}"""), " ").split(' ').count { it.isNotBlank() } >= 2

        private fun templateRegex(t: String): Regex {
            val parts = t.split(Regex("""\{\d+\}"""))
            return Regex(parts.joinToString("(.+?)") { Regex.escape(it) })
        }
    }

    /**
     * Plays a shortcut back with no model: for each step, waits for its target to show up,
     * then acts. Stops at the first step whose target can't be found.
     */
    class Replayer(private val executor: Executor, private val host: AgentHost) {

        data class Result(val done: Boolean, val steps: List<Step>, val cancelled: String? = null)

        /** Set by [resolve] when a step's target is missing but the following step's is there. */
        private var skipNext = false

        fun run(m: Match): Result {
            val sc = m.shortcut
            val ran = ArrayList<Step>()
            val steps = clean(sc.steps)
            sc.startApp?.let { app ->
                host.status("Opening $app…")
                if (!executor.openApp(app, waitUntilShown = true).ok) return Result(false, ran)
            }
            var lastAt: Long? = host.now()
            for ((i, raw) in steps.withIndex()) {
                if (executor.stopped.get()) return Result(false, ran, "Stopped.")
                // Fill this request's values into the remembered step.
                val step = raw.copy(text = raw.text?.let(m::fill), label = raw.label?.let(m::fill))
                host.waitForIdle(lastAt)
                val next = steps.getOrNull(i + 1)?.let { n -> n.copy(text = n.text?.let(m::fill), label = n.label?.let(m::fill)) }
                val action = resolve(step, m, next) ?: run {
                    if (skipNext) { skipNext = false; Log.i(TAG, "shortcut step ${i + 1}/${steps.size} not needed this time, skipped"); return@run null }
                    Log.i(TAG, "shortcut step ${i + 1}/${steps.size} not found: ${step.verb} \"${step.label}\"")
                    return Result(false, ran)
                } ?: continue
                val target = resolveTarget(action, step.hasTarget)
                val sensitiveScreen = executor.snapshot?.sensitive == true
                SafetyGate.reasonToConfirm(action, target, step.risky, sensitiveScreen = sensitiveScreen)?.let { q ->
                    host.status("Waiting for your OK")
                    if (!host.confirm(q)) return Result(false, ran, "Cancelled: you didn't allow it.")
                }
                host.status("Step ${i + 1} of ${steps.size}")
                lastAt = host.now()
                val r = executor.run(action)
                SafeLog.i(TAG, "shortcut step ${i + 1}/${steps.size}: $action → ${r.message}")
                if (!r.ok) return Result(false, ran)
                ran += step
            }
            host.waitForIdle(lastAt)
            return Result(true, ran)
        }

        private fun resolveTarget(action: Action, hasTarget: Boolean): UiElement? {
            if (hasTarget) return executor.snapshot?.elements?.getOrNull(indexOf(action))
            val at = when {
                action is Action.TapAt -> action.x to action.y
                action is Action.Point -> executor.screenPoint(action)
                action is Action.Swipe && SafetyGate.isTapLikeSwipe(action) -> {
                    val (w, h) = executor.displaySize()
                    (action.x1 * w / 1000) to (action.y1 * h / 1000)
                }
                else -> return null
            }
            return executor.snapshot?.elements
                ?.filter { it.bounds.contains(at.first, at.second) }
                ?.minByOrNull { it.bounds.width().toLong() * it.bounds.height() }
        }

        private fun indexOf(a: Action) = when (a) {
            is Action.Tap -> a.index; is Action.LongPress -> a.index; is Action.Type -> a.index ?: -1
            is Action.Scroll -> a.index ?: -1; is Action.SetValue -> a.index; else -> -1
        }

        /**
         * Builds the concrete action, finding the step's target on the current screen (up to 3s).
         * Pop-ups in the way get closed; a step whose target never shows while the [next] step's
         * target is already there was a one-off (an ad, a prompt) and is skipped.
         */
        private fun resolve(s: Step, m: Match, next: Step?): Action? {
            if (!s.hasTarget) return when (s.verb) {
                "type" -> Action.Type(null, s.text.orEmpty())
                "scroll" -> Action.Scroll(null, s.forward)
                "point" -> if (s.name == "px") Action.TapAt(s.x, s.y) else Action.Point(s.x, s.y)
                "swipe" -> Action.Swipe(s.x, s.y, s.x2, s.y2, s.ms)
                "global" -> Action.Global(s.name ?: return null)
                "open" -> Action.Open(s.name ?: return null)
                else -> null
            }
            val started = host.now()
            val deadline = started + 3000
            var backs = 0
            var closed = 0
            while (true) {
                if (executor.stopped.get()) return null
                executor.run(Action.Read)
                val snap = executor.snapshot
                val idx = snap?.let { find(it, s, m) }
                if (idx != null) return when (s.verb) {
                    "tap" -> Action.Tap(idx)
                    "hold" -> Action.LongPress(idx)
                    "type" -> Action.Type(idx, s.text.orEmpty())
                    "scroll" -> Action.Scroll(idx, s.forward)
                    "set" -> Action.SetValue(idx, s.value)
                    else -> null
                }
                if (snap != null && host.now() - started > 700) {
                    if (next != null && next.hasTarget && find(snap, next, m) != null) { skipNext = true; return null }
                    val popupClose = snap.elements.firstOrNull { e ->
                        // Go by what the button says; an id alone only counts for an unlabelled "X".
                        val looksClose = e.clickable && (CLOSE.matches(e.label.trim()) ||
                            (e.label.isBlank() && CLOSE_ID.containsMatchIn(e.viewId.orEmpty().substringAfter(":id/"))))
                        looksClose && SafetyGate.reasonToConfirm(Action.Tap(e.index), e, false, sensitiveScreen = snap.sensitive) == null
                    }
                    if (popupClose != null && closed < 2) {
                        closed++
                        SafeLog.i(TAG, "shortcut: closing pop-up \"${popupClose.label}\"")
                        val at = host.now()
                        executor.run(Action.Tap(popupClose.index))
                        host.waitForIdle(at)
                        continue
                    }
                }
                if (host.now() > deadline) {
                    // The app may have reopened on an inner screen; step back once or twice.
                    if (backs < 2 && snap?.foregroundPackage == s.pkg) {
                        backs++
                        executor.run(Action.Global("back"))
                        host.waitForIdle(host.now())
                        continue
                    }
                    return null
                }
                Thread.sleep(120)
            }
        }

        private fun find(snap: ScreenSnapshot, s: Step, m: Match): Int? {
            val pool = snap.elements.filter { s.pkg == null || it.packageName == s.pkg }
            val want = s.label.orEmpty()
            val values = m.values.filter { it.length >= 2 }
            val slotted = m.shortcut.slots.any { want.contains(it, ignoreCase = true) } ||
                values.any { want.contains(it, ignoreCase = true) }
            fun close(es: List<UiElement>) = es.minByOrNull {
                if (s.cx < 0) 0.0 else hypot(
                    (it.bounds.centerX() * 1000.0 / it.screenW) - s.cx,
                    (it.bounds.centerY() * 1000.0 / it.screenH) - s.cy,
                )
            }?.index
            val sameKind = pool.filter { it.role == s.role }
            // 1) Same thing exactly. 2) Same label. 3) Label changed a little (counts, badges).
            // 4) This request's value in the label (a different dish or contact). 5) Same id.
            sameKind.filter { it.viewId == s.viewId && it.label == want }.let { if (it.isNotEmpty()) return close(it) }
            sameKind.filter { it.label.equals(want, ignoreCase = true) }.let { if (it.isNotEmpty()) return close(it) }
            if (want.length >= 4) sameKind.filter {
                it.label.length >= 4 && (it.label.startsWith(want, true) || want.startsWith(it.label, true))
            }.let { if (it.isNotEmpty()) return close(it) }
            if (!slotted && want.any { it.isDigit() }) sameKind.filter { shape(it.label) == shape(want) }
                .let { if (it.isNotEmpty()) return close(it) }
            if (slotted && values.isNotEmpty()) pool.filter { e ->
                values.all { e.label.contains(it, ignoreCase = true) } && (e.clickable || e.editable || e.role == s.role)
            }.let { if (it.isNotEmpty()) return close(it) }
            if (s.viewId != null && !slotted) sameKind.filter { it.viewId == s.viewId }.let { if (it.size == 1) return it[0].index }
            return null
        }
    }
}
