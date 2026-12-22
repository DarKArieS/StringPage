@file:OptIn(kotlin.contracts.ExperimentalContracts::class)
package com.stringpage.app

import alphaTab.model.Score
import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.json.JSONObject

/** Per-document annotations are kept separate from the score and the source GP file. */
internal class ReaderBookmarks(context: Context) {
    private val prefs = context.getSharedPreferences("reader-bookmarks", Context.MODE_PRIVATE)

    fun read(key: String?, count: Int): Map<Int, String> {
        if (key == null) return emptyMap()
        val data = runCatching { JSONObject(prefs.getString(key, "{}") ?: "{}") }.getOrNull() ?: return emptyMap()
        return buildMap {
            for (item in data.keys()) {
                val number = item.toIntOrNull() ?: continue
                if (number in 1..count) put(number, data.optString(item).take(100))
            }
        }
    }

    fun save(key: String?, marks: Map<Int, String>) {
        if (key == null) return
        if (marks.isEmpty()) remove(key)
        else {
            val data = JSONObject()
            marks.forEach { (number, text) -> data.put(number.toString(), text) }
            prefs.edit().putString(key, data.toString()).apply()
        }
    }

    fun remove(key: String) = prefs.edit().remove(key).apply()

    fun remap(marks: Map<Int, String>, edit: ScoreStructure.BarEdit) = buildMap {
        marks.forEach { (number, text) -> edit.map(number - 1)?.let { put(it + 1, text) } }
    }
}

internal class ReaderNavigation(
    private val context: Context,
    score: Score,
    private val current: Int,
    private var notes: Map<Int, String>,
    private val goto: (Int) -> Boolean,
    private val save: (Map<Int, String>) -> Unit
) {
    private val count = score.masterBars.length.toInt()
    private val sections = buildMap {
        for (bar in score.masterBars) {
            val section = bar.section ?: continue
            val title = listOf(section.marker, section.text).filter { it.isNotBlank() }.distinct().joinToString("  ")
            if (title.isNotEmpty()) put(bar.index.toInt() + 1, title)
        }
    }

    private fun dp(n: Int) = AppUi.dp(context, n)
    private fun label(value: String, color: Int = AppUi.ink) = TextView(context).apply {
        text = value
        textSize = 14f
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }

    fun show() {
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(8))
        }
        val dialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.navigation_title))
            .setView(body).setNegativeButton(context.getString(R.string.common_close), null).create()
        val field = EditText(context).apply {
            id = R.id.reader_jump
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
            setText(current.toString())
            setSelectAllOnFocus(true)
            contentDescription = context.getString(R.string.navigation_bar_input)
            gravity = Gravity.CENTER
        }
        fun target(): Int? {
            val value = field.text.toString().toIntOrNull()
            if (value != null && value in 1..count) return value
            field.error = context.getString(R.string.navigation_bar_error, count)
            return null
        }
        fun seek(number: Int) {
            if (goto(number)) dialog.dismiss()
            else Toast.makeText(context, context.getString(R.string.navigation_jump_failed), Toast.LENGTH_SHORT).show()
        }
        fun add(number: Int) { dialog.dismiss(); edit(number) }
        val line = row()
        line.addView(field, LinearLayout.LayoutParams(0, dp(52), 1f))
        line.addView(label("/ $count", AppUi.muted))
        line.addView(label(context.getString(R.string.navigation_jump), AppUi.onAccent).apply {
            background = AppUi.primaryAction(context, 14)
            gravity = Gravity.CENTER
            setOnClickListener { target()?.let(::seek) }
        }, LinearLayout.LayoutParams(dp(68), dp(48)))
        field.setOnEditorActionListener { _, _, _ -> target()?.let(::seek); true }
        body.addView(line)
        body.addView(label(context.getString(R.string.navigation_bookmark_hint), AppUi.accent).apply {
            gravity = Gravity.CENTER
            setOnClickListener { target()?.let(::add) }
        }, LinearLayout.LayoutParams(-1, dp(48)))
        val numbers = (sections.keys + notes.keys).sorted()
        if (numbers.isEmpty()) {
            body.addView(label(context.getString(R.string.navigation_empty), AppUi.muted).apply { gravity = Gravity.CENTER })
        } else {
            body.addView(ListView(context).apply {
                dividerHeight = dp(1)
                adapter = object : BaseAdapter() {
                    override fun getCount() = numbers.size
                    override fun getItem(position: Int) = numbers[position]
                    override fun getItemId(position: Int) = getItem(position).toLong()
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val n = getItem(position)
                        val caption = listOfNotNull(sections[n], notes[n]).joinToString("  ·  ")
                        return row().apply {
                            minimumHeight = dp(54)
                            addView(label("$n", AppUi.accent).apply { typeface = AppUi.medium },
                                LinearLayout.LayoutParams(dp(60), -2))
                            addView(label(caption).apply { maxLines = 3 }, LinearLayout.LayoutParams(0, -2, 1f))
                            addView(ImageButton(context).apply {
                                background = AppUi.ripple(context, AppUi.control, 14)
                                setImageDrawable(AppUi.icon(context, if (n in notes) "edit" else "add", AppUi.accent, 20))
                                setPadding(dp(14), dp(14), dp(14), dp(14))
                                isFocusable = false
                                contentDescription = context.getString(R.string.bookmark_edit_description, n)
                                setOnClickListener { add(n) }
                            }, LinearLayout.LayoutParams(dp(48), dp(48)))
                        }
                    }
                }
                setOnItemClickListener { _, _, position, _ -> seek(numbers[position]) }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        dialog.show()
    }

    private fun edit(number: Int) {
        val field = EditText(context).apply {
            hint = context.getString(R.string.bookmark_hint)
            filters = arrayOf(InputFilter.LengthFilter(100))
            maxLines = 3
            setText(notes[number].orEmpty())
            selectAll()
        }
        val dialog = AlertDialog.Builder(context).setTitle(context.getString(R.string.bookmark_title, number))
            .setView(row().apply {
                setPadding(dp(22), dp(8), dp(22), dp(8))
                addView(field, LinearLayout.LayoutParams(-1, -2))
            }).setNegativeButton(context.getString(R.string.common_cancel), null).setPositiveButton(context.getString(R.string.common_save)) { _, _ ->
                val text = field.text.toString().trim().ifEmpty { context.getString(R.string.bookmark_default) }
                save(notes + (number to text))
            }
        if (number in notes) dialog.setNeutralButton(context.getString(R.string.common_delete)) { _, _ -> save(notes - number) }
        dialog.show()
    }
}
