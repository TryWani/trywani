package ai.updraft.app.debug

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import ai.updraft.app.ActivityLog
import ai.updraft.app.Prefs
import ai.updraft.app.service.UpdraftService
import java.io.File

/**
 * Debug builds only: drive Wani from a computer over adb.
 *
 *   adb shell am broadcast -a ai.updraft.CMD -p ai.updraft.app --es cmd "read"
 *   adb shell am broadcast -a ai.updraft.ASK -p ai.updraft.app --es goal "turn on dark mode"
 *   adb shell am broadcast -a ai.updraft.ALLOW -p ai.updraft.app      (or DENY)
 *   adb shell am broadcast -a ai.updraft.LOG -p ai.updraft.app        (last 20 tasks, newest first)
 *   adb shell run-as ai.updraft.app cat files/last_result.txt
 *
 * Release builds never register this receiver.
 */
class DebugBridge private constructor(private val service: UpdraftService) : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_STOP -> { service.stop("adb"); write("stopped"); return }
            ACTION_RESUME -> { service.resume(); write("resumed"); return }
            ACTION_ALLOW -> { service.debugAnswer(true); return }
            // Same paths as the notification buttons / tile / widget (their receiver isn't exported).
            ACTION_MUTE -> { service.setMicMuted(true); write("muted"); return }
            ACTION_UNMUTE -> { service.setMicMuted(false); write("unmuted"); return }
            ACTION_TALK -> { service.talkNow(); write("talk"); return }
            ACTION_LIVE -> { Prefs(service).liveVoice = intent.getBooleanExtra("on", true); write("live ${Prefs(service).liveVoice}"); return }
            ACTION_DENY -> { service.debugAnswer(false); return }
            ACTION_LOG -> { write(ActivityLog(service).recent(20).joinToString("\n") { it.toJson() }.ifEmpty { "(no activity yet)" }); return }
            ACTION_SETKEY -> {
                // Never log the key.
                Prefs(service).geminiKey = intent.getStringExtra("key").orEmpty()
                intent.getStringExtra("model")?.let { Prefs(service).geminiModel = it }
                write("key saved (${Prefs(service).geminiModel})")
                return
            }
            ACTION_VOICE -> {
                // Plays the role of the mic: files/voice.wav (16 kHz mono WAV) → transcribe → task.
                val wav = File(service.filesDir, "voice.wav").takeIf { it.exists() }?.readBytes()
                    ?: run { write("FAIL no files/voice.wav"); return }
                write("RUNNING voice")
                service.handleVoice(wav) { r -> write((if (r.ok) "DONE " else "ENDED ") + "(${r.steps} steps) " + r.message) }
                return
            }
            ACTION_HEAR -> {
                // Plays files/hear.wav into the always-on mic loop, as if spoken near the phone
                // ("Hey Wani, open YouTube"): tests the wake word + command end to end.
                val wav = File(service.filesDir, "hear.wav").takeIf { it.exists() }?.readBytes()
                    ?: run { write("FAIL no files/hear.wav"); return }
                write(if (service.debugHear(wav)) "PLAYING hear.wav" else "FAIL hands-free is off")
                return
            }
            ACTION_ASK -> {
                val goal = intent.getStringExtra("goal") ?: return
                Log.i(UpdraftService.TAG, "ask: $goal")
                write("RUNNING $goal")
                service.runTask(goal) { r -> write((if (r.ok) "DONE " else "ENDED ") + "(${r.steps} steps) " + r.message) }
                return
            }
        }
        val cmd = intent.getStringExtra("cmd") ?: return
        Log.i(UpdraftService.TAG, "> $cmd")
        if (cmd.trim() == "shot") {
            // Saves what the vision fallback would send to files/shot.jpg.
            val pending = goAsync()
            Thread {
                val jpg = service.screenshot()
                if (jpg != null) File(service.filesDir, "shot.jpg").writeBytes(jpg)
                write(if (jpg != null) "OK shot.jpg ${jpg.size} bytes" else "FAIL no screenshot")
                pending.finish()
            }.start()
            return
        }
        val pending = goAsync()
        service.submit(cmd) { result ->
            val body = (if (result.ok) "OK " else "FAIL ") + result.message
            write(body)
            pending.finish()
        }
    }

    private fun write(body: String) {
        File(service.filesDir, "last_result.txt").writeText(body + "\n")
        // Logcat truncates long lines, so log in chunks.
        body.chunked(3000).forEach { Log.i(UpdraftService.TAG, it) }
    }

    companion object {
        const val ACTION_CMD = "ai.updraft.CMD"
        const val ACTION_STOP = "ai.updraft.STOP"
        const val ACTION_RESUME = "ai.updraft.RESUME"
        const val ACTION_ASK = "ai.updraft.ASK"
        const val ACTION_ALLOW = "ai.updraft.ALLOW"
        const val ACTION_DENY = "ai.updraft.DENY"
        const val ACTION_SETKEY = "ai.updraft.SETKEY"
        const val ACTION_VOICE = "ai.updraft.VOICE"
        const val ACTION_HEAR = "ai.updraft.HEAR"
        const val ACTION_MUTE = "ai.updraft.MUTE"
        const val ACTION_UNMUTE = "ai.updraft.UNMUTE"
        const val ACTION_TALK = "ai.updraft.TALK"
        const val ACTION_LIVE = "ai.updraft.LIVE"
        const val ACTION_LOG = "ai.updraft.LOG"

        fun registerIfDebuggable(service: UpdraftService): DebugBridge? {
            val debuggable = service.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            if (!debuggable) return null
            ai.updraft.app.llm.GeminiLive.DEBUG = true // message types only, never content
            val bridge = DebugBridge(service)
            val filter = IntentFilter().apply {
                listOf(ACTION_CMD, ACTION_STOP, ACTION_RESUME, ACTION_ASK, ACTION_ALLOW, ACTION_DENY, ACTION_SETKEY, ACTION_VOICE, ACTION_HEAR, ACTION_MUTE, ACTION_UNMUTE, ACTION_TALK, ACTION_LIVE, ACTION_LOG).forEach(::addAction)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                service.registerReceiver(bridge, filter, Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
            } else {
                service.registerReceiver(bridge, filter, Manifest.permission.DUMP, null)
            }
            return bridge
        }
    }
}
