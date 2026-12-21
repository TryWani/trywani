package ai.updraft.app.agent

import android.util.Log
import ai.updraft.app.llm.ModelClient
import ai.updraft.app.llm.ModelException
import ai.updraft.app.llm.Transcriber
import ai.updraft.app.voice.SpeechToText
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** What the agent needs from the service around it. */
interface AgentHost {
    /**
     * Blocks until the screen settles. If [changeSince] is given, first waits (briefly) for the
     * screen to change after that time, so we never re-read the screen from before the action.
     */
    /** Returns true if the screen went quiet (no events for a moment), false if it hit the cap. */
    fun waitForIdle(changeSince: Long?): Boolean
    /** Monotonic clock used with [waitForIdle]. */
    fun now(): Long
    /** Asks the user; blocks until they answer. Returns true only on an explicit Allow. */
    fun confirm(question: String): Boolean
    /** Short progress line shown on screen. */
    fun status(text: String)
    /** JPEG of the current screen without Wani's own overlays, or null if unavailable. */
    fun screenshot(): ByteArray?
    /** The spoken goal, once the model has heard it. */
    fun heard(text: String) = Unit
}

data class TaskResult(val ok: Boolean, val message: String, val steps: Int)

/**
 * The see → think → act loop. One model call per step: it gets the goal, what has been
 * done so far and the current screen, and answers with 1-4 actions to run in order.
 */
