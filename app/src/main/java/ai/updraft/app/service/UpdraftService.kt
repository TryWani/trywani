package ai.updraft.app.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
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
import ai.updraft.app.voice.Speaker
import ai.updraft.app.voice.VoiceRecorder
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
    /** True from the moment a task (typed or spoken) is accepted until it finishes. */
    private val taskActive = AtomicBoolean(false)
    private val lastScreenChange = AtomicLong(0)
    private lateinit var bubble: MicBubble
    private lateinit var speaker: Speaker
    private val recorder = VoiceRecorder { level -> main.post { bubble.setLevel(level) } }

    override fun onServiceConnected() {
        overlay = HighlightOverlay(this).also { it.attach() }
        panel = ControlPanel(this, isActive = { taskActive.get() || recorder.isRecording }) { stop() }.also { it.attach() }
        speaker = Speaker(this)
        bubble = MicBubble(this, object : MicBubble.Listener {
            override fun onHoldStart() = startListening()
            override fun onHoldEnd() = finishListening()
            override fun onStopTapped() = stop()
            override fun isBusy() = taskActive.get()
        }).also { it.attach() }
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
        if (Prefs(this).modelClient() == null) {
            onDone(TaskResult(false, "Add a Gemini API key in the Updraft app first.", 0))
            return null
        }
        if (!taskActive.compareAndSet(false, true)) {
            onDone(TaskResult(false, "Already working on something.", 0))
            return null
        }
        executor.stopped.set(false)
        main.post { bubble.setState(MicBubble.State.WORKING) }
        return worker.submit { guarded { onDone(executeTask(goal, speak = false)) } }
    }

    /** Runs on the worker thread. Clears [taskActive] when done. */
    private fun executeTask(goal: String, speak: Boolean): TaskResult {
        val model = Prefs(this).modelClient()
            ?: return finishTask(TaskResult(false, "Add a Gemini API key in the Updraft app first.", 0), speak, 0.0)
        busy.set(true)
        val started = SystemClock.elapsedRealtime()
        main.post { panel.show("Starting…") }
        val result = try {
            Agent(model, executor, this, trace = traceWriter(goal)).run(goal)
        } catch (e: Exception) {
            Log.e(TAG, "task crashed", e)
            TaskResult(false, "Something went wrong: ${e.message}", 0)
        } finally {
            busy.set(false)
        }
        return finishTask(result, speak, (SystemClock.elapsedRealtime() - started) / 1000.0)
    }

    private fun finishTask(result: TaskResult, speak: Boolean, secs: Double): TaskResult {
        // Never pass model text through format(): a "%" in the answer would crash it.
        Log.i(TAG, "task ${if (result.ok) "done" else "ended"} in ${result.steps} steps, ${"%.1f".format(secs)}s: ${result.message}")
        taskActive.set(false)
        main.post {
            bubble.setState(MicBubble.State.IDLE)
            panel.show((if (result.ok) "✓ " else "") + result.message)
        }
        main.postDelayed({ if (!taskActive.get()) panel.hide() }, 6000)
        if (speak) speaker.say(result.message)
        return result
    }

    /** Debug builds: keep the last task's full prompts/replies in files/trace.txt. */
    private fun traceWriter(goal: String): ((String) -> Unit)? {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val file = java.io.File(filesDir, "trace.txt").apply { writeText("GOAL: $goal\n") }
        return { text -> file.appendText(text + "\n") }
    }

    // ---- voice -------------------------------------------------------------

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            panel.show("Open Updraft and allow the microphone")
            main.postDelayed({ if (!taskActive.get()) panel.hide() }, 4000)
            return
        }
        speaker.silence()
        if (!recorder.start()) {
            panel.show("Couldn't start the microphone")
            return
        }
        bubble.setState(MicBubble.State.LISTENING)
        panel.show("Listening… release to send")
    }

    private fun finishListening() {
        if (!recorder.isRecording) return
        val wav = recorder.stop()
        if (wav == null) {
            bubble.setState(MicBubble.State.IDLE)
            panel.show("Hold the mic while you talk")
            main.postDelayed({ if (!taskActive.get()) panel.hide() }, 3000)
            return
        }
        handleVoice(wav)
    }

    /** Speech → text → task. Also used by the debug bridge with a WAV file. */
    fun handleVoice(wav: ByteArray, onDone: (TaskResult) -> Unit = {}) {
        val model = Prefs(this).modelClient()
        if (model == null) {
            main.post { panel.show("Add a Gemini API key in the Updraft app first."); bubble.setState(MicBubble.State.IDLE) }
            onDone(TaskResult(false, "no key", 0))
            return
        }
        if (!taskActive.compareAndSet(false, true)) { onDone(TaskResult(false, "Already working on something.", 0)); return }
        executor.stopped.set(false)
        main.post { bubble.setState(MicBubble.State.WORKING); panel.show("Got it…") }
        worker.submit { guarded {
            val started = SystemClock.elapsedRealtime()
            val heard = try {
                model.transcribe(wav)
            } catch (e: Exception) {
                Log.w(TAG, "transcribe failed: ${e.message}")
                onDone(finishTask(TaskResult(false, "Couldn't hear that: ${e.message}", 0), speak = false, secs = 0.0))
                return@guarded
            }
            Log.i(TAG, "heard (${SystemClock.elapsedRealtime() - started}ms): \"$heard\"")
            if (heard.isBlank()) {
                onDone(finishTask(TaskResult(false, "I didn't catch that.", 0), speak = true, secs = 0.0))
                return@guarded
            }
            main.post { panel.show("“${heard.take(60)}”") }
            onDone(executeTask(heard, speak = true))
        } }
    }

    /** Runs a task job so that no crash can leave Updraft stuck in "working". */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.e(TAG, "task job crashed", e)
            busy.set(false)
            taskActive.set(false)
            main.post { bubble.setState(MicBubble.State.IDLE); panel.show("Something went wrong — try again") }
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
        // 2) Then wait for 200ms of quiet, capped at 1.2s: the agent's stable-screen check
        //    (two identical reads) does the precise part, so this only skips obvious motion.
        while (SystemClock.uptimeMillis() - start < 1200) {
            if (SystemClock.uptimeMillis() - lastScreenChange.get() >= 200) return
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
        if (recorder.isRecording) recorder.stop()
        speaker.silence()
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
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && taskActive.get()) {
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
        if (::bubble.isInitialized) bubble.detach()
        if (::speaker.isInitialized) speaker.shutdown()
        recorder.stop()
        if (::worker.isInitialized) worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Updraft"
        @Volatile var instance: UpdraftService? = null
            private set
    }
}
