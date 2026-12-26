@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import androidx.annotation.StringRes
import alphaTab.Settings
import alphaTab.collections.DoubleList
import alphaTab.model.Automation
import alphaTab.model.Bar
import alphaTab.model.Beat
import alphaTab.model.Clef
import alphaTab.model.Duration
import alphaTab.model.GraceType
import alphaTab.model.MasterBar
import alphaTab.model.Score
import alphaTab.model.Staff
import alphaTab.model.Track
import alphaTab.model.Tuning
import alphaTab.model.Voice
import com.stringpage.app.rse.GpRseProperties
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

internal object ScoreStructure {
    const val MAX_VOICES = 4

    sealed interface Edit {
        fun reverse(): Edit
    }

    sealed interface TimingEdit : Edit {
        fun map(old: Int): Int?
    }

    data object RepeatEdit : TimingEdit {
        override fun reverse() = this
        override fun map(old: Int) = old
    }

    data object MeterEdit : TimingEdit {
        override fun reverse() = this
        override fun map(old: Int) = old
    }

    data object RecordingEdit : Edit {
        override fun reverse() = this
    }

    data object RecordingSyncEdit : Edit {
        override fun reverse() = this
    }

    data class BarEdit(val index: Int, val inserted: Boolean) : TimingEdit {
        override fun reverse() = copy(inserted = !inserted)

        override fun map(old: Int): Int? = when {
            old < index -> old
            inserted -> old + 1
            old == index -> null
            else -> old - 1
        }
    }

    data class TrackEdit(val index: Int, val inserted: Boolean, val slot: Int) : Edit {
        override fun reverse() = copy(inserted = !inserted)

        fun map(old: Int): Int? = when {
            old < index -> old
            inserted -> old + 1
            old == index -> null
            else -> old - 1
        }
    }

    data class RepeatMarks(val start: Boolean, val count: Int, val endings: Int) {
        constructor(bar: MasterBar) : this(bar.isRepeatStart, bar.repeatCount.toInt(), bar.alternateEndings.toInt())
    }

    data class Meter(val beats: Int, val unit: Int) {
        init {
            require(beats in 1..32 && unit in setOf(1, 2, 4, 8, 16, 32, 64)) {
                appString(R.string.error_meter_range)
            }
        }
        val ticks get() = beats * (ScoreRhythm.WHOLE_TICKS / unit)
        override fun toString() = "$beats/$unit"
    }

    enum class Instrument(@StringRes private val labelRes: Int, val program: Int, val pitches: List<Int>, val clefs: List<Clef> = listOf(Clef.G2)) {
        STEEL(R.string.instrument_steel, 25, listOf(64, 59, 55, 50, 45, 40)),
        NYLON(R.string.instrument_nylon, 24, STEEL.pitches),
        ELECTRIC(R.string.instrument_electric, 27, STEEL.pitches),
        BASS(R.string.instrument_bass, 33, listOf(43, 38, 33, 28), listOf(Clef.F4)),
        PIANO(R.string.instrument_piano, 0, emptyList(), listOf(Clef.G2, Clef.F4)),
        VIOLIN(R.string.instrument_violin, 40, emptyList()),
        CELLO(R.string.instrument_cello, 42, emptyList(), listOf(Clef.F4)),
        STRINGS(R.string.instrument_strings, 48, emptyList());

        val label: String get() = appString(labelRes)
    }

    fun newScore(title: String, instrument: Instrument, bpm: Int, settings: Settings, meter: Meter = Meter(4, 4)): Score {
        val score = Score().apply { this.title = title.trim() }
        require(score.title.isNotEmpty() && score.title.length <= 120) { appString(R.string.error_title_length) }
        val bar = MasterBar().apply {
            timeSignatureNumerator = meter.beats.toDouble()
            timeSignatureDenominator = meter.unit.toDouble()
        }
        score.addMasterBar(bar)
        setTempo(bar, bpm)
        var beatId = 0.0
        addTrack(score, instrument) { beatId++ }
        score.finish(settings)
        return score
    }

