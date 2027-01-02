package com.aresstack.hermes.speech;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Text that is still being written is spoken sentence by sentence: a complete sentence does not wait for the
 * next paragraph when the writer pauses, e.g. for a tool of the language model, and half a sentence is never
 * cut.
 */
class ArrivingTest {
    /** The text of one answer on its way to the voice: written piece by piece, read as it arrives. */
    private static final class Written extends Reader {
        @SuppressWarnings("StringOperationCanBeSimplified")
        private static final String END = new String("");
        @SuppressWarnings("StringOperationCanBeSimplified")
        private static final String BROKEN = new String("");
        private final BlockingQueue<String> pieces = new LinkedBlockingQueue<>();
        private String current = "";
        private int at;
        private boolean over;

        void add(String piece) {
            pieces.add(piece);
        }

        void end() {
            pieces.add(END);
        }

        void breakOff() {
            pieces.add(BROKEN);
        }

        /** How many pieces nobody has read yet. */
        int queued() {
            return pieces.size();
        }

        @Override public int read(char[] target, int offset, int length) throws IOException {
            if (over) return -1;
            while (at >= current.length()) {
                String next;
                try {
                    next = pieces.take();
                } catch (InterruptedException stopped) {
                    throw new IOException(stopped);
                }
                if (next == BROKEN) throw new IOException("abgebrochen");
                if (next == END) {
                    over = true;
                    return -1;
                }
                current = next;
                at = 0;
            }
            int count = Math.min(length, current.length() - at);
            current.getChars(at, at + count, target, offset);
            at += count;
            return count;
        }

        @Override public void close() {
        }
    }

    /** Runs {@link Arriving#sentences} on a thread of its own and keeps what it threw. */
    private static Thread speaking(Written text, BooleanSupplier on, List<String> said,
                                   AtomicReference<Exception> thrown, CountDownLatch first) {
        Thread thread = new Thread(() -> {
            try {
                Arriving.sentences(text, on, sentence -> {
                    said.add(sentence);
                    if (first != null) first.countDown();
                });
            } catch (Exception failure) {
                thrown.set(failure);
            }
        }, "test-speaking");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    @Test void aSentenceWhoseWriterPausesForAToolIsSpokenAtOnce() throws Exception {
        Written text = new Written();
        List<String> said = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> thrown = new AtomicReference<>();
        CountDownLatch first = new CountDownLatch(1);
        Thread voice = speaking(text, () -> true, said, thrown, first);

        // The model says it will check, then runs its tool: no more text for seconds.
        text.add("Einen Moment, ich prüfe die Zinsen nach, bevor ich weiterspreche.");
        assertTrue(first.await(5, TimeUnit.SECONDS), "der fertige Satz wartet auf den nächsten Absatz");
        assertEquals(List.of("Einen Moment, ich prüfe die Zinsen nach, bevor ich weiterspreche."), said);

        text.add("\n\nDa muss ich widersprechen. Die Zinsen sind gestiegen.");
        text.end();
        voice.join(5000);
        assertFalse(voice.isAlive());
        assertEquals(List.of("Einen Moment, ich prüfe die Zinsen nach, bevor ich weiterspreche.",
                "Da muss ich widersprechen.", "Die Zinsen sind gestiegen."), said);
        assertEquals(null, thrown.get());
    }

    @Test void aQuotedSentenceEndCountsWhenTheWriterPauses() throws Exception {
        Written text = new Written();
        List<String> said = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> thrown = new AtomicReference<>();
        // The colon splits as always; the quoted sentence follows as its own, without waiting for more text.
        CountDownLatch both = new CountDownLatch(2);
        Thread voice = speaking(text, () -> true, said, thrown, both);

        text.add("Er sagte: „Einen Moment.“");
        assertTrue(both.await(5, TimeUnit.SECONDS), "der Satz mit Anführungszeichen wartet");
        assertEquals(List.of("Er sagte:", "„Einen Moment.“"), said);
        text.end();
        voice.join(5000);
        assertFalse(voice.isAlive());
    }

    @Test void halfASentenceWaitsEvenWhenTheWriterPauses() throws Exception {
        Written text = new Written();
        List<String> said = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> thrown = new AtomicReference<>();
        Thread voice = speaking(text, () -> true, said, thrown, null);

        text.add("Die Rendite lag bei 5");
        Thread.sleep(3 * Arriving.STALL_MILLIS);
        assertEquals(List.of(), said, "ein halber Satz wird nicht gesprochen");

        text.add(",21 Prozent und stieg weiter.");
        text.end();
        voice.join(5000);
        assertFalse(voice.isAlive());
        assertEquals(List.of("Die Rendite lag bei 5,21 Prozent und stieg weiter."), said);
    }

    @Test void aWriterThatGoesAwaySilencesTheRest() throws Exception {
        Written text = new Written();
        List<String> said = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> thrown = new AtomicReference<>();
        CountDownLatch first = new CountDownLatch(1);
        Thread voice = speaking(text, () -> true, said, thrown, first);

        text.add("Erster Satz. Und dann");
        assertTrue(first.await(5, TimeUnit.SECONDS));
        text.breakOff();
        voice.join(5000);
        assertFalse(voice.isAlive());
        assertEquals(List.of("Erster Satz."), said);
        assertNotNull(thrown.get(), "der Abbruch des Schreibers erreicht den Sprecher");
        assertTrue(thrown.get() instanceof IOException);
    }

    @Test void whenNobodyListensTheReadingThreadStops() throws Exception {
        Written text = new Written();
        List<String> said = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> thrown = new AtomicReference<>();
        text.add("Eins. ");
        Thread voice = speaking(text, said::isEmpty, said, thrown, null);
        voice.join(5000);
        assertFalse(voice.isAlive());
        Thread.sleep(300); // the reading thread is interrupted and lets the text go
        text.add("Zwei.");
        Thread.sleep(300);
        assertEquals(1, text.queued(), "der Lesefaden liest weiter, obwohl niemand mehr zuhört");
    }

    @Test void whenNobodyListensAnyMoreTheRestIsDropped() throws Exception {
        Written text = new Written();
        List<String> said = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> thrown = new AtomicReference<>();
        text.add("Eins. ");
        Thread voice = speaking(text, said::isEmpty, said, thrown, null);

        text.add("Zwei.");
        text.end();
        voice.join(5000);
        assertFalse(voice.isAlive());
        assertEquals(List.of("Eins."), said);
        assertEquals(null, thrown.get());
    }
}
