package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the microphone's sound goes through before a conversation voice hears it; no microphone is opened. */
class LiveMicrophoneTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void cutsTheSoundIntoPiecesOfTwentyMillisecondsWhateverTheBlocksAre() {
        List<Long> times = new ArrayList<>();
        LiveMicrophone.Pieces pieces = new LiveMicrophone.Pieces(24_000f, 24_000, (piece, nanos) -> {
            times.add(nanos);
            return piece;
        });
        float[] block = new float[700];
        for (int i = 0; i < block.length; i++) block[i] = i;

        List<float[]> first = pieces.next(block, 10 * SECOND);
        List<float[]> second = pieces.next(block, 11 * SECOND);

        assertEquals(1, first.size());
        assertEquals(480, first.get(0).length);
        assertEquals(479f, first.get(0)[479]);
        // The piece ended 220 samples before its block did.
        assertEquals(10 * SECOND - 220 * SECOND / 24_000, times.get(0));
        // 220 samples were left over, 700 came: one more piece, and 440 wait for the next block.
        assertEquals(1, second.size());
        assertEquals(480f, second.get(0)[0]);
        assertEquals(259f, second.get(0)[479]);
        assertEquals(11 * SECOND - 440 * SECOND / 24_000, times.get(1));
    }

    @Test
    void bringsADeviceThatGivesAnotherRateToTheVoicesRate() {
        LiveMicrophone.Pieces pieces = new LiveMicrophone.Pieces(48_000f, 24_000, null);
        float[] block = new float[960]; // 20 ms at 48 kHz
        int samples = 0;
        double energy = 0;
        for (int i = 0; i < 100; i++) {
            for (int n = 0; n < block.length; n++) {
                block[n] = (float) (0.5 * Math.sin(2 * Math.PI * 1000 * (i * 960 + n) / 48_000.0));
            }
            for (float[] piece : pieces.next(block, (i + 1) * SECOND / 50)) {
                assertEquals(480, piece.length);
                if (i >= 10) {
                    samples += piece.length;
                    for (float sample : piece) energy += sample * sample;
                }
            }
        }

        // Two seconds came in; what the resampler still holds back is less than one piece.
        assertTrue(samples >= 89 * 480 && samples <= 90 * 480, samples + " Abtastwerte");
        assertEquals(0.5 / Math.sqrt(2), Math.sqrt(energy / samples), 0.01, "Der Ton behält seine Lautstärke.");
    }

    @Test
    void whatTheCleanerMakesOfAPieceIsWhatTheVoiceHears() {
        LiveMicrophone.Pieces pieces = new LiveMicrophone.Pieces(24_000f, 24_000, (piece, nanos) -> new float[piece.length]);
        float[] block = new float[480];
        java.util.Arrays.fill(block, 0.7f);

        List<float[]> cleaned = pieces.next(block, SECOND);

        assertEquals(1, cleaned.size());
        assertArrayEquals(new float[480], cleaned.get(0));
    }

    @Test
    void theEchoCancellerTakesTheVoicesRateAndLetsTheMicrophoneThroughWhileNothingPlays() {
        EchoCanceller echo = new EchoCanceller(24_000, new PlayedSound());
        LiveMicrophone.Pieces pieces = new LiveMicrophone.Pieces(24_000f, 24_000, echo::clean);
        float[] block = new float[480];
        for (int i = 0; i < block.length; i++) block[i] = (float) (0.3 * Math.sin(2 * Math.PI * 300 * i / 24_000.0));

        List<float[]> cleaned = pieces.next(block, 5 * SECOND);

        assertEquals(1, cleaned.size());
        assertArrayEquals(block, cleaned.get(0), "Ohne eigene Wiedergabe bleibt das Mikrofon, wie es ist.");
    }

    @Test
    void theEchoCancellerTakesOutWhatTheLoudspeakerPlaysAtTheVoicesRate() {
        // The loudspeaker plays a noise, and the microphone hears it 10 ms later at a third of its level.
        PlayedSound played = new PlayedSound();
        EchoCanceller echo = new EchoCanceller(24_000, played);
        LiveMicrophone.Pieces pieces = new LiveMicrophone.Pieces(24_000f, 24_000, echo::clean);
        java.util.Random random = new java.util.Random(7);
        float[] noise = new float[24_000 * 8];
        for (int i = 0; i < noise.length; i++) noise[i] = (float) (random.nextGaussian() * 0.1);
        long began = 100 * SECOND;
        played.begins(24_000, began).add(noise);
        int delay = 240;
        double in = 0, out = 0;
        for (int at = 0; at + 480 <= noise.length; at += 480) {
            float[] block = new float[480];
            for (int i = 0; i < 480; i++) block[i] = at + i >= delay ? noise[at + i - delay] / 3 : 0;
            long ends = began + (at + 480) * SECOND / 24_000;
            for (float[] piece : pieces.next(block, ends)) {
                if (at < 24_000 * 6) continue; // the canceller has had six seconds to learn the way of the echo
                for (int i = 0; i < 480; i++) {
                    in += block[i] * block[i];
                    out += piece[i] * piece[i];
                }
            }
        }

        double attenuation = 10 * Math.log10(in / Math.max(out, 1e-12));
        assertTrue(attenuation > 15, "Dämpfung " + attenuation + " dB");
    }

    @Test
    void offersTheMicrophonesTheMachineHas() {
        // No device is opened for this; a machine without sound has none to offer.
        assertEquals(Ear.microphones(), LiveMicrophone.devices());
    }
}
