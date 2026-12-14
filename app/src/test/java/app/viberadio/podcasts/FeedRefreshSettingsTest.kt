package app.viberadio.podcasts

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedRefreshSettingsTest {

    private class FakeStore(var hours: Int? = null, var wifi: Boolean? = null) : FeedRefreshStore {
        override fun readIntervalHours() = hours
        override fun writeIntervalHours(hours: Int) { this.hours = hours }
        override fun readWifiOnly() = wifi
        override fun writeWifiOnly(on: Boolean) { wifi = on }
    }

    private fun settings(store: FeedRefreshStore) =
        FeedRefreshSettings(store, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)

    @Test
    fun `defaults are 3 hours on Wi-Fi only`() = runBlocking {
        val s = settings(FakeStore())
        s.awaitLoaded()
        assertEquals(3, s.intervalHours.value)
        assertTrue(s.wifiOnly.value)
    }

    @Test
    fun `saved choices are loaded`() = runBlocking {
        val s = settings(FakeStore(hours = 12, wifi = false))
        s.awaitLoaded()
        assertEquals(12, s.intervalHours.value)
        assertFalse(s.wifiOnly.value)
    }

    @Test
    fun `changes are saved and out of range hours refused`() = runBlocking {
        val store = FakeStore()
        val s = settings(store)
        assertTrue(s.setIntervalHours(6))
        s.setWifiOnly(false)
        assertFalse(s.setIntervalHours(0))
        assertFalse(s.setIntervalHours(169))
        assertEquals(6, s.intervalHours.value)
        assertEquals(6, store.hours)
        assertEquals(false, store.wifi)
    }
}
