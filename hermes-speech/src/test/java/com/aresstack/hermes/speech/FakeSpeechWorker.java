package com.aresstack.hermes.speech;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A worker for tests: it says one line first and answers every message it gets with the lines a function gives
 * for it, over pipes as a real worker does over its standard input and output.
 */
public final class FakeSpeechWorker implements SpeechCppWorker.Link {
    /** What a worker with Haru says when its model is loaded. */
    static final String READY = "{\"type\":\"ready\",\"protocol\":4,\"version\":\"0.21.0\",\"model\":{\"task\":"
            + "\"dialogue\",\"sample_rate\":24000,\"frame_samples\":3200,\"device\":\"Vulkan0\"}}";

    /** Every message the worker got, in order. */
    final List<JsonObject> received = new CopyOnWriteArrayList<>();
    /** What the worker is said to have written about its end. */
    volatile String lastWords = "";
    /** True once the worker saw its input end, as a real one does when it is to stop. */
    volatile boolean ended;

    private final OutputStream to;
    private final InputStream from;

    /**
     * @param first   the worker's first line; null for a worker that ends without a word
     * @param answers the lines the worker answers a message with
     */
    FakeSpeechWorker(String first, Function<JsonObject, List<String>> answers) throws IOException {
        Pipe in = Pipe.open(), out = Pipe.open();
        to = Channels.newOutputStream(in.sink());
        from = Channels.newInputStream(out.source());
        OutputStream says = Channels.newOutputStream(out.sink());
        Thread worker = new Thread(() -> {
            try (BufferedReader hears = new BufferedReader(new InputStreamReader(
                    Channels.newInputStream(in.source()), StandardCharsets.UTF_8)); says) {
                if (first == null) return;
                says.write((first + "\n").getBytes(StandardCharsets.UTF_8));
                says.flush();
                for (String line; (line = hears.readLine()) != null; ) {
                    JsonObject message = JsonParser.parseString(line).getAsJsonObject();
                    received.add(message);
                    for (String answer : answers.apply(message)) {
                        says.write((answer + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    says.flush();
                }
            } catch (IOException | RuntimeException gone) {
                // The test has closed its end.
            } finally {
                ended = true;
            }
        }, "fake-speech-worker");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * The same as a process of its own, started as speech.cpp's worker is; one whose model file is not there says so
     * and ends.
     */
    public static void main(String[] arguments) throws IOException {
        boolean there = java.nio.file.Files.exists(java.nio.file.Path.of(arguments[1]));
        System.err.println(String.join(" ", arguments));
        System.out.println(there ? READY : error("fatal", "model_file", null, "no such file"));
        BufferedReader hears = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        while (there && hears.readLine() != null) System.out.println(chunk(0.25f, "Wort"));
    }

    /** One frame of the worker's sound as a {@code chunk}: every sample has that value. */
    static String chunk(float value, String text) {
        float[] sound = new float[3200];
        java.util.Arrays.fill(sound, value);
        JsonObject chunk = new JsonObject();
        chunk.addProperty("type", "chunk");
        chunk.addProperty("id", "gespraech");
        chunk.addProperty("pcm", SpeechCppWorker.encode(sound));
        chunk.addProperty("text", text);
        return chunk.toString();
    }

    /** An {@code error} as the worker reports one. */
    static String error(String type, String code, String option, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        if (option != null) error.addProperty("option", option);
        error.addProperty("message", message);
        JsonObject line = new JsonObject();
        line.addProperty("type", type);
        line.add("error", error);
        return line.toString();
    }

    /** The messages of one type the worker got. */
    List<JsonObject> received(String type) {
        return received.stream().filter(message -> type.equals(SpeechCppWorker.text(message, "type"))).toList();
    }

    @Override
    public OutputStream to() {
        return to;
    }

    @Override
    public InputStream from() {
        return from;
    }

    @Override
    public String lastWords() {
        return lastWords;
    }

    @Override
    public void close() {
        try {
            to.close();
        } catch (IOException alreadyClosed) {
            // The worker has gone.
        }
    }
}
