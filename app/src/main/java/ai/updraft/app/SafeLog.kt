package ai.updraft.app

import android.util.Log

/**
 * Debug-only logging for content that may hold user requests, transcripts, model replies or
 * screen text. Enabled from FLAG_DEBUGGABLE so release builds never write user data to logcat.
 */
object SafeLog {
    @Volatile var enabled = false

    fun d(tag: String, msg: String) {
        if (enabled) Log.d(tag, msg)
    }

    fun i(tag: String, msg: String) {
        if (enabled) Log.i(tag, msg)
    }
}
