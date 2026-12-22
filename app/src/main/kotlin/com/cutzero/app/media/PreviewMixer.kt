package com.cutzero.app.media

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import com.cutzero.app.model.AudioClip
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Plays the audio tracks alongside the video preview. Each lane is one gapless playlist where the
 * empty stretches are silence, so a lane's position is simply the timeline position.
 * Tests pass [listener] to receive the finished sound.
 */
class PreviewMixer(private val context: Context, private val listener: TeeAudioProcessor.AudioBufferSink? = null) {
    private val lanes = mutableMapOf<Int, Lane>()
    private var ready = false
    private var lastAt = -1L
    private var lastMoved = 0L
    private var holding = false

    /** Set while recording without headphones, so the microphone doesn't pick up the speaker. */
    var silenced = false
        set(value) {
            field = value
            lanes.values.forEach { it.applyGain() }
        }

    fun load(audio: List<AudioClip>, atMs: Long) {
        val byLane = audio.groupBy { it.lane }
        lanes.keys.filter { it !in byLane }.forEach { lanes.remove(it)?.release() }
        byLane.forEach { (lane, clips) -> lanes.getOrPut(lane) { Lane() }.load(clips.sortedBy { it.atMs }, atMs) }
    }

    /** Applies new loudness, fades and effects without interrupting what is playing. */
    fun update(audio: List<AudioClip>) {
        val byLane = audio.groupBy { it.lane }
        lanes.forEach { (lane, player) -> player.update(byLane[lane].orEmpty()) }
    }

    fun prepare(atMs: Long) {
        ready = true
        lanes.values.forEach { it.prepare(atMs) }
    }

    fun stop() {
        ready = false
        lanes.values.forEach { it.stop() }
    }

    fun seek(atMs: Long) = lanes.values.forEach { it.seek(atMs) }

    fun play() {
        lastMoved = now()
        holding = false
        lanes.values.forEach { it.play() }
    }

    fun pause() {
        holding = false
        lanes.values.forEach { it.pause() }
    }

    /** Called every frame while playing: applies fades and keeps the lanes in step with the video. */
    fun tick(atMs: Long) {
        val now = now()
        if (atMs != lastAt) {
            lastAt = atMs
            lastMoved = now
        }
        // A busy phone can stall the video for a moment, usually at a cut. The sound waits for it,
        // which is far less noticeable than running ahead and then jumping back.
        val stalled = now - lastMoved > STALL_MS
        if (stalled != holding) {
            holding = stalled
            lanes.values.forEach { it.hold(stalled) }
        }
        lanes.values.forEach { it.tick(atMs, now) }
    }

    private fun now() = System.nanoTime() / 1_000_000

    fun release() {
        lanes.values.forEach { it.release() }
        lanes.clear()
    }

