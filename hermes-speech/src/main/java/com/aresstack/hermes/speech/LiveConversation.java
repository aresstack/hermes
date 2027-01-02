package com.aresstack.hermes.speech;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The way of the sound in a conversation with a {@link ConversationVoice}: frame by frame the user's sound goes to
 * the voice and the voice's sound to the loudspeaker, in the pace the source sets. It keeps what both sides said
 * and measures how the voice kept up: the time it computed for each frame, the frames it had to leave out because
 * it fell behind, the moments the loudspeaker ran dry, and the voice's text with its times.
 */
public final class LiveConversation {
    /** Where the user's sound comes from: a microphone, or a recording for a run without a person. */
    public interface Source extends AutoCloseable {
        /**
         * Fills the frame with the next sound and returns when it has come.
         *
         * @return false when the source has ended
         */
        boolean read(float[] frame) throws IOException, InterruptedException;

        /** Samples that have come and wait to be read; a source that keeps no time of its own says 0. */
        int waiting();

        /** Takes up to that many waiting samples without giving them to the voice. */
        float[] skip(int samples);

        @Override
        void close();
    }

    /** Where the voice's sound goes: a loudspeaker, or nowhere. */
    public interface Sink extends AutoCloseable {
        /** Plays the frame after what was given before; returns at once. */
        void play(float[] frame) throws IOException;

        /** How often the sink had nothing left to play when a frame came. */
        int gaps();

        @Override
        void close();
    }

    /** Hears of every frame as it happens, on the thread that runs the conversation. */
    public interface Listener {
        /**
         * @param seconds since the conversation began
         * @param text    what the voice began to say in this frame, often empty
         * @param millis  how long the voice computed for the frame
         */
        void frame(double seconds, String text, double millis);
    }

    /** A piece of the voice's text and when it began, in seconds since the conversation began. */
    public record Said(double seconds, String text) {
    }

