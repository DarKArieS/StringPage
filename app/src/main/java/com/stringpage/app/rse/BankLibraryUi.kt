package com.stringpage.app.rse

import com.stringpage.app.R
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Explicit sample audition area; it does not advertise RSE score playback before that exists. */
class BankLibraryUi(private val activity: Activity, private val beforePreview: () -> Unit) {
    private val library = BankLibrary(File(activity.filesDir, "rse-banks"))
    private val executor = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong()
    private val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setOnAudioFocusChangeListener { change -> if (change < 0) stop() }.build()
    private var dialog: AlertDialog? = null
    private var previewStopped: (() -> Unit)? = null
    private var closed = false
    private fun ui(action: () -> Unit) = activity.runOnUiThread { if (!closed && !activity.isFinishing) action() }
    fun stop() {
        generation.incrementAndGet(); audioManager.abandonAudioFocusRequest(focus)
        val stopped = previewStopped; previewStopped = null
        if (stopped != null) ui(stopped)
    }
    fun close() { closed = true; stop(); dialog?.dismiss(); executor.shutdownNow() }

    fun show() {
        stop(); dialog?.dismiss()
        val token = generation.get()
        executor.execute {
            val items = library.list()
            ui {
                if (token != generation.get()) return@ui
                dialog = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.menu_bank_library))
                    .setItems(if (items.isEmpty()) arrayOf(activity.getString(R.string.bank_none)) else items.map { activity.getString(R.string.bank_item, it.bank.name, it.bank.samples.size) }.toTypedArray()) { _, index ->
                        if (items.isNotEmpty()) showBank(items[index])
                    }.setPositiveButton(activity.getString(R.string.bank_import)) { _, _ -> pick() }
                    .setNegativeButton(activity.getString(R.string.common_close), null).create().also { it.show() }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun pick() {
        activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            putExtra(Intent.EXTRA_TITLE, activity.getString(R.string.bank_picker_title))
        }, REQUEST_IMPORT)
    }

    fun acceptImport(uris: List<Uri>) {
        if (uris.isEmpty() || closed) return
        stop(); dialog?.dismiss()
        val token = generation.get()
        val progress = TextView(activity).apply { text = activity.getString(R.string.bank_checking); setPadding(40, 24, 40, 24) }
        val pending = AlertDialog.Builder(activity).setTitle(activity.getString(R.string.bank_import)).setView(progress)
            .setNegativeButton(activity.getString(R.string.common_cancel)) { _, _ -> stop() }.setCancelable(false).create()
        dialog = pending; pending.show()
        executor.execute {
            var added = 0; var existing = 0; var failed = 0
            for ((index, uri) in uris.withIndex()) {
                if (token != generation.get()) break
                ui { if (token == generation.get()) progress.text = activity.getString(R.string.bank_importing, index + 1, uris.size) }
                try {
                    val result = activity.contentResolver.openInputStream(uri)?.use {
                        library.import(it) { token != generation.get() }
                    } ?: throw IllegalArgumentException(activity.getString(R.string.bank_error_read))
                    if (result.added) added++ else existing++
                } catch (_: Exception) { if (token == generation.get()) failed++ }
            }
            ui {
                pending.dismiss()
                if (token == generation.get()) {
                    AlertDialog.Builder(activity).setTitle(activity.getString(R.string.bank_import_result_title))
                        .setMessage(activity.getString(R.string.bank_import_result, added, existing, failed))
                        .setPositiveButton(activity.getString(R.string.bank_show)) { _, _ -> show() }.setNegativeButton(activity.getString(R.string.common_close), null).show()
                }
            }
        }
    }

    private fun showBank(item: BankLibrary.Item) {
        stop()
        val bank = item.bank
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(padding, padding / 2, padding, padding / 2) }
        fun label(value: String) = TextView(activity).apply { text = value; textSize = 14f; setPadding(0, 12, 0, 8); form.addView(this) }
        label(activity.getString(R.string.bank_preview_help))
        label(activity.getString(R.string.bank_sample))
        val samples = Spinner(activity)
        samples.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, bank.samples.map {
            "${it.midi} · ${it.dynamic} · ${it.nodePath.joinToString(" / ")}" + if (it.string > 0) " · " + activity.getString(R.string.bank_sample_string, it.string) else ""
        })
        form.addView(samples)
        label(activity.getString(R.string.bank_pickup))
        val waves = Spinner(activity); form.addView(waves)
        val transposeLabel = label(activity.getString(R.string.bank_transpose, 0))
        val pitch = SeekBar(activity).apply { max = 24; progress = 12 }; form.addView(pitch)
        val state = label(activity.getString(R.string.bank_preview_note))
        fun updateWaves(index: Int) {
            stop()
            waves.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                bank.samples[index].waves.map { if (it.pickup == "none" || it.pickup.isBlank()) activity.getString(R.string.bank_pickup_default) else it.pickup })
        }
        samples.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { updateWaves(position) }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        waves.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { stop() }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        pitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, user: Boolean) { stop(); transposeLabel.text = activity.getString(R.string.bank_transpose, progress - 12) }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
        updateWaves(0)
        val preview = AlertDialog.Builder(activity).setTitle(bank.name).setView(ScrollView(activity).apply { addView(form) })
            .setPositiveButton(activity.getString(R.string.sync_preview), null).setNegativeButton(activity.getString(R.string.common_close), null)
            .setNeutralButton(activity.getString(R.string.common_remove)) { _, _ ->
                stop()
                AlertDialog.Builder(activity).setTitle(activity.getString(R.string.bank_remove_title)).setMessage(activity.getString(R.string.bank_remove_message))
                    .setPositiveButton(activity.getString(R.string.common_remove)) { _, _ ->
                        executor.execute {
                            try { library.remove(item); ui { show() } }
                            catch (_: Exception) { ui { Toast.makeText(activity, activity.getString(R.string.bank_remove_failed), Toast.LENGTH_SHORT).show() } }
                        }
                    }.setNegativeButton(activity.getString(R.string.common_cancel)) { _, _ -> showBank(item) }.show()
            }.create()
        preview.setOnDismissListener { stop() }
        preview.show(); dialog = preview
        preview.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            stop(); beforePreview()
            if (audioManager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                state.text = activity.getString(R.string.bank_audio_unavailable)
                return@setOnClickListener
            }
            val token = generation.get()
            val sample = bank.samples[samples.selectedItemPosition.coerceAtLeast(0)]
            val wave = sample.waves.getOrNull(waves.selectedItemPosition.coerceAtLeast(0)) ?: return@setOnClickListener
            val semitones = pitch.progress - 12
            state.text = activity.getString(R.string.bank_previewing)
            previewStopped = { state.text = activity.getString(R.string.bank_preview_stopped) }
            executor.execute {
                try {
                    val metadata = BankAudition.play(item.file, wave, semitones) { token != generation.get() }
                    ui { if (token == generation.get()) {
                        previewStopped = null
                        state.text = activity.getString(R.string.bank_sample_info, metadata.sampleRate, activity.getString(if (metadata.channels == 2) R.string.bank_stereo else R.string.bank_mono), metadata.sampler?.loops?.size ?: 0)
                    } }
                } catch (_: Exception) {
                    ui { if (token == generation.get()) { previewStopped = null; state.text = activity.getString(R.string.bank_preview_failed) } }
                } finally { ui { if (token == generation.get()) audioManager.abandonAudioFocusRequest(focus) } }
            }
        }
    }

    companion object { const val REQUEST_IMPORT = 12 }
}
