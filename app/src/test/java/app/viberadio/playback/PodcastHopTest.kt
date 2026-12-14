package app.viberadio.playback

import app.viberadio.playback.PodcastHop.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastHopTest {

    private val hour = PodcastHop.COOLDOWN_MS

    private fun song(id: String, rank: Int?) = Candidate(id, songChannel = true, nextEpisodeRank = rank)
    private fun voice(rank: Int?) = Candidate("podcasts", songChannel = false, nextEpisodeRank = rank)

    @Test
    fun `stays while the current channel has an episode queued`() {
        val hop = PodcastHop()
        assertNull(hop.target("breeze", listOf(song("breeze", 5), song("buzz", 0)), nowMs = 0))
    }

    @Test
    fun `stays when no station has an episode queued`() {
        val hop = PodcastHop()
        assertNull(hop.target("breeze", listOf(song("breeze", null), song("buzz", null), voice(null)), nowMs = 0))
    }

    @Test
    fun `hops to the station with an episode queued`() {
        val hop = PodcastHop()
        assertEquals("buzz", hop.target("breeze", listOf(song("breeze", null), song("buzz", 3), song("zone", null)), nowMs = 0))
    }

    @Test
    fun `prefers a song channel to a podcast-only one`() {
        val hop = PodcastHop()
        assertEquals("zone", hop.target("breeze", listOf(song("breeze", null), song("zone", 7), voice(0)), nowMs = 0))
    }

    @Test
    fun `goes to the podcast-only channel when no song channel has an episode`() {
        val hop = PodcastHop()
        assertEquals("podcasts", hop.target("breeze", listOf(song("breeze", null), song("zone", null), voice(0)), nowMs = 0))
    }

    @Test
    fun `among song channels, the one whose next episode comes first, then dial order`() {
        val hop = PodcastHop()
        assertEquals("hall", hop.target("breeze", listOf(song("breeze", null), song("zone", 4), song("hall", 1)), nowMs = 0))
        assertEquals("zone", hop.target("breeze", listOf(song("breeze", null), song("zone", 2), song("hall", 2)), nowMs = 0))
    }

    @Test
    fun `a current channel off the dial still hops`() {
        val hop = PodcastHop()
        assertEquals("buzz", hop.target("gone", listOf(song("buzz", 0)), nowMs = 0))
    }

    @Test
    fun `no second hop within the hour, then hops again`() {
        val hop = PodcastHop()
        val candidates = listOf(song("breeze", null), song("buzz", 0))
        hop.hopped(nowMs = 1_000)
        assertTrue(hop.coolingDown(1_000))
        assertNull(hop.target("breeze", candidates, nowMs = 1_000 + hour - 1))
        assertFalse(hop.coolingDown(1_000 + hour))
        assertEquals("buzz", hop.target("breeze", candidates, nowMs = 1_000 + hour))
    }

    @Test
    fun `a clock gone backward doesn't hold a hop off`() {
        val hop = PodcastHop()
        hop.hopped(nowMs = 10_000)
        assertFalse(hop.coolingDown(5_000))
    }

    @Test
    fun `nothing holds a hop off before the first`() {
        val hop = PodcastHop()
        assertNull(hop.lastHopAtMs)
        assertFalse(hop.coolingDown(0))
    }
}
