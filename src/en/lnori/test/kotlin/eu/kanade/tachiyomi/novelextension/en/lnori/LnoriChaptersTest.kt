package eu.kanade.tachiyomi.novelextension.en.lnori

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LnoriChaptersTest {

    private val book = LnoriBook.parse(bookDocument())

    // Volume names as the Oregairu series page lists them in its JSON-LD hasPart.
    private val oregairuNames = listOf(
        "Volume 1", "Volume 2", "Volume 3", "Volume 4", "Volume 5", "Volume 6", "Volume 6: .5",
        "Volume 7", "Volume 7: .5", "Volume 8", "Volume 9", "Volume 10", "Volume 10: .5",
        "Volume 11", "Volume 12", "Volume 13", "Volume 14", "Volume 14: .5",
    )

    private fun volumes(names: List<String>) = names.mapIndexed { i, name -> LnoriChapters.Volume(name, "/book/$i/test-$i") }

    @Test
    fun `volume numbers come from names, including half volumes`() {
        assertEquals(6.5f, LnoriChapters.volumeNumber("Volume 6: .5"))
        assertEquals(1f, LnoriChapters.volumeNumber("Volume 1: Lily of the Garden"))
        assertEquals(12f, LnoriChapters.volumeNumber("Volume 12"))
        assertNull(LnoriChapters.volumeNumber("Durarara!! Side Stories?!"))
        assertEquals("Vol. 6.5", LnoriChapters.volumeLabel("Volume 6: .5"))
        assertEquals("Vol. 14", LnoriChapters.volumeLabel("Volume 14"))
    }

    @Test
    fun `half volumes keep series order`() {
        val bases = LnoriChapters.volumeBases(volumes(oregairuNames))

        assertEquals(
            listOf(1f, 2f, 3f, 4f, 5f, 6f, 6.5f, 7f, 7.5f, 8f, 9f, 10f, 10.5f, 11f, 12f, 13f, 14f, 14.5f),
            bases,
        )
    }

    @Test
    fun `repeated or missing volume numbers fall back to series position`() {
        val names = listOf("Volume 1", "Volume 2", "Volume 1", "Durarara!! Side Stories?!", "Volume 2")

        assertEquals(listOf(1f, 2f, 3f, 4f, 5f), LnoriChapters.volumeBases(volumes(names)))
    }

    @Test
    fun `chapter names and URLs`() {
        val volume = LnoriChapters.Volume("Volume 6: .5", "/book/12957/test-vol-6-5")
        val chapters = LnoriChapters.chapters(volume, 6.5f, book)

        assertEquals(
            listOf(
                "Vol. 6.5 - Front Matter",
                "Vol. 6.5 - Chapter 1: The first test chapter.",
                "Vol. 6.5 - Chapter 2: The second test chapter.",
                "Vol. 6.5 - Interlude",
                "Vol. 6.5 - Afterword",
                "Vol. 6.5 - Translation Notes",
            ),
            chapters.map { it.name },
        )
        assertEquals(
            listOf(
                "/book/12957/test-vol-6-5",
                "/book/12957/test-vol-6-5#page06",
                "/book/12957/test-vol-6-5#page08",
                "/book/12957/test-vol-6-5#page09",
                "/book/12957/test-vol-6-5#page10",
                "/book/12957/test-vol-6-5#page11",
            ),
            chapters.map { it.url },
        )
    }

    @Test
    fun `chapter numbers increase across the whole series`() {
        val volumes = volumes(oregairuNames)
        val bases = LnoriChapters.volumeBases(volumes)
        val numbers = volumes.zip(bases).flatMap { (volume, base) ->
            LnoriChapters.chapters(volume, base, book).map { it.number }
        }

        assertEquals(oregairuNames.size * book.parts.size, numbers.size)
        assertTrue(numbers.zipWithNext().all { (a, b) -> b > a })
        // Vol. 6.5 sits between Vol. 6 and Vol. 7.
        val vol65 = LnoriChapters.chapters(volumes[6], 6.5f, book).map { it.number }
        assertTrue(vol65.all { it > 6.4f && it < 7f })
        assertTrue(vol65.all { LnoriChapters.isPartOf(it, 6.5f) })
        assertTrue(vol65.none { LnoriChapters.isPartOf(it, 6f) })
    }

    @Test
    fun `a single-part volume keeps the bare volume URL and name`() {
        val single = LnoriBook(listOf(book.parts[0]))
        val chapters = LnoriChapters.chapters(LnoriChapters.Volume("Volume 3", "/book/3/x"), 3f, single)

        assertEquals(1, chapters.size)
        assertEquals("/book/3/x", chapters[0].url)
        assertEquals("Vol. 3", chapters[0].name)
        assertEquals(3f, chapters[0].number)
    }

    @Test
    fun `repeated TOC titles get a counter so chapter names stay unique`() {
        val parts = listOf("Front Matter", "Interlude", "1 A test chapter.", "Interlude", "Interlude").mapIndexed { i, title ->
            LnoriBook.Part(if (i == 0) null else "page0$i", title, "", listOf("page0$i"))
        }
        val names = LnoriChapters.chapters(LnoriChapters.Volume("Volume 14", "/book/14/x"), 14f, LnoriBook(parts)).map { it.name }

        assertEquals(
            listOf(
                "Vol. 14 - Front Matter",
                "Vol. 14 - Interlude",
                "Vol. 14 - Chapter 1: A test chapter.",
                "Vol. 14 - Interlude (2)",
                "Vol. 14 - Interlude (3)",
            ),
            names,
        )
    }

    @Test
    fun `names stored by the previous version get counters and fixed names stay as they are`() {
        val stored = listOf("Vol. 14 - Interlude", "Vol. 14 - Chapter 5: A test chapter.", "Vol. 14 - Interlude", "Vol. 14 - Interlude")
        val fixed = LnoriChapters.uniqueNames(stored)

        assertEquals(
            listOf("Vol. 14 - Interlude", "Vol. 14 - Chapter 5: A test chapter.", "Vol. 14 - Interlude (2)", "Vol. 14 - Interlude (3)"),
            fixed,
        )
        assertEquals(fixed, LnoriChapters.uniqueNames(fixed))
    }
}
