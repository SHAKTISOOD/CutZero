package com.cutzero.app.ui

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cutzero.app.data.Thumbnails
import com.cutzero.app.data.Waveforms
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.AudioFx
import com.cutzero.app.model.AudioKind
import com.cutzero.app.model.Clip
import com.cutzero.app.model.LayerItem
import com.cutzero.app.model.MAX_LANES
import com.cutzero.app.model.TextClip
import com.cutzero.app.model.bestLane
import com.cutzero.app.model.formatTime
import com.cutzero.app.model.totalMs
import com.cutzero.app.model.trimAudioEnd
import com.cutzero.app.model.trimAudioStart
import com.cutzero.app.model.trimTextEnd
import com.cutzero.app.model.trimTextStart
import com.cutzero.app.model.trimmed
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

val PLAYHEAD_X = 104.dp
val TRACK_TOP = 44.dp
val TRACK_HEIGHT = 64.dp
private val LANES_TOP = TRACK_TOP + TRACK_HEIGHT + 10.dp
private val LANE_HEIGHT = 42.dp
private val LANE_STEP = LANE_HEIGHT + 5.dp
private const val VISIBLE_LANES = 3

private val TextTrack = Color(0xFF5530B8)
private val MusicTrack = Color(0xFF0C4A54)
private val MusicWave = Color(0xFF3FD6DE)
private val ExtractedTrack = Color(0xFF1B3F73)
private val ExtractedWave = Color(0xFF7DB4FF)
private val VoiceTrack = Color(0xFF6B2443)
private val VoiceWave = Color(0xFFFF8FB4)

private enum class Edge { Start, End }
private enum class Gesture { Undecided, Scrub, Trim, Zoom, TrimLayer, Move, ScrollLanes }

/** Text tracks come first, then audio. At least one of each is shown, as a hint of where to tap. */
private class Rows(val texts: List<TextClip>, val audio: List<AudioClip>, extraText: Boolean, extraAudio: Boolean) {
    val textRows = lanes(texts, extraText)
    val audioRows = lanes(audio, extraAudio)
    val count get() = textRows + audioRows

    fun rowOf(item: LayerItem) = if (item is TextClip) item.lane else textRows + item.lane

    fun items(): List<LayerItem> = texts + audio

    private fun lanes(items: List<LayerItem>, extra: Boolean) =
        ((items.maxOfOrNull { it.lane } ?: 0) + if (extra) 2 else 1).coerceAtMost(MAX_LANES)
}

/** Grows with the number of tracks, then scrolls so the preview keeps enough room. */
fun timelineHeight(audio: List<AudioClip>, texts: List<TextClip>, compact: Boolean): Dp =
    LANES_TOP + LANE_STEP * (if (compact) 1 else Rows(texts, audio, false, false).count.coerceAtMost(VISIBLE_LANES)) + 6.dp

/** The clip being trimmed, and how far later clips shift so the untouched edge stays still. */
private data class TrimDraft(val clip: Clip, val shiftMs: Long)

/** Where a clip is drawn, in timeline milliseconds. */
private data class Placed(val clip: Clip, val startMs: Long, val endMs: Long)

private fun place(clips: List<Clip>, draft: TrimDraft?): List<Placed> {
    var t = 0L
    return clips.map { original ->
        val clip = if (draft != null && draft.clip.id == original.id) {
            t += draft.shiftMs
            draft.clip
        } else {
            original
        }
        Placed(clip, t, t + clip.durationMs).also { t = it.endMs }
    }
}

/**
 * The scrolling timeline. The playhead stays put and the clips move beneath it. Everything is drawn
 * on one canvas that reads [playheadMs] while drawing, so playback never triggers recomposition.
 *
 * Swipe to scrub, pinch to zoom, tap to select, drag the handles to trim, and hold an audio or text
 * clip to pick it up and move it.
 */
