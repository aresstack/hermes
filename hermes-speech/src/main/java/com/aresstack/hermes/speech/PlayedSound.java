package com.aresstack.hermes.speech;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;

/**
 * What this library itself is playing on the loudspeakers, as sound: the reference the echo cancellation
 * subtracts from the microphone. {@link Loudspeaker} reports here by itself everything it plays, whichever voice
 * computed it (Piper, Orpheus, Qwen, Chatterbox, the cue tone), so a caller only has to report sound it plays
 * past the loudspeaker, such as a conversation voice with a continuous stream of its own.
 *
 * <p>Such a voice opens a {@link Clip} the moment its first buffer goes to the sound card, adds every buffer it
 * writes, and ends the clip when the stream ends or falls silent. After a gap (the buffers ran dry) it ends the
 * clip and begins a new one, because the timing has shifted. Samples are placed by the clip's start and its
 * sample count, not by when {@code add} was called, so writing ahead of the card does no harm.</p>
 *
 * <p>The text of what is being said stays in {@link OwnVoice}; this is the signal itself, kept for the last few
 * seconds only and never written anywhere.</p>
 */
public final class PlayedSound {
    /** What this machine's loudspeakers play: the one instance {@link Loudspeaker} reports to. */
    public static final PlayedSound LOUDSPEAKERS = new PlayedSound();

    /** How long played sound is kept for readers; an echo older than this is nobody's reference. */
    private static final long KEEP_NANOS = 15_000_000_000L;

    /** One stretch of sound with its own clock: sample {@code n} lies at {@code startNanos + n/rate}. */
    private static final class Segment {
        long startNanos;
        final int rate;
        float[] samples = new float[8192];
        int count;

        Segment(long startNanos, int rate) {
            this.startNanos = startNanos;
            this.rate = rate;
        }

        long endNanos() {
            return startNanos + count * 1_000_000_000L / rate;
        }
    }

    private final Deque<Segment> segments = new ArrayDeque<>();

    /** One continuous stretch of playback. */
    public final class Clip {
        private final Segment segment;

        private Clip(Segment segment) {
            this.segment = segment;
        }

        /** The next samples handed to the sound card, in [-1, 1] at the clip's rate. */
        public void add(float[] samples) {
            add(samples, samples.length);
        }

        /** The first {@code count} entries of {@code samples}. */
        public void add(float[] samples, int count) {
            PlayedSound.this.append(segment, samples, count);
        }

        /** The stream has ended or was silenced; after a gap in the sound, begin a new clip instead. */
        public void ends(long nanos) {
            // Placement is by the start and the sample count; nothing to note.
        }
    }

    /** A stretch of playback begins: its first sample reaches the sound card about now. */
    public synchronized Clip begins(int rate, long nanos) {
        prune(nanos);
        Segment segment = new Segment(nanos, rate);
        segments.addLast(segment);
        return new Clip(segment);
    }

    private synchronized void append(Segment segment, float[] samples, int count) {
        while (segment.count + count > segment.samples.length) {
            segment.samples = Arrays.copyOf(segment.samples, segment.samples.length * 2);
        }
        System.arraycopy(samples, 0, segment.samples, segment.count, count);
        segment.count += count;
        // A stream that runs for minutes: forget its oldest sound, nobody reads that far back.
        int keep = (int) (KEEP_NANOS / 1_000_000_000L * segment.rate);
        if (segment.count > keep + segment.rate) {
            int drop = segment.count - keep;
            System.arraycopy(segment.samples, drop, segment.samples, 0, keep);
            segment.count = keep;
            segment.startNanos += drop * 1_000_000_000L / segment.rate;
        }
    }

    /** Everything from this moment on was not played after all: the loudspeaker was silenced. */
    public synchronized void silenced(long nanos) {
        for (Segment segment : segments) {
            long keep = (nanos - segment.startNanos) * segment.rate / 1_000_000_000L;
            if (keep < segment.count) segment.count = (int) Math.max(0, keep);
        }
    }

    /**
     * Fills {@code out} with what played in the window beginning at {@code fromNanos}, as samples at
     * {@code rate}: overlapping clips add up, moments in which nothing played stay zero.
     */
    public synchronized void read(long fromNanos, float[] out, int rate) {
        Arrays.fill(out, 0f);
        long toNanos = fromNanos + out.length * 1_000_000_000L / rate;
        for (Segment segment : segments) {
            if (segment.count == 0 || segment.endNanos() <= fromNanos || segment.startNanos >= toNanos) continue;
            double step = (double) segment.rate / rate;
            double first = (fromNanos - segment.startNanos) * segment.rate / 1e9;
            for (int i = 0; i < out.length; i++) {
                double at = first + i * step;
                int a = (int) Math.floor(at);
                if (a < -1 || a >= segment.count) continue;
                double frac = at - a;
                float left = a >= 0 ? segment.samples[a] : 0f;
                float right = a + 1 < segment.count ? segment.samples[a + 1] : 0f;
                out[i] += (float) ((1 - frac) * left + frac * right);
            }
        }
    }

    /** Whether any sound played at or after this moment; cheaper than reading the window. */
    public synchronized boolean playedSince(long nanos) {
        for (Segment segment : segments) {
            if (segment.count > 0 && segment.endNanos() > nanos) return true;
        }
        return false;
    }

    private void prune(long nanos) {
        for (Iterator<Segment> all = segments.iterator(); all.hasNext(); ) {
            Segment segment = all.next();
            if (segment.endNanos() < nanos - KEEP_NANOS) all.remove();
        }
    }
}
