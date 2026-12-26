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
import alphaTab.midi.NoteEvent
import alphaTab.midi.ProgramChangeEvent
import alphaTab.midi.TempoChangeEvent
import alphaTab.midi.TimeSignatureEvent
import alphaTab.model.JsonConverter
import alphaTab.model.Score
import alphaTab.synth.AlphaSynthAudioExporter
import alphaTab.synth.AudioExportOptions
import java.io.File
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicLong

/** Prepares the audio input once. Amplifier edits reuse these time-aligned stems. */
internal class SynthAmpMix(private val directory: File, private val readFont: () -> ByteArray) {
    /** The sound font is 30 MB. It is shared and held softly, so the heap can take it back and it is read again when needed. */
    private fun font(): Uint8Array = sharedFont?.get() ?: Uint8Array(readFont().asUByteArray()).also { sharedFont = SoftReference(it) }

    fun prepare(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int,
        cancelled: () -> Boolean, progress: (Int) -> Unit
    ): AmpStems = prepare(score, settings, tones, transpose, cancelled, null, progress)

    fun prepare(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int,
        cancelled: () -> Boolean, effectTracks: Set<Int>?, progress: (Int) -> Unit
    ): AmpStems = prepare(score, settings, tones, transpose, cancelled, effectTracks, null, SAMPLE_RATE, progress)

    /**
     * The same stems rendered on a recording's clock: each bar lasts as long as [map] says it does in the
     * recording, so they can be mixed in beside it. [AmpStems.clock] says where they sit.
     */
    fun prepareOnRecording(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int, map: MetronomeTimeMap,
        sampleRate: Int, cancelled: () -> Boolean, progress: (Int) -> Unit
    ): AmpStems = prepare(score, settings, tones, transpose, cancelled, null, map, sampleRate, progress)

