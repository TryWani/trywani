package ai.updraft.app.agent

import android.accessibilityservice.AccessibilityService
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Browser
import android.view.accessibility.AccessibilityWindowInfo
import ai.updraft.app.agent.FastPath.Plan

/**
 * Carries out a [FastPath.Plan] straight through Android APIs and intents: no screen reading,
 * no model. Each step takes milliseconds (plus however long the target app takes to appear).
 */
class Instant(private val service: AccessibilityService, private val executor: Executor) {

    /**
     * Runs [plan]. With [waitUntilShown], waits until the launched screen is in front, so an
     * agent that carries on next reads the right screen.
     */
    fun run(plan: Plan, waitUntilShown: Boolean): ActionResult = try {
        when (plan) {
            is Plan.OpenApp -> executor.openApp(plan.app, waitUntilShown)
            is Plan.NewTab -> newTab(plan.url, waitUntilShown)
            is Plan.YouTubeSearch -> youtube(plan.query, waitUntilShown)
            is Plan.WebSearch -> start(
                Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, plan.query),
                "Searching for ${plan.query}", waitUntilShown,
            )
            is Plan.Torch -> torch(plan.on)
            is Plan.Volume -> volume(plan.change)
            is Plan.Global -> global(plan.name)
            is Plan.Timer -> start(
                Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, plan.seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
                "Timer set for ${duration(plan.seconds)}", false,
            )
            is Plan.Alarm -> start(
                Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, plan.hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, plan.minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
                "Alarm set for ${clock(plan.hour, plan.minute)}", false,
            )
            is Plan.Chain -> {
                var last = ActionResult.ok("")
                for ((i, step) in plan.steps.withIndex()) {
                    // Instant steps never read the screen, so only the last one may need to wait.
                    last = run(step, waitUntilShown = i == plan.steps.lastIndex && waitUntilShown)
                    if (!last.ok) break
                }
                last
            }
        }
    } catch (e: Exception) {
        ActionResult.fail("${e.javaClass.simpleName}: ${e.message}")
    }

    private fun newTab(url: String?, wait: Boolean): ActionResult {
        val target = url ?: "https://www.google.com"
        val chrome = "com.android.chrome"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target))
            .putExtra(Browser.EXTRA_CREATE_NEW_TAB, true)
            // A fresh app id each time, so Chrome doesn't reuse the tab it opened for us last time.
            .putExtra(Browser.EXTRA_APPLICATION_ID, "updraft.${System.nanoTime()}")
        val hasChrome = service.packageManager.getLaunchIntentForPackage(chrome) != null
        if (hasChrome) intent.setPackage(chrome)
        return start(intent, if (url == null) "Opened a new tab" else "Opened $target", wait, if (hasChrome) chrome else null)
    }

    private fun youtube(query: String, wait: Boolean): ActionResult {
        val yt = "com.google.android.youtube"
        val app = Intent(Intent.ACTION_SEARCH).setPackage(yt).putExtra("query", query)
        return try {
            start(app, "Searching YouTube for $query", wait, yt, throwIfMissing = true)
        } catch (e: ActivityNotFoundException) {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query)))
            start(web, "Searching YouTube for $query", wait)
        }
    }

    private fun torch(on: Boolean): ActionResult {
        val cm = service.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return ActionResult.fail("This phone has no flashlight")
        cm.setTorchMode(id, on)
        return ActionResult.ok(if (on) "Flashlight on" else "Flashlight off")
    }

    private fun volume(change: FastPath.VolumeChange): ActionResult {
        val am = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val s = AudioManager.STREAM_MUSIC
        val ui = AudioManager.FLAG_SHOW_UI
        when (change) {
            FastPath.VolumeChange.UP -> repeat(2) { am.adjustStreamVolume(s, AudioManager.ADJUST_RAISE, ui) }
            FastPath.VolumeChange.DOWN -> repeat(2) { am.adjustStreamVolume(s, AudioManager.ADJUST_LOWER, ui) }
            FastPath.VolumeChange.MUTE -> am.adjustStreamVolume(s, AudioManager.ADJUST_MUTE, ui)
            FastPath.VolumeChange.MAX -> am.setStreamVolume(s, am.getStreamMaxVolume(s), ui)
        }
        return ActionResult.ok(
            when (change) {
                FastPath.VolumeChange.UP -> "Volume up"
                FastPath.VolumeChange.DOWN -> "Volume down"
                FastPath.VolumeChange.MUTE -> "Muted"
                FastPath.VolumeChange.MAX -> "Volume at max"
            },
        )
    }

    private fun global(name: String): ActionResult {
        val (id, said) = when (name) {
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME to "Home"
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK to "Went back"
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS to "Recent apps"
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS to "Notifications"
            "quicksettings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS to "Quick settings"
            "screenshot" -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT to "Screenshot taken"
            "lock" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN to "Locked"
            else -> return ActionResult.fail("unknown action $name")
        }
        return if (service.performGlobalAction(id)) ActionResult.ok(said) else ActionResult.fail("$said failed")
    }

    private fun start(
        intent: Intent,
        said: String,
        wait: Boolean,
        pkg: String? = null,
        throwIfMissing: Boolean = false,
    ): ActionResult {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            service.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            if (throwIfMissing) throw e
            return ActionResult.fail("No app on this phone can do that")
        }
        if (wait) waitForChange(pkg)
        return ActionResult.ok(said)
    }

    /** Waits (up to 4s) for [pkg] - or, if unknown, any new app window - to come to the front. */
    private fun waitForChange(pkg: String?) {
        val before = frontPackage()
        val deadline = System.currentTimeMillis() + 4000
        Thread.sleep(150)
        while (System.currentTimeMillis() < deadline && !executor.stopped.get()) {
            val now = frontPackage()
            if (if (pkg != null) now == pkg else now != null && now != before) return
            Thread.sleep(50)
        }
    }

    private fun frontPackage(): String? = service.windows
        .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        ?.root?.packageName?.toString()

    private fun duration(s: Int) = when {
        s % 3600 == 0 -> "${s / 3600} hour" + if (s / 3600 == 1) "" else "s"
        s % 60 == 0 -> "${s / 60} minute" + if (s / 60 == 1) "" else "s"
        else -> "$s seconds"
    }

    private fun clock(h: Int, m: Int) = "%d:%02d %s".format(if (h % 12 == 0) 12 else h % 12, m, if (h < 12) "AM" else "PM")
}
