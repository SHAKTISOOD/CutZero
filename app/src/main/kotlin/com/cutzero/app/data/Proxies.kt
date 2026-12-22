package com.cutzero.app.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Makes small 540p stand-ins for clips that are too heavy to scrub smoothly, one at a time in the
 * background. Only the preview uses them; exports always read the original file.
 */
class Proxies(private val context: Context, private val scope: CoroutineScope) {
    private val dir = File(context.cacheDir, "proxies")

    // Everything below is touched only on the main thread.
    private val ready = HashMap<String, String>()
    private val failed = HashSet<String>()
    private val queue = LinkedHashMap<String, Clip>()
    private var job: Job? = null
    private var active = false

    /** Goes up when a stand-in becomes available. */
    var version by mutableIntStateOf(0)
        private set

    /** Progress of the one being made, or null. */
    var percent by mutableStateOf<Int?>(null)
        private set

    val working get() = job?.isActive == true

    /** What the preview should open for this file. */
    fun previewUri(uri: String): String = ready[uri] ?: uri

    /** Finds stand-ins made earlier for the open project's [clips], and queues the ones that are missing. */
    fun want(clips: List<Clip>) {
        // Work left over from another project only slows this one down.
        val here = clips.mapTo(HashSet()) { it.uri }
        val current = queue.keys.firstOrNull()
        queue.keys.retainAll(here)
        if (current != null && current !in here) {
            job?.cancel()
            job = null
            percent = null
            next()
        }
        val heavy = clips.filter { it.ready && it.type == ClipType.Video && min(it.width, it.height) > FULL_HD }
            .distinctBy { it.uri }.filter { it.uri !in ready }
        if (heavy.isEmpty()) return
        scope.launch {
            var found = false
            for (clip in heavy) {
                val file = withContext(Dispatchers.IO) { fileFor(clip.uri).takeIf { it.exists() } }
                if (file != null) {
                    withContext(Dispatchers.IO) { file.setLastModified(System.currentTimeMillis()) }
                    ready[clip.uri] = Uri.fromFile(file).toString()
                    found = true
                } else {
                    add(clip)
                }
            }
            if (found) version++
        }
    }

    /** For a clip that turned out to drop frames on this phone, whatever its size. */
    fun wantSmoother(clip: Clip) {
        if (clip.uri !in ready && min(clip.width, clip.height) > SHORT_SIDE) add(clip)
    }

    private fun add(clip: Clip) {
        if (clip.uri in failed || clip.uri in queue) return
        queue[clip.uri] = clip
        next()
    }

    /** Runs only while the editor is open. Exports need the phone's video chip for themselves. */
    fun setActive(on: Boolean) {
        active = on
        if (on) next() else pause()
    }

    /** Gives the video decoder back to the player. The work starts over the next time the editor opens. */
    fun pause() {
        active = false
        job?.cancel()
        percent = null
    }

    private fun next() {
        if (!active || working) return
        job = scope.launch {
            while (true) {
                // Lets the editor settle first, so opening a project is never slowed down by this.
                delay(1_500)
                val clip = queue.values.firstOrNull() ?: break
                try {
                    val file = make(clip)
                    ready[clip.uri] = Uri.fromFile(file).toString()
                    version++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Not essential: the preview keeps using the original.
                    Log.w("CutZero", "No preview copy", e)
                    failed += clip.uri
                }
                queue.remove(clip.uri)
                percent = null
            }
        }
    }

    private fun fileFor(uri: String) = File(dir, MediaKey.of(context, uri) + ".mp4")

    private suspend fun make(clip: Clip): File {
        val out = withContext(Dispatchers.IO) {
            dir.mkdirs()
            trim()
            val needed = clip.sourceDurationMs * BITRATE / 8_000 * 3 / 2
            check(dir.usableSpace > needed + KEEP_FREE) { "Not enough free storage" }
            fileFor(clip.uri)
        }
        if (withContext(Dispatchers.IO) { out.exists() }) return out
        val temp = File(dir, "working.tmp")
        try {
            percent = 0
            render(clip, temp)
            check(withContext(Dispatchers.IO) { temp.renameTo(out) }) { "Could not save" }
        } finally {
            temp.delete()
        }
        return out
    }

    private suspend fun render(clip: Clip, output: File) = suspendCancellableCoroutine { done ->
        val encoder = DefaultEncoderFactory.Builder(context).setRequestedVideoEncoderSettings(
            // Frequent keyframes are what make scrubbing smooth.
            VideoEncoderSettings.Builder().setBitrate(BITRATE).setiFrameIntervalSeconds(0.5f).build(),
        ).build()
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setEncoderFactory(encoder)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) = done.resume(Unit)
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) =
                    done.resumeWithException(exportException)
            }).build()
        val item = EditedMediaItem.Builder(MediaItem.fromUri(clip.uri))
            .setEffects(
                Effects(
                    emptyList(),
                    listOf(FrameDropEffect.createDefaultFrameDropEffect(30f), Presentation.createForShortSide(SHORT_SIDE)),
                ),
            ).build()
        val sequence = if (clip.hasAudio) EditedMediaItemSequence.withAudioAndVideoFrom(listOf(item))
        else EditedMediaItemSequence.withVideoFrom(listOf(item))
        val composition = Composition.Builder(sequence)
            .setHdrMode(
                if (Build.VERSION.SDK_INT >= 29) Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                else Composition.HDR_MODE_KEEP_HDR,
            ).build()
        done.invokeOnCancellation { transformer.cancel() }
        transformer.start(composition, output.path)
        scope.launch {
            val holder = ProgressHolder()
            while (done.isActive) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) percent = holder.progress
                delay(400)
            }
        }
    }

    /** Drops the stand-ins that have gone unused the longest. They can always be made again. */
    private fun trim() {
        val used = ready.values.mapNotNull { Uri.parse(it).path }.toSet()
        var total = 0L
        dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.forEach {
            total += it.length()
            if (total > MAX_TOTAL && it.path !in used) it.delete()
        }
    }

    private companion object {
        const val FULL_HD = 1080
        const val SHORT_SIDE = 540
        const val BITRATE = 4_000_000
        const val KEEP_FREE = 500_000_000L
        const val MAX_TOTAL = 1_500_000_000L
    }
}
