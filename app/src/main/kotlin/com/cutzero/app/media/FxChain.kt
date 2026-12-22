package com.cutzero.app.media

import com.cutzero.app.model.AudioFx
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** What an audio clip should sound like. [amount] is the intensity slider, from 0 to 1. */
data class FxSettings(
    val fx: AudioFx = AudioFx.None,
    val amount: Float = 0f,
    val echoDelayMs: Int = 300,
    val echoDecay: Float = 0.4f,
)

/**
 * The Audio FX sound processing. The live preview and the export both run this same code, so what you
 * hear while editing is what you get in the MP4. Filters use the same formulas as FFmpeg's `bass`,
 * `equalizer`, `treble`, `highpass` and `lowpass`; the matching FFmpeg chain is noted on each effect.
 *
 * Samples are floats from -1 to 1, one array per channel, changed in place. Nothing is allocated
 * while sound is running, so the garbage collector can't cause glitches.
 */
class FxChain(private val rate: Int, private val channels: Int) {
    private var current: Effect? = null
    private var leaving: Effect? = null
    private var settings = FxSettings()
    private var playing = FxSettings()

    /** Samples into the crossfade. Below zero while the new effect is still filling its buffers. */
    private var fade = 0
    private val fadeLength = rate / 50
    private var amount = 0f
    private var oldAmount = 0f
    private val old = Array(channels) { FloatArray(BLOCK) }
    private val limiter = Limiter(rate)

    /** True when sound passes through untouched. */
    val idle get() = current == null && leaving == null

    /** Safe to call at any time while sound is running. Switching presets crossfades for 20 ms. */
    fun set(next: FxSettings) {
        if (next == settings) return
        settings = next
        // In the middle of a crossfade, the newest choice waits the few milliseconds until it is over.
        if (leaving == null || fade <= 0) follow()
    }

    private fun follow() {
        val next = settings
        val same = next.fx == playing.fx && (next.fx != AudioFx.Echo || next.echoDelayMs == playing.echoDelayMs)
        playing = next
        if (same) {
            (current as? Echo)?.decay = next.echoDecay
            return
        }
        if (leaving == null) {
            leaving = current ?: Dry
            oldAmount = amount
        }
        current = create(next)
        fade = -(current?.warmUp ?: 0)
        amount = next.amount
    }

    /** Starts fresh for a new clip, without the previous clip's echo or a crossfade from it. */
    fun restart(next: FxSettings) {
        settings = next
        playing = next
        current = create(next)
        leaving = null
        amount = next.amount
        limiter.reset()
    }

    private fun create(s: FxSettings): Effect? = when (s.fx) {
        AudioFx.None -> null
        AudioFx.Studio -> Studio(rate, channels)
        AudioFx.Echo -> Echo(rate, channels, s.echoDelayMs, s.echoDecay)
        AudioFx.Hall -> Hall(rate, channels)
        AudioFx.Bass -> Equaliser(rate, channels, 0f) { listOf(Biquad.lowShelf(it, 100f, 11f)) }
        AudioFx.Crisp -> Equaliser(rate, channels, 0f) {
            listOf(
                Biquad.highPass(it, 110f), Biquad.peak(it, 300f, 1f, -3f),
                Biquad.peak(it, 3_200f, 0.9f, 5f), Biquad.highShelf(it, 8_000f, 5f),
            )
        }
        AudioFx.Radio -> Equaliser(rate, channels, 2.5f) {
            listOf(
                Biquad.highPass(it, 350f), Biquad.highPass(it, 350f),
                Biquad.lowPass(it, 3_200f), Biquad.lowPass(it, 3_200f),
            )
        }
        AudioFx.Deep -> Pitch(rate, channels, -5f)
        AudioFx.Chipmunk -> Pitch(rate, channels, 7f)
        AudioFx.Denoise -> Denoise(rate, channels, 4f, 0.08f)
    }

