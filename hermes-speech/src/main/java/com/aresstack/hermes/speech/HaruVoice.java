package com.aresstack.hermes.speech;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Haru-4B (higurashi-ai, Apache 2.0): a model that listens and speaks at the same time, a frame of 133 ms at
 * 24 kHz at a time, in nine languages. It is computed on the graphics card by speech.cpp ({@link SpeechCpp}),
 * whose worker Hermes starts for one conversation and ends with it, which frees the graphics memory. Models that
 * nobody is using make room for it and come back afterwards ({@link GraphicsCard}).
 *
 * <p>Haru is a base model: it holds a conversation, but it is no source of facts and does not follow instructions
 * as an assistant does. It cannot speak a given text word for word.</p>
 *
 * <p>Runtime and model are fetched only when the user asks ({@link #install()}), each in one fixed version and
 * used only after its SHA-256 has been checked. They lie in a folder the user can choose ({@link #place}), so a
 * model of several gigabytes need not be on the system drive.</p>
 */
public final class HaruVoice implements ConversationVoice {
    /** The 8-bit file of Haru-4B as speech.cpp 0.21.0's catalogue names it, converted by speech.cpp's author. */
    static final ModelFile.Pin MODEL = new ModelFile.Pin("sakasegawa/Haru-4B-GGUF",
            "fc026182f7bbfaa0400b2d44358a5e9e327b957f", "Haru-4B-Q8_0.gguf", 6_623_102_720L,
            "c372a527e63ca4251429a48863535b8bca03ebd6f414bbf31f28a9d175349934");
    /** The system property that names the device for speech.cpp; without it the graphics card, and nothing else. */
    static final String DEVICE_PROPERTY = "hermes.haru.device";
    private static final String CONVERSATION = "gespraech";
    private static final String VOICE = "stimme";

    /** Starts the worker; tests put a worker of their own here. */
    interface Starter {
        SpeechCppWorker start(GraphicsCard.Model onCard, Path program, Path model, String device,
                              List<String> options, Path log) throws IOException, InterruptedException;
    }

    private final Path folder;
    private final Downloads downloads;
    private final SpeechCpp runtime;
    private final ModelFile model;
    private final GraphicsCard card;
    private final Starter starter;
    private volatile boolean installing;
    private volatile SpeechCppWorker running;
    /** The thread that waits for the model to load, so that {@link #close()} can end the waiting. */
    private volatile Thread starting;

    /**
     * @param folder where runtime and model lie, see {@link #place(Path)}
     * @param card   the graphics card Haru shares with everything else the library has loaded there
     */
    public HaruVoice(Path folder, Downloads downloads, GraphicsCard card) {
        this(folder, downloads, new HuggingFace(), SpeechCpp.Release.here(), MODEL, card,
                (onCard, program, model, device, options, log) ->
                        SpeechCppWorker.start(card, onCard, program, model, device, options, log, 600));
    }

    HaruVoice(Path folder, Downloads downloads, HuggingFace huggingFace, SpeechCpp.Release release,
              ModelFile.Pin pin, GraphicsCard card, Starter starter) {
        this.folder = folder.toAbsolutePath().normalize();
        this.downloads = downloads;
        this.runtime = new SpeechCpp(this.folder.resolve("speech.cpp"), downloads, release);
        this.model = new ModelFile(this.folder.resolve("modelle"), pin, downloads, huggingFace);
        this.card = card;
        this.starter = starter;
    }

    /**
     * Where Haru lies on this machine: the folder the user chose, or {@code haru} in Hermes's home folder. Every
     * program that uses the library finds the same model this way, and none fetches it a second time.
     *
     * @param hermes Hermes's home folder, {@code ~/.hermes}
     */
    public static Path place(Path hermes) {
        Path usual = hermes.resolve("haru");
        try {
            Path note = hermes.resolve("haru-ort.txt");
            if (!Files.isRegularFile(note)) return usual;
            String chosen = Files.readString(note, StandardCharsets.UTF_8).strip();
            return chosen.isEmpty() ? usual : Path.of(chosen);
        } catch (IOException | RuntimeException unreadable) {
            return usual;
        }
    }

    /** Remembers the folder the user chose for Haru; what lies in the old one stays there. */
    public static void place(Path hermes, Path chosen) throws IOException {
        Files.createDirectories(hermes);
        Path note = hermes.resolve("haru-ort.txt");
        Path wanted = chosen.toAbsolutePath().normalize();
        if (wanted.equals(hermes.resolve("haru").toAbsolutePath().normalize())) Files.deleteIfExists(note);
        else Files.writeString(note, wanted.toString(), StandardCharsets.UTF_8);
    }

    /** The folder this voice lies in. */
    public Path folder() {
        return folder;
    }

    @Override
    public String name() {
        return "haru";
    }

    @Override
    public Generator.Offer offer() {
        return new Generator.Offer("Haru-4B", gigabytes(model.pin().size()) + " Modell und "
                + Math.round(runtime.release().size() / 1_000_000.0) + " MB Laufzeit", "etwa 7 GB",
                "Apache 2.0, Laufzeit MIT");
    }

    @Override
    public String origin() {
        return runtime.origin() + "\n"
                + model.origin("Haru-4B von higurashi-ai, Apache 2.0, 8-Bit-Fassung") + "\n"
                + "Ablageort: " + folder;
    }

    String runtimeLabel() {
        return "Haru-Laufzeit";
    }

    String modelLabel() {
        return "Haru-Modell";
    }

    String checkLabel() {
        return "Haru-Prüfung";
    }

    @Override
    public List<String> labels() {
        return List.of(runtimeLabel(), modelLabel(), checkLabel());
    }

    @Override
    public boolean installed() {
        return runtime.installed() && model.checked() != null;
    }

    @Override
    public long missingBytes() {
        return runtime.missingBytes() + model.missingBytes();
    }

    /** What the graphics card has to hold for a conversation of that length, in bytes; an estimate. */
    public long graphicsMemory(int maxSeconds) {
        // The weights, the keys and values (1.7 GB for an hour, speech.cpp's docs/models/haru.md) and what the
        // codec and the computation take beside them.
        return model.pin().size() + 1_700_000_000L * maxSeconds / 3600 + 400_000_000L;
    }

    /** One worker serves one program, so Haru is nothing that several programs could share. */
    private GraphicsCard.Model onCard(int maxSeconds) {
        return new GraphicsCard.Model("haru-4b", "Haru-4B", (int) (graphicsMemory(maxSeconds) >> 20), false);
    }

    /**
     * Why a conversation of that length may not fit onto the graphics card, in the user's language, also when the
     * models left it that nobody is using; null when it does or when nobody can say. {@link #begin} tries it all
     * the same.
     */
    public String shortage(int maxSeconds) {
        return card.shortage(onCard(maxSeconds));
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
                Files.createDirectories(folder);
                long missing = missingBytes();
                long free = Files.getFileStore(folder).getUsableSpace();
                if (missing > 0 && free < missing + (200L << 20)) {
                    throw new IOException("In " + folder + " sind nur " + gigabytes(free) + " frei, gebraucht werden "
                            + gigabytes(missing) + ". Ein anderer Ablageort lässt sich einstellen.");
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
            } catch (InterruptedException interrupted) {
                failFrom(step, "abgebrochen");
            } catch (Exception failed) {
                failFrom(step, downloads.cancelled(step) ? "abgebrochen"
                        : failed.getMessage() == null ? failed.toString() : failed.getMessage());
            } finally {
                installing = false;
            }
        }, "hermes-haru-install");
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

    /** True while {@link #install()} works. */
    public boolean installing() {
        return installing;
    }

    @Override
    public void cancel() {
        for (String label : labels()) downloads.cancel(label);
    }

    @Override
    public String describe() {
        if (running != null) return "Haru führt ein Gespräch";
        if (installed()) return "Haru ist geladen und geprüft (" + folder + ")";
        List<String> steps = new ArrayList<>();
        for (String label : labels()) {
            String state = downloads.describe(label);
            if (state != null) steps.add(label + ": " + state);
        }
        return steps.isEmpty() ? "Haru ist nicht auf dem Rechner (" + offer().download() + ")"
                : String.join("; ", steps);
    }

    @Override
    public boolean speaksGivenText() {
        return false;
    }

    /**
     * Starts speech.cpp with the model on the graphics card and begins the conversation. One conversation at a
     * time: the model is several gigabytes of graphics memory.
     */
    @Override
    public Conversation begin(Opening opening) throws IOException, InterruptedException {
        Path file = model.checked();
        if (!runtime.installed() || file == null) {
            throw new IOException("Haru ist noch nicht vollständig geladen und geprüft.");
        }
        if (opening.maxSeconds() <= 0 || opening.maxSeconds() > 3600) {
            throw new IOException("Die Höchstdauer liegt zwischen 1 und 3600 Sekunden, nicht bei "
                    + opening.maxSeconds() + ".");
        }
        if (opening.reference() != null && !Files.isRegularFile(opening.reference())) {
            throw new IOException("Die Referenzaufnahme gibt es nicht: " + opening.reference());
        }
        SpeechCppWorker worker;
        synchronized (this) {
            if (running != null) throw new IOException("Haru führt schon ein Gespräch.");
            Path log = folder.resolve("protokolle").resolve("speech-cpp-"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".log");
            starting = Thread.currentThread();
            try {
                // The graphics card and nothing else unless the property says so: a conversation that silently
                // ran on the processor would be far too slow to be one. The worker reserves the conversation's
                // memory for its longest duration when it warms up, so it is told that duration at its start.
                worker = starter.start(onCard(opening.maxSeconds()), runtime.program(), file,
                        System.getProperty(DEVICE_PROPERTY, "gpu"),
                        List.of("--max-seconds", Integer.toString(opening.maxSeconds())), log);
                running = worker;
            } catch (SpeechCppWorker.Failure failure) {
                throw explained(failure, opening.maxSeconds());
            } finally {
                starting = null;
            }
        }
        try {
            return new Talk(worker, opening);
        } catch (IOException | InterruptedException | RuntimeException failed) {
            end(worker);
            throw failed;
        }
    }

    /** What speech.cpp refused, said for a conversation. */
    private static IOException explained(SpeechCppWorker.Failure failure, int maxSeconds) {
        String own = failure.getMessage();
        String cause = own.contains("(speech.cpp: ") ? " " + own.substring(own.indexOf("(speech.cpp: ")) : "";
        if ("out_of_memory".equals(failure.code())) {
            return new IOException("Der Grafikspeicher reicht für ein Gespräch von " + maxSeconds
                    + " Sekunden nicht. Die Obergrenze wurde nicht gesenkt." + cause);
        }
        if ("out_of_range".equals(failure.code()) && "max_seconds".equals(failure.option())) {
            return new IOException("Das Gespräch hat die eingestellte Höchstdauer von " + maxSeconds
                    + " Sekunden erreicht.");
        }
        return failure;
    }

    private void end(SpeechCppWorker worker) {
        worker.close();
        synchronized (this) {
            if (running == worker) running = null;
        }
    }

    /** One conversation over the worker's dialogue messages (speech.cpp, {@code docs/worker.md}). */
    private final class Talk implements Conversation {
        private final SpeechCppWorker worker;
        private final int rate;
        private final int frameSamples;
        private final String device;
        private final int maxSeconds;
        private final Frame first;
        private volatile boolean muted;
        private int sent;

        Talk(SpeechCppWorker worker, Opening opening) throws IOException, InterruptedException {
            this.worker = worker;
            this.maxSeconds = opening.maxSeconds();
            JsonObject information = worker.model();
            if (!"dialogue".equals(SpeechCppWorker.text(information, "task")) || !information.has("frame_samples")) {
                throw new IOException("Die Modelldatei ist kein Gesprächsmodell.");
            }
            rate = information.get("sample_rate").getAsInt();
            frameSamples = information.get("frame_samples").getAsInt();
            device = SpeechCppWorker.text(information, "device");
            if (opening.reference() != null) addVoice(opening.reference());
            JsonObject request = new JsonObject();
            request.addProperty("type", "dialogue");
            request.addProperty("id", CONVERSATION);
            request.addProperty("sample_rate", rate);
            request.addProperty("language", opening.language());
            request.addProperty("max_seconds", opening.maxSeconds());
            if (opening.reference() != null) request.addProperty("voice", VOICE);
            Card card = opening.card();
            if (card != null) {
                add(request, "name", card.name());
                add(request, "persona", card.persona());
                add(request, "gender", card.gender());
                add(request, "backchannel", card.backchannel());
                add(request, "other_name", card.otherName());
                add(request, "relationship", card.relationship());
                add(request, "situation", card.situation());
            }
            worker.send(request);
            // The start runs the card and the voice as a prompt before the first frame.
            first = frame(120, "Haru hat nach zwei Minuten noch nicht begonnen.");
        }

        private static void add(JsonObject request, String option, String value) {
            if (value != null && !value.isBlank()) request.addProperty(option, value.strip());
        }

        /** Gives the model the recording whose voice it takes over; encoding it takes a few seconds. */
        private void addVoice(Path recording) throws IOException, InterruptedException {
            JsonObject request = new JsonObject();
            request.addProperty("type", "add_voice");
            request.addProperty("id", VOICE);
            request.addProperty("name", VOICE);
            request.addProperty("path", recording.toAbsolutePath().toString());
            worker.send(request);
            JsonObject answer = worker.next(300, "Die Referenzaufnahme war nach fünf Minuten noch nicht verarbeitet.");
            if (!"end".equals(SpeechCppWorker.text(answer, "type"))) {
                throw new IOException("Die Referenzaufnahme ließ sich nicht verwenden. " + (answer.has("error")
                        ? SpeechCppWorker.failure(answer.getAsJsonObject("error")).getMessage() : ""));
            }
        }

        private Frame frame(int seconds, String late) throws IOException, InterruptedException {
            JsonObject answer = worker.next(seconds, late);
            String type = SpeechCppWorker.text(answer, "type");
            if ("chunk".equals(type)) {
                return new Frame(SpeechCppWorker.decode(SpeechCppWorker.text(answer, "pcm")),
                        SpeechCppWorker.text(answer, "text"), true);
            }
            if ("error".equals(type)) {
                throw explained(SpeechCppWorker.failure(answer.getAsJsonObject("error")), maxSeconds);
            }
            throw new IOException("speech.cpp beendete das Gespräch mit „" + type + "“.");
        }

        @Override
        public int rate() {
            return rate;
        }

        @Override
        public int frameSamples() {
            return frameSamples;
        }

        @Override
        public String device() {
            return device;
        }

        @Override
        public Frame first() {
            return heard(first);
        }

        @Override
        public Frame hear(float[] microphone) throws IOException, InterruptedException {
            if (microphone.length != frameSamples) {
                throw new IllegalArgumentException("Ein Takt hat " + frameSamples + " Abtastwerte, nicht "
                        + microphone.length);
            }
            JsonObject chunk = new JsonObject();
            chunk.addProperty("type", "chunk");
            chunk.addProperty("id", CONVERSATION);
            chunk.addProperty("seq", sent++);
            chunk.addProperty("pcm", SpeechCppWorker.encode(microphone));
            worker.send(chunk);
            return heard(frame(30, "Haru antwortet seit 30 Sekunden nicht mehr."));
        }

        /** Muted, the model still speaks into its own memory; only its sound does not leave this class. */
        private Frame heard(Frame frame) {
            return muted ? new Frame(new float[frame.sound().length], frame.text(), false) : frame;
        }

        @Override
        public void mute(boolean muted) {
            this.muted = muted;
        }

        @Override
        public boolean muted() {
            return muted;
        }

        @Override
        public void close() {
            end(worker);
        }
    }

    /**
     * Ends what this voice is doing: fetching, loading the model, a conversation. A {@link #begin} that is still
     * loading the model ends with an {@link InterruptedException}.
     */
    @Override
    public void close() {
        cancel();
        Thread loading = starting;
        if (loading != null) loading.interrupt();
        SpeechCppWorker worker = running;
        if (worker != null) end(worker);
    }

    private static String gigabytes(long bytes) {
        return String.format(Locale.GERMANY, "%.1f GB", bytes / 1_000_000_000.0);
    }
}
