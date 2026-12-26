package com.stringpage.app

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp

/**
 * Stereo PCM frames in a file: the float scratch files written here, or with [pcm16] the
 * little-endian 16-bit samples that start [dataOffset] bytes into a WAV file.
 */
internal data class PcmStem(val file: File, val frames: Long, val pcm16: Boolean = false, val dataOffset: Long = 0) {
    class Writer(val file: File) : Closeable {
        private val stream = BufferedOutputStream(file.outputStream(), 64 * 1024)
        private val bytes = ByteBuffer.allocate(4096 * FRAME_BYTES)
        private val samplesView = bytes.asFloatBuffer()
        private var frames = 0L

        fun write(samples: FloatArray, count: Int) {
            var offset = 0
            while (offset < count) {
                val block = minOf(count - offset, bytes.capacity() / FRAME_BYTES)
                samplesView.clear()
                samplesView.put(samples, offset * 2, block * 2)
                stream.write(bytes.array(), 0, block * FRAME_BYTES)
                offset += block
            }
            frames += count
        }

        /** Pushes what was written to the file, so a reader can use it, and returns the frames it now holds. */
        fun flush(): Long { stream.flush(); return frames }

        fun stem() = PcmStem(file, frames)
        override fun close() = stream.close()
    }

    /** [frames] tells how much of a file that is still being written can be read. */
    class Reader(private val stem: PcmStem, capacity: Int, private val frames: (() -> Long)? = null) : Closeable {
        private val frameBytes = if (stem.pcm16) FRAME_BYTES / 2 else FRAME_BYTES
        private val file = RandomAccessFile(stem.file, "r")
        private val bytes = ByteBuffer.allocate(capacity * frameBytes)
            .apply { if (stem.pcm16) order(ByteOrder.LITTLE_ENDIAN) }
        private val samplesView = bytes.asFloatBuffer()
        private val shortView = bytes.asShortBuffer()

        /** Frames before the start read as silence, so a stem can begin later than its clock. */
        fun read(frame: Long, target: FloatArray, count: Int) {
            val lead = (-frame).coerceIn(0, count.toLong()).toInt()
            val from = frame + lead
            val total = frames?.invoke() ?: stem.frames
            val available = minOf((count - lead).toLong(), (total - from).coerceAtLeast(0)).toInt()
            target.fill(0f, 0, lead * 2)
            if (available > 0) {
                val offset = stem.dataOffset + from * frameBytes
                if (file.filePointer != offset) file.seek(offset)
                file.readFully(bytes.array(), 0, available * frameBytes)
                if (stem.pcm16) {
                    for (i in 0 until available * 2) target[lead * 2 + i] = shortView.get(i) / 32768f
                } else {
                    samplesView.clear()
                    samplesView.get(target, lead * 2, available * 2)
                }
            }
            target.fill(0f, (lead + available) * 2, count * 2)
        }

        override fun close() = file.close()
    }

    companion object { const val FRAME_BYTES = 8 }
}

/**
 * Stems that were rendered on a recording's clock instead of the score's: the stems' first frame sits at
 * [startMs] on the score's media clock, and [tempos] are the tempos the recording has there, on that clock.
 */
internal class RecordingClock(val startMs: Double, val tempos: List<SourceBeatMap.Tempo>)

/** Owns private, time-aligned stereo PCM. A null track denotes fixed accompaniment. */
internal class AmpStems(
    val parts: List<Part>, val sampleRate: Int, val syncOffsetMs: Double,
    val firstCueMs: Double = 0.0, val headroom: Double = 0.86,
    beats: SourceBeatMap = SourceBeatMap(sampleRate),
    /** Set for stems that are mixed in beside a recording rather than played on their own. */
    val clock: RecordingClock? = null,
    /** A finished recording plays as it is. Rendered stems are soft-limited where they sum high. */
    val saturate: Boolean = true,
    /** Whether closing deletes the PCM files. A recording belongs to whoever loaded it. */
    private val ownsFiles: Boolean = true
) : Closeable {
    /**
     * [level] scales the part as it is mixed. [offsetFrames] is where the stem's first frame sits on the
     * mixer's clock, so a stem rendered on another timeline lines up with the rest. [liveFrames] is how many
     * frames of [original] exist while it is still being rendered.
     */
    data class Part(
        val track: Int?, val original: PcmStem, val dry: PcmStem = original,
        val level: () -> Float = { 1f }, val offsetFrames: () -> Long = { 0L }, val liveFrames: (() -> Long)? = null
    )

    /** Tempo-synced effects read this when an amp is built, so it can follow the clock the stems are played on. */
    @Volatile var beats: SourceBeatMap = beats

    val frames = parts.maxOf { maxOf(it.original.frames, it.dry.frames) }
    val guitarTracks = parts.mapNotNull { it.track }.toSet()

    override fun close() {
        if (!ownsFiles) return
        parts.flatMap { listOf(it.original.file, it.dry.file) }.distinct().forEach { it.delete() }
    }
}

/** All mutable DSP and file readers are confined to the transport worker. */
internal class LiveAmpMixer(private val stems: AmpStems, private val block: Int) : Closeable {
    private val warmup = stems.sampleRate * 60 / 1000
    private val transitionFrames = stems.sampleRate * 12 / 1000
    private val input = FloatArray(block * 2)
    private val outgoing = FloatArray(block * 2)
    private val incoming = FloatArray(block * 2)
    private val tracks = ArrayList<PartMixer>()
    private var position = 0L

