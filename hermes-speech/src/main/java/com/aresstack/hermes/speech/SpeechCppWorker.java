package com.aresstack.hermes.speech;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * speech.cpp's worker: one process that holds one model on the graphics card and speaks JSON Lines on its standard
 * input and output (speech.cpp, {@code docs/worker.md}, protocol 4). Which model it holds and what is asked of it
 * is the caller's: this class starts it, waits until the model is loaded, passes messages both ways and ends it.
 * Ending the process is what frees the graphics memory. A worker serves nobody but the program that started it;
 * the {@link GraphicsCard} makes room for it and tells the other programs that it is there.
 */
final class SpeechCppWorker implements AutoCloseable {
    /** The protocol this class speaks; a worker that announces another one is refused. */
    static final int PROTOCOL = 4;

    /** The way to a worker; tests put a worker of their own behind it. */
    interface Link extends AutoCloseable {
        /** The worker's standard input. */
        OutputStream to();

        /** The worker's standard output. */
        InputStream from();

        /** What the worker wrote about its end, for an error message; empty when it said nothing. */
        String lastWords();

        /** Ends the worker, at once when it does not end by itself. */
        @Override
        void close();
    }

    /** The worker said no, in speech.cpp's own categories ({@code docs/c-api.md}, Errors). */
    static final class Failure extends IOException {
        private final String code;
        private final String option;

        Failure(String code, String option, String message) {
            super(message);
            this.code = code;
            this.option = option;
        }

        /** E.g. {@code out_of_memory}, {@code device}, {@code model_file}, {@code out_of_range}. */
        String code() {
            return code;
        }

        /** The input the error concerns, e.g. {@code max_seconds}; empty when it names none. */
        String option() {
            return option;
        }
    }

    private static final Object ENDED = new Object();

    private final Link link;
    private final OutputStream to;
    private final BlockingQueue<Object> answers = new LinkedBlockingQueue<>();
    private final JsonObject ready;
    private volatile boolean closed;

