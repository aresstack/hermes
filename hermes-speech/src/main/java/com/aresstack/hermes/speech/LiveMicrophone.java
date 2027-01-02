package com.aresstack.hermes.speech;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.TargetDataLine;
import java.io.IOException;
import java.util.ArrayDeque;

/**
 * The microphone as a running sound for a {@link ConversationVoice}: open from {@link #open} until {@link #close},
 * and not a moment longer. It gives the sound at the rate the voice takes, whatever the device itself gives, and
 * with the loudspeakers' own sound taken out ({@link EchoCanceller}), as everything that listens gets it.
 */
public final class LiveMicrophone implements LiveConversation.Source {
    /** The voice's own rate is asked for first; the others are brought to it. */
    private static final float[] OTHER_RATES = {48000f, 44100f, 16000f};
    /** Sound kept for a reader that has fallen behind; older sound is dropped so the memory stays small. */
    private static final int KEPT_SECONDS = 10;

    /** Takes each piece of 20 ms, with the moment its last sample was captured, and returns as many samples. */
    interface Cleaner {
        float[] clean(float[] piece, long nanos);
    }

    private final TargetDataLine line;
    private final String name;
    private final float deviceRate;
    private final int rate;
    private final Cleaner cleaner;
    private final ArrayDeque<float[]> blocks = new ArrayDeque<>();
    private int offset;
    private int available;
    private volatile boolean closed;
    private volatile String problem;

    /** The names of the microphones the user can choose from, as {@link #open} takes them. */
    public static java.util.List<String> devices() {
        return Ear.microphones();
    }

    /**
     * Opens the microphone and begins to take its sound.
     *
     * @param wanted part of the microphone's name; null for the system's default
     * @param rate   the samples per second the voice takes
     * @throws LineUnavailableException when there is no such microphone or it cannot be opened
     */
    public static LiveMicrophone open(String wanted, int rate) throws LineUnavailableException {
        // What the library itself plays is taken out of what the microphone hears.
        EchoCanceller echo = new EchoCanceller(rate, PlayedSound.LOUDSPEAKERS);
        Cleaner cleaner = echo::clean;
        Mixer.Info device = Ear.device(wanted);
        float[] rates = new float[OTHER_RATES.length + 1];
        rates[0] = rate;
        System.arraycopy(OTHER_RATES, 0, rates, 1, OTHER_RATES.length);
        LineUnavailableException last = null;
        for (float deviceRate : rates) {
            AudioFormat format = new AudioFormat(deviceRate, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, format);
            try {
                if (device == null ? !AudioSystem.isLineSupported(info)
                        : !AudioSystem.getMixer(device).isLineSupported(info)) {
                    continue;
                }
                TargetDataLine line = (TargetDataLine) (device == null ? AudioSystem.getLine(info)
                        : AudioSystem.getMixer(device).getLine(info));
                // A small buffer in the device keeps what the user says close to the moment it is said.
                line.open(format, Math.round(deviceRate / 5) * 2);
                line.start();
                return new LiveMicrophone(line, device == null ? "Standardgerät" : device.getName(), deviceRate,
                        rate, cleaner);
            } catch (LineUnavailableException | IllegalArgumentException | SecurityException unavailable) {
                last = unavailable instanceof LineUnavailableException known ? known
                        : new LineUnavailableException(unavailable.getMessage());
            }
        }
        throw last != null ? last : new LineUnavailableException("Kein Mikrofon gefunden.");
    }

    private LiveMicrophone(TargetDataLine line, String name, float deviceRate, int rate, Cleaner cleaner) {
        this.line = line;
        this.name = name;
        this.deviceRate = deviceRate;
        this.rate = rate;
        this.cleaner = cleaner;
        Thread reader = new Thread(this::capture, "hermes-live-microphone");
        reader.setDaemon(true);
        reader.start();
    }

    /** Which microphone this is and what it gives, for the user. */
    public String describe() {
        return name + ", " + Math.round(deviceRate) + " Hz";
    }

    @Override
    public String toString() {
        return describe();
    }

