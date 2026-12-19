package ai.updraft.app.agent

import android.util.Log
import ai.updraft.app.llm.ModelClient
import ai.updraft.app.llm.ModelException
import org.json.JSONObject

/** What the agent needs from the service around it. */
interface AgentHost {
    /**
     * Blocks until the screen settles. If [changeSince] is given, first waits (briefly) for the
     * screen to change after that time, so we never re-read the screen from before the action.
     */
    fun waitForIdle(changeSince: Long?)
    /** Monotonic clock used with [waitForIdle]. */
    fun now(): Long
    /** Asks the user; blocks until they answer. Returns true only on an explicit Allow. */
    fun confirm(question: String): Boolean
    /** Short progress line shown on screen. */
    fun status(text: String)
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
    fun run(goal: String): TaskResult {
        val history = ArrayList<String>()
        var failuresInARow = 0
        val seen = HashMap<String, Int>()
        var lastActionAt: Long? = null
        var screen: String? = null

        for (step in 1..maxSteps) {
            if (executor.stopped.get()) return TaskResult(false, "Stopped.", step - 1)
            val before: String = screen ?: settleAfter(lastActionAt, null)

            host.status("Thinking… (step $step)")
            val started = System.currentTimeMillis()
            val reply = try {
                callModel(goal, history, before)
            } catch (e: ModelException) {
                return TaskResult(false, e.message ?: "Model error", step - 1)
            }
            Log.i(TAG, "step $step (${System.currentTimeMillis() - started}ms): $reply")
            if (executor.stopped.get()) return TaskResult(false, "Stopped.", step - 1)

            val json = parseJson(reply)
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
                "done" -> return TaskResult(true, rest.ifEmpty { say.ifEmpty { "Done." } }, step)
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
                val label = targetLabel(action)
                SafetyGate.reasonToConfirm(action, targetElement(action), risky && i == lines.lastIndex)?.let { question ->
                    host.status("Waiting for your OK")
                    if (!host.confirm(question)) return TaskResult(false, "Cancelled: you didn't allow “${label ?: line}”.", step)
                }
                host.status(say.ifEmpty { describe(action, label) })
                lastActionAt = if (action is Action.Wait) null else host.now()
                val result = executor.run(action)
                val what = "$line${label?.let { " (“${it.take(40)}”)" } ?: ""}"
                if (!result.ok && i > 0) {
                    history += "$step. $what → skipped: screen changed"
                    break
                }
                history += "$step. $what → ${if (result.ok) "ok" else "FAILED: ${result.message}"}"
                if (!result.ok) { batchFailed = true; break }
            }

            // Look at the result, and tell the model whether the screen actually reacted.
            screen = settleAfter(lastActionAt, before)
            if (history.isNotEmpty() && !batchFailed && !history.last().contains("FAILED")) {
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
    private fun settleAfter(actionAt: Long?, before: String?): String {
        val t0 = host.now()
        host.waitForIdle(actionAt)
        val t1 = host.now()
        val start = host.now()
        var prev = executor.run(Action.Read).message
        var reads = 1
        var why = "timeout"
        while (host.now() - start < 2000 && !executor.stopped.get()) {
            Thread.sleep(120)
            val cur = executor.run(Action.Read).message
            reads++
            val snap = executor.snapshot
            val blank = snap == null || snap.foregroundPackage == null || snap.elements.size < 2
            val stable = cur == prev && !blank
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

    private fun callModel(goal: String, history: List<String>, screen: String): String {
        val user = buildString {
            append("GOAL: ").append(goal).append("\n\n")
            append("DONE SO FAR:\n")
            if (history.isEmpty()) append("(nothing yet)\n") else history.takeLast(12).forEach { append(it).append('\n') }
            append("\nSCREEN NOW:\n").append(screen)
        }
        trace?.invoke("----- PROMPT\n$user")
        var attempt = 0
        while (true) {
            try {
                return model.complete(SYSTEM_PROMPT, user).also { trace?.invoke("----- REPLY\n$it") }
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

    private fun targetElement(action: Action): UiElement? {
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

        val SYSTEM_PROMPT = """
            You are Updraft, an assistant that operates an Android phone for the user.
            Each turn you see the GOAL, what you have DONE SO FAR, and the SCREEN NOW as a numbered list:
              [index] Role "label" #view-id @x,y {flags}
            flags: tap = tappable, edit = text field, scroll = scrollable, on/off = toggle state.

            Reply with ONE JSON object and nothing else:
              {"thought": "<one short sentence>", "actions": ["<command>", ...], "say": "<3-6 words for the user>", "risky": false}
            "actions" holds 1 to 4 commands run in order. Chain commands only when you can already see
            every target on SCREEN NOW (e.g. ["type 2 hello", "tap 5"]). After anything that opens a new
            screen, stop the list - you'll see the new screen next turn. done/fail/ask must be alone.

            Commands (indices refer to SCREEN NOW only):
              tap N | longpress N | type N <text> | type <text> | set N <value> | scroll down | scroll up | scroll N down
              swipe x1 y1 x2 y2 | tapxy X Y | back | home | recents | notifications
              open <app name> | wait <ms>
              done <short answer or summary>   - goal achieved (or the question is answered)
              fail <reason>                    - impossible or blocked
              ask <question>                   - you need information only the user has

            Rules:
            - Prefer "open <app>" over hunting through the home screen.
            - "type N <text>" replaces field N's text; you do not need to tap the field first.
            - "type <text>" (no number) types into the field that has keyboard focus. Use it when the
              screen says "(keyboard open)" but no {edit} field is listed - some apps hide their text box.
            - After typing a search, tap the search/submit button or a suggestion.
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
              is empty again. If your message is already in the conversation, it was sent: answer done.
        """.trimIndent()
    }
}