@Composable
fun Timeline(
    clips: List<Clip>,
    audio: List<AudioClip>,
    texts: List<TextClip>,
    selectedId: String?,
    playheadMs: () -> Long,
    thumbnails: Thumbnails,
    waveforms: Waveforms,
    enabled: Boolean,
    recordingFromMs: Long?,
    onSelect: (String?) -> Unit,
    onScrubStart: () -> Unit,
    onScrub: (Long) -> Unit,
    onScrubEnd: () -> Unit,
    onTrim: (id: String, startMs: Long?, endMs: Long?) -> Unit,
    onReplaceLayer: (LayerItem) -> Unit,
    onMoveLayer: (item: LayerItem, atMs: Long, lane: Int) -> Unit,
    onAddText: () -> Unit,
    onAddMusic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val measurer = rememberTextMeasurer(cacheSize = 128)
    var dpPerSecond by rememberSaveable { mutableFloatStateOf(48f) }
    var draft by remember { mutableStateOf<TrimDraft?>(null) }
    var layerDraft by remember { mutableStateOf<LayerItem?>(null) }
    var carrying by remember { mutableStateOf(false) }
    var snapMs by remember { mutableStateOf<Long?>(null) }
    var laneScroll by remember { mutableFloatStateOf(0f) }
    val currentClips by rememberUpdatedState(clips)
    val currentAudio by rememberUpdatedState(audio)
    val currentTexts by rememberUpdatedState(texts)
    val currentSelected by rememberUpdatedState(selectedId)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentAddText by rememberUpdatedState(onAddText)
    val currentAddMusic by rememberUpdatedState(onAddMusic)
    val flingJob = remember { arrayOfNulls<Job>(1) }

    // Brings a newly selected clip, or the voiceover being recorded, into view.
    var canvasHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    LaunchedEffect(selectedId, recordingFromMs, canvasHeight, audio, texts) {
        val rows = Rows(texts, audio, false, false)
        val row = when {
            recordingFromMs != null -> rows.textRows + audio.recordingLane(recordingFromMs).coerceAtMost(rows.audioRows - 1)
            else -> rows.items().firstOrNull { it.id == selectedId }?.let(rows::rowOf)
        }
        if (row != null && canvasHeight > 0) {
            laneScroll = with(density) { scrollTo(row, laneScroll, LANE_STEP.toPx(), canvasHeight - LANES_TOP.toPx()) }
        }
    }

    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged { canvasHeight = it.height }
            .semantics {
                contentDescription =
                    "Timeline with ${clips.size} clips, ${audio.size} audio clips and ${texts.size} texts"
            }
            .pointerInput(Unit) {
                val originX = PLAYHEAD_X.toPx()
                val top = TRACK_TOP.toPx()
                val bottom = top + TRACK_HEIGHT.toPx()
                val lanesTop = LANES_TOP.toPx()
                val laneStep = LANE_STEP.toPx()
                val outside = 30.dp.toPx()
                val inside = 12.dp.toPx()
                val slop = viewConfiguration.touchSlop
                val decay = splineBasedDecay<Float>(this)
                fun pxPerMs() = dpPerSecond.dp.toPx() / 1000f
                fun xOf(ms: Long) = originX + (ms - playheadMs()) * pxPerMs()
                fun rows() = Rows(
                    currentTexts, currentAudio, carrying && layerDraft is TextClip, carrying && layerDraft is AudioClip,
                )
                fun rowAt(y: Float) = ((y - lanesTop + laneScroll) / laneStep).toInt()
                fun maxScroll() = (rows().count * laneStep - (size.height - lanesTop)).coerceAtLeast(0f)

                fun edgeAt(x: Float, left: Float, right: Float): Edge? = when (x) {
                    in (right - inside)..(right + outside) -> Edge.End
                    in (left - outside)..(left + inside) -> Edge.Start
                    else -> null
                }

                /** Nudges a moved item so either end lines up with a cut, the playhead or another item. */
                fun snapped(item: LayerItem, at: Long): Long {
                    val reach = 9.dp.toPx() / pxPerMs()
                    val marks = place(currentClips, null).flatMap { listOf(it.startMs, it.endMs) } + playheadMs() +
                        rows().items().filter { it.id != item.id }.flatMap { listOf(it.atMs, it.endAtMs) }
                    val hit = marks.flatMap { listOf(it to it, it - item.durationMs to it) }
                        .filter { (start, _) -> start >= 0 && abs(start - at) <= reach }
                        .minByOrNull { (start, _) -> abs(start - at) }
                    snapMs = hit?.second
                    return hit?.first ?: at
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled) return@awaitEachGesture
                    if (flingJob[0]?.isActive == true) flingJob[0]?.cancel()
                    laneScroll = laneScroll.coerceIn(0f, maxScroll())
                    val x = down.position.x
                    val onTrack = down.position.y in (top - 12.dp.toPx())..bottom
                    val inLanes = down.position.y >= lanesTop
                    val row = if (inLanes) rowAt(down.position.y) else -1
                    val grabbed = place(currentClips, null)
                        .firstOrNull { onTrack && it.clip.id == currentSelected }
                        ?.let { p -> edgeAt(x, xOf(p.startMs), xOf(p.endMs))?.let { p.clip to it } }
                    val inRow = rows().let { r -> r.items().filter { r.rowOf(it) == row } }
                    val grabbedLayer = inRow.firstOrNull { it.id == currentSelected }
                        ?.let { item -> edgeAt(x, xOf(item.atMs), xOf(item.endAtMs))?.let { item to it } }
                    val pressedLayer = inRow.firstOrNull { x in xOf(it.atMs)..xOf(it.endAtMs) }

                    var mode = Gesture.Undecided
                    var travel = 0f
                    var travelY = 0f
                    // Kept as a float so slow drags don't lose sub-millisecond movement.
                    var scrubMs = playheadMs().toDouble()
                    val velocity = VelocityTracker()
                    var cancelled = false
                    val pickUpAt = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
                    var lastTime = down.uptimeMillis

                    while (true) {
                        val canPickUp = mode == Gesture.Undecided && pressedLayer != null && grabbedLayer == null
                        val event = if (canPickUp) {
                            withTimeoutOrNull((pickUpAt - lastTime).coerceAtLeast(1)) { awaitPointerEvent() }
                        } else {
                            awaitPointerEvent()
                        }
                        if (event == null) {
                            mode = Gesture.Move
                            travel = 0f
                            travelY = 0f
                            layerDraft = pressedLayer
                            carrying = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSelect(pressedLayer!!.id)
                            continue
                        }
                        lastTime = event.changes.first().uptimeMillis
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) {
                            cancelled = event.changes.any { it.isConsumed }
                            break
                        }
                        if (pressed.size >= 2 && (mode == Gesture.Undecided || mode == Gesture.Scrub || mode == Gesture.Zoom)) {
                            if (mode == Gesture.Scrub) onScrubEnd()
                            mode = Gesture.Zoom
                            dpPerSecond = (dpPerSecond * event.calculateZoom()).coerceIn(6f, 260f)
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        if (mode == Gesture.Zoom) continue
                        val change = event.changes.firstOrNull { it.id == down.id } ?: continue
                        val dx = change.positionChange().x
                        val dy = change.positionChange().y
                        travel += dx
                        travelY += dy
                        velocity.addPosition(change.uptimeMillis, change.position)
                        if (mode == Gesture.Undecided) {
                            if (inLanes && abs(travelY) > slop && abs(travelY) > abs(travel) && maxScroll() > 0f) {
                                mode = Gesture.ScrollLanes
                            } else if (abs(travel) > slop) {
                                mode = when {
                                    grabbedLayer != null -> Gesture.TrimLayer
                                    grabbed != null -> Gesture.Trim
                                    else -> Gesture.Scrub
                                }
                                travel = 0f
                                if (mode == Gesture.Scrub) onScrubStart()
                            }
                        }
                        when (mode) {
                            Gesture.Scrub -> {
                                val total = currentClips.totalMs().toDouble()
                                scrubMs = (scrubMs - dx / pxPerMs()).coerceIn(0.0, total)
                                onScrub(scrubMs.roundToLong())
                                change.consume()
                            }

                            Gesture.Trim -> {
                                val (clip, edge) = grabbed!!
                                val delta = (travel / pxPerMs() * clip.speed).roundToLong()
                                draft = if (edge == Edge.Start) {
                                    val next = clip.trimmed(start = clip.startMs + delta)
                                    TrimDraft(next, clip.durationMs - next.durationMs)
                                } else {
                                    TrimDraft(clip.trimmed(end = clip.endMs + delta), 0)
                                }
                                change.consume()
                            }

                            Gesture.TrimLayer -> {
                                val (item, edge) = grabbedLayer!!
                                val delta = (travel / pxPerMs()).roundToLong()
                                layerDraft = when (item) {
                                    is AudioClip ->
                                        if (edge == Edge.Start) currentAudio.trimAudioStart(item.id, delta)
                                        else currentAudio.trimAudioEnd(item.id, delta)
                                    is TextClip ->
                                        if (edge == Edge.Start) currentTexts.trimTextStart(item.id, delta)
                                        else currentTexts.trimTextEnd(item.id, delta)
                                }
                                change.consume()
                            }

                            Gesture.Move -> {
                                val item = pressedLayer!!
                                val at = snapped(item, (item.atMs + travel / pxPerMs()).roundToLong().coerceAtLeast(0))
                                val lane = item.lane + (travelY / laneStep).roundToInt()
                                layerDraft = when (item) {
                                    is AudioClip -> item.copy(atMs = at, lane = lane.coerceIn(0, rows().audioRows - 1))
                                    is TextClip -> item.copy(atMs = at, lane = lane.coerceIn(0, rows().textRows - 1))
                                }
                                laneScroll = scrollTo(rows().rowOf(layerDraft!!), laneScroll, laneStep, size.height - lanesTop)
                                change.consume()
                            }

                            Gesture.ScrollLanes -> {
                                laneScroll = (laneScroll - dy).coerceIn(0f, maxScroll())
                                change.consume()
                            }

                            else -> Unit
                        }
                    }

                    when (mode) {
                        Gesture.Undecided -> if (!cancelled) {
                            val hit = place(currentClips, null).firstOrNull {
                                onTrack && x in xOf(it.startMs)..xOf(it.endMs)
                            }
                            val id = pressedLayer?.id ?: hit?.clip?.id
                            val r = rows()
                            when {
                                id != null -> onSelect(id.takeIf { it != currentSelected })
                                row == 0 && r.texts.isEmpty() -> currentAddText()
                                row == r.textRows && r.audio.isEmpty() -> currentAddMusic()
                                else -> onSelect(null)
                            }
                        }

                        Gesture.Scrub -> {
                            val start = velocity.calculateVelocity().x
                            flingJob[0] = scope.launch {
                                try {
                                    if (abs(start) > 200f) {
                                        var last = 0f
                                        AnimationState(0f, start).animateDecay(decay) {
                                            val total = currentClips.totalMs().toDouble()
                                            scrubMs = (scrubMs - (value - last) / pxPerMs()).coerceIn(0.0, total)
                                            last = value
                                            onScrub(scrubMs.roundToLong())
                                            if (scrubMs <= 0.0 || scrubMs >= total) cancelAnimation()
                                        }
                                    }
                                } finally {
                                    onScrubEnd()
                                }
                            }
                        }

                        Gesture.Trim -> {
                            val result = draft
                            draft = null
                            if (result != null && grabbed != null) {
                                if (grabbed.second == Edge.Start) onTrim(result.clip.id, result.clip.startMs, null)
                                else onTrim(result.clip.id, null, result.clip.endMs)
                            }
                        }

                        Gesture.TrimLayer -> {
                            val result = layerDraft
                            layerDraft = null
                            if (result != null) onReplaceLayer(result)
                        }

                        Gesture.Move -> {
                            val result = layerDraft
                            layerDraft = null
                            carrying = false
                            snapMs = null
                            if (result != null && !cancelled) onMoveLayer(pressedLayer!!, result.atMs, result.lane)
                        }

                        Gesture.ScrollLanes, Gesture.Zoom -> Unit
                    }
                }
            },
    ) {
        thumbnails.version // redraw when a frame finishes loading
        waveforms.version // redraw as waveforms load
        val pxPerMs = dpPerSecond.dp.toPx() / 1000f
        val originX = PLAYHEAD_X.toPx()
        val now = playheadMs()
        fun xOf(ms: Long) = originX + (ms - now) * pxPerMs

        // Ruler
        val step = RULER_STEPS.firstOrNull { it * pxPerMs >= 76.dp.toPx() } ?: RULER_STEPS.last()
        val firstVisible = max(0L, now - (originX / pxPerMs).toLong())
        val lastVisible = now + ((size.width - originX) / pxPerMs).toLong()
        var tick = firstVisible / step * step
        while (tick <= lastVisible) {
            val x = xOf(tick)
            val label = measurer.measure(formatTime(tick), TextStyle(TextLo, 12.sp))
            drawText(label, topLeft = Offset(x - label.size.width / 2f, 10.dp.toPx()))
            drawCircle(Line, 1.5.dp.toPx(), Offset(xOf(tick + step / 2), 18.dp.toPx()))
            tick += step
        }

        // Clips
        val top = TRACK_TOP.toPx()
        val height = TRACK_HEIGHT.toPx()
        val gap = 1.dp.toPx()
        val radius = CornerRadius(8.dp.toPx())
        val placed = place(clips, draft)
        placed.forEach { p ->
            val left = xOf(p.startMs) + gap
            val right = max(left + 2f, xOf(p.endMs) - gap)
            if (right < 0 || left > size.width) return@forEach
            val rect = Rect(left, top, right, top + height)
            val outline = Path().apply { addRoundRect(RoundRect(rect, radius)) }
            clipPath(outline) {
                drawRect(Surface2, rect.topLeft, rect.size)
                drawFrames(p.clip, rect, pxPerMs, thumbnails)
                val badge = listOfNotNull(
                    if (p.clip.speed != 1f) formatSpeed(p.clip.speed) else null,
                    if (p.clip.hasAudio && p.clip.volume == 0f) "Muted" else null,
                ).joinToString("  ")
                if (badge.isNotEmpty()) {
                    val text = measurer.measure(badge, TextStyle(Color.White, 11.sp, FontWeight.SemiBold))
                    val pad = 5.dp.toPx()
                    val at = Offset(max(left, 0f) + pad, top + pad)
                    drawRoundRect(
                        Color(0xB3000000), at,
                        Size(text.size.width + pad * 2, text.size.height + pad / 2), CornerRadius(pad),
                    )
                    drawText(text, topLeft = at + Offset(pad, pad / 4))
                }
            }
        }

        // Audio and text tracks
        val rows = Rows(texts, audio, carrying && layerDraft is TextClip, carrying && layerDraft is AudioClip)
        val lanesTop = LANES_TOP.toPx()
        val laneStep = LANE_STEP.toPx()
        val laneHeight = LANE_HEIGHT.toPx()
        val scroll = laneScroll.coerceIn(0f, (rows.count * laneStep - (size.height - lanesTop)).coerceAtLeast(0f))
        clipRect(top = lanesTop - 3.dp.toPx()) {
            for (row in 0 until rows.count) {
                val y = lanesTop + row * laneStep - scroll
                val left = max(0f, xOf(0))
                drawRoundRect(Color(0xFF18181F), Offset(left, y), Size(size.width - left, laneHeight), radius)
                val hint = when {
                    row == 0 && texts.isEmpty() -> "+  Tap to add text"
                    row == rows.textRows && audio.isEmpty() && recordingFromMs == null -> "+  Tap to add music"
                    else -> null
                }
                if (hint != null) {
                    val text = measurer.measure(hint, TextStyle(TextLo, 13.sp))
                    drawText(text, topLeft = Offset(max(left, 0f) + 14.dp.toPx(), y + (laneHeight - text.size.height) / 2))
                }
            }
            val items = rows.items().map { item -> layerDraft?.takeIf { it.id == item.id } ?: item }
            // The item being carried or trimmed is drawn last, so it is always on top.
            items.sortedBy { it.id == selectedId }.forEach { item ->
                val y = lanesTop + rows.rowOf(item) * laneStep - scroll
                val left = xOf(item.atMs) + gap
                val right = max(left + 3f, xOf(item.endAtMs) - gap)
                if (right < 0 || left > size.width) return@forEach
                val rect = Rect(left, y, right, y + laneHeight)
                val lifted = carrying && item.id == layerDraft?.id
                clipPath(Path().apply { addRoundRect(RoundRect(rect, radius)) }) {
                    val fill = when (item) {
                        is TextClip -> TextTrack
                        is AudioClip -> when (item.kind) {
                            AudioKind.Music -> MusicTrack
                            AudioKind.Extracted -> ExtractedTrack
                            AudioKind.Voice -> VoiceTrack
                        }
                    }
                    drawRect(if (lifted) fill.copy(alpha = 0.8f) else fill, rect.topLeft, rect.size)
                    if (item is AudioClip) drawWave(item, rect, pxPerMs, waveforms)
                    val label = when (item) {
                        is TextClip -> "T  ${item.text.replace('\n', ' ')}"
                        is AudioClip -> listOfNotNull(
                            "Muted".takeIf { item.muted }, item.fx.label.takeIf { item.fx != AudioFx.None }, item.name,
                        ).joinToString("  •  ")
                    }
                    val pad = 7.dp.toPx()
                    val from = max(left, 0f) + pad
                    val space = (right - from - pad).toInt()
                    if (space > 18.dp.toPx()) {
                        val size = if (item is TextClip) 13.sp else 10.sp
                        val text = measurer.measure(
                            label, TextStyle(Color.White, size, FontWeight.Medium), TextOverflow.Ellipsis,
                            maxLines = 1, constraints = Constraints(maxWidth = space),
                        )
                        val textY = if (item is TextClip) y + (laneHeight - text.size.height) / 2 else y + 2.dp.toPx()
                        drawText(text, topLeft = Offset(from, textY))
                    }
                }
                if (item.id == selectedId) {
                    drawSelection(rect.left - gap, rect.right + gap, y, laneHeight, if (lifted) 0f else 13.dp.toPx())
                    if (layerDraft != null && !carrying) {
                        // Above the clip, or below it on the topmost track.
                        val above = y - 24.dp.toPx()
                        val labelY = if (above < lanesTop) y + laneHeight + 3.dp.toPx() else above
                        drawLength(measurer.lengthLabel(item.durationMs), max(left, 0f), labelY)
                    }
                }
            }
            if (recordingFromMs != null) {
                val lane = rows.textRows + (audio.recordingLane(recordingFromMs)).coerceAtMost(rows.audioRows - 1)
                val left = xOf(recordingFromMs)
                drawRoundRect(
                    Color(0xFFE5394B), Offset(left, lanesTop + lane * laneStep - scroll),
                    Size(max(3f, originX - left), laneHeight), radius,
                )
            }
            // Nothing past the end of the video is exported.
            val end = xOf(clips.totalMs())
            if (end < size.width) drawRect(Surface1.copy(alpha = 0.72f), Offset(max(end, 0f), lanesTop - 3.dp.toPx()), Size(size.width, size.height))
        }

        // Selection and trim handles go on top of neighbouring clips.
        placed.firstOrNull { it.clip.id == selectedId }?.let { p ->
            val left = xOf(p.startMs)
            drawSelection(left, xOf(p.endMs), top, height, 16.dp.toPx())
            if (draft != null) drawLength(measurer.lengthLabel(p.clip.durationMs), max(left, 0f), top + height + 6.dp.toPx())
        }

        snapMs?.let {
            val x = xOf(it)
            drawLine(Color.White, Offset(x, top), Offset(x, size.height), 1.5.dp.toPx())
        }

        // Playhead
        val headTop = 32.dp.toPx()
        drawLine(Amber, Offset(originX, headTop), Offset(originX, size.height), 2.5.dp.toPx(), StrokeCap.Round)
        drawCircle(Amber, 5.dp.toPx(), Offset(originX, headTop))
    }
}

