package com.cutzero.app

import com.cutzero.app.media.FxChain
import com.cutzero.app.media.FxSettings
import com.cutzero.app.model.AudioFx
import com.cutzero.app.model.Clip
import com.cutzero.app.model.ClipType
import com.cutzero.app.model.checked
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FxChainTest {
    private val rate = 48_000

    private fun tone(hz: Double, seconds: Double = 2.0, level: Double = 0.2) =
        FloatArray((rate * seconds).toInt()) { (level * sin(2 * PI * hz * it / rate)).toFloat() }

    private fun run(input: FloatArray, settings: FxSettings, change: (FxChain, Int) -> Unit = { _, _ -> }): FloatArray {
        val chain = FxChain(rate, 2).apply { restart(settings) }
        val out = FloatArray(input.size)
        val x = Array(2) { FloatArray(FxChain.BLOCK) }
        var at = 0
        while (at < input.size) {
            val n = minOf(FxChain.BLOCK, input.size - at)
            change(chain, at)
            for (c in 0..1) input.copyInto(x[c], 0, at, at + n)
            chain.process(x, n)
            x[0].copyInto(out, at, 0, n)
            at += n
        }
        assertTrue("sound must stay in range", out.all { it.isFinite() && abs(it) <= 1f })
        return out
    }

    /** How loud one pitch is, ignoring the first half where filters settle. */
    private fun level(x: FloatArray, hz: Double, from: Int = x.size / 2, to: Int = x.size): Double {
        var re = 0.0
        var im = 0.0
        for (i in from until to) {
            re += x[i] * cos(2 * PI * hz * i / rate)
            im += x[i] * sin(2 * PI * hz * i / rate)
        }
        return 2 * sqrt(re * re + im * im) / (to - from)
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    private fun gain(fx: AudioFx, hz: Double, amount: Float = 1f): Double {
        val x = tone(hz, level = 0.05)
        return db(level(run(x, FxSettings(fx, amount)), hz) / level(x, hz))
    }

    private fun rms(x: FloatArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        return sqrt(sum / (to - from))
    }

    @Test fun noneIsUntouched() {
        val x = tone(440.0)
        assertArrayEquals(x, run(x, FxSettings()), 0f)
    }

    @Test fun zeroIntensityKeepsTheSound() {
        for (fx in listOf(AudioFx.Echo, AudioFx.Hall, AudioFx.Bass, AudioFx.Crisp, AudioFx.Radio)) {
            val x = tone(440.0)
            assertArrayEquals(fx.name, x, run(x, FxSettings(fx, 0f)), 0.0001f)
        }
    }

    @Test fun bassLiftsOnlyTheLows() {
        assertTrue(gain(AudioFx.Bass, 50.0) > 8)
        assertEquals(0.0, gain(AudioFx.Bass, 3000.0), 0.5)
        val half = gain(AudioFx.Bass, 50.0, 0.5f)
        assertTrue("$half", half in 3.0..8.0)
    }

    @Test fun crispLiftsPresenceAndCutsRumble() {
        assertTrue(gain(AudioFx.Crisp, 3200.0) > 4)
        assertTrue(gain(AudioFx.Crisp, 10_000.0) > 3)
        assertTrue(gain(AudioFx.Crisp, 50.0) < -10)
    }

    @Test fun radioKeepsOnlyTheMiddle() {
        val middle = gain(AudioFx.Radio, 1000.0)
        assertTrue(gain(AudioFx.Radio, 80.0) < middle - 30)
        assertTrue(gain(AudioFx.Radio, 12_000.0) < middle - 30)
    }

    @Test fun echoRepeatsAndFades() {
        val x = FloatArray(rate * 2)
        for (i in 0 until 480) x[i] = (0.5 * sin(2 * PI * 1000 * i / rate)).toFloat()
        val y = run(x, FxSettings(AudioFx.Echo, 1f, echoDelayMs = 250, echoDecay = 0.5f))
        val step = rate / 4
        val levels = (1..4).map { rms(y, it * step, it * step + 480) }
        assertTrue(levels[0] > 0.1)
        for (i in 1..3) assertEquals(0.5, levels[i] / levels[i - 1], 0.02)
        assertTrue("silent between repeats", rms(y, step + 1000, 2 * step - 100) < 0.0001)
    }

    @Test fun hallLeavesATailThatDiesAway() {
        val x = FloatArray(rate * 6)
        val noise = Random(1)
        for (i in 0 until rate / 2) x[i] = noise.nextFloat() * 0.6f - 0.3f
        val y = run(x, FxSettings(AudioFx.Hall, 1f))
        val early = rms(y, rate * 6 / 10, rate * 7 / 10)
        val late = rms(y, rate * 5, rate * 6)
        assertTrue("tail $early", early > 0.01)
        assertTrue("$late", late < early / 100)
    }

    @Test fun pitchMovesTheNoteAndKeepsItSteady() {
        for ((fx, semitones) in listOf(AudioFx.Deep to -5.0, AudioFx.Chipmunk to 7.0)) {
            for (hz in listOf(110.0, 220.0, 440.0)) {
                val y = run(tone(hz, 3.0), FxSettings(fx, 1f))
                val wanted = hz * Math.pow(2.0, semitones / 12)
                val got = level(y, wanted)
                assertTrue("$fx $hz: $got", got > 0.15)
                assertTrue("$fx $hz: original still there", level(y, hz) < got / 10)
                // No dips or bumps where the wave is joined.
                val loud = (rate until y.size - 2400 step 2400).map { rms(y, it, it + 2400) }
                assertTrue("$fx $hz: ${loud.min()} ${loud.max()}", loud.min() > loud.max() * 0.8)
            }
        }
    }

    @Test fun denoiseCutsHissButKeepsTheVoice() {
        val noise = Random(2)
        val x = FloatArray(rate * 6) { i ->
            val hiss = noise.nextFloat() * 0.04f - 0.02f
            // Half-second notes with gaps, a bit like speech.
            hiss + if (i / (rate / 2) % 2 == 1) (0.2 * sin(2 * PI * 500 * i / rate)).toFloat() else 0f
        }
        val y = run(x, FxSettings(AudioFx.Denoise, 1f))
        val gap = rate * 4 + 9_600 until rate * 4 + 22_000
        val cut = db(rms(y, gap.first, gap.last) / rms(x, gap.first, gap.last))
        assertTrue("hiss changed by $cut dB", cut < -9)
        val note = level(y, 500.0, rate * 4 + 30_000, rate * 4 + 46_000)
        assertEquals(0.0, db(note / 0.2), 1.5)
    }

    @Test fun studioEvensOutLoudness() {
        fun out(level: Double) = gainAt(AudioFx.Studio, level)
        // Quiet speech comes up, loud speech is held back.
        assertTrue(out(0.03) > out(0.5) + 5)
    }

    private fun gainAt(fx: AudioFx, level: Double): Double {
        val noise = Random(3)
        // Notes with pauses, as steady tones count as noise.
        val x = FloatArray(rate * 4) { i ->
            if (i / (rate / 4) % 2 == 1) (level * sin(2 * PI * 1000 * i / rate)).toFloat() else noise.nextFloat() * 0.0002f
        }
        val from = rate * 13 / 4 + 6_000
        return db(level(run(x, FxSettings(fx, 1f)), 1000.0, from, from + 5_000) / level)
    }

    @Test fun loudInputNeverDistorts() {
        for (fx in AudioFx.entries) run(tone(80.0, level = 0.99), FxSettings(fx, 1f))
    }

    @Test fun switchingPresetsAndMovingTheSliderDoesNotClick() {
        val x = tone(200.0, 4.0)
        val order = AudioFx.entries
        val y = run(x, FxSettings()) { chain, at ->
            val step = at / (rate / 4)
            chain.set(FxSettings(order[step % order.size], 0.3f + 0.7f * (at % rate) / rate))
        }
        // A 200 Hz tone moves slowly, so any click shows up as a big jump from one sample to the next.
        val worst = (1 until y.size).maxBy { abs(y[it] - y[it - 1]) }
        val jump = abs(y[worst] - y[worst - 1])
        assertTrue("jump $jump in ${order[worst / (rate / 4) % order.size]} after ${worst % (rate / 4)} samples", jump < 0.12)
    }

    @Test fun flickingThroughPresetsDoesNotClick() {
        val order = AudioFx.entries
        val y = run(tone(200.0, 2.0), FxSettings()) { chain, at -> chain.set(FxSettings(order[at / 512 % order.size], 1f)) }
        val jump = (1 until y.size).maxOf { abs(y[it] - y[it - 1]) }
        assertTrue("jump $jump", jump < 0.12)
    }

    @Test fun checkedClipKeepsEditsMadeMeanwhile() {
        val quick = Clip(uri = "a", type = ClipType.Video, sourceDurationMs = 10_000, startMs = 2_000, endMs = 10_000, ready = false)
        val found = Clip(uri = "b", type = ClipType.Video, sourceDurationMs = 9_960, endMs = 9_960, hasAudio = true, width = 3840, height = 2160)
        val done = quick.checked(found)
        assertEquals(quick.copy(uri = "b", sourceDurationMs = 9_960, endMs = 9_960, hasAudio = true, width = 3840, height = 2160, ready = true), done)
        assertEquals(5_000, quick.copy(endMs = 5_000).checked(found).endMs)
        val photo = Clip(uri = "p", type = ClipType.Photo, sourceDurationMs = 60_000, endMs = 7_000, ready = false)
        assertEquals(photo.copy(uri = "f", ready = true), photo.checked(photo.copy(uri = "f", endMs = 3_000)))
    }
}
