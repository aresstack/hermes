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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Fetches model files Hermes needs once, in the background, and can say how far it is. A file appears under its final
 * name only when it is complete; an interrupted download leaves a {@code .part} file that the next start replaces.
 */
public final class Downloads {
    /** One file to fetch. */
    public record File(URI source, Path target) {
    }

    private record Job(String label, long done, long total, String error, boolean finished) {
    }

    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20)).build();

    /** Starts fetching the missing files of one model; a second call for a running or finished label does nothing. */
    public void start(String label, List<File> files) {
        List<File> missing = new ArrayList<>();
        for (File file : files) if (!Files.isRegularFile(file.target())) missing.add(file);
        synchronized (jobs) {
            Job known = jobs.get(label);
            if (missing.isEmpty() || (known != null && known.error() == null)) return;
            jobs.put(label, new Job(label, 0, -1, null, false));
        }
        Thread worker = new Thread(() -> fetch(label, missing), "hermes-download-" + label);
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Fetches the missing files now and returns when they are there; false when a download failed (the reason is
     * in {@link #describe(String)}). For callers that have to do something with the files afterwards.
     */
    public boolean fetchNow(String label, List<File> files) {
        List<File> missing = new ArrayList<>();
        for (File file : files) if (!Files.isRegularFile(file.target())) missing.add(file);
        if (missing.isEmpty()) return true;
        report(label, 0, -1, null, false);
        return fetch(label, missing);
    }

    private boolean fetch(String label, List<File> files) {
        long done = 0;
        try {
            for (File file : files) {
                Files.createDirectories(file.target().getParent());
                Path part = file.target().resolveSibling(file.target().getFileName() + ".part");
                HttpResponse<InputStream> response = http.send(HttpRequest.newBuilder(file.source())
                        .header("User-Agent", "hermes").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() != 200) {
                    response.body().close();
                    throw new IOException("HTTP " + response.statusCode() + " für " + file.source());
                }
                long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
                try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(part)) {
                    byte[] buffer = new byte[1 << 16];
                    long fileDone = 0;
                    for (int read; (read = in.read(buffer)) > 0; ) {
                        out.write(buffer, 0, read);
                        fileDone += read;
                        report(label, done + fileDone, length < 0 ? -1 : done + length, null, false);
                    }
                    done += fileDone;
                }
                Files.move(part, file.target(), StandardCopyOption.REPLACE_EXISTING);
            }
            report(label, done, done, null, true);
            return true;
        } catch (IOException | RuntimeException failed) {
            report(label, done, -1, failed.getMessage() == null ? failed.toString() : failed.getMessage(), true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            report(label, done, -1, "abgebrochen", true);
        }
        return false;
    }

    /** Records a failure that happened after the download, e.g. a checksum that does not match. */
    public void fail(String label, String reason) {
        report(label, 0, -1, reason, true);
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