    /**
     * What a conversation left behind.
     *
     * @param frames        frames the voice heard
     * @param dropped       frames of the user's sound the voice did not hear because it had fallen behind
     * @param gaps          how often the loudspeaker ran dry
     * @param millis        the time the voice computed for each frame it heard
     * @param firstSound    seconds from the conversation's begin to the voice's first audible sound, -1 for none
     * @param said          the voice's text as it came
     * @param user          the user's side, every sample that came from the source
     * @param voice         the voice's side, in time with the user's
     * @param rate          samples per second of both sides
     * @param frameMillis   how long one frame lasts
     * @param seconds       how long the conversation lasted
     * @param problem       why the conversation ended, in the user's language; null when it was ended on purpose
     */
    public record Result(int frames, int dropped, int gaps, double[] millis, double firstSound, List<Said> said,
                         float[] user, float[] voice, int rate, double frameMillis, double seconds,
                         String problem) {
        /** The middle of the computing times; 0 without frames. */
        public double median() {
            return percentile(50);
        }

        /** The time that 99 of 100 frames stayed within. */
        public double percentile99() {
            return percentile(99);
        }

        public double slowest() {
            return millis.length == 0 ? 0 : Arrays.stream(millis).max().getAsDouble();
        }

        /** Frames the voice computed longer for than a frame lasts. */
        public int late() {
            int late = 0;
            for (double one : millis) if (one > frameMillis) late++;
            return late;
        }

        private double percentile(int percent) {
            if (millis.length == 0) return 0;
            double[] sorted = millis.clone();
            Arrays.sort(sorted);
            // The smallest value that at least that share of the frames stayed within.
            int index = (int) Math.ceil(percent / 100.0 * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
        }

        /** The voice's whole text. */
        public String text() {
            StringBuilder text = new StringBuilder();
            for (Said one : said) text.append(one.text());
            return text.toString().strip();
        }

        /** The user's side as a WAV file. */
        public byte[] userWav() {
            return Wav.encode(user, rate);
        }

        /**
         * The voice's side as a WAV file, in time with the user's: it begins with the frame the voice gave before
         * it heard anything, so it is one frame longer.
         */
        public byte[] voiceWav() {
            return Wav.encode(voice, rate);
        }
    }

    /** A sound below this level counts as silence when the first audible sound is looked for: -46 dB. */
    private static final double AUDIBLE = 0.005;

    private LiveConversation() {
    }

    /**
     * Runs the conversation until the source ends, {@code ended} says so or the voice fails, and returns what it
     * left behind. Source, sink and conversation stay open; closing them is the caller's.
     *
     * @param ended asked before every frame
     */
    public static Result run(ConversationVoice.Conversation talk, Source source, Sink sink, BooleanSupplier ended,
                             Listener listener) {
        int samples = talk.frameSamples(), rate = talk.rate();
        Sound user = new Sound(), voice = new Sound();
        List<Said> said = new ArrayList<>();
        List<Double> millis = new ArrayList<>();
        int frames = 0, dropped = 0;
        double firstSound = -1;
        String problem = null;
        long begun = System.nanoTime();
        try {
            ConversationVoice.Frame first = talk.first();
            sink.play(first.sound());
            voice.add(first.sound());
            if (!first.text().isEmpty()) said.add(new Said(0, first.text()));
            if (first.audible() && level(first.sound()) > AUDIBLE) firstSound = 0;
            listener.frame(0, first.text(), 0);
            float[] frame = new float[samples];
            while (!ended.getAsBoolean()) {
                // Fallen behind by two frames or more: the voice goes on with the newest sound, so that what it
                // says stays in time with what the user says.
                int late = source.waiting() / samples;
                if (late >= 2) {
                    float[] skipped = source.skip(late * samples);
                    user.add(skipped);
                    voice.add(new float[skipped.length]);
                    dropped += skipped.length / samples;
                }
                if (!source.read(frame)) break;
                long asked = System.nanoTime();
                ConversationVoice.Frame reply = talk.hear(frame);
                long answered = System.nanoTime();
                sink.play(reply.sound());
                user.add(frame);
                voice.add(reply.sound());
                frames++;
                double took = (answered - asked) / 1e6, seconds = (answered - begun) / 1e9;
                millis.add(took);
                if (!reply.text().isEmpty()) said.add(new Said(seconds, reply.text()));
                if (firstSound < 0 && reply.audible() && level(reply.sound()) > AUDIBLE) firstSound = seconds;
                listener.frame(seconds, reply.text(), took);
            }
        } catch (IOException failed) {
            problem = failed.getMessage() == null ? failed.toString() : failed.getMessage();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            problem = "Das Gespräch wurde unterbrochen.";
        } catch (RuntimeException failed) {
            problem = "Fehler im Gespräch: " + failed;
        }
        double[] times = new double[millis.size()];
        for (int i = 0; i < times.length; i++) times[i] = millis.get(i);
        return new Result(frames, dropped, sink.gaps(), times, firstSound, List.copyOf(said), user.all(),
                voice.all(), rate, 1000.0 * samples / rate, (System.nanoTime() - begun) / 1e9, problem);
    }

    private static double level(float[] sound) {
        double energy = 0;
        for (float sample : sound) energy += sample * sample;
        return sound.length == 0 ? 0 : Math.sqrt(energy / sound.length);
    }

    /** Sound that grows. */
    private static final class Sound {
        private float[] samples = new float[1 << 18];
        private int length;

        void add(float[] more) {
            if (length + more.length > samples.length) {
                samples = Arrays.copyOf(samples, Math.max(samples.length * 2, length + more.length));
            }
            System.arraycopy(more, 0, samples, length, more.length);
            length += more.length;
        }

        float[] all() {
            return Arrays.copyOf(samples, length);
        }
    }

    /**
     * A recording as the source: it gives its sound in the pace it was spoken in, so that the voice computes as it
     * does in a real conversation, and it never has sound waiting, so nothing of it is left out.
     */
    public static Source recording(float[] samples, boolean paced, int rate) {
        return new Source() {
            private final long begun = System.nanoTime();
            private int position;

            @Override
            public boolean read(float[] frame) throws InterruptedException {
                if (position + frame.length > samples.length) return false;
                System.arraycopy(samples, position, frame, 0, frame.length);
                position += frame.length;
                if (paced) {
                    long due = begun + (long) (position * 1e9 / rate);
                    long wait = (due - System.nanoTime()) / 1_000_000L;
                    if (wait > 0) Thread.sleep(wait);
                }
                return true;
            }

            @Override
            public int waiting() {
                return 0;
            }

            @Override
            public float[] skip(int count) {
                return new float[0];
            }

            @Override
            public void close() {
            }
        };
    }

    /**
     * A WAV file as the source, see {@link #recording(float[], boolean, int)}: its channels mixed into one and
     * brought to the voice's rate.
     *
     * @throws IOException when the file is no sound Java can read
     */
    public static Source recording(java.nio.file.Path wav, boolean paced, int rate) throws IOException {
        return recording(samples(wav, rate), paced, rate);
    }

    /** The samples of a WAV file, its channels mixed into one, at the given rate. */
    public static float[] samples(java.nio.file.Path wav, int rate) throws IOException {
        try (javax.sound.sampled.AudioInputStream audio = javax.sound.sampled.AudioSystem.getAudioInputStream(wav.toFile())) {
            javax.sound.sampled.AudioFormat format = audio.getFormat();
            if (format.getEncoding() != javax.sound.sampled.AudioFormat.Encoding.PCM_SIGNED
                    || format.getSampleSizeInBits() != 16 || format.isBigEndian()) {
                throw new IOException("Die Aufnahme muss eine WAV-Datei mit 16 Bit sein: " + wav.getFileName());
            }
            byte[] bytes = audio.readAllBytes();
            int channels = format.getChannels();
            float[] mono = new float[bytes.length / 2 / channels];
            for (int i = 0; i < mono.length; i++) {
                float sum = 0;
                for (int c = 0; c < channels; c++) {
                    int at = 2 * (i * channels + c);
                    sum += (short) ((bytes[at] & 0xff) | (bytes[at + 1] << 8)) / 32768f;
                }
                mono[i] = sum / channels;
            }
            if (Math.abs(format.getSampleRate() - rate) < 1f) return mono;
            Resampler resampler = new Resampler(format.getSampleRate(), rate);
            float[] first = resampler.next(mono);
            // What the last samples still need from beyond the end is silence.
            float[] rest = resampler.next(new float[(int) format.getSampleRate() / 10]);
            int length = (int) Math.round(mono.length * (double) rate / format.getSampleRate());
            float[] all = Arrays.copyOf(first, length);
            System.arraycopy(rest, 0, all, first.length, Math.max(0, Math.min(rest.length, length - first.length)));
            return all;
        } catch (javax.sound.sampled.UnsupportedAudioFileException unreadable) {
            throw new IOException("Die Aufnahme ist keine WAV-Datei, die sich lesen lässt: " + wav.getFileName());
        }
    }

    /** A sink that plays nothing, for a run whose sound is only kept. */
    public static Sink silent() {
        return new Sink() {
            @Override
            public void play(float[] frame) {
            }

            @Override
            public int gaps() {
                return 0;
            }

            @Override
            public void close() {
            }

            @Override
            public String toString() {
                return "keine, der Ton wird nur aufgenommen";
            }
        };
    }
}