    private inner class Lane {
        /** One playlist entry. [clip] is null for silence. */
        private inner class Part(var clip: AudioClip?, val startMs: Long, val durationMs: Long)

        private var parts = emptyList<Part>()
        private var wantsPlay = false

        // Seeking takes time, so a correction aims ahead by however long the last ones took.
        private var leadMs = 0L
        private var driftingSince = 0L
        private var nextSync = 0L
        private var waitMs = MIN_SYNC_GAP_MS
        private var checkLead = false

        // Read by the playback thread, which handles sound slightly before it is heard.
        @Volatile
        private var sounds = emptyMap<String, AudioClip>()

        @Volatile
        private var feeding: AudioClip? = null
        private val fx = FxProcessor { feeding?.let { sounds[it.id] ?: it }?.fxSettings ?: FxSettings() }

        // Player volume stops at 100%, so anything above that is boosted in the sound itself.
        private val boost = GainProcessor { feeding?.let { sounds[it.id] ?: it }?.boost ?: 1f }

        private val player = ExoPlayer.Builder(
            context,
            object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink = DefaultAudioSink.Builder(context)
                    .setAudioProcessorChain(SpeedFirst(listOfNotNull(fx, boost, listener?.let(::TeeAudioProcessor))))
                    .build()

                override fun buildAudioRenderers(
                    context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
                    enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler,
                    eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
                ) {
                    out += ClipAudioRenderer(context, mediaCodecSelector, eventHandler, eventListener, audioSink) { id ->
                        feeding = sounds[id]
                        fx.startClip()
                    }
                }
            },
        ).setLoadControl(smallBuffers(8)).build().apply {
            // Audio extracted from a video must not start a second video decoder.
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
            addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = applySettings()

                override fun onPlayerError(error: PlaybackException) {
                    Log.w("CutZero", "An audio track stopped", error)
                }
            })
        }

        fun update(clips: List<AudioClip>) {
            val byId = clips.associateBy { it.id }
            parts.forEach { part -> part.clip = part.clip?.let { byId[it.id] ?: it } }
            sounds = byId
            applyGain()
        }

        fun load(clips: List<AudioClip>, atMs: Long) {
            if (parts.mapNotNull { it.clip?.placement() } == clips.map { it.placement() }) {
                update(clips)
                seek(atMs)
                return
            }
            sounds = clips.associateBy { it.id }
            val list = mutableListOf<Part>()
            var t = 0L
            for (clip in clips) {
                if (clip.atMs > t) list += Part(null, t, clip.atMs - t)
                list += Part(clip, clip.atMs, clip.durationMs)
                t = clip.endAtMs
            }
            parts = list
            val files = soundSourceFactory(context)
            player.setMediaSources(list.map { it.toSource(files) })
            if (ready) prepare(atMs) else seek(atMs)
        }

        private fun Part.toSource(files: MediaSource.Factory): MediaSource {
            val sound = clip ?: return SilenceMediaSource.Factory().setDurationUs(durationMs * 1000).createMediaSource()
            return files.createMediaSource(sound.toMediaItem())
        }

        fun prepare(atMs: Long) {
            seek(atMs)
            player.prepare()
        }

        fun stop() {
            pause()
            player.stop()
        }

        fun seek(atMs: Long) {
            val i = parts.indexOfLast { it.startMs <= atMs }
            if (i < 0) return
            val part = parts[i]
            val offset = (atMs - part.startMs).coerceAtMost(part.durationMs)
            player.seekTo(i, (offset * (part.clip?.speed ?: 1f).toDouble()).roundToLong())
            applySettings()
        }

        fun play() {
            wantsPlay = true
            driftingSince = 0
            player.play()
        }

        /** Pauses while the video is stalled, without forgetting that it should be playing. */
        fun hold(on: Boolean) {
            player.playWhenReady = wantsPlay && !on
        }

        fun pause() {
            wantsPlay = false
            player.pause()
        }

        fun tick(atMs: Long, now: Long) {
            applyGain()
            if (!player.isPlaying || now < nextSync) return
            val drift = position() - atMs
            if (abs(drift) <= MAX_DRIFT_MS) {
                driftingSince = 0
                checkLead = false
                waitMs = MIN_SYNC_GAP_MS
                return
            }
            // Only drift that lasts is worth a correction, because each one can be heard.
            if (driftingSince == 0L) driftingSince = now
            if (now - driftingSince < LASTING_MS) return
            if (checkLead) {
                leadMs = (leadMs - drift).coerceIn(0, MAX_LEAD_MS)
                waitMs = (waitMs * 2).coerceAtMost(MAX_SYNC_GAP_MS)
            }
            checkLead = true
            driftingSince = 0
            nextSync = now + waitMs
            seek(atMs + leadMs)
        }

        private fun position(): Long {
            val part = parts.getOrNull(player.currentMediaItemIndex) ?: return 0
            return part.startMs + (player.currentPosition / (part.clip?.speed ?: 1f).toDouble()).roundToLong()
        }

        private fun applySettings() {
            val clip = parts.getOrNull(player.currentMediaItemIndex)?.clip
            player.playbackParameters = PlaybackParameters(clip?.speed ?: 1f)
            applyGain()
        }

        fun applyGain() {
            val part = parts.getOrNull(player.currentMediaItemIndex) ?: return
            val clip = part.clip ?: return
            player.volume = if (silenced) 0f else (clip.gainAt(position() - part.startMs) / clip.boost).coerceIn(0f, 1f)
        }

        fun release() = player.release()
    }

    private companion object {
        const val MAX_DRIFT_MS = 80L
        const val LASTING_MS = 250L
        const val STALL_MS = 120L
        const val MAX_LEAD_MS = 400L
        const val MIN_SYNC_GAP_MS = 1_000L
        const val MAX_SYNC_GAP_MS = 8_000L
    }
}

private val AudioClip.boost get() = volume.coerceAtLeast(1f)

/** Changes the speed before anything else, which is the order the export uses too. */
private class SpeedFirst(then: List<AudioProcessor>) : AudioProcessorChain {
    private val sonic = SonicAudioProcessor()
    private val all = arrayOf(sonic, *then.toTypedArray())

    override fun getAudioProcessors(): Array<AudioProcessor> = all

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        sonic.setSpeed(playbackParameters.speed)
        sonic.setPitch(playbackParameters.pitch)
        return playbackParameters
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = false

    override fun getMediaDuration(playoutDuration: Long) =
        if (sonic.isActive) sonic.getMediaDuration(playoutDuration) else playoutDuration

    override fun getSkippedOutputFrameCount() = 0L
}

/**
 * Reports which clip the next sound belongs to, at the exact point where it starts. The player's own
 * callback comes when a clip is heard, which is too late: its first moments are already processed.
 */
private class ClipAudioRenderer(
    context: Context, selector: MediaCodecSelector, handler: Handler, listener: AudioRendererEventListener,
    sink: AudioSink, private val onClip: (id: String?) -> Unit,
) : MediaCodecAudioRenderer(context, selector, handler, listener, sink) {
    private val periods = HashMap<Long, Any>()

    override fun onStreamChanged(
        formats: Array<out Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        periods[offsetUs] = mediaPeriodId.periodUid
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun onOutputStreamOffsetUsChanged(outputStreamOffsetUs: Long) {
        super.onOutputStreamOffsetUsChanged(outputStreamOffsetUs)
        val index = periods[outputStreamOffsetUs]?.let { timeline.getIndexOfPeriod(it) } ?: C.INDEX_UNSET
        onClip(
            if (index == C.INDEX_UNSET) null
            else timeline.getWindow(timeline.getPeriod(index, Timeline.Period()).windowIndex, Timeline.Window()).mediaItem.mediaId,
        )
    }
}

/** Files on the phone load instantly, so a few seconds of buffer is plenty and saves a lot of memory. */
fun smallBuffers(megabytes: Int): LoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMs(2_500, 8_000, 150, 300)
    .setTargetBufferBytes(megabytes shl 20)
    .setPrioritizeTimeOverSizeThresholds(false)
    .build()

/** The part of the source file this clip uses. */
fun AudioClip.toMediaItem(untilMs: Long = endMs): MediaItem = MediaItem.Builder()
    .setUri(uri)
    .setMediaId(id)
    .setClippingConfiguration(
        MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(startMs)
            .setEndPositionMs(if (untilMs >= sourceDurationMs) C.TIME_END_OF_SOURCE else untilMs)
            .build(),
    )
    .build()
