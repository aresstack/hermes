package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResamplerTest {
    private static float[] tone(double hertz, int rate, int samples, int from) {
        float[] tone = new float[samples];
        for (int i = 0; i < samples; i++) tone[i] = (float) (0.5 * Math.sin(2 * Math.PI * hertz * (from + i) / rate));
        return tone;
    }

    /** The level of what a tone becomes, block after block, without the first tenth of a second. */
    private static double level(double hertz, int from, int to, int[] length) {
        Resampler resampler = new Resampler(from, to);
        double energy = 0;
        int counted = 0, made = 0;
        for (int block = 0; block < 100; block++) {
            float[] out = resampler.next(tone(hertz, from, from / 100, block * (from / 100)));
            made += out.length;
            if (block < 10) continue;
            for (float sample : out) energy += sample * sample;
            counted += out.length;
        }
        if (length != null) length[0] = made;
        return Math.sqrt(energy / counted);
    }

    @Test
    void goingDownKeepsSpeechAsLoudAsItWas() {
        int[] made = new int[1];

        double level = level(1_000, 48_000, 24_000, made);

        assertEquals(0.5 / Math.sqrt(2), level, 0.005);
        // One second in, one second out, less the little the last samples still wait for.
        assertTrue(made[0] > 23_900 && made[0] <= 24_000, made[0] + " Abtastwerte");
    }

    @Test
    void goingDownFoldsNothingBackIntoTheSpeech() {
        // 15 kHz cannot be told at 24 kHz; left in, it would come back as a tone of 9 kHz.
        assertTrue(level(15_000, 48_000, 24_000, null) < 0.01);
    }

    @Test
    void goingUpKeepsTheToneToo() {
        int[] made = new int[1];

        double level = level(1_000, 16_000, 24_000, made);

        assertEquals(0.5 / Math.sqrt(2), level, 0.005);
        assertTrue(made[0] > 23_900 && made[0] <= 24_000, made[0] + " Abtastwerte");
    }

    @Test
    void anOddRateComesOutAtTheRightLength() {
        int[] made = new int[1];

        double level = level(440, 44_100, 24_000, made);

        assertEquals(0.5 / Math.sqrt(2), level, 0.005);
        assertTrue(made[0] > 23_900 && made[0] <= 24_000, made[0] + " Abtastwerte");
    }

    @Test
    void blocksOfAnySizeGiveTheSameSoundAsOneBlock() {
        float[] sound = tone(700, 48_000, 9_600, 0);
        float[] whole = new Resampler(48_000, 24_000).next(sound);
        Resampler pieces = new Resampler(48_000, 24_000);
        float[] joined = new float[whole.length];
        int at = 0;
        for (int from = 0; from < sound.length; ) {
            int size = Math.min(sound.length - from, 37 + from % 211);
            float[] out = pieces.next(java.util.Arrays.copyOfRange(sound, from, from + size));
            System.arraycopy(out, 0, joined, at, out.length);
            at += out.length;
            from += size;
        }

        assertEquals(whole.length, at);
        for (int i = 0; i < whole.length; i++) assertEquals(whole[i], joined[i], 1e-6);
    }
}
