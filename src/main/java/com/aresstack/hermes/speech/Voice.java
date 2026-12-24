package com.aresstack.hermes.speech;

import com.aresstack.enterpriseai.speech.local.LocalVoiceSpeechAdapter;
import com.aresstack.enterpriseai.speech.onnx.OnnxSpeechRuntime;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.io.ByteArrayInputStream;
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

    /** @param root one folder per voice; @param id Piper voice id such as {@code de_DE-thorsten-high} */
    public Voice(Path root, String id, Downloads downloads) {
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

    /** Speaks the text sentence by sentence and returns when the last sample has been played. */
    public synchronized String speak(String text) throws Exception {
        if (!installed()) {
            install();
            String state = downloads.describe(label());
            throw new IllegalStateException("Die Stimme " + id + " ist noch nicht auf dem Rechner"
                    + (state == null ? "." : ": " + state + "."));
        }
        List<String> sentences = sentences(text);
        if (sentences.isEmpty()) throw new IllegalArgumentException("Kein Text zum Sprechen.");
        long started = System.nanoTime();
        for (String sentence : sentences) {
            play(adapter.synthesize(id, null, sentence).wav());
        }
        return String.format(java.util.Locale.ROOT, "Gesprochen: %d %s, %.1f s", sentences.size(),
                sentences.size() == 1 ? "Satz" : "Sätze", (System.nanoTime() - started) / 1e9);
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

    static void play(byte[] wav) throws Exception {
        try (AudioInputStream audio = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
            AudioFormat format = audio.getFormat();
            try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
                line.open(format);
                line.start();
                byte[] buffer = new byte[8192];
                for (int read; (read = audio.read(buffer)) > 0; ) line.write(buffer, 0, read);
                line.drain();
            }
        }
    }

    /** A short tone that tells the user the microphone is open now. */
    static void cue() {
        int rate = 22050, samples = rate / 7;
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            double fade = Math.min(1.0, Math.min(i, samples - i) / (rate * 0.01));
            short value = (short) (Math.sin(2 * Math.PI * 880 * i / rate) * 6000 * fade);
            pcm[2 * i] = (byte) value;
            pcm[2 * i + 1] = (byte) (value >> 8);
        }
        AudioFormat format = new AudioFormat(rate, 16, 1, true, false);
        try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
            line.open(format);
            line.start();
            line.write(pcm, 0, pcm.length);
            line.drain();
        } catch (Exception noLoudspeaker) {
            // Listening works without the tone.
        }
    }

    @Override
    public void close() {
        runtime.close();
    }
}
