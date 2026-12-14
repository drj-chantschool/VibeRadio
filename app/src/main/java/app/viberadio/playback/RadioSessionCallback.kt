package app.viberadio.playback

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.viberadio.channels.Channel
import app.viberadio.channels.ChannelRepository
import app.viberadio.dial.ChannelNames
import app.viberadio.dial.Dial
import app.viberadio.feedback.ListeningClock
import app.viberadio.library.Track
import app.viberadio.playback.audio.MixState
import app.viberadio.podcasts.Episode
import app.viberadio.podcasts.PodcastLibrary
import app.viberadio.podcasts.PodcastRepository
import app.viberadio.podcasts.PodcastSpeeds
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Turns channel requests into queues and enforces the radio rules on every controller,
 * including the system media notification and headset buttons: no skip, no seek, no
 * shuffle/repeat toggles. Play/pause and tuning remain, including [ChannelStep]: the
 * notification's channel down/up buttons, which tune the neighbouring station on the dial.
 * Next and previous media keys (Bluetooth headphones and car stereos, wired headsets) do the
 * same: they tune up and down a station rather than skip ([onMediaButtonEvent]).
 *
 * Song channels queue from [StreamPlanner] one song at a time: the current song plus
 * [LOOKAHEAD] more (so the player can preload), topped up each time a song starts. Podcast-only channels queue from the global
 * podcast queue (#19): an episode that plays to the end is marked played everywhere, and the
 * position of a part-played one is saved, so tuning back (or restarting) resumes it. When a
 * podcast-only channel has nothing left it hands over to a music channel at the episode
 * boundary (#4).
 *
 * Episodes play at their show's speed (pitch preserved), songs always at 1x. Speed is set
 * here on the player directly; controllers still can't change it.
 *
 * Every song that becomes the current item is reported to [onSongStarted] with its channel and
 * wall-clock start, which feeds the play history the shuffle weights by and [LiveRadio]'s record
 * of what each channel last aired. [listening] runs while a song is playing.
 *
 * Tuning in to a song channel whose last song would still be on air joins it part-way
 * ([LiveRadio.tuneIn]) with a short fade-in, like tuning in to a real station. That join is a
 * continuation, not a new play, so it isn't reported again.
 *
 * Shows assigned to a song channel (#2) play on it following [PodcastSchedule], with the gap
 * between episodes set by [gapRule]: at track boundaries, or (if the rule allows) part-way
 * through a song once the music has run long enough. A music podcast ("Pause music" on) takes
 * the next song's place in this player's queue and plays by itself, so it always waits for a
 * track boundary; the music resumes after it. Any other show plays over the music on the
 * overlay player ([PodcastOverlay]), which follows this player's play/pause. Tuning in fresh
 * counts as a boundary; joining a song part-way doesn't, unless a podcast was playing when the
 * knob moved (the podcast carries on straight away). The schedule's waits are wall-clock;
 * podcast time for the gap is measured on [onAir], which runs only while this player plays.
 *
 * On a song channel with no episode left for it, when one is due and another station has one
 * queued, the radio retunes there as the song ends ([PodcastHop], at most once an hour).
 */
@OptIn(UnstableApi::class)
class RadioSessionCallback(
    private val repository: ChannelRepository,
    private val podcasts: PodcastRepository,
    private val planner: StreamPlanner,
    private val liveRadio: LiveRadio,
    /** Song listening time; runs only while a song plays. */
    private val listening: ListeningClock? = null,
    private val scope: CoroutineScope,
    /** The user's name for a named channel, or null for a generated one. */
    private val stationName: (channelId: String) -> String? = { null },
    private val onSongStarted: (channelId: String, track: Track, startedAtMs: Long) -> Unit = { _, _, _ -> },
    /** The player's length for a song started (as reported to [onSongStarted]) with no MediaStore length. */
    private val onSongDurationLearned: (channelId: String, startedAtMs: Long, durationMs: Long) -> Unit = { _, _, _ -> },
    /** Each channel the player switches to, by tuning or by fallback (#4); remembered for Bluetooth resume. */
    private val onChannelTuned: (channelId: String) -> Unit = {},
    /** How long the music runs between episodes on a song channel; read as each episode ends. */
    private val gapRule: () -> PodcastGapRule = { PodcastGapRule.DEFAULT },
    /** Podcast scheduling decisions, for diagnostics ([PodcastEventLog]). */
    private val podcastLog: (PodcastEvent) -> Unit = {},
    /** Keeps a music gap still owed across restarts of the service. */
    private val waitStore: PodcastWaitStore? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : MediaSession.Callback, Player.Listener {

    private var player: Player? = null
    private var overlay: PodcastOverlay? = null
    private var currentChannelId: String? = null

    /** A song just started whose MediaStore length is 0, waiting for the player to know its length. */
    private data class LengthWanted(val channelId: String, val mediaId: String, val startedAtMs: Long)
    private var lengthWanted: LengthWanted? = null

    /** When episodes may start on the current song channel. */
    private val schedule = PodcastSchedule(gapRule)

    /** Runs while the session player plays; episodes' played time is measured on it. */
    private val onAir = OnAirClock(SystemClock::elapsedRealtime)

    /** [onAir] when the current episode started, for its played time. */
    private var episodeOnAirStartMs = 0L

    /** The last [PodcastSchedule.dueAtBoundary] answer, so the queue is topped up only when it changes. */
    private var dueAtBoundary = false

    /** The last [noGapAfterCurrentEpisode] answer, likewise, while a music podcast plays by itself. */
    private var followsStraightOn = false

    /** The first item of a fresh tune-in to a song channel is a track boundary. */
    private var tuneBoundary = false

    /** Content length of the episode loaded in this player, once known; for the gap rule. */
    private var currentEpisodeDurationMs = 0L

    /** The episode loaded in the player, or null while a song is playing. */
    private var currentEpisodeId: String? = null

    /** Media IDs of songs the player failed on this run; the planner doesn't pick them again. */
    private val unplayable = HashSet<String>()

    /** Player errors since something last played, to stop recovery looping on a channel that can't play. */
    private var consecutiveFailures = 0

    /** An overlay episode is waiting for its feed to be checked ([startOverlay]). */
    private var overlayFeedCheck = false

    /** Moving to a station with an episode queued when this one has none ([hopTarget]). */
    private val hop = PodcastHop()

    /** Why the last due episode didn't start, so it's logged once per wait, not every check. */
    private var nothingStartedReason: String? = null

    private val handler = Handler(Looper.getMainLooper())

    /** While playing: whether an episode should start part-way through the song, or be queued after it. */
    private val scheduleTick = object : Runnable {
        override fun run() {
            checkSchedule()
            handler.postDelayed(this, SCHEDULE_CHECK_INTERVAL_MS)
        }
    }
    private val positionTick = object : Runnable {
        override fun run() {
            savePosition(onAir = true)
            overlay?.savePosition(onAir = true)
            checkFeedBeforeNextEpisode()
            listening?.checkpoint()
            handler.postDelayed(this, POSITION_SAVE_INTERVAL_MS)
        }
    }

    /**
     * The media ID of a song being joined part-way by live-radio resume, until it becomes current.
     * It keeps its original start, so it isn't reported as a new play.
     */
    private var joiningMediaId: String? = null

    /** Fades in a song joined part-way. */
    private var fade: FadeIn? = null

    private data class Queue(
        val channelId: String,
        val items: List<MediaItem>,
        val startPositionMs: Long = C.TIME_UNSET,
        /** The first item is a song joined part-way (live-radio resume). */
        val joined: Boolean = false,
        /**
         * An episode may start with the first item on a song channel: it starts at a track
         * boundary, or a podcast was playing when the knob moved (it carries on without a wait).
         */
        val boundary: Boolean = false,
    )

    /**
     * [overlayPlayer] plays podcasts over the music on song channels. It must not handle audio
     * focus itself: it follows [player]'s play/pause.
     */
    fun attach(
        player: Player,
        overlayPlayer: Player? = null,
        mix: MixState = MixState(),
        overlayEpisode: MutableStateFlow<String?> = MutableStateFlow(null),
    ) {
        this.player = player
        player.addListener(this)
        fade = FadeIn(player, handler)
        overlay = overlayPlayer?.let {
            PodcastOverlay(
                player = it,
                podcasts = podcasts,
                mix = mix,
                fade = FadeIn(it, handler),
                episode = overlayEpisode,
                onEnded = ::onOverlayEnded,
                // Not marked played; it's tried again at the next boundary.
                onFailed = ::onOverlayFailed,
            )
        }
        log(PodcastEvent.Kind.SERVICE_START, detail = "rule=${gapRule().id} overlay=${overlay != null}")
        waitStore?.read()?.let {
            schedule.restore(it)
            logWait("restored")
        }
        scope.launch {
            podcasts.library.collect {
                syncPodcastQueue(it)
                applySpeed()
                overlay?.let { overlay -> overlay.episodeId?.let { id -> overlay.setSpeed(it.speedOf(id)) } }
                // Posted: assignments and "Pause music" can change what's due next.
                handler.post(::topUpSongQueue)
            }
        }
        scope.launch { podcasts.discarded.collect { handler.post { onEpisodeDiscarded(it) } } }
    }

    /** Call before releasing the players. */
    fun detach() {
        log(PodcastEvent.Kind.SERVICE_STOP, currentEpisodeId ?: overlay?.episodeId)
        savePosition()
        overlay?.stop()
        overlay?.release()
        overlay = null
        listening?.stop()
        onAir.stop()
        handler.removeCallbacks(positionTick)
        handler.removeCallbacks(scheduleTick)
        fade?.stop()
        fade = null
        player?.removeListener(this)
        player = null
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        val commands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
            .removeAll(*FORBIDDEN_COMMANDS)
            .build()
        val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
            .add(ChannelStep.DOWN)
            .add(ChannelStep.UP)
            .build()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailablePlayerCommands(commands)
            .setAvailableSessionCommands(sessionCommands)
            .build()
    }

    /** [ChannelStep]: tunes the next or previous station on the dial and plays it, as the knob does. */
    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        val delta = when (customCommand.customAction) {
            ChannelStep.DOWN.customAction -> -1
            ChannelStep.UP.customAction -> 1
            else -> return failed(SessionError(SessionError.ERROR_NOT_SUPPORTED, "Unknown command"))
        }
        if (player == null) return failed(SessionError(SessionError.ERROR_INVALID_STATE, "No player"))
        if (!stepChannel(delta)) return failed(SessionError(SessionError.ERROR_BAD_VALUE, "No other channel to tune"))
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    /**
     * Next and previous media keys (Bluetooth AVRCP, wired headsets) tune a station up or down,
     * like [ChannelStep], instead of skipping: the skip commands are stripped from every
     * controller, so without this they would do nothing. Held keys repeat; only the first press
     * counts, so holding the button doesn't spin the dial. Every other key keeps Media3's handling.
     */
    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent,
    ): Boolean {
        val event = mediaKeyEvent(intent) ?: return false
        val delta = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> 1
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -1
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) stepChannel(delta)
        return true
    }

    /** Tunes the station [delta] steps along the dial, wrapping ([Dial.step]), and plays it, as the knob does. */
    private fun stepChannel(delta: Int): Boolean {
        val player = player ?: return false
        // Only the order matters here, not the names.
        val library = podcasts.library.value
        val songIds = songChannels().mapTo(HashSet()) { it.id }
        // A podcast-only channel with nothing queued would only hand over to the fallback song
        // channel, restarting it with a fresh song: step past it instead.
        val stations = Dial.stations(songChannels(), library.channelIds, ChannelNames(emptyMap()))
            .filter { it.id in songIds || library.queue(it.id).isNotEmpty() }
        val target = Dial.step(stations, currentChannelId, delta)?.id ?: return false
        tuneAfterFeedCheck(target) { queue ->
            if (queue != null) {
                player.setMediaItems(queue.items, 0, queue.startPositionMs)
                player.prepare()
                player.play()
            }
        }
        return true
    }

    private fun mediaKeyEvent(intent: Intent): KeyEvent? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }

    private fun failed(error: SessionError): ListenableFuture<SessionResult> = Futures.immediateFuture(SessionResult(error))

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val channelId = mediaItems.singleOrNull()?.let(ChannelRequest::channelId)
            ?: return Futures.immediateFailedFuture(IllegalArgumentException("Expected a single channel request"))
        val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        tuneAfterFeedCheck(channelId) { queue ->
            if (queue == null) {
                result.setException(IllegalArgumentException("Unknown channel, or a newer tune came first"))
            } else {
                result.set(MediaSession.MediaItemsWithStartPosition(queue.items, 0, queue.startPositionMs))
            }
        }
        return result
    }

    /** Counts tunes, so one still waiting for a feed check gives way to a newer one. */
    private var tuneGeneration = 0

    /**
     * [tune]s to [channelId] and hands [onTuned] the queue (null for an unknown channel). If the
     * channel would start with an episode whose feed needs checking ([feedCheckOnTune]), the tune
     * waits for that first; if the check removed it, the episode now first is checked in turn
     * (another show's feed: one feed removes all its own dropped episodes at once), all within
     * [FEED_CHECK_WAIT_MS]. A newer tune meanwhile wins, and this one gets null.
     */
    private fun tuneAfterFeedCheck(channelId: String, fresh: Boolean = false, onTuned: (Queue?) -> Unit) {
        val generation = ++tuneGeneration
        val check = feedCheckOnTune(channelId)
        if (check == null) {
            onTuned(tune(channelId, fresh))
            return
        }
        scope.launch {
            val deadline = clock() + FEED_CHECK_WAIT_MS
            var next: Pair<String, Job>? = check
            while (next != null && generation == tuneGeneration) {
                val leftMs = deadline - clock()
                if (leftMs <= 0) break
                awaitFeedCheck(next.first, next.second, path = "tune", timeoutMs = leftMs)
                // Null once the first episode's show has just been checked, so this ends.
                next = feedCheckOnTune(channelId)
            }
            onTuned(if (generation == tuneGeneration) tune(channelId, fresh) else null)
        }
    }

    /**
     * The feed check to wait for before tuning to [channelId]: the episode it would start with right
     * away (a podcast-only channel's first, or a music podcast due on a song channel), when its show
     * is kept in sync with its feed and the feed is stale. Overlay episodes are checked as they start.
     */
    private fun feedCheckOnTune(channelId: String): Pair<String, Job>? {
        val library = podcasts.library.value
        val first = library.queue(channelId).firstOrNull() ?: return null
        if (repository.channel(channelId) != null) {
            val podcastPlaying = overlay?.isActive == true || currentEpisodeId != null
            val soloDue = overlay != null && library.pausesMusic(first.id) && schedule.dueOnRetune(clock(), podcastPlaying)
            if (!soloDue) return null
        }
        return podcasts.checkFeedBeforePlaying(first.id)?.let { first.id to it }
    }

    /** Waits up to [timeoutMs] for [job], then logs how it went. Playback goes ahead either way. */
    private suspend fun awaitFeedCheck(episodeId: String, job: Job, path: String, timeoutMs: Long = FEED_CHECK_WAIT_MS) {
        val startedMs = clock()
        val finished = withTimeoutOrNull(timeoutMs) { job.join() } != null
        val removed = podcasts.library.value.episode(episodeId) == null
        log(PodcastEvent.Kind.FEED_CHECK, episodeId, "path=$path waited_ms=${clock() - startedMs} finished=$finished removed=$removed")
    }

    /** Checks [episodeId]'s feed without holding anything up; if it's gone, the queue follows the library. */
    private fun checkFeedAhead(episodeId: String, path: String) {
        val job = podcasts.checkFeedBeforePlaying(episodeId) ?: return
        log(PodcastEvent.Kind.FEED_CHECK, episodeId, "path=$path ahead=true")
        job.invokeOnCompletion {
            handler.post {
                val removed = podcasts.library.value.episode(episodeId) == null
                log(PodcastEvent.Kind.FEED_CHECK, episodeId, "path=$path ahead=true finished=true removed=$removed")
                // The episode that moved up in its place gets its check now, not at the next tick.
                if (removed && path == NEXT_EPISODE_PATH) checkFeedBeforeNextEpisode()
            }
        }
    }

    /**
     * On a podcast-only channel, shortly before the playing episode ends: checks the next queued
     * episode's feed, so one its feed has dropped leaves the queue before it comes up. The next
     * episode is read from the library, which the player's queue follows, so one just removed is
     * passed over even before the queue catches up.
     */
    private fun checkFeedBeforeNextEpisode() {
        val player = player ?: return
        val channelId = currentChannelId ?: return
        if (currentEpisodeId == null || repository.channel(channelId) != null) return
        if (player.duration == C.TIME_UNSET) return
        val speed = player.playbackParameters.speed.takeIf { it > 0f } ?: 1f
        val remainingMs = ((player.duration - player.currentPosition) / speed).toLong()
        if (remainingMs > FEED_CHECK_AHEAD_MS) return
        val next = podcasts.library.value.queue(channelId).firstOrNull { it.id != currentEpisodeId } ?: return
        checkFeedAhead(next.id, path = NEXT_EPISODE_PATH)
    }

    /**
     * Switches to [channelId] and returns the queue to put on the player, or null for an unknown
     * channel. Call before the player gets the new items. [fresh]: a song channel starts at a
     * track boundary with fresh picks rather than joining its last song ([tuneIn]).
     */
    private fun tune(channelId: String, fresh: Boolean = false): Queue? {
        val podcastPlaying = overlay?.isActive == true || currentEpisodeId != null
        val now = clock()
        val queue = tuneIn(channelId, podcastPlaying, podcastDue = schedule.dueOnRetune(now, podcastPlaying), fresh = fresh)
            ?: return null
        // Still on the old item here, so this keeps the place in an episode being tuned away from.
        savePosition()
        overlay?.episodeId?.let { log(PodcastEvent.Kind.STOP, it, "mode=overlay cause=tune") }
        overlay?.stop()
        schedule.retune(now, podcastPlaying, playedMs = episodePlayedMs())
        tuneBoundary = queue.boundary
        currentChannelId = queue.channelId
        onChannelTuned(queue.channelId)
        val first = if (EpisodeMediaId.episodeId(queue.items.firstOrNull()) != null) "episode" else "song"
        log(
            PodcastEvent.Kind.TUNE,
            detail = "joined=${queue.joined} boundary=${queue.boundary} podcast_playing=$podcastPlaying first=$first " +
                "song_channel=${repository.channel(queue.channelId) != null}",
        )
        logWait("tune")
        if (queue.joined) {
            joiningMediaId = queue.items.first().mediaId
            // Started as the queue is handed over, before the joined song loads.
            fade?.start()
        } else {
            joiningMediaId = null
            fade?.stop()
        }
        return queue
    }

    /** Arbitrary item additions would let a controller build its own playlist. */
    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
    ): ListenableFuture<MutableList<MediaItem>> =
        Futures.immediateFailedFuture(UnsupportedOperationException("Tune a channel instead"))

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val previous = currentEpisodeId
        val auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        if (previous != null && auto) podcasts.finished(previous)
        val previousDurationMs = currentEpisodeDurationMs
        currentEpisodeId = EpisodeMediaId.episodeId(mediaItem)
        currentEpisodeDurationMs = 0
        // An episode reached mid-queue can't carry a start position: pick up where it was left,
        // or past its show's intro.
        currentEpisodeId?.takeIf { auto }?.let { episodeId ->
            podcasts.library.value.startPositionOf(episodeId)?.let { start ->
                handler.post { if (currentEpisodeId == episodeId) player?.seekTo(start) }
            }
        }
        if (mediaItem != null) onSongChannelTransition(endedEpisode = previous.takeIf { auto }, endedDurationMs = previousDurationMs, auto = auto)
        // Posted, not called inline: changing player state inside this callback gets folded into
        // the same session update as the transition, and controllers can miss the transition.
        handler.post(::applySpeed)
        handler.post(::topUpSongQueue)
        syncListening()
        val joined = mediaItem != null && mediaItem.mediaId == joiningMediaId
        joiningMediaId = null
        lengthWanted = null
        if (joined) return
        val channelId = mediaItem?.mediaMetadata?.extras?.getString(ChannelRequest.EXTRA_CHANNEL_ID) ?: return
        val track = songTrack(channelId, mediaItem) ?: return
        val startedAtMs = clock()
        onSongStarted(channelId, track, startedAtMs)
        if (track.durationMs <= 0) {
            lengthWanted = LengthWanted(channelId, mediaItem.mediaId, startedAtMs)
            handler.post(::reportSongLength)
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) = reportSongLength()

    /** Hands the player's length of a song MediaStore gave none for to live-radio resume, once known. */
    private fun reportSongLength() {
        val wanted = lengthWanted ?: return
        val player = player ?: return
        if (player.currentMediaItem?.mediaId != wanted.mediaId) return
        val durationMs = player.duration
        if (durationMs == C.TIME_UNSET || durationMs <= 0) return
        lengthWanted = null
        onSongDurationLearned(wanted.channelId, wanted.startedAtMs, durationMs)
    }

    /** The library track behind a queued song item, or null for episodes and stale items. */
    private fun songTrack(channelId: String, item: MediaItem): Track? =
        repository.channel(channelId)?.tracks?.firstOrNull { it.mediaId == item.mediaId }

    /**
     * Podcast scheduling at a transition on a song channel (#2). An episode in this player is a
     * music podcast playing by itself; a song after one is the music resuming, not a boundary.
     */
    private fun onSongChannelTransition(endedEpisode: String?, endedDurationMs: Long, auto: Boolean) {
        val channelId = currentChannelId ?: return
        if (repository.channel(channelId) == null) return
        val boundary = tuneBoundary
        tuneBoundary = false
        val episodeId = currentEpisodeId
        val now = clock()
        when {
            episodeId != null -> {
                // A music podcast straight after another (no gap owed): the first one's end counts.
                if (endedEpisode != null) {
                    schedule.episodeEnded(endedDurationMs, episodePlayedMs(), now)
                    log(PodcastEvent.Kind.END, endedEpisode, "mode=solo content_ms=$endedDurationMs")
                    logWait("episode_ended")
                }
                episodeStarted(now)
                nothingStartedReason = null
                val saved = podcasts.library.value.startPositionOf(episodeId)
                val trigger = when {
                    endedEpisode != null -> "after_episode"
                    auto -> "boundary"
                    else -> "tune"
                }
                log(PodcastEvent.Kind.START, episodeId, "mode=solo trigger=$trigger resume_ms=${saved ?: 0}")
            }
            endedEpisode != null -> {
                schedule.episodeEnded(endedDurationMs, episodePlayedMs(), now)
                log(PodcastEvent.Kind.END, endedEpisode, "mode=solo content_ms=$endedDurationMs")
                logWait("episode_ended")
                // The rule may want the next episode straight away, over this song.
                handler.post(::checkSchedule)
            }
            auto -> {
                val due = schedule.songBoundary(now)
                if (hasShows(channelId)) log(PodcastEvent.Kind.BOUNDARY, detail = "due=$due ${schedule.describe(now)}")
                if (due) startOverlay(channelId, trigger = "boundary")
            }
            // A gap still owed from before the tune is waited out.
            boundary -> if (schedule.songBoundary(now)) startOverlay(channelId, trigger = "tune")
        }
    }

    /**
     * Between boundaries on a song channel: starts the next episode over the song once the gap
     * rule says it can't wait for the song to end, and re-queues when whether one is due at the
     * song's end changes (a music podcast takes the next song's place). While a music podcast
     * plays by itself, re-queues when whether the next one follows it straight on changes.
     */
    private fun checkSchedule() {
        val channelId = currentChannelId ?: return
        if (repository.channel(channelId) == null) return
        if (currentEpisodeId != null) {
            if (noGapAfterCurrentEpisode() != followsStraightOn) topUpSongQueue()
            return
        }
        val now = clock()
        val songEndsAt = songEndsAt(now)
        if (schedule.startMidSong(now, songEndsAt)) startOverlay(channelId, trigger = "mid_song")
        val due = schedule.dueAtBoundary(songEndsAt)
        if (due != dueAtBoundary) {
            dueAtBoundary = due
            topUpSongQueue()
        }
    }

    /**
     * Whether the music podcast playing by itself will leave no gap when it ends (its played time
     * by then: so far, plus what's left at its speed), so a music podcast can follow it straight on.
     */
    private fun noGapAfterCurrentEpisode(): Boolean {
        val player = player ?: return false
        if (currentEpisodeId == null || player.currentMediaItem == null) return false
        val durationMs = player.duration
        if (durationMs == C.TIME_UNSET || durationMs <= 0) return false
        val leftMs = (durationMs - player.currentPosition).coerceAtLeast(0)
        val speed = player.playbackParameters.speed.takeIf { it > 0f } ?: 1f
        return schedule.noGapAfterEpisode(durationMs, episodePlayedMs() + (leftMs / speed).roundToLong())
    }

    /** When the song playing ends, on the wall clock; null if its length isn't known yet. */
    private fun songEndsAt(now: Long): Long? {
        val player = player ?: return null
        if (player.currentMediaItem == null || player.duration == C.TIME_UNSET) return null
        return now + (player.duration - player.currentPosition).coerceAtLeast(0)
    }

    /** The next episode for [channelId] that isn't already playing somewhere. */
    private fun nextEpisode(channelId: String): Episode? =
        podcasts.library.value.queue(channelId).firstOrNull { it.id != currentEpisodeId && it.id != overlay?.episodeId }

    /**
     * Starts the next episode over the music, unless it's a music podcast (queued solo instead).
     * [trigger] says what made it due, for the log.
     */
    private fun startOverlay(channelId: String, trigger: String) {
        val player = player ?: return
        val overlay = overlay ?: return
        if (overlay.isActive || overlayFeedCheck) return
        val library = podcasts.library.value
        val episode = nextEpisode(channelId) ?: return nothingStarted("queue_empty", trigger, null)
        if (library.pausesMusic(episode.id)) return nothingStarted("pause_music_waits_for_boundary", trigger, episode.id)
        val check = podcasts.checkFeedBeforePlaying(episode.id)
        if (check != null) {
            // Its feed first: the music plays on meanwhile, then whatever is next goes on (this
            // episode, or the one after if the feed dropped it). The check is done by then, so
            // this doesn't come back here.
            overlayFeedCheck = true
            scope.launch {
                awaitFeedCheck(episode.id, check, path = "overlay")
                overlayFeedCheck = false
                if (currentChannelId == channelId && currentEpisodeId == null) startOverlay(channelId, "${trigger}_after_feed_check")
            }
            return
        }
        episodeStarted(clock())
        nothingStartedReason = null
        val item = episodeItem(library, episode.id, channelId)
        // A folder show's episodes are files too (content://), even though nothing downloaded them.
        val streamed = item.localConfiguration?.uri?.scheme !in setOf<String?>("file", "content")
        val playWhenReady = shouldPlay(player)
        overlay.start(
            item = item,
            episodeId = episode.id,
            startPositionMs = library.startPositionOf(episode.id),
            speed = library.speedOf(episode.id),
            playWhenReady = playWhenReady,
        )
        log(
            PodcastEvent.Kind.START,
            episode.id,
            "mode=overlay trigger=$trigger resume_ms=${library.startPositionOf(episode.id) ?: 0} streamed=$streamed " +
                "speed=${library.speedOf(episode.id)} play_when_ready=$playWhenReady",
        )
    }

    private fun nothingStarted(reason: String, trigger: String, episodeId: String?) {
        val channelId = currentChannelId ?: return
        // A channel no show is on has nothing to report.
        if (reason == nothingStartedReason || !hasShows(channelId)) return
        nothingStartedReason = reason
        val queued = podcasts.library.value.queue(channelId).size
        log(PodcastEvent.Kind.NOTHING_STARTED, episodeId, "reason=$reason trigger=$trigger queue_size=$queued")
    }

    private fun onOverlayEnded(episodeId: String, durationMs: Long) {
        schedule.episodeEnded(durationMs, episodePlayedMs(), clock())
        log(PodcastEvent.Kind.END, episodeId, "mode=overlay content_ms=$durationMs")
        logWait("episode_ended")
        handler.post(::topUpSongQueue)
        // The rule may want the next episode straight away, over this song.
        handler.post(::checkSchedule)
    }

    /**
     * [episodeId] was thrown out on the podcast page (already marked played): if it's on air, it
     * goes off now, as if it had ended. Over the music, the music carries on and the gap rule
     * counts what was heard; in the session player, the next queued item starts (the next episode
     * at its start point, or the songs after a music podcast), else the queue is refilled.
     */
    private fun onEpisodeDiscarded(episodeId: String) {
        val overlay = overlay
        if (overlay != null && overlay.episodeId == episodeId) {
            val durationMs = overlay.discard()
            schedule.episodeEnded(durationMs, episodePlayedMs(), clock())
            log(PodcastEvent.Kind.END, episodeId, "mode=overlay discarded=true content_ms=$durationMs")
            logWait("episode_discarded")
            handler.post(::topUpSongQueue)
            return
        }
        val player = player ?: return
        if (currentEpisodeId != episodeId || EpisodeMediaId.episodeId(player.currentMediaItem) != episodeId) return
        // Stopped or finished: nothing on air to take off.
        if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) return
        val songChannel = currentChannelId?.let { repository.channel(it) }
        if (!player.hasNextMediaItem()) {
            // Ends it the way the last item in the queue ends (a music podcast's gap included).
            // Nothing to follow it (no song channel to fall back to): it stops.
            if (!queueEnded(episodeId, play = false)) player.stop()
            return
        }
        if (songChannel != null) {
            // A music podcast playing by itself: the songs after it are its gap. The seek isn't an
            // automatic transition, so the end is reported here.
            schedule.episodeEnded(currentEpisodeDurationMs, episodePlayedMs(), clock())
            logWait("episode_discarded")
        }
        log(PodcastEvent.Kind.END, episodeId, "mode=${if (songChannel != null) "solo" else "channel"} discarded=true content_ms=$currentEpisodeDurationMs")
        val next = player.currentMediaItemIndex + 1
        val nextEpisode = EpisodeMediaId.episodeId(player.getMediaItemAt(next))
        val start = nextEpisode?.let { podcasts.library.value.startPositionOf(it) } ?: 0L
        player.seekTo(next, start)
    }

    private fun onOverlayFailed(episodeId: String, error: PlaybackException) {
        schedule.episodeFailed(clock())
        log(PodcastEvent.Kind.FAIL, episodeId, "mode=overlay ${errorDetail(error)}")
        logWait("failed")
        // Before the top-up, so an episode whose file is gone isn't picked again.
        error.httpStatus()?.let { podcasts.audioFailed(episodeId, it) }
        handler.post(::topUpSongQueue)
    }

    override fun onPlayerError(error: PlaybackException) {
        log(PodcastEvent.Kind.PLAYER_ERROR, currentEpisodeId, errorDetail(error))
        val failed = player?.currentMediaItem
        if (failed != null && currentEpisodeId == null) unplayable += failed.mediaId
        val failedEpisode = currentEpisodeId
        val status = error.httpStatus()
        // Posted: the player is still inside this callback. The episode is moved off first, then
        // dropped if its file is gone, so the queue sync never sees it as current.
        handler.post {
            recoverFromError(failed)
            if (failedEpisode != null && status != null) podcasts.audioFailed(failedEpisode, status)
        }
    }

    /**
     * A failed item leaves the session player idle while the overlay, which only follows
     * play/pause, carries on: the podcast would play over silence. A song that can't be decoded
     * (e.g. WMA, which Android has no decoder for) is remembered for this run and replaced by
     * fresh picks without it; a failed episode moves on to the next queued item. Gives up after
     * [MAX_CONSECUTIVE_FAILURES] in a row, so a channel of nothing but unplayable files doesn't loop.
     */
    private fun recoverFromError(failed: MediaItem?) {
        val player = player ?: return
        if (failed == null || player.currentMediaItem?.mediaId != failed.mediaId) return
        if (++consecutiveFailures > MAX_CONSECUTIVE_FAILURES) return
        val channelId = currentChannelId ?: return
        val channel = songChannel(channelId)
        if (channel != null && EpisodeMediaId.episodeId(failed) == null) {
            if (channel.tracks.isEmpty()) return
            val queue = songQueue(channel)
            joiningMediaId = null
            fade?.stop()
            player.setMediaItems(queue.items, 0, C.TIME_UNSET)
        } else if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
        } else {
            return
        }
        player.prepare()
        player.play()
    }

    private fun hasShows(channelId: String): Boolean = channelId in podcasts.library.value.channelIds

    private fun errorDetail(error: PlaybackException): String = "error=${error.errorCodeName} message=${error.message}"

    private fun log(kind: PodcastEvent.Kind, episodeId: String? = null, detail: String = "") {
        podcastLog(PodcastEvent(clock(), onAir.now(), currentChannelId, kind.id, episodeId, detail))
    }

    /** The schedule's new wait, after [cause]. Also saved, so a restart keeps a gap still owed. */
    private fun logWait(cause: String) {
        nothingStartedReason = null
        log(PodcastEvent.Kind.WAIT, detail = "cause=$cause rule=${gapRule().id} ${schedule.describe(clock())}")
        waitStore?.write(schedule.owed)
    }

    private fun episodeStarted(nowMs: Long) {
        episodeOnAirStartMs = onAir.now()
        schedule.episodeStarted(nowMs)
    }

    private fun episodePlayedMs(): Long = (onAir.now() - episodeOnAirStartMs).coerceAtLeast(0)

    /** The overlay plays exactly when this player would be heard (not paused, not lost focus). */
    private fun shouldPlay(player: Player): Boolean =
        player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE

    private fun syncOverlayPlay() {
        val player = player ?: return
        overlay?.setPlayWhenReady(shouldPlay(player))
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = syncOverlayPlay()

    override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) = syncOverlayPlay()

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) consecutiveFailures = 0
        syncListening()
        handler.removeCallbacks(positionTick)
        handler.removeCallbacks(scheduleTick)
        if (isPlaying) {
            onAir.start()
            handler.postDelayed(positionTick, POSITION_SAVE_INTERVAL_MS)
            handler.post(scheduleTick)
        } else {
            onAir.stop()
            savePosition()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val player = player ?: return
        reportSongLength()
        if (currentEpisodeId != null && player.duration != C.TIME_UNSET) {
            currentEpisodeDurationMs = player.duration
            currentEpisodeId?.let { podcasts.learnDuration(it, player.duration) }
        }
        if (playbackState != Player.STATE_ENDED) return
        // The last item in the queue doesn't get an AUTO transition; it just ends.
        val endedEpisode = currentEpisodeId
        endedEpisode?.let(podcasts::finished)
        queueEnded(endedEpisode)
    }

    /**
     * The queue ran out, after [endedEpisode] if the last item was one: refills it, from the
     * channel's songs, its next episodes, or the #4 fallback. [play] starts it; without, it keeps
     * the player's play/pause. False if there was nothing to refill it with.
     */
    private fun queueEnded(endedEpisode: String?, play: Boolean = true): Boolean {
        val player = player ?: return false
        val channelId = currentChannelId ?: return false
        val songChannel = repository.channel(channelId)
        if (songChannel != null && endedEpisode == null && play) {
            hopTarget(channelId, boundaryAtMs = clock())?.let { target ->
                hopTo(channelId, target)
                return true
            }
        }
        val next = if (songChannel != null) {
            songQueue(planner.onExhausted(songChannel, songChannels()))
        } else {
            podcastQueue(channelId)
        } ?: return false
        log(PodcastEvent.Kind.QUEUE_END, endedEpisode, "next_channel=${next.channelId}")
        joiningMediaId = null
        fade?.stop()
        var boundary = next.boundary
        if (next.channelId != currentChannelId) {
            overlay?.stop()
            schedule.retune(clock(), podcastPlaying = false)
            currentChannelId = next.channelId
            logWait("fallback")
        } else if (endedEpisode != null && songChannel != null) {
            // A music podcast that was last in the queue: no transition will report its end, and
            // the music that follows is its gap, not a fresh start.
            schedule.episodeEnded(currentEpisodeDurationMs, episodePlayedMs(), clock())
            log(PodcastEvent.Kind.END, endedEpisode, "mode=solo content_ms=$currentEpisodeDurationMs")
            logWait("episode_ended")
            boundary = false
        }
        tuneBoundary = boundary
        currentChannelId = next.channelId
        onChannelTuned(next.channelId)
        player.setMediaItems(next.items, 0, next.startPositionMs)
        player.prepare()
        if (play) player.play()
        return true
    }

    /**
     * The station to hop to from the song channel [channelId] at the track boundary at
     * [boundaryAtMs] (when the song playing ends; null if not known), or null to stay
     * ([PodcastHop]): only when an episode is due there, nothing is on air, the channel has no
     * episode left, and another station on the dial has one.
     */
    private fun hopTarget(channelId: String, boundaryAtMs: Long?): String? {
        val overlay = overlay ?: return null
        if (overlay.isActive || overlayFeedCheck || currentEpisodeId != null) return null
        val now = clock()
        if (hop.coolingDown(now) || !schedule.dueAtBoundary(boundaryAtMs)) return null
        val library = podcasts.library.value
        if (library.queue(channelId).isNotEmpty()) return null
        val songs = songChannels()
        val songIds = songs.mapTo(HashSet()) { it.id }
        val heads = Dial.stations(songs, library.channelIds, ChannelNames(emptyMap()))
            .associate { it.id to library.queue(it.id).firstOrNull()?.id }
        if (heads.values.all { it == null }) return null
        val rank = library.upNext(Int.MAX_VALUE).withIndex().associate { (i, e) -> e.id to i }
        val candidates = heads.map { (id, head) ->
            PodcastHop.Candidate(id, songChannel = id in songIds, nextEpisodeRank = head?.let { rank[it] ?: Int.MAX_VALUE })
        }
        return hop.target(channelId, candidates, now)
    }

    /**
     * The song on [fromId] has ended and [target] has the next episode: tunes there as a fresh
     * tune-in (a track boundary, so the episode due starts with the first song, or a music
     * podcast first by itself), as the knob would.
     */
    private fun hopTo(fromId: String, target: String) {
        hop.hopped(clock())
        val next = podcasts.library.value.queue(target).firstOrNull()?.id
        log(PodcastEvent.Kind.HOP, next, "from=$fromId to=$target cooldown_ms=${PodcastHop.COOLDOWN_MS}")
        joiningMediaId = null
        fade?.stop()
        tuneAfterFeedCheck(target, fresh = true) { queue ->
            val player = player
            if (queue != null && player != null) {
                player.setMediaItems(queue.items, 0, queue.startPositionMs)
                player.prepare()
                player.play()
            }
        }
    }

    /**
     * The queue for tuning in to [channelId]: song channels join their last song if it's still on
     * air, unless [fresh]. Otherwise it starts at a track boundary: a music podcast due on the
     * channel ([podcastDue]: no music gap still owed) plays first, by itself.
     *
     * With [podcastPlaying] (an episode was playing when the knob moved) the podcast carries on
     * straight away instead of waiting for the joined song to end: a music podcast due on the
     * channel plays first in place of the join, and any other show starts over the joined song.
     */
    private fun tuneIn(channelId: String, podcastPlaying: Boolean, podcastDue: Boolean, fresh: Boolean = false): Queue? {
        songChannel(channelId)?.let { channel ->
            val planned = planner.upcoming(channel, 1 + LOOKAHEAD)
            val tuneIn = if (fresh) LiveRadio.TuneIn(planned, resumeAtMs = null) else liveRadio.tuneIn(channel, planned)
            val library = podcasts.library.value
            val solo = library.queue(channel.id).firstOrNull()
                ?.takeIf { podcastDue && library.pausesMusic(it.id) && overlay != null }
            if (tuneIn.resumeAtMs != null && !(podcastPlaying && solo != null)) {
                val songs = tuneIn.tracks.map { songItem(channel, it) }
                return Queue(channel.id, songs, startPositionMs = tuneIn.resumeAtMs, joined = true, boundary = podcastPlaying)
            }
            val songs = planned.map { songItem(channel, it) }
            if (solo != null) {
                return Queue(
                    channelId = channel.id,
                    items = listOf(episodeItem(library, solo.id, channel.id)) + songs.take(LOOKAHEAD),
                    startPositionMs = library.startPositionOf(solo.id) ?: C.TIME_UNSET,
                    boundary = true,
                )
            }
            return Queue(channel.id, songs, boundary = true)
        }
        if (channelId !in podcasts.library.value.channelIds) return null
        return podcastQueue(channelId)
    }

    /** The song channel [channelId] as the planner sees it: without songs the player failed on. */
    private fun songChannel(channelId: String): Channel? {
        val channel = repository.channel(channelId) ?: return null
        if (unplayable.isEmpty()) return channel
        return channel.copy(tracks = channel.tracks.filter { it.mediaId !in unplayable })
    }

    /** Fresh picks for [channel], from the top. */
    private fun songQueue(channel: Channel): Queue =
        Queue(channel.id, planner.upcoming(channel, 1 + LOOKAHEAD).map { songItem(channel, it) }, boundary = true)

    private fun songItem(channel: Channel, track: Track): MediaItem = track.toMediaItem(channel, stationName(channel.id) ?: channel.name)

    /**
     * On a song channel, drops the items already played from the player's list and queues what
     * comes next: a music podcast's episode if one is due at the next track boundary (#2), or
     * straight after the music podcast playing if that one leaves no gap, otherwise songs, so
     * [LOOKAHEAD] items follow the current one. Picks come from the channel as it is now, so
     * learning changes apply from the next pick.
     */
    private fun topUpSongQueue() {
        val player = player ?: return
        val channel = currentChannelId?.let(::songChannel) ?: return
        val index = player.currentMediaItemIndex
        if (index < 0 || player.mediaItemCount == 0) return
        if (index > 0) player.removeMediaItems(0, index)

        val library = podcasts.library.value
        val songPlaying = EpisodeMediaId.episodeId(player.getMediaItemAt(0)) == null
        val overlay = overlay
        val due = schedule.dueAtBoundary(songEndsAt(clock()))
        dueAtBoundary = due
        val straightOn = !songPlaying && noGapAfterCurrentEpisode()
        followsStraightOn = straightOn
        val solo = if (overlay != null && !overlay.isActive && (if (songPlaying) due else straightOn)) {
            nextEpisode(channel.id)?.takeIf { library.pausesMusic(it.id) }
        } else {
            null
        }
        val next = if (player.mediaItemCount > 1) player.getMediaItemAt(1) else null
        if (solo != null) {
            if (next?.mediaId != EpisodeMediaId.of(solo.id)) {
                if (player.mediaItemCount > 1) player.removeMediaItems(1, player.mediaItemCount)
                player.addMediaItem(episodeItem(library, solo.id, channel.id))
                log(PodcastEvent.Kind.QUEUED_SOLO, solo.id, schedule.describe(clock()))
                // It plays when the song ends; if its feed has dropped it by then, the library
                // change re-runs this and something else takes the slot.
                checkFeedAhead(solo.id, path = "solo")
            }
            return
        }
        // An episode queued earlier that's no longer due (e.g. "Pause music" turned off) makes way for songs.
        if (next != null && EpisodeMediaId.episodeId(next) != null) player.removeMediaItems(1, player.mediaItemCount)
        // Hopping to another station as this song ends: nothing more from this channel, so the
        // queue ends with the song and queueEnded tunes there (or carries on here, if the hop no
        // longer applies by then).
        if (songPlaying && due && hopTarget(channel.id, songEndsAt(clock())) != null) {
            if (player.mediaItemCount > 1) player.removeMediaItems(1, player.mediaItemCount)
            return
        }
        val queued = (0 until player.mediaItemCount).mapNotNull { songTrack(channel.id, player.getMediaItemAt(it)) }.toSet()
        val missing = 1 + LOOKAHEAD - player.mediaItemCount
        if (missing > 0) player.addMediaItems(planner.upcoming(channel, missing, avoid = queued).map { songItem(channel, it) })
    }

    /** The listening clock runs exactly while a song is playing. */
    private fun syncListening() {
        val listening = listening ?: return
        val player = player ?: return
        val songPlaying = player.isPlaying && currentEpisodeId == null && player.currentMediaItem != null
        if (songPlaying) listening.start() else listening.stop()
    }

    /** The channel's episodes, resuming a started one; or the #4 fallback if there are none. */
    private fun podcastQueue(channelId: String): Queue? {
        val library = podcasts.library.value
        val episodes = library.queue(channelId)
        if (episodes.isEmpty()) return Dial.fallback(songChannels())?.let(::songQueue)
        return Queue(
            channelId = channelId,
            items = episodes.map { episodeItem(library, it.id, channelId) },
            startPositionMs = library.startPositionOf(episodes.first().id) ?: C.TIME_UNSET,
        )
    }

    private fun episodeItem(library: PodcastLibrary, episodeId: String, channelId: String): MediaItem {
        val episode = library.episode(episodeId)!!
        return episode.toMediaItem(
            uri = podcasts.playableUri(episode),
            showTitle = library.podcast(episode.feedUrl)?.title,
            stationId = channelId,
            stationName = stationName(channelId) ?: channelId,
        )
    }

    /**
     * Keeps what's queued after the current episode in step with the podcast page: episodes
     * marked played drop out, new ones and un-marked ones join. The current episode is left
     * alone so it is never cut off.
     */
    private fun syncPodcastQueue(library: PodcastLibrary) {
        val player = player ?: return
        val channelId = currentChannelId ?: return
        if (repository.channel(channelId) != null || player.mediaItemCount == 0) return
        if (player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE) return
        val index = player.currentMediaItemIndex
        val wanted = library.queue(channelId).filter { it.id != currentEpisodeId }
        val queued = (index + 1 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        if (wanted.map { EpisodeMediaId.of(it.id) } == queued) return
        player.removeMediaItems(index + 1, player.mediaItemCount)
        player.addMediaItems(wanted.map { episodeItem(library, it.id, channelId) })
    }

    /** The current episode's show speed, or 1x for songs. Also follows changes on the podcast page. */
    private fun applySpeed() {
        val player = player ?: return
        val speed = currentEpisodeId?.let(podcasts.library.value::speedOf) ?: PodcastSpeeds.DEFAULT
        // setPlaybackSpeed keeps pitch at 1, so voices stay natural.
        if (player.playbackParameters.speed != speed) player.setPlaybackSpeed(speed)
    }

    /** [onAir]: called while playing, so the episode also joins the podcast page's history. */
    private fun savePosition(onAir: Boolean = false) {
        val player = player ?: return
        val id = currentEpisodeId ?: return
        if (EpisodeMediaId.episodeId(player.currentMediaItem) != id) return
        if (onAir) podcasts.onAir(id, player.currentPosition) else podcasts.savePosition(id, player.currentPosition)
    }

    private fun songChannels(): List<Channel> =
        (repository.state.value as? ChannelRepository.State.Ready)?.channels.orEmpty()

    private companion object {
        const val POSITION_SAVE_INTERVAL_MS = 15_000L

        /** The longest playback waits for an episode's feed to be checked before it starts. */
        const val FEED_CHECK_WAIT_MS = 5_000L

        /** On a podcast-only channel, how long before an episode ends the next one's feed is checked. */
        const val FEED_CHECK_AHEAD_MS = 45_000L

        const val NEXT_EPISODE_PATH = "next_episode"

        /** How often, while playing, a song channel checks whether an episode is due part-way through a song. */
        const val SCHEDULE_CHECK_INTERVAL_MS = 500L

        /** Songs queued after the current one, so the next is preloaded. */
        const val LOOKAHEAD = 1

        /** Errors in a row before recovery stops retrying. */
        const val MAX_CONSECUTIVE_FAILURES = 5

        val FORBIDDEN_COMMANDS = intArrayOf(
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_SPEED_AND_PITCH,
        )
    }
}

/**
 * The notification's channel buttons: the knob turned one station down or up, wrapping past
 * the ends ([Dial.step]). Tuning, not skipping: the channel decides what plays.
 */
object ChannelStep {
    val DOWN = SessionCommand("app.viberadio.CHANNEL_DOWN", Bundle.EMPTY)
    val UP = SessionCommand("app.viberadio.CHANNEL_UP", Bundle.EMPTY)
}
