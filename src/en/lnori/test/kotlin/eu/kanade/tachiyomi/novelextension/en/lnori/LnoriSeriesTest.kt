package eu.kanade.tachiyomi.novelextension.en.lnori

import kotlinx.serialization.json.Json
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LnoriSeriesTest {

    // The app provides the shared Json instance at runtime; this mirrors its lenient settings.
    private val json = Json { ignoreUnknownKeys = true }

    private val series = json.decodeFromString<SeriesDto>(
        Jsoup.parse(fixture("series.html"), "https://lnori.com/series/1/test-series")
            .selectFirst("script[type=application/ld+json]")!!
            .data(),
    )

    @Test
    fun `volumes are only the series' book links, in series order`() {
        val volumes = LnoriChapters.volumes(series.hasPart)

        assertEquals(
            listOf("/book/1/test-series-vol-1", "/book/3/test-series-vol-1-5", "/book/2/test-series-vol-2"),
            volumes.map { it.path },
        )
        assertEquals(listOf(1f, 1.5f, 2f), LnoriChapters.volumeBases(volumes))
    }

    @Test
    fun `every chapter of the series has a book URL, and names and URLs are unique`() {
        val book = LnoriBook.parse(bookDocument())
        val volumes = LnoriChapters.volumes(series.hasPart)
        val chapters = volumes.zip(LnoriChapters.volumeBases(volumes)).flatMap { (volume, base) ->
            LnoriChapters.chapters(volume, base, book)
        }

        assertTrue(chapters.all { it.url.startsWith("/book/") && it.name.isNotBlank() })
        assertEquals(chapters.size, chapters.map { it.url }.distinct().size)
        assertEquals(chapters.size, chapters.map { it.name }.distinct().size)
    }
}
