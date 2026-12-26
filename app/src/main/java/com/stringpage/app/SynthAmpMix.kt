@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.Settings
import alphaTab.collections.DoubleDoubleMap
import alphaTab.core.ecmaScript.Uint8Array
import alphaTab.midi.AlphaSynthMidiFileHandler
import alphaTab.midi.ControlChangeEvent
import alphaTab.midi.ControllerType
import alphaTab.midi.EndOfTrackEvent
import alphaTab.midi.MidiFile
import alphaTab.midi.MidiFileGenerator
import alphaTab.midi.ProgramChangeEvent
import alphaTab.midi.TempoChangeEvent
import alphaTab.midi.TimeSignatureEvent
import alphaTab.model.JsonConverter
import alphaTab.model.Score
import alphaTab.synth.AlphaSynthAudioExporter
import alphaTab.synth.AudioExportOptions
import java.io.File

/** Prepares the audio input once. Amplifier edits reuse these time-aligned stems. */
internal class SynthAmpMix(private val directory: File, soundFont: () -> ByteArray) {
    private val font by lazy { Uint8Array(soundFont().asUByteArray()) }

    fun prepare(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int,
        cancelled: () -> Boolean, progress: (Int) -> Unit
    ): AmpStems = prepare(score, settings, tones, transpose, cancelled, null, progress)

    fun prepare(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int,
        cancelled: () -> Boolean, effectTracks: Set<Int>?, progress: (Int) -> Unit
    ): AmpStems {
        fun checkActive() = check(!cancelled() && !Thread.currentThread().isInterrupted) { appString(R.string.error_preparation_cancelled) }
        val (midi, router, pitches, timing, audible) = source(score, settings, tones, ::checkActive)
        val guitars = audible.filter { router.canChooseTone(it) && (effectTracks == null || it in effectTracks) }
        val accompaniment = audible - guitars.toSet()
        val firstCue = timing.timeAt(midi.tickShift)
        val stemCount = guitars.size * 2 + if (accompaniment.isEmpty()) 0 else 1
        val files = ArrayList<File>()
        var totalFrames = 0L
        val maximumFrames = minOf(512L * 1024 * 1024, directory.usableSpace - 64L * 1024 * 1024) / PcmStem.FRAME_BYTES
        var success = false
        try {
            fun render(slots: Set<Int>, cleanDry: Boolean): PcmStem {
                checkActive()
                val file = File.createTempFile("amp-dry-", ".pcm", directory).also(files::add)
                val stem = writeStem(selectMidi(midi, slots, cleanDry), pitches, transpose, file) { frames ->
                    checkActive()
                    require(totalFrames + frames <= maximumFrames) { appString(R.string.error_amp_no_space) }
                }
                totalFrames += stem.frames
                progress(files.size * 100 / stemCount)
                return stem
            }
            val parts = guitars.map { slot ->
                val slots = setOf(slot)
                AmpStems.Part(slot, render(slots, false), render(slots, true))
            }.toMutableList()
            if (accompaniment.isNotEmpty()) parts += AmpStems.Part(null, render(accompaniment, false))
            // The audio exporter and alphaTab's reader use the same shifted MIDI.
            return AmpStems(parts, SAMPLE_RATE, syncOffsetMs = 0.0, firstCueMs = firstCue,
                beats = timing.beatMap(SAMPLE_RATE)).also { success = true }
        } finally { if (!success) files.forEach { it.delete() } }
    }

    private data class Source(
        val midi: MidiFile, val router: PracticeToneMidi, val pitches: DoubleDoubleMap,
        val timing: PreparedScoreTime, val audible: Set<Int>
    )

    private fun source(score: Score, settings: Settings, tones: List<GuitarTone>, checkActive: () -> Unit): Source {
        val tracks = score.tracks.toList()
        val solo = tracks.any { it.playbackInfo.isSolo }
        val audible = tracks.indices.filter { index ->
            val info = tracks[index].playbackInfo
            if (solo) info.isSolo else !info.isMute
        }.toSet()
        require(audible.isNotEmpty()) { appString(R.string.error_amp_no_tracks) }
        val router = PracticeToneMidi(score)
        val pitches = DoubleDoubleMap()
        val configured = settings.notation.transpositionPitches
        for ((index, route) in router.channels.withIndex()) {
            val pitch = if (index < configured.length) configured[index] else -tracks[index].staves[0].transpositionPitch
            for (channel in route.all) pitches.set(channel, pitch)
        }
        checkActive()
        val json = checkNotNull(JsonConverter.scoreToJsObject(score))
        json.delete("backingtrack")
        val copy = JsonConverter.jsObjectToScore(json, settings)
        val midi = MidiFile()
        val handler = AlphaSynthMidiFileHandler(midi)
        MidiFileGenerator(copy, settings, handler).apply { applyTranspositionPitches = false; generate() }
        router.apply(midi, settings, tones)
        return Source(midi, router, pitches, PreparedScoreTime(midi), audible)
    }

