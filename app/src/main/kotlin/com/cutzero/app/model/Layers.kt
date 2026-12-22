package com.cutzero.app.model

import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

/** Something that sits at a fixed time on one of the tracks below the video. */
sealed interface LayerItem {
    val id: String
    val atMs: Long
    val durationMs: Long
    val lane: Int
    val endAtMs: Long get() = atMs + durationMs
}

enum class AudioKind { Music, Extracted, Voice }

/** One-tap sounds for an audio clip. The names are saved in projects, so they must not change. */
enum class AudioFx(val label: String) {
    None("None"),
    Studio("Studio"),
    Echo("Echo"),
    Hall("Reverb"),
    Bass("Bass boost"),
    Crisp("Crisp voice"),
    Radio("Lo-fi radio"),
    Deep("Deep"),
    Chipmunk("Chipmunk"),
    Denoise("Reduce noise"),
}

@Serializable
data class AudioClip(
    override val id: String = UUID.randomUUID().toString(),
    val uri: String,
    val name: String,
    val kind: AudioKind = AudioKind.Music,
    val sourceDurationMs: Long,
    val startMs: Long = 0,
    val endMs: Long,
    override val atMs: Long = 0,
    override val lane: Int = 0,
    /** Only differs from 1 for audio extracted from a sped-up or slowed-down video clip. */
    val speed: Float = 1f,
    /** 1 is the original loudness, 2 is a 200% boost. */
    val volume: Float = 1f,
    val muted: Boolean = false,
    val fadeInMs: Long = 0,
    val fadeOutMs: Long = 0,
    val fx: AudioFx = AudioFx.None,
    /** Intensity of [fx], from 0 to 1. */
    val fxAmount: Float = DEFAULT_FX_AMOUNT,
    val echoDelayMs: Int = 300,
    /** How much of each echo is left in the next one. */
    val echoDecay: Float = 0.4f,
) : LayerItem {
    override val durationMs: Long get() = ((endMs - startMs) / speed.toDouble()).roundToLong()

    /** The clip without anything that can change while it plays: loudness, fades and effects. */
    fun placement() = AudioClip(id, uri, name, kind, sourceDurationMs, startMs, endMs, atMs, lane, speed)

    /** Loudness multiplier [offsetMs] into the clip. The preview and the export both use this. */
    fun gainAt(offsetMs: Long): Float {
        if (muted) return 0f
        val fadeIn = if (fadeInMs > 0) (offsetMs.toFloat() / fadeInMs).coerceIn(0f, 1f) else 1f
        val fadeOut = if (fadeOutMs > 0) ((durationMs - offsetMs).toFloat() / fadeOutMs).coerceIn(0f, 1f) else 1f
        return volume * fadeIn * fadeOut
    }
}

/** Fonts that ship with Android, so text works offline and looks the same in preview and export. */
enum class TextFont(val label: String, val family: String, val bold: Boolean = false) {
    Bold("Bold", "sans-serif", true),
    Clean("Clean", "sans-serif"),
    Heavy("Heavy", "sans-serif-black"),
    Narrow("Narrow", "sans-serif-condensed", true),
    Serif("Serif", "serif", true),
    Script("Script", "cursive"),
    Casual("Casual", "casual"),
    Mono("Mono", "monospace", true),
}

@Serializable
data class TextClip(
    override val id: String = UUID.randomUUID().toString(),
    val text: String,
    override val atMs: Long,
    override val durationMs: Long = TEXT_DEFAULT_MS,
    override val lane: Int = 0,
    val font: TextFont = TextFont.Bold,
    val color: Int = 0xFFFFFFFF.toInt(),
    /** Letter height as a fraction of the video's short side. */
    val size: Float = 0.1f,
    /** Centre of the text, from 0 to 1 across and down the frame. */
    val x: Float = 0.5f,
    val y: Float = 0.5f,
) : LayerItem

