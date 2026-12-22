package com.cutzero.app.ui

import android.app.Application
import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cutzero.app.BuildConfig
import com.cutzero.app.cutZero
import com.cutzero.app.model.AspectRatio
import com.cutzero.app.model.Project
import com.cutzero.app.model.formatTime
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

const val MAX_IMPORT = 50

val pickMedia = PickVisualMediaRequest(PickVisualMedia.ImageAndVideo)

fun importMessage(failed: Int): String? = when (failed) {
    0 -> null
    1 -> "1 file couldn't be read, so it wasn't added."
    else -> "$failed files couldn't be read, so they weren't added."
}

class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val store = app.cutZero.store
    val projects = store.projects
    val importing = MutableStateFlow(false)
    val created = MutableStateFlow<String?>(null)
    val message = MutableStateFlow<String?>(null)
    val interrupted = MutableStateFlow(app.cutZero.exports.interruption())

    init {
        viewModelScope.launch { store.load() }
    }

    fun create(uris: List<Uri>, aspect: AspectRatio) {
        if (uris.isEmpty() || importing.value) return
        viewModelScope.launch {
            importing.value = true
            val result = getApplication<Application>().cutZero.importer.quick(uris)
            message.value = importMessage(result.failed)
            if (result.clips.isNotEmpty()) {
                val now = System.currentTimeMillis()
                val day = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(now))
                val project = Project(
                    name = "Project $day", aspect = aspect, clips = result.clips,
                    createdAt = now, updatedAt = now,
                )
                store.save(project)
                created.value = project.id
            }
            importing.value = false
        }
    }

    fun rename(project: Project, name: String) {
        if (name.isNotBlank()) viewModelScope.launch { store.save(project.copy(name = name.trim())) }
    }

    fun delete(project: Project) {
        viewModelScope.launch { store.delete(project.id) }
    }
}

