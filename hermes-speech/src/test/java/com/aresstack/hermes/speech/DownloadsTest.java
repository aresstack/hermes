package com.aresstack.hermes.speech;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Downloads against a small server on this machine: what happens to a file that did not come in one piece. */
class DownloadsTest {
    @TempDir
    Path folder;
    private HttpServer server;
    private String origin;
    private final byte[] content = new byte[300_000];
    /** The {@code Range} of every request, empty for a request without one. */
    private final List<String> ranges = new CopyOnWriteArrayList<>();
    private final Downloads downloads = new Downloads();

    @BeforeEach
    void serve() throws Exception {
        for (int i = 0; i < content.length; i++) content[i] = (byte) (i * 7 + i / 251);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Gives the rest of the file when asked for it, as a source of unchanging files does.
        server.createContext("/file", exchange -> {
            String range = note(exchange);
            int from = range.isEmpty() ? 0 : Integer.parseInt(range.substring("bytes=".length(), range.length() - 1));
            if (from >= content.length) {
                exchange.sendResponseHeaders(416, -1);
            } else {
                exchange.sendResponseHeaders(from > 0 ? 206 : 200, content.length - from);
                exchange.getResponseBody().write(content, from, content.length - from);
            }
            exchange.close();
        });
        // Knows nothing of rests: always the whole file.
        server.createContext("/whole", exchange -> {
            note(exchange);
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
            exchange.close();
        });
        server.createContext("/secret", exchange -> {
            note(exchange);
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        // Breaks off in the middle the first time it is asked, and gives what it is asked for afterwards.
        server.createContext("/breaks", exchange -> {
            String range = note(exchange);
            if (ranges.size() == 1) {
                exchange.sendResponseHeaders(200, content.length);
                exchange.getResponseBody().write(content, 0, 100_000);
                exchange.getResponseBody().flush();
                exchange.close();
                return;
            }
            int from = range.isEmpty() ? 0 : Integer.parseInt(range.substring("bytes=".length(), range.length() - 1));
            exchange.sendResponseHeaders(from > 0 ? 206 : 200, content.length - from);
            exchange.getResponseBody().write(content, from, content.length - from);
            exchange.close();
        });
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String note(HttpExchange exchange) {
        String range = exchange.getRequestHeaders().getFirst("Range");
        ranges.add(range == null ? "" : range);
        return range == null ? "" : range;
    }

    private Path target() {
        return folder.resolve("modell.gguf");
    }

    private Path part() {
        return folder.resolve("modell.gguf.part");
    }

    private boolean fetch(String path, boolean unchanging) {
        return downloads.fetchNow("Modell", List.of(new Downloads.File(URI.create(origin + path), target(), unchanging)),
                content.length);
    }

    @Test
    void anUnchangingFileGoesOnWhereItEnded() throws Exception {
        Files.write(part(), Arrays.copyOf(content, 120_000));

        assertTrue(fetch("/file", true), downloads.describe("Modell"));

        assertEquals(List.of("bytes=120000-"), ranges);
        assertArrayEquals(content, Files.readAllBytes(target()));
        assertFalse(Files.exists(part()));
        assertEquals(new Downloads.State(content.length, content.length, null, true), downloads.state("Modell"));
    }

    @Test
    void aFileThatMayChangeIsFetchedFromItsStart() throws Exception {
        Files.write(part(), new byte[120_000]); // what an earlier, other version left behind

        assertTrue(fetch("/file", false), downloads.describe("Modell"));

        assertEquals(List.of(""), ranges);
        assertArrayEquals(content, Files.readAllBytes(target()));
    }

    @Test
    void aSourceThatKnowsNoRestsGivesTheWholeFileAndItIsTakenAsSuch() throws Exception {
        Files.write(part(), Arrays.copyOf(content, 120_000));

        assertTrue(fetch("/whole", true), downloads.describe("Modell"));

        assertEquals(List.of("bytes=120000-"), ranges);
        assertArrayEquals(content, Files.readAllBytes(target()), "Die ganze Datei ersetzt den Rest, sie hängt nicht daran.");
    }

    @Test
    void aPartThatIsNoPartOfTheFileIsThrownAwayAndTheFileFetchedAnew() throws Exception {
        Files.write(part(), new byte[content.length + 5]);

        assertTrue(fetch("/file", true), downloads.describe("Modell"));

        assertEquals(List.of("bytes=" + (content.length + 5) + "-", ""), ranges);
        assertArrayEquals(content, Files.readAllBytes(target()));
    }

    @Test
    void aTransferThatBreaksOffIsTakenUpAgainByItself() throws Exception {
        assertTrue(fetch("/breaks", true), downloads.describe("Modell"));

        // How much of the first transfer arrived before the break is the network's business; the second one asks
        // for the rest of whatever did.
        assertEquals(2, ranges.size(), ranges.toString());
        assertEquals("", ranges.get(0));
        assertArrayEquals(content, Files.readAllBytes(target()));
    }

    @Test
    void aBrokenTransferOfAFileThatMayChangeFailsAndLeavesNoHalfFile() throws Exception {
        assertFalse(fetch("/breaks", false));

        assertEquals(List.of(""), ranges);
        assertFalse(Files.exists(target()), "Unter ihrem Namen liegt nur eine vollständige Datei.");
        assertTrue(downloads.describe("Modell").startsWith("fehlgeschlagen"), downloads.describe("Modell"));
    }

    @Test
    void aSourceThatWantsASignInIsReportedAndNotAskedAgain() {
        assertFalse(fetch("/secret", true));

        assertEquals(List.of(""), ranges);
        assertEquals("fehlgeschlagen (Die Quelle verlangt eine Anmeldung (HTTP 401). Hermes meldet sich dort nicht an: "
                + origin + "/secret)", downloads.describe("Modell"));
    }

    @Test
    void aFileThatIsNotThereIsReportedWithItsStatus() {
        assertFalse(fetch("/nirgends", true));

        assertEquals("fehlgeschlagen (HTTP 404 für " + origin + "/nirgends)", downloads.describe("Modell"));
    }

    @Test
    void whatTwoProgramsWantAtTheSameTimeIsFetchedOnce() throws Exception {
        CountDownLatch half = new CountDownLatch(1), rest = new CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            note(exchange);
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content, 0, 131_072);
            exchange.getResponseBody().flush();
            half.countDown();
            try {
                rest.await();
            } catch (InterruptedException ended) {
                Thread.currentThread().interrupt();
            }
            exchange.getResponseBody().write(content, 131_072, content.length - 131_072);
            exchange.close();
        });
        List<Downloads.File> files = List.of(new Downloads.File(URI.create(origin + "/slow"), folder.resolve("a.bin")));
        Downloads other = new Downloads(), third = new Downloads();
        downloads.start("Modell", files);
        half.await();
        other.start("Modell", files);
        third.start("Modell", files);

        for (int i = 0; i < 1000 && other.state("Modell").done() < 131_072; i++) Thread.sleep(10);
        assertEquals(131_072, other.state("Modell").done(), "the second one shows how far the first one is");
        third.cancel("Modell");
        for (int i = 0; i < 1000 && !third.state("Modell").finished(); i++) Thread.sleep(10);
        assertEquals("fehlgeschlagen (abgebrochen)", third.describe("Modell"), "nobody has to wait for the others");

        rest.countDown();
        for (Downloads one : List.of(downloads, other)) {
            for (int i = 0; i < 1000 && !one.state("Modell").finished(); i++) Thread.sleep(10);
            assertEquals("geladen (0 MB)", one.describe("Modell"));
        }
        assertArrayEquals(content, Files.readAllBytes(folder.resolve("a.bin")));
        assertEquals(1, ranges.size(), "asked for once");
        for (int i = 0; i < 1000 && folder.toFile().list().length > 1; i++) Thread.sleep(10);
        assertArrayEquals(new String[]{"a.bin"}, folder.toFile().list(), "nothing else stays");
    }

