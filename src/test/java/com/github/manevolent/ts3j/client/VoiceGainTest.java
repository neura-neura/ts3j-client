package com.github.manevolent.ts3j.client;

import org.junit.Test;
import static org.junit.Assert.*;

public class VoiceGainTest {
    @Test public void loudSpeechAtTwentyDbKeepsHeadroomAndWaveform() {
        VoiceGain gain = new VoiceGain();
        for (int frame = 0; frame < 100; frame++) {
            short[] samples = new short[960];
            for (int i = 0; i < samples.length; i++)
                samples[i] = (short) (Math.sin(i * Math.PI / 24) * 20000);
            gain.apply(samples, samples.length, 20);
            for (short value : samples) assertTrue(Math.abs((int) value) <= 30000);
            assertEquals(0, samples[0]);
            assertTrue(samples[12] > samples[6]);
        }
    }
    @Test public void quietSpeechIsAmplifiedAndZeroDbIsTransparent() {
        VoiceGain gain = new VoiceGain();
        short[] samples = new short[960];
        java.util.Arrays.fill(samples, (short) 1000);
        gain.apply(samples, samples.length, 0);
        assertEquals(1000, samples[959]);
        for (int i = 0; i < 100; i++) {
            java.util.Arrays.fill(samples, (short) 1000);
            gain.apply(samples, samples.length, 20);
        }
        assertTrue(samples[959] > 9000);
    }
}
