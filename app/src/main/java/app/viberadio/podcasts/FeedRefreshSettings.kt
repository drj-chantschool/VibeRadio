package app.viberadio.podcasts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where the background refresh settings survive restarts. Blocking; call off the main thread. */
interface FeedRefreshStore {
    fun readIntervalHours(): Int?
    fun writeIntervalHours(hours: Int)
    fun readWifiOnly(): Boolean?
    fun writeWifiOnly(on: Boolean)
}

/**
 * Settings → Podcasts: how often [FeedRefreshJob] checks the feeds in the background, and whether
 * it waits for an unmetered network (Wi-Fi). Starts on the defaults and takes the saved choices
 * once loaded ([awaitLoaded]).
 */
class FeedRefreshSettings(
    private val store: FeedRefreshStore,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val _intervalHours = MutableStateFlow(DEFAULT_HOURS)

    /** Hours between background checks. */
    val intervalHours: StateFlow<Int> = _intervalHours.asStateFlow()

    private val _wifiOnly = MutableStateFlow(DEFAULT_WIFI_ONLY)

    /** Check only on an unmetered network. */
    val wifiOnly: StateFlow<Boolean> = _wifiOnly.asStateFlow()

    private val loaded = CompletableDeferred<Unit>()
    private val writes = Mutex()

    @Volatile
    private var hoursChangedBeforeLoad = false

    @Volatile
    private var wifiChangedBeforeLoad = false

    init {
        scope.launch {
            val (hours, wifi) = withContext(ioDispatcher) {
                runCatching { store.readIntervalHours() }.getOrNull() to runCatching { store.readWifiOnly() }.getOrNull()
            }
            if (hours != null && !hoursChangedBeforeLoad && isValid(hours)) _intervalHours.value = hours
            if (wifi != null && !wifiChangedBeforeLoad) _wifiOnly.value = wifi
            loaded.complete(Unit)
        }
    }

    suspend fun awaitLoaded() = loaded.await()

    /** False, and nothing changes, when [hours] is outside [RANGE]. */
    fun setIntervalHours(hours: Int): Boolean {
        if (!isValid(hours)) return false
        if (!loaded.isCompleted) hoursChangedBeforeLoad = true
        _intervalHours.value = hours
        scope.launch(ioDispatcher) { writes.withLock { runCatching { store.writeIntervalHours(_intervalHours.value) } } }
        return true
    }

    fun setWifiOnly(on: Boolean) {
        if (!loaded.isCompleted) wifiChangedBeforeLoad = true
        _wifiOnly.value = on
        scope.launch(ioDispatcher) { writes.withLock { runCatching { store.writeWifiOnly(_wifiOnly.value) } } }
    }

    companion object {
        const val DEFAULT_HOURS = 3
        const val DEFAULT_WIFI_ONLY = true

        /** One hour is JobScheduler's practical floor for a sensible battery cost; a week is the top. */
        val RANGE = 1..168
        fun isValid(hours: Int) = hours in RANGE
    }
}
