package com.cutzero.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cutzero.app.media.TextPainter
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.AudioFx
import com.cutzero.app.model.MAX_ECHO_DECAY
import com.cutzero.app.model.MAX_ECHO_MS
import com.cutzero.app.model.MAX_FADE_MS
import com.cutzero.app.model.MAX_TEXT_SIZE
import com.cutzero.app.model.MAX_VOLUME
import com.cutzero.app.model.MIN_ECHO_MS
import com.cutzero.app.model.MIN_TEXT_SIZE
import com.cutzero.app.model.TextClip
import com.cutzero.app.model.TextFont
import com.cutzero.app.model.formatTime
import com.cutzero.app.model.trimAudioEnd
import com.cutzero.app.model.trimAudioStart
import com.cutzero.app.model.visibleAt
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Text drawn over the preview exactly as it will export. Tap text to select it, drag it to move it.
 * Tapping anywhere else plays or pauses.
 */
@Composable
fun TextLayer(vm: EditorViewModel, modifier: Modifier = Modifier) {
    var centred by remember { mutableStateOf(false to false) }
    Canvas(
        modifier
            .semantics {
                contentDescription = "Video preview"
                onClick("Play or pause") { vm.togglePlay(); true }
            }
            .pointerInput(vm) {
                detectTapGestures { at ->
                    val hit = vm.textAt(at, size.width.toFloat(), size.height.toFloat())
                    when {
                        vm.recording -> Unit
                        hit != null -> vm.select(hit.id)
                        else -> vm.togglePlay()
                    }
                }
            }
            .pointerInput(vm) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Looked up where the finger landed: a quick flick has left the text before it counts as a drag.
                    val text = if (vm.recording) null
                    else vm.textAt(down.position, size.width.toFloat(), size.height.toFloat())
                    if (text == null) return@awaitEachGesture
                    var x = text.x
                    var y = text.y
                    var moved: TextClip = text
                    fun moveBy(drag: Offset) {
                        x = (x + drag.x / size.width).coerceIn(0f, 1f)
                        y = (y + drag.y / size.height).coerceIn(0f, 1f)
                        // Sticks lightly to the middle, with guide lines.
                        centred = (abs(x - 0.5f) < 0.02f) to (abs(y - 0.5f) < 0.02f)
                        moved = text.copy(x = if (centred.first) 0.5f else x, y = if (centred.second) 0.5f else y)
                        vm.previewText(moved)
                    }

                    val start = awaitTouchSlopOrCancellation(down.id) { change, over ->
                        change.consume()
                        vm.select(text.id)
                        moveBy(over)
                    } ?: return@awaitEachGesture
                    drag(start.id) {
                        moveBy(it.positionChange())
                        it.consume()
                    }
                    vm.replace(moved)
                    centred = false to false
                }
            },
    ) {
        val visible = vm.texts.visibleAt(vm.playheadMs)
        drawIntoCanvas { canvas ->
            visible.sortedByDescending { it.lane }.forEach {
                TextPainter.draw(canvas.nativeCanvas, it, size.width, size.height)
            }
        }
        if (!vm.playing) {
            visible.firstOrNull { it.id == vm.selectedId }?.let {
                val b = TextPainter.bounds(it, size.width, size.height)
                val pad = 6.dp.toPx()
                drawRoundRect(
                    Orange, Offset(b.left - pad, b.top - pad), Size(b.width() + pad * 2, b.height() + pad * 2),
                    CornerRadius(pad), style = Stroke(2.dp.toPx()),
                )
            }
        }
        if (centred.first) drawLine(Amber, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.dp.toPx())
        if (centred.second) drawLine(Amber, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx())
    }
}

private fun EditorViewModel.textAt(at: Offset, width: Float, height: Float): TextClip? =
    texts.visibleAt(playheadMs).sortedBy { it.lane }.firstOrNull {
        val b = TextPainter.bounds(it, width, height)
        // A little extra room, so small text is still easy to grab.
        b.inset(-width * 0.04f, -width * 0.04f)
        b.contains(at.x, at.y)
    }

