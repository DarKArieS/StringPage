package com.stringpage.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToInt

/**
 * Embedded recordings play from decoded PCM: a stereo 16-bit WAV beside the source, which [StemAudio]
 * streams. Playing the compressed file through MediaPlayer could not keep a metronome on the beat.
 * Measured on a 128 kbps MP3, the sound after a seek was up to 150 ms away from the reported position,
 * and the player's clock was a second clock next to the click's.
 */
internal object RecordingPcm {
    /** About 100 minutes of 44.1 kHz audio. */
    private const val MAX_BYTES = 1024L * 1024 * 1024
    private const val SPARE_BYTES = 64L * 1024 * 1024
    private const val HEADER = 44
    private const val FRAME = 4
    private const val STALL_MS = 12_000L

    private class Format(val sampleRate: Int, val frames: Long)

    /** The playable PCM of [source] that is already on disk, or null when it still has to be decoded. */
    fun ready(source: File): File? =
        if (format(source) != null) source else sibling(source).takeIf { format(it) != null }

    /**
     * Returns the playable PCM of [source], decoding it next to it first when needed. That takes seconds
     * for a whole song, so call it off the main thread. It stays on disk until [delete].
     */
    fun decode(source: File, cancelled: () -> Boolean = { false }): File {
        ready(source)?.let { return it }
        val partial = File.createTempFile(RecordingAudio.PLAYBACK_PREFIX, ".part", source.absoluteFile.parentFile)
        try {
            write(source, partial, cancelled)
            val target = sibling(source)
            check(!cancelled() && partial.renameTo(target))
            return target
        } finally { partial.delete() }
    }

    /** Deletes a recording together with its decoded copy. */
    fun delete(source: File) {
        sibling(source).delete()
        source.delete()
    }

    private fun sibling(source: File) = File(source.absolutePath + ".wav")

    /** A file from [decode] as a single accompaniment stem. The file stays the caller's. */
    fun stems(file: File, level: () -> Float = { 1f }): AmpStems {
        val format = format(file) ?: throw IOException(appString(R.string.error_embedded_decode))
        val stem = PcmStem(file, format.frames, pcm16 = true, dataOffset = HEADER.toLong())
        return AmpStems(listOf(AmpStems.Part(null, stem, level = level)), format.sampleRate, syncOffsetMs = 0.0, headroom = 1.0,
            saturate = false, ownsFiles = false)
    }

    /** Reads the canonical header this object writes, or null for any other file. */
    private fun format(file: File): Format? {
        if (file.length() <= HEADER) return null
        val bytes = ByteArray(HEADER)
        RandomAccessFile(file, "r").use { it.readFully(bytes) }
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(offset: Int, text: String) = String(bytes, offset, text.length, Charsets.US_ASCII) == text
        if (!tag(0, "RIFF") || !tag(8, "WAVEfmt ") || !tag(36, "data") || header.getInt(16) != 16 ||
            header.getShort(20).toInt() != 1 || header.getShort(22).toInt() != 2 || header.getShort(34).toInt() != 16) return null
        val rate = header.getInt(24)
        val data = header.getInt(40).toLong()
        if (rate !in 4_000..192_000 || data <= 0 || data > file.length() - HEADER) return null
        return Format(rate, data / FRAME)
    }

    private fun write(source: File, target: File, cancelled: () -> Boolean) =
        RecordingAudio.withAudioTrack(source) { extractor, input ->
            val room = minOf(MAX_BYTES, requireNotNull(target.parentFile).usableSpace - SPARE_BYTES)
            RandomAccessFile(target, "rw").use { output ->
                val channel = output.channel
                channel.position(HEADER.toLong())
                val writer = Stereo(channel, room, input)
                if (input.getString(MediaFormat.KEY_MIME) == "audio/raw") copy(extractor, writer, cancelled)
                else transcode(extractor, input, writer, cancelled)
                writer.flush()
                check(writer.written > 0)
                channel.write(header(writer.sampleRate, writer.written.toInt()), 0L)
            }
        }