const val MAX_LANES = 4
const val TEXT_DEFAULT_MS = 3_000L
const val MAX_VOLUME = 2f
const val MAX_FADE_MS = 5_000L
const val DEFAULT_FX_AMOUNT = 0.75f
const val MIN_ECHO_MS = 80
const val MAX_ECHO_MS = 1_000
const val MAX_ECHO_DECAY = 0.8f
const val MIN_TEXT_SIZE = 0.03f
const val MAX_TEXT_SIZE = 0.3f

fun List<TextClip>.visibleAt(timeMs: Long): List<TextClip> =
    filter { timeMs >= it.atMs && timeMs < it.endAtMs }

private fun List<LayerItem>.overlaps(at: Long, duration: Long) =
    any { at < it.endAtMs && it.atMs < at + duration }

/** Free time on [lane] from [at] until the next item, or 0 when something is already there. */
fun List<LayerItem>.roomAt(lane: Int, at: Long): Long {
    val items = filter { it.lane == lane }
    if (items.any { at >= it.atMs && at < it.endAtMs }) return 0
    return (items.filter { it.atMs >= at }.minOfOrNull { it.atMs } ?: Long.MAX_VALUE) - at
}

/** First lane with [duration] free at [at], or else the lane with the most room there. */
fun List<LayerItem>.bestLane(at: Long, duration: Long): Int =
    (0 until MAX_LANES).firstOrNull { roomAt(it, at) >= duration }
        ?: (0 until MAX_LANES).maxBy { roomAt(it, at) }

/** Closest start time to [at] where [duration] fits between [this] lane's items. */
fun List<LayerItem>.nearestFree(at: Long, duration: Long): Long {
    val wanted = at.coerceAtLeast(0)
    return (listOf(wanted) + map { it.endAtMs } + map { it.atMs - duration })
        .filter { it >= 0 && !overlaps(it, duration) }
        .minBy { abs(it - wanted) }
}

private fun AudioClip.withPlace(at: Long, lane: Int) = copy(atMs = at, lane = lane)

/**
 * Drops an audio clip at [at] on [lane]. Dropping it onto another clip in its own lane reorders the
 * lane: clips in between shift along and the gaps stay where they were. Otherwise it lands in the
 * closest free space.
 */
fun List<AudioClip>.moveAudio(id: String, at: Long, lane: Int): List<AudioClip> {
    val moving = firstOrNull { it.id == id } ?: return this
    val target = lane.coerceIn(0, MAX_LANES - 1)
    val order = filter { it.lane == target }.sortedBy { it.atMs }
    val centre = at + moving.durationMs / 2
    val from = order.indexOfFirst { it.id == id }
    val to = order.indexOfFirst { it.id != id && centre >= it.atMs && centre < it.endAtMs }
    if (from >= 0 && to >= 0) {
        val gaps = order.zipWithNext { a, b -> b.atMs - a.endAtMs }
        val next = order.toMutableList().apply { add(to, removeAt(from)) }
        var t = order.first().atMs
        val placed = next.mapIndexed { i, clip ->
            clip.withPlace(t, target).also { t = it.endAtMs + (gaps.getOrNull(i) ?: 0) }
        }.associateBy { it.id }
        return map { placed[it.id] ?: it }
    }
    val free = order.filterNot { it.id == id }.nearestFree(at, moving.durationMs)
    return map { if (it.id == id) it.withPlace(free, target) else it }
}

fun List<TextClip>.moveText(id: String, at: Long, lane: Int): List<TextClip> {
    val moving = firstOrNull { it.id == id } ?: return this
    val target = lane.coerceIn(0, MAX_LANES - 1)
    val free = filter { it.lane == target && it.id != id }.nearestFree(at, moving.durationMs)
    return map { if (it.id == id) it.copy(atMs = free, lane = target) else it }
}

private fun List<LayerItem>.previousEnd(item: LayerItem) =
    filter { it.lane == item.lane && it.id != item.id && it.endAtMs <= item.atMs }.maxOfOrNull { it.endAtMs } ?: 0L