    @Test
    void aCancelledDownloadSaysSoAndCanBeStartedAgain() throws Exception {
        downloads.cancel("Modell");
        // fetchNow clears the mark, as a new start does; cancelling during the transfer stops it at the next block.
        Thread canceller = new Thread(() -> {
            long patience = System.nanoTime() + 10_000_000_000L;
            while (System.nanoTime() < patience) {
                Downloads.State state = downloads.state("Modell");
                if (state != null && state.done() > 0) break;
                Thread.onSpinWait();
            }
            downloads.cancel("Modell");
        });
        canceller.setDaemon(true);
        server.createContext("/slow", exchange -> {
            exchange.sendResponseHeaders(200, content.length);
            for (int at = 0; at < content.length; at += 10_000) {
                exchange.getResponseBody().write(content, at, 10_000);
                exchange.getResponseBody().flush();
                try {
                    Thread.sleep(20);
                } catch (InterruptedException interrupted) {
                    throw new IOException(interrupted);
                }
            }
            exchange.close();
        });
        canceller.start();

        assertFalse(fetch("/slow", true));
        canceller.join(5_000);

        assertEquals("fehlgeschlagen (abgebrochen)", downloads.describe("Modell"));
        assertTrue(downloads.cancelled("Modell"));
        assertFalse(Files.exists(target()));

        assertTrue(fetch("/file", true), downloads.describe("Modell"));
        assertArrayEquals(content, Files.readAllBytes(target()));
    }

    @Test
    void theRevisionOfAModelIsPartOfItsAddressAndACommitNeverChanges() throws Exception {
        HuggingFace huggingFace = new HuggingFace("https://huggingface.co");
        List<HuggingFace.Entry> entries = List.of(new HuggingFace.Entry("Haru-4B-Q8_0.gguf", 6_623_102_720L));
        String commit = "fc026182f7bbfaa0400b2d44358a5e9e327b957f";

        Downloads.File pinned = huggingFace.downloads("sakasegawa/Haru-4B-GGUF", commit, entries, folder).get(0);
        Downloads.File branch = huggingFace.downloads("sakasegawa/Haru-4B-GGUF", entries, folder).get(0);

        assertEquals("https://huggingface.co/sakasegawa/Haru-4B-GGUF/resolve/" + commit + "/Haru-4B-Q8_0.gguf",
                pinned.source().toString());
        assertTrue(pinned.unchanging());
        assertEquals("https://huggingface.co/sakasegawa/Haru-4B-GGUF/resolve/main/Haru-4B-Q8_0.gguf",
                branch.source().toString());
        assertFalse(branch.unchanging(), "Ein Zweig kann morgen andere Bytes nennen.");
        assertEquals(folder.resolve("Haru-4B-Q8_0.gguf"), pinned.target());
    }

    @Test
    void somethingThatIsNoRevisionIsRefused() {
        HuggingFace huggingFace = new HuggingFace("https://huggingface.co");
        List<HuggingFace.Entry> entries = List.of(new HuggingFace.Entry("a.gguf", 1));

        for (String revision : List.of("", "../main", "main/..", "a b", "?x=1")) {
            IOException refused = org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                    () -> huggingFace.downloads("jemand/modell", revision, entries, folder), revision);
            assertEquals("Keine Revision eines Modells: " + revision, refused.getMessage());
        }
    }
}
