@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.Settings
import alphaTab.core.ecmaScript.Uint8Array
import alphaTab.exporter.Gp7Exporter
import alphaTab.importer.ScoreLoader
import alphaTab.midi.AlphaSynthMidiFileHandler
import alphaTab.midi.EndOfTrackEvent
import alphaTab.midi.MidiFile
import alphaTab.midi.MidiFileFormat
import alphaTab.midi.MidiFileGenerator
import alphaTab.midi.MidiTrack
import alphaTab.midi.TempoChangeEvent
import alphaTab.midi.TimeSignatureEvent
import alphaTab.model.BackingTrack
import alphaTab.model.JsonConverter
import alphaTab.model.Score
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * Serializes the score model, independently of player speed, loop range, visible tracks and
 * temporary player transposition. The caller owns document selection, threading and stream lifetime.
 *
 * GP output is alphaTab's GP7/8 representation, not a lossless copy of the original desktop file.
 * MIDI is SMF type 1: model volume/pan/program, notes and tempo are used; model-muted tracks are
 * omitted. Solo is a monitoring state and is not used to infer additional track exclusion.
 */
object ScoreExport {
    enum class Format(val extension: String, val mimeType: String) {
        GUITAR_PRO("gp", "application/octet-stream"),
        MIDI("mid", "audio/midi")
    }

    fun encode(score: Score, format: Format): ByteArray = when (format) {
        Format.GUITAR_PRO -> guitarProBytes(score)
        Format.MIDI -> midiBytes(score)
    }

    /** Keeps embedded recording bytes and sync points represented by the imported score model. */
    fun guitarProBytes(score: Score): ByteArray {
        val copy = snapshot(score, true)
        // GPIF references these objects by ID across the whole score. Independent imports can
        // reuse IDs, so writing them as-is aliases bars and voices on the next open.
        var barId = 0.0
        var voiceId = 0.0
        var beatId = 0.0
        var noteId = 0.0
        for (track in copy.tracks) for (staff in track.staves) for (bar in staff.bars) {
            bar.id = barId++
            for (voice in bar.voices) {
                voice.id = voiceId++
                for (beat in voice.beats) {
                    beat.id = beatId++
                    for (note in beat.notes) note.id = noteId++
                }
            }
        }
        return com.stringpage.app.rse.GpPlayingStyleExport.restore(score, Gp7Exporter().export(copy).bytes())
    }

    /** Exports the full score at its authored tempo, leaving practice settings out of the file. */
    fun midiBytes(score: Score): ByteArray {
        val copy = snapshot(score, false)
        val generated = MidiFile().apply { format = MidiFileFormat.MultiTrack }
        val handler = AlphaSynthMidiFileHandler(generated, true)
        MidiFileGenerator(copy, Settings(), handler).generate()

        // A dedicated conductor track retains timing even when the first instrument is muted.
        // Filter tracks after generation: channel-volume automations must not unmute an omitted part.
        val result = MidiFile().apply {
            format = MidiFileFormat.MultiTrack
            division = generated.division
            tickShift = generated.tickShift
        }
        val conductor = MidiTrack()
        result.tracks.push(conductor)
        var endTick = 0.0
        for ((index, track) in generated.tracks.withIndex()) {
            val audible = index < copy.tracks.length && !copy.tracks[index].playbackInfo.isMute
            val destination = if (audible) MidiTrack() else null
            val destinationIndex = result.tracks.length
            var trackEndTick = 0.0
            for (event in track.events) {
                endTick = maxOf(endTick, event.tick)
                trackEndTick = maxOf(trackEndTick, event.tick)
                if (event is TempoChangeEvent || event is TimeSignatureEvent) {
                    event.track = 0.0
                    conductor.addEvent(event)
                } else if (destination != null && event !is EndOfTrackEvent) {
                    event.track = destinationIndex
                    destination.addEvent(event)
                }
            }
            if (destination != null) {
                destination.addEvent(EndOfTrackEvent(destinationIndex, trackEndTick))
                result.tracks.push(destination)
            }
        }
        conductor.addEvent(EndOfTrackEvent(0.0, endTick))
        return result.toBinary().bytes()
    }

    /** Writes to a CreateDocument/contentResolver stream without closing or flushing that stream. */
    fun writeTo(score: Score, format: Format, output: OutputStream) {
        val bytes = encode(score, format)
        if (format == Format.GUITAR_PRO) verifyGp(score, bytes)
        output.write(bytes)
    }

