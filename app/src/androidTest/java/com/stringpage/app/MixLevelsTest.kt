package com.stringpage.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class MixLevelsTest {
    @Test fun loudnessMeterMatchesTheBs1770ReferenceTone() {
        // BS.1770: a 0 dBFS 997 Hz sine in one channel measures -3.01 LUFS. At -20 dBFS
        // that is -23.0 LUFS, and the same tone in both channels adds 3 dB.
        for (rate in listOf(44100, 48000)) {
            val left = LoudnessMeter(rate, 2)
            val both = LoudnessMeter(rate, 2)
            for (i in 0 until rate * 10) {
                val value = 0.1 * sin(2 * PI * 997 * i / rate)
                left.add(value); left.add(0.0)
                both.add(value); both.add(value)
            }
            assertEquals(-23.0, left.integrated()!!, 0.1)
            assertEquals(-20.0, both.integrated()!!, 0.1)
        }
        val quiet = LoudnessMeter(44100, 2)
        repeat(44100 * 4) { quiet.add(0.0) }
        assertEquals(null, quiet.integrated())
    }

    @Test fun limiterIsTransparentBelowTheCeilingAndCapsPeaksWithoutLatency() {
        val limiter = BusLimiter(44100)
        val quiet = FloatArray(200) { if (it % 2 == 0) 0.2f else -0.2f }
        limiter.process(quiet, 0, 100, 2f)
        assertTrue(quiet.all { abs(abs(it) - 0.4f) < 1e-6f })
        val loud = FloatArray(200) { 0.8f }
        limiter.process(loud, 0, 100, 3f)
        assertTrue(loud.all { it <= 0.97f + 1e-6f })
        // The first sample is already limited: no look-ahead delay and no overshoot.
        assertEquals(0.97f, loud[0], 1e-5f)
    }

    @Test fun mutingSilencesASourceWithoutLosingItsTrimAndRestoresIt() {
        val before = MixLevels.synthGain
        val recording = MixLevels.recordingGain(-16.0)
        try {
            MixLevels.synthMuted = true
            MixLevels.recordingMuted = true
            assertEquals(0f, MixLevels.synthGain)
            assertEquals(0.0, MixLevels.recordingGain(-16.0), 0.0)
            val block = FloatArray(200) { 0.5f }
            BusLimiter(44100).process(block, 0, 100, MixLevels.synthGain)
            assertTrue(block.all { it == 0f })
        } finally {
            MixLevels.synthMuted = false
            MixLevels.recordingMuted = false
        }
        assertEquals(before, MixLevels.synthGain, 0f)
        assertEquals(recording, MixLevels.recordingGain(-16.0), 0.0)
    }

    @Test fun practiceClickPeaksNearFullScaleOnTheDownbeat() {
        val wave = MetronomeClick.wave(44100, 1.0)
        assertEquals(MetronomeClick.frames(44100, 1.0), wave.size)
        assertEquals(0.9f, wave.maxOf { abs(it) }, 1e-4f)
        assertEquals(1f, MetronomeClick.accent(0))
        assertEquals(0.65f, MetronomeClick.accent(2))
        val voice = ClickVoice(44100)
        val block = FloatArray(128)
        voice.trigger(0.5f)
        voice.mix(block, 0, 64)
        assertTrue(block.any { it != 0f })
        assertTrue((0 until 64).all { block[it * 2] == block[it * 2 + 1] })
    }

    @Test fun clicksAbove100PercentSaturateBelowFullScale() {
        // Up to the 100 % downbeat peak the click is untouched.
        assertEquals(0.5f, MetronomeClick.shape(0.5f))
        assertEquals(-0.9f, MetronomeClick.shape(-0.9f))
        val boosted = listOf(1.0f, 1.2f, 1.6f, 1.8f).map { MetronomeClick.shape(it) }
        assertTrue(boosted.zipWithNext().all { (a, b) -> a < b })
        assertTrue(boosted.all { it <= 1f })
        assertEquals(-boosted.last(), MetronomeClick.shape(-1.8f))
        // At 200 % the click is louder than at 100 % but never goes past full scale.
        fun energy(level: Float): Double {
            val voice = ClickVoice(44100)
            val block = FloatArray(MetronomeClick.frames(44100, 1.0) * 2)
            voice.trigger(level)
            voice.mix(block, 0, block.size / 2)
            assertTrue(block.all { abs(it) <= 1f })
            return block.sumOf { it.toDouble() * it }
        }
        assertTrue(energy(MetronomeClick.MAX_VOLUME.toFloat()) > energy(1f) * 2.5)
    }

    @Test fun recordingGainNormalizesToTheTargetBeforeTheUserTrim() {
        assertEquals(MixLevels.gain(MixLevels.RECORDING_TARGET_LUFS + 6.9 + MixLevels.recordingDb),
            MixLevels.recordingGain(-6.9), 1e-9)
        assertEquals(MixLevels.gain(MixLevels.UNMEASURED_RECORDING_DB + MixLevels.recordingDb), MixLevels.recordingGain(null), 1e-9)
        // Normalization never amplifies more than 12 dB, even for near-silent files.
        assertEquals(MixLevels.gain(12.0 + MixLevels.recordingDb), MixLevels.recordingGain(-60.0), 1e-9)
    }
}
