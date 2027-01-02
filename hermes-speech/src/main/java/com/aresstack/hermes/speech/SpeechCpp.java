package com.aresstack.hermes.speech;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * speech.cpp (nyosegawa, MIT): the program that computes a speech model from one GGUF file on the graphics card,
 * with Vulkan under Windows. Hermes uses one fixed release of it, fetched from the project's releases on GitHub
 * when the user asks for a voice that needs it, and unpacked only after its SHA-256 has been checked.
 *
 * <p>Which model it computes is the caller's ({@link ModelFile}, {@link SpeechCppWorker}); Haru is the first.</p>
 */
final class SpeechCpp {
    /**
     * One release archive.
     *
     * @param sha256  as the release's {@code SHA256SUMS} names it
     * @param program the executable inside the archive
     */
    record Release(String version, String archive, String sha256, long size, String program) {
        /** speech.cpp 0.21.0 of 01.01.2027 (tag commit 438ef299): Vulkan under Windows, the processor elsewhere. */
        static Release here() {
            String origin = "https://github.com/nyosegawa/speech.cpp/releases/download/v0.21.0/";
            return System.getProperty("os.name", "").startsWith("Windows")
                    ? new Release("0.21.0", origin + "speech-0.21.0-windows-x64-vulkan.zip",
                    "1859732d6be42b0856af00b8bf1d7b8609a25822f8f7bfb357dd0a5e830e1945", 21_647_148L, "speech.exe")
                    : new Release("0.21.0", origin + "speech-0.21.0-linux-x64-cpu.zip",
                    "a73615c7219e5926743d4eea4336ddf067781f3aa94a6595168451b4c0f8c691", 8_044_654L, "speech");
        }
    }

    private final Path folder;
    private final Release release;
    private final Downloads downloads;

    /** @param folder where the releases lie, each in a folder named by its version */
    SpeechCpp(Path folder, Downloads downloads) {
        this(folder, downloads, Release.here());
    }

    SpeechCpp(Path folder, Downloads downloads, Release release) {
        this.folder = folder.toAbsolutePath().normalize();
        this.downloads = downloads;
        this.release = release;
    }

    Release release() {
        return release;
    }

    private Path home() {
        return folder.resolve(release.version());
    }

    /** The executable. */
    Path program() {
        return home().resolve(release.program());
    }

    /** Written when the archive has passed its check and is unpacked; holds the checksum it passed. */
    private Path complete() {
        return home().resolve(".vollstaendig");
    }

    boolean installed() {
        try {
            return Files.isRegularFile(program()) && Files.isRegularFile(complete())
                    && release.sha256().equals(Files.readString(complete(), StandardCharsets.UTF_8).strip());
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** What {@link #fetch} would still fetch, in bytes. */
    long missingBytes() {
        return installed() ? 0 : release.size();
    }

    /** Where it comes from, in which version and with which checksum, in the user's language. */
    String origin() {
        return "Laufzeit: speech.cpp " + release.version() + " (nyosegawa, MIT)\n"
                + "  Quelle: " + release.archive() + "\n"
                + "  Größe: " + String.format(Locale.GERMANY, "%,d MB", Math.round(release.size() / 1_000_000.0)) + "\n"
                + "  SHA-256: " + release.sha256();
    }

    /**
     * Fetches the archive, checks it and unpacks it; does nothing when that has been done. The progress is under
     * the label.
     *
     * @throws InterruptedException when the label was cancelled
     * @throws IOException          when it could not be fetched or is not the fixed release; the archive is discarded
     */
    void fetch(String label) throws Exception {
        if (!installed()) {
            try (MachineLock turn = downloads.turn(label, folder)) {
                if (!installed()) fetchAndUnpack(label);
            }
        }
        downloads.finished(label, release.size());
    }

    private void fetchAndUnpack(String label) throws Exception {
        Path archive = folder.resolve(release.archive().substring(release.archive().lastIndexOf('/') + 1));
        if (!downloads.fetchNow(label, List.of(new Downloads.File(URI.create(release.archive()), archive, true)),
                release.size())) {
            if (downloads.cancelled(label)) throw new InterruptedException();
            throw new IOException("speech.cpp ließ sich nicht laden: " + downloads.describe(label));
        }
        if (!release.sha256().equals(ModelFile.sha256(archive, label, downloads))) {
            Files.deleteIfExists(archive);
            throw new IOException("speech.cpp: Die Prüfsumme stimmt nicht, die Datei wurde verworfen.");
        }
        GpuWhisper.unpack(archive, home());
        program().toFile().setExecutable(true);
        Files.writeString(complete(), release.sha256(), StandardCharsets.UTF_8);
        Files.deleteIfExists(archive);
    }
}
