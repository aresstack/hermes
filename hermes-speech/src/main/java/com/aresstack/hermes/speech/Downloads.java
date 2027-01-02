package com.aresstack.hermes.speech;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Fetches model files Hermes needs once, in the background, and can say how far it is. A file appears under its final
 * name only when it is complete; an interrupted download leaves a {@code .part} file. The next start replaces it,
 * or goes on where it ended when the source never changes ({@link File#unchanging()}).
 *
 * <p>The folders belong to all programs that use this library. What two of them want at the same time is fetched
 * once: the second one waits and shows how far the first one is.</p>
 */
public final class Downloads {
    /**
     * One file to fetch.
     *
     * @param unchanging the source gives the same bytes for ever, e.g. one fixed version whose checksum the caller
     *                   checks afterwards: a download that was interrupted is continued instead of begun again,
     *                   and one that breaks off is taken up a few times by itself
     */
    public record File(URI source, Path target, boolean unchanging) {
        public File(URI source, Path target) {
            this(source, target, false);
        }
    }

    /** How often a broken transfer from an unchanging source is taken up again before it counts as failed. */
    private static final int RETRIES = 4;

    private record Job(String label, long done, long total, String error, boolean finished) {
    }

    /** How far one download is, for a program that shows it; {@code total} is -1 while it is unknown. */
    public record State(long done, long total, String error, boolean finished) {
    }

    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final java.util.Set<String> cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20)).build();

    /** Starts fetching the missing files of one model; a second call for a running or finished label does nothing. */
    public void start(String label, List<File> files) {
        List<File> missing = new ArrayList<>();
        for (File file : files) if (!Files.isRegularFile(file.target())) missing.add(file);
        synchronized (jobs) {
            Job known = jobs.get(label);
            if (missing.isEmpty() || (known != null && known.error() == null)) return;
            cancelled.remove(label);
            jobs.put(label, new Job(label, 0, -1, null, false));
        }
        Thread worker = new Thread(() -> fetch(label, missing, -1), "hermes-download-" + label);
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Fetches the missing files now and returns when they are there; false when a download failed (the reason is
     * in {@link #describe(String)}). For callers that have to do something with the files afterwards.
     */
    public boolean fetchNow(String label, List<File> files) {
        return fetchNow(label, files, -1);
    }

    /**
     * As {@link #fetchNow(String, List)}, for many files whose sizes are known beforehand, so the progress counts
     * towards the whole from the first file on.
     *
     * @param missingBytes the size of the files that are not there yet, or -1 when unknown
     */
    public boolean fetchNow(String label, List<File> files, long missingBytes) {
        List<File> missing = new ArrayList<>();
        for (File file : files) if (!Files.isRegularFile(file.target())) missing.add(file);
        if (missing.isEmpty()) return true;
        cancelled.remove(label);
        report(label, 0, missingBytes, null, false);
        return fetch(label, missing, missingBytes);
    }

    private boolean fetch(String label, List<File> files, long whole) {
        long done = 0;
        try {
            for (File file : files) {
                Path part = file.target().resolveSibling(file.target().getFileName() + ".part");
                Path lock = file.target().resolveSibling(file.target().getFileName() + ".lock");
                try (MachineLock turn = turn(label, lock, part, done, whole)) {
                    if (!Files.isRegularFile(file.target())) {
                        complete(label, file, part, done, whole);
                        Files.move(part, file.target(), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                done += Files.size(file.target());
                // Nobody waits any more for a file that is there.
                remove(lock);
            }
            report(label, done, done, null, true);
            return true;
        } catch (IOException | RuntimeException failed) {
            report(label, done, -1, failed.getMessage() == null ? failed.toString() : failed.getMessage(), true);
        } catch (InterruptedException interrupted) {
            if (!cancelled.contains(label)) Thread.currentThread().interrupt();
            report(label, done, -1, "abgebrochen", true);
        }
        return false;
    }

    /**
     * The turn to write into a folder that all programs share, e.g. to fetch and unpack a program there. Whoever
     * gets it looks first whether somebody else has done the work meanwhile.
     *
     * @throws InterruptedException when the label was cancelled before it was this program's turn
     */
    MachineLock turn(String label, Path folder) throws IOException, InterruptedException {
        return turn(label, folder.resolve("einrichten.lock"), null, 0, -1);
    }

    /** @param part what another program is writing meanwhile, for the progress; or null */
    private MachineLock turn(String label, Path lock, Path part, long done, long whole)
            throws IOException, InterruptedException {
        while (true) {
            MachineLock turn = MachineLock.take(lock, Duration.ofSeconds(1));
            if (turn != null) return turn;
            if (cancelled.contains(label)) throw new InterruptedException();
            if (part != null) report(label, done + size(part), whole, null, false);
        }
    }

    /** A file's size, 0 while there is none. */
    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException notThere) {
            return 0;
        }
    }

    private static void remove(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException inUse) {
            // It is empty and does no harm.
        }
    }

    /** Fetches one file into its {@code .part}, in several goes where the source never changes. */
    private void complete(String label, File file, Path part, long done, long whole)
            throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            long before = size(part);
            try {
                transfer(label, file, part, done, whole);
                return;
            } catch (Refused refused) {
                throw refused;
            } catch (IOException broken) {
                // Only where going on is safe, and only while each attempt brings something.
                long now = size(part);
                if (!file.unchanging() || cancelled.contains(label)) throw broken;
                if (now <= before && attempt >= RETRIES) throw broken;
                if (now > before) attempt = 0;
                Thread.sleep(2_000);
            }
        }
    }

    /** The source answered, and its answer is no: asking again changes nothing. */
    private static final class Refused extends IOException {
        Refused(String message) {
            super(message);
        }
    }

    /**
     * Writes one file into its {@code .part}, from the start or, for an unchanging source, from where an earlier
     * transfer ended.
     *
     * @param done  the bytes of the files before this one
     * @param whole the bytes of all files of the label, or -1 when unknown
     */
    private void transfer(String label, File file, Path part, long done, long whole)
            throws IOException, InterruptedException {
        long have = file.unchanging() ? size(part) : 0;
        HttpResponse<InputStream> response = ask(file, have);
        if (have > 0 && response.statusCode() == 416) {
            // The part is as long as the file or longer, so it is not what the source has: begin again.
            response.body().close();
            have = 0;
            response = ask(file, 0);
        }
        int status = response.statusCode();
        if (status != 200 && !(status == 206 && have > 0)) {
            response.body().close();
            throw new Refused(status == 401 || status == 403
                    ? "Die Quelle verlangt eine Anmeldung (HTTP " + status + "). Hermes meldet sich dort nicht an: "
                    + file.source()
                    : "HTTP " + status + " für " + file.source());
        }
        // A source that ignores the wish for the rest sends the whole file again.
        if (status == 200) have = 0;
        long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
        long total = whole > 0 ? whole : length < 0 ? -1 : done + have + length;
        try (InputStream in = response.body();
             OutputStream out = have > 0
                     ? Files.newOutputStream(part, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
                     : Files.newOutputStream(part)) {
            byte[] buffer = new byte[1 << 16];
            long fileDone = have;
            report(label, done + fileDone, total, null, false);
            for (int read; (read = in.read(buffer)) > 0; ) {
                if (cancelled.contains(label)) throw new InterruptedException();
                out.write(buffer, 0, read);
                fileDone += read;
                report(label, done + fileDone, total, null, false);
            }
            if (length >= 0 && fileDone - have != length) {
                throw new IOException("Die Übertragung brach ab: " + file.source());
            }
        }
    }

    private HttpResponse<InputStream> ask(File file, long from) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(file.source()).header("User-Agent", "hermes").GET();
        if (from > 0) request.header("Range", "bytes=" + from + "-");
        return http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    /** Records a failure that happened after the download, e.g. a checksum that does not match. */
    public void fail(String label, String reason) {
        report(label, 0, -1, reason, true);
    }

    /**
     * Stops the download with this label at its next block; it then counts as failed with "abgebrochen" and can
     * be started again. What was already complete stays on the machine.
     */
    public void cancel(String label) {
        cancelled.add(label);
    }

    /** True once {@link #cancel(String)} was called for the label and it has not been started again. */
    public boolean cancelled(String label) {
        return cancelled.contains(label);
    }

    /**
     * For work that is not a plain file download but shall show up beside them, e.g. a model another program
     * fetches or an environment that is being set up: {@code total} -1 while unknown.
     */
    public void progress(String label, long done, long total) {
        report(label, done, total, null, false);
    }

    /** Marks such work as finished. */
    public void finished(String label, long done) {
        report(label, done, done, null, true);
    }

    /** Clears the cancel mark before such work starts again. */
    public void begin(String label) {
        cancelled.remove(label);
        report(label, 0, -1, null, false);
    }

    /** The state of one label, or null when nothing with it ran in this process. */
    public State state(String label) {
        synchronized (jobs) {
            Job job = jobs.get(label);
            return job == null ? null : new State(job.done(), job.total(), job.error(), job.finished());
        }
    }

    private void report(String label, long done, long total, String error, boolean finished) {
        synchronized (jobs) {
            jobs.put(label, new Job(label, done, total, error, finished));
        }
    }

    /** One line per download that ran or runs in this process; empty when there was none. */
    public String describe() {
        StringBuilder text = new StringBuilder();
        synchronized (jobs) {
            for (Job job : jobs.values()) {
                text.append(text.length() == 0 ? "" : "\n").append(job.label()).append(": ");
                if (job.error() != null) text.append("fehlgeschlagen (").append(job.error()).append(")");
                else if (job.finished()) text.append("geladen (").append(megabytes(job.done())).append(")");
                else text.append("lädt, ").append(megabytes(job.done()))
                            .append(job.total() > 0 ? " von " + megabytes(job.total()) : "");
            }
        }
        return text.toString();
    }

    /** The state of one label in a few words, or {@code null} when it never started here. */
    public String describe(String label) {
        for (String line : describe().split("\n")) {
            if (line.startsWith(label + ": ")) return line.substring(label.length() + 2);
        }
        return null;
    }

    private static String megabytes(long bytes) {
        return String.format(Locale.GERMANY, "%,d MB", bytes / (1024 * 1024));
    }
}
