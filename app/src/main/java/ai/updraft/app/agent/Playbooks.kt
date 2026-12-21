package ai.updraft.app.agent

import android.content.Context
import android.util.Log

/**
 * Short, practical notes per app (where search is, how sending works, which popups show up),
 * from assets/playbooks/. The model knows apps in general; these stop it guessing on the
 * details that cost steps. Parsing and picking are pure so they can be unit-tested.
 *
 * File format (one app per file):
 *   title: WhatsApp
 *   names: whatsapp, whats app        <- the app named in a goal
 *   words: alarm, timer               <- task words that point to the app (weaker than a name)
 *   packages: com.whatsapp, com.whatsapp.w4b
 *   - note
 *   - note
 */
class Playbooks(val all: List<Playbook>) {

    data class Playbook(
        val title: String,
        val names: List<String>,
        val packages: List<String>,
        val notes: List<String>,
        val words: List<String> = emptyList(),
    ) {
        fun toPrompt(): String = "$title (${packages.firstOrNull().orEmpty()}):\n" + notes.joinToString("\n") { "- $it" }
    }

    /**
     * The playbooks for this task, best first, at most [max]: apps named in the goal (in the
     * order they're mentioned), then apps its words point to ("alarm" -> Clock), then the app
     * on screen. "Send a text on WhatsApp" is WhatsApp first, not Messages. Keeps prompts short.
     */
    fun pick(goal: String, foregroundPackage: String?, max: Int = 2): List<Playbook> {
        val text = " " + norm(goal) + " "
        fun mentioned(terms: (Playbook) -> List<String>) = all.mapNotNull { pb ->
            terms(pb).mapNotNull { n -> text.indexOf(" ${norm(n)} ").takeIf { it >= 0 } }.minOrNull()?.let { it to pb }
        }.sortedBy { it.first }.map { it.second }
        val onScreen = foregroundPackage?.let { pkg -> all.firstOrNull { pkg in it.packages } }
        return (mentioned { it.names } + mentioned { it.words } + listOfNotNull(onScreen)).distinct().take(max)
    }

    fun forPrompt(goal: String, foregroundPackage: String?): String? =
        pick(goal, foregroundPackage).takeIf { it.isNotEmpty() }?.joinToString("\n") { it.toPrompt() }

    companion object {
        private const val TAG = "Updraft"

        /** Lowercase words only, so "WhatsApp," and "whatsapp" match alike. */
        fun norm(s: String): String = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

        fun parse(title: String, text: String): Playbook? {
            var names = emptyList<String>()
            var packages = emptyList<String>()
            var words = emptyList<String>()
            val notes = ArrayList<String>()
            fun list(line: String) = line.substringAfter(':').split(',').map { it.trim() }.filter { it.isNotEmpty() }
            for (raw in text.lines()) {
                val line = raw.trim()
                when {
                    line.startsWith("title:") -> Unit
                    line.startsWith("names:") -> names = list(line)
                    line.startsWith("words:") -> words = list(line)
                    line.startsWith("packages:") -> packages = list(line)
                    line.startsWith("- ") -> notes += line.removePrefix("- ").trim()
                    // A wrapped note line continues the note above it.
                    line.isNotEmpty() && !line.startsWith("#") && notes.isNotEmpty() -> notes[notes.lastIndex] += " $line"
                }
            }
            if (notes.isEmpty() || (names.isEmpty() && packages.isEmpty())) return null
            return Playbook(title, names, packages, notes, words)
        }

        @Volatile private var loaded: Playbooks? = null

        /** Reads assets/playbooks/ once per process (~40 small files). */
        fun load(context: Context): Playbooks = loaded ?: synchronized(this) {
            loaded ?: Playbooks(
                runCatching {
                    context.assets.list("playbooks").orEmpty().sorted().mapNotNull { file ->
                        val text = context.assets.open("playbooks/$file").bufferedReader().use { it.readText() }
                        parse(titleOf(file, text), text)
                    }
                }.onFailure { Log.w(TAG, "playbooks: ${it.message}") }.getOrDefault(emptyList())
            ).also { loaded = it; Log.i(TAG, "playbooks: ${it.all.size} loaded") }
        }

        /** "title: Google Maps" line if present, else the file name ("google_maps.txt" -> "google maps"). */
        private fun titleOf(file: String, text: String): String =
            text.lines().firstOrNull { it.startsWith("title:") }?.removePrefix("title:")?.trim()
                ?: file.substringBeforeLast('.').replace('_', ' ')
    }
}
