package app.viberadio.playback

/**
 * Moving to where the podcasts are (#2, #18): on a song channel none of whose shows has an
 * episode left, when an episode is due and another station has one queued, the radio retunes
 * there at the next track boundary. Pure; [RadioSessionCallback] asks for a [target] as the song
 * ends and reports each hop ([hopped]).
 *
 * After a hop none follows for [cooldownMs], so a user who tunes back to the channel they were
 * on keeps it.
 */
class PodcastHop(private val cooldownMs: Long = COOLDOWN_MS) {

    /** A station the radio could hop to. */
    data class Candidate(
        val channelId: String,
        /** A song channel (music with podcasts over it), not a podcast-only one. */
        val songChannel: Boolean,
        /**
         * Where the channel's next episode stands in the app-wide podcast queue (0 = first);
         * null if nothing is queued on it.
         */
        val nextEpisodeRank: Int?,
    )

    /** Wall clock of the last hop, if any this run. */
    var lastHopAtMs: Long? = null
        private set

    /** Whether a hop at [nowMs] is held off by the last one. A clock gone backward doesn't hold it off. */
    fun coolingDown(nowMs: Long): Boolean {
        val last = lastHopAtMs ?: return false
        return nowMs in last until last + cooldownMs
    }

    /**
     * Where to hop from [currentId] at [nowMs], or null to stay. [candidates] are the stations on
     * the dial, in dial order, the current one included. Stays if the current channel has an
     * episode queued, nothing else does, or a hop is [coolingDown]. Otherwise a song channel is
     * preferred over a podcast-only one (the music carries on), then the channel whose next
     * episode comes first in the podcast queue, then dial order.
     */
    fun target(currentId: String, candidates: List<Candidate>, nowMs: Long): String? {
        if (coolingDown(nowMs)) return null
        if (candidates.any { it.channelId == currentId && it.nextEpisodeRank != null }) return null
        return candidates
            .withIndex()
            .filter { (_, c) -> c.channelId != currentId && c.nextEpisodeRank != null }
            .minWithOrNull(
                compareBy<IndexedValue<Candidate>> { !it.value.songChannel }
                    .thenBy { it.value.nextEpisodeRank }
                    .thenBy { it.index },
            )
            ?.value?.channelId
    }

    /** A hop happened at [nowMs]; the cooldown starts. */
    fun hopped(nowMs: Long) {
        lastHopAtMs = nowMs
    }

    companion object {
        /** After a hop, how long before another may happen. */
        const val COOLDOWN_MS = 60 * 60 * 1000L
    }
}
