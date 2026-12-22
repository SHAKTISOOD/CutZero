package com.cutzero.app.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.cutzero.app.cutZero
import com.cutzero.app.media.PreviewMixer
import com.cutzero.app.media.VoiceRecorder
import com.cutzero.app.media.hasHeadphones
import com.cutzero.app.media.smallBuffers
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.AudioKind
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.LayerItem
import com.cutzero.app.model.MIN_CLIP_MS
import com.cutzero.app.model.Project
import com.cutzero.app.model.TEXT_DEFAULT_MS
import com.cutzero.app.model.TextClip
import com.cutzero.app.model.bestLane
import com.cutzero.app.model.checked
import com.cutzero.app.model.locate
import com.cutzero.app.model.moveAudio
import com.cutzero.app.model.moveText
import com.cutzero.app.model.moved
import com.cutzero.app.model.roomAt
import com.cutzero.app.model.splitAt
import com.cutzero.app.model.splitAudio
import com.cutzero.app.model.splitText
import com.cutzero.app.model.startOf
import com.cutzero.app.model.totalMs
import com.cutzero.app.model.trimmed
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Everything undo and redo can bring back. */
private data class Edit(val clips: List<Clip>, val audio: List<AudioClip>, val texts: List<TextClip>)

class EditorViewModel(app: Application, saved: SavedStateHandle) : AndroidViewModel(app) {
    private val services = app.cutZero

    var project by mutableStateOf<Project?>(null)
        private set
    var missing by mutableStateOf(false)
        private set
    var selectedId by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var importing by mutableStateOf(false)
        private set

