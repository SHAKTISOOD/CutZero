package com.cutzero.app

import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipPosition
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.formatTime
import com.cutzero.app.model.locate
import com.cutzero.app.model.moved
import com.cutzero.app.model.splitAt
import com.cutzero.app.model.startOf
import com.cutzero.app.model.totalMs
import com.cutzero.app.model.trimmed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimelineTest {
    private fun clip(id: String, start: Long, end: Long, speed: Float = 1f) =
        Clip(id, "content://x/$id", ClipType.Video, 10_000, start, end, speed)

    private val clips = listOf(clip("a", 0, 4_000), clip("b", 2_000, 6_000, speed = 2f), clip("c", 0, 1_000))

    @Test fun durationsIncludeSpeed() {
        assertEquals(7_000, clips.totalMs())
        assertEquals(6_000, clips.startOf(2))
        assertEquals(16_000, clip("s", 0, 4_000, 0.25f).durationMs)
    }

    @Test fun aCutBelongsToTheClipOnItsRight() {
        assertEquals(ClipPosition(0, 3_999), clips.locate(3_999))
        assertEquals(ClipPosition(1, 0), clips.locate(4_000))
        assertEquals(ClipPosition(2, 1_000), clips.locate(99_999))
        assertNull(emptyList<Clip>().locate(0))
    }

    @Test fun splitCutsTheSourceAtTheRightFrameWhenSpedUp() {
        val out = clips.splitAt(4_500)!!
        assertEquals(4, out.size)
        assertEquals(2_000L to 3_000L, out[1].startMs to out[1].endMs)
        assertEquals(3_000L to 6_000L, out[2].startMs to out[2].endMs)
        assertEquals(clips.totalMs(), out.totalMs())
        assertEquals(4, out.map { it.id }.toSet().size)
    }

    @Test fun splitRefusesSlivers() {
        assertNull(clips.splitAt(0))
        assertNull(clips.splitAt(4_100))
        assertNull(clips.splitAt(3_900))
        assertNull(emptyList<Clip>().splitAt(0))
    }

    @Test fun trimStaysInsideTheSource() {
        val c = clip("a", 1_000, 4_000)
        assertEquals(0, c.trimmed(start = -500).startMs)
        assertEquals(3_800, c.trimmed(start = 9_000).startMs)
        assertEquals(10_000, c.trimmed(end = 50_000).endMs)
        assertEquals(1_200, c.trimmed(end = 0).endMs)
        assertEquals(1_800, clip("f", 1_000, 4_000, 4f).trimmed(end = 0).endMs)
    }

    @Test fun moveReordersAndIgnoresTheEdges() {
        assertEquals(listOf("b", "a", "c"), clips.moved("a", 1).map { it.id })
        assertEquals(clips, clips.moved("a", -1))
        assertEquals(clips, clips.moved("c", 1))
    }

    @Test fun timecodes() {
        assertEquals("00:15", formatTime(15_999))
        assertEquals("00:00:32", formatTime(32_000, forceHours = true))
        assertEquals("01:01:01", formatTime(3_661_000))
    }
}
