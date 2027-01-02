package com.aresstack.hermes.speech;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Speech recognition on the NVIDIA graphics card: whisper.cpp's own server with its CUDA build, started by Hermes
 * on a loopback port, with the model kept in graphics memory so that an answer takes about as long as it takes to
 * say it. All programs on this computer that use this library share one such server ({@link GraphicsCard}). The
 * program is the official Windows build of one pinned whisper.cpp release, checked against that release's SHA-256
 * before it is unpacked; the model comes from the whisper.cpp collection on Hugging Face.
 */
public final class GpuWhisper implements AutoCloseable {
    /** The pinned build: ggml-org/whisper.cpp, pre-release b5907 of 20.11.2026, CUDA 12.4 for x64. */
    static final String BUILD = "b5907";
    static final String ARCHIVE = "whisper-bin-win-cuda-12.4.0-x64.zip";
    static final String ARCHIVE_SHA256 = "34f872ce724ca1ff0a4afca481853e5ee74250f8cb22153e499f953562846039";
    private static final String RELEASES = "https://github.com/ggml-org/whisper.cpp/releases/download/";
    private static final String MODELS = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/";

    private final Path programs;
    private final Path modelFile;
    private final String model;
    private final String language;
    private final Downloads downloads;
    private final ModelServer server;
    private volatile String problem;

    /**
     * @param home  Hermes' folder; the program goes to {@code whisper-cpp/<build>}, the model to {@code models}
     * @param model whisper.cpp model id such as {@code large-v3} or {@code large-v3-turbo}
     * @param card  the graphics card the model is loaded onto
     */
    public GpuWhisper(Path home, String model, String language, Downloads downloads, GraphicsCard card) {
        this.programs = home.resolve("whisper-cpp").resolve(BUILD);
        this.modelFile = home.resolve("models").resolve("ggml-" + model + ".bin");
        this.model = model;
        this.language = language;
        this.downloads = downloads;
        // The language is part of every request, so programs that listen in different languages share the model.
        this.server = new ModelServer(card, new GraphicsCard.Model("whisper-" + GraphicsCard.Model.id(model),
                "Whisper " + model, megabytes(model), true), programs.resolve("server.log"), Duration.ofMinutes(3),
                this::command, port -> recognise(port, new float[Ear.RATE]));
    }

    /** What the model takes on the card: its file and about 900 MB to compute in (large-v3 measured: 3,846 MB). */
    private static int megabytes(String model) {
        if (model.contains("turbo")) return 2_500;
        return model.startsWith("large") ? 3_900 : model.startsWith("medium") ? 2_400 : 1_500;
    }

    String programLabel() {
        return "whisper.cpp " + BUILD;
    }

    String modelLabel() {
        return "Modell " + model;
    }

    /** Fetches program and model once, in the background, and then loads the model so the first answer is fast. */
    public void install() {
        Thread worker = new Thread(() -> {
            try {
                // Before anything else: what it takes of the card may be what this program's model needs.
                stopLeftOver();
                if (executable() == null) fetchProgram();
                if (executable() == null || !downloads.fetchNow(modelLabel(), List.of(new Downloads.File(
                        URI.create(MODELS + modelFile.getFileName()), modelFile)))) {
                    return;
                }
                problem = null;
                server.ahead();
            } catch (Exception failed) {
                problem = failed.getMessage() == null ? failed.toString() : failed.getMessage();
            }
        }, "hermes-gpu-whisper-install");
        worker.setDaemon(true);
        worker.start();
    }

    /** Fetches and unpacks the program; why that failed is said by the downloads. */
    private void fetchProgram() throws Exception {
        try (MachineLock turn = downloads.turn(programLabel(), programs)) {
            if (executable() != null) return;
            Path archive = programs.resolve(ARCHIVE);
            if (!downloads.fetchNow(programLabel(), List.of(new Downloads.File(
                    URI.create(RELEASES + BUILD + "/" + ARCHIVE), archive)))) {
                return;
            }
            if (ARCHIVE_SHA256.equals(sha256(archive))) unpack(archive, programs);
            else downloads.fail(programLabel(), "Prüfsumme stimmt nicht, Datei verworfen");
            Files.deleteIfExists(archive);
        }
    }

    /** True once program and model are on the machine; the server is started on first use if it is not running. */
    public boolean installed() {
        try {
            return Files.isRegularFile(modelFile) && executable() != null;
        } catch (IOException unreadable) {
            return false;
        }
    }

    /**
     * True once the server runs and has recognised something for this program: the first recognition after a start
     * compiles the CUDA kernels for the card and took 54 s on an RTX 5080, every later one about half a second.
     * Hermes does that first one itself, on silence, so no answer of the user has to wait for it.
     */
    public boolean ready() {
        return server.ready();
    }

    /**
     * As {@link #ready()}, for somebody who is about to speak: when the model is not loaded, because another one
     * needed the card or its process was ended, it is loaded again in the background, for the next time.
     */
    public boolean awake() {
        if (server.ready()) return true;
        if (installed()) server.wake();
        return false;
    }

    /**
     * Says that somebody is being listened to from now on, or no longer: meanwhile the model stays on the graphics
     * card, whatever else would like to have its place, also when nobody is saying anything.
     */
    void listening(boolean on) {
        server.held(on);
    }

