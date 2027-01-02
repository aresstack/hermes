package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FftTest {
    @Test
    void theInverseGivesTheSignalBack() {
        Random random = new Random(7);
        float[] re = new float[1024], im = new float[1024], originalRe = new float[1024], originalIm = new float[1024];
        for (int i = 0; i < re.length; i++) {
            originalRe[i] = re[i] = (float) random.nextGaussian();
            originalIm[i] = im[i] = (float) random.nextGaussian();
        }

        Fft.forward(re, im);
        Fft.inverse(re, im);

        for (int i = 0; i < re.length; i++) {
            assertEquals(originalRe[i], re[i], 1e-3, "re " + i);
            assertEquals(originalIm[i], im[i], 1e-3, "im " + i);
        }
    }

    @Test
    void aPureToneLandsInItsBin() {
        int n = 256, bin = 12;
        float[] re = new float[n], im = new float[n];
        for (int i = 0; i < n; i++) re[i] = (float) Math.cos(2 * Math.PI * bin * i / n);

        Fft.forward(re, im);

        assertEquals(n / 2.0, re[bin], 0.01);
        assertEquals(n / 2.0, re[n - bin], 0.01);
        assertEquals(0, re[3], 0.01);
    }

    @Test
    void onlyPowersOfTwoAreTransformed() {
        assertThrows(IllegalArgumentException.class, () -> Fft.forward(new float[320], new float[320]));
    }
}
