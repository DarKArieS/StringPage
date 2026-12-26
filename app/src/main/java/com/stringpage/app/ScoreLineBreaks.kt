@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.model.Score
import org.json.JSONArray
import org.json.JSONObject

/** Forced system breaks are kept per track by alphaTab (the indices of bars that
 * start a new system), but its GP writer drops them. Our exports add a small
 * private ZIP member, which Guitar Pro ignores, and reading it restores them. */
internal object ScoreLineBreaks {
    const val MEMBER = "StringPage/LineBreaks.json"
    const val MAX_BYTES = 1024 * 1024
    private const val VERSION = 1

    fun of(score: Score): List<List<Int>> {
        val bars = score.masterBars.length.toInt()
        return score.tracks.toList().map { track ->
            track.lineBreaks?.map { it.toInt() }?.filter { it in 1 until bars }?.distinct()?.sorted().orEmpty()
        }
    }

    /** Null when no track has a forced break, so ordinary exports are unchanged. */
    fun encode(score: Score): ByteArray? {
        val tracks = of(score)
        if (tracks.all { it.isEmpty() }) return null
        return JSONObject().put("version", VERSION).put("tracks", JSONArray(tracks.map { JSONArray(it) }))
            .toString().toByteArray(Charsets.UTF_8)
    }

    /** Null for an unknown or damaged member; layout must never block opening a score. */
    fun decode(bytes: ByteArray): List<List<Int>>? = runCatching {
        if (bytes.size > MAX_BYTES) return null
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        if (root.optInt("version") != VERSION) return null
        val tracks = root.getJSONArray("tracks")
        List(tracks.length()) { index ->
            val bars = tracks.getJSONArray(index)
            List(bars.length()) { bars.getInt(it) }
        }
    }.getOrNull()

    /** Ignores a member written for a different track layout. */
    fun restore(score: Score, tracks: List<List<Int>>?) {
        if (tracks == null || tracks.size != score.tracks.length.toInt()) return
        val bars = score.masterBars.length.toInt()
        for ((index, track) in score.tracks.withIndex()) {
            val breaks = tracks[index].filter { it in 1 until bars }.distinct()
            track.lineBreaks = if (breaks.isEmpty()) null else alphaTab.core.ecmaScript.Set(breaks.map(Int::toDouble))
        }
    }
}
