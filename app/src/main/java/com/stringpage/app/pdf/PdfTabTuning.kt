package com.stringpage.app.pdf

import com.stringpage.app.R
import com.stringpage.app.appString
import kotlin.math.abs

internal object PdfTabTuning {
    private val standardGuitar = listOf(64, 59, 55, 50, 45, 40, 35, 30, 25)
    private val standardBass = listOf(43, 38, 33, 28, 23)
    private val bassLabel = Regex("""贝[斯司]|貝[斯司]|ベース|(?<![a-z])bass(?![a-z])""", RegexOption.IGNORE_CASE)
    private val printedPitch = Regex("""^\s*=\s*([A-Ga-g])([#♯b♭]?)(-?\d)?\s*$""")
    private val namedPitch = Regex("""^([A-Ga-g])([#♯b♭]?)(-?\d)$""")
    private val pitches = mapOf('C' to 0, 'D' to 2, 'E' to 4, 'F' to 5, 'G' to 7, 'A' to 9, 'B' to 11)

    fun standard(strings: Int, bass: Boolean = strings <= 5): List<Int> = when {
        strings <= 5 -> standardBass.take(strings)
        strings == 6 && bass -> listOf(48) + standardBass
        else -> standardGuitar.take(strings)
    }

    fun isBass(strings: Int, tuning: List<Int>?, label: String): Boolean = strings <= 5 ||
        (strings == 6 && (tuning?.let { it.size == 6 && it.max() <= 53 && it.min() <= 29 } ?: bassLabel.containsMatchIn(label)))

    fun read(geometry: PdfGeometry, staves: List<PdfTabStaff>, documentLabel: String = ""): List<PdfTabTrack> {
        val limit = staves.first().let { it.notation?.top ?: it.tab.top }
        val text = geometry.text.filter { it.y < limit - 4 }
        val labels = text.filter { it.text.trim().equals("Standard tuning", true) ||
            printedPitch.matches(it.text) || it.text.trim().split(Regex("\\s+")).let { words -> words.size in 4..9 && words.all(namedPitch::matches) } }
            .sortedBy { it.x }
        // The header prints one tuning block per track. Multiple altered strings are stacked in a block.
        val blocks = ArrayList<MutableList<PdfText>>()
        for (label in labels) {
            val block = blocks.lastOrNull()?.takeIf { abs(it.first().x - label.x) < 14 }
            if (block == null) blocks.add(arrayListOf(label)) else block.add(label)
        }
        return staves.mapIndexed { index, staff ->
            val strings = staff.tab.rows.size
            val block = blocks.takeIf { it.size == staves.size }?.get(index)
            val printedName = block?.firstOrNull()?.let { label ->
                text.filter { span -> label.y - span.y in 5.0..15.0 && label.x - span.x in -3.0..15.0 &&
                    abs(span.size - label.size) < 2 && span.text.any(Char::isLetter) && !span.font.contains("Bravura", true) }
                    .maxByOrNull { it.y }?.text?.trim()
            }?.take(70).orEmpty()
            val hint = printedName.ifBlank {
                if (staves.size == 1) documentLabel + " " + text.joinToString(" ") { it.text } else ""
            }
            val bass = isBass(strings, null, hint)
            val tuning = block?.let { parseBlock(geometry, it, strings, bass) }
                ?: standard(strings, true).takeIf { block == null && bass }
            val instrument = appString(if (isBass(strings, tuning, hint)) R.string.pdf_track_bass else R.string.pdf_track_guitar)
            val name = printedName.ifBlank { if (staves.size == 1) instrument else "$instrument ${index + 1}" }
            PdfTabTrack(name, strings, tuning, emptyList())
        }
    }

    private fun parseBlock(geometry: PdfGeometry, block: List<PdfText>, strings: Int, bass: Boolean): List<Int>? {
        val defaults = standard(strings, bass)
        val full = block.singleOrNull()?.text?.trim()?.split(Regex("\\s+"))
            ?.takeIf { it.size == strings }?.mapNotNull { parseNamedPitch(it) }
        if (full != null && full.size == strings) return if (full.first() < full.last()) full.reversed() else full
        if (block.singleOrNull()?.text?.trim()?.equals("Standard tuning", true) == true) return defaults
        val tuning = defaults.toMutableList()
        val used = HashSet<Int>()
        for (label in block) {
            val match = printedPitch.matchEntire(label.text) ?: return null
            val glyph = geometry.text.singleOrNull {
                it.text.length == 1 && it.text[0] in '\ue834'..'\ue83c' && label.x - it.right in -1.0..5.0 && abs(label.y - it.y) < 3
            } ?: return null
            val string = glyph.text[0] - '\ue834'
            if (string !in 0 until strings || !used.add(string)) return null
            val pc = pitchClass(match.groupValues[1], match.groupValues[2])
            tuning[string] = match.groupValues[3].toIntOrNull()?.let { (it + 1) * 12 + pc }
                ?: (tuning[string] - 6..tuning[string] + 5).first { ((it % 12) + 12) % 12 == (pc + 12) % 12 }
        }
        return tuning.takeIf { it.all { midi -> midi in 0..96 } }
    }

    fun parseNamedPitch(text: String): Int? {
        val match = namedPitch.matchEntire(text) ?: return null
        val octave = match.groupValues[3].toInt()
        return ((octave + 1) * 12 + pitchClass(match.groupValues[1], match.groupValues[2])).takeIf { it in 0..96 }
    }

    fun name(pitch: Int): String = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")[pitch % 12] + (pitch / 12 - 1)

    private fun pitchClass(letter: String, accidental: String): Int = pitches.getValue(letter.first().uppercaseChar()) + when (accidental) {
        "#", "♯" -> 1
        "b", "♭" -> -1
        else -> 0
    }
}
