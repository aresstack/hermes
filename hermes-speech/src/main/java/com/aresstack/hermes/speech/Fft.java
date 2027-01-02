package com.aresstack.hermes.speech;

/**
 * The fast Fourier transform the echo cancellation computes with: complex, in place, on arrays whose length is a
 * power of two. Plain Java on the processor; a transform of 1024 points takes microseconds, and the cancellation
 * needs only a handful per 20-ms block.
 */
final class Fft {
    private Fft() {
    }

    /** Transforms in place. */
    static void forward(float[] re, float[] im) {
        transform(re, im, false);
    }

    /** The inverse transform in place, scaled by 1/n, so that {@code inverse(forward(x))} gives {@code x} back. */
    static void inverse(float[] re, float[] im) {
        transform(re, im, true);
        float scale = 1f / re.length;
        for (int i = 0; i < re.length; i++) {
            re[i] *= scale;
            im[i] *= scale;
        }
    }

    private static void transform(float[] re, float[] im, boolean inverse) {
        int n = re.length;
        if (Integer.bitCount(n) != 1) throw new IllegalArgumentException("Länge muss eine Zweierpotenz sein: " + n);
        // Bit reversal
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float t = re[i];
                re[i] = re[j];
                re[j] = t;
                t = im[i];
                im[i] = im[j];
                im[j] = t;
            }
        }
        for (int length = 2; length <= n; length <<= 1) {
            double angle = 2 * Math.PI / length * (inverse ? 1 : -1);
            float wRe = (float) Math.cos(angle), wIm = (float) Math.sin(angle);
            for (int i = 0; i < n; i += length) {
                float curRe = 1, curIm = 0;
                for (int j = 0; j < length / 2; j++) {
                    int even = i + j, odd = i + j + length / 2;
                    float tRe = re[odd] * curRe - im[odd] * curIm;
                    float tIm = re[odd] * curIm + im[odd] * curRe;
                    re[odd] = re[even] - tRe;
                    im[odd] = im[even] - tIm;
                    re[even] += tRe;
                    im[even] += tIm;
                    float nextRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nextRe;
                }
            }
        }
    }
}
