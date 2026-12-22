package com.cutzero.app

import com.cutzero.app.model.AspectRatio
import com.cutzero.app.model.AudioClip
import com.cutzero.app.model.Project
import com.cutzero.app.model.TextClip
import com.cutzero.app.model.bestLane
import com.cutzero.app.model.moveAudio
import com.cutzero.app.model.moveText
import com.cutzero.app.model.splitAudio
import com.cutzero.app.model.splitText
import com.cutzero.app.model.trimAudioEnd
import com.cutzero.app.model.trimAudioStart
import com.cutzero.app.model.trimTextEnd
import com.cutzero.app.model.visibleAt
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LayersTest {
    private fun audio(id: String, at: Long, length: Long, lane: Int = 0, from: Long = 0, speed: Float = 1f) =
        AudioClip(id, "file:///$id", id, sourceDurationMs = 60_000, startMs = from, endMs = from + length, atMs = at, lane = lane, speed = speed)

    private fun List<AudioClip>.places() = sortedBy { it.atMs }.map { it.id to it.atMs }

    @Test fun gainCombinesVolumeFadesAndMute() {
        val c = audio("a", 0, 10_000).copy(volume = 2f, fadeInMs = 2_000, fadeOutMs = 4_000)
        assertEquals(0f, c.gainAt(0), 0.001f)
        assertEquals(1f, c.gainAt(1_000), 0.001f)
        assertEquals(2f, c.gainAt(5_000), 0.001f)
        assertEquals(1f, c.gainAt(8_000), 0.001f)
        assertEquals(0f, c.gainAt(10_000), 0.001f)
        assertEquals(0f, c.copy(muted = true).gainAt(5_000), 0f)
    }

    @Test fun draggingOntoAnotherClipReordersAndKeepsGaps() {
        val lane = listOf(audio("a", 0, 5_000), audio("b", 5_500, 2_000), audio("c", 8_000, 1_000))
        // a dropped with its centre over c: b and c move up.
        assertEquals(listOf("b" to 0L, "c" to 2_500L, "a" to 4_000L), lane.moveAudio("a", 6_000, 0).places())
        assertEquals(listOf("c" to 0L, "a" to 1_500L, "b" to 7_000L), lane.moveAudio("c", 1_000, 0).places())
    }

    @Test fun droppingInAGapOrAnotherLaneNeverOverlaps() {
        val clips = listOf(audio("a", 0, 5_000), audio("b", 5_000, 3_000), audio("x", 1_000, 2_000, lane = 1))
        // Lane 1 is busy from 1 to 3 s, so b lands right after x.
        assertEquals(3_000L, clips.moveAudio("b", 2_500, 1).first { it.id == "b" }.atMs)
        assertEquals(20_000L, clips.moveAudio("b", 20_000, 0).first { it.id == "b" }.atMs)
        assertEquals(0L, clips.moveAudio("x", -900, 1).first { it.id == "x" }.atMs)
    }

    @Test fun newClipsPickAFreeLane() {
        val clips = listOf(audio("a", 0, 5_000), audio("b", 0, 1_000, lane = 1))
        assertEquals(2, clips.bestLane(0, 4_000))
        assertEquals(1, clips.bestLane(1_000, 4_000))
        assertEquals(0, clips.bestLane(5_000, 4_000))
    }

    @Test fun trimmingTheStartKeepsSoundInSync() {
        val clips = listOf(audio("a", 0, 1_000), audio("b", 2_000, 5_000, from = 500))
        val cut = clips.trimAudioStart("b", 700)!!
        assertEquals(2_700L to 1_200L, cut.atMs to cut.startMs)
        // Limited by how much sound there is before the start, then by the neighbour.
        assertEquals(1_500L to 0L, clips.trimAudioStart("b", -5_000)!!.let { it.atMs to it.startMs })
        val more = listOf(audio("a", 0, 1_800), audio("b", 2_000, 5_000, from = 500))
        assertEquals(1_800L, more.trimAudioStart("b", -5_000)!!.atMs)
        assertEquals(200L, clips.trimAudioStart("b", 99_000)!!.durationMs)
    }

    @Test fun trimmingTheEndStopsAtTheSourceAndTheNextClip() {
        val clips = listOf(audio("a", 0, 5_000), audio("b", 6_000, 2_000))
        assertEquals(6_000L, clips.trimAudioEnd("a", 9_000)!!.endAtMs)
        assertEquals(60_000L, clips.trimAudioEnd("b", 900_000)!!.endMs)
        assertEquals(200L, clips.trimAudioEnd("a", -99_000)!!.durationMs)
    }

    @Test fun splitDividesSourceTimeAndFades() {
        val clip = audio("a", 1_000, 8_000, speed = 2f).copy(fadeInMs = 500, fadeOutMs = 700)
        val (l, r) = listOf(clip).splitAudio("a", 2_000)!!
        assertEquals(listOf(0L, 2_000L, 2_000L, 8_000L), listOf(l.startMs, l.endMs, r.startMs, r.endMs))
        assertEquals(2_000L, r.atMs)
        assertEquals(clip.endAtMs, r.endAtMs)
        assertEquals(listOf(500L, 0L, 0L, 700L), listOf(l.fadeInMs, l.fadeOutMs, r.fadeInMs, r.fadeOutMs))
        assertNull(listOf(clip).splitAudio("a", 1_100))
        assertNull(listOf(clip).splitAudio("a", 50_000))
    }

    @Test fun textTimingAndEditing() {
        val texts = listOf(TextClip("t", "Hi", 1_000), TextClip("u", "Yo", 5_000))
        assertEquals(emptyList<TextClip>(), texts.visibleAt(999))
        assertEquals(listOf("t"), texts.visibleAt(1_000).map { it.id })
        assertEquals(emptyList<TextClip>(), texts.visibleAt(4_000))
        assertEquals(5_000L, texts.trimTextEnd("t", 9_000)!!.endAtMs)
        assertEquals(8_000L, texts.moveText("t", 6_600, 0).first { it.id == "t" }.atMs)
        assertEquals(listOf(1_000L, 2_500L, 5_000L), texts.splitText("t", 2_500)!!.map { it.atMs })
    }

    @Test fun projectsSavedBeforeThisUpdateStillOpen() {
        val old = """{"id":"p","name":"Old","aspect":"Portrait","clips":[],"createdAt":1,"updatedAt":2}"""
        val project = Json.decodeFromString(Project.serializer(), old)
        assertEquals(AspectRatio.Portrait, project.aspect)
        assertEquals(0, project.audio.size + project.texts.size)
    }
}