private fun List<LayerItem>.nextStart(item: LayerItem) =
    filter { it.lane == item.lane && it.id != item.id && it.atMs >= item.endAtMs }.minOfOrNull { it.atMs } ?: Long.MAX_VALUE

/** Moves the left edge by [deltaMs] of timeline time. The sound itself stays in sync. */
fun List<AudioClip>.trimAudioStart(id: String, deltaMs: Long): AudioClip? {
    val clip = firstOrNull { it.id == id } ?: return null
    val earliest = maxOf(previousEnd(clip) - clip.atMs, -(clip.startMs / clip.speed.toDouble()).toLong())
    val delta = deltaMs.coerceIn(minOf(earliest, 0), (clip.durationMs - MIN_CLIP_MS).coerceAtLeast(0))
    val start = (clip.startMs + delta * clip.speed.toDouble()).roundToLong().coerceIn(0, clip.endMs)
    return clip.copy(startMs = start, atMs = clip.atMs + delta)
}

fun List<AudioClip>.trimAudioEnd(id: String, deltaMs: Long): AudioClip? {
    val clip = firstOrNull { it.id == id } ?: return null
    val sourceLeft = ((clip.sourceDurationMs - clip.endMs) / clip.speed.toDouble()).toLong()
    val room = nextStart(clip) - clip.endAtMs
    val delta = deltaMs.coerceIn(-(clip.durationMs - MIN_CLIP_MS).coerceAtLeast(0), minOf(sourceLeft, room).coerceAtLeast(0))
    val end = (clip.endMs + delta * clip.speed.toDouble()).roundToLong().coerceIn(clip.startMs, clip.sourceDurationMs)
    return clip.copy(endMs = end)
}

fun List<TextClip>.trimTextStart(id: String, deltaMs: Long): TextClip? {
    val clip = firstOrNull { it.id == id } ?: return null
    val delta = deltaMs.coerceIn(previousEnd(clip) - clip.atMs, (clip.durationMs - MIN_CLIP_MS).coerceAtLeast(0))
    return clip.copy(atMs = clip.atMs + delta, durationMs = clip.durationMs - delta)
}

fun List<TextClip>.trimTextEnd(id: String, deltaMs: Long): TextClip? {
    val clip = firstOrNull { it.id == id } ?: return null
    val delta = deltaMs.coerceIn(-(clip.durationMs - MIN_CLIP_MS).coerceAtLeast(0), nextStart(clip) - clip.endAtMs)
    return clip.copy(durationMs = clip.durationMs + delta)
}

private fun LayerItem.canSplitAt(timeMs: Long) =
    timeMs - atMs >= MIN_CLIP_MS && endAtMs - timeMs >= MIN_CLIP_MS

/** Splits one audio clip. The fade-in stays with the left half and the fade-out with the right. */
fun List<AudioClip>.splitAudio(id: String, timeMs: Long): List<AudioClip>? {
    val clip = firstOrNull { it.id == id }?.takeIf { it.canSplitAt(timeMs) } ?: return null
    val cut = clip.startMs + ((timeMs - clip.atMs) * clip.speed.toDouble()).roundToLong()
    val left = clip.copy(endMs = cut, fadeOutMs = 0)
    val right = clip.copy(id = UUID.randomUUID().toString(), startMs = cut, atMs = left.endAtMs, fadeInMs = 0)
    return flatMap { if (it.id == id) listOf(left, right) else listOf(it) }
}

fun List<TextClip>.splitText(id: String, timeMs: Long): List<TextClip>? {
    val clip = firstOrNull { it.id == id }?.takeIf { it.canSplitAt(timeMs) } ?: return null
    val left = clip.copy(durationMs = timeMs - clip.atMs)
    val right = clip.copy(id = UUID.randomUUID().toString(), atMs = timeMs, durationMs = clip.endAtMs - timeMs)
    return flatMap { if (it.id == id) listOf(left, right) else listOf(it) }
}
