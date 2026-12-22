package com.cutzero.app.model

import java.util.UUID
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

enum class AspectRatio(val label: String, val w: Int, val h: Int) {
    Portrait("9:16", 9, 16),
    Landscape("16:9", 16, 9),
    Square("1:1", 1, 1);

    val value: Float get() = w.toFloat() / h
}

enum class ClipType { Video, Photo }

/**
 * One piece of media on the timeline. [startMs] and [endMs] are positions in the source file;
 * the original file is never modified.
 */
@Serializable
data class Clip(
    val id: String = UUID.randomUUID().toString(),
    val uri: String,
    val type: ClipType,
    val sourceDurationMs: Long,
    val startMs: Long = 0,
    val endMs: Long,
    val speed: Float = 1f,
    val volume: Float = 1f,
    val hasAudio: Boolean = false,
    /** Size as viewed, or 0 when not known yet. */
    val width: Int = 0,
    val height: Int = 0,
    /** False while the file is still being checked, right after it was picked. */
    val ready: Boolean = true,
) {
    /** Time this clip takes up on the timeline, after speed is applied. */
    val durationMs: Long get() = ((endMs - startMs) / speed.toDouble()).roundToLong()
}

@Serializable
data class Project(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val aspect: AspectRatio,
    val clips: List<Clip>,
    val audio: List<AudioClip> = emptyList(),
    val texts: List<TextClip> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
    val resolution: Int = 1080,
    val fps: Int = 30,
    val highQuality: Boolean = true,
) {
    val durationMs: Long get() = clips.totalMs()
}

/** Fills in what a background check found out about this clip's file, keeping any edits made meanwhile. */
fun Clip.checked(found: Clip): Clip {
    val end = if (endMs >= sourceDurationMs || endMs > found.sourceDurationMs) found.sourceDurationMs else endMs
    return if (type == ClipType.Photo) copy(uri = found.uri, ready = true)
    else copy(
        uri = found.uri, sourceDurationMs = found.sourceDurationMs, endMs = end,
        startMs = startMs.coerceAtMost((end - MIN_CLIP_MS).coerceAtLeast(0)),
        hasAudio = found.hasAudio, width = found.width, height = found.height, ready = true,
    )
}

const val MIN_CLIP_MS = 200L
const val PHOTO_DEFAULT_MS = 3_000L
const val PHOTO_MAX_MS = 60_000L
const val MIN_SPEED = 0.25f
const val MAX_SPEED = 4f

/** [offsetMs] is timeline time since the start of the clip at [index]. */
data class ClipPosition(val index: Int, val offsetMs: Long)

fun List<Clip>.totalMs(): Long = sumOf { it.durationMs }

fun List<Clip>.startOf(index: Int): Long {
    var t = 0L
    for (i in 0 until index.coerceAtMost(size)) t += this[i].durationMs
    return t
}

/** Finds the clip under [timeMs]. A time on a cut belongs to the clip on its right. */
fun List<Clip>.locate(timeMs: Long): ClipPosition? {
    if (isEmpty()) return null
    var start = 0L
    forEachIndexed { i, clip ->
        val end = start + clip.durationMs
        if (timeMs < end || i == lastIndex) {
            return ClipPosition(i, (timeMs - start).coerceIn(0, clip.durationMs))
        }
        start = end
    }
    return null
}

/** Splits the clip under [timeMs], or returns null when the cut would leave a sliver. */
fun List<Clip>.splitAt(timeMs: Long): List<Clip>? {
    val pos = locate(timeMs) ?: return null
    val clip = this[pos.index]
    if (pos.offsetMs < MIN_CLIP_MS || clip.durationMs - pos.offsetMs < MIN_CLIP_MS) return null
    val cut = clip.startMs + (pos.offsetMs * clip.speed.toDouble()).roundToLong()
    val left = clip.copy(endMs = cut)
    val right = clip.copy(id = UUID.randomUUID().toString(), startMs = cut)
    return subList(0, pos.index) + left + right + subList(pos.index + 1, size)
}

/** Clamps a requested in/out point to the source file and the minimum clip length. */
fun Clip.trimmed(start: Long = startMs, end: Long = endMs): Clip {
    val minSource = (MIN_CLIP_MS * speed.toDouble()).roundToLong().coerceAtMost(endMs - startMs)
    return if (start != startMs) {
        copy(startMs = start.coerceIn(0, endMs - minSource))
    } else {
        copy(endMs = end.coerceIn(startMs + minSource, maxOf(sourceDurationMs, startMs + minSource)))
    }
}

fun List<Clip>.moved(id: String, by: Int): List<Clip> {
    val from = indexOfFirst { it.id == id }
    val to = from + by
    if (from < 0 || to !in indices) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

/** 00:07 for editor timecodes, 01:02:03 once a project passes an hour. */
fun formatTime(ms: Long, forceHours: Boolean = false): String {
    val s = ms.coerceAtLeast(0) / 1000
    val h = s / 3600
    val mm = (s / 60 % 60).toString().padStart(2, '0')
    val ss = (s % 60).toString().padStart(2, '0')
    return if (forceHours || h > 0) "${h.toString().padStart(2, '0')}:$mm:$ss" else "$mm:$ss"
}
