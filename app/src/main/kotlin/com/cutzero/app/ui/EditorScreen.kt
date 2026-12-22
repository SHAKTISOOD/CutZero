package com.cutzero.app.ui

import android.Manifest.permission.RECORD_AUDIO
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Gradient
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VerticalSplit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.cutzero.app.cutZero
import com.cutzero.app.model.AspectRatio
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.MAX_SPEED
import com.cutzero.app.model.MIN_SPEED
import com.cutzero.app.model.formatTime
import com.cutzero.app.model.totalMs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private enum class Panel { Trim, Speed, Volume, Fade, Fx, Style, Voice }

private val SOUND_TYPES = arrayOf("audio/*", "application/ogg")

@Composable
fun EditorScreen(
    projectId: String,
    onBack: () -> Unit,
    onExport: () -> Unit,
    vm: EditorViewModel = viewModel(key = projectId),
) {
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia(MAX_IMPORT), vm::addMedia)
    val soundPicker = rememberLauncherForActivityResult(OpenDocument(), vm::importAudio)
    val context = LocalContext.current
    var micDenied by rememberSaveable { mutableStateOf(false) }
    val askMic = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) vm.startRecording() else micDenied = true
    }
    // Null when closed. Holds the id of the text being edited, or an empty string for new text.
    var editingText by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val clips = vm.clips
    val sound = vm.selectedAudio
    val text = vm.selectedText
    val addMusic = {
        try {
            soundPicker.launch(SOUND_TYPES)
        } catch (_: ActivityNotFoundException) {
            vm.message = "This phone has no file picker to choose music with."
        }
    }

    BackHandler(enabled = vm.recording, onBack = vm::stopRecording)
    // Close panels that don't apply to what is selected now.
    LaunchedEffect(sound?.id, text?.id) {
        val fits = when (panel) {
            Panel.Fade, Panel.Fx -> sound != null
            Panel.Style -> text != null
            Panel.Speed -> sound == null && text == null
            Panel.Trim, Panel.Volume -> text == null
            Panel.Voice, null -> true
        }
        if (!fits) panel = null
    }

    LifecycleStartEffect(vm) {
        vm.onStart()
        onStopOrDispose { vm.onStop() }
    }
    LaunchedEffect(vm.missing) { if (vm.missing) onBack() }
    LaunchedEffect(vm.playing) {
        while (vm.playing) {
            withFrameNanos { }
            if (vm.playing) vm.syncPlayhead()
        }
    }
    LaunchedEffect(vm.message) {
        vm.message?.let {
            snackbar.showSnackbar(it)
            vm.message = null
        }
    }

    // Leaves out the keyboard, which only ever covers the text dialog's own space.
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
        Column(Modifier.fillMaxSize()) {
            Header(
                resolution = vm.project?.resolution ?: 1080,
                onResolution = vm::setResolution,
                canExport = clips.isNotEmpty() && vm.ready && !vm.recording,
                onBack = { if (vm.recording) vm.stopRecording() else onBack() },
                onExport = onExport,
            )
            Box(
                Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Preview(vm, vm.project?.aspect ?: AspectRatio.Portrait)
                if (vm.project != null && clips.isEmpty()) {
                    Text("Tap + to add videos or photos", color = TextLo, fontSize = 16.sp)
                }
                PreviewStatus(vm, Modifier.align(Alignment.TopCenter))
            }
            Transport(vm)

            // Styling text needs a large preview more than it needs the timeline. The timeline is only
            // collapsed, so it keeps its zoom.
            val timelineHeight = if (panel == Panel.Style) 0.dp else timelineHeight(vm.audio, vm.texts, compact = panel != null)
            Box(Modifier.fillMaxWidth().height(timelineHeight).clipToBounds().background(Surface1)) {
                Timeline(
                    clips = clips,
                    audio = vm.audio,
                    texts = vm.texts,
                    selectedId = vm.selectedId,
                    playheadMs = { vm.playheadMs },
                    thumbnails = context.cutZero.thumbnails,
                    waveforms = context.cutZero.waveforms,
                    enabled = !vm.recording,
                    recordingFromMs = if (vm.recording) vm.recordingFromMs else null,
                    onSelect = { vm.select(it); if (it == null) panel = null },
                    onScrubStart = vm::beginScrub,
                    onScrub = vm::scrubTo,
                    onScrubEnd = vm::endScrub,
                    onTrim = vm::trim,
                    onReplaceLayer = vm::replace,
                    onMoveLayer = vm::moveLayer,
                    onAddText = { if (clips.isNotEmpty()) editingText = "" },
                    onAddMusic = { if (clips.isNotEmpty() && !vm.importing) addMusic() },
                    modifier = Modifier.fillMaxSize(),
                )
                val audible = clips.any { it.hasAudio && it.volume > 0f }
                TrackButton(
                    icon = if (audible) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                    label = if (audible) "Mute sound of all videos" else "Turn on sound of all videos",
                    enabled = clips.any { it.hasAudio } && !vm.recording,
                    onClick = vm::toggleMuteAll,
                    modifier = Modifier.offset(12.dp, TRACK_TOP + 8.dp),
                )
                TrackButton(
                    icon = Icons.Rounded.Add,
                    label = "Add videos or photos",
                    enabled = !vm.importing && !vm.recording,
                    onClick = { picker.launch(pickMedia) },
                    modifier = Modifier.align(Alignment.TopEnd).offset((-12).dp, TRACK_TOP + 8.dp),
                    busy = vm.importing,
                )
            }

            val target by remember(vm) { derivedStateOf { vm.target } }
            val clip = target
            val open = panel
            val close = { panel = null }
            val toggle = { next: Panel -> panel = if (panel == next) null else next }
            if (open != null) {
                Column(Modifier.fillMaxWidth().background(Surface2).padding(start = 20.dp, end = 8.dp, bottom = 8.dp)) {
                    when {
                        open == Panel.Voice -> VoicePanel(
                            vm,
                            onRecord = {
                                if (ContextCompat.checkSelfPermission(context, RECORD_AUDIO) == PERMISSION_GRANTED) {
                                    vm.startRecording()
                                } else {
                                    askMic.launch(RECORD_AUDIO)
                                }
                            },
                            onClose = close,
                        )
                        sound != null -> when (open) {
                            Panel.Trim -> AudioTrimPanel(sound, vm, close)
                            Panel.Volume -> AudioVolumePanel(sound, vm, close)
                            Panel.Fade -> FadePanel(sound, vm, close)
                            Panel.Fx -> FxPanel(sound, vm, close)
                            else -> Unit
                        }
                        text != null -> if (open == Panel.Style) TextStylePanel(text, vm, close)
                        clip != null -> VideoPanel(open, clip, vm, close)
                    }
                }
            }

            val idle = !vm.recording
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                when {
                    sound != null -> {
                        Tool("Split", Icons.Rounded.VerticalSplit, idle, onClick = vm::split)
                        Tool("Trim", Icons.Rounded.ContentCut, idle, open == Panel.Trim) { toggle(Panel.Trim) }
                        Tool("Volume", Icons.AutoMirrored.Rounded.VolumeUp, idle, open == Panel.Volume) { toggle(Panel.Volume) }
                        Tool("Audio FX", Icons.Rounded.AutoFixHigh, idle, open == Panel.Fx) { toggle(Panel.Fx) }
                        Tool(
                            if (sound.muted) "Unmute" else "Mute",
                            if (sound.muted) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff, idle,
                        ) { vm.replace(sound.copy(muted = !sound.muted)) }
                        Tool("Fade", Icons.Rounded.Gradient, idle, open == Panel.Fade) { toggle(Panel.Fade) }
                        Tool("Delete", Icons.Rounded.DeleteOutline, idle) { panel = null; vm.delete(sound.id) }
                        Tool("Done", Icons.Rounded.Check, idle) { panel = null; vm.select(null) }
                    }
                    text != null -> {
                        Tool("Edit", Icons.Rounded.Edit, idle) { editingText = text.id }
                        Tool("Style", Icons.Rounded.Palette, idle, open == Panel.Style) { vm.reveal(text); toggle(Panel.Style) }
                        Tool("Split", Icons.Rounded.VerticalSplit, idle, onClick = vm::split)
                        Tool("Delete", Icons.Rounded.DeleteOutline, idle) { panel = null; vm.delete(text.id) }
                        Tool("Done", Icons.Rounded.Check, idle) { panel = null; vm.select(null) }
                    }
                    else -> {
                        val any = clip != null && idle
                        val index = clips.indexOfFirst { it.id == clip?.id }
                        val pick = { next: Panel ->
                            clip?.let { vm.select(it.id) }
                            toggle(next)
                        }
                        if (vm.selectedId == null) {
                            Tool("Music", Icons.Rounded.MusicNote, any && !vm.importing, onClick = addMusic)
                            Tool("Text", Icons.Rounded.TextFields, any) { editingText = "" }
                            Tool("Voiceover", Icons.Rounded.Mic, any, open == Panel.Voice) { toggle(Panel.Voice) }
                        }
                        Tool("Trim", Icons.Rounded.ContentCut, any, open == Panel.Trim) { pick(Panel.Trim) }
                        Tool("Split", Icons.Rounded.VerticalSplit, any, onClick = vm::split)
                        Tool("Delete", Icons.Rounded.DeleteOutline, any) { clip?.let { vm.delete(it.id) }; panel = null }
                        Tool("Speed", Icons.Rounded.Speed, any && clip?.type == ClipType.Video, open == Panel.Speed) { pick(Panel.Speed) }
                        Tool("Volume", Icons.AutoMirrored.Rounded.VolumeUp, any && clip?.hasAudio == true, open == Panel.Volume) { pick(Panel.Volume) }
                        Tool("Extract", Icons.Rounded.GraphicEq, any && clip?.hasAudio == true) { panel = null; clip?.let { vm.extractAudio(it.id) } }
                        Tool("Move left", Icons.Rounded.ChevronLeft, any && index > 0) { clip?.let { vm.select(it.id); vm.move(it.id, -1) } }
                        Tool("Move right", Icons.Rounded.ChevronRight, any && index < clips.size - 1) { clip?.let { vm.select(it.id); vm.move(it.id, 1) } }
                    }
                }
            }
        }
        editingText?.let { id ->
            val existing = vm.texts.firstOrNull { it.id == id }
            TextEntryDialog(
                initial = existing?.text.orEmpty(),
                onDone = { value ->
                    editingText = null
                    if (existing != null) {
                        vm.replace(existing.copy(text = value))
                    } else {
                        vm.addText(value)
                        panel = Panel.Style
                    }
                },
                onDismiss = { editingText = null },
            )
        }
        if (micDenied) {
            AlertDialog(
                onDismissRequest = { micDenied = false },
                confirmButton = {
                    TextButton({
                        micDenied = false
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                        )
                    }) { Text("Open settings") }
                },
                dismissButton = { TextButton({ micDenied = false }) { Text("Not now") } },
                title = { Text("Microphone access needed") },
                text = { Text("CutZero uses the microphone only while you record a voiceover. Recordings stay on this phone.") },
            )
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 88.dp)) {
            Snackbar(it, containerColor = Line, contentColor = TextHi)
        }
    }
}

