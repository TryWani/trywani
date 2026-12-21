package ai.updraft.app.agent

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone

/**
 * Finds a contact by spoken name ("Amit", "mom", "Amit Rai"), so "text Amit ..." can open the
 * right composer straight away. Returns null whenever it isn't sure; the agent then does it in
 * the UI, where the user can see who is picked.
 */
object Contacts {

    /** [sure] is false for fuzzy (misheard) matches: good enough to prefill, not to dial unasked. */
    data class Contact(val name: String, val phone: String?, val email: String?, val sure: Boolean)

    /** Null without READ_CONTACTS, or when no single contact clearly matches. */
    fun find(context: Context, spoken: String): Contact? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val cr = context.contentResolver
        val ids = ArrayList<Long>()
        val names = ArrayList<String>()
        cr.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                ids += c.getLong(0)
                names += c.getString(1) ?: ""
            }
        }
        val (i, score) = best(spoken, names) ?: return null
        val id = ids[i].toString()
        return Contact(
            names[i],
            pick(cr, Phone.CONTENT_URI, Phone.CONTACT_ID, Phone.NUMBER, Phone.IS_SUPER_PRIMARY, Phone.TYPE, Phone.TYPE_MOBILE, id),
            pick(cr, Email.CONTENT_URI, Email.CONTACT_ID, Email.ADDRESS, Email.IS_SUPER_PRIMARY, null, 0, id),
            sure = score >= SURE,
        )
    }

    /** The default entry if the user set one, else a mobile number, else the first. */
    private fun pick(
        cr: ContentResolver, uri: android.net.Uri, idCol: String, valueCol: String,
        primaryCol: String, typeCol: String?, preferredType: Int, id: String,
    ): String? {
        var first: String? = null
        var preferred: String? = null
        cr.query(uri, listOfNotNull(valueCol, primaryCol, typeCol).toTypedArray(), "$idCol = ?", arrayOf(id), null)?.use { c ->
            while (c.moveToNext()) {
                val v = c.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                if (c.getInt(1) != 0) return v
                if (first == null) first = v
                if (preferred == null && typeCol != null && c.getInt(2) == preferredType) preferred = v
            }
        }
        return preferred ?: first
    }

    private const val SURE = 90

    /** Spoken family words, since contacts are saved as "Mom", "Mummy", "Maa"... */
    private val FAMILY = listOf(
        setOf("mom", "mum", "mummy", "mommy", "mother", "maa", "ma", "amma", "mama"),
        setOf("dad", "daddy", "papa", "pappa", "father", "pa", "baba", "abba"),
    )

    /**
     * Index and score of the one name in [names] that best matches [spoken], or null when nothing
     * matches or two contacts tie (never guess between "Amit Rai" and "Amit Shah").
     * Scores: exact 100, first words exact 90, word prefixes ("Amit R") 70, small typos 50.
     */
    fun best(spoken: String, names: List<String>): Pair<Int, Int>? {
        val q = words(spoken)
        if (q.isEmpty()) return null
        val family = if (q.size == 1) FAMILY.firstOrNull { q[0] in it }.orEmpty() - q[0] else emptySet()
        val scored = names.mapIndexed { i, name ->
            val n = words(name)
            // Aliases only count as (near-)exact matches: "mom" must not drift to "Mark".
            val alias = family.maxOfOrNull { a -> score(listOf(a), n).takeIf { it >= SURE }?.minus(1) ?: 0 } ?: 0
            i to maxOf(score(q, n), alias)
        }.filter { it.second > 0 }
        val top = scored.maxOfOrNull { it.second } ?: return null
        return scored.filter { it.second == top }.singleOrNull()
    }

    private fun score(q: List<String>, n: List<String>): Int = when {
        n.isEmpty() || q.size > n.size -> 0
        q == n -> 100
        q.indices.all { q[it] == n[it] } -> 90
        q[0].length >= 2 && inOrder(q, n) { a, b -> b.startsWith(a) } -> 70
        q.all { it.length >= 4 } && inOrder(q, n) { a, b -> editDistance(a, b) <= if (a.length >= 7) 2 else 1 } -> 50
        else -> 0
    }

    /** Every word of [q] matches a later word of [n] than the one before it. */
    private fun inOrder(q: List<String>, n: List<String>, match: (String, String) -> Boolean): Boolean {
        var j = 0
        for (w in q) {
            while (j < n.size && !match(w, n[j])) j++
            if (j++ >= n.size) return false
        }
        return true
    }

    private fun words(s: String) = s.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotEmpty() }

    fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }
}
