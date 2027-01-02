package com.aresstack.hermes.speech;

import com.aresstack.hermes.speech.TestCard.Program;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One graphics card, several programs, each a process of its own; the models are small stand-ins. */
class GraphicsCardTest {
    @TempDir
    Path folder;

    /** Whatever a test that failed halfway has left running. */
    @AfterEach
    void endAllModels() throws Exception {
        for (Path taken : TestCard.list(folder.resolve("memory"))) {
            ProcessHandle.of(Long.parseLong(taken.getFileName().toString())).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    private static void until(String what, Callable<Boolean> reached) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!reached.call()) {
            assertTrue(System.nanoTime() < deadline, "after a minute still not: " + what);
            Thread.sleep(50);
        }
    }

    private void cardOf(int megabytes) throws IOException {
        Files.writeString(folder.resolve("total.txt"), Integer.toString(megabytes));
    }

    private ModelServer whisper(GraphicsCard card) {
        return TestCard.server(folder, card, "whisper", 4_000, 300);
    }

    /** A model that serves only the program that started it, as Haru does. */
    private GraphicsCard.Use haru(GraphicsCard card) throws IOException, InterruptedException {
        return card.use(new GraphicsCard.Model("haru", "Haru", 7_000, false),
                port -> TestCard.process(folder, "haru", 7_000, 0, port).start());
    }

    private void haruIsLoaded(GraphicsCard.Use haru) throws Exception {
        until("Haru has taken its memory", () -> {
            List<Long> starts = TestModel.starts(folder, "haru");
            return !starts.isEmpty() && Files.exists(folder.resolve("memory").resolve(starts.getLast().toString()));
        });
        haru.loaded();
    }

    @Test
    void programsThatStartAtTheSameTimeLoadAModelOnce() throws Exception {
        try (Program trader = new Program(folder, "AI Trader"); Program hermes = new Program(folder, "Hermes");
             Program third = new Program(folder, "Haru-Probe")) {
            for (Program program : List.of(trader, hermes, third)) program.tell("ask whisper");
            String process = trader.answer();

            assertEquals(process, hermes.answer());
            assertEquals(process, third.answer());
            assertEquals(List.of(Long.parseLong(process)), TestModel.starts(folder, "whisper"));
            assertEquals("Modell whisper (4,0 GB), benutzt von AI Trader, Haru-Probe und Hermes", hermes.say("describe"));
        }
    }

