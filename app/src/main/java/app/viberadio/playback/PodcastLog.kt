package app.viberadio.playback

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * One podcast scheduling event on a channel (#2), for diagnostics: what [RadioSessionCallback]
 * decided and why, so "the next episode didn't play" can be traced from an export.
 */
data class PodcastEvent(
    /** Wall clock. */
    val atMs: Long,
    /** The [OnAirClock] reading the schedule works on (not persisted across restarts). */
    val onAirMs: Long,
    val channelId: String?,
    /** What happened; one of [PodcastEvent.Kind]'s names, lowercase. */
    val kind: String,
    val episodeId: String? = null,
    /** `key=value` pairs separated by spaces. */
    val detail: String = "",
) {
    enum class Kind {
        /** The playback service attached to its players. */
        SERVICE_START,
        SERVICE_STOP,

        /** A channel was tuned (knob, notification, Bluetooth). */
        TUNE,

        /** A song channel's queue ran out and was refilled, maybe on another channel. */
        QUEUE_END,

        /** The schedule's wait changed: after a tune, an episode end or a failure. */
        WAIT,

        /** A song ended and the next began; whether an episode was due there. */
        BOUNDARY,

        /** The wait is over, but no episode started; why. Logged once per wait. */
        NOTHING_STARTED,

        /**
         * The song channel had no episode left while one was due, so the radio retuned, as the
         * song ended, to a station with one queued ([PodcastHop]).
         */
        HOP,

        /** A music podcast's episode was queued in place of the next song. */
        QUEUED_SOLO,
        START,
        END,

        /** An episode couldn't play. */
        FAIL,

        /** The overlay episode was stopped where it was (a tune). */
        STOP,

        /** The session player reported an error. */
        PLAYER_ERROR,

        /**
         * An episode's show is kept in sync with its feed, so its feed was fetched before the
         * episode played: whether playback waited for it, and whether the episode was still there.
         */
        FEED_CHECK,
        ;

        val id: String get() = name.lowercase()
    }

    companion object {
        /** One tab-separated line, without the newline; tabs and newlines in text become spaces. */
        fun encode(e: PodcastEvent): String = listOf(
            e.atMs.toString(),
            e.onAirMs.toString(),
            e.channelId.orEmpty(),
            e.kind,
            e.episodeId.orEmpty(),
            e.detail,
        ).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ') }

        /** The event on [line], or null if it isn't one. */
        fun decode(line: String): PodcastEvent? {
            val parts = line.split('\t')
            if (parts.size != 6) return null
            return PodcastEvent(
                atMs = parts[0].toLongOrNull() ?: return null,
                onAirMs = parts[1].toLongOrNull() ?: return null,
                channelId = parts[2].ifEmpty { null },
                kind = parts[3].ifEmpty { return null },
                episodeId = parts[4].ifEmpty { null },
                detail = parts[5],
            )
        }
    }
}

/**
 * The podcast event log on disk: one [PodcastEvent.encode] line per event, kept for about six
 * months (at most [maxLines]), see [RollingLogFile].
 */
class FilePodcastEventStore(
    file: File,
    maxLines: Int = RollingLogFile.DEFAULT_MAX_LINES,
    maxAgeMs: Long = RollingLogFile.SIX_MONTHS_MS,
    clock: () -> Long = System::currentTimeMillis,
) {
    private val log = RollingLogFile(file, maxLines, maxAgeMs, clock)

    fun readAll(): List<PodcastEvent> = log.readLines().mapNotNull(PodcastEvent::decode)

    fun append(event: PodcastEvent) = log.append(listOf(PodcastEvent.encode(event)))
}

/** Writes [PodcastEvent]s on [ioDispatcher], in the order they're added, without blocking the caller. */
class PodcastEventLog(
    private val store: FilePodcastEventStore,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) {
    private val pending = Channel<PodcastEvent>(Channel.UNLIMITED)

    init {
        scope.launch(ioDispatcher) {
            for (event in pending) runCatching { store.append(event) }
        }
    }

    fun add(event: PodcastEvent) {
        pending.trySend(event)
    }

    /** Blocking; call off the main thread. Events still being written may be missing. */
    fun readAll(): List<PodcastEvent> = store.readAll()
}
