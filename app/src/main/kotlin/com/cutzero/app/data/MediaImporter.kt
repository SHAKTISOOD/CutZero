package com.cutzero.app.data

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ImportResult(val clips: List<Clip>, val failed: Int)

/** Turns Photo Picker results into timeline clips. */
class MediaImporter(private val context: Context) {
    private val mediaDir = File(context.filesDir, "media")

    suspend fun import(uris: List<Uri>): ImportResult = withContext(Dispatchers.IO) {
        mediaDir.mkdirs()
        val clips = uris.mapNotNull { uri ->
            ensureActive()
            try {
                val mime = context.contentResolver.getType(uri).orEmpty()
                if (mime.startsWith("image/")) importPhoto(uri) else importVideo(uri)
            } catch (e: Exception) {
                Log.w("CutZero", "Could not import a file", e)
                null
            }
        }
        ImportResult(clips, uris.size - clips.size)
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

    private fun importVideo(uri: Uri): Clip {
        val retriever = MediaMetadataRetriever()
        val duration: Long
        val hasAudio: Boolean
        try {
            retriever.setDataSource(context, uri)
            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            require(duration > 0 && hasVideo == "yes") { "Not a playable video" }
        } finally {
            retriever.release()
        }
        return Clip(
            uri = keepAccess(uri).toString(),
            type = ClipType.Video,
            sourceDurationMs = duration,
            endMs = duration,
            hasAudio = hasAudio,
        )
    }

    /** Keeps read access across restarts, or copies the file when the provider won't allow that. */
    private fun keepAccess(uri: Uri): Uri = try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        uri
    } catch (_: SecurityException) {
        val file = File(mediaDir, "${UUID.randomUUID()}.mp4")
        try {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                file.outputStream().use { input.copyTo(it, 1 shl 20) }
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        Uri.fromFile(file)
    }

    private fun even(v: Float): Int = (v.roundToInt() / 2 * 2).coerceAtLeast(2)

    private companion object {
        const val MAX_PHOTO_PX = 1920
    }
}
