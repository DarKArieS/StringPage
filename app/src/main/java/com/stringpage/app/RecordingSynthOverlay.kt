@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.Settings
import alphaTab.model.Score
import android.app.Activity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Renders the score's MIDI on the recording's clock and mixes it into [audio] beside the recording.
 * Rendering takes a while, so the recording plays on and the synthesizer joins when it is done.
 */
internal class RecordingSynthOverlay(
    private val activity: Activity,
    private val audio: EmbeddedAudio,
    private val status: (Boolean) -> Unit,
    private val failed: (Throwable) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val mixer = SynthAmpMix(activity.cacheDir) { SoundFontAsset.read(activity.assets.open("sonivox.sf2")) }
    private var cancel: AtomicBoolean? = null
    @Volatile private var closed = false

    // Renders that an earlier process left behind when it was killed.
    init { activity.cacheDir.listFiles { file -> file.name.startsWith("recording-synth-") }?.forEach { it.delete() } }

    /**
     * Replaces any earlier render. Call it from the main thread once the recording is ready. With [keepPlaying]
     * what is mixed in now stays until the first part of the new render can take its place.
     */
    fun start(score: Score, settings: Settings, tones: List<GuitarTone>, transpose: Int, map: MetronomeTimeMap,
              keepPlaying: Boolean = false) {
        if (keepPlaying) cancelRender() else stop()
        val rate = audio.sampleRateHz ?: return
        val flag = AtomicBoolean(false)
        cancel = flag
        val load = audio.generation
        // Start a little before the playhead, so the first notes it reaches are not cut off.
        val from = (audio.currentMediaMs ?: 0.0) - LEAD_MS
        if (!keepPlaying) status(true)
        var replaced = !keepPlaying
        worker.execute {
            fun current() = !closed && !flag.get() && load == audio.generation && cancel === flag
            val result = runCatching {
                mixer.prepareRecording(score, settings, tones, transpose, map, rate, from, flag::get) { recording ->
                    activity.runOnUiThread {
                        if (current()) {
                            // The first stem is playable already, so the wait is over.
                            status(false)
                            if (!replaced) { replaced = true; audio.clearSynth() }
                            audio.addSynth(recording.stem, recording.startMs, recording.frames)
                        } else recording.stem.file.delete()
                    }
                }
            }
            activity.runOnUiThread {
                if (current()) {
                    cancel = null
                    status(false)
                    result.onFailure(failed)
                }
            }
        }
    }

    /** Stops a render that is under way, but keeps what is mixed in. */
    fun cancelRender() {
        cancel?.set(true)
        if (cancel != null) status(false)
        cancel = null
    }

    /** Stops mixing the synthesizer and drops what it rendered. */
    fun stop() {
        cancel?.set(true)
        if (cancel != null) status(false)
        cancel = null
        audio.clearSynth()
    }

    fun close() {
        closed = true
        cancel?.set(true)
        worker.shutdown()
    }

    private companion object { const val LEAD_MS = 1000.0 }
}
