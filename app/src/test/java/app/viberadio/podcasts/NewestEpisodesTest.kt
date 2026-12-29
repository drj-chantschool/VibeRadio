package app.viberadio.podcasts

import org.junit.Assert.assertEquals
import org.junit.Test

class NewestEpisodesTest {
    private fun newest(vararg dates: Long, limit: Int = 2): List<Int> =
        newestEpisodes(dates.indices.toList(), limit) { dates[it] }

    @Test
    fun `a short list is left alone`() {
        assertEquals(listOf(0, 1), newest(1, 2))
    }

    @Test
    fun `keeps the newest of a newest-first feed`() {
        assertEquals(listOf(0, 1), newest(3, 2, 1))
    }

    @Test
    fun `keeps the newest of an oldest-first feed, in the feed's order`() {
        assertEquals(listOf(1, 2), newest(1, 2, 3))
    }

    @Test
    fun `undated episodes keep the top of the feed`() {
        assertEquals(listOf(0, 1), newest(0, 0, 0))
    }
}