    init {
        try { stems.parts.forEach { tracks += PartMixer(it) } }
        catch (error: Exception) { close(); throw error }
    }

    private inner class PartMixer(val part: AmpStems.Part) : Closeable {
        val index = part.track
        val original = PcmStem.Reader(part.original, block, part.liveFrames)
        val dry = try { if (part.original == part.dry) original else PcmStem.Reader(part.dry, block) }
        catch (error: Exception) { original.close(); throw error }
        var config: GuitarAmpSettings? = null
        var amp: GuitarAmp? = null
        var nextConfig: GuitarAmpSettings? = null
        var nextAmp: GuitarAmp? = null
        var transition = transitionFrames

        fun processor(settings: GuitarAmpSettings?, previous: GuitarAmp? = null): GuitarAmp? {
            if (settings == null) return null
            val processor = previous?.also(GuitarAmp::reset) ?: GuitarAmp(settings, stems.sampleRate, stems.beats)
            var cursor = (position - warmup).coerceAtLeast(0)
            while (cursor < position) {
                val count = minOf(block.toLong(), position - cursor).toInt()
                dry.read(cursor, input, count)
                // Prime the amp and cabinet only. Echoes and reverb start fresh after a seek or loop wrap.
                processor.process(input, count, cursor, warmup = true)
                cursor += count
            }
            return processor
        }

        fun reset(settings: GuitarAmpSettings?) {
            val reusable = when (settings) {
                config -> amp
                nextConfig -> nextAmp
                else -> null
            }
            config = settings
            amp = processor(settings, reusable)
            nextConfig = null; nextAmp = null; transition = transitionFrames
        }

        fun add(target: FloatArray, frames: Int, settings: GuitarAmpSettings?, speed: Double) {
            val level = part.level()
            if (level <= 0f) return
            val source = position - part.offsetFrames()
            if (transition == transitionFrames && settings != config) {
                val previous = config
                if (previous != null && settings != null && amp?.updateSpaceControls(previous, settings) == true) {
                    config = settings
                } else {
                    nextConfig = settings
                    nextAmp = processor(settings)
                    transition = 0
                }
            }
            val changing = transition < transitionFrames
            if (amp != null || (changing && nextAmp != null)) dry.read(source, input, frames)
            fun render(active: GuitarAmp?, buffer: FloatArray) {
                if (active == null) original.read(source, buffer, frames)
                else {
                    input.copyInto(buffer, endIndex = frames * 2)
                    active.process(buffer, frames, position, speed)
                }
            }
            render(amp, outgoing)
            if (changing) render(nextAmp, incoming)
            for (frame in 0 until frames) {
                val mix = if (changing) (transition + frame).coerceAtMost(transitionFrames).toFloat() / transitionFrames else 0f
                val i = frame * 2
                target[i] += level * (outgoing[i] + if (changing) (incoming[i] - outgoing[i]) * mix else 0f)
                target[i + 1] += level * (outgoing[i + 1] + if (changing) (incoming[i + 1] - outgoing[i + 1]) * mix else 0f)
            }
            if (changing) {
                transition = (transition + frames).coerceAtMost(transitionFrames)
                if (transition == transitionFrames) {
                    config = nextConfig; amp = nextAmp; nextAmp = null
                }
            }
        }

        override fun close() {
            try { original.close() } finally { if (dry !== original) dry.close() }
        }
    }

    /** Adds a part that plays from the current position on. Its files stay the caller's. */
    fun attach(part: AmpStems.Part) { tracks += PartMixer(part) }

    fun detach(part: AmpStems.Part) {
        val found = tracks.firstOrNull { it.part === part } ?: return
        tracks.remove(found)
        found.close()
    }

    fun seek(frame: Long, settings: Map<Int, GuitarAmpSettings>) {
        position = frame
        tracks.forEach { it.reset(it.index?.let(settings::get)?.takeIf(GuitarAmpSettings::enabled)) }
    }

    fun read(target: FloatArray, count: Int, settings: Map<Int, GuitarAmpSettings>, speed: Double = 1.0) {
        target.fill(0f, toIndex = count * 2)
        for (track in tracks) track.add(target, count, track.index?.let(settings::get)?.takeIf(GuitarAmpSettings::enabled), speed)
        if (stems.saturate) for (i in 0 until count * 2) {
            val sample = target[i] * stems.headroom
            check(sample.isFinite()) { appString(R.string.error_amp_invalid_audio) }
            val magnitude = abs(sample)
            target[i] = (if (magnitude < 0.82) sample else
                Math.copySign(0.82 + 0.17 * (1.0 - exp(-(magnitude - 0.82) / 0.17)), sample)).toFloat()
        }
        position += count
    }

    fun tailFrames(frame: Long, speed: Double): Int = tracks.maxOfOrNull {
        maxOf(it.amp?.tailFrames(frame, speed) ?: 0, it.nextAmp?.tailFrames(frame, speed) ?: 0)
    } ?: 0

    override fun close() { tracks.forEach { it.close() } }
}
