package com.cutzero.app.data

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import com.cutzero.app.R
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.AudioKind
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.PHOTO_DEFAULT_MS
import com.cutzero.app.model.PHOTO_MAX_MS
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ImportResult(val clips: List<Clip>, val failed: Int)

/** Turns Photo Picker results into timeline clips. */
class MediaImporter(private val context: Context) {
    private val mediaDir = File(context.filesDir, "media")

    /** A black picture that stands in for a photo until its own copy is ready. */
    val blank: Uri = Uri.parse("android.resource://${context.packageName}/${R.drawable.blank}")

    /**
     * Makes clips from what the gallery already knows, without opening the files, so the editor can
     * open straight away. The clips come back not [Clip.ready]; [check] finishes them in the background.
     */
    suspend fun quick(uris: List<Uri>): ImportResult = withContext(Dispatchers.IO) {
        val clips = uris.map { uri -> async { quick(uri) } }.awaitAll().filterNotNull()
        ImportResult(clips, uris.size - clips.size)
    }

    private fun quick(uri: Uri): Clip? = try {
        val resolver = context.contentResolver
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // check() makes a copy instead, while the editor is already open.
        }
        if (resolver.getType(uri).orEmpty().startsWith("image/")) {
            Clip(uri = uri.toString(), type = ClipType.Photo, sourceDurationMs = PHOTO_MAX_MS, endMs = PHOTO_DEFAULT_MS, ready = false)
        } else {
            val known = galleryDuration(uri)
            if (known > 0) {
                Clip(uri = uri.toString(), type = ClipType.Video, sourceDurationMs = known, endMs = known, hasAudio = true, ready = false)
            } else {
                describeVideo(uri).copy(ready = false)
            }
        }
    } catch (e: Exception) {
        Log.w("CutZero", "Could not import a file", e)
        null
    }

    private fun galleryDuration(uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DURATION), null, null, null)
            ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L } ?: 0L
    } catch (_: Exception) {
        0L
    }

    /** Reads the real details of a picked file. Throws when the phone can't read it. */
    suspend fun check(clip: Clip): Clip = withContext(Dispatchers.IO) {
        val uri = Uri.parse(clip.uri)
        if (clip.type == ClipType.Photo) {
            if (uri.scheme == "file") clip else importPhoto(uri)
        } else {
            val found = describeVideo(uri)
            if (keepsAccess(uri)) found else found.copy(uri = copyOf(uri).toString())
        }
    }
    /**
     * Copies a sound file into the project, so it keeps working if the original is moved or was
     * streamed from a cloud folder. Returns null when the phone can't read it.
     */
    suspend fun importAudio(uri: Uri): AudioClip? = withContext(Dispatchers.IO) {
        mediaDir.mkdirs()
        val resolver = context.contentResolver
        val shown = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            null
        }
        val extension = shown?.substringAfterLast('.', "")?.takeIf { it.length in 2..4 && it.all(Char::isLetterOrDigit) }
            ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri)) ?: "audio"
        val file = File(mediaDir, "${UUID.randomUUID()}.$extension")
        try {
            resolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it, 1 shl 20) } }
            audioClip(file, shown?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Audio", AudioKind.Music)
        } catch (e: Exception) {
            Log.w("CutZero", "Could not import audio", e)
            file.delete()
            null
        }
    }

    /** Describes a sound file that is already in the app's storage. Throws if it has no sound. */
    fun audioClip(file: File, name: String, kind: AudioKind): AudioClip {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            require(duration > 0 && retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes") {
                "No sound in this file"
            }
            return AudioClip(
                uri = Uri.fromFile(file).toString(), name = name, kind = kind,
                sourceDurationMs = duration, endMs = duration,
            )
        } finally {
            retriever.release()
        }
    }

    fun newRecording(): File {
        mediaDir.mkdirs()
        return File(mediaDir, "voice-${UUID.randomUUID()}.m4a")
    }

    /**
     * Photos are saved as an upright JPEG no larger than a 1080p export needs. That keeps memory
     * low for 50 MP+ camera shots and covers HEIC and WebP.
     */
    private fun importPhoto(uri: Uri): Clip {
        mediaDir.mkdirs()
        val bitmap = ImageDecoder.decodeBitmap(
            ImageDecoder.createSource(context.contentResolver, uri),
        ) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val scale = (MAX_PHOTO_PX.toFloat() / max(info.size.width, info.size.height)).coerceAtMost(1f)
            decoder.setTargetSize(even(info.size.width * scale), even(info.size.height * scale))
        }
        val file = File(mediaDir, "${UUID.randomUUID()}.jpg")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bitmap.recycle()
        return Clip(
            uri = Uri.fromFile(file).toString(),
            type = ClipType.Photo,
            sourceDurationMs = PHOTO_MAX_MS,
            endMs = PHOTO_DEFAULT_MS,
        )
    }

    private fun describeVideo(uri: Uri): Clip {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
            val duration = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            require(duration > 0 && hasVideo == "yes") { "Not a playable video" }
            val w = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            val h = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            val sideways = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0L
            return Clip(
                uri = uri.toString(), type = ClipType.Video, sourceDurationMs = duration, endMs = duration,
                hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes",
                width = if (sideways) h else w, height = if (sideways) w else h,
            )
        } finally {
            retriever.release()
        }
    }

    /** Whether the file can still be read after a restart, straight from the gallery. */
    private fun keepsAccess(uri: Uri) = uri.scheme != "content" ||
        context.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri == uri }

    /** Only for the rare app that shares a video once and then takes the access back. */
    private suspend fun copyOf(uri: Uri): Uri {
        mediaDir.mkdirs()
        val file = File(mediaDir, "${UUID.randomUUID()}.mp4")
        try {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                file.outputStream().use { out ->
                    val block = ByteArray(1 shl 20)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(block)
                        if (n < 0) break
                        out.write(block, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        return Uri.fromFile(file)
    }
    private fun even(v: Float): Int = (v.roundToInt() / 2 * 2).coerceAtLeast(2)

    private companion object {
        const val MAX_PHOTO_PX = 1920
    }
}
