package com.aresstack.hermes.speech;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Qwen3-TTS without a graphics card and without the network: a small server gives the files, another one speaks. */
class QwenVoiceTest {
    private static final String REVISION = "0123456789abcdef0123456789abcdef01234567";

    @TempDir
    Path home;
    private final Downloads downloads = new Downloads();
    private final byte[] model = "das Modell".getBytes(StandardCharsets.UTF_8);
    private byte[] archive;
    private HttpServer server;
    private String origin;
    private QwenVoice qwen;
    /** What the voice was told to start. */
    private volatile List<Path> started;

    @BeforeEach
    void serve() throws Exception {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipped)) {
            zip.putNextEntry(new ZipEntry("speech"));
            zip.write(1);
            zip.closeEntry();
        }
        archive = zipped.toByteArray();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        give("/speech.zip", archive);
        give("/jemand/Qwen-Test/resolve/" + REVISION + "/qwen.gguf", model);
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void give(String path, byte[] body) {
        server.createContext(path, exchange -> {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    @AfterEach
    void stop() {
        if (qwen != null) qwen.close();
        server.stop(0);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private QwenVoice qwen(String checksum) throws Exception {
        qwen = new QwenVoice(home, new ModelFile.Pin("jemand/Qwen-Test", REVISION, "qwen.gguf", model.length, checksum),
                "de", downloads, TestCard.of(home, "Test"), new HuggingFace(origin),
                new SpeechCpp.Release("9.9.9", origin + "/speech.zip", sha256(archive), archive.length, "speech"),
                (program, file, port) -> {
                    started = List.of(program, file);
                    return TestCard.java(FakeSpeechServe.class, home.toString(), Integer.toString(port));
                });
        return qwen;
    }

    /** Installs and waits until the last step has ended, well or not. */
    private Downloads.State installed(QwenVoice voice) throws Exception {
        voice.install();
        for (int tries = 0; tries < 400; tries++) {
            Downloads.State state = downloads.state(voice.checkLabel());
            if (state != null && (state.finished() || state.error() != null)) return state;
            Thread.sleep(25);
        }
        throw new AssertionError(voice.describe());
    }

    @Test
    void theModelAndTheProgramAreFetchedCheckedAndSpeak() throws Exception {
        QwenVoice voice = qwen(sha256(model));
        assertFalse(voice.installed());
        assertEquals("nicht auf dem Rechner", voice.describe());

        assertEquals(null, installed(voice).error());
        assertTrue(voice.installed());
        byte[] wav = voice.synthesize("ono_anna", "Der DAX \"steigt\" über 20.000 Punkte.");

        assertEquals("RIFF", new String(wav, 0, 4, StandardCharsets.US_ASCII));
        String request = Files.readString(home.resolve("request"));
        assertTrue(request.startsWith("POST {"), request);
        JsonObject said = JsonParser.parseString(request.substring(5)).getAsJsonObject();
        assertEquals("Der DAX \"steigt\" über 20.000 Punkte.", said.get("input").getAsString());
        assertEquals("ono_anna", said.get("voice").getAsString());
        assertEquals("de", said.get("language").getAsString());
        assertEquals("wav", said.get("response_format").getAsString());
        assertEquals(List.of(home.resolve("qwen/speech.cpp/9.9.9/speech"), home.resolve("qwen/modelle/qwen.gguf")),
                started);
        assertEquals("1", Files.readString(home.resolve("no-update-check")));
        assertTrue(voice.ready());
        assertTrue(voice.describe().endsWith(", bereit"), voice.describe());
    }

    @Test
    void aRefusedSentenceSaysWhyAndTheNextOneIsSpoken() throws Exception {
        QwenVoice voice = qwen(sha256(model));
        installed(voice);

        IOException refused = assertThrows(IOException.class, () -> voice.synthesize(null, "unsprechbar"));
        assertTrue(refused.getMessage().contains("no speech"), refused.getMessage());
        assertTrue(voice.describe().contains("no speech"), voice.describe());
        assertTrue(Files.readString(home.resolve("request")).contains("\"voice\":\"serena\""));

        voice.synthesize("Serena", "Guten Morgen.");
        assertFalse(voice.describe().contains("Fehler"), voice.describe());
    }

    @Test
    void aModelWithAnotherChecksumIsDiscarded() throws Exception {
        QwenVoice voice = qwen("0".repeat(64));

        Downloads.State state = installed(voice);

        assertTrue(state.error().contains("Prüfsumme"), state.error());
        assertFalse(voice.installed());
        assertFalse(Files.exists(home.resolve("qwen/modelle/qwen.gguf")));
        assertThrows(IOException.class, () -> voice.synthesize("Serena", "Hallo."));
    }

    @Test
    void speechCppServesThisComputerOnly() {
        assertEquals(List.of("speech.exe", "serve", "qwen.gguf", "--host", "127.0.0.1", "--port", "4711",
                "--device", "gpu"), QwenVoice.command(Path.of("speech.exe"), Path.of("qwen.gguf"), "gpu", 4711));
    }

    @Test
    void bothSizesAreOfferedAndNothingElseIsAModel() {
        QwenVoice small = new QwenVoice(home, "Qwen/Qwen3-TTS-12Hz-0.6B-CustomVoice", "de", downloads,
                TestCard.of(home, "Test"));
        QwenVoice large = new QwenVoice(home, Speech.Settings.QWEN_MODEL, "de", downloads, TestCard.of(home, "Test"));

        assertTrue(small.offer().download().startsWith("1,2 GB Modell"), small.offer().download());
        assertTrue(large.offer().download().startsWith("2,3 GB Modell"), large.offer().download());
        assertEquals("Serena", Generator.speaker(small, null));
        assertEquals("Ono_Anna", Generator.speaker(small, "ono_anna"));
        assertThrows(IllegalArgumentException.class, () -> Generator.speaker(small, "Thomas"));
        assertThrows(IllegalArgumentException.class,
                () -> new QwenVoice(home, "../../etwas", "de", downloads, TestCard.of(home, "Test")));
        small.close();
        large.close();
    }

    @Test
    void pythonIsOnlyTakenWhereThePropertyAsksForIt() {
        Speech.Settings settings = Speech.Settings.usual(home);
        try (Generator usual = Speech.qwen(settings, downloads, TestCard.of(home, "Test"))) {
            assertEquals(QwenVoice.class, usual.getClass());
        }
        System.setProperty(QwenPythonVoice.ENGINE_PROPERTY, "python");
        try (Generator former = Speech.qwen(settings, downloads, TestCard.of(home, "Test"))) {
            assertEquals(QwenPythonVoice.class, former.getClass());
        } finally {
            System.clearProperty(QwenPythonVoice.ENGINE_PROPERTY);
        }
    }
}
