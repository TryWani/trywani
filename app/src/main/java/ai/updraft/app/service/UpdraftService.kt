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
import ai.updraft.app.ActivityLog
import ai.updraft.app.Prefs
import ai.updraft.app.agent.Action
import ai.updraft.app.agent.ActionResult
import ai.updraft.app.agent.Agent
import ai.updraft.app.agent.FastPath
import ai.updraft.app.agent.Instant
import ai.updraft.app.agent.Shortcuts
import ai.updraft.app.agent.AgentHost
import ai.updraft.app.agent.Executor
import ai.updraft.app.agent.ScreenReader
import ai.updraft.app.agent.TaskResult
import ai.updraft.app.debug.DebugBridge
import ai.updraft.app.voice.HandsFree
import ai.updraft.app.voice.SpeechToText
import ai.updraft.app.voice.Speaker
import ai.updraft.app.voice.TranscriptCheck
import ai.updraft.app.voice.ContactNames
import ai.updraft.app.voice.VoiceRecorder
import android.os.VibrationEffect
import android.os.Vibrator
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import ai.updraft.app.SafeLog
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
    /** Live voice + status around the front camera. */
    private lateinit var island: VoiceIsland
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
    /** The open Gemini Live conversation, if any (conversation mode). */
    @Volatile private var live: LiveVoice? = null
    /**
     * A Live session already connected and set up, waiting for the next "Hey Wani". Opening one
     * takes 2-6 s on a phone; kept warm, the conversation starts the instant the wake word is
     * heard. No audio is sent until then. Main thread only.
     */
    @Volatile private var standby: LiveVoice? = null
    private var standbyFailures = 0

    private fun isDeviceLocked(): Boolean =
        getSystemService(KeyguardManager::class.java)?.let { it.isKeyguardLocked || it.isDeviceLocked } == true

    private fun liveWanted(): Prefs? = Prefs(this).takeIf {
        it.liveVoice && it.geminiKey.isNotEmpty() && !it.micMuted && !isDeviceLocked() && ::handsFree.isInitialized && handsFree.isRunning
    }

    /** Keep one warm Live session ready (main thread). */
    private fun warmLive(delayMs: Long = 0) {
        main.postDelayed({
            if (standby?.usable == true) return@postDelayed
            val prefs = liveWanted() ?: return@postDelayed
            standby = LiveVoice(prefs.geminiKey, liveHost) { dead, why ->
                if (standby !== dead) return@LiveVoice
                standby = null
                // The server closes idle sessions after ~2 min ("client inactivity", 1008): that's
                // normal, so reconnect right away. Real failures back off.
                if (why == null || why.contains("inactivity", ignoreCase = true)) {
                    warmLive(300)
                } else {
                    standbyFailures++
                    Log.w(TAG, "live standby failed ($standbyFailures): $why")
                    warmLive(if (standbyFailures < 3) 2_000 else 60_000)
                }
            }.also(LiveVoice::start)
        }, delayMs)
    }

    /** What Live last said, for the island once it has finished speaking. */
    @Volatile private var liveSaid = ""
    private lateinit var contactNames: ContactNames
    private val chime by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }.getOrNull() }
    private val listening: Boolean get() = ::handsFree.isInitialized && handsFree.mode == HandsFree.Mode.COMMAND

    override fun onServiceConnected() {
        SafeLog.enabled = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        overlay = HighlightOverlay(this).also { it.attach() }
        island = VoiceIsland(this).also { it.attach() }
        panel = ControlPanel(this, isActive = { taskActive.get() || listening }) { if (SystemClock.uptimeMillis() >= ignoreOwnUiTouchesUntil) stop("panel") }.also { it.attach() }
        speaker = Speaker(this)
        bubble = MicBubble(this, object : MicBubble.Listener {
            override fun onTap() {
                // Our own injected taps can land on the bubble while it is being hidden; a real
                // user tap never happens inside that window.
                if (SystemClock.uptimeMillis() < ignoreOwnUiTouchesUntil) { Log.i(TAG, "ignored bubble tap (own gesture)"); return }
                talkNow()
            }
        }).also { it.attach() }
        // On-device speech-to-text: load + warm up now, so the first command is already fast.
        stt = SpeechToText(this).also { it.load() }
        contactNames = ContactNames(this)
        // Hints for the on-device speech model: app names, then contact names ("call Amit Rai").
        handsFree = HandsFree(this, voiceListener, stt) { executor.appNames() + contactNames.names() }
        executor = Executor(this, overlay) { hidden -> setOwnUiHidden(hidden) }
        worker = Executors.newSingleThreadExecutor { r -> Thread(r, "updraft-actions") }
        debugBridge = DebugBridge.registerIfDebuggable(this)
        if (debugBridge != null) handsFree.debugDump = { wav -> runCatching { java.io.File(filesDir, "last_command.wav").writeBytes(wav) } }
        instance = this
        Log.i(TAG, "service connected")
        startHandsFree(listenNow = false)
    }

    /** The mic is off by the user's choice: no wake word until they turn it back on. */
    val micMuted: Boolean get() = Prefs(this).micMuted

    /**
     * Tap-to-talk from anywhere (bubble, Quick Settings tile, widget): stops a running task,
     * cancels listening, or starts listening. Talking is an explicit "mic on", even when muted.
     * Main thread.
     */
    fun talkNow() {
        when {
            taskActive.get() -> stop("tap")
            listening -> { handsFree.waitForWakeWord(); bubble.setState(MicBubble.State.IDLE); island.hide() }
            isDeviceLocked() -> island.finished("Unlock your phone first.", ok = false)
            else -> {
                if (micMuted) setMicMuted(false, listenNow = true) else startHandsFree(listenNow = true)
            }
        }
    }

    /** Mute: the mic closes completely (no wake word). Unmute: "Hey Wani" works again. */
    fun setMicMuted(muted: Boolean, listenNow: Boolean = false) {
        Prefs(this).micMuted = muted
        Log.i(TAG, if (muted) "mic muted" else "mic unmuted")
        if (muted) {
            if (taskActive.get()) stop("mute")
            // shutdown() joins the mic thread (up to 1.5 s): never on the main thread.
            if (handsFree.isRunning) kotlin.concurrent.thread(name = "updraft-mute") { handsFree.shutdown() }
            main.post {
                standby?.abandon(); standby = null
                bubble.setState(MicBubble.State.IDLE); island.finished("Mic off. Tap the bubble to talk.", ok = true)
            }
            // Stop the microphone foreground service, but keep a way back in the shade.
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(muted = true))
        } else {
            startHandsFree(listenNow)
        }
        TalkTile.refresh(this)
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

    /** Runs on the worker thread. Clears [taskActive] when done. */
    private fun executeTask(goal: String, speak: Boolean, spoken: ByteArray? = null): TaskResult {
        busy.set(true)
        val started = SystemClock.elapsedRealtime()
        fun secs() = (SystemClock.elapsedRealtime() - started) / 1000.0
        // For the activity log: how the task came in (instant/shortcut are decided below).
        val asked = if (speak || spoken != null || live != null) "voice" else "typed"
        if (isDeviceLocked()) {
            busy.set(false)
            return finishTask(TaskResult(false, "Unlock your phone to use Wani.", 0), speak, secs(), goal, asked)
        }
        // Fast path: "open YouTube", "new tab", "torch on" need no model at all.
        var fast = if (spoken == null) FastPath.plan(goal) else null
        // "Open settings and tap battery": the agent opens the Battery page directly, so
        // opening Settings first (seconds on a cold start) is wasted.
        if (fast is FastPath.Plan.OpenApp && fast.rest != null && ai.updraft.app.agent.Planner.localLink(goal) != null) fast = null
        // Learned shortcut: done this kind of task before? Replay it with no model calls.
        /** Something already brought up the right screen; the agent carries on from there. */
        var prepared = false
        val replayed = ArrayList<Shortcuts.Step>()
        var startApp: String? = (fast as? FastPath.Plan.OpenApp)?.app
        val known = if (spoken == null && fast?.rest != null || spoken == null && fast == null) shortcuts.match(goal) else null
        if (known != null) {
            main.post { island.working("I know this one…"); overlay.begin() }
            val r = Shortcuts.Replayer(executor, this).run(known)
            Log.i(TAG, "shortcut \"${known.shortcut.template}\": ${if (r.done) "done" else "stopped"} after ${r.steps.size}/${known.shortcut.steps.size} steps (${SystemClock.elapsedRealtime() - started}ms)")
            if (r.done) {
                shortcuts.used(known)
                busy.set(false)
                return finishTask(TaskResult(true, known.message, r.steps.size), speak, secs(), goal, "shortcut", ActivityLog.describe(r.steps))
            }
            r.cancelled?.let { busy.set(false); return finishTask(TaskResult(false, it, r.steps.size), speak, secs(), goal, "shortcut", ActivityLog.describe(r.steps)) }
            // A template that fell over almost at once fit the words but not the task ("turn on
            // {0}" learned from one setting replays wrong for every other). Each such try costs
            // seconds of waiting for targets that never show, so drop it; the agent re-learns.
            if (known.values != known.shortcut.slots && r.steps.count { it.hasTarget } == 0) {
                Log.i(TAG, "shortcut \"${known.shortcut.template}\" doesn't fit this request: forgotten")
                shortcuts.forget(known)
            }
            // The screen looked different this time: the agent finishes from here and re-teaches it.
            replayed += r.steps
            prepared = r.steps.isNotEmpty()
            startApp = known.shortcut.startApp
            fast = null
        }
        if (fast != null) {
            main.post { island.working("On it…") }
            val done = Instant(this, executor, ::confirm).run(fast, waitUntilShown = fast.rest != null)
            prepared = done.ok
            SafeLog.i(TAG, "fast path $fast: ${done.message} (${SystemClock.elapsedRealtime() - started}ms)")
            if (!done.ok && done.message.startsWith("Cancelled:")) {
                busy.set(false)
                return finishTask(TaskResult(false, done.message, 1), speak, secs(), goal, "instant", listOf(done.message))
            }
            if (done.ok && fast.rest == null) {
                busy.set(false)
                val msg = done.message.removePrefix("opened ").let { m ->
                    if (fast is FastPath.Plan.OpenApp) "Opened ${m.removePrefix("asked ").substringBefore(" to open")}." else "$m."
                }
                return finishTask(TaskResult(true, msg, 1), speak, (SystemClock.elapsedRealtime() - started) / 1000.0, goal, "instant", listOf(done.message))
            }
            // Didn't work, or there's more to do: the agent takes it from here.
        }
        val model = Prefs(this).modelClient()
        if (model == null) {
            busy.set(false)
            return finishTask(TaskResult(false, "Add a Gemini API key in the Wani app first.", 0), speak, 0.0, goal, asked)
        }
        main.post { island.working("Thinking…"); overlay.begin() }
        val agent = Agent(model, executor, this, trace = traceWriter(goal))
        val result = try {
            agent.run(goal, spoken, prepared = prepared).also { r ->
                // Remember what worked, so next time it's a shortcut.
                if (r.ok && agent.goal.isNotBlank()) shortcuts.learn(agent.goal, startApp, replayed + agent.recorded, r.message)
            }
        } catch (e: Exception) {
            Log.e(TAG, "task crashed", e)
            TaskResult(false, "Something went wrong: ${e.message}", 0)
        } finally {
            busy.set(false)
        }
        return finishTask(result, speak, (SystemClock.elapsedRealtime() - started) / 1000.0, goal, asked, ActivityLog.describe(replayed + agent.recorded))
    }

    private fun finishTask(
        result: TaskResult, speak: Boolean, secs: Double,
        goal: String, source: String, actions: List<String> = emptyList(),
    ): TaskResult {
        // Never pass model text through format(): a "%" in the answer would crash it.
        SafeLog.i(TAG, "task ${if (result.ok) "done" else "ended"} in ${result.steps} steps, ${"%.1f".format(secs)}s: ${result.message}")
        // A full disk must never break a task.
        runCatching {
            ActivityLog(this).append(ActivityLog.Entry(
                System.currentTimeMillis(), goal, source, result.ok, result.message, (secs * 1000).toLong(), result.steps, actions,
            ))
        }.onFailure { Log.w(TAG, "activity log: ${it.message}") }
        taskActive.set(false)
        main.post {
            bubble.setState(MicBubble.State.IDLE)
            overlay.end()
            panel.hide()
            if (!listening) island.finished(result.message, result.ok)
        }
        if (listening) {
            // The user is already talking (said "Hey Wani" mid-task): don't talk over them.
        } else if (speak && result.message == STOPPED) {
            handsFree.waitForWakeWord() // nothing to say; a new command may already be coming
        } else if (speak) {
            // While we talk only a clear "Hey Wani" cuts in (a stricter check, so our own voice
            // can't); if the answer itself says "Updraft", don't listen at all.
            if (result.message.contains("updraft", ignoreCase = true)) handsFree.pause() else handsFree.waitForWakeWord(whileSpeaking = true)
            // Only a question gets an open mic afterwards. Listening after every answer heard room
            // noise and the TV as new commands (and once started acting on them).
            val asked = result.message.trimEnd().endsWith("?")
            speaker.say(result.message) { afterAnswer(followUp = asked) }
        }
        return result
    }

    private fun afterAnswer(followUp: Boolean) {
        if (!handsFree.isRunning) return
        if (followUp) {
            handsFree.listenForFollowUp()
            main.post { bubble.setState(MicBubble.State.LISTENING) }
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
            if (listenNow) island.finished("Open Wani and allow the microphone", ok = false)
            return
        }
        // Muted: only an explicit tap (talkNow) turns the mic back on.
        if (micMuted && !listenNow) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(muted = true))
            return
        }
        if (micMuted) Prefs(this).micMuted = false
        if (!handsFree.isRunning) {
            goForeground()
            handsFree.start()
        }
        warmLive(1_500)
        if (listenNow) {
            handsFree.listenNow()
            voiceListener.onWake()
        }
    }

    /** Android only lets a background app use the mic from a foreground service. */
    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Listening for “Hey Wani”", NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(NOTIFICATION_ID, notification(muted = false), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Log.w(TAG, "foreground start failed: ${e.message}")
        }
    }

    /** The persistent notification, with one-tap Talk and Mute / Turn mic on. */
    private fun notification(muted: Boolean): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Listening for “Hey Wani”", NotificationManager.IMPORTANCE_LOW))
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_updraft)
            .setColor(Brand.THERMAL)
            .setOngoing(true)
            .setContentIntent(QuickStart.pending(this, QuickStart.ACTION_TALK))
        return if (muted) {
            b.setContentTitle("Wani mic is off")
                .setContentText("Tap to talk, or turn “Hey Wani” back on.")
                .addAction(Notification.Action.Builder(null, "Turn mic on", QuickStart.pending(this, QuickStart.ACTION_UNMUTE)).build())
                .build()
        } else {
            b.setContentTitle("Wani is ready")
                .setContentText("Say “Hey Wani”. The wake word is detected on your phone.")
                .addAction(Notification.Action.Builder(null, "Talk", QuickStart.pending(this, QuickStart.ACTION_TALK)).build())
                .addAction(Notification.Action.Builder(null, "Mute mic", QuickStart.pending(this, QuickStart.ACTION_MUTE)).build())
                .build()
        }
    }

    private val voiceListener = object : HandsFree.Listener {
        override fun onWake() {
            // Never wake or stream audio while the phone is locked (no speaker verification).
            if (isDeviceLocked()) {
                Log.i(TAG, "wake word ignored: device locked")
                handsFree.waitForWakeWord()
                return
            }
            // A command is coming: get the connection to the model ready while they talk.
            Prefs(this@UpdraftService).modelClient()?.warm()
            // "Hey Wani" mid-task means "stop, listen to me".
            if (taskActive.get()) stop("wake word", keepListening = true)
            // Its "when done" would switch the mic away from the command we are now recording.
            speaker.silence(dropCallback = true)
            // Conversation mode: open the Live session now, so it's ready by the time they finish.
            live?.abandon()
            live = null
            if (liveWanted() != null) {
                // Take the warm session if there is one; otherwise connect now (slower).
                val warm = standby?.takeIf { it.usable }
                standby = null
                live = (warm ?: LiveVoice(Prefs(this@UpdraftService).geminiKey, liveHost).also(LiveVoice::start)).also { it.claim() }
                Log.i(TAG, "live: ${if (warm?.ready == true) "warm session" else if (warm != null) "standby still connecting" else "cold start"}")
                standbyFailures = 0
            }
            // Sound + a tap you can feel: people speak sooner (and less into silence) when they
            // know it's listening.
            chime?.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
            buzz()
            main.post {
                bubble.setState(MicBubble.State.LISTENING)
                island.listening()
            }
        }

        override fun onPartial(text: String) {
            main.post { island.heard(text) }
        }

        override fun onCommand(wav: ByteArray, text: String, speechMs: Int) {
            main.post { bubble.setState(MicBubble.State.WORKING); island.working("On it…") }
            // A new command replaces whatever is still running, but only a real one. ("Hey Wani"
            // mid-task already stopped the task in onWake; this is follow-ups and barge-ins.)
            if (taskActive.get() && TranscriptCheck.judge(text, speechMs).verdict != TranscriptCheck.Verdict.GOOD) {
                SafeLog.i(TAG, "ignored unclear speech during a task: \"$text\"")
                live?.abandon(); live = null
                handsFree.waitForWakeWord()
                return
            }
            if (taskActive.get()) {
                stop("new command")
                val until = SystemClock.uptimeMillis() + 4000
                while (taskActive.get() && SystemClock.uptimeMillis() < until) Thread.sleep(50)
            }
            handleVoice(wav, text, speechMs)
        }

        override fun onNoCommand() {
            // Nobody spoke (or followed up): end the conversation quietly, keep a warm one ready.
            live?.let {
                Log.i(TAG, "live: nobody spoke, conversation closed")
                it.abandon()
                live = null
                warmLive(500)
            }
            main.post {
                if (!taskActive.get()) { bubble.setState(MicBubble.State.IDLE); island.hide() }
            }
        }

        override fun onFrame(pcm: ShortArray, count: Int) {
            live?.audio(pcm, count)
        }

        override fun onBargeIn(reason: String): Boolean {
            // Stopped meanwhile: no conversation to cut into.
            val l = live ?: return false
            // Silence the reply now; the mic is already recording what they say over it.
            l.bargeIn()
            main.post { bubble.setState(MicBubble.State.LISTENING); island.listening() }
            return true
        }

        override fun onLevel(level: Float) {
            main.post { bubble.setLevel(level); island.setLevel(level) }
        }

        override fun onError(message: String) {
            main.post { island.finished("Voice is off: $message", ok = false) }
        }
    }

    /**
     * Speech → text → task, picking the fastest path that is still right:
     *
     *  1. On-device transcript looks right and is an instant command or a learned shortcut
     *     → run it now, no network (tens of ms).
     *  2. Looks right but needs the agent → the agent's first model call also *hears the audio*,
     *     so names ("Amit Rai"), Hinglish and accents are fixed at no extra round trip.
     *  3. Looks wrong (nonsense, loops, far too many/few words for the speech: Hindi, background
     *     talk) → one quick cloud "hear" call; background talk is dropped, a real command then
     *     goes down paths 1-2 as text.
     *
     * [text]: the on-device transcript from the mic loop; null = transcribe [wav] here (debug).
     */
    fun handleVoice(wav: ByteArray, text: String? = null, speechMs: Int = -1, onDone: (TaskResult) -> Unit = {}) {
        val voiced = VoiceRecorder.speechFrames(wav)
        Log.i(TAG, "voice clip: ${(wav.size - 44) / 32}ms, $voiced loud frames")
        fun notHeard(message: String) {
            live?.abandon(); live = null
            main.post { warmLive(1_000) }
            main.post { bubble.setState(MicBubble.State.IDLE); island.finished(message, ok = false) }
            handsFree.waitForWakeWord()
            onDone(TaskResult(false, message, 0))
        }
        // Never transcribe silence: speech models make up commands out of it.
        if (isDeviceLocked()) return notHeard("Unlock your phone to use Wani.")
        if (voiced < VoiceRecorder.MIN_SPEECH_FRAMES) return notHeard("I didn't hear anything — is the mic on?")
        // Over 10 s of speech is a TV, a conversation or a monologue, not a command: say so at once
        // instead of sending it to the cloud and waiting for a confused answer.
        if (speechMs > MAX_SPEECH_MS) return notHeard("Sorry, didn't catch that.")

        val model = Prefs(this).modelClient()
        val onDevice = stt.ready
        val heard = when {
            !onDevice -> ""
            text != null -> text
            else -> SpeechToText.withoutWakeWord(stt.transcribeWav(wav))
        }
        val check = if (onDevice) TranscriptCheck.judge(heard, if (speechMs >= 0) speechMs else voiced * 50)
            else TranscriptCheck.Result(TranscriptCheck.Verdict.DOUBTFUL, "on-device model ${stt.loadError ?: "loading"}")
        val good = check.verdict == TranscriptCheck.Verdict.GOOD
        // Noise often turns into a stray first sentence ("Excellent. Open YouTube"): an instant
        // command may start at any sentence.
        var instantText = if (good) instantCommand(heard) else null
        val instant = instantText != null
        // An instant command with the user's own words in it ("search YouTube for lofi"): the
        // on-device model mishears those ("loafy"). Live heard the same audio; its transcript is
        // there ~0.1-0.3 s after they stop, so wait for it briefly and use it when it fits.
        val instantPlan = instantText?.let(FastPath::plan)
        val l0 = live
        if (instantPlan != null && FastPath.carriesWords(instantPlan) && l0 != null && l0.ready && text != null) {
            val t0 = SystemClock.elapsedRealtime()
            val cloud = l0.transcript(LIVE_TRANSCRIPT_WAIT_MS)?.let(SpeechToText::withoutWakeWord)
            val better = cloud?.let(::instantCommand)
            val same = better != null && FastPath.plan(better)?.javaClass == instantPlan.javaClass
            Log.i(TAG, "live transcript in ${SystemClock.elapsedRealtime() - t0}ms: ${if (same) "used" else if (cloud == null) "none" else "doesn't fit, kept on-device"}")
            if (same) instantText = better
        }
        SafeLog.i(TAG, "voice route: ${check.verdict} (${check.reason}), ${if (instant) "instant" else if (!good) "cloud hears it" else "agent hears it"}: \"$heard\"")

        // Conversation mode: Live already heard every word; it answers or calls our agent. Instant
        // commands stay on the phone (faster), and if Live fails we come back here without it.
        live?.let { l ->
            if (instant || !l.usable || text == null) { l.abandon(); live = null; main.post { warmLive(1_000) }; return@let }
            handsFree.waitForWakeWord()
            main.post { bubble.setState(MicBubble.State.WORKING); island.working("On it…") }
            l.endOfSpeech {
                if (live === l) live = null
                warmLive(1_000)
                handleVoice(wav, text, speechMs, onDone)
            }
            onDone(TaskResult(true, "handed to Live", 0))
            return
        }
        if (model == null && !instant) {
            return notHeard(if (good) "Add a Gemini API key in the Wani app first." else "Sorry, I didn't catch that.")
        }
        if (!taskActive.compareAndSet(false, true)) { handsFree.waitForWakeWord(); onDone(TaskResult(false, "Already working on something.", 0)); return }
        executor.stopped.set(false)
        // While working, only the wake word is live: "Hey Wani" interrupts with a new command.
        handsFree.waitForWakeWord()
        main.post { bubble.setState(MicBubble.State.WORKING); island.working("On it…") }
        worker.submit { guarded {
            when {
                instant -> onDone(executeTask(instantText!!, speak = true))
                good -> onDone(executeTask(heard, speak = true, spoken = wav))
                else -> {
                    val t0 = SystemClock.elapsedRealtime()
                    val cloud = try { model!!.hear(wav, heard) } catch (e: Exception) {
                        Log.w(TAG, "cloud hear failed: ${e.message}"); null
                    }
                    SafeLog.i(TAG, "cloud heard in ${SystemClock.elapsedRealtime() - t0}ms: \"${cloud?.text}\" (for assistant: ${cloud?.forAssistant})")
                    if (cloud == null || cloud.text.isBlank() || !cloud.forAssistant) {
                        taskActive.set(false)
                        notHeard("Sorry, I didn't catch that.")
                    } else {
                        main.post { island.working("On it…") }
                        onDone(executeTask(cloud.text, speak = true))
                    }
                }
            }
        } }
    }

    /** The transcript, or its tail from some sentence on, if that is an instant command or a shortcut. */
    private fun instantCommand(text: String): String? {
        var rest = text.trim()
        repeat(3) {
            if (rest.isEmpty()) return null
            if (FastPath.plan(rest) != null || shortcuts.match(rest) != null) return rest
            val cut = Regex("""[.!?]\s+""").find(rest) ?: return null
            rest = rest.substring(cut.range.last + 1).trim()
        }
        return null
    }

    private val liveHost = object : LiveVoice.Host {
        override fun runLiveTask(goal: String, done: (TaskResult) -> Unit) {
            if (!taskActive.compareAndSet(false, true)) { done(TaskResult(false, "I'm already doing something.", 0)); return }
            executor.stopped.set(false)
            main.post { bubble.setState(MicBubble.State.WORKING) }
            worker.submit {
                var result = TaskResult(false, "Something went wrong.", 0)
                try { guarded { result = executeTask(goal, speak = false) } } finally { done(result) }
            }
        }

        override fun liveHeard(text: String) { Log.d(TAG, "live heard ${text.length} chars") }

        override fun liveSaying(text: String) {
            liveSaid = text
            main.post { if (!taskActive.get()) island.working("Speaking…") }
        }

        override fun liveSpeaking() {
            // Full duplex: the mic stays open so the user can interrupt; HandsFree keeps our own
            // voice out.
            handsFree.duplex()
            speaker.silence()
        }

        override fun liveInterrupted() = handsFree.interrupted()

        override fun liveTurnOver(askedQuestion: Boolean) {
            val said = liveSaid
            // Follow-up without the wake word only when Wani asked something. After a plain answer
            // an open mic turns TV and room talk into replies (seen: "A 11th Stickman Clock" got
            // answered out loud); "Hey Wani" starts the next turn instead.
            if (askedQuestion) {
                handsFree.listenForFollowUp()
                main.post { bubble.setState(MicBubble.State.LISTENING); island.listening() }
                return
            }
            live?.abandon()
            live = null
            handsFree.waitForWakeWord()
            main.post {
                warmLive(500)
                bubble.setState(MicBubble.State.IDLE)
                if (said.isBlank()) island.hide() else island.finished(said, ok = true)
            }
        }

        override fun liveSayFallback(text: String) {
            if (text.contains("wani", ignoreCase = true)) handsFree.pause() else handsFree.waitForWakeWord(whileSpeaking = true)
            speaker.say(text) { handsFree.waitForWakeWord() }
        }
    }

    /** Runs a task job so that no crash can leave Wani stuck in "working". */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.e(TAG, "task job crashed", e)
            busy.set(false)
            taskActive.set(false)
            main.post { bubble.setState(MicBubble.State.IDLE); island.finished("Something went wrong — try again", ok = false) }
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
        Log.i(TAG, "confirm asked: ${question.replace('\n', ' ')}")
        main.post { island.working("Waiting for your OK"); panel.ask(question) { ok -> allowed = ok; latch.countDown() } }
        // Waits for a human. Stop also answers (with "no"); there is no auto-approve on timeout.
        while (!latch.await(250, TimeUnit.MILLISECONDS)) {
            if (executor.stopped.get()) { main.post { panel.reply(false) }; return false }
        }
        main.post { panel.hide() }
        Log.i(TAG, "confirm answered: ${if (allowed && !executor.stopped.get()) "ALLOWED" else "denied"}")
        return allowed && !executor.stopped.get()
    }

    // The cloud's corrected transcript: used by the agent, never shown (see VoiceIsland.heard).
    override fun heard(text: String) = Unit

    override fun status(text: String) {
        main.post { island.working(text) }
    }

    /**
     * Screenshot for the vision fallback: hides Wani's own panel and bubble, captures the
     * display, scales it to 540px wide and returns JPEG bytes. Runs on the worker thread.
     */
    override fun screenshot(): ByteArray? {
        // Banking, passwords, authenticators...: the model never sees their pixels.
        if (ScreenReader.sensitiveOnScreen(this)) { Log.i(TAG, "screenshot refused: sensitive app on screen"); return null }
        setOwnUiHidden(true, screenshot = true)
        try {
            repeat(3) { attempt ->
                if (ScreenReader.sensitiveOnScreen(this)) { Log.i(TAG, "screenshot refused: sensitive app on screen"); return null }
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
                    // Re-check after capture in case a sensitive app or OTP shade appeared mid-capture.
                    if (ScreenReader.sensitiveOnScreen(this)) {
                        full.recycle()
                        Log.i(TAG, "screenshot discarded: sensitive app appeared during capture")
                        return null
                    }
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
    /**
     * [screenshot]: also hide the untouchable layers (cursor, voice pill) so the model doesn't see
     * them. Raw taps only need the touchable ones (bubble, panel) out of the way: the cursor must
     * stay visible while it taps.
     */
    private fun setOwnUiHidden(hidden: Boolean, screenshot: Boolean = false) {
        ignoreOwnUiTouchesUntil = SystemClock.uptimeMillis() + if (hidden) 10_000 else 800
        val applied = CountDownLatch(1)
        main.post {
            val generation = ++ownUiGeneration
            if (hidden) {
                panel.setHidden(true); bubble.setHidden(true)
                if (screenshot) { island.setHidden(true); overlay.setHidden(true) }
            } else {
                // Injected touches can still be in flight when the gesture reports "completed";
                // come back a bit later, unless something hid us again meanwhile.
                main.postDelayed({
                    if (generation == ownUiGeneration) { panel.setHidden(false); bubble.setHidden(false); island.setHidden(false); overlay.setHidden(false) }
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
    fun debugAnswer(allowed: Boolean) = main.post { Log.i(TAG, "confirm: debug bridge answers ${if (allowed) "allow" else "deny"}"); panel.reply(allowed) }

    private fun buzz() = runCatching {
        getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
    }

    // ---- stop / kill switch -------------------------------------------------

    /** Stops whatever is running and blocks further input until [resume]. */
    /** [keepListening]: the stop came from "Hey Wani" itself, so the new command is being recorded. */
    fun stop(source: String = "user", keepListening: Boolean = false) {
        if (!keepListening) { live?.abandon(); live = null; main.post { warmLive(1_000) } }
        if (listening && !keepListening) handsFree.waitForWakeWord()
        speaker.silence()
        executor.stopped.set(true)
        main.post { panel.reply(false); panel.hide(); if (!keepListening) island.finished("Stopped", ok = false) }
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
        if (::island.isInitialized) island.detach()
        if (::bubble.isInitialized) bubble.detach()
        if (::speaker.isInitialized) speaker.shutdown()
        if (::handsFree.isInitialized) handsFree.shutdown()
        if (::stt.isInitialized) stt.close()
        if (::contactNames.isInitialized) contactNames.close()
        live?.abandon()
        standby?.abandon()
        chime?.release()
        if (::worker.isInitialized) worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val TAG = "Updraft"
        private const val CHANNEL = "listening"
        private const val NOTIFICATION_ID = 1
        private const val STOPPED = "Stopped."
        /** Longest speech worth treating as a command. */
        private const val MAX_SPEECH_MS = 10_000
        /** How long an instant command waits for Live's (better) transcript of its free-text words. */
        private const val LIVE_TRANSCRIPT_WAIT_MS = 600L
        @Volatile var instance: UpdraftService? = null
            private set
    }
}