    fun process(x: Array<FloatArray>, frames: Int) {
        val now = current
        val before = leaving
        if (now == null && before == null) return
        // Slider moves glide over about 20 ms instead of clicking.
        amount += (playing.amount - amount) * (1 - exp(-frames / (rate * 0.02f)))
        if (before != null) {
            for (c in 0 until channels) x[c].copyInto(old[c], 0, 0, frames)
            before.process(old, frames, oldAmount)
        }
        now?.process(x, frames, amount)
        if (before != null) {
            for (i in 0 until frames) {
                val a = ((fade + i) / fadeLength.toFloat()).coerceIn(0f, 1f)
                for (c in 0 until channels) x[c][i] = old[c][i] * (1 - a) + x[c][i] * a
            }
            fade += frames
            if (fade >= fadeLength) {
                leaving = null
                if (playing != settings) follow()
            }
        }
        limiter.process(x, channels, frames)
    }

    companion object {
        /** Most frames [process] takes at once. */
        const val BLOCK = 128
    }
}

private interface Effect {
    /** Samples it needs before its output is complete. */
    val warmUp get() = 0

    fun process(x: Array<FloatArray>, frames: Int, amount: Float)
}

private object Dry : Effect {
    override fun process(x: Array<FloatArray>, frames: Int, amount: Float) = Unit
}

/** Two-pole filter, from the Audio EQ Cookbook. */
internal class Biquad private constructor(
    private val b0: Double, private val b1: Double, private val b2: Double,
    private val a1: Double, private val a2: Double,
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun next(x: Float): Float {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y.toFloat()
    }

    companion object {
        private fun of(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
            Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)

        private fun angle(rate: Int, hz: Float) = 2 * PI * min(hz, rate * 0.45f) / rate

        fun highPass(rate: Int, hz: Float): Biquad {
            val w = angle(rate, hz)
            val a = sin(w) / (2 * 0.707)
            val c = cos(w)
            return of((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a)
        }

        fun lowPass(rate: Int, hz: Float): Biquad {
            val w = angle(rate, hz)
            val a = sin(w) / (2 * 0.707)
            val c = cos(w)
            return of((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a)
        }

        fun peak(rate: Int, hz: Float, q: Float, db: Float): Biquad {
            val w = angle(rate, hz)
            val a = sin(w) / (2 * q)
            val c = cos(w)
            val g = 10.0.pow(db / 40.0)
            return of(1 + a * g, -2 * c, 1 - a * g, 1 + a / g, -2 * c, 1 - a / g)
        }

        fun lowShelf(rate: Int, hz: Float, db: Float) = shelf(rate, hz, db, 1)

        fun highShelf(rate: Int, hz: Float, db: Float) = shelf(rate, hz, db, -1)

        /** The high shelf is the low shelf with the sign of every cosine flipped. */
        private fun shelf(rate: Int, hz: Float, db: Float, side: Int): Biquad {
            val w = angle(rate, hz)
            val c = cos(w) * side
            val g = 10.0.pow(db / 40.0)
            val s = 2 * sqrt(g) * sin(w) / (2 * 0.707)
            return of(
                g * ((g + 1) - (g - 1) * c + s), side * 2 * g * ((g - 1) - (g + 1) * c), g * ((g + 1) - (g - 1) * c - s),
                (g + 1) + (g - 1) * c + s, side * -2 * ((g - 1) + (g + 1) * c), (g + 1) + (g - 1) * c - s,
            )
        }
    }
}

/**
 * Bass: `bass=g=11:f=100`.
 * Crisp: `highpass=f=110,equalizer=f=300:g=-3,equalizer=f=3200:g=5,treble=g=5:f=8000`.
 * Radio: `highpass=f=350,lowpass=f=3200` twice, then tanh saturation (`asoftclip=type=tanh`).
 */
private class Equaliser(rate: Int, channels: Int, private val drive: Float, filters: (Int) -> List<Biquad>) : Effect {
    private val chain = Array(channels) { filters(rate).toTypedArray() }

    override fun process(x: Array<FloatArray>, frames: Int, amount: Float) {
        for (c in chain.indices) {
            val y = x[c]
            for (i in 0 until frames) {
                var wet = y[i]
                for (f in chain[c]) wet = f.next(wet)
                if (drive > 0) wet = tanh(wet * drive) / 1.6f
                y[i] += (wet - y[i]) * amount
            }
        }
    }
}

/** `aecho=1:1:<delay>:<decay>`, where each repeat feeds the next one. */
private class Echo(rate: Int, channels: Int, delayMs: Int, var decay: Float) : Effect {
    private val line = Array(channels) { FloatArray(max(1, (rate * delayMs / 1000L).toInt())) }
    private var at = 0

    override fun process(x: Array<FloatArray>, frames: Int, amount: Float) {
        var p = at
        for (i in 0 until frames) {
            for (c in line.indices) {
                val repeat = line[c][p]
                line[c][p] = (x[c][i] + repeat) * decay
                x[c][i] += repeat * amount * 1.3f
            }
            if (++p == line[0].size) p = 0
        }
        at = p
    }
}

/** A Freeverb-style hall. FFmpeg's nearest match is a dense `aecho`, which sounds much rougher. */
private class Hall(rate: Int, private val channels: Int) : Effect {
    private class Comb(size: Int) {
        private val line = FloatArray(size)
        private var at = 0
        private var low = 0f
        fun next(x: Float): Float {
            val y = line[at]
            low = y * 0.75f + low * 0.25f
            line[at] = x + low * 0.86f
            if (++at == line.size) at = 0
            return y
        }
    }

    private class AllPass(size: Int) {
        private val line = FloatArray(size)
        private var at = 0
        fun next(x: Float): Float {
            val held = line[at]
            line[at] = x + held * 0.5f
            if (++at == line.size) at = 0
            return held - x
        }
    }

    // Slightly different lengths per channel make the room sound wide.
    private fun size(samples: Int, channel: Int, rate: Int) = ((samples + channel * 23L) * rate / 44_100).toInt()
    private val combs = Array(channels) { c -> COMBS.map { Comb(size(it, c, rate)) }.toTypedArray() }
    private val passes = Array(channels) { c -> PASSES.map { AllPass(size(it, c, rate)) }.toTypedArray() }
    private val before = FloatArray(rate / 50)
    private var at = 0

    override fun process(x: Array<FloatArray>, frames: Int, amount: Float) {
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) sum += x[c][i]
            val feed = before[at] * 0.03f
            before[at] = sum / channels
            if (++at == before.size) at = 0
            for (c in 0 until channels) {
                var wet = 0f
                for (comb in combs[c]) wet += comb.next(feed)
                for (pass in passes[c]) wet = pass.next(wet)
                x[c][i] = x[c][i] * (1 - 0.35f * amount) + wet * amount * 1.6f
            }
        }
    }

    private companion object {
        val COMBS = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        val PASSES = intArrayOf(556, 441, 341, 225)
    }
}

