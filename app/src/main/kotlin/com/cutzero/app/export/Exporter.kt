package com.cutzero.app.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.media3.common.C
import androidx.media3.common.Metadata
import androidx.media3.container.Mp4OrientationData
import androidx.media3.container.Mp4TimestampData
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.Clock
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.cutzero.app.media.FxProcessor
import com.cutzero.app.media.GainProcessor
import com.cutzero.app.media.TextFrameOverlay
import com.cutzero.app.media.fxSettings
import com.cutzero.app.media.soundSourceFactory
import com.cutzero.app.media.toMediaItem
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.Project
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class ExportedVideo(
    val uri: Uri,
    val name: String,
    val width: Int,
    val height: Int,
    val bytes: Long,
)

/** An export problem with a message that can be shown as is. */
class ExportFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Renders a project to an H.264/AAC MP4 with the phone's hardware encoder. Media3 runs decoding,
 * effects and encoding on its own threads. The main thread only receives callbacks.
 */
class Exporter(private val context: Context) {

    suspend fun export(project: Project, onProgress: (Int) -> Unit): ExportedVideo {
        val dir = File(context.cacheDir, "export")
        val temp = File(dir, "${project.id}.mp4")
        try {
            withContext(Dispatchers.IO) {
                dir.deleteRecursively()
                dir.mkdirs()
                checkSources(project)
                // Room for the working file plus the copy in the gallery.
                val needed = estimateBytes(project) * 2 + 50_000_000
                if (dir.usableSpace < needed) {
                    throw ExportFailure("Not enough storage. Free up about ${needed / 1_000_000} MB and try again.")
                }
            }
            val result = withContext(Dispatchers.Main) { render(project, temp, onProgress) }
            return withContext(Dispatchers.IO) {
                val name = "CutZero_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
                val uri = if (Build.VERSION.SDK_INT >= 29) saveToGallery(temp, name) else saveLegacy(temp, name)
                val (w, h) = outputSize(project)
                // Encoders store portrait video sideways with a rotation flag, so report the size as viewed.
                val sides = listOf(result.width.orElse(w), result.height.orElse(h)).sorted()
                val (width, height) = if (w >= h) sides[1] to sides[0] else sides[0] to sides[1]
                ExportedVideo(uri, name, width, height, temp.length())
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { temp.delete() }
        }
    }

    private fun Int.orElse(fallback: Int) = if (this > 0) this else fallback

    private fun checkSources(project: Project) {
        project.clips.forEachIndexed { i, clip ->
            try {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(clip.uri), "r")!!.close()
            } catch (e: Exception) {
                throw ExportFailure(
                    "Clip ${i + 1} can't be opened. It may have been deleted from your gallery. " +
                        "Remove it from the timeline and export again.",
                    e,
                )
            }
        }
        project.audio.forEach { clip ->
            try {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(clip.uri), "r")!!.close()
            } catch (e: Exception) {
                throw ExportFailure(
                    "The audio clip “${clip.name}” can't be opened. Remove it from the timeline and export again.", e,
                )
            }
        }
    }

    private suspend fun render(project: Project, output: File, onProgress: (Int) -> Unit): ExportResult =
        coroutineScope {
            val encoders = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate(project)).build())
                .setEnableFallback(true)
                .build()
            var transformer: Transformer? = null
            val poll = launch {
                val holder = ProgressHolder()
                var best = 0
                while (true) {
                    delay(150)
                    if (transformer?.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE && holder.progress > best) {
                        best = holder.progress
                        // 100% is reported only once the file is in the gallery.
                        onProgress(min(best, 99))
                    }
                }
            }
            try {
                suspendCancellableCoroutine { done ->
                    val t = Transformer.Builder(context)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoders)
                        .setMuxerFactory(InAppMp4Muxer.Factory(::cleanMetadata))
                        .setAssetLoaderFactory(
                            DefaultAssetLoaderFactory(
                                context,
                                DefaultDecoderFactory.Builder(context).setEnableDecoderFallback(true).build(),
                                Clock.DEFAULT,
                                soundSourceFactory(context), DataSourceBitmapLoader.Builder(context).build(),
                            ),
                        )
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) =
                                done.resume(exportResult)

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) = done.resumeWithException(exportException.toFailure())
                        })
                        .build()
                    transformer = t
                    done.invokeOnCancellation { t.cancel() }
                    t.start(composition(project), output.path)
                }
            } finally {
                poll.cancel()
            }
        }

    private fun composition(project: Project): Composition {
        val (w, h) = outputSize(project)
        val items = project.clips.map { it.toEditedItem(project, w, h) }
        val sequence = EditedMediaItemSequence.withAudioAndVideoFrom(items)
        val overlay = if (project.texts.isEmpty()) emptyList<Effect>()
        else listOf(OverlayEffect(listOf(TextFrameOverlay(project.texts, w, h))))
        return Composition.Builder(listOf(sequence) + audioSequences(project))
            .setEffects(Effects(emptyList(), overlay))
            // Phones that film in HDR would otherwise export washed-out or unsupported video.
            .setHdrMode(
                if (Build.VERSION.SDK_INT >= 29) Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                else Composition.HDR_MODE_KEEP_HDR,
            )
            .build()
    }

    /**
     * Media3 copies hidden details from the source video. That would file the export under the source's
     * date in the gallery and share where it was filmed, so only the rotation is kept.
     */
    private fun cleanMetadata(entries: MutableSet<Metadata.Entry>) {
        entries.retainAll { it is Mp4OrientationData }
        val now = Mp4TimestampData.unixTimeToMp4TimeSeconds(System.currentTimeMillis())
        entries.add(Mp4TimestampData(now, now))
    }

    /** One sequence per audio track, with gaps where nothing plays. Media3 mixes them together. */
    private fun audioSequences(project: Project): List<EditedMediaItemSequence> {
        val total = project.durationMs
        return project.audio.groupBy { it.lane }.values.mapNotNull { lane ->
            // Media3 rejects slivers, and anything after the video ends is not exported.
            val clips = lane.filter { it.atMs < total - 50 }.sortedBy { it.atMs }
            if (clips.isEmpty()) return@mapNotNull null
            val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            var t = 0L
            for (clip in clips) {
                if (clip.atMs > t) sequence.addGap((clip.atMs - t) * 1000)
                sequence.addItem(clip.toEditedItem(total))
                t = clip.endAtMs
            }
            sequence.build()
        }
    }

    private fun AudioClip.toEditedItem(totalMs: Long): EditedMediaItem {
        val playedMs = min(durationMs, totalMs - atMs)
        val until = min(endMs, startMs + (playedMs * speed.toDouble()).roundToLong())
        val clip = this
        val item = EditedMediaItem.Builder(toMediaItem(until))
            .setRemoveVideo(true)
            // The gain follows the whole clip, so a fade-out cut off by the end of the video isn't moved.
            .setEffects(
                Effects(listOf(FxProcessor { clip.fxSettings }, GainProcessor { clip.gainAt(it / 1000) }), emptyList()),
            )
        if (speed != 1f) item.setSpeed(ConstantSpeed(speed))
        return item.build()
    }

    private fun Clip.toEditedItem(project: Project, w: Int, h: Int): EditedMediaItem {
        val media = MediaItem.Builder().setUri(uri)
        if (type == ClipType.Photo) {
            media.setMimeType(MimeTypes.IMAGE_JPEG).setImageDurationMs(endMs - startMs)
        } else {
            media.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(if (endMs >= sourceDurationMs) C.TIME_END_OF_SOURCE else endMs)
                    .build(),
            )
        }

        val video = mutableListOf<Effect>()
        // Speeding up a clip packs its frames closer together, so drop down to the chosen rate.
        if (type == ClipType.Video) video += FrameDropEffect.createDefaultFrameDropEffect(project.fps.toFloat())
        video += Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)

        val audio = mutableListOf<AudioProcessor>()
        val silent = !hasAudio || volume == 0f
        if (!silent && volume != 1f) audio += volumeProcessor(volume)

        val item = EditedMediaItem.Builder(media.build())
            .setEffects(Effects(audio, video))
            .setRemoveAudio(silent)
        if (type == ClipType.Photo) item.setFrameRate(project.fps)
        if (speed != 1f) item.setSpeed(ConstantSpeed(speed))
        return item.build()
    }

    private fun volumeProcessor(volume: Float) = ChannelMixingAudioProcessor().apply {
        putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(1, 1).scaleBy(volume))
        putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2).scaleBy(volume))
    }

    private class ConstantSpeed(private val speed: Float) : SpeedProvider {
        override fun getSpeed(timeUs: Long) = speed
        override fun getNextSpeedChangeTimeUs(timeUs: Long) = C.TIME_UNSET
    }

    private fun ExportException.toFailure(): ExportFailure {
        val text = when (errorCode) {
            in 2000..2999 -> "One of the clips can't be read. It may have been deleted from your gallery."
            in 3000..3999 -> "This phone can't decode one of the clips."
            in 4000..4999 -> "The phone's video encoder failed. Close other video apps, or try 720p at 30 fps."
            else -> "The export stopped unexpectedly. Please try again."
        }
        return ExportFailure("$text ($errorCodeName)", this)
    }

    @RequiresApi(29)
    private fun saveToGallery(file: File, name: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/CutZero")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw ExportFailure("Couldn't create the video in Movies/CutZero.")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            throw ExportFailure("Couldn't save to Movies/CutZero. Check your free storage.", e)
        }
    }

    /** Android 9 has no scoped storage, so write the file directly and tell the gallery about it. */
    @Suppress("DEPRECATION")
    private suspend fun saveLegacy(file: File, name: String): Uri {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "CutZero")
        val target = File(dir, name)
        try {
            dir.mkdirs()
            file.copyTo(target)
        } catch (e: IOException) {
            target.delete()
            throw ExportFailure("Couldn't save to Movies/CutZero. Check storage access and free space.", e)
        }
        return suspendCancellableCoroutine { done ->
            MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf("video/mp4")) { _, uri ->
                if (uri != null) done.resume(uri)
                else done.resumeWithException(ExportFailure("Saved to Movies/CutZero, but the gallery didn't pick it up."))
            }
        }
    }

    companion object {
        /** [Project.resolution] is the short side, so 9:16 at 1080p is 1080x1920. */
        fun outputSize(project: Project): Pair<Int, Int> {
            val short = project.resolution
            val a = project.aspect
            return if (a.w >= a.h) short * a.w / a.h to short else short to short * a.h / a.w
        }

        fun bitrate(project: Project): Int {
            val base = if (project.resolution >= 1080) 10_000_000 else 5_000_000
            val rate = if (project.fps >= 60) 1.5f else 1f
            val quality = if (project.highQuality) 1.6f else 1f
            return (base * rate * quality).toInt()
        }

        fun estimateBytes(project: Project): Long =
            project.durationMs * (bitrate(project) + 128_000L) / 8 / 1000
    }
}
