package com.aresstack.hermes.speech;

import java.util.Arrays;

/**
 * Takes the loudspeakers' own sound out of the microphone signal, so that everything that listens — the
 * detection of interjections, Whisper, a conversation voice — hears the user and not the advisor's echo. The
 * reference is exactly what this library plays ({@link PlayedSound}), whichever voice computed it.
 *
 * <p>An adaptive filter learns how the loudspeakers reach the microphone (device delay, room reflections, up to
 * 640 ms late) and subtracts that echo. Two filters in the usual two-path arrangement: a background filter
 * adapts all the time, and only when it demonstrably cancels better than the foreground filter is it copied
 * over. When the user speaks while the voice sounds (double talk), the background cannot beat the foreground,
 * so nothing of that moment is learned, and the user's voice passes through because the subtraction is linear.</p>
 *
 * <p>A 20-ms block goes in and the cleaned block comes out of the same call, computed in well under a
 * millisecond; only a frame that is no multiple of 20 ms leaves up to one block in the buffer. While nothing is
 * playing, the signal passes through bit for bit, so headphones and a quiet room lose nothing. Everything is
 * plain Java on the processor: no graphics card, no microphone, no network, testable with artificial signals.</p>
 *
 * <p>Weighed against reusing AskAI's audio pipeline (askai, module audio-dsp) and decided against it: that
 * pipeline processes finished recordings profile by profile, a fresh processor per run, and no block there has
 * a live side channel for what the loudspeakers are playing right now with timestamps — exactly what an echo
 * canceller lives on. hermes-speech is also carried as an unchanged source copy inside the trader, so a
 * dependency on a second repository is not available there. The canceller therefore lives here, self-contained;
 * its block shape (float frames in, float frames out) is what an audio-dsp block would wrap if AskAI ever wants
 * the same.</p>
 *
 * <p>One thread at a time; the ear calls it from its recording loop.</p>
 */
public final class EchoCanceller {
    /**
     * The echo paths the filter can model, in blocks of 20 ms: 640 ms of device delay and room. Windows'
     * {@code PlaySound} starts every sentence with its own delay of up to a few hundred milliseconds (measured
     * on the user's machine: with 320 ms the damping stayed under 2 dB), so the span leaves room for it.
     */
    private static final int PARTITIONS = 32;
    private static final int FFT = 1024;
    /** How far the learning step goes per block; the usual compromise between speed and stability. */
    private static final float STEP = 0.5f;
    private static final float EPSILON = 1e-3f;
    /** A re-anchor is needed when the microphone's clock and its sample count drift this far apart. */
    private static final long DRIFT_NANOS = 150_000_000L;

    private final int rate;
    private final int block;
    private final PlayedSound played;

    /** The last {@link #FFT} reference samples, newest at the end. */
    private final float[] refWindow = new float[FFT];
    /** The spectra of the last {@link #PARTITIONS} reference windows, a ring with the newest at {@link #head}. */
    private final float[][] ringRe = new float[PARTITIONS][FFT];
    private final float[][] ringIm = new float[PARTITIONS][FFT];
    private int head;
    /** The foreground filter: what is subtracted. Copied from the background only when that is clearly better. */
    private final float[][] fgRe = new float[PARTITIONS][FFT];
    private final float[][] fgIm = new float[PARTITIONS][FFT];
    /** The background filter: adapts all the time and proves itself before it is believed. */
    private final float[][] bgRe = new float[PARTITIONS][FFT];
    private final float[][] bgIm = new float[PARTITIONS][FFT];
    private final float[] power = new float[FFT];
    private final float[] workRe = new float[FFT];
    private final float[] workIm = new float[FFT];
    private final float[] sumRe = new float[FFT];
    private final float[] sumIm = new float[FFT];

    private long cursorNanos;
    private boolean anchored;
    private int quietBlocks = Integer.MAX_VALUE / 2;
    private int constraintTurn;
    private int proven;
    private double micPower, fgPower, bgPower;
    /** Energy of the microphone and of the cleaned signal while the reference was active, slowly fading. */
    private double micActive, cleanedActive;

    private float[] pendingIn = new float[0];
    private float[] pendingOut = new float[0];

    /**
     * @param rate   samples per second of the microphone signal this canceller will clean, e.g. 16000 or 24000
     * @param played what the loudspeakers play, usually {@link PlayedSound#LOUDSPEAKERS}
     */
    public EchoCanceller(int rate, PlayedSound played) {
        if (rate < 8000 || rate / 50 * 2 > FFT) throw new IllegalArgumentException("Abtastrate: " + rate);
        this.rate = rate;
        this.block = rate / 50;
        this.played = played;
    }