    fun insertBar(score: Score, index: Int, nextBeatId: () -> Double) {
        val count = score.masterBars.length.toInt()
        require(index in 0..count) { appString(R.string.error_insert_bar_range) }
        val reference = (index - 1).coerceAtLeast(0)
        val previous = score.masterBars[reference]
        val measure = MasterBar().apply {
            timeSignatureNumerator = previous.timeSignatureNumerator
            timeSignatureDenominator = previous.timeSignatureDenominator
            timeSignatureCommon = previous.timeSignatureCommon
            tripletFeel = previous.tripletFeel
            beamingRules = previous.beamingRules
        }
        val rests = restDurations(measure)
        if (index == 0) {
            val events = previous.tempoAutomations
            for (event in events) if (event.ratioPosition == 0.0) measure.tempoAutomations.push(event)
            for (i in events.length.toInt() - 1 downTo 0) {
                if (events[i].ratioPosition == 0.0) events.splice(i.toDouble(), 1.0, emptyList())
            }
        }
        score.masterBars.splice(index.toDouble(), 0.0, listOf(measure))
        val edit = BarEdit(index, inserted = true)
        for (track in score.tracks) {
            remapLineBreaks(track, edit)
            for (staff in track.staves) {
                val preceding = staff.bars[reference]
                val priorSlots = if (index == 0) 1 else staff.bars[index - 1].voices.length.toInt()
                val followingSlots = if (index == count) priorSlots else staff.bars[index].voices.length.toInt()
                val restBar = makeRestBar(rests, preceding, maxOf(priorSlots, followingSlots, 1), nextBeatId)
                staff.bars.splice(index.toDouble(), 0.0, listOf(restBar))
            }
        }
    }

    fun deleteBar(score: Score, index: Int) {
        val count = score.masterBars.length.toInt()
        require(count > 1) { appString(R.string.error_keep_one_bar) }
        require(index in 0 until count) { appString(R.string.error_choose_bar_delete) }
        val removed = score.masterBars[index]
        val ahead = if (index + 1 < count) score.masterBars[index + 1] else null
        val prior = if (index > 0) score.masterBars[index - 1] else null
        val inheritedTempo = removed.tempoAutomations.maxByOrNull { it.ratioPosition }
        if (ahead != null && inheritedTempo != null && ahead.tempoAutomations.none { it.ratioPosition == 0.0 }) {
            inheritedTempo.ratioPosition = 0.0
            ahead.tempoAutomations.splice(0.0, 0.0, listOf(inheritedTempo))
        }
        // Keep a repeat attached to the remaining music in its original group.
        // A repeat contained entirely in the removed bar disappears with it.
        if (removed.isRepeatStart && !removed.isRepeatEnd && ahead != null && ahead.repeatGroup === removed.repeatGroup) {
            ahead.isRepeatStart = true
        }
        if (removed.isRepeatEnd && !removed.isRepeatStart && prior != null &&
            prior.repeatGroup === removed.repeatGroup && !prior.isRepeatEnd) {
            prior.repeatCount = removed.repeatCount
        }
        val edit = BarEdit(index, inserted = false)
        for (track in score.tracks) {
            remapLineBreaks(track, edit)
            for (staff in track.staves) {
                val cut = staff.bars[index]
                for (voice in cut.voices) for (beat in voice.beats) for (note in beat.notes) {
                    ScoreTechniques.detach(note)
                }
                staff.bars.splice(index.toDouble(), 1.0, emptyList())
            }
        }
        score.masterBars.splice(index.toDouble(), 1.0, emptyList())
    }

    private fun remapLineBreaks(track: Track, edit: BarEdit) {
        val remapped = track.lineBreaks?.mapNotNull { edit.map(it.toInt())?.toDouble() } ?: return
        track.lineBreaks = alphaTab.core.ecmaScript.Set(remapped)
    }

    /** Bars that start a new system in every track. alphaTab only breaks a
     * system when each rendered track asks for it, so edits apply to all tracks. */
    fun lineBreaks(score: Score): Set<Int> = score.tracks.toList()
        .map { track -> track.lineBreaks?.map { it.toInt() }?.toSet().orEmpty() }
        .reduceOrNull { shared, track -> shared intersect track }.orEmpty()

