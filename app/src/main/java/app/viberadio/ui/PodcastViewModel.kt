package app.viberadio.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.viberadio.R
import app.viberadio.VibeRadioApp
import app.viberadio.dial.ChannelLineup
import app.viberadio.dial.ChannelNamesRepository
import app.viberadio.podcasts.FeedParseException
import app.viberadio.podcasts.LocalFeeds
import app.viberadio.podcasts.PodcastLibrary
import app.viberadio.podcasts.PodcastRepository
import app.viberadio.podcasts.PodcastRepository.SubscribeResult
import app.viberadio.podcasts.PodcastPriority
import app.viberadio.podcasts.PodcastSkipIntro
import app.viberadio.podcasts.PodcastSpeeds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PodcastUiState(
    val loaded: Boolean = false,
    val upNext: List<EpisodeUi> = emptyList(),
    /** Episodes on air in the last 24 hours, most recent first. */
    val history: List<EpisodeUi> = emptyList(),
    val shows: List<ShowUi> = emptyList(),
    val add: AddFeed = AddFeed(),
    /** What the podcast-only channel is called on the dial (The Voice, unless renamed). */
    val voiceName: String = "",
)

data class ShowUi(
    val feedUrl: String,
    val title: String,
    /** A folder on the device (Settings → Podcasts → Podcast folder) rather than a feed: it can't be removed here. */
    val local: Boolean,
    /** Every named channel, checked where the show plays on it (#18). */
    val channels: List<ChannelChoiceUi>,
    /** "Pause music": the show's episodes play by themselves, with the music paused (#2). */
    val pauseMusic: Boolean,
    val unplayed: Int,
    /** Playback speed for all of this show's episodes, one of [PodcastSpeeds.STEPS]. */
    val speed: Float,
    /** Queue priority, lower plays first; within [PodcastPriority.MIN]..[PodcastPriority.MAX]. */
    val priority: Int,
    /** "Skip intro": where a fresh episode starts, one of [PodcastSkipIntro.STEPS]; 0 is off. */
    val skipIntroSeconds: Int,
    /** "Keep in sync with the feed": episodes the feed drops are removed, played or not. Web feeds only. */
    val syncWithFeed: Boolean = false,
    /** Newest first. */
    val episodes: List<EpisodeUi>,
    /** When the feed was last fetched (wall clock), 0 if never. */
    val lastRefreshedMs: Long = 0L,
)

/** One channel a show can be put on. */
data class ChannelChoiceUi(val id: String, val name: String, val checked: Boolean)

data class EpisodeUi(
    val id: String,
    val title: String,
    val showTitle: String,
    /** Epoch millis, 0 if unknown. */
    val publishedMs: Long,
    val played: Boolean,
    val downloaded: Boolean,
    val started: Boolean,
    /** When it was last on air (wall clock), null if it hasn't been in the last 24 hours. */
    val heardMs: Long? = null,
    /** Length of the episode, null when the feed gives none. */
    val durationMs: Long? = null,
    /** Resume point, 0 if not started. */
    val positionMs: Long = 0L,
)

/** Everything the episode page (long press in Up next or History) shows. */
data class EpisodeDetailUi(
    val title: String,
    val showTitle: String,
    /** Epoch millis, 0 if unknown. */
    val publishedMs: Long,
    val durationMs: Long?,
    val played: Boolean,
    val downloaded: Boolean,
    /** Resume point, 0 if not started. */
    val positionMs: Long,
    /** When it was last on air (wall clock), null if it hasn't been in the last 24 hours. */
    val heardMs: Long?,
    /** Plain text, null when the feed gives none. */
    val description: String?,
)

data class AddFeed(
    val draft: String = "",
    val adding: Boolean = false,
    @StringRes val error: Int? = null,
)

/**
 * The podcast page (#20): add feeds, choose which channels each show plays on and whether it
 * pauses the music, set each show's playback speed, queue priority and intro skip, and mark episodes played (singly, or a whole back catalogue) before they
 * are ever downloaded.
 */
class PodcastViewModel(application: Application) : AndroidViewModel(application) {

    private val podcasts: PodcastRepository = (application as VibeRadioApp).container.podcastRepository
    private val names: ChannelNamesRepository = (application as VibeRadioApp).container.channelNames
    private val add = MutableStateFlow(AddFeed())
    private val pulled = MutableStateFlow(false)

