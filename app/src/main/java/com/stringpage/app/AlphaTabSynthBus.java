package com.stringpage.app;

import alphaTab.collections.List;
import alphaTab.core.ecmaScript.Float32Array;
import alphaTab.midi.AlphaTabMetronomeEvent;
import alphaTab.synth.IAudioSampleSynthesizer;
import alphaTab.synth.synthesis.SynthEvent;

/**
 * Hooks in the pinned alphaTab 1.8.4 dependency, applied in app/build.gradle.kts:
 * - AlphaSynthBase.onSampleRequest, live playback only, calls {@link #synthesize}
 *   for every micro buffer. That applies the GeneralUser GS bus gain and limiter.
 * - TinySoundFont._fillWorkingBuffer asks {@link #metronome} instead of reading
 *   SynthEvent.isMetronome. During live rendering, metronome and count-in beats play
 *   the shared {@link MetronomeClick} after the limiter, not the bank's quiet
 *   Metronome Click key. Seeks (silent rendering) and exporters keep alphaTab's
 *   own behavior.
 */
public final class AlphaTabSynthBus {
    private static volatile Thread renderThread;
    private static IAudioSampleSynthesizer rendering;

    private AlphaTabSynthBus() {}

    public static List<SynthEvent> synthesize(IAudioSampleSynthesizer synth, Float32Array buffer,
                                              double bufferPos, double sampleCount) {
        LiveSynthBus.INSTANCE.prepare((int) synth.getOutSampleRate());
        rendering = synth;
        renderThread = Thread.currentThread();
        List<SynthEvent> events;
        try {
            events = synth.synthesize(buffer, bufferPos, sampleCount);
        } finally {
            renderThread = null;
            rendering = null;
        }
        LiveSynthBus.INSTANCE.process(buffer.getData(), (int) bufferPos, (int) sampleCount);
        return events;
    }

    /** Replaces {@code event.isMetronome} in the synthesizer's event loop. */
    public static boolean metronome(SynthEvent event) {
        if (!event.isMetronome()) return false;
        IAudioSampleSynthesizer synth = rendering;
        if (renderThread != Thread.currentThread() || synth == null) return true;
        double gain = synth.getMetronomeVolume() * synth.getMasterVolume();
        if (gain > 0 && event.getEvent() instanceof AlphaTabMetronomeEvent beat) {
            LiveSynthBus.INSTANCE.click(gain, (int) beat.getMetronomeNumerator());
        }
        // Unhandled event types are ignored by TinySoundFont.processMidiMessage.
        return false;
    }
}
