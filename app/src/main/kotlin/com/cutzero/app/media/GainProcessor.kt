package com.cutzero.app.media

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.AudioFx
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Multiplies 16-bit sound by [gainAt], given the time in microseconds since the clip began. */
class GainProcessor(private val gainAt: (timeUs: Long) -> Float) : BaseAudioProcessor() {
    private var frame = 0L
    private var gain = 1f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val out = replaceOutputBuffer(size)
        val channels = inputAudioFormat.channelCount
        val rate = inputAudioFormat.sampleRate
        while (inputBuffer.remaining() >= 2 * channels) {
            // 16 frames is a third of a millisecond, far too fine to hear as steps.
            if (frame % 16 == 0L) gain = gainAt(frame * 1_000_000 / rate)
            repeat(channels) {
                out.putShort((inputBuffer.short * gain).roundToInt().coerceIn(-32768, 32767).toShort())
            }
            frame++
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    override fun onFlush(streamMetadata: StreamMetadata) {
        frame = 0
    }
}

/** Runs a clip's Audio FX on 16-bit sound. [settings] is asked again for every buffer, so changes are heard live. */
class FxProcessor(private val settings: () -> FxSettings) : BaseAudioProcessor() {
    private var chain: FxChain? = null
    private var block = emptyArray<FloatArray>()
    private var fresh = true

    /** Call when the next sound queued belongs to another clip. */
    fun startClip() {
        fresh = true
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw UnhandledAudioFormatException(inputAudioFormat)
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: StreamMetadata) {
        // The format may have changed, so build the effect again for the first new sound.
        chain = null
        block = Array(inputAudioFormat.channelCount.coerceAtLeast(1)) { FloatArray(FxChain.BLOCK) }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val out = replaceOutputBuffer(size)
        val channels = inputAudioFormat.channelCount
        val now = settings()
        val fx = chain ?: FxChain(inputAudioFormat.sampleRate, channels).also { chain = it; fresh = true }
        if (fresh) fx.restart(now) else fx.set(now)
        fresh = false
        if (fx.idle) {
            out.put(inputBuffer)
            out.flip()
            return
        }
        var left = size / (2 * channels)
        while (left > 0) {
            val n = minOf(left, FxChain.BLOCK)
            for (i in 0 until n) for (c in 0 until channels) block[c][i] = inputBuffer.short / 32_768f
            fx.process(block, n)
            for (i in 0 until n) for (c in 0 until channels) {
                out.putShort((block[c][i] * 32_768f).roundToInt().coerceIn(-32_768, 32_767).toShort())
            }
            left -= n
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }
}

val AudioClip.fxSettings: FxSettings
    get() = FxSettings(if (fxAmount > 0f) fx else AudioFx.None, fxAmount, echoDelayMs, echoDecay)

/**
 * Reads local files, including MP3s without a seek table, so trimming them starts in the right place.
 */
fun soundSourceFactory(context: Context) = DefaultMediaSourceFactory(
    DefaultDataSource.Factory(context),
    DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true),
)
