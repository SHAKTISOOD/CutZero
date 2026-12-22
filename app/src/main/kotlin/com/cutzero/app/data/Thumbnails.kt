package com.cutzero.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.LruCache
import android.util.Size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Loads small timeline frames one at a time in the background. [get] never blocks: it returns what
 * is cached and queues the rest, so only frames that are actually on screen are ever made. Frames
 * are kept on disk too, so a project opens with its timeline filled in the next time.
 * Reading [version] while drawing redraws when a frame arrives.
 */
class Thumbnails(private val context: Context, private val scope: CoroutineScope, private val proxies: Proxies) {
    private data class Key(val uri: String, val timeMs: Long)

    private val cache = object : LruCache<Key, ImageBitmap>(24 * 1024) {
        override fun sizeOf(key: Key, value: ImageBitmap) = value.width * value.height * 2 / 1024 + 1
    }
    private val dir = File(context.cacheDir, "thumbs")

    // Touched only on the main thread.
    private val pending = LinkedHashMap<Key, ClipType>()
    private val failed = HashSet<Key>()
    private val standIns = LruCache<String, ImageBitmap>(64)
    private var running = false

    // Touched only by the single worker.
    private var openUri: String? = null
    private var retriever: MediaMetadataRetriever? = null
    private var trimmed = false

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

    /** Any frame of this file, to show until the right one has loaded. */
    fun standIn(uri: String): ImageBitmap? = standIns.get(uri)

    /**
     * The picture to show in the preview until the video player has its first frame. The gallery
     * usually has one ready, which takes a few milliseconds even for a 4K video.
     */
    suspend fun poster(clip: Clip): ImageBitmap? = withContext(Dispatchers.IO) {
        val uri = Uri.parse(clip.uri)
        try {
            val picture: Bitmap? = if (Build.VERSION.SDK_INT >= 29 && uri.scheme == "content" && clip.startMs == 0L) {
                context.contentResolver.loadThumbnail(uri, Size(POSTER_PX, POSTER_PX), null)
            } else if (clip.type == ClipType.Photo) {
                photo(uri, 2)
            } else {
                MediaMetadataRetriever().run {
                    try {
                        setDataSource(context, Uri.parse(proxies.previewUri(clip.uri)))
                        getScaledFrameAtTime(
                            clip.startMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, POSTER_PX, POSTER_PX,
                        )
                    } finally {
                        release()
                    }
                }
            }
            picture?.asImageBitmap()
        } catch (e: Exception) {
            Log.w("CutZero", "No first frame", e)
            null
        }
    }

    private fun run() {
        running = true
        scope.launch(Dispatchers.Main) {
            while (pending.isNotEmpty()) {
                val (key, type) = pending.entries.last().toPair()
                pending.remove(key)
                val source = proxies.previewUri(key.uri)
                val frame = withContext(Dispatchers.IO) { fromDisk(key) ?: load(key, source, type) }
                if (frame != null) {
                    cache.put(key, frame)
                    if (standIns.get(key.uri) == null) standIns.put(key.uri, frame)
                } else {
                    failed += key
                }
                version++
                // Free the decoder once idle. The loop re-checks in case more was queued meanwhile.
                if (pending.isEmpty()) withContext(Dispatchers.IO) { close() }
            }
            running = false
        }
    }

    private fun file(key: Key) = File(dir, "${MediaKey.of(context, key.uri)}/${key.timeMs}.jpg")

    private fun fromDisk(key: Key): ImageBitmap? {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        return BitmapFactory.decodeFile(file(key).path, options)?.asImageBitmap()
    }

    private fun load(key: Key, source: String, type: ClipType): ImageBitmap? = try {
        val bitmap = if (type == ClipType.Photo) {
            photo(Uri.parse(key.uri), 8)
        } else {
            if (openUri != source) {
                close()
                retriever = MediaMetadataRetriever().apply { setDataSource(context, Uri.parse(source)) }
                openUri = source
            }
            retriever?.getScaledFrameAtTime(
                key.timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE_PX, SIZE_PX,
            )
        }
        bitmap?.let {
            val small = it.copy(Bitmap.Config.RGB_565, false) ?: it
            save(key, small)
            small.asImageBitmap()
        }
    } catch (e: Exception) {
        Log.w("CutZero", "No thumbnail", e)
        null
    }

    private fun photo(uri: Uri, shrink: Int): Bitmap? =
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = shrink })
        }

    private fun save(key: Key, frame: Bitmap) {
        try {
            val file = file(key)
            file.parentFile!!.mkdirs()
            file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            if (!trimmed) trimDisk()
        } catch (e: Exception) {
            Log.w("CutZero", "Thumbnail not cached", e)
        }
    }

    /** Once per launch, drops the frames of files that have not been opened for the longest. */
    private fun trimDisk() {
        trimmed = true
        var total = 0L
        dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.forEach { folder ->
            total += folder.listFiles().orEmpty().sumOf { it.length() }
            if (total > MAX_DISK) folder.deleteRecursively()
        }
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
        const val POSTER_PX = 720
        const val MAX_PENDING = 60
        const val MAX_DISK = 60_000_000L
    }
}
