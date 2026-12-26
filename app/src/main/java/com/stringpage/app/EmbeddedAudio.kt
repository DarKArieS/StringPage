@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.synth.IExternalMediaHandler
import alphaTab.synth.IExternalMediaSynthOutput
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException

/**
 * Plays the embedded recording, keeping its audio clock as the source of truth. [StemAudio] streams
 * the decoded PCM and mixes the practice click into the same frames.
 */
class EmbeddedAudio(private val failed: (Throwable) -> Unit) : IExternalMediaHandler {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var request = 0
    /** A rendered stem of the score. [track] is set for a guitar stem that goes through that track's amp. */
    private class SynthSegment(
        val track: Int?, val stem: PcmStem, val dry: PcmStem, val startMs: Double, val frames: (() -> Long)?
    ) {
        var part: AmpStems.Part? = null
        fun files() = listOf(stem.file, dry.file).distinct()
    }
    private val synth = ArrayList<SynthSegment>()
    private var engineStems: AmpStems? = null
    private var amps = emptyMap<Int, GuitarAmpSettings>()
    private var voiceTempos = emptyList<SourceBeatMap.Tempo>()
    private var engine: StemAudio? = null
    private var ready = false
    private var rate = 1.0
    private var volume = 1.0
    private var loudnessLufs: Double? = null
    @Volatile private var recordingGain = 1f
    @Volatile private var recordingOffsetMs = 0
    private var clickClock: AlphaTabMetronomeBridge.Clock? = null
    private var clickVolume: () -> Double = { 0.0 }
    @Volatile internal var metronomeEndMs: Double? = null
    internal val currentPositionMs: Double? get() = if (ready) engine?.currentPositionMs else null
    internal var onSeekSettled: (() -> Unit)? = null

    /** Preserve the recording clock when the notation engine snaps a pause to a beat. */
    internal fun restorePausedPosition(time: Double) {
        if (ready) engine?.restorePausedPosition(time)
    }

    // Offset at the recording boundary so the score's native sync points and slopes stay intact.
    private fun scoreMediaTime(recordingTime: Double) =
        (recordingTime - recordingOffsetMs).coerceIn(0.0, backingTrackDuration)

    internal fun applyRecordingOffset(offsetMs: Int) {
        if (recordingOffsetMs == offsetMs) return
        recordingOffsetMs = offsetMs
        currentPositionMs?.let { output?.updatePosition(scoreMediaTime(it)) }
    }

    internal fun setMetronome(clock: AlphaTabMetronomeBridge.Clock?, volume: () -> Double) {
        clickClock = clock
        clickVolume = volume
        applyMetronome()
    }

    /** Identifies this load, so an asynchronous result can tell that the recording has changed since. */
    internal val generation get() = request

    internal val sampleRateHz: Int? get() = if (ready) engine?.sampleRateHz else null

    /** Where the score's media clock is now, or null while nothing plays. */
    internal val currentMediaMs: Double? get() = currentPositionMs?.let(::scoreMediaTime)

    /**
     * Mixes [stem] in beside the recording. Its first frame sits at [startMs] on the score's media clock and
     * [frames] says how much of it is written, so it can play while it is still being rendered. This takes
     * over the stem's file and deletes it when the synthesizer is cleared or the recording is released.
     */
    internal fun addSynth(stem: PcmStem, startMs: Double, frames: () -> Long) {
        synth += SynthSegment(null, stem, stem, startMs, frames)
        applySynth()
    }

    /** Mixes in stems that were rendered on the recording's clock. This takes over their files. */
    internal fun addVoice(stems: AmpStems) {
        val clock = checkNotNull(stems.clock) { "The stems were not rendered on a recording's clock" }
        stems.parts.forEach { synth += SynthSegment(it.track, it.original, it.dry, clock.startMs, null) }
        voiceTempos = clock.tempos
        applySynth()
    }

    /** The tracks of the stems from [addVoice] that have an amp of their own. */
    internal val voiceGuitarTracks: Set<Int> get() = synth.mapNotNull { it.track }.toSet()

    /** The guitar amps of the stems from [addVoice], by track. */
    internal fun setAmps(values: Map<Int, GuitarAmpSettings>) {
        amps = values
        engine?.setAmps(values)
    }

