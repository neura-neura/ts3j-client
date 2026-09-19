package com.github.manevolent.ts3j.client;

/** Frame look-ahead limiter: boosts quiet speech without hard-clipping loud peaks. */
final class VoiceGain {
    private double gain = 1.0;

    void apply(short[] samples, int count, double decibels) {
        int length = Math.min(count, samples.length);
        double requested = Math.pow(10.0, Math.max(-50, Math.min(20, decibels)) / 20.0);
        int peak = 1;
        for (int i = 0; i < length; i++) peak = Math.max(peak, Math.abs((int) samples[i]));
        double ceiling = Math.min(requested, 30000.0 / peak);
        // Look ahead across the frame before applying gain. Attack immediately;
        // release over ~200 ms so peaks do not make volume pump frame by frame.
        gain = Math.min(gain, ceiling);
        double release = 1.0 - Math.exp(-1.0 / (48000 * 0.2));
        for (int i = 0; i < length; i++) {
            gain += (ceiling - gain) * release;
            samples[i] = (short) Math.round(samples[i] * gain);
        }
    }
}