    /**
     * Cleans the next stretch of microphone signal and returns as many samples as came in. Works in blocks of
     * 20 ms: a frame that is a multiple of 20 ms comes back cleaned at once, anything else leaves its remainder
     * in the buffer and is made up with the next call, at most 20 ms later.
     *
     * @param frame    the next microphone samples, in [-1, 1]; the array is not kept
     * @param nowNanos {@code System.nanoTime()} at which the last sample of the frame was captured
     */
    public float[] clean(float[] frame, long nowNanos) {
        long heldNanos = (pendingIn.length + frame.length) * 1_000_000_000L / rate;
        if (!anchored || Math.abs(nowNanos - heldNanos - cursorNanos) > DRIFT_NANOS) {
            // First frame, or the capture stalled: the reference is read along the microphone's clock again.
            cursorNanos = nowNanos - heldNanos;
            anchored = true;
        }
        float[] in = new float[pendingIn.length + frame.length];
        System.arraycopy(pendingIn, 0, in, 0, pendingIn.length);
        System.arraycopy(frame, 0, in, pendingIn.length, frame.length);
        int whole = in.length / block * block;
        float[] out = new float[pendingOut.length + whole];
        System.arraycopy(pendingOut, 0, out, 0, pendingOut.length);
        for (int from = 0; from < whole; from += block) {
            System.arraycopy(process(Arrays.copyOfRange(in, from, from + block)), 0, out,
                    pendingOut.length + from, block);
        }
        pendingIn = Arrays.copyOfRange(in, whole, in.length);
        if (out.length < frame.length) {
            // The first frame was no multiple of 20 ms: until a block is full, silence stands in, once.
            float[] primed = new float[frame.length];
            System.arraycopy(out, 0, primed, frame.length - out.length, out.length);
            out = primed;
        }
        float[] result = Arrays.copyOfRange(out, 0, frame.length);
        pendingOut = Arrays.copyOfRange(out, frame.length, out.length);
        return result;
    }