    fun setLineBreak(score: Score, index: Int, enabled: Boolean): Boolean {
        require(index in 1 until score.masterBars.length.toInt()) { appString(R.string.error_line_break_bar) }
        if ((index in lineBreaks(score)) == enabled) return false
        for (track in score.tracks) {
            if (enabled) track.addLineBreaks(index.toDouble())
            else track.lineBreaks?.delete(index.toDouble())
        }
        return true
    }

    fun addTrack(score: Score, instrument: Instrument, nextBeatId: () -> Double) {
        val breaks = lineBreaks(score)
        val used = score.tracks.flatMap { track ->
            listOf(track.playbackInfo.primaryChannel.toInt(), track.playbackInfo.secondaryChannel.toInt())
        }.toSet()
        val spare = (0..15).filter { it != 9 && it !in used }
        require(spare.size >= 2) { appString(R.string.error_midi_channels) }
        val rests = score.masterBars.map(::restDurations)
        val reference = score.tracks.firstOrNull()?.staves?.firstOrNull()
        val names = score.tracks.toList().map { it.name }.toSet()
        val trackName = generateSequence(1) { it + 1 }.map {
            if (it == 1) instrument.label else "${instrument.label} $it"
        }.first { it !in names }
        val track = Track().apply {
            name = trackName
            shortName = trackName.take(10)
            playbackInfo.program = instrument.program.toDouble()
            playbackInfo.primaryChannel = spare[0].toDouble()
            playbackInfo.secondaryChannel = spare[1].toDouble()
            ensureStaveCount(instrument.clefs.size.toDouble())
            // A track without the existing breaks would cancel them in the full score.
            for (bar in breaks) addLineBreaks(bar.toDouble())
        }
        score.addTrack(track)
        for ((staffIndex, staff) in track.staves.withIndex()) {
            staff.showTablature = instrument.pitches.isNotEmpty()
            staff.showStandardNotation = true
            if (instrument.pitches.isNotEmpty()) configureStrings(staff, instrument.pitches, 0)
            for ((index, durations) in rests.withIndex()) {
                val bar = makeRestBar(durations, reference?.bars?.get(index), 1, nextBeatId)
                bar.clef = instrument.clefs[staffIndex]
                staff.addBar(bar)
            }
        }
    }

    fun deleteTrack(score: Score, index: Int) {
        val count = score.tracks.length.toInt()
        require(count > 1) { appString(R.string.error_keep_one_track) }
        require(index in 0 until count) { appString(R.string.error_choose_track_delete) }
        GpRseProperties.removeAuthoredTrack(score, index)
        score.tracks.splice(index.toDouble(), 1.0, emptyList())
    }

    fun enableVoice(staff: Staff, bar: Int, voice: Int, nextBeatId: () -> Double): Boolean {
        require(!staff.isPercussion) { appString(R.string.error_choose_pitched_staff) }
        require(voice in 0 until MAX_VOICES && bar in 0 until staff.bars.length.toInt()) { appString(R.string.error_choose_voice_bar) }
        val target = staff.bars[bar]
        if (voice < target.voices.length && !target.voices[voice].isEmpty) return false
        val rests = restDurations(target.masterBar)
        for (measure in staff.bars) while (measure.voices.length <= voice) {
            addUnusedVoice(measure, nextBeatId)
        }
        val lane = target.voices[voice]
        lane.beats = alphaTab.collections.List()
        addRests(lane, rests, nextBeatId)
        return true
    }

    fun setTempo(bar: MasterBar, bpm: Int): Boolean {
        require(bpm in 20..400) { appString(R.string.error_tempo_range) }
        val events = bar.tempoAutomations
        val starts = events.toList().filter { it.ratioPosition == 0.0 }
        if (starts.size == 1 && starts[0].value == bpm.toDouble()) return false
        val event = starts.firstOrNull()
        if (event == null) {
            events.splice(0.0, 0.0, listOf(Automation.buildTempoAutomation(false, 0.0, bpm.toDouble(), 2.0)))
        } else {
            event.value = bpm.toDouble()
            for (i in events.length.toInt() - 1 downTo 0) {
                if (events[i] !== event && events[i].ratioPosition == 0.0) events.splice(i.toDouble(), 1.0, emptyList())
            }
        }
        return true
    }