    /**
     * Renders the audible tracks as one stem on the recording's clock: the file's tempos are replaced so
     * that each bar lasts as long as [map] says it does in the recording. The stem's first frame
     * sits at [Recording.startMs] on the map's media axis.
     */
    fun prepareRecording(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int, map: MetronomeTimeMap,
        sampleRate: Int, cancelled: () -> Boolean
    ): Recording {
        fun checkActive() = check(!cancelled() && !Thread.currentThread().isInterrupted) { appString(R.string.error_preparation_cancelled) }
        val (midi, _, pitches, timing, audible) = source(score, settings, tones, ::checkActive)
        val warped = timing.warpedTempos(map)
        val file = File.createTempFile("recording-synth-", ".pcm", directory)
        var success = false
        try {
            val maximumFrames = minOf(512L * 1024 * 1024, directory.usableSpace - 64L * 1024 * 1024) / PcmStem.FRAME_BYTES
            val stem = writeStem(selectMidi(midi, audible, false, warped), pitches, transpose, file, sampleRate) { frames ->
                checkActive()
                require(frames <= maximumFrames) { appString(R.string.error_amp_no_space) }
            }
            return Recording(stem, map.mediaAt(0.0)).also { success = true }
        } finally { if (!success) file.delete() }
    }

    class Recording(val stem: PcmStem, val startMs: Double)

    private fun selectMidi(
        score: MidiFile, slots: Set<Int>, dry: Boolean, tempos: List<TempoChangeEvent>? = null
    ): MidiFile = MidiFile().apply {
        division = score.division
        tickShift = score.tickShift
        tempos?.forEach(::addEvent)
        for (event in score.events) {
            when {
                event is TempoChangeEvent -> if (tempos == null) addEvent(event)
                event is TimeSignatureEvent || event is EndOfTrackEvent -> addEvent(event)
                event.track.toInt() !in slots -> continue
                dry && event is ProgramChangeEvent -> addEvent(
                    ProgramChangeEvent(event.track, event.tick, event.channel, GuitarTone.Clean.program!!)
                )
                dry && event is ControlChangeEvent -> {
                    val value = when (event.controller) {
                        ControllerType.BankSelectCoarse, ControllerType.BankSelectFine -> 0.0
                        ControllerType.VolumeCoarse -> if (event.tick <= tickShift) 110.0 else event.value
                        ControllerType.PanCoarse -> if (event.tick <= tickShift) 64.0 else event.value
                        else -> event.value
                    }
                    addEvent(ControlChangeEvent(event.track, event.tick, event.channel, event.controller, value))
                }
                else -> addEvent(event)
            }
        }
    }

    private fun writeStem(
        midi: MidiFile, pitches: DoubleDoubleMap, transpose: Int, file: File, sampleRate: Int = SAMPLE_RATE,
        checkActive: (Long) -> Unit
    ): PcmStem {
        val exporter = AlphaSynthAudioExporter(AudioExportOptions().apply {
            this.sampleRate = sampleRate.toDouble()
            masterVolume = 1.0
        })
        exporter.loadMidiFile(midi)
        exporter.loadSoundFont(font)
        exporter.applyTranspositionPitches(pitches)
        if (transpose != 0) {
            val channels = midi.events.filterIsInstance<ProgramChangeEvent>().map { it.channel }.distinct()
            channels.filter { it != 9.0 }.forEach { exporter.setChannelTranspositionPitch(it, transpose.toDouble()) }
        }
        exporter.setup()
        var frames = 0L
        PcmStem.Writer(file).use { output ->
            var block = FloatArray(0)
            while (true) {
                checkActive(frames)
                val samples = exporter.render(100.0)?.samples ?: break
                val length = samples.length.toInt()
                if (length == 0) break
                if (block.size < length) block = FloatArray(length)
                for (i in 0 until length) block[i] = samples[i].toFloat()
                frames += length / 2
                checkActive(frames)
                output.write(block, length / 2)
            }
            require(frames > 0) { appString(R.string.error_amp_no_audio) }
            return output.stem()
        }
    }

    companion object { private const val SAMPLE_RATE = 44100 }
}
