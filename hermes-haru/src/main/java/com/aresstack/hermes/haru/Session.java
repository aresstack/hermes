package com.aresstack.hermes.haru;

import com.aresstack.hermes.speech.ConversationVoice;
import com.aresstack.hermes.speech.GraphicsMemory;
import com.aresstack.hermes.speech.HaruVoice;
import com.aresstack.hermes.speech.LiveConversation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * One conversation with Haru from beginning to end: it loads the model, opens microphone and loudspeaker for as
 * long as the conversation lasts, and afterwards lays down both sides as recordings and a report with what was
 * measured, Haru's text with its times and the sentences a person has to look at.
 */
final class Session {
    /** What the user set for the conversation. */
    record Setup(String language, Cards.Preset card, Path reference, int maxSeconds) {
    }

    /** The sound of one conversation; opened when the model is loaded and closed with the conversation. */
    interface Sound {
        LiveConversation.Source source(int rate) throws Exception;

        LiveConversation.Sink sink(int rate) throws Exception;
    }

    /** Hears how the conversation goes, on the thread that runs it. */
    interface Watcher extends LiveConversation.Listener {
        /** What is happening now, in a few words. */
        void state(String state);

        /** Which microphone and which output the conversation has opened. */
        default void opened(String devices) {
        }
    }

    /**
     * What a conversation left behind.
     *
     * @param folder where the recordings and the report lie
     * @param report the report's text
     * @param result null when the conversation never began
     */
    record Outcome(Path folder, String report, LiveConversation.Result result) {
    }

    private Session() {
    }

    /** The folder the next conversation's recordings and report go to. */
    static Path folder(HaruVoice haru) {
        return haru.folder().resolve("gespraeche")
                .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
    }

    /**
     * Why the graphics card may be too full for the conversation, in the user's words; null when it has room or
     * cannot be asked.
     */
    static String shortage(HaruVoice haru, int maxSeconds) {
        GraphicsMemory.Use use = GraphicsMemory.now();
        long needed = haru.graphicsMemory(maxSeconds);
        if (use == null || use.free() >= needed) return null;
        List<String> holders = GraphicsMemory.holders(4);
        return "Auf der Grafikkarte sind " + GraphicsMemory.gigabytes(use.free()) + " frei, Haru braucht für ein "
                + "Gespräch von " + maxSeconds + " Sekunden geschätzt " + GraphicsMemory.gigabytes(needed) + "."
                + (holders.isEmpty() ? "" : " Belegt ist der Speicher vor allem von: " + String.join(", ", holders) + ".")
                + " Mit so wenig freiem Speicher rechnet Haru langsamer, und das Gespräch kann stocken.";
    }

    /**
     * Runs the conversation until {@code ended} says so, the source ends or Haru fails, and writes what it left
     * behind into {@code folder}.
     */
    static Outcome run(HaruVoice haru, Setup setup, Sound sound, Path folder, BooleanSupplier ended,
                       Watcher watcher) {
        LocalDateTime began = LocalDateTime.now();
        LiveConversation.Result result = null;
        String problem = null, device = "", devices = "";
        double loadSeconds = -1;
        GraphicsMemory.Use before;
        long peak;
        try (GraphicsMemory.Watch memory = new GraphicsMemory.Watch()) {
            before = memory.before();
            watcher.state("Haru wird geladen");
            long asked = System.nanoTime();
            ConversationVoice.Conversation talk = null;
            LiveConversation.Source source = null;
            LiveConversation.Sink sink = null;
            try {
                Files.createDirectories(folder);
                talk = haru.begin(new ConversationVoice.Opening(setup.card().card(), setup.language(),
                        setup.reference(), setup.maxSeconds()));
                loadSeconds = (System.nanoTime() - asked) / 1e9;
                device = talk.device();
                // Microphone and loudspeaker only now, and only until the conversation ends.
                sink = sound.sink(talk.rate());
                source = sound.source(talk.rate());
                devices = "Mikrofon: " + source + " · Ausgabe: " + sink;
                watcher.opened(devices);
                watcher.state("Gespräch läuft");
                result = LiveConversation.run(talk, source, sink, ended, watcher);
                problem = result.problem();
            } catch (InterruptedException endedWhileLoading) {
                problem = "Beendet, bevor das Gespräch begann.";
            } catch (Exception failed) {
                problem = failed.getMessage() == null ? failed.toString() : failed.getMessage();
            } finally {
                if (source != null) source.close();
                if (sink != null) sink.close();
                if (talk != null) talk.close();
            }
            peak = memory.peak();
        }
        // An interruption ended the conversation and has done its work; the report is written all the same.
        Thread.interrupted();
        watcher.state("Bericht wird geschrieben");
        String report = report(began, setup, device, devices, loadSeconds, before, peak, result, problem);
        try {
            Files.createDirectories(folder);
            if (result != null) {
                Files.write(folder.resolve("nutzer.wav"), result.userWav());
                Files.write(folder.resolve("haru.wav"), result.voiceWav());
                Files.writeString(folder.resolve("takte.csv"), frames(result), StandardCharsets.UTF_8);
            }
            Files.writeString(folder.resolve("bericht.txt"), report, StandardCharsets.UTF_8);
        } catch (IOException unwritable) {
            report += "\nDer Bericht ließ sich nicht ablegen: " + unwritable.getMessage() + "\n";
        }
        watcher.state(problem == null ? "Gespräch beendet" : "Gespräch abgebrochen");
        return new Outcome(folder, report, result);
    }

