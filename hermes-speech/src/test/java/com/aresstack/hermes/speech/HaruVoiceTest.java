package com.aresstack.hermes.speech;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Haru without a graphics card and without the network: a small server gives the files, a fake worker speaks. */
class HaruVoiceTest {
    private static final String REVISION = "0123456789abcdef0123456789abcdef01234567";
    private static final String MODEL_PATH = "/jemand/Haru-Test/resolve/" + REVISION + "/haru.gguf";

    @TempDir
    Path home;
    private HttpServer server;
    private String origin;
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private byte[] archive;
    private byte[] model;
    /** What the server gives for the model; the test may put something else here. */
    private volatile byte[] served;
    private volatile int modelStatus = 200;
    private final Downloads downloads = new Downloads();
    /** The worker the voice was last given, the options it was started with, and what a start does. */
    private volatile FakeSpeechWorker fake;
    private volatile List<String> options;
    private volatile String device;
    private volatile Function<JsonObject, List<String>> answers = HaruVoiceTest::talks;
    private volatile HaruVoice.Starter starter = (onCard, program, file, device, options, log) -> {
        this.device = device;
        this.options = options;
        fake = new FakeSpeechWorker(FakeSpeechWorker.READY, message -> answers.apply(message));
        return new SpeechCppWorker(fake, 5);
    };

