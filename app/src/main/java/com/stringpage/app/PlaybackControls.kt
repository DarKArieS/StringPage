@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.AlphaTabApiBase
import alphaTab.AlphaTabView
import alphaTab.midi.ControlChangeEvent
import alphaTab.midi.ControllerType
import alphaTab.midi.MidiFile
import alphaTab.model.Score
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * Practice settings for the synthesized score. Full-band recordings are never presented as stems.
 * Call reset(newScore) when accepting a new score, then reapply() from every playerReady event.
 * Mixing metadata is written to the score; practice transposition/metronome/count-in are not edits.
 */
class PlaybackControls(
    private val context: Context,
    private val apiProvider: () -> AlphaTabApiBase<AlphaTabView>,
    private val isSynthesizer: () -> Boolean,
    private val switchToSynthesizer: () -> Unit,
    private val beforeMixChange: () -> Unit = {},
    private val afterMixChange: () -> Unit = {},
    private val onMixSessionEnded: () -> Unit = {},
    private val externalPlaybackDescription: () -> String = { context.getString(R.string.mix_external_note) },
    private val documentKey: () -> String? = { null },
    private val reloadTone: () -> Boolean = { false },
    private val liveGuitarTracks: () -> Set<Int> = { emptySet() },
    private val openAmp: (Int) -> Unit = {},
    private val trackSlot: (Int) -> Int = { it },
    private val onMetronomeUiChange: () -> Unit = {},
    /** Whether a recording plays with the score mixed in beside it, which the track settings then shape. */
    private val recordingMix: () -> Boolean = { false },
    /** Called after a change that the score mixed in beside a recording has to be prepared again for. */
    private val onVoiceChange: () -> Unit = {}
) {
    data class TrackMix(val volume: Double, val muted: Boolean, val solo: Boolean)
    data class Snapshot(
        val tracks: List<TrackMix>,
        val transposition: Int,
        val metronomeEnabled: Boolean,
        val metronomeVolume: Double,
        val countInEnabled: Boolean,
        val customMetronomeBpm: Int? = null,
        val metronomeRhythm: MetronomeRhythm = MetronomeRhythm.Meter
    )

    private var score: Score? = null
    private var toneMidi: PracticeToneMidi? = null
    private val tonePrefs by lazy { context.getSharedPreferences("practice-guitar-tones", Context.MODE_PRIVATE) }
    private var toneDocument: String? = null
    private val tones = mutableListOf<GuitarTone>()
    private val sessionTones = mutableMapOf<Int, GuitarTone>()
    private val tracks = mutableListOf<TrackMix>()
    private var transposition = 0
    private var metronomeEnabled = false
    private var metronomeVolume = 0.7
    private var countInEnabled = false
    private val metronome = ReaderMetronome()
    private var scoreBpmTenths = 1200
    private var metronomeTempoButton: Button? = null
    private var metronomeDialog: AlertDialog? = null
    private var dialog: AlertDialog? = null
    private var toneDialog: AlertDialog? = null
    private var openWhenReady = false
    private var updatingWidgets = false
    private data class TrackWidgets(val slider: SeekBar, val volume: TextView, val mute: CheckBox, val solo: CheckBox, val tone: Button?)
    private val widgets = mutableMapOf<Int, TrackWidgets>()
    /** First channel-volume (CC7) value per MIDI channel in the MIDI the synthesizer is playing. */
    private val loadedChannelVolume = HashMap<Double, Double>()

    fun reset(newScore: Score, preservePractice: Boolean = false) {
        close()
        metronome.reset()
        score = newScore
        if (!preservePractice) sessionTones.clear()
        toneMidi = PracticeToneMidi(newScore)
        toneDocument = documentKey()?.let { key ->
            MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        tones.clear()
        tracks.clear()
        for ((index, track) in newScore.tracks.withIndex()) {
            tracks.add(TrackMix((track.playbackInfo.volume / 16.0).coerceIn(0.0, 1.0),
                track.playbackInfo.isMute && !track.playbackInfo.isSolo, track.playbackInfo.isSolo))
            val saved = preferenceKey(index)?.let { tonePrefs.getString(it, null) }
            tones.add(if (toneMidi?.canChooseTone(index) == true)
                GuitarTone.entries.firstOrNull { it.name == saved } ?: sessionTones[trackSlot(index)] ?: GuitarTone.Original
            else GuitarTone.Original)
        }
        if (!preservePractice) {
            transposition = 0
            metronomeEnabled = false
            metronomeVolume = 0.7
            countInEnabled = false
            metronome.settings = MetronomeSettings()
        }
        metronome.volume = if (metronomeEnabled) metronomeVolume else 0.0
        updateMetronomeBpm(newScore.tempo)
    }

    fun snapshot(): Snapshot {
        val settings = metronome.settings
        return Snapshot(tracks.toList(), transposition, metronomeEnabled, metronomeVolume, countInEnabled,
            settings.bpm, settings.rhythm)
    }
    internal fun snapshotTones() = tones.toList()

    internal fun restoreSession(snapshot: Snapshot, savedTones: List<GuitarTone>) {
        transposition = snapshot.transposition
        metronomeEnabled = snapshot.metronomeEnabled
        metronomeVolume = snapshot.metronomeVolume
        countInEnabled = snapshot.countInEnabled
        metronome.settings = MetronomeSettings(snapshot.customMetronomeBpm, snapshot.metronomeRhythm)
        metronome.volume = if (metronomeEnabled) metronomeVolume else 0.0
        if (snapshot.tracks.size == tracks.size) {
            tracks.clear()
            tracks.addAll(snapshot.tracks)
        }
        for ((index, tone) in savedTones.withIndex()) if (index in tones.indices && canChooseTone(index)) {
            tones[index] = tone
            sessionTones[trackSlot(index)] = tone
        }
    }

    private fun preferenceKey(index: Int): String? {
        val document = toneDocument ?: return null
        val slot = trackSlot(index)
        return if (slot >= 0) "$document/$slot" else null
    }

    internal fun canChooseTone(index: Int) = toneMidi?.canChooseTone(index) == true

    /** The track settings apply to the live synthesizer, or to the score mixed in beside a recording. */
    private fun mixable() = isSynthesizer() || recordingMix()

    internal fun applyPlaybackMidi(midi: MidiFile, time: PreparedScoreTime) {
        val api = apiProvider()
        if (api.score !== score) return
        val synth = isSynthesizer()
        if (synth) toneMidi?.apply(midi, api.settings, tones)
        captureChannelVolumes(midi)
        api.tickCache?.masterBars?.let { metronome.prepare(midi, it, time, synth) }
    }

    /**
     * alphaTab already writes each track's volume into the MIDI as CC7. The live slider
     * goes through the channel mix volume, so it only applies the change against that
     * baked value. Applying the track volume there again would count it twice.
     */
    private fun captureChannelVolumes(midi: MidiFile) {
        loadedChannelVolume.clear()
        for (event in midi.events) {
            if (event !is ControlChangeEvent || event.controller != ControllerType.VolumeCoarse) continue
            if (event.channel in loadedChannelVolume) continue
            // A silent start can't be scaled up. Open the channel and let the mix volume silence it instead.
            if (event.value < 8.0) event.value = 127.0
            loadedChannelVolume[event.channel] = event.value
        }
    }

    private fun channelMixVolume(channel: Double, volume: Double): Double {
        val loaded = loadedChannelVolume[channel] ?: return volume
        return channelGain(channelVolumeValue(volume * 16.0)) / channelGain(loaded)
    }

    private fun channelVolumeValue(volume: Double) = maxOf(-1.0, minOf(32767.0, volume * 8.0 - 1.0)) + 1.0

    // TinySoundFont: midiVolume = (coarse << 7) | 127, gain = (midiVolume / 16383)^3.
    private fun channelGain(coarse: Double): Double {
        val midiVolume = ((coarse.toInt() shl 7) or 127) and 0xffff
        return Math.pow(midiVolume / 16383.0, 3.0)
    }

    internal fun mediaMetronome(map: MetronomeTimeMap) = metronome.clock(map)
    internal fun mediaMetronomeVolume() = metronome.volume

    internal data class MetronomeUi(val enabled: Boolean, val bpm: String, val fixed: Int?, val rhythm: MetronomeRhythm, val volume: Int)
    internal fun metronomeUi() = MetronomeUi(metronomeEnabled, metronome.settings.bpm?.toString() ?: scoreBpmLabel(),
        metronome.settings.bpm, metronome.settings.rhythm, (metronomeVolume * 100).roundToInt())

    internal fun updateMetronomeBpm(bpm: Double) {
        if (!bpm.isFinite() || bpm <= 0.0) return
        val tenths = (bpm * 10).roundToInt()
        if (tenths == scoreBpmTenths) return
        scoreBpmTenths = tenths
        if (metronome.settings.bpm == null) {
            metronomeTempoButton?.text = metronomeTempoLabel()
            onMetronomeUiChange()
        }
    }

    internal fun setMetronomeBpm(bpm: Int?): Boolean {
        if (score == null || (bpm != null && bpm !in MetronomeSettings.bpmRange)) return false
        metronome.settings = metronome.settings.copy(bpm = bpm)
        metronomeTempoButton?.text = metronomeTempoLabel()
        onMetronomeUiChange()
        return true
    }

    internal fun setMetronomeRhythm(rhythm: MetronomeRhythm): Boolean {
        if (score == null) return false
        metronome.settings = metronome.settings.copy(rhythm = rhythm)
        onMetronomeUiChange()
        return true
    }

    internal fun showTone(index: Int) {
        if (!canChooseTone(index)) return
        toneDialog?.dismiss()
        if (!mixable()) {
            toneDialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.mix_guitar_tone))
                .setMessage(context.getString(R.string.mix_tone_needs_synth))
                .setPositiveButton(context.getString(R.string.mix_switch_to_synth)) { _, _ -> openWhenReady = true; switchToSynthesizer() }
                .setNegativeButton(context.getString(R.string.common_cancel), null).show()
            return
        }
        val track = score?.tracks?.get(index) ?: return
        val name = track.name.ifBlank { context.getString(R.string.track_number, index + 1) }
        toneDialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.mix_tone_title, name))
            .setSingleChoiceItems(GuitarTone.entries.map { it.label }.toTypedArray(), tones[index].ordinal) { owner, choice ->
                owner.dismiss()
                if (!setTone(index, GuitarTone.entries[choice])) {
                    Toast.makeText(context, context.getString(R.string.mix_tone_busy), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(context.getString(R.string.common_cancel), null).show()
    }

    internal fun setTone(index: Int, next: GuitarTone): Boolean {
        if (!mixable() || !canChooseTone(index)) return false
        val previous = tones[index]
        if (next == previous) return true
        tones[index] = next
        if (!reloadTone()) {
            tones[index] = previous
            return false
        }
        sessionTones[trackSlot(index)] = next
        preferenceKey(index)?.let { key ->
            tonePrefs.edit().apply {
                if (next == GuitarTone.Original) remove(key) else putString(key, next.name)
            }.apply()
        }
        widgets[index]?.tone?.text = next.label
        return true
    }

    /** Replays controls after a new synth/score becomes ready. It deliberately ignores recordings. */
    fun reapply(): Boolean {
        val loaded = score ?: return false
        if (!isSynthesizer()) return false
        val api = apiProvider()
        if (!api.isReadyForPlayback || api.score !== loaded) return false
        val player = api.player ?: return false
        val routes = toneMidi?.channels ?: return false
        api.metronomeVolume = metronome.volume
        api.countInVolume = if (countInEnabled) 1.0 else 0.0
        for ((index, track) in loaded.tracks.withIndex()) {
            val state = tracks[index]
            for (channel in routes[index].all) {
                player.setChannelVolume(channel, channelMixVolume(channel, state.volume))
                player.setChannelMute(channel, state.muted)
                player.setChannelSolo(channel, state.solo)
                player.setChannelTranspositionPitch(channel, if (track.isPercussion) 0.0 else transposition.toDouble())
            }
        }
        if (openWhenReady) {
            openWhenReady = false
            show()
        }
        return true
    }

    fun setTrackVolume(index: Int, volume: Double): Boolean = updateTracks(index) {
        it.copy(volume = volume.coerceIn(0.0, 1.0))
    }
    fun setTrackMute(index: Int, muted: Boolean): Boolean = updateTracks(index) {
        it.copy(muted = muted, solo = if (muted) false else it.solo)
    }
    fun setTrackSolo(index: Int, solo: Boolean): Boolean = updateTracks(index) {
        it.copy(solo = solo, muted = if (solo) false else it.muted)
    }

    private fun updateTracks(index: Int, change: (TrackMix) -> TrackMix): Boolean {
        val loaded = score ?: return false
        if (!mixable() || index !in tracks.indices) return false
        if (linkedTracks(index).all { change(tracks[it]) == tracks[it] }) return true
        beforeMixChange()
        // The synth addresses MIDI channels, not separate audio stems. Keep shared-channel rows linked.
        for (linked in linkedTracks(index)) {
            val state = change(tracks[linked])
            tracks[linked] = state
            loaded.tracks[linked].playbackInfo.apply {
                volume = state.volume * 16.0
                isMute = state.muted
                isSolo = state.solo
            }
        }
        reapply()
        if (!isSynthesizer()) onVoiceChange()
        refreshTrackWidgets()
        afterMixChange()
        return true
    }

    private fun linkedTracks(index: Int): Set<Int> {
        val routes = toneMidi?.channels ?: return emptySet()
        val result = mutableSetOf(index)
        val channels = mutableSetOf<Double>()
        var changed = true
        while (changed) {
            changed = false
            for (member in result.toList()) {
                channels.addAll(routes[member].all)
            }
            for ((candidate, route) in routes.withIndex()) {
                if (route.all.any { it in channels } && result.add(candidate)) changed = true
            }
        }
        return result
    }

    fun setTransposition(semitones: Int): Boolean {
        if (score == null || !mixable()) return false
        transposition = semitones.coerceIn(-12, 12)
        reapply()
        if (!isSynthesizer()) onVoiceChange()
        return true
    }
    fun setMetronomeEnabled(enabled: Boolean): Boolean {
        if (score == null) return false
        metronomeEnabled = enabled
        updateMetronomeVolume()
        return true
    }
    fun setMetronomeVolume(volume: Double): Boolean {
        if (score == null || !volume.isFinite()) return false
        metronomeVolume = volume.coerceIn(0.0, MetronomeClick.MAX_VOLUME)
        updateMetronomeVolume()
        return true
    }

    private fun updateMetronomeVolume() {
        metronome.volume = if (metronomeEnabled) metronomeVolume else 0.0
        // The recording and stem paths read the volume while they mix.
        if (isSynthesizer() && score != null && apiProvider().score === score) apiProvider().metronomeVolume = metronome.volume
        onMetronomeUiChange()
    }
    fun setCountInEnabled(enabled: Boolean): Boolean {
        if (score == null || !isSynthesizer()) return false
        countInEnabled = enabled; reapply(); return true
    }

    private fun refreshTrackWidgets() {
        updatingWidgets = true
        try {
            for ((index, views) in widgets) {
                val state = tracks.getOrNull(index) ?: continue
                views.slider.progress = (state.volume * 100).toInt()
                views.volume.text = "${(state.volume * 100).toInt()}%"
                views.mute.isChecked = state.muted
                views.solo.isChecked = state.solo
            }
        } finally { updatingWidgets = false }
    }

    fun show() {
        dialog?.dismiss(); dialog = null; widgets.clear()
        metronomeTempoButton = null
        val loaded = score
        if (loaded == null) {
            dialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.mix_practice_title)).setMessage(context.getString(R.string.mix_open_score_first))
                .setPositiveButton(context.getString(R.string.common_close), null).show()
            return
        }
        if (!mixable()) {
            val content = practiceContent()
            addMetronomeControls(content, countIn = false)
            val live = liveGuitarTracks().sorted()
            if (live.isEmpty()) content.addView(label(externalPlaybackDescription()).apply { setPadding(0, dp(12), 0, 0) })
            else {
                content.addView(label(context.getString(R.string.mix_track_effects), true))
                for (index in live) {
                    val name = loaded.tracks[index].name.ifBlank { context.getString(R.string.track_number, index + 1) }
                    content.addView(mixButton(context.getString(R.string.amp_dialog_title, name)) { dialog?.dismiss(); openAmp(index) })
                }
            }
            showPracticeDialog(content, synth = false)
            return
        }
        if (!apiProvider().isReadyForPlayback) {
            dialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.mix_practice_title)).setMessage(context.getString(R.string.mix_synth_preparing))
                .setPositiveButton(context.getString(R.string.common_close), null).show()
            return
        }

        val content = practiceContent()
        content.addView(label(context.getString(R.string.mix_transpose), true))
        val transposeLabel = label(transpositionText(), false)
        content.addView(transposeLabel)
        content.addView(slider(24, transposition + 12, context.getString(R.string.mix_transpose)) { value ->
            setTransposition(value - 12); transposeLabel.text = transpositionText()
        })
        content.addView(label(context.getString(R.string.mix_transpose_help), false, 12f))

        // The count-in belongs to the live synthesizer's player. Beside a recording the metronome is the click.
        addMetronomeControls(content, countIn = isSynthesizer())

        content.addView(label(context.getString(R.string.mix_tracks), true))
        if (tracks.indices.any { linkedTracks(it).size > 1 }) {
            content.addView(label(context.getString(R.string.mix_shared_channels), false, 12f))
        }
        for ((index, track) in loaded.tracks.withIndex()) {
            val name = track.name.ifBlank { context.getString(R.string.track_number, index + 1) }
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = AppUi.surface(context, AppUi.panel, 12, AppUi.line)
            }
            val titleRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            titleRow.addView(label(name).apply {
                setTextColor(AppUi.ink); typeface = AppUi.medium
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val tone = if (canChooseTone(index)) mixButton(tones[index].label) { showTone(index) }.apply {
                contentDescription = context.getString(R.string.mix_tone_description, name)
            } else null
            tone?.let { titleRow.addView(it) }
            val volumeLabel = label("${(tracks[index].volume * 100).toInt()}%").apply {
                setTextColor(AppUi.accent); typeface = AppUi.medium; fontFeatureSettings = "'tnum'"
                setPadding(dp(8), dp(5), dp(8), dp(5))
                background = AppUi.surface(context, AppUi.selected, 7)
            }
            titleRow.addView(volumeLabel, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(7) })
            card.addView(titleRow)
            val volumeSlider = slider(100, (tracks[index].volume * 100).toInt(), context.getString(R.string.mix_volume_description, name)) { value ->
                if (!updatingWidgets) setTrackVolume(index, value / 100.0)
            }
            card.addView(volumeSlider)
            val switches = LinearLayout(context)
            val mute = CheckBox(context).apply {
                text = context.getString(R.string.mix_mute); contentDescription = context.getString(R.string.mix_mute_description, name); isChecked = tracks[index].muted
                setOnCheckedChangeListener { _, checked -> if (!updatingWidgets) setTrackMute(index, checked) }
            }
            val solo = CheckBox(context).apply {
                text = context.getString(R.string.mix_solo); contentDescription = context.getString(R.string.mix_solo_description, name); isChecked = tracks[index].solo
                setOnCheckedChangeListener { _, checked -> if (!updatingWidgets) setTrackSolo(index, checked) }
            }
            switches.addView(mute, LinearLayout.LayoutParams(0, dp(48), 1f))
            switches.addView(solo, LinearLayout.LayoutParams(0, dp(48), 1f))
            if (canChooseTone(index)) switches.addView(mixButton(context.getString(R.string.mix_effects)) { dialog?.dismiss(); openAmp(index) }.apply {
                contentDescription = context.getString(R.string.mix_effects_description, name)
                AppUi.iconButton(this, "audio", AppUi.accent, 15)
            }, LinearLayout.LayoutParams(-2, dp(44)).apply { gravity = Gravity.CENTER_VERTICAL })
            card.addView(switches)
            widgets[index] = TrackWidgets(volumeSlider, volumeLabel, mute, solo, tone)
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        showPracticeDialog(content, synth = true)
    }

    private fun practiceContent() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(4), dp(20), dp(20))
    }

    private fun addMetronomeControls(content: LinearLayout, countIn: Boolean) {
        if (countIn) content.addView(label(context.getString(R.string.mix_metronome_heading), true))
        val metroVolumeLabel = label(context.getString(R.string.metronome_volume, (metronomeVolume * 100).roundToInt()))
        val metroVolumeSlider = slider((MetronomeClick.MAX_VOLUME * 100).roundToInt(), (metronomeVolume * 100).roundToInt(), context.getString(R.string.metronome_volume_description)) { value ->
            setMetronomeVolume(value / 100.0); metroVolumeLabel.text = context.getString(R.string.metronome_volume, value)
        }
        metroVolumeSlider.isEnabled = metronomeEnabled
        content.addView(CheckBox(context).apply {
            text = context.getString(R.string.mix_metronome); isChecked = metronomeEnabled
            setOnCheckedChangeListener { _, checked -> setMetronomeEnabled(checked); metroVolumeSlider.isEnabled = checked }
        })
        val tempoButton = mixButton(metronomeTempoLabel(), ::chooseMetronomeTempo)
        metronomeTempoButton = tempoButton
        content.addView(tempoButton, LinearLayout.LayoutParams(-1, dp(44)))
        val rhythmButton = mixButton(metronomeRhythmLabel()) {}
        rhythmButton.setOnClickListener { chooseMetronomeRhythm(rhythmButton) }
        content.addView(rhythmButton, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(6) })
        content.addView(metroVolumeLabel)
        content.addView(metroVolumeSlider)
        if (countIn) content.addView(CheckBox(context).apply {
            text = context.getString(R.string.mix_count_in); isChecked = countInEnabled
            setOnCheckedChangeListener { _, checked -> setCountInEnabled(checked) }
        })
    }

    private fun showPracticeDialog(content: LinearLayout, synth: Boolean) {
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maximum = (resources.displayMetrics.heightPixels * 0.66).toInt()
                val available = if (android.view.View.MeasureSpec.getMode(heightMeasureSpec) == android.view.View.MeasureSpec.UNSPECIFIED)
                    maximum else minOf(maximum, android.view.View.MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, android.view.View.MeasureSpec.makeMeasureSpec(available, android.view.View.MeasureSpec.AT_MOST))
            }
        }.apply { addView(content); isFillViewport = false }
        val builder = AlertDialog.Builder(context).setTitle(context.getString(R.string.mix_title)).setView(scroll).setPositiveButton(context.getString(R.string.common_close), null)
        if (!synth) builder.setNeutralButton(context.getString(R.string.trainer_switch_to_synth)) { _, _ -> openWhenReady = true; switchToSynthesizer() }
        dialog = builder.create().apply {
                val owner = this
                setOnDismissListener {
                    if (dialog === owner) { widgets.clear(); metronomeTempoButton = null }
                    onMixSessionEnded()
                }
                setOnShowListener {
                    val display = context.resources.displayMetrics
                    window?.setLayout(minOf(display.widthPixels - dp(32), dp(620)), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                show()
            }
    }

    fun close() {
        openWhenReady = false
        metronomeDialog?.dismiss(); metronomeDialog = null; metronomeTempoButton = null
        toneDialog?.dismiss(); toneDialog = null
        dialog?.dismiss(); dialog = null; widgets.clear()
    }

    internal fun destroy() {
        close()
        metronome.cancelPendingLoad()
    }

    private fun metronomeTempoLabel(): String {
        val fixed = metronome.settings.bpm
        if (fixed != null) return context.getString(R.string.metronome_label_fixed, fixed)
        return context.getString(R.string.metronome_label_follow, scoreBpmLabel())
    }

    private fun scoreBpmLabel() = if (scoreBpmTenths % 10 == 0) (scoreBpmTenths / 10).toString() else (scoreBpmTenths / 10.0).toString()

    private fun chooseMetronomeTempo() {
        metronomeDialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.metronome_tempo_title))
            .setSingleChoiceItems(arrayOf(context.getString(R.string.metronome_follow_score), context.getString(R.string.metronome_custom_bpm)), if (metronome.settings.bpm == null) 0 else 1) { owner, choice ->
                owner.dismiss()
                if (choice == 0) setMetronomeBpm(null) else enterMetronomeBpm()
            }
            .setNegativeButton(context.getString(R.string.common_cancel), null).show()
    }

    private fun enterMetronomeBpm() {
        val range = MetronomeSettings.bpmRange
        val input = EditText(context).apply {
            hint = "BPM（${range.first}–${range.last}）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setText((metronome.settings.bpm ?: (scoreBpmTenths / 10.0).roundToInt().coerceIn(range)).toString())
            setSelectAllOnFocus(true)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(label(context.getString(R.string.metronome_bpm_help), size = 12f))
        }
        metronomeDialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.metronome_custom_bpm_title)).setView(content)
            .setNegativeButton(context.getString(R.string.common_cancel), null).setPositiveButton(context.getString(R.string.common_apply), null).create().apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val bpm = input.text.toString().toIntOrNull()
                        if (bpm == null || bpm !in range) input.error = context.getString(R.string.integer_range_error, range.first, range.last)
                        else if (setMetronomeBpm(bpm)) dismiss()
                    }
                }
                show()
            }
    }

    private fun metronomeRhythmLabel() = context.getString(R.string.metronome_rhythm_label, metronome.settings.rhythm.label)

    private fun chooseMetronomeRhythm(button: Button) {
        val rhythms = MetronomeRhythm.entries
        metronomeDialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.metronome_rhythm_description))
            .setSingleChoiceItems(rhythms.map { it.label }.toTypedArray(), metronome.settings.rhythm.ordinal) { owner, index ->
                if (setMetronomeRhythm(rhythms[index])) button.text = metronomeRhythmLabel()
                owner.dismiss()
            }
            .setNegativeButton(context.getString(R.string.common_cancel), null).show()
    }

    private fun transpositionText() = context.getString(if (transposition > 0) R.string.transpose_semitones_up else R.string.transpose_semitones, transposition)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun label(value: String, heading: Boolean = false, size: Float = 14f) = TextView(context).apply {
        text = value; textSize = size; setTextColor(if (heading) AppUi.ink else AppUi.muted)
        if (heading) { setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(16), 0, dp(8)) }
    }
    private fun mixButton(value: String, action: () -> Unit) = Button(context).apply {
        text = value; textSize = 12f; typeface = AppUi.medium; isAllCaps = false
        minWidth = 0; minimumWidth = 0; minHeight = dp(44); minimumHeight = dp(44)
        setTextColor(AppUi.accent); setPadding(dp(10), 0, dp(10), 0)
        background = AppUi.ripple(context, AppUi.control, 9)
        stateListAnimator = null
        setOnClickListener { action() }
    }
    private fun slider(maximum: Int, value: Int, description: String, changed: (Int) -> Unit) = SeekBar(context).apply {
        max = maximum; progress = value; contentDescription = description
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, position: Int, user: Boolean) { if (user) changed(position) }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    }
}
