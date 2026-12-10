package app.viberadio.podcasts

import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastRepositoryTest {

    private val feedUrl = "https://show.example/feed"
    private val feed = Feed("Show", (5 downTo 1).map { FeedItem("g$it", "Ep $it", it * 1000L, "https://show.example/$it.mp3", null) })

    private class MemoryStore : PodcastStore {
        var saved: PodcastLibrary? = null
        override fun read() = saved
        override fun write(library: PodcastLibrary) { saved = library }
    }

    private val store = MemoryStore()
    private val downloadedUrls = mutableListOf<String>()
    private val downloader = EpisodeDownloader(Files.createTempDirectory("eps").toFile()) {
        downloadedUrls += it
        "x".byteInputStream()
    }

    // Unconfined runs the store writes and the download worker inline, so tests see results at once.
    private fun repository(fetcher: FeedFetcher = FeedFetcher { feed }) = PodcastRepository(
        store = store,
        fetcher = fetcher,
        downloader = downloader,
        scope = CoroutineScope(Dispatchers.Unconfined),
        ioDispatcher = Dispatchers.Unconfined,
        clock = { 42L },
        keepDownloaded = { 2 },
    )

    @Test
    fun `subscribing adds the show to the podcasts channel and downloads what's up next`() = runBlocking {
        val repo = repository()
        val result = repo.subscribe("show.example/feed")
        assertTrue(result is PodcastRepository.SubscribeResult.Added)
        assertEquals(setOf(PodcastChannels.PODCASTS_ID), repo.library.value.channelIds)
        assertEquals(listOf("https://show.example/1.mp3", "https://show.example/2.mp3"), downloadedUrls)
        assertEquals(repo.library.value, store.saved)
    }

    @Test
    fun `episodes marked played before they come up are never downloaded`() = runBlocking {
        val repo = repository()
        repo.subscribe(feedUrl)
        downloadedUrls.clear()
        val ep3 = EpisodeIds.of(feedUrl, "g3")
        repo.markOlderPlayed(ep3)
        assertEquals(listOf("https://show.example/4.mp3", "https://show.example/5.mp3"), downloadedUrls)
        assertFalse(downloader.file(EpisodeIds.of(feedUrl, "g1")).exists())
        assertTrue(store.saved!!.isPlayed(ep3))
    }

    @Test
    fun `discarding an episode marks it played, deletes its download and announces it`() = runBlocking {
        val repo = repository()
        repo.subscribe(feedUrl)
        val ep1 = EpisodeIds.of(feedUrl, "g1")
        assertTrue(downloader.file(ep1).exists())
        val announced = mutableListOf<String>()
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { repo.discarded.collect { announced += it } }
        repo.discard(ep1)
        repo.discard("nope")
        watcher.cancel()
        assertTrue(repo.library.value.isPlayed(ep1))
        assertFalse(downloader.file(ep1).exists())
        assertEquals(listOf(ep1), announced)
    }

    @Test
    fun `an episode off the feed whose download is gone is dropped and its slot refilled`() = runBlocking {
        val goneDownloader = EpisodeDownloader(Files.createTempDirectory("eps").toFile()) {
            downloadedUrls += it
            if (it.endsWith("/1.mp3")) throw HttpStatusException(404)
            "x".byteInputStream()
        }
        var current = feed
        val repo = PodcastRepository(
            store = store,
            fetcher = { current },
            downloader = goneDownloader,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { 42L },
            keepDownloaded = { 2 },
        )
        repo.subscribe(feedUrl)
        val ep1 = EpisodeIds.of(feedUrl, "g1")
        // Still in the feed: a 404 there is left alone.
        assertTrue(repo.library.value.episode(ep1) != null)
        current = Feed("Show", feed.items.filter { it.guid != "g1" })
        repo.refresh()
        assertEquals(null, repo.library.value.episode(ep1))
        assertEquals(setOf(EpisodeIds.of(feedUrl, "g2"), EpisodeIds.of(feedUrl, "g3")), goneDownloader.downloaded.value)
    }

    @Test
    fun `an episode off the feed that fails to stream with a gone status is dropped`() = runBlocking {
        var current = feed
        val repo = repository(FeedFetcher { current })
        repo.subscribe(feedUrl)
        current = Feed("Show", feed.items.filter { it.guid != "g5" })
        repo.refresh()
        val ep5 = EpisodeIds.of(feedUrl, "g5")
        repo.audioFailed(ep5, 503)
        assertTrue(repo.library.value.episode(ep5) != null)
        repo.audioFailed(ep5, 410)
        assertEquals(null, repo.library.value.episode(ep5))
    }

    @Test
    fun `kept in sync, a dropped episode loses its download and goes off the air`() = runBlocking {
        var current = feed
        val repo = repository(FeedFetcher { current })
        repo.subscribe(feedUrl)
        repo.setSyncWithFeed(feedUrl, true)
        val ep1 = EpisodeIds.of(feedUrl, "g1")
        assertTrue(downloader.file(ep1).exists())
        repo.onAir(ep1, 1_000)
        val announced = mutableListOf<String>()
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch { repo.discarded.collect { announced += it } }
        current = Feed("Show", feed.items.filter { it.guid != "g1" })
        repo.refresh()
        watcher.cancel()
        assertEquals(null, repo.library.value.episode(ep1))
        assertFalse(downloader.file(ep1).exists())
        assertEquals(listOf(ep1), announced)
        assertTrue(store.saved!!.podcast(feedUrl)!!.syncWithFeed)
    }

    @Test
    fun `before playing, only a synced show's stale feed is checked, and what it dropped goes`() = runBlocking {
        var now = 1_000L
        var current = feed
        val fetched = mutableListOf<String>()
        val repo = PodcastRepository(
            store = store,
            fetcher = { url -> fetched += url; current },
            downloader = downloader,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { now },
            keepDownloaded = { 2 },
        )
        repo.subscribe(feedUrl)
        fetched.clear()
        val ep1 = EpisodeIds.of(feedUrl, "g1")
        current = Feed("Show", feed.items.filter { it.guid != "g1" })
        now += PodcastRepository.FEED_CHECK_FRESH_MS
        // Not kept in sync: nothing is fetched.
        assertEquals(null, repo.checkFeedBeforePlaying(ep1))
        repo.setSyncWithFeed(feedUrl, true)
        // Kept in sync and stale: fetched, and the dropped episode is gone.
        repo.checkFeedBeforePlaying(ep1)!!.join()
        assertEquals(listOf(feedUrl), fetched)
        assertEquals(null, repo.library.value.episode(ep1))
        // Just fetched: not again.
        assertEquals(null, repo.checkFeedBeforePlaying(EpisodeIds.of(feedUrl, "g2")))
        assertEquals(listOf(feedUrl), fetched)
    }

    @Test
    fun `a failed check before playing changes nothing and isn't retried at once`() = runBlocking {
        var now = 1_000L
        var failing = false
        var fetches = 0
        val repo = PodcastRepository(
            store = store,
            fetcher = { fetches++; if (failing) throw IOException("offline") else feed },
            downloader = downloader,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { now },
            keepDownloaded = { 2 },
        )
        repo.subscribe(feedUrl)
        repo.setSyncWithFeed(feedUrl, true)
        val ep1 = EpisodeIds.of(feedUrl, "g1")
        failing = true
        now += PodcastRepository.FEED_CHECK_FRESH_MS
        val before = repo.library.value
        repo.checkFeedBeforePlaying(ep1)!!.join()
        assertEquals(before, repo.library.value)
        assertEquals(null, repo.checkFeedBeforePlaying(ep1))
        assertEquals(2, fetches)
    }

    @Test
    fun `playable uri prefers the local copy`() = runBlocking {
        val repo = repository()
        repo.subscribe(feedUrl)
        val lib = repo.library.value
        val first = lib.queue(PodcastChannels.PODCASTS_ID).first()
        assertTrue(repo.playableUri(first).startsWith("file://"))
        val last = lib.episodesOf(feedUrl).first()
        assertEquals(last.audioUrl, repo.playableUri(last))
    }

    @Test
    fun `a failed fetch reports the error and changes nothing`() = runBlocking {
        val repo = repository(FeedFetcher { throw IOException("offline") })
        assertTrue(repo.subscribe(feedUrl) is PodcastRepository.SubscribeResult.Failed)
        assertTrue(repo.library.value.podcasts.isEmpty())
        assertEquals(PodcastRepository.SubscribeResult.InvalidUrl, repo.subscribe("nope"))
    }

    @Test
    fun `state survives a restart through the store`() = runBlocking {
        val repo = repository()
        repo.subscribe(feedUrl)
        repo.savePosition(EpisodeIds.of(feedUrl, "g2"), 5_000)
        val reloaded = repository()
        assertEquals(repo.library.value, reloaded.library.value)
        assertTrue(reloaded.loaded.value)
    }

    @Test
    fun `folder shows are neither fetched nor downloaded`() = runBlocking {
        val fetched = mutableListOf<String>()
        val repo = repository(FeedFetcher { url -> fetched += url; feed })
        val folder = LocalFeeds.url("Podcasts")
        repo.syncLocalFeeds(mapOf(folder to Feed("Podcasts", listOf(FeedItem("f1", "File", 1L, "content://media/1", null)))))
        repo.subscribe(feedUrl)
        fetched.clear()
        repo.refresh()
        assertEquals(listOf(feedUrl), fetched)
        // The folder's file is first in the queue but takes no download slot.
        assertEquals("File", repo.library.value.upNext(1).single().title)
        assertEquals(listOf("https://show.example/1.mp3", "https://show.example/2.mp3"), downloadedUrls)
        val file = repo.library.value.episodesOf(folder).single()
        assertEquals("content://media/1", repo.playableUri(file))
    }

    @Test
    fun `refreshing is up while feeds are fetched`() = runBlocking {
        lateinit var repo: PodcastRepository
        val seen = mutableListOf<Boolean>()
        repo = repository(FeedFetcher { seen += repo.refreshing.value; feed })
        repo.subscribe(feedUrl)
        seen.clear()
        assertFalse(repo.refreshing.value)
        repo.refresh()
        assertEquals(listOf(true), seen)
        assertFalse(repo.refreshing.value)
    }

    @Test
    fun `playing puts an episode in the history, marking it by hand doesn't`() = runBlocking {
        val repo = repository()
        repo.subscribe(feedUrl)
        val (ep1, ep2, ep3) = (1..3).map { EpisodeIds.of(feedUrl, "g$it") }
        repo.onAir(ep1, 30_000)
        repo.finished(ep2)
        repo.setPlayed(ep3, true)
        val lib = store.saved!!
        assertEquals(30_000L, lib.positions[ep1])
        assertTrue(lib.isPlayed(ep2))
        assertEquals(setOf(ep1, ep2), lib.history(42L).mapTo(HashSet()) { it.id })
    }

    @Test
    fun `a preload downloads everything unplayed and keeps it pinned while the usual count applies to new downloads`() = runBlocking {
        var pinnedIds = emptySet<String>()
        val repo = PodcastRepository(
            store = store,
            fetcher = FeedFetcher { feed },
            downloader = downloader,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            clock = { 42L },
            keepDownloaded = { 2 },
            pinned = { pinnedIds },
            setPinned = { pinnedIds = it },
        )
        repo.subscribe(feedUrl)
        assertEquals(2, downloader.downloaded.value.size)
        repo.preloadAll()
        val all = repo.library.value.upNext(Int.MAX_VALUE).map { it.id }.toSet()
        assertEquals(all, downloader.downloaded.value)
        assertEquals(all, pinnedIds)
        assertFalse(repo.preloading.value)
        // Marking one played drops it from the pins and the disk; the rest stay though only 2 are "kept".
        repo.setPlayed(all.first(), true)
        assertEquals(all.size - 1, downloader.downloaded.value.size)
        assertEquals(all - all.first(), pinnedIds)
    }
}
