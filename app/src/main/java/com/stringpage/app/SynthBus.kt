package com.stringpage.app

import kotlin.math.abs
import kotlin.math.exp

/**
 * Peak limiter for interleaved stereo. It has no look-ahead, so it adds no latency
 * between the audio and the score cursor. Attack is instant: the output never exceeds
 * [ceiling], at the cost of a little transient distortion on hard overs.
 */
internal class BusLimiter(sampleRate: Int, private val ceiling: Float = 0.97f) {
    private val release = (1.0 - exp(-1.0 / (0.12 * sampleRate))).toFloat()
    private var envelope = 1f

    fun reset() { envelope = 1f }

    fun process(samples: FloatArray, offset: Int, frames: Int, gain: Float) {
        var i = offset
        val end = offset + frames * 2
        while (i < end) {
            val left = samples[i] * gain
            val right = samples[i + 1] * gain
            val peak = maxOf(abs(left), abs(right))
            val needed = if (peak > ceiling) ceiling / peak else 1f
            envelope = if (needed < envelope) needed else envelope + (needed - envelope) * release
            samples[i] = left * envelope
            samples[i + 1] = right * envelope
            i += 2
        }
    }
}

/** Plays [MetronomeClick] on top of an already limited bus, so the click never ducks the music. Levels above 1 saturate softly. */
internal class ClickVoice(sampleRate: Int) {
    private val wave = MetronomeClick.wave(sampleRate, 1.0)
    private var position = -1
    private var level = 0f

    fun trigger(level: Float) {
        this.level = level
        position = if (level > 0f) 0 else -1
    }

    fun reset() { position = -1 }

    fun mix(samples: FloatArray, offset: Int, frames: Int) {
        if (position < 0) return
        val count = minOf(frames, wave.size - position)
        for (frame in 0 until count) {
            val value = MetronomeClick.shape(wave[position + frame] * level)
            val i = offset + frame * 2
            samples[i] = (samples[i] + value).coerceIn(-1f, 1f)
            samples[i + 1] = (samples[i + 1] + value).coerceIn(-1f, 1f)
        }
        position += count
        if (position >= wave.size) position = -1
    }
}

/**
 * Bus processing for alphaTab's live synthesizer, called from [AlphaTabSynthBus] on its
 * audio worker. Exporters and stem renders never pass through here, so files and amp
 * inputs keep the raw synthesizer level.
 */
internal object LiveSynthBus {
    private var sampleRate = 0
    private var limiter: BusLimiter? = null
    private var click: ClickVoice? = null

    fun prepare(rate: Int) {
        if (rate == sampleRate) return
        sampleRate = rate
        limiter = BusLimiter(rate)
        click = ClickVoice(rate)
    }

    fun reset() {
        limiter?.reset()
        click?.reset()
    }

    fun click(gain: Double, beat: Int) {
        click?.trigger((gain * MetronomeClick.accent(beat)).toFloat())
    }

    fun process(samples: FloatArray, offset: Int, frames: Int) {
        limiter?.process(samples, offset, frames, MixLevels.synthGain)
        click?.mix(samples, offset, frames)
    }
}