    fun setMeter(score: Score, index: Int, meter: Meter, nextBeatId: () -> Double): Boolean {
        require(index in 0 until score.masterBars.length.toInt()) { appString(R.string.error_choose_valid_bar) }
        val bar = score.masterBars[index]
        if (bar.timeSignatureNumerator == meter.beats.toDouble() && bar.timeSignatureDenominator == meter.unit.toDouble()) return false
        require(!bar.isAnacrusis && !bar.isFreeTime) { appString(R.string.error_anacrusis_meter) }
        val oldTicks = bar.calculateDuration(false)
        val newTicks = meter.ticks
        require(oldTicks.isFinite() && oldTicks > 0.0) { appString(R.string.error_old_meter_invalid) }
        if (newTicks.toDouble() != oldTicks) {
            val anchors = bar.tempoAutomations.toList() + bar.syncPoints?.toList().orEmpty()
            require(anchors.all { it.ratioPosition * oldTicks <= newTicks + 0.0001 } &&
                bar.fermata?.entries()?.none { it.v0 >= newTicks } != false) {
                appString(R.string.error_meter_truncates_marks)
            }
            for (track in score.tracks) for (staff in track.staves) for (voice in staff.bars[index].voices) {
                if (voice.isEmpty) continue
                resizeVoice(voice, newTicks, nextBeatId)
            }
            for (anchor in anchors) anchor.ratioPosition = (anchor.ratioPosition * oldTicks / newTicks).coerceIn(0.0, 1.0)
        }
        bar.timeSignatureNumerator = meter.beats.toDouble()
        bar.timeSignatureDenominator = meter.unit.toDouble()
        bar.timeSignatureCommon = false
        bar.beamingRules = null
        return true
    }

    private fun resizeVoice(voice: Voice, ticks: Int, nextBeatId: () -> Double) {
        var keep = voice.beats.length.toInt()
        var end = voice.calculateDuration().roundToInt()
        if (voice.beats.singleOrNull()?.isFullBarRest == true) {
            require(ScoreRhythm.canReplaceRest(voice.beats[0])) { appString(R.string.error_meter_rest_marks) }
            keep = 0
            end = 0
        }
        while (end > ticks && keep > 0) {
            val rest = voice.beats[keep - 1]
            require(ScoreRhythm.canReplaceRest(rest)) { appString(R.string.error_meter_truncates_notes) }
            end -= ScoreRhythm.ticks(rest)
            keep--
        }
        require(end in 0..ticks) { appString(R.string.error_voice_incomplete) }
        val rests = ScoreRhythm.rests(voice, ticks - end, nextBeatId)
        voice.beats.splice(keep.toDouble(), voice.beats.length - keep, rests)
    }

    fun setRepeatMarks(score: Score, index: Int, marks: RepeatMarks): Boolean {
        require(index in 0 until score.masterBars.length.toInt()) { appString(R.string.error_choose_valid_bar) }
        require(marks.count == 0 || marks.count in 2..127) { appString(R.string.error_repeat_count) }
        val availableEndings = (1 shl MasterBar.MaxAlternateEndings.toInt()) - 1
        require(marks.endings in 0..availableEndings) { appString(R.string.error_ending_number) }
        val bar = score.masterBars[index]
        if (RepeatMarks(bar) == marks) return false
        bar.isRepeatStart = marks.start
        bar.repeatCount = marks.count.toDouble()
        bar.alternateEndings = marks.endings.toDouble()
        return true
    }

    fun validatePlaybackOrder(score: Score) {
        // Estimate an upper bound by multiplying the repeat counts over each
        // written bar. Separate sections don't multiply one another.
        val bars = score.masterBars.length.toInt()
        val changes = DoubleArray(bars + 1)
        for (bar in score.masterBars) if (bar.isRepeatEnd && bar.repeatCount > 1) {
            val end = bar.index.toInt()
            val start = (bar.repeatGroup.opening?.index?.toInt() ?: 0).coerceIn(0, end)
            val factor = ln(bar.repeatCount)
            changes[start] += factor
            changes[end + 1] -= factor
        }
        val budget = maxOf(100_000, bars * 16)
        var factor = 0.0
        var estimatedBars = 0.0
        for (index in 0 until bars) {
            factor += changes[index]
            estimatedBars += exp(factor)
            require(estimatedBars <= budget) { appString(R.string.error_repeat_too_long) }
        }
    }

