package app.viberadio.podcasts

import android.annotation.SuppressLint
import android.content.Context

/** The background refresh settings in a small preferences file. */
class PrefsFeedRefreshStore(context: Context) : FeedRefreshStore {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun readIntervalHours(): Int? =
        if (prefs.contains(KEY_HOURS)) prefs.getInt(KEY_HOURS, FeedRefreshSettings.DEFAULT_HOURS) else null

    override fun readWifiOnly(): Boolean? =
        if (prefs.contains(KEY_WIFI)) prefs.getBoolean(KEY_WIFI, FeedRefreshSettings.DEFAULT_WIFI_ONLY) else null

    // Called off the main thread, one write at a time, so synchronous commits are what we want.
    @SuppressLint("ApplySharedPref")
    override fun writeIntervalHours(hours: Int) {
        prefs.edit().putInt(KEY_HOURS, hours).commit()
    }

    @SuppressLint("ApplySharedPref")
    override fun writeWifiOnly(on: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI, on).commit()
    }

    private companion object {
        const val FILE = "feed_refresh_settings"
        const val KEY_HOURS = "interval_hours"
        const val KEY_WIFI = "wifi_only"
    }
}
