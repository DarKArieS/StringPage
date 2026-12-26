package com.stringpage.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

/** Mixes clicks on the same PCM frame clock as the amp and factory stems. */
internal class StemMetronome(
    private val clock: AlphaTabMetronomeBridge.Clock,
    private val volume: () -> Double,
    private val sampleRate: Int,
    /** The media position of the clock's zero: an embedded recording may start before the score. */
    private val offsetMs: () -> Double = { 0.0 },
    private val endMs: () -> Double = { Double.POSITIVE_INFINITY }
) {
    private var tail = FloatArray(MetronomeClick.frames(sampleRate, 1.0))
    private var speed = 0.0
    private var wave = FloatArray(0)

    fun reset() { clock.mute(); tail.fill(0f) }

    fun mix(samples: FloatArray, frame: Long, count: Int, rate: Double) {
        val gain = volume().toFloat()
        if (gain <= 0f) { reset(); return }
        if (rate != speed) {
            speed = rate
            wave = MetronomeClick.wave(sampleRate, rate)
            // Faster media stretches the click over more source frames than one block can hold.
            if (wave.size > tail.size) tail = tail.copyOf(wave.size)
        }
        for (i in 0 until minOf(count, tail.size)) mixFrame(samples, i, tail[i])
        if (count < tail.size) tail.copyInto(tail, 0, count)
        tail.fill(0f, (tail.size - count).coerceAtLeast(0))

        val offset = offsetMs()
        val start = frame * 1000.0 / sampleRate - offset
        val from = start.coerceAtLeast(0.0)
        val end = minOf((frame + count) * 1000.0 / sampleRate - offset, endMs())
        if (end <= from) return
        clock.render(from, end, rate) { time, _, beat, _, _ ->
            val at = ((time - start) * sampleRate / 1000.0).roundToInt().coerceAtLeast(0)
            val level = gain * MetronomeClick.accent(beat)
            for (i in wave.indices) {
                val dst = at + i
                val sample = MetronomeClick.shape(wave[i] * level)
                if (dst < count) mixFrame(samples, dst, sample)
                else if (dst - count < tail.size) tail[dst - count] += sample
            }
        }
    }

    private fun mixFrame(samples: FloatArray, frame: Int, sample: Float) {
        val i = frame * 2
        samples[i] = (samples[i] + sample).coerceIn(-1f, 1f)
        samples[i + 1] = (samples[i + 1] + sample).coerceIn(-1f, 1f)
    }
}

/**
 * The one practice click shared by the recording, prepared-stem and synthesizer paths.
 * At volume 1.0 the downbeat peaks at -0.9 dBFS. That sits clearly above music
 * that is loudness-aligned to [MixLevels.RECORDING_TARGET_LUFS].
 */
internal object MetronomeClick {
    private const val PEAK = 0.9
    private const val SECONDS = 0.035
    /** The practice volume range is 0–200 %. */
    const val MAX_VOLUME = 2.0

    fun accent(beat: Int) = if (beat == 0) 1f else 0.65f

    /**
     * Linear up to the 100 % downbeat peak. Above it, the click saturates softly toward
     * full scale. A boosted click grows louder through its decaying body instead of clipping.
     */
    fun shape(value: Float): Float {
        val knee = PEAK.toFloat()
        val magnitude = abs(value)
        if (magnitude <= knee) return value
        return sign(value) * (knee + (1f - knee) * tanh((magnitude - knee) / (1f - knee)))
    }

    fun frames(sampleRate: Int, speed: Double) = (sampleRate * SECONDS * speed).roundToInt().coerceAtLeast(2)

    fun wave(sampleRate: Int, speed: Double): FloatArray {
        val size = frames(sampleRate, speed)
        val raw = DoubleArray(size) { i ->
            val progress = i.toDouble() / (size - 1)
            // Stems play through a pitch-preserving time stretch, so the source keeps its pitch.
            val time = i.toDouble() / sampleRate
            (sin(2 * PI * 1650 * time) + 0.35 * sin(2 * PI * 3300 * time)) * exp(-7.0 * progress) * (1.0 - progress)
        }
        val scale = PEAK / raw.maxOf { abs(it) }
        return FloatArray(size) { (raw[it] * scale).toFloat() }
    }
}
