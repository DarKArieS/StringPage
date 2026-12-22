package com.stringpage.app.pdf

import com.stringpage.app.R
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.View
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.stringpage.app.AppUi
import com.stringpage.app.ReaderTheme
import com.stringpage.app.GpDocumentReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

class PdfConvertActivity : AppCompatActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private var source: Uri? = null
    private var document: PdfConversionDocument? = null
    private var sourceFile: File? = null
    private var sourceName = ""
    private var page = 1
    private var pageData: PageData? = null
    private var wholeScore: List<PdfTabTrack>? = null
    private var wholeBpm: Int? = null
    private var skippedPages = emptyList<Int>()
    private var selectedTracks: Set<Int>? = null
    private val tuningOverrides = HashMap<Int, List<Int>>()
    private val corrections = HashMap<String, String>()
    private val confirmedCorrections = HashSet<String>()
    private val reviewDrafts by lazy { PdfReviewDrafts(this) }
    private var reviewId: String? = null
    private var meterOverride: PdfMeter? = null
    private var selected: IntRange? = null
    private var focused = -1
    private var tempo: Int? = null
    private var pendingSave: File? = null
    private var saveLocation: SaveLocation? = null
    private var busy = false
    private var message: String? = null  // null shows the intro text
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var picker: Button

    private data class PageData(val bitmap: Bitmap?, val result: PdfTabResult?, val error: String?)
    private data class SaveLocation(val uri: Uri?)

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) open(uri, 1)
    }
    private val saveDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        saveLocation = SaveLocation(uri)
        finishPendingSave()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ReaderTheme.read(this).applyTo(this)
        super.onCreate(savedInstanceState)
        selectedTracks = savedInstanceState?.getIntArray("tracks")?.toSet()
        val restoredMeter = savedInstanceState?.getIntArray("scannedMeter")
        if (restoredMeter?.size == 2) meterOverride = PdfMeter(restoredMeter[0], restoredMeter[1])
        savedInstanceState?.getBundle("corrections")?.let { bundle ->
            for (key in bundle.keySet()) bundle.getString(key)?.let { corrections[key] = it }
        }
        savedInstanceState?.getStringArrayList("confirmedCorrections")?.let(confirmedCorrections::addAll)
        savedInstanceState?.getBundle("tunings")?.let { bundle ->
            for (key in bundle.keySet()) key.toIntOrNull()?.let { index ->
                bundle.getIntArray(key)?.let { tuningOverrides[index] = it.toList() }
            }
        }
        pendingSave = privatePreviewFile(cacheDir, savedInstanceState?.getString("pendingSave"))
        if (savedInstanceState?.getBoolean("saveLocationReturned") == true) {
            saveLocation = SaveLocation(savedInstanceState.getString("saveLocation")?.let(Uri::parse))
        }
        buildLayout()
        val uri = savedInstanceState?.getString("source")?.let(Uri::parse) ?: intent.data
        if (uri != null) {
            val from = savedInstanceState?.getInt("start", -1) ?: -1
            val to = savedInstanceState?.getInt("end", -1) ?: -1
            open(uri, savedInstanceState?.getInt("page", 1) ?: 1, savedInstanceState?.let { from..to }, savedInstanceState?.getInt("tempo", -1),
                savedInstanceState?.getBoolean("wholeScore") == true)
        }
        finishPendingSave()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("source", source?.toString())
        outState.putInt("page", page)
        outState.putInt("start", selected?.first ?: -1)
        outState.putInt("end", selected?.last ?: -1)
        outState.putInt("tempo", tempo ?: -1)
        outState.putIntArray("tracks", selectedTracks?.toIntArray())
        outState.putIntArray("scannedMeter", meterOverride?.let { intArrayOf(it.beats, it.unit) })
        outState.putBoolean("wholeScore", wholeScore != null)
        outState.putString("pendingSave", pendingSave?.name)
        outState.putBoolean("saveLocationReturned", saveLocation != null)
        outState.putString("saveLocation", saveLocation?.uri?.toString())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        buildLayout()
    }

    override fun onDestroy() {
        io.shutdownNow()
        sourceFile?.delete()
        if (isFinishing) pendingSave?.delete()
        super.onDestroy()
    }

    private fun buildLayout() {
        val root = column().apply { setBackgroundColor(AppUi.canvas) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        val toolbar = row().apply { setPadding(dp(12), dp(4), dp(12), dp(4)); setBackgroundColor(AppUi.panel) }
        toolbar.addView(button(getString(R.string.common_back)) { finish() })
        toolbar.addView(label(getString(R.string.menu_pdf_to_gp), 20f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        picker = button(getString(R.string.pdf_choose), true) { openDocument.launch(arrayOf("application/pdf")) }
        toolbar.addView(picker)
        root.addView(toolbar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        status = label("", 14f, AppUi.muted).apply { setPadding(dp(16), dp(8), dp(16), dp(8)); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        root.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true }
        root.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(4)))
        content = column()
        root.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        renderPage()
    }

    private fun open(uri: Uri, requestedPage: Int, savedRange: IntRange? = null, savedTempo: Int? = null, restoreWhole: Boolean = false) {
        if (busy || uri.scheme != "content") return
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        catch (_: SecurityException) { /* Access may be temporary for files shared by another app. */ }
        runTask(getString(R.string.pdf_reading), {
            val label = GpDocumentReader(this).name(uri).substringBeforeLast('.').trim().take(90).ifEmpty { getString(R.string.pdf_default_name) }
            val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val size = stream.read(buffer)
                    if (size < 0) break
                    pdfRequire(output.size() <= VectorPdf.MAX_FILE_BYTES - size, R.string.pdf_error_file_too_large)
                    output.write(buffer, 0, size)
                }
                output.toByteArray()
            } ?: throw PdfConversionException(getString(R.string.bank_error_read))
            val file = File.createTempFile("pdf-source-", ".pdf", cacheDir)
            try {
                file.writeBytes(bytes)
                val model = PdfConversionDocument(file, bytes, assets, label)
                val id = PdfReviewDrafts.id(bytes)
                val draft = reviewDrafts.load(id)
                val index = ((if (savedRange == null) draft?.page else null) ?: requestedPage).coerceIn(1, model.pageCount)
                OpenPdf(label, model, file, index, scan(model, index), id, draft)
            } catch (error: Exception) {
                file.delete()
                throw error
            }
        }) { opened ->
            if (savedRange == null || opened.draft != null) {
                selectedTracks = null; tuningOverrides.clear(); meterOverride = null; corrections.clear()
                confirmedCorrections.clear()
                opened.draft?.let { draft ->
                    selectedTracks = draft.tracks
                    tuningOverrides.putAll(draft.tunings)
                    meterOverride = draft.meter
                    corrections.putAll(draft.corrections)
                    confirmedCorrections.addAll(draft.confirmed)
                }
            }
            reviewId = opened.id
            source = uri
            sourceFile?.delete()
            sourceFile = opened.file
            sourceName = opened.label
            document = opened.model
            wholeScore = null
            wholeBpm = null
            skippedPages = emptyList()
            page = opened.page
            tempo = opened.draft?.bpm ?: savedTempo?.takeIf { it in 20..400 }
            val resumeWhole = if (savedRange != null) restoreWhole else opened.draft?.whole == true
            val resumeRange = savedRange ?: opened.draft?.range
            showPage(opened.data, resumeRange.takeUnless { resumeWhole }, persist = !resumeWhole)
            if (resumeWhole) scanWhole(resumeRange)
        }
    }

    private data class OpenPdf(val label: String, val model: PdfConversionDocument, val file: File, val page: Int,
                               val data: PageData, val id: String, val draft: PdfReviewDraft?)

    private fun persistReview() {
        val id = reviewId ?: return
        reviewDrafts.save(id, PdfReviewDraft(page, wholeScore != null, selected, tempo, meterOverride, selectedTracks,
            tuningOverrides, corrections, confirmedCorrections))
    }

    private fun scan(model: PdfConversionDocument, index: Int): PageData {
        val result = try { Result.success(model.read(index)) }
        catch (error: PdfConversionException) { Result.failure(error) }
        val preview = runCatching { model.preview(index) }.getOrNull()
        return PageData(preview, result.getOrNull(), result.exceptionOrNull()?.message)
    }

    private fun turnPage(change: Int, onShown: (() -> Unit)? = null) {
        val model = document ?: return
        val index = page + change
        if (index !in 1..model.pageCount || busy) return
        runTask(getString(R.string.pdf_scanning_page, index), { scan(model, index) }) { result ->
            page = index
            showPage(result, selected.takeIf { wholeScore != null })
            onShown?.invoke()
        }
    }

    private data class WholePdf(val bpm: Int?, val tracks: List<PdfTabTrack>, val skipped: List<Int>)

    private fun scanWhole(savedRange: IntRange? = null) {
        val model = document ?: return
        runTask(getString(R.string.pdf_scanning_all, model.pageCount), {
            val skipped = ArrayList<Int>()
            var first: PdfTabResult? = null
            var all = emptyList<ArrayList<PdfTabBar>>()
            var firstError: String? = null
            for (index in 1..model.pageCount) {
                try {
                    val result = model.read(index)
                    if (first == null) {
                        first = result
                        all = result.tracks.map { ArrayList() }
                    } else {
                        val compatible = result.tracks.size == first.tracks.size && result.tracks.zip(first.tracks).all { (track, base) ->
                            track.strings == base.strings && (track.tuning == null || base.tuning == null || track.tuning == base.tuning)
                        }
                        pdfRequire(compatible, R.string.pdf_error_page_incompatible)
                    }
                    for ((track, staff) in result.tracks.withIndex()) all[track].addAll(staff.bars)
                } catch (error: PdfConversionException) {
                    skipped.add(index)
                    if (firstError == null) firstError = getString(R.string.pdf_page_error, index, error.message.orEmpty())
                }
                pdfRequire(all.sumOf { it.size } <= 8_000, R.string.pdf_error_too_many_bars)
            }
            val start = first ?: throw PdfConversionException(firstError ?: getString(R.string.pdf_error_no_pages_converted))
            WholePdf(start.bpm, start.tracks.zip(all) { track, bars -> track.copy(bars = bars) }, skipped)
        }) { result ->
            wholeBpm = result.bpm
            wholeScore = result.tracks
            skippedPages = result.skipped
            pageData?.let { showPage(it, savedRange) }
        }
    }

    private fun showPage(data: PageData, savedRange: IntRange? = null, persist: Boolean = true) {
        pageData = data
        focused = -1
        val tracks = chosenTracks()
        val bars = scopeBars(tracks)
        selected = savedRange?.takeIf { !it.isEmpty() && it.first >= 0 && it.last in bars.indices }
            ?: bars.indices.takeIf { bars.isNotEmpty() && bars.all { it.issues.isEmpty() } && !pdfRangeHasPageGap(bars, it) }
        val blocked = bars.count { it.issues.isNotEmpty() }
        val review = bars.count { it.review.isNotEmpty() && it.issues.isEmpty() }
        val scope = when {
            data.result?.scanned == true && wholeScore != null -> getString(R.string.pdf_scope_scanned_whole)
            data.result?.scanned == true -> getString(R.string.pdf_scope_scanned_page)
            wholeScore != null -> getString(R.string.pdf_scope_whole)
            else -> getString(R.string.pdf_scope_page)
        }
        val summary = getString(R.string.pdf_summary, scope, bars.size, tracks.size, blocked, review)
        message = when {
            wholeScore != null && skippedPages.isNotEmpty() -> getString(R.string.pdf_summary_skipped, summary, skippedPages.joinToString(getString(R.string.list_separator), limit = 6))
            else -> data.error ?: summary
        }
        renderPage()
        if (persist) persistReview()
    }

    private fun availableTracks() = wholeScore ?: pageData?.result?.tracks.orEmpty()

    private fun chosenTrackEntries(): List<Pair<Int, PdfTabTrack>> {
        val available = availableTracks()
        val selectedIndices = selectedTracks?.filter { it in available.indices }?.takeIf { it.isNotEmpty() }
        return available.mapIndexedNotNull { index, track ->
            if (selectedIndices?.contains(index) == false) null else index to track.withTuning(tuningOverrides[index]).copy(
                bars = track.bars.map { bar -> correctedBar(index, track.strings, bar) })
        }
    }

    private fun chosenTracks() = chosenTrackEntries().map { it.second }

    private fun correctedBar(index: Int, strings: Int, original: PdfTabBar): PdfTabBar {
        val meter = meterOverride.takeIf { original.provisionalMeter || original.scanned }
        val bar = if (meter != null && meter != original.meter) {
            val issues = original.issues.filterNot { isPdfMeasureLengthIssue(it, original.meter) }
            original.copy(meter = meter, issues = if (pdfBeatsFit(original.beats, meter)) issues else issues + getString(R.string.pdf_issue_rhythm_short, meter))
        } else original
        val key = "$index/${bar.number}"
        val edited = corrections[key] ?: return bar
        return try { PdfTabCorrection.review(bar, strings, edited, key in confirmedCorrections) }
        catch (error: PdfConversionException) { bar.copy(issues = bar.issues + error.message.orEmpty()) }
    }

    private fun scopeBars(tracks: List<PdfTabTrack>): List<PdfTabBar> {
        val first = tracks.firstOrNull()?.bars.orEmpty()
        if (tracks.size < 2) return first
        return first.mapIndexed { i, bar ->
            bar.copy(issues = tracks.flatMap { it.bars[i].issues }.distinct(), review = tracks.flatMap { it.bars[i].review }.distinct())
        }
    }

    private fun startTempo(bars: List<PdfTabBar>, from: Int = selected?.first ?: 0): Int? = tempo ?: bars.take(from + 1)
        .asReversed().firstNotNullOfOrNull { it.bpm } ?: if (wholeScore != null) wholeBpm else pageData?.result?.bpm

    private fun renderPage() {
        content.removeAllViews()
        updateStatus()
        val model = document ?: return
        val data = pageData ?: return
        val nav = row().apply { setPadding(dp(12), 0, dp(12), dp(4)) }
        nav.addView(button(getString(R.string.pdf_previous_page)) { turnPage(-1) }.apply { isEnabled = !busy && page > 1 })
        nav.addView(label(getString(R.string.pdf_page_of, page, model.pageCount), 14f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        nav.addView(button(getString(R.string.pdf_next_page)) { turnPage(1) }.apply { isEnabled = !busy && page < model.pageCount })
        if (model.pageCount > 1) nav.addView(button(if (wholeScore == null) getString(R.string.pdf_convert_whole) else getString(R.string.pdf_current_page_only)) {
            if (wholeScore == null) scanWhole() else { wholeScore = null; showPage(data) }
        }.apply { isEnabled = !busy })
        content.addView(nav)
        val panels = row().apply { setPadding(dp(12), 0, dp(12), dp(8)) }
        val wide = resources.configuration.screenWidthDp >= 720
        if (!wide) panels.orientation = LinearLayout.VERTICAL
        content.addView(panels, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val controls = column().apply { setPadding(dp(12), dp(6), dp(12), dp(6)) }
        val list = ScrollView(this).apply { addView(controls) }
        val available = availableTracks()
        val entries = chosenTrackEntries()
        val tracks = entries.map { it.second }
        val bars = scopeBars(tracks)
        val marks = entries.flatMap { (index, track) ->
            track.bars.filter { it.page == page }.map { EditableBar(index, track, it) }
        }
        val bitmap = data.bitmap
        var preview: PagePreview? = null
        if (bitmap != null) {
            preview = PagePreview(bitmap, marks).apply { contentDescription = getString(R.string.pdf_page_description, page) }
            val pane = ScrollView(this).apply { isFillViewport = wide; addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
            panels.addView(pane, if (wide) LinearLayout.LayoutParams(0, MATCH_PARENT, 1.2f)
                else LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            preview.host = pane
        }
        panels.addView(list, if (wide) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            else LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        controls.addView(label(sourceName, 18f, bold = true))
        val instruments = row()
        if (available.size > 1) instruments.addView(button(getString(R.string.pdf_tracks_button, tracks.size, available.size)) { chooseTracks(available) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val scanned = data.result?.scanned == true
        val needsMeter = needsMeterConfirmation(bars)
        val bpm = startTempo(bars)
        val exportProblems = exportProblems(data, tracks, bars, bpm, needsMeter)
        val output = exportControls(exportProblems)
        if (bars.isEmpty()) {
            if (instruments.childCount > 0) controls.addView(instruments)
            addExportControls(output, controls, wide)
            return
        }
        val needsTuning = tracks.any { it.tuning == null }
        if (!busy && (needsTuning || needsMeter || bpm == null)) {
            controls.addView(suggestSettings(data, entries, bars, bpm, needsMeter))
        }
        val tuningLabel = tracks.singleOrNull()?.takeIf { it.isBass }?.let { getString(R.string.pdf_bass_tuning, it.strings) }
            ?: if (needsTuning) getString(R.string.pdf_set_tuning) else getString(R.string.pdf_tuning)
        instruments.addView(button(tuningLabel) { chooseTuning(available) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        controls.addView(instruments)
        val configuration = row()
        configuration.addView(button(bpm?.let { "$it BPM" } ?: getString(R.string.pdf_set_tempo)) { editTempo(bpm) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        configuration.addView(button(getString(R.string.pdf_choose_range)) { editRange(bars) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.5f))
        controls.addView(configuration)
        val verification = row()
        if (scanned || bars.any { it.provisionalMeter }) verification.addView(button(if (needsMeter) getString(R.string.pdf_confirm_meter) else getString(R.string.pdf_meter_settings)) {
            editMeter(meterOverride ?: (bars.firstOrNull { it.provisionalMeter } ?: bars.first()).meter)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        verification.addView(button(getString(R.string.pdf_fix_bar)) { chooseBarToCorrect(marks) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        controls.addView(verification)
        if (scanned) controls.addView(label(getString(R.string.pdf_check_scanned), 13f, AppUi.muted))
        val range = selected?.takeIf { validRange(it, bars) }
        val blockedAt = (range ?: bars.indices).firstOrNull { bars[it].issues.isNotEmpty() }
        if (!busy && blockedAt != null) {
            val entry = entries.firstNotNullOfOrNull { (index, track) ->
                track.bars[blockedAt].takeIf { it.issues.isNotEmpty() }?.let { EditableBar(index, track, it) }
            }
            if (entry != null) controls.addView(button(getString(R.string.pdf_review_bar, barLabel(entry.bar, blockedAt))) { openReview(entry) })
        }
        if (!busy && (blockedAt != null || range == null || pdfRangeHasPageGap(bars, range))) {
            pdfLongestReadyRange(bars) { index -> tracks.any { it.bars[index].beats.any { beat -> beat.notes.isNotEmpty() } } }?.let { ready ->
                controls.addView(button(getString(R.string.pdf_use_ready_range, rangeLabel(bars, ready))) {
                    showPage(data, ready)
                })
            }
        }
        controls.addView(label(if (range == null) getString(R.string.pdf_choose_continuous)
            else getString(R.string.pdf_selected_range, rangeLabel(bars, range)),
            13f, AppUi.muted))
        addExportControls(output, controls, wide)
        if (marks.all { it.bar.issues.isEmpty() && it.bar.review.isEmpty() }) return
        controls.addView(label(getString(R.string.pdf_review_bars), 15f, bold = true).apply { setPadding(0, dp(8), 0, 0) })
        for ((index, entry) in marks.withIndex()) {
            val (_, track, bar) = entry
            if (bar.issues.isEmpty() && bar.review.isEmpty()) continue
            val detail = (bar.issues + bar.review).first()
            val context = if (tracks.size > 1) "${track.name} · ${barLabel(bar, index)}" else barLabel(bar, index)
            controls.addView(button("$context · $detail") {
                focused = index
                preview?.focusBar(index)
                editBar(entry)
            })
        }
    }

    private fun validRange(range: IntRange, bars: List<PdfTabBar>) =
        !range.isEmpty() && range.first in bars.indices && range.last in bars.indices

    private fun rangeLabel(bars: List<PdfTabBar>, range: IntRange): String {
        val start = barLabel(bars[range.first], range.first)
        return if (range.first == range.last) start else getString(R.string.pdf_range, start, barLabel(bars[range.last], range.last))
    }

    private fun needsMeterConfirmation(bars: List<PdfTabBar>): Boolean {
        val range = selected?.takeIf { validRange(it, bars) } ?: bars.indices
        return meterOverride == null && range.any { bars[it].provisionalMeter }
    }

    private fun suggestSettings(data: PageData, entries: List<Pair<Int, PdfTabTrack>>, bars: List<PdfTabBar>,
                                bpm: Int?, needsMeter: Boolean) = column().apply {
        val untuned = entries.filter { it.second.tuning == null }
        val suggestedMeter = bars.firstOrNull { it.provisionalMeter }?.meter?.takeIf { needsMeter }
        val suggestions = listOfNotNull(getString(R.string.pdf_suggest_tempo).takeIf { bpm == null },
            getString(R.string.pdf_suggest_tuning).takeIf { untuned.isNotEmpty() }, suggestedMeter?.let { getString(R.string.pdf_suggest_meter, it) })
        addView(label(suggestions.joinToString(" · "), 13f, AppUi.muted))
        addView(button(getString(R.string.pdf_apply_suggestions)) {
            if (bpm == null) tempo = 100
            for ((index, track) in untuned) tuningOverrides[index] = track.standardPitches
            if (suggestedMeter != null) meterOverride = suggestedMeter
            showPage(data, selected)
        })
    }

    private fun openReview(entry: EditableBar) {
        if (entry.bar.page == page) editBar(entry)
        else turnPage(entry.bar.page - page) { editBar(entry) }
    }

    private fun exportProblems(data: PageData, tracks: List<PdfTabTrack>, bars: List<PdfTabBar>,
                               bpm: Int?, needsMeter: Boolean): List<String> {
        if (bars.isEmpty()) return listOf(data.error ?: if (availableTracks().isEmpty()) {
            getString(R.string.pdf_problem_no_bars)
        } else getString(R.string.pdf_problem_choose_tracks))
        return buildList {
            if (bpm == null) add(getString(R.string.pdf_problem_tempo))
            val untuned = tracks.filter { it.tuning == null }
            if (untuned.isNotEmpty()) {
                add(getString(R.string.pdf_problem_tuning, untuned.joinToString(getString(R.string.list_separator), limit = 3) { it.name }))
            }
            if (needsMeter) add(getString(R.string.pdf_problem_meter))
            val range = selected?.takeIf { validRange(it, bars) }
            val toReview = (range ?: bars.indices).firstOrNull { bars[it].issues.isNotEmpty() }
            if (toReview != null) {
                val bar = bars[toReview]
                val location = if (bar.page == page) "" else getString(R.string.pdf_problem_switch_page, bar.page)
                val issue = bar.issues.first().trimEnd('。', '！', '？', '.', '!', '?')
                add(getString(R.string.pdf_problem_review, barLabel(bar, toReview), issue, location))
            } else if (range == null) add(getString(R.string.pdf_problem_range))
            if (range != null && pdfRangeHasPageGap(bars, range)) {
                add(getString(R.string.pdf_problem_gap))
            }
        }
    }

    private fun exportControls(problems: List<String>) = column().apply {
        val waiting = busy || pendingSave != null
        if (!waiting && problems.isNotEmpty()) addView(label(getString(R.string.pdf_cannot_save, problems.first()), 13f, AppUi.muted).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        val actions = row()
        actions.addView(button(getString(R.string.sync_preview)) { encode(true) }.apply { isEnabled = !waiting && problems.isEmpty() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        actions.addView(button(getString(R.string.pdf_save_gp), problems.isEmpty()) { encode(false) }.apply { isEnabled = !waiting },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(actions)
    }

    private fun addExportControls(output: LinearLayout, controls: LinearLayout, wide: Boolean) {
        if (wide) controls.addView(output) else {
            output.setPadding(dp(12), dp(4), dp(12), dp(8))
            output.setBackgroundColor(AppUi.canvas)
            content.addView(output, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private data class EditableBar(val index: Int, val track: PdfTabTrack, val bar: PdfTabBar)

    private fun chooseBarToCorrect(marks: List<EditableBar>) {
        if (busy || marks.isEmpty()) return
        val labels = marks.map { getString(R.string.pdf_track_bar, it.track.name, it.bar.number) }.toTypedArray()
        AlertDialog.Builder(this).setTitle(getString(R.string.pdf_choose_page_bar)).setItems(labels) { _, index -> editBar(marks[index]) }.show()
    }

    private fun editBar(entry: EditableBar) {
        if (busy) return
        val (index, track, bar) = entry
        val key = "$index/${bar.number}"
        lateinit var dialog: AlertDialog
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTypeface(Typeface.MONOSPACE)
            minLines = 4; maxLines = 11
            setText(corrections[key] ?: PdfTabCorrection.format(bar.beats, track.strings))
        }
        val feedback = label("", 13f, AppUi.muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val recognized = column()
        var showAllBeats = false
        val advanced = column().apply { visibility = View.GONE }
        var suggestedRests = emptyList<PdfTabBeat>()
        var batchTargets = emptyList<RhythmTarget>()
        val timingOnly = PdfRhythmRepair.isTimingOnly(bar)
        val mustConfirm = bar.issues.any { !isPdfMeasureLengthIssue(it, bar.meter) } || bar.review.isNotEmpty() || key in confirmedCorrections
        val confirmed = CheckBox(this).apply {
            text = getString(R.string.pdf_confirmed_marks)
            isChecked = key in confirmedCorrections
            visibility = if (mustConfirm) View.VISIBLE else View.GONE
        }
        val rest = button(getString(R.string.pdf_fill_rests)) {
            field.append("\n" + PdfTabCorrection.format(suggestedRests, track.strings))
        }
        val duration = button(getString(R.string.pdf_pick_duration)) { editBeatDuration(field) }
        val audition = button(getString(R.string.pdf_preview_recognized)) {
            val beats = try { PdfTabCorrection.parseBeats(bar, track.strings, field.text.toString()) }
            catch (error: PdfConversionException) { feedback.text = error.message; return@button }
            previewReviewBar(track, bar, beats)
        }
        val batch = button(getString(R.string.pdf_apply_same_rhythm)) { confirmRhythmTargets(entry, field, batchTargets, dialog) }
        fun updateBeatTools() {
            val beats = try { PdfTabCorrection.parseBeats(bar, track.strings, field.text.toString()) }
            catch (_: PdfConversionException) { emptyList() }
            val complete = pdfBeatsFit(beats, bar.meter)
            suggestedRests = if (timingOnly) pdfTrailingRests(beats, bar.meter) else emptyList()
            val difference = (pdfBeatLength(beats) - bar.meter.length) * bar.meter.unit
            val count = java.math.BigDecimal.valueOf(kotlin.math.abs(difference))
                .setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            feedback.text = when {
                beats.isEmpty() -> getString(R.string.pdf_feedback_empty)
                complete -> getString(R.string.pdf_feedback_complete, bar.meter)
                difference > 0 -> getString(R.string.pdf_feedback_over, count, bar.meter.unit)
                suggestedRests.isNotEmpty() -> getString(R.string.pdf_feedback_short_rests, count)
                else -> getString(R.string.pdf_feedback_short, count, bar.meter.unit)
            }
            rest.visibility = if (suggestedRests.isEmpty()) View.GONE else View.VISIBLE
            duration.isEnabled = beats.isNotEmpty()
            audition.isEnabled = beats.any { it.notes.isNotEmpty() }
            val repair = PdfRhythmRepair.from(bar, beats)
            batchTargets = if (repair == null || key in corrections) emptyList() else track.bars.mapNotNull { candidate ->
                if (candidate.page != bar.page || candidate.number == bar.number || "$index/${candidate.number}" in corrections) null
                else repair.applyTo(candidate)?.let { RhythmTarget(candidate, it) }
            }
            batch.visibility = if (batchTargets.isEmpty()) View.GONE else View.VISIBLE
            batch.text = getString(R.string.pdf_batch_fix, batchTargets.size)
            recognized.removeAllViews()
            recognized.addView(label(getString(R.string.pdf_recognized), 14f, bold = true))
            beats.take(if (showAllBeats) beats.size else 6).forEachIndexed { beatIndex, beat ->
                recognized.addView(button(beatSummary(beat, track.strings, beatIndex)) { editBeatDuration(field, beatIndex) }.apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                    minHeight = dp(42)
                })
            }
            if (beats.size > 6) recognized.addView(button(if (showAllBeats) getString(R.string.pdf_collapse_groups) else getString(R.string.pdf_more_groups, beats.size - 6)) {
                showAllBeats = !showAllBeats
                updateBeatTools()
            })
        }
        field.doAfterTextChanged { updateBeatTools() }
        val form = column().apply {
            setPadding(dp(22), 0, dp(22), 0)
            val sideBySide = resources.configuration.screenWidthDp >= 720
            val comparison = if (sideBySide) row().apply { gravity = android.view.Gravity.TOP } else column()
            val original = column().apply {
                addView(label(getString(R.string.pdf_source), 14f, bold = true))
                sourceMeasure(bar)?.let { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, dp(if (sideBySide) 166 else 118))) }
                if (bar.reviewRegions.isNotEmpty()) addView(label(getString(R.string.pdf_boxes_hint), 13f, AppUi.muted))
            }
            if (sideBySide) {
                comparison.addView(original, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
                comparison.addView(recognized, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            } else {
                comparison.addView(original)
                comparison.addView(recognized)
            }
            addView(comparison)
            val details = bar.issues.filterNot { isPdfMeasureLengthIssue(it, bar.meter) } + bar.review
            if (details.isNotEmpty()) addView(label(details.joinToString("\n"), 13f, AppUi.muted))
            addView(feedback)
            val quick = row()
            quick.addView(duration, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            quick.addView(rest, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(quick)
            addView(audition)
            addView(batch)
            addView(confirmed)
            addView(button(getString(R.string.pdf_advanced_edit)) { advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
            advanced.addView(label(getString(R.string.pdf_help_syntax, track.strings), 13f))
            advanced.addView(label(getString(R.string.pdf_help_harmonics, track.strings), 13f))
            advanced.addView(label(getString(R.string.pdf_help_tremolo), 13f))
            advanced.addView(label(getString(R.string.pdf_help_whammy), 13f))
            advanced.addView(field)
            addView(advanced)
        }
        updateBeatTools()
        val scroll = ScrollView(this).apply { addView(form) }
        dialog = AlertDialog.Builder(this).setTitle(getString(R.string.pdf_bar_meter_title, bar.number, bar.meter)).setView(scroll)
            .setNegativeButton(getString(R.string.common_cancel), null).setPositiveButton(getString(R.string.common_apply), null)
            .setNeutralButton(if (corrections.containsKey(key)) getString(R.string.pdf_restore_recognized) else null) { _, _ ->
                corrections.remove(key); confirmedCorrections.remove(key); pageData?.let { showPage(it, selected) }
            }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = field.text.toString()
            try {
                val checked = PdfTabCorrection.review(bar, track.strings, value, confirmed.isChecked)
                corrections[key] = PdfTabCorrection.format(checked.beats, track.strings)
                if (confirmed.isChecked) confirmedCorrections.add(key) else confirmedCorrections.remove(key)
                dialog.dismiss(); pageData?.let { showPage(it, selected) }
            } catch (error: PdfConversionException) { feedback.text = error.message }
        }
    }

    private data class RhythmTarget(val bar: PdfTabBar, val beats: List<PdfTabBeat>)

    private fun confirmRhythmTargets(entry: EditableBar, field: EditText, targets: List<RhythmTarget>, editor: AlertDialog) {
        if (targets.isEmpty()) return
        val chosen = mutableSetOf<Int>()
        val form = column().apply {
            setPadding(dp(18), 0, dp(18), 0)
            addView(label(getString(R.string.pdf_same_rhythm_help), 14f))
        }
        lateinit var dialog: AlertDialog
        for (target in targets) {
            form.addView(CheckBox(this).apply {
                val timing = target.beats.take(8).joinToString(getString(R.string.list_separator)) { timingLabel(it) }
                text = getString(R.string.pdf_target_bar, target.bar.number, timing) + if (target.beats.size > 8) getString(R.string.pdf_target_more, target.beats.size) else ""
                setOnCheckedChangeListener { _, selected ->
                    if (selected) chosen.add(target.bar.number) else chosen.remove(target.bar.number)
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = chosen.isNotEmpty()
                }
            })
            sourceMeasure(target.bar)?.let { form.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, dp(90))) }
        }
        dialog = AlertDialog.Builder(this).setTitle(getString(R.string.pdf_apply_same_rhythm))
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton(getString(R.string.common_back), null)
            .setPositiveButton(getString(R.string.pdf_apply_selected)) { _, _ ->
                val correctionsToSave = buildMap {
                    put("${entry.index}/${entry.bar.number}", field.text.toString())
                    for (target in targets) if (target.bar.number in chosen) {
                        put("${entry.index}/${target.bar.number}", PdfTabCorrection.format(target.beats, entry.track.strings))
                    }
                }
                confirmedCorrections.removeAll(correctionsToSave.keys)
                corrections.putAll(correctionsToSave)
                editor.dismiss()
                pageData?.let { showPage(it, selected) }
            }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
    }

    private fun beatSummary(beat: PdfTabBeat, strings: Int, index: Int): String {
        val name = timingLabel(beat)
        val notes = beat.notes.sortedByDescending { it.string }.joinToString(getString(R.string.list_separator)) { note ->
            val string = strings - note.string + 1
            if (note.dead) getString(R.string.pdf_note_dead, string) else getString(R.string.pdf_note_fret, string, note.fret)
        }
        return "${index + 1}. $name · ${notes.ifEmpty { getString(R.string.entry_rest) }}"
    }

    private fun timingLabel(beat: PdfTabBeat): String = buildString {
        if (beat.grace != null) append(getString(R.string.pdf_timing_grace)).append(' ')
        if (beat.triplet) append(getString(R.string.pdf_timing_triplet)).append(' ')
        if (beat.dots > 0) append(if (beat.dots == 1) getString(R.string.entry_dots) else getString(R.string.entry_double_dot))
        append(when (beat.denominator) {
            1 -> getString(R.string.duration_whole); 2 -> getString(R.string.metronome_rhythm_half); 4 -> getString(R.string.metronome_rhythm_quarter); 8 -> getString(R.string.metronome_rhythm_eighth)
            16 -> getString(R.string.metronome_rhythm_sixteenth); 32 -> getString(R.string.duration_32nd); else -> getString(R.string.duration_64th)
        })
    }

    private fun editBeatDuration(field: EditText, group: Int? = null) {
        val lines = field.text.lineSequence().map(String::trim).filter(String::isNotEmpty).toMutableList()
        val prefix = Regex("^\\d{1,2}")
        val values = listOf(1, 2, 4, 8, 16, 32, 64)
        val names = arrayOf(getString(R.string.duration_whole), getString(R.string.metronome_rhythm_half), getString(R.string.metronome_rhythm_quarter), getString(R.string.metronome_rhythm_eighth), getString(R.string.metronome_rhythm_sixteenth), getString(R.string.duration_32nd), getString(R.string.duration_64th))
        val groups = lines.mapIndexed { i, line ->
            val before = prefix.find(line)?.value?.toIntOrNull()
            val name = names.getOrNull(before?.let(values::indexOf) ?: -1) ?: getString(R.string.pdf_duration_unknown)
            getString(R.string.pdf_group_item, i + 1, name, line.substringAfter(' ').take(24))
        }.toTypedArray()
        fun chooseDuration(beat: Int) {
            AlertDialog.Builder(this).setTitle(getString(R.string.pdf_group_duration_title, beat + 1)).setItems(names) { _, choice ->
                lines[beat] = lines[beat].replaceFirst(prefix, values[choice].toString())
                field.setText(lines.joinToString("\n"))
            }.show()
        }
        if (group != null) chooseDuration(group)
        else AlertDialog.Builder(this).setTitle(getString(R.string.pdf_choose_group)).setItems(groups) { _, beat ->
            chooseDuration(beat)
        }.show()
    }

    private fun sourceMeasure(bar: PdfTabBar): View? {
        val data = pageData ?: return null
        if (bar.page != page) return null
        val bitmap = data.bitmap ?: return null
        val pageWidth = data.result?.pageWidth ?: return null
        val scale = bitmap.width / pageWidth
        val box = bar.bounds
        val left = (box.left * scale).toInt().coerceIn(0, bitmap.width - 1)
        val top = (minOf(box.top, bar.reviewRegions.minOfOrNull { it.bounds.top } ?: box.top) * scale).toInt()
            .coerceIn(0, bitmap.height - 1)
        val right = (box.right * scale + 1).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (maxOf(box.bottom, bar.reviewRegions.maxOfOrNull { it.bounds.bottom } ?: box.bottom) * scale + 1).toInt()
            .coerceIn(top + 1, bitmap.height)
        val fragment = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        return object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            private val destination = RectF()

            init {
                setBackgroundColor(Color.WHITE)
                contentDescription = (listOf(getString(R.string.pdf_bar_source, bar.number)) + bar.reviewRegions.map { it.label })
                    .distinct().joinToString(getString(R.string.sentence_separator))
            }

            override fun onDraw(canvas: Canvas) {
                val factor = minOf(width.toFloat() / fragment.width, height.toFloat() / fragment.height)
                val dx = (width - fragment.width * factor) / 2
                val dy = (height - fragment.height * factor) / 2
                destination.set(dx, dy, width - dx, height - dy)
                paint.style = Paint.Style.FILL
                paint.color = Color.WHITE
                canvas.drawBitmap(fragment, null, destination, paint)
                canvas.save()
                canvas.clipRect(destination)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(1).toFloat()
                paint.color = 0xffb53e32.toInt()
                for (region in bar.reviewRegions) {
                    val b = region.bounds
                    canvas.drawRect(dx + ((b.left * scale - left) * factor).toFloat() - dp(2),
                        dy + ((b.top * scale - top) * factor).toFloat() - dp(2),
                        dx + ((b.right * scale - left) * factor).toFloat() + dp(2),
                        dy + ((b.bottom * scale - top) * factor).toFloat() + dp(2), paint)
                }
                canvas.restore()
            }
        }
    }

    private fun editMeter(current: PdfMeter) {
        if (busy) return
        val beats = numberField(getString(R.string.pdf_meter_beats), current.beats.toString())
        val unit = numberField(getString(R.string.pdf_meter_unit), current.unit.toString())
        val form = column().apply { setPadding(dp(24), 0, dp(24), 0); addView(beats); addView(unit) }
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.pdf_meter_settings)).setView(form)
            .setNegativeButton(getString(R.string.common_cancel), null).setPositiveButton(getString(R.string.pdf_confirm), null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val count = beats.text.toString().toIntOrNull()
            val base = unit.text.toString().toIntOrNull()
            if (count == null || count !in 1..32) beats.error = getString(R.string.pdf_meter_beats_error)
            else if (base == null || base !in setOf(1, 2, 4, 8, 16, 32)) unit.error = getString(R.string.pdf_meter_unit_error)
            else { meterOverride = PdfMeter(count, base); dialog.dismiss(); pageData?.let { showPage(it, selected) } }
        }
    }

    private fun chooseTracks(tracks: List<PdfTabTrack>) {
        if (busy) return
        val chosen = selectedTracks?.toMutableSet() ?: tracks.indices.toMutableSet()
        val values = tracks.map { getString(R.string.pdf_track_strings, it.name, it.strings) }.toTypedArray()
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.pdf_export_tracks))
            .setMultiChoiceItems(values, BooleanArray(values.size) { it in chosen }) { _, index, checked ->
                if (checked) chosen.add(index) else chosen.remove(index)
            }.setNegativeButton(getString(R.string.common_cancel), null).setPositiveButton(getString(R.string.common_ok_short), null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (chosen.isEmpty()) {
                android.widget.Toast.makeText(this, getString(R.string.pdf_choose_one_track), android.widget.Toast.LENGTH_SHORT).show()
            } else {
                selectedTracks = chosen.toSet()
                dialog.dismiss()
                pageData?.let { showPage(it, selected) }
            }
        }
    }

    private fun chooseTuning(tracks: List<PdfTabTrack>) {
        if (busy) return
        if (tracks.size == 1) { editTuning(0, tracks.first()); return }
        val options = tracks.mapIndexed { index, track ->
            val tuning = (tuningOverrides[index] ?: track.tuning)?.joinToString(" ", transform = PdfTabTuning::name)
            "${track.name} · ${tuning ?: getString(R.string.pdf_tuning_unset)}"
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle(getString(R.string.pdf_tunings_title)).setItems(options) { _, i -> editTuning(i, tracks[i]) }.show()
    }

    private fun editTuning(index: Int, track: PdfTabTrack) {
        val pitches = tuningOverrides[index]?.takeIf { it.size == track.strings } ?: track.tuning ?: track.standardPitches
        val field = EditText(this).apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(pitches.joinToString(" ", transform = PdfTabTuning::name))
        }
        val form = column().apply {
            setPadding(dp(24), 0, dp(24), 0)
            addView(label(getString(R.string.pdf_tuning_help, track.strings), 14f))
            if (track.strings in 4..6) addView(row().apply {
                fun preset(title: String, notes: List<Int>) {
                    addView(button(title) { field.setText(notes.joinToString(" ", transform = PdfTabTuning::name)) },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
                preset(getString(R.string.pdf_tuning_standard_bass), PdfTabTuning.standard(track.strings, true))
                when (track.strings) {
                    4 -> preset(getString(R.string.pdf_tuning_drop_d), listOf(43, 38, 33, 26))
                    5 -> preset(getString(R.string.pdf_tuning_high_c), listOf(48, 43, 38, 33, 28))
                    6 -> preset(getString(R.string.pdf_tuning_standard_guitar), PdfTabTuning.standard(6))
                }
            })
            addView(field)
        }
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.pdf_track_tuning_title, track.name)).setView(form)
            .setNegativeButton(getString(R.string.common_cancel), null).setPositiveButton(getString(R.string.common_ok_short), null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val words = field.text.toString().trim().split(Regex("\\s+"))
            val parsed = words.mapNotNull(PdfTabTuning::parseNamedPitch)
            if (words.size != track.strings || parsed.size != track.strings) {
                field.error = getString(R.string.pdf_tuning_error, track.strings)
            } else { tuningOverrides[index] = parsed; dialog.dismiss(); renderPage(); persistReview() }
        }
    }

    private fun editTempo(bpm: Int?) {
        if (busy) return
        val field = numberField("BPM", bpm?.toString().orEmpty())
        val form = column().apply { setPadding(dp(24), 0, dp(24), 0); addView(field) }
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.pdf_tempo_title)).setView(form)
            .setNegativeButton(getString(R.string.common_cancel), null).setPositiveButton(getString(R.string.common_ok_short), null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val parsed = field.text.toString().toIntOrNull()
            if (parsed == null || parsed !in 20..400) field.error = getString(R.string.pdf_tempo_error)
            else { tempo = parsed; dialog.dismiss(); renderPage(); persistReview() }
        }
    }

    private fun editRange(bars: List<PdfTabBar>) {
        if (busy) return
        val offset = bars.first().number.takeIf { start -> start > 0 && bars.withIndex().all { it.value.number == start + it.index } } ?: 1
        val from = numberField(getString(R.string.loop_from_bar), ((selected?.first ?: 0) + offset).toString())
        val to = numberField(getString(R.string.loop_to_bar), ((selected?.last ?: bars.lastIndex) + offset).toString())
        val form = column().apply {
            setPadding(dp(24), 0, dp(24), 0)
            addView(label(getString(R.string.pdf_range_help, offset, offset + bars.lastIndex), 14f))
            addView(from); addView(to)
        }
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.pdf_choose_range)).setView(form)
            .setNegativeButton(getString(R.string.common_cancel), null).setPositiveButton(getString(R.string.common_ok_short), null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val first = from.text.toString().toIntOrNull()?.minus(offset)
            val last = to.text.toString().toIntOrNull()?.minus(offset)
            if (first == null || last == null || first !in bars.indices || last !in first..bars.lastIndex) {
                to.error = getString(R.string.pdf_range_error)
            } else if ((first..last).any { bars[it].issues.isNotEmpty() }) {
                to.error = getString(R.string.pdf_range_unresolved)
            } else if (pdfRangeHasPageGap(bars, first..last)) {
                to.error = getString(R.string.pdf_range_gap)
            } else { selected = first..last; dialog.dismiss(); renderPage(); persistReview() }
        }
    }

    private fun encode(play: Boolean) {
        if (busy || pendingSave != null) return
        val data = pageData ?: return
        val tracks = chosenTracks()
        val bars = scopeBars(tracks)
        val bpm = startTempo(bars)
        val needsMeter = needsMeterConfirmation(bars)
        val problems = exportProblems(data, tracks, bars, bpm, needsMeter)
        if (problems.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle(if (play) getString(R.string.pdf_cannot_preview_title) else getString(R.string.pdf_cannot_save_title))
                .setMessage(problems.joinToString("\n\n"))
                .setPositiveButton(getString(R.string.common_ok), null).show()
            return
        }
        val range = checkNotNull(selected)
        val speed = checkNotNull(bpm)
        val extract = tracks.map { track -> track.copy(bars = track.bars.slice(range)) }
        val name = if (wholeScore != null) sourceName else getString(R.string.pdf_source_page, sourceName, page)
        runTask(getString(R.string.pdf_generating), { buildPreviewFile(name, speed, extract) },
            failure = getString(R.string.pdf_generate_failed)) { file ->
            if (play) {
                message = getString(R.string.pdf_generated, range.count(), tracks.size, speed)
                updateStatus()
                startActivity(Intent(this, PdfPreviewActivity::class.java).putExtra(PREVIEW_EXTRA, file.name))
            } else {
                pendingSave = file
                message = getString(R.string.pdf_choose_location)
                try {
                    saveDocument.launch("$name.gp")
                } catch (_: ActivityNotFoundException) {
                    pendingSave = null
                    file.delete()
                    message = getString(R.string.pdf_picker_failed)
                }
                renderPage()
            }
        }
    }

    private fun previewReviewBar(track: PdfTabTrack, bar: PdfTabBar, beats: List<PdfTabBeat>) {
        val bars = scopeBars(chosenTracks())
        val from = bars.indexOfFirst { it.number == bar.number }.coerceAtLeast(0)
        val speed = startTempo(bars, from) ?: 100
        val sampleBar = bar.copy(beats = beats + pdfTrailingRests(beats, bar.meter), issues = emptyList())
        val sample = track.copy(bars = listOf(sampleBar), tuning = track.tuning ?: track.standardPitches)
        runTask(getString(R.string.pdf_preparing_bar_preview, bar.number), {
            buildPreviewFile(getString(R.string.pdf_bar_preview_name, bar.number), speed, listOf(sample))
        }, failure = getString(R.string.pdf_bar_preview_failed)) { file ->
            message = getString(R.string.pdf_bar_preview_ready, bar.number)
            updateStatus()
            startActivity(Intent(this, PdfPreviewActivity::class.java).putExtra(PREVIEW_EXTRA, file.name)
                .putExtra(REVIEW_PLAYBACK_EXTRA, true))
        }
    }

    private fun buildPreviewFile(name: String, bpm: Int, tracks: List<PdfTabTrack>): File {
        val bytes = PdfTabGp.encodeTracks(name, bpm, tracks)
        val directory = File(cacheDir, PREVIEW_DIR).apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        directory.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { it.delete() }
        val output = File.createTempFile("tab-", ".gp", directory)
        try { output.writeBytes(bytes) } catch (error: Exception) { output.delete(); throw error }
        return output
    }

    private fun finishPendingSave() {
        // A picker result can arrive while the PDF is reopening after activity recreation.
        if (busy) return
        val location = saveLocation ?: return
        saveLocation = null
        val file = pendingSave
        pendingSave = null
        val uri = location.uri
        if (uri == null || file?.isFile != true) {
            message = if (uri == null) getString(R.string.pdf_save_cancelled) else getString(R.string.pdf_save_expired)
            file?.delete()
            renderPage()
            return
        }
        runTask(getString(R.string.pdf_saving), {
            try {
                file.inputStream().use { input ->
                    val out = contentResolver.openOutputStream(uri, "wt")
                        ?: throw PdfConversionException(getString(R.string.pdf_error_write_location))
                    out.use { input.copyTo(it) }
                }
            } catch (_: SecurityException) {
                throw PdfConversionException(getString(R.string.pdf_error_write_permission))
            } finally {
                file.delete()
            }
        }, failure = getString(R.string.pdf_save_failed)) {
            message = getString(R.string.pdf_saved)
            updateStatus()
        }
    }

    private fun <T> runTask(working: String, operation: () -> T,
                            failure: String = getString(R.string.pdf_operation_failed), display: (T) -> Unit) {
        if (busy) return
        busy = true
        message = working
        renderPage()
        io.execute {
            try {
                val result = operation()
                runOnUiThread {
                    if (isDestroyed || isFinishing) {
                        if (result is OpenPdf) result.file.delete()
                        if (result is File) result.delete()
                        return@runOnUiThread
                    }
                    busy = false
                    renderPage()
                    display(result)
                    finishPendingSave()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    busy = false
                    message = (error as? PdfConversionException)?.message ?: failure
                    renderPage()
                    finishPendingSave()
                }
            }
        }
    }

    private fun updateStatus() {
        status.text = message ?: getString(R.string.pdf_intro)
        progress.visibility = if (busy) View.VISIBLE else View.INVISIBLE
        picker.isEnabled = !busy
    }

    private fun barLabel(bar: PdfTabBar, index: Int) = if (bar.number > 0) getString(R.string.resume_bar, bar.number) else getString(R.string.pdf_page_bar, index + 1)
    private fun dp(value: Int) = AppUi.dp(this, value)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
    private fun label(value: String, size: Float, color: Int = AppUi.ink, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(4), dp(3), dp(4), dp(3))
    }
    private fun button(value: String, primary: Boolean = false, clicked: () -> Unit) = Button(this).apply {
        text = value; textSize = 14f; isAllCaps = false
        setTextColor(if (primary) AppUi.onAccent else AppUi.ink)
        background = AppUi.ripple(context, if (primary) AppUi.accent else AppUi.panel, border = if (primary) null else AppUi.line)
        setPadding(dp(8), 0, dp(8), 0); minimumHeight = dp(44); minHeight = dp(44)
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        setOnClickListener { clicked() }
    }
    private fun numberField(hint: String, value: String) = EditText(this).apply { this.hint = hint; inputType = InputType.TYPE_CLASS_NUMBER; setText(value) }

    private inner class PagePreview(private val bitmap: Bitmap, private val entries: List<EditableBar>) : View(this) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val destination = RectF()
        private val overlay = RectF()
        var host: ScrollView? = null
        private var touched = -1
        init { isClickable = entries.isNotEmpty() }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val scale = (pageData?.result?.pageWidth ?: 0.0) / width.coerceAtLeast(1)
                val x = event.x * scale
                val y = event.y * scale
                touched = entries.indexOfFirst { entry ->
                    val box = entry.bar.bounds
                    x >= box.left && x < box.right && y in box.top..box.bottom
                }
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean {
            val handled = super.performClick()
            val entry = entries.getOrNull(touched) ?: return handled
            focused = touched
            touched = -1
            invalidate()
            editBar(entry)
            return true
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(width, resolveSize((width * bitmap.height.toFloat() / bitmap.width).toInt(), heightMeasureSpec))
        }
        override fun onDraw(canvas: Canvas) {
            val imageHeight = width * bitmap.height.toFloat() / bitmap.width
            destination.set(0f, 0f, width.toFloat(), imageHeight)
            paint.color = Color.WHITE
            canvas.drawBitmap(bitmap, null, destination, paint)
            val result = pageData?.result ?: return
            val scale = width / result.pageWidth.toFloat()
            for ((index, entry) in entries.withIndex()) {
                val bar = entry.bar
                if (bar.page != page) continue
                paint.color = when {
                    focused == index -> 0x884ca98e.toInt()
                    bar.issues.isNotEmpty() -> 0x38c2562f
                    bar.review.isNotEmpty() -> 0x36e2a020
                    else -> continue
                }
                overlay.set((bar.bounds.left * scale).toFloat(), (bar.bounds.top * scale).toFloat(),
                    (bar.bounds.right * scale).toFloat(), (bar.bounds.bottom * scale).toFloat())
                canvas.drawRect(overlay, paint)
            }
        }
        fun focusBar(index: Int) {
            val result = pageData?.result ?: return
            val scale = width / result.pageWidth.toFloat()
            host?.smoothScrollTo(0, (entries[index].bar.bounds.top * scale - dp(16)).toInt().coerceAtLeast(0))
            invalidate()
        }
    }

    companion object {
        internal const val PREVIEW_EXTRA = "com.stringpage.app.PDF_PREVIEW"
        internal const val REVIEW_PLAYBACK_EXTRA = "com.stringpage.app.PDF_REVIEW_PLAYBACK"
        private const val PREVIEW_DIR = "pdf-gp-previews"
        internal fun privatePreviewFile(cache: File, name: String?): File? {
            if (name == null || !name.matches(Regex("tab-[0-9]+\\.gp"))) return null
            val root = File(cache, PREVIEW_DIR).canonicalFile
            val file = File(root, name).canonicalFile
            return file.takeIf { it.parentFile == root && it.isFile && it.length() in 1..4_194_304 }
        }
    }
}
