package app.viberadio.playback

import app.viberadio.channels.Channel
import app.viberadio.library.Track
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** The song a channel last put on air: which one (by content hash), how long it runs, and when it started. */
data class ChannelAiring(
    val channelId: String,
    val trackHash: String,
    val durationMs: Long,
    /** Wall-clock epoch milliseconds, so it survives restarts and reboots. */
    val startedAtMs: Long,
)

/** Persisted [ChannelAiring]s, one per channel, overwritten each time a song starts on it. */
interface ChannelAiringStore {
    fun readAll(): List<ChannelAiring>

    fun put(airing: ChannelAiring)
}

/**
 * Live-radio resume, songs only (#29): a song channel keeps "playing" while you're tuned away.
 *
 * Each song channel remembers its last song. Tuning back in while that song would still be on
 * air ([ChannelAiring.startedAtMs] + [ChannelAiring.durationMs] is in the future) joins it at
 * `now - start`; otherwise the channel shuffles as usual. It also shuffles if the clock went
 * backward, the file is gone (no track on the channel has that hash any more), or the song is no
 * longer on that channel.
 *
 * Podcasts are not involved: an episode resumes where you left it, never at a wall-clock point,
 * so it is only marked played once it has actually been heard.
 *
 * A song MediaStore gives no length (duration 0, e.g. FLAC deeper than 24 bits) is recorded with
 * 0, which would read as already over; [learnDuration] puts in the length the player finds, even
 * if it arrives before [record] (which waits on the content hash).
 *
 * Pure apart from [store]: the airings are read into memory once ([load], or lazily) so tuning,
 * on the main thread, never touches the disk.
 */
class LiveRadio(
    private val store: ChannelAiringStore,
    /** A track's content hash if already known, without reading the file. */
    private val hashOf: (Track) -> String?,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What to queue on tuning in: the tracks in order, and where to start the first one (null = from the top). */
    data class TuneIn(val tracks: List<Track>, val resumeAtMs: Long?)

    private val airings = ConcurrentHashMap<String, ChannelAiring>()

    /** Lengths learned before their airing was recorded: channel ID → (start, length). */
    private val learned = HashMap<String, Pair<Long, Long>>()

    private val loaded by lazy {
        runCatching { store.readAll().forEach { airings[it.channelId] = it } }
    }

    /** Reads the store into memory. Blocking; call off the main thread, e.g. at startup. */
    fun load() = loaded

    /**
     * The queue for tuning in to [channel], given the songs [planned] for it. If the channel's
     * last song is still on air it goes first, joined part-way, and is dropped from the rest so
     * it isn't heard twice in a row.
     */
    fun tuneIn(channel: Channel, planned: List<Track>): TuneIn {
        val (track, positionMs) = onAir(channel) ?: return TuneIn(planned, null)
        return TuneIn(listOf(track) + (planned - track), positionMs)
    }

    /** The song still on air on [channel] and how far into it the broadcast is, or null to shuffle. */
    fun onAir(channel: Channel): Pair<Track, Long>? {
        load()
        val airing = airings[channel.id] ?: return null
        val elapsed = clock() - airing.startedAtMs
        if (elapsed < 0 || elapsed >= airing.durationMs) return null
        val track = channel.tracks.firstOrNull { hashOf(it) == airing.trackHash } ?: return null
        return track to elapsed
    }

    /** Records that the song with [trackHash] started on [channelId] at [startedAtMs]. */
    suspend fun record(channelId: String, trackHash: String, durationMs: Long, startedAtMs: Long) {
        withContext(ioDispatcher) {
            load()
            val airing = synchronized(learned) {
                val known = learned.remove(channelId)?.takeIf { it.first == startedAtMs }?.second
                val length = if (durationMs <= 0 && known != null) known else durationMs
                ChannelAiring(channelId, trackHash, length, startedAtMs).also { airings[channelId] = it }
            }
            runCatching { store.put(airing) }
        }
    }

    /**
     * The player found that the song which started on [channelId] at [startedAtMs] runs
     * [durationMs]; used where the recorded length is 0. Kept until [record] if that hasn't run yet.
     */
    suspend fun learnDuration(channelId: String, startedAtMs: Long, durationMs: Long) {
        if (durationMs <= 0) return
        withContext(ioDispatcher) {
            load()
            val updated = synchronized(learned) {
                val airing = airings[channelId]
                if (airing != null && airing.startedAtMs == startedAtMs) {
                    if (airing.durationMs > 0) return@synchronized null
                    airing.copy(durationMs = durationMs).also { airings[channelId] = it }
                } else {
                    learned[channelId] = startedAtMs to durationMs
                    null
                }
            }
            updated?.let { runCatching { store.put(it) } }
        }
    }
}