    @Test
    void aProgramThatOpensTheLibraryTwiceLoadsAModelOnce() throws Exception {
        ExecutorService both = Executors.newFixedThreadPool(2);
        try (ModelServer one = whisper(TestCard.of(folder, "AI Trader"));
             ModelServer other = whisper(TestCard.of(folder, "AI Trader"))) {
            Future<Long> first = both.submit(() -> TestCard.ask(one));
            Future<Long> second = both.submit(() -> TestCard.ask(other));
            long process = first.get();

            assertEquals(process, second.get());
            assertEquals(List.of(process), TestModel.starts(folder, "whisper"));

            one.close();
            assertEquals(process, TestCard.ask(other), "the one that is still open goes on with it");
            other.close();
            assertFalse(TestModel.running(process), "nobody uses it any more");
            assertEquals("kein Modell geladen", TestCard.of(folder, "Test").describe());
        } finally {
            both.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelStaysForTheOthersWhenTheProgramThatLoadedItEnds(boolean crash) throws Exception {
        try (Program starter = new Program(folder, "AI Trader"); Program other = new Program(folder, "Hermes")) {
            String process = starter.say("ask whisper");
            assertEquals(process, other.say("ask whisper"));

            if (crash) starter.kill();
            else starter.end();

            assertEquals(process, other.say("ask whisper"));
            assertEquals("Modell whisper (4,0 GB), benutzt von Hermes", other.say("describe"));
            other.end();
            assertFalse(TestModel.running(Long.parseLong(process)), "the last one takes it along");
        }
    }

    @Test
    void whatACrashedProgramLeftIsUsedAgainOrCleanedUp() throws Exception {
        try (Program first = new Program(folder, "Erstes"); Program second = new Program(folder, "Zweites");
             Program third = new Program(folder, "Drittes")) {
            String whisper = first.say("ask whisper");
            first.kill();
            String found;
            if (ProcessGuard.ofThisSystem() == ProcessGuard.NONE) {
                found = second.say("ask whisper");
                assertEquals(whisper, found);
            } else {
                until("Windows has ended it with its last user", () -> !TestModel.running(Long.parseLong(whisper)));
                found = second.say("ask whisper");
            }
            second.kill();

            third.say("ask qwen");
            assertFalse(TestModel.running(Long.parseLong(found)), "a model without a user does not stay");
            assertEquals("Modell qwen (4,0 GB), benutzt von Drittes", third.say("describe"));
        }
    }

    @Test
    void aModelWhoseProcessWasEndedIsLoadedAgainOnce() throws Exception {
        try (Program other = new Program(folder, "Hermes");
             ModelServer mine = whisper(TestCard.of(folder, "AI Trader"))) {
            long process = TestCard.ask(mine);
            other.say("ask whisper");

            // As when somebody ends it in the task manager, or a program is stopped with all it has started.
            ProcessHandle.of(process).orElseThrow().destroyForcibly();

            until("both have it again", () -> TestModel.starts(folder, "whisper").size() == 2 && mine.ready()
                    && other.say("ready whisper").equals("true"));
            long next = TestCard.ask(mine);
            assertNotEquals(process, next);
            assertEquals(Long.toString(next), other.say("ask whisper"));
            assertEquals(2, TestModel.starts(folder, "whisper").size());
        }
    }

    @Test
    void anUnusedModelMakesRoomAndComesBackWhenThereIsSomeAgain() throws Exception {
        cardOf(10_000);
        try (Program other = new Program(folder, "Hermes");
             ModelServer whisper = whisper(TestCard.of(folder, "AI Trader"))) {
            long process = TestCard.ask(whisper);
            other.say("ask whisper");

            // It was used just now, so Haru waits until nobody needs it.
            try (GraphicsCard.Use haru = haru(TestCard.of(folder, "Haru-Probe"))) {
                assertFalse(TestModel.running(process));
                assertTrue(haru.alive());
                haruIsLoaded(haru);
                until("its users have noticed", () -> !whisper.ready() && other.say("ready whisper").equals("false"));
                IOException full = assertThrows(GraphicsCard.Refused.class, () -> TestCard.ask(whisper));
                assertEquals("Auf der Grafikkarte ist kein Platz für Modell whisper: gebraucht werden etwa 4,0 GB, "
                        + "frei sind 3,0 von 10,0 GB; geladen: Haru (Haru-Probe).", full.getMessage());
                assertEquals(1, TestModel.starts(folder, "whisper").size(), "nobody loads it while Haru speaks");
            }

            until("it is back", () -> whisper.ready() && other.say("ready whisper").equals("true"));
            assertEquals(Long.toString(TestCard.ask(whisper)), other.say("ask whisper"));
            assertEquals(2, TestModel.starts(folder, "whisper").size());
        }
    }

    @Test
    void aModelInUseDoesNotMakeRoom() throws Exception {
        cardOf(10_000);
        try (ModelServer whisper = whisper(TestCard.of(folder, "AI Trader"))) {
            long process = TestCard.ask(whisper);
            // Somebody speaks all the time.
            ExecutorService speaker = Executors.newSingleThreadExecutor();
            boolean[] enough = {false};
            speaker.submit(() -> {
                while (!enough[0]) {
                    TestCard.ask(whisper);
                    Thread.sleep(100);
                }
                return null;
            });
            GraphicsCard others = new GraphicsCard(folder.resolve("graphics-card"), "Haru-Probe", ProcessGuard.NONE,
                    () -> new long[]{10_000, 6_000}, TestCard.IN_USE);

            GraphicsCard.Refused refused = assertThrows(GraphicsCard.Refused.class, () -> haru(others));

            enough[0] = true;
            speaker.shutdown();
            assertTrue(refused.getMessage().contains("Modell whisper (AI Trader)"), refused.getMessage());
            assertEquals(List.of(), TestModel.starts(folder, "haru"));
            assertTrue(TestModel.running(process));
        }
    }

    @Test
    void aModelStaysWhileSomebodyIsListenedToAlsoWhenNobodySpeaks() throws Exception {
        cardOf(10_000);
        try (ModelServer whisper = whisper(TestCard.of(folder, "AI Trader"))) {
            whisper.held(true);
            whisper.ahead();
            until("it is loaded", whisper::ready);
            long process = TestModel.starts(folder, "whisper").getFirst();

            assertThrows(GraphicsCard.Refused.class, () -> haru(TestCard.of(folder, "Haru-Probe")));
            assertTrue(TestModel.running(process));

            whisper.held(false);
            try (GraphicsCard.Use haru = haru(TestCard.of(folder, "Haru-Probe"))) {
                assertFalse(TestModel.running(process), "the conversation is over");
                assertTrue(haru.alive());
            }
        }
    }

    @Test
    void aModelThatIsOnlyReadyMakesRoomAtOnceAndTakesNone() throws Exception {
        cardOf(10_000);
        // Whoever used a model here would keep it for an hour.
        GraphicsCard card = TestCard.of(folder, "AI Trader", Duration.ofHours(1));
        try (ModelServer whisper = whisper(card)) {
            whisper.ahead();
            until("it is loaded ahead", whisper::ready);
            long process = TestModel.starts(folder, "whisper").getFirst();

            try (GraphicsCard.Use haru = haru(card)) {
                assertFalse(TestModel.running(process));
                haruIsLoaded(haru);
                whisper.ahead();
                until("it is refused", () -> whisper.problem() != null && !whisper.loading());
                assertTrue(haru.alive());
                assertEquals(1, TestModel.starts(folder, "whisper").size());
            }
            until("it is back", whisper::ready);
        }
    }

    @Test
    void aModelThatIsStillLoadingAheadMakesRoomToo() throws Exception {
        cardOf(10_000);
        GraphicsCard card = TestCard.of(folder, "AI Trader", Duration.ofHours(1));
        try (ModelServer whisper = TestCard.server(folder, card, "whisper", 4_000, 4_000)) {
            whisper.ahead();
            until("it has begun to load", () -> TestModel.starts(folder, "whisper").size() == 1);
            try (GraphicsCard.Use haru = haru(card)) {
                assertFalse(TestModel.running(TestModel.starts(folder, "whisper").getFirst()));
                assertFalse(whisper.ready());
                haruIsLoaded(haru);
            }
            until("it is back", whisper::ready);
            assertEquals(2, TestModel.starts(folder, "whisper").size());
        }
    }

    @Test
    void aModelForOneProgramIsRefusedToASecondOne() throws Exception {
        try (GraphicsCard.Use haru = haru(TestCard.of(folder, "AI Trader"))) {
            GraphicsCard.Refused refused = assertThrows(GraphicsCard.Refused.class,
                    () -> haru(TestCard.of(folder, "Haru-Probe")));
            assertEquals("Haru wird schon benutzt von AI Trader.", refused.getMessage());
            assertTrue(haru.alive());
        }
        try (GraphicsCard.Use haru = haru(TestCard.of(folder, "Haru-Probe"))) {
            assertTrue(haru.alive(), "once the first conversation is over the other one can begin");
        }
    }

    @Test
    void aProcessThatOnlyHasTheSameNumberIsLeftAlone() throws Exception {
        // Process numbers are given away again: this one belongs to this test, which is no model.
        long self = ProcessHandle.current().pid();
        Files.createDirectories(folder.resolve("graphics-card"));
        Files.writeString(folder.resolve("graphics-card/whisper.model"), "{\"title\":\"Whisper\",\"megabytes\":4000,"
                + "\"shared\":true,\"pid\":" + self + ",\"started\":1000,\"port\":1,\"guard\":\"\",\"loadingSince\":0}");

        try (ModelServer whisper = whisper(TestCard.of(folder, "AI Trader"))) {
            assertNotEquals(self, TestCard.ask(whisper));
        }
    }

    @Test
    void aServerThatHangsIsReplaced() throws Exception {
        try (ModelServer whisper = whisper(TestCard.of(folder, "AI Trader"))) {
            long process = TestCard.ask(whisper);
            Files.writeString(folder.resolve("whisper.hangs." + process), "");

            IOException late = assertThrows(IOException.class, () -> whisper.post(whisper.port(), "/ask",
                    "text/plain", new byte[0], Duration.ofSeconds(1)));

            assertEquals("Modell whisper hat nach 1 Sekunden nicht geantwortet", late.getMessage());
            until("there is a new one", whisper::ready);
            assertNotEquals(process, TestCard.ask(whisper));
            assertFalse(TestModel.running(process));
        }
    }

    @Test
    void aModelThatCannotBeLoadedSaysWhyAndIsNotTriedAllTheTime() throws Exception {
        Files.writeString(folder.resolve("whisper.broken"), "");
        try (ModelServer whisper = whisper(TestCard.of(folder, "AI Trader"))) {
            IOException broken = assertThrows(IOException.class, () -> TestCard.ask(whisper));

            assertTrue(broken.getMessage().contains("Die Modelldatei fehlt"), broken.getMessage());
            assertEquals(broken.getMessage(), whisper.problem());
            int tried = TestModel.starts(folder, "whisper").size();
            whisper.wake();
            whisper.ahead();
            assertFalse(whisper.loading());
            assertEquals(tried, TestModel.starts(folder, "whisper").size());

            Files.delete(folder.resolve("whisper.broken"));
            TestCard.ask(whisper); // whoever waits for it tries again all the same
            assertNull(whisper.problem());
        }
    }

    @Test
    void readsWhatTheDriversToolSays() {
        assertArrayEquals(new long[]{16_303, 5_840}, GraphicsCard.NvidiaSmi.parse("16303, 5840\r\n"));
        assertNull(GraphicsCard.NvidiaSmi.parse("NVIDIA-SMI has failed because it couldn't communicate with the driver."));
    }

    @Test
    void aModelsIdIsMadeOfItsNameAnywhere() {
        assertEquals("qwen3-tts-12hz-1.7b-customvoice", GraphicsCard.Model.id("Qwen3-TTS-12Hz-1.7B-CustomVoice"));
        assertThrows(IllegalArgumentException.class, () -> new GraphicsCard.Model("../x", "X", 1, true));
    }
}
