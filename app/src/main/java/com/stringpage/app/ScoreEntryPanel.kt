@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.model.Beat
import alphaTab.model.Clef
import alphaTab.model.MasterBar
import alphaTab.model.Note
import alphaTab.model.Score
import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

internal class ScoreEntryPanel(
    private val activity: Activity,
    private val editor: BasicScoreEditor,
    private val score: () -> Score?,
    private val activeTrack: () -> Int,
    private val currentBar: () -> Int,
    private val chooseMidi: () -> Unit,
    private val clearMidiGesture: () -> Unit,
    private val exit: () -> Unit,
    private val exportGp: () -> Unit,
    private val revealSelection: () -> Unit,
    private val selectionChanged: () -> Unit = {}
) {
    internal data class Selection(val beat: BasicScoreEditor.BeatAddress, val string: Int, val note: Int? = null)
    private var selected: Selection? = null
    private var ready = false
    private var compact = false
    private var selectOnOpen = false
    private var midiPort: String? = null
    private var finishedMidiEntry = false
    private val midiQueue = ArrayDeque<List<MidiAttack>>()
    private val label = text(activity.getString(R.string.entry_hint), 13f).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val keyboard = ScoreTouchKeyboard(activity, ::writeFret, ::writePitch)
    private val stayOnBeat = CheckBox(activity).apply {
        text = activity.getString(R.string.entry_stay_on_beat)
        setOnCheckedChangeListener { _, _ -> cancelMidiInput() }
    }
    private val undo = button(activity.getString(R.string.menu_undo)) { edit { editor.undo() } }
    private val redo = button(activity.getString(R.string.menu_redo)) { edit { editor.redo() } }
    private val previous = button(activity.getString(R.string.entry_previous_beat)) { move(-1) }
    private val next = button(activity.getString(R.string.entry_next_beat)) { move(1) }
    private val voice = button(activity.getString(R.string.reader_tracks)) { chooseVoice() }
    private val staffButton = button(activity.getString(R.string.display_staves)) { chooseStaff() }
    private val string = button(activity.getString(R.string.entry_choose_string)) { selectString() }
    private val fret = button(activity.getString(R.string.edit_enter_fret), primary = true) { toggleKeyboard() }
    private val rhythm = button(activity.getString(R.string.entry_duration)) { chooseDuration() }
    private val technique = button(activity.getString(R.string.entry_technique)) { chooseTechnique() }
    private val remove = button(activity.getString(R.string.entry_delete_note)) { selectedNoteAddress()?.let { edit { editor.removeNote(it) } } }
    private val rest = button(activity.getString(R.string.entry_rest)) { selected?.let { current -> edit { editor.clearBeat(current.beat) } } }
    private val copy = button(activity.getString(R.string.entry_copy_bars)) { copyBars() }
    private val paste = button(activity.getString(R.string.entry_paste)) { pasteBars() }
    private val structure = button(activity.getString(R.string.entry_score_settings)) { showStructure() }
    private val export = button(activity.getString(R.string.project_export_gp), action = exportGp)
    private val midi = button("MIDI", action = chooseMidi)
    val view = column().apply {
        visibility = View.GONE
        setPadding(dp(10), dp(5), dp(10), dp(6))
        setBackgroundColor(AppUi.panel)
        addView(row().apply {
            addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            addView(structure)
            addView(export)
            addView(button(activity.getString(R.string.common_done)) { exit() })
        })
        addView(scrollingRow(fret, string, staffButton, voice, rhythm, technique, remove, rest))
        addView(scrollingRow(previous, next, midi, stayOnBeat, undo, redo, copy, paste))
        addView(keyboard.view, LinearLayout.LayoutParams(-1, -2))
    }

    val isOpen get() = view.visibility == View.VISIBLE
    val isKeyboardOpen get() = isOpen && keyboard.isOpen

    fun closeKeyboard(): Boolean {
        if (!keyboard.isOpen) return false
        keyboard.close()
        refresh()
        return true
    }

    fun setCompact(value: Boolean) {
        compact = value
        keyboard.setCompact(value)
    }

    fun open() {
        view.visibility = View.VISIBLE
        selectOnOpen = true
        refresh()
    }

    internal fun saveSelection() = selected

    internal fun resolvedSelection(): Pair<Beat, Note?>? = selected?.let { current ->
        resolve(current.beat)?.let { it to selectedNote(current) }
    }

    internal fun restoreSelection(selection: Selection?) {
        selectOnOpen = false
        selected = selection
        refresh()
    }

    fun close() {
        view.visibility = View.GONE
        keyboard.close()
        selectOnOpen = false
        selected = null
        cancelMidiInput()
        selectionChanged()
    }

    fun resetSelection(selectFirst: Boolean = false) {
        selected = null
        selectOnOpen = selectFirst
        keyboard.close()
        cancelMidiInput()
        refresh()
    }

    fun applyBarEdit(edit: ScoreStructure.BarEdit) {
        cancelMidiInput()
        val selection = selected ?: return
        selected = edit.map(selection.beat.bar)?.let { selection.copy(beat = selection.beat.copy(bar = it)) }
    }

    fun applyTrackEdit(edit: ScoreStructure.TrackEdit) {
        cancelMidiInput()
        val selection = selected ?: return
        selected = edit.map(selection.beat.track)?.let { selection.copy(beat = selection.beat.copy(track = it)) }
    }

    fun setReady(value: Boolean) {
        ready = value
        if (isOpen) {
            refresh()
            if (value && midiQueue.isNotEmpty()) view.post(::drainMidi)
        }
    }

    fun cancelMidiInput() {
        midiQueue.clear()
        finishedMidiEntry = false
        clearMidiGesture()
    }

    fun setMidiPort(name: String?) {
        midiPort = name
        cancelMidiInput()
        midi.text = if (name == null) "MIDI" else activity.getString(R.string.entry_midi_connected)
        midi.contentDescription = if (name == null) activity.getString(R.string.entry_midi_choose) else activity.getString(R.string.entry_midi_connected_description, name)
    }

    fun offerMidi(chord: List<MidiAttack>) {
        if (!isOpen || midiPort == null || finishedMidiEntry || !view.hasWindowFocus()) return
        if (midiQueue.size >= 24) {
            message(activity.getString(R.string.entry_midi_busy))
            return
        }
        midiQueue.addLast(chord)
        drainMidi()
    }

    private fun drainMidi() {
        if (!ready || !isOpen || midiQueue.isEmpty() || midiPort == null || !view.hasWindowFocus()) return
        if (selected == null) {
            val staff = currentStaff()
            val bar = staff?.bars?.toList()?.getOrNull(currentBar().coerceAtLeast(0))
            val beat = bar?.voices?.firstOrNull()?.beats?.firstOrNull()
            if (beat != null) select(beat, byMidi = true)
        }
        val location = selected
        if (location == null || percussionSelected()) {
            midiQueue.clear()
            message(activity.getString(if (location == null) R.string.entry_choose_beat else R.string.entry_percussion_read_only))
            return
        }
        val chord = midiQueue.removeFirst()
        if (!edit { editor.putMidiChord(location.beat, chord, location.string) }) {
            midiQueue.clear()
            return
        }
        if (!stayOnBeat.isChecked && !move(1, byMidi = true)) {
            midiQueue.clear()
            finishedMidiEntry = true
            message(activity.getString(R.string.entry_end_of_voice))
        } else if (ready && midiQueue.isNotEmpty()) view.post(::drainMidi)
    }

    fun tap(beat: Beat, note: Note?) {
        if (!ready || !select(beat, note) || note == null || keyboard.isOpen || percussionSelected()) return
        if (note.isStringed) enterFret(direct = true) else enterPitch()
    }

    /** Long press or secondary click: target the pressed beat, if any, then open score settings. */
    fun openSettings(beat: Beat?, note: Note?) {
        if (!isOpen) return
        if (!ready) { message(activity.getString(R.string.entry_score_updating)); return }
        if (beat != null) select(beat, note)
        showStructure()
    }

    private fun select(beat: Beat, note: Note? = null, keepString: Boolean = false, byMidi: Boolean = false): Boolean {
        if (!isOpen || beat.voice.bar.staff.track.score !== score()) return false
        if (!byMidi) cancelMidiInput()
        val bar = beat.voice.bar
        val staff = bar.staff
        val address = BasicScoreEditor.BeatAddress(staff.track.index.toInt(), staff.index.toInt(), bar.index.toInt(),
            beat.voice.index.toInt(), beat.index.toInt())
        if (staff.isPercussion) {
            // Drum beats can be selected to target bars and navigate; their notes stay read-only.
            val noteIndex = note?.let { beat.notes.toList().indexOf(it).takeIf { index -> index >= 0 } }
            if (selected?.beat != address) keyboard.clearDigits()
            keyboard.close()
            selected = Selection(address, 0, noteIndex)
            refresh()
            return true
        }
        val hit = note?.takeIf { it.isStringed } ?: beat.notes.firstOrNull { it.isStringed }
        val stringNumber = if (keepString) selected?.string ?: staff.tuning.length.toInt()
        else hit?.string?.toInt() ?: selected?.string ?: staff.tuning.length.toInt()
        val count = staff.tuning.length.toInt()
        val noteIndex = note?.let { beat.notes.toList().indexOf(it).takeIf { index -> index >= 0 } }
        val before = selected
        selected = Selection(address, if (count == 0) 0 else stringNumber.coerceIn(1, count), noteIndex)
        if (before != selected) keyboard.clearDigits()
        if (keyboard.isOpen && before?.beat?.staff != address.staff) openKeyboard(beat, note)
        refresh()
        return true
    }

    fun refresh() {
        if (ready && isOpen && selectOnOpen) {
            selectOnOpen = false
            val beat = currentStaff()?.bars?.toList()?.getOrNull(currentBar())?.voices?.firstOrNull()?.beats?.firstOrNull()
            if (beat != null && select(beat)) return
        }
        val current = selected
        val beat = current?.let { resolve(it.beat) }
        val stringed = (current?.string ?: 0) > 0
        val percussion = beat?.voice?.bar?.staff?.isPercussion == true
        val note = current?.let(::selectedNote)?.takeUnless { percussion }
        if (beat == null) {
            selected = null
            keyboard.close()
            label.text = activity.getString(R.string.entry_hint)
            voice.text = activity.getString(R.string.reader_tracks)
        } else {
            val lane = current.beat.voice + 1
            val suffix = if (percussion) activity.getString(R.string.entry_percussion_read_only)
            else if (stringed) {
                val number = beat.voice.bar.staff.tuning.length.toInt() - current.string + 1
                val fret = note?.let { activity.getString(R.string.keypad_fret_value, it.fret.toInt()) } ?: activity.getString(R.string.entry_no_note)
                string.text = activity.getString(R.string.entry_string_number, number)
                activity.getString(R.string.entry_string_fret, number, fret)
            } else if (note != null) pitchLabel(BasicScoreEditor.writtenPitch(note))
            else if (beat.notes.length > 0) activity.getString(R.string.entry_note_count, beat.notes.length.toInt()) else activity.getString(R.string.entry_rest)
            label.text = activity.getString(R.string.entry_position, current.beat.bar + 1, lane, current.beat.beat + 1, suffix)
            voice.text = activity.getString(R.string.track_number, lane)
        }
        for (button in listOf(previous, next)) enable(button, ready && beat != null)
        val staff = currentStaff()
        string.visibility = if (staff != null && staff.tuning.length == 0.0) View.GONE else View.VISIBLE
        staffButton.visibility = if ((staff?.track?.staves?.length ?: 0.0) > 1.0) View.VISIBLE else View.GONE
        staffButton.text = activity.getString(R.string.entry_staff_number, (staff?.index?.toInt() ?: 0) + 1)
        enable(staffButton, ready)
        fret.text = when {
            keyboard.isOpen -> activity.getString(R.string.entry_hide_keyboard)
            staff != null && staff.tuning.length == 0.0 -> activity.getString(R.string.edit_enter_pitch)
            else -> activity.getString(R.string.edit_enter_fret)
        }
        // A drum beat is selectable for navigation and score settings only.
        val writable = ready && beat != null && !percussion
        enable(fret, keyboard.isOpen || writable)
        enable(string, writable && stringed)
        keyboard.updateReady(writable)
        enable(rhythm, writable && beat?.isEmpty == false)
        for (button in listOf(technique, remove)) enable(button, writable && note != null)
        enable(rest, writable && (beat?.notes?.length ?: 0.0) > 0)
        enable(undo, ready && editor.canUndo)
        enable(redo, ready && editor.canRedo)
        enable(structure, ready && score() != null)
        enable(export, ready && score() != null)
        enable(midi, score() != null)
        enable(copy, writable)
        enable(paste, writable && editor.hasClipboard)
        enable(voice, ready && currentStaff()?.isPercussion == false)
        selectionChanged()
    }

    private fun percussionSelected() = selected?.let { resolve(it.beat) }?.voice?.bar?.staff?.isPercussion == true

    private fun currentStaff(): alphaTab.model.Staff? {
        val address = selected?.beat
        return score()?.tracks?.toList()?.getOrNull(address?.track ?: activeTrack())
            ?.staves?.toList()?.getOrNull(address?.staff ?: 0)
    }

    private fun chooseVoice() {
        val staff = currentStaff() ?: return
        val current = selected
        val bar = (current?.beat?.bar ?: currentBar()).coerceIn(0, staff.bars.length.toInt() - 1)
        val index = staff.track.index.toInt()
        val staffIndex = staff.index.toInt()
        val measure = staff.bars[bar]
        val at = current?.let { resolve(it.beat)?.playbackStart } ?: 0.0
        val options = (0 until ScoreStructure.MAX_VOICES).map { lane ->
            val inactive = lane >= measure.voices.length || measure.voices[lane].isEmpty
            activity.getString(if (inactive) R.string.entry_voice_enable else R.string.entry_voice, lane + 1)
        }
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_voices_title, bar + 1))
            .setSingleChoiceItems(options.toTypedArray(), current?.beat?.voice ?: 0) { dialog, lane ->
                if (lane < measure.voices.length && !measure.voices[lane].isEmpty ||
                    edit { editor.enableVoice(index, staffIndex, bar, lane) }) {
                    val beats = score()?.tracks?.get(index)?.staves?.get(staffIndex)?.bars?.get(bar)
                        ?.voices?.get(lane)?.beats?.toList().orEmpty()
                    val beat = beats.lastOrNull { it.playbackStart <= at } ?: beats.firstOrNull()
                    if (beat != null) select(beat, keepString = true)
                    dialog.dismiss()
                }
            }.setNegativeButton(activity.getString(R.string.common_cancel), null).show()
    }

    private fun chooseStaff() {
        val staff = currentStaff() ?: return
        val current = selected
        val track = staff.track
        val barIndex = (current?.beat?.bar ?: currentBar()).coerceIn(0, staff.bars.length.toInt() - 1)
        val at = current?.let { resolve(it.beat)?.playbackStart } ?: 0.0
        val items = track.staves.toList().mapIndexed { index, target ->
            val clef = when (target.bars[barIndex].clef) {
                Clef.G2 -> activity.getString(R.string.entry_clef_treble)
                Clef.F4 -> activity.getString(R.string.entry_clef_bass)
                else -> ""
            }
            activity.getString(R.string.entry_staff_item, index + 1) + clef.takeIf(String::isNotEmpty)?.let { " · $it" }.orEmpty()
        }
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_choose_staff))
            .setSingleChoiceItems(items.toTypedArray(), staff.index.toInt()) { dialog, index ->
                val voices = track.staves[index].bars[barIndex].voices.toList()
                val lane = voices.getOrNull(current?.beat?.voice ?: 0)?.takeUnless { it.isEmpty } ?: voices.firstOrNull()
                val beat = lane?.beats?.lastOrNull { it.playbackStart <= at } ?: lane?.beats?.firstOrNull()
                if (beat != null && select(beat)) revealSelection()
                dialog.dismiss()
            }.setNegativeButton(activity.getString(R.string.common_cancel), null).show()
    }

    private fun showStructure() {
        val loaded = score() ?: return
        val address = selected?.beat
        val barCount = loaded.masterBars.length.toInt()
        val bar = (address?.bar ?: currentBar()).coerceIn(0, barCount - 1)
        val track = address?.track ?: activeTrack()
        val staff = address?.staff ?: 0
        val currentStaff = loaded.tracks[track].staves[staff]
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            activity.getString(R.string.entry_insert_before, bar + 1) to { edit { editor.insertBar(bar) } },
            activity.getString(R.string.entry_insert_after, bar + 1) to { edit { editor.insertBar(bar + 1) } },
            activity.getString(R.string.entry_append_bar) to { edit { editor.appendBar() } },
            activity.getString(R.string.entry_add_track) to { chooseInstrument() },
            activity.getString(R.string.entry_bar_tempo, bar + 1) to { chooseBarTempo(loaded, bar) },
            activity.getString(R.string.entry_bar_meter, bar + 1) to { chooseBarMeter(loaded.masterBars[bar], bar) },
            activity.getString(R.string.entry_bar_repeat, bar + 1) to { chooseRepeatMarks(loaded.masterBars[bar], bar) }
        )
        // The first bar always opens a system, so it has no break to toggle.
        if (bar > 0) {
            val forced = bar in ScoreStructure.lineBreaks(loaded)
            actions.add(activity.getString(if (forced) R.string.entry_line_break_clear else R.string.entry_line_break_set, bar + 1) to {
                edit { editor.setLineBreak(bar, !forced) }
            })
        }
        if (barCount > 1) actions.add(activity.getString(R.string.entry_delete_bar, bar + 1) to { confirmDeleteBar(loaded, bar) })
        if (loaded.tracks.length > 1) actions.add(activity.getString(R.string.entry_delete_track) to { confirmDeleteTrack(loaded, track) })
        if (!currentStaff.isPercussion && currentStaff.tuning.length > 0) {
            actions.add(activity.getString(R.string.entry_tuning) to { chooseTuning(track, staff, currentStaff) })
        }
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_score_settings))
            .setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }
            .setNegativeButton(activity.getString(R.string.common_cancel), null).show()
    }

    private fun chooseBarMeter(measure: MasterBar, bar: Int) {
        val beats = numberField(measure.timeSignatureNumerator.toInt(), activity.getString(R.string.entry_meter_beats))
        val unit = numberField(measure.timeSignatureDenominator.toInt(), activity.getString(R.string.entry_meter_unit))
        numberDialog(activity.getString(R.string.entry_bar_meter, bar + 1), activity.getString(R.string.entry_meter_help), listOf(beats, unit)) {
            val numerator = beats.text.toString().toIntOrNull() ?: 0
            val denominator = unit.text.toString().toIntOrNull() ?: 0
            editor.setBarMeter(bar, ScoreStructure.Meter(numerator, denominator))
        }
    }

    private fun confirmDeleteTrack(score: Score, index: Int) {
        val name = score.tracks[index].name.ifBlank { activity.getString(R.string.edit_track_number, index + 1) }
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.project_delete_title, name))
            .setMessage(activity.getString(R.string.entry_delete_track_message))
            .setNegativeButton(activity.getString(R.string.common_cancel), null)
            .setPositiveButton(activity.getString(R.string.common_delete)) { _, _ -> edit { editor.deleteTrack(index) } }.show()
    }

    private fun confirmDeleteBar(score: Score, bar: Int) {
        val syncCount = score.masterBars[bar].syncPoints?.length?.toInt() ?: 0
        val confirmation = buildString {
            append(activity.getString(R.string.entry_delete_bar_message))
            if (syncCount > 0) append("\n").append(activity.getString(R.string.entry_delete_bar_sync, syncCount))
        }
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_delete_bar_title, bar + 1))
            .setMessage(confirmation).setNegativeButton(activity.getString(R.string.common_cancel), null)
            .setPositiveButton(activity.getString(R.string.common_delete)) { _, _ -> edit { editor.deleteBar(bar) } }.show()
    }

    private fun chooseInstrument() {
        val instruments = ScoreStructure.Instrument.entries
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_add_track))
            .setItems(instruments.map { it.label }.toTypedArray()) { _, index ->
                edit { editor.addTrack(instruments[index]) }
            }.setNegativeButton(activity.getString(R.string.common_cancel), null).show()
    }

    private fun chooseBarTempo(loaded: Score, bar: Int) {
        val current = loaded.masterBars[bar].tempoAutomations.firstOrNull { it.ratioPosition == 0.0 }?.value
            ?: loaded.masterBars.toList().take(bar).asReversed()
                .firstNotNullOfOrNull { it.tempoAutomations.maxByOrNull { event -> event.ratioPosition }?.value }
            ?: loaded.tempo
        val bpm = numberField(current.toInt(), "BPM")
        numberDialog(activity.getString(R.string.entry_bar_tempo, bar + 1), activity.getString(R.string.entry_tempo_help), listOf(bpm)) {
            val value = bpm.text.toString().toIntOrNull()
            require(value != null) { activity.getString(R.string.entry_tempo_error) }
            editor.setBarTempo(bar, value)
        }
    }

    private fun chooseRepeatMarks(measure: MasterBar, bar: Int) {
        val repeat = ScoreStructure.RepeatMarks(measure)
        val start = CheckBox(activity).apply {
            text = activity.getString(R.string.entry_repeat_start)
            isChecked = repeat.start
        }
        val passes = numberField(repeat.count, activity.getString(R.string.entry_repeat_passes))
        val endings = (1..MasterBar.MaxAlternateEndings.toInt()).map { number ->
            CheckBox(activity).apply {
                text = activity.getString(R.string.entry_ending, number)
                isChecked = (repeat.endings and (1 shl (number - 1))) != 0
            }
        }
        val form = column().apply {
            isFocusableInTouchMode = true
            setPadding(dp(20), dp(6), dp(20), dp(12))
            addView(start)
            addView(text(activity.getString(R.string.entry_repeat_passes_help), 13f))
            addView(passes)
            addView(text(activity.getString(R.string.entry_endings_help), 13f))
            for (pair in endings.chunked(2)) addView(row().apply {
                for (choice in pair) addView(choice, LinearLayout.LayoutParams(0, dp(42), 1f))
            })
        }
        val dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_bar_repeat, bar + 1))
            .setView(ScrollView(activity).apply { addView(form) })
            .setNegativeButton(activity.getString(R.string.common_cancel), null).setPositiveButton(activity.getString(R.string.common_apply), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (edit {
                    val count = requireNotNull(passes.text.toString().toIntOrNull()) { activity.getString(R.string.entry_repeat_passes_error) }
                    val mask = endings.withIndex().sumOf { (index, choice) -> if (choice.isChecked) 1 shl index else 0 }
                    editor.setRepeatMarks(bar, ScoreStructure.RepeatMarks(start.isChecked, count, mask))
                }) dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun chooseTuning(track: Int, staff: Int, current: alphaTab.model.Staff) {
        val strings = current.tuning.mapIndexed { index, pitch -> numberField(pitch.toInt(), activity.getString(R.string.entry_string_number, index + 1)) }
        val capo = numberField(current.capo.toInt(), activity.getString(R.string.entry_capo))
        numberDialog(activity.getString(R.string.entry_tuning), activity.getString(R.string.entry_tuning_help), strings + capo) {
            val tuning = strings.map { requireNotNull(it.text.toString().toIntOrNull()) { activity.getString(R.string.entry_tuning_error) } }
            val capoFret = requireNotNull(capo.text.toString().toIntOrNull()) { activity.getString(R.string.entry_capo_error) }
            editor.setTuning(track, staff, tuning, capoFret)
        }
    }

    private fun numberField(value: Int, hint: String) = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setText(value.toString())
        setSelectAllOnFocus(true)
        this.hint = hint
    }

    private fun numberDialog(title: String, instructions: String, fields: List<EditText>, change: () -> Boolean) {
        val form = column().apply {
            setPadding(dp(20), dp(6), dp(20), dp(12))
            isFocusableInTouchMode = true
            addView(text(instructions, 14f))
            for (field in fields) {
                val label = text(field.hint.toString(), 13f)
                field.id = View.generateViewId()
                label.labelFor = field.id
                addView(label)
                addView(field)
            }
        }
        val scroll = ScrollView(activity).apply { addView(form) }
        val dialog = AlertDialog.Builder(activity).setTitle(title).setView(scroll)
            .setNegativeButton(activity.getString(R.string.common_cancel), null).setPositiveButton(activity.getString(R.string.common_apply), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (edit(change)) dialog.dismiss() }
        }
        dialog.show()
    }

    private fun copyBars() {
        val address = selected?.beat ?: return
        val barCount = resolve(address)?.voice?.bar?.staff?.bars?.length?.toInt() ?: return
        val lengths = (1..minOf(BasicScoreEditor.MAX_CLIPBOARD_BARS, barCount - address.bar)).toList()
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_copy_title, address.bar + 1))
            .setItems(lengths.map { activity.resources.getQuantityString(R.plurals.entry_bar_count, it, it) }.toTypedArray()) { _, index ->
                if (edit { editor.copyBars(address, lengths[index]); true }) message(activity.getString(R.string.entry_copied, lengths[index]))
            }.setNegativeButton(activity.getString(R.string.common_cancel), null).show()
    }

    private fun pasteBars() {
        val address = selected?.beat ?: return
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_paste_title, address.bar + 1))
            .setMessage(activity.getString(R.string.entry_paste_message))
            .setNegativeButton(activity.getString(R.string.common_cancel), null)
            .setPositiveButton(activity.getString(R.string.entry_paste)) { _, _ -> edit { editor.pasteBars(address) } }.show()
    }

    private fun selectString() {
        val current = selected ?: return
        val count = resolve(current.beat)?.voice?.bar?.staff?.tuning?.length?.toInt() ?: return
        AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_choose_string_title)).setSingleChoiceItems(
            (1..count).map { activity.getString(R.string.entry_string_number, it) }.toTypedArray(), count - current.string
        ) { dialog, index ->
            if (current.string != count - index) keyboard.clearDigits()
            selected = current.copy(string = count - index, note = null)
            refresh()
            dialog.dismiss()
        }.setNegativeButton(activity.getString(R.string.common_cancel), null).show()
    }

    private fun toggleKeyboard() {
        if (closeKeyboard()) return
        val (beat, note) = resolvedSelection() ?: return
        openKeyboard(beat, note)
        refresh()
        revealSelection()
    }

    private fun openKeyboard(beat: Beat, note: Note?) {
        val octave = note?.let { Math.floorDiv(BasicScoreEditor.writtenPitch(it), 12) - 1 }
            ?: if (beat.voice.bar.clef == Clef.F4) 3 else 4
        keyboard.open(beat.voice.bar.staff.tuning.length > 0.0, octave, compact)
    }

    private fun writeFret(value: Int): Boolean {
        val current = selected?.takeIf { it.string > 0 } ?: return false
        return writeAndAdvance { editor.putFret(current.beat, current.string, value) }
    }

    private fun writePitch(value: Int) {
        val current = selected?.takeIf { it.string == 0 } ?: return
        writeAndAdvance { editor.putWrittenPitch(current.beat, value) }
    }

    private fun writeAndAdvance(change: () -> Boolean): Boolean {
        if (!edit(change)) return false
        if (!stayOnBeat.isChecked && !move(1)) message(activity.getString(R.string.entry_end_of_score))
        return true
    }

    private fun enterFret(initialDigit: String? = null, direct: Boolean = false) {
        val current = selected ?: return
        if (current.string <= 0) return
        val note = selectedNote(current)
        val target = selectedNoteAddress()
        var value = initialDigit ?: note?.fret?.toInt()?.toString().orEmpty()
        var replace = initialDigit == null
        val readout = text(value.ifEmpty { "—" }, 24f).apply { gravity = Gravity.CENTER; minHeight = dp(46) }
        val keypad = column().apply { setPadding(dp(15), 0, dp(15), dp(10)); addView(readout) }
        fun digit(cap: String) {
            value = when {
                cap == activity.getString(R.string.keypad_backspace) -> value.dropLast(1)
                replace -> cap
                else -> (value + cap).take(2)
            }
            replace = false
            readout.text = value.ifEmpty { "—" }
        }
        for (caps in listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("0", activity.getString(R.string.keypad_backspace)))) {
            keypad.addView(row().apply {
                for (cap in caps) addView(button(cap) { digit(cap) }, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                    marginEnd = dp(4); bottomMargin = dp(4)
                })
            })
        }
        val stringNumber = resolve(current.beat)?.voice?.bar?.staff?.tuning?.length?.toInt()?.minus(current.string)?.plus(1)
        val builder = AlertDialog.Builder(activity).setTitle(if (direct) activity.getString(R.string.entry_edit_fret_title, stringNumber) else activity.getString(R.string.edit_enter_fret))
            .setView(keypad).setNegativeButton(activity.getString(R.string.common_cancel), null).setPositiveButton(if (direct) activity.getString(R.string.common_save) else activity.getString(R.string.keypad_commit), null)
        if (target != null) builder.setNeutralButton(activity.getString(R.string.entry_technique), null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            if (target != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { chooseTechnique() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val number = value.toIntOrNull()
                if (number == null || number !in 0..BasicScoreEditor.MAX_FRET) {
                    message(activity.getString(R.string.edit_error_fret_range, BasicScoreEditor.MAX_FRET))
                } else if (edit {
                    if (target == null) editor.putFret(current.beat, current.string, number)
                    else editor.updateFret(target, number)
                }) {
                    dialog.dismiss()
                    if (!direct && !stayOnBeat.isChecked) move(1)
                }
            }
        }
        dialog.setOnKeyListener { _, key, event ->
            if (event.action != KeyEvent.ACTION_DOWN) false
            else when {
                key == KeyEvent.KEYCODE_DEL -> { digit(activity.getString(R.string.keypad_backspace)); true }
                key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); true
                }
                event.unicodeChar.toChar() in '0'..'9' -> { digit(event.unicodeChar.toChar().toString()); true }
                else -> false
            }
        }
        dialog.show()
    }

    private fun enterPitch() {
        val current = selected ?: return
        val target = selectedNoteAddress() ?: return
        val note = selectedNote(current) ?: return
        var pitch = BasicScoreEditor.writtenPitch(note)
        val readout = text(pitchLabel(pitch), 26f).apply { gravity = Gravity.CENTER; minHeight = dp(54) }
        val form = column().apply { setPadding(dp(16), 0, dp(16), dp(8)); addView(readout) }
        for ((down, up, step) in listOf(Triple(activity.getString(R.string.entry_semitone_down), activity.getString(R.string.entry_semitone_up), 1), Triple(activity.getString(R.string.entry_octave_down), activity.getString(R.string.entry_octave_up), 12))) {
            form.addView(row().apply {
                for ((caption, offset) in listOf(down to -step, up to step)) {
                    addView(button(caption) {
                        pitch = (pitch + offset).coerceIn(0, 127)
                        readout.text = pitchLabel(pitch)
                    }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
                }
            })
        }
        val dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_edit_pitch)).setView(form)
            .setNeutralButton(activity.getString(R.string.entry_technique), null)
            .setNegativeButton(activity.getString(R.string.common_cancel), null).setPositiveButton(activity.getString(R.string.common_save), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { chooseTechnique() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (edit { editor.updatePitch(target, pitch) }) dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun pitchLabel(pitch: Int): String {
        return "${ScoreTouchKeyboard.NOTE_NAMES[pitch.mod(12)]}${Math.floorDiv(pitch, 12) - 1}"
    }

    private fun chooseDuration() {
        val current = selected ?: return
        val beat = resolve(current.beat) ?: return
        if (beat.hasTuplet) {
            message(activity.getString(R.string.entry_tuplet_note))
            return
        }
        if (!ScoreRhythm.isRegular(beat)) {
            message(activity.getString(R.string.entry_choose_regular))
            return
        }
        val durations = BasicScoreEditor.EDITABLE_DURATIONS
        val names = listOf(activity.getString(R.string.duration_whole), activity.getString(R.string.metronome_rhythm_half), activity.getString(R.string.metronome_rhythm_quarter), activity.getString(R.string.metronome_rhythm_eighth), activity.getString(R.string.metronome_rhythm_sixteenth), activity.getString(R.string.duration_32nd), activity.getString(R.string.duration_64th))
        val durationIndex = durations.indexOf(beat.duration)
        fun picker(description: String, options: List<String>, index: Int) = Spinner(activity).apply {
            contentDescription = description
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, options)
            setSelection(index)
        }
        val duration = picker(activity.getString(R.string.entry_base_duration), names, durationIndex.takeIf { it >= 0 } ?: 2)
        val dots = picker(activity.getString(R.string.entry_dots), listOf(activity.getString(R.string.entry_no_dot), activity.getString(R.string.entry_single_dot), activity.getString(R.string.entry_double_dot)), beat.dots.toInt())
        val form = column().apply {
            setPadding(dp(20), 0, dp(20), dp(10))
            addView(text(activity.getString(R.string.entry_base_duration), 13f))
            addView(duration, LinearLayout.LayoutParams(-1, dp(48)))
            addView(text(activity.getString(R.string.entry_dots), 13f))
            addView(dots, LinearLayout.LayoutParams(-1, dp(48)))
        }
        val canSplit = ScoreRhythm.tripletDuration(beat) != null
        val builder = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_beat_duration)).setView(form)
            .setNegativeButton(activity.getString(R.string.common_cancel), null).setPositiveButton(activity.getString(R.string.common_apply), null)
        if (canSplit) builder.setNeutralButton(activity.getString(R.string.edit_split_triplet), null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (edit { editor.updateDuration(current.beat, durations[duration.selectedItemPosition], dots.selectedItemPosition) }) dialog.dismiss()
            }
            if (canSplit) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (edit { editor.splitTriplet(current.beat) }) dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun chooseTechnique() {
        val current = selected ?: return
        val note = selectedNote(current) ?: return
        val target = selectedNoteAddress() ?: return
        val options = BasicScoreEditor.Technique.entries.filter { it.supports(note) }.groupBy { it.group }
        val rows = buildList<Pair<String, BasicScoreEditor.Technique?>> {
            for ((group, techniques) in options) {
                add(group.label to null)
                for (item in techniques) {
                    add((if (ScoreTechniques.isApplied(note, item)) activity.getString(R.string.entry_technique_applied, item.label) else item.label) to item)
                }
            }
        }
        val adapter = object : ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1, rows.map { it.first }) {
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = rows[position].second != null
        }
        val dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.entry_note_techniques)).setAdapter(adapter, null)
            .setNegativeButton(activity.getString(R.string.common_back), null).create()
        dialog.setOnShowListener {
            dialog.listView.setOnItemClickListener { _, _, index, _ ->
                val technique = rows[index].second
                if (technique != null && edit { editor.toggleTechnique(target, technique) }) dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun selectedNote(current: Selection): Note? {
        val notes = resolve(current.beat)?.notes?.toList() ?: return null
        val indexed = current.note?.let { notes.getOrNull(it) }
        return if (current.string > 0) {
            indexed?.takeIf { it.string.toInt() == current.string }
                ?: notes.firstOrNull { it.string.toInt() == current.string }
        } else indexed?.takeUnless { it.isStringed }
    }

    private fun selectedNoteAddress(): BasicScoreEditor.NoteAddress? {
        val current = selected ?: return null
        val note = selectedNote(current) ?: return null
        val beat = current.beat
        val index = note.beat.notes.toList().indexOf(note).takeIf { it >= 0 } ?: return null
        return BasicScoreEditor.NoteAddress(beat.track, beat.staff, beat.bar, beat.voice, beat.beat, index)
    }

    private fun move(step: Int, byMidi: Boolean = false): Boolean {
        val current = selected ?: return false
        val beat = resolve(current.beat) ?: return false
        val address = current.beat.copy(beat = current.beat.beat + step)
        val adjacent = resolve(address) ?: run {
            val otherBar = current.beat.bar + step
            val voice = beat.voice.bar.staff.bars.toList().getOrNull(otherBar)?.voices?.toList()?.getOrNull(address.voice)
                ?: return false
            resolve(address.copy(bar = otherBar, beat = if (step > 0) 0 else voice.beats.length.toInt() - 1)) ?: return false
        }
        if (!select(adjacent, keepString = true, byMidi = byMidi)) return false
        revealSelection()
        return true
    }

    fun handleKey(key: Int, event: KeyEvent): Boolean {
        if (!isOpen || !ready || event.repeatCount != 0) return false
        when {
            event.isCtrlPressed && key == KeyEvent.KEYCODE_Z -> edit { if (event.isShiftPressed) editor.redo() else editor.undo() }
            event.isCtrlPressed && key == KeyEvent.KEYCODE_Y -> edit { editor.redo() }
            selected == null || event.isCtrlPressed || event.isAltPressed -> return false
            percussionSelected() -> when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT -> move(-1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> move(1)
                else -> return false
            }
            keyboard.isOpen && selected?.string != 0 && key == KeyEvent.KEYCODE_DEL -> keyboard.deleteDigit()
            keyboard.isOpen && selected?.string != 0 && (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER) -> keyboard.commitFret()
            keyboard.isOpen && selected?.string != 0 && event.unicodeChar.toChar() in '0'..'9' ->
                keyboard.typeDigit(event.unicodeChar.toChar().toString())
            key == KeyEvent.KEYCODE_DPAD_LEFT -> move(-1)
            key == KeyEvent.KEYCODE_DPAD_RIGHT -> move(1)
            key == KeyEvent.KEYCODE_DEL -> selectedNoteAddress()?.let { edit { editor.removeNote(it) } }
            selected?.string == 0 -> if (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (selectedNoteAddress() == null) toggleKeyboard() else enterPitch()
            } else return false
            key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER -> enterFret()
            event.unicodeChar.toChar() in '0'..'9' -> enterFret(event.unicodeChar.toChar().toString())
            else -> return false
        }
        return true
    }

    private fun resolve(address: BasicScoreEditor.BeatAddress): Beat? = runCatching {
        score()?.tracks?.get(address.track)?.staves?.get(address.staff)?.bars?.get(address.bar)
            ?.voices?.get(address.voice)?.beats?.get(address.beat)
    }.getOrNull()

    private fun edit(change: () -> Boolean): Boolean {
        if (!ready) { message(activity.getString(R.string.entry_score_updating)); return false }
        return try { change(); keyboard.clearDigits(); refresh(); true }
        catch (error: IllegalArgumentException) { message(error.userMessage(activity, R.string.error_edit_note)); false }
    }

    private fun enable(button: Button, enabled: Boolean) { button.isEnabled = enabled; button.alpha = if (enabled) 1f else 0.42f }
    private fun scrollingRow(vararg controls: View) = HorizontalScrollView(activity).apply {
        isHorizontalScrollBarEnabled = true
        addView(row().apply {
            for ((index, control) in controls.withIndex()) addView(control, LinearLayout.LayoutParams(-2, dp(44)).apply {
                if (index > 0) marginStart = dp(5)
            })
        }, -2, -2)
    }
    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun text(value: String, size: Float) = TextView(activity).apply { text = value; textSize = size; setTextColor(AppUi.ink) }
    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(activity).apply {
        text = value; textSize = 13f; isAllCaps = false; typeface = AppUi.medium
        minimumHeight = dp(44); minHeight = dp(44); minimumWidth = 0; minWidth = 0
        setPadding(dp(10), 0, dp(10), 0)
        setTextColor(if (primary) AppUi.onAccent else AppUi.ink)
        background = AppUi.ripple(activity, if (primary) AppUi.accent else AppUi.control, 9)
        stateListAnimator = null
        setOnClickListener { action() }
    }
    private fun message(value: String) { Toast.makeText(activity, value, Toast.LENGTH_SHORT).show() }
    private fun dp(value: Int) = AppUi.dp(activity, value)
}
