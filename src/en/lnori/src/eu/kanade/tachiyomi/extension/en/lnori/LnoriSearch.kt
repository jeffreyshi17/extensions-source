package eu.kanade.tachiyomi.novelextension.en.lnori

/**
 * Client-side search over the cached /library cards. Every query word has to appear, in any order,
 * ignoring case and punctuation. Matches in the title, author or tags rank above matches that only
 * hit the description.
 */
object LnoriSearch {

    private val separatorRegex = Regex("""[^\p{L}\p{N}]+""")
    private val apostropheRegex = Regex("""['’]""")

    fun <T> filter(query: String, items: List<T>, fields: (T) -> Fields): List<T> {
        val words = normalize(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return items

        return items
            .mapNotNull { item ->
                val f = fields(item)
                val primary = normalize(listOf(f.title, f.author, f.tags.joinToString(" ")).joinToString(" "))
                when {
                    words.all { it in primary } -> item to 0
                    words.all { it in primary || it in normalize(f.description) } -> item to 1
                    else -> null
                }
            }
            .sortedBy { it.second }
            .map { it.first }
    }

    class Fields(val title: String, val author: String, val tags: List<String>, val description: String)

    private fun normalize(text: String): String = text.lowercase()
        .replace(apostropheRegex, "")
        .replace(separatorRegex, " ")
        .trim()
}
