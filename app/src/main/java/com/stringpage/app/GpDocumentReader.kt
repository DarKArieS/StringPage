@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)
package com.stringpage.app

import alphaTab.Settings
import alphaTab.core.ecmaScript.Uint8Array
import alphaTab.importer.ScoreLoader
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/** Reads one document at a time so a batch never keeps every score and audio file in memory. */
class GpDocumentReader(private val context: Context) {
    fun name(uri: Uri): String = (if (uri.scheme == "file") File(uri.path ?: "").name else {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }).orEmpty().ifBlank { appString(R.string.library_local_score) }

    fun read(uri: Uri, requireGpExtension: Boolean = false): Pair<String, ByteArray> {
        val label = name(uri)
        if (requireGpExtension) require(label.substringAfterLast('.', "").lowercase(Locale.ROOT) in EXTENSIONS) {
            appString(R.string.error_gp_unsupported)
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MainActivity.MAX_FILE) { appString(R.string.error_gp_too_large) }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: throw IllegalArgumentException(appString(R.string.error_gp_unreadable))
        return label to bytes
    }

    fun validate(uri: Uri): RecentLibrary.Entry {
        val (label, bytes) = read(uri, true)
        val score = ScoreLoader.loadScoreFromBytes(Uint8Array(bytes.asUByteArray()), Settings())
        require(score.tracks.length > 0 && score.masterBars.length > 0) { appString(R.string.error_gp_empty) }
        return entry(uri, label, score)
    }

    fun entry(uri: Uri, label: String, score: alphaTab.model.Score) = RecentLibrary.Entry(
        uri.toString(), score.title.ifBlank { label.substringBeforeLast('.') }.take(512), label,
        score.artist.trim().take(512), score.masterBars.length.toInt(), score.tracks.length.toInt(),
        score.tempo.toInt()
    )

    companion object { private val EXTENSIONS = setOf("gp", "gpx", "gp3", "gp4", "gp5", "gtp") }
}