/** The smallest scroll that shows the whole of [row]. */
private fun scrollTo(row: Int, scroll: Float, step: Float, room: Float): Float =
    if (row * step < scroll) row * step else max(scroll, (row + 1) * step - room)

private fun List<AudioClip>.recordingLane(at: Long): Int = bestLane(at, 1_000)

private fun TextMeasurer.lengthLabel(ms: Long): TextLayoutResult =
    measure("%.1fs".format(ms / 1000f), TextStyle(OnOrange, 13.sp, FontWeight.Bold))

private fun DrawScope.drawLength(text: TextLayoutResult, x: Float, y: Float) {
    val pad = 6.dp.toPx()
    drawRoundRect(Amber, Offset(x + pad, y), Size(text.size.width + pad * 2, text.size.height + pad), CornerRadius(pad))
    drawText(text, topLeft = Offset(x + pad * 2, y + pad / 2))
}

private fun DrawScope.drawSelection(left: Float, right: Float, top: Float, height: Float, grip: Float) {
    drawRect(Orange, Offset(left, top), Size(right - left, height), style = Stroke(2.5.dp.toPx()))
    if (grip == 0f) return
    for (x in listOf(left - grip, right)) {
        drawRoundRect(Orange, Offset(x, top - 1.dp.toPx()), Size(grip, height + 2.dp.toPx()), CornerRadius(5.dp.toPx()))
        drawLine(
            OnOrange, Offset(x + grip / 2, top + height * 0.34f), Offset(x + grip / 2, top + height * 0.66f),
            2.5.dp.toPx(), StrokeCap.Round,
        )
    }
}