    /** Set once the video player has drawn something. Until then the screen shows a still picture. */
    var firstFrameShown by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)

    /** Timeline time under the playhead. Changes every frame, so read it only while drawing. */
    var playheadMs by mutableLongStateOf(0L)
        private set

    private var undoStack by mutableStateOf<List<Edit>>(emptyList())
    private var redoStack by mutableStateOf<List<Edit>>(emptyList())
    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()

    private val proxies = services.proxies
    private var loadedVersion = 0
    private var droppedFrames = 0
    private var checking = false

    /** False while newly picked files are still being checked. */
    val ready: Boolean get() = clips.all { it.ready }

    val clips: List<Clip> get() = project?.clips.orEmpty()
    val audio: List<AudioClip> get() = project?.audio.orEmpty()

    /** Text while it is being dragged or restyled, before the change becomes an undo step. */
    private var draftText by mutableStateOf<TextClip?>(null)
    val texts: List<TextClip>
        get() = project?.texts.orEmpty().map { t -> draftText?.takeIf { it.id == t.id } ?: t }

    val selectedAudio: AudioClip? get() = audio.firstOrNull { it.id == selectedId }
    val selectedText: TextClip? get() = texts.firstOrNull { it.id == selectedId }

    /** The video or photo the tools act on: the selected one, or else the one under the playhead. */
    val target: Clip?
        get() = clips.firstOrNull { it.id == selectedId } ?: clips.locate(playheadMs)?.let { clips[it.index] }

    var recording by mutableStateOf(false)
        private set
    var recordingFromMs by mutableLongStateOf(0L)
        private set
    private var finishingRecording = false
    private var recorderStartedAt = 0L
    private var recordingLeadMs = -1L
    private var speakerMuted = false
    private var cleared = false
    private val recorder = VoiceRecorder(app)
    private val mixer = PreviewMixer(app)

    private var onScreen = false

    // Media3 picks the phone's hardware decoder first. The fallback only matters if that one is busy or broken.
    val player: ExoPlayer = ExoPlayer.Builder(app, DefaultRenderersFactory(app).setEnableDecoderFallback(true))
        .setLoadControl(smallBuffers(48))
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            /* handleAudioFocus= */ true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    init {
        player.addAnalyticsListener(object : AnalyticsListener {
            /** A clip that keeps dropping frames on this phone gets a lighter copy for the preview. */
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                if (proxies.working || !player.isPlaying) return
                this@EditorViewModel.droppedFrames += droppedFrames
                if (this@EditorViewModel.droppedFrames < TOO_MANY_DROPPED) return
                this@EditorViewModel.droppedFrames = 0
                clips.getOrNull(player.currentMediaItemIndex)?.takeIf { it.ready && it.type == ClipType.Video }
                    ?.let(proxies::wantSmoother)
            }
        })
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrameShown = true
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playing = playWhenReady
                if (!playWhenReady && loadedVersion != proxies.version) refreshPlayer()
                // A pause for any reason, such as a phone call or the end of the video, ends the take.
                if (!playWhenReady && recording) stopRecording()
            }

            /** Follows the video's real start and stalls, so the audio tracks stay in step with it. */
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    if (recording && recordingLeadMs < 0) {
                        recordingLeadMs = SystemClock.elapsedRealtime() - recorderStartedAt
                    }
                    mixer.play()
                } else {
                    mixer.pause()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = applyClipSettings()

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && player.playWhenReady) {
                    player.pause()
                    playheadMs = clips.totalMs()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w("CutZero", "Preview error", error)
                player.pause()
                if (proxies.working && onScreen) {
                    // Most likely the phone can't decode both at once. The preview always comes first.
                    proxies.pause()
                    player.prepare()
                    return
                }
                val index = player.currentMediaItemIndex
                selectedId = clips.getOrNull(index)?.id
                message = if (error.errorCode in 2000..2999) {
                    "Clip ${index + 1} can't be opened. It may have been deleted from your gallery."
                } else {
                    "This phone can't play clip ${index + 1}. Delete it or use a different video."
                }
            }
        })
        viewModelScope.launch {
            val loaded = services.store.get(checkNotNull(saved.get<String>("id")))
            if (loaded == null) missing = true else {
                project = loaded
                loadPlayer()
                mixer.load(audio, playheadMs)
                checkClips()
            }
        }
        viewModelScope.launch {
            snapshotFlow { proxies.version }.collect { if (!player.playWhenReady && it != loadedVersion) refreshPlayer() }
        }
    }

    /** Finishes newly picked clips while the editor is already in use. */
    private fun checkClips() {
        if (checking) return
        checking = true
        viewModelScope.launch {
            val failed = HashSet<String>()
            // Two at a time keeps the phone responsive.
            val slots = Semaphore(2)
            while (true) {
                val waiting = clips.filter { (!it.ready || (it.type == ClipType.Video && it.width == 0)) && it.uri !in failed }
                    .distinctBy { it.uri }
                if (waiting.isEmpty()) break
                waiting.map { clip ->
                    launch {
                        slots.withPermit {
                            try {
                                val found = services.importer.check(clip)
                                rewrite { if (it.uri == clip.uri) it.checked(found) else it }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w("CutZero", "Could not read a picked file", e)
                                failed += clip.uri
                                if (!clip.ready) rewrite { if (it.uri == clip.uri) null else it }
                            }
                        }
                    }
                }.joinAll()
            }
            checking = false
            val gone = failed.count { uri -> clips.none { it.uri == uri } }
            importMessage(gone)?.let { message = it }
            proxies.want(clips)
        }
    }

    /** Changes clips everywhere, undo history included, without adding an undo step. */
    private fun rewrite(change: (Clip) -> Clip?) {
        fun Edit.changed() = copy(clips = clips.mapNotNull(change))
        undoStack = undoStack.map { it.changed() }
        redoStack = redoStack.map { it.changed() }
        val next = clips.mapNotNull(change)
        saveProject { it.copy(clips = next) }
        playheadMs = playheadMs.coerceIn(0, next.totalMs())
        refreshPlayer()
    }

    /** Swaps only the player's items that changed, so the rest keeps playing. */
    private fun refreshPlayer() {
        if (cleared) return
        loadedVersion = proxies.version
        val items = clips.map { it.toMediaItem() }
        if (items.size != player.mediaItemCount) {
            loadPlayer()
            return
        }
        val changed = items.indices.filter { items[it] != player.getMediaItemAt(it) }
        changed.forEach { player.replaceMediaItem(it, items[it]) }
        if (player.currentMediaItemIndex in changed) seekPlayer()
    }

    // Playback

    /** Decoders are scarce on mid-range phones, so they are held only while the editor is visible. */
    fun onStart() {
        onScreen = true
        // The export screen may have changed these while the editor was in the background.
        services.store.projects.value?.firstOrNull { it.id == project?.id }?.let { stored ->
            project = project?.copy(
                resolution = stored.resolution, fps = stored.fps, highQuality = stored.highQuality,
            )
        }
        mixer.prepare(playheadMs)
        if (clips.isNotEmpty()) {
            player.prepare()
            seekPlayer()
        }
        proxies.setActive(true)
    }

    fun onStop() {
        onScreen = false
        proxies.setActive(false)
        stopRecording()
        player.pause()
        player.stop()
        mixer.stop()
    }

    fun togglePlay() {
        if (player.playWhenReady) {
            player.pause()
            syncPlayhead()
        } else if (clips.isNotEmpty()) {
            if (playheadMs >= clips.totalMs() - END_GUARD_MS) playheadMs = 0
            // Also recovers after an error.
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            seekPlayer()
            player.play()
        }
    }

    // Voiceover

    /** The microphone permission must already be granted. */
    fun startRecording() {
        if (recording || finishingRecording) return
        val from = playheadMs
        if (clips.totalMs() - from < MIN_ROOM_MS) {
            message = "Move the playhead back to where your voiceover should start."
            return
        }
        if (audio.roomAt(audio.bestLane(from, MIN_ROOM_MS), from) < MIN_ROOM_MS) {
            message = TRACKS_FULL
            return
        }
        player.pause()
        recording = true
        recordingFromMs = from
        recordingLeadMs = -1
        val file = services.importer.newRecording()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { recorder.start(file) }
            } catch (e: Exception) {
                Log.w("CutZero", "Could not start recording", e)
                recording = false
                message = "The microphone isn't available. Another app may be using it."
                return@launch
            }
            if (!recording || !onScreen) {
                withContext(Dispatchers.IO) { recorder.stop()?.delete() }
                recording = false
                return@launch
            }
            recorderStartedAt = SystemClock.elapsedRealtime()
            muteSpeaker(!hasHeadphones(getApplication()))
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            seekPlayer()
            player.play()
        }
    }

    fun stopRecording() {
        if (!recording || finishingRecording) return
        finishingRecording = true
        val from = recordingFromMs
        // App scope, so a take is kept even when the user leaves the editor.
        services.scope.launch {
            val clip = withContext(Dispatchers.IO) {
                recorder.stop()?.let { file ->
                    try {
                        val number = audio.count { it.kind == AudioKind.Voice } + 1
                        services.importer.audioClip(file, "Voiceover $number", AudioKind.Voice)
                    } catch (e: Exception) {
                        Log.w("CutZero", "Recording could not be read", e)
                        file.delete()
                        null
                    }
                }
            }
            recording = false
            finishingRecording = false
            if (!cleared) {
                player.pause()
                muteSpeaker(false)
            }
            // Drop what the microphone heard before the video actually started moving.
            val lead = recordingLeadMs.coerceAtLeast(0)
            if (clip == null || clip.endMs - lead < MIN_CLIP_MS) {
                message = "That was too short to keep. Try recording again."
                return@launch
            }
            addAudio(clip.copy(startMs = lead, atMs = from))
        }
    }

    private fun muteSpeaker(mute: Boolean) {
        speakerMuted = mute
        mixer.silenced = mute
        applyClipSettings()
    }

    /** Called once per frame while playing. */
    fun syncPlayhead() {
        val clip = clips.getOrNull(player.currentMediaItemIndex) ?: return
        val offset = (player.currentPosition / clip.speed.toDouble()).roundToLong()
        playheadMs = clips.startOf(player.currentMediaItemIndex) + offset.coerceIn(0, clip.durationMs)
        mixer.tick(playheadMs)
    }

    fun beginScrub() {
        player.pause()
        player.isScrubbingModeEnabled = true
    }

    fun scrubTo(ms: Long) {
        playheadMs = ms.coerceIn(0, clips.totalMs())
        seekPlayer(withAudio = false)
    }

    fun endScrub() {
        player.isScrubbingModeEnabled = false
        seekPlayer()
    }

    private fun seekPlayer(withAudio: Boolean = true) {
        if (withAudio) mixer.seek(playheadMs)
        val pos = clips.locate(playheadMs) ?: return
        val clip = clips[pos.index]
        // Stopping just short of the end keeps the last frame visible instead of a blank one.
        val last = (clip.endMs - clip.startMs - END_GUARD_MS).coerceAtLeast(0)
        player.seekTo(pos.index, (pos.offsetMs * clip.speed.toDouble()).roundToLong().coerceIn(0, last))
        applyClipSettings()
    }

    private fun loadPlayer() {
        loadedVersion = proxies.version
        player.setMediaItems(clips.map { it.toMediaItem() })
        if (clips.isEmpty()) return
        seekPlayer()
        if (onScreen) player.prepare()
    }

    private fun applyClipSettings() {
        val clip = clips.getOrNull(player.currentMediaItemIndex) ?: return
        player.playbackParameters = PlaybackParameters(clip.speed)
        player.volume = if (speakerMuted) 0f else clip.volume
    }

    // Editing

    fun select(id: String?) {
        selectedId = id
    }

    fun split() {
        val sound = selectedAudio
        val text = selectedText
        val next = when {
            sound != null -> audio.splitAudio(sound.id, playheadMs)?.let { edit.copy(audio = it) }
            text != null -> edit.texts.splitText(text.id, playheadMs)?.let { edit.copy(texts = it) }
            else -> clips.splitAt(playheadMs)?.let { edit.copy(clips = it) }
        }
        if (next == null) {
            message = if (sound != null || text != null) "Move the playhead over the selected clip to split it."
            else "Move the playhead further from the edge of the clip to split it."
            return
        }
        commit(next)
        selectedId = when {
            sound != null -> audio.firstOrNull { it.atMs == playheadMs && it.lane == sound.lane }?.id
            text != null -> texts.firstOrNull { it.atMs == playheadMs && it.lane == text.lane }?.id
            else -> clips.locate(playheadMs)?.let { clips[it.index].id }
        }
    }

    // Audio and text tracks

    fun importAudio(uri: Uri?) {
        if (uri == null || importing) return
        viewModelScope.launch {
            importing = true
            val clip = services.importer.importAudio(uri)
            importing = false
            if (clip == null) {
                message = "That file couldn't be read. Try an MP3, M4A or WAV file."
            } else {
                // Starts at the playhead, unless there is hardly any video left there.
                val at = playheadMs.takeIf { clips.totalMs() - it >= MIN_ROOM_MS } ?: 0
                addAudio(clip.copy(atMs = at))
            }
        }
    }

    /** Places a new clip on a free track and trims it to the space and the end of the video. */
    private fun addAudio(clip: AudioClip) {
        val lane = audio.bestLane(clip.atMs, clip.durationMs)
        val room = minOf(audio.roomAt(lane, clip.atMs), clips.totalMs() - clip.atMs)
        if (room < minOf(clip.durationMs, MIN_ROOM_MS)) {
            message = TRACKS_FULL
            return
        }
        val fitted = clip.copy(lane = lane, endMs = minOf(clip.endMs, clip.startMs + room))
        commit(edit.copy(audio = audio + fitted), clip.atMs)
        selectedId = fitted.id
    }

    /** Copies a video clip's sound to an audio track and mutes the clip, so it isn't heard twice. */
    fun extractAudio(id: String) {
        val index = clips.indexOfFirst { it.id == id }
        val clip = clips.getOrNull(index)?.takeIf { it.hasAudio && it.ready } ?: return
        val at = clips.startOf(index)
        val lane = audio.bestLane(at, clip.durationMs)
        if (audio.roomAt(lane, at) < clip.durationMs) {
            message = TRACKS_FULL
            return
        }
        val sound = AudioClip(
            uri = clip.uri, name = "Extracted audio", kind = AudioKind.Extracted,
            sourceDurationMs = clip.sourceDurationMs, startMs = clip.startMs, endMs = clip.endMs,
            atMs = at, lane = lane, speed = clip.speed, volume = clip.volume.takeIf { it > 0f } ?: 1f,
        )
        commit(edit.copy(clips = clips.map { if (it.id == id) it.copy(volume = 0f) else it }, audio = audio + sound))
        selectedId = sound.id
    }

    /** Lets a sound change be heard while a slider moves. Call [replace] with the final version to keep it. */
    fun previewSound(clip: AudioClip) = mixer.update(audio.map { if (it.id == clip.id) clip else it })

    /** Saves a trimmed or changed audio or text item. */
    fun replace(item: LayerItem) {
        draftText = null
        val next = when (item) {
            is AudioClip -> edit.copy(audio = audio.map { if (it.id == item.id) item else it })
            is TextClip -> edit.copy(texts = edit.texts.map { if (it.id == item.id) item else it })
        }
        if (next != edit) commit(next)
    }

    fun moveLayer(item: LayerItem, atMs: Long, lane: Int) {
        val next = when (item) {
            is AudioClip -> edit.copy(audio = audio.moveAudio(item.id, atMs, lane))
            is TextClip -> edit.copy(texts = edit.texts.moveText(item.id, atMs, lane))
        }
        if (next != edit) commit(next)
    }

    fun addText(text: String) {
        val total = clips.totalMs()
        val at = playheadMs.takeIf { total - it >= MIN_ROOM_MS } ?: 0
        val lane = edit.texts.bestLane(at, TEXT_DEFAULT_MS)
        val room = minOf(edit.texts.roomAt(lane, at), total - at, TEXT_DEFAULT_MS)
        if (room < MIN_CLIP_MS) {
            message = "All text tracks are full here. Move the playhead or delete some text."
            return
        }
        val clip = TextClip(text = text, atMs = at, durationMs = room, lane = lane)
        commit(edit.copy(texts = edit.texts + clip), at)
        selectedId = clip.id
    }

    /** Moves the playhead to the text if it isn't on screen, so changes to it can be seen. */
    fun reveal(text: TextClip) {
        if (playheadMs in text.atMs until text.endAtMs) return
        beginScrub()
        scrubTo(text.atMs)
        endScrub()
    }

    /** Shows a text change live. Call [replace] with the final version to keep it. */
    fun previewText(text: TextClip) {
        draftText = text
    }

    fun trim(id: String, startMs: Long? = null, endMs: Long? = null) {
        val index = clips.indexOfFirst { it.id == id }
        val old = clips.getOrNull(index) ?: return
        var new = old
        if (startMs != null && startMs != new.startMs) new = new.trimmed(start = startMs)
        if (endMs != null && endMs != new.endMs) new = new.trimmed(end = endMs)
        if (new == old) return
        val next = clips.toMutableList().also { it[index] = new }
        // Land on the frame at the edge that was just trimmed.
        val at = next.startOf(index) + if (new.endMs != old.endMs) new.durationMs - END_GUARD_MS else 0
        commit(next, at)
    }

    fun setSpeed(id: String, speed: Float) {
        val index = clips.indexOfFirst { it.id == id }
        update(id, moveTo = clips.startOf(index)) { it.copy(speed = speed) }
    }

    fun setVolume(id: String, volume: Float) = update(id, playheadMs) { it.copy(volume = volume) }

    fun toggleMuteAll() {
        val mute = clips.any { it.hasAudio && it.volume > 0f }
        commit(clips.map { if (it.hasAudio) it.copy(volume = if (mute) 0f else 1f) else it })
    }

    fun move(id: String, by: Int) {
        val next = clips.moved(id, by)
        if (next != clips) commit(next, next.startOf(next.indexOfFirst { it.id == id }))
    }

    fun delete(id: String) {
        if (audio.any { it.id == id } || edit.texts.any { it.id == id }) {
            draftText = null
            commit(edit.copy(audio = audio.filterNot { it.id == id }, texts = edit.texts.filterNot { it.id == id }))
            return
        }
        val index = clips.indexOfFirst { it.id == id }
        if (index < 0) return
        val at = clips.startOf(index)
        selectedId = null
        commit(clips.filterNot { it.id == id }, at)
    }

    fun undo() {
        val previous = undoStack.lastOrNull() ?: return
        undoStack = undoStack.dropLast(1)
        redoStack = redoStack + edit
        apply(previous, playheadMs)
    }

    fun redo() {
        val next = redoStack.lastOrNull() ?: return
        redoStack = redoStack.dropLast(1)
        undoStack = undoStack + edit
        apply(next, playheadMs)
    }

    fun addMedia(uris: List<Uri>) {
        if (uris.isEmpty() || importing) return
        viewModelScope.launch {
            importing = true
            val result = services.importer.quick(uris)
            importing = false
            message = importMessage(result.failed)
            if (result.clips.isNotEmpty()) {
                commit(clips + result.clips, clips.totalMs())
                checkClips()
            }
        }
    }

    fun setResolution(height: Int) = saveProject { it.copy(resolution = height) }

    private fun update(id: String, moveTo: Long, change: (Clip) -> Clip) {
        val next = clips.map { if (it.id == id) change(it) else it }
        if (next != clips) commit(next, moveTo)
    }

    private val edit: Edit get() = Edit(clips, audio, project?.texts.orEmpty())

    private fun commit(next: List<Clip>, playhead: Long = playheadMs) = commit(edit.copy(clips = next), playhead)

    private fun commit(next: Edit, playhead: Long = playheadMs) {
        undoStack = (undoStack + edit).takeLast(MAX_UNDO)
        redoStack = emptyList()
        apply(next, playhead)
    }

    private fun apply(next: Edit, playhead: Long) {
        val before = edit
        draftText = null
        saveProject { it.copy(clips = next.clips, audio = next.audio, texts = next.texts) }
        val ids = next.clips.map { it.id } + next.audio.map { it.id } + next.texts.map { it.id }
        if (selectedId !in ids) selectedId = null
        if (cleared) return
        if (next.clips == before.clips && next.texts == before.texts &&
            next.audio.map { it.placement() } == before.audio.map { it.placement() }
        ) {
            // Loudness, fades and effects change while the project keeps playing.
            mixer.update(next.audio)
            return
        }
        player.pause()
        playheadMs = playhead.coerceIn(0, next.clips.totalMs())
        if (next.audio != before.audio) mixer.load(next.audio, playheadMs)
        if (next.clips != before.clips) loadPlayer() else if (clips.isNotEmpty()) seekPlayer()
    }

    private fun saveProject(change: (Project) -> Project) {
        val next = change(project ?: return).copy(updatedAt = System.currentTimeMillis())
        project = next
        // App scope, so leaving the editor never cancels a save.
        services.scope.launch {
            if (!services.store.save(next)) message = "Your last change isn't saved. Free up some storage."
        }
    }

    override fun onCleared() {
        stopRecording()
        cleared = true
        player.release()
        mixer.release()
    }

    private fun Clip.toMediaItem(): MediaItem {
        val item = MediaItem.Builder().setUri(proxies.previewUri(uri)).setMediaId(id)
        if (type == ClipType.Photo) {
            // A camera photo can take 200 MB to decode. Its smaller copy is ready a moment later.
            if (!ready) item.setUri(services.importer.blank)
            item.setMimeType("image/jpeg").setImageDurationMs(endMs - startMs)
        } else {
            item.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    // Leaving a full-length end open avoids rounding past the real end of the file.
                    .setEndPositionMs(if (endMs >= sourceDurationMs) C.TIME_END_OF_SOURCE else endMs)
                    .build(),
            )
        }
        return item.build()
    }

    private companion object {
        const val END_GUARD_MS = 50L
        const val MAX_UNDO = 100
        const val TOO_MANY_DROPPED = 60
        const val MIN_ROOM_MS = 1_000L
        const val TRACKS_FULL = "All audio tracks are full here. Move or delete an audio clip first."
    }
}
