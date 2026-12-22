package com.stringpage.app

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.annotation.StringRes
import androidx.core.widget.doAfterTextChanged
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class LibraryHome(
    context: Context,
    private val store: RecentLibrary,
    private val openScore: (RecentLibrary.Entry) -> Unit,
    private val openProject: (ScoreProjects.Revision) -> Unit,
    private val removeScore: (String) -> Unit,
    private val historyChanged: () -> Unit,
    private val pick: () -> Unit,
    private val create: () -> Unit,
    private val manageHistory: () -> Unit,
    private val manageProjects: (String?) -> Unit,
    private val more: (View) -> Unit,
    private val back: () -> Unit
) : LinearLayout(context) {
    private enum class Shelf(@StringRes val title: Int, val icon: String) {
        ALL(R.string.library_shelf_all, "library"), RECENT(R.string.library_shelf_recent, "clock"),
        STARS(R.string.library_shelf_stars, "star"), PROJECTS(R.string.library_shelf_projects, "edit"),
        PLAYLIST(R.string.library_shelf_playlist, "track")
    }
    private data class Item(val title: String, val detail: String, val score: RecentLibrary.Entry? = null,
                            val project: ScoreProjects.Revision? = null)

    private var shelf = Shelf.ALL
    private var playlist: String? = null
    private var query = ""
    private var alphabetical = false
    private var wide = false
    private var compact = false
    private var widthDp = 0
    private var hasReader = false
    private var files = emptyList<RecentLibrary.Entry>()
    private var history = emptyList<RecentLibrary.Entry>()
    private var stars = emptySet<String>()
    private var lists = emptyList<RecentLibrary.Playlist>()
    private var projects = emptyList<ScoreProjects.Revision>()
    private var lastDocument: String? = null
    private var lastProject: String? = null
    private var resumeHint = ""
    private var items = emptyList<Item>()
    private val date = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault())
    private val collator = Collator.getInstance()
    private val rows = Rows()
    private val nav = LinearLayout(context)
    private val body = column()
    private val returnButton = action(str(R.string.library_back_to_score), "back") { back() }
    private val list = ListView(context).apply {
        id = R.id.library_rows
        divider = null
        isVerticalScrollBarEnabled = false
        adapter = rows
        setSelector(android.R.color.transparent)
        setOnItemClickListener { _, _, position, _ ->
            val item = items.getOrNull(position - 1) ?: return@setOnItemClickListener
            hideInput()
            item.score?.let(openScore)
            item.project?.let(openProject)
        }
    }
    private val search = EditText(context).apply {
        id = R.id.library_search
        hint = str(R.string.library_search_hint)
        contentDescription = str(R.string.library_search_description)
        textSize = 14f
        setSingleLine()
        setTextColor(AppUi.ink)
        setHintTextColor(AppUi.muted)
        setPadding(dp(14), 0, dp(10), 0)
        setCompoundDrawables(AppUi.icon(context, "search", AppUi.muted, 18), null, null, null)
        compoundDrawablePadding = dp(8)
        background = AppUi.surface(context, AppUi.panel, 14, AppUi.line)
        doAfterTextChanged { query = it.toString().trim(); filter(true) }
        setOnEditorActionListener { _, _, _ -> hideInput(); true }
    }

    init {
        id = R.id.library_home
        setBackgroundColor(AppUi.canvas)
        isClickable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        requestFocus()
    }

    private fun dp(value: Int) = AppUi.dp(context, value)
    private fun str(@StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun column() = LinearLayout(context).apply { orientation = VERTICAL }
    private fun label(value: String, size: Float = 14f, color: Int = AppUi.ink) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun action(value: String, glyph: String, primary: Boolean = false, iconOnly: Boolean = false,
                       block: (View) -> Unit) = label(if (iconOnly) "" else value, 14f,
        if (primary) AppUi.onAccent else AppUi.ink).apply {
        typeface = AppUi.medium
        contentDescription = value
        tooltipText = value
        gravity = Gravity.CENTER
        val space = dp(if (iconOnly) 14 else if (widthDp < 420) 8 else 14)
        setPadding(space, 0, space, 0)
        minimumWidth = dp(48)
        setCompoundDrawables(AppUi.icon(context, glyph, currentTextColor, 20), null, null, null)
        compoundDrawablePadding = if (iconOnly) 0 else dp(6)
        background = if (primary) AppUi.primaryAction(context, 14)
            else AppUi.ripple(context, Color.TRANSPARENT, 14)
        setOnClickListener { block(it) }
    }

    fun hideInput() {
        if (search.hasFocus()) {
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
            requestFocus()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val width = (w / resources.displayMetrics.density).toInt()
        val short = h < dp(400)
        if (width == 0 || width == widthDp && short == compact) return
        widthDp = width
        wide = width >= 840
        compact = short
        post { if (isAttachedToWindow) layoutHome() }
    }

    private fun layoutHome() {
        val first = list.firstVisiblePosition
        val top = list.getChildAt(0)?.top ?: 0
        removeAllViews()
        body.removeAllViews()
        listOf(search, returnButton, nav, body, list).forEach { (it.parent as? ViewGroup)?.removeView(it) }
        val margin = if (wide) 28 else 14
        val bar = row().apply {
            setPadding(dp(margin), dp(if (compact) 2 else 8), dp(6), dp(if (compact) 2 else 8))
            setBackgroundColor(AppUi.panel)
        }
        val logo = ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) }
        bar.addView(logo, LayoutParams(dp(38), dp(38)))
        bar.addView(label(str(R.string.brand_name), 21f).apply { typeface = AppUi.medium }, LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        returnButton.visibility = if (hasReader) VISIBLE else GONE
        val tiny = widthDp < 460
        returnButton.text = if (tiny) "" else str(R.string.library_back_to_score)
        returnButton.compoundDrawablePadding = if (tiny) 0 else dp(6)
        bar.addView(returnButton, LayoutParams(-2, dp(48)))
        bar.addView(action(str(R.string.library_new_score), "add", iconOnly = tiny) { create() }, LayoutParams(-2, dp(48)))
        bar.addView(action(str(if (tiny) R.string.library_import_short else R.string.library_import_gp), "import", true) { pick() }.apply {
            contentDescription = str(R.string.library_import_gp_file)
        }, LayoutParams(-2, dp(46)))
        bar.addView(action(str(R.string.common_more), "more", iconOnly = true, block = more), LayoutParams(dp(48), dp(48)))
        val content = column()
        content.addView(bar, LayoutParams(-1, -2))
        content.addView(View(context).apply { setBackgroundColor(AppUi.line) }, LayoutParams(-1, dp(1)))
        val middle = row()
        content.addView(middle, LayoutParams(-1, 0, 1f))
        addView(content, LayoutParams(-1, -1))
        nav.orientation = if (wide) VERTICAL else HORIZONTAL
        if (wide) {
            nav.setPadding(dp(14), dp(20), dp(14), dp(20))
            middle.addView(ScrollView(context).apply {
                setBackgroundColor(AppUi.panel)
                addView(nav)
            }, LayoutParams(dp(if (widthDp >= 1100) 232 else 198), -1))
        } else {
            nav.setPadding(dp(10), dp(4), dp(10), dp(4))
            body.addView(HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(nav)
            }, LayoutParams(-1, -2))
        }
        middle.addView(body, LayoutParams(0, -1, 1f))
        val tools = row().apply { setPadding(dp(margin), dp(if (wide) 20 else 0), dp(margin), dp(if (wide) 16 else 6)) }
        tools.addView(search, LayoutParams(0, dp(46), 1f))
        tools.addView(action(str(R.string.library_sort), "sort", iconOnly = true) {
            AlertDialog.Builder(context).setTitle(R.string.library_sort_title)
                .setSingleChoiceItems(arrayOf(str(R.string.library_sort_recent), str(R.string.library_sort_name)), if (alphabetical) 1 else 0) { dialog, which ->
                    alphabetical = which == 1
                    filter(true)
                    dialog.dismiss()
                }.show()
        }, LayoutParams(dp(48), dp(48)))
        body.addView(tools)
        list.setPadding(dp(margin), 0, dp(margin), dp(20))
        body.addView(list, LayoutParams(-1, 0, 1f))
        showNav()
        rows.notifyDataSetChanged()
        list.setSelectionFromTop(first, top)
    }

    fun refresh(active: Boolean, lastUri: String?, projectId: String?, hint: String) {
        hasReader = active
        returnButton.visibility = if (active) VISIBLE else GONE
        lastDocument = lastUri
        lastProject = projectId
        resumeHint = hint
        reload()
    }

    fun setProjects(all: List<ScoreProjects.Revision>) {
        projects = all.sortedByDescending { it.number }.distinctBy { it.id }.sortedByDescending { it.savedAt }
        filter(false)
    }

    private fun reload() {
        files = store.catalog()
        history = store.entries()
        stars = store.favorites()
        lists = store.playlists()
        showNav()
        filter(false)
    }

    private fun select(section: Shelf, name: String? = null) {
        hideInput()
        shelf = section
        playlist = name
        search.hint = str(if (section == Shelf.PROJECTS) R.string.library_search_projects_hint else R.string.library_search_hint)
        search.text.clear()
        showNav()
        filter(true)
    }

    private fun showNav() {
        nav.removeAllViews()
        fun tab(section: Shelf, name: String? = null) {
            val active = shelf == section && name == playlist
            val title = name ?: str(section.title)
            val color = if (active) AppUi.accent else AppUi.ink
            val button = action(title, section.icon) { select(section, name) }.apply {
                setTextColor(color)
                gravity = Gravity.CENTER_VERTICAL
                setCompoundDrawables(if (wide) AppUi.icon(context, section.icon, color, 19) else null, null, null, null)
                compoundDrawablePadding = dp(10)
                background = AppUi.ripple(context, if (active) AppUi.selected else Color.TRANSPARENT, 14)
                isSelected = active
                maxWidth = dp(180)
            }
            nav.addView(button, LayoutParams(if (wide) -1 else -2, dp(48)))
            if (active && !wide) button.post {
                (nav.parent as? HorizontalScrollView)?.let { scroll ->
                    if (button.right > scroll.scrollX + scroll.width || button.left < scroll.scrollX)
                        scroll.scrollTo((button.left - dp(12)).coerceAtLeast(0), 0)
                }
            }
        }
        Shelf.entries.filter { it != Shelf.PLAYLIST }.forEach { tab(it) }
        if (wide) nav.addView(View(context).apply { setBackgroundColor(AppUi.line) },
            LayoutParams(-1, dp(1)).apply { topMargin = dp(18); bottomMargin = dp(10) })
        nav.addView(action(str(R.string.library_new_playlist), "add") { editList() }.apply { gravity = Gravity.CENTER_VERTICAL },
            LayoutParams(if (wide) -1 else -2, dp(48)))
        lists.forEach { tab(Shelf.PLAYLIST, it.name) }
    }

    private fun filter(reset: Boolean) {
        val selected = lists.find { it.name == playlist }
        val data = when (shelf) {
            Shelf.PROJECTS -> projects.map { Item(it.title, str(R.string.library_project_detail, it.number, date.format(Date(it.savedAt))), project = it) }
            else -> when (shelf) {
                Shelf.RECENT -> history
                Shelf.STARS -> files.filter { it.uri in stars }
                Shelf.PLAYLIST -> files.filter { selected?.members?.contains(it.uri) == true }
                else -> files
            }.map { entry ->
                val info = buildList {
                    if (entry.artist.isNotEmpty()) add(entry.artist)
                    if (entry.bars > 0) add(resources.getQuantityString(R.plurals.common_bar_count, entry.bars, entry.bars))
                    if (entry.tracks > 0) add(resources.getQuantityString(R.plurals.library_track_count, entry.tracks, entry.tracks))
                    if (entry.bpm > 0) add("${entry.bpm} BPM")
                }
                Item(entry.name, if (info.isEmpty()) entry.fileName.ifBlank { str(R.string.library_local_score) } else info.joinToString("  ·  "), entry)
            }
        }
        val matched = if (query.isEmpty()) data else data.filter {
            it.title.contains(query, true) || it.score?.artist?.contains(query, true) == true ||
                it.score?.fileName?.contains(query, true) == true
        }
        items = if (alphabetical) matched.sortedWith { a, b -> collator.compare(a.title, b.title) } else matched
        rows.notifyDataSetChanged()
        if (reset) list.setSelection(0)
    }

    private fun header() = column().apply {
        if (shelf == Shelf.ALL && query.isEmpty() && !compact) {
            val score = history.find { it.uri == lastDocument }
            val project = projects.find { it.id == lastProject } ?: projects.firstOrNull().takeIf { score == null }
            val banner = LibraryBanner(context)
            when {
                project != null -> banner.bind(str(R.string.library_continue_editing), project.title,
                    str(R.string.library_project_banner_detail, project.number), wide) { openProject(project) }
                score != null -> banner.bind(str(R.string.library_continue_practice), score.name,
                    resumeHint.ifBlank { score.artist.ifBlank { score.fileName } }, wide) { openScore(score) }
                files.isEmpty() -> banner.bind(str(R.string.library_import_gp_file), str(R.string.library_open_local_score),
                    str(R.string.library_supported_formats), wide, pick)
            }
            if (banner.hasOnClickListeners()) addView(banner, LayoutParams(-1, -2))
        }
        val heading = row()
        val title = playlist ?: str(shelf.title)
        heading.addView(label("$title  ·  ${items.size}", if (wide) 19f else 16f).apply {
            typeface = AppUi.medium
        }, LayoutParams(0, -2, 1f))
        val extra = when (shelf) {
            Shelf.RECENT -> action(str(R.string.library_manage_history), "clock") { manageHistory() }
            Shelf.PROJECTS -> action(str(R.string.library_manage_versions), "edit") { manageProjects(null) }
            Shelf.PLAYLIST -> action(str(R.string.library_manage_playlist), "more") { listOptions() }
            else -> null
        }
        if (extra != null) heading.addView(extra, LayoutParams(-2, dp(48)))
        addView(heading, LayoutParams(-1, dp(if (wide && !compact) 62 else 48)))
        if (items.isEmpty()) {
            val message = str(when {
                query.isNotBlank() -> R.string.library_empty_search
                shelf == Shelf.STARS -> R.string.library_empty_stars
                shelf == Shelf.PLAYLIST -> R.string.library_empty_playlist
                shelf == Shelf.PROJECTS -> R.string.library_empty_projects
                shelf == Shelf.RECENT -> R.string.library_empty_recent
                else -> R.string.library_empty_all
            })
            val box = column().apply {
                background = AppUi.surface(context, AppUi.panel, 16)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(24), dp(14), dp(24))
                addView(label(message, 14f, AppUi.muted).apply { setSingleLine(false); gravity = Gravity.CENTER })
                val button = when {
                    query.isNotBlank() -> action(str(R.string.library_clear_search), "close") { search.text.clear() }
                    shelf == Shelf.ALL || shelf == Shelf.PROJECTS -> action(str(R.string.library_new_score), "add") { create() }
                    else -> action(str(R.string.library_browse_all), "library") { select(Shelf.ALL) }
                }
                addView(button, LayoutParams(-2, dp(48)).apply { topMargin = dp(8) })
            }
            addView(box, LayoutParams(-1, -2))
        }
    }

    private inner class Rows : BaseAdapter() {
        override fun getCount() = items.size + 1
        override fun getItem(position: Int) = items.getOrNull(position - 1)
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (position == 0) 0 else 1
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = position > 0
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = getItem(position) ?: return header()
            val holder = convertView?.tag as? Holder ?: Holder()
            holder.bind(item)
            return holder.root
        }
    }

    private inner class Holder {
        val root = column().apply { tag = this@Holder }
        val icon = ImageView(context).apply { setPadding(dp(10), dp(11), dp(10), dp(11)) }
        val title = label("", 16f).apply { typeface = AppUi.medium }
        val summary = label("", 12.5f, AppUi.muted)
        val star = action(str(R.string.library_star), "star", iconOnly = true) {}
        val options = action(str(R.string.common_more), "more", iconOnly = true) {}

        init {
            val line = row().apply {
                setPadding(dp(12), dp(10), dp(4), dp(10))
                minimumHeight = dp(70)
                background = AppUi.ripple(context, AppUi.panel, 15)
            }
            line.addView(icon, LayoutParams(dp(42), dp(44)))
            val text = column()
            text.addView(title)
            text.addView(summary, LayoutParams(-1, -2).apply { topMargin = dp(3) })
            line.addView(text, LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            line.addView(star, LayoutParams(dp(48), dp(48)))
            line.addView(options, LayoutParams(dp(48), dp(48)))
            root.addView(line, LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        }

        fun bind(item: Item) {
            val score = item.score
            title.text = item.title
            summary.text = item.detail
            icon.background = AppUi.surface(context, if (score == null) AppUi.control else AppUi.selected, 12)
            icon.setImageDrawable(AppUi.icon(context, if (score == null) "edit" else "score", AppUi.accent, 22))
            icon.scaleType = ImageView.ScaleType.CENTER
            star.visibility = if (score == null) GONE else VISIBLE
            if (score != null) {
                val starred = score.uri in stars
                val glyph = if (starred) "starred" else "star"
                star.setCompoundDrawables(AppUi.icon(context, glyph, if (starred) AppUi.accent else AppUi.muted, 20), null, null, null)
                star.contentDescription = str(if (starred) R.string.library_unstar_item else R.string.library_star_item, item.title)
                star.tooltipText = star.contentDescription
                star.setOnClickListener {
                    store.toggleFavorite(score.uri)
                    stars = store.favorites()
                    filter(false)
                }
            }
            options.contentDescription = str(R.string.common_more_for, item.title)
            options.setOnClickListener {
                if (score == null) manageProjects(item.project?.id) else scoreOptions(score)
            }
        }
    }

    private fun scoreOptions(score: RecentLibrary.Entry) {
        val choices = mutableListOf(str(R.string.library_add_to_playlist), str(R.string.library_remove_from_library))
        if (shelf == Shelf.RECENT) choices.add(str(R.string.library_remove_from_recent))
        AlertDialog.Builder(context).setTitle(score.name)
            .setItems(choices.toTypedArray()) { _, index ->
                when (index) {
                    0 -> chooseLists(score)
                    1 -> AlertDialog.Builder(context).setTitle(str(R.string.library_remove_confirm_title, score.name))
                        .setMessage(R.string.library_remove_confirm_message)
                        .setNegativeButton(R.string.common_cancel, null).setPositiveButton(R.string.common_remove) { _, _ ->
                            store.remove(setOf(score.uri), fromCatalog = true)
                            removeScore(score.uri)
                            reload()
                        }.show()
                    2 -> { store.remove(setOf(score.uri)); historyChanged(); reload() }
                }
            }.show()
    }

    private fun chooseLists(score: RecentLibrary.Entry) {
        if (lists.isEmpty()) { editList(include = score.uri); return }
        val names = lists.map { it.name }.toTypedArray()
        val selected = BooleanArray(lists.size) { score.uri in lists[it].members }
        AlertDialog.Builder(context).setTitle(R.string.library_choose_playlists)
            .setMultiChoiceItems(names, selected) { _, index, checked -> selected[index] = checked }
            .setPositiveButton(R.string.common_save) { _, _ ->
                store.setMembership(score.uri, names.filterIndexed { i, _ -> selected[i] }.toSet())
                reload()
            }.setNegativeButton(R.string.common_cancel, null)
            .setNeutralButton(R.string.library_new_playlist) { _, _ -> editList(include = score.uri) }.show()
    }

    private fun listOptions() {
        val name = playlist ?: return
        AlertDialog.Builder(context).setTitle(name).setItems(arrayOf(str(R.string.common_rename), str(R.string.library_delete_playlist))) { _, index ->
            if (index == 0) editList(name)
            else AlertDialog.Builder(context).setTitle(str(R.string.library_delete_playlist_title, name))
                .setMessage(R.string.library_delete_playlist_message).setNegativeButton(R.string.common_cancel, null)
                .setPositiveButton(R.string.common_delete) { _, _ ->
                    store.deletePlaylist(name)
                    reload()
                    select(Shelf.ALL)
                }.show()
        }.show()
    }

    private fun editList(previous: String? = null, include: String? = null) {
        val field = EditText(context).apply {
            hint = str(R.string.library_playlist_name_hint)
            filters = arrayOf(InputFilter.LengthFilter(48))
            setSingleLine()
            setText(previous.orEmpty())
            selectAll()
        }
        val dialog = AlertDialog.Builder(context).setTitle(if (previous == null) R.string.library_new_playlist else R.string.common_rename)
            .setView(column().apply { setPadding(dp(20), dp(8), dp(20), 0); addView(field) })
            .setPositiveButton(R.string.common_save, null).setNegativeButton(R.string.common_cancel, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            if (store.savePlaylist(name, previous, include)) {
                reload()
                select(Shelf.PLAYLIST, name)
                dialog.dismiss()
            } else field.error = str(if (name.isBlank()) R.string.common_enter_name else R.string.library_playlist_name_taken)
        }
    }
}
