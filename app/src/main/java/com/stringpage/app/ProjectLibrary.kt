package com.stringpage.app

import android.app.AlertDialog
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The project list contains local editable copies. Removing one never touches the imported URI. */
internal class ProjectLibrary(
    private val context: Context,
    private val activeId: String?,
    private val open: (ScoreProjects.Revision, Boolean) -> Unit,
    private val remove: (ScoreProjects.Revision) -> Unit
) {
    private fun dp(value: Int) = AppUi.dp(context, value)
    private fun label(value: String, size: Float, tone: Int) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(tone)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
    private fun timestamp(revision: ScoreProjects.Revision) = dateFormat.format(Date(revision.savedAt))

    fun show(revisions: List<ScoreProjects.Revision>) {
        val groups = revisions.groupBy { it.id }.values.sortedByDescending { it.first().savedAt }
        if (groups.isEmpty()) {
            AlertDialog.Builder(context).setTitle(context.getString(R.string.reader_my_projects))
                .setMessage(context.getString(R.string.project_empty_message))
                .setPositiveButton(context.getString(R.string.common_ok), null).show()
            return
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }
        val dialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.reader_my_projects))
            .setView(ScrollView(context).apply { addView(column) }).setNegativeButton(context.getString(R.string.common_close), null).create()
        for (history in groups) {
            val latest = history.first()
            val current = latest.id == activeId
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = AppUi.surface(context, if (current) AppUi.selected else AppUi.control, 14)
            }
            val info = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                background = AppUi.ripple(context, android.graphics.Color.TRANSPARENT, 14)
                setPadding(dp(14), dp(12), dp(4), dp(12))
                val title = label(latest.title, 16f, AppUi.ink).apply { typeface = AppUi.medium }
                addView(title)
                val state = if (current) context.getString(R.string.project_current) else context.getResources().getQuantityString(R.plurals.project_version_count, history.size, history.size)
                addView(label("$state · ${timestamp(latest)}", 12f, AppUi.muted).apply {
                    setPadding(0, dp(5), 0, 0)
                })
                contentDescription = context.getString(R.string.project_open_description, latest.title)
                setOnClickListener {
                    dialog.dismiss()
                    if (!current) open(latest, false)
                }
            }
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(context).apply {
                contentDescription = context.getString(R.string.project_manage_description, latest.title)
                background = AppUi.ripple(context, android.graphics.Color.TRANSPARENT)
                setPadding(dp(14), 0, 0, 0)
                AppUi.iconButton(this, "more", AppUi.accent, 20)
                setOnClickListener { options(dialog, history, current) }
            }, LinearLayout.LayoutParams(dp(50), dp(50)))
            column.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        dialog.show()
    }

    fun showOptions(history: List<ScoreProjects.Revision>) {
        if (history.isNotEmpty()) options(null, history, history.first().id == activeId)
    }

    private fun options(library: AlertDialog?, history: List<ScoreProjects.Revision>, current: Boolean) {
        val latest = history.first()
        val actions = mutableListOf(context.getString(R.string.project_history), context.getString(R.string.project_save_as_new),
            context.getString(R.string.project_delete))
        AlertDialog.Builder(context).setTitle(latest.title).setItems(actions.toTypedArray()) { _, choice ->
            when (choice) {
                0 -> {
                    val labels = history.mapIndexed { index, revision ->
                        val kind = context.getString(if (revision.checkpoint) R.string.project_saved_manually else R.string.project_saved_automatically)
                        val label = context.getString(R.string.project_revision, kind, revision.number, timestamp(revision))
                        if (index == 0) context.getString(R.string.project_revision_current, label) else label
                    }
                    AlertDialog.Builder(context).setTitle(context.getString(R.string.project_history))
                        .setItems(labels.toTypedArray()) { _, index ->
                            AlertDialog.Builder(context).setTitle(context.getString(R.string.project_save_as_new_title))
                                .setMessage(history[index].title + "\n" + timestamp(history[index]))
                                .setPositiveButton(context.getString(R.string.project_save_as_new_confirm)) { _, _ -> library?.dismiss(); open(history[index], true) }
                                .setNegativeButton(context.getString(R.string.common_cancel), null).show()
                        }.setNegativeButton(context.getString(R.string.common_back), null).show()
                }
                1 -> { library?.dismiss(); open(latest, true) }
                2 -> AlertDialog.Builder(context).setTitle(context.getString(R.string.project_delete_title, latest.title))
                    .setMessage(context.getString(R.string.project_delete_message, history.size) +
                        if (current) "\n" + context.getString(R.string.project_delete_current_message) else "")
                    .setPositiveButton(context.getString(R.string.common_delete)) { _, _ -> library?.dismiss(); remove(latest) }
                    .setNegativeButton(context.getString(R.string.common_cancel), null).show()
            }
        }.show()
    }
}
