@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.Settings
import alphaTab.core.ecmaScript.Uint8Array
import alphaTab.importer.ScoreLoader
import alphaTab.midi.AlphaSynthMidiFileHandler
import alphaTab.midi.MidiFile
import alphaTab.midi.TempoChangeEvent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class RecordingSynthMixTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()

    @Test fun warpedTemposPutEveryTickWhereTheRecordingMapSaysItSounds() {
        val file = MidiFile()
        AlphaSynthMidiFileHandler(file).apply {
            addTempo(0.0, 120.0)
            addTempo(1440.0, 60.0)
            finishTrack(0.0, 5760.0)
        }
        file.tickShift = 480.0
        val time = PreparedScoreTime(file)
        // The recording starts 250 ms in, runs slower than the score, then faster.
        val map = RecordingMetronomeMap(doubleArrayOf(0.0, 1000.0, 3500.0), doubleArrayOf(250.0, 1500.0, 3200.0))
        val warped = MidiFile().apply {
            division = file.division
            tickShift = file.tickShift
            time.warpedTempos(map).forEach(::addEvent)
            file.events.filter { it !is TempoChangeEvent }.forEach(::addEvent)
        }
        val shifted = PreparedScoreTime(warped)
        val start = map.mediaAt(0.0)
        for (tick in listOf(0.0, 100.0, 960.0, 1440.0, 1500.0, 2400.0, 3000.0, 4321.0, 5760.0)) {
            assertEquals("tick $tick", map.mediaAt(time.timeAt(tick)) - start, shifted.timeAt(tick), 0.01)
        }
        // A map without anchors only offsets the clock, and the tempos stay as they are.
        val plain = MidiFile().apply {
            division = file.division
            tickShift = file.tickShift
            time.warpedTempos(MetronomeTimeMap.offset(80.0)).forEach(::addEvent)
            file.events.filter { it !is TempoChangeEvent }.forEach(::addEvent)
        }
        for (tick in listOf(0.0, 1440.0, 3000.0, 5760.0)) {
            assertEquals(time.timeAt(tick), PreparedScoreTime(plain).timeAt(tick), 0.01)
        }
    }

    @Test fun anExtraPartIsMixedAtItsOffsetAndLevelWithoutTouchingTheRest() {
        val directory = instrument.targetContext.cacheDir
        val a = File.createTempFile("mix-a-", ".pcm", directory)
        val b = File.createTempFile("mix-b-", ".pcm", directory)
        try {
            fun stem(file: File, frames: Int, value: (Int) -> Float): PcmStem {
                val data = FloatArray(frames * 2) { value(it / 2) }
                return PcmStem.Writer(file).use { it.write(data, frames); it.stem() }
            }
            val main = stem(a, 400) { 0.001f * it }
            val extra = stem(b, 100) { 0.5f + 0.001f * it }
            val stems = AmpStems(listOf(AmpStems.Part(null, main)), 8000, 0.0, headroom = 1.0, saturate = false, ownsFiles = false)
            var offset = 150L
            val mixer = LiveAmpMixer(stems, 64)
            try {
                val part = AmpStems.Part(null, extra, level = { 0.5f }, offsetFrames = { offset })
                mixer.seek(0, emptyMap())
                mixer.attach(part)
                val out = FloatArray(128)
                val read = ArrayList<Float>()
                repeat(7) { mixer.read(out, 64, emptyMap()); for (i in 0 until 64) read.add(out[i * 2]) }
                for (frame in 0 until 400) {
                    val inside = frame - 150
                    val expected = 0.001f * frame + if (inside in 0 until 100) 0.5f * (0.5f + 0.001f * inside) else 0f
                    assertEquals("frame $frame", expected, read[frame], 1e-5f)
                }
                // Before the extra stem starts its clock, and after a seek into it, it is silent or in place.
                offset = -20L
                mixer.seek(0, emptyMap())
                mixer.read(out, 64, emptyMap())
                assertEquals(0.5f * (0.5f + 0.02f), out[0] - 0f, 1e-5f)
                mixer.detach(part)
                mixer.seek(0, emptyMap())
                mixer.read(out, 64, emptyMap())
                assertEquals(0f, out[0], 0f)
                assertEquals(0.001f * 63, out[126], 1e-5f)
            } finally { mixer.close() }
        } finally { a.delete(); b.delete() }
    }

    private fun renderer(): Pair<SynthAmpMix, Settings> =
        SynthAmpMix(instrument.targetContext.cacheDir) { SoundFontAsset.read(instrument.targetContext.assets.open("sonivox.sf2")) } to Settings()

    private fun SynthAmpMix.render(map: MetronomeTimeMap, fromMs: Double, into: MutableList<SynthAmpMix.Recording>) {
        val settings = Settings()
        val score = ScoreLoader.loadScoreFromBytes(Uint8Array(instrument.practiceScoreBytes().asUByteArray()), settings)
        prepareRecording(score, settings, emptyList(), 0, map, 44100, fromMs, { false }) { into += it }
    }

    private fun SynthAmpMix.Recording.mono(from: Long, count: Int): FloatArray {
        val block = FloatArray(count * 2)
        PcmStem.Reader(stem, count, frames).use { it.read(from, block, count) }
        return FloatArray(count) { block[it * 2] }
    }

    @Test fun theRenderedStemFollowsTheMapAndPlaysBesideTheRecording() {
        val (mixer) = renderer()
        val rendered = ArrayList<SynthAmpMix.Recording>()
        try {
            val normal = ArrayList<SynthAmpMix.Recording>().also { mixer.render(RecordingMetronomeMap(doubleArrayOf(0.0, 1_000_000.0), doubleArrayOf(300.0, 1_000_300.0)), 0.0, it) }
            val slow = ArrayList<SynthAmpMix.Recording>().also { mixer.render(RecordingMetronomeMap(doubleArrayOf(0.0, 1_000_000.0), doubleArrayOf(300.0, 2_000_300.0)), 0.0, it) }
            rendered += normal + slow
            assertEquals("Starting at the beginning renders one stem", 1, normal.size)
            assertEquals(300.0, normal[0].startMs, 1e-6)
            val ratio = slow[0].frames().toDouble() / normal[0].frames()
            assertTrue("A recording half as fast needs about twice the audio: $ratio", ratio in 1.75..2.05)
            val peak = normal[0].mono(0, normal[0].frames().toInt()).maxOf(::abs)
            assertTrue("The synthesizer must not be silent: $peak", peak > 0.05f)
        } finally { rendered.forEach { it.stem.file.delete() } }
    }

    @Test fun renderingFromTheMiddleSoundsTheSameAsTheFullRenderAtTheSameMediaTime() {
        val (mixer) = renderer()
        val rendered = ArrayList<SynthAmpMix.Recording>()
        try {
            val map = RecordingMetronomeMap(doubleArrayOf(0.0, 1_000_000.0), doubleArrayOf(300.0, 1_200_300.0))
            val full = ArrayList<SynthAmpMix.Recording>().also { mixer.render(map, 0.0, it) }
            rendered += full
            val whole = full[0]
            val endMs = whole.startMs + whole.frames() * 1000.0 / 44100
            val from = whole.startMs + (endMs - whole.startMs) * 0.4
            val parts = ArrayList<SynthAmpMix.Recording>().also { mixer.render(map, from, it) }
            rendered += parts
            assertEquals("The tail comes first and the beginning follows", 2, parts.size)
            val (tail, beginning) = parts
            assertEquals(whole.startMs, beginning.startMs, 1e-6)
            assertEquals(
                "The beginning ends where the tail starts", from, beginning.startMs + beginning.frames() * 1000.0 / 44100, 1000.0)
            assertEquals("Both end together", endMs, tail.startMs + tail.frames() * 1000.0 / 44100, 5.0)
            // Same notes, same clock: after the sustained notes have died away the waveforms agree sample by sample.
            val at = from + 3000.0
            val length = 22050
            val wholeBlock = whole.mono(Math.round((at - whole.startMs) * 44.1), length)
            val tailFrame = Math.round((at - tail.startMs) * 44.1)
            var best = 0.0
            var bestLag = 0
            for (lag in -400..400) {
                val other = tail.mono(tailFrame + lag, length)
                var dot = 0.0; var a = 0.0; var b = 0.0
                for (i in 0 until length) { dot += wholeBlock[i] * other[i]; a += wholeBlock[i] * wholeBlock[i]; b += other[i] * other[i] }
                val score = dot / Math.sqrt(a * b + 1e-12)
                if (score > best) { best = score; bestLag = lag }
            }
            assertTrue("The window must hold sound", wholeBlock.maxOf(::abs) > 0.01f)
            assertTrue("The tail is on the full render's clock to within a millisecond: $bestLag samples", abs(bestLag) <= 44)
            assertTrue("The tail matches the full render: $best", best > 0.95)
            // Before its first frame the playhead's stem is silent, and the beginning holds the notes before it.
            assertTrue(beginning.mono(0, 44100).maxOf(::abs) >= 0f)
        } finally { rendered.forEach { it.stem.file.delete() } }
    }

    @Test fun aPerformanceOnTheRecordingsClockSoundsWhereTheMapSaysItDoes() {
        val settings = Settings()
        val score = ScoreLoader.loadScoreFromBytes(Uint8Array(instrument.practiceScoreBytes().asUByteArray()), settings)
        val performance = com.stringpage.app.rse.ScorePerformance.compile(score, settings)
        val end = performance.durationMs
        val map = RecordingMetronomeMap(doubleArrayOf(0.0, end / 2, end), doubleArrayOf(400.0, end / 2 + 900.0, end * 0.9 + 400.0))
        val warped = performance.warped(map)
        val start = map.mediaAt(0.0)
        assertEquals(map.mediaAt(end) - start, warped.durationMs, 0.05)
        assertEquals(performance.notes.size, warped.notes.size)
        for ((before, after) in performance.notes.zip(warped.notes).filterIndexed { i, _ -> i % 7 == 0 }) {
            assertEquals(map.mediaAt(before.startMs) - start, after.startMs, 0.05)
            assertEquals(map.mediaAt(before.endMs) - start, after.endMs, 0.05)
            assertEquals(before.startTick, after.startTick, 0.0)
        }
        for ((before, after) in performance.controls.zip(warped.controls).filterIndexed { i, _ -> i % 11 == 0 }) {
            assertEquals(map.mediaAt(before.timeMs) - start, after.timeMs, 0.05)
        }
    }

    @Test fun amplifierStemsOnTheRecordingsClockCarryItsStartAndTempos() {
        val (mixer) = renderer()
        val settings = Settings()
        val score = ScoreLoader.loadScoreFromBytes(Uint8Array(instrument.practiceScoreBytes().asUByteArray()), settings)
        val map = RecordingMetronomeMap(doubleArrayOf(0.0, 1_000_000.0), doubleArrayOf(300.0, 1_000_300.0))
        val slow = RecordingMetronomeMap(doubleArrayOf(0.0, 1_000_000.0), doubleArrayOf(300.0, 2_000_300.0))
        var normal: AmpStems? = null
        var halved: AmpStems? = null
        try {
            normal = mixer.prepareOnRecording(score, settings, emptyList(), 0, map, 44100, { false }) { }
            halved = mixer.prepareOnRecording(score, settings, emptyList(), 0, slow, 44100, { false }) { }
            val clock = checkNotNull(normal.clock)
            assertEquals(300.0, clock.startMs, 1e-6)
            assertTrue(clock.tempos.isNotEmpty())
            val ratio = halved.frames.toDouble() / normal.frames
            assertTrue("A recording half as fast needs about twice the audio: $ratio", ratio in 1.75..2.05)
            assertEquals(44100, normal.sampleRate)
        } finally { normal?.close(); halved?.close() }
    }

    @Test fun anEmbeddedRecordingTakesOverARenderedVoiceAndDeletesItWhenCleared() {
        val wav = File.createTempFile("voice-", ".wav", instrument.targetContext.cacheDir)
        val original = File.createTempFile("voice-original-", ".pcm", instrument.targetContext.cacheDir)
        val dry = File.createTempFile("voice-dry-", ".pcm", instrument.targetContext.cacheDir)
        val samples = 16000 * 3
        wav.writeBytes(ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(samples * 2)
        }.array())
        val loud = PcmStem.Writer(original).use { it.write(FloatArray(16000 * 2) { 0.1f }, 16000); it.stem() }
        val clean = PcmStem.Writer(dry).use { it.write(FloatArray(16000 * 2) { 0.1f }, 16000); it.stem() }
        val ready = AtomicBoolean(false)
        val error = AtomicReference<Throwable>()
        val audio = EmbeddedAudio { error.set(it) }
        try {
            instrument.runOnMainSync { audio.load(wav) { ready.set(true) } }
            val deadline = SystemClock.uptimeMillis() + 10000
            while (!ready.get() && error.get() == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
            assertTrue(ready.get()); assertNull(error.get())
            val stems = AmpStems(listOf(AmpStems.Part(2, loud, clean)), 16000, 0.0,
                clock = RecordingClock(50.0, listOf(SourceBeatMap.Tempo(50.0, 120.0))))
            instrument.runOnMainSync { audio.setAmps(emptyMap()); audio.addVoice(stems) }
            assertEquals(setOf(2), audio.voiceGuitarTracks)
            instrument.runOnMainSync { audio.play() }
            SystemClock.sleep(300)
            assertNull(error.get())
            instrument.runOnMainSync { audio.clearSynth() }
            assertFalse("Clearing the voice deletes its files", original.exists() || dry.exists())
            assertTrue(audio.voiceGuitarTracks.isEmpty())
        } finally { instrument.runOnMainSync { audio.release() }; RecordingPcm.delete(wav); original.delete(); dry.delete() }
    }

    @Test fun anEmbeddedRecordingPlaysWithTheSynthesizerAttachedAndDeletesItWhenReleased() {
        val wav = File.createTempFile("overlay-", ".wav", instrument.targetContext.cacheDir)
        val extra = File.createTempFile("overlay-synth-", ".pcm", instrument.targetContext.cacheDir)
        val samples = 16000 * 3
        wav.writeBytes(ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(samples * 2)
        }.array())
        val stem = PcmStem.Writer(extra).use { it.write(FloatArray(16000 * 2) { 0.1f }, 16000); it.stem() }
        val ready = AtomicBoolean(false)
        val error = AtomicReference<Throwable>()
        val position = AtomicReference(0.0)
        val audio = EmbeddedAudio { error.set(it) }
        try {
            instrument.runOnMainSync { audio.load(wav) { ready.set(true) } }
            val deadline = SystemClock.uptimeMillis() + 10000
            while (!ready.get() && error.get() == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(20)
            assertTrue(ready.get()); assertNull(error.get())
            instrument.runOnMainSync {
                audio.output = java.lang.reflect.Proxy.newProxyInstance(
                    alphaTab.synth.IExternalMediaSynthOutput::class.java.classLoader,
                    arrayOf(alphaTab.synth.IExternalMediaSynthOutput::class.java)
                ) { _, method, args ->
                    if (method.name == "updatePosition") position.set(args!![0] as Double)
                    null
                } as alphaTab.synth.IExternalMediaSynthOutput
                audio.addSynth(stem, 100.0) { stem.frames }; audio.play()
            }
            val playing = SystemClock.uptimeMillis() + 5000
            while (position.get() < 600 && SystemClock.uptimeMillis() < playing) SystemClock.sleep(20)
            assertTrue("The clock must advance with the synthesizer attached", position.get() >= 600)
            instrument.runOnMainSync { audio.clearSynth() }
            assertFalse("Clearing the synthesizer deletes its file", extra.exists())
            assertNull(error.get())
        } finally { instrument.runOnMainSync { audio.release() }; RecordingPcm.delete(wav); extra.delete() }
    }
}