    /** The report: what was set, what was measured, the sentences to look at, and Haru's text with its times. */
    static String report(LocalDateTime began, Setup setup, String device, String devices, double loadSeconds,
                         GraphicsMemory.Use before, long peak, LiveConversation.Result result, String problem) {
        StringBuilder text = new StringBuilder();
        text.append("Gespräch mit Haru vom ").append(began.format(DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm")))
                .append(" Uhr\n");
        text.append("Karte: ").append(setup.card().title()).append(" · Sprache: ").append(setup.language())
                .append(" · Höchstdauer: ").append(setup.maxSeconds()).append(" s · Referenzaufnahme: ")
                .append(setup.reference() == null ? "keine" : setup.reference().getFileName()).append('\n');
        if (!device.isEmpty()) text.append("Modell: Haru-4B, 8 Bit, gerechnet auf ").append(device).append('\n');
        if (!devices.isEmpty()) text.append(devices).append('\n');
        text.append('\n');
        if (problem != null) text.append("ABGEBROCHEN: ").append(problem).append("\n\n");
        if (result == null) return text.toString();

        text.append("Messwerte\n");
        text.append(String.format(Locale.GERMANY, "Dauer: %s, %d Takte von je %.0f ms%n", clock(result.seconds()),
                result.frames(), result.frameMillis()));
        text.append(String.format(Locale.GERMANY, "Rechenzeit je Takt: Median %.0f ms, 99. Perzentil %.0f ms, "
                        + "längster %.0f ms; über %.0f ms %s%n", result.median(), result.percentile99(),
                result.slowest(), result.frameMillis(),
                result.late() == 1 ? "lag 1 Takt" : "lagen " + result.late() + " Takte"));
        text.append("Ausgelassene Takte: ").append(result.dropped()).append('\n');
        text.append("Lücken in der Ausgabe: ").append(result.gaps()).append('\n');
        if (before == null || peak < 0) {
            text.append("Grafikspeicher: nicht messbar (nvidia-smi fehlt)\n");
        } else {
            text.append("Grafikspeicher: höchstens ").append(GraphicsMemory.gigabytes(peak)).append(" von ")
                    .append(GraphicsMemory.gigabytes(before.total())).append(" belegt, vor dem Laden ")
                    .append(GraphicsMemory.gigabytes(before.used())).append('\n');
        }
        text.append(String.format(Locale.GERMANY, "Modell geladen nach %.1f s%n", loadSeconds));
        text.append(result.firstSound() < 0 ? "Erster Ton von Haru: keiner\n"
                : String.format(Locale.GERMANY, "Erster Ton von Haru: %.1f s nach Gesprächsbeginn%n", result.firstSound()));
        text.append("Aufnahmen: nutzer.wav und haru.wav in diesem Ordner, Rechenzeit jedes Takts in takte.csv\n\n");

        List<Claims.Sentence> sentences = Claims.sentences(result.said());
        List<Claims.Sentence> found = Claims.found(sentences);
        text.append("Sätze mit Zahlen, Kursen, Firmennamen oder Urteilen über Wertpapiere: ").append(found.size())
                .append(" von ").append(sentences.size()).append('\n');
        for (Claims.Sentence sentence : found) {
            text.append("  [").append(clock(sentence.seconds())).append("] (").append(String.join(", ", sentence.kinds()))
                    .append(") ").append(sentence.text()).append('\n');
        }
        text.append("\nHarus Text mit Zeiten\n");
        for (Claims.Sentence sentence : sentences) {
            text.append("  [").append(clock(sentence.seconds())).append("] ").append(sentence.text()).append('\n');
        }
        return text.toString();
    }

    /** Every frame with the time Haru computed for it and the text it began in it. */
    private static String frames(LiveConversation.Result result) {
        StringBuilder csv = new StringBuilder("takt;rechenzeit_ms\n");
        double[] millis = result.millis();
        for (int i = 0; i < millis.length; i++) {
            csv.append(i + 1).append(';').append(String.format(Locale.ROOT, "%.1f", millis[i])).append('\n');
        }
        return csv.toString();
    }

    /** Minutes and seconds, e.g. {@code 03:07}. */
    static String clock(double seconds) {
        long whole = Math.round(Math.floor(seconds));
        return String.format(Locale.ROOT, "%02d:%02d", whole / 60, whole % 60);
    }
}