class Agent(
    private val model: ModelClient,
    private val executor: Executor,
    private val host: AgentHost,
    private val maxSteps: Int = 25,
    /** Receives every prompt and reply, for debugging (debug builds write it to files/trace.txt). */
    private val trace: ((String) -> Unit)? = null,
) {
    /**
     * [spoken]: the goal as recorded speech; [goalText] is then the on-device transcript.
     *  - With a transcript, step 1 is planned from it at once while the model transcribes the
     *    audio in parallel. If the two agree (most English commands) nothing was lost; if not
     *    (names, Hindi, Hinglish) step 1 is planned again from what the model heard. Sending the
     *    audio inside the planning call instead would slow every voice task by ~1.5-3.5 s.
     *  - Without one, the first model call hears the audio and plans in the same round trip.
     */
    fun run(goalText: String, spoken: ByteArray? = null): TaskResult {
        val started = System.currentTimeMillis()
        spent.clear()
        try {
            return runLoop(goalText, spoken)
        } finally {
            // Where the time went, to keep speed work honest.
            val total = System.currentTimeMillis() - started
            val known = spent.values.sum()
            Log.i(TAG, "time: total ${total}ms = " + spent.entries.joinToString(", ") { "${it.key} ${it.value}" } + ", other ${total - known}")
        }
    }

    private val spent = LinkedHashMap<String, Long>()

    /** The goal as finally understood: the typed text, or what the model heard in the audio. */
    var understood: String = ""
        private set

    /** Every action that worked and visibly did something, in order: the shortcut to learn. */
    val recorded = ArrayList<Shortcuts.Step>()

    private inline fun <T> timed(what: String, block: () -> T): T {
        val t = System.currentTimeMillis()
        try { return block() } finally { spent[what] = (spent[what] ?: 0) + System.currentTimeMillis() - t }
    }

    private fun runLoop(goalText: String, spoken: ByteArray?): TaskResult {
        var goal = goalText
        understood = goalText
        var audio = spoken
        var hearing: FutureTask<String>? = null
        val transcriber = model as? Transcriber
        if (audio != null && goal.isNotBlank() && transcriber != null) {
            val clip = audio
            hearing = FutureTask<String> { runCatching { transcriber.transcribe(clip) }.getOrElse { Log.w(TAG, "hear: ${it.message}"); "" } }
            Thread(hearing, "updraft-hear").start()
            audio = null
        }
        val history = ArrayList<String>()
        var failuresInARow = 0
        val seen = HashMap<String, Int>()
        var lastActionAt: Long? = null
        var screen: String? = null
        var lookRequested = false
        var lastHadNoEffect = false
        var rejectedDones = 0
        var previousScreen: String? = null

        for (step in 1..maxSteps) {
            if (executor.stopped.get()) return TaskResult(false, "Stopped.", step - 1)
            val before: String = screen ?: timed("settle") { settleAfter(lastActionAt, null) }

            // Vision fallback: attach a screenshot only when the element list isn't enough.
            val why = lookReason(lookRequested, lastHadNoEffect, failuresInARow)
            val image = why?.let { timed("screenshot") { host.screenshot() } }
            if (why != null) Log.i(TAG, "look: $why (${image?.size ?: 0} bytes)")
            lookRequested = false

            host.status("Thinking… (step $step)")
            val started = System.currentTimeMillis()
            var reply = try {
                timed("model") { callModel(goal, history, before, image, audio) }
            } catch (e: ModelException) {
                return TaskResult(false, e.message ?: "Model error", step - 1)
            }
            hearing?.let { task ->
                hearing = null
                val heard = SpeechToText.withoutWakeWord(timed("hear") { runCatching { task.get(12, TimeUnit.SECONDS) }.getOrDefault("") }).trim()
                val same = heard.isEmpty() || sameWords(heard, goal)
                Log.i(TAG, "model heard \"$heard\", on-device \"$goal\": ${if (same) "same, keep the plan" else "different, plan again"}")
                if (!same) {
                    goal = heard
                    understood = heard
                    host.heard(heard)
                    reply = try {
                        timed("model") { callModel(goal, history, before, image, null) }
                    } catch (e: ModelException) {
                        return TaskResult(false, e.message ?: "Model error", step - 1)
                    }
                }
            }
            Log.i(TAG, "step $step (${System.currentTimeMillis() - started}ms): $reply")
            if (executor.stopped.get()) return TaskResult(false, "Stopped.", step - 1)

            val json = parseJson(reply)
            if (audio != null) {
                audio = null
                val heard = json?.optString("heard").orEmpty().trim()
                Log.i(TAG, "heard (in step 1): \"$heard\"")
                if (heard.isEmpty()) return TaskResult(false, "I didn't catch that.", 0)
                goal = heard
                understood = heard
                host.heard(heard)
            }
            val lines = actionLines(json)
            val say = json?.optString("say").orEmpty().trim()
            val risky = json?.optBoolean("risky") ?: false
            if (lines.isEmpty()) {
                history += "$step. (no action given)"
                if (++failuresInARow >= 3) return TaskResult(false, "The model kept giving invalid actions.", step)
                continue
            }

            // Terminal answers end the task (only checked on the first line).
            val first = lines.first()
            val verb = first.substringBefore(' ').lowercase()
            val rest = first.substringAfter(' ', "").trim()
            when (verb) {
                "done" -> {
                    val claim = rest.ifEmpty { say.ifEmpty { "Done." } }
                    // Independent check before claiming success: a wrong "done" is the worst outcome.
                    val missing = timed("check") { verifyDone(goal, history, previousScreen, before, claim) }
                    if (missing == null) return TaskResult(true, claim, step)
                    Log.i(TAG, "done rejected: $missing")
                    if (++rejectedDones >= 2) return TaskResult(false, "I couldn't confirm it worked: $missing", step)
                    history += "$step. done (“${claim.take(60)}”) → REJECTED by check: $missing"
                    lookRequested = true
                    continue
                }
                "fail" -> return TaskResult(false, rest.ifEmpty { say.ifEmpty { "Couldn't do it." } }, step)
                "ask" -> return TaskResult(false, rest.ifEmpty { say }, step)
            }

            // Same plan on the same screen three times = stuck.
            val key = lines.joinToString("|") + "\n" + before.hashCode()
            if ((seen.merge(key, 1, Int::plus) ?: 0) >= 3) return TaskResult(false, "I'm going in circles, so I stopped.", step)

            // Run the batch. Every index refers to the screen the model saw; if an earlier action
            // changed the screen, later targets fail their re-check and the rest of the batch is
            // skipped (not counted as a failure) - the model just plans again from the new screen.
            var batchFailed = false
            val batchStart = recorded.size
            for ((i, line) in lines.withIndex()) {
                if (executor.stopped.get()) return TaskResult(false, "Stopped.", step)
                val action = try {
                    Action.parse(line)
                } catch (e: IllegalArgumentException) {
                    history += "$step. (invalid) \"$line\" → ${e.message}"
                    batchFailed = true
                    break
                }
                if (action is Action.Read) continue
                if (action is Action.Look) {
                    lookRequested = true
                    history += "$step. look → you will get a screenshot"
                    continue
                }
                val target = targetElement(action)
                val label = target?.label
                SafetyGate.reasonToConfirm(action, target, risky && i == lines.lastIndex)?.let { question ->
                    host.status("Waiting for your OK")
                    if (!host.confirm(question + whereNow())) return TaskResult(false, "Cancelled: you didn't allow “${label ?: line}”.", step)
                }
                host.status(say.ifEmpty { describe(action, label) })
                lastActionAt = if (action is Action.Wait) null else host.now()
                val result = timed("act") { executor.run(action) }
                val what = "$line${label?.let { " (“${it.take(40)}”)" } ?: ""}"
                if (!result.ok && i > 0) {
                    history += "$step. $what → skipped: screen changed"
                    break
                }
                history += "$step. $what → ${if (result.ok) "ok" else "FAILED: ${result.message}"}"
                if (result.ok) Shortcuts.Step.of(action, target, risky && i == lines.lastIndex)?.let { recorded += it }
                if (!result.ok) { batchFailed = true; break }
                // Opening an app or going back/home brings a whole new screen: anything else in
                // this batch was planned blind for the old one (that's how a message once went to
                // the wrong chat), so stop and look first.
                if ((action is Action.Open || action is Action.Global) && i < lines.lastIndex) {
                    history += "$step. (stopped the batch: new screen, look before acting)"
                    break
                }
            }

            // Look at the result, and tell the model whether the screen actually reacted.
            previousScreen = before
            screen = timed("settle") { settleAfter(lastActionAt, before) }
            val onlyLooked = lines.all { it.trim().lowercase() in setOf("look", "screenshot") }
            lastHadNoEffect = !onlyLooked && screen == before
            // Nothing happened on screen: not worth repeating next time.
            if (lastHadNoEffect) while (recorded.size > batchStart) recorded.removeAt(recorded.lastIndex)
            if (history.isNotEmpty() && !batchFailed && !history.last().contains("FAILED") && !onlyLooked) {
                history[history.lastIndex] = history.last() + if (screen != before) ", screen changed" else ", screen did NOT change"
            }
            failuresInARow = if (batchFailed) failuresInARow + 1 else 0
            if (failuresInARow >= 3) return TaskResult(false, "Three actions in a row failed.", step)
        }
        return TaskResult(false, "Gave up after $maxSteps steps.", maxSteps)
    }

    /**
     * Waits for the screen to settle after an action and reads it. A read only counts once two
     * reads ~120ms apart match (no animation in progress) and it isn't a blank transition frame.
     * If it still equals [before], keeps looking a little longer: taps often take a moment to show
     * their effect, and reading too early makes the model tap again (toggling switches twice).
     */
    /** Two transcripts of the same command: equal apart from case, punctuation and small slips. */
    private fun sameWords(a: String, b: String): Boolean {
        fun norm(s: String) = s.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
        val x = norm(a); val y = norm(b)
        if (x == y) return true
        if (x.isEmpty() || y.isEmpty()) return false
        // Character edit distance, as a share of the longer text.
        val prev = IntArray(y.length + 1) { it }
        val cur = IntArray(y.length + 1)
        for (i in 1..x.length) {
            cur[0] = i
            for (j in 1..y.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return prev[y.length] <= maxOf(x.length, y.length) * 0.12
    }

    /** At most 2 lines (or 5%) differ, and the line count is the same. */
    private fun nearlySame(a: String, b: String): Boolean {
        val x = a.lines(); val y = b.lines()
        if (x.size != y.size || x.size < 4) return false
        val diff = x.indices.count { x[it] != y[it] }
        return diff <= maxOf(2, x.size / 20)
    }

    private fun settleAfter(actionAt: Long?, before: String?): String {
        val t0 = host.now()
        val quiet = host.waitForIdle(actionAt)
        val t1 = host.now()
        val start = host.now()
        var prev = executor.run(Action.Read).message
        var reads = 1
        var why = "timeout"
        // The screen went quiet and visibly changed: one read is enough (reads cost 0.2-1.5s).
        val first = executor.snapshot
        // Apps that are still loading look "quiet" too, so a lone read must show real content.
        val firstFull = first != null && first.foregroundPackage != null && first.elements.size >= 4 &&
            first.elements.none { it.label.contains("loading", ignoreCase = true) }
        if (quiet && firstFull && prev != before) {
            Log.i(TAG, "settle: idle ${t1 - t0}ms, reads ${host.now() - t1}ms x1 (quiet)")
            return prev
        }
        while (host.now() - start < 2000 && !executor.stopped.get()) {
            Thread.sleep(70)
            val cur = executor.run(Action.Read).message
            reads++
            val snap = executor.snapshot
            val blank = snap == null || snap.foregroundPackage == null || snap.elements.size < 2
            // Near-identical counts as stable: carousels and timers tick forever on many screens.
            val stable = !blank && (cur == prev || nearlySame(prev, cur))
            val changedOrWaitedEnough = cur != before || host.now() - start > 900
            if (stable && changedOrWaitedEnough) { why = "stable"; prev = cur; break }
            if (!stable && reads == 6) Log.i(TAG, "settle: unstable diff ${firstDiff(prev, cur)}")
            prev = cur
        }
        Log.i(TAG, "settle: idle ${t1 - t0}ms, reads ${host.now() - t1}ms x$reads ($why)")
        return prev
    }

    private fun firstDiff(a: String, b: String): String {
        val la = a.lines(); val lb = b.lines()
        val i = (0 until minOf(la.size, lb.size)).firstOrNull { la[it] != lb[it] } ?: return "len ${la.size}->${lb.size}"
        return "'${la[i].take(80)}' -> '${lb[i].take(80)}'"
    }

    /**
     * Second opinion on a "done": a separate, skeptical prompt checks the goal against what was
     * actually done in this task and the screen. Returns null if complete, else what's missing.
     * Errors count as "complete" so a flaky network never blocks a finished task.
     */
    private fun verifyDone(goal: String, history: List<String>, earlier: String?, screen: String, claim: String): String? {
        val user = buildString {
            append("GOAL: ").append(goal).append("\n\nACTIONS TAKEN IN THIS TASK:\n")
            if (history.isEmpty()) append("(none)\n") else history.takeLast(15).forEach { append(it).append('\n') }
            append("\nASSISTANT CLAIMS: ").append(claim)
            if (earlier != null) append("\n\nSCREEN BEFORE THE LAST ACTIONS:\n").append(earlier)
            append("\n\nSCREEN NOW:\n").append(screen)
        }
        trace?.invoke("----- VERIFY\n$user")
        val reply = try {
            model.complete(VERIFY_PROMPT, user)
        } catch (e: ModelException) {
            return null
        }
        trace?.invoke("----- VERIFY REPLY\n$reply")
        val json = parseJson(reply) ?: return null
        return if (json.optBoolean("complete", true)) null else json.optString("missing").ifBlank { "not finished" }
    }

    /**
     * Why the next model call should include a screenshot, or null to stay text-only (faster).
     * The element list misses things in Compose/Flutter/game UIs, canvases and some web views.
     */
    private fun lookReason(requested: Boolean, noEffect: Boolean, failures: Int): String? {
        val snap = executor.snapshot ?: return "no screen info"
        return when {
            requested -> "model asked"
            snap.elements.size < 4 -> "almost nothing in the element list"
            snap.keyboardOpen && snap.elements.none { it.editable } -> "keyboard open but no text box listed"
            noEffect -> "last action had no visible effect"
            failures > 0 -> "last action failed"
            else -> null
        }
    }

    /** Accepts {"actions": [...]} (preferred) or a single {"action": "..."}; max 4 per step. */
    private fun actionLines(json: JSONObject?): List<String> {
        json ?: return emptyList()
        val arr = json.optJSONArray("actions")
        val lines = if (arr != null) (0 until arr.length()).map { arr.optString(it) } else listOf(json.optString("action"))
        val clean = lines.map { it.trim() }.filter { it.isNotEmpty() }.take(4)
        // done/fail/ask only count on their own; after other actions the model hasn't seen the
        // result yet, so drop them and let it decide again on the next screen.
        val terminal = setOf("done", "fail", "ask")
        return if (clean.size > 1) clean.filterIndexed { i, l -> i == 0 || l.substringBefore(' ').lowercase() !in terminal } else clean
    }

    private fun callModel(goal: String, history: List<String>, screen: String, image: ByteArray?, audio: ByteArray? = null): String {
        val user = buildString {
            if (audio != null) {
                append("GOAL: spoken by the user in the attached AUDIO. First write exactly what they said in \"heard\".\n")
                if (goal.isNotBlank()) append("(An on-device recognizer guessed: \"").append(goal).append("\" - it is often wrong.)\n")
                append("\n")
            } else {
                append("GOAL: ").append(goal).append("\n\n")
            }
            append("DONE SO FAR:\n")
            if (history.isEmpty()) append("(nothing yet)\n") else history.takeLast(12).forEach { append(it).append('\n') }
            append("\nSCREEN NOW:\n").append(screen)
            if (image != null) {
                append("\nA SCREENSHOT of the screen is attached. Use it to find things missing from the list; ")
                append("tap them with \"point X Y\" (0-1000 across, 0-1000 down the screenshot).\n")
            }
        }
        trace?.invoke("----- PROMPT\n$user")
        var attempt = 0
        while (true) {
            try {
                return model.complete(SYSTEM_PROMPT, user, image, audio).also { trace?.invoke("----- REPLY\n$it") }
            } catch (e: ModelException) {
                if (!e.retryable || ++attempt > 4 || executor.stopped.get()) throw e
                val wait = (e.retryAfterMs ?: (1000L * attempt)).coerceAtMost(30_000)
                if (wait > 2000) host.status("Busy, retrying in ${wait / 1000}s…")
                val until = host.now() + wait
                while (host.now() < until) { if (executor.stopped.get()) throw e; Thread.sleep(200) }
            }
        }
    }

    private fun targetLabel(action: Action): String? = targetElement(action)?.label

    /**
     * The screen's title (chat name, contact, payee), so a confirmation says who it's for:
     * "Tap Send? — in: Amit Rai". The top-most text in the header area.
     */
    private fun whereNow(): String {
        val snap = executor.snapshot ?: return ""
        val title = snap.elements
            .filter { it.label.isNotBlank() && (!it.clickable || it.role.contains("Text")) }
            .filter { it.bounds.centerY() * 1000 / it.screenH in 40..160 && it.label.length in 2..60 }
            .filter { !it.label.matches(Regex("""^[\d:.% ]+$""")) } // clock, battery
            .minByOrNull { it.bounds.top }?.label
            ?: snap.elements.firstOrNull { it.bounds.centerY() * 1000 / it.screenH in 40..160 && it.label.length in 2..60 }?.label
        return title?.let { "\nin: $it" } ?: ""
    }

    private fun targetElement(action: Action): UiElement? {
        val at = when (action) {
            is Action.TapAt -> action.x to action.y
            is Action.Point -> executor.screenPoint(action)
            else -> null
        }
        if (at != null) {
            // Smallest listed element under the point, if any (for the safety gate and history).
            return executor.snapshot?.elements
                ?.filter { it.bounds.contains(at.first, at.second) }
                ?.minByOrNull { it.bounds.width().toLong() * it.bounds.height() }
        }
        val idx = when (action) {
            is Action.Tap -> action.index
            is Action.LongPress -> action.index
            is Action.Type -> action.index
            is Action.Scroll -> action.index
            is Action.SetValue -> action.index
            else -> null
        } ?: return null
        return executor.snapshot?.elements?.getOrNull(idx)
    }

    private fun describe(action: Action, label: String?): String = when (action) {
        is Action.Tap -> "Tapping ${label?.let { "“${it.take(30)}”" } ?: "item"}"
        is Action.LongPress -> "Holding ${label?.let { "“${it.take(30)}”" } ?: "item"}"
        is Action.Type -> "Typing…"
        is Action.Scroll -> "Scrolling"
        is Action.Open -> "Opening ${action.app}"
        is Action.Global -> action.name.replaceFirstChar { it.uppercase() }
        else -> "Working…"
    }

    private fun parseJson(text: String): JSONObject? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
    }

    companion object {
        private const val TAG = "Updraft"

        val VERIFY_PROMPT = """
            You check whether a phone assistant really finished the user's GOAL. Be skeptical.
            Reply with JSON only: {"complete": true|false, "missing": "<what is still missing, short>"}.
            - For actions (send, turn on, set, open, search...): complete only if the SCREEN NOW
              shows the exact result the GOAL asks for (switch {on}, value set, the exact message
              text as a new bubble) AND it is new: it appeared during this task (compare with
              SCREEN BEFORE THE LAST ACTIONS and ACTIONS TAKEN). Old content that was already
              there (earlier messages, earlier results) is NOT proof.
            - The screen is the strongest evidence. Action labels show what an element was called
              when it was read; buttons can change (a mic button turns into Send after typing).
            - If the GOAL's state was already true before any action (e.g. dark mode already on),
              that is complete.
            - For questions: complete if the claim answers it and the screen supports the answer.
            - If the GOAL is not a phone task (greeting, chit-chat, general knowledge), complete = true.
        """.trimIndent()

        val SYSTEM_PROMPT = """
            You are Wani, an assistant that operates an Android phone for the user.
            Each turn you see the GOAL, what you have DONE SO FAR, and the SCREEN NOW as a numbered list:
              [index] Role "label" #view-id @x,y {flags}
            @x,y is the element's centre in 0-1000 screen coordinates (x across, y down) - the
            same scale as screenshots, "point" and "swipe".
            flags: tap = tappable, edit = text field, scroll = scrollable, on/off = toggle state.

            Reply with ONE JSON object and nothing else:
              {"thought": "<one short sentence>", "actions": ["<command>", ...], "say": "<3-6 words for the user>", "risky": false}
            "actions" holds 1 to 4 commands run in order. Chain commands only when you can already see
            every target on SCREEN NOW (e.g. ["type 2 hello", "tap 5"]). After anything that opens a new
            screen, stop the list - you'll see the new screen next turn. done/fail/ask must be alone.
            If the GOAL comes as AUDIO, add "heard": "<exactly what was said, in the speaker's language>"
            to your JSON and act on it. "Hey Wani" is just the wake word - leave it out of "heard".
            If there is no clear speech (or only the wake word), reply {"heard": "", "actions": ["fail"]}.
            Never guess words that weren't said.
            Not every GOAL is a phone task: for greetings, chit-chat or questions you can answer
            yourself, reply ["done <your short answer>"] right away.
            In "done", describe what is true now ("Dark mode is on"); don't say "already" if you did it.

            Commands (indices refer to SCREEN NOW only):
              tap N | longpress N | type N <text> | type <text> | set N <value> | scroll down | scroll up | scroll N down
              swipe x1 y1 x2 y2 | back | home | recents | notifications
              look                             - get a screenshot next turn (when the list seems incomplete)
              point X Y                        - tap a spot, 0-1000 coordinates (for things not in the list)
              open <app name> | wait <ms>
              done <short answer or summary>   - goal achieved (or the question is answered)
              fail <reason>                    - impossible or blocked
              ask <question>                   - you need information only the user has

            Rules:
            - Prefer "open <app>" over hunting through the home screen.
            - "type N <text>" replaces field N's text; you do not need to tap the field first.
            - "type <text>" (no number) types into the field that has keyboard focus. Use it when the
              screen says "(keyboard open)" but no {edit} field is listed - some apps hide their text box.
            - Prefer list indices. If something you need is clearly on screen but not in the list
              (custom-drawn apps, games, some chat boxes), use "look" and then "point X Y".
            - To search, use "type <index of the search bar> <text>" even if the bar is only a button:
              it opens the search screen and types in one go. Many apps show results as you type.
            - After typing a search, tap a matching result or suggestion (or the search/submit button).
            - Never tap microphone / voice-search buttons: they open a voice prompt, not a text box.
            - If what you need is not visible, scroll before giving up.
            - Set "risky": true for anything that sends, buys, pays, deletes, posts or can't be undone.
            - Never type passwords, payment details or one-time codes; use "ask" instead.
            - If the screen shows the goal is already achieved, answer "done".
            - Check DONE SO FAR: don't repeat an action that already failed; try something else.
            - DONE SO FAR says whether the screen changed after each step. If it changed, the action
              worked - look at SCREEN NOW instead of repeating it.
            - Sliders show {value 72 (0-100)}: use "set N <value>" (e.g. set 0 100 for maximum)
              instead of swiping.
            - Switches show {on}/{off}. Tap a switch only if it is not already in the wanted state,
              and never tap the same switch twice in a row.
            - "open <app>" waits for the app to load; no need to "wait" after it.
            - In chat apps, a sent message shows up as a bubble in the conversation and the text box
              is empty again. Only YOUR exact message, sent during this task, counts - older messages
              in the conversation are not yours.
        """.trimIndent()
    }
}
