package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cancellation on an artificial room, without microphone, loudspeaker or graphics card (B10): the
 * loudspeaker's sound comes back delayed, weakened and smeared, the user talks into it, and the cleaned signal
 * has to lose the echo and keep the user.
 */
class EchoCancellerTest {
    private static final int RATE = 16000;
    private static final long SECOND = 1_000_000_000L;
    private static final long START = 50 * SECOND;
    /** The microphone's samples arrive a moment after the sound happened, as on a real sound card. */
    private static final long CAPTURE_LAG = 30_000_000L;

    /** Speech-like sound: syllables of filtered noise with a pitch underneath. */
    private static float[] speechLike(long seed, int samples, double loudness) {
        Random random = new Random(seed);
        float[] sound = new float[samples];
        double filtered = 0, pitch = 90 + (seed % 7) * 17;
        for (int i = 0; i < samples; i++) {
            boolean syllable = (i / 4800) % 3 != 2; // 300 ms on, 300 ms on, 300 ms off
            filtered = 0.82 * filtered + 0.18 * random.nextGaussian();
            double sample = syllable ? filtered + 0.6 * Math.sin(2 * Math.PI * pitch * i / RATE) : 0;
            sound[i] = (float) (sample * loudness);
        }
        return sound;
    }

    /** The room: a direct path after {@code delaySamples} and a short, decaying tail. */
    private static float[] throughRoom(float[] sound, int delaySamples) {
        Random random = new Random(3);
        float[] taps = new float[180];
        for (int i = 0; i < taps.length; i++) taps[i] = (float) (random.nextGaussian() * 0.05 * Math.exp(-i / 40.0));
        taps[0] = 0.65f;
        taps[24] = 0.3f;
        taps[70] = 0.12f;
        float[] echo = new float[sound.length];
        for (int t = 0; t < taps.length; t++) {
            if (Math.abs(taps[t]) < 1e-4f) continue;
            int shift = delaySamples + t * 4;
            for (int i = shift; i < sound.length; i++) echo[i] += sound[i - shift] * taps[t];
        }
        return echo;
    }

    /** Runs the whole microphone signal through the canceller in frames of 20 ms. */
    private static float[] cleaned(EchoCanceller echo, float[] mic) {
        float[] out = new float[mic.length];
        float[] frame = new float[RATE / 50];
        for (int from = 0; from + frame.length <= mic.length; from += frame.length) {
            System.arraycopy(mic, from, frame, 0, frame.length);
            long captured = START + CAPTURE_LAG + (from + frame.length) * SECOND / RATE;
            System.arraycopy(echo.clean(frame, captured), 0, out, from, frame.length);
        }
        return out;
    }

    private static double energy(float[] sound, double fromSecond, double toSecond) {
        double sum = 0;
        for (int i = (int) (fromSecond * RATE); i < (int) (toSecond * RATE); i++) sum += sound[i] * sound[i];
        return sum;
    }

    private static double db(double in, double out) {
        return 10 * Math.log10(in / Math.max(out, 1e-12));
    }

    @Test
    void theEchoLosesAtLeastTwelveDecibelsAndTheUserStays() {
        int samples = 14 * RATE;
        float[] voice = speechLike(1, samples, 0.5);
        float[] user = new float[samples];
        float[] userVoice = speechLike(2, 2 * RATE, 0.35);
        System.arraycopy(userVoice, 0, user, 6 * RATE, userVoice.length); // the user talks into seconds 6 to 8
        float[] echoInRoom = throughRoom(voice, 960); // 60 ms from loudspeaker to microphone
        Random noise = new Random(4);
        float[] mic = new float[samples];
        for (int i = 0; i < samples; i++) mic[i] = echoInRoom[i] + user[i] + (float) (noise.nextGaussian() * 0.001);

        PlayedSound played = new PlayedSound();
        played.begins(RATE, START).add(voice);
        EchoCanceller echo = new EchoCanceller(RATE, played);
        float[] out = cleaned(echo, mic);

        // After a few seconds of learning, the advisor alone is strongly damped (B8's measure, here simulated).
        double damping = db(energy(mic, 9, 12), energy(out, 9, 12));
        assertTrue(damping >= 12, "Dämpfung nur " + damping + " dB");
        assertTrue(echo.attenuationDb() > 6, "gemeldete Dämpfung " + echo.attenuationDb());
        // While both talk, the user's voice stays: the cleaned signal follows it, not the echo (B4).
        double dot = 0, userEnergy = 0, outEnergy = 0;
        for (int i = 6 * RATE; i < 8 * RATE; i++) {
            dot += out[i] * user[i];
            userEnergy += user[i] * user[i];
            outEnergy += out[i] * out[i];
        }
        double correlation = dot / Math.sqrt(userEnergy * outEnergy);
        assertTrue(correlation > 0.85, "Nutzerstimme verändert, Korrelation " + correlation);
        assertTrue(outEnergy > 0.4 * userEnergy && outEnergy < 2.5 * userEnergy,
                "Nutzerstimme verändert, Energie x" + outEnergy / userEnergy);
    }

