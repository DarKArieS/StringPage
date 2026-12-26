@file:OptIn(kotlin.contracts.ExperimentalContracts::class, ExperimentalUnsignedTypes::class)

package com.stringpage.app

import alphaTab.synth.IExternalMediaHandler
import alphaTab.synth.IExternalMediaSynthOutput
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import kotlin.math.log10
import kotlin.math.roundToInt

/** Owns Android's audio lifecycle, keeping the recording clock as the source of truth. */
class EmbeddedAudio(private val failed: (Throwable) -> Unit) : IExternalMediaHandler {
    private val main = Handler(Looper.getMainLooper())
    private var media: MediaPlayer? = null
    private var ready = false
    private var playRequested = false
    private var rate = 1.0
    private var appliedRate = 1.0
    @Volatile private var volume = 1.0
    private var loudnessLufs: Double? = null
    private var enhancer: LoudnessEnhancer? = null
    private var recordingOffsetMs = 0
    private var pendingSeek: Long? = null
    private var queuedSeek: Long? = null
    private var clickOutput: RecordingClickOutput? = null
    private var clickClock: AlphaTabMetronomeBridge.Clock? = null
    private var clickVolume: () -> Double = { 0.0 }
    private var clickEpoch = 0L
    private var clickStartMs: Double? = null
    internal var metronomeEndMs: Double? = null
    // Refreshes the click thread's view of the recording clock. The clicks themselves are
    // scheduled on the audio thread, so a late refresh only delays a small drift correction.
    private val clickSync = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            val synced = publishClicks()
            if (clickOutput != null && ready && playRequested) main.postDelayed(this, if (synced) 50 else 10)
        }
    }
    private val dispatchSeek = Runnable {
        val current = media ?: return@Runnable
        val target = queuedSeek ?: return@Runnable
        if (!ready || pendingSeek != null) return@Runnable
        queuedSeek = null
        if (current.currentPosition.toLong() == target) publishSeek(current)
        else {
            pendingSeek = target
            current.seekTo(target, MediaPlayer.SEEK_CLOSEST)
        }
    }
    internal val currentPositionMs: Double?
        get() = if (ready) (queuedSeek ?: pendingSeek ?: media!!.currentPosition.toLong()).toDouble() else null
    internal var onSeekSettled: (() -> Unit)? = null

    /** Preserve the recording clock when the notation engine snaps a pause to a beat. */
    internal fun restorePausedPosition(time: Double) = requestSeek(time)

    // Offset at the recording boundary so the score's native sync points and slopes stay intact.
    private fun scoreMediaTime(recordingTime: Double) =
        (recordingTime - recordingOffsetMs).coerceIn(0.0, backingTrackDuration)

    internal fun applyRecordingOffset(offsetMs: Int) {
        if (recordingOffsetMs == offsetMs) return
        recordingOffsetMs = offsetMs
        val current = media ?: return
        if (!ready || pendingSeek != null || queuedSeek != null) return
        stopClicks()
        output?.updatePosition(scoreMediaTime(current.currentPosition.toDouble()))
        refreshMetronome()
    }

    internal fun setMetronome(clock: AlphaTabMetronomeBridge.Clock?, volume: () -> Double) {
        stopClicks()
        clickVolume = volume
        clickClock = clock
        refreshMetronome()
    }

    internal fun refreshMetronome() {
        main.removeCallbacks(clickSync)
        if (clickClock == null || clickVolume() <= 0.0 || !ready) {
            stopClicks()
            return
        }
        if (clickOutput == null) clickOutput = RecordingClickOutput()
        if (playRequested && pendingSeek == null && queuedSeek == null) main.post(clickSync)
    }

    /** Returns whether the click thread now follows a running recording clock. */
    private fun publishClicks(): Boolean {
        val out = clickOutput ?: return false
        val current = media
        val clock = clickClock
        if (current == null || clock == null || !ready || !playRequested || pendingSeek != null || queuedSeek != null ||
            clickVolume() <= 0.0) {
            out.publish(null)
            return false
        }
        val timestamp = runCatching { current.timestamp }.getOrNull()
        if (timestamp == null || timestamp.mediaClockRate <= 0f || !current.isPlaying) return false
        @Suppress("DEPRECATION")
        val anchor = if (Build.VERSION.SDK_INT >= 29) timestamp.anchorSystemNanoTime else timestamp.anchorSytemNanoTime
        val limit = minOf(current.duration.toDouble(), metronomeEndMs ?: Double.POSITIVE_INFINITY).coerceAtLeast(0.0)
        val volumeOf = clickVolume
        out.publish(RecordingClickCue(clock, clickEpoch, timestamp.anchorMediaTimeUs / 1000.0, anchor,
            timestamp.mediaClockRate.toDouble(), rate, recordingOffsetMs.toDouble(), limit, clickStartMs) {
            volumeOf() * volume
        })
        return true
    }

    private fun stopClicks() {
        main.removeCallbacks(clickSync)
        clickEpoch++
        clickStartMs = null
        clickOutput?.publish(null)
    }
    var output: IExternalMediaSynthOutput? = null
        set(value) { field?.handler = null; field = value; value?.handler = this }
    private val poll = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            val current = media ?: return
            if (!ready || !playRequested) return
            if (pendingSeek == null && queuedSeek == null) output?.updatePosition(scoreMediaTime(current.currentPosition.toDouble()))
            // Native start/seek/buffering can temporarily report not playing.
            // Keep the clock alive until the controller pauses or completes.
            // Position notification can synchronously release or replace us.
            if (media === current && ready && playRequested) {
                main.removeCallbacks(this)
                main.postDelayed(this, 40)
            }
        }
    }

    fun load(file: File, offsetMs: Int = 0, onReady: () -> Unit) {
        release()
        loudnessLufs = null
        recordingOffsetMs = offsetMs
        rate = 1.0
        appliedRate = 1.0
        val next = MediaPlayer()
        media = next
        next.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        next.setOnPreparedListener {
            if (media !== next) return@setOnPreparedListener
            ready = true
            onReady()
        }
        next.setOnSeekCompleteListener {
            if (media !== next || !ready) return@setOnSeekCompleteListener
            pendingSeek = null
            if (queuedSeek != null) main.post(dispatchSeek) else publishSeek(next)
        }
        next.setOnCompletionListener {
            if (media === next && ready && pendingSeek == null && queuedSeek == null) {
                main.removeCallbacks(poll)
                stopClicks()
                output?.updatePosition(it.duration.toDouble())
            }
        }
        next.setOnErrorListener { _, what, extra ->
            if (media !== next) return@setOnErrorListener true
            ready = false; playRequested = false; main.removeCallbacks(poll)
            stopClicks()
            failed(IllegalArgumentException(appString(R.string.error_embedded_decode, what, extra))); true
        }
        next.setDataSource(file.absolutePath)
        next.prepareAsync()
    }

    override val backingTrackDuration get() = if (ready) media!!.duration.toDouble() else 0.0
    override var playbackRate: Double
        get() = rate
        set(value) {
            rate = value
            val current = media ?: return
            if (!ready) return
            // setPlaybackParams starts a prepared/paused MediaPlayer. Pausing
            // immediately afterwards still advances its physical clock, so
            // defer paused changes until the user actually starts playback.
            if (current.isPlaying) applyRate(current)
        }
    override var masterVolume: Double
        get() = volume
        set(value) { volume = value; applyVolume() }

    /** Measured integrated loudness of the loaded file, or null while unknown. */
    internal fun setLoudness(lufs: Double?) {
        loudnessLufs = lufs
        applyVolume()
    }

    /** Re-reads [MixLevels] after the user moves the recording trim. */
    internal fun applyVolume() {
        val current = media ?: return
        if (!ready) return
        val gain = volume * MixLevels.recordingGain(loudnessLufs)
        val direct = gain.coerceAtMost(1.0).toFloat()
        current.setVolume(direct, direct)
        // MediaPlayer cannot amplify. Quiet recordings get the rest from the platform's limiting booster.
        val boost = if (gain > 1.0) (2000 * log10(gain)).roundToInt() else 0
        if (boost == 0 && enhancer == null) return
        val effect = enhancer ?: runCatching { LoudnessEnhancer(current.audioSessionId) }.getOrNull()?.also { enhancer = it } ?: return
        runCatching {
            effect.setTargetGain(boost)
            effect.enabled = boost > 0
        }
    }

    override fun seekTo(time: Double) = requestSeek(time + recordingOffsetMs)
    private fun requestSeek(time: Double) {
        if (!ready || media == null) return
        stopClicks()
        val target = time.coerceIn(0.0, backingTrackDuration).toLong()
        // Source restoration updates sync points, the loop and the playhead
        // in one UI turn. Only seek the native decoder to the final position.
        queuedSeek = target.takeUnless { it == pendingSeek }
        if (pendingSeek == null) {
            main.removeCallbacks(dispatchSeek)
            main.post(dispatchSeek)
        }
    }
    private fun publishSeek(current: MediaPlayer) {
        output?.updatePosition(scoreMediaTime(current.currentPosition.toDouble()))
        if (media === current && ready && pendingSeek == null && queuedSeek == null) onSeekSettled?.invoke()
        // The controller loops by seeking without a separate play command.
        if (media === current && ready && playRequested) startPlayback(current)
    }
    override fun play() {
        if (!ready) return
        val current=media ?: return
        playRequested = true
        startPlayback(current)
    }
    private fun startPlayback(current: MediaPlayer) {
        if (pendingSeek != null || queuedSeek != null) return
        clickStartMs = scoreMediaTime(current.currentPosition.toDouble())
        applyRate(current)
        if (!current.isPlaying) current.start()
        main.removeCallbacks(poll)
        main.post(poll)
        refreshMetronome()
    }
    private fun applyRate(current: MediaPlayer) {
        if (appliedRate == rate) return
        current.playbackParams = PlaybackParams().setSpeed(rate.toFloat()).setPitch(1f)
        appliedRate = rate
    }
    override fun pause() {
        playRequested = false
        stopClicks()
        if (ready && media?.isPlaying == true) media?.pause()
        main.removeCallbacks(poll)
    }
    fun release() {
        stopClicks()
        clickClock = null
        clickOutput?.release(); clickOutput = null
        metronomeEndMs = null
        main.removeCallbacks(poll); main.removeCallbacks(dispatchSeek); ready = false; playRequested = false
        pendingSeek = null; queuedSeek = null
        output = null
        enhancer?.release(); enhancer = null
        media?.release(); media = null
    }
}
