package app.viberadio.podcasts

/** How episodes of equal show priority are ordered in a queue, across shows. */
enum class PodcastOrder(val id: String) {
    /** Feed order: each show's episodes from the end of its feed, shows taking turns. */
    FEED("feed"),

    /** Least time left to listen first (length minus resume point). */
    REMAINING("remaining"),
    ;

    companion object {
        val DEFAULT = FEED
        fun of(id: String?): PodcastOrder = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
