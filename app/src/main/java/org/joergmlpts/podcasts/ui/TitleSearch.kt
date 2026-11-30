package org.joergmlpts.podcasts.ui

/**
 * Trims a title-search string down to what the filter actually matches with.
 *
 * A query that is empty once trimmed means "no filter", which is what an app bar search box that
 * the listener has never typed into - or has just cleared - must do: the screen goes back to
 * showing everything rather than nothing.
 */
fun normalizedTitleQuery(query: String): String = query.trim()

/**
 * Keeps the rows whose title contains [query], and keeps them in the order they arrived.
 *
 * The order matters: the grid is alphabetical and the episode list is newest-first, and typing
 * into a search box must not quietly re-sort either of them.
 *
 * Done in Kotlin rather than with a SQL `LIKE` so that accented and non-Latin titles match the
 * way listeners type them, and so neither screen needs a new Room query - both already receive
 * their rows as a complete list, so filtering is a pass over data that is in memory anyway.
 */
fun <T> List<T>.filterByTitle(query: String, titleOf: (T) -> String): List<T> {
    val needle = normalizedTitleQuery(query)
    if (needle.isEmpty()) return this
    return filter { titleOf(it).contains(needle, ignoreCase = true) }
}
