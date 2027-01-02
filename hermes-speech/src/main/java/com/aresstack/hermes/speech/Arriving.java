package com.aresstack.hermes.speech;

import java.io.IOException;
import java.io.Reader;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Text that is still being written, handed over sentence by sentence as soon as each may be spoken. A sentence
 * is ready once the space after its end has arrived, so "3.5" or a last word that is still being written is not
 * cut — and also once its end has arrived and the writer has paused: a language model says "Einen Moment, ich
 * prüfe das nach." and then writes nothing for seconds while its tool runs, and the listener hears that
 * sentence now, not together with the next paragraph.
 */
final class Arriving {
    /** How long the writer has to pause before a sentence is spoken without the space after its end. */
    static final long STALL_MILLIS = 600;
    /** A sentence end at the end of the text, maybe closed by quotes, brackets or emphasis marks. */
    private static final Pattern STALLED_END = Pattern.compile("[.!?…:;][\"'»«„“‚‘)\\]*_]{0,3}$");

    private Arriving() {
    }

    /**
     * Reads {@code arriving} until it ends and hands every sentence to {@code sentence} as soon as it may be
     * spoken, on the calling thread. Once {@code on} says no, reading stops and the rest is dropped.
     *
     * @throws IOException          when the writer went away: what {@code arriving} threw
     * @throws InterruptedException when the calling thread is interrupted while it waits for text
     */
    static void sentences(Reader arriving, BooleanSupplier on, Consumer<String> sentence)
            throws IOException, InterruptedException {
        // What the reader delivered: text, its end (text == null, brokenOff == null), or how it broke off.
        record Delivery(String text, IOException brokenOff) {
        }
        BlockingQueue<Delivery> arrived = new LinkedBlockingQueue<>();
        java.util.concurrent.atomic.AtomicBoolean over = new java.util.concurrent.atomic.AtomicBoolean();
        Thread reads = new Thread(() -> {
            char[] chunk = new char[512];
            try {
                for (int read; !over.get() && (read = arriving.read(chunk)) >= 0; ) {
                    if (read > 0) arrived.add(new Delivery(new String(chunk, 0, read), null));
                }
                arrived.add(new Delivery(null, null));
            } catch (IOException brokenOff) {
                arrived.add(new Delivery(null, brokenOff));
            } catch (RuntimeException broken) {
                arrived.add(new Delivery(null, new IOException(broken)));
            }
        }, "hermes-arriving");
        reads.setDaemon(true);
        reads.start();
        try {
            StringBuilder waiting = new StringBuilder();
            while (on.getAsBoolean()) {
                Delivery next = arrived.poll(STALL_MILLIS, TimeUnit.MILLISECONDS);
                if (next == null) {
                    // The writer is pausing. A sentence that has its end is said now; half a sentence waits on.
                    if (waiting.length() > 0 && STALLED_END.matcher(waiting).find()) {
                        for (String done : Voice.sentences(waiting.toString())) sentence.accept(done);
                        waiting.setLength(0);
                    }
                    continue;
                }
                if (next.text() == null) {
                    if (next.brokenOff() != null) throw next.brokenOff();
                    for (String done : Voice.sentences(waiting.toString())) sentence.accept(done);
                    return;
                }
                waiting.append(next.text());
                for (String done : Voice.complete(waiting)) sentence.accept(done);
            }
        } finally {
            // Nobody takes another sentence: the reading thread must not go on draining the writer.
            over.set(true);
            reads.interrupt();
        }
    }
}
