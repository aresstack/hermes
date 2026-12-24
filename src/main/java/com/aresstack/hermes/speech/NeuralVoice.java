package com.aresstack.hermes.speech;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;

/**
 * The lifelike voice: Chatterbox Multilingual by Resemble AI, computed on the graphics card by a small Python server
 * that Hermes starts on a loopback port and that keeps the model loaded. The Python environment lives in
 * {@code ~/.hermes/tts} and is set up by {@code tools/install-chatterbox.ps1}; without it this voice is simply not
 * there and Hermes speaks with its built-in one.
 */
public final class NeuralVoice implements AutoCloseable {
    private static final String SCRIPT = "chatterbox_server.py";
    /**
     * The German speaker of Resemble's own Chatterbox demo. Without a reference in the spoken language the model
     * speaks with its English default voice, and German then carries a strong American accent.
     */
    private static final String GERMAN_REFERENCE =
            "https://storage.googleapis.com/chatterbox-demo-samples/mtl_prompts/de_f1.flac";

    /**
     * Chatterbox's cfg_weight. 0 is Resemble's advice against a foreign accent; the user compared it by ear with
     * the model's default 0.5 on the same German sentence and preferred it (24.12.2026).
     */
    private static final String GUIDANCE = "0.0";

    private final Path home;
    private final String language;
    private final Path configuredReference;
    private final Downloads downloads;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile boolean ready;
    private volatile String problem;
    private Process server;
    private int port;

    /**
     * @param home      {@code ~/.hermes/tts}
     * @param reference a recording whose voice is to be spoken with, or null for the demo speaker of the language
     */
    public NeuralVoice(Path home, String language, Path reference, Downloads downloads) {
        this.home = home;
        this.language = language;
        this.configuredReference = reference;
        this.downloads = downloads;
    }

    /** The recording the voice is taken from: the configured one, else the demo speaker of the language if there. */
    Path reference() {
        if (configuredReference != null) return configuredReference;
        Path standard = home.resolve("reference-" + language + ".flac");
        return Files.isRegularFile(standard) ? standard : null;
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
        Process running = server;
        return ready && running != null && running.isAlive();
    }

    /** Loads the model in the background so that the first sentence does not wait for it. */
    public void warmUp() {
        if (!installed()) return;
        Thread worker = new Thread(() -> {
            try {
                if (configuredReference == null && "de".equals(language)) {
                    // If this download fails, the model's own voice speaks, with its accent.
                    downloads.fetchNow("Sprechprobe Deutsch", List.of(new Downloads.File(
                            URI.create(GERMAN_REFERENCE), home.resolve("reference-de.flac"))));
                }
                start();
            } catch (Exception failed) {
                problem = failed.getMessage() == null ? failed.toString() : failed.getMessage();
            }
        }, "hermes-neural-voice");
        worker.setDaemon(true);
        worker.start();
    }

    /** One line for the status tool. */
    public String describe() {
        if (!installed()) return "Chatterbox ist nicht installiert (tools\\install-chatterbox.ps1)";
        return "Chatterbox Multilingual auf der Grafikkarte"
                + (reference() == null ? ", eigene Stimme des Modells" : ", Stimme nach " + reference().getFileName())
                + (ready() ? "" : ", wird gerade geladen")
                + (problem == null ? "" : "; letzter Fehler: " + problem);
    }

    /** @return 16-bit mono WAV of the spoken sentence */
    public synchronized byte[] synthesize(String sentence) throws IOException, InterruptedException {
        start();
        return request(sentence);
    }

    private byte[] request(String sentence) throws IOException, InterruptedException {
        String body = "{\"text\":" + json(sentence) + ",\"language\":" + json(language) + "}";
        HttpResponse<byte[]> response = http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/speak"))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new IOException("Chatterbox antwortet mit HTTP " + response.statusCode() + ": "
                    + new String(response.body(), StandardCharsets.UTF_8).strip());
        }
        problem = null;
        return response.body();
    }

    private synchronized void start() throws IOException, InterruptedException {
        if (server != null && server.isAlive()) return;
        ready = false;
        if (!installed()) throw new IOException("Chatterbox ist nicht installiert.");
        Path script = home.resolve(SCRIPT);
        try (InputStream source = NeuralVoice.class.getResourceAsStream(SCRIPT)) {
            if (source == null) throw new IOException(SCRIPT + " fehlt im Programm.");
            Files.copy(source, script, StandardCopyOption.REPLACE_EXISTING);
        }
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        Path log = home.resolve("chatterbox.log");
        ProcessBuilder builder = new ProcessBuilder(python().toString(), "-u", script.toString(),
                String.valueOf(port), String.valueOf(ProcessHandle.current().pid()),
                reference() == null ? "" : reference().toString(), GUIDANCE)
                .directory(home.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        // Models and caches stay inside Hermes' folder.
        builder.environment().put("HF_HOME", home.resolve("huggingface").toString());
        builder.environment().put("PYTHONUTF8", "1");
        server = builder.start();
        // Loading includes fetching the model on the very first start, so be patient.
        long deadline = System.nanoTime() + Duration.ofMinutes(15).toNanos();
        while (System.nanoTime() < deadline) {
            if (!server.isAlive()) {
                throw new IOException("Chatterbox hat sich beendet (Code " + server.exitValue() + "): "
                        + lastLines(log));
            }
            try {
                http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.discarding());
                ready = true;
                return;
            } catch (java.net.ConnectException | java.net.http.HttpTimeoutException notYet) {
                Thread.sleep(500);
            }
        }
        server.destroyForcibly();
        throw new IOException("Chatterbox war nach 15 Minuten nicht geladen: " + lastLines(log));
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

    private static String lastLines(Path log) {
        try {
            List<String> lines = Files.readAllLines(log);
            String text = String.join(" | ", lines.subList(Math.max(0, lines.size() - 6), lines.size()));
            return text.length() > 400 ? text.substring(text.length() - 400) : text;
        } catch (IOException | RuntimeException unreadable) {
            return "kein Protokoll lesbar";
        }
    }

    @Override
    public synchronized void close() {
        if (server == null) return;
        // python.exe of a virtual environment is a launcher; the interpreter with the model is its child.
        server.descendants().forEach(ProcessHandle::destroyForcibly);
        server.destroyForcibly();
    }
}