    /**
     * Starts the worker and waits until the model is loaded, also onto a card that has too little room for it.
     *
     * @param card     the graphics card, where models that nobody is using make room
     * @param onCard   the model as the card knows it
     * @param program  speech.cpp's executable
     * @param model    the model file
     * @param device   {@code gpu}, {@code cpu} or a device speech.cpp names; never {@code auto}, which would move
     *                 a model to the processor without a word
     * @param options  request options as flags, the defaults of every request, e.g. {@code --max-seconds 900}
     * @param log      where the worker's own messages go
     * @param patience how long loading the model may take, in seconds
     */
    static SpeechCppWorker start(GraphicsCard card, GraphicsCard.Model onCard, Path program, Path model,
                                 String device, List<String> options, Path log, int patience)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(program.toString(), "worker", model.toString(),
                "--device", device));
        command.addAll(options);
        Files.createDirectories(log.toAbsolutePath().getParent());
        Path home = program.toAbsolutePath().getParent();
        ProcessBuilder builder = new ProcessBuilder(command).directory(home.toFile())
                .redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
        // The worker never asks whether a newer release is out, and it finds its own libraries beside it.
        builder.environment().put("SPEECH_NO_UPDATE_CHECK", "1");
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            builder.environment().merge("LD_LIBRARY_PATH", home.toString(),
                    (old, own) -> own + java.io.File.pathSeparator + old);
        }
        Process[] started = new Process[1];
        GraphicsCard.Use use = card.insist(onCard, port -> {
            try {
                return started[0] = builder.start();
            } catch (IOException notStarted) {
                throw new IOException("speech.cpp ließ sich nicht starten: " + notStarted.getMessage());
            }
        });
        Process process = started[0];
        Link link = new Link() {
            @Override
            public OutputStream to() {
                return process.getOutputStream();
            }

            @Override
            public InputStream from() {
                return process.getInputStream();
            }

            @Override
            public String lastWords() {
                try {
                    process.waitFor(2, TimeUnit.SECONDS);
                    List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
                    String words = String.join(" ", lines.subList(Math.max(0, lines.size() - 3), lines.size())).strip();
                    return (process.isAlive() ? "" : "Code " + process.exitValue() + (words.isEmpty() ? "" : ", "))
                            + words;
                } catch (IOException | RuntimeException unreadable) {
                    return "";
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return "";
                }
            }

            @Override
            public void close() {
                try {
                    process.getOutputStream().close();
                } catch (IOException alreadyClosed) {
                    // The worker has gone.
                }
                try {
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        process.descendants().forEach(ProcessHandle::destroyForcibly);
                        process.destroyForcibly();
                        process.waitFor(5, TimeUnit.SECONDS);
                    }
                } catch (InterruptedException interrupted) {
                    process.destroyForcibly();
                    Thread.currentThread().interrupt();
                } finally {
                    use.close();
                }
            }
        };
        try {
            SpeechCppWorker worker = new SpeechCppWorker(link, patience);
            use.loaded();
            return worker;
        } catch (IOException | InterruptedException | RuntimeException failed) {
            link.close();
            throw failed;
        }
    }

    /** Reads the worker's first message; the caller closes the link when this fails. */
    SpeechCppWorker(Link link, int patience) throws IOException, InterruptedException {
        this.link = link;
        this.to = link.to();
        Thread reader = new Thread(this::read, "hermes-speech-cpp-worker");
        reader.setDaemon(true);
        reader.start();
        JsonObject first = next(patience, "Das Modell war nach " + patience + " Sekunden noch nicht geladen.");
        String type = text(first, "type");
        if ("fatal".equals(type)) throw failure(first.getAsJsonObject("error"));
        if (!"ready".equals(type)) throw new IOException("speech.cpp begann mit einer unerwarteten Meldung: " + type);
        int protocol = first.has("protocol") ? first.get("protocol").getAsInt() : -1;
        if (protocol != PROTOCOL) {
            throw new IOException("speech.cpp spricht Protokoll " + protocol + ", Hermes kennt " + PROTOCOL + ".");
        }
        if (!first.has("model") || !first.get("model").isJsonObject()) {
            throw new IOException("speech.cpp nennt sein Modell nicht.");
        }
        ready = first;
    }

    /** The worker's {@code ready}: its release as {@code version} and the loaded model as {@code model}. */
    JsonObject ready() {
        return ready;
    }

    /** What the worker says about its model ({@code docs/c-api.md}, Model information as JSON). */
    JsonObject model() {
        return ready.getAsJsonObject("model");
    }

    private void read() {
        try (BufferedReader out = new BufferedReader(new InputStreamReader(link.from(), StandardCharsets.UTF_8))) {
            for (String line; (line = out.readLine()) != null; ) {
                if (line.isBlank()) continue;
                JsonElement message = JsonParser.parseString(line);
                // The protocol has nothing but JSON objects on this stream; anything else is a defect.
                if (!message.isJsonObject()) throw new IOException("keine Meldung");
                answers.add(message.getAsJsonObject());
            }
        } catch (IOException | RuntimeException broken) {
            // The end of the stream says the same as this: the worker is gone.
        }
        answers.add(ENDED);
    }

    /**
     * The worker's next message.
     *
     * @param late what to say when none came within {@code seconds}
     * @throws IOException when none came or the worker has ended
     */
    JsonObject next(int seconds, String late) throws IOException, InterruptedException {
        Object answer = answers.poll(seconds, TimeUnit.SECONDS);
        if (answer == null) throw new IOException(late);
        if (answer == ENDED) {
            answers.add(ENDED);
            String words = closed ? "" : link.lastWords();
            throw new IOException(closed ? "speech.cpp ist beendet."
                    : "speech.cpp hat sich beendet" + (words.isEmpty() ? "." : " (" + words + ")."));
        }
        return (JsonObject) answer;
    }

    /** Sends one message to the worker. */
    void send(JsonObject message) throws IOException {
        try {
            to.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            to.flush();
        } catch (IOException gone) {
            String words = closed ? "" : link.lastWords();
            throw new IOException(closed ? "speech.cpp ist beendet."
                    : "speech.cpp nimmt nichts mehr an" + (words.isEmpty() ? "." : " (" + words + ")."));
        }
    }

    /** The error of a {@code fatal} or {@code error} message, in the user's language with the worker's own words. */
    static Failure failure(JsonObject error) {
        if (error == null) return new Failure("", "", "speech.cpp meldet einen Fehler ohne Angabe.");
        String code = text(error, "code"), option = text(error, "option"), message = text(error, "message");
        String cause = message.isEmpty() ? "" : " (speech.cpp: " + message + ")";
        return new Failure(code, option, switch (code) {
            case "out_of_memory" -> "Der Speicher der Grafikkarte reicht dafür nicht.";
            case "out_of_range" -> "speech.cpp lehnt einen Wert ab" + (option.isEmpty() ? "" : " (" + option + ")") + ".";
            case "device" -> "Die Grafikkarte ließ sich nicht benutzen.";
            case "model_file" -> "Die Modelldatei ist nicht brauchbar.";
            case "io" -> "Eine Datei ließ sich nicht lesen.";
            default -> "speech.cpp meldet einen Fehler" + (code.isEmpty() ? "" : " (" + code + ")") + ".";
        } + cause);
    }

    static String text(JsonObject object, String member) {
        JsonElement value = object == null ? null : object.get(member);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    /** 16-bit little-endian samples in base64, as the worker reads them. */
    static String encode(float[] samples) {
        ByteBuffer pcm = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float sample : samples) {
            pcm.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample * 32768f))));
        }
        return Base64.getEncoder().encodeToString(pcm.array());
    }

    /** The samples of a {@code pcm} member. */
    static float[] decode(String base64) {
        ByteBuffer pcm = ByteBuffer.wrap(Base64.getDecoder().decode(base64)).order(ByteOrder.LITTLE_ENDIAN);
        float[] samples = new float[pcm.remaining() / 2];
        for (int i = 0; i < samples.length; i++) samples[i] = pcm.getShort() / 32768f;
        return samples;
    }

    /** Ends the worker; the graphics memory is free when this returns. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        link.close();
    }
}