@Composable
private fun Header(
    resolution: Int,
    onResolution: (Int) -> Unit,
    canExport: Boolean,
    onBack: () -> Unit,
    onExport: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to projects", tint = TextHi) }
        Wordmark(fontSize = 18.sp, markSize = 24.dp, modifier = Modifier.weight(1f))
        Box {
            Row(
                Modifier.height(48.dp).clip(RoundedCornerShape(12.dp)).background(Surface2)
                    .clickable(role = Role.DropdownList) { menu = true }.padding(start = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${resolution}p", color = TextHi, fontSize = 14.sp)
                Icon(Icons.Rounded.KeyboardArrowDown, "Change resolution", Modifier.size(20.dp), tint = TextHi)
            }
            DropdownMenu(menu, { menu = false }) {
                listOf(1080, 720).forEach {
                    DropdownMenuItem({ Text("${it}p") }, { menu = false; onResolution(it) })
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        GlowButton(onExport, enabled = canExport, corner = 12.dp, minHeight = 48.dp) {
            Text("Export", color = OnOrange, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun Preview(vm: EditorViewModel, aspect: AspectRatio) {
    Box(Modifier.aspectRatio(aspect.value, matchHeightConstraintsFirst = aspect != AspectRatio.Landscape)) {
    AndroidView(
        factory = { context ->
            PlayerView(context).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setImageDisplayMode(PlayerView.IMAGE_DISPLAY_MODE_FIT)
                setShutterBackgroundColor(AndroidColor.BLACK)
                setBackgroundColor(AndroidColor.BLACK)
                setKeepContentOnPlayerReset(true)
                player = vm.player
            }
        },
        modifier = Modifier.fillMaxSize(),
        update = { it.keepScreenOn = vm.playing },
        onRelease = { it.player = null },
    )
    // A still picture covers the short wait until the video decoder has started. It is dimmed because the
    // gallery's picture can be from another moment of the video.
    val first = vm.clips.firstOrNull()
    if (!vm.firstFrameShown && first != null) {
        val thumbnails = LocalContext.current.cutZero.thumbnails
        val poster by produceState<ImageBitmap?>(null, first.uri) { value = thumbnails.poster(first) }
        poster?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit, alpha = 0.5f) }
    }
    TextLayer(vm, Modifier.fillMaxSize())
    }
}

/** Tells the user what is still going on in the background. Everything stays usable meanwhile. */
@Composable
private fun PreviewStatus(vm: EditorViewModel, modifier: Modifier) {
    val percent = LocalContext.current.cutZero.proxies.percent
    val text = when {
        !vm.ready -> "Checking your files…"
        percent != null -> "Smoothing preview… $percent%"
        else -> return
    }
    Row(
        modifier.padding(top = 8.dp).clip(RoundedCornerShape(50)).background(Color(0xCC101016)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(12.dp), color = Amber, strokeWidth = 2.dp)
        Text(text, Modifier.padding(start = 8.dp), color = TextHi, fontSize = 12.sp)
    }
}

@Composable
private fun Transport(vm: EditorViewModel) {
    Box(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp)) {
        Row(Modifier.align(Alignment.CenterStart)) {
            IconButton(vm::undo, enabled = vm.canUndo && !vm.recording) {
                Icon(Icons.AutoMirrored.Rounded.Undo, "Undo", tint = if (vm.canUndo) TextHi else Line)
            }
            IconButton(vm::redo, enabled = vm.canRedo && !vm.recording) {
                Icon(Icons.AutoMirrored.Rounded.Redo, "Redo", tint = if (vm.canRedo) TextHi else Line)
            }
        }
        IconButton(vm::togglePlay, Modifier.align(Alignment.Center).size(56.dp), enabled = vm.clips.isNotEmpty()) {
            Icon(
                if (vm.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                if (vm.playing) "Pause" else "Play",
                Modifier.size(38.dp), tint = TextHi,
            )
        }
        val time by remember(vm) {
            derivedStateOf { "${formatTime(vm.playheadMs)} / ${formatTime(vm.clips.totalMs())}" }
        }
        Text(
            time, Modifier.align(Alignment.CenterEnd).padding(end = 8.dp), color = TextHi, fontSize = 14.sp,
            style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"),
        )
    }
}

@Composable
private fun TrackButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
) {
    Box(
        modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(Surface2)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = Orange, strokeWidth = 2.5.dp)
        else Icon(icon, label, tint = if (enabled) TextHi else TextLo.copy(alpha = 0.5f))
    }
}

@Composable
private fun Tool(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val tint = if (active) Amber else TextHi
    Column(
        Modifier.width(72.dp).height(60.dp).clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.35f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = tint)
        Text(label, Modifier.padding(top = 4.dp), color = tint, fontSize = 12.sp, maxLines = 1)
    }
}

/** Sliders update locally while dragging and commit once on release, so each drag is one undo step. */
@Composable
private fun VideoPanel(panel: Panel, clip: Clip, vm: EditorViewModel, onClose: () -> Unit) {
    Column {
        when (panel) {
            Panel.Fade, Panel.Fx, Panel.Style, Panel.Voice -> Unit
            Panel.Trim -> {
                var range by remember(clip) { mutableStateOf(clip.startMs.toFloat()..clip.endMs.toFloat()) }
                val length = ((range.endInclusive - range.start) / clip.speed).roundToLong()
                PanelTitle("Trim", "%.1f s".format(length / 1000f), onClose)
                RangeSlider(
                    value = range,
                    onValueChange = { range = it },
                    valueRange = 0f..clip.sourceDurationMs.toFloat(),
                    onValueChangeFinished = {
                        vm.trim(
                            clip.id,
                            startMs = range.start.roundToLong().takeIf { it != clip.startMs },
                            endMs = range.endInclusive.roundToLong().takeIf { it != clip.endMs },
                        )
                        // Shows the clamped result when the drag went past the minimum length.
                        vm.clips.firstOrNull { it.id == clip.id }
                            ?.let { range = it.startMs.toFloat()..it.endMs.toFloat() }
                    },
                    modifier = Modifier.padding(end = 12.dp),
                )
            }

            Panel.Speed -> {
                // Logarithmic, so 1x sits in the middle and slow and fast get equal room.
                var stops by remember(clip) { mutableFloatStateOf(log2(clip.speed)) }
                fun speed() = (2f.pow(stops) * 20).roundToInt() / 20f
                PanelTitle("Speed", formatSpeed(speed()), onClose)
                Slider(
                    value = stops,
                    onValueChange = { stops = it },
                    valueRange = log2(MIN_SPEED)..log2(MAX_SPEED),
                    onValueChangeFinished = { vm.setSpeed(clip.id, speed().coerceIn(MIN_SPEED, MAX_SPEED)) },
                    modifier = Modifier.padding(end = 12.dp),
                )
                Row(
                    Modifier.padding(end = 12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(0.25f, 0.5f, 1f, 1.5f, 2f, 4f).forEach { value ->
                        val on = clip.speed == value
                        Box(
                            Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(10.dp))
                                .background(if (on) Orange.copy(alpha = 0.2f) else Line)
                                .clickable(role = Role.Button) { vm.setSpeed(clip.id, value) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(formatSpeed(value), color = if (on) Amber else TextHi, fontSize = 13.sp, maxLines = 1)
                        }
                    }
                }
            }

            Panel.Volume -> {
                var level by remember(clip) { mutableFloatStateOf(clip.volume) }
                PanelTitle("Volume", if (level == 0f) "Muted" else "${(level * 100).roundToInt()}%", onClose)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ vm.setVolume(clip.id, if (clip.volume > 0f) 0f else 1f) }) {
                        val on = level > 0f
                        Icon(
                            if (on) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                            if (on) "Mute clip" else "Unmute clip", tint = TextHi,
                        )
                    }
                    Slider(
                        value = level,
                        onValueChange = { level = it },
                        onValueChangeFinished = { vm.setVolume(clip.id, (level * 100).roundToInt() / 100f) },
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun PanelTitle(title: String, value: String, onClose: () -> Unit, canClose: Boolean = true) {
    Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = TextHi, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(value, Modifier.weight(1f).padding(start = 10.dp), color = Amber, fontSize = 16.sp)
        if (canClose) IconButton(onClose) { Icon(Icons.Rounded.Close, "Close $title", tint = TextLo) }
    }
}
