package com.aresstack.hermes.speech;

import java.io.Reader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The voices Hermes can speak with: its usual one, and any other Piper voice a caller names, so that a program
 * with several speakers (e.g. advisors) gives each of them a voice of its own. A named voice is fetched the first
 * time it is asked for and gets its own running Piper program; until it is on the machine, the usual voice
 * speaks in its place rather than nobody. One utterance at a time, whichever voice says it.
 */
public final class Voices implements AutoCloseable {
    /** A Piper voice id such as {@code de_DE-eva_k-x_low}; nothing that could leave the voices folder. */
    private static final Pattern ID = Pattern.compile("[a-z]{2,3}_[A-Z]{2}-[A-Za-z0-9_]{1,40}-[a-z_]{1,10}");

    /** Builds the voice for an id that is not the usual one. */
    @FunctionalInterface
    public interface Maker {
        Voice make(String id);
    }

    private final Voice usual;
    private final Maker maker;
    private final Map<String, Voice> named = new ConcurrentHashMap<>();
    private final Object turn = new Object();

    /**
     * @param home          Hermes's folder; voices lie under {@code voices}, Piper's program under {@code piper}
     * @param usual         the voice that speaks when none is named
     * @param pronunciation words spelled differently for the voices, or null
     */
    public Voices(Path home, Voice usual, Downloads downloads, Pronunciation pronunciation) {
        this(usual, id -> {
            Path root = home.resolve("voices");
            PiperProgram piper = new PiperProgram(home, root.resolve(id).resolve(id + ".onnx"), downloads);
            return new Voice(root, id, downloads, null, pronunciation, piper, false);
        });
    }

    Voices(Voice usual, Maker maker) {
        this.usual = usual;
        this.maker = maker;
    }

    public Voice usual() {
        return usual;
    }

    /** Speaks a whole text; {@code voice} is a Piper voice id, or null or blank for the usual voice. */
    public String speak(String voice, String text) throws Exception {
        synchronized (turn) {
            Voice speaker = speaker(voice);
            return speaker.speak(text) + standIn(voice, speaker);
        }
    }

    /** Speaks text that is still being written, as {@link Voice#speak(Reader)} does. */
    public String speak(String voice, Reader arriving) throws Exception {
        return speak(voice, arriving, null);
    }

    /** As above; {@code saying} is told every sentence when it starts to sound. */
    public String speak(String voice, Reader arriving, java.util.function.Consumer<String> saying) throws Exception {
        synchronized (turn) {
            Voice speaker = speaker(voice);
            return speaker.speak(arriving, saying) + standIn(voice, speaker);
        }
    }

    /**
     * The voice that speaks for this id right now: the named one once it is on the machine, the usual one until
     * then (the download is started).
     *
     * @throws IllegalArgumentException when the id does not look like a Piper voice id
     */
    Voice speaker(String id) {
        if (id == null || id.isBlank() || id.strip().equals(usual.id())) return usual;
        String wanted = id.strip();
        if (!ID.matcher(wanted).matches()) {
            throw new IllegalArgumentException("Keine Piper-Stimme: " + wanted + " (erwartet z. B. de_DE-thorsten-high).");
        }
        Voice voice = named.computeIfAbsent(wanted, maker::make);
        if (voice.installed()) return voice;
        voice.install();
        return usual;
    }

    private String standIn(String asked, Voice speaker) {
        if (speaker != usual || asked == null || asked.isBlank() || asked.strip().equals(usual.id())) return "";
        return " Die Stimme " + asked.strip() + " wird noch geladen, gesprochen hat " + usual.id() + ".";
    }

    /** The usual voice, and the further ones asked for since the start, for the status tool. */
    public String describe() {
        List<String> further = new ArrayList<>();
        for (Voice voice : named.values()) further.add(voice.describe());
        further.sort(null);
        return usual.describe() + (further.isEmpty() ? "" : "\nWeitere Stimmen: " + String.join("; ", further));
    }

    @Override
    public void close() {
        usual.close();
        for (Voice voice : named.values()) voice.close();
    }
}