/** Draws the sound's shape with volume and fades applied, so what you see is what you hear. */
private fun DrawScope.drawWave(clip: AudioClip, rect: Rect, pxPerMs: Float, waveforms: Waveforms) {
    val wave = waveforms.get(clip.uri) ?: return
    val bar = 3.dp.toPx()
    val color = when (clip.kind) {
        AudioKind.Music -> MusicWave
        AudioKind.Extracted -> ExtractedWave
        AudioKind.Voice -> VoiceWave
    }.copy(alpha = if (clip.muted) 0.3f else 0.9f)
    val audible = clip.copy(muted = false)
    val room = rect.height - 18.dp.toPx()
    val middle = rect.bottom - 3.dp.toPx() - room / 2
    var i = ((max(rect.left, 0f) - rect.left) / bar).toInt()
    while (true) {
        val x = rect.left + i * bar
        if (x >= min(rect.right, size.width)) break
        val at = ((x - rect.left) / pxPerMs).toLong()
        val from = clip.startMs + (at * clip.speed).toLong()
        val to = from + (bar / pxPerMs * clip.speed).toLong()
        val level = (wave.peak(from, to) * audible.gainAt(at)).coerceIn(0.02f, 1f)
        val half = level * room / 2
        drawLine(color, Offset(x + bar / 2, middle - half), Offset(x + bar / 2, middle + half), bar * 0.6f)
        i++
    }
}
private val RULER_STEPS = longArrayOf(500, 1_000, 2_000, 5_000, 10_000, 15_000, 30_000, 60_000, 300_000)

