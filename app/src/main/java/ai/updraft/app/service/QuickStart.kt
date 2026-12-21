package ai.updraft.app.service

import android.accessibilityservice.AccessibilityService
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import ai.updraft.app.R

/**
 * Ways to start talking besides "Hey Updraft": a Quick Settings tile, a home-screen widget and
 * the notification. They all end up here. Works only while the accessibility service is on;
 * otherwise we take the user to the switch.
 */
object QuickStart {
    const val ACTION_TALK = "ai.updraft.app.TALK"
    const val ACTION_MUTE = "ai.updraft.app.MUTE"
    const val ACTION_UNMUTE = "ai.updraft.app.UNMUTE"

    fun talk(context: Context) {
        val service = UpdraftService.instance
        if (service == null) {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        Handler(Looper.getMainLooper()).post {
            // From the tile: get the shade out of the way first, so the island is visible.
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            service.talkNow()
        }
    }

    /** An explicit broadcast to our own (non-exported) receiver. */
    fun pending(context: Context, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            context, action.hashCode(),
            Intent(action).setClass(context, QuickReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/** Widget taps and notification buttons. */
class QuickReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            QuickStart.ACTION_TALK -> QuickStart.talk(context)
            QuickStart.ACTION_MUTE -> UpdraftService.instance?.setMicMuted(true)
            QuickStart.ACTION_UNMUTE -> UpdraftService.instance?.setMicMuted(false)
        }
    }
}

/** Quick Settings tile: tap to talk. Shows "Muted" when the mic is off. */
class TalkTile : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        val service = UpdraftService.instance
        tile.state = if (service == null) Tile.STATE_UNAVAILABLE else Tile.STATE_INACTIVE
        tile.subtitle = when {
            service == null -> "Turn on in Accessibility"
            service.micMuted -> "Mic off · tap to talk"
            else -> "Tap to talk"
        }
        tile.updateTile()
    }

    override fun onClick() {
        if (UpdraftService.instance == null) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            return
        }
        QuickStart.talk(this)
    }

    companion object {
        fun refresh(context: Context) = runCatching {
            requestListeningState(context, ComponentName(context, TalkTile::class.java))
        }
    }
}

/** Home-screen widget: one big "talk" button. */
class TalkWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_talk).apply {
            setOnClickPendingIntent(R.id.widget_root, QuickStart.pending(context, QuickStart.ACTION_TALK))
        }
        manager.updateAppWidget(ids, views)
    }
}
