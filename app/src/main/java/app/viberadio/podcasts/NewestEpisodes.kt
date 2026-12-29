package app.viberadio.podcasts

/** How many of a show's episodes the podcast page lists before "Show all". */
const val SHOW_EPISODES_SHOWN = 10

/**
 * The [limit] newest of [episodes] by publish date, still in the order they came in (the feed's).
 * Equal dates, undated episodes among them, go to whichever is higher up.
 */
fun <T> newestEpisodes(episodes: List<T>, limit: Int, publishedMs: (T) -> Long): List<T> {
    if (episodes.size <= limit) return episodes
    val kept = episodes.indices.sortedByDescending { publishedMs(episodes[it]) }.take(limit)
    return kept.sorted().map { episodes[it] }
}