    /** The time, each minute, so the history ages out while the page is open. */
    private val minutes = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(60_000)
        }
    }
    private val libraryNow = combine(podcasts.library, minutes) { library, now -> library to now }

    /** A pull-to-refresh is in progress: the page shows the indicator until it ends. */
    val refreshing: StateFlow<Boolean> = pulled.asStateFlow()

    val uiState: StateFlow<PodcastUiState> =
        combine(podcasts.loaded, libraryNow, podcasts.downloaded, add, names.names) { loaded, (library, now), downloaded, addFeed, channelNames ->
            PodcastUiState(
                loaded = loaded,
                upNext = library.upNext(UP_NEXT_COUNT).map { library.ui(it.id, downloaded) },
                history = library.history(now).map { library.ui(it.id, downloaded) },
                shows = library.podcasts.map { show ->
                    val episodes = library.episodesOf(show.feedUrl).map { library.ui(it.id, downloaded) }
                    ShowUi(
                        feedUrl = show.feedUrl,
                        title = show.title,
                        local = LocalFeeds.isLocal(show.feedUrl),
                        channels = ChannelLineup.ids.map { id ->
                            ChannelChoiceUi(id, channelNames.of(id).orEmpty(), checked = id in show.channels)
                        },
                        pauseMusic = show.pauseMusic,
                        unplayed = episodes.count { !it.played },
                        speed = show.speed,
                        priority = show.priority,
                        skipIntroSeconds = show.skipIntroSeconds,
                        syncWithFeed = show.syncWithFeed,
                        episodes = episodes,
                        lastRefreshedMs = show.lastRefreshedMs,
                    )
                },
                add = addFeed,
                voiceName = channelNames.of(ChannelLineup.VOICE).orEmpty(),
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PodcastUiState())

    fun onDraftChange(text: String) {
        add.value = add.value.copy(draft = text, error = null)
    }

    fun addFeed() {
        val draft = add.value.draft
        if (draft.isBlank() || add.value.adding) return
        add.value = add.value.copy(adding = true, error = null)
        viewModelScope.launch {
            add.value = when (val result = podcasts.subscribe(draft)) {
                is SubscribeResult.Added -> AddFeed()
                is SubscribeResult.AlreadySubscribed -> AddFeed(draft = draft, error = R.string.add_feed_already)
                SubscribeResult.InvalidUrl -> AddFeed(draft = draft, error = R.string.add_feed_invalid)
                is SubscribeResult.Failed -> AddFeed(
                    draft = draft,
                    error = if (result.error is FeedParseException) R.string.add_feed_not_a_feed else R.string.add_feed_unreachable,
                )
            }
        }
    }

    fun setChannel(feedUrl: String, channelId: String, on: Boolean) = podcasts.setChannel(feedUrl, channelId, on)

    fun setPauseMusic(feedUrl: String, on: Boolean) = podcasts.setPauseMusic(feedUrl, on)

    fun setSyncWithFeed(feedUrl: String, on: Boolean) = podcasts.setSyncWithFeed(feedUrl, on)

    fun setSpeed(feedUrl: String, speed: Float) = podcasts.setSpeed(feedUrl, speed)

    fun setPriority(feedUrl: String, priority: Int) = podcasts.setPriority(feedUrl, priority)

    fun setSkipIntro(feedUrl: String, seconds: Int) = podcasts.setSkipIntro(feedUrl, seconds)

    fun togglePlayed(episode: EpisodeUi) = podcasts.setPlayed(episode.id, !episode.played)

    fun discard(episode: EpisodeUi) = podcasts.discard(episode.id)

    fun markOlderPlayed(episode: EpisodeUi) = podcasts.markOlderPlayed(episode.id)

    fun remove(feedUrl: String) = podcasts.unsubscribe(feedUrl)

    /** Moves a show to a new feed link; [onDone] gets null on success, else the message to show. */
    fun changeFeedUrl(feedUrl: String, input: String, onDone: (error: Int?) -> Unit) {
        viewModelScope.launch {
            onDone(
                when (val result = podcasts.changeFeedUrl(feedUrl, input)) {
                    is SubscribeResult.Added -> null
                    is SubscribeResult.AlreadySubscribed -> R.string.add_feed_already
                    SubscribeResult.InvalidUrl -> R.string.add_feed_invalid
                    is SubscribeResult.Failed ->
                        if (result.error is FeedParseException) R.string.add_feed_not_a_feed else R.string.add_feed_unreachable
                },
            )
        }
    }

    /** Pull to refresh: checks every feed now, however recently it was checked. */
    fun refresh() {
        if (pulled.value) return
        pulled.value = true
        viewModelScope.launch {
            try {
                podcasts.refresh()
                // A refresh already running (the one on resume) makes ours a no-op: wait for it instead.
                podcasts.refreshing.first { !it }
            } finally {
                pulled.value = false
            }
        }
    }

    /** [episodeId]'s details, following the library; null once the episode is gone. */
    fun episodeDetail(episodeId: String): Flow<EpisodeDetailUi?> =
        combine(podcasts.library, podcasts.downloaded) { library, downloaded ->
            library.episode(episodeId)?.let { episode ->
                val ui = library.ui(episodeId, downloaded)
                EpisodeDetailUi(
                    title = episode.title,
                    showTitle = ui.showTitle,
                    publishedMs = episode.publishedMs,
                    durationMs = episode.durationMs,
                    played = ui.played,
                    downloaded = ui.downloaded,
                    positionMs = library.positions[episodeId] ?: 0L,
                    heardMs = ui.heardMs,
                    description = episode.description,
                )
            }
        }

    /** Checks feeds at most hourly, when the app comes to the front. */
    fun onResume() {
        viewModelScope.launch { podcasts.refresh(maxAgeMs = REFRESH_AFTER_MS) }
    }

    private fun PodcastLibrary.ui(id: String, downloaded: Set<String>): EpisodeUi {
        val episode = episode(id)!!
        return EpisodeUi(
            id = id,
            title = episode.title,
            showTitle = podcast(episode.feedUrl)?.title.orEmpty(),
            publishedMs = episode.publishedMs,
            played = isPlayed(id),
            // A folder show's files are on the device already.
            downloaded = id in downloaded || LocalFeeds.isLocal(episode.feedUrl),
            started = (positions[id] ?: 0L) > 0L,
            durationMs = episode.durationMs,
            positionMs = positions[id] ?: 0L,
            // Entries past the history window are dropped on the next write, not on read.
            heardMs = heard[id]?.takeIf { it > System.currentTimeMillis() - PodcastLibrary.HISTORY_MS },
        )
    }

    private companion object {
        const val UP_NEXT_COUNT = 5
        const val REFRESH_AFTER_MS = 60 * 60 * 1000L
    }
}