@Composable
fun AudioTrimPanel(clip: AudioClip, vm: EditorViewModel, onClose: () -> Unit) {
    var range by remember(clip) { mutableStateOf(clip.startMs.toFloat()..clip.endMs.toFloat()) }
    val length = ((range.endInclusive - range.start) / clip.speed).roundToLong()
    PanelTitle("Trim", "%.1f s".format(length / 1000f), onClose)
    RangeSlider(
        value = range,
        onValueChange = { range = it },
        valueRange = 0f..clip.sourceDurationMs.toFloat(),
        onValueChangeFinished = {
            fun delta(to: Float, from: Long) = ((to - from) / clip.speed).roundToLong()
            val others = vm.audio
            val started = if (range.start.roundToLong() == clip.startMs) clip
            else others.trimAudioStart(clip.id, delta(range.start, clip.startMs)) ?: clip
            val next = if (range.endInclusive.roundToLong() == clip.endMs) started
            else others.map { if (it.id == clip.id) started else it }
                .trimAudioEnd(clip.id, delta(range.endInclusive, clip.endMs)) ?: started
            range = next.startMs.toFloat()..next.endMs.toFloat()
            vm.replace(next)
        },
        modifier = Modifier.padding(end = 12.dp),
    )
}

@Composable
fun AudioVolumePanel(clip: AudioClip, vm: EditorViewModel, onClose: () -> Unit) {
    var level by remember(clip) { mutableFloatStateOf(clip.volume) }
    val percent = (level * 100).roundToInt()
    PanelTitle("Volume", if (clip.muted) "Muted" else "$percent%", onClose)
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton({ vm.replace(clip.copy(muted = !clip.muted)) }) {
            Icon(
                if (clip.muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                if (clip.muted) "Unmute clip" else "Mute clip", tint = TextHi,
            )
        }
        Slider(
            value = level,
            onValueChange = { level = if (abs(it - 1f) < 0.04f) 1f else it },
            valueRange = 0f..MAX_VOLUME,
            onValueChangeFinished = { vm.replace(clip.copy(volume = percent / 100f, muted = false)) },
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                .semantics { contentDescription = "Volume, up to 200 percent" },
        )
    }
    if (percent > 100) {
        Text(
            "Boosting music that is already loud can make it distort.",
            Modifier.padding(end = 12.dp), color = TextLo, fontSize = 13.sp,
        )
    }
}

@Composable
fun FadePanel(clip: AudioClip, vm: EditorViewModel, onClose: () -> Unit) {
    var fadeIn by remember(clip) { mutableFloatStateOf(clip.fadeInMs.toFloat()) }
    var fadeOut by remember(clip) { mutableFloatStateOf(clip.fadeOutMs.toFloat()) }
    // A fade can't be longer than the clip itself.
    val longest = minOf(MAX_FADE_MS, clip.durationMs).toFloat()
    fun save() = vm.replace(clip.copy(fadeInMs = tenths(fadeIn), fadeOutMs = tenths(fadeOut)))
    PanelTitle("Fade", "", onClose)
    LabeledSlider("Fade in", "%.1f s".format(tenths(fadeIn) / 1000f), fadeIn, 0f..longest, { fadeIn = it }, ::save)
    LabeledSlider("Fade out", "%.1f s".format(tenths(fadeOut) / 1000f), fadeOut, 0f..longest, { fadeOut = it }, ::save)
}

@Composable
fun FxPanel(clip: AudioClip, vm: EditorViewModel, onClose: () -> Unit) {
    var amount by remember(clip) { mutableFloatStateOf(clip.fxAmount) }
    var delay by remember(clip) { mutableFloatStateOf(clip.echoDelayMs.toFloat()) }
    var decay by remember(clip) { mutableFloatStateOf(clip.echoDecay) }
    fun edited() = clip.copy(
        fxAmount = (amount * 100).roundToInt() / 100f,
        echoDelayMs = (delay / 10).roundToInt() * 10, echoDecay = (decay * 100).roundToInt() / 100f,
    )
    fun save() = vm.replace(edited())
    PanelTitle("Audio FX", if (clip.fx == AudioFx.None) "" else clip.fx.label, onClose)
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AudioFx.entries.forEach { fx ->
            val on = clip.fx == fx
            OptionChip(on, { vm.replace(clip.copy(fx = fx)) }) {
                Text(fx.label, color = if (on) Amber else TextHi, fontSize = 15.sp)
            }
        }
    }
    if (clip.fx == AudioFx.None) {
        Text(
            "Pick a sound, then press play. You can change it while it plays.",
            Modifier.padding(top = 10.dp, bottom = 6.dp), color = TextLo, fontSize = 13.sp,
        )
        return
    }
    LabeledSlider("Intensity", "${(amount * 100).roundToInt()}%", amount, 0f..1f, { amount = it; vm.previewSound(edited()) }, ::save)
    if (clip.fx == AudioFx.Echo) {
        LabeledSlider(
            "Delay", "%.2f s".format(delay / 1000), delay, MIN_ECHO_MS.toFloat()..MAX_ECHO_MS.toFloat(), { delay = it }, ::save,
        )
        LabeledSlider(
            "Repeats", "${(decay * 100).roundToInt()}%", decay, 0f..MAX_ECHO_DECAY, { decay = it; vm.previewSound(edited()) }, ::save,
        )
    }
}