/**
 * Raises or lowers the voice without changing how long it is, like `asetrate` plus `atempo`. It reads
 * the sound back faster or slower, and hops back into step at points where the wave repeats itself,
 * so the joins can't be heard. [semitones] is the shift at full intensity.
 */
private class Pitch(rate: Int, private val channels: Int, private val semitones: Float) : Effect {
    private val line = Array(channels) { FloatArray(SIZE) }
    private val mono = FloatArray(SIZE)
    private var write = 0
    private val span = rate / 100 // 10 ms, for matching and for the crossfade
    private val shortest = span * 3 / 2
    private val near = rate / 300 // The lowest voice repeats every 14 ms and the highest every 3 ms.
    private val far = rate / 45
    private var delay = shortest.toFloat()
    private var oldDelay = 0f
    private var fade = 0
    override val warmUp = shortest + far + near

    override fun process(x: Array<FloatArray>, frames: Int, amount: Float) {
        val step = 2f.pow(semitones * amount / 12) - 1
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                line[c][write] = x[c][i]
                sum += x[c][i]
            }
            mono[write] = sum
            for (c in 0 until channels) {
                var y = read(line[c], delay)
                if (fade > 0) {
                    val a = fade / span.toFloat()
                    y = y * (1 - a) + read(line[c], oldDelay) * a
                }
                x[c][i] = y
            }
            if (fade > 0) {
                fade--
                oldDelay = (oldDelay - step).coerceAtLeast(0f)
            }
            delay -= step
            if (fade == 0) {
                if (delay < shortest) hop(1) else if (delay > shortest + far + near) hop(-1)
            }
            write = (write + 1) and MASK
        }
    }

    private fun read(from: FloatArray, delay: Float): Float {
        val whole = floor(delay).toInt()
        val part = delay - whole
        val at = write - whole
        return from[at and MASK] * (1 - part) + from[(at - 1) and MASK] * part
    }

    /** Jumps to the nearby spot whose wave looks most like the current one. */
    private fun hop(direction: Int) {
        val here = write - delay.roundToInt()
        var best = near
        var bestScore = Float.NEGATIVE_INFINITY
        var j = near
        while (j <= far) {
            val there = here - j * direction
            var product = 0f
            var energy = 1e-6f
            var k = 0
            while (k < span) {
                val b = mono[(there + k) and MASK]
                product += mono[(here + k) and MASK] * b
                energy += b * b
                k += 3
            }
            val score = product / sqrt(energy)
            if (score > bestScore) {
                bestScore = score
                best = j
            }
            j++
        }
        oldDelay = delay
        delay += best * direction
        fade = span
    }

    private companion object {
        const val SIZE = 16_384
        const val MASK = SIZE - 1
    }
}

