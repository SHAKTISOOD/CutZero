package com.cutzero.app.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.WRITE_EXTERNAL_STORAGE
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cutzero.app.cutZero
import com.cutzero.app.export.ExportState
import com.cutzero.app.export.ExportedVideo
import com.cutzero.app.export.Exporter
import com.cutzero.app.model.Project
import com.cutzero.app.model.formatTime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class ExportViewModel(app: Application, saved: SavedStateHandle) : AndroidViewModel(app) {
    private val services = app.cutZero
    val project = MutableStateFlow<Project?>(null)
    val state = services.exports.state

    init {
        services.exports.clear()
        viewModelScope.launch { project.value = services.store.get(checkNotNull(saved.get<String>("id"))) }
    }

    fun change(edit: (Project) -> Project) {
        val next = edit(project.value ?: return)
        project.value = next
        services.scope.launch { services.store.save(next) }
    }

    fun start() {
        project.value?.let(services.exports::start)
    }

    fun cancel() = services.exports.cancel()

    fun clear() = services.exports.clear()
}

@Composable
fun ExportScreen(projectId: String, onClose: () -> Unit, vm: ExportViewModel = viewModel(key = projectId)) {
    val context = LocalContext.current
    val project = vm.project.collectAsStateWithLifecycle().value
    val state by vm.state.collectAsStateWithLifecycle()
    var storageDenied by rememberSaveable { mutableStateOf(false) }
    var confirmCancel by remember { mutableStateOf(false) }
    val running = state as? ExportState.Running

    // Progress notifications are optional, so export starts whatever the answer is.
    val askNotifications = rememberLauncherForActivityResult(RequestPermission()) { vm.start() }
    // Android 9 can't save to the gallery without this one.
    val askStorage = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (granted) vm.start() else storageDenied = true
    }
    fun export() {
        fun missing(p: String) = ContextCompat.checkSelfPermission(context, p) != PackageManager.PERMISSION_GRANTED
        when {
            Build.VERSION.SDK_INT >= 33 && missing(POST_NOTIFICATIONS) -> askNotifications.launch(POST_NOTIFICATIONS)
            Build.VERSION.SDK_INT <= 28 && missing(WRITE_EXTERNAL_STORAGE) -> askStorage.launch(WRITE_EXTERNAL_STORAGE)
            else -> vm.start()
        }
    }
    val close = { if (running != null) confirmCancel = true else onClose() }

    BackHandler(onBack = close)
    val view = LocalView.current
    DisposableEffect(running != null) {
        view.keepScreenOn = running != null
        onDispose { view.keepScreenOn = false }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Box(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp)) {
            IconButton(close, Modifier.align(Alignment.CenterStart)) {
                Icon(Icons.Rounded.Close, if (running != null) "Cancel export" else "Close", tint = TextHi)
            }
            Text(
                when (state) {
                    is ExportState.Running -> "Exporting"
                    is ExportState.Done -> "Export complete"
                    else -> "Export Settings"
                },
                Modifier.align(Alignment.Center),
                color = TextHi, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            )
        }
        if (project == null) return@Column

        when (val s = state) {
            is ExportState.Done -> Finished(s.video, project, onAgain = vm::clear)
            else -> Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    if (running == null) Settings(project, vm::change)
                    Spacer(Modifier.height(16.dp))
                    Thumbnail(project)
                    if (running != null) Progress(running.percent)
                    if (s is ExportState.Failed) {
                        Text(
                            s.message,
                            Modifier.padding(top = 16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF35161A)).padding(16.dp),
                            color = Color(0xFFFFC9C2), fontSize = 15.sp,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
                if (running == null) {
                    GlowButton(::export, Modifier.fillMaxWidth().padding(vertical = 12.dp), enabled = project.clips.isNotEmpty()) {
                        Text(
                            if (s is ExportState.Failed) "Try again" else "Export video",
                            color = OnOrange, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                        )
                    }
                } else {
                    TextButton({ confirmCancel = true }, Modifier.fillMaxWidth().padding(vertical = 12.dp).height(56.dp)) {
                        Text("Cancel export", color = TextLo, fontSize = 16.sp)
                    }
                }
            }
        }
    }

    if (confirmCancel && running != null) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            confirmButton = { TextButton({ confirmCancel = false; vm.cancel() }) { Text("Cancel export") } },
            dismissButton = { TextButton({ confirmCancel = false }) { Text("Keep exporting") } },
            title = { Text("Cancel this export?") },
            text = { Text("Your project is safe. Only this export stops.") },
        )
    }
    if (storageDenied) {
        AlertDialog(
            onDismissRequest = { storageDenied = false },
            confirmButton = {
                TextButton({
                    storageDenied = false
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                    )
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton({ storageDenied = false }) { Text("Not now") } },
            title = { Text("Storage access needed") },
            text = { Text("On Android 9, CutZero needs storage access to save your video to Movies/CutZero.") },
        )
    }
}

