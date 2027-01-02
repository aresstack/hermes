package com.aresstack.hermes.speech;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Qwen3-TTS CustomVoice (Alibaba Qwen, Apache 2.0): nine speakers in one model, computed on the graphics card by
 * speech.cpp ({@link SpeechCpp}). Its server keeps the model loaded behind a loopback port for all programs that
 * speak with it ({@link ModelServer}). Needs no Python.
 *
 * <p>Runtime and model are fetched only when the user asks ({@link #install()}), each in one fixed version and used
 * only after its SHA-256 has been checked. They lie in {@code ~/.hermes/qwen}.</p>
 */
public final class QwenVoice implements Generator {
    /** The 8-bit files as speech.cpp 0.21.0's catalogue names them, converted by speech.cpp's author. */
    static final ModelFile.Pin LARGE = new ModelFile.Pin("sakasegawa/Qwen3-TTS-12Hz-1.7B-CustomVoice-GGUF",
            "a72e6c6575d67652488cdffc1c863215a9899978", "Qwen3-TTS-12Hz-1.7B-CustomVoice-Q8_0.gguf", 2_287_780_352L,
            "1bc0ef69547c003507b6536639a6080c8856382f4d0963b15d4475528330592d");
    static final ModelFile.Pin SMALL = new ModelFile.Pin("sakasegawa/Qwen3-TTS-12Hz-0.6B-CustomVoice-GGUF",
            "fd9df9364613a92a86b4137074bc281204823033", "Qwen3-TTS-12Hz-0.6B-CustomVoice-Q8_0.gguf", 1_213_534_464L,
            "f606ea3981aa42762b16db9a94826d2d560eb60f0b102001618f40d5a2f78cc6");
    private static final Map<String, ModelFile.Pin> MODELS = Map.of(
            "Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice", LARGE, "Qwen/Qwen3-TTS-12Hz-0.6B-CustomVoice", SMALL);
    /** The system property that names the device for speech.cpp, see {@link #device()}. */
    static final String DEVICE_PROPERTY = "hermes.qwen.device";
    /** The women first: they are what this generator is used for beside Orpheus. Native languages in the docs. */
    private static final List<String> SPEAKERS = List.of("Serena", "Vivian", "Sohee", "Ono_Anna",
            "Ryan", "Aiden", "Uncle_Fu", "Dylan", "Eric");
    private static final Set<String> LANGUAGES = Set.of("de", "en", "es", "fr", "it", "ja", "ko", "pt", "ru", "zh");

    /** The call that runs the server; tests put a server of their own here. */
    interface Call {
        ProcessBuilder of(Path program, Path model, int port);
    }

    private final Path home;
    private final boolean small;
    private final String language;
    private final Downloads downloads;
    private final SpeechCpp runtime;
    private final ModelFile model;
    private final Call call;
    private final ModelServer server;
    private volatile boolean installing;
    private volatile String problem;

    /**
     * @param hermes   Hermes' folder; this voice lives in {@code qwen}
     * @param model    the model as Qwen names it, {@code Qwen/Qwen3-TTS-12Hz-1.7B-CustomVoice} or the one with 0.6B
     * @param language the language to speak, as Hermes names it ({@code de})
     * @param card     the graphics card the model is loaded onto
     */
    public QwenVoice(Path hermes, String model, String language, Downloads downloads, GraphicsCard card) {
        this(hermes, pin(model), language, downloads, card, new HuggingFace(), SpeechCpp.Release.here(),
                (program, file, port) -> new ProcessBuilder(command(program, file, device(), port)));
    }

    QwenVoice(Path hermes, ModelFile.Pin pin, String language, Downloads downloads, GraphicsCard card,
              HuggingFace huggingFace, SpeechCpp.Release release, Call call) {
        this.home = hermes.resolve("qwen");
        this.small = pin.model().contains("0.6B");
        this.language = LANGUAGES.contains(language) ? language : "de";
        this.downloads = downloads;
        this.runtime = new SpeechCpp(home.resolve("speech.cpp"), downloads, release);
        this.model = new ModelFile(home.resolve("modelle"), pin, downloads, huggingFace);
        this.call = call;
        // Another id than the Python server of earlier versions had: a program that still runs one speaks another
        // language on its port. The memory is speech.cpp's own figure (2.4 and 1.3 GB) with some room. The server
        // answers only once the model is loaded and warmed up, so there is no first request.
        this.server = new ModelServer(card, new GraphicsCard.Model(
                "qwen3-tts-" + (small ? "0.6b" : "1.7b") + "-speech.cpp", "Qwen3-TTS", small ? 1_600 : 2_700, true),
                log(), Duration.ofMinutes(5), this::start, port -> { });
    }

    private static ModelFile.Pin pin(String model) {
        ModelFile.Pin pin = MODELS.get(model);
        if (pin == null) {
            throw new IllegalArgumentException("QWEN_MODEL must be one of "
                    + String.join(", ", MODELS.keySet().stream().sorted().toList()) + ": " + model);
        }
        return pin;
    }

    /**
     * The graphics card and nothing else under Windows: on the processor the voice would silently be too slow, and
     * Piper takes over when the card cannot. Elsewhere the release computes on the processor only.
     */
    private static String device() {
        return System.getProperty(DEVICE_PROPERTY,
                System.getProperty("os.name", "").startsWith("Windows") ? "gpu" : "cpu");
    }

    /** speech.cpp as a server on the loopback address, for programs on this computer only. */
    static List<String> command(Path program, Path model, String device, int port) {
        return List.of(program.toString(), "serve", model.toString(), "--host", "127.0.0.1", "--port",
                Integer.toString(port), "--device", device);
    }

    @Override
    public String name() {
        return "qwen";
    }

    @Override
    public Offer offer() {
        return new Offer("Qwen3-TTS", String.format(Locale.GERMANY, "%.1f GB Modell und %d MB Laufzeit",
                model.pin().size() / 1_000_000_000.0, Math.round(runtime.release().size() / 1_000_000.0)),
                small ? "etwa 1,5 GB" : "etwa 2,5 GB", "Apache 2.0, Laufzeit MIT");
    }

    @Override
    public List<String> speakers() {
        return SPEAKERS;
    }

    String runtimeLabel() {
        return "Qwen-Laufzeit";
    }

    String modelLabel() {
        return "Qwen-Modell";
    }

    String checkLabel() {
        return "Qwen-Prüfung";
    }

    @Override
    public List<String> labels() {
        return List.of(runtimeLabel(), modelLabel(), checkLabel());
    }

    private Path log() {
        return home.resolve("qwen.log");
    }

    @Override
    public boolean installed() {
        return runtime.installed() && model.checked() != null;
    }

    @Override
    public boolean ready() {
        return server.ready();
    }

    @Override
    public void warmUp() {
        if (installed()) server.wake();
    }

    @Override
    public void install() {
        synchronized (this) {
            if (installing) return;
            installing = true;
        }
        for (String label : labels()) downloads.begin(label);
        Thread worker = new Thread(() -> {
            String step = runtimeLabel();
            try {
                Files.createDirectories(home);
                long missing = runtime.missingBytes() + model.missingBytes();
                long free = Files.getFileStore(home).getUsableSpace();
                if (missing > 0 && free < missing + (200L << 20)) {
                    throw new IOException(String.format(Locale.GERMANY,
                            "In %s sind nur %.1f GB frei, gebraucht werden %.1f GB.", home, free / 1e9, missing / 1e9));
                }
                runtime.fetch(runtimeLabel());
                step = modelLabel();
                try {
                    model.fetch(modelLabel(), checkLabel());
                } catch (Exception failed) {
                    // The model's own step is over once the file is there; what fails after it is the check.
                    Downloads.State state = downloads.state(modelLabel());
                    if (state != null && state.finished() && state.error() == null) step = checkLabel();
                    throw failed;
                }
                warmUp();
            } catch (InterruptedException interrupted) {
                failFrom(step, "abgebrochen");
            } catch (Exception failed) {
                failFrom(step, downloads.cancelled(step) ? "abgebrochen"
                        : failed.getMessage() == null ? failed.toString() : failed.getMessage());
            } finally {
                installing = false;
            }
        }, "hermes-qwen-install");
        worker.setDaemon(true);
        worker.start();
    }

    /** The step that failed says why; the ones after it say what they wait for. */
    private void failFrom(String step, String reason) {
        List<String> labels = labels();
        int failed = labels.indexOf(step);
        downloads.fail(step, reason);
        for (int i = failed + 1; i < labels.size(); i++) {
            downloads.fail(labels.get(i), "abgebrochen".equals(reason) ? reason
                    : failed == 0 ? "die Laufzeit fehlt noch" : "das Modell fehlt noch");
        }
    }

    @Override
    public void cancel() {
        for (String label : labels()) downloads.cancel(label);
    }

    @Override
    public synchronized byte[] synthesize(String speaker, String sentence) throws IOException, InterruptedException {
        JsonObject request = new JsonObject();
        request.addProperty("input", sentence);
        request.addProperty("voice", Generator.speaker(this, speaker).toLowerCase(Locale.ROOT));
        request.addProperty("language", language);
        request.addProperty("response_format", "wav");
        try {
            byte[] wav = server.post(server.port(), "/v1/audio/speech", "application/json; charset=utf-8",
                    request.toString().getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(120));
            problem = null;
            return wav;
        } catch (IOException failed) {
            problem = failed.getMessage();
            throw failed;
        }
    }

    private ProcessBuilder start(int port) throws IOException {
        Path file = model.checked();
        if (!runtime.installed() || file == null) throw new IOException("Qwen3-TTS ist nicht auf dem Rechner.");
        ProcessBuilder builder = call.of(runtime.program(), file, port).directory(home.toFile())
                .redirectErrorStream(true).redirectOutput(log().toFile());
        builder.environment().put("SPEECH_NO_UPDATE_CHECK", "1");
        return builder;
    }

    @Override
    public String describe() {
        if (!installed()) {
            StringBuilder text = new StringBuilder("nicht auf dem Rechner");
            for (String label : labels()) {
                String state = downloads.describe(label);
                if (state != null) text.append("; ").append(label).append(": ").append(state);
            }
            return text.toString();
        }
        String failed = server.problem() != null ? server.problem() : problem;
        return "Qwen3-TTS " + (small ? "0.6B" : "1.7B") + " auf der Grafikkarte"
                + (ready() ? ", bereit" : server.loading() ? ", wird gerade geladen" : ", wird beim ersten Satz geladen")
                + (failed == null ? "" : "; letzter Fehler: " + failed);
    }

    @Override
    public void close() {
        cancel();
        server.close();
    }
}
