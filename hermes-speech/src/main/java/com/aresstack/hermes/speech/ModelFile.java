package com.aresstack.hermes.speech;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * One model file from Hugging Face in one fixed version: fetched with {@link HuggingFace} and {@link Downloads}
 * and used only after its SHA-256 has been checked. What is on the machine already is used instead of fetched: the
 * file in this folder, or the one speech.cpp fetched itself. A note beside the file says that it passed the check,
 * so the gigabytes are read once and not at every start.
 */
final class ModelFile {
    /**
     * @param model    the repository on Hugging Face, {@code owner/name}
     * @param revision the commit the file is taken from
     * @param file     the file in that repository
     */
    record Pin(String model, String revision, String file, long size, String sha256) {
    }

    private final Path folder;
    private final Pin pin;
    private final Downloads downloads;
    private final HuggingFace huggingFace;

    ModelFile(Path folder, Pin pin, Downloads downloads, HuggingFace huggingFace) {
        this.folder = folder.toAbsolutePath().normalize();
        this.pin = pin;
        this.downloads = downloads;
        this.huggingFace = huggingFace;
    }

    Pin pin() {
        return pin;
    }

    private Path own() {
        return folder.resolve(pin.file());
    }

    /** Where speech.cpp keeps the same file when the user fetched it with speech.cpp itself. */
    private Path foreign() {
        String local = System.getenv("LOCALAPPDATA");
        Path cache = local != null && !local.isBlank() ? Path.of(local, "speech.cpp", "models")
                : Path.of(System.getProperty("user.home"), ".cache", "speech.cpp", "models");
        return cache.resolve(pin.model().replace("/", "--")).resolve(pin.sha256()).resolve(pin.file());
    }

    /** Names the file that passed the check, with its size and time. */
    private Path note() {
        return folder.resolve(pin.file() + ".geprueft");
    }

    /** The file that has passed its check, or null when there is none. */
    Path checked() {
        try {
            if (!Files.isRegularFile(note())) return null;
            List<String> lines = Files.readAllLines(note(), StandardCharsets.UTF_8);
            if (lines.size() < 4 || !pin.sha256().equals(lines.get(1))) return null;
            Path file = Path.of(lines.get(0));
            if (!Files.isRegularFile(file) || Files.size(file) != Long.parseLong(lines.get(2))
                    || Files.getLastModifiedTime(file).toMillis() != Long.parseLong(lines.get(3))) {
                return null;
            }
            return file;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** What {@link #fetch} would still fetch, in bytes. */
    long missingBytes() {
        if (checked() != null || Files.isRegularFile(own()) || Files.isRegularFile(foreign())) return 0;
        Path part = own().resolveSibling(pin.file() + ".part");
        try {
            return Math.max(0, pin.size() - (Files.isRegularFile(part) ? Files.size(part) : 0));
        } catch (IOException unreadable) {
            return pin.size();
        }
    }

    /** Where it comes from, in which version and with which checksum, in the user's language. */
    String origin(String title) {
        return "Modell: " + pin.file() + " (" + title + ")\n"
                + "  Quelle: https://huggingface.co/" + pin.model() + ", Revision " + pin.revision() + "\n"
                + "  Größe: " + String.format(Locale.GERMANY, "%.1f GB", pin.size() / 1_000_000_000.0) + "\n"
                + "  SHA-256: " + pin.sha256();
    }

    /**
     * Fetches the file when it is not on the machine and checks it; does nothing when that has been done.
     *
     * @param download the label the download's progress is under
     * @param check    the label the check's progress is under
     * @return the checked file
     * @throws InterruptedException when a label was cancelled
     * @throws IOException          when it could not be fetched or is not the fixed file; an own file is discarded
     */
    Path fetch(String download, String check) throws Exception {
        Path file = checked();
        if (file == null) {
            file = Files.isRegularFile(own()) ? own() : Files.isRegularFile(foreign()) ? foreign() : null;
            if (file == null) {
                List<Downloads.File> files = huggingFace.downloads(pin.model(), pin.revision(),
                        List.of(new HuggingFace.Entry(pin.file(), pin.size())), folder);
                if (!downloads.fetchNow(download, files, pin.size())) {
                    if (downloads.cancelled(download)) throw new InterruptedException();
                    throw new IOException(downloads.state(download) == null ? "nicht geladen"
                            : downloads.state(download).error());
                }
                file = own();
            }
            downloads.finished(download, Files.size(file));
            check(file, check);
        } else {
            downloads.finished(download, Files.size(file));
        }
        downloads.finished(check, Files.size(file));
        return file;
    }

    /** Reads the whole file once and notes that it is the fixed one; a wrong file is discarded. */
    private void check(Path file, String label) throws Exception {
        long size = Files.size(file);
        String found = size == pin.size() ? sha256(file, label, downloads) : "";
        if (!pin.sha256().equals(found)) {
            // A file of another program is not Hermes's to delete; it is only not used.
            boolean own = file.equals(own());
            if (own) Files.deleteIfExists(file);
            throw new IOException(size != pin.size()
                    ? pin.file() + " hat " + size + " Bytes statt " + pin.size()
                    + (own ? ", die Datei wurde verworfen." : ".")
                    : pin.file() + ": Die Prüfsumme stimmt nicht" + (own ? ", die Datei wurde verworfen." : "."));
        }
        Files.createDirectories(folder);
        Files.write(note(), List.of(file.toString(), pin.sha256(), Long.toString(size),
                Long.toString(Files.getLastModifiedTime(file).toMillis())), StandardCharsets.UTF_8);
    }

    /** A file's SHA-256, shown as progress under the label and stopped when the label is cancelled. */
    static String sha256(Path file, String label, Downloads downloads) throws Exception {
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
}
