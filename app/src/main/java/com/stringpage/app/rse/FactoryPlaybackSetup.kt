@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app.rse

import alphaTab.Settings
import alphaTab.model.Score
import android.app.Activity
import android.app.AlertDialog
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import com.stringpage.app.GuitarAmpSettings
import com.stringpage.app.MetronomeTimeMap
import com.stringpage.app.RecordingClock
import com.stringpage.app.SourceBeatMap
import com.stringpage.app.R
import com.stringpage.app.userMessage
import com.stringpage.app.GuitarTone
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Owns asynchronous preparation and explicit per-track/per-drum bank assignment. */
internal class FactoryPlaybackSetup(
    private val activity: Activity,
    private val isCurrent: (Score) -> Boolean,
    private val busy: (Boolean) -> Unit,
    private val openLibrary: () -> Unit,
    private val ready: (Score, FactoryScoreRenderer.StemResult) -> Unit,
    private val ampsFor: (Score) -> Map<Int, GuitarAmpSettings> = { emptyMap() },
    /** The recording's clock when the stems are to be mixed in beside a recording, read when a render starts. */
    private val recordingClock: () -> MetronomeTimeMap? = { null },
    /** Told what each render was asked for, so it can be repeated when the recording's sync changes. */
    private val rendering: (ScorePerformance, Map<FactoryScoreRenderer.Route, BankLibrary.Item>, Set<Int>, Int) -> Unit = { _, _, _, _ -> }
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs = activity.getSharedPreferences("factory-routes", 0)
    private var active: AtomicBoolean? = null
    private var dialog: AlertDialog? = null
    private var closed = false
    private fun ui(action: () -> Unit) = activity.runOnUiThread { if (!closed && !activity.isFinishing) action() }
    fun cancel() {
        active?.set(true); active = null
        dialog?.dismiss(); if (!closed) busy(false)
    }
    /** Stops a render that runs in the background, and leaves any dialog as it is. */
    fun cancelRender() { active?.set(true); active = null }
    fun close() { cancel(); closed = true; worker.shutdownNow() }

    fun show(score: Score, settings: Settings, initialTransposition: Int) {
        cancel()
        val flag = AtomicBoolean(false); active = flag
        busy(true)
        dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.factory_reading_title))
            .setMessage(activity.getString(R.string.factory_reading_message)).setCancelable(false)
            .setNegativeButton(activity.getString(R.string.common_cancel)) { _, _ -> cancel() }.show()
        worker.execute {
            try {
                val performance = RseSlidePlayback.compile(score, settings) { flag.get() }
                val banks = BankLibrary(File(activity.filesDir, "rse-banks")).list()
                ui {
                    if (flag.get() || active !== flag || !isCurrent(score)) return@ui
                    dialog?.dismiss(); busy(false)
                    if (banks.isEmpty()) {
                        active = null
                        dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.factory_no_banks_title))
                            .setMessage(activity.getString(R.string.factory_no_banks_message))
                            .setPositiveButton(activity.getString(R.string.source_bank_library)) { _, _ -> openLibrary() }.setNegativeButton(activity.getString(R.string.common_close), null).show()
                    } else configure(score, performance, banks, initialTransposition)
                }
            } catch (error: Exception) { failed(flag, error) }
        }
    }
    private fun failed(flag: AtomicBoolean, error: Exception) = ui {
        if (active !== flag || flag.get()) return@ui
        active = null; dialog?.dismiss(); busy(false)
        dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.factory_prepare_failed))
            .setMessage(error.userMessage(activity, R.string.error_factory_playback))
            .setPositiveButton(activity.getString(R.string.common_close), null).show()
    }
    private fun configure(score: Score, performance: ScorePerformance, banks: List<BankLibrary.Item>, initialTransposition: Int) {
        val solo = score.tracks.any { it.playbackInfo.isSolo }
        val muted = score.tracks.withIndex().filter { (_, track) ->
            (track.playbackInfo.isMute && !track.playbackInfo.isSolo) || (solo && !track.playbackInfo.isSolo)
        }.map { it.index }.toSet()
        val routes = performance.notes.filter { it.track !in muted }.map { note ->
            FactoryScoreRenderer.Route(note.track, if (score.tracks[note.track].isPercussion) note.midi else null)
        }.distinct().sortedWith(compareBy<FactoryScoreRenderer.Route> { it.track }.thenBy { it.percussionMidi ?: -1 })
        if (routes.isEmpty()) {
            active = null
            dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.factory_no_tracks_title))
                .setMessage(activity.getString(R.string.factory_no_tracks_message))
                .setPositiveButton(activity.getString(R.string.common_close), null).show()
            return
        }
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(padding, padding/2, padding, padding/2) }
        fun label(text: String) = TextView(activity).apply { this.text = text; textSize = 14f; setPadding(0,16,0,8); form.addView(this) }
        label(activity.getString(R.string.factory_setup_help))
        if (ampsFor(score).any { (track, settings) -> settings.enabled && track !in muted }) {
            label(activity.getString(R.string.factory_amp_note))
        }
        val choices = arrayOf(activity.getString(R.string.factory_choose_bank)) + banks.map { "${it.bank.name} · ${it.bank.id}" }
        val widgets = LinkedHashMap<FactoryScoreRenderer.Route, Spinner>()
        fun key(route: FactoryScoreRenderer.Route) = "bank.${score.tracks[route.track].playbackInfo.program.toInt()}.${route.percussionMidi ?: -1}"
        for (route in routes) {
            val track = score.tracks[route.track]
            label(track.name.ifBlank { activity.getString(R.string.track_number, route.track + 1) } + (route.percussionMidi?.let { " · " + activity.getString(R.string.factory_percussion_note, it) } ?: ""))
            val spinner = Spinner(activity)
            spinner.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, choices)
            val saved = prefs.getString(key(route), null)
            val previous = banks.indexOfFirst { it.file.name == saved }
            if (previous >= 0) spinner.setSelection(previous + 1)
            else if (banks.size == 1) spinner.setSelection(1)
            widgets[route] = spinner; form.addView(spinner)
        }
        val transposeLabel = label(activity.getString(R.string.factory_transpose, initialTransposition.coerceIn(-12,12)))
        val transpose = SeekBar(activity).apply { max = 24; progress = initialTransposition.coerceIn(-12,12) + 12 }
        transpose.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, user: Boolean) { transposeLabel.text = activity.getString(R.string.factory_transpose, progress - 12) }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        }); form.addView(transpose)
        val warning = label(activity.getString(R.string.factory_prepare_note))
        val setup = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.source_option_factory))
            .setView(ScrollView(activity).apply { addView(form) }).setPositiveButton(activity.getString(R.string.factory_prepare), null)
            .setNegativeButton(activity.getString(R.string.common_cancel)) { _, _ -> cancel() }.create()
        dialog = setup; setup.show()
        setup.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (widgets.values.any { it.selectedItemPosition == 0 }) { warning.text = activity.getString(R.string.factory_choose_all); return@setOnClickListener }
            val bindings = widgets.mapValues { banks[it.value.selectedItemPosition - 1] }
            val edit = prefs.edit()
            bindings.forEach { (route, item) -> edit.putString(key(route), item.file.name) }; edit.apply()
            setup.dismiss()
            render(score, performance, bindings, muted, transpose.progress - 12)
        }
    }
    /** Also used by instrumentation to exercise the same preparation path with a known bank. */
    fun render(score: Score, performance: ScorePerformance, bindings: Map<FactoryScoreRenderer.Route, BankLibrary.Item>,
        mutedTracks: Set<Int>, transposition: Int, quiet: Boolean = false) {
        if (quiet) { active?.set(true); active = null } else cancel()
        val flag = AtomicBoolean(false); active = flag; if (!quiet) busy(true)
        val map = recordingClock()
        rendering(performance, bindings, mutedTracks, transposition)
        val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(40,24,40,24) }
        val caption = TextView(activity).apply { text = activity.getString(R.string.factory_reading_samples) }; form.addView(caption)
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }; form.addView(progress)
        if (!quiet) dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.factory_preparing_title)).setView(form).setCancelable(false)
            .setNegativeButton(activity.getString(R.string.common_cancel)) { _, _ -> cancel() }.show()
        val guitars = score.tracks.withIndex().filter { GuitarTone.supports(it.value) }.map { it.index }.toSet()
        worker.execute {
            try {
                val timed = map?.let(performance::warped) ?: performance
                val clock = map?.let { m ->
                    val start = m.mediaAt(0.0)
                    RecordingClock(start, timed.tempos.map { SourceBeatMap.Tempo(it.timeMs + start, it.bpm) })
                }
                val result = FactoryScoreRenderer.prepareStems(timed, bindings, activity.cacheDir, mutedTracks, transposition, guitars,
                    { flag.get() }, { percentage -> ui { if (active === flag && !flag.get()) {
                        caption.text = activity.getString(R.string.amp_preparing_percent, percentage); progress.progress = percentage
                    } } }, clock)
                activity.runOnUiThread {
                    if (closed || activity.isFinishing || flag.get() || active !== flag || !isCurrent(score)) {
                        result.stems.close()
                    } else {
                        active = null
                        if (!quiet) { dialog?.dismiss(); busy(false) }
                        ready(score, result)
                    }
                }
            } catch (error: Exception) { failed(flag, error) }
        }
    }
}
