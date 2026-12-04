package eu.kanade.tachiyomi.novelextension.en.lnori

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Turns a series' volumes and their [LnoriBook] parts into chapter names, URLs and numbers. */
object LnoriChapters {

    class Volume(val name: String, val path: String)

    class Chapter(val url: String, val name: String, val number: Float)

    // "Volume 3", "Volume 3: Subtitle", and the site's spelling of half volumes, "Volume 6: .5".
    private val volumeNameRegex = Regex("""^Volume\s+(\d+(?:\.\d+)?)(?::\s*(\.\d+)\s*$)?""", RegexOption.IGNORE_CASE)
    private val numberedTitleRegex = Regex("""^(\d+)\s*[:.]?\s+(.+)$""")

    // Part i of a volume is numbered base + i * PART_STEP, which stays below base + VOLUME_SPAN, so
    // the parts of volume 6 never reach volume 6.5.
    private const val PART_STEP = 0.001f
    private const val MAX_PARTS = 490
    private const val VOLUME_SPAN = 0.5f

    fun volumeNumber(name: String): Float? = volumeNameRegex.find(name)?.let { match ->
        (match.groupValues[1] + match.groupValues[2]).toFloat()
    }

    /**
     * Base chapter number per volume, in series order. The volume number from its name when those
     * strictly increase (so 6.5 sits between 6 and 7), otherwise the 1-based position, since some
     * series repeat numbers across sub-series or have unnumbered side volumes.
     */
    fun volumeBases(volumes: List<Volume>): List<Float> {
        val numbers = volumes.map { volumeNumber(it.name) }
        val increasing = numbers.all { it != null } && numbers.zipWithNext().all { (a, b) -> b!! > a!! }
        return if (increasing) numbers.map { it!! } else volumes.indices.map { it + 1f }
    }

    fun volumeLabel(name: String): String = volumeNumber(name)?.let { "Vol. ${formatNumber(it)}" } ?: name

    /** Chapters of one volume, in reading order. */
    fun chapters(volume: Volume, base: Float, book: LnoriBook): List<Chapter> {
        val label = volumeLabel(volume.name)
        if (book.parts.size <= 1) return listOf(Chapter(volume.path, label, base))

        // Some volumes repeat a TOC title (Vol. 14 has three "Interlude"s). The app names download
        // folders after the chapter name, so repeats get a counter to keep every name unique.
        val seen = mutableMapOf<String, Int>()
        return book.parts.take(MAX_PARTS).mapIndexed { index, part ->
            val title = partTitle(part.title)
            val count = seen.merge(title, 1, Int::plus)!!
            Chapter(
                url = part.anchor?.let { "${volume.path}#$it" } ?: volume.path,
                name = if (count == 1) "$label - $title" else "$label - $title ($count)",
                number = base + index * PART_STEP,
            )
        }
    }

    /** The series' volumes in order: only its own `/book/` links, never author or genre pages. */
    fun volumes(parts: List<PartDto>): List<Volume> = parts.mapNotNull { part ->
        val path = part.url.toHttpUrlOrNull()?.encodedPath ?: part.url.substringBefore('#')
        Volume(part.name, path).takeIf { path.startsWith("/book/") }
    }

    /** Whether [number] was produced by [chapters] for a volume with this [base]. */
    fun isPartOf(number: Float, base: Float): Boolean = number >= base && number < base + VOLUME_SPAN

    private fun partTitle(title: String): String = numberedTitleRegex.matchEntire(title)
        ?.let { "Chapter ${it.groupValues[1]}: ${it.groupValues[2]}" }
        ?: title

    private fun formatNumber(number: Float): String = if (number % 1f == 0f) number.toInt().toString() else number.toString()
}