    internal fun clearSynth() {
        val old = synth.toList()
        synth.clear()
        voiceTempos = emptyList()
        applySynth()
        old.flatMap { it.files() }.distinct().forEach { it.delete() }
    }

    private fun applySynth() {
        val current = engine ?: return
        if (!ready) return
        val rate = current.sampleRateHz
        // Tempo-synced effects follow the recording, so their beats are counted on its clock.
        engineStems?.beats = if (voiceTempos.isEmpty()) SourceBeatMap(rate)
            else SourceBeatMap(rate, voiceTempos.map { SourceBeatMap.Tempo(it.timeMs + recordingOffsetMs, it.bpm) })
        current.setAmps(amps)
        current.setExtras(synth.map { segment ->
            segment.part ?: AmpStems.Part(segment.track, segment.stem, segment.dry, level = { MixLevels.synthGain },
                offsetFrames = { Math.round((recordingOffsetMs + segment.startMs) * rate / 1000.0) },
                liveFrames = segment.frames).also { segment.part = it }
        })
    }

    private fun applyMetronome() {
        engine?.setMetronome(clickClock, clickVolume, { recordingOffsetMs.toDouble() },
            { metronomeEndMs ?: Double.POSITIVE_INFINITY })
    }

    var output: IExternalMediaSynthOutput? = null
        set(value) { field?.handler = null; field = value; value?.handler = this }

    /** [onReady] follows once the recording is decoded; a source that was loaded before is ready at once. */
    fun load(file: File, offsetMs: Int = 0, onReady: () -> Unit) {
        release()
        loudnessLufs = null
        recordingGain = 1f
        recordingOffsetMs = offsetMs
        rate = 1.0
        val current = request
        val decoded = RecordingPcm.ready(file)
        if (decoded != null) return open(decoded, onReady)
        Thread({
            val result = runCatching { RecordingPcm.decode(file) { request != current } }
            main.post {
                if (request != current) return@post
                result.mapCatching { open(it, onReady) }
                    .onFailure { failed(IOException(appString(R.string.error_embedded_decode), it)) }
            }
        }, "StringPage recording decode").start()
    }

    private fun open(pcm: File, onReady: () -> Unit) {
        val stems = RecordingPcm.stems(pcm) { recordingGain }
        engineStems = stems
        val next = StemAudio(stems, emptyMap(), busGain = { 1f }, audibleClock = true) { error ->
            ready = false
            failed(error)
        }
        engine = next
        next.positionListener = { time ->
            // The physical end is reported as it is, so a shifted recording still finishes.
            if (engine === next) output?.updatePosition(if (time >= next.backingTrackDuration) time else scoreMediaTime(time))
        }
        next.seekListener = { if (engine === next) onSeekSettled?.invoke() }
        next.masterVolume = volume
        next.playbackRate = rate
        next.open {
            if (engine !== next) return@open
            ready = true
            applyMetronome()
            applySynth()
            onReady()
        }
    }

    override val backingTrackDuration get() = if (ready) engine!!.backingTrackDuration else 0.0
    override var playbackRate: Double
        get() = rate
        set(value) { rate = value; engine?.playbackRate = value }
    override var masterVolume: Double
        get() = volume
        set(value) { volume = value; engine?.masterVolume = value; applyVolume() }

    /** Measured integrated loudness of the loaded file, or null while unknown. */
    internal fun setLoudness(lufs: Double?) {
        loudnessLufs = lufs
        applyVolume()
    }

    /** Re-reads [MixLevels] after the user moves the recording trim. */
    internal fun applyVolume() {
        recordingGain = MixLevels.recordingGain(loudnessLufs).toFloat()
    }

    override fun seekTo(time: Double) {
        if (ready) engine?.seekTo((time + recordingOffsetMs).coerceIn(0.0, backingTrackDuration))
    }
    override fun play() {
        if (ready) engine?.play()
    }
    override fun pause() {
        engine?.pause()
    }
    fun release() {
        request++
        ready = false
        synth.flatMap { it.files() }.distinct().forEach { it.delete() }; synth.clear(); voiceTempos = emptyList(); amps = emptyMap(); engineStems = null
        engine?.close(); engine = null
        clickClock = null
        metronomeEndMs = null
        output = null
    }
}