    @BeforeEach
    void serve() throws Exception {
        ByteArrayOutputStream zipped = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipped)) {
            zip.putNextEntry(new ZipEntry("speech"));
            zip.write("das Programm".getBytes());
            zip.closeEntry();
        }
        archive = zipped.toByteArray();
        model = new byte[40_000];
        for (int i = 0; i < model.length; i++) model[i] = (byte) (i * 31);
        served = model;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            asked.add(path);
            byte[] body = path.equals("/speech.zip") ? archive : path.equals(MODEL_PATH) ? served : null;
            int status = body == null ? 404 : path.equals(MODEL_PATH) ? modelStatus : 200;
            if (status != 200) {
                exchange.sendResponseHeaders(status, -1);
            } else {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private HaruVoice haru() throws Exception {
        return haru(sha256(archive), sha256(model));
    }

    private HaruVoice haru(String archiveChecksum, String modelChecksum) {
        return haru(archiveChecksum, modelChecksum, downloads);
    }

    private HaruVoice haru(String archiveChecksum, String modelChecksum, Downloads downloads) {
        return new HaruVoice(home.resolve("haru"), downloads, new HuggingFace(origin),
                new SpeechCpp.Release("9.9.9", origin + "/speech.zip", archiveChecksum, archive.length, "speech"),
                new ModelFile.Pin("jemand/Haru-Test", REVISION, "haru.gguf", model.length, modelChecksum),
                TestCard.of(home, "Haru-Testprogramm"), (onCard, program, file, device, options, log) ->
                        starter.start(onCard, program, file, device, options, log));
    }

    private static void install(HaruVoice haru) throws InterruptedException {
        haru.install();
        for (int i = 0; i < 1000 && haru.installing(); i++) Thread.sleep(10);
        assertFalse(haru.installing(), "Das Laden endet nicht.");
    }

    private HaruVoice installed() throws Exception {
        HaruVoice haru = haru();
        install(haru);
        assertTrue(haru.installed(), haru.describe());
        return haru;
    }

    /** A worker that holds a conversation: silence first, then a quarter of full level and a word per frame. */
    private static List<String> talks(JsonObject message) {
        return switch (SpeechCppWorker.text(message, "type")) {
            case "add_voice" -> List.of("{\"type\":\"end\",\"id\":\"stimme\"}");
            case "dialogue" -> List.of(FakeSpeechWorker.chunk(0f, ""));
            case "chunk" -> List.of(FakeSpeechWorker.chunk(0.25f, "Wort" + message.get("seq").getAsInt() + " "));
            default -> List.of();
        };
    }

    private static ConversationVoice.Opening opening(Path reference) {
        return new ConversationVoice.Opening(new ConversationVoice.Card("Hanna", "Hanna hört zu.", "female", "mid",
                "", "Bekannte", "Ein Telefonat."), "de", reference, 900);
    }

    // ---- Fetching and checking ----

    @Test
    void saysWhatItWouldFetchBeforeItFetchesAnything() throws Exception {
        HaruVoice haru = haru();

        assertFalse(haru.installed());
        assertEquals(archive.length + model.length, haru.missingBytes());
        String origin = haru.origin();
        assertTrue(origin.contains("speech.cpp 9.9.9"), origin);
        assertTrue(origin.contains(this.origin + "/speech.zip"), origin);
        assertTrue(origin.contains("SHA-256: " + sha256(archive)), origin);
        assertTrue(origin.contains("https://huggingface.co/jemand/Haru-Test, Revision " + REVISION), origin);
        assertTrue(origin.contains("SHA-256: " + sha256(model)), origin);
        assertTrue(origin.contains("Ablageort: " + home.resolve("haru")), origin);
        assertTrue(haru.describe().startsWith("Haru ist nicht auf dem Rechner"), haru.describe());
        assertTrue(asked.isEmpty(), "Vor dem Ja des Nutzers wird nichts geholt.");
    }

    @Test
    void fetchesChecksAndUnpacksWhatIsMissing() throws Exception {
        HaruVoice haru = installed();

        assertEquals(List.of("/speech.zip", MODEL_PATH), asked);
        assertEquals("das Programm", Files.readString(home.resolve("haru/speech.cpp/9.9.9/speech")));
        assertArrayEquals(model, Files.readAllBytes(home.resolve("haru/modelle/haru.gguf")));
        assertFalse(Files.exists(home.resolve("haru/speech.cpp/speech.zip")), "Das Archiv bleibt nicht liegen.");
        assertEquals(0, haru.missingBytes());
        assertEquals("Haru ist geladen und geprüft (" + home.resolve("haru") + ")", haru.describe());
        for (String label : haru.labels()) {
            assertTrue(downloads.state(label).finished(), label);
            assertEquals(null, downloads.state(label).error(), label);
        }
    }

    @Test
    void whatIsOnTheMachineIsNotFetchedAgain() throws Exception {
        installed();
        asked.clear();

        HaruVoice again = haru();
        assertTrue(again.installed());
        install(again);

        assertTrue(asked.isEmpty(), asked.toString());
    }

    @Test
    void twoProgramsThatFetchAtTheSameTimeFetchOnce() throws Exception {
        HaruVoice one = haru(), other = haru(sha256(archive), sha256(model), new Downloads());

        one.install();
        install(other);
        for (int i = 0; i < 1000 && one.installing(); i++) Thread.sleep(10);

        assertTrue(one.installed(), one.describe());
        assertTrue(other.installed(), other.describe());
        assertEquals(List.of("/speech.zip", MODEL_PATH), asked);
    }

    @Test
    void aModelFileThatLiesThereAlreadyIsCheckedAndUsed() throws Exception {
        Files.createDirectories(home.resolve("haru/modelle"));
        Files.write(home.resolve("haru/modelle/haru.gguf"), model);

        HaruVoice haru = haru();
        assertEquals(archive.length, haru.missingBytes());
        install(haru);

        assertTrue(haru.installed(), haru.describe());
        assertEquals(List.of("/speech.zip"), asked);
    }

    @Test
    void aModelThatIsNotTheFixedOneIsDiscarded() throws Exception {
        served = new byte[model.length]; // as long as the real one, other bytes

        HaruVoice haru = haru();
        install(haru);

        assertFalse(haru.installed());
        assertFalse(Files.exists(home.resolve("haru/modelle/haru.gguf")));
        assertTrue(downloads.describe("Haru-Prüfung").contains("Die Prüfsumme stimmt nicht, die Datei wurde verworfen"),
                downloads.describe("Haru-Prüfung"));
        assertEquals(null, downloads.state("Haru-Modell").error());
        assertTrue(haru.describe().contains("Haru-Prüfung: fehlgeschlagen"), haru.describe());
    }

    @Test
    void aModelOfAnotherSizeIsDiscardedWithoutReadingIt() throws Exception {
        served = new byte[model.length - 1];

        HaruVoice haru = haru();
        install(haru);

        assertFalse(haru.installed());
        assertFalse(Files.exists(home.resolve("haru/modelle/haru.gguf")));
        assertTrue(downloads.describe("Haru-Prüfung").contains("hat 39999 Bytes statt 40000"),
                downloads.describe("Haru-Prüfung"));
    }

    @Test
    void aRuntimeThatIsNotTheFixedOneIsDiscardedAndTheModelIsNotFetched() throws Exception {
        HaruVoice haru = haru("0".repeat(64), sha256(model));
        install(haru);

        assertFalse(haru.installed());
        assertEquals(List.of("/speech.zip"), asked);
        assertFalse(Files.exists(home.resolve("haru/speech.cpp/speech.zip")));
        assertFalse(Files.exists(home.resolve("haru/speech.cpp/9.9.9/speech")));
        assertTrue(downloads.describe("Haru-Laufzeit").contains("Die Prüfsumme stimmt nicht"),
                downloads.describe("Haru-Laufzeit"));
        assertTrue(downloads.describe("Haru-Modell").contains("die Laufzeit fehlt noch"),
                downloads.describe("Haru-Modell"));
    }

    @Test
    void aFileThatNeedsASignInIsReportedAndNotGotAround() throws Exception {
        modelStatus = 401;

        HaruVoice haru = haru();
        install(haru);

        assertFalse(haru.installed());
        String state = downloads.describe("Haru-Modell");
        assertTrue(state.contains("Die Quelle verlangt eine Anmeldung (HTTP 401). Hermes meldet sich dort nicht an"),
                state);
        assertEquals(1, asked.stream().filter(MODEL_PATH::equals).count(), "Es wird kein zweites Mal gefragt.");
        assertTrue(downloads.describe("Haru-Prüfung").contains("das Modell fehlt noch"),
                downloads.describe("Haru-Prüfung"));
    }

    @Test
    void remembersTheFolderTheUserChose() throws Exception {
        Path hermes = home.resolve("hermes");

        assertEquals(hermes.resolve("haru"), HaruVoice.place(hermes));

        Path chosen = home.resolve("anderswo/haru");
        HaruVoice.place(hermes, chosen);
        assertEquals(chosen, HaruVoice.place(hermes));

        HaruVoice.place(hermes, hermes.resolve("haru"));
        assertEquals(hermes.resolve("haru"), HaruVoice.place(hermes));
        assertFalse(Files.exists(hermes.resolve("haru-ort.txt")));
    }

    @Test
    void reckonsTheGraphicsMemoryFromTheLongestDuration() throws Exception {
        HaruVoice haru = haru();

        long short10 = haru.graphicsMemory(600), long60 = haru.graphicsMemory(3600);

        assertEquals(1_700_000_000L - 1_700_000_000L * 600 / 3600, long60 - short10);
        assertTrue(short10 > model.length);
    }

    @Test
    void saysBeforehandWhenTheGraphicsCardIsTooFull() throws Exception {
        HaruVoice haru = haru();
        assertEquals(null, haru.shortage(900), "a card nobody can measure is taken as it is");

        Files.writeString(home.resolve("total.txt"), "200");
        assertEquals("Auf der Grafikkarte ist kein Platz für Haru-4B: gebraucht werden etwa 0,8 GB, frei sind 0,2 GB "
                + "von 0,2 GB.", haru.shortage(900));

        Files.writeString(home.resolve("total.txt"), "1000");
        assertEquals(null, haru.shortage(900));
    }

    // ---- The conversation ----

    @Test
    void refusesAConversationBeforeEverythingIsChecked() throws Exception {
        HaruVoice haru = haru();

        IOException refused = assertThrows(IOException.class, () -> haru.begin(opening(null)));

        assertEquals("Haru ist noch nicht vollständig geladen und geprüft.", refused.getMessage());
    }

    @Test
    void beginsWithCardLanguageAndLongestDurationOnTheGraphicsCard() throws Exception {
        HaruVoice haru = installed();

        try (ConversationVoice.Conversation talk = haru.begin(opening(null))) {
            assertEquals("gpu", device);
            assertEquals(List.of("--max-seconds", "900"), options);
            assertEquals(24000, talk.rate());
            assertEquals(3200, talk.frameSamples());
            assertEquals("Vulkan0", talk.device());
            JsonObject request = fake.received("dialogue").get(0);
            assertEquals("de", SpeechCppWorker.text(request, "language"));
            assertEquals(900, request.get("max_seconds").getAsInt());
            assertEquals(24000, request.get("sample_rate").getAsInt());
            assertEquals("Hanna", SpeechCppWorker.text(request, "name"));
            assertEquals("Hanna hört zu.", SpeechCppWorker.text(request, "persona"));
            assertEquals("female", SpeechCppWorker.text(request, "gender"));
            assertEquals("mid", SpeechCppWorker.text(request, "backchannel"));
            assertEquals("Bekannte", SpeechCppWorker.text(request, "relationship"));
            assertEquals("Ein Telefonat.", SpeechCppWorker.text(request, "situation"));
            assertFalse(request.has("other_name"), "Ein leeres Feld der Karte wird nicht genannt.");
            assertFalse(request.has("voice"));
            assertEquals("Haru führt ein Gespräch", haru.describe());
        }
    }

    @Test
    void aReferenceRecordingIsGivenToTheModelBeforeTheConversation() throws Exception {
        HaruVoice haru = installed();
        Path recording = home.resolve("stimme.wav");
        Files.write(recording, new byte[]{1, 2, 3});

        try (ConversationVoice.Conversation talk = haru.begin(opening(recording))) {
            assertEquals("add_voice", SpeechCppWorker.text(fake.received.get(0), "type"));
            assertEquals(recording.toAbsolutePath().toString(), SpeechCppWorker.text(fake.received.get(0), "path"));
            assertEquals("stimme", SpeechCppWorker.text(fake.received("dialogue").get(0), "voice"));
        }
    }

    @Test
    void aReferenceRecordingThatIsNotThereIsNamed() throws Exception {
        HaruVoice haru = installed();

        IOException missing = assertThrows(IOException.class,
                () -> haru.begin(opening(home.resolve("fehlt.wav"))));

        assertEquals("Die Referenzaufnahme gibt es nicht: " + home.resolve("fehlt.wav"), missing.getMessage());
        assertEquals(null, fake, "Dafür wird speech.cpp gar nicht erst gestartet.");
    }

    @Test
    void hearsAFrameAndGivesItsOwnSoundAndText() throws Exception {
        HaruVoice haru = installed();

        try (ConversationVoice.Conversation talk = haru.begin(opening(null))) {
            ConversationVoice.Frame first = talk.first();
            ConversationVoice.Frame one = talk.hear(new float[3200]);
            ConversationVoice.Frame two = talk.hear(new float[3200]);

            assertEquals(3200, first.sound().length);
            assertEquals("", first.text());
            assertEquals(0.25f, one.sound()[100], 1e-3);
            assertEquals("Wort0 ", one.text());
            assertEquals("Wort1 ", two.text());
            assertTrue(one.audible());
            List<JsonObject> chunks = fake.received("chunk");
            assertEquals(0, chunks.get(0).get("seq").getAsInt());
            assertEquals(1, chunks.get(1).get("seq").getAsInt());
            assertEquals("gespraech", SpeechCppWorker.text(chunks.get(0), "id"));
            assertThrows(IllegalArgumentException.class, () -> talk.hear(new float[480]));
        }
    }

    @Test
    void mutedItsSoundStaysInsideWhileTheConversationGoesOn() throws Exception {
        HaruVoice haru = installed();

        try (ConversationVoice.Conversation talk = haru.begin(opening(null))) {
            talk.mute(true);
            ConversationVoice.Frame muted = talk.hear(new float[3200]);
            talk.mute(false);
            ConversationVoice.Frame released = talk.hear(new float[3200]);

            assertTrue(talk.muted() == false);
            assertFalse(muted.audible());
            for (float sample : muted.sound()) assertEquals(0f, sample);
            assertEquals("Wort0 ", muted.text(), "Der Text wird auch stumm gemeldet.");
            assertTrue(released.audible());
            assertEquals(0.25f, released.sound()[0], 1e-3);
            assertEquals(2, fake.received("chunk").size(), "Stumm hört Haru weiter zu.");
        }
    }

    @Test
    void tooLittleGraphicsMemoryIsReportedAndTheDurationIsNotLowered() throws Exception {
        HaruVoice haru = installed();
        List<List<String>> starts = new CopyOnWriteArrayList<>();
        starter = (onCard, program, file, device, options, log) -> {
            starts.add(options);
            throw SpeechCppWorker.failure(error("out_of_memory", null, "vulkan: out of device memory"));
        };

        IOException failed = assertThrows(IOException.class, () -> haru.begin(opening(null)));

        assertEquals("Der Grafikspeicher reicht für ein Gespräch von 900 Sekunden nicht. Die Obergrenze wurde nicht "
                + "gesenkt. (speech.cpp: vulkan: out of device memory)", failed.getMessage());
        assertEquals(List.of(List.of("--max-seconds", "900")), starts, "Es gibt keinen zweiten Versuch mit weniger.");
        assertFalse(haru.describe().contains("führt ein Gespräch"));
    }

    @Test
    void saysWhenTheLongestDurationIsReached() throws Exception {
        HaruVoice haru = installed();
        answers = message -> "chunk".equals(SpeechCppWorker.text(message, "type"))
                ? List.of(FakeSpeechWorker.error("error", "out_of_range", "max_seconds", "dialogue is over"))
                : talks(message);

        try (ConversationVoice.Conversation talk = haru.begin(opening(null))) {
            IOException over = assertThrows(IOException.class, () -> talk.hear(new float[3200]));

            assertEquals("Das Gespräch hat die eingestellte Höchstdauer von 900 Sekunden erreicht.", over.getMessage());
        }
    }

    @Test
    void anotherErrorOfTheWorkerIsPassedOnInClearWords() throws Exception {
        HaruVoice haru = installed();
        answers = message -> "dialogue".equals(SpeechCppWorker.text(message, "type"))
                ? List.of(FakeSpeechWorker.error("error", "out_of_range", "persona", "card is too long"))
                : talks(message);

        IOException refused = assertThrows(IOException.class, () -> haru.begin(opening(null)));

        assertEquals("speech.cpp lehnt einen Wert ab (persona). (speech.cpp: card is too long)", refused.getMessage());
        assertFalse(haru.describe().contains("führt ein Gespräch"), "Der Arbeiter wird wieder beendet.");
    }

    @Test
    void holdsOneConversationAtATime() throws Exception {
        HaruVoice haru = installed();
        ConversationVoice.Conversation talk = haru.begin(opening(null));
        FakeSpeechWorker first = fake;

        IOException busy = assertThrows(IOException.class, () -> haru.begin(opening(null)));
        assertEquals("Haru führt schon ein Gespräch.", busy.getMessage());

        talk.close();
        for (int i = 0; i < 200 && !first.ended; i++) Thread.sleep(10);
        assertTrue(first.ended, "Das Ende des Gesprächs beendet speech.cpp und gibt den Grafikspeicher frei.");
        haru.begin(opening(null)).close();
    }

    @Test
    void theLongestDurationHasItsLimits() throws Exception {
        HaruVoice haru = installed();
        ConversationVoice.Card card = opening(null).card();

        assertThrows(IOException.class, () -> haru.begin(new ConversationVoice.Opening(card, "de", null, 0)));
        assertThrows(IOException.class, () -> haru.begin(new ConversationVoice.Opening(card, "de", null, 3601)));
        assertEquals(null, fake);
    }

    @Test
    void closingTheVoiceEndsTheLoadingOfTheModel() throws Exception {
        HaruVoice haru = installed();
        CountDownLatch loading = new CountDownLatch(1);
        starter = (onCard, program, file, device, options, log) -> {
            loading.countDown();
            Thread.sleep(30_000);
            throw new IOException("Das Laden wurde nicht beendet.");
        };
        AtomicReference<Throwable> ended = new AtomicReference<>();
        Thread begins = new Thread(() -> {
            try {
                haru.begin(opening(null));
            } catch (Throwable thrown) {
                ended.set(thrown);
            }
        });
        begins.start();
        assertTrue(loading.await(5, TimeUnit.SECONDS));

        haru.close();
        begins.join(5_000);

        assertFalse(begins.isAlive());
        assertNotNull(ended.get());
        assertEquals(InterruptedException.class, ended.get().getClass());
        assertFalse(haru.describe().contains("führt ein Gespräch"));
    }

    @Test
    void cannotSpeakAGivenTextWordForWord() throws Exception {
        assertFalse(haru().speaksGivenText());
        assertEquals("haru", haru().name());
    }

    private static JsonObject error(String code, String option, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        if (option != null) error.addProperty("option", option);
        error.addProperty("message", message);
        return error;
    }
}
