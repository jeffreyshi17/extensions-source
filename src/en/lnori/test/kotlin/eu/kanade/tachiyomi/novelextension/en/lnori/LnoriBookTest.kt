package eu.kanade.tachiyomi.novelextension.en.lnori

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LnoriBookTest {

    private val book = LnoriBook.parse(bookDocument())

    @Test
    fun `each TOC entry is a part and the image-only entries before the text merge into front matter`() {
        assertEquals(
            listOf(
                "Front Matter",
                "1 The first test chapter.",
                "2: The second test chapter.",
                "Interlude",
                "Afterword",
                "Translation Notes",
            ),
            book.parts.map { it.title },
        )
        assertEquals(listOf(null, "page06", "page08", "page09", "page10", "page11"), book.parts.map { it.anchor })
    }

    @Test
    fun `a part spans its TOC section up to the next entry`() {
        assertEquals(listOf("page01", "page02", "page03", "page04", "page05"), book.parts[0].sectionIds)
        assertEquals(listOf("page06", "page07"), book.parts[1].sectionIds)

        val html = Jsoup.parse(book.parts[1].html)
        assertEquals(listOf("page06", "page07"), html.select("section.chapter").map { it.id() })
        assertTrue(html.selectFirst("#chapter001a") != null)
    }

    @Test
    fun `the untitled cover before the first TOC entry stays in the first part`() {
        assertTrue("id=\"page01\"" in book.parts[0].html)
    }

    @Test
    fun `image URLs are absolute`() {
        val sources = book.parts.flatMap { Jsoup.parse(it.html).select("img").map { img -> img.attr("src") } }
        assertTrue(sources.isNotEmpty())
        assertTrue(sources.toString(), sources.all { it.startsWith("https://") })
        assertTrue("https://lnori.com/cover/1-01.jpg" in sources)
    }

    @Test
    fun `fragments resolve to their part and the bare URL to the first part`() {
        assertSame(book.parts[0], book.partFor(null))
        assertSame(book.parts[0], book.partFor(""))
        assertSame(book.parts[2], book.partFor("page08"))
        // Not a TOC entry, but inside chapter 1.
        assertSame(book.parts[1], book.partFor("page07"))
        assertNull(book.partFor("page99"))
    }

    @Test
    fun `a book without a TOC is one part`() {
        val noToc = LnoriBook.parse(bookDocument(fixture("book.html").replace(Regex("""<nav class="toc-view".*?</nav>"""), "")))

        assertEquals(1, noToc.parts.size)
        assertEquals(11, noToc.parts[0].sectionIds.size)
    }

    @Test
    fun `no front matter merge when the first TOC entry is already text`() {
        val html = fixture("book.html").replace(Regex("""<li><a href="#page0[245]".*?</li>"""), "")
        val parts = LnoriBook.parse(bookDocument(html)).parts

        assertEquals("1 The first test chapter.", parts[0].title)
        assertEquals(listOf("page01", "page02", "page03", "page04", "page05", "page06", "page07"), parts[0].sectionIds)
        assertFalse(parts.any { it.title == LnoriBook.FRONT_MATTER_TITLE })
    }
}
