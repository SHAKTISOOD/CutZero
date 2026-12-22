package com.cutzero.app.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.cutzero.app.model.Project
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Saves each project as a small JSON file in the app's private storage. */
class ProjectStore(context: Context) {
    private val dir = File(context.filesDir, "projects")
    private val mediaDir = File(context.filesDir, "media")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()

    private val _projects = MutableStateFlow<List<Project>?>(null)

    /** Newest first. Null until the first load finishes. */
    val projects: StateFlow<List<Project>?> = _projects.asStateFlow()

    suspend fun load() = io {
        if (_projects.value == null) {
            val found = readAll()
            _projects.value = found
            removeUnusedMedia(found)
        }
    }

    suspend fun get(id: String): Project? {
        load()
        return _projects.value?.firstOrNull { it.id == id }
    }

    /**
     * Updates memory straight away, then writes to disk. Whichever write runs last always writes
     * the newest version, so quick successive edits can't overwrite each other with old data.
     * Returns false when the phone couldn't store the file.
     */
    suspend fun save(project: Project): Boolean {
        load()
        _projects.update { list ->
            (list.orEmpty().filterNot { it.id == project.id } + project).sortedByDescending { it.updatedAt }
        }
        return io {
            val latest = _projects.value?.firstOrNull { it.id == project.id } ?: return@io true
            dir.mkdirs()
            val file = AtomicFile(File(dir, "${latest.id}.json"))
            var out: FileOutputStream? = null
            try {
                out = file.startWrite()
                out.write(json.encodeToString(Project.serializer(), latest).toByteArray())
                file.finishWrite(out)
                true
            } catch (e: IOException) {
                Log.e("CutZero", "Could not save project", e)
                file.failWrite(out)
                false
            }
        }
    }
    suspend fun delete(id: String) = io {
        val project = _projects.value?.firstOrNull { it.id == id }
        File(dir, "$id.json").delete()
        _projects.update { list -> list.orEmpty().filterNot { it.id == id } }
        // Copies CutZero made at import live in mediaDir. Gallery originals are never touched.
        project?.mediaFiles().orEmpty().forEach { File(mediaDir, it).delete() }
    }

    private fun Project.mediaFiles(): Set<String> = (clips.map { it.uri } + audio.map { it.uri })
        .filter { it.startsWith("file:") }.map { it.substringAfterLast('/') }.toSet()

    /**
     * Clears copies that no project uses any more, such as deleted voiceovers. This runs only on
     * the first load, when no undo history can still need them, and never if a project was unreadable.
     */
    private fun removeUnusedMedia(found: List<Project>) {
        if (dir.listFiles { f -> f.extension == "json" }.orEmpty().size != found.size) return
        val used = found.flatMap { it.mediaFiles() }.toSet()
        val dayAgo = System.currentTimeMillis() - 86_400_000
        mediaDir.listFiles().orEmpty()
            .filter { it.name !in used && it.lastModified() < dayAgo }
            .forEach { it.delete() }
    }

    private fun readAll(): List<Project> =
        dir.listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull { file ->
            try {
                json.decodeFromString(Project.serializer(), AtomicFile(file).readFully().decodeToString())
            } catch (e: Exception) {
                Log.w("CutZero", "Skipping unreadable project ${file.name}", e)
                null
            }
        }.sortedByDescending { it.updatedAt }

    private suspend fun <T> io(block: () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }
}
