package ai.updraft.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.util.Log
import java.util.concurrent.Executors

/**
 * Contact names as hints for the on-device speech model, so "call Amit Rai" comes out as
 * "Amit Rai" and not "a mitre eye". Names stay on the phone. Needs READ_CONTACTS; without it
 * this is simply empty. Reads happen in the background and are cached.
 */
class ContactNames(private val context: Context) {

    @Volatile private var cached: List<String> = emptyList()
    @Volatile private var readAt = 0L
    @Volatile private var reading = false
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "updraft-contacts") }

    val allowed: Boolean
        get() = context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** The cached names right away; refreshes in the background when stale. */
    fun names(): List<String> {
        if (!allowed) { cached = emptyList(); return cached }
        if (!reading && (readAt == 0L || SystemClock.elapsedRealtime() - readAt > REFRESH_MS)) refresh()
        return cached
    }

    fun refresh() {
        if (!allowed || reading) return
        reading = true
        io.execute {
            try {
                cached = read()
                readAt = SystemClock.elapsedRealtime()
                Log.i(TAG, "contacts: ${cached.size} names as speech hints")
            } catch (e: Exception) {
                Log.w(TAG, "contacts: ${e.message}")
            } finally {
                reading = false
            }
        }
    }

    /** Favourites first, then everyone with a phone number, A to Z. */
    private fun read(): List<String> {
        val out = LinkedHashSet<String>()
        context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY, ContactsContract.Contacts.STARRED),
            "${ContactsContract.Contacts.HAS_PHONE_NUMBER} = 1",
            null,
            "${ContactsContract.Contacts.STARRED} DESC, ${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
        )?.use { c ->
            while (c.moveToNext() && out.size < MAX) {
                val name = c.getString(0)?.trim().orEmpty()
                // Skip numbers, emails and emoji-only entries: nothing to hear there.
                if (name.length < 2 || name.any { it == '@' } || name.count { it.isDigit() } > 2) continue
                if (name.none { it.isLetter() }) continue
                out += name.take(40)
            }
        }
        return out.toList()
    }

    fun close() = io.shutdown()

    private companion object {
        const val TAG = "Updraft"
        const val MAX = 150
        const val REFRESH_MS = 10 * 60 * 1000L
    }
}
