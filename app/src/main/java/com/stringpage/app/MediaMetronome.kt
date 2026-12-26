package com.stringpage.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicReference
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

/**
 * One published view of the recording clock. MediaPlayer's timestamp is a linear model, so the
 * click thread extrapolates it between the UI thread's refreshes.
 */
internal class RecordingClickCue(
    val clock: AlphaTabMetronomeBridge.Clock,
    /** Changes on every seek, pause or clock replacement, so beats from the old interval are dropped. */
    val epoch: Long,
    val anchorMediaMs: Double,
    val anchorNanos: Long,
    val clockRate: Double,
    val speed: Double,
    val offsetMs: Double,
    val limitMs: Double,
    /** Score media time where playback was started, so a beat exactly there still sounds. */
    val startMs: Double?,
    val gain: () -> Double
)

/**
 * Places clicks sample-accurately in an output stream whose presentation time is known.
 * Both MediaPlayer's and AudioTrack's timestamps refer to the moment a frame leaves the
 * device, so the click lands on the recording regardless of either path's latency.
 */
internal class RecordingClickScheduler(private val sampleRate: Int) {
    private val wave = MetronomeClick.wave(sampleRate, 1.0)
    private val tail = FloatArray(wave.size)
    private var clock: AlphaTabMetronomeBridge.Clock? = null
    private var epoch = Long.MIN_VALUE
    private var previousEnd = Double.NaN

    fun reset() {
        tail.fill(0f)
        previousEnd = Double.NaN
        clock?.mute()
    }

    /** Fills [count] mono frames of [out], the first of which is presented at [presentNanos]. */
    fun render(out: FloatArray, count: Int, presentNanos: Long, cue: RecordingClickCue?) {
        out.fill(0f, 0, count)
        val gain = cue?.gain?.invoke()?.toFloat() ?: 0f
        if (cue == null || gain <= 0f || cue.clockRate <= 0.0 || cue.speed <= 0.0) {
            if (clock != null) reset()
            clock = null
            return
        }
        if (cue.epoch != epoch || cue.clock !== clock) {
            if (clock != null && cue.clock !== clock) clock?.mute()
            clock = cue.clock
            epoch = cue.epoch
            reset()
        }
        for (i in 0 until minOf(count, tail.size)) out[i] = tail[i]
        if (count < tail.size) tail.copyInto(tail, 0, count)
        tail.fill(0f, (tail.size - count).coerceAtLeast(0))
        schedule(out, count, presentNanos, cue, gain)
        // Overlapping clicks are summed first, so a boost saturates their sum once.
        for (i in 0 until count) out[i] = MetronomeClick.shape(out[i])
    }

    private fun schedule(out: FloatArray, count: Int, presentNanos: Long, cue: RecordingClickCue, gain: Float) {
        val recording = cue.anchorMediaMs + (presentNanos - cue.anchorNanos) / 1_000_000.0 * cue.clockRate
        if (recording < cue.offsetMs) { previousEnd = Double.NaN; return }
        val start = recording - cue.offsetMs
        val end = minOf(start + count * 1000.0 / sampleRate * cue.clockRate, cue.limitMs)
        val speed = cue.speed
        val last = previousEnd
        val primed = cue.startMs
        val from = when {
            // Small corrections between timestamp refreshes keep the windows contiguous.
            last.isFinite() && start - last in -20.0 * speed..80.0 * speed -> last
            last.isNaN() && primed != null && start <= primed + 60.0 * speed -> primed - speed
            else -> { cue.clock.mute(); start }
        }
        if (end <= from) return
        cue.clock.render(from, end, speed) { time, _, beat, _, _ ->
            val offset = ((time - start) / cue.clockRate * sampleRate / 1000.0).roundToInt().coerceAtLeast(0)
            val level = gain * MetronomeClick.accent(beat)
            for (i in wave.indices) {
                val dst = offset + i
                if (dst < count) out[dst] += wave[i] * level
                else if (dst - count < tail.size) tail[dst - count] += wave[i] * level
            }
        }
        previousEnd = end
    }
}

/**
 * Streams the recording's practice clicks on a dedicated audio thread. The UI thread only
 * publishes [RecordingClickCue] snapshots, so layout or scrolling cannot delay or drop a beat.
 */
internal class RecordingClickOutput {
    private val cue = AtomicReference<RecordingClickCue?>(null)
    private val lock = Object()
    @Volatile private var running = true
    private val thread = Thread(::loop, "StringPageRecordingClicks").apply { isDaemon = true; start() }

    fun publish(next: RecordingClickCue?) {
        val previous = cue.getAndSet(next)
        if (next != null && previous == null) synchronized(lock) { lock.notifyAll() }
    }

    fun release() {
        running = false
        cue.set(null)
        synchronized(lock) { lock.notifyAll() }
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC).takeIf { it > 0 } ?: 48_000
        val scheduler = RecordingClickScheduler(rate)
        val block = FloatArray(BLOCK_FRAMES)
        val stamp = AudioTimestamp()
        var track: AudioTrack? = null
        var playing = false
        var written = 0L
        var startedNanos = 0L
        try {
            while (running) {
                val current = cue.get()
                if (current == null) {
                    if (playing) {
                        track?.pause(); track?.flush()
                        playing = false
                        scheduler.render(block, 0, 0L, null)
                    }
                    synchronized(lock) { if (running && cue.get() == null) lock.wait(500) }
                    continue
                }
                val output = track ?: createTrack(rate).also { track = it }
                if (output == null) {
                    // Without an output stream there is nothing to schedule. Wait for the next session.
                    synchronized(lock) { if (running) lock.wait(500) }
                    continue
                }
                if (!playing) {
                    written = 0L
                    startedNanos = System.nanoTime()
                    output.play()
                    playing = true
                }
                val present = if (output.getTimestamp(stamp) && stamp.nanoTime >= startedNanos && stamp.framePosition in 0..written) {
                    stamp.nanoTime + (written - stamp.framePosition) * 1_000_000_000L / rate
                } else {
                    // Before the first device timestamp, estimate from the frames still queued.
                    val queued = (written - (output.playbackHeadPosition.toLong() and 0xffffffffL)).coerceAtLeast(0L)
                    System.nanoTime() + queued * 1_000_000_000L / rate
                }
                scheduler.render(block, BLOCK_FRAMES, present, current)
                if (output.write(block, 0, BLOCK_FRAMES, AudioTrack.WRITE_BLOCKING) < 0) {
                    output.release(); track = null; playing = false
                    continue
                }
                written += BLOCK_FRAMES
            }
        } catch (error: Exception) {
            Log.w("StringPageMetronome", "The recording metronome stopped", error)
        } finally {
            track?.let { runCatching { it.pause(); it.flush() }; it.release() }
        }
    }

    private fun createTrack(rate: Int): AudioTrack? = try {
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minimum, BLOCK_FRAMES * 4 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build().takeIf { it.state == AudioTrack.STATE_INITIALIZED }
    } catch (error: Exception) {
        Log.w("StringPageMetronome", "Could not open the recording metronome output", error)
        null
    }

    private companion object { const val BLOCK_FRAMES = 256 }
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
