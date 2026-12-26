package com.stringpage.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/** Integrated loudness (EBU R128 / ITU-R BS.1770-4) of embedded recordings, cached by content. */
internal object RecordingLoudness {
    private const val PREFERENCES = "recording-loudness"
    private const val VERSION = 1

    /** Returns the cached loudness, or null when the file still has to be measured. */
    fun cached(context: Context, key: String): Double? {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        return if (prefs.contains(key)) prefs.getFloat(key, 0f).toDouble() else null
    }

    fun key(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return "v$VERSION:" + digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun store(context: Context, key: String, lufs: Double) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putFloat(key, lufs.toFloat()).apply()
    }

    /** Decodes the whole file. Returns null for silence or an undecodable stream. */
    fun measure(file: File, cancelled: () -> Boolean): Double? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val input = extractor.getTrackFormat(track)
            val decoder = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(input, null, null, 0)
            decoder.start()
            var meter = LoudnessMeter(input.getInteger(MediaFormat.KEY_SAMPLE_RATE), input.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            var float = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (!cancelled()) {
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val output = decoder.outputFormat
                    float = output.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        output.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    meter = LoudnessMeter(output.getInteger(MediaFormat.KEY_SAMPLE_RATE), output.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                } else if (index >= 0) {
                    val buffer = decoder.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
                    buffer.position(info.offset).limit(info.offset + info.size)
                    if (float) {
                        val samples = buffer.asFloatBuffer()
                        while (samples.hasRemaining()) meter.add(samples.get().toDouble())
                    } else {
                        val samples = buffer.asShortBuffer()
                        while (samples.hasRemaining()) meter.add(samples.get() / 32768.0)
                    }
                    decoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return meter.integrated()
                }
            }
            return null
        } catch (error: Exception) {
            Log.w("StringPageLoudness", "Could not measure the recording loudness", error)
            return null
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }
}

/** BS.1770-4 K-weighted, gated loudness. Channels beyond the first two count as front channels. */
internal class LoudnessMeter(sampleRate: Int, private val channels: Int) {
    private val shelf = Biquad.kShelf(sampleRate.toDouble())
    private val highPass = Biquad.kHighPass(sampleRate.toDouble())
    private val state = Array(channels) { DoubleArray(8) }
    private val stepFrames = sampleRate / 10
    private var channel = 0
    private var frames = 0
    private var stepEnergy = 0.0
    private val steps = ArrayList<Double>()

    fun add(sample: Double) {
        val s = state[channel]
        var y = shelf.process(sample, s, 0)
        y = highPass.process(y, s, 4)
        stepEnergy += y * y
        if (++channel == channels) {
            channel = 0
            if (++frames == stepFrames) {
                steps += stepEnergy / stepFrames
                stepEnergy = 0.0
                frames = 0
            }
        }
    }

    fun integrated(): Double? {
        // 400 ms blocks with 75 % overlap, from 100 ms steps.
        val blocks = (0..steps.size - 4).map { start -> (start until start + 4).sumOf { steps[it] } / 4 }
        val absolute = blocks.filter { loudness(it) > -70.0 }
        if (absolute.isEmpty()) return null
        val relative = loudness(absolute.average()) - 10.0
        val gated = absolute.filter { loudness(it) > relative }
        return if (gated.isEmpty()) null else loudness(gated.average())
    }

    private fun loudness(energy: Double) = -0.691 + 10 * log10(energy.coerceAtLeast(1e-20))

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        /** Direct form I. [state] holds x1, x2, y1, y2 from [offset]. */
        fun process(x: Double, state: DoubleArray, offset: Int): Double {
            val y = b0 * x + b1 * state[offset] + b2 * state[offset + 1] - a1 * state[offset + 2] - a2 * state[offset + 3]
            state[offset + 1] = state[offset]
            state[offset] = x
            state[offset + 3] = state[offset + 2]
            state[offset + 2] = y
            return y
        }

        companion object {
            // Pre-filter coefficients for any rate, as in libebur128.
            fun kShelf(rate: Double): Biquad {
                val f0 = 1681.974450955533
                val gain = 3.999843853973347
                val q = 0.7071752369554196
                val k = tan(PI * f0 / rate)
                val vh = 10.0.pow(gain / 20.0)
                val vb = vh.pow(0.4996667741545416)
                val a0 = 1.0 + k / q + k * k
                return Biquad((vh + vb * k / q + k * k) / a0, 2.0 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0,
                    2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0)
            }

            fun kHighPass(rate: Double): Biquad {
                val f0 = 38.13547087602444
                val q = 0.5003270373238773
                val k = tan(PI * f0 / rate)
                val a0 = 1.0 + k / q + k * k
                return Biquad(1.0, -2.0, 1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0)
            }
        }
    }
}
