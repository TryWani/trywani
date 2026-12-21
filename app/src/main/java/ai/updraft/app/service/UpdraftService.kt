package ai.updraft.app.service

import ai.updraft.app.R
import ai.updraft.app.ui.Brand
import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.view.Display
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
import ai.updraft.app.agent.FastPath
import ai.updraft.app.agent.Instant
import ai.updraft.app.agent.Shortcuts
import ai.updraft.app.agent.AgentHost
import ai.updraft.app.agent.Executor
import ai.updraft.app.agent.TaskResult
import ai.updraft.app.debug.DebugBridge
import ai.updraft.app.voice.ContactNames
import ai.updraft.app.voice.Cue
import ai.updraft.app.voice.HandsFree
import ai.updraft.app.voice.SpeechToText
import ai.updraft.app.voice.Speaker
import ai.updraft.app.voice.VoiceRecorder
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The accessibility service: Wani's eyes and hands on the phone.
 * Commands and tasks run in order on one background thread.
 */
class UpdraftService : AccessibilityService(), AgentHost {

    lateinit var executor: Executor
        private set
    /** Tasks Wani has learned; replayed without the model. */
    val shortcuts: Shortcuts by lazy { Shortcuts(this) }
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
    private var ownUiGeneration = 0 // main thread only
    @Volatile private var ignoreOwnUiTouchesUntil = 0L
    private lateinit var speaker: Speaker
    private lateinit var handsFree: HandsFree
    private lateinit var stt: SpeechToText
    private lateinit var pill: CameraPill
    private lateinit var cue: Cue
    private lateinit var contacts: ContactNames
    private val listening: Boolean get() = ::handsFree.isInitialized && handsFree.mode == HandsFree.Mode.COMMAND