    fun configureStrings(staff: Staff, pitches: List<Int>, capo: Int): Boolean {
        require(!staff.isPercussion && pitches.isNotEmpty() && pitches.all { it in 0..96 }) { appString(R.string.error_tuning_range) }
        require(staff.tuning.length == 0.0 || pitches.size == staff.tuning.length.toInt()) { appString(R.string.error_tuning_strings) }
        require(capo in 0..24) { appString(R.string.error_capo_range) }
        val currentPitches = staff.tuning.toList().map { it.toInt() }
        if (staff.capo == capo.toDouble() && currentPitches == pitches) return false
        if (currentPitches != pitches) {
            val values = DoubleList()
            pitches.forEach { values.push(it.toDouble()) }
            staff.stringTuning = Tuning("", values, Instrument.entries.any { it.pitches == pitches })
        }
        staff.capo = capo.toDouble()
        return true
    }

    private data class Rest(val duration: Duration, val dots: Double = 0.0, val tuplet: Pair<Double, Double>? = null)

    private fun restDurations(master: MasterBar): List<Rest> {
        if (master.isAnacrusis) {
            // Match the written pickup rhythm, including dotted beats and tuplets,
            // so a new rest voice can't lengthen the pickup in the other tracks.
            val index = master.index.toInt()
            val source = master.score.tracks.toList().asSequence()
                .flatMap { it.staves.toList().asSequence() }
                .flatMap { it.bars.toList().getOrNull(index)?.voices?.toList().orEmpty().asSequence() }
                .filter { !it.isEmpty }
                .maxByOrNull { it.calculateDuration() }
            if (source != null) return source.beats.toList()
                .filter { !it.isEmpty && it.graceType == GraceType.None }
                .map { beat ->
                    Rest(beat.duration, beat.dots,
                        if (beat.hasTuplet) beat.tupletNumerator to beat.tupletDenominator else null)
                }
                .takeIf { it.isNotEmpty() }
                ?: listOf(Rest(Duration.Quarter))
        }
        val denominator = master.timeSignatureDenominator.toInt()
        val numerator = master.timeSignatureNumerator.toInt()
        require(denominator in 1..64 && denominator.countOneBits() == 1 && numerator in 1..128) {
            appString(R.string.error_meter_rest_unsupported)
        }
        return buildList {
            var remaining = numerator * (64 / denominator)
            for (duration in BasicScoreEditor.EDITABLE_DURATIONS) {
                val units = 64 / duration.value.toInt()
                while (remaining >= units) {
                    add(Rest(duration))
                    remaining -= units
                }
            }
        }
    }

    private fun makeRestBar(rests: List<Rest>, keyFrom: Bar?, voiceCount: Int, nextBeatId: () -> Double): Bar {
        val bar = Bar().apply {
            if (keyFrom != null) {
                keySignature = keyFrom.keySignature
                keySignatureType = keyFrom.keySignatureType
                clef = keyFrom.clef
                clefOttava = keyFrom.clefOttava
            }
        }
        val voice = Voice()
        bar.addVoice(voice)
        addRests(voice, rests, nextBeatId)
        // The note renderer chains each voice to the same slot in the next bar.
        repeat(voiceCount - 1) { addUnusedVoice(bar, nextBeatId) }
        return bar
    }

    private fun addRests(voice: Voice, rests: List<Rest>, nextBeatId: () -> Double) {
        for (rest in rests) voice.addBeat(Beat().apply {
            id = nextBeatId()
            duration = rest.duration
            dots = rest.dots
            rest.tuplet?.let { (numerator, denominator) ->
                tupletNumerator = numerator
                tupletDenominator = denominator
            }
            isEmpty = false
        })
    }

    private fun addUnusedVoice(bar: Bar, nextBeatId: () -> Double) {
        val voice = Voice()
        bar.addVoice(voice)
        voice.addBeat(Beat().apply { id = nextBeatId(); isEmpty = true })
    }
}