    /** Appends decoder output of any supported layout as stereo 16-bit frames. */
    private class Stereo(private val channel: FileChannel, private val room: Long, input: MediaFormat) {
        var sampleRate = 0
            private set
        private var channels = 0
        private var width = 2
        var written = 0L
            private set
        private val pending = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN)

        init { configure(input) }

        fun configure(format: MediaFormat) {
            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                else AudioFormat.ENCODING_PCM_16BIT
            width = when (encoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_8BIT -> 1
                else -> throw IOException(appString(R.string.error_waveform_format))
            }
            check(channels in 1..16 && sampleRate > 0)
        }

        fun write(source: ByteBuffer, offset: Int, length: Int) {
            val samples = source.duplicate().order(ByteOrder.nativeOrder())
            samples.limit(offset + length).position(offset)
            val frames = length / (width * channels)
            written += frames * FRAME.toLong()
            if (written > room) throw IOException("The decoded recording needs more than $room bytes")
            // The usual decoder output already has the file's layout. A block copy keeps opening a score quick.
            val copy = width == 2 && channels == 2 && frames * FRAME <= pending.capacity()
            if (copy) {
                if (pending.remaining() < frames * FRAME) flush()
                samples.limit(offset + frames * FRAME)
                pending.put(samples)
            } else repeat(frames) {
                val left = next(samples)
                val right = if (channels > 1) next(samples) else left
                repeat(channels - 2) { next(samples) }
                if (pending.remaining() < FRAME) flush()
                pending.putShort(left).putShort(right)
            }
        }

        fun flush() {
            pending.flip()
            while (pending.hasRemaining()) channel.write(pending)
            pending.clear()
        }

        private fun next(samples: ByteBuffer): Short = when (width) {
            4 -> (samples.float.coerceIn(-1f, 1f) * 32767).roundToInt().toShort()
            2 -> samples.short
            else -> (((samples.get().toInt() and 255) - 128) shl 8).toShort()
        }
    }

    private fun copy(extractor: MediaExtractor, writer: Stereo, cancelled: () -> Boolean) {
        val buffer = ByteBuffer.allocateDirect(512 * 1024)
        while (extractor.sampleTime >= 0L) {
            check(!cancelled())
            buffer.clear()
            val length = extractor.readSampleData(buffer, 0)
            if (length <= 0) break
            writer.write(buffer, 0, length)
            extractor.advance()
        }
    }

    private fun transcode(extractor: MediaExtractor, input: MediaFormat, writer: Stereo, cancelled: () -> Boolean) {
        val decoder = MediaCodec.createDecoderByType(requireNotNull(input.getString(MediaFormat.KEY_MIME)))
        try {
            // The extractor's format carries the encoder delay and padding, which the decoder trims.
            decoder.configure(input, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var sentEnd = false
            var done = false
            var progress = SystemClock.elapsedRealtime()
            while (!done) {
                check(!cancelled() && SystemClock.elapsedRealtime() - progress < STALL_MS)
                // Keep the decoder's queue full and take everything it has finished.
                while (!sentEnd) {
                    val index = decoder.dequeueInputBuffer(0L)
                    if (index < 0) break
                    val count = extractor.readSampleData(requireNotNull(decoder.getInputBuffer(index)), 0)
                    if (count < 0) {
                        decoder.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sentEnd = true
                    } else {
                        decoder.queueInputBuffer(index, 0, count, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
                var index = decoder.dequeueOutputBuffer(info, 2_000L)
                while (!done && index != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) writer.configure(decoder.outputFormat)
                    else if (index >= 0) {
                        if (info.size > 0) writer.write(requireNotNull(decoder.getOutputBuffer(index)), info.offset, info.size)
                        decoder.releaseOutputBuffer(index, false)
                        done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        progress = SystemClock.elapsedRealtime()
                    }
                    if (!done) index = decoder.dequeueOutputBuffer(info, 0L)
                }
            }
        } finally {
            runCatching { decoder.stop() }
            decoder.release()
        }
    }

    private fun header(rate: Int, bytes: Int): ByteBuffer =
        ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(HEADER - 8 + bytes); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(2); putInt(rate); putInt(rate * FRAME)
            putShort(FRAME.toShort()); putShort(16); put("data".toByteArray()); putInt(bytes)
            flip()
        }
}
