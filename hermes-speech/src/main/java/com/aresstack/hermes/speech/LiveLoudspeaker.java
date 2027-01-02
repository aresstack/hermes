package com.aresstack.hermes.speech;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.PointerByReference;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * The loudspeaker as a running sound: it plays frame after frame without a break between them, which a
 * {@link ConversationVoice} needs and the playing of finished sentences ({@link Loudspeaker}) cannot give.
 *
 * <p>Under Windows it plays through Windows' own wave output on the default device, or on the one named by
 * {@link Loudspeaker#DEVICE_PROPERTY}, and not through Java Sound, which was silent on a Sound Blaster AE-7 in
 * its loudspeaker mode (24.12.2026). Elsewhere it plays through Java Sound.</p>
 *
 * <p>A frame that comes a little late must still find sound playing, so a short silence goes ahead of the first
 * frame and of every frame that finds the device run dry; such a moment counts as a gap. The first frame of a
 * conversation is there before anything was computed, the second only after the voice has computed it: what that
 * took from the silence is filled up once, so that the cushion is whole whatever the computing takes.</p>
 *
 * <p>What it plays is reported to {@link PlayedSound}, so that the echo cancellation can take it out of the
 * microphone.</p>
 */
public final class LiveLoudspeaker implements LiveConversation.Sink {
    /** The silence that goes ahead: what a frame may come late without a gap, and what the voice is heard later. */
    static final int CUSHION_MILLIS = 120;
    /** Less than this missing from the cushion is not worth a break in the sound. */
    private static final int SPARED_MILLIS = 10;

    /** The device itself; tests put one of their own here. */
    interface Line {
        /** Queues 16-bit little-endian samples behind what is queued. */
        void write(byte[] pcm) throws IOException;

        /** True when everything that was queued has been played. */
        boolean dry();

        String describe();

        void close();
    }

    private final Line line;
    private final int rate;
    private final PlayedSound played;
    private final LongSupplier clock;
    private PlayedSound.Clip clip;
    private boolean begun;
    private int gaps;
    private boolean closed;
    /** Since the device last began: when that was, the samples given to it, and the frames among them. */
    private long started;
    private long given;
    private int frames;

    /**
     * The names of the output devices the user can choose from, as {@link #open(String, int)} takes them; empty
     * where the system's own device is the only one this class plays on.
     */
    public static List<String> devices() {
        List<String> names = new ArrayList<>();
        if (!windows()) return names;
        try {
            List<String> known = new ArrayList<>();
            DataLine.Info line = new DataLine.Info(SourceDataLine.class, new AudioFormat(48000, 16, 2, true, false));
            for (Mixer.Info mixer : AudioSystem.getMixerInfo()) {
                try {
                    if (AudioSystem.getMixer(mixer).isLineSupported(line)) known.add(mixer.getName());
                } catch (RuntimeException unusable) {
                    // A device that cannot even be asked lends no name.
                }
            }
            for (String name : Loudspeaker.devices()) {
                if (!name.isBlank()) names.add(whole(name, known));
            }
        } catch (LinkageError | RuntimeException unavailable) {
            // Then there is nothing to choose from, and the system's own device plays.
        }
        return names;
    }

    /**
     * Windows' wave output cuts a device's name to 31 letters; Java Sound knows the same device by its whole
     * name, which is the one the user knows.
     *
     * @param known the whole names of the output devices
     * @return the whole name when exactly one device begins with the cut one, else the name as it is
     */
    static String whole(String name, List<String> known) {
        if (name.length() < 31) return name;
        String found = null;
        for (String candidate : known) {
            if (!candidate.toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT))) continue;
            if (found != null && !found.equals(candidate)) return name;
            found = candidate;
        }
        return found == null ? name : found;
    }

    /**
     * Opens the output device for sound at that rate: the one named by {@link Loudspeaker#DEVICE_PROPERTY}, or
     * the system's own.
     *
     * @throws IOException when the device cannot be opened; the message says why, in the user's language
     */
    public static LiveLoudspeaker open(int rate) throws IOException {
        return open(null, rate);
    }

    /**
     * Opens an output device for sound at that rate.
     *
     * @param wanted a name from {@link #devices()}; null for the device {@link #open(int)} takes
     * @throws IOException when the device is not there or cannot be opened; the message says why, in the user's
     *                     language. No other device is taken in its place.
     */
    public static LiveLoudspeaker open(String wanted, int rate) throws IOException {
        return new LiveLoudspeaker(windows() ? new WaveOut(rate, wanted) : new JavaSound(rate), rate,
                PlayedSound.LOUDSPEAKERS);
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    LiveLoudspeaker(Line line, int rate, PlayedSound played) {
        this(line, rate, played, System::nanoTime);
    }

    /** @param clock the time in nanoseconds; tests put one of their own here */
    LiveLoudspeaker(Line line, int rate, PlayedSound played, LongSupplier clock) {
        this.line = line;
        this.rate = rate;
        this.played = played;
        this.clock = clock;
    }

    /** Which device plays, for the user. */
    public String describe() {
        return line.describe();
    }

    @Override
    public String toString() {
        return describe();
    }

    @Override
    public synchronized void play(float[] frame) throws IOException {
        if (closed) return;
        long now = clock.getAsLong();
        int cushion = rate * CUSHION_MILLIS / 1000;
        if (line.dry()) {
            if (begun) gaps++;
            // The device begins anew, so what follows has a clock of its own for whoever subtracts it.
            if (clip != null) clip.ends(now);
            clip = played.begins(rate, now);
            started = now;
            given = 0;
            frames = 0;
            silence(cushion);
        } else if (frames == 1) {
            // What is still waiting in the device shows how long the voice took for this frame.
            long waiting = given - (now - started) * rate / 1_000_000_000L;
            if (waiting < cushion - rate * SPARED_MILLIS / 1000) silence((int) (cushion - Math.max(0, waiting)));
        }
        begun = true;
        ByteBuffer pcm = ByteBuffer.allocate(frame.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float sample : frame) {
            pcm.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample * 32767f))));
        }
        line.write(pcm.array());
        clip.add(frame);
        given += frame.length;
        frames++;
    }

    /** Gives the device silence and tells whoever subtracts the played sound. */
    private void silence(int samples) throws IOException {
        line.write(new byte[samples * 2]);
        clip.add(new float[samples]);
        given += samples;
    }

    @Override
    public synchronized int gaps() {
        return gaps;
    }

    /** Falls silent at once and gives the device back. */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        line.close();
        // What was still waiting in the device is cut off and was never heard.
        long now = clock.getAsLong();
        if (clip != null) clip.ends(now);
        played.silenced(now);
    }

    /** Windows' wave output: every write is one buffer in the device's queue. */
    private static final class WaveOut implements Line {
        private static final int WAVE_MAPPER = -1;
        private static final int WHDR_DONE = 0x1;
        private static final int POINTER = Native.POINTER_SIZE;
        private static final int HEADER_LENGTH = POINTER;
        private static final int HEADER_FLAGS = 2 * POINTER + 8;
        private static final int HEADER_SIZE = 4 * POINTER + 16;
        /** More buffers than this waiting means that nothing is being played any more. */
        private static final int MOST_BUFFERS = 256;

        /** A buffer Windows holds until it has played it. */
        private static final class Buffer {
            final Memory header = new Memory(HEADER_SIZE);
            Memory data;
            boolean queued;
        }

        private final Loudspeaker.WinMM winmm;
        private final Pointer handle;
        private final String name;
        private final List<Buffer> buffers = new ArrayList<>();

        WaveOut(int rate, String wanted) throws IOException {
            try {
                winmm = Native.load("winmm", Loudspeaker.WinMM.class);
                String chosen = (wanted != null ? wanted : System.getProperty(Loudspeaker.DEVICE_PROPERTY, "")).strip();
                List<String> names = Loudspeaker.devices();
                int index = chosen.isEmpty() ? -1 : Loudspeaker.indexOf(names, chosen);
                if (!chosen.isEmpty() && index < 0) {
                    throw new IOException("Das Ausgabegerät „" + chosen + "“ gibt es gerade nicht. Vorhanden: "
                            + String.join("; ", devices()));
                }
                name = index < 0 ? "Standardgerät von Windows" : chosen;
                Memory format = new Memory(18);
                format.setShort(0, (short) 1);            // PCM
                format.setShort(2, (short) 1);            // one channel
                format.setInt(4, rate);
                format.setInt(8, rate * 2);               // bytes per second
                format.setShort(12, (short) 2);           // bytes per sample
                format.setShort(14, (short) 16);          // bits per sample
                format.setShort(16, (short) 0);
                PointerByReference opened = new PointerByReference();
                int result = winmm.waveOutOpen(opened, index < 0 ? WAVE_MAPPER : index, format, null, null, 0);
                if (result != 0) {
                    throw new IOException("Das Ausgabegerät nahm den Ton nicht an (waveOutOpen " + result + ").");
                }
                handle = opened.getValue();
            } catch (LinkageError unavailable) {
                throw new IOException("Die Tonausgabe von Windows ließ sich nicht ansprechen: " + unavailable);
            }
        }

        @Override
        public void write(byte[] pcm) throws IOException {
            Buffer buffer = free();
            if (buffer.data == null || buffer.data.size() < pcm.length) buffer.data = new Memory(Math.max(pcm.length, 8192));
            buffer.data.write(0, pcm, 0, pcm.length);
            buffer.header.clear();
            buffer.header.setPointer(0, buffer.data);
            buffer.header.setInt(HEADER_LENGTH, pcm.length);
            int result = winmm.waveOutPrepareHeader(handle, buffer.header, HEADER_SIZE);
            if (result == 0) result = winmm.waveOutWrite(handle, buffer.header, HEADER_SIZE);
            if (result != 0) throw new IOException("Das Ausgabegerät nahm den Ton nicht an (Fehler " + result + ").");
            buffer.queued = true;
        }

        /** A buffer Windows has played, or a new one. */
        private Buffer free() throws IOException {
            for (Buffer buffer : buffers) {
                if (!buffer.queued) return buffer;
                if ((buffer.header.getInt(HEADER_FLAGS) & WHDR_DONE) != 0) {
                    winmm.waveOutUnprepareHeader(handle, buffer.header, HEADER_SIZE);
                    buffer.queued = false;
                    return buffer;
                }
            }
            if (buffers.size() >= MOST_BUFFERS) throw new IOException("Das Ausgabegerät spielt nichts mehr ab.");
            Buffer buffer = new Buffer();
            buffers.add(buffer);
            return buffer;
        }

        @Override
        public boolean dry() {
            for (Buffer buffer : buffers) {
                if (buffer.queued && (buffer.header.getInt(HEADER_FLAGS) & WHDR_DONE) == 0) return false;
            }
            return true;
        }

        @Override
        public String describe() {
            return name + " (Windows-Tonausgabe)";
        }

        @Override
        public void close() {
            winmm.waveOutReset(handle);
            for (Buffer buffer : buffers) {
                if (buffer.queued) winmm.waveOutUnprepareHeader(handle, buffer.header, HEADER_SIZE);
            }
            winmm.waveOutClose(handle);
        }
    }

    /** Java Sound, where there is no Windows. */
    private static final class JavaSound implements Line {
        private final SourceDataLine line;

        JavaSound(int rate) throws IOException {
            AudioFormat format = new AudioFormat(rate, 16, 1, true, false);
            try {
                line = AudioSystem.getSourceDataLine(format);
                line.open(format, rate * 2);
                line.start();
            } catch (LineUnavailableException | IllegalArgumentException unavailable) {
                throw new IOException("Kein Ausgabegerät nahm den Ton an: " + unavailable.getMessage());
            }
        }

        @Override
        public void write(byte[] pcm) {
            line.write(pcm, 0, pcm.length);
        }

        @Override
        public boolean dry() {
            return line.available() >= line.getBufferSize();
        }

        @Override
        public String describe() {
            return "Standardgerät (Java Sound)";
        }

        @Override
        public void close() {
            line.stop();
            line.flush();
            line.close();
        }
    }
}
