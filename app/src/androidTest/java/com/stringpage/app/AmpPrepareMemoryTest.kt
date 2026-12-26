@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.Settings
import alphaTab.model.Bar
import alphaTab.model.Beat
import alphaTab.model.Duration
import alphaTab.model.MasterBar
import alphaTab.model.Note
import alphaTab.model.Score
import alphaTab.model.Track
import alphaTab.model.Voice
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Preparing the amp mix parses the sound font for every stem. A score with several guitars must not push the
 * heap far above what the player already holds, or the app runs out of memory while an effect is applied.
 */
@RunWith(AndroidJUnit4::class)
class AmpPrepareMemoryTest {
    @Test fun fiveGuitarsStayWellInsideTheHeap() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "amp-memory-${System.nanoTime()}").apply { mkdir() }
        val settings = Settings()
        val tones = listOf(GuitarTone.Clean, GuitarTone.Overdrive, GuitarTone.Distortion, GuitarTone.Overdrive, GuitarTone.Clean)
        val score = score(settings, tracks = tones.size, bars = 40)
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory() - runtime.freeMemory()
        try {
            val mixer = SynthAmpMix(directory) { SoundFontAsset.read(context.assets.open("sonivox.sf2")) }
            // The sound font stays loaded after the first render, so it belongs to the baseline.
            mixer.prepare(score, settings, tones.take(1), 0, { false }, {}).use { }
            System.gc(); System.runFinalization(); System.gc()
            val baseline = used()
            val peak = AtomicLong(baseline)
            val watching = java.util.concurrent.atomic.AtomicBoolean(true)
            val watcher = Thread { while (watching.get()) { peak.accumulateAndGet(used(), ::maxOf); Thread.sleep(5) } }
            watcher.start()
            try {
                mixer.prepare(score, settings, tones, 0, { false }, {}).use { }
            } finally { watching.set(false); watcher.join() }
            val grown = (peak.get() - baseline) / (1024 * 1024)
            android.util.Log.i("AmpPrepareMemory", "baseline=${baseline / (1024 * 1024)} MB growth=$grown MB")
            assertTrue("peak grew by $grown MB", grown < LIMIT_MB)
        } finally {
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }

    private fun score(settings: Settings, tracks: Int, bars: Int) = Score().apply {
        repeat(bars) { addMasterBar(MasterBar().apply { timeSignatureNumerator = 4.0; timeSignatureDenominator = 4.0 }) }
        repeat(tracks) { index ->
            val track = Track().apply {
                name = "Guitar ${index + 1}"
                ensureStaveCount(1.0)
                playbackInfo.program = 27.0
                playbackInfo.primaryChannel = (index * 2).toDouble()
                playbackInfo.secondaryChannel = (index * 2 + 1).toDouble()
            }
            addTrack(track)
            repeat(bars) {
                val bar = Bar()
                track.staves[0].addBar(bar)
                val voice = Voice()
                bar.addVoice(voice)
                repeat(4) { at ->
                    val beat = Beat().apply { duration = Duration.Quarter }
                    voice.addBeat(beat)
                    beat.addNote(Note().apply { octave = 4.0; tone = (index * 2 + at * 2).toDouble() })
                }
            }
        }
        finish(settings)
    }

    private companion object { const val LIMIT_MB = 120L }
}
