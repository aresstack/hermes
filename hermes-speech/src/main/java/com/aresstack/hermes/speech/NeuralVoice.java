package com.aresstack.hermes.speech;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/**
 * The lifelike voice: Chatterbox Multilingual by Resemble AI, computed on the graphics card by a small Python server
 * that Hermes starts on a loopback port and that keeps the model loaded for all programs that speak with it
 * ({@link ModelServer}). The Python environment lives in {@code ~/.hermes/tts} and is set up by
 * {@code tools/install-chatterbox.ps1}; without it this voice is simply not there and Hermes speaks with its
 * built-in one.
 *
 * <p><b>Experimental:</b> no program offers this voice to its user, it speaks only where {@code VOICE_ENGINE} names
 * it, and it may be removed again.</p>
 */
public final class NeuralVoice implements AutoCloseable {
    private static final String SCRIPT = "chatterbox_server.py";
    /**
     * Chatterbox's cfg_weight: the model's default with its own voice, 0 with a reference recording, which is
     * Resemble's advice against a foreign accent.
     */
    private static final String GUIDANCE_OWN_VOICE = "0.5";
    private static final String GUIDANCE_REFERENCE = "0.0";

    private final Path home;
    private final String language;
    private final Path configuredReference;
    private final ModelServer server;
    private volatile String problem;

    /**
     * @param home      {@code ~/.hermes/tts}
     * @param reference a recording whose voice is to be spoken with, or null for the model's own voice
     * @param card      the graphics card the model is loaded onto
     */
    public NeuralVoice(Path home, String language, Path reference, GraphicsCard card) {
        this.home = home;
        this.language = language;
        this.configuredReference = reference;
        // Loading includes fetching the model on the very first start, hence the patience. The server speaks its
        // first, slow sentence itself before it answers.
        this.server = new ModelServer(card, new GraphicsCard.Model("chatterbox-multilingual", "Chatterbox", 4_000,
                true), home.resolve("chatterbox.log"), Duration.ofMinutes(15), this::command, port -> { });
    }

    /**
     * The recording the voice is taken from, or null for the model's own voice. The own voice is the default: the
     * user heard both on 24.12.2026. The own, English voice speaks German with an American accent and says English
     * words such as "Trader" correctly; a German reference speaks German without accent and reads English words
     * by German rules. He preferred the first.
     */
    Path reference() {
        return configuredReference;
    }

    private Path python() {
        return home.resolve("venv").resolve("Scripts").resolve("python.exe");
    }

    /** True when the Python environment with Chatterbox is on the machine. */
    public boolean installed() {
        return Files.isRegularFile(python())
                && Files.isDirectory(home.resolve("venv").resolve("Lib").resolve("site-packages").resolve("chatterbox"));
    }

    /** True once the model is loaded and has spoken its first, slow sentence. */
    public boolean ready() {
        return server.ready();
    }

    /** As {@link #ready()}; a model that is not loaded is loaded in the background, for the next time. */
    boolean awake() {
        if (server.ready()) return true;
        if (installed()) server.wake();
        return false;
    }

    /** Loads the model in the background so that the first sentence does not wait for it. */
    public void warmUp() {
        if (installed()) server.ahead();
    }

    /** One line for the status tool. */
    public String describe() {
        if (!installed()) return "Chatterbox (experimentell) ist nicht installiert (tools\\install-chatterbox.ps1)";
        String failed = server.problem() != null ? server.problem() : problem;
        return "Chatterbox Multilingual (experimentell) auf der Grafikkarte"
                + (reference() == null ? ", eigene Stimme des Modells" : ", Stimme nach " + reference().getFileName())
                + (ready() ? "" : server.loading() ? ", wird gerade geladen" : ", nicht geladen")
                + (failed == null ? "" : "; letzter Fehler: " + failed);
    }

    /** @return 16-bit mono WAV of the spoken sentence */
    public synchronized byte[] synthesize(String sentence) throws IOException, InterruptedException {
        Path speaker = reference();
        String body = "{\"text\":" + json(sentence) + ",\"language\":" + json(language)
                + ",\"reference\":" + json(speaker == null ? "" : speaker.toString())
                + ",\"cfg_weight\":" + (speaker == null ? GUIDANCE_OWN_VOICE : GUIDANCE_REFERENCE) + "}";
        try {
            byte[] wav = server.post(server.port(), "/speak", "application/json; charset=utf-8",
                    body.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(120));
            problem = null;
            return wav;
        } catch (IOException failed) {
            problem = failed.getMessage();
            throw failed;
        }
    }

    private ProcessBuilder command(int port) throws IOException {
        if (!installed()) throw new IOException("Chatterbox ist nicht installiert.");
        Path script = home.resolve(SCRIPT);
        try (InputStream source = NeuralVoice.class.getResourceAsStream(SCRIPT)) {
            if (source == null) throw new IOException(SCRIPT + " fehlt im Programm.");
            Files.copy(source, script, StandardCopyOption.REPLACE_EXISTING);
        }
        ProcessBuilder builder = new ProcessBuilder(python().toString(), "-u", script.toString(),
                String.valueOf(port)).directory(home.toFile()).redirectErrorStream(true)
                .redirectOutput(home.resolve("chatterbox.log").toFile());
        // Models and caches stay inside Hermes' folder.
        builder.environment().put("HF_HOME", home.resolve("huggingface").toString());
        builder.environment().put("PYTHONUTF8", "1");
        return builder;
    }

    static String json(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20 || c > 0x7e) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    @Override
    public void close() {
        server.close();
    }
}
