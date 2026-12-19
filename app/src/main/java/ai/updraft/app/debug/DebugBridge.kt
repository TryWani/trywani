package ai.updraft.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.util.Log
import ai.updraft.app.Prefs
import ai.updraft.app.service.UpdraftService
import java.io.File

/**
 * Debug builds only: drive Updraft from a computer over adb.
 *
 *   adb shell am broadcast -a ai.updraft.CMD -p ai.updraft.app --es cmd "read"
 *   adb shell am broadcast -a ai.updraft.ASK -p ai.updraft.app --es goal "turn on dark mode"
 *   adb shell am broadcast -a ai.updraft.ALLOW -p ai.updraft.app      (or DENY)
 *   adb shell run-as ai.updraft.app cat files/last_result.txt
 *
 * Release builds never register this receiver.
 */
class DebugBridge private constructor(private val service: UpdraftService) : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_STOP -> { service.stop(); write("stopped"); return }
            ACTION_RESUME -> { service.resume(); write("resumed"); return }
            ACTION_ALLOW -> { service.debugAnswer(true); return }
            ACTION_DENY -> { service.debugAnswer(false); return }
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

        fun registerIfDebuggable(service: UpdraftService): DebugBridge? {
            val debuggable = service.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            if (!debuggable) return null
            val bridge = DebugBridge(service)
            val filter = IntentFilter().apply {
                listOf(ACTION_CMD, ACTION_STOP, ACTION_RESUME, ACTION_ASK, ACTION_ALLOW, ACTION_DENY, ACTION_SETKEY, ACTION_VOICE).forEach(::addAction)
            }
            service.registerReceiver(bridge, filter, Context.RECEIVER_EXPORTED)
            return bridge
        }
    }
}