@Composable
private fun Settings(project: Project, change: ((Project) -> Project) -> Unit) {
    Label("Resolution")
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(720, 1080).forEach { value ->
            Choice("${value}p", project.resolution == value, Modifier.weight(1f)) { change { it.copy(resolution = value) } }
        }
    }
    Label("Frame rate")
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(30, 60).forEach { value ->
            Choice("${value}fps", project.fps == value, Modifier.weight(1f)) { change { it.copy(fps = value) } }
        }
    }
    if (project.fps == 60) {
        Text(
            "Clips filmed below 60 fps keep their original smoothness.",
            Modifier.padding(top = 8.dp), color = TextLo, fontSize = 13.sp,
        )
    }
    Row(
        Modifier.padding(top = 12.dp).fillMaxWidth().height(48.dp).toggleable(
            project.highQuality, role = Role.Checkbox,
        ) { on -> change { it.copy(highQuality = on) } },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(project.highQuality, null, Modifier.padding(end = 12.dp))
        Text("High quality export", color = TextHi, fontSize = 16.sp)
    }
    val (w, h) = Exporter.outputSize(project)
    val size = Formatter.formatShortFileSize(LocalContext.current, Exporter.estimateBytes(project))
    Text(
        "$w × $h • ${formatTime(project.durationMs)} • up to about $size • no watermark",
        Modifier.padding(top = 4.dp), color = TextLo, fontSize = 14.sp,
    )
}

@Composable
private fun Label(text: String) =
    Text(text, Modifier.padding(top = 16.dp, bottom = 8.dp), color = TextHi, fontSize = 16.sp, fontWeight = FontWeight.Medium)

@Composable
private fun Choice(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) =
    OptionChip(selected, onClick, modifier) {
        Text(label, color = if (selected) Amber else TextHi, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }

@Composable
private fun Thumbnail(project: Project) {
    val thumbnails = LocalContext.current.cutZero.thumbnails
    val frame = project.clips.firstOrNull()?.let {
        thumbnails.version // redraw when the frame arrives
        thumbnails.get(it, it.startMs)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.heightIn(max = 220.dp).aspectRatio(project.aspect.value, matchHeightConstraintsFirst = true)
                .clip(RoundedCornerShape(16.dp)).background(Color.Black),
        ) {
            if (frame != null) Image(frame, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
    }
}

@Composable
private fun Progress(percent: Int) {
    Column(
        Modifier.fillMaxWidth().padding(top = 28.dp).semantics {
            progressBarRangeInfo = ProgressBarRangeInfo(percent / 100f, 0f..1f)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(124.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val w = 10.dp.toPx()
                val at = Offset(w / 2, w / 2)
                val box = Size(size.width - w, size.height - w)
                drawArc(Line, 0f, 360f, false, at, box, style = Stroke(w))
                drawArc(OrangeBrush, -90f, percent * 3.6f, false, at, box, style = Stroke(w, cap = StrokeCap.Round))
            }
            Text("$percent%", color = TextHi, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            "Exporting your video…", Modifier.padding(top = 20.dp),
            color = TextHi, fontSize = 18.sp, fontWeight = FontWeight.Medium,
        )
        Text(
            "Please don't close the app. Keeping it open is fastest.",
            Modifier.padding(top = 6.dp), color = TextLo, fontSize = 14.sp, textAlign = TextAlign.Center,
        )
        Box(Modifier.padding(top = 20.dp).fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Line)) {
            Canvas(Modifier.fillMaxSize()) { drawRect(OrangeBrush, size = Size(size.width * percent / 100f, size.height)) }
        }
    }
}

@Composable
private fun Finished(video: ExportedVideo, project: Project, onAgain: () -> Unit) {
    val context = LocalContext.current
    var noPlayer by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 20.dp).verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(16.dp))
        Thumbnail(project)
        Icon(Icons.Rounded.CheckCircle, null, Modifier.padding(top = 24.dp).size(48.dp), tint = Orange)
        Text("Saved to your gallery", Modifier.padding(top = 12.dp), color = TextHi, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            "Movies/CutZero/${video.name}\n${video.width} × ${video.height} • ${Formatter.formatShortFileSize(context, video.bytes)}",
            Modifier.padding(top = 8.dp), color = TextLo, fontSize = 14.sp, textAlign = TextAlign.Center,
        )
        GlowButton({ share(context, video) }, Modifier.fillMaxWidth().padding(top = 28.dp)) {
            Icon(Icons.Rounded.Share, null, tint = OnOrange)
            Text("Share", color = OnOrange, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
        OptionChip(false, { noPlayer = !play(context, video) }, Modifier.fillMaxWidth().padding(top = 12.dp).height(56.dp)) {
            Icon(Icons.Rounded.PlayArrow, null, tint = TextHi)
            Text("Watch", color = TextHi, fontSize = 17.sp)
        }
        if (noPlayer) Text("No video player app is installed.", Modifier.padding(top = 8.dp), color = TextLo)
        TextButton(onAgain, Modifier.padding(top = 8.dp).height(48.dp)) { Text("Export again", color = Amber) }
        Spacer(Modifier.width(1.dp).height(16.dp))
    }
}

private fun share(context: Context, video: ExportedVideo) {
    val send = Intent(Intent.ACTION_SEND).setType("video/mp4")
        .putExtra(Intent.EXTRA_STREAM, video.uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share video"))
}

private fun play(context: Context, video: ExportedVideo): Boolean = try {
    context.startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(video.uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
    )
    true
} catch (_: ActivityNotFoundException) {
    false
}
