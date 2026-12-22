package com.cutzero.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cutzero.app.export.ExportFailure
import com.cutzero.app.export.ExportedVideo
import com.cutzero.app.export.Exporter
import com.cutzero.app.data.Waveforms
import com.cutzero.app.model.AspectRatio
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.Project
import com.cutzero.app.model.TextClip
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Renders real edits on the device and checks the MP4 that lands in the gallery. */
@RunWith(AndroidJUnit4::class)
class ExportTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "fixtures").apply { mkdirs() }

    @Test fun editedProjectExportsAt1080pWithSound(): Unit = runBlocking {
        val uri = Uri.fromFile(sourceVideo()).toString()
        // Reordered, sped up, slowed down, turned down, plus a photo with no sound of its own.
        val clips = listOf(
            Clip(uri = uri, type = ClipType.Video, sourceDurationMs = 4000, startMs = 2200, endMs = 4000, speed = 2f, hasAudio = true),
            Clip(uri = Uri.fromFile(photo("green", Color.GREEN)).toString(), type = ClipType.Photo, sourceDurationMs = 60_000, endMs = 1000),
            Clip(uri = uri, type = ClipType.Video, sourceDurationMs = 4000, startMs = 500, endMs = 1500, speed = 0.5f, volume = 0.5f, hasAudio = true),
        )
        val progress = mutableListOf<Int>()
        val video = Exporter(context).export(project(clips, 1080, 30)) { progress += it }

        assertEquals(1080 to 1920, displaySize(video))
        assertEquals("size shown to the user", 1080 to 1920, video.width to video.height)
        assertEquals(3900.0, duration(video).toDouble(), 150.0)
        assertDominant("blue", video, 450)
        assertDominant("green", video, 1400)
        assertDominant("red", video, 2900)
        assertEquals(setOf("video/avc", "audio/mp4a-latm"), trackTypes(video))
        // The source tone has an RMS of about 8,500.
        assertEquals("2x clip", 8_500.0, loudness(video, 150, 750), 1_500.0)
        assertTrue("photo is silent", loudness(video, 1_050, 1_750) < 200)
        assertEquals("clip at half volume", 4_250.0, loudness(video, 2_100, 3_700), 1_000.0)
        assertTrue("progress only goes up: $progress", progress == progress.sorted() && progress.all { it in 0..99 })
    }

    @Test fun landscape720pWithMutedClips(): Unit = runBlocking {
        val clip = Clip(
            uri = Uri.fromFile(sourceVideo()).toString(), type = ClipType.Video,
            sourceDurationMs = 4000, endMs = 1500, volume = 0f, hasAudio = true,
        )
        val video = Exporter(context).export(project(listOf(clip), 720, 60).copy(aspect = AspectRatio.Landscape)) {}
        assertEquals(1280 to 720, displaySize(video))
        assertEquals(1500.0, duration(video).toDouble(), 150.0)
    }

    @Test fun deletedSourceGivesAClearMessage(): Unit = runBlocking {
        val clip = Clip(uri = "file:///nope.mp4", type = ClipType.Video, sourceDurationMs = 4000, endMs = 1500)
        try {
            Exporter(context).export(project(listOf(clip), 720, 30)) {}
            fail("Export should not succeed")
        } catch (e: ExportFailure) {
            assertTrue(e.message!!.startsWith("Clip 1 can't be opened"))
        }
    }

    @Test fun audioTracksMixWithGapsFadesBoostAndTrim(): Unit = runBlocking {
        val tone = Uri.fromFile(File(dir, "long.wav").apply { writeBytes(wav(8, 6_000)) }).toString()
        fun sound(at: Long, length: Long, lane: Int = 0) = AudioClip(
            uri = tone, name = "tone", sourceDurationMs = 8_000, startMs = 500, endMs = 500 + length, atMs = at, lane = lane,
        )
        val photo = Clip(
            uri = Uri.fromFile(photo("green", Color.GREEN)).toString(), type = ClipType.Photo,
            sourceDurationMs = 60_000, endMs = 10_000,
        )
        val audio = listOf(
            sound(1_000, 4_000).copy(fadeInMs = 2_000, fadeOutMs = 1_000),
            sound(6_000, 1_000).copy(volume = 2f),
            // A second track that runs past the end of the video.
            sound(8_000, 6_000, lane = 1).copy(volume = 0.5f),
            sound(6_000, 1_000, lane = 2).copy(muted = true),
        )
        val video = Exporter(context).export(project(listOf(photo), 720, 30).copy(audio = audio)) {}

        // The tone has an RMS of about 4,240.
        assertEquals("length follows the video", 10_000.0, duration(video).toDouble(), 150.0)
        assertTrue("silent before", loudness(video, 100, 850) < 100)
        assertEquals("fading in", 1_060.0, loudness(video, 1_450, 1_550), 350.0)
        assertEquals("nearly in", 3_180.0, loudness(video, 2_450, 2_550), 450.0)
        assertEquals("full", 4_240.0, loudness(video, 3_100, 3_900), 300.0)
        assertEquals("fading out", 2_120.0, loudness(video, 4_450, 4_550), 450.0)
        assertTrue("silent gap", loudness(video, 5_150, 5_850) < 100)
        assertEquals("200% boost", 8_480.0, loudness(video, 6_150, 6_850), 600.0)
        assertEquals("second track", 2_120.0, loudness(video, 8_150, 9_800), 300.0)
    }

    @Test fun extractedAudioFollowsTheClipSpeed(): Unit = runBlocking {
        val uri = Uri.fromFile(sourceVideo()).toString()
        val clip = Clip(uri = uri, type = ClipType.Video, sourceDurationMs = 4000, endMs = 4000, speed = 2f, volume = 0f, hasAudio = true)
        val sound = AudioClip(
            uri = uri, name = "Extracted", sourceDurationMs = 4000, startMs = 0, endMs = 3000, speed = 2f, fadeOutMs = 500,
        )
        val video = Exporter(context).export(project(listOf(clip), 720, 30).copy(audio = listOf(sound))) {}
        assertEquals(2_000.0, duration(video).toDouble(), 150.0)
        assertEquals("plays at double speed", 8_500.0, loudness(video, 150, 900), 1_200.0)
        assertEquals("fade is timed on the timeline", 4_250.0, loudness(video, 1_200, 1_300), 1_100.0)
        assertTrue("ends on time", loudness(video, 1_620, 1_900) < 150)
    }

    @Test fun textAppearsOnlyWhereAndWhenItShould(): Unit = runBlocking {
        val photo = Clip(
            uri = Uri.fromFile(photo("blue", Color.BLUE)).toString(), type = ClipType.Photo,
            sourceDurationMs = 60_000, endMs = 3_000,
        )
        val second = photo.copy(id = "second")
        val text = TextClip(
            text = "████", atMs = 2_000, durationMs = 2_000, color = Color.RED, size = 0.15f, x = 0.5f, y = 0.25f,
        )
        val video = Exporter(context).export(project(listOf(photo, second), 1080, 30).copy(texts = listOf(text))) {}
        fun seen(ms: Long, x: Float, y: Float) = pixel(video, ms, x, y).let { if (Color.red(it) > Color.blue(it)) "text" else "video" }
        assertEquals("before", "video", seen(1_800, 0.5f, 0.25f))
        assertEquals("during, first clip", "text", seen(2_300, 0.5f, 0.25f))
        assertEquals("during, across the cut", "text", seen(3_700, 0.5f, 0.25f))
        assertEquals("after", "video", seen(4_300, 0.5f, 0.25f))
        assertEquals("not mirrored to the bottom", "video", seen(2_300, 0.5f, 0.75f))
        assertEquals("not at the side", "video", seen(2_300, 0.05f, 0.25f))
    }

    @Test fun waveformShowsWhereTheSoundIs(): Unit = runBlocking {
        val uri = Uri.fromFile(File(dir, "wave.wav").apply { writeBytes(wav(3, 16_000)) }).toString()
        val waves = Waveforms(context, kotlinx.coroutines.CoroutineScope(Dispatchers.Main))
        withContext(Dispatchers.Main) {
            repeat(100) {
                if ((waves.get(uri)?.size ?: 0) < 149) kotlinx.coroutines.delay(50)
            }
            val wave = waves.get(uri)!!
            assertEquals(150.0, wave.size.toDouble(), 2.0)
            assertEquals(16_000 / 32_768f, wave.peak(1_000, 1_500), 0.03f)
        }
    }

    @Test fun exportIsDatedNowAndKeepsNoLocation(): Unit = runBlocking {
        val old = File(dir, "old.mp4")
        val extractor = android.media.MediaExtractor().apply { setDataSource(sourceVideo().path) }
        val muxer = android.media.MediaMuxer(old.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setLocation(51.5f, -0.12f)
        repeat(extractor.trackCount) {
            muxer.addTrack(extractor.getTrackFormat(it))
            extractor.selectTrack(it)
        }
        muxer.start()
        val buffer = java.nio.ByteBuffer.allocate(4 shl 20)
        val info = android.media.MediaCodec.BufferInfo()
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.set(0, size, extractor.sampleTime, extractor.sampleFlags and 1)
            muxer.writeSampleData(extractor.sampleTrackIndex, buffer, info)
            extractor.advance()
        }
        muxer.stop()
        muxer.release()
        extractor.release()
        // Backdate the file: creation and modification time follow the version byte and flags of "mvhd".
        val bytes = old.readBytes()
        val at = String(bytes, Charsets.ISO_8859_1).lastIndexOf("mvhd") + 8
        java.nio.ByteBuffer.wrap(bytes).putInt(at, 0xB6D0_0000.toInt()).putInt(at + 4, 0xB6D0_0000.toInt())
        old.writeBytes(bytes)
        fun tag(file: File, key: Int) = MediaMetadataRetriever().run {
            setDataSource(file.path)
            extractMetadata(key).also { release() }
        }
        assertEquals("source has a location", true, tag(old, MediaMetadataRetriever.METADATA_KEY_LOCATION) != null)
        assertTrue("source is old", tag(old, MediaMetadataRetriever.METADATA_KEY_DATE)!!.startsWith("2001"))

        val clip = Clip(
            uri = Uri.fromFile(old).toString(), type = ClipType.Video,
            sourceDurationMs = 4000, endMs = 2000, hasAudio = true,
        )
        val video = Exporter(context).export(project(listOf(clip), 720, 30)) {}
        assertEquals(null, read(video) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION) })
        val date = read(video) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE) }!!
        val format = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss", java.util.Locale.US)
        format.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val age = System.currentTimeMillis() - format.parse(date.take(15))!!.time
        assertTrue("dated now, not $date", age in -5_000..120_000)
    }

    /** Loudness (RMS) of the exported sound between two times, decoded with the device's AAC decoder. */
    private fun loudness(video: ExportedVideo, fromMs: Long, toMs: Long): Double {
        val extractor = MediaExtractor().apply { setDataSource(context, video.uri, null) }
        val track = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
        }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var sum = 0.0
        var count = 0L
        var sent = false
        try {
            while (true) {
                if (!sent) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        sent = n < 0
                        codec.queueInputBuffer(
                            i, 0, n.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0),
                            if (sent) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                        )
                        extractor.advance()
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o < 0) continue
                if (info.presentationTimeUs / 1000 in fromMs until toMs) {
                    val pcm = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                    while (pcm.hasRemaining()) { val s = pcm.get().toDouble(); sum += s * s; count++ }
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            codec.release()
            extractor.release()
        }
        assertTrue("no sound data between $fromMs and $toMs ms", count > 0)
        return sqrt(sum / count)
    }

    private fun project(clips: List<Clip>, resolution: Int, fps: Int) = Project(
        name = "Test", aspect = AspectRatio.Portrait, clips = clips,
        createdAt = 0, updatedAt = 0, resolution = resolution, fps = fps,
    )

    private fun <T> read(video: ExportedVideo, block: (MediaMetadataRetriever) -> T): T {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, video.uri)
            return block(r)
        } finally {
            r.release()
        }
    }

    private fun duration(video: ExportedVideo) =
        read(video) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() }

    private fun displaySize(video: ExportedVideo) = read(video) {
        val f = it.getFrameAtTime(0)!!
        f.width to f.height
    }

    private fun pixel(video: ExportedVideo, ms: Long, x: Float, y: Float) = read(video) {
        val f = it.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)!!
        f.getPixel((f.width * x).toInt(), (f.height * y).toInt())
    }

    private fun assertDominant(expected: String, video: ExportedVideo, ms: Long) {
        val pixel = pixel(video, ms, 0.5f, 0.5f)
        val seen = mapOf("red" to Color.red(pixel), "green" to Color.green(pixel), "blue" to Color.blue(pixel))
            .maxByOrNull { it.value }!!.key
        assertEquals("colour at $ms ms", expected, seen)
    }

    private fun trackTypes(video: ExportedVideo): Set<String?> {
        val e = MediaExtractor()
        try {
            e.setDataSource(context, video.uri, null)
            return (0 until e.trackCount).map { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }.toSet()
        } finally {
            e.release()
        }
    }

    private fun photo(name: String, color: Int): File = File(dir, "$name.jpg").also { file ->
        val b = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        file.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }

    /** 2 s of red then 2 s of blue, with a 440 Hz stereo tone. */
    private suspend fun sourceVideo(): File {
        val out = File(dir, "source.mp4")
        if (out.exists()) return out
        val tone = File(dir, "tone.wav").apply { writeBytes(wav(4)) }
        val pictures = listOf(photo("red", Color.RED), photo("blue", Color.BLUE)).map {
            EditedMediaItem.Builder(
                MediaItem.Builder().setUri(Uri.fromFile(it)).setMimeType("image/jpeg").setImageDurationMs(2000).build(),
            ).setFrameRate(30).build()
        }
        val sound = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(tone))).build()
        val composition = Composition.Builder(
            EditedMediaItemSequence.withVideoFrom(pictures),
            EditedMediaItemSequence.withAudioFrom(listOf(sound)),
        ).build()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { done ->
                Transformer.Builder(context).addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) = done.resume(Unit)
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) =
                        done.resumeWithException(exportException)
                }).build().start(composition, out.path)
            }
        }
        return out
    }

    private fun wav(seconds: Int, level: Int = 12_000): ByteArray {
        val rate = 48_000
        val bytes = rate * seconds * 4
        val b = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(bytes)
        repeat(rate * seconds) { i ->
            val s = (sin(2 * PI * 440 * i / rate) * level).toInt().toShort()
            b.putShort(s).putShort(s)
        }
        return b.array()
    }
}
