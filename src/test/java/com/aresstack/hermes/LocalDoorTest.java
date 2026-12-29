package com.aresstack.hermes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The door on a real loopback port, with a voice and an ear that only record what they were asked. */
class LocalDoorTest {
    @TempDir Path home;
    private HermesApplication.RunningServer running;
    private String address;
    private String token;
    private final List<String> spoken = new ArrayList<>();
    private final List<String> listened = new ArrayList<>();
    private final java.util.concurrent.CountDownLatch heardSoFar = new java.util.concurrent.CountDownLatch(1);
    private final java.util.concurrent.CountDownLatch readSoFar = new java.util.concurrent.CountDownLatch(1);
    private final java.util.concurrent.CountDownLatch followed = new java.util.concurrent.CountDownLatch(1);

    @BeforeEach
    void start() throws Exception {
        int free;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            free = probe.getLocalPort();
        }
        // As in production, with OAuth on the MCP root: the door must not be behind that check, it has its own.
        HermesConfig config = HermesConfig.from(Map.of("SERVER_PORT", String.valueOf(free), "HERMES_HOME", home.toString(),
                "PUBLIC_ORIGIN", "https://hermes.example.org", "CENTRAL_OAUTH_ISSUER", "https://login.example.org"), home);
        running = HermesApplication.serve(config, List.of(), secret -> new LocalDoor(new LocalDoor.Speaker() {
            @Override
            public String speak(String voice, java.io.Reader text) throws Exception {
                StringBuilder all = new StringBuilder();
                char[] chunk = new char[64];
                int read;
                while ((read = text.read(chunk)) >= 0) all.append(chunk, 0, read);
                spoken.add((voice == null ? "" : voice + ": ") + all);
                return "Gesprochen: 1 Satz";
            }

            @Override
            public String speak(String voice, java.io.Reader text, java.util.function.Consumer<String> saying)
                    throws Exception {
                String answer = speak(voice, text);
                saying.accept("Die Zinsen bleiben.");
                // The voice is still in its first sentence until the follower has read where it is.
                if (!followed.await(5, java.util.concurrent.TimeUnit.SECONDS)) return "zu spät";
                saying.accept("Für jetzt.");
                return answer;
            }
        }, new LocalDoor.Listener() {
            @Override
            public LocalDoor.Heard listen(int max, int wait, int pause, boolean cue) {
                listened.add(max + "/" + wait + "/" + pause + "/" + cue);
                return new LocalDoor.Heard("Guten Morgen", "");
            }

            @Override
            public LocalDoor.Heard listenOpen(int max, int wait, int pause, java.util.function.Consumer<String> soFar,
                                              java.util.function.Consumer<String> interrupting) {
                if (pause == 701) throw new UnsupportedOperationException();
                listened.add("open " + max + "/" + wait + "/" + pause);
                interrupting.accept("Die Zinsen bleiben.");
                soFar.accept("Warte");
                return new LocalDoor.Heard("Warte, eine Frage.", "");
            }

            @Override
            public LocalDoor.Heard listen(int max, int wait, int pause, boolean cue,
                                          java.util.function.Consumer<String> soFar) throws Exception {
                listened.add("live " + max + "/" + wait + "/" + pause + "/" + cue);
                if (pause == 601) throw new IllegalStateException("Kein Mikrofon gefunden.");
                soFar.accept("Guten");
                heardSoFar.countDown();
                if (pause == 602) throw new IllegalStateException("Die Aufnahme ist abgebrochen.");
                // The speaker goes on until the caller has read the first words.
                if (!readSoFar.await(5, java.util.concurrent.TimeUnit.SECONDS)) return new LocalDoor.Heard("zu spät", "");
                soFar.accept("Guten Morgen zu samen");
                return new LocalDoor.Heard("Guten Morgen zusammen.", "");
            }
        }, () -> {
            listened.add("stop");
            return true;
        }, () -> "Stimme: bereit", new LocalDoor.Generators() {
            @Override
            public String list() {
                return "{\"generators\":[]}";
            }

            @Override
            public String install(String generator) {
                if (!"orpheus".equals(generator)) throw new IllegalArgumentException("Kein Sprachgenerator: " + generator);
                listened.add("install " + generator);
                return "Orpheus wird geladen";
            }

            @Override
            public String cancel(String generator) {
                listened.add("cancel " + generator);
                return "abgebrochen";
            }
        }, secret));
        address = Files.readString(home.resolve("local-endpoint.txt"));
        token = Files.readString(home.resolve("local-token.txt"));
    }

    @AfterEach
    void stop() {
        running.close();
    }

    private HttpURLConnection open(String path, String method, String bearer) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(address + path).toURL().openConnection();
        connection.setRequestMethod(method);
        if (bearer != null) connection.setRequestProperty("Authorization", "Bearer " + bearer);
        return connection;
    }

    private static String body(HttpURLConnection connection) throws Exception {
        var stream = connection.getResponseCode() < 400 ? connection.getInputStream() : connection.getErrorStream();
        return stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    void theAddressAndAFreshTokenAreWrittenIntoHermesHome() {
        assertEquals("http://127.0.0.1:" + running.port() + "/local", address);
        assertEquals(64, token.length());
    }

    @Test
    void textWrittenPieceByPieceIsSpokenAsOneUtterance() throws Exception {
        HttpURLConnection connection = open("/speak", "POST", token);
        connection.setDoOutput(true);
        connection.setChunkedStreamingMode(16);
        connection.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
        try (OutputStream out = connection.getOutputStream()) {
            out.write("Die Zinsen ".getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.write("bleiben, wie sie sind. Für jetzt.".getBytes(StandardCharsets.UTF_8));
        }

        assertEquals(200, connection.getResponseCode());
        assertEquals("Gesprochen: 1 Satz", body(connection));
        assertEquals(List.of("Die Zinsen bleiben, wie sie sind. Für jetzt."), spoken);
    }

    @Test
    void whoFollowsANamedUtteranceLearnsEachSentenceWhenItStartsToSound() throws Exception {
        // The follower may come before the utterance: it then waits for its first sentence.
        HttpURLConnection follower = open("/speak/marks?id=utterance-1", "GET", token);
        assertEquals(200, follower.getResponseCode());
        var lines = new java.io.BufferedReader(new java.io.InputStreamReader(follower.getInputStream(), StandardCharsets.UTF_8));
        java.util.concurrent.CompletableFuture<String> answer = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                HttpURLConnection connection = open("/speak?marks=utterance-1", "POST", token);
                connection.setDoOutput(true);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write("Die Zinsen bleiben. Für jetzt.".getBytes(StandardCharsets.UTF_8));
                }
                return connection.getResponseCode() + " " + body(connection);
            } catch (Exception failed) {
                return failed.toString();
            }
        });

        assertEquals("{\"saying\":\"Die Zinsen bleiben.\"}", lines.readLine());
        assertFalse(answer.isDone(), "the place is told while the voice still speaks");
        followed.countDown();
        assertEquals("{\"saying\":\"Für jetzt.\"}", lines.readLine());
        assertEquals(null, lines.readLine(), "the utterance is over, and so is following it");
        assertEquals("200 Gesprochen: 1 Satz", answer.get(5, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test
    void anUtteranceNobodyFollowsIsSpokenAsEver() throws Exception {
        followed.countDown();
        HttpURLConnection connection = open("/speak?marks=utterance-2", "POST", token);
        connection.setDoOutput(true);
        try (OutputStream out = connection.getOutputStream()) {
            out.write("Guten Abend.".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(200, connection.getResponseCode());
        assertEquals(400, open("/speak/marks?id=..", "GET", token).getResponseCode());
    }

    @Test
    void theVoiceNamedInTheAddressSpeaksTheText() throws Exception {
        HttpURLConnection connection = open("/speak?voice=de_DE-ramona-low", "POST", token);
        connection.setDoOutput(true);
        // No content type: Java then announces a form, and the text must still arrive as the text.
        try (OutputStream out = connection.getOutputStream()) {
            out.write("Guten Abend.".getBytes(StandardCharsets.UTF_8));
        }

        assertEquals(200, connection.getResponseCode());
        assertEquals(List.of("de_DE-ramona-low: Guten Abend."), spoken);
    }

    @Test
    void listeningAnswersWhatWasHeardAndKeepsTheNumbersInBounds() throws Exception {
        HttpURLConnection connection = open("/listen?max=500&wait=20&pause=800&cue=false", "POST", token);

        assertEquals(200, connection.getResponseCode());
        assertEquals("{\"text\":\"Guten Morgen\",\"note\":\"\"}", body(connection));
        assertEquals(List.of("80/20/800/false"), listened);
    }

    @Test
    void liveListeningSaysWhatIsUnderstoodWhileTheUserStillSpeaks() throws Exception {
        HttpURLConnection connection = open("/listen?pause=800&cue=false&live=true", "POST", token);

        assertEquals(200, connection.getResponseCode());
        assertTrue(connection.getContentType().startsWith("application/x-ndjson"));
        try (var lines = new java.io.BufferedReader(new java.io.InputStreamReader(connection.getInputStream(),
                StandardCharsets.UTF_8))) {
            // The first words arrive although the listener has not returned yet.
            assertEquals("{\"partial\":\"Guten\"}", lines.readLine());
            readSoFar.countDown();
            assertEquals("{\"partial\":\"Guten Morgen zu samen\"}", lines.readLine());
            assertEquals("{\"text\":\"Guten Morgen zusammen.\",\"note\":\"\"}", lines.readLine());
            assertEquals(null, lines.readLine());
        }
        assertEquals(List.of("live 40/12/800/false"), listened);
    }

    @Test
    void aFailureBeforeTheFirstWordsIsAnsweredAsWithoutLive() throws Exception {
        HttpURLConnection connection = open("/listen?pause=601&live=true", "POST", token);

        assertEquals(409, connection.getResponseCode());
        assertEquals("Kein Mikrofon gefunden.", body(connection));
    }

    @Test
    void aFailureAfterTheFirstWordsIsTheLastLine() throws Exception {
        HttpURLConnection connection = open("/listen?pause=602&live=true", "POST", token);

        assertEquals(200, connection.getResponseCode());
        assertEquals("{\"partial\":\"Guten\"}\n{\"error\":\"Die Aufnahme ist abgebrochen.\"}\n", body(connection));
    }

    @Test
    void openListeningTellsWhenTheUserTakesTheWordAndThenWhatTheySaid() throws Exception {
        HttpURLConnection connection = open("/listen/open?pause=700", "POST", token);

        assertEquals(200, connection.getResponseCode());
        assertEquals("{\"interrupting\":\"Die Zinsen bleiben.\"}\n{\"partial\":\"Warte\"}\n"
                + "{\"text\":\"Warte, eine Frage.\",\"note\":\"\"}\n", body(connection));
        assertEquals(List.of("open 60/20/700"), listened);
    }

    @Test
    void aListenerThatCannotHearWhileHermesSpeaksDoesNotOfferOpenListening() throws Exception {
        HttpURLConnection connection = open("/listen/open?pause=701", "POST", token);

        assertEquals(404, connection.getResponseCode());
    }

    @Test
    void aRunningRecordingCanBeEndedFromOutside() throws Exception {
        HttpURLConnection connection = open("/listen/stop", "POST", token);

        assertEquals(200, connection.getResponseCode());
        assertEquals("Aufnahme beendet", body(connection));
        assertEquals(List.of("stop"), listened);
    }

    @Test
    void withoutTheTokenOrWithAWrongOneNothingIsSpokenOrHeard() throws Exception {
        assertEquals(401, open("/listen", "POST", null).getResponseCode());
        assertEquals(401, open("/listen", "POST", "0".repeat(64)).getResponseCode());
        assertEquals(401, open("/status", "GET", null).getResponseCode());
        assertTrue(listened.isEmpty());
    }

    @Test
    void aRequestThatCameThroughAProxyIsRefusedEvenWithTheToken() throws Exception {
        HttpURLConnection connection = open("/listen", "POST", token);
        connection.setRequestProperty("X-Forwarded-For", "203.0.113.7");

        assertEquals(403, connection.getResponseCode());
        assertFalse(body(connection).contains(token));
        assertTrue(listened.isEmpty());
    }

    @Test
    void theStatusIsReadableWithTheToken() throws Exception {
        HttpURLConnection connection = open("/status", "GET", token);

        assertEquals(200, connection.getResponseCode());
        assertEquals("Stimme: bereit", body(connection));
    }

    @Test
    void theGeneratorsAreListedFetchedAndStoppedOnlyWithTheToken() throws Exception {
        HttpURLConnection list = open("/voices", "GET", token);
        assertEquals(200, list.getResponseCode());
        assertEquals("{\"generators\":[]}", body(list));
        assertTrue(list.getContentType().startsWith("application/json"));

        assertEquals(401, open("/voices/install?generator=orpheus", "POST", null).getResponseCode());
        assertEquals("Orpheus wird geladen", body(open("/voices/install?generator=orpheus", "POST", token)));
        assertEquals("abgebrochen", body(open("/voices/cancel?generator=orpheus", "POST", token)));
        assertEquals(409, open("/voices/install?generator=kokoro", "POST", token).getResponseCode());
        assertTrue(listened.containsAll(List.of("install orpheus", "cancel orpheus")), listened.toString());
    }
}
