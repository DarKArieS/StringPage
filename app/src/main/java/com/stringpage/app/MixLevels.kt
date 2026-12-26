package com.stringpage.app

import android.content.Context
import kotlin.math.pow

/**
 * App-wide balance between the embedded recording, the GeneralUser GS synthesizer
 * and the metronome. Each source is first brought near one loudness reference. The
 * user's trims then move the source relative to that reference:
 * - Recordings are measured once (EBU R128) and normalized to [RECORDING_TARGET_LUFS].
 * - The synthesizer gets the fixed [SYNTH_MAKEUP_DB]. alphaTab's TinySoundFont
 *   renders GeneralUser GS about 5–9 LU under that target (-21 LUFS for a five-track
 *   band, -25 LUFS for drums alone), and the bus limiter catches the peaks.
 */
internal object MixLevels {
    const val RECORDING_TARGET_LUFS = -16.0
    const val SYNTH_MAKEUP_DB = 7.0
    /** Applied while a recording's loudness is still being measured. Typical masters sit 6–10 LU above the target. */
    const val UNMEASURED_RECORDING_DB = -7.0
    val recordingRange = -24..6
    val synthRange = -24..12

    private const val PREFERENCES = "mix-levels"
    private var loaded = false

    @Volatile var recordingDb = 0
        private set
    @Volatile var synthDb = 0
        private set

    /** Whether the score's MIDI synthesis plays beside an embedded recording. */
    @Volatile var recordingSynth = false
        private set

    /** Linear synthesizer bus gain. Read on the audio threads for every block. */
    @Volatile var synthGain = gain(SYNTH_MAKEUP_DB).toFloat()
        private set

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        recordingDb = prefs.getInt("recordingDb", 0).coerceIn(recordingRange)
        synthDb = prefs.getInt("synthDb", 0).coerceIn(synthRange)
        synthGain = gain(SYNTH_MAKEUP_DB + synthDb).toFloat()
        recordingSynth = prefs.getBoolean("recordingSynth", false)
    }

    fun setRecordingSynth(context: Context, on: Boolean) {
        recordingSynth = on
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean("recordingSynth", on).apply()
    }

    fun setRecordingDb(context: Context, db: Int) {
        recordingDb = db.coerceIn(recordingRange)
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putInt("recordingDb", recordingDb).apply()
    }

    fun setSynthDb(context: Context, db: Int) {
        synthDb = db.coerceIn(synthRange)
        synthGain = gain(SYNTH_MAKEUP_DB + synthDb).toFloat()
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putInt("synthDb", synthDb).apply()
    }

    /** Linear recording gain after normalization and the user's trim. It may exceed 1.0. */
    fun recordingGain(measuredLufs: Double?): Double {
        val normalization = measuredLufs?.let { (RECORDING_TARGET_LUFS - it).coerceIn(-24.0, 12.0) } ?: UNMEASURED_RECORDING_DB
        return gain(normalization + recordingDb)
    }

    fun gain(db: Double) = 10.0.pow(db / 20.0)
}
