package ai.updraft.app.service

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import ai.updraft.app.Prefs
import ai.updraft.app.agent.Action
import ai.updraft.app.agent.ActionResult
import ai.updraft.app.agent.Agent
import ai.updraft.app.agent.AgentHost
import ai.updraft.app.agent.Executor
import ai.updraft.app.agent.TaskResult
import ai.updraft.app.debug.DebugBridge
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The accessibility service: Updraft's eyes and hands on the phone.
 * Commands and tasks run in order on one background thread.
 */
class UpdraftService : AccessibilityService(), AgentHost {

    lateinit var executor: Executor
        private set
    private lateinit var overlay: HighlightOverlay
    private lateinit var panel: ControlPanel
    private lateinit var worker: ExecutorService
    private val main = Handler(Looper.getMainLooper())
    private var debugBridge: DebugBridge? = null
    private val busy = AtomicBoolean(false)
    private val lastScreenChange = AtomicLong(0)

    override fun onServiceConnected() {
        overlay = HighlightOverlay(this).also { it.attach() }
        panel = ControlPanel(this) { stop() }.also { it.attach() }
        executor = Executor(this, overlay)
        worker = Executors.newSingleThreadExecutor { r -> Thread(r, "updraft-actions") }
        debugBridge = DebugBridge.registerIfDebuggable(this)
        instance = this
        Log.i(TAG, "service connected")
    }

    /** Queue one command line; [onResult] is called on the worker thread. */
    fun submit(line: String, onResult: (ActionResult) -> Unit): Future<*> = worker.submit {
        busy.set(true)
        val result = try {
            executor.run(Action.parse(line))
        } catch (e: IllegalArgumentException) {
            ActionResult.fail(e.message ?: "bad command")
        } finally {
            busy.set(false)
        }
        onResult(result)
    }

    /** Run a natural-language task with the configured model. [onDone] is called on the worker thread. */
    fun runTask(goal: String, onDone: (TaskResult) -> Unit): Future<*>? {
        val model = Prefs(this).modelClient()
        if (model == null) {
            onDone(TaskResult(false, "Add a Gemini API key in the Updraft app first.", 0))
            return null
        }
        return worker.submit {
            busy.set(true)
            executor.stopped.set(false)
            val started = SystemClock.elapsedRealtime()
            main.post { panel.show("Starting…") }
            val result = try {
                Agent(model, executor, this).run(goal)
            } catch (e: Exception) {
                Log.e(TAG, "task crashed", e)
                TaskResult(false, "Something went wrong: ${e.message}", 0)
            } finally {
                busy.set(false)
            }
            val secs = (SystemClock.elapsedRealtime() - started) / 1000.0
            Log.i(TAG, "task ${if (result.ok) "done" else "ended"} in ${result.steps} steps, %.1fs: ${result.message}".format(secs))
            main.post { panel.show((if (result.ok) "✓ " else "") + result.message) }
            main.postDelayed({ if (!busy.get()) panel.hide() }, 6000)
            onDone(result)
        }
    }

    // ---- AgentHost ---------------------------------------------------------

    override fun waitForIdle(changeSince: Long?) {
        val start = SystemClock.uptimeMillis()
        // 1) After an action, give the screen up to 1.5s to start reacting, so we don't read
        //    the old screen (e.g. the launcher right after "open Settings").
        if (changeSince != null) {
            while (lastScreenChange.get() <= changeSince && SystemClock.uptimeMillis() - start < 1500) Thread.sleep(30)
        }
        // 2) Then wait for 300ms of quiet (animations done), capped at 2.5s overall.
        while (SystemClock.uptimeMillis() - start < 2500) {
            if (SystemClock.uptimeMillis() - lastScreenChange.get() >= 300) return
            Thread.sleep(40)
        }
    }

    override fun now(): Long = SystemClock.uptimeMillis()

    override fun confirm(question: String): Boolean {
        val latch = CountDownLatch(1)
        var allowed = false
        main.post { panel.ask(question) { ok -> allowed = ok; latch.countDown() } }
        // Waits for a human. Stop also answers (with "no"); there is no auto-approve on timeout.
        while (!latch.await(250, TimeUnit.MILLISECONDS)) {
            if (executor.stopped.get()) { main.post { panel.reply(false) }; return false }
        }
        return allowed && !executor.stopped.get()
    }

    override fun status(text: String) {
        main.post { panel.show(text) }
    }

    /** Debug builds: answer a pending confirmation from adb. */
    fun debugAnswer(allowed: Boolean) = main.post { panel.reply(allowed) }

    // ---- stop / kill switch -------------------------------------------------

    /** Stops whatever is running and blocks further input until [resume]. */
    fun stop() {
        executor.stopped.set(true)
        main.post { panel.reply(false); panel.show("Stopped") }
        main.postDelayed({ if (!busy.get()) panel.hide() }, 3000)
        Log.i(TAG, "stopped by user")
    }

    fun resume() {
        executor.stopped.set(false)
    }

    /** Kill switch: pressing Volume Down while Updraft is acting stops it. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && busy.get()) {
            if (event.action == KeyEvent.ACTION_DOWN) stop()
            return true
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName != packageName) lastScreenChange.set(SystemClock.uptimeMillis())
    }

    override fun onInterrupt() {
        stop()
    }

    override fun onDestroy() {
        instance = null
        debugBridge?.let { runCatching { unregisterReceiver(it) } }
        if (::overlay.isInitialized) overlay.detach()
        if (::panel.isInitialized) panel.detach()
        if (::worker.isInitialized) worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Updraft"
        @Volatile var instance: UpdraftService? = null
            private set
    }
}
