package app.viberadio.playback

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource

/** The HTTP status a streaming failure came back with, or null if it wasn't one (no connection, a decoder error). */
@OptIn(UnstableApi::class)
fun PlaybackException.httpStatus(): Int? {
    var cause: Throwable? = cause
    while (cause != null) {
        if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
        cause = cause.cause
    }
    return null
}
