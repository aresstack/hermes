package com.aresstack.hermes.speech;

import java.util.Arrays;

/**
 * Brings a running sound from one sample rate to another, block by block, e.g. a microphone that only gives
 * 48 kHz to the 24 kHz a conversation voice takes. Each output sample is a windowed-sinc sum over the input around
 * it, cut off below half of the lower of the two rates, so that going down folds nothing back into the speech.
 */
final class Resampler {
    /** Input samples on each side of an output sample at equal rates; more when going down. */
    private static final int REACH = 16;

    private final double step;
    private final double cutoff;
    private final int reach;
    private float[] held = new float[0];
    /** The position of the next output sample in {@link #held}, which begins {@link #reach} samples early. */
    private double position;

    Resampler(float from, float to) {
        step = from / (double) to;
        // The share of the input's band that survives: everything when going up, the output's band when going down.
        cutoff = Math.min(1.0, to / (double) from) * 0.92;
        reach = (int) Math.ceil(REACH / Math.min(1.0, to / (double) from));
        held = new float[reach];
        position = reach;
    }

    /** The output for the next block of input; what needs input that has not come yet waits for the next block. */
    float[] next(float[] block) {
        float[] all = Arrays.copyOf(held, held.length + block.length);
        System.arraycopy(block, 0, all, held.length, block.length);
        float[] out = new float[(int) Math.max(0, Math.ceil((all.length - reach - position) / step))];
        int made = 0;
        while (position + reach < all.length && made < out.length) {
            int centre = (int) Math.floor(position);
            double sum = 0;
            for (int i = centre - reach + 1; i <= centre + reach; i++) {
                double distance = position - i;
                sum += all[i] * kernel(distance);
            }
            out[made++] = (float) sum;
            position += step;
        }
        // Keep what the next output samples still reach back to.
        int keepFrom = Math.max(0, (int) Math.floor(position) - reach);
        held = Arrays.copyOfRange(all, keepFrom, all.length);
        position -= keepFrom;
        return made == out.length ? out : Arrays.copyOf(out, made);
    }

    /** A sinc at the cutoff under a Hann window that ends at the reach. */
    private double kernel(double distance) {
        double x = Math.abs(distance);
        if (x >= reach) return 0;
        double sinc = x < 1e-9 ? 1 : Math.sin(Math.PI * cutoff * x) / (Math.PI * cutoff * x);
        return cutoff * sinc * (0.5 + 0.5 * Math.cos(Math.PI * x / reach));
    }
}