private fun tenths(ms: Float): Long = (ms / 100).roundToLong() * 100

@Composable
private fun LabeledSlider(
    label: String,
    value: String,
    position: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
) {
    Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(68.dp), color = TextHi, fontSize = 14.sp)
        Slider(
            position.coerceIn(range), onChange,
            Modifier.weight(1f).semantics { contentDescription = label },
            valueRange = range, onValueChangeFinished = onDone,
        )
        Text(value, Modifier.padding(start = 10.dp).width(46.dp), color = Amber, fontSize = 14.sp)
    }
}

private val TextColors = listOf(
    "White" to 0xFFFFFFFF, "Black" to 0xFF111114, "Yellow" to 0xFFFFE14A, "Orange" to 0xFFFF8A1F,
    "Red" to 0xFFFF3B4B, "Pink" to 0xFFFF6FB5, "Purple" to 0xFF9B6BFF, "Blue" to 0xFF3D8BFF,
    "Cyan" to 0xFF3FE0E8, "Green" to 0xFF45D66B, "Lime" to 0xFFC6F135, "Grey" to 0xFFA5A3AB,
)

@Composable
fun TextStylePanel(clip: TextClip, vm: EditorViewModel, onClose: () -> Unit) {
    var size by remember(clip.id, clip.size) { mutableFloatStateOf(clip.size) }
    PanelTitle("Text style", "", onClose)
    Text("Drag the text on the video to move it.", Modifier.padding(bottom = 8.dp), color = TextLo, fontSize = 13.sp)
    Row(
        Modifier.horizontalScroll(rememberScrollState()).padding(end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextFont.entries.forEach { font ->
            val on = clip.font == font
            OptionChip(on, { vm.replace(clip.copy(font = font)) }) {
                Text(
                    font.label, color = if (on) Amber else TextHi, fontSize = 16.sp,
                    fontFamily = remember(font) { FontFamily(TextPainter.typeface(font)) },
                )
            }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp, end = 12.dp)) {
        TextColors.forEach { (name, value) ->
            val color = Color(value)
            val on = clip.color == color.toArgb()
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .clickable(role = Role.RadioButton) { vm.replace(clip.copy(color = color.toArgb())) }
                    .semantics { contentDescription = name; selected = on },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(if (on) 38.dp else 32.dp).clip(CircleShape).background(color)
                        .border(if (on) 3.dp else 1.dp, if (on) Orange else TextLo, CircleShape),
                )
            }
        }
    }
    LabeledSlider(
        "Size", "${(size * 100).roundToInt()}", size, MIN_TEXT_SIZE..MAX_TEXT_SIZE,
        onChange = { size = it; vm.previewText(clip.copy(size = it)) },
        onDone = { vm.replace(clip.copy(size = size)) },
    )
}

@Composable
fun VoicePanel(vm: EditorViewModel, onRecord: () -> Unit, onClose: () -> Unit) {
    val recording = vm.recording
    val time by remember(vm) {
        derivedStateOf { if (vm.recording) formatTime(vm.playheadMs - vm.recordingFromMs) else "" }
    }
    PanelTitle("Voiceover", time, onClose, canClose = !recording)
    Row(Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(if (recording) Color(0xFFE5394B) else Orange)
                .clickable(role = Role.Button) { if (recording) vm.stopRecording() else onRecord() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (recording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                if (recording) "Stop recording" else "Start recording",
                Modifier.size(32.dp), tint = if (recording) Color.White else OnOrange,
            )
        }
        Column(Modifier.padding(start = 16.dp)) {
            Text(
                if (recording) "Recording. Tap to stop." else "Tap to record from the playhead",
                color = TextHi, fontSize = 16.sp, fontWeight = FontWeight.Medium,
            )
            Text(
                "Other sound is silent while you record, unless you use headphones.",
                Modifier.padding(top = 2.dp), color = TextLo, fontSize = 13.sp,
            )
        }
    }
}

@Composable
fun TextEntryDialog(initial: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton({ onDone(value.text.trim()) }, enabled = value.text.isNotBlank()) {
                Text(if (initial.isEmpty()) "Add text" else "Save text")
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
        title = { Text(if (initial.isEmpty()) "Add text" else "Edit text") },
        text = {
            OutlinedTextField(
                value, { if (it.text.length <= 300) value = it },
                Modifier.fillMaxWidth().heightIn(max = 200.dp).focusRequester(focus),
                label = { Text("Your text") },
            )
        },
    )
}
