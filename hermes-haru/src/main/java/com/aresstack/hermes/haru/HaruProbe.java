package com.aresstack.hermes.haru;

import com.aresstack.hermes.speech.Downloads;
import com.aresstack.hermes.speech.HaruVoice;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Haru on its own: one conversation with the model that listens and speaks at the same time, with nothing else
 * around it, so that its German and its pace can be judged before it is built in anywhere.
 *
 * <p>Started without a word it opens its window. The words below are for measuring without a person at the
 * machine: {@code laden [Ordner]} fetches and checks runtime and model and shows the progress as text.</p>
 */
public final class HaruProbe {
    private HaruProbe() {
    }

    public static void main(String[] arguments) throws Exception {
        Path hermes = Path.of(System.getProperty("user.home"), ".hermes");
        if (arguments.length > 0 && arguments[0].equals("laden")) {
            if (arguments.length > 1) HaruVoice.place(hermes, Path.of(arguments[1]));
            System.exit(load(hermes) ? 0 : 1);
        }
        System.err.println("Das Fenster folgt; bisher gibt es: laden [Ordner]");
        System.exit(2);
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

    private static String megabytes(long bytes) {
        return String.format(Locale.GERMANY, "%,d MB", Math.round(bytes / 1_000_000.0));
    }
}