    @Test
    void anEchoAsLateAsWindowsStartsASentenceIsStillCovered() {
        // PlaySound begins every sentence with its own delay; measured on the user's machine it can sum to
        // several hundred milliseconds before the room is even counted.
        int samples = 12 * RATE;
        float[] voice = speechLike(9, samples, 0.5);
        float[] echoInRoom = throughRoom(voice, 7200); // 450 ms behind the reference
        float[] mic = echoInRoom.clone();

        PlayedSound played = new PlayedSound();
        played.begins(RATE, START).add(voice);
        EchoCanceller echo = new EchoCanceller(RATE, played);
        float[] out = cleaned(echo, mic);

        double damping = db(energy(mic, 8, 11), energy(out, 8, 11));
        assertTrue(damping >= 10, "Dämpfung nur " + damping + " dB");
    }

    @Test
    void aLateEchoIsStillCovered() {
        int samples = 12 * RATE;
        float[] voice = speechLike(5, samples, 0.5);
        float[] echoInRoom = throughRoom(voice, 4000); // 250 ms: a slow device before a far microphone
        float[] mic = echoInRoom.clone();

        PlayedSound played = new PlayedSound();
        played.begins(RATE, START).add(voice);
        EchoCanceller echo = new EchoCanceller(RATE, played);
        float[] out = cleaned(echo, mic);

        double damping = db(energy(mic, 8, 11), energy(out, 8, 11));
        assertTrue(damping >= 10, "Dämpfung nur " + damping + " dB");
    }

    @Test
    void withHeadphonesNothingGetsWorse() {
        // The voice plays, but nothing of it reaches the microphone; the user speaks the whole time.
        int samples = 8 * RATE;
        float[] voice = speechLike(6, samples, 0.5);
        float[] mic = speechLike(7, samples, 0.3);

        PlayedSound played = new PlayedSound();
        played.begins(RATE, START).add(voice);
        EchoCanceller echo = new EchoCanceller(RATE, played);
        float[] out = cleaned(echo, mic);

        double change = energy(out, 0, 8) == 0 ? 0
                : sumOfSquaredDifference(mic, out) / energy(mic, 0, 8);
        assertTrue(change < 1e-3, "Das Signal wurde verändert: " + change);
    }

    private static double sumOfSquaredDifference(float[] mic, float[] out) {
        double sum = 0;
        for (int i = 0; i < mic.length; i++) sum += (out[i] - mic[i]) * (out[i] - mic[i]);
        return sum;
    }

    @Test
    void whileNothingPlaysTheSignalPassesThroughUntouched() {
        float[] mic = speechLike(8, 4 * RATE, 0.3);
        EchoCanceller echo = new EchoCanceller(RATE, new PlayedSound());

        long started = System.nanoTime();
        float[] out = cleaned(echo, mic);
        long tookMillis = (System.nanoTime() - started) / 1_000_000;

        for (int i = 0; i < mic.length; i++) {
            assertEquals(mic[i], out[i], 0f, "Abtastwert " + i);
        }
        assertTrue(tookMillis < 1000, "4 s Stille brauchten " + tookMillis + " ms");
    }

    @Test
    void framesOfAnyLengthComeBackInTheSameLength() {
        // Haru's conversation voice feeds 133-ms frames at 24 kHz; at most one 20-ms block stays buffered (B5).
        int rate = 24000;
        EchoCanceller echo = new EchoCanceller(rate, new PlayedSound());
        float[] signal = speechLike(9, rate * 2, 0.3);
        float[] out = new float[signal.length];
        int frameLength = 3200, at = 0;
        for (int from = 0; from + frameLength <= signal.length; from += frameLength) {
            float[] frame = java.util.Arrays.copyOfRange(signal, from, from + frameLength);
            float[] back = echo.clean(frame, START + (from + frameLength) * SECOND / rate);
            assertEquals(frameLength, back.length);
            System.arraycopy(back, 0, out, at, back.length);
            at += back.length;
        }
        // The stream comes back whole, only pushed back by the 320 samples that filled the first block.
        int primed = 320;
        for (int i = 0; i < primed; i++) assertEquals(0f, out[i]);
        for (int i = primed; i < at; i += 997) {
            assertEquals(signal[i - primed], out[i], 0f, "Abtastwert " + i);
        }
    }

    @Test
    void cleaningABlockStaysFarUnderItsTwentyMilliseconds() {
        int samples = 6 * RATE;
        float[] voice = speechLike(10, samples, 0.5);
        float[] mic = throughRoom(voice, 960);
        PlayedSound played = new PlayedSound();
        played.begins(RATE, START).add(voice);
        EchoCanceller echo = new EchoCanceller(RATE, played);

        long started = System.nanoTime();
        cleaned(echo, mic);
        double perBlockMillis = (System.nanoTime() - started) / 1e6 / (samples / (RATE / 50));

        assertTrue(perBlockMillis < 15, "je Block " + perBlockMillis + " ms");
    }
}