    /** One line for the status tool. */
    public String describe() {
        if (installed()) {
            String failed = server.problem() != null ? server.problem() : problem;
            return model + " auf der Grafikkarte (whisper.cpp " + BUILD + ")"
                    + (ready() ? "" : server.loading() ? ", wird gerade geladen" : ", nicht geladen")
                    + (failed == null ? "" : "; letzter Fehler: " + failed);
        }
        StringBuilder text = new StringBuilder(model + " auf der Grafikkarte wird eingerichtet");
        for (String label : new String[]{programLabel(), modelLabel()}) {
            String state = downloads.describe(label);
            if (state != null) text.append("; ").append(label).append(": ").append(state);
        }
        if (problem != null) text.append("; Fehler: ").append(problem);
        return text.toString();
    }

    /**
     * @param audio 16 kHz mono samples in [-1, 1]
     * @throws IOException also when the model is not loaded right now; it is then being loaded again, and the
     *                     recogniser on the processor is quicker than waiting for that
     */
    public synchronized String transcribe(float[] audio) throws IOException, InterruptedException {
        if (!awake()) throw new IOException(server.problem() != null ? server.problem()
                : "Das Modell ist gerade nicht auf der Grafikkarte");
        return recognise(server.port(), audio);
    }

    private String recognise(int port, float[] audio) throws IOException, InterruptedException {
        String boundary = "hermes" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, boundary, "response_format", "json");
        field(body, boundary, "temperature", "0.0");
        field(body, boundary, "language", language);
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(wav(audio));
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        String answer = new String(server.post(port, "/inference", "multipart/form-data; boundary=" + boundary,
                body.toByteArray(), Duration.ofSeconds(180)), StandardCharsets.UTF_8);
        JsonElement parsed = JsonParser.parseString(answer);
        if (!parsed.isJsonObject() || !parsed.getAsJsonObject().has("text")) {
            throw new IOException("whisper.cpp antwortet ohne Text: " + abbreviated(answer));
        }
        return parsed.getAsJsonObject().get("text").getAsString().replaceAll("\\s+", " ").strip();
    }

    private ProcessBuilder command(int port) throws IOException {
        Path executable = executable();
        if (executable == null || !Files.isRegularFile(modelFile)) {
            throw new IOException("whisper.cpp ist noch nicht eingerichtet.");
        }
        return new ProcessBuilder(executable.toString(), "-m", modelFile.toString(), "--host", "127.0.0.1",
                "--port", String.valueOf(port), "-l", language)
                .directory(executable.getParent().toFile())
                .redirectErrorStream(true).redirectOutput(programs.resolve("server.log").toFile());
    }

    /**
     * Until January 2027 each program ran a server of its own and noted it here ({@code server-<program>.pid}).
     * One that such a program left behind is ended; one whose program still runs is that program's.
     */
    private void stopLeftOver() {
        try (Stream<Path> notes = Files.list(programs)) {
            for (Path note : notes.filter(file -> file.getFileName().toString().matches("server-\\d+\\.pid")).toList()) {
                stopLeftOver(note, ProcessHandle.current().pid());
            }
        } catch (IOException | RuntimeException unreadable) {
            // Then there is nothing to stop that Hermes knows of.
        }
    }

    /** @param self this program's process id; its own note is always a left-over of an earlier server */
    static void stopLeftOver(Path note, long self) {
        try {
            String name = note.getFileName().toString();
            long owner = Long.parseLong(name.substring("server-".length(), name.length() - ".pid".length()));
            if (owner != self && ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false)) return;
            long pid = Long.parseLong(Files.readString(note).strip());
            ProcessHandle.of(pid).filter(handle -> handle.info().command()
                            .map(command -> command.toLowerCase(Locale.ROOT).endsWith("whisper-server.exe"))
                            .orElse(false))
                    .ifPresent(ProcessHandle::destroyForcibly);
            Files.deleteIfExists(note);
        } catch (IOException | RuntimeException unreadable) {
            // Left as it is.
        }
    }

    private Path executable() throws IOException {
        if (!Files.isDirectory(programs)) return null;
        try (Stream<Path> files = Files.walk(programs, 4)) {
            return files.filter(file -> file.getFileName().toString().equalsIgnoreCase("whisper-server.exe"))
                    .findFirst().orElse(null);
        }
    }

    static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            for (int read; (read = in.read(buffer)) > 0; ) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static void unpack(Path archive, Path target) throws IOException {
        Path root = target.toAbsolutePath().normalize();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(archive))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                Path file = root.resolve(entry.getName()).normalize();
                if (!file.startsWith(root)) throw new IOException("Archiv verlässt seinen Ordner: " + entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(file);
                } else {
                    Files.createDirectories(file.getParent());
                    Files.copy(zip, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** 16-bit PCM mono WAV at 16 kHz, the format whisper.cpp reads without converting. */
    static byte[] wav(float[] audio) {
        int dataBytes = audio.length * 2;
        ByteBuffer wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        wav.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + dataBytes);
        wav.put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '}).putInt(16);
        wav.putShort((short) 1).putShort((short) 1).putInt(Ear.RATE).putInt(Ear.RATE * 2);
        wav.putShort((short) 2).putShort((short) 16);
        wav.put(new byte[]{'d', 'a', 't', 'a'}).putInt(dataBytes);
        for (float sample : audio) {
            wav.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample * 32767f))));
        }
        return wav.array();
    }

    private static void field(ByteArrayOutputStream body, String boundary, String name, String value)
            throws IOException {
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value
                + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private static String abbreviated(String text) {
        String line = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return line.length() > 300 ? line.substring(0, 300) + "…" : line;
    }

    /** Leaves the model; its server ends when no other program uses it. */
    @Override
    public void close() {
        server.close();
    }
}