/**
 * Removes steady noise such as hiss, fans and hum: `highpass=f=80,afftdn`. Each narrow band is turned
 * down whenever it is close to the quietest it has been over the last few seconds.
 */
private class Denoise(
    private val rate: Int, private val channels: Int, private val strength: Float, private val floor: Float,
) : Effect {
    private class Channel(rate: Int) {
        val cut = Biquad.highPass(rate, 80f)
        val input = FloatArray(N)
        val output = FloatArray(N)
        val delayed = FloatArray(N)
        val power = FloatArray(BINS)
        val quiet = FloatArray(BINS)
        val quietBefore = FloatArray(BINS)
        val gain = FloatArray(BINS) { 1f }
        val target = FloatArray(BINS)
    }

    private val state = Array(channels) { Channel(rate) }
    private val fft = Fft(N)
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val window = FloatArray(N) { sqrt(0.5f - 0.5f * cos(2 * PI * it / N).toFloat()) }
    private val turn = (rate * 1.5f / HOP).toInt()
    override val warmUp = N * 2
    private var filled = 0
    private var at = 0
    private var hops = 0

    override fun process(x: Array<FloatArray>, frames: Int, amount: Float) {
        for (i in 0 until frames) {
            for (c in 0 until channels) {
                val s = state[c]
                val dry = s.delayed[at]
                s.delayed[at] = x[c][i]
                s.input[N - HOP + filled] = s.cut.next(x[c][i])
                x[c][i] = dry + (s.output[filled] - dry) * amount
            }
            at = (at + 1) and (N - 1)
            if (++filled == HOP) {
                for (s in state) transform(s)
                hops++
                filled = 0
            }
        }
    }

    private fun transform(s: Channel) {
        for (i in 0 until N) {
            re[i] = s.input[i] * window[i]
            im[i] = 0f
        }
        fft.run(re, im)
        val learning = hops == 0
        val newTurn = hops % turn == 0
        for (b in 0 until BINS) {
            val p = re[b] * re[b] + im[b] * im[b] + 1e-9f
            s.power[b] = if (learning) p else s.power[b] * 0.8f + p * 0.2f
            if (newTurn) {
                s.quietBefore[b] = if (learning) s.power[b] else s.quiet[b]
                s.quiet[b] = s.power[b]
            }
            s.quiet[b] = min(s.quiet[b], s.power[b])
            val noise = min(s.quiet[b], s.quietBefore[b])
            s.target[b] = max(floor, 1 - strength * noise / s.power[b])
        }
        for (b in 0 until BINS) {
            // Neighbouring bands move together, which avoids the "underwater" sound.
            val t = (s.target[max(0, b - 1)] + s.target[b] * 2 + s.target[min(BINS - 1, b + 1)]) / 4
            s.gain[b] += (t - s.gain[b]) * if (t > s.gain[b]) 0.7f else 0.25f
            re[b] *= s.gain[b]
            im[b] *= s.gain[b]
            if (b in 1 until N / 2) {
                re[N - b] = re[b]
                im[N - b] = -im[b]
            }
        }
        // Running the transform on the conjugate gives the inverse.
        for (i in 0 until N) im[i] = -im[i]
        fft.run(re, im)
        s.output.copyInto(s.output, 0, HOP, N)
        s.output.fill(0f, N - HOP, N)
        for (i in 0 until N) s.output[i] += re[i] * window[i] * (0.5f / N)
        s.input.copyInto(s.input, 0, HOP, N)
    }

    private companion object {
        const val N = 1024
        const val HOP = 256
        const val BINS = N / 2 + 1
    }
}

