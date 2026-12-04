package eu.kanade.tachiyomi.novelextension.en.lnori

import org.junit.Assert.assertEquals
import org.junit.Test

class LnoriSearchTest {

    // Metadata as the /library cards carry it (data-t, data-a, data-tags); descriptions are placeholders.
    private val library = listOf(
        LnoriSearch.Fields(
            "My Youth Romantic Comedy Is Wrong, As I Expected",
            "Watari Wataru",
            listOf("comedy", "romance", "slice of life", "school"),
            "A cynic is sent to the Service Club.",
        ),
        LnoriSearch.Fields(
            "A Livid Lady's Guide to Getting Even: How I Crushed My Homeland with My Mighty Grimoires",
            "Mikawa Souhei",
            listOf("fantasy", "female protagonist"),
            "Revenge with grimoires.",
        ),
        LnoriSearch.Fields(
            "Spy Classroom",
            "Takemachi",
            listOf("action", "school"),
            "A story about youth and spies, with a romantic comedy subplot that is wrong.",
        ),
    )

    private fun search(query: String) = LnoriSearch.filter(query, library) { it }.map { it.title }

    @Test
    fun `words match in any order, ignoring case and punctuation`() {
        assertEquals(listOf(library[0].title), search("expected YOUTH wrong"))
        assertEquals(listOf(library[0].title), search("wrong as i expected"))
        assertEquals(listOf(library[1].title), search("ladys guide"))
        assertEquals(listOf(library[1].title), search("lady's guide"))
    }

    @Test
    fun `author and tags match`() {
        assertEquals(listOf(library[0].title), search("watari"))
        assertEquals(listOf(library[0].title), search("romance school"))
    }

    @Test
    fun `title matches rank above description-only matches`() {
        assertEquals(listOf(library[0].title, library[2].title), search("youth romantic comedy wrong"))
    }

    @Test
    fun `blank query keeps everything`() {
        assertEquals(library.map { it.title }, search("  "))
    }

    @Test
    fun `nicknames the site does not list do not match`() {
        // lnori has no alternate titles in its library data, so "Oregairu" cannot be found by name.
        assertEquals(emptyList<String>(), search("oregairu"))
    }
}
