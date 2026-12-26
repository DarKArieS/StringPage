@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import androidx.annotation.StringRes
import alphaTab.Settings
import alphaTab.core.ecmaScript.Uint8Array
import alphaTab.model.BackingTrack
import alphaTab.model.Beat
import alphaTab.model.Duration
import alphaTab.model.DynamicValue
import alphaTab.model.GraceType
import alphaTab.model.JsonConverter
import alphaTab.model.Note
import alphaTab.model.Score
import alphaTab.model.Staff
import alphaTab.model.Voice
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.stringpage.app.rse.GpRseProperties
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.roundToInt

/** Publishes validated score edits as single undoable transactions. */
internal class BasicScoreEditor(
    private val context: Context,
    private val scoreProvider: () -> Score?,
    private val onChanged: (Score, String, ScoreStructure.Edit?) -> Unit,
    private val settingsProvider: () -> Settings = { Settings() }
) {
    /** All indices are zero based; the dialog presents them as one based. */
    data class NoteAddress(val track: Int, val staff: Int, val bar: Int, val voice: Int, val beat: Int, val note: Int)
    internal data class BeatAddress(val track: Int, val staff: Int, val bar: Int, val voice: Int, val beat: Int)
    internal enum class TechniqueGroup(@StringRes private val labelRes: Int) {
        Articulation(R.string.tech_group_articulation), Bend(R.string.tech_group_bend), Connection(R.string.tech_group_connection), Slide(R.string.tech_group_slide),
        Harmonic(R.string.tech_group_harmonic);

        val label: String get() = appString(labelRes)
    }
    internal enum class Technique(@StringRes private val labelRes: Int, val group: TechniqueGroup) {
        PalmMute(R.string.tech_palm_mute, TechniqueGroup.Articulation),
        LetRing(R.string.tech_let_ring, TechniqueGroup.Articulation),
        Staccato(R.string.tech_staccato, TechniqueGroup.Articulation),
        Ghost(R.string.tech_ghost, TechniqueGroup.Articulation),
        Dead(R.string.tech_dead, TechniqueGroup.Articulation),
        HalfBend(R.string.tech_half_bend, TechniqueGroup.Bend),
        WholeBend(R.string.tech_whole_bend, TechniqueGroup.Bend),
        Vibrato(R.string.tech_vibrato, TechniqueGroup.Bend),
        WideVibrato(R.string.tech_wide_vibrato, TechniqueGroup.Bend),
        Tie(R.string.tech_tie, TechniqueGroup.Connection),
        HammerPull(R.string.tech_hammer_pull, TechniqueGroup.Connection),
        ShiftSlide(R.string.tech_shift_slide, TechniqueGroup.Slide),
        LegatoSlide(R.string.tech_legato_slide, TechniqueGroup.Slide),
        SlideFromBelow(R.string.tech_slide_from_below, TechniqueGroup.Slide),
        SlideFromAbove(R.string.tech_slide_from_above, TechniqueGroup.Slide),
        SlideOutDown(R.string.tech_slide_out_down, TechniqueGroup.Slide),
        SlideOutUp(R.string.tech_slide_out_up, TechniqueGroup.Slide),
        NaturalHarmonic(R.string.tech_natural_harmonic, TechniqueGroup.Harmonic),
        OctaveHarmonic(R.string.tech_octave_harmonic, TechniqueGroup.Harmonic),
        LeftHandTap(R.string.tech_left_hand_tap, TechniqueGroup.Harmonic);

        val label: String get() = appString(labelRes)

        fun supports(note: Note) = note.isStringed || this in setOf(Staccato, Ghost, Vibrato, WideVibrato)
    }

    // The JSON object contains all serializable document data. Audio is deliberately
    // held by reference once: alphaTab's BackingTrackSerializer omits its raw bytes.
    internal data class Snapshot(
        val json: alphaTab.collections.Map<String, Any?>?,
        val hadBackingTrack: Boolean,
        val audio: Uint8Array?,
        val bindings: GpRseProperties.EditBindings?
    )
    internal data class Change(val before: Snapshot, val description: String, val edit: ScoreStructure.Edit? = null)
    internal data class Clipboard(val score: Snapshot, val from: BeatAddress, val count: Int, val trackSlot: Int)
    internal data class Session(
        val undo: List<Change>, val redo: List<Change>, val clipboard: Clipboard?,
        val trackSlots: List<Int>, val nextTrackSlot: Int
    )
    private data class ElementIds(var beat: Double, var note: Double)
    private val undoHistory = ArrayDeque<Change>()
    private val redoHistory = ArrayDeque<Change>()
    private var boundScore: Score? = null
    private var externalBefore: Snapshot? = null
    private var clipboard: Clipboard? = null
    // Imported tracks retain their original preference slot while the draft
    // changes order. New tracks use unique, session-local negative slots.
    private val trackSlots = mutableListOf<Int>()
    private var nextTrackSlot = -1
    private var publishing = false
    internal val hasClipboard get() = clipboard != null

    fun beginExternalChange() {
        synchronizeSession()
        if (externalBefore == null) scoreProvider()?.let { externalBefore = snapshot(it) }
    }

    fun commitExternalChange(description: String) {
        externalBefore?.let { remember(undoHistory, Change(it, description)); redoHistory.clear() }
        externalBefore = null
    }

    val canUndo: Boolean get() { synchronizeSession(); return undoHistory.isNotEmpty() }
    val canRedo: Boolean get() { synchronizeSession(); return redoHistory.isNotEmpty() }
    val undoCount: Int get() { synchronizeSession(); return undoHistory.size }
    val redoCount: Int get() { synchronizeSession(); return redoHistory.size }

    /** Call for a newly opened document, including when opening the same URI again. */
    fun reset(score: Score?) {
        boundScore = score
        undoHistory.clear()
        redoHistory.clear()
        externalBefore = null
        clipboard = null
        trackSlots.clear()
        trackSlots.addAll(0 until (score?.tracks?.length?.toInt() ?: 0))
        nextTrackSlot = -1
    }

    internal fun trackSlot(index: Int): Int = trackSlots[index]

    internal fun session(): Session {
        synchronizeSession()
        return Session(undoHistory.toList(), redoHistory.toList(), clipboard, trackSlots.toList(), nextTrackSlot)
    }

    internal fun restoreSession(score: Score, session: Session) {
        reset(score)
        undoHistory.addAll(session.undo)
        redoHistory.addAll(session.redo)
        clipboard = session.clipboard
        trackSlots.clear()
        trackSlots.addAll(session.trackSlots)
        nextTrackSlot = session.nextTrackSlot
    }

    private fun synchronizeSession() {
        val current = scoreProvider()
        if (!publishing && current !== boundScore) reset(current)
    }

    private fun snapshot(score: Score) = Snapshot(
        JsonConverter.scoreToJsObject(score), score.backingTrack != null, score.backingTrack?.rawAudioFile,
        GpRseProperties.captureEditBindings(score)
    )

    private fun restore(snapshot: Snapshot): Score {
        val result = JsonConverter.jsObjectToScore(snapshot.json, settingsProvider())
        result.backingTrack = if (snapshot.hadBackingTrack) (result.backingTrack ?: BackingTrack()).apply {
            rawAudioFile = snapshot.audio
        } else null
        snapshot.bindings?.let { GpRseProperties.restoreEditBindings(result, it) }
        return result
    }

    private fun publish(score: Score, description: String, edit: ScoreStructure.Edit?) {
        if (edit is ScoreStructure.TrackEdit) {
            if (edit.inserted) trackSlots.add(edit.index, edit.slot) else trackSlots.removeAt(edit.index)
        }
        boundScore = score
        publishing = true
        try { onChanged(score, description, edit) }
        finally { publishing = false }
    }

    private fun remember(history: ArrayDeque<Change>, change: Change) {
        history.addLast(change)
        while (history.size > HISTORY_LIMIT) history.removeFirst()
        // Ordinary edits share the same audio bytes. Keep recent replacement
        // generations, without allowing a chain of large recordings in memory.
        val recordings = Collections.newSetFromMap(IdentityHashMap<Uint8Array, Boolean>())
        var bytes = 0.0
        val newest = history.descendingIterator()
        while (newest.hasNext()) {
            val raw = newest.next().before.audio ?: continue
            if (!recordings.add(raw)) continue
            bytes += raw.length
            if (recordings.size > 1 && bytes > RECORDING_HISTORY_BYTES) {
                newest.remove()
                while (newest.hasNext()) {
                    newest.next()
                    newest.remove()
                }
                break
            }
        }
    }

    private fun mutate(
        description: String, edit: ScoreStructure.Edit? = null, change: (Score) -> Boolean
    ): Boolean {
        synchronizeSession()
        val current = scoreProvider() ?: throw IllegalStateException(context.getString(R.string.mix_open_score_first))
        val before = snapshot(current)
        val candidate = restore(before)
        if (!change(candidate)) return false
        // Round-trip once more so finish() resolves derived pitch, ties and cached
        // lookups from clean objects rather than calling finish twice on one model.
        val finished = restore(snapshot(candidate))
        if (edit is ScoreStructure.TimingEdit) ScoreStructure.validatePlaybackOrder(finished)
        remember(undoHistory, Change(before, description, edit))
        redoHistory.clear()
        publish(finished, description, edit)
        return true
    }

    fun updateMetadata(title: String, artist: String): Boolean = mutate(context.getString(R.string.edit_metadata)) { score ->
        val nextTitle = title.trim()
        val nextArtist = artist.trim()
        require(nextTitle.length <= MAX_TEXT_LENGTH && nextArtist.length <= MAX_TEXT_LENGTH) {
            context.getString(R.string.edit_error_text_length, MAX_TEXT_LENGTH)
        }
        if (score.title == nextTitle && score.artist == nextArtist) false
        else { score.title = nextTitle; score.artist = nextArtist; true }
    }

    internal fun appendBar(): Boolean = insertBar(scoreProvider()?.masterBars?.length?.toInt() ?: 0)

    internal fun insertBar(index: Int): Boolean = mutate(
        context.getString(R.string.edit_insert_bar, index + 1), ScoreStructure.BarEdit(index, inserted = true)
    ) { score ->
        val ids = nextElementIds(score)
        ScoreStructure.insertBar(score, index) { ids.beat++ }
        true
    }

    internal fun deleteBar(index: Int): Boolean = mutate(
        context.getString(R.string.edit_delete_bar, index + 1), ScoreStructure.BarEdit(index, inserted = false)
    ) { score ->
        ScoreStructure.deleteBar(score, index)
        true
    }

    internal fun addTrack(instrument: ScoreStructure.Instrument): Boolean {
        synchronizeSession()
        val edit = ScoreStructure.TrackEdit(trackSlots.size, inserted = true, slot = nextTrackSlot--)
        return mutate(context.getString(R.string.edit_track_added, instrument.label), edit) { score ->
            val ids = nextElementIds(score)
            ScoreStructure.addTrack(score, instrument) { ids.beat++ }
            GpRseProperties.appendAuthoredTrack(score, edit.slot)
            true
        }
    }

    internal fun deleteTrack(index: Int): Boolean {
        synchronizeSession()
        val current = scoreProvider() ?: throw IllegalStateException(context.getString(R.string.mix_open_score_first))
        val track = current.tracks.at(index, context.getString(R.string.print_tracks))
        val name = track.name.ifBlank { context.getString(R.string.edit_track_number, index + 1) }
        val edit = ScoreStructure.TrackEdit(index, inserted = false, slot = trackSlot(index))
        return mutate(context.getString(R.string.edit_track_deleted, name), edit) { score ->
            ScoreStructure.deleteTrack(score, index)
            true
        }
    }

    internal fun setBarTempo(bar: Int, bpm: Int): Boolean = mutate(context.getString(R.string.edit_bar_tempo, bar + 1, bpm)) { score ->
        ScoreStructure.setTempo(score.masterBars.at(bar, context.getString(R.string.edit_label_bar)), bpm)
    }

    internal fun setBarMeter(bar: Int, meter: ScoreStructure.Meter): Boolean =
        mutate(context.getString(R.string.edit_bar_meter, bar + 1, meter), ScoreStructure.MeterEdit) { score ->
            val ids = nextElementIds(score)
            ScoreStructure.setMeter(score, bar, meter) { ids.beat++ }
        }

    internal fun replaceRecording(clip: RecordingAudio.Clip?): Boolean =
        mutate(if (clip == null) context.getString(R.string.edit_recording_removed) else context.getString(R.string.edit_recording_imported), ScoreStructure.RecordingEdit) { score ->
            if (clip == null && score.backingTrack == null) return@mutate false
            score.backingTrack = clip?.let { BackingTrack().apply { rawAudioFile = clip.bytes } }
            for (bar in score.masterBars) bar.syncPoints = null
            if (clip != null) ScoreRecording.putPoint(score, ScoreRecording.Point(0, 0, 0.0, 0.0))
            true
        }

    internal fun setRecordingPoints(
        points: List<ScoreRecording.Point>, visits: List<ScoreRecording.Visit>, durationMs: Double
    ): Boolean = mutate(context.getString(R.string.edit_sync_saved), ScoreStructure.RecordingSyncEdit) { score ->
        require(score.backingTrack?.rawAudioFile != null) { context.getString(R.string.edit_error_import_recording) }
        val sorted = ScoreRecording.ordered(points, visits, durationMs)
        if (ScoreRecording.points(score).toSet() == sorted.toSet()) return@mutate false
        for (bar in score.masterBars) bar.syncPoints = null
        for (point in sorted) ScoreRecording.putPoint(score, point)
        true
    }

    internal fun setRepeatMarks(bar: Int, marks: ScoreStructure.RepeatMarks): Boolean =
        mutate(context.getString(R.string.edit_bar_repeat, bar + 1), ScoreStructure.RepeatEdit) { score ->
            ScoreStructure.setRepeatMarks(score, bar, marks)
        }

    internal fun setLineBreak(bar: Int, enabled: Boolean): Boolean = mutate(
        context.getString(if (enabled) R.string.edit_line_break_set else R.string.edit_line_break_clear, bar + 1)
    ) { score -> ScoreStructure.setLineBreak(score, bar, enabled) }

    internal fun enableVoice(track: Int, staff: Int, bar: Int, voice: Int): Boolean =
        mutate(context.getString(R.string.edit_enable_voice, bar + 1, voice + 1)) { score ->
            val sheet = score.tracks.at(track, context.getString(R.string.print_tracks)).staves.at(staff, context.getString(R.string.display_staves))
            val ids = nextElementIds(score)
            ScoreStructure.enableVoice(sheet, bar, voice) { ids.beat++ }
        }

    internal fun setTuning(track: Int, staff: Int, pitches: List<Int>, capo: Int): Boolean =
        mutate(context.getString(R.string.edit_tuning_changed)) { score ->
            ScoreStructure.configureStrings(score.tracks.at(track, context.getString(R.string.print_tracks)).staves.at(staff, context.getString(R.string.display_staves)), pitches, capo)
        }

    /** Modifies a fretted note and its tie chain, keeping every beat's duration. */
    fun updateFret(address: NoteAddress, fret: Int): Boolean = mutate(context.getString(R.string.edit_note_fret)) { score ->
        val (staff, note) = resolveNote(score, address)
        requireEditable(staff, note)
        changeTiedFret(note, fret)
    }

    private fun changeTiedFret(note: Note, fret: Int): Boolean {
        require(fret in 0..MAX_FRET) { context.getString(R.string.edit_error_fret_range, MAX_FRET) }
        val chain = tieChain(note)
        chain.forEach { requireEditable(it.beat.voice.bar.staff, it) }
        if (chain.all { it.fret == fret.toDouble() }) return false
        chain.forEach { ScoreTechniques.changeFret(it, fret) }
        return true
    }

    internal fun updatePitch(address: NoteAddress, pitch: Int): Boolean = mutate(context.getString(R.string.edit_note_pitch)) { score ->
        require(pitch in 0..127) { context.getString(R.string.edit_error_pitch_range) }
        val (_, note) = resolveNote(score, address)
        val chain = tieChain(note)
        for (member in chain) {
            require(!member.isStringed && !member.isPercussion) { context.getString(R.string.edit_error_use_fret) }
            require(member.beat.notes.none { it !== member && writtenPitch(it) == pitch }) { context.getString(R.string.edit_error_duplicate_pitch) }
        }
        if (chain.all { writtenPitch(it) == pitch }) return@mutate false
        for (member in chain) {
            member.octave = (pitch / 12).toDouble()
            member.tone = (pitch % 12).toDouble()
        }
        true
    }

    private fun tieChain(note: Note): List<Note> {
        val visited = Collections.newSetFromMap(IdentityHashMap<Note, Boolean>())
        var first = note
        while (first.tieOrigin != null) {
            require(visited.add(first)) { context.getString(R.string.edit_error_tie_chain) }
            first = first.tieOrigin!!
        }
        visited.clear()
        val chain = mutableListOf<Note>()
        var next: Note? = first
        while (next != null) {
            val item = next
            require(visited.add(item)) { context.getString(R.string.edit_error_tie_chain) }
            chain.add(item)
            next = item.tieDestination
        }
        return chain
    }

    internal fun putFret(address: BeatAddress, string: Int, fret: Int): Boolean = mutate(context.getString(R.string.edit_enter_fret)) { score ->
        var beat = editableBeat(score, address)
        require(string in 1..beat.voice.bar.staff.tuning.length.toInt()) { context.getString(R.string.edit_error_string) }
        require(fret in 0..MAX_FRET) { context.getString(R.string.edit_error_fret_range, MAX_FRET) }
        if (beat.voice.isEmpty) {
            val ids = nextElementIds(score)
            ScoreStructure.enableVoice(beat.voice.bar.staff, address.bar, address.voice) { ids.beat++ }
            beat = editableBeat(score, address)
        }
        val existing = beat.notes.firstOrNull { it.string.toInt() == string }
        if (existing != null) changeTiedFret(existing, fret)
        else {
            beat.isEmpty = false
            val ids = nextElementIds(score)
            beat.addNote(Note().apply { id = ids.note; this.string = string.toDouble(); this.fret = fret.toDouble() })
            true
        }
    }

    internal fun putWrittenPitch(address: BeatAddress, pitch: Int): Boolean = mutate(context.getString(R.string.edit_enter_pitch)) { score ->
        var beat = editableBeat(score, address)
        require(beat.voice.bar.staff.tuning.length == 0.0) { context.getString(R.string.edit_error_pitch_staff) }
        require(pitch in 0..127) { context.getString(R.string.edit_error_pitch_range) }
        require(beat.graceType == GraceType.None) { context.getString(R.string.edit_error_grace_pitch) }
        if (beat.notes.any { writtenPitch(it) == pitch }) return@mutate false
        val ids = nextElementIds(score)
        if (beat.voice.isEmpty) {
            ScoreStructure.enableVoice(beat.voice.bar.staff, address.bar, address.voice) { ids.beat++ }
            beat = editableBeat(score, address)
        }
        beat.isEmpty = false
        beat.addNote(Note().apply {
            id = ids.note++
            octave = (pitch / 12).toDouble()
            tone = (pitch % 12).toDouble()
        })
        true
    }

    internal fun putMidiChord(address: BeatAddress, attacks: List<MidiAttack>, preferredString: Int = 0): Boolean =
        mutate(context.getString(R.string.edit_write_midi)) { score ->
            require(attacks.isNotEmpty() && attacks.all { it.pitch in 0..127 && it.velocity in 1..127 }) { context.getString(R.string.edit_error_no_midi) }
            var beat = editableBeat(score, address)
            require(beat.graceType == GraceType.None) { context.getString(R.string.edit_error_grace_midi) }
            val staff = beat.voice.bar.staff
            val pitches = attacks.map { it.pitch }.distinct().sorted()
            val velocity = attacks.map { it.velocity }.average()
            // Match the representative playback velocity of each GP dynamic level.
            val dynamics = INPUT_DYNAMICS[((velocity - 15) / 16).roundToInt().coerceIn(INPUT_DYNAMICS.indices)]
            val current = beat.notes.toList()
            if (current.size == pitches.size && current.none { it.isDead } &&
                current.map { it.realValue }.sorted() == pitches.map { it.toDouble() }) {
                if (beat.dynamics == dynamics) return@mutate false
                beat.dynamics = dynamics
                return@mutate true
            }
            val strings = staff.tuning.length.toInt()
            val transpose = staff.transpositionPitch.toInt()
            val open = (1..strings).map { (Note.getStringTuning(staff, it.toDouble()) + staff.capo).toInt() - transpose }
            val anchorNote = (beat.notes.toList() + beat.previousBeat?.notes?.toList().orEmpty()).firstOrNull {
                it.isStringed && it.string.toInt() == preferredString
            }
            val positioning = if (strings > 0) MidiFingering.assign(pitches, open, preferredString, anchorNote?.fret?.toInt())
            else null
            val written = pitches.map { it + transpose }
            if (strings == 0) require(written.all { it in 0..127 }) { context.getString(R.string.edit_error_instrument_range) }
            val ids = nextElementIds(score)
            if (beat.voice.isEmpty) {
                ScoreStructure.enableVoice(staff, address.bar, address.voice) { ids.beat++ }
                beat = editableBeat(score, address)
            }
            val kept = mutableSetOf<Note>()
            val inserted = mutableListOf<Note>()
            for ((index, pitch) in pitches.withIndex()) {
                val position = positioning?.get(index)
                val matching = beat.notes.firstOrNull { note ->
                    !note.isDead && note.realValue == pitch.toDouble() &&
                        (position == null || note.string == position.string.toDouble() && note.fret == position.fret.toDouble())
                }
                if (matching != null) kept.add(matching)
                else inserted.add(Note().apply {
                    id = ids.note++
                    if (position != null) {
                        string = position.string.toDouble()
                        fret = position.fret.toDouble()
                    } else {
                        octave = (written[index] / 12).toDouble()
                        tone = (written[index] % 12).toDouble()
                    }
                })
            }
            for (note in beat.notes.toList()) if (note !in kept) {
                ScoreTechniques.detach(note)
                beat.removeNote(note)
            }
            beat.isEmpty = false
            beat.dynamics = dynamics
            inserted.forEach(beat::addNote)
            true
        }

    internal fun clearBeat(address: BeatAddress, string: Int? = null): Boolean = mutate(
        if (string == null) context.getString(R.string.edit_write_rest) else context.getString(R.string.edit_delete_note)
    ) { score ->
        val beat = editableBeat(score, address)
        val notes = beat.notes.toList().filter { string == null || it.string.toInt() == string }
        if (notes.isEmpty()) false else {
            notes.forEach(ScoreTechniques::detach)
            notes.forEach(beat::removeNote)
            true
        }
    }

    internal fun toggleTechnique(address: BeatAddress, string: Int, technique: Technique): Boolean = mutate(technique.label) { score ->
        val note = editableBeat(score, address).notes.firstOrNull { it.string.toInt() == string }
            ?: throw IllegalArgumentException(context.getString(R.string.edit_error_no_note_on_string))
        applyTechnique(note, technique)
    }

    internal fun toggleTechnique(address: NoteAddress, technique: Technique): Boolean = mutate(technique.label) { score ->
        applyTechnique(resolveNote(score, address).second, technique)
    }

    internal fun removeNote(address: NoteAddress): Boolean = mutate(context.getString(R.string.edit_delete_note)) { score ->
        val (_, note) = resolveNote(score, address)
        ScoreTechniques.detach(note)
        note.beat.removeNote(note)
        true
    }

    private fun applyTechnique(note: Note, technique: Technique): Boolean {
        require(technique.supports(note)) { context.getString(R.string.edit_error_technique_stringed) }
        ScoreTechniques.toggle(note, technique)
        return true
    }

    /** Spends or restores time using adjacent rests, leaving other note starts and the bar boundary intact. */
    internal fun updateDuration(address: BeatAddress, duration: Duration, dots: Int = 0): Boolean = mutate(context.getString(R.string.edit_duration)) { score ->
        val beat = editableBeat(score, address)
        require(duration in EDITABLE_DURATIONS && dots in 0..2) { context.getString(R.string.edit_error_duration) }
        require(!beat.isEmpty && ScoreRhythm.isRegular(beat)) { context.getString(R.string.edit_error_regular_duration) }
        if (duration == beat.duration && beat.dots == dots.toDouble()) false else {
            val beats = beat.voice.beats
            val next = address.beat + 1
            var remaining = ScoreRhythm.ticks(beat) - ScoreRhythm.ticks(duration, dots)
            require(remaining <= 0 || !beat.notes.any { it.isTieOrigin }) {
                context.getString(R.string.edit_error_shorten_tie)
            }
            var absorbed = 0
            while (remaining < 0 && next + absorbed < beats.length) {
                val rest = beats[next + absorbed]
                if (!ScoreRhythm.canReplaceRest(rest)) break
                remaining += ScoreRhythm.ticks(rest)
                absorbed++
            }
            require(remaining >= 0) { context.getString(R.string.edit_error_lengthen) }
            val ids = nextElementIds(score)
            val rests = ScoreRhythm.rests(beat.voice, remaining) { ids.beat++ }
            beat.duration = duration
            beat.dots = dots.toDouble()
            beats.splice(next.toDouble(), absorbed.toDouble(), rests)
            true
        }
    }

    internal fun splitTriplet(address: BeatAddress): Boolean = mutate(context.getString(R.string.edit_split_triplet)) { score ->
        val beat = editableBeat(score, address)
        val duration = requireNotNull(ScoreRhythm.tripletDuration(beat)) {
            context.getString(R.string.edit_error_triplet)
        }
        val ids = nextElementIds(score)
        beat.duration = duration
        beat.tupletNumerator = 3.0
        beat.tupletDenominator = 2.0
        val rests = List(2) {
            Beat().apply {
                id = ids.beat++
                voice = beat.voice
                this.duration = duration
                tupletNumerator = 3.0
                tupletDenominator = 2.0
            }
        }
        beat.voice.beats.splice(address.beat + 1.0, 0.0, rests)
        true
    }

    internal fun copyBars(from: BeatAddress, count: Int) {
        synchronizeSession()
        val loaded = scoreProvider() ?: return
        require(count in 1..MAX_CLIPBOARD_BARS) { context.getString(R.string.edit_error_copy_count, MAX_CLIPBOARD_BARS) }
        val voices = selectedVoices(loaded, from, count)
        requireClosedPhrases(voices)
        clipboard = Clipboard(snapshot(loaded).copy(audio = null), from, count, trackSlot(from.track))
    }

    internal fun pasteBars(to: BeatAddress): Boolean = mutate(context.getString(R.string.edit_paste_bars)) { score ->
        val clip = clipboard ?: return@mutate false
        val source = restore(clip.score)
        val copied = selectedVoices(source, clip.from, clip.count)
        val destination = selectedVoices(score, to, clip.count)
        requireClosedPhrases(destination)
        val sourceStaff = copied.first().bar.staff
        require(sourceStaff.tuning.toList() == destination.first().bar.staff.tuning.toList()) {
            context.getString(R.string.edit_error_paste_tuning)
        }
        for ((incoming, outgoing) in copied.zip(destination)) {
            val a = incoming.bar.masterBar
            val b = outgoing.bar.masterBar
            require(a.timeSignatureNumerator == b.timeSignatureNumerator &&
                a.timeSignatureDenominator == b.timeSignatureDenominator && a.calculateDuration() == b.calculateDuration()) {
                context.getString(R.string.edit_error_paste_meter)
            }
            val sameStaff = clip.from.staff == to.staff && clip.trackSlot == trackSlot(to.track)
            require(sameStaff || incoming.beats.none { it.chordId != null }) { context.getString(R.string.edit_error_paste_chords) }
        }
        val ids = nextElementIds(score)
        for ((incoming, outgoing) in copied.zip(destination)) {
            outgoing.beats = incoming.beats
            for (beat in outgoing.beats) {
                beat.id = ids.beat++
                beat.voice = outgoing
                for (note in beat.notes) note.id = ids.note++
            }
        }
        true
    }

    private fun nextElementIds(score: Score): ElementIds {
        var beatId = 0.0
        var noteId = 0.0
        for (track in score.tracks) for (staff in track.staves) for (bar in staff.bars) for (voice in bar.voices) {
            for (beat in voice.beats) {
                beatId = maxOf(beatId, beat.id)
                for (note in beat.notes) noteId = maxOf(noteId, note.id)
            }
        }
        return ElementIds(beatId + 1, noteId + 1)
    }

    private fun selectedVoices(score: Score, from: BeatAddress, count: Int): List<Voice> {
        val staff = score.tracks.at(from.track, context.getString(R.string.print_tracks)).staves.at(from.staff, context.getString(R.string.display_staves))
        require(!staff.isPercussion) { context.getString(R.string.error_choose_pitched_staff) }
        return List(count) { offset -> staff.bars.at(from.bar + offset, context.getString(R.string.edit_label_bar)).voices.at(from.voice, context.getString(R.string.reader_tracks)) }
    }

    private fun requireClosedPhrases(voices: List<Voice>) {
        val notes = Collections.newSetFromMap(IdentityHashMap<Note, Boolean>())
        for (voice in voices) for (beat in voice.beats) for (note in beat.notes) notes.add(note)
        require(notes.none { note -> ScoreTechniques.connectedNotes(note).any { it !in notes } }) {
            context.getString(R.string.edit_error_copy_connections)
        }
    }

    private fun editableBeat(score: Score, address: BeatAddress): Beat {
        val staff = score.tracks.at(address.track, context.getString(R.string.print_tracks)).staves.at(address.staff, context.getString(R.string.display_staves))
        require(!staff.isPercussion) { context.getString(R.string.edit_error_pitched_staff) }
        return staff.bars.at(address.bar, context.getString(R.string.edit_label_bar)).voices.at(address.voice, context.getString(R.string.reader_tracks)).beats.at(address.beat, context.getString(R.string.practice_tab_metronome))
    }

    fun undo(): Boolean {
        synchronizeSession()
        val current = scoreProvider() ?: return false
        val change = undoHistory.peekLast() ?: return false
        val replacement = restore(change.before)
        undoHistory.removeLast()
        remember(redoHistory, Change(snapshot(current), change.description, change.edit))
        publish(replacement, context.getString(R.string.edit_undo_status, change.description), change.edit?.reverse())
        return true
    }

    fun redo(): Boolean {
        synchronizeSession()
        val current = scoreProvider() ?: return false
        val change = redoHistory.peekLast() ?: return false
        val replacement = restore(change.before)
        redoHistory.removeLast()
        remember(undoHistory, Change(snapshot(current), change.description, change.edit))
        publish(replacement, context.getString(R.string.edit_redo_status, change.description), change.edit)
        return true
    }

    private fun <T> alphaTab.collections.List<T>.at(index: Int, label: String): T {
        require(index >= 0 && index < length.toInt()) { context.getString(R.string.edit_error_out_of_range, label) }
        return this[index]
    }

    private fun resolveNote(score: Score, address: NoteAddress): Pair<Staff, Note> {
        val staff = score.tracks.at(address.track, context.getString(R.string.print_tracks)).staves.at(address.staff, context.getString(R.string.display_staves))
        require(!staff.isPercussion) { context.getString(R.string.edit_error_percussion_staff) }
        val beat = staff.bars.at(address.bar, context.getString(R.string.edit_label_bar)).voices.at(address.voice, context.getString(R.string.reader_tracks)).beats.at(address.beat, context.getString(R.string.practice_tab_metronome))
        require(!beat.isRest && !beat.isEmpty && beat.notes.length > 0) { context.getString(R.string.edit_error_rest_fret) }
        return staff to beat.notes.at(address.note, context.getString(R.string.edit_label_note))
    }

    private fun requireEditable(staff: Staff, note: Note) {
        require(!staff.isPercussion && !note.isPercussion) { context.getString(R.string.edit_error_percussion) }
        require(note.isStringed && note.string >= 1 && note.string <= staff.tuning.length && note.fret >= 0) {
            context.getString(R.string.edit_error_no_fret)
        }
    }

    fun show() {
        synchronizeSession()
        if (scoreProvider() == null) { notice(context.getString(R.string.mix_open_score_first)); return }
        val actions = mutableListOf(context.getString(R.string.edit_metadata_title), context.getString(R.string.edit_existing_fret))
        if (canUndo) actions.add(context.getString(R.string.menu_undo))
        if (canRedo) actions.add(context.getString(R.string.menu_redo))
        AlertDialog.Builder(context).setTitle(context.getString(R.string.menu_basic_edit))
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    context.getString(R.string.edit_metadata_title) -> showMetadataDialog()
                    context.getString(R.string.edit_existing_fret) -> showNoteDialog()
                    context.getString(R.string.menu_undo) -> undo()
                    context.getString(R.string.menu_redo) -> redo()
                }
            }.setNegativeButton(context.getString(R.string.common_close), null).show()
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun form() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    private fun field(label: String, value: String, numeric: Boolean = false): EditText = EditText(context).apply {
        hint = label; contentDescription = label; setText(value); setSingleLine()
        if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
    }
    private fun addLabel(form: LinearLayout, label: String) {
        form.addView(TextView(context).apply { text = label; textSize = 13f; setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(8), 0, 0) })
    }
    private fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    private fun showMetadataDialog() {
        val score = scoreProvider() ?: return
        val form = form()
        addLabel(form, context.getString(R.string.new_score_title_hint))
        val title = field(context.getString(R.string.new_score_title_hint), score.title); form.addView(title)
        addLabel(form, context.getString(R.string.edit_artist))
        val artist = field(context.getString(R.string.edit_artist), score.artist); form.addView(artist)
        val dialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.edit_metadata_title)).setView(form)
            .setPositiveButton(context.getString(R.string.common_apply), null).setNegativeButton(context.getString(R.string.common_cancel), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try { updateMetadata(title.text.toString(), artist.text.toString()); dialog.dismiss() }
                catch (error: IllegalArgumentException) { notice(error.userMessage(context, R.string.error_edit_failed)) }
            }
        }
        dialog.show()
    }

    private fun showNoteDialog() {
        val score = scoreProvider() ?: return
        val form = form()
        val labels = arrayOf(context.getString(R.string.print_tracks), context.getString(R.string.display_staves), context.getString(R.string.edit_label_bar), context.getString(R.string.reader_tracks), context.getString(R.string.practice_tab_metronome), context.getString(R.string.edit_label_note))
        val selectors = Array(6) { Spinner(context) }
        for (index in selectors.indices) {
            addLabel(form, labels[index]); selectors[index].contentDescription = labels[index]
            form.addView(selectors[index], LinearLayout.LayoutParams(-1, dp(46)))
        }
        addLabel(form, context.getString(R.string.edit_fret_label, MAX_FRET))
        val fret = field(context.getString(R.string.edit_fret), "0", true); form.addView(fret)
        val description = TextView(context).apply { textSize = 12f; setPadding(0, dp(10), 0, dp(8)) }
        form.addView(description)
        val scroll = ScrollView(context).apply { addView(form) }
        val dialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.edit_fret_title)).setView(scroll)
            .setPositiveButton(context.getString(R.string.common_apply), null).setNegativeButton(context.getString(R.string.common_cancel), null).create()

        fun address() = NoteAddress(
            selectors[0].selectedItemPosition, selectors[1].selectedItemPosition,
            selectors[2].selectedItemPosition, selectors[3].selectedItemPosition,
            selectors[4].selectedItemPosition, selectors[5].selectedItemPosition
        )
        fun selectedTrack() = score.tracks.toList().getOrNull(selectors[0].selectedItemPosition.coerceAtLeast(0))
        fun selectedStaff() = selectedTrack()?.staves?.toList()?.getOrNull(selectors[1].selectedItemPosition.coerceAtLeast(0))
        fun selectedBar() = selectedStaff()?.bars?.toList()?.getOrNull(selectors[2].selectedItemPosition.coerceAtLeast(0))
        fun selectedVoice() = selectedBar()?.voices?.toList()?.getOrNull(selectors[3].selectedItemPosition.coerceAtLeast(0))
        fun selectedBeat() = selectedVoice()?.beats?.toList()?.getOrNull(selectors[4].selectedItemPosition.coerceAtLeast(0))

        fun refreshDescription() {
            try {
                val (staff, note) = resolveNote(score, address())
                requireEditable(staff, note)
                fret.setText(note.fret.toInt().toString())
                val stringNumber = (staff.tuning.length - note.string + 1).toInt()
                description.text = context.getString(R.string.edit_fret_description, stringNumber, note.fret.toInt())
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
            } catch (error: IllegalArgumentException) {
                description.text = error.userMessage(context, R.string.error_edit_failed)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            }
        }

        fun refreshFrom(start: Int) {
            for (level in start..5) {
                val items = when (level) {
                    0 -> score.tracks.toList().mapIndexed { i, item -> "${i + 1} · ${item.name.ifBlank { context.getString(R.string.print_tracks) }}" }
                    1 -> selectedTrack()?.staves?.toList()?.mapIndexed { i, item -> "${i + 1}${if (item.isPercussion) " · " + context.getString(R.string.edit_percussion) else ""}" } ?: emptyList()
                    2 -> selectedStaff()?.bars?.toList()?.mapIndexed { i, _ -> context.getString(R.string.resume_bar, i + 1) } ?: emptyList()
                    3 -> selectedBar()?.voices?.toList()?.mapIndexed { i, _ -> context.getString(R.string.track_number, i + 1) } ?: emptyList()
                    4 -> selectedVoice()?.beats?.toList()?.mapIndexed { i, item -> "${i + 1}${if (item.isRest || item.isEmpty) " · " + context.getString(R.string.edit_rest_or_empty) else ""}" } ?: emptyList()
                    else -> selectedBeat()?.notes?.toList()?.mapIndexed { i, item -> context.getString(R.string.edit_note_item, i + 1, ((selectedStaff()?.tuning?.length ?: 0.0) - item.string + 1).toInt(), item.fret.toInt()) } ?: emptyList()
                }
                selectors[level].isEnabled = items.isNotEmpty()
                selectors[level].adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item,
                    if (items.isEmpty()) listOf(context.getString(R.string.edit_no_items)) else items).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                selectors[level].setSelection(0, false)
            }
            refreshDescription()
        }

        dialog.setOnShowListener {
            selectors.forEachIndexed { index, spinner ->
                spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        if (index < 5) refreshFrom(index + 1) else refreshDescription()
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }
            refreshFrom(0)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = fret.text.toString().toIntOrNull()
                if (value == null) { notice(context.getString(R.string.edit_error_valid_fret)); return@setOnClickListener }
                try { updateFret(address(), value); dialog.dismiss() }
                catch (error: IllegalArgumentException) { notice(error.userMessage(context, R.string.error_edit_failed)) }
            }
        }
        dialog.show()
    }

    companion object {
        internal const val MAX_CLIPBOARD_BARS = 16
        internal val EDITABLE_DURATIONS = listOf(Duration.Whole, Duration.Half, Duration.Quarter, Duration.Eighth,
            Duration.Sixteenth, Duration.ThirtySecond, Duration.SixtyFourth)
        const val HISTORY_LIMIT = 20
        const val MAX_FRET = 36
        fun writtenPitch(note: Note) = (note.octave * 12 + note.tone).toInt()
        private val INPUT_DYNAMICS = listOf(DynamicValue.PPP, DynamicValue.PP, DynamicValue.P, DynamicValue.MP,
            DynamicValue.MF, DynamicValue.F, DynamicValue.FF, DynamicValue.FFF)
        private const val MAX_TEXT_LENGTH = 1024
        private const val RECORDING_HISTORY_BYTES = 48 * 1024 * 1024
    }
}