/** In-place radix-2 FFT with its tables worked out once. */
internal class Fft(private val n: Int) {
    private val cosines = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sines = FloatArray(n / 2) { -sin(2 * PI * it / n).toFloat() }
    private val bits = Integer.numberOfTrailingZeros(n)

    fun run(re: FloatArray, im: FloatArray) {
        for (i in 0 until n) {
            val j = Integer.reverse(i) ushr (32 - bits)
            if (j > i) {
                val r = re[i]; re[i] = re[j]; re[j] = r
                val m = im[i]; im[i] = im[j]; im[j] = m
            }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val stride = n / size
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val a = start + k
                    val b = a + half
                    val wr = cosines[k * stride]
                    val wi = sines[k * stride]
                    val r = re[b] * wr - im[b] * wi
                    val m = re[b] * wi + im[b] * wr
                    re[b] = re[a] - r
                    im[b] = im[a] - m
                    re[a] += r
                    im[a] += m
                }
                start += size
            }
            size *= 2
        }
    }
}

/**
 * Vocals: gentle noise reduction, warmth, presence and air, then light compression. FFmpeg equivalent:
 * `afftdn,highpass=f=80,equalizer=f=220:g=2,equalizer=f=3200:g=2.5,treble=g=2:f=9000,`
 * `acompressor=threshold=-22dB:ratio=3:attack=8:release=160:makeup=5dB`.
 */
private class Studio(rate: Int, private val channels: Int) : Effect {
    private val clean = Denoise(rate, channels, 2.5f, 0.3f)
    override val warmUp = clean.warmUp
    private val tone = Array(channels) {
        arrayOf(
            Biquad.peak(rate, 220f, 1f, 2f), Biquad.peak(rate, 3_200f, 1f, 2.5f), Biquad.highShelf(rate, 9_000f, 2f),
        )
    }
    private val attack = 1 - exp(-1f / (rate * 0.008f))
    private val release = 1 - exp(-1f / (rate * 0.16f))
    private var level = 0f
    private var gain = 1f

    override fun process(x: Array<FloatArray>, frames: Int, amount: Float) {
        // The noise reduction scales with the slider itself, and keeps wet and dry in step.
        clean.process(x, frames, amount)
        for (i in 0 until frames) {
            var peak = 0f
            for (c in 0 until channels) peak = max(peak, abs(x[c][i]))
            level += (peak - level) * if (peak > level) attack else release
            if (i % 16 == 0) {
                val over = 20 * log10(level + 1e-6f) + 22
                gain = 10f.pow((5 - max(0f, over) * (1 - 1 / 3f)) / 20)
            }
            for (c in 0 until channels) {
                var wet = x[c][i]
                for (f in tone[c]) wet = f.next(wet)
                x[c][i] += (wet * gain - x[c][i]) * amount
            }
        }
    }
}

/** Keeps boosted sound from distorting: `alimiter=limit=0.95`. Quieter sound is not changed at all. */
private class Limiter(rate: Int) {
    private val release = exp(-1f / (rate * 0.08f))
    private var held = 0f

    fun reset() {
        held = 0f
    }

    fun process(x: Array<FloatArray>, channels: Int, frames: Int) {
        for (i in 0 until frames) {
            var peak = 0f
            for (c in 0 until channels) peak = max(peak, abs(x[c][i]))
            held = max(peak, held * release)
            if (held > CEILING) {
                val g = CEILING / held
                for (c in 0 until channels) x[c][i] *= g
            }
        }
    }

    private companion object {
        const val CEILING = 0.95f
    }
}
