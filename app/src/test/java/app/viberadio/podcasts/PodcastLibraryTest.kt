package app.viberadio.podcasts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastLibraryTest {

    private val showA = "https://a.example/feed"
    private val showB = "https://b.example/feed"

    /** Items newest first, as feeds list them; item n is published on day n. */
    private fun feed(title: String, vararg days: Int) =
        Feed(title, days.map { FeedItem(guid = "g$it", title = "$title $it", publishedMs = it * DAY, audioUrl = "https://x/$it.mp3", durationMs = null) })

    private fun id(show: String, day: Int) = EpisodeIds.of(show, "g$day")

    private val library = PodcastLibrary()
        .withFeed(showA, feed("A", 3, 2, 1), nowMs = 100)
        .withFeed(showB, feed("B", 5, 4), nowMs = 100)

    @Test
    fun `new shows land on the podcasts channel`() {
        assertEquals(PodcastChannels.DEFAULT, library.podcast(showA)!!.channels)
        assertEquals(setOf(PodcastChannels.PODCASTS_ID), library.channelIds)
    }

    @Test
    fun `changing a feed link keeps settings and carries played state over`() {
        val newUrl = "https://new.example/feed"
        val lib = library.withSpeed(showA, 1.5f).withPlayed(id(showA, 1), true).withPosition(id(showA, 2), 5_000)
            .withFeedUrl(showA, newUrl, feed("A", 3, 2, 1), nowMs = 200)
        assertEquals(null, lib.podcast(showA))
        assertEquals(1.5f, lib.podcast(newUrl)!!.speed)
        assertEquals(3, lib.episodesOf(newUrl).size)
        assertTrue(lib.isPlayed(id(newUrl, 1)))
        assertEquals(5_000L, lib.positions[id(newUrl, 2)])
        assertEquals(0, lib.episodes.count { it.feedUrl == showA })
        assertFalse(lib.isPlayed(id(showA, 1)))
    }

    @Test
    fun `queue follows the dates, undated episodes keep the feed's order`() {
        val odd = PodcastLibrary().withFeed(showA, feed("A", 1, 9, 5), nowMs = 100)
        assertEquals(listOf("A 1", "A 5", "A 9"), odd.queue(PodcastChannels.PODCASTS_ID).map { it.title })
        // The show's own list stays in feed order.
        assertEquals(listOf("A 1", "A 9", "A 5"), odd.episodesOf(showA).map { it.title })
        val undated = PodcastLibrary().withFeed(
            showA,
            Feed("A", listOf("x", "y", "z").map { FeedItem(guid = it, title = it, publishedMs = 0, audioUrl = "https://x/$it.mp3", durationMs = null) }),
            nowMs = 100,
        )
        assertEquals(listOf("z", "y", "x"), undated.queue(PodcastChannels.PODCASTS_ID).map { it.title })
    }

    @Test
    fun `same priority episodes are mixed by publish date, not grouped by show`() {
        val lib = PodcastLibrary()
            .withFeed(showA, feed("A", 6, 2), nowMs = 100)
            .withFeed(showB, feed("B", 5, 1), nowMs = 100)
        assertEquals(listOf("B 1", "A 2", "B 5", "A 6"), lib.queue(PodcastChannels.PODCASTS_ID).map { it.title })
    }

    @Test
    fun `remaining order puts the shortest time left first, unknown length last`() {
        fun item(g: String, mins: Long?, day: Int) =
            FeedItem(guid = g, title = g, publishedMs = day * DAY, audioUrl = "https://x/$g.mp3", durationMs = mins?.let { it * 60_000 })
        val lib = PodcastLibrary()
            .withFeed(showA, Feed("A", listOf(item("a-long", 60, 1), item("a-short", 10, 4))), nowMs = 100)
            .withFeed(showB, Feed("B", listOf(item("b-unknown", null, 2), item("b-mid", 30, 3))), nowMs = 100)
            .withOrder(PodcastOrder.REMAINING)
        assertEquals(listOf("a-short", "b-mid", "a-long", "b-unknown"), lib.queue(PodcastChannels.PODCASTS_ID).map { it.title })
        // 55 of 60 minutes heard: only 5 left, but a started episode is still first anyway.
        val resumed = lib.withPosition(EpisodeIds.of(showA, "a-long"), 55 * 60_000L)
        assertEquals("a-long", resumed.queue(PodcastChannels.PODCASTS_ID).first().title)
    }

    @Test
    fun `played episodes leave the queue`() {
        val lib = library.withPlayed(id(showA, 1), true)
        assertEquals("A 2", lib.queue(PodcastChannels.PODCASTS_ID).first().title)
        assertTrue(lib.isPlayed(id(showA, 1)))
        assertFalse(lib.withPlayed(id(showA, 1), false).isPlayed(id(showA, 1)))
    }

    @Test
    fun `marking older played skips the back catalogue of that show only`() {
        val lib = library.withOlderPlayed(id(showA, 2))
        assertEquals(listOf("A 3", "B 4", "B 5"), lib.queue(PodcastChannels.PODCASTS_ID).map { it.title })
    }

    @Test
    fun `a started episode goes first so tuning back resumes it`() {
        val lib = library.withPosition(id(showB, 5), 60_000)
        assertEquals("B 5", lib.queue(PodcastChannels.PODCASTS_ID).first().title)
        assertEquals(60_000L, lib.positions[id(showB, 5)])
    }

    @Test
    fun `a lower priority show plays all its episodes first`() {
        val lib = library.withPriority(showB, -1)
        assertEquals(listOf("B 4", "B 5", "A 1", "A 2", "A 3"), lib.queue(PodcastChannels.PODCASTS_ID).map { it.title })
        assertEquals(listOf("B 4", "B 5"), lib.upNext(2).map { it.title })
    }

    @Test
    fun `priority comes before a started episode`() {
        val lib = library.withPriority(showA, 1).withPosition(id(showA, 3), 60_000)
        assertEquals(listOf("B 4", "B 5", "A 3", "A 1", "A 2"), lib.queue(PodcastChannels.PODCASTS_ID).map { it.title })
    }

    @Test
    fun `priority is clamped to its range`() {
        assertEquals(PodcastPriority.MAX, library.withPriority(showA, 1_000).podcast(showA)!!.priority)
        assertEquals(PodcastPriority.MIN, library.withPriority(showA, -1_000).podcast(showA)!!.priority)
        assertEquals(PodcastPriority.DEFAULT, library.podcast(showB)!!.priority)
    }

    @Test
    fun `finishing an episode clears its position`() {
        val lib = library.withPosition(id(showB, 5), 60_000).withPlayed(id(showB, 5), true)
        assertTrue(lib.positions.isEmpty())
        assertEquals(lib, lib.withPosition(id(showB, 5), 1_000))
    }

    @Test
    fun `one queue for the app - a channel only plays its own shows`() {
        val lib = library.withChannel(showB, "evening", true).withChannel(showB, PodcastChannels.PODCASTS_ID, false)
        assertEquals(listOf("A 1", "A 2", "A 3"), lib.queue(PodcastChannels.PODCASTS_ID).map { it.title })
        assertEquals(listOf("B 4", "B 5"), lib.queue("evening").map { it.title })
        // Played state is global: once heard on one channel it's gone from all of them.
        val both = lib.withChannel(showB, PodcastChannels.PODCASTS_ID, true).withPlayed(id(showB, 4), true)
        assertEquals(listOf("B 5"), both.queue("evening").map { it.title })
        assertFalse(both.queue(PodcastChannels.PODCASTS_ID).any { it.title == "B 4" })
    }

    @Test
    fun `an unassigned show is never queued or downloaded`() {
        val lib = library.withChannel(showA, PodcastChannels.PODCASTS_ID, false)
        assertEquals(listOf("B 4", "B 5"), lib.queue(PodcastChannels.PODCASTS_ID).map { it.title })
        assertEquals(listOf("B 4"), lib.upNext(1).map { it.title })
    }

    @Test
    fun `refresh adds new episodes and keeps state and dropped ones`() {
        val before = library.withPlayed(id(showA, 1), true).withChannel(showA, "evening", true)
        val after = before.withFeed(showA, feed("A renamed", 4, 3), nowMs = 200)
        val a = after.podcast(showA)!!
        assertEquals("A renamed", a.title)
        assertEquals(200L, a.lastRefreshedMs)
        assertEquals(setOf(PodcastChannels.PODCASTS_ID, "evening"), a.channels)
        // "A 1" was played and dropped off the feed: forgotten, but still played by ID.
        assertEquals(listOf("A renamed 4", "A renamed 3", "A 2"), after.episodesOf(showA).map { it.title })
        assertTrue(after.isPlayed(id(showA, 1)))
    }

    @Test
    fun `episodes that dropped off the feed are marked, and lose the mark if they come back`() {
        val dropped = library.withFeed(showA, feed("A", 3, 2), nowMs = 200)
        assertTrue(dropped.episode(id(showA, 1))!!.offFeed)
        assertFalse(dropped.episode(id(showA, 2))!!.offFeed)
        val back = dropped.withFeed(showA, feed("A", 3, 2, 1), nowMs = 300)
        assertFalse(back.episode(id(showA, 1))!!.offFeed)
    }

    @Test
    fun `an unplayed episode off the feed whose audio is gone is dropped, with its state`() {
        val dropped = library.withPosition(id(showA, 1), 5_000).withHeard(id(showA, 1), nowMs = 150)
            .withFeed(showA, feed("A", 3, 2), nowMs = 200)
        val gone = dropped.withAudioGone(id(showA, 1), nowMs = 300)
        assertEquals(listOf("A 3", "A 2"), gone.episodesOf(showA).map { it.title })
        assertFalse(id(showA, 1) in gone.positions)
        assertFalse(id(showA, 1) in gone.heard)
        assertFalse(gone.isPlayed(id(showA, 1)))
        // It comes back as new if the feed lists it again.
        val back = gone.withFeed(showA, feed("A", 3, 2, 1), nowMs = 400)
        assertEquals(listOf("A 1", "A 2", "A 3"), back.queue(PodcastChannels.PODCASTS_ID).filter { it.feedUrl == showA }.map { it.title })
    }

    @Test
    fun `gone audio leaves episodes still in the feed and played ones alone`() {
        assertEquals(library, library.withAudioGone(id(showA, 1), nowMs = 300))
        val played = library.withHeard(id(showA, 1), nowMs = 150).withPlayed(id(showA, 1), true)
            .withFeed(showA, feed("A", 3, 2), nowMs = 200)
        assertEquals(played, played.withAudioGone(id(showA, 1), nowMs = 300))
        assertEquals(library, library.withAudioGone("nope", nowMs = 300))
    }

    @Test
    fun `kept in sync, a refresh removes every episode the feed dropped, played or not`() {
        val before = library.withSyncWithFeed(showA, true, nowMs = 100)
            .withHeard(id(showA, 1), nowMs = 150).withPlayed(id(showA, 1), true)
            .withPosition(id(showA, 2), 5_000)
        val after = before.withFeed(showA, feed("A", 4, 3), nowMs = 200)
        assertTrue(after.podcast(showA)!!.syncWithFeed)
        assertEquals(listOf("A 4", "A 3"), after.episodesOf(showA).map { it.title })
        assertTrue(after.history(200).isEmpty())
        assertFalse(id(showA, 2) in after.positions)
        // The played mark stays, so it's still played if the feed lists it again.
        assertTrue(after.isPlayed(id(showA, 1)))
        // Other shows are untouched.
        assertEquals(library.episodesOf(showB), after.episodesOf(showB))
    }

    @Test
    fun `turning sync on removes the episodes already found gone, off keeps them`() {
        val dropped = library.withFeed(showA, feed("A", 3, 2), nowMs = 200)
        assertEquals(3, dropped.withSyncWithFeed(showA, false, nowMs = 300).episodesOf(showA).size)
        val synced = dropped.withSyncWithFeed(showA, true, nowMs = 300)
        assertEquals(listOf("A 3", "A 2"), synced.episodesOf(showA).map { it.title })
        assertFalse(library.podcast(showA)!!.syncWithFeed)
    }

    @Test
    fun `folder shows can't be set to sync`() {
        val folder = LocalFeeds.url("Podcasts")
        val lib = PodcastLibrary().withLocalFeeds(mapOf(folder to feed("Podcasts", 1)), nowMs = 100)
        assertEquals(lib, lib.withSyncWithFeed(folder, true, nowMs = 200))
        assertEquals(library, library.withSyncWithFeed("https://nope", true, nowMs = 200))
    }

    @Test
    fun `a played episode that dropped off the feed stays in the history until it ages out`() {
        val before = library.withHeard(id(showA, 1), nowMs = 100).withPlayed(id(showA, 1), true)
        val soon = before.withFeed(showA, feed("A", 3, 2), nowMs = 200)
        assertEquals(listOf("A 3", "A 2", "A 1"), soon.episodesOf(showA).map { it.title })
        val later = soon.withFeed(showA, feed("A", 3, 2), nowMs = 100 + PodcastLibrary.HISTORY_MS + 1)
        assertEquals(listOf("A 3", "A 2"), later.episodesOf(showA).map { it.title })
        assertTrue(later.isPlayed(id(showA, 1)))
    }

    @Test
    fun `slimming drops notes of played episodes and orphan state, and nothing else`() {
        val noted = PodcastLibrary(
            podcasts = library.podcasts,
            episodes = library.episodes.map { it.copy(description = "notes") },
            played = setOf(id(showA, 1), "gone"),
            positions = mapOf(id(showA, 2) to 5_000L, "gone" to 1L),
            heard = mapOf("gone" to 150L),
        )
        val slim = noted.slimmed(nowMs = 100 + PodcastLibrary.HISTORY_MS * 2)
        assertEquals(null, slim.episode(id(showA, 1))!!.description)
        assertEquals("notes", slim.episode(id(showA, 2))!!.description)
        assertEquals(mapOf(id(showA, 2) to 5_000L), slim.positions)
        assertTrue(slim.heard.isEmpty())
        assertTrue(slim.played.containsAll(setOf(id(showA, 1), "gone")))
        assertTrue(slim.slimmed(nowMs = 100 + PodcastLibrary.HISTORY_MS * 2) === slim)
    }

    @Test
    fun `removing a show drops its episodes and state`() {
        val lib = library.withPlayed(id(showA, 1), true).withoutPodcast(showA)
        assertEquals(listOf(showB), lib.podcasts.map { it.feedUrl })
        assertTrue(lib.episodes.none { it.feedUrl == showA })
        assertTrue(lib.played.isEmpty())
    }


    @Test
    fun `pause music is off by default and set per show`() {
        assertFalse(library.pausesMusic(id(showA, 1)))
        val lib = library.withPauseMusic(showA, true)
        assertTrue(lib.podcast(showA)!!.pauseMusic)
        assertTrue(lib.pausesMusic(id(showA, 2)))
        assertFalse(lib.pausesMusic(id(showB, 4)))
        assertFalse(lib.withPauseMusic(showA, false).pausesMusic(id(showA, 2)))
    }

    @Test
    fun `pause music survives a feed refresh`() {
        val lib = library.withPauseMusic(showA, true).withFeed(showA, feed("A", 4, 3, 2, 1), nowMs = 200)
        assertTrue(lib.pausesMusic(id(showA, 4)))
    }

    private companion object {
        const val DAY = 86_400_000L
        const val HOUR = 3_600_000L
    }

    @Test
    fun `shows start at normal speed`() {
        assertEquals(PodcastSpeeds.DEFAULT, library.podcast(showA)!!.speed)
        assertEquals(PodcastSpeeds.DEFAULT, library.speedOf(id(showA, 1)))
    }

    @Test
    fun `speed is per show and applies to every episode of it`() {
        val lib = library.withSpeed(showA, 1.5f)
        assertEquals(1.5f, lib.speedOf(id(showA, 1)))
        assertEquals(1.5f, lib.speedOf(id(showA, 3)))
        assertEquals(PodcastSpeeds.DEFAULT, lib.speedOf(id(showB, 4)))
    }

    @Test
    fun `speed survives a feed refresh and resets with the show`() {
        val lib = library.withSpeed(showA, 1.5f).withFeed(showA, feed("A", 4, 3, 2, 1), nowMs = 200)
        assertEquals(1.5f, lib.podcast(showA)!!.speed)
        val readded = lib.withoutPodcast(showA).withFeed(showA, feed("A", 1), nowMs = 300)
        assertEquals(PodcastSpeeds.DEFAULT, readded.podcast(showA)!!.speed)
    }

    @Test
    fun `speed changes leave the queue alone`() {
        val lib = library.withSpeed(showB, 2.0f)
        assertEquals(library.queue(PodcastChannels.PODCASTS_ID), lib.queue(PodcastChannels.PODCASTS_ID))
    }

    @Test
    fun `unknown episodes play at normal speed`() {
        assertEquals(PodcastSpeeds.DEFAULT, library.withSpeed(showA, 2.0f).speedOf("nope"))
    }

    @Test
    fun `episodes start at the top until an intro skip is set`() {
        assertEquals(null, library.startPositionOf(id(showA, 1)))
        val lib = library.withSkipIntro(showA, 30)
        assertEquals(30_000L, lib.startPositionOf(id(showA, 1)))
        assertEquals(30_000L, lib.startPositionOf(id(showA, 3)))
        assertEquals(null, lib.startPositionOf(id(showB, 4)))
    }

    @Test
    fun `a resume point wins over the intro skip`() {
        val lib = library.withSkipIntro(showA, 30).withPosition(id(showA, 1), 90_000)
        assertEquals(90_000L, lib.startPositionOf(id(showA, 1)))
    }

    @Test
    fun `an intro skip as long as the episode is ignored`() {
        val short = PodcastLibrary()
            .withFeed(showA, Feed("A", listOf(FeedItem("g1", "A 1", DAY, "https://x/1.mp3", durationMs = 20_000))), nowMs = 100)
            .withSkipIntro(showA, 30)
        assertEquals(null, short.startPositionOf(id(showA, 1)))
    }

    @Test
    fun `intro skips land on the ladder and leave the queue alone`() {
        val lib = library.withSkipIntro(showA, 31)
        assertEquals(30, lib.podcast(showA)!!.skipIntroSeconds)
        assertEquals(library.queue(PodcastChannels.PODCASTS_ID), lib.queue(PodcastChannels.PODCASTS_ID))
        assertEquals(PodcastSkipIntro.OFF, library.podcast(showA)!!.skipIntroSeconds)
    }

    @Test
    fun `the intro skip ladder steps and stops at its ends`() {
        assertEquals(5, PodcastSkipIntro.longer(0))
        assertEquals(0, PodcastSkipIntro.shorter(0))
        assertEquals(60, PodcastSkipIntro.longer(45))
        assertEquals(45, PodcastSkipIntro.shorter(60))
        assertEquals(300, PodcastSkipIntro.longer(300))
    }

    private val folder = LocalFeeds.url("Podcasts")

    private fun files(vararg days: Int) =
        Feed("Podcasts", days.map { FeedItem(guid = "g$it", title = "F $it", publishedMs = it * DAY, audioUrl = "content://media/$it", durationMs = 60_000) })

    @Test
    fun `a folder with audio becomes a show on the podcasts channel`() {
        val lib = library.withLocalFeeds(mapOf(folder to files(2, 1)), nowMs = 200)
        assertEquals("Podcasts", lib.podcast(folder)!!.title)
        assertEquals(PodcastChannels.DEFAULT, lib.podcast(folder)!!.channels)
        assertEquals(listOf("F 2", "F 1"), lib.episodesOf(folder).map { it.title })
    }

    @Test
    fun `an empty folder adds no show`() {
        assertEquals(library, library.withLocalFeeds(mapOf(folder to files()), nowMs = 200))
    }

    @Test
    fun `a folder show follows the files, keeping its settings and played state`() {
        val lib = library.withLocalFeeds(mapOf(folder to files(2, 1)), nowMs = 200)
            .withPriority(folder, 3)
            .withPlayed(EpisodeIds.of(folder, "g1"), true)
        val rescanned = lib.withLocalFeeds(mapOf(folder to files(3, 2)), nowMs = 300)
        assertEquals(listOf("F 3", "F 2"), rescanned.episodesOf(folder).map { it.title })
        assertEquals(3, rescanned.podcast(folder)!!.priority)
        // Emptied (an SD card taken out): the show stays, with nothing to play.
        val emptied = rescanned.withLocalFeeds(mapOf(folder to files()), nowMs = 400)
        assertTrue(emptied.episodesOf(folder).isEmpty())
        assertEquals(3, emptied.podcast(folder)!!.priority)
        // The file comes back still played.
        assertTrue(emptied.withLocalFeeds(mapOf(folder to files(1)), nowMs = 500).isPlayed(EpisodeIds.of(folder, "g1")))
    }

    @Test
    fun `the same files again change nothing`() {
        val lib = library.withLocalFeeds(mapOf(folder to files(1, 2)), nowMs = 200)
        assertEquals(lib, lib.withLocalFeeds(mapOf(folder to files(1, 2)), nowMs = 300))
    }

    @Test
    fun `a folder no longer chosen loses its show, web feeds untouched`() {
        val lib = library.withLocalFeeds(mapOf(folder to files(1)), nowMs = 200)
        assertEquals(library, lib.withLocalFeeds(emptyMap(), nowMs = 300))
        val other = LocalFeeds.url("Audio/Talks")
        val moved = lib.withLocalFeeds(mapOf(other to files(4).copy(title = "Talks")), nowMs = 300)
        assertEquals(listOf(showA, showB, other), moved.podcasts.map { it.feedUrl })
    }

    @Test
    fun `history is what was heard in the last day, most recent first`() {
        val now = 10 * DAY
        val lib = library
            .withHeard(id(showA, 1), now - DAY - 1)
            .withHeard(id(showA, 2), now - 2 * HOUR)
            .withHeard(id(showB, 4), now - HOUR)
        assertEquals(listOf("B 4", "A 2"), lib.history(now).map { it.title })
    }

    @Test
    fun `hearing again moves an episode to the top, and old entries age out`() {
        val lib = library
            .withHeard(id(showA, 1), 0)
            .withHeard(id(showA, 2), HOUR)
            .withHeard(id(showA, 1), 2 * HOUR)
        assertEquals(listOf("A 1", "A 2"), lib.history(2 * HOUR).map { it.title })
        val later = lib.withHeard(id(showB, 4), 2 * HOUR + DAY - 1)
        assertEquals(setOf(id(showA, 1), id(showB, 4)), later.heard.keys)
    }

    @Test
    fun `marking played by hand is not hearing it`() {
        assertTrue(library.withPlayed(id(showA, 1), true).history(DAY).isEmpty())
    }

    @Test
    fun `removing a show drops it from the history`() {
        val lib = library.withHeard(id(showA, 1), DAY).withHeard(id(showB, 4), DAY)
        assertEquals(listOf("B 4"), lib.withoutPodcast(showA).history(DAY).map { it.title })
    }

    @Test
    fun `an unknown episode is never heard`() {
        assertEquals(library, library.withHeard("nope", DAY))
    }

    @Test
    fun `descriptions come from the feed and follow refreshes`() {
        val described = Feed("A", listOf(FeedItem("g1", "A 1", DAY, "https://x/1.mp3", null, description = "Notes")))
        val lib = PodcastLibrary().withFeed(showA, described, nowMs = 0)
        assertEquals("Notes", lib.episode(id(showA, 1))!!.description)
        val edited = described.copy(items = described.items.map { it.copy(description = "New notes") })
        assertEquals("New notes", lib.withFeed(showA, edited, nowMs = 1).episode(id(showA, 1))!!.description)
    }

    @Test
    fun `a learned length fills in a missing one and survives a refresh that still lacks it`() {
        val feed = Feed("A", listOf(FeedItem("g1", "A 1", DAY, "https://x/1.mp3", durationMs = null)))
        val id = EpisodeIds.of("https://a", "g1")
        val library = PodcastLibrary().withFeed("https://a", feed, nowMs = 1)
        assertEquals(null, library.episode(id)?.durationMs)
        val learned = library.withDuration(id, 90_000)
        assertEquals(90_000L, learned.episode(id)?.durationMs)
        assertEquals(90_000L, learned.withFeed("https://a", feed, nowMs = 2).episode(id)?.durationMs)
        // A length the feed gave isn't replaced.
        assertEquals(90_000L, learned.withDuration(id, 5_000).episode(id)?.durationMs)
    }
}
