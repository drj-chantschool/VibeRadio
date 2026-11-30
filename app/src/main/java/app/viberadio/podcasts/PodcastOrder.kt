package app.viberadio.podcasts

/** How episodes of equal show priority are ordered in a queue, across shows. */
enum class PodcastOrder(val id: String) {
    /** Oldest published first, across shows; undated episodes keep feed order (end of feed first). */
    PUBLISHED("published"),

    /** Least time left to listen first (length minus resume point). */
    REMAINING("remaining"),
    ;

    companion object {
        val DEFAULT = PUBLISHED
        fun of(id: String?): PodcastOrder = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
