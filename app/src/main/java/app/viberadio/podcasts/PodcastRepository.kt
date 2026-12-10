package app.viberadio.podcasts

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Single source of truth for the podcast pipeline, shared by the podcast page and the
 * playback service. Every change is persisted and re-syncs downloads.
 */
class PodcastRepository(
    private val store: PodcastStore,
    private val fetcher: FeedFetcher,
    private val downloader: EpisodeDownloader,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
    /** How many upcoming episodes to keep on the device. */
    private val keepDownloaded: () -> Int = { PodcastDownloadSettings.DEFAULT },
    /** The length of a downloaded file, null if it can't be read. Blocking. */
    private val fileDurationMs: (File) -> Long? = { null },
    /** Stop downloading once the kept episodes take this many bytes; null for no limit. */
    private val storageLimitBytes: () -> Long? = { null },
    /** Episodes a preload pinned: kept until played, though outside the usual count. */
    private val pinned: () -> Set<String> = { emptySet() },
    private val setPinned: (Set<String>) -> Unit = {},
    /** Completes once the saved settings are loaded, so nothing is pruned on defaults. */
    private val settingsReady: suspend () -> Unit = {},
) {
    private val initial = PodcastLibrary()
    private val _library = MutableStateFlow(initial)
    val library: StateFlow<PodcastLibrary> = _library.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    val downloaded: StateFlow<Set<String>> get() = downloader.downloaded

    private val _refreshing = MutableStateFlow(false)
    /** True while [refresh] is fetching feeds. */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val writeLock = Mutex()
    private val refreshLock = Mutex()
    private val downloadRequests = Channel<Unit>(Channel.CONFLATED)
    private val preloadRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _discarded = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /**
     * Episodes thrown out from the podcast page ([discard]). The playback service moves off one
     * that is on air; marking an episode played any other way leaves it to finish.
     */
    val discarded: SharedFlow<String> = _discarded.asSharedFlow()

    private val _preloading = MutableStateFlow(false)

    /** True while a [preloadAll] is refreshing and downloading. */
    val preloading: StateFlow<Boolean> = _preloading.asStateFlow()

    init {
        scope.launch(ioDispatcher) {
            store.read()?.let { _library.compareAndSet(initial, it.slimmed(clock())) }
            _loaded.value = true
            downloadRequests.trySend(Unit)
        }
        scope.launch(ioDispatcher) {
            for (request in downloadRequests) {
                runCatching { settingsReady() }
                val preload = preloadRequested.getAndSet(false)
                if (preload) {
                    _preloading.value = true
                    // The feeds first, so the flight gets what's newest.
                    runCatching { refresh() }
                }
                try {
                    // Folder shows are already on the device, so they take none of the download slots.
                    val next = _library.value.upNext(Int.MAX_VALUE).filterNot { LocalFeeds.isLocal(it.feedUrl) }
                    val nextIds = next.mapTo(HashSet()) { it.id }
                    // A preload takes everything unplayed, past the count and the limit, once; those episodes
                    // stay pinned until played, and the usual count and limit apply again to new downloads.
                    val keepPinned = if (preload) nextIds else pinned().filterTo(HashSet()) { it in nextIds }
                    if (keepPinned != pinned()) setPinned(keepPinned)
                    val targets = if (preload) next else next.take(keepDownloaded())
                    val gone = runCatching {
                        downloader.sync(targets, alsoKeep = keepPinned, maxBytes = if (preload) null else storageLimitBytes())
                    }.getOrDefault(emptySet())
                    learnDownloadedDurations(targets)
                    // A dropped episode frees its slot: the change asks for another sync, which fills it.
                    if (gone.isNotEmpty()) mutate { lib -> gone.fold(lib) { acc, id -> acc.withAudioGone(id, clock()) } }
                } finally {
                    if (preload) _preloading.value = false
                }
            }
        }
    }

    /** Reads the length of each downloaded target the feed gave none for, so its row shows one before it's played. */
    private fun learnDownloadedDurations(targets: List<Episode>) {
        for (target in targets) {
            if ((_library.value.episode(target.id)?.durationMs ?: 0L) > 0L) continue
            val file = downloader.file(target.id)
            if (target.id !in downloader.downloaded.value || !file.exists()) continue
            val duration = runCatching { fileDurationMs(file) }.getOrNull() ?: continue
            learnDuration(target.id, duration)
        }
    }

    /**
     * One-off: refreshes the feeds, then downloads every unplayed web episode, past the usual count
     * and storage limit (not past the space the device has to spare), for a stretch without a
     * connection. The settings stay as they are; the episodes stay until played.
     */
    fun preloadAll() {
        if (_preloading.value) return
        _preloading.value = true
        preloadRequested.set(true)
        downloadRequests.trySend(Unit)
    }

    /** Re-syncs the downloads, e.g. after the number to keep changed. */
    fun resyncDownloads() {
        downloadRequests.trySend(Unit)
    }

    sealed interface SubscribeResult {
        data class Added(val podcast: Podcast) : SubscribeResult
        data class AlreadySubscribed(val podcast: Podcast) : SubscribeResult
        data object InvalidUrl : SubscribeResult
        data class Failed(val error: Throwable) : SubscribeResult
    }

    /** Fetches [input] (anything [FeedUrls.normalize] accepts) and adds the show. */
    suspend fun subscribe(input: String): SubscribeResult {
        val url = FeedUrls.normalize(input) ?: return SubscribeResult.InvalidUrl
        _library.value.podcast(url)?.let { return SubscribeResult.AlreadySubscribed(it) }
        val feed = try {
            withContext(ioDispatcher) { fetcher.fetch(url) }
        } catch (e: Exception) {
            return SubscribeResult.Failed(e)
        }
        mutate { it.withFeed(url, feed, clock()) }
        return SubscribeResult.Added(_library.value.podcast(url)!!)
    }

    /**
     * Points the show at [feedUrl] to the feed at [input] (anything [FeedUrls.normalize] accepts)
     * once that feed has been fetched; the old address stays if it can't be. See [PodcastLibrary.withFeedUrl].
     */
    suspend fun changeFeedUrl(feedUrl: String, input: String): SubscribeResult {
        if (LocalFeeds.isLocal(feedUrl)) return SubscribeResult.InvalidUrl
        val url = FeedUrls.normalize(input) ?: return SubscribeResult.InvalidUrl
        val current =_library.value.podcast(feedUrl) ?: return SubscribeResult.InvalidUrl
        if (url == feedUrl) return SubscribeResult.Added(current)
        _library.value.podcast(url)?.let { return SubscribeResult.AlreadySubscribed(it) }
        val feed = try {
            withContext(ioDispatcher) { fetcher.fetch(url) }
        } catch (e: Exception) {
            return SubscribeResult.Failed(e)
        }
        mutate { it.withFeedUrl(feedUrl, url, feed, clock()) }
        return _library.value.podcast(url)?.let { SubscribeResult.Added(it) } ?: SubscribeResult.InvalidUrl
    }

    /**
     * Refetches every show last fetched more than [maxAgeMs] ago. Failures keep the old episodes.
     * Returns at once while another refresh is running; [refreshing] says when that one ends.
     */
    suspend fun refresh(maxAgeMs: Long = 0) {
        if (!refreshLock.tryLock()) return
        _refreshing.value = true
        try {
            // Folder shows follow the library scan instead (syncLocalFeeds).
            val due = _library.value.podcasts.filter { !LocalFeeds.isLocal(it.feedUrl) && clock() - it.lastRefreshedMs >= maxAgeMs }
            for (podcast in due) {
                val feed = runCatching { withContext(ioDispatcher) { fetcher.fetch(podcast.feedUrl) } }.getOrNull() ?: continue
                mutateRemoving { if (it.podcast(podcast.feedUrl) == null) it else it.withFeed(podcast.feedUrl, feed, clock()) }
            }
        } finally {
            _refreshing.value = false
            refreshLock.unlock()
        }
    }

    /** Feed URL → the check of that feed running for [checkFeedBeforePlaying]; guarded by itself. */
    private val feedChecks = HashMap<String, Job>()

    /** Feed URL → when [checkFeedBeforePlaying] last fetched it, success or not, so a failing feed isn't hammered. */
    private val feedCheckedAt = HashMap<String, Long>()

    /**
     * Before [episodeId] plays: if its show is kept in sync with its feed ([Podcast.syncWithFeed])
     * and the feed wasn't fetched in the last [FEED_CHECK_FRESH_MS], fetches just that feed, so an
     * episode the feed has dropped is removed before it goes on air. Returns the check (the one
     * already running for that show, if any) for the caller to wait on as long as it likes; the
     * check finishes and applies either way. Null when no check is needed. A failed fetch changes
     * nothing: the episode plays.
     */
    fun checkFeedBeforePlaying(episodeId: String): Job? {
        val library = _library.value
        val feedUrl = library.episode(episodeId)?.feedUrl ?: return null
        val show = library.podcast(feedUrl) ?: return null
        if (!show.syncWithFeed || LocalFeeds.isLocal(feedUrl)) return null
        synchronized(feedChecks) {
            feedChecks[feedUrl]?.takeIf { it.isActive }?.let { return it }
            val now = clock()
            if (now - maxOf(show.lastRefreshedMs, feedCheckedAt[feedUrl] ?: 0L) < FEED_CHECK_FRESH_MS) return null
            feedCheckedAt[feedUrl] = now
            val job = scope.launch(ioDispatcher) {
                val feed = runCatching { fetcher.fetch(feedUrl) }.getOrNull() ?: return@launch
                mutateRemoving { if (it.podcast(feedUrl) == null) it else it.withFeed(feedUrl, feed, clock()) }
            }
            feedChecks[feedUrl] = job
            return job
        }
    }

    /**
     * Brings the folder shows in line with the latest library scan ([PodcastLibrary.withLocalFeeds]).
     * Waits for the saved library first, so a scan finishing early can't replace it.
     */
    suspend fun syncLocalFeeds(feeds: Map<String, Feed>) {
        loaded.first { it }
        mutate { it.withLocalFeeds(feeds, clock()) }
    }

    fun unsubscribe(feedUrl: String) = mutate { it.withoutPodcast(feedUrl) }

    fun setChannel(feedUrl: String, channelId: String, assigned: Boolean) =
        mutate { it.withChannel(feedUrl, channelId, assigned) }

    /** Doesn't change what's queued, so downloads are left alone. */
    fun setSpeed(feedUrl: String, speed: Float) =
        mutate(syncDownloads = false) { it.withSpeed(feedUrl, speed) }

    /** Reorders the queue, so downloads follow the new up next. */
    fun setOrder(order: PodcastOrder) = mutate { it.withOrder(order) }

    fun setPriority(feedUrl: String, priority: Int) =
        mutate { it.withPriority(feedUrl, priority) }

    /** Only where episodes start, so downloads are left alone. */
    fun setSkipIntro(feedUrl: String, seconds: Int) =
        mutate(syncDownloads = false) { it.withSkipIntro(feedUrl, seconds) }

    /** On, it may remove episodes (see [PodcastLibrary.withSyncWithFeed]), so downloads follow. */
    fun setSyncWithFeed(feedUrl: String, on: Boolean) =
        mutateRemoving { it.withSyncWithFeed(feedUrl, on, clock()) }

    /** Doesn't change what's queued, so downloads are left alone. */
    fun setPauseMusic(feedUrl: String, pause: Boolean) =
        mutate(syncDownloads = false) { it.withPauseMusic(feedUrl, pause) }

    fun setPlayed(episodeId: String, played: Boolean) = mutate { it.withPlayed(episodeId, played) }

    /**
     * Swiped away in Up next: played, so its download is deleted on the next sync (a folder show's
     * file is the user's own and stays), and taken off the air if it's playing.
     */
    fun discard(episodeId: String) {
        if (_library.value.episode(episodeId) == null) return
        setPlayed(episodeId, true)
        _discarded.tryEmit(episodeId)
    }

    fun markOlderPlayed(episodeId: String) = mutate { it.withOlderPlayed(episodeId) }

    /** Resume point; doesn't change what's queued, so downloads are left alone. */
    fun savePosition(episodeId: String, positionMs: Long) =
        mutate(syncDownloads = false) { it.withPosition(episodeId, positionMs) }

    /** The player's own length for an episode whose feed gave none; no-op when one is known. */
    fun learnDuration(episodeId: String, durationMs: Long) =
        mutate(syncDownloads = false) { it.withDuration(episodeId, durationMs) }

    /** Playing: the resume point, and the episode joins the history. */
    fun onAir(episodeId: String, positionMs: Long) =
        mutate(syncDownloads = false) { it.withPosition(episodeId, positionMs).withHeard(episodeId, clock()) }

    /** Played to the end: played, and in the history. */
    fun finished(episodeId: String) = mutate { it.withPlayed(episodeId, true).withHeard(episodeId, clock()) }

    /**
     * Streaming [episodeId] failed with HTTP [status]. If that means the file is gone and the
     * episode has dropped off its feed, it's dropped ([PodcastLibrary.withAudioGone]).
     */
    fun audioFailed(episodeId: String, status: Int) {
        if (HttpStatus.meansGone(status)) mutate { it.withAudioGone(episodeId, clock()) }
    }

    /** The local copy if it's on the device, otherwise the feed's URL (streamed; for a folder show, the file itself). */
    fun playableUri(episode: Episode): String {
        val file = downloader.file(episode.id)
        return if (episode.id in downloader.downloaded.value && file.exists()) "file://${file.absolutePath}" else episode.audioUrl
    }

    /**
     * [mutate] for a change that can remove episodes ("Keep in sync with the feed"): one removed
     * while on air goes off, as if discarded. Only episodes heard in the last 24 hours can be on
     * air (playback marks them every 15 s), so only those are announced.
     */
    private fun mutateRemoving(change: (PodcastLibrary) -> PodcastLibrary) {
        val before = _library.value
        mutate(change = change)
        val after = _library.value
        if (after === before) return
        before.history(clock()).filter { after.episode(it.id) == null }.forEach { _discarded.tryEmit(it.id) }
    }

    private fun mutate(syncDownloads: Boolean = true, change: (PodcastLibrary) -> PodcastLibrary) {
        val before = _library.value
        _library.update(change)
        if (_library.value == before) return
        scope.launch(ioDispatcher) {
            writeLock.withLock { runCatching { store.write(_library.value) } }
        }
        if (syncDownloads) downloadRequests.trySend(Unit)
    }

    companion object {
        /** A feed fetched this recently isn't fetched again before an episode plays. */
        const val FEED_CHECK_FRESH_MS = 5 * 60 * 1000L
    }
}
