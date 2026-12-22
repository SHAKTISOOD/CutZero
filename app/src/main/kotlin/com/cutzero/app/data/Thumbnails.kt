package com.cutzero.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Loads small timeline frames one at a time in the background. [get] never blocks: it returns what
 * is cached and queues the rest. Reading [version] while drawing redraws when a frame arrives.
 */
class Thumbnails(private val context: Context, private val scope: CoroutineScope) {
    private data class Key(val uri: String, val timeMs: Long)

    private val cache = object : LruCache<Key, ImageBitmap>(24 * 1024) {
        override fun sizeOf(key: Key, value: ImageBitmap) = value.width * value.height * 2 / 1024 + 1
    }

    // Touched only on the main thread.
    private val pending = LinkedHashMap<Key, ClipType>()
    private val failed = HashSet<Key>()
    private var running = false

    // Touched only by the single worker.
    private var openUri: String? = null
    private var retriever: MediaMetadataRetriever? = null

    var version by mutableIntStateOf(0)
        private set

    fun get(clip: Clip, timeMs: Long): ImageBitmap? {
        val time = if (clip.type == ClipType.Photo) 0L
        else (timeMs / STEP_MS * STEP_MS).coerceIn(0, clip.sourceDurationMs)
        val key = Key(clip.uri, time)
        cache.get(key)?.let { return it }
        if (key !in failed) {
            // Re-adding moves it to the end, so what is on screen now loads first.
            pending.remove(key)
            pending[key] = clip.type
            if (pending.size > MAX_PENDING) pending.remove(pending.keys.first())
            if (!running) run()
        }
        return null
    }

    private fun run() {
        running = true
        scope.launch(Dispatchers.Main) {
            while (pending.isNotEmpty()) {
                val (key, type) = pending.entries.last().toPair()
                pending.remove(key)
                val frame = withContext(Dispatchers.IO) { load(key, type) }
                if (frame != null) cache.put(key, frame) else failed += key
                version++
                // Free the decoder once idle. The loop re-checks in case more was queued meanwhile.
                if (pending.isEmpty()) withContext(Dispatchers.IO) { close() }
            }
            running = false
        }
    }

    private fun load(key: Key, type: ClipType): ImageBitmap? = try {
        val bitmap = if (type == ClipType.Photo) {
            BitmapFactory.decodeFile(
                Uri.parse(key.uri).path,
                BitmapFactory.Options().apply { inSampleSize = 8 },
            )
        } else {
            if (openUri != key.uri) {
                close()
                retriever = MediaMetadataRetriever().apply { setDataSource(context, Uri.parse(key.uri)) }
                openUri = key.uri
            }
            retriever?.getScaledFrameAtTime(
                key.timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE_PX, SIZE_PX,
            )
        }
        bitmap?.let { (it.copy(Bitmap.Config.RGB_565, false) ?: it).asImageBitmap() }
    } catch (e: Exception) {
        Log.w("CutZero", "No thumbnail", e)
        null
    }

    private fun close() {
        try {
            retriever?.release()
        } catch (_: Exception) {
        }
        retriever = null
        openUri = null
    }

    private companion object {
        const val STEP_MS = 500L
        const val SIZE_PX = 200
        const val MAX_PENDING = 60
    }
}
