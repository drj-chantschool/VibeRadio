package app.viberadio.playback

import android.app.PendingIntent
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import app.viberadio.R
import app.viberadio.VibeRadioApp
import app.viberadio.diagnostics.PlayerSnapshot
import app.viberadio.playback.audio.AudioStream
import app.viberadio.playback.audio.LevelingWatcher
import app.viberadio.playback.audio.ProcessingRenderersFactory
import app.viberadio.playback.flac.HighResFlacExtractorsFactory
import app.viberadio.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Owns the players and the media session. Media3 promotes it to a foreground service with a
 * media notification while playing, so playback continues with the app in the background.
 *
 * Two players, one per stream (#2), each with its own EQ ([AudioStream]); the system mixes
 * their output. The session player carries the music, podcast-only channels and music
 * podcasts playing by themselves, and is what every controller sees. The overlay player only
 * plays podcasts over the music on song channels; it takes no audio focus and follows the
 * session player's play/pause ([RadioSessionCallback]).
 *
 * The notification's only buttons besides play/pause are channel down and up ([ChannelStep]),
 * in the slots skip buttons would take.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private var callback: RadioSessionCallback? = null
    private var overlayPlayer: ExoPlayer? = null
    private var levelingWatcher: LevelingWatcher? = null
    private var titles: OnAirTitlePlayer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        val container = (application as VibeRadioApp).container

        // Podcast enclosures are streamed until downloaded, usually through analytics
        // redirects that hop between http and https.
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent(getString(R.string.app_name))
        // One per player: a media source factory holds per-player state.
        fun sources() = DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http), HighResFlacExtractorsFactory())
        val player = ExoPlayer.Builder(this, ProcessingRenderersFactory(this, container.audioProcessors, AudioStream.MUSIC))
            .setMediaSourceFactory(sources())
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // Network: keeps Wi-Fi up while an episode streams.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        val overlayPlayer = ExoPlayer.Builder(this, ProcessingRenderersFactory(this, container.audioProcessors, AudioStream.PODCAST))
            .setMediaSourceFactory(sources())
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                // The session player holds focus for both; this one follows it.
                /* handleAudioFocus = */ false,
            )
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        this.overlayPlayer = overlayPlayer

        val callback = RadioSessionCallback(
            repository = container.channelRepository,
            podcasts = container.podcastRepository,
            planner = container.streamPlanner,
            liveRadio = container.liveRadio,
            listening = container.listeningClock,
            scope = scope,
            stationName = { id -> container.channelNames.names.value.of(id) },
            onChannelTuned = container.lastChannel::write,
            gapRule = { container.podcastGapSettings.settings.value.active },
            podcastLog = container.podcastLog::add,
            waitStore = container.podcastWaitStore,
            // App scope, not the service's: a play still gets recorded if the service stops meanwhile.
            onSongStarted = { channelId, track, startedAtMs ->
                container.appScope.launch {
                    val hash = container.playHistory.markPlayed(track) ?: return@launch
                    container.liveRadio.record(channelId, hash, track.durationMs, startedAtMs)
                }
            },
            onSongDurationLearned = { channelId, startedAtMs, durationMs ->
                container.appScope.launch { container.liveRadio.learnDuration(channelId, startedAtMs, durationMs) }
            },
        )
        callback.attach(player, overlayPlayer, container.mix, container.overlayEpisode)
        // For diagnostics: what was on air when a setting changed.
        container.playerSnapshot = {
            val item = player.currentMediaItem
            PlayerSnapshot(
                playing = player.isPlaying,
                mediaId = item?.mediaId,
                channelId = item?.mediaMetadata?.extras?.getString(ChannelRequest.EXTRA_CHANNEL_ID),
                title = item?.mediaMetadata?.extras?.getString(ChannelRequest.EXTRA_STREAM_TITLE) ?: item?.mediaMetadata?.title?.toString(),
            )
        }
        this.callback = callback

        // Measure what's queued on either player, so each item starts at its level (#1).
        levelingWatcher = LevelingWatcher(container.leveling).apply {
            attach(player)
            attach(overlayPlayer)
        }

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // Over Bluetooth, controllers are told a title that switches between what is on air.
        val titles = OnAirTitlePlayer(
            base = player,
            overlay = overlayPlayer,
            overlayEpisode = container.overlayEpisode,
            library = { container.podcastRepository.library.value },
            names = { container.channelNames.names.value },
            audio = getSystemService(AudioManager::class.java),
            handler = Handler(Looper.getMainLooper()),
            scope = scope,
        )
        titles.start()
        this.titles = titles

        session = MediaSession.Builder(this, titles)
            .setCallback(callback)
            .setSessionActivity(openApp)
            .setMediaButtonPreferences(
                listOf(
                    channelButton(ChannelStep.DOWN, R.drawable.ic_channel_down, R.string.notification_channel_down, CommandButton.SLOT_BACK),
                    channelButton(ChannelStep.UP, R.drawable.ic_channel_up, R.string.notification_channel_up, CommandButton.SLOT_FORWARD),
                ),
            )
            .build()
    }

    private fun channelButton(command: SessionCommand, @DrawableRes icon: Int, @StringRes label: Int, slot: Int): CommandButton =
        CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(icon)
            .setDisplayName(getString(label))
            .setSessionCommand(command)
            .setSlots(slot)
            .build()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        (application as? VibeRadioApp)?.container?.playerSnapshot = null
        titles?.detach()
        titles = null
        levelingWatcher?.detach()
        levelingWatcher = null
        callback?.detach()
        callback = null
        overlayPlayer?.release()
        overlayPlayer = null
        scope.cancel()
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}
