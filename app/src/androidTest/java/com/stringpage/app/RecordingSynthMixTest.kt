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

    @Test fun theRenderedStemFollowsTheMapAndPlaysBesideTheRecording() {
        val bytes = instrument.practiceScoreBytes()
        val settings = Settings()
        val score = ScoreLoader.loadScoreFromBytes(Uint8Array(bytes.asUByteArray()), settings)
        val mixer = SynthAmpMix(instrument.targetContext.cacheDir) { SoundFontAsset.read(instrument.targetContext.assets.open("sonivox.sf2")) }
        val rendered = ArrayList<SynthAmpMix.Recording>()
        try {
            fun render(map: MetronomeTimeMap) = mixer.prepareRecording(score, settings, emptyList(), 0, map, 44100, { false }).also(rendered::add)
            val normal = render(RecordingMetronomeMap(doubleArrayOf(0.0, 1_000_000.0), doubleArrayOf(300.0, 1_000_300.0)))
            val slow = render(RecordingMetronomeMap(doubleArrayOf(0.0, 1_000_000.0), doubleArrayOf(300.0, 2_000_300.0)))
            assertEquals(300.0, normal.startMs, 1e-6)
            val ratio = slow.stem.frames.toDouble() / normal.stem.frames
            assertTrue("A recording half as fast needs about twice the audio: $ratio", ratio in 1.75..2.05)
            val peak = FloatArray(4096 * 2).let { block ->
                PcmStem.Reader(normal.stem, 4096).use { reader ->
                    var best = 0f
                    var frame = 0L
                    while (frame < normal.stem.frames) {
                        reader.read(frame, block, 4096)
                        best = maxOf(best, block.maxOf(::abs))
                        frame += 4096
                    }
                    best
                }
            }
            assertTrue("The synthesizer must not be silent: $peak", peak > 0.05f)
        } finally { rendered.forEach { it.stem.file.delete() } }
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
                audio.setSynth(stem, 100.0); audio.play()
            }
            val playing = SystemClock.uptimeMillis() + 5000
            while (position.get() < 600 && SystemClock.uptimeMillis() < playing) SystemClock.sleep(20)
            assertTrue("The clock must advance with the synthesizer attached", position.get() >= 600)
            instrument.runOnMainSync { audio.setSynth(null, 0.0) }
            assertFalse("Replacing the stem deletes its file", extra.exists())
            assertNull(error.get())
        } finally { instrument.runOnMainSync { audio.release() }; RecordingPcm.delete(wav); extra.delete() }
    }
}
