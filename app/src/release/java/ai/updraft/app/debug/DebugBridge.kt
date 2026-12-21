package ai.updraft.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ai.updraft.app.service.UpdraftService

/** Release-build stub so debug bridge code is never packaged into release APKs. */
class DebugBridge private constructor() : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Unit

    companion object {
        fun registerIfDebuggable(service: UpdraftService): DebugBridge? = null
    }
}
