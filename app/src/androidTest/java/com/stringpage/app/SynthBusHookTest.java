package com.stringpage.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import alphaTab.core.ecmaScript.Float32Array;
import alphaTab.synth.synthesis.SynthEvent;
import alphaTab.synth.synthesis.TinySoundFont;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** The alphaTab hooks of AlphaTabSynthBus, on a real TinySoundFont (Java can reach its internal API). */
@RunWith(AndroidJUnit4.class)
public class SynthBusHookTest {
    private static float peak(Float32Array buffer) {
        float peak = 0f;
        for (float value : buffer.getData()) peak = Math.max(peak, Math.abs(value));
        return peak;
    }

    @Before public void resetBus() {
        LiveSynthBus.INSTANCE.reset();
    }

    @Test public void liveRenderingPlaysThePracticeClickInsteadOfTheBankKey() {
        TinySoundFont synth = new TinySoundFont(44100.0);
        synth.setMetronomeVolume(0.5);
        synth.dispatchEvent(SynthEvent.newMetronomeEvent(0.0, 0.0, 0.0, 960.0, 500.0));
        Float32Array buffer = new Float32Array(256.0);
        AlphaTabSynthBus.synthesize(synth, buffer, 0.0, 128.0);
        // Downbeat at metronome volume 0.5: the shared click peaks at 0.9 x 0.5.
        assertEquals(0.45f, peak(buffer), 0.03f);
        float[] data = buffer.getData();
        for (int i = 0; i < data.length; i += 2) assertEquals(data[i], data[i + 1], 0f);
    }

    @Test public void mutedMetronomeAndExportersStayOnAlphaTabsOwnPath() {
        TinySoundFont muted = new TinySoundFont(44100.0);
        muted.setMetronomeVolume(0.0);
        muted.dispatchEvent(SynthEvent.newMetronomeEvent(0.0, 0.0, 0.0, 960.0, 500.0));
        Float32Array silent = new Float32Array(256.0);
        AlphaTabSynthBus.synthesize(muted, silent, 0.0, 128.0);
        assertEquals(0f, peak(silent), 0f);

        // Outside a live render (exports, stem preparation), metronome events use
        // TinySoundFont's bank click. Without a loaded bank, that is silent.
        TinySoundFont exporter = new TinySoundFont(44100.0);
        exporter.setMetronomeVolume(1.0);
        exporter.dispatchEvent(SynthEvent.newMetronomeEvent(0.0, 0.0, 0.0, 960.0, 500.0));
        Float32Array raw = new Float32Array(256.0);
        exporter.synthesize(raw, 0.0, 128.0);
        assertEquals(0f, peak(raw), 0f);
        assertTrue(AlphaTabSynthBus.metronome(SynthEvent.newMetronomeEvent(0.0, 0.0, 0.0, 960.0, 500.0)));
    }
}
