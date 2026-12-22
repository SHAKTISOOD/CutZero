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

/**
 * Reads local files, including MP3s without a seek table, so trimming them starts in the right place.
 */
fun soundSourceFactory(context: Context) = DefaultMediaSourceFactory(
    DefaultDataSource.Factory(context),
    DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true),
)
