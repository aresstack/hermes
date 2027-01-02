package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveLoudspeakerTest {
    private static final int RATE = 24_000, FRAME = 3_200;
    private static final int CUSHION = RATE * LiveLoudspeaker.CUSHION_MILLIS / 1000;
    private static final long MILLI = 1_000_000L;

    /** A device that keeps what it was given and is dry when the test says so. */
    private static final class Device implements LiveLoudspeaker.Line {
        final List<Integer> writes = new ArrayList<>();
        boolean dry = true;
        boolean closed;

        @Override
        public void write(byte[] pcm) {
            writes.add(pcm.length / 2);
            dry = false;
        }

        @Override
        public boolean dry() {
            return dry;
        }

        @Override
        public String describe() {
            return "Testgerät";
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private final Device device = new Device();
    private final PlayedSound played = new PlayedSound();
    private long now = 50_000 * MILLI;
    private final LiveLoudspeaker loudspeaker = new LiveLoudspeaker(device, RATE, played, () -> now);

    private static float[] frame(float value) {
        float[] frame = new float[FRAME];
        Arrays.fill(frame, value);
        return frame;
    }

    @Test
    void silenceGoesAheadOfTheFirstFrame() throws Exception {
        loudspeaker.play(frame(0.5f));

        assertEquals(List.of(CUSHION, FRAME), device.writes);
        assertEquals(0, loudspeaker.gaps());
    }

    @Test
    void theCushionIsFilledUpOnceTheFirstComputedFrameShowsWhatComputingTakes() throws Exception {
        loudspeaker.play(frame(0f));
        // The second frame had to be heard (133 ms) and computed (71 ms) first.
        now += 204 * MILLI;
        loudspeaker.play(frame(0.5f));
        // From here on a frame comes every 133 ms and finds the whole cushion waiting.
        now += 133 * MILLI;
        loudspeaker.play(frame(0.5f));

        int taken = RATE * 204 / 1000 - FRAME; // what the computing took from the cushion
        assertEquals(List.of(CUSHION, FRAME, taken, FRAME, FRAME), device.writes);
        assertEquals(0, loudspeaker.gaps());
    }

    @Test
    void aVoiceThatComputesInNoTimeKeepsTheCushionAsItIs() throws Exception {
        loudspeaker.play(frame(0f));
        now += 133 * MILLI + 5 * MILLI;
        loudspeaker.play(frame(0.5f));

        assertEquals(List.of(CUSHION, FRAME, FRAME), device.writes);
    }

    @Test
    void aFrameThatFindsTheDeviceDryIsAGapAndGetsSilenceAheadAgain() throws Exception {
        loudspeaker.play(frame(0.5f));
        now += 133 * MILLI;
        loudspeaker.play(frame(0.5f));
        device.dry = true;
        now += 600 * MILLI;
        loudspeaker.play(frame(0.5f));

        assertEquals(1, loudspeaker.gaps());
        assertEquals(List.of(CUSHION, FRAME, FRAME, CUSHION, FRAME), device.writes);
    }

    @Test
    void whatItPlaysCanBeTakenOutOfTheMicrophone() throws Exception {
        long began = now;
        loudspeaker.play(frame(0.5f));

        float[] cushion = new float[CUSHION], sound = new float[FRAME];
        played.read(began, cushion, RATE);
        played.read(began + LiveLoudspeaker.CUSHION_MILLIS * MILLI, sound, RATE);

        for (float sample : cushion) assertEquals(0f, sample, 1e-6);
        assertEquals(0.5f, sound[FRAME / 2], 1e-3);
        assertTrue(played.playedSince(began));
    }

    @Test
    void closedItGivesTheDeviceBackAndPlaysNothingMore() throws Exception {
        loudspeaker.play(frame(0.5f));
        now += 20 * MILLI;
        loudspeaker.close();
        loudspeaker.play(frame(0.5f));

        assertTrue(device.closed);
        assertEquals(List.of(CUSHION, FRAME), device.writes);
        // What was still waiting was cut off, so nothing of it is left to take out of the microphone.
        assertFalse(played.playedSince(now + MILLI));
    }

    @Test
    void aDeviceNameThatWindowsCutIsGivenWhole() {
        List<String> known = List.of("Primärer Soundtreiber", "Lautsprecher (Sound Blaster AE-7)",
                "Lautsprecher (Steam Streaming Speakers)", "Lautsprecher (Steam Streaming Microphone)");

        assertEquals("Lautsprecher (Sound Blaster AE-7)",
                LiveLoudspeaker.whole("Lautsprecher (Sound Blaster AE-", known));
        assertEquals("Lautsprecher (Steam Streaming Speakers)",
                LiveLoudspeaker.whole("Lautsprecher (Steam Streaming S", known));
        // A short name is whole already, and a cut one that nothing or more than one device begins with stays.
        assertEquals("Kopfhörer", LiveLoudspeaker.whole("Kopfhörer", known));
        assertEquals("LS49AG95 (NVIDIA High Definitio", LiveLoudspeaker.whole("LS49AG95 (NVIDIA High Definitio", known));
        assertEquals("Lautsprecher (Steam Streaming S", LiveLoudspeaker.whole("Lautsprecher (Steam Streaming S",
                List.of("Lautsprecher (Steam Streaming Speakers)", "Lautsprecher (Steam Streaming Sound)")));
        // The whole name finds its device again among the cut ones.
        assertEquals(1, Loudspeaker.indexOf(List.of("Lautsprecher (Steam Streaming S", "Lautsprecher (Sound Blaster AE-"),
                "Lautsprecher (Sound Blaster AE-7)"));
    }

    @Test
    void namesItsDevice() {
        assertEquals("Testgerät", loudspeaker.describe());
        assertEquals("Testgerät", loudspeaker.toString());
    }
}
