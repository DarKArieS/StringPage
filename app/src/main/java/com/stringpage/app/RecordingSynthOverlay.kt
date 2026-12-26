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

    /** Replaces any earlier render. Call it from the main thread once the recording is ready. */
    fun start(score: Score, settings: Settings, tones: List<GuitarTone>, map: MetronomeTimeMap) {
        stop()
        val rate = audio.sampleRateHz ?: return
        val flag = AtomicBoolean(false)
        cancel = flag
        val load = audio.generation
        status(true)
        worker.execute {
            val result = runCatching { mixer.prepareRecording(score, settings, tones, 0, map, rate, flag::get) }
            activity.runOnUiThread {
                val current = !closed && !flag.get() && load == audio.generation
                if (current && cancel === flag) {
                    cancel = null
                    status(false)
                    result.onSuccess { audio.setSynth(it.stem, it.startMs) }.onFailure(failed)
                } else result.getOrNull()?.stem?.file?.delete()
            }
        }
    }

    /** Stops mixing the synthesizer and drops what it rendered. */
    fun stop() {
        cancel?.set(true)
        if (cancel != null) status(false)
        cancel = null
        audio.setSynth(null, 0.0)
    }

    fun close() {
        closed = true
        cancel?.set(true)
        worker.shutdown()
    }
}