    private fun prepare(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int,
        cancelled: () -> Boolean, effectTracks: Set<Int>?, map: MetronomeTimeMap?, sampleRate: Int, progress: (Int) -> Unit
    ): AmpStems {
        fun checkActive() = check(!cancelled() && !Thread.currentThread().isInterrupted) { appString(R.string.error_preparation_cancelled) }
        val (midi, router, pitches, timing, audible) = source(score, settings, tones, ::checkActive)
        val guitars = audible.filter { router.canChooseTone(it) && (effectTracks == null || it in effectTracks) }
        val accompaniment = audible - guitars.toSet()
        val firstCue = timing.timeAt(midi.tickShift)
        val warped = map?.let(timing::warpedTempos)
        val stemCount = guitars.size * 2 + if (accompaniment.isEmpty()) 0 else 1
        val files = ArrayList<File>()
        var totalFrames = 0L
        val maximumFrames = minOf(512L * 1024 * 1024, directory.usableSpace - 64L * 1024 * 1024) / PcmStem.FRAME_BYTES
        var success = false
        try {
            fun render(slots: Set<Int>, cleanDry: Boolean): PcmStem {
                checkActive()
                val file = File.createTempFile("amp-dry-", ".pcm", directory).also(files::add)
                val stem = writeStem(selectMidi(midi, slots, cleanDry, warped), pitches, transpose, file, sampleRate) { frames ->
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
            if (map == null || warped == null) return AmpStems(parts, SAMPLE_RATE, syncOffsetMs = 0.0, firstCueMs = firstCue,
                beats = timing.beatMap(SAMPLE_RATE)).also { success = true }
            val clock = RecordingClock(map.mediaAt(0.0), warped.map {
                SourceBeatMap.Tempo(map.mediaAt(timing.timeAt(it.tick)), it.beatsPerMinute)
            })
            return AmpStems(parts, sampleRate, syncOffsetMs = 0.0, clock = clock).also { success = true }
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
     * Renders the audible tracks on the recording's clock: the file's tempos are replaced so that each
     * bar lasts as long as [map] says it does in the recording. The part from [fromMs] (media time) to the
     * end comes first and is [publish]ed while it is still being written, so it can play at once. What
     * lies before [fromMs] follows as a second stem.
     */
    fun prepareRecording(
        score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int, map: MetronomeTimeMap,
        sampleRate: Int, fromMs: Double, cancelled: () -> Boolean, publish: (Recording) -> Unit
    ) {
        fun checkActive() = check(!cancelled() && !Thread.currentThread().isInterrupted) { appString(R.string.error_preparation_cancelled) }
        val (midi, _, pitches, timing, audible) = source(score, settings, tones, ::checkActive)
        val warped = timing.warpedTempos(map)
        val head = timing.tickAtMedia(map, fromMs)
        val maximumFrames = minOf(512L * 1024 * 1024, directory.usableSpace - 64L * 1024 * 1024) / PcmStem.FRAME_BYTES
        fun render(file: File, tempos: List<TempoChangeEvent>, from: Double, until: Double, startMs: Double) {
            val live = AtomicLong(0)
            var published = false
            val select = selectMidi(midi, audible, false, tempos, from, until)
            writeStem(select, pitches, transpose, file, sampleRate, onFlush = { frames ->
                live.set(frames)
                if (!published && frames > 0) { published = true; publish(Recording(PcmStem(file, 0), startMs, live::get)) }
            }) { frames ->
                checkActive()
                require(frames <= maximumFrames) { appString(R.string.error_amp_no_space) }
            }
        }
        val first = File.createTempFile("recording-synth-", ".pcm", directory)
        var success = false
        try {
            if (head <= 0.0) render(first, warped, 0.0, Double.POSITIVE_INFINITY, map.mediaAt(0.0))
            else {
                // Everything before the head passes in a few microseconds and is silent: the notes are dropped.
                val fast = HEAD_MICROS_PER_QUARTER
                val lead = head * fast / (midi.division * 1000.0)
                val current = warped.lastOrNull { it.tick <= head } ?: warped.first()
                val tempos = listOf(TempoChangeEvent(0.0, fast), TempoChangeEvent(head, current.microSecondsPerQuarterNote)) +
                    warped.filter { it.tick > head }
                render(first, tempos, head, Double.POSITIVE_INFINITY, map.mediaAt(timing.timeAt(head)) - lead)
            }
            success = true
        } finally { if (!success) first.delete() }
        if (head <= 0.0) return
        val second = File.createTempFile("recording-synth-", ".pcm", directory)
        success = false
        try {
            render(second, warped.filter { it.tick < head }, 0.0, head, map.mediaAt(0.0))
            success = true
        } finally { if (!success) second.delete() }
    }

    /** [frames] says how much of [stem]'s file is written so far. */
    class Recording(val stem: PcmStem, val startMs: Double, val frames: () -> Long)

    /** With [from] and [until], notes before [from] are dropped and the file ends at [until]. */
    private fun selectMidi(
        score: MidiFile, slots: Set<Int>, dry: Boolean, tempos: List<TempoChangeEvent>? = null,
        from: Double = 0.0, until: Double = Double.POSITIVE_INFINITY
    ): MidiFile = MidiFile().apply {
        division = score.division
        tickShift = score.tickShift
        tempos?.forEach(::addEvent)
        val bounded = until != Double.POSITIVE_INFINITY
        for (event in score.events) {
            when {
                event.tick >= until -> continue
                event is NoteEvent && event.tick < from -> continue
                event is TempoChangeEvent -> if (tempos == null) addEvent(event)
                event is EndOfTrackEvent -> if (!bounded) addEvent(event)
                event is TimeSignatureEvent -> addEvent(event)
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
        if (bounded) addEvent(EndOfTrackEvent(0.0, until))
    }

    private fun writeStem(
        midi: MidiFile, pitches: DoubleDoubleMap, transpose: Int, file: File, sampleRate: Int = SAMPLE_RATE,
        onFlush: ((Long) -> Unit)? = null, checkActive: (Long) -> Unit
    ): PcmStem {
        val exporter = AlphaSynthAudioExporter(AudioExportOptions().apply {
            this.sampleRate = sampleRate.toDouble()
            masterVolume = 1.0
        })
        exporter.loadMidiFile(midi)
        exporter.loadSoundFont(font())
        exporter.applyTranspositionPitches(pitches)
        if (transpose != 0) {
            val channels = midi.events.filterIsInstance<ProgramChangeEvent>().map { it.channel }.distinct()
            channels.filter { it != 9.0 }.forEach { exporter.setChannelTranspositionPitch(it, transpose.toDouble()) }
        }
        exporter.setup()
        var frames = 0L
        var flushed = 0L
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
                // Half a second at a time keeps the file readable while it grows without a write per block.
                if (onFlush != null && frames - flushed >= sampleRate / 2) { flushed = frames; onFlush(output.flush()) }
            }
            require(frames > 0) { appString(R.string.error_amp_no_audio) }
            onFlush?.invoke(output.flush())
            return output.stem()
        }
    }

    companion object {
        @Volatile private var sharedFont: SoftReference<Uint8Array>? = null
        private const val SAMPLE_RATE = 44100
        /** The silent run-in before a render's first note takes no time worth correcting for: 6e10 bpm. */
        private const val HEAD_MICROS_PER_QUARTER = 0.001
    }
}
