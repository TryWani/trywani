package ai.updraft.app.agent

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Browser
import android.provider.CalendarContract
import android.provider.Settings
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.view.accessibility.AccessibilityWindowInfo
import ai.updraft.app.agent.FastPath.Plan
import java.util.Calendar
import java.util.Locale

/**
 * Carries out a [FastPath.Plan] straight through Android APIs and intents: no screen reading,
 * no model. Each step takes milliseconds (plus however long the target app takes to appear).
 */
class Instant(
    private val service: AccessibilityService,
    private val executor: Executor,
    private val confirm: ((String) -> Boolean)? = null,
) {

    /**
     * Runs [plan]. With [waitUntilShown], waits until the launched screen is in front, so an
     * agent that carries on next reads the right screen.
     */
    fun run(plan: Plan, waitUntilShown: Boolean): ActionResult = try {
        when (plan) {
            is Plan.OpenApp -> executor.openApp(plan.app, waitUntilShown)
            is Plan.NewTab -> newTab(plan.url, waitUntilShown)
            is Plan.YouTubeSearch -> youtube(plan.query, waitUntilShown)
            is Plan.WebSearch -> firstThatWorks(
                // Some browsers (Chrome) list WEB_SEARCH but refuse it from other apps.
                { start(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, plan.query), "Searching for ${plan.query}", waitUntilShown, throwIfMissing = true) },
                { start(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(plan.query))), "Searching for ${plan.query}", waitUntilShown) },
            )
            is Plan.Torch -> torch(plan.on)
            is Plan.Volume -> volume(plan.change)
            is Plan.Brightness -> brightness(plan)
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
            is Plan.Call -> call(plan.who)
            is Plan.Sms -> sms(plan.who, plan.body, waitUntilShown)
            is Plan.WhatsApp -> whatsapp(plan.who, plan.body, waitUntilShown)
            is Plan.Email -> email(plan, waitUntilShown)
            is Plan.Navigate -> navigate(plan.place, waitUntilShown)
            is Plan.MapSearch -> start(
                Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(plan.query))),
                "Showing ${plan.query} on the map", waitUntilShown,
            )
            is Plan.Spotify -> spotify(plan.query, waitUntilShown)
            is Plan.StoreSearch -> firstThatWorks(
                { start(Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=" + Uri.encode(plan.query) + "&c=apps")), "Searching the Play Store for ${plan.query}", waitUntilShown, throwIfMissing = true) },
                // No store app (or it refuses): the web store shows the same results.
                { start(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?c=apps&q=" + Uri.encode(plan.query))), "Searching the Play Store for ${plan.query}", waitUntilShown) },
            )
            is Plan.Event -> event(plan, waitUntilShown)
            is Plan.SettingsPage -> settings(plan.page, waitUntilShown)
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

    // ---- people: a failed lookup returns fail, and the agent does it in the UI instead ----

    /** (display name, number) for a spoken name or number; null if no single contact matches. */
    private fun phoneOf(who: String): Triple<String, String, Boolean>? {
        if (who.any { it.isDigit() }) return Triple(who, who, true)
        val c = Contacts.find(service, who) ?: return null
        return Triple(c.name, c.phone ?: return null, c.sure)
    }

    private fun granted(permission: String) = service.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun call(who: String): ActionResult {
        val (name, number, sure) = phoneOf(who) ?: return ActionResult.fail("no single contact matches \"$who\"")
        // Only place a call directly when the contact match is sure and the user confirmed it.
        val ask = confirm
        val direct = sure && granted(Manifest.permission.CALL_PHONE) && ask != null
        if (direct && !ask("Call $name ($number)?")) {
            return ActionResult.fail("Cancelled: you didn't allow calling $name.")
        }
        val intent = Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
        return start(intent, if (direct) "Calling $name" else "Dialing $name, tap call", false)
    }

    private fun sms(who: String, body: String, wait: Boolean): ActionResult {
        val (name, number) = phoneOf(who) ?: return ActionResult.fail("no single contact matches \"$who\"")
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).putExtra("sms_body", body)
        return start(intent, "Message to $name ready", wait)
    }

    private fun whatsapp(who: String, body: String, wait: Boolean): ActionResult {
        val pkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull(::installed)
            ?: return ActionResult.fail("WhatsApp isn't installed")
        val (name, number) = phoneOf(who) ?: return ActionResult.fail("no single contact matches \"$who\"")
        val digits = international(number) ?: return ActionResult.fail("can't tell the country code of $number")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits?text=" + Uri.encode(body))).setPackage(pkg)
        return start(intent, "WhatsApp message to $name ready", wait, pkg)
    }

    /** wa.me wants the full international number, digits only; local numbers get the phone's country. */
    private fun international(number: String): String? {
        val n = number.filter { it.isDigit() || it == '+' }
        if (n.startsWith("+")) return n.drop(1)
        if (n.startsWith("00")) return n.drop(2)
        val tm = service.getSystemService(TelephonyManager::class.java)
        val country = listOf(tm?.networkCountryIso, tm?.simCountryIso, Locale.getDefault().country)
            .firstOrNull { !it.isNullOrBlank() }?.uppercase() ?: return null
        return PhoneNumberUtils.formatNumberToE164(n, country)?.drop(1)
    }

    private fun email(plan: Plan.Email, wait: Boolean): ActionResult {
        val to = if ('@' in plan.who) plan.who else Contacts.find(service, plan.who)?.email
            ?: return ActionResult.fail("no email address for \"${plan.who}\"")
        val query = listOfNotNull(
            plan.subject?.let { "subject=" + Uri.encode(it) },
            plan.body?.let { "body=" + Uri.encode(it) },
        ).joinToString("&")
        val uri = Uri.parse("mailto:" + Uri.encode(to, "@") + if (query.isEmpty()) "" else "?$query")
        return start(Intent(Intent.ACTION_SENDTO, uri), "Email to $to ready", wait)
    }

    // ---- places, music, calendar, settings ----

    private fun navigate(place: String, wait: Boolean): ActionResult {
        val maps = "com.google.android.apps.maps"
        val intent = if (installed(maps)) {
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(place))).setPackage(maps)
        } else {
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place)))
        }
        return start(intent, "Directions to $place", wait, if (installed(maps)) maps else null)
    }

    private fun spotify(query: String, wait: Boolean): ActionResult {
        val pkg = "com.spotify.music"
        if (!installed(pkg)) return youtube(query, wait)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(query))).setPackage(pkg)
        return start(intent, "Searching Spotify for $query", wait, pkg)
    }

    private fun event(plan: Plan.Event, wait: Boolean): ActionResult {
        val begin = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, FastPath.daysAhead(plan.day, get(Calendar.DAY_OF_WEEK)))
            set(Calendar.HOUR_OF_DAY, plan.hour)
            set(Calendar.MINUTE, plan.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, plan.title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, begin + 60 * 60 * 1000)
        return start(intent, "New event \"${plan.title}\" ${plan.day} at ${clock(plan.hour, plan.minute)}", wait)
    }

    /** Opens the page only. Never says the setting changed: "turn on X" is the agent's job. */
    private fun settings(page: String, wait: Boolean): ActionResult {
        val (action, label) = when (page) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS to "Wi-Fi"
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS to "Bluetooth"
            "display" -> Settings.ACTION_DISPLAY_SETTINGS to "Display"
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY to "Battery"
            "sound" -> Settings.ACTION_SOUND_SETTINGS to "Sound"
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS to "Location"
            "notification" -> "android.settings.NOTIFICATION_SETTINGS" to "Notification"
            "app" -> Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS to "App"
            else -> return ActionResult.fail("unknown settings page $page")
        }
        val r = start(Intent(action), "Opened $label settings", wait)
        // Some phones have no battery usage page; battery saver is the next best.
        if (!r.ok && page == "battery") return start(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS), "Opened Battery settings", wait)
        return r
    }

    private fun installed(pkg: String) = service.packageManager.getLaunchIntentForPackage(pkg) != null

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

    /**
     * Sets screen brightness. With "Modify system settings" allowed, straight through Settings
     * (invisible, instant). Otherwise through the brightness slider in Quick Settings, which
     * any accessibility service can move: ~0.5 s instead of a 6-step walk through Settings.
     */
    private fun brightness(plan: Plan.Brightness): ActionResult {
        val said = when (plan.percent) {
            100 -> "Brightness at max"
            0 -> "Brightness at minimum"
            null -> if (plan.up) "Brighter" else "Dimmer"
            else -> "Brightness at ${plan.percent}%"
        }
        if (Settings.System.canWrite(service)) {
            val cr = service.contentResolver
            val now = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            val target = plan.percent?.let { it * 255 / 100 } ?: (now + if (plan.up) 64 else -64)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target.coerceIn(1, 255))
            return ActionResult.ok(said)
        }
        if (!service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)) return ActionResult.fail("Quick Settings didn't open")
        try {
            val started = System.currentTimeMillis()
            var askedAgain = false
            while (System.currentTimeMillis() - started < 3000) {
                Thread.sleep(120)
                val slider = brightnessSlider()
                if (slider == null) {
                    // The first swipe may only open notifications; a second one shows the slider.
                    if (!askedAgain && System.currentTimeMillis() - started > 900) {
                        askedAgain = true
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                    }
                    continue
                }
                val r = slider.rangeInfo ?: continue
                val span = r.max - r.min
                val value = plan.percent?.let { r.min + span * it / 100f }
                    ?: (r.current + span * (if (plan.up) 0.25f else -0.25f)).coerceIn(r.min, r.max)
                val args = android.os.Bundle().apply {
                    putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
                }
                val ok = slider.performAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
                return if (ok) ActionResult.ok(said) else ActionResult.fail("the brightness slider didn't move")
            }
            return ActionResult.fail("no brightness slider in Quick Settings")
        } finally {
            Thread.sleep(150)
            if (android.os.Build.VERSION.SDK_INT >= 31) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            else service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    private fun brightnessSlider(): android.view.accessibility.AccessibilityNodeInfo? {
        for (w in service.windows) {
            val root = w.root ?: continue
            val queue = ArrayDeque(listOf(root))
            while (queue.isNotEmpty()) {
                val n = queue.removeFirst()
                if (n.rangeInfo != null) {
                    val words = "${n.contentDescription ?: ""} ${n.text ?: ""} ${n.viewIdResourceName ?: ""}".lowercase()
                    if ("bright" in words || "slider" in words && n.packageName == "com.android.systemui") return n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::addLast)
            }
        }
        return null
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

    /** The first way that starts; a missing app or a refused intent moves on to the next way. */
    private fun firstThatWorks(vararg ways: () -> ActionResult): ActionResult {
        var last = ActionResult.fail("No app on this phone can do that")
        for (way in ways) {
            last = try { way() } catch (e: ActivityNotFoundException) { continue } catch (e: SecurityException) { continue }
            if (last.ok) return last
        }
        return last
    }

    private fun start(
        intent: Intent,
        said: String,
        wait: Boolean,
        pkg: String? = null,
        throwIfMissing: Boolean = false,
    ): ActionResult {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        avoidChooser(intent)
        try {
            service.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            if (throwIfMissing) throw e
            return ActionResult.fail("No app on this phone can do that")
        }
        if (wait) waitForChange(pkg)
        return ActionResult.ok(said)
    }

    /**
     * With no default app set (common on new phones), Android shows "Complete action using…"
     * and the task stalls on a picker the user never asked for. Pick the app ourselves: a
     * well-known handler if installed, else the first one. The user's own default always wins.
     */
    private fun avoidChooser(intent: Intent) {
        if (intent.`package` != null || intent.component != null) return
        val pm = service.packageManager
        val default = pm.resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        if (default != null && default.activityInfo.packageName != "android") return // real default
        val apps = pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }.distinct()
        if (apps.size < 2) return
        val pick = PREFERRED.firstOrNull { it in apps } ?: return
        intent.setPackage(pick)
        android.util.Log.i("Updraft", "no default app for ${intent.action} ${intent.data?.scheme ?: ""}: using $pick (of ${apps.size})")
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

    private companion object {
        /** Handlers people expect for maps, the web and search, in order. */
        val PREFERRED = listOf(
            "com.google.android.apps.maps", "com.android.chrome", "com.google.android.googlequicksearchbox",
            "org.mozilla.firefox", "com.sec.android.app.sbrowser", "com.microsoft.emmx", "com.brave.browser",
        )
    }
}
