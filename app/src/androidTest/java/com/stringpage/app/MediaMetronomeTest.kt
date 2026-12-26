@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.collections.List as AlphaList
import alphaTab.midi.AlphaSynthMidiFileHandler
import alphaTab.midi.MasterBarTickLookup
import alphaTab.midi.MidiFile
import alphaTab.model.MasterBar
import org.junit.Assert.*
import kotlin.math.abs
import org.junit.Test

class MediaMetronomeTest {
    @Test fun loopAndCalibrationUseTheSameLeadInTempoBoundariesAndRepeatedPasses() {
        val file = MidiFile()
        AlphaSynthMidiFileHandler(file).apply {
            addTempo(0.0, 120.0)
            addTempo(1440.0, 60.0)
            finishTrack(0.0, 4320.0)
        }
        file.tickShift = 480.0
        val time = PreparedScoreTime(file)
        val stems = MetronomeTimeMap.offset(100.0)
        assertEquals(350.0, time.mediaTimeAt(0.0, stems), 0.001)
        assertEquals(850.0, time.mediaTimeAt(960.0, stems), 0.001)
        assertEquals(1850.0, time.mediaTimeAt(1920.0, stems), 0.001)
        val visits = listOf(ScoreRecording.Visit(0, 0, 0.0, 1920.0), ScoreRecording.Visit(0, 1, 1920.0, 3840.0))
        val points = listOf(ScoreRecording.Point(0, 1, 0.5, 5400.0), ScoreRecording.Point(0, 0, 0.0, 400.0))
        val map = time.recordingMap(visits, points)
        assertEquals(400.0, time.mediaTimeAt(0.0, map), 0.001)
        assertEquals(1400.0, time.mediaTimeAt(960.0, map), 0.001)
        assertEquals(5450.0, time.mediaTimeAt(2880.0, map, 50.0), 0.001)
        assertEquals(3400.0, time.mediaTimeAt(1920.0, map), 0.001)
        assertEquals(1750.0, map.scoreAt(3400.0), 0.001)
    }

    @Test fun recordingClicksLandOnTheirPresentationFrameAndDropTheOldSeekInterval() {
        val map = RecordingMetronomeMap(doubleArrayOf(0.0, 2000.0), doubleArrayOf(250.0, 4250.0))
        val clock = metronome().clock(map)!!
        val scheduler = RecordingClickScheduler(8000)
        val block = FloatArray(80)
        fun cue(epoch: Long, anchorMs: Double = 0.0, rate: Double = 1.0, start: Double? = null, gain: Double = 0.8) =
            RecordingClickCue(clock, epoch, anchorMs, 0L, rate, rate, 0.0, Double.POSITIVE_INFINITY, start) { gain }
        fun at(ms: Double) = (ms * 1_000_000).toLong()
        fun onset() = block.indexOfFirst { it != 0f }

        // The downbeat at 250 ms is 40 frames into a block presented from 245 ms.
        scheduler.render(block, 80, at(235.0), cue(1))
        assertEquals(-1, onset())
        scheduler.render(block, 80, at(245.0), cue(1))
        assertEquals(41, onset())
        assertEquals(0.72f, block.maxOf { abs(it) }, 0.01f)
        // The next block continues the click's tail without retriggering it.
        scheduler.render(block, 80, at(255.0), cue(1))
        assertTrue(block[0] != 0f)
        // A refreshed timestamp a few milliseconds off keeps the windows contiguous: the tail only decays.
        scheduler.render(block, 80, at(265.0), cue(1, anchorMs = 3.0))
        assertTrue(block.maxOf { abs(it) } < 0.2f)

        // A seek starts a new interval. The offbeat at 1250 ms is played at its frame with its accent.
        scheduler.render(block, 80, at(1245.0), cue(2))
        assertEquals(41, onset())
        assertEquals(0.47f, block.maxOf { abs(it) }, 0.01f)
        for (ms in 1255..1295 step 10) scheduler.render(block, 80, at(ms.toDouble()), cue(2))
        assertTrue(block.all { it == 0f })
        // A jump in the clock never plays the beats it skipped.
        scheduler.render(block, 80, at(3000.0), cue(2))
        assertEquals(-1, onset())

        // Starting playback exactly on a beat still plays it, even if the first frame is already late.
        scheduler.render(block, 80, at(255.0), cue(3, start = 250.0))
        assertEquals(1, onset())

        // At half speed the recording reaches 250 ms after 500 ms of output.
        scheduler.render(block, 80, at(485.0), cue(4, rate = 0.5))
        scheduler.render(block, 80, at(495.0), cue(4, rate = 0.5))
        assertEquals(41, onset())

        // Muting clears the tail, and a boost above 100 % still stays within full scale.
        scheduler.render(block, 80, at(505.0), cue(4, rate = 0.5, gain = 0.0))
        assertTrue(block.all { it == 0f })
        scheduler.render(block, 80, at(245.0), cue(5, gain = 2.0))
        assertTrue(block.maxOf { abs(it) } in 0.9f..1f)
    }

    @Test fun stemsMixClicksAtTheExpectedFrameAndMuteWithoutAStaleTail() {
        var gain = 1.0
        val clock = metronome().clock(MetronomeTimeMap.offset(250.0))!!
        val mix = StemMetronome(clock, { gain }, sampleRate = 8000)
        val block = FloatArray(40)
        mix.mix(block, 1992, 20, 1.0)
        assertTrue((0 until 9).all { block[it * 2] == 0f && block[it * 2 + 1] == 0f })
        assertTrue((9 until 20).any { block[it * 2] != 0f })
        assertTrue((9 until 20).all { block[it * 2] == block[it * 2 + 1] })
        gain = 0.0
        val next = FloatArray(40)
        mix.mix(next, 2012, 20, 1.0)
        assertTrue(next.all { it == 0f })
    }

    @Test fun customBpmKeepsItsWallTimeAcrossSlowMediaAndIgnoresTheSyncStretch() {
        val controller = metronome().apply { settings = MetronomeSettings(150, MetronomeRhythm.Eighth) }
        val clock = controller.clock(RecordingMetronomeMap(doubleArrayOf(0.0, 2000.0), doubleArrayOf(250.0, 4250.0)))!!
        val clicks = mutableListOf<Double>()
        for (block in 0..27) {
            clock.render(block * 8.0, (block + 1) * 8.0, 0.5) { time, _, _, _, _ -> clicks.add(time) }
        }
        assertEquals(listOf(0.0, 100.0, 200.0), clicks)
    }

    private fun metronome(): ReaderMetronome {
        val file = MidiFile()
        AlphaSynthMidiFileHandler(file).apply { addTempo(0.0, 120.0); finishTrack(0.0, 3840.0) }
        val bars = AlphaList<MasterBarTickLookup>().apply {
            push(MasterBarTickLookup().apply {
                start = 0.0
                end = 3840.0
                masterBar = MasterBar().apply { timeSignatureNumerator = 4.0; timeSignatureDenominator = 4.0 }
            })
        }
        return ReaderMetronome().apply { prepare(file, bars, PreparedScoreTime(file), synth = false) }
    }
}