    /** Run before opening the Android save picker. Keep autosaves off this second parser pass. */
    internal fun verifyGp(original: Score, bytes: ByteArray) {
        require(bytes.size in 1..MainActivity.MAX_FILE) { appString(R.string.export_error_gp_too_large) }
        val copy = ScoreLoader.loadScoreFromBytes(Uint8Array(bytes.asUByteArray()), Settings())
        require(copy.tracks.length == original.tracks.length && copy.masterBars.length == original.masterBars.length) {
            appString(R.string.export_error_structure)
        }
        for ((trackIndex, track) in original.tracks.withIndex()) {
            val restored = copy.tracks[trackIndex]
            require(track.staves.length == restored.staves.length) { appString(R.string.export_error_staff_count, trackIndex + 1) }
            for ((index, staff) in track.staves.withIndex()) {
                val other = restored.staves[index]
                require(staff.bars.length == other.bars.length) { appString(R.string.export_error_bar_count, trackIndex + 1) }
                for ((barIndex, bar) in staff.bars.withIndex()) {
                    val before = bar.voices.sumOf { voice -> voice.beats.sumOf { it.notes.length.toInt() } }
                    val after = other.bars[barIndex].voices.sumOf { voice -> voice.beats.sumOf { it.notes.length.toInt() } }
                    require(before == after) { appString(R.string.export_error_note_count, trackIndex + 1, barIndex + 1) }
                }
            }
        }
        val audio = original.backingTrack?.rawAudioFile
        if (audio != null && audio.length > 0.0) {
            val restored = copy.backingTrack?.rawAudioFile
            require(restored != null && audio.byteView() == restored.byteView()) {
                appString(R.string.export_error_recording)
            }
        }
        val breaks = ScoreLineBreaks.of(original)
        if (breaks.any { it.isNotEmpty() }) {
            require(com.stringpage.app.rse.GpRseProperties.read(bytes).lineBreaks == breaks) {
                appString(R.string.export_error_line_breaks)
            }
        }
        val order = compareBy<ScoreRecording.Point>({ it.bar }, { it.occurrence }, { it.position })
        val expected = ScoreRecording.points(original).sortedWith(order)
        val actual = ScoreRecording.points(copy).sortedWith(order)
        require(expected.size == actual.size && expected.indices.all { index ->
            val a = expected[index]
            val b = actual[index]
            a.bar == b.bar && a.occurrence == b.occurrence && kotlin.math.abs(a.position - b.position) < 0.0001 &&
                kotlin.math.abs(a.timeMs - b.timeMs) <= 1.0
        }) { appString(R.string.export_error_sync) }
    }

    fun limitations(format: Format): List<String> = when (format) {
        Format.GUITAR_PRO -> listOf(
            appString(R.string.export_gp_limit_model),
            appString(R.string.export_gp_limit_rse)
        )
        Format.MIDI -> listOf(
            appString(R.string.export_midi_limit_events),
            appString(R.string.export_midi_limit_tempo),
            appString(R.string.export_midi_limit_mute),
            appString(R.string.export_midi_limit_bends)
        )
    }

    private fun snapshot(score: Score, includeAudio: Boolean): Score {
        require(score.masterBars.length > 0 && score.tracks.length > 0) { appString(R.string.export_error_no_score) }
        require(score.tracks.all { it.staves.length > 0 }) { appString(R.string.export_error_no_staves) }
        val copy = JsonConverter.jsObjectToScore(JsonConverter.scoreToJsObject(score), Settings())
        // The JSON serializer deliberately omits rawAudioFile. Copy it explicitly; do not lose audio.
        val raw = if (includeAudio) score.backingTrack?.rawAudioFile else null
        copy.backingTrack = if (raw != null) BackingTrack().apply {
            rawAudioFile = Uint8Array(raw.bytes().asUByteArray())
        } else null
        return copy
    }

    private fun Uint8Array.byteView() = ByteBuffer.wrap(buffer.asByteArray(), byteOffset.toInt(), length.toInt())

    private fun Uint8Array.bytes(): ByteArray = buffer.asByteArray()
        .copyOfRange(byteOffset.toInt(), (byteOffset + length).toInt())
}
