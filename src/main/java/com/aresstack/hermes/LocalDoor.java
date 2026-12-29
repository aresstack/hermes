package com.aresstack.hermes;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ear and voice for other programs on this computer, e.g. an application that lets the user talk with its own
 * assistant. The MCP root serves an outside assistant through the webserver and OAuth; this door is for programs
 * that run as the same user on the same machine and cannot take part in that.
 *
 * <ul>
 *   <li>{@code POST /local/speak?voice=}: the body is the text, UTF-8, and may still be written while Hermes
 *       already speaks its first sentences (a chunked upload). Answers when the last word has been spoken.
 *       {@code voice} is optional: a Piper voice id or a generator's speaker ({@code orpheus:Thomas}) for
 *       this utterance, or several separated by commas of which the first that can speak right now does, so a
 *       program with several speakers gives each a voice of its own.</li>
 *   <li>{@code POST /local/speak?marks=<name>} with {@code GET /local/speak/marks?id=<name>}: the caller names
 *       the utterance and follows it with the second call, which answers one JSON object per line,
 *       {@code {"saying": sentence}}, at the moment each sentence starts to sound, and ends with the utterance.
 *       So a program that shows the text can mark the sentence being spoken.</li>
 *   <li>{@code POST /local/listen?wait=&max=&pause=&cue=&live=}: opens the microphone until the user has spoken
 *       and paused; answers {@code {"text": ..., "note": ...}}. With {@code live=true} the answer is one JSON
 *       object per line and begins while the user still speaks: {@code {"partial": ...}} for what has been
 *       understood so far, each replacing the one before, and the usual object as the last line.</li>
 *   <li>{@code POST /local/listen/open?wait=&max=&pause=}: the user's next turn in a conversation in which the
 *       microphone stays open. No tone, and it may be called while Hermes speaks: the user can begin in the
 *       middle of a sentence, and Hermes then falls silent at once. What counts is words of the user's own, not
 *       noise, not listening along ("mhm"), not Hermes's own voice from the loudspeakers. Answers one JSON object
 *       per line: {@code {"interrupting": sentence}} once, at the moment the user takes the word while Hermes
 *       has it (the sentence the voice was cut off in, empty when it had not begun), {@code {"partial": ...}} as
 *       with {@code live}, and the usual object as the last line. {@code wait} counts only while Hermes is
 *       silent and has nothing to say.</li>
 *   <li>{@code POST /local/listen/stop}: ends the recording that is running at once, without waiting for the
 *       pause; the waiting {@code /local/listen} then answers with what was said so far.</li>
 *   <li>{@code GET /local/status}: voice and recognition, as the status tool says it.</li>
 *   <li>{@code GET /local/voices}: the speech generators beyond Piper as JSON: their speakers, what fetching one
 *       costs, whether it is on the machine and how far a download is.</li>
 *   <li>{@code POST /local/voices/install?generator=} and {@code POST /local/voices/cancel?generator=}: fetch a
 *       generator's runtime and model because the user asked for it, and stop that.</li>
 * </ul>
 *
 * <p>Who may use it: whoever can read the token Hermes writes into the user's own folder at start
 * ({@code local-token.txt} in Hermes's home, beside {@code local-endpoint.txt} with the address). A request that
 * came through a proxy is refused whatever it carries, so the door cannot be reached from the network through the
 * webserver in front of Hermes.</p>
 */
public final class LocalDoor extends HttpServlet {
    /** Speaks text that may still be arriving; returns a line about what was spoken. */
    @FunctionalInterface
    public interface Speaker {
        /** @param voice the voice the caller asked for (a Piper voice id), or null for the usual one */
        String speak(String voice, Reader text) throws Exception;

        /**
         * As above, and tells every sentence at the moment it starts to sound. A speaker that cannot tell says
         * nothing.
         */
        default String speak(String voice, Reader text, java.util.function.Consumer<String> saying) throws Exception {
            return speak(voice, text);
        }
    }

    /** The speech generators the user may add: what there is, fetch one, stop fetching. */
    public interface Generators {
        /** JSON, as {@code Voices.catalogue()} writes it. */
        String list();

        String install(String generator);

        String cancel(String generator);
    }

    /** Listens until the user has spoken and paused. */
    @FunctionalInterface
    public interface Listener {
        Heard listen(int maxSeconds, int waitSeconds, int pauseMillis, boolean cue) throws Exception;

        /**
         * As above, and says what has been understood so far while the user still speaks; each call of
         * {@code soFar} replaces the one before. A listener that cannot do that says nothing before the end.
         */
        default Heard listen(int maxSeconds, int waitSeconds, int pauseMillis, boolean cue,
                             java.util.function.Consumer<String> soFar) throws Exception {
            return listen(maxSeconds, waitSeconds, pauseMillis, cue);
        }

        /**
         * The user's next turn while the microphone stays open, see {@code /local/listen/open}. A listener that
         * cannot hear while Hermes speaks does not offer it.
         *
         * @param interrupting told once when the user takes the word while Hermes has it
         */
        default Heard listenOpen(int maxSeconds, int waitSeconds, int pauseMillis,
                                 java.util.function.Consumer<String> soFar,
                                 java.util.function.Consumer<String> interrupting) throws Exception {
            throw new UnsupportedOperationException();
        }
    }

    /** @param note what went differently than expected, e.g. that nobody spoke; empty when nothing did */
    public record Heard(String text, String note) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Speaker speaker;
    private final Listener listener;
    private final java.util.function.Supplier<String> status;
    private final java.util.function.BooleanSupplier stopListening;
    private final byte[] token;
    private final Generators generators;
    /** What a caller chose to name an utterance whose place it wants to follow. */
    private static final java.util.regex.Pattern MARKS = java.util.regex.Pattern.compile("[A-Za-z0-9-]{8,64}");
    /** Ends the sentences of one utterance; compared by identity. */
    @SuppressWarnings("StringOperationCanBeSimplified")
    private static final String SPOKEN = new String("");
    /** How long a follower waits for the next sentence before it gives up, in seconds. */
    private static final int FOLLOW_SECONDS = 300;
    /**
     * Per named utterance the sentences that have started to sound and nobody has fetched yet. Whoever comes
     * first, speaker or follower, opens the entry; the follower takes it away. An utterance nobody follows
     * leaves a few lines behind, so only the newest ones are kept.
     */
    private final Map<String, java.util.concurrent.BlockingQueue<String>> marks = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, java.util.concurrent.BlockingQueue<String>> eldest) {
                    return size() > 16;
                }
            });

    public LocalDoor(Speaker speaker, Listener listener, java.util.function.Supplier<String> status, String token) {
        this(speaker, listener, () -> false, status, token);
    }

    /** @param stopListening ends the recording that is running and says whether there was one */
    public LocalDoor(Speaker speaker, Listener listener, java.util.function.BooleanSupplier stopListening,
                     java.util.function.Supplier<String> status, String token) {
        this(speaker, listener, stopListening, status, null, token);
    }

    /** @param generators the speech generators the user may add, or null when there are none */
    public LocalDoor(Speaker speaker, Listener listener, java.util.function.BooleanSupplier stopListening,
                     java.util.function.Supplier<String> status, Generators generators, String token) {
        this.generators = generators;
        if (token == null || token.length() < 32) throw new IllegalArgumentException("The local token is too short");
        this.speaker = speaker;
        this.listener = listener;
        this.stopListening = stopListening;
        this.status = status;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Writes the token and the door's address into Hermes's home. The token is a new one at every start: a
     * program reads the file when it needs the door, so an old token is of no use to anyone.
     */
    public static void announce(Path home, String host, int port, String token) throws IOException {
        Files.createDirectories(home);
        Files.writeString(home.resolve("local-token.txt"), token);
        Files.writeString(home.resolve("local-endpoint.txt"), "http://" + host + ":" + port + "/local");
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (refused(request, response)) return;
        if ("/speak/marks".equals(request.getPathInfo())) {
            follow(queried(request, "id"), response);
            return;
        }
        if ("/voices".equals(request.getPathInfo()) && generators != null) {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType("application/json; charset=utf-8");
            response.getOutputStream().write(generators.list().getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (!"/status".equals(request.getPathInfo())) {
            plain(response, HttpServletResponse.SC_NOT_FOUND, "Unknown path");
            return;
        }
        plain(response, HttpServletResponse.SC_OK, status.get());
    }

    /**
     * Where the voice is in the utterance of this name: one line {@code {"saying": sentence}} at the moment
     * each sentence starts to sound, until the utterance is over. May be asked before the utterance begins.
     */
    private void follow(String id, HttpServletResponse response) throws IOException {
        if (id == null || !MARKS.matcher(id).matches()) {
            plain(response, HttpServletResponse.SC_BAD_REQUEST, "id: 8 to 64 letters, digits or hyphens");
            return;
        }
        java.util.concurrent.BlockingQueue<String> sentences = marks.computeIfAbsent(id,
                name -> new java.util.concurrent.LinkedBlockingQueue<>());
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/x-ndjson; charset=utf-8");
        response.flushBuffer();
        try {
            while (true) {
                String sentence = sentences.poll(FOLLOW_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                if (sentence == null || sentence == SPOKEN) return;
                write(response, Map.of("saying", sentence));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            marks.remove(id, sentences);
        }
    }

    /** Speaks; with a name for the utterance, its sentences are kept for whoever follows it. */
    private String speak(HttpServletRequest request) throws Exception {
        String voice = queried(request, "voice"), id = queried(request, "marks");
        if (id == null || !MARKS.matcher(id).matches()) return speaker.speak(voice, request.getReader());
        java.util.concurrent.BlockingQueue<String> sentences = marks.computeIfAbsent(id,
                name -> new java.util.concurrent.LinkedBlockingQueue<>());
        try {
            return speaker.speak(voice, request.getReader(), sentences::add);
        } finally {
            sentences.add(SPOKEN);
        }
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (refused(request, response)) return;
        String path = request.getPathInfo() == null ? "" : request.getPathInfo();
        try {
            switch (path) {
                case "/speak" -> {
                    request.setCharacterEncoding("UTF-8");
                    plain(response, HttpServletResponse.SC_OK, speak(request));
                }
                case "/listen" -> {
                    int max = number(request, "max", 40, 5, 80), wait = number(request, "wait", 12, 2, 60);
                    int pause = number(request, "pause", 1500, 600, 5000);
                    boolean cue = !"false".equals(request.getParameter("cue"));
                    if ("true".equals(request.getParameter("live"))) {
                        listenLive(response, soFar -> listener.listen(max, wait, pause, cue, soFar));
                        return;
                    }
                    Heard heard = listener.listen(max, wait, pause, cue);
                    response.setStatus(HttpServletResponse.SC_OK);
                    response.setContentType("application/json; charset=utf-8");
                    response.getOutputStream().write(JSON.writeValueAsBytes(answer(heard)));
                }
                case "/listen/open" -> {
                    int max = number(request, "max", 60, 5, 180), wait = number(request, "wait", 20, 2, 120);
                    int pause = number(request, "pause", 900, 400, 5000);
                    Object line = new Object();
                    try {
                        listenLive(response, line, soFar -> listener.listenOpen(max, wait, pause, soFar, sentence -> {
                            synchronized (line) {
                                try {
                                    response.setStatus(HttpServletResponse.SC_OK);
                                    response.setContentType("application/x-ndjson; charset=utf-8");
                                    write(response, Map.of("interrupting", sentence == null ? "" : sentence));
                                } catch (IOException | RuntimeException left) {
                                    stopListening.getAsBoolean();
                                }
                            }
                        }));
                    } catch (UnsupportedOperationException notOffered) {
                        plain(response, HttpServletResponse.SC_NOT_FOUND, "Unknown path");
                    }
                }
                case "/listen/stop" -> plain(response, HttpServletResponse.SC_OK,
                        stopListening.getAsBoolean() ? "Aufnahme beendet" : "Es lief keine Aufnahme");
                case "/voices/install" -> {
                    if (generators == null) plain(response, HttpServletResponse.SC_NOT_FOUND, "Unknown path");
                    else plain(response, HttpServletResponse.SC_OK, generators.install(queried(request, "generator")));
                }
                case "/voices/cancel" -> {
                    if (generators == null) plain(response, HttpServletResponse.SC_NOT_FOUND, "Unknown path");
                    else plain(response, HttpServletResponse.SC_OK, generators.cancel(queried(request, "generator")));
                }
                default -> plain(response, HttpServletResponse.SC_NOT_FOUND, "Unknown path");
            }
        } catch (IllegalArgumentException | IllegalStateException unusable) {
            // Said for the user: no text, voice not there yet, no microphone.
            plain(response, HttpServletResponse.SC_CONFLICT, String.valueOf(unusable.getMessage()));
        } catch (IOException gone) {
            throw gone;
        } catch (Exception failed) {
            plain(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    failed.getClass().getSimpleName() + ": " + failed.getMessage());
        }
    }

    private static Map<String, Object> answer(Heard heard) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("text", heard.text());
        answer.put("note", heard.note());
        return answer;
    }

    /**
     * Listening that tells while the user speaks: one JSON object per line, {@code {"partial": ...}} for what
     * has been understood so far and at the end the usual {@code {"text": ..., "note": ...}}. Nothing is sent
     * before the first preview, so a failure before it is answered with its status as without {@code live};
     * after that a failure is the last line, {@code {"error": ...}}.
     */
    private void listenLive(HttpServletResponse response, Listening listening) throws Exception {
        listenLive(response, new Object(), listening);
    }

    /** Listens and is told what has been understood so far. */
    @FunctionalInterface
    private interface Listening {
        Heard listen(java.util.function.Consumer<String> soFar) throws Exception;
    }

    /** @param line whoever else writes lines of this answer holds it while writing */
    private void listenLive(HttpServletResponse response, Object line, Listening listening) throws Exception {
        boolean[] begun = {false}, gone = {false};
        java.util.function.Consumer<String> soFar = text -> {
            synchronized (line) {
                if (gone[0]) return;
                try {
                    begin(response, begun);
                    write(response, Map.of("partial", text));
                } catch (IOException | RuntimeException left) {
                    // Nobody is waiting for the text any more: the microphone need not stay open.
                    gone[0] = true;
                    stopListening.getAsBoolean();
                }
            }
        };
        Map<String, Object> last;
        try {
            last = answer(listening.listen(soFar));
        } catch (Exception failed) {
            synchronized (line) {
                if (!begun[0] && !response.isCommitted()) throw failed;
            }
            String said = failed instanceof IllegalArgumentException || failed instanceof IllegalStateException
                    ? String.valueOf(failed.getMessage()) : failed.getClass().getSimpleName() + ": " + failed.getMessage();
            last = Map.of("error", said);
        }
        synchronized (line) {
            if (gone[0]) return;
            begin(response, begun);
            write(response, last);
        }
    }

    private static void begin(HttpServletResponse response, boolean[] begun) {
        if (begun[0]) return;
        begun[0] = true;
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/x-ndjson; charset=utf-8");
    }

    private static void write(HttpServletResponse response, Map<String, Object> object) throws IOException {
        response.getOutputStream().write(JSON.writeValueAsBytes(object));
        response.getOutputStream().write('\n');
        response.flushBuffer();
    }

    /** True when the request was answered with a refusal. */
    private boolean refused(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (request.getHeader("X-Forwarded-For") != null || request.getHeader("Forwarded") != null
                || request.getHeader("X-Forwarded-Host") != null || request.getHeader("Via") != null) {
            plain(response, HttpServletResponse.SC_FORBIDDEN, "Only for programs on this computer");
            return true;
        }
        String header = request.getHeader("Authorization");
        byte[] given = header != null && header.startsWith("Bearer ")
                ? header.substring(7).strip().getBytes(StandardCharsets.UTF_8) : new byte[0];
        if (!MessageDigest.isEqual(token, given)) {
            plain(response, HttpServletResponse.SC_UNAUTHORIZED, "The local token is missing or wrong");
            return true;
        }
        return false;
    }

    /**
     * A value from the address only. The servlet's own parameters would also read the body of a request that
     * says nothing about its content, and the body is the text to speak.
     */
    private static String queried(HttpServletRequest request, String name) {
        String query = request.getQueryString();
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                String value = java.net.URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8).strip();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private static int number(HttpServletRequest request, String name, int fallback, int least, int most) {
        String value = request.getParameter(name);
        if (value == null || value.isBlank()) return fallback;
        try {
            return Math.max(least, Math.min(most, Integer.parseInt(value.strip())));
        } catch (NumberFormatException notANumber) {
            return fallback;
        }
    }

    private static void plain(HttpServletResponse response, int status, String text) throws IOException {
        response.setStatus(status);
        response.setContentType("text/plain; charset=utf-8");
        response.getOutputStream().write(String.valueOf(text).getBytes(StandardCharsets.UTF_8));
    }
}