/** Tiles frames on a grid fixed to the source video, so trimming reveals frames without sliding them. */
private fun DrawScope.drawFrames(clip: Clip, rect: Rect, pxPerMs: Float, thumbnails: Thumbnails) {
    val cell = 52.dp.toPx()
    val pxPerSourceMs = pxPerMs / clip.speed
    val zeroX = rect.left - clip.startMs * pxPerSourceMs
    var i = ((max(rect.left, 0f) - zeroX) / cell).toInt()
    while (true) {
        val x = zeroX + i * cell
        if (x >= min(rect.right, size.width)) break
        val frame = thumbnails.get(clip, (i * cell / pxPerSourceMs).toLong()) ?: thumbnails.standIn(clip.uri)
        if (frame != null) drawCropped(frame, x, rect.top, cell, rect.height)
        i++
    }
}

private fun DrawScope.drawCropped(image: ImageBitmap, x: Float, y: Float, w: Float, h: Float) {
    val scale = max(w / image.width, h / image.height)
    val srcW = (w / scale).roundToInt().coerceIn(1, image.width)
    val srcH = (h / scale).roundToInt().coerceIn(1, image.height)
    drawImage(
        image,
        srcOffset = IntOffset((image.width - srcW) / 2, (image.height - srcH) / 2),
        srcSize = IntSize(srcW, srcH),
        dstOffset = IntOffset(x.roundToInt(), y.roundToInt()),
        dstSize = IntSize(w.roundToInt() + 1, h.roundToInt()),
    )
}

fun formatSpeed(speed: Float): String = "%.2f".format(speed).trimEnd('0').trimEnd('.', ',') + "x"
