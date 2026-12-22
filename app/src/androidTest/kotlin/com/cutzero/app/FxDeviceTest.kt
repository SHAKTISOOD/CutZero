package com.cutzero.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cutzero.app.data.Proxies
import com.cutzero.app.export.Exporter
import com.cutzero.app.media.PreviewMixer
import com.cutzero.app.model.AspectRatio
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.AudioFx
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.Project
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Compares the sound of the live preview with the sound in the exported MP4. */
@RunWith(AndroidJUnit4::class)
class FxDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "fixtures").apply { mkdirs() }
    private val rate = 48_000

    private val tone by lazy { Uri.fromFile(File(dir, "fx.wav").apply { writeBytes(wav(8)) }).toString() }

    private fun sound(second: Long, fx: AudioFx) = AudioClip(
        uri = tone, name = "tone", sourceDurationMs = 8_000, startMs = 1_000, endMs = 2_000, atMs = second * 1_000, fx = fx, fxAmount = 1f,
    )

    @Test fun previewSoundsLikeTheExport(): Unit = runBlocking {
        val audio = listOf(sound(0, AudioFx.Chipmunk), sound(1, AudioFx.None), sound(2, AudioFx.Deep), sound(3, AudioFx.Radio))
        val exported = export(audio)
        val preview = preview(audio, 4.0) {}
        for ((name, x) in listOf("export" to exported, "preview" to preview)) {
            assertTrue("$name chipmunk", level(x, 659.26, 0.3, 0.9) > 0.15)
            assertTrue("$name chipmunk has no original", level(x, 440.0, 0.3, 0.9) < 0.02)
            // The next clip is clean from its very start, so effects switch exactly at the cut.
            assertEquals("$name plain", 0.2, level(x, 440.0, 1.03, 1.13), 0.02)
            assertTrue("$name plain has no chipmunk", level(x, 659.26, 1.03, 1.13) < 0.02)
            assertTrue("$name deep", level(x, 329.63, 2.3, 2.9) > 0.15)
        }
        for (hz in listOf(329.63, 440.0, 659.26, 1320.0)) for (second in 0..3) {
            val a = level(exported, hz, second + 0.3, second + 0.9)
            assertEquals("$hz Hz in clip $second", a, level(preview, hz, second + 0.3, second + 0.9), 0.02)
        }
    }

    @Test fun changesAreHeardWhilePlaying(): Unit = runBlocking {
        val before = sound(0, AudioFx.None).copy(endMs = 6_000)
        val x = preview(listOf(before), 4.8) { mixer ->
            delay(800)
            mixer.update(listOf(before.copy(fx = AudioFx.Deep)))
        }
        assertEquals("plain first", 0.2, level(x, 440.0, 0.1, 0.5), 0.02)
        assertTrue("deep later", level(x, 329.63, 3.8, 4.6) > 0.15)
        assertTrue("without the original", level(x, 440.0, 3.8, 4.6) < 0.02)
    }

    @Test fun previewCopyIsSmallAndComplete(): Unit = runBlocking {
        val clip = Clip(
            uri = Uri.fromFile(hd()).toString(), type = ClipType.Video, sourceDurationMs = 3_000, endMs = 3_000, width = 1080, height = 1920,
        )
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val made = withContext(Dispatchers.Main) {
            val proxies = Proxies(context, scope)
            proxies.wantSmoother(clip)
            assertEquals("the original until it is done", clip.uri, proxies.previewUri(clip.uri))
            proxies.setActive(true)
            repeat(600) { if (proxies.version == 0) delay(100) }
            proxies.previewUri(clip.uri)
        }
        scope.cancel()
        assertTrue(made, made.contains("/proxies/"))
        MediaMetadataRetriever().run {
            setDataSource(context, Uri.parse(made))
            assertEquals(3_000.0, extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toDouble(), 100.0)
            val frame = getFrameAtTime(0)!!
            assertEquals(540 to 960, frame.width to frame.height)
            release()
        }
        File(Uri.parse(made).path!!).delete()
    }

    private suspend fun export(audio: List<AudioClip>): Sound {
        val photo = Clip(uri = Uri.fromFile(photo()).toString(), type = ClipType.Photo, sourceDurationMs = 60_000, endMs = 4_000)
        return decode(Exporter(context).export(project(listOf(photo)).copy(audio = audio)) {}.uri)
    }

    private suspend fun hd(): File {
        val out = File(dir, "hd.mp4")
        val photo = Clip(uri = Uri.fromFile(photo()).toString(), type = ClipType.Photo, sourceDurationMs = 60_000, endMs = 3_000)
        val video = Exporter(context).export(project(listOf(photo)).copy(resolution = 1080)) {}
        context.contentResolver.openInputStream(video.uri)!!.use { i -> out.outputStream().use { i.copyTo(it) } }
        return out
    }

    private fun project(clips: List<Clip>) = Project(
        name = "Fx", aspect = AspectRatio.Portrait, clips = clips, createdAt = 0, updatedAt = 0, resolution = 720, fps = 30,
    )

    private fun photo() = File(dir, "fx.jpg").also { file ->
        val b = Bitmap.createBitmap(540, 960, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        file.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }

    /** Plays through the real preview mixer and keeps what it would send to the speaker. */
    private suspend fun preview(audio: List<AudioClip>, seconds: Double, during: suspend (PreviewMixer) -> Unit): Sound {
        val heard = Capture()
        withContext(Dispatchers.Main) {
            val mixer = PreviewMixer(context, heard)
            mixer.load(audio, 0)
            mixer.prepare(0)
            mixer.play()
            during(mixer)
            repeat(100) { if (heard.size < seconds * rate) delay(100) }
            mixer.release()
        }
        return Sound(heard.samples(), rate)
    }

    private class Capture : TeeAudioProcessor.AudioBufferSink {
        private val kept = ArrayList<FloatArray>()

        @Volatile var size = 0
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) = Unit

        @Synchronized override fun handleBuffer(buffer: ByteBuffer) {
            val pcm = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            kept += FloatArray(pcm.remaining() / 2) { pcm.get(it * 2) / 32_768f }
            size += kept.last().size
        }

        @Synchronized fun samples(): FloatArray = kept.flatMap { it.asList() }.toFloatArray()
    }

    private class Sound(val x: FloatArray, val rate: Int)

    private fun level(sound: Sound, hz: Double, from: Double, to: Double): Double {
        val x = sound.x
        val rate = sound.rate
        val a = (from * rate).toInt()
        val b = (to * rate).toInt()
        assertTrue("only ${x.size} samples", b <= x.size)
        var re = 0.0
        var im = 0.0
        for (i in a until b) {
            re += x[i] * cos(2 * PI * hz * i / rate)
            im += x[i] * sin(2 * PI * hz * i / rate)
        }
        return 2 * sqrt(re * re + im * im) / (b - a)
    }

    private fun decode(uri: Uri): Sound {
        val extractor = MediaExtractor().apply { setDataSource(context, uri, null) }
        val track = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
        }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        val out = ArrayList<Float>()
        while (true) {
            val i = codec.dequeueInputBuffer(5_000)
            if (i >= 0) {
                val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                codec.queueInputBuffer(
                    i, 0, n.coerceAtLeast(0), extractor.sampleTime.coerceAtLeast(0), if (n < 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                )
                extractor.advance()
            }
            val o = codec.dequeueOutputBuffer(info, 5_000)
            if (o < 0) continue
            val pcm = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
            while (pcm.remaining() >= 2) { out += pcm.get() / 32_768f; pcm.get() }
            codec.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        val codecRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        codec.release()
        extractor.release()
        return Sound(out.toFloatArray(), codecRate)
    }

    /** A 440 Hz stereo tone at 20% level. */
    private fun wav(seconds: Int): ByteArray {
        val bytes = rate * seconds * 4
        val b = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(bytes)
        repeat(rate * seconds) { i ->
            val s = (sin(2 * PI * 440 * i / rate) * 0.2 * 32_767).toInt().toShort()
            b.putShort(s).putShort(s)
        }
        return b.array()
    }
}
