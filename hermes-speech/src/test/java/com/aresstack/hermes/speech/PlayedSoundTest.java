package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayedSoundTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void whatWasPlayedIsReadBackAtItsTime() {
        PlayedSound played = new PlayedSound();
        float[] sound = new float[16000];
        for (int i = 0; i < sound.length; i++) sound[i] = i / 16000f;
        played.begins(16000, 10 * SECOND).add(sound);

        float[] out = new float[320];
        played.read(10 * SECOND + SECOND / 2, out, 16000);

        assertEquals(0.5f, out[0], 1e-3);
        assertEquals(0.5f + 100 / 16000f, out[100], 1e-3);
    }

    @Test
    void beforeAndAfterTheClipThereIsSilence() {
        PlayedSound played = new PlayedSound();
        played.begins(16000, 10 * SECOND).add(new float[]{1f, 1f, 1f});

        float[] before = new float[320], far = new float[320];
        played.read(9 * SECOND, before, 16000);
        played.read(12 * SECOND, far, 16000);

        for (float sample : before) assertEquals(0f, sample);
        for (float sample : far) assertEquals(0f, sample);
        assertTrue(played.playedSince(9 * SECOND));
        assertFalse(played.playedSince(11 * SECOND));
    }

    @Test
    void aClipAtAnotherRateIsResampled() {
        PlayedSound played = new PlayedSound();
        float[] sound = new float[32000]; // one second at 32 kHz, a ramp
        for (int i = 0; i < sound.length; i++) sound[i] = i / 32000f;
        played.begins(32000, 0).add(sound);

        float[] out = new float[16000];
        played.read(0, out, 16000);

        assertEquals(0.25f, out[4000], 1e-3);
        assertEquals(0.75f, out[12000], 1e-3);
    }

    @Test
    void overlappingClipsAddUp() {
        PlayedSound played = new PlayedSound();
        float[] one = new float[1600];
        java.util.Arrays.fill(one, 0.25f);
        played.begins(16000, 0).add(one);
        played.begins(16000, 0).add(one);

        float[] out = new float[320];
        played.read(SECOND / 32, out, 16000);

        assertEquals(0.5f, out[0], 1e-4);
    }

    @Test
    void silencedCutsEverythingAfterTheMoment() {
        PlayedSound played = new PlayedSound();
        float[] sound = new float[16000];
        java.util.Arrays.fill(sound, 0.5f);
        played.begins(16000, 0).add(sound);

        played.silenced(SECOND / 2);

        float[] out = new float[320];
        played.read(SECOND / 2 + SECOND / 100, out, 16000);
        for (float sample : out) assertEquals(0f, sample);
        played.read(SECOND / 4, out, 16000);
        assertEquals(0.5f, out[0], 1e-4);
    }

    @Test
    void aStreamThatRunsForMinutesForgetsItsOldestSound() {
        PlayedSound played = new PlayedSound();
        PlayedSound.Clip clip = played.begins(16000, 0);
        float[] chunk = new float[16000];
        for (int second = 0; second < 60; second++) {
            java.util.Arrays.fill(chunk, second / 100f);
            clip.add(chunk);
        }

        float[] out = new float[320];
        played.read(59 * SECOND + SECOND / 2, out, 16000);

        assertEquals(0.59f, out[0], 1e-3); // the newest sound is still there, placed right
    }
}
