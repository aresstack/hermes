package com.aresstack.hermes.haru;

import com.aresstack.hermes.speech.Downloads;
import com.aresstack.hermes.speech.HaruVoice;
import com.aresstack.hermes.speech.LiveConversation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Haru on its own: one conversation with the model that listens and speaks at the same time, with nothing else
 * around it, so that its German and its pace can be judged before it is built in anywhere.
 *
 * <p>Started without a word it opens its window. The words below are for measuring without a person at the
 * machine: {@code laden [Ordner]} fetches and checks runtime and model and shows the progress as text;
 * {@code messen Aufnahme.wav [Karte]} holds a conversation in which a recording takes the microphone's place and
 * nothing is played, and writes the same report a real conversation gets.</p>
 */
public final class HaruProbe {
    private HaruProbe() {
    }

    public static void main(String[] arguments) throws Exception {
        Path hermes = Path.of(System.getProperty("user.home"), ".hermes");
        String word = arguments.length == 0 ? "" : arguments[0];
        switch (word) {
            case "" -> ProbeWindow.open(hermes);
            case "laden" -> {
                if (arguments.length > 1) HaruVoice.place(hermes, Path.of(arguments[1]));
                System.exit(load(hermes) ? 0 : 1);
            }
            case "messen" -> {
                if (arguments.length < 2) {
                    System.err.println("messen Aufnahme.wav [frei|rueckfragen]");
                    System.exit(2);
                }
                boolean questions = arguments.length > 2 && arguments[2].startsWith("rueck");
                System.exit(measure(hermes, Path.of(arguments[1]), questions ? Cards.QUESTIONS : Cards.FREE) ? 0 : 1);
            }
            default -> {
                System.err.println("Ohne Wort öffnet sich das Fenster; sonst: laden [Ordner] | messen Aufnahme.wav");
                System.exit(2);
            }
        }
    }

    /** Fetches and checks what is missing and writes a line about it every few seconds. */
    private static boolean load(Path hermes) throws InterruptedException {
        Downloads downloads = new Downloads();
        HaruVoice haru = new HaruVoice(HaruVoice.place(hermes), downloads);
        System.out.println(haru.origin());
        System.out.println("Noch zu laden: " + megabytes(haru.missingBytes()));
        if (haru.installed()) {
            System.out.println("Alles ist schon auf dem Rechner und geprüft.");
            return true;
        }
        haru.install();
        long last = -1, lastTime = System.nanoTime();
        String shown = "";
        while (haru.installing()) {
            Thread.sleep(1_000);
            String running = "";
            Downloads.State state = null;
            for (String label : haru.labels()) {
                Downloads.State one = downloads.state(label);
                if (one != null && !one.finished() && one.done() > 0) {
                    running = label;
                    state = one;
                }
            }
            long now = System.nanoTime();
            if (state == null || (running.equals(shown) && now - lastTime < 5_000_000_000L)) continue;
            double rate = running.equals(shown) && last >= 0
                    ? (state.done() - last) / ((now - lastTime) / 1e9) / 1_000_000.0 : 0;
            System.out.println(running + ": " + megabytes(state.done())
                    + (state.total() > 0 ? " von " + megabytes(state.total()) + String.format(Locale.GERMANY,
                    " (%d %%)", state.done() * 100 / state.total()) : "")
                    + (rate > 0 ? String.format(Locale.GERMANY, ", %.1f MB/s", rate) : ""));
            shown = running;
            last = state.done();
            lastTime = now;
        }
        for (String label : haru.labels()) System.out.println(label + ": " + downloads.describe(label));
        System.out.println(haru.describe());
        return haru.installed();
    }

    /** A conversation with a recording in the microphone's place, in the recording's own pace, played nowhere. */
    private static boolean measure(Path hermes, Path recording, Cards.Preset card) throws Exception {
        HaruVoice haru = new HaruVoice(HaruVoice.place(hermes), new Downloads());
        if (!haru.installed()) {
            System.out.println(haru.describe());
            return false;
        }
        if (!Files.isRegularFile(recording)) {
            System.out.println("Die Aufnahme gibt es nicht: " + recording);
            return false;
        }
        Session.Setup setup = new Session.Setup("de", card, null, 900);
        String shortage = Session.shortage(haru, setup.maxSeconds());
        if (shortage != null) System.out.println(shortage);
        Path folder = Session.folder(haru);
        System.out.println("Ablage: " + folder);
        Session.Sound sound = new Session.Sound() {
            @Override
            public LiveConversation.Source source(int rate) throws Exception {
                return named(LiveConversation.recording(recording, true, rate), recording.getFileName().toString());
            }

            @Override
            public LiveConversation.Sink sink(int rate) {
                return LiveConversation.silent();
            }
        };
        Session.Outcome outcome = Session.run(haru, setup, sound, folder, () -> false, new Session.Watcher() {
            @Override
            public void state(String state) {
                System.out.println(state);
            }

            @Override
            public void frame(double seconds, String text, double millis) {
            }
        });
        System.out.println();
        System.out.println(outcome.report());
        return outcome.result() != null && outcome.result().problem() == null;
    }

    /** The same source under a name for the report. */
    private static LiveConversation.Source named(LiveConversation.Source source, String name) {
        return new LiveConversation.Source() {
            @Override
            public boolean read(float[] frame) throws java.io.IOException, InterruptedException {
                return source.read(frame);
            }

            @Override
            public int waiting() {
                return source.waiting();
            }

            @Override
            public float[] skip(int samples) {
                return source.skip(samples);
            }

            @Override
            public void close() {
                source.close();
            }

            @Override
            public String toString() {
                return "Aufnahme " + name;
            }
        };
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.GERMANY, "%,d MB", Math.round(bytes / 1_000_000.0));
    }
}
