package eu.kanade.tachiyomi.novelextension.en.lnori

import org.jsoup.nodes.Document

/**
 * A book page (`/book/{id}/{slug}`) holds a whole volume as consecutive `section.chapter#pageNN`
 * blocks, with `nav#toc-list` linking to the first block of each TOC entry. One [Part] covers
 * the blocks from its TOC entry up to the next one.
 */
class LnoriBook(val parts: List<Part>) {

    /** [anchor] is null for the first part, which is served at the bare book URL. */
    class Part(val anchor: String?, val title: String, val html: String, val sectionIds: List<String>)

    private val partIndexBySectionId: Map<String, Int> = buildMap {
        parts.forEachIndexed { index, part -> part.sectionIds.forEach { put(it, index) } }
    }

    /**
     * The part for a chapter URL fragment. No fragment means the first part, which also keeps
     * chapters stored by older versions (one chapter per bare book URL) readable. A fragment that
     * is no longer a TOC entry still resolves to the part containing that section.
     */
    fun partFor(fragment: String?): Part? {
        if (fragment.isNullOrEmpty()) return parts.firstOrNull()
        return partIndexBySectionId[fragment]?.let(parts::get)
    }

    companion object {
        const val FRONT_MATTER_TITLE = "Front Matter"

        // Cover, insert, title page and cast pages are images with a caption at most.
        private const val FRONT_MATTER_MAX_WORDS = 50

        fun parse(document: Document): LnoriBook {
            val sections = document.select("article.content-body > section.chapter[id]")
            if (sections.isEmpty()) return LnoriBook(emptyList())

            sections.select("img[src]").forEach { it.attr("src", it.absUrl("src")) }

            val indexById = sections.withIndex().associate { (index, section) -> section.id() to index }
            val tocStarts = document.select("nav#toc-list a[href^=#]")
                .mapNotNull { link ->
                    val title = link.text().ifEmpty { return@mapNotNull null }
                    val index = indexById[link.attr("href").removePrefix("#")] ?: return@mapNotNull null
                    index to title
                }
                .distinctBy { it.first }
                .sortedBy { it.first }

            // Pages before the first TOC entry (usually an untitled cover) join the first part.
            val starts = tocStarts.ifEmpty { listOf(0 to FRONT_MATTER_TITLE) }
                .mapIndexed { i, (index, title) -> (if (i == 0) 0 else index) to title }

            val ranges = starts.mapIndexed { i, (start, title) ->
                val end = starts.getOrNull(i + 1)?.first ?: sections.size
                Triple(start, end, title)
            }
            val wordCounts = ranges.map { (start, end) ->
                sections.subList(start, end).sumOf { wordCount(it.text()) }
            }

            val firstText = wordCounts.indexOfFirst { it >= FRONT_MATTER_MAX_WORDS }
            val merged = if (firstText > 0) {
                listOf(Triple(0, ranges[firstText].first, FRONT_MATTER_TITLE)) + ranges.drop(firstText)
            } else {
                ranges
            }

            val parts = merged.mapIndexed { i, (start, end, title) ->
                val partSections = sections.subList(start, end)
                Part(
                    anchor = if (i == 0) null else partSections.first().id(),
                    title = title,
                    html = partSections.joinToString("\n") { it.outerHtml() },
                    sectionIds = partSections.map { it.id() },
                )
            }
            return LnoriBook(parts)
        }

        private fun wordCount(text: String) = text.split(' ').count { it.isNotBlank() }
    }
}