    override fun onServiceConnected() {
        overlay = HighlightOverlay(this).also { it.attach() }
        pill = CameraPill(this).also { it.attach() }
        cue = Cue(this)
        contacts = ContactNames(this).also { it.refresh() }
        panel = ControlPanel(this, isActive = { taskActive.get() || listening }) { if (SystemClock.uptimeMillis() >= ignoreOwnUiTouchesUntil) stop("panel") }.also { it.attach() }
        speaker = Speaker(this)
        bubble = MicBubble(this, object : MicBubble.Listener {
            override fun onTap() {
                // Our own injected taps can land on the bubble while it is being hidden; a real
                // user tap never happens inside that window.
                if (SystemClock.uptimeMillis() < ignoreOwnUiTouchesUntil) { Log.i(TAG, "ignored bubble tap (own gesture)"); return }
                when {
                    taskActive.get() -> stop("bubble")
                    listening -> { handsFree.waitForWakeWord(); bubble.setState(MicBubble.State.IDLE); pill.hide() }
                    else -> startHandsFree(listenNow = true)
                }
            }
        }).also { it.attach() }
        // On-device speech-to-text: load + warm up now, so the first command is already fast.
        stt = SpeechToText(this).also { it.load() }
        // Hints for the speech model: app names ("open Swiggy") and contact names ("call Amit Rai").
        handsFree = HandsFree(this, voiceListener, stt) { executor.appNames() + contacts.names() }
        executor = Executor(this, overlay) { hidden -> setOwnUiHidden(hidden) }
        worker = Executors.newSingleThreadExecutor { r -> Thread(r, "updraft-actions") }
        debugBridge = DebugBridge.registerIfDebuggable(this)
        if (debugBridge != null) handsFree.debugDump = { wav -> runCatching { java.io.File(filesDir, "last_command.wav").writeBytes(wav) } }
        instance = this
        Log.i(TAG, "service connected")
        startHandsFree(listenNow = false)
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
        // Instant commands work without a key; everything else needs the model.
        if (Prefs(this).modelClient() == null && FastPath.plan(goal) == null && shortcuts.match(goal) == null) {
            onDone(TaskResult(false, "Add a Gemini API key in the Wani app first.", 0))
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

    /**
     * Runs on the worker thread. Clears [taskActive] when done.
     * [spoken]: the recorded command, sent along only if the task reaches the model ([goal] is
     * then the on-device transcript: good enough for instant commands and shortcuts).
     */
    private fun executeTask(goal: String, speak: Boolean, spoken: ByteArray? = null): TaskResult {
        busy.set(true)
        val started = SystemClock.elapsedRealtime()
        fun secs() = (SystemClock.elapsedRealtime() - started) / 1000.0
        // Fast path: "open YouTube", "new tab", "torch on" need no model at all.
        var fast = FastPath.plan(goal)
        // Learned shortcut: done this kind of task before? Replay it with no model calls.
        val replayed = ArrayList<Shortcuts.Step>()
        var startApp: String? = (fast as? FastPath.Plan.OpenApp)?.app
        val known = if (fast == null || fast.rest != null) shortcuts.match(goal) else null
        if (known != null) {
            main.post { pill.working("I know this one…") }
            val r = Shortcuts.Replayer(executor, this).run(known)
            Log.i(TAG, "shortcut \"${known.shortcut.template}\": ${if (r.done) "done" else "stopped"} after ${r.steps.size}/${known.shortcut.steps.size} steps (${SystemClock.elapsedRealtime() - started}ms)")
            if (r.done) {
                shortcuts.used(known)
                busy.set(false)
                return finishTask(TaskResult(true, known.message, r.steps.size), speak, secs())
            }
            r.cancelled?.let { busy.set(false); return finishTask(TaskResult(false, it, r.steps.size), speak, secs()) }
            // The screen looked different this time: the agent finishes from here and re-teaches it.
            replayed += r.steps
            startApp = known.shortcut.startApp
            fast = null
        }
        if (fast != null) {
            main.post { pill.working(null) }
            val done = Instant(this, executor).run(fast, waitUntilShown = fast.rest != null)
            Log.i(TAG, "fast path $fast: ${done.message} (${SystemClock.elapsedRealtime() - started}ms)")
            if (done.ok && fast.rest == null) {
                busy.set(false)
                val msg = done.message.removePrefix("opened ").let { m ->
                    if (fast is FastPath.Plan.OpenApp) "Opened ${m.removePrefix("asked ").substringBefore(" to open")}." else "$m."
                }
                return finishTask(TaskResult(true, msg, 1), speak, (SystemClock.elapsedRealtime() - started) / 1000.0)
            }
            // Didn't work, or there's more to do: the agent takes it from here.
        }
        val model = Prefs(this).modelClient()
        if (model == null) {
            busy.set(false)
            return finishTask(TaskResult(false, "Add a Gemini API key in the Wani app first.", 0), speak, 0.0)
        }
        main.post { pill.working(if (spoken != null) null else "Thinking…") }
        if (spoken != null) Log.i(TAG, "needs the model: sending the audio too (on-device heard \"$goal\")")
        val agent = Agent(model, executor, this, trace = traceWriter(goal))
        val result = try {
            agent.run(goal, spoken).also { r ->
                // Remember what worked, so next time it's a shortcut (by what the model heard).
                if (r.ok) shortcuts.learn(agent.understood, startApp, replayed + agent.recorded, r.message)
            }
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
        val interrupted = listening // "Hey Wani" mid-task: the pill is already listening again
        main.post {
            if (!listening) bubble.setState(MicBubble.State.IDLE)
            if (!interrupted && !listening) pill.finish(result.ok, result.message)
        }
        if (listening) {
            // The user is already talking (said "Hey Wani" mid-task): don't talk over them.
        } else if (speak && result.message == STOPPED) {
            handsFree.waitForWakeWord() // nothing to say; a new command may already be coming
        } else if (speak) {
            // Don't listen to ourselves; after the answer, stay open for a follow-up.
            handsFree.pause()
            speaker.say(result.message) { afterAnswer(followUp = result.message != STOPPED) }
        }
        return result
    }

    private fun afterAnswer(followUp: Boolean) {
        if (!handsFree.isRunning) return
        if (followUp) {
            handsFree.listenForFollowUp()
            cue.listening(soft = true)
            main.post { bubble.setState(MicBubble.State.LISTENING); pill.listen(wake = false) }
        } else {
            handsFree.waitForWakeWord()
        }
    }

    /** Debug builds: keep the last task's full prompts/replies in files/trace.txt. */
    private fun traceWriter(goal: String): ((String) -> Unit)? {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val file = java.io.File(filesDir, "trace.txt").apply { writeText("GOAL: $goal\n") }
        return { text -> file.appendText(text + "\n") }
    }

    // ---- voice -------------------------------------------------------------

    /**
     * Always-on voice: "Hey Wani" → listen → act → answer → listen for a follow-up.
     * The wake word runs offline; audio only goes to the cloud after it (or a bubble tap).
     */
    fun startHandsFree(listenNow: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (listenNow) pill.finish(false, "Open Wani and allow the microphone")
            return
        }
        if (!handsFree.isRunning) {
            goForeground()
            handsFree.start()
        }
        if (listenNow) {
            handsFree.listenNow()
            voiceListener.onWake()
        }
    }

    /** Contacts permission just changed: re-read the names used as speech hints. */
    fun refreshSpeechHints() { if (::contacts.isInitialized) contacts.refresh() }

    /** Android only lets a background app use the mic from a foreground service. */
    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Listening for “Hey Wani”", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_updraft)
            .setColor(Brand.THERMAL)
            .setContentTitle("Wani is ready")
            .setContentText("Say “Hey Wani”. The wake word is detected on your phone.")
            .setOngoing(true)
            .build()
        try {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Log.w(TAG, "foreground start failed: ${e.message}")
        }
    }

    private val voiceListener = object : HandsFree.Listener {
        override fun onWake() {
            // "Hey Wani" mid-task means "stop, listen to me".
            if (taskActive.get()) stop("wake word", keepListening = true)
            speaker.silence()
            cue.listening()
            main.post {
                bubble.setState(MicBubble.State.LISTENING)
                pill.listen(wake = true)
            }
        }

        override fun onPartial(text: String) {
            main.post { pill.words(text) }
        }

        override fun onCommand(wav: ByteArray, text: String) {
            main.post { bubble.setState(MicBubble.State.WORKING); pill.working(null) }
            // A new command replaces whatever is still running.
            if (taskActive.get()) {
                stop("new command")
                val until = SystemClock.uptimeMillis() + 4000
                while (taskActive.get() && SystemClock.uptimeMillis() < until) Thread.sleep(50)
            }
            handleVoice(wav, text)
        }

        override fun onNoCommand() {
            main.post {
                if (!taskActive.get()) { bubble.setState(MicBubble.State.IDLE); pill.hide() }
            }
        }

        override fun onLevel(level: Float) {
            main.post { bubble.setLevel(level); pill.setLevel(level) }
        }

        override fun onError(message: String) {
            main.post { pill.finish(false, "Voice is off: $message") }
        }
    }

    /**
     * Speech → task, with two listeners. [text] is the on-device (Moonshine) transcript from the
     * mic loop; null means "transcribe [wav] here" (debug bridge).
     *  - Instant commands and learned shortcuts run straight from the on-device text: no model.
     *  - Anything that needs the model also gets the audio: Gemini hears it directly, which gets
     *    names, Hindi and Hinglish right. Those tasks wait for the model anyway, so it costs nothing.
     *  - Obvious noise (too long, looping, more words than the audio could hold, >10 s) is
     *    turned away at once instead of waiting on the model for a confused answer.
     */
    fun handleVoice(wav: ByteArray, text: String? = null, onDone: (TaskResult) -> Unit = {}) {
        val clipMs = (wav.size - 44) / 32
        val voiced = VoiceRecorder.speechFrames(wav)
        Log.i(TAG, "voice clip: ${clipMs}ms, $voiced loud frames")
        if (voiced < VoiceRecorder.MIN_SPEECH_FRAMES) {
            // Never transcribe silence: speech models make up commands out of it.
            main.post { bubble.setState(MicBubble.State.IDLE); pill.finish(false, "I didn't hear anything. Is the mic on?") }
            handsFree.waitForWakeWord()
            onDone(TaskResult(false, "I didn't hear anything.", 0))
            return
        }
        // Moonshine still loading (first second after start) or failed: Gemini hears the audio instead.
        val onDevice = stt.ready
        val heard = when {
            !onDevice -> ""
            text != null -> text
            else -> SpeechToText.withoutWakeWord(stt.transcribeWav(wav))
        }
        val junk = if (onDevice && heard.isBlank()) "nothing intelligible" else SpeechToText.nonsense(heard, clipMs)
        if (junk != null) {
            Log.i(TAG, "voice: not a command ($junk): \"${heard.take(120)}\"")
            sorry(onDone)
            return
        }
        val hasModel = Prefs(this).modelClient() != null
        if (!hasModel && FastPath.plan(heard) == null && shortcuts.match(heard) == null) {
            main.post { pill.finish(false, "Add a Gemini API key in the Wani app first."); bubble.setState(MicBubble.State.IDLE) }
            handsFree.waitForWakeWord()
            onDone(TaskResult(false, "no key", 0))
            return
        }
        if (!taskActive.compareAndSet(false, true)) { handsFree.waitForWakeWord(); onDone(TaskResult(false, "Already working on something.", 0)); return }
        executor.stopped.set(false)
        // While working, only the wake word is live: "Hey Wani" interrupts with a new command.
        handsFree.waitForWakeWord()
        main.post { bubble.setState(MicBubble.State.WORKING); pill.working(heard.takeIf { it.isNotBlank() }?.let { "“${it.take(80)}”" }) }
        worker.submit { guarded {
            if (onDevice) Log.i(TAG, "heard on-device: \"$heard\"")
            else Log.i(TAG, "on-device speech-to-text not ready (${stt.loadError ?: "loading"}), the model hears the audio")
            // The audio only goes to the model if the task gets that far (see executeTask).
            onDone(executeTask(heard, speak = true, spoken = if (hasModel) wav else null))
        } }
    }

    /** Not a command: say so right away, then back to waiting for "Hey Wani". */
    private fun sorry(onDone: (TaskResult) -> Unit) {
        val message = "Sorry, didn't catch that"
        main.post { bubble.setState(MicBubble.State.IDLE); pill.finish(false, message) }
        // Not a follow-up turn: if it was background noise, listening again would just loop.
        handsFree.pause()
        speaker.say(message) { if (handsFree.isRunning && !taskActive.get()) handsFree.waitForWakeWord() }
        onDone(TaskResult(false, message, 0))
    }

    /** Runs a task job so that no crash can leave Wani stuck in "working". */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.e(TAG, "task job crashed", e)
            busy.set(false)
            taskActive.set(false)
            main.post { bubble.setState(MicBubble.State.IDLE); pill.finish(false, "Something went wrong. Try again.") }
        }
    }

    // ---- AgentHost ---------------------------------------------------------

    override fun waitForIdle(changeSince: Long?): Boolean {
        val start = SystemClock.uptimeMillis()
        // 1) After an action, give the screen up to 1.5s to start reacting, so we don't read
        //    the old screen (e.g. the launcher right after "open Settings").
        if (changeSince != null) {
            while (lastScreenChange.get() <= changeSince && SystemClock.uptimeMillis() - start < 1500) Thread.sleep(30)
        }
        // 2) Then wait for 200ms of quiet, capped at 600ms past the first change: the agent's
        //    stable-screen check does the precise part, and some apps animate forever.
        val quietFrom = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - quietFrom < 600) {
            if (SystemClock.uptimeMillis() - lastScreenChange.get() >= 200) return true
            Thread.sleep(40)
        }
        return false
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

    override fun heard(text: String) {
        main.post { pill.working("“${text.take(80)}”") }
    }

    override fun status(text: String) {
        main.post { pill.working(text) }
    }

    /**
     * Screenshot for the vision fallback: hides Wani's own panel and bubble, captures the
     * display, scales it to 540px wide and returns JPEG bytes. Runs on the worker thread.
     */
    override fun screenshot(): ByteArray? {
        setOwnUiHidden(true)
        try {
            repeat(3) { attempt ->
                val done = CountDownLatch(1)
                var bitmap: Bitmap? = null
                var error = 0
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        bitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                        result.hardwareBuffer.close()
                        done.countDown()
                    }
                    override fun onFailure(errorCode: Int) { error = errorCode; done.countDown() }
                })
                done.await(3, TimeUnit.SECONDS)
                bitmap?.let { full ->
                    val w = 540
                    val h = full.height * w / full.width
                    val small = Bitmap.createScaledBitmap(full, w, h, true)
                    val out = java.io.ByteArrayOutputStream()
                    small.compress(Bitmap.CompressFormat.JPEG, 70, out)
                    return out.toByteArray()
                }
                // Screenshots are limited to about one per second.
                if (error == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) Thread.sleep(400L * (attempt + 1)) else return null
            }
            return null
        } finally {
            setOwnUiHidden(false)
        }
    }

    /** Hide (and make touch-transparent) our floating UI, for screenshots and raw gestures. */
    private fun setOwnUiHidden(hidden: Boolean) {
        ignoreOwnUiTouchesUntil = SystemClock.uptimeMillis() + if (hidden) 10_000 else 800
        val applied = CountDownLatch(1)
        main.post {
            val generation = ++ownUiGeneration
            if (hidden) {
                panel.setHidden(true); bubble.setHidden(true); pill.setHidden(true)
            } else {
                // Injected touches can still be in flight when the gesture reports "completed";
                // come back a bit later, unless something hid us again meanwhile.
                main.postDelayed({
                    if (generation == ownUiGeneration) { panel.setHidden(false); bubble.setHidden(false); pill.setHidden(false) }
                }, 300)
            }
            applied.countDown()
        }
        applied.await(500, TimeUnit.MILLISECONDS)
        if (hidden) Thread.sleep(60) // let the change reach the screen / input system
    }

    /** Debug builds: feed a 16 kHz mono WAV into the hands-free loop instead of the mic. */
    fun debugHear(wav: ByteArray): Boolean {
        if (!::handsFree.isInitialized || !handsFree.isRunning) return false
        val pcm = java.nio.ByteBuffer.wrap(wav, 44, wav.size - 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        handsFree.inject(ShortArray(pcm.remaining()).also { pcm.get(it) })
        return true
    }

    /** Debug builds: answer a pending confirmation from adb. */
    fun debugAnswer(allowed: Boolean) = main.post { panel.reply(allowed) }

    // ---- stop / kill switch -------------------------------------------------

    /** Stops whatever is running and blocks further input until [resume]. */
    /** [keepListening]: the stop came from "Hey Wani" itself, so the new command is being recorded. */
    fun stop(source: String = "user", keepListening: Boolean = false) {
        if (listening && !keepListening) handsFree.waitForWakeWord()
        speaker.silence()
        executor.stopped.set(true)
        main.post {
            panel.reply(false)
            // From "Hey Wani" itself: the pill is about to show it's listening, not "Stopped".
            if (!keepListening) pill.finish(false, "Stopped")
        }
        Log.i(TAG, "stopped by $source")
    }

    fun resume() {
        executor.stopped.set(false)
    }

    /** Kill switch: pressing Volume Down while Wani is acting stops it. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && taskActive.get()) {
            if (event.action == KeyEvent.ACTION_DOWN) stop("volume key")
            return true
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.packageName != packageName) lastScreenChange.set(SystemClock.uptimeMillis())
    }

    /** The system asks us to stop *feedback* (speech), e.g. on touch exploration. It is not a
     *  request to cancel the task - that fired mid-task before and killed working runs. */
    override fun onInterrupt() {
        speaker.silence()
    }

    override fun onDestroy() {
        instance = null
        debugBridge?.let { runCatching { unregisterReceiver(it) } }
        if (::overlay.isInitialized) overlay.detach()
        if (::panel.isInitialized) panel.detach()
        if (::pill.isInitialized) pill.detach()
        if (::cue.isInitialized) cue.release()
        if (::contacts.isInitialized) contacts.close()
        if (::bubble.isInitialized) bubble.detach()
        if (::speaker.isInitialized) speaker.shutdown()
        if (::handsFree.isInitialized) handsFree.shutdown()
        if (::stt.isInitialized) stt.close()
        if (::worker.isInitialized) worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Updraft"
        private const val CHANNEL = "listening"
        private const val NOTIFICATION_ID = 1
        private const val STOPPED = "Stopped."
        @Volatile var instance: UpdraftService? = null
            private set
    }
}
