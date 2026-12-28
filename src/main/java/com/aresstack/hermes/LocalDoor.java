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
 *   <li>{@code POST /local/listen?wait=&max=&pause=&cue=}: opens the microphone until the user has spoken and
 *       paused; answers {@code {"text": ..., "note": ...}}.</li>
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

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (refused(request, response)) return;
        String path = request.getPathInfo() == null ? "" : request.getPathInfo();
        try {
            switch (path) {
                case "/speak" -> {
                    request.setCharacterEncoding("UTF-8");
                    plain(response, HttpServletResponse.SC_OK, speaker.speak(queried(request, "voice"), request.getReader()));
                }
                case "/listen" -> {
                    Heard heard = listener.listen(number(request, "max", 40, 5, 80), number(request, "wait", 12, 2, 60),
                            number(request, "pause", 1500, 600, 5000), !"false".equals(request.getParameter("cue")));
                    Map<String, Object> answer = new LinkedHashMap<>();
                    answer.put("text", heard.text());
                    answer.put("note", heard.note());
                    response.setStatus(HttpServletResponse.SC_OK);
                    response.setContentType("application/json; charset=utf-8");
                    response.getOutputStream().write(JSON.writeValueAsBytes(answer));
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
