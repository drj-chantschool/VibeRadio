package app.viberadio.library

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

/**
 * Emits whenever MediaStore's audio collection changes: a file added, changed or removed on any
 * volume. The playback service keeps the process alive for days, so without this a file copied
 * into the library (or the podcast folder) wasn't seen until the process died. Conflated: a burst
 * of changes (a media scan of a whole folder) is a few emissions, which the caller debounces.
 */
fun mediaStoreAudioChanges(context: Context): Flow<Unit> = callbackFlow {
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            trySend(Unit)
        }
    }
    val resolver = context.contentResolver
    resolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
    awaitClose { resolver.unregisterContentObserver(observer) }
}.conflate()
