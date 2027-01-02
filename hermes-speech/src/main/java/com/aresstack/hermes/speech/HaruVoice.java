package com.aresstack.hermes.speech;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Haru-4B (higurashi-ai, Apache 2.0): a model that listens and speaks at the same time, a frame of 133 ms at
 * 24 kHz at a time, in nine languages. It is computed on the graphics card by speech.cpp (nyosegawa, MIT), whose
 * worker Hermes starts for one conversation and ends with it, which frees the graphics memory.
 *
 * <p>Haru is a base model: it holds a conversation, but it is no source of facts and does not follow instructions
 * as an assistant does. It cannot speak a given text word for word.</p>
 *
 * <p>Runtime and model are fetched only when the user asks ({@link #install()}), each in one fixed version and
 * used only after its SHA-256 has been checked. They lie in a folder the user can choose ({@link #place}), so a
 * model of several gigabytes need not be on the system drive.</p>
 */
public final class HaruVoice implements ConversationVoice {
    /**
     * What is fetched, from where, and what it must be.
     *
     * @param runtime        speech.cpp's release archive
     * @param runtimeSha256  as the release's SHA256SUMS names it
     * @param runtimeVersion the release
     * @param program        the executable inside the archive
     * @param model          the repository on Hugging Face
     * @param revision       the commit the model is taken from
     * @param file           the model file in that repository
     */
    record Pins(String runtime, String runtimeSha256, long runtimeSize, String runtimeVersion, String program,
                String model, String revision, String file, long size, String sha256) {
        /** speech.cpp 0.21.0 of 01.01.2027 (tag commit 438ef299) and the 8-bit model its catalogue names. */
        static Pins here() {
            boolean windows = System.getProperty("os.name", "").startsWith("Windows");
            String release = "https://github.com/nyosegawa/speech.cpp/releases/download/v0.21.0/";
            return new Pins(
                    release + (windows ? "speech-0.21.0-windows-x64-vulkan.zip" : "speech-0.21.0-linux-x64-cpu.zip"),
                    windows ? "1859732d6be42b0856af00b8bf1d7b8609a25822f8f7bfb357dd0a5e830e1945"
                            : "a73615c7219e5926743d4eea4336ddf067781f3aa94a6595168451b4c0f8c691",
                    windows ? 21_647_148L : 8044654L, "0.21.0", windows ? "speech.exe" : "speech",
                    "sakasegawa/Haru-4B-GGUF", "fc026182f7bbfaa0400b2d44358a5e9e327b957f", "Haru-4B-Q8_0.gguf",
                    6_623_102_720L, "c372a527e63ca4251429a48863535b8bca03ebd6f414bbf31f28a9d175349934");
        }
    }

    /** The system property that names the device for speech.cpp; without it the graphics card, and nothing else. */
    static final String DEVICE_PROPERTY = "hermes.haru.device";
    /** The frame Haru computes in: 3200 samples at 24 kHz, 133 ms. */
    public static final int RATE = 24_000;
    public static final int FRAME_SAMPLES = 3_200;

    private final Path folder;
    private final Downloads downloads;
    private final HuggingFace huggingFace;
    private final Pins pins;
    private volatile boolean installing;
    private volatile HaruWorker running;

    /**
     * @param folder where runtime, model and the conversations' recordings lie, see {@link #place(Path)}
     */
    public HaruVoice(Path folder, Downloads downloads) {
        this(folder, downloads, new HuggingFace(), Pins.here());
    }

    HaruVoice(Path folder, Downloads downloads, HuggingFace huggingFace, Pins pins) {
        this.folder = folder.toAbsolutePath().normalize();
        this.downloads = downloads;
        this.huggingFace = huggingFace;
        this.pins = pins;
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
        return new Generator.Offer("Haru-4B", gigabytes(pins.size()) + " Modell und "
                + megabytes(pins.runtimeSize()) + " Laufzeit", "etwa 7 GB", "Apache 2.0, Laufzeit MIT");
    }

    @Override
    public String origin() {
        return "Laufzeit: speech.cpp " + pins.runtimeVersion() + " (nyosegawa, MIT)\n"
                + "  Quelle: " + pins.runtime() + "\n"
                + "  Größe: " + megabytes(pins.runtimeSize()) + "\n"
                + "  SHA-256: " + pins.runtimeSha256() + "\n"
                + "Modell: " + pins.file() + " (Haru-4B von higurashi-ai, Apache 2.0, 8-Bit-Fassung)\n"
                + "  Quelle: https://huggingface.co/" + pins.model() + ", Revision " + pins.revision() + "\n"
                + "  Größe: " + gigabytes(pins.size()) + "\n"
                + "  SHA-256: " + pins.sha256() + "\n"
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

    private Path runtimeFolder() {
        return folder.resolve("speech.cpp").resolve(pins.runtimeVersion());
    }

    /** speech.cpp's executable. */
    Path program() {
        return runtimeFolder().resolve(pins.program());
    }

    /** Written when the archive has passed its check and is unpacked; holds the checksum it passed. */
    private Path runtimeComplete() {
        return runtimeFolder().resolve(".vollstaendig");
    }

    boolean runtimeInstalled() {
        try {
            return Files.isRegularFile(program()) && Files.isRegularFile(runtimeComplete())
                    && pins.runtimeSha256().equals(Files.readString(runtimeComplete(), StandardCharsets.UTF_8).strip());
        } catch (IOException unreadable) {
            return false;
        }
    }

    private Path ownModel() {
        return folder.resolve("modelle").resolve(pins.file());
    }

    /** Where speech.cpp keeps the same file when the user fetched it with speech.cpp itself. */
    private Path foreignModel() {
        String local = System.getenv("LOCALAPPDATA");
        Path cache = local != null && !local.isBlank() ? Path.of(local, "speech.cpp", "models")
                : Path.of(System.getProperty("user.home"), ".cache", "speech.cpp", "models");
        return cache.resolve(pins.model().replace("/", "--")).resolve(pins.sha256()).resolve(pins.file());
    }

    /** Names the file that passed the check, with its size and time, so that it is not read again at every start. */
    private Path checked() {
        return folder.resolve("modelle").resolve(pins.file() + ".geprueft");
    }

    /** The model file that has passed its check, or null when there is none. */
    Path model() {
        try {
            if (!Files.isRegularFile(checked())) return null;
            List<String> note = Files.readAllLines(checked(), StandardCharsets.UTF_8);
            if (note.size() < 4 || !pins.sha256().equals(note.get(1))) return null;
            Path file = Path.of(note.get(0));
            if (!Files.isRegularFile(file) || Files.size(file) != Long.parseLong(note.get(2))
                    || Files.getLastModifiedTime(file).toMillis() != Long.parseLong(note.get(3))) {
                return null;
            }
            return file;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    @Override
    public boolean installed() {
        return runtimeInstalled() && model() != null;
    }

    @Override
    public long missingBytes() {
        long missing = runtimeInstalled() ? 0 : pins.runtimeSize();
        if (model() != null || Files.isRegularFile(ownModel()) || Files.isRegularFile(foreignModel())) return missing;
        Path part = ownModel().resolveSibling(pins.file() + ".part");
        try {
            return missing + Math.max(0, pins.size() - (Files.isRegularFile(part) ? Files.size(part) : 0));
        } catch (IOException unreadable) {
            return missing + pins.size();
        }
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
                if (!runtimeInstalled()) fetchRuntime();
                downloads.finished(runtimeLabel(), pins.runtimeSize());
                step = modelLabel();
                Path file = model();
                if (file == null) {
                    // What is on the machine already is used: the own file, or the one speech.cpp fetched itself.
                    file = Files.isRegularFile(ownModel()) ? ownModel()
                            : Files.isRegularFile(foreignModel()) ? foreignModel() : null;
                    if (file == null) {
                        List<Downloads.File> files = huggingFace.downloads(pins.model(), pins.revision(),
                                List.of(new HuggingFace.Entry(pins.file(), pins.size())), ownModel().getParent());
                        if (!downloads.fetchNow(modelLabel(), files, pins.size())) {
                            downloads.fail(checkLabel(), downloads.cancelled(modelLabel()) ? "abgebrochen"
                                    : "das Modell fehlt noch");
                            return;
                        }
                        file = ownModel();
                    }
                    downloads.finished(modelLabel(), Files.size(file));
                    step = checkLabel();
                    check(file);
                } else {
                    downloads.finished(modelLabel(), Files.size(file));
                }
                downloads.finished(checkLabel(), Files.size(file));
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

    private void fetchRuntime() throws Exception {
        Path archive = folder.resolve("speech.cpp").resolve(pins.runtime().substring(pins.runtime().lastIndexOf('/') + 1));
        if (!downloads.fetchNow(runtimeLabel(), List.of(new Downloads.File(URI.create(pins.runtime()), archive, true)),
                pins.runtimeSize())) {
            String reason = downloads.describe(runtimeLabel());
            if (downloads.cancelled(runtimeLabel())) throw new InterruptedException();
            throw new IOException("speech.cpp ließ sich nicht laden: " + reason);
        }
        if (!pins.runtimeSha256().equals(sha256(archive, runtimeLabel()))) {
            Files.deleteIfExists(archive);
            throw new IOException("speech.cpp: Die Prüfsumme stimmt nicht, die Datei wurde verworfen.");
        }
        GpuWhisper.unpack(archive, runtimeFolder());
        program().toFile().setExecutable(true);
        Files.writeString(runtimeComplete(), pins.runtimeSha256(), StandardCharsets.UTF_8);
        Files.deleteIfExists(archive);
    }

    /** Reads the whole model file once and notes that it is the one that was fixed; a wrong file is discarded. */
    private void check(Path file) throws Exception {
        long size = Files.size(file);
        String found = size == pins.size() ? sha256(file, checkLabel()) : "";
        if (!pins.sha256().equals(found)) {
            // A file of another program is not Hermes's to delete; it is only not used.
            boolean own = file.equals(ownModel());
            if (own) Files.deleteIfExists(file);
            throw new IOException(size != pins.size()
                    ? "Das Modell hat " + size + " Bytes statt " + pins.size() + (own ? ", die Datei wurde verworfen." : ".")
                    : "Die Prüfsumme des Modells stimmt nicht" + (own ? ", die Datei wurde verworfen." : "."));
        }
        Files.createDirectories(checked().getParent());
        Files.write(checked(), List.of(file.toString(), pins.sha256(), Long.toString(size),
                Long.toString(Files.getLastModifiedTime(file).toMillis())), StandardCharsets.UTF_8);
    }

    /** The file's SHA-256, shown as progress under the label and stopped when the label is cancelled. */
    private String sha256(Path file, String label) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long size = Files.size(file), done = 0;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 20];
            for (int read; (read = in.read(buffer)) > 0; ) {
                if (downloads.cancelled(label)) throw new InterruptedException();
                digest.update(buffer, 0, read);
                done += read;
                downloads.progress(label, done, size);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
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
        Path file = model();
        if (!runtimeInstalled() || file == null) {
            throw new IOException("Haru ist noch nicht vollständig geladen und geprüft.");
        }
        if (opening.maxSeconds() <= 0 || opening.maxSeconds() > 3600) {
            throw new IOException("Die Höchstdauer liegt zwischen 1 und 3600 Sekunden, nicht bei "
                    + opening.maxSeconds() + ".");
        }
        if (opening.reference() != null && !Files.isRegularFile(opening.reference())) {
            throw new IOException("Die Referenzaufnahme gibt es nicht: " + opening.reference());
        }
        HaruWorker worker;
        synchronized (this) {
            if (running != null) throw new IOException("Haru führt schon ein Gespräch.");
            Path log = folder.resolve("protokolle").resolve("speech-cpp-"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".log");
            // The graphics card and nothing else unless the property says so: a conversation that silently ran on
            // the processor would be far too slow to be one.
            worker = HaruWorker.start(program(), file, System.getProperty(DEVICE_PROPERTY, "gpu"),
                    opening.maxSeconds(), log, 600);
            running = worker;
        }
        try {
            if (opening.reference() != null) worker.addVoice(opening.reference());
            return new Talk(worker, worker.open(opening, opening.reference() != null));
        } catch (IOException | InterruptedException | RuntimeException failed) {
            end(worker);
            throw failed;
        }
    }

    private void end(HaruWorker worker) {
        worker.close();
        synchronized (this) {
            if (running == worker) running = null;
        }
    }

    private final class Talk implements Conversation {
        private final HaruWorker worker;
        private final Frame first;
        private volatile boolean muted;

        Talk(HaruWorker worker, Frame first) {
            this.worker = worker;
            this.first = first;
        }

        @Override
        public int rate() {
            return worker.model().rate();
        }

        @Override
        public int frameSamples() {
            return worker.model().frameSamples();
        }

        @Override
        public String device() {
            return worker.model().device();
        }

        @Override
        public Frame first() {
            return heard(first);
        }

        @Override
        public Frame hear(float[] microphone) throws IOException, InterruptedException {
            return heard(worker.step(microphone));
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

    @Override
    public void close() {
        cancel();
        HaruWorker worker = running;
        if (worker != null) end(worker);
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.GERMANY, "%,d MB", Math.round(bytes / 1_000_000.0));
    }

    private static String gigabytes(long bytes) {
        return String.format(Locale.GERMANY, "%.1f GB", bytes / 1_000_000_000.0);
    }
}
