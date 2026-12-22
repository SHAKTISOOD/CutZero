package com.cutzero.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cutzero.app.data.MediaImporter
import com.cutzero.app.model.Clip
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.junit.runner.RunWith

/** Times each step of opening videos and photos. Results go to logcat under "CutZeroPerf". */
@RunWith(AndroidJUnit4::class)
class LoadProfile {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun profileImport(): Unit = runBlocking {
        val source = try {
            big4k(context)
        } catch (e: ExportException) {
            throw AssumptionViolatedException("This device can't make a 4K test video", e)
        }
        val video = gallery("profile_4k.mp4", "video/mp4") { source.copyTo(it) }
        val photos = (0 until 6).map { i ->
            gallery("profile_$i.jpg", "image/jpeg") { file ->
                val b = Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888)
                val row = IntArray(4000) { Color.rgb(it * 7 % 256, (it + i * 40) % 256, it % 256) }
                repeat(3000) { b.setPixels(row, 0, 4000, 0, it, 4000, 1) }
                file.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            }
        }
        time("metadata of one 4K video") {
            MediaMetadataRetriever().run {
                setDataSource(context, video)
                extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                release()
            }
        }
        time("ten timeline frames from a 4K video") {
            MediaMetadataRetriever().run {
                setDataSource(context, video)
                repeat(10) {
                    getScaledFrameAtTime(it * 3_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 200, 200)
                }
                release()
            }
        }
        val importer = MediaImporter(context)
        val quick = arrayListOf<Clip>()
        time("editor can open, one 300 MB video") { runBlocking { quick += importer.quick(listOf(video)).clips } }
        time("editor can open, six 12 MP photos") { runBlocking { quick += importer.quick(photos).clips } }
        assertTrue(quick.size == 7)
        time("background check, video") { runBlocking { assertTrue(importer.check(quick[0]).width == 3840) } }
        time("background check, photos") { runBlocking { quick.drop(1).forEach { importer.check(it) } } }
        (photos + video).forEach { context.contentResolver.delete(it, null, null) }
    }

    private fun time(what: String, block: () -> Unit) {
        val t = System.nanoTime()
        block()
        Log.i("CutZeroPerf", "$what: ${(System.nanoTime() - t) / 1_000_000} ms")
    }

    private suspend fun gallery(name: String, mime: String, fill: suspend (File) -> Unit): Uri {
        val temp = File(context.cacheDir, name)
        fill(temp)
        val table = if (mime.startsWith("video")) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = context.contentResolver.insert(
            table,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
            },
        )!!
        context.contentResolver.openOutputStream(uri)!!.use { out -> temp.inputStream().use { it.copyTo(out, 1 shl 20) } }
        temp.delete()
        return uri
    }
}

/** A 32 second 4K clip, padded to the 300 MB that phone footage of this length takes up. */
suspend fun big4k(context: Context): File {
    val out = File(context.cacheDir, "fixtures/big4k.mp4")
    if (out.exists()) return out
    out.parentFile!!.mkdirs()
    val short = File(context.cacheDir, "fixtures/short4k.mp4")
    val images = listOf(Color.RED, Color.BLUE).map { color ->
        File(context.cacheDir, "fixtures/uhd$color.jpg").also { f ->
            val b = Bitmap.createBitmap(3840, 2160, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        }
    }
    val items = images.map {
        EditedMediaItem.Builder(
            MediaItem.Builder().setUri(Uri.fromFile(it)).setMimeType("image/jpeg").setImageDurationMs(1000).build(),
        ).setFrameRate(24).build()
    }
    withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { done ->
            Transformer.Builder(context)
                .setVideoMimeType("video/avc")
                .setEncoderFactory(
                    DefaultEncoderFactory.Builder(context).setEnableFallback(false).setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder().setBitrate(20_000_000).build(),
                    ).build(),
                )
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) = done.resume(Unit)
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) =
                        done.resumeWithException(exportException)
                }).build().start(Composition.Builder(EditedMediaItemSequence.withVideoFrom(items)).build(), short.path)
        }
    }
    // Repeat the two seconds sixteen times without encoding again.
    val part = File(out.path + ".part")
    val muxer = MediaMuxer(part.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val extractor = MediaExtractor().apply { setDataSource(short.path); selectTrack(0) }
    val track = muxer.addTrack(extractor.getTrackFormat(0))
    muxer.start()
    val buffer = ByteBuffer.allocate(16 shl 20)
    val info = MediaCodec.BufferInfo()
    repeat(16) { round ->
        extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.set(0, size, round * 2_000_000L + extractor.sampleTime, extractor.sampleFlags and 1)
            muxer.writeSampleData(track, buffer, info)
            extractor.advance()
        }
    }
    muxer.stop()
    muxer.release()
    extractor.release()
    // A "free" box is ignored by players, so this only changes the size on disk.
    val pad = (300_000_000 - part.length()).toInt().coerceAtLeast(8)
    RandomAccessFile(part, "rw").use {
        it.seek(it.length())
        it.writeInt(pad)
        it.write("free".toByteArray())
        val block = ByteArray(1 shl 20)
        var left = pad - 8
        while (left > 0) {
            val n = minOf(left, block.size)
            it.write(block, 0, n)
            left -= n
        }
    }
    part.renameTo(out)
    return out
}