    private void capture() {
        int deviceSamples = Math.round(deviceRate / 50); // 20 ms
        byte[] raw = new byte[deviceSamples * 2];
        Pieces pieces = new Pieces(deviceRate, rate, cleaner);
        try {
            while (!closed) {
                int read = 0;
                while (read < raw.length && !closed) {
                    int got = line.read(raw, read, raw.length - read);
                    if (got <= 0) break;
                    read += got;
                }
                if (closed) break;
                if (read < raw.length) throw new IOException("Das Mikrofon liefert keinen Ton mehr.");
                float[] block = new float[deviceSamples];
                for (int i = 0; i < deviceSamples; i++) {
                    block[i] = (short) ((raw[2 * i] & 0xff) | (raw[2 * i + 1] << 8)) / 32768f;
                }
                for (float[] piece : pieces.next(block, System.nanoTime())) offer(piece);
            }
        } catch (IOException | RuntimeException failed) {
            if (!closed) problem = failed.getMessage() == null ? failed.toString() : failed.getMessage();
        }
        synchronized (blocks) {
            blocks.notifyAll();
        }
    }

    /**
     * Brings the device's blocks to the voice's rate and cuts them into pieces of exactly 20 ms, which is what
     * the cleaner works on.
     */
    static final class Pieces {
        private final Resampler resampler;
        private final int rate;
        private final Cleaner cleaner;
        private final float[] piece;
        private int filled;

        Pieces(float deviceRate, int rate, Cleaner cleaner) {
            this.resampler = Math.abs(deviceRate - rate) < 1f ? null : new Resampler(deviceRate, rate);
            this.rate = rate;
            this.cleaner = cleaner;
            this.piece = new float[rate / 50];
        }

        /**
         * @param nanos the moment the block's last sample was captured
         * @return the pieces the block completed, cleaned
         */
        java.util.List<float[]> next(float[] block, long nanos) {
            if (resampler != null) block = resampler.next(block);
            java.util.List<float[]> done = new java.util.ArrayList<>();
            for (int i = 0; i < block.length; ) {
                int take = Math.min(block.length - i, piece.length - filled);
                System.arraycopy(block, i, piece, filled, take);
                filled += take;
                i += take;
                if (filled == piece.length) {
                    // The piece ended that many samples before the block did.
                    long ended = nanos - (block.length - i) * 1_000_000_000L / rate;
                    done.add(cleaner == null ? piece.clone() : cleaner.clean(piece.clone(), ended));
                    filled = 0;
                }
            }
            return done;
        }
    }

    private void offer(float[] block) {
        synchronized (blocks) {
            blocks.add(block);
            available += block.length;
            while (available > KEPT_SECONDS * rate) drop(available - KEPT_SECONDS * rate);
            blocks.notifyAll();
        }
    }

    /** Removes the oldest samples; the caller holds the lock. */
    private void drop(int samples) {
        take(new float[samples], samples);
    }

    /** Moves the oldest samples into {@code target}; the caller holds the lock and has checked that they are there. */
    private void take(float[] target, int samples) {
        int done = 0;
        while (done < samples) {
            float[] first = blocks.peekFirst();
            int count = Math.min(samples - done, first.length - offset);
            System.arraycopy(first, offset, target, done, count);
            done += count;
            offset += count;
            if (offset == first.length) {
                blocks.removeFirst();
                offset = 0;
            }
        }
        available -= samples;
    }

    @Override
    public boolean read(float[] frame) throws IOException, InterruptedException {
        long patience = System.nanoTime() + 5_000_000_000L;
        synchronized (blocks) {
            while (available < frame.length) {
                if (closed) return false;
                if (problem != null) throw new IOException(problem);
                long left = (patience - System.nanoTime()) / 1_000_000L;
                if (left <= 0) throw new IOException("Das Mikrofon liefert seit fünf Sekunden keinen Ton.");
                blocks.wait(left);
            }
            take(frame, frame.length);
            return true;
        }
    }

    @Override
    public int waiting() {
        synchronized (blocks) {
            return available;
        }
    }

    @Override
    public float[] skip(int samples) {
        synchronized (blocks) {
            float[] skipped = new float[Math.min(samples, available)];
            take(skipped, skipped.length);
            return skipped;
        }
    }

    /** Closes the microphone; nothing is heard after this. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            line.stop();
            line.close();
        } catch (RuntimeException alreadyGone) {
            // The device has gone by itself.
        }
        synchronized (blocks) {
            blocks.notifyAll();
        }
    }
}
