package app.viberadio.podcasts

/**
 * Everything the podcast pipeline knows, as one immutable value: shows, episodes, and the
 * global played / resume state (#19). Every change returns a new library, so the repository
 * can publish it as a StateFlow and persist it whole.
 *
 * Queue policy (#19): one queue for the whole app. A channel plays the unplayed episodes of
 * the shows assigned to it, an episode already started first (so tuning away and back
 * resumes it), then each show from the end of its feed (its oldest) towards the top, one show
 * after another in the show list's order, so a back catalogue plays in order. Each show's priority
 * comes before all of that: a show on a lower priority plays all its unplayed episodes before
 * a show on a higher one. Within a priority the episodes of all its shows are interleaved by
 * [PodcastOrder] (oldest published first, or least time remaining first), not grouped by show. Marking older episodes played is how the user skips a back
 * catalogue they don't want.
 */
data class PodcastLibrary(
    val podcasts: List<Podcast> = emptyList(),
    /** In feed order per show (usually newest first). */
    val episodes: List<Episode> = emptyList(),
    val played: Set<String> = emptySet(),
    /** Resume positions of started, unplayed episodes. */
    val positions: Map<String, Long> = emptyMap(),
    /**
     * When each episode was last on air (wall clock), for the page's history. Only playback writes
     * it: marking an episode played by hand isn't hearing it. Kept for [HISTORY_MS] only.
     */
    val heard: Map<String, Long> = emptyMap(),
    /** How episodes of the same priority are ordered, whichever show they belong to. */
    val order: PodcastOrder = PodcastOrder.DEFAULT,
) {
    private val episodesById: Map<String, Episode> by lazy { episodes.associateBy { it.id } }

    fun podcast(feedUrl: String): Podcast? = podcasts.firstOrNull { it.feedUrl == feedUrl }

    fun episode(id: String): Episode? = episodesById[id]

    /** A show's episodes in feed order (the feed's first item first, usually the newest). */
    fun episodesOf(feedUrl: String): List<Episode> =
        episodes.filter { it.feedUrl == feedUrl }

    fun isPlayed(id: String): Boolean = id in played

    /** Every channel at least one show is assigned to. */
    val channelIds: Set<String> get() = podcasts.flatMapTo(LinkedHashSet()) { it.channels }

    /** What [channelId] plays next, in order. Empty if nothing is assigned or everything is played. */
    fun queue(channelId: String): List<Episode> {
        val shows = podcasts.filter { channelId in it.channels }.mapTo(HashSet()) { it.feedUrl }
        return ordered(episodes.filter { it.feedUrl in shows && it.id !in played })
    }

    /** The next [limit] episodes across all channels: what's worth having on the device. */
    fun upNext(limit: Int): List<Episode> {
        val shows = podcasts.filter { it.channels.isNotEmpty() }.mapTo(HashSet()) { it.feedUrl }
        return ordered(episodes.filter { it.feedUrl in shows && it.id !in played }).take(limit)
    }

    /** Episodes on air in the [HISTORY_MS] up to [nowMs], most recently heard first. */
    fun history(nowMs: Long): List<Episode> =
        heard.entries
            .filter { (_, at) -> at > nowMs - HISTORY_MS }
            .sortedByDescending { it.value }
            .mapNotNull { (id, _) -> episode(id) }

    private fun ordered(unplayed: List<Episode>): List<Episode> {
        val priorities = podcasts.associate { it.feedUrl to it.priority }
        val showOrder = podcasts.withIndex().associate { (i, p) -> p.feedUrl to i }
        // The sort is stable, so reversing first leaves each show's episodes last-in-feed first.
        // Within a priority, episodes interleave across shows by the chosen order.
        return unplayed.asReversed().sortedWith(
            compareBy<Episode> { priorities[it.feedUrl] ?: PodcastPriority.DEFAULT }
                .thenByDescending { (positions[it.id] ?: 0L) > 0L }
                .thenBy {
                    when (order) {
                        PodcastOrder.PUBLISHED -> it.publishedMs
                        // Unknown length goes last.
                        PodcastOrder.REMAINING -> it.durationMs?.takeIf { d -> d > 0 }
                            ?.let { d -> (d - (positions[it.id] ?: 0L)).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                    }
                }
                .thenBy { showOrder[it.feedUrl] ?: Int.MAX_VALUE },
        )
    }

    /**
     * Adds a new show from [feed], or merges a refresh into an existing one. Existing episodes
     * keep their played state and position; unplayed episodes that dropped off the feed are kept, since
     * feeds often truncate their back catalogue. Played ones that dropped off are forgotten (see [slimmed]).
     */
    fun withFeed(feedUrl: String, feed: Feed, nowMs: Long): PodcastLibrary {
        val existing = podcast(feedUrl)
        val podcast = existing?.copy(title = feed.title, lastRefreshedMs = nowMs)
            ?: Podcast(feedUrl = feedUrl, title = feed.title, channels = PodcastChannels.DEFAULT, lastRefreshedMs = nowMs)

        // A length the player learned stands in when the feed doesn't give one.
        val known = episodes.filter { it.feedUrl == feedUrl && (it.durationMs ?: 0L) > 0L }.associate { it.id to it.durationMs }
        val fresh = feed.items
            .map { item ->
                Episode(
                    id = EpisodeIds.of(feedUrl, item.guid),
                    feedUrl = feedUrl,
                    title = item.title,
                    publishedMs = item.publishedMs,
                    audioUrl = item.audioUrl,
                    durationMs = item.durationMs ?: known[EpisodeIds.of(feedUrl, item.guid)],
                    description = item.description,
                )
            }
            .distinctBy { it.id }
        val freshIds = fresh.mapTo(HashSet()) { it.id }
        // A played episode that dropped off the feed is only weight (its ID stays in `played`, so it
        // stays played if it comes back), unless it's still in the history. Kept in sync, nothing the feed
        // dropped stays.
        val kept = if (podcast.syncWithFeed) {
            emptyList()
        } else {
            episodes
                .filter { it.feedUrl == feedUrl && it.id !in freshIds && (it.id !in played || isRecent(it.id, nowMs)) }
                .map { if (it.offFeed) it else it.copy(offFeed = true) }
        }
        val others = episodes.filter { it.feedUrl != feedUrl }

        return copy(
            podcasts = if (existing == null) podcasts + podcast else podcasts.map { if (it.feedUrl == feedUrl) podcast else it },
            episodes = others + fresh + kept,
        ).slimmed(nowMs)
    }

    /**
     * The server said [id]'s audio isn't there ([HttpStatus.meansGone]), on a download or while
     * streaming. An unplayed web episode that has dropped off its feed is dropped: nothing will
     * bring the file back, and it would hold a download slot and come up again on every tune.
     * Its resume point and history entry go with it; it isn't marked played, so if the feed
     * lists it again it comes back as new. An episode still in its feed stays (the host may be
     * having a bad day), and so does a played one (it isn't queued or downloaded anyway).
     */
    fun withAudioGone(id: String, nowMs: Long): PodcastLibrary {
        val episode = episode(id) ?: return this
        if (!episode.offFeed || id in played || LocalFeeds.isLocal(episode.feedUrl)) return this
        return copy(episodes = episodes.filter { it.id != id }).slimmed(nowMs)
    }

    private fun isRecent(id: String, nowMs: Long): Boolean = (heard[id] ?: Long.MIN_VALUE) > nowMs - HISTORY_MS

    /**
     * Sheds what only costs memory: the show notes of played episodes no longer in the history (the
     * notes are what makes the catalog tens of MB, and only the history opens an episode's details),
     * and resume points or history entries of episodes that are gone. Returns this when there's
     * nothing to shed, so an unchanged library isn't rewritten.
     */
    fun slimmed(nowMs: Long): PodcastLibrary {
        val heavy = episodes.any { it.description != null && it.id in played && !isRecent(it.id, nowMs) }
        val orphans = positions.keys.any { episode(it) == null } || heard.keys.any { episode(it) == null }
        if (!heavy && !orphans) return this
        return copy(
            episodes = if (!heavy) episodes else episodes.map {
                if (it.description != null && it.id in played && !isRecent(it.id, nowMs)) it.copy(description = null) else it
            },
            positions = positions.filterKeys { episode(it) != null },
            heard = heard.filterKeys { episode(it) != null },
        )
    }

    /**
     * Brings the folder shows ([LocalFeeds]) in line with what's on the device: [feeds] by feed
     * URL, each the folder's files as last scanned. A show is added the first time its folder has
     * any audio; after that its episodes are exactly the folder's files (none while it's empty, the
     * show and its settings kept). Folder shows not in [feeds] are removed. Played state and
     * resume points are kept by episode ID, so a file that comes back (an SD card put back in)
     * stays played.
     */
    fun withLocalFeeds(feeds: Map<String, Feed>, nowMs: Long): PodcastLibrary {
        var library = podcasts.filter { LocalFeeds.isLocal(it.feedUrl) && it.feedUrl !in feeds }
            .fold(this) { lib, gone -> lib.withoutPodcast(gone.feedUrl) }
        for ((feedUrl, feed) in feeds) {
            require(LocalFeeds.isLocal(feedUrl)) { "not a folder show: $feedUrl" }
            if (library.podcast(feedUrl) == null && feed.items.isEmpty()) continue
            val fresh = library.withFeed(feedUrl, feed, nowMs)
            val freshIds = feed.items.mapTo(HashSet()) { EpisodeIds.of(feedUrl, it.guid) }
            // Unlike a web feed, a file that's gone is gone: drop the episodes withFeed kept.
            val synced = fresh.copy(episodes = fresh.episodes.filter { it.feedUrl != feedUrl || it.id in freshIds })
            // A rescan that found the same files changes nothing, so nothing is saved.
            val unchanged = library.podcast(feedUrl)?.title == feed.title &&
                library.episodes.filter { it.feedUrl == feedUrl } == synced.episodes.filter { it.feedUrl == feedUrl }
            if (!unchanged) library = synced
        }
        return library
    }

    /**
     * Moves the show at [oldUrl] to [newUrl], whose fetched [feed] replaces its episodes. The show's
     * settings stay. Episode IDs hash the feed URL, so they change; played state, resume points and
     * history carry over to the episode with the same enclosure URL (else the same title).
     */
    fun withFeedUrl(oldUrl: String, newUrl: String, feed: Feed, nowMs: Long): PodcastLibrary {
        val show = podcast(oldUrl) ?: return this
        if (oldUrl == newUrl || podcast(newUrl) != null) return this
        val old = episodes.filter { it.feedUrl == oldUrl }
        val oldIds = old.mapTo(HashSet()) { it.id }
        val base = copy(
            podcasts = podcasts.map { if (it === show) show.copy(feedUrl = newUrl) else it },
            episodes = episodes.filter { it.feedUrl != oldUrl },
        )
        val merged = base.withFeed(newUrl, feed, nowMs)
        val byAudio = old.associateBy { it.audioUrl }
        val byTitle = old.associateBy { it.title }
        var played = played - oldIds
        var positions = positions - oldIds
        var heard = heard - oldIds
        for (episode in merged.episodes.filter { it.feedUrl == newUrl }) {
            val before = (byAudio[episode.audioUrl] ?: byTitle[episode.title])?.id ?: continue
            if (before in this.played) played = played + episode.id
            this.positions[before]?.let { positions = positions + (episode.id to it) }
            this.heard[before]?.let { heard = heard + (episode.id to it) }
        }
        return merged.copy(played = played, positions = positions, heard = heard)
    }

    fun withoutPodcast(feedUrl: String): PodcastLibrary {
        val gone = episodes.filter { it.feedUrl == feedUrl }.mapTo(HashSet()) { it.id }
        return copy(
            podcasts = podcasts.filter { it.feedUrl != feedUrl },
            episodes = episodes.filter { it.feedUrl != feedUrl },
            played = played - gone,
            positions = positions - gone,
            heard = heard - gone,
        )
    }

    fun withChannel(feedUrl: String, channelId: String, assigned: Boolean): PodcastLibrary = copy(
        podcasts = podcasts.map {
            if (it.feedUrl != feedUrl) it else it.copy(channels = if (assigned) it.channels + channelId else it.channels - channelId)
        },
    )

    fun withSpeed(feedUrl: String, speed: Float): PodcastLibrary = copy(
        podcasts = podcasts.map { if (it.feedUrl != feedUrl) it else it.copy(speed = PodcastSpeeds.snap(speed)) },
    )

    fun withOrder(order: PodcastOrder): PodcastLibrary = copy(order = order)

    fun withPriority(feedUrl: String, priority: Int): PodcastLibrary = copy(
        podcasts = podcasts.map { if (it.feedUrl != feedUrl) it else it.copy(priority = PodcastPriority.clamp(priority)) },
    )

    fun withSkipIntro(feedUrl: String, seconds: Int): PodcastLibrary = copy(
        podcasts = podcasts.map { if (it.feedUrl != feedUrl) it else it.copy(skipIntroSeconds = PodcastSkipIntro.snap(seconds)) },
    )

    /**
     * "Keep in sync with the feed". Turning it on removes at once the show's episodes the last
     * refresh found gone from the feed ([Episode.offFeed]); the next refresh does the rest. Played
     * marks stay, so an episode the feed lists again is still played. Folder shows are left alone.
     */
    fun withSyncWithFeed(feedUrl: String, on: Boolean, nowMs: Long): PodcastLibrary {
        if (podcast(feedUrl) == null || LocalFeeds.isLocal(feedUrl)) return this
        val set = copy(podcasts = podcasts.map { if (it.feedUrl != feedUrl) it else it.copy(syncWithFeed = on) })
        if (!on) return set
        return set.copy(episodes = episodes.filter { it.feedUrl != feedUrl || !it.offFeed }).slimmed(nowMs)
    }

    fun withPauseMusic(feedUrl: String, pause: Boolean): PodcastLibrary = copy(
        podcasts = podcasts.map { if (it.feedUrl != feedUrl) it else it.copy(pauseMusic = pause) },
    )

    /** Whether [episodeId]'s show has "Pause music" on; false if the show is gone. */
    fun pausesMusic(episodeId: String): Boolean =
        episode(episodeId)?.let { podcast(it.feedUrl) }?.pauseMusic ?: false

    /** How fast [episodeId] plays: its show's speed, or 1x if the show is gone. */
    fun speedOf(episodeId: String): Float =
        episode(episodeId)?.let { podcast(it.feedUrl) }?.speed ?: PodcastSpeeds.DEFAULT

    /**
     * Where [episodeId] starts playing: its resume point if started, else past its show's intro
     * ("Skip intro"), else null for the top. An intro skip as long as the episode is ignored.
     */
    fun startPositionOf(episodeId: String): Long? {
        positions[episodeId]?.takeIf { it > 0 }?.let { return it }
        val episode = episode(episodeId) ?: return null
        val skipMs = (podcast(episode.feedUrl)?.skipIntroSeconds ?: 0) * 1000L
        if (skipMs <= 0) return null
        val durationMs = episode.durationMs
        return skipMs.takeIf { durationMs == null || durationMs <= 0 || it < durationMs }
    }

    /** Playing to the end and marking by hand are the same thing; either clears the resume point. */
    /** Records the length the player found for [id], when the feed gave none. */
    fun withDuration(id: String, durationMs: Long): PodcastLibrary {
        val episode = episode(id) ?: return this
        if (durationMs <= 0 || (episode.durationMs ?: 0L) > 0L) return this
        return copy(episodes = episodes.map { if (it.id == id) it.copy(durationMs = durationMs) else it })
    }

    fun withPlayed(id: String, isPlayed: Boolean): PodcastLibrary {
        if (episode(id) == null) return this
        return copy(
            played = if (isPlayed) played + id else played - id,
            positions = positions - id,
        )
    }

    /** Marks [id] and every older episode of the same show played, e.g. to skip a back catalogue. */
    fun withOlderPlayed(id: String): PodcastLibrary {
        val anchor = episode(id) ?: return this
        val older = episodesOf(anchor.feedUrl).dropWhile { it.id != id }.map { it.id }
        return copy(played = played + older, positions = positions - older.toSet())
    }

    fun withPosition(id: String, positionMs: Long): PodcastLibrary {
        if (episode(id) == null || id in played) return this
        return copy(positions = if (positionMs > 0) positions + (id to positionMs) else positions - id)
    }

    /** [id] was on air at [nowMs]. Drops whatever has aged out of the history. */
    fun withHeard(id: String, nowMs: Long): PodcastLibrary {
        if (episode(id) == null) return this
        return copy(heard = heard.filterValues { it > nowMs - HISTORY_MS } + (id to nowMs))
    }

    companion object {
        /** How far back the podcast page's history goes. */
        const val HISTORY_MS = 24 * 60 * 60 * 1000L
    }
}
