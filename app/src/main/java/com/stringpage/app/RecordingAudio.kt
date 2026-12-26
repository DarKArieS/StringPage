@file:OptIn(ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.core.ecmaScript.Uint8Array
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Validates the selected stream before it enters the score or its undo history. */
internal object RecordingAudio {
    const val MAX_BYTES = 32 * 1024 * 1024
    const val MAX_ALIGNMENT_MS = 2000
    const val PLAYBACK_PREFIX = "embedded-recording-"
    private val swept = AtomicBoolean()

    data class Clip(val bytes: Uint8Array, val durationMs: Long)

    fun alignmentKey(document: String, bytes: Uint8Array): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(document.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(bytes.buffer.asByteArray(), bytes.byteOffset.toInt(), bytes.length.toInt())
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun read(input: InputStream, cache: File): Clip {
        val file = File.createTempFile("recording-import-", ".audio", cache)
        try {
            file.outputStream().use { output ->
                val buffer = ByteArray(128 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    require(total <= MAX_BYTES) { appString(R.string.error_recording_too_large) }
                    output.write(buffer, 0, read)
                }
            }
            val duration = withAudioTrack(file) { source, format ->
                require(source.sampleTime >= 0L) { appString(R.string.error_recording_empty) }
                require(format.containsKey(MediaFormat.KEY_DURATION)) { appString(R.string.error_recording_duration) }
                (format.getLong(MediaFormat.KEY_DURATION) / 1000).also {
                    require(it > 0) { appString(R.string.error_recording_empty) }
                }
            }
            return Clip(Uint8Array(file.readBytes().asUByteArray()), duration)
        } finally {
            file.delete()
        }
    }

    fun <T> withAudioTrack(file: File, use: (MediaExtractor, MediaFormat) -> T): T {
        val extractor = MediaExtractor()
        try {
            FileInputStream(file).use { extractor.setDataSource(it.fd) }
            val index = (0 until extractor.trackCount).firstOrNull { track ->
                extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException(appString(R.string.error_recording_no_track))
            extractor.selectTrack(index)
            return use(extractor, extractor.getTrackFormat(index))
        } finally {
            extractor.release()
        }
    }

    fun materialize(bytes: Uint8Array, cache: File): File {
        // A killed process never deletes its playback files. None of this process's files exist yet.
        if (swept.compareAndSet(false, true)) {
            cache.listFiles { file -> file.name.startsWith(PLAYBACK_PREFIX) }?.forEach(File::delete)
        }
        val file = File.createTempFile(PLAYBACK_PREFIX, ".audio", cache)
        try {
            file.outputStream().use { it.write(bytes.buffer.asByteArray(), bytes.byteOffset.toInt(), bytes.length.toInt()) }
            return file
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }
}