    /** One block of 20 ms. */
    private float[] process(float[] mic) {
        float[] ref = new float[block];
        long blockNanos = block * 1_000_000_000L / rate;
        boolean worthReading = played.playedSince(cursorNanos - (PARTITIONS + 2L) * blockNanos - FFT * 1_000_000_000L / rate);
        if (worthReading) played.read(cursorNanos, ref, rate);
        cursorNanos += blockNanos;
        boolean active = false;
        if (worthReading) {
            for (float sample : ref) {
                if (Math.abs(sample) > 1e-4f) {
                    active = true;
                    break;
                }
            }
        }
        boolean wasQuiet = quietBlocks > PARTITIONS + 4;
        if (!active && wasQuiet) return mic; // nothing played for longer than the filter looks back
        if (active && wasQuiet) {
            // Everything the window and the ring would hold from before this moment was silence.
            Arrays.fill(refWindow, 0f);
            for (int k = 0; k < PARTITIONS; k++) {
                Arrays.fill(ringRe[k], 0f);
                Arrays.fill(ringIm[k], 0f);
            }
        }
        quietBlocks = active ? 0 : quietBlocks + 1;

        // The newest reference window and its spectrum
        System.arraycopy(refWindow, block, refWindow, 0, FFT - block);
        System.arraycopy(ref, 0, refWindow, FFT - block, block);
        head = (head + 1) % PARTITIONS;
        System.arraycopy(refWindow, 0, ringRe[head], 0, FFT);
        Arrays.fill(ringIm[head], 0f);
        Fft.forward(ringRe[head], ringIm[head]);
        for (int bin = 0; bin < FFT; bin++) {
            float sum = EPSILON;
            for (int k = 0; k < PARTITIONS; k++) {
                sum += ringRe[k][bin] * ringRe[k][bin] + ringIm[k][bin] * ringIm[k][bin];
            }
            power[bin] = sum;
        }

        float[] foreground = estimate(fgRe, fgIm);
        float[] background = estimate(bgRe, bgIm);
        float[] cleaned = new float[block];
        double micP = 0, fgP = 0, bgP = 0;
        for (int i = 0; i < block; i++) {
            cleaned[i] = mic[i] - foreground[i];
            float behind = mic[i] - background[i];
            micP += mic[i] * mic[i];
            fgP += cleaned[i] * cleaned[i];
            bgP += behind * behind;
            foreground[i] = behind; // reused below as the background's error
        }
        micPower = 0.7 * micPower + 0.3 * micP / block;
        fgPower = 0.7 * fgPower + 0.3 * fgP / block;
        bgPower = 0.7 * bgPower + 0.3 * bgP / block;
        micActive = 0.995 * micActive + micP;
        cleanedActive = 0.995 * cleanedActive + fgP;

        // The background learns from its error; the spectrum of [silence, error] fits the windows' ends.
        Arrays.fill(workRe, 0f);
        Arrays.fill(workIm, 0f);
        System.arraycopy(foreground, 0, workRe, FFT - block, block);
        Fft.forward(workRe, workIm);
        for (int k = 0; k < PARTITIONS; k++) {
            float[] xRe = ringRe[(head - k + PARTITIONS) % PARTITIONS], xIm = ringIm[(head - k + PARTITIONS) % PARTITIONS];
            float[] hRe = bgRe[k], hIm = bgIm[k];
            for (int bin = 0; bin < FFT; bin++) {
                float mu = STEP / power[bin];
                // conj(X) * E
                hRe[bin] = hRe[bin] * 0.9995f + mu * (xRe[bin] * workRe[bin] + xIm[bin] * workIm[bin]);
                hIm[bin] = hIm[bin] * 0.9995f + mu * (xRe[bin] * workIm[bin] - xIm[bin] * workRe[bin]);
            }
        }
        // Two partitions per block are held to their 20 ms of taps, in turns: the whole filter is kept honest
        // every 320 ms, as before the span was doubled, and the two extra transforms cost well under a millisecond.
        for (int round = 0; round < 2; round++) {
            int turn = constraintTurn++ % PARTITIONS;
            System.arraycopy(bgRe[turn], 0, workRe, 0, FFT);
            System.arraycopy(bgIm[turn], 0, workIm, 0, FFT);
            Fft.inverse(workRe, workIm);
            Arrays.fill(workRe, block, FFT, 0f);
            Arrays.fill(workIm, 0f);
            Fft.forward(workRe, workIm);
            System.arraycopy(workRe, 0, bgRe[turn], 0, FFT);
            System.arraycopy(workIm, 0, bgIm[turn], 0, FFT);
        }

        // Believed only when it halves the microphone's power — chance likeness between two voices fits a
        // fifth, a real echo far more — and keeps that up for three blocks in a row.
        if (bgPower < 0.5 * micPower && bgPower < 0.8 * fgPower && micPower > 1e-9) {
            if (++proven >= 3) {
                copy(bgRe, fgRe);
                copy(bgIm, fgIm);
            }
        } else {
            proven = 0;
            if (bgPower > 2 * micPower) {
                copy(fgRe, bgRe);
                copy(fgIm, bgIm);
            }
        }
        return cleaned;
    }

    /** The echo this filter predicts for the newest block. */
    private float[] estimate(float[][] hRe, float[][] hIm) {
        Arrays.fill(sumRe, 0f);
        Arrays.fill(sumIm, 0f);
        for (int k = 0; k < PARTITIONS; k++) {
            float[] xRe = ringRe[(head - k + PARTITIONS) % PARTITIONS], xIm = ringIm[(head - k + PARTITIONS) % PARTITIONS];
            for (int bin = 0; bin < FFT; bin++) {
                sumRe[bin] += xRe[bin] * hRe[k][bin] - xIm[bin] * hIm[k][bin];
                sumIm[bin] += xRe[bin] * hIm[k][bin] + xIm[bin] * hRe[k][bin];
            }
        }
        Fft.inverse(sumRe, sumIm);
        return Arrays.copyOfRange(sumRe, FFT - block, FFT);
    }

    private static void copy(float[][] from, float[][] to) {
        for (int k = 0; k < PARTITIONS; k++) System.arraycopy(from[k], 0, to[k], 0, FFT);
    }

    /**
     * How much of the played sound the subtraction has removed lately, in decibels: energy of the microphone
     * against energy of the cleaned signal while the reference was active. Zero before anything played.
     */
    public double attenuationDb() {
        if (micActive < 1e-9 || cleanedActive < 1e-12) return 0;
        return 10 * Math.log10(micActive / cleanedActive);
    }

    /** Whether the loudspeakers played anything since this moment, by their own account. */
    public boolean playedSince(long nanos) {
        return played.playedSince(nanos);
    }

    /** One line for a log: what the cancellation is doing. */
    public String describe() {
        return String.format(java.util.Locale.GERMANY, "Echo-Unterdrückung: %.1f dB während eigener Wiedergabe",
                attenuationDb());
    }
}
