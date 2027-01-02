package com.aresstack.hermes.speech;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpeechCppWorkerTest {
    @TempDir
    Path folder;

    private static JsonObject message(String type) {
        JsonObject message = new JsonObject();
        message.addProperty("type", type);
        return message;
    }

    private static void await(FakeSpeechWorker fake) throws InterruptedException {
        for (int i = 0; i < 200 && !fake.ended; i++) Thread.sleep(10);
    }

    @Test
    void waitsUntilTheModelIsLoadedAndKnowsIt() throws Exception {
        FakeSpeechWorker fake = new FakeSpeechWorker(FakeSpeechWorker.READY, message -> List.of());

        try (SpeechCppWorker worker = new SpeechCppWorker(fake, 5)) {
            assertEquals("0.21.0", SpeechCppWorker.text(worker.ready(), "version"));
            assertEquals("dialogue", SpeechCppWorker.text(worker.model(), "task"));
            assertEquals(3200, worker.model().get("frame_samples").getAsInt());
        }
    }

    @Test
    void isOnTheGraphicsCardForAllProgramsToSeeAsLongAsItRuns() throws Exception {
        GraphicsCard card = TestCard.of(folder, "Haru-Versuchsprogramm"), others = TestCard.of(folder, "AI Trader");
        GraphicsCard.Model haru = new GraphicsCard.Model("haru-4b", "Haru-4B", 7_168, false);
        Path program = TestCard.program(folder, FakeSpeechWorker.class), file = folder.resolve("haru.gguf");
        Path log = folder.resolve("protokolle/worker.log");

        SpeechCppWorker.Failure missing = assertThrows(SpeechCppWorker.Failure.class, () -> SpeechCppWorker.start(
                card, haru, program, file, "gpu", List.of(), log, 30));
        assertEquals("Die Modelldatei ist nicht brauchbar. (speech.cpp: no such file)", missing.getMessage());
        assertEquals("kein Modell geladen", others.describe());

        Files.writeString(file, "");
        try (SpeechCppWorker worker = SpeechCppWorker.start(card, haru, program, file, "gpu",
                List.of("--max-seconds", "900"), log, 30)) {
            assertEquals("Haru-4B (7,0 GB), benutzt von Haru-Versuchsprogramm", others.describe());
            worker.send(message("dialogue"));
            assertEquals("chunk", SpeechCppWorker.text(worker.next(20, "zu spät"), "type"));

            IOException taken = assertThrows(GraphicsCard.Refused.class, () -> SpeechCppWorker.start(others, haru,
                    program, file, "gpu", List.of(), log, 30));
            assertEquals("Haru-4B wird schon benutzt von Haru-Versuchsprogramm.", taken.getMessage());
        }
        assertEquals("kein Modell geladen", others.describe());
        assertEquals("worker " + file + " --device gpu --max-seconds 900", Files.readAllLines(log).getLast());
    }

    @Test
    void aWorkerThatCannotLoadItsModelSaysWhyInItsOwnCategories() throws Exception {
        FakeSpeechWorker fake = new FakeSpeechWorker(FakeSpeechWorker.error("fatal", "out_of_memory", null,
                "vulkan: out of device memory"), message -> List.of());

        SpeechCppWorker.Failure failure = assertThrows(SpeechCppWorker.Failure.class,
                () -> new SpeechCppWorker(fake, 5));

        assertEquals("out_of_memory", failure.code());
        assertEquals("", failure.option());
        assertTrue(failure.getMessage().startsWith("Der Speicher der Grafikkarte reicht dafür nicht."));
        assertTrue(failure.getMessage().contains("(speech.cpp: vulkan: out of device memory)"));
    }

    @Test
    void aWorkerOfAnotherProtocolIsRefused() throws Exception {
        FakeSpeechWorker fake = new FakeSpeechWorker(FakeSpeechWorker.READY.replace("\"protocol\":4",
                "\"protocol\":3"), message -> List.of());

        IOException refused = assertThrows(IOException.class, () -> new SpeechCppWorker(fake, 5));

        assertEquals("speech.cpp spricht Protokoll 3, Hermes kennt 4.", refused.getMessage());
    }

    @Test
    void aWorkerThatEndsWithoutAWordIsReportedWithWhatItWrote() throws Exception {
        FakeSpeechWorker fake = new FakeSpeechWorker(null, message -> List.of());
        fake.lastWords = "Code 1, model file not found";

        IOException ended = assertThrows(IOException.class, () -> new SpeechCppWorker(fake, 5));

        assertEquals("speech.cpp hat sich beendet (Code 1, model file not found).", ended.getMessage());
    }

    @Test
    void messagesGoBothWays() throws Exception {
        FakeSpeechWorker fake = new FakeSpeechWorker(FakeSpeechWorker.READY,
                message -> List.of("{\"type\":\"end\",\"id\":\"" + SpeechCppWorker.text(message, "id") + "\"}"));

        try (SpeechCppWorker worker = new SpeechCppWorker(fake, 5)) {
            JsonObject asked = message("add_voice");
            asked.addProperty("id", "stimme");
            worker.send(asked);
            JsonObject answer = worker.next(5, "zu spät");

            assertEquals("end", SpeechCppWorker.text(answer, "type"));
            assertEquals("stimme", SpeechCppWorker.text(answer, "id"));
            assertEquals("add_voice", SpeechCppWorker.text(fake.received.get(0), "type"));
        }
    }

    @Test
    void saysWhatItWasToldWhenNothingComesInTime() throws Exception {
        FakeSpeechWorker fake = new FakeSpeechWorker(FakeSpeechWorker.READY, message -> List.of());

        try (SpeechCppWorker worker = new SpeechCppWorker(fake, 5)) {
            IOException late = assertThrows(IOException.class, () -> worker.next(1, "Haru antwortet nicht mehr."));

            assertEquals("Haru antwortet nicht mehr.", late.getMessage());
        }
    }

    @Test
    void closingEndsTheWorkerAndNothingMoreIsSaid() throws Exception {
        FakeSpeechWorker fake = new FakeSpeechWorker(FakeSpeechWorker.READY, message -> List.of());
        SpeechCppWorker worker = new SpeechCppWorker(fake, 5);

        worker.close();
        await(fake);

        assertTrue(fake.ended);
        assertEquals("speech.cpp ist beendet.",
                assertThrows(IOException.class, () -> worker.next(5, "zu spät")).getMessage());
        assertEquals("speech.cpp ist beendet.",
                assertThrows(IOException.class, () -> worker.send(message("chunk"))).getMessage());
    }

    @Test
    void anErrorNamesTheInputItConcerns() {
        JsonObject error = new JsonObject();
        error.addProperty("code", "out_of_range");
        error.addProperty("option", "max_seconds");
        error.addProperty("message", "dialogue reached max_seconds");

        SpeechCppWorker.Failure failure = SpeechCppWorker.failure(error);

        assertEquals("out_of_range", failure.code());
        assertEquals("max_seconds", failure.option());
        assertEquals("speech.cpp lehnt einen Wert ab (max_seconds). (speech.cpp: dialogue reached max_seconds)",
                failure.getMessage());
        assertEquals("speech.cpp meldet einen Fehler ohne Angabe.", SpeechCppWorker.failure(null).getMessage());
    }

    @Test
    void soundSurvivesTheWayThereAndBack() {
        float[] sound = {0f, 0.5f, -0.5f, 0.999f, -1f, 2f};

        float[] back = SpeechCppWorker.decode(SpeechCppWorker.encode(sound));

        assertEquals(sound.length, back.length);
        for (int i = 0; i < 5; i++) assertEquals(sound[i], back[i], 1f / 32768);
        // What is louder than the format allows is held at its limit, not folded over.
        assertEquals(32767 / 32768f, back[5], 1e-6);
    }
}
