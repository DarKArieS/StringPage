package com.stringpage.app

import androidx.annotation.StringRes

internal enum class GuitarWah(@StringRes private val labelRes: Int) {
    Off(R.string.effect_bypass), Manual(R.string.effect_wah_manual), Auto(R.string.effect_wah_auto);

    val label: String get() = appString(labelRes)
}

internal enum class GuitarModulation(@StringRes private val labelRes: Int) {
    Off(R.string.effect_bypass), Chorus(R.string.effect_chorus), Phaser(R.string.effect_phaser),
    Tremolo(R.string.effect_tremolo), Flanger(R.string.effect_flanger);

    val label: String get() = appString(labelRes)
}

internal enum class ModulationPosition(@StringRes private val labelRes: Int) {
    AfterCabinet(R.string.effect_after_cabinet), BeforeAmp(R.string.effect_before_amp), AmpLoop(R.string.effect_amp_loop);

    val label: String get() = appString(labelRes)
}

internal enum class SpacePosition(@StringRes private val labelRes: Int) {
    AfterCabinet(R.string.effect_after_cabinet), AmpLoop(R.string.effect_amp_loop);

    val label: String get() = appString(labelRes)
}

internal enum class GuitarDelay(@StringRes private val labelRes: Int, val beats: Double = 0.0) {
    Off(R.string.effect_bypass), Fixed(R.string.effect_delay_fixed), Quarter(R.string.metronome_rhythm_quarter, 1.0),
    DottedEighth(R.string.effect_delay_dotted_eighth, 0.75), Eighth(R.string.metronome_rhythm_eighth, 0.5),
    TripletEighth(R.string.metronome_rhythm_triplet, 1.0 / 3), Sixteenth(R.string.metronome_rhythm_sixteenth, 0.25);

    val label: String get() = appString(labelRes)
}

internal enum class GuitarDelayVoice(@StringRes private val labelRes: Int) {
    Digital(R.string.effect_delay_digital), Tape(R.string.effect_delay_tape), PingPong(R.string.effect_delay_ping_pong);

    val label: String get() = appString(labelRes)
}

internal enum class GuitarReverb(@StringRes private val labelRes: Int, val size: Double = 0.0) {
    Off(R.string.effect_bypass), Room(R.string.effect_reverb_room, 0.72), Plate(R.string.effect_reverb_plate, 0.96),
    Hall(R.string.effect_reverb_hall, 1.24), Spring(R.string.effect_reverb_spring, 0.82);

    val label: String get() = appString(labelRes)
}

internal data class GuitarEffects(
    val compression: Int = 0,
    val wah: GuitarWah = GuitarWah.Off,
    val wahPosition: Int = 50,
    val modulation: GuitarModulation = GuitarModulation.Off,
    val modulationDepth: Int = 40,
    val modulationRate: Int = 85,
    val modulationPosition: ModulationPosition = ModulationPosition.AfterCabinet,
    val delay: GuitarDelay = GuitarDelay.Off,
    val delayVoice: GuitarDelayVoice = GuitarDelayVoice.Digital,
    val delayMs: Int = 320,
    val delayFeedback: Int = 28,
    val delayMix: Int = 22,
    val delayPosition: SpacePosition = SpacePosition.AfterCabinet,
    val reverb: GuitarReverb = GuitarReverb.Off,
    val reverbDecay: Int = 45,
    val reverbMix: Int = 18,
    val reverbPosition: SpacePosition = SpacePosition.AfterCabinet
)
