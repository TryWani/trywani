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
 * done so far and the current screen, and answers with exactly one action.
 */
class Agent(
    private val model: ModelClient,
    private val executor: Executor,
    private val host: AgentHost,
    private val maxSteps: Int = 25,
) {
    fun run(goal: String): TaskResult {
        val history = ArrayList<String>()
        var failuresInARow = 0
        val seen = HashMap<String, Int>()
        var lastActionAt: Long? = null

        for (step in 1..maxSteps) {
            if (executor.stopped.get()) return TaskResult(false, "Stopped.", step - 1)
            host.waitForIdle(lastActionAt)
            val screen = executor.run(Action.Read).message

            host.status("Thinking… (step $step)")
            val started = System.currentTimeMillis()
            val reply = try {
                callModel(goal, history, screen)
            } catch (e: ModelException) {
                return TaskResult(false, e.message ?: "Model error", step - 1)
            }
            Log.i(TAG, "step $step (${System.currentTimeMillis() - started}ms): $reply")
            if (executor.stopped.get()) return TaskResult(false, "Stopped.", step - 1)

            val json = parseJson(reply)
            val line = json?.optString("action").orEmpty().trim()
            val say = json?.optString("say").orEmpty().trim()
            val risky = json?.optBoolean("risky") ?: false

            // Terminal answers.
            val verb = line.substringBefore(' ').lowercase()
            val rest = line.substringAfter(' ', "").trim()
            when (verb) {
                "done" -> return TaskResult(true, rest.ifEmpty { say.ifEmpty { "Done." } }, step)
                "fail" -> return TaskResult(false, rest.ifEmpty { say.ifEmpty { "Couldn't do it." } }, step)
                "ask" -> return TaskResult(false, rest.ifEmpty { say }, step)
            }

            val action = try {
                Action.parse(line)
            } catch (e: IllegalArgumentException) {
                history += "$step. (invalid) \"$line\" → ${e.message}"
                if (++failuresInARow >= 3) return TaskResult(false, "The model kept giving invalid actions.", step)
                continue
            }

            // Same action on the same screen three times = stuck.
            val key = line + "\n" + screen.hashCode()
            if ((seen.merge(key, 1, Int::plus) ?: 0) >= 3) return TaskResult(false, "I'm going in circles, so I stopped.", step)

            val label = targetLabel(action)
            SafetyGate.reasonToConfirm(action, targetElement(action), risky)?.let { question ->
                host.status("Waiting for your OK")
                if (!host.confirm(question)) return TaskResult(false, "Cancelled: you didn't allow “${label ?: line}”.", step)
            }

            host.status(say.ifEmpty { describe(action, label) })
            lastActionAt = if (action is Action.Wait || action is Action.Read) null else host.now()
            val result = executor.run(action)
            history += "$step. $line${label?.let { " (“${it.take(40)}”)" } ?: ""} → ${if (result.ok) "ok" else "FAILED: ${result.message}"}"
            failuresInARow = if (result.ok) 0 else failuresInARow + 1
            if (failuresInARow >= 3) return TaskResult(false, "Three actions in a row failed: ${result.message}", step)
        }
        return TaskResult(false, "Gave up after $maxSteps steps.", maxSteps)
    }

    private fun callModel(goal: String, history: List<String>, screen: String): String {
        val user = buildString {
            append("GOAL: ").append(goal).append("\n\n")
            append("DONE SO FAR:\n")
            if (history.isEmpty()) append("(nothing yet)\n") else history.takeLast(12).forEach { append(it).append('\n') }
            append("\nSCREEN NOW:\n").append(screen)
        }
        var attempt = 0
        while (true) {
            try {
                return model.complete(SYSTEM_PROMPT, user)
            } catch (e: ModelException) {
                if (!e.retryable || ++attempt > 2 || executor.stopped.get()) throw e
                Thread.sleep(1000L * attempt)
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
              {"thought": "<one short sentence>", "action": "<one command>", "say": "<3-6 words for the user>", "risky": false}

            Commands (indices refer to SCREEN NOW only):
              tap N | longpress N | type N <text> | type <text> | scroll down | scroll up | scroll N down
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
        """.trimIndent()
    }
}
