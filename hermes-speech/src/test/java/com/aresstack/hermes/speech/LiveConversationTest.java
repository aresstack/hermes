package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveConversationTest {
    private static final int RATE = 24_000, FRAME = 3_200;

    /** A voice that is silent first and then answers every frame with the same level and, when told, a word. */
    private static final class Voice implements ConversationVoice.Conversation {
        final List<float[]> heard = new ArrayList<>();
        /** The frame from which on the voice sounds, and the frame at which it fails; -1 for never. */
        int soundsFrom = 0, failsAt = -1;
        boolean muted;

        @Override
        public int rate() {
            return RATE;
        }

        @Override
        public int frameSamples() {
            return FRAME;
        }

        @Override
        public String device() {
            return "Test";
        }

        @Override
        public ConversationVoice.Frame first() {
            return new ConversationVoice.Frame(new float[FRAME], "", true);
        }

        @Override
        public ConversationVoice.Frame hear(float[] microphone) throws IOException {
            if (heard.size() == failsAt) throw new IOException("Haru antwortet seit 30 Sekunden nicht mehr.");
            heard.add(microphone.clone());
            float[] sound = new float[FRAME];
            if (heard.size() > soundsFrom) Arrays.fill(sound, 0.25f);
            return new ConversationVoice.Frame(sound, heard.size() == 2 ? "Hallo." : "", true);
        }

        @Override
        public void mute(boolean muted) {
            this.muted = muted;
        }

        @Override
        public boolean muted() {
            return muted;
        }

        @Override
        public void close() {
        }
    }

    /** A loudspeaker that keeps what it was given. */
    private static final class Kept implements LiveConversation.Sink {
        final List<float[]> played = new ArrayList<>();

        @Override
        public void play(float[] frame) {
            played.add(frame);
        }

        @Override
        public int gaps() {
            return 3;
        }

        @Override
        public void close() {
        }
    }

    /** Frames whose samples all carry the frame's number, so that each can be told from the others. */
    private static float[] numbered(int frames) {
        float[] samples = new float[frames * FRAME];
        for (int i = 0; i < samples.length; i++) samples[i] = (i / FRAME + 1) / 100f;
        return samples;
    }

    private static final LiveConversation.Listener NOBODY = (seconds, text, millis) -> {
    };

    @Test
    void everyFrameGoesToTheVoiceAndItsAnswerToTheLoudspeaker() {
        Voice voice = new Voice();
        Kept kept = new Kept();

        LiveConversation.Result result = LiveConversation.run(voice,
                LiveConversation.recording(numbered(5), false, RATE), kept, () -> false, NOBODY);

        assertNull(result.problem());
        assertEquals(5, result.frames());
        assertEquals(0, result.dropped());
        assertEquals(3, result.gaps());
        assertEquals(5, voice.heard.size());
        assertEquals(0.03f, voice.heard.get(2)[0], 1e-6);
        assertEquals(6, kept.played.size(), "der erste Takt der Stimme und fünf Antworten");
        assertEquals(5 * FRAME, result.user().length);
        assertEquals(6 * FRAME, result.voice().length);
        assertEquals(0f, result.voice()[FRAME - 1]);
        assertEquals(0.25f, result.voice()[FRAME], 1e-6);
        assertEquals(5, result.millis().length);
        assertEquals(1000.0 * FRAME / RATE, result.frameMillis(), 1e-9);
        assertEquals(RATE, result.rate());
    }

    @Test
    void keepsTheVoicesTextWithItsTimesAndTheMomentItFirstSounded() {
        Voice voice = new Voice();
        voice.soundsFrom = 2;
        List<String> told = new ArrayList<>();

        LiveConversation.Result result = LiveConversation.run(voice,
                LiveConversation.recording(numbered(4), true, RATE), new Kept(), () -> false,
                (seconds, text, millis) -> told.add(text));

        assertEquals(1, result.said().size());
        assertEquals("Hallo.", result.said().get(0).text());
        assertEquals("Hallo.", result.text());
        // The recording is given in its own pace: the second answer is there after two frames at the earliest,
        // the third, which is the first to sound, after three. How much later is the machine's business.
        double text = result.said().get(0).seconds(), sound = result.firstSound();
        assertTrue(text >= 0.25 && text < 5, "Text nach " + text + " s");
        assertTrue(sound >= 0.39 && sound < 5 && sound > text, "Ton nach " + sound + " s, Text nach " + text + " s");
        assertEquals(List.of("", "", "Hallo.", "", ""), told);
    }

    @Test
    void aVoiceThatNeverSoundsHasNoFirstSound() {
        Voice voice = new Voice();
        voice.soundsFrom = 99;

        LiveConversation.Result result = LiveConversation.run(voice,
                LiveConversation.recording(numbered(3), false, RATE), new Kept(), () -> false, NOBODY);

        assertEquals(-1, result.firstSound());
    }

    @Test
    void whatTheVoiceFellBehindWithIsLeftOutAndCounted() {
        Voice voice = new Voice();
        float[] samples = numbered(6);
        // A microphone that had two whole frames waiting when the second frame was asked for.
        LiveConversation.Source behind = new LiveConversation.Source() {
            private int position;
            private boolean told;

            @Override
            public boolean read(float[] frame) {
                if (position + frame.length > samples.length) return false;
                System.arraycopy(samples, position, frame, 0, frame.length);
                position += frame.length;
                return true;
            }

            @Override
            public int waiting() {
                if (position != FRAME || told) return FRAME / 2;
                told = true;
                return 2 * FRAME + 100;
            }

            @Override
            public float[] skip(int count) {
                float[] skipped = Arrays.copyOfRange(samples, position, position + count);
                position += count;
                return skipped;
            }

            @Override
            public void close() {
            }
        };

        LiveConversation.Result result = LiveConversation.run(voice, behind, new Kept(), () -> false, NOBODY);

        assertEquals(2, result.dropped());
        assertEquals(4, result.frames());
        // The voice heard frames 1, 4, 5 and 6; the user's side keeps all six.
        assertEquals(0.01f, voice.heard.get(0)[0], 1e-6);
        assertEquals(0.04f, voice.heard.get(1)[0], 1e-6);
        assertEquals(6 * FRAME, result.user().length);
        assertEquals(0.02f, result.user()[FRAME], 1e-6);
        // The voice's side stays in time: silence where nothing was computed.
        assertEquals(7 * FRAME, result.voice().length);
        assertEquals(0f, result.voice()[2 * FRAME + 10]);
        assertEquals(0f, result.voice()[3 * FRAME + 10]);
        assertEquals(0.25f, result.voice()[4 * FRAME + 10], 1e-6);
    }

    @Test
    void endsWhenAsked() {
        Voice voice = new Voice();

        LiveConversation.Result result = LiveConversation.run(voice,
                LiveConversation.recording(numbered(50), false, RATE), new Kept(), () -> voice.heard.size() >= 3,
                NOBODY);

        assertEquals(3, result.frames());
        assertNull(result.problem());
    }

    @Test
    void aVoiceThatFailsEndsTheConversationWithItsReason() {
        Voice voice = new Voice();
        voice.failsAt = 2;

        LiveConversation.Result result = LiveConversation.run(voice,
                LiveConversation.recording(numbered(5), false, RATE), new Kept(), () -> false, NOBODY);

        assertEquals("Haru antwortet seit 30 Sekunden nicht mehr.", result.problem());
        assertEquals(2, result.frames());
        assertEquals(2 * FRAME, result.user().length, "Was bis dahin gesagt war, bleibt erhalten.");
    }

    @Test
    void measuresHowTheVoiceKeptUp() {
        double[] millis = new double[200];
        Arrays.fill(millis, 70);
        millis[7] = 90;
        millis[8] = 140;
        millis[9] = 410;
        LiveConversation.Result result = new LiveConversation.Result(200, 0, 0, millis, -1, List.of(), new float[0],
                new float[0], RATE, 133.3, 26.7, null);

        assertEquals(70, result.median());
        assertEquals(90, result.percentile99(), "198 von 200 Takten, also 99 von 100, blieben darin");
        assertEquals(410, result.slowest());
        assertEquals(2, result.late());
    }

    @Test
    void aConversationWithoutFramesHasNoTimes() {
        LiveConversation.Result result = new LiveConversation.Result(0, 0, 0, new double[0], -1, List.of(),
                new float[0], new float[0], RATE, 133.3, 0, "Das Mikrofon ließ sich nicht öffnen.");

        assertEquals(0, result.median());
        assertEquals(0, result.percentile99());
        assertEquals(0, result.slowest());
        assertEquals(0, result.late());
        assertEquals("", result.text());
    }

    @Test
    void bothSidesAreWrittenAsWavFiles() {
        Voice voice = new Voice();

        LiveConversation.Result result = LiveConversation.run(voice,
                LiveConversation.recording(numbered(2), false, RATE), new Kept(), () -> false, NOBODY);
        byte[] user = result.userWav(), own = result.voiceWav();

        assertEquals("RIFF", new String(user, 0, 4));
        assertEquals(44 + 2 * FRAME * 2, user.length);
        assertEquals(44 + 3 * FRAME * 2, own.length);
        assertEquals(RATE, (user[24] & 0xff) | (user[25] & 0xff) << 8 | (user[26] & 0xff) << 16);
    }

    @Test
    void aRecordingIsBroughtToTheVoicesRate(@TempDir Path folder) throws Exception {
        float[] second = new float[16_000];
        for (int i = 0; i < second.length; i++) second[i] = (float) (0.5 * Math.sin(2 * Math.PI * 440 * i / 16_000.0));
        Path wav = folder.resolve("aufnahme.wav");
        Files.write(wav, Wav.encode(second, 16_000));

        float[] samples = LiveConversation.samples(wav, RATE);

        assertEquals(RATE, samples.length);
        double energy = 0;
        for (int i = 2_000; i < 22_000; i++) energy += samples[i] * samples[i];
        assertEquals(0.5 / Math.sqrt(2), Math.sqrt(energy / 20_000), 0.02, "Die Lautstärke des Tons bleibt.");
    }

    @Test
    void aRecordingAtTheVoicesRateIsTakenAsItIs(@TempDir Path folder) throws Exception {
        float[] sound = new float[4_800];
        for (int i = 0; i < sound.length; i++) sound[i] = i / 9_600f;
        Path wav = folder.resolve("aufnahme.wav");
        Files.write(wav, Wav.encode(sound, RATE));

        float[] samples = LiveConversation.samples(wav, RATE);

        assertEquals(sound.length, samples.length);
        assertEquals(sound[2_400], samples[2_400], 1e-4);
    }

    @Test
    void aFileThatIsNoRecordingIsRefusedInClearWords(@TempDir Path folder) throws Exception {
        Path text = folder.resolve("notiz.wav");
        Files.writeString(text, "kein Ton");

        IOException refused = assertThrows(IOException.class, () -> LiveConversation.samples(text, RATE));

        assertEquals("Die Aufnahme ist keine WAV-Datei, die sich lesen lässt: notiz.wav", refused.getMessage());
    }

    @Test
    void aSinkThatPlaysNothingSaysSo() {
        assertEquals("keine, der Ton wird nur aufgenommen", LiveConversation.silent().toString());
        assertEquals(0, LiveConversation.silent().gaps());
    }
}
