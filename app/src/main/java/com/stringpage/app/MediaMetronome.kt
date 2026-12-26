package com.stringpage.app

import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

/** Mixes clicks on the same PCM frame clock as the amp and factory stems. */
internal class StemMetronome(
    private val clock: AlphaTabMetronomeBridge.Clock,
    private val volume: () -> Double,
    private val sampleRate: Int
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

        val start = frame * 1000.0 / sampleRate
        clock.render(start, (frame + count) * 1000.0 / sampleRate, rate) { time, _, beat, _, _ ->
            val offset = ((time - start) * sampleRate / 1000.0).roundToInt().coerceAtLeast(0)
            val level = gain * MetronomeClick.accent(beat)
            for (i in wave.indices) {
                val dst = offset + i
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

/** Triggers one short sample from the decoder clock of an embedded recording. */
internal class RecordingMetronome(
    private val clock: AlphaTabMetronomeBridge.Clock,
    private val volume: () -> Double,
    private val play: (Float) -> Unit
) {
    private var previous: Double? = null

    fun reset() { previous = null; clock.mute() }

    fun prime(position: Double, rate: Double) {
        if (previous == null) previous = position - rate
    }

    fun update(position: Double, rate: Double) {
        val gain = volume().toFloat()
        if (gain <= 0f) { reset(); return }
        val last = previous
        if (last != null && position <= last && last - position <= 20 * rate) return
        // After a seek or delayed callback, discard beats from the old playback interval.
        val start = if (last == null || position < last || position - last > 80 * rate) {
            clock.mute()
            position - 1.0 * rate
        } else last
        var hit: Float? = null
        clock.render(start, position, rate) { _, _, beat, _, _ -> hit = gain * MetronomeClick.accent(beat) }
        previous = position
        hit?.let(play)
    }
}

/**
 * SoundPool cannot play above unit volume. Volumes past 100 % use pre-rendered,
 * soft-saturated copies of the click in 10 % steps, each played slightly below 1.0.
 */
internal class RecordingClickSound(private val cacheDir: File) {
    private var pool: SoundPool? = null
    private var base = 0
    private val boosted = HashMap<Int, Int>()
    private val loaded = HashSet<Int>()
    private var stream = 0

    fun prepare(): Boolean {
        if (pool != null) return true
        return try {
            val output = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).build()
            pool = output
            output.setOnLoadCompleteListener { owner, id, status ->
                if (pool !== owner) return@setOnLoadCompleteListener
                if (status == 0) loaded += id else if (id == base) release()
            }
            base = load(output, 1.0)
            for (step in 11..BOOST_STEPS) boosted[step] = load(output, step / 10.0)
            true
        } catch (error: Exception) {
            release()
            Log.w("StringPageMetronome", "Could not prepare the recording metronome", error)
            false
        }
    }

    private fun load(output: SoundPool, boost: Double): Int {
        val file = File.createTempFile("practice-click-", ".wav", cacheDir)
        try {
            file.writeBytes(waveFile(boost))
            return output.load(file.absolutePath, 1).also { check(it != 0) { "SoundPool did not load the metronome sample" } }
        } finally { file.delete() }
    }

    private fun waveFile(boost: Double): ByteArray {
        val rate = 44_100
        val pcm = MetronomeClick.wave(rate, 1.0)
        val bytes = ByteBuffer.allocate(44 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(bytes.capacity() - 8).put("WAVEfmt ".toByteArray())
        bytes.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        bytes.put("data".toByteArray()).putInt(pcm.size * 2)
        for (value in pcm) bytes.putShort((MetronomeClick.shape((value * boost).toFloat()) * 32767).roundToInt().toShort())
        return bytes.array()
    }

    fun play(volume: Float) {
        val output = pool ?: return
        if (base !in loaded) return
        var sample = base
        var level = volume.coerceAtMost(1f)
        if (volume > 1f) {
            val step = ceil(volume * 10f - 1e-4f).toInt().coerceIn(11, BOOST_STEPS)
            boosted[step]?.takeIf { it in loaded }?.let {
                sample = it
                level = (volume * 10f / step).coerceAtMost(1f)
            }
        }
        stream = output.play(sample, level, level, 1, 0, 1f)
    }

    fun stop() { if (stream != 0) pool?.stop(stream); stream = 0 }

    fun release() {
        stop()
        pool?.release()
        pool = null
        base = 0
        boosted.clear()
        loaded.clear()
    }

    private companion object { val BOOST_STEPS = (MetronomeClick.MAX_VOLUME * 10).roundToInt() }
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
