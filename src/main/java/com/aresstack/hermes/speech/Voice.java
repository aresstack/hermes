package com.aresstack.hermes.speech;

import com.aresstack.enterpriseai.speech.local.LocalVoiceSpeechAdapter;
import com.aresstack.enterpriseai.speech.onnx.OnnxSpeechRuntime;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Speaks text on the user's loudspeakers with a local Piper voice: nothing leaves the machine. The voice is the code
 * of enterprise-ai-client (German phonemizer, Piper reader, ONNX Runtime); Hermes adds fetching the voice once and
 * playing the result.
 */
public final class Voice implements AutoCloseable {
    private static final String PIPER = "https://huggingface.co/rhasspy/piper-voices/resolve/main/";
    private final Path root;
    private final String id;
    private final Downloads downloads;
    private final OnnxSpeechRuntime runtime = new OnnxSpeechRuntime();
    private final LocalVoiceSpeechAdapter adapter;
    private final NeuralVoice neural;

    /** @param root one folder per voice; @param id Piper voice id such as {@code de_DE-thorsten-high} */
    public Voice(Path root, String id, Downloads downloads) {
        this(root, id, downloads, null);
    }

    /** @param neural the lifelike voice on the graphics card, or null to speak with the Piper voice only */
    public Voice(Path root, String id, Downloads downloads, NeuralVoice neural) {
        this.neural = neural;
        this.root = root;
        this.id = id;
        this.downloads = downloads;
        this.adapter = new LocalVoiceSpeechAdapter("hermes", root, runtime);
    }

    public String id() {
        return id;
    }

    public boolean installed() {
        return Files.isRegularFile(root.resolve(id).resolve(id + ".onnx"))
                && Files.isRegularFile(root.resolve(id).resolve(id + ".onnx.json"));
    }

    /** Fetches the voice from the Piper collection on Hugging Face if it is not there yet. */
    public void install() {
        downloads.start(label(), files(root, id));
    }

    String label() {
        return "Stimme " + id;
    }

    /** {@code de_DE-thorsten-high} lies under {@code de/de_DE/thorsten/high/} in the Piper collection. */
    static List<Downloads.File> files(Path root, String id) {
        String[] parts = id.split("-");
        if (parts.length != 3 || !parts[0].contains("_")) {
            throw new IllegalArgumentException("VOICE must look like de_DE-thorsten-high: " + id);
        }
        String folder = parts[0].substring(0, parts[0].indexOf('_')) + "/" + parts[0] + "/" + parts[1] + "/"
                + parts[2] + "/";
        List<Downloads.File> files = new ArrayList<>();
        for (String suffix : new String[]{".onnx", ".onnx.json"}) {
            files.add(new Downloads.File(URI.create(PIPER + folder + id + suffix),
                    root.resolve(id).resolve(id + suffix)));
        }
        return files;
    }

    /** Which voice speaks right now, for the status tool. */
    public String describe() {
        String piper = id + (installed() ? ", bereit" : ", noch nicht auf dem Rechner");
        if (neural == null || !neural.installed()) return piper;
        return neural.describe() + (neural.ready() ? "" : "; bis dahin " + piper);
    }

    /** Speaks the text sentence by sentence and returns when the last sample has been played. */
    public synchronized String speak(String text) throws Exception {
        List<String> sentences = sentences(text);
        if (sentences.isEmpty()) throw new IllegalArgumentException("Kein Text zum Sprechen.");
        boolean lifelike = neural != null && neural.ready();
        if (!lifelike && !installed()) {
            install();
            String state = downloads.describe(label());
            throw new IllegalStateException("Die Stimme " + id + " ist noch nicht auf dem Rechner"
                    + (state == null ? "." : ": " + state + "."));
        }
        long started = System.nanoTime();
        String note = "";
        for (String sentence : sentences) {
            byte[] wav = null;
            if (lifelike) {
                try {
                    wav = neural.synthesize(sentence);
                } catch (java.io.IOException failed) {
                    // Finish what is being said with the built-in voice rather than fall silent.
                    lifelike = false;
                    note = " Chatterbox ist ausgefallen (" + failed.getMessage() + "), weiter mit " + id + ".";
                    if (!installed()) throw failed;
                }
            }
            if (wav == null) wav = adapter.synthesize(id, null, sentence).wav();
            Loudspeaker.play(Loudspeaker.loud(wav));
        }
        return String.format(java.util.Locale.ROOT, "Gesprochen: %d %s, %.1f s%s", sentences.size(),
                sentences.size() == 1 ? "Satz" : "Sätze", (System.nanoTime() - started) / 1e9, note);
    }

    /** Short pieces keep the wait before the first sound small and stay inside the voice's token limit. */
    static List<String> sentences(String text) {
        List<String> sentences = new ArrayList<>();
        if (text == null) return sentences;
        for (String piece : text.strip().split("(?<=[.!?…:;])\\s+|\\R+")) {
            String sentence = piece.strip();
            while (sentence.length() > 400) {
                int cut = sentence.lastIndexOf(' ', 400);
                if (cut < 100) cut = 400;
                sentences.add(sentence.substring(0, cut).strip());
                sentence = sentence.substring(cut).strip();
            }
            if (!sentence.isEmpty()) sentences.add(sentence);
        }
        return sentences;
    }

    @Override
    public void close() {
        if (neural != null) neural.close();
        runtime.close();
    }
}
