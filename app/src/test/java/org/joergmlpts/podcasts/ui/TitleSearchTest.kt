package org.joergmlpts.podcasts.ui

import org.joergmlpts.podcasts.data.local.PodcastEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class TitleSearchTest {

    @Test
    fun normalizedTitleQuery_trimsSurroundingWhitespace() {
        assertEquals("Fresh Air", normalizedTitleQuery("  Fresh Air\t"))
        assertEquals("", normalizedTitleQuery("   "))
    }

    @Test
    fun filterByTitle_blankQuery_returnsEveryRowUnchanged() {
        val rows = listOf("Beta", "Alpha", "Gamma")

        assertEquals(rows, rows.filterByTitle("", { row -> row }))
        assertEquals(rows, rows.filterByTitle("   ", { row -> row }))
    }

    @Test
    fun filterByTitle_matchesAnywhereInTheTitle() {
        val rows = listOf("The Fresh Air Podcast")

        assertEquals(rows, rows.filterByTitle("air", { row -> row }))
        assertEquals(rows, rows.filterByTitle("podcast", { row -> row }))
    }

    @Test
    fun filterByTitle_ignoresCase() {
        val rows = listOf("The Android Show", "android security now", "Fresh Air")

        assertEquals(
            listOf("The Android Show", "android security now"),
            rows.filterByTitle("AND", { row -> row })
        )
    }

    @Test
    fun filterByTitle_trimsTheQueryBeforeMatching() {
        val rows = listOf("Fresh Air", "Other")

        assertEquals(listOf("Fresh Air"), rows.filterByTitle("  fresh ", { row -> row }))
    }

    @Test
    fun filterByTitle_keepsTheOrderItArrivedIn() {
        // The grid is alphabetical and the episode list newest-first; a filter must not re-sort
        // either of them.
        val rows = listOf("Zebra", "Apple", "Kiwi", "Pear")

        assertEquals(listOf("Apple", "Pear"), rows.filterByTitle("p", { row -> row }))
    }

    @Test
    fun filterByTitle_matchesAccentedTitlesInEitherCase() {
        val rows = listOf("Résumé Corner", "Plain Talk")

        assertEquals(listOf("Résumé Corner"), rows.filterByTitle("résumé", { row -> row }))
        assertEquals(listOf("Résumé Corner"), rows.filterByTitle("RÉSUMÉ", { row -> row }))
    }

    @Test
    fun filterByTitle_matchesASubscriptionOnItsOwnTitleOnly() {
        val podcasts = listOf(
            PodcastEntity(
                id = "pod-1",
                title = "Fresh Air",
                author = "Author",
                description = "",
                feedUrl = "https://example.com/pod-1/feed.xml",
                imageUrl = "",
            ),
            PodcastEntity(
                id = "pod-2",
                title = "The Android Show",
                author = "Author",
                description = "",
                feedUrl = "https://example.com/pod-2/feed.xml",
                imageUrl = "",
            ),
        )

        assertEquals(
            listOf("pod-2"),
            podcasts.filterByTitle("android", { podcast -> podcast.title }).map { it.id }
        )
    }
}
