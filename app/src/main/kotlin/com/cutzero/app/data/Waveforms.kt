package com.cutzero.app.data

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Loudest level, 0 to 255, in each 20 ms slice of a file. [size] grows while the file is read. */
class Waveform internal constructor(private var data: ByteArray, @Volatile var size: Int) {
    /** Peak from 0 to 1 between two source times. */
    fun peak(fromMs: Long, toMs: Long): Float {
        val a = (fromMs / SLICE_MS).toInt().coerceAtLeast(0)
        val b = max(a + 1L, (toMs + SLICE_MS - 1) / SLICE_MS).toInt().coerceAtMost(size)
        var best = 0
        val d = data
        for (i in a until b) best = max(best, d[i].toInt() and 0xFF)
        return best / 255f
    }

    internal fun put(slice: Int, level: Int) {
        if (slice >= data.size) data = data.copyOf(max(slice + 1, data.size * 2))
        if (level > (data[slice].toInt() and 0xFF)) data[slice] = level.toByte()
        if (slice >= size) size = slice + 1
    }

    internal fun bytes() = data.copyOf(size)

    companion object {
        const val SLICE_MS = 20L
    }
}

/**
 * Decodes sound files in the background, one at a time, and draws them in as they load. Results are
 * cached on disk, so each file is decoded only once. Read [version] while drawing to be redrawn.
 */
class Waveforms(private val context: Context, private val scope: CoroutineScope) {
    private val loaded = HashMap<String, Waveform>()
    private val queue = LinkedHashSet<String>()
    private var running = false
    private val cacheDir = File(context.cacheDir, "waveforms")

    var version by mutableIntStateOf(0)
        private set

    fun get(uri: String): Waveform? {
        loaded[uri]?.let { return it }
        if (queue.add(uri) && !running) run()
        return null
    }

    private fun run() {
        running = true
        scope.launch(Dispatchers.Main) {
            while (true) {
                val uri = queue.firstOrNull { it !in loaded } ?: break
                val cache = File(cacheDir, key(uri))
                val saved = withContext(Dispatchers.IO) { if (cache.exists()) cache.readBytes() else null }
                val wave = if (saved != null) Waveform(saved, saved.size) else Waveform(ByteArray(4096), 0)
                loaded[uri] = wave
                version++
                if (saved == null) {
                    try {
                        withContext(Dispatchers.Default) {
                            decode(uri, wave) { scope.launch(Dispatchers.Main) { version++ } }
                        }
                        withContext(Dispatchers.IO) {
                            cacheDir.mkdirs()
                            cache.writeBytes(wave.bytes())
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("CutZero", "No waveform", e)
                    }
                    version++
                }
            }
            queue.clear()
            running = false
        }
    }

    private fun key(uri: String) =
        MessageDigest.getInstance("SHA-1").digest(uri.toByteArray()).joinToString("") { "%02x".format(it) }

    private suspend fun decode(uri: String, into: Waveform, onProgress: () -> Unit) = withContext(Dispatchers.Default) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, Uri.parse(uri), null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()
            var out = format
            val info = MediaCodec.BufferInfo()
            var sent = false
            var lastReport = System.nanoTime()
            while (true) {
                ensureActive()
                if (!sent) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        sent = n < 0
                        if (sent) codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        else codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) out = codec.outputFormat
                if (o < 0) continue
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(o)!!
                    buffer.position(info.offset).limit(info.offset + info.size)
                    measure(buffer.order(ByteOrder.nativeOrder()), out, info.presentationTimeUs, into)
                }
                codec.releaseOutputBuffer(o, false)
                if (System.nanoTime() - lastReport > 300_000_000) {
                    lastReport = System.nanoTime()
                    onProgress()
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            try {
                codec?.release()
            } finally {
                extractor.release()
            }
        }
    }

    private fun measure(pcm: ByteBuffer, format: MediaFormat, timeUs: Long, into: Waveform) {
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else AudioFormat.ENCODING_PCM_16BIT
        val width = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val frames = pcm.remaining() / (width * channels)
        val base = pcm.position()
        // Every fourth frame is plenty for a drawing and four times faster.
        for (f in 0 until frames step 4) {
            val at = base + f * width * channels
            val level = if (width == 2) abs(pcm.getShort(at).toInt()) / 128 else (abs(pcm.getFloat(at)) * 255).toInt()
            val slice = ((timeUs.coerceAtLeast(0) + f * 1_000_000L / rate) / (Waveform.SLICE_MS * 1000)).toInt()
            into.put(slice, level.coerceIn(0, 255))
        }
    }
}