@Composable
fun HomeScreen(onOpen: (String) -> Unit, vm: HomeViewModel = viewModel()) {
    val projects by vm.projects.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val created by vm.created.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    var aspect by rememberSaveable { mutableStateOf(AspectRatio.Portrait) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Project?>(null) }
    var deleting by remember { mutableStateOf<Project?>(null) }
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia(MAX_IMPORT)) {
        vm.create(it, aspect)
    }

    LaunchedEffect(created, message) {
        // When some files failed, the message is read before the editor opens.
        val id = created
        if (id != null && message == null) {
            vm.created.value = null
            onOpen(id)
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Wordmark(fontSize = 24.sp, markSize = 32.dp, modifier = Modifier.weight(1f))
            IconButton(onClick = { showAbout = true }) {
                Icon(Icons.Outlined.Settings, "About CutZero", tint = TextHi)
            }
        }

        val all = projects
        val shown = if (showAll) all.orEmpty() else all.orEmpty().take(3)
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { Hero() }
            item {
                GlowButton(
                    onClick = { picker.launch(pickMedia) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    enabled = !importing,
                    corner = 32.dp,
                    minHeight = 64.dp,
                ) {
                    if (importing) {
                        CircularProgressIndicator(Modifier.size(22.dp), color = OnOrange, strokeWidth = 2.5.dp)
                        Text("Importing…", color = OnOrange, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    } else {
                        Spacer(Modifier.width(36.dp))
                        Row(
                            Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(Icons.Rounded.Add, null, tint = OnOrange)
                            Spacer(Modifier.width(8.dp))
                            Text("New Project", color = OnOrange, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        }
                        Box(
                            Modifier.size(36.dp).background(OnOrange, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(20.dp), tint = Amber)
                        }
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().height(48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Recent Projects", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = TextHi)
                    if (all.orEmpty().size > 3) {
                        TextButton(onClick = { showAll = !showAll }) {
                            Text(if (showAll) "Show less" else "See all", color = Amber)
                        }
                    }
                }
            }
            if (all != null && all.isEmpty()) {
                item {
                    Text(
                        "Projects you start are saved here automatically.",
                        color = TextLo, fontSize = 15.sp,
                    )
                }
            }
            items(shown, key = { it.id }) { project ->
                ProjectRow(
                    project,
                    onOpen = { onOpen(project.id) },
                    onRename = { renaming = project },
                    onDelete = { deleting = project },
                )
            }
        }

        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
            Text(
                "Aspect ratio for new projects",
                Modifier.padding(bottom = 8.dp),
                color = TextLo, fontSize = 14.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AspectRatio.entries.forEach { option ->
                    val on = option == aspect
                    OptionChip(on, { aspect = option }, Modifier.weight(1f)) {
                        Box(
                            Modifier.height(18.dp).aspectRatio(option.value, matchHeightConstraintsFirst = true)
                                .border(1.5.dp, if (on) Amber else TextLo, RoundedCornerShape(3.dp)),
                        )
                        Text(option.label, color = if (on) Amber else TextHi, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }

    message?.let { text ->
        AlertDialog(
            onDismissRequest = { vm.message.value = null },
            confirmButton = { TextButton({ vm.message.value = null }) { Text("OK") } },
            title = { Text("Some files were skipped") },
            text = { Text(text) },
        )
    }
    val interrupted by vm.interrupted.collectAsStateWithLifecycle()
    interrupted?.let { why ->
        AlertDialog(
            onDismissRequest = { vm.interrupted.value = null },
            confirmButton = { TextButton({ vm.interrupted.value = null }) { Text("OK") } },
            title = { Text("Your last export didn’t finish") },
            text = { Text(why) },
        )
    }
    deleting?.let { project ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            confirmButton = {
                TextButton({ vm.delete(project); deleting = null }) { Text("Delete project") }
            },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
            title = { Text("Delete “${project.name}”?") },
            text = { Text("The edit is removed for good. Videos in your gallery are not touched.") },
        )
    }
    renaming?.let { project ->
        var name by remember(project.id) { mutableStateOf(project.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            confirmButton = {
                TextButton(
                    onClick = { vm.rename(project, name); renaming = null },
                    enabled = name.isNotBlank(),
                ) { Text("Rename") }
            },
            dismissButton = { TextButton({ renaming = null }) { Text("Cancel") } },
            title = { Text("Rename project") },
            text = { OutlinedTextField(name, { name = it.take(60) }, singleLine = true, label = { Text("Name") }) },
        )
    }
    if (showAbout) {
        AlertDialog(
            onDismissRequest = { showAbout = false },
            confirmButton = { TextButton({ showAbout = false }) { Text("Close") } },
            title = { Wordmark(fontSize = 22.sp, markSize = 28.dp) },
            text = {
                Text(
                    "Zero watermarks. Zero cloud. Just edit.\n\n" +
                        "CutZero has no internet permission, so your videos can't leave this phone. " +
                        "Exports are saved to Movies/CutZero in your gallery.\n\n" +
                        "Version ${BuildConfig.VERSION_NAME}",
                )
            },
        )
    }
}

@Composable
private fun ProjectRow(
    project: Project,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val thumbnails = LocalContext.current.cutZero.thumbnails
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Surface1)
            .clickable(onClick = onOpen).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(84.dp, 60.dp).clip(RoundedCornerShape(10.dp)).background(Surface2)) {
            val frame = project.clips.firstOrNull()?.let { clip ->
                thumbnails.version // redraw when the frame arrives
                thumbnails.get(clip, clip.startMs)
            }
            if (frame != null) {
                Image(frame, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(
                project.name, color = TextHi, fontSize = 16.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val edited = DateUtils.getRelativeTimeSpanString(
                project.updatedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE,
            )
            Text(
                "${formatTime(project.durationMs, forceHours = true)} • ${project.resolution}p • $edited",
                color = TextLo, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Rounded.MoreVert, "Options for ${project.name}", tint = TextHi)
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Rename") }, { menu = false; onRename() })
                DropdownMenuItem({ Text("Delete") }, { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun Hero() {
    Box(Modifier.fillMaxWidth().height(172.dp).clip(RoundedCornerShape(20.dp))) {
        Canvas(Modifier.fillMaxSize()) { drawSunset() }
        Column(Modifier.align(Alignment.CenterStart).padding(start = 20.dp)) {
            Text(
                "Create.\nEdit. Inspire.",
                color = TextHi, fontSize = 27.sp, lineHeight = 31.sp, fontWeight = FontWeight.ExtraBold,
            )
            Text("Your story. Your edit.", Modifier.padding(top = 8.dp), color = TextHi, fontSize = 14.sp)
        }
    }
}

/** The mountain sunset from the CutZero artwork, drawn in code so it stays sharp and tiny. */
private fun DrawScope.drawSunset() {
    val w = size.width
    val h = size.height
    drawRect(
        Brush.verticalGradient(
            0f to Color(0xFF17153B), 0.38f to Color(0xFF55306F),
            0.62f to Color(0xFFC65345), 0.8f to Color(0xFFFFA145),
        ),
    )
    val sun = Offset(w * 0.79f, h * 0.66f)
    drawCircle(
        Brush.radialGradient(listOf(Color(0xCCFFE0A0), Color(0x55FF9A3C), Color.Transparent), sun, h * 0.75f),
        h * 0.75f, sun,
    )
    drawCircle(Color(0xFFFFE9BD), h * 0.075f, sun)

    fun ridge(color: Color, vararg points: Pair<Float, Float>) {
        val path = Path().apply {
            moveTo(0f, h)
            points.forEach { (x, y) -> lineTo(w * x, h * y) }
            lineTo(w, h)
            close()
        }
        drawPath(path, color)
    }
    ridge(
        Color(0xFF6A2F55), 0f to .70f, .10f to .62f, .20f to .71f, .33f to .58f, .45f to .72f,
        .58f to .64f, .70f to .74f, .84f to .66f, 1f to .73f,
    )
    ridge(
        Color(0xFF351A3C), 0f to .80f, .14f to .74f, .27f to .84f, .42f to .75f, .56f to .85f,
        .74f to .81f, .90f to .76f, 1f to .80f,
    )
    ridge(
        Color(0xFF0B0911), 0f to .95f, .30f to .93f, .50f to .90f, .57f to .80f, .61f to .73f, .65f to .685f,
        .72f to .68f, .755f to .75f, .82f to .82f, .90f to .87f, 1f to .84f,
    )

    // The hiker on the summit.
    val ink = Color(0xFF0B0911)
    val x = w * 0.685f
    val foot = h * 0.69f
    val u = h * 0.0155f
    drawCircle(ink, u * 1.45f, Offset(x, foot - u * 20.5f))
    drawRoundRect(ink, Offset(x - u * 2.2f, foot - u * 18.8f), Size(u * 4.4f, u * 9.6f), CornerRadius(u * 1.6f))
    drawRoundRect(ink, Offset(x - u * 3.9f, foot - u * 18.2f), Size(u * 3f, u * 7f), CornerRadius(u * 1.2f))
    drawLine(ink, Offset(x + u * 2f, foot - u * 17.5f), Offset(x + u * 3.1f, foot - u * 10f), u * 1.3f)
    drawLine(ink, Offset(x - u * 0.9f, foot - u * 10f), Offset(x - u * 1.7f, foot), u * 1.9f)
    drawLine(ink, Offset(x + u * 0.9f, foot - u * 10f), Offset(x + u * 1.9f, foot), u * 1.9f)

    drawRect(Brush.horizontalGradient(0f to Color(0xB3080812), 0.6f to Color.Transparent))
}
