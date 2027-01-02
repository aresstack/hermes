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
 * speech.cpp's worker with a dialogue model: one process that holds the model on the graphics card for one
 * conversation and speaks JSON Lines on its standard input and output (speech.cpp, {@code docs/worker.md},
 * protocol 4). Ending the process is what frees the graphics memory.
 *
 * <p>The worker keeps no time: it answers each frame of the microphone with one frame of its own as soon as it has
 * computed it, one frame ahead of what it hears.</p>
 */
final class HaruWorker implements AutoCloseable {
    /** The protocol this class speaks; a worker that announces another one is refused. */
    static final int PROTOCOL = 4;
    private static final String CONVERSATION = "gespraech";
    private static final String VOICE = "stimme";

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

    /** What the model computes with and in. */
    record Model(int rate, int frameSamples, String device, String version, String weights) {
    }

    private static final Object ENDED = new Object();

    private final Link link;
    private final OutputStream to;
    private final BlockingQueue<Object> answers = new LinkedBlockingQueue<>();
    private final Model model;
    private volatile boolean closed;
    private int maxSeconds;
    private int sent;

    /**
     * Starts the worker and waits until the model is loaded.
     *
     * @param program    speech.cpp's executable
     * @param file       the model file
     * @param device     {@code gpu}, {@code cpu} or a device speech.cpp names
     * @param maxSeconds the longest a conversation may last, which the worker reserves memory for
     * @param log        where the worker's own messages go
     * @param patience   how long loading the model may take, in seconds
     */
    static HaruWorker start(Path program, Path file, String device, int maxSeconds, Path log, int patience)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(program.toString(), "worker", file.toString(),
                "--device", device, "--max-seconds", Integer.toString(maxSeconds)));
        Files.createDirectories(log.toAbsolutePath().getParent());
        ProcessBuilder builder = new ProcessBuilder(command).directory(program.toAbsolutePath().getParent().toFile())
                .redirectError(ProcessBuilder.Redirect.appendTo(log.toFile()));
        // The worker never asks whether a newer release is out, and it finds its own libraries beside it.
        builder.environment().put("SPEECH_NO_UPDATE_CHECK", "1");
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            builder.environment().merge("LD_LIBRARY_PATH", program.toAbsolutePath().getParent().toString(),
                    (old, own) -> own + java.io.File.pathSeparator + old);
        }
        Process process;
        try {
            process = builder.start();
        } catch (IOException notStarted) {
            throw new IOException("speech.cpp ließ sich nicht starten: " + notStarted.getMessage());
        }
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
                }
            }
        };
        try {
            return new HaruWorker(link, maxSeconds, patience);
        } catch (IOException | InterruptedException | RuntimeException failed) {
            link.close();
            throw failed;
        }
    }

    /** Reads the worker's first message; the caller closes the link when this fails. */
    HaruWorker(Link link, int maxSeconds, int patience) throws IOException, InterruptedException {
        this.link = link;
        this.to = link.to();
        this.maxSeconds = maxSeconds;
        Thread reader = new Thread(this::read, "hermes-haru-worker");
        reader.setDaemon(true);
        reader.start();
        JsonObject ready = next(patience, "Das Modell war nach " + patience + " Sekunden noch nicht geladen.");
        String type = text(ready, "type");
        if ("fatal".equals(type)) throw new IOException(explain(ready.getAsJsonObject("error"), maxSeconds));
        if (!"ready".equals(type)) throw new IOException("speech.cpp begann mit einer unerwarteten Meldung: " + type);
        int protocol = ready.has("protocol") ? ready.get("protocol").getAsInt() : -1;
        if (protocol != PROTOCOL) {
            throw new IOException("speech.cpp spricht Protokoll " + protocol + ", Hermes kennt " + PROTOCOL + ".");
        }
        JsonObject information = ready.getAsJsonObject("model");
        if (information == null || !"dialogue".equals(text(information, "task"))
                || !information.has("frame_samples")) {
            throw new IOException("Die Modelldatei ist kein Gesprächsmodell.");
        }
        model = new Model(information.get("sample_rate").getAsInt(), information.get("frame_samples").getAsInt(),
                text(information, "device"), text(ready, "version"), text(information, "weight_type"));
    }

    Model model() {
        return model;
    }

    private void read() {
        try (BufferedReader out = new BufferedReader(new InputStreamReader(link.from(), StandardCharsets.UTF_8))) {
            for (String line; (line = out.readLine()) != null; ) {
                if (line.isBlank()) continue;
                JsonElement message = JsonParser.parseString(line);
                // The protocol has nothing but JSON objects on this stream; anything else is a defect.
                if (!message.isJsonObject()) throw new IOException("keine Meldung: " + shortened(line));
                answers.add(message.getAsJsonObject());
            }
        } catch (IOException | RuntimeException broken) {
            // The end of the stream says the same as this: the worker is gone.
        }
        answers.add(ENDED);
    }

    private JsonObject next(int seconds, String late) throws IOException, InterruptedException {
        Object answer = answers.poll(seconds, TimeUnit.SECONDS);
        if (answer == null) throw new IOException(late);
        if (answer == ENDED) {
            answers.add(ENDED);
            String words = closed ? "" : link.lastWords();
            throw new IOException(closed ? "Das Gespräch ist beendet."
                    : "speech.cpp hat sich beendet" + (words.isEmpty() ? "." : " (" + words + ")."));
        }
        return (JsonObject) answer;
    }

    private void send(JsonObject message) throws IOException {
        try {
            to.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            to.flush();
        } catch (IOException gone) {
            String words = closed ? "" : link.lastWords();
            throw new IOException(closed ? "Das Gespräch ist beendet."
                    : "speech.cpp nimmt nichts mehr an" + (words.isEmpty() ? "." : " (" + words + ")."));
        }
    }

    /** Adds the recording whose voice the model takes over; encoding it takes a few seconds. */
    void addVoice(Path recording) throws IOException, InterruptedException {
        JsonObject request = new JsonObject();
        request.addProperty("type", "add_voice");
        request.addProperty("id", VOICE);
        request.addProperty("name", VOICE);
        request.addProperty("path", recording.toAbsolutePath().toString());
        send(request);
        JsonObject answer = next(300, "Die Referenzaufnahme war nach fünf Minuten noch nicht verarbeitet.");
        if (!"end".equals(text(answer, "type"))) {
            throw new IOException("Die Referenzaufnahme ließ sich nicht verwenden: "
                    + (answer.has("error") ? text(answer.getAsJsonObject("error"), "message") : answer));
        }
    }

    /**
     * Begins the conversation and returns the model's first frame, which it gives before it has heard anything.
     *
     * @param voice true when {@link #addVoice} gave it a voice to speak with
     */
    ConversationVoice.Frame open(ConversationVoice.Opening opening, boolean voice)
            throws IOException, InterruptedException {
        JsonObject request = new JsonObject();
        request.addProperty("type", "dialogue");
        request.addProperty("id", CONVERSATION);
        request.addProperty("sample_rate", model.rate());
        request.addProperty("language", opening.language());
        request.addProperty("max_seconds", opening.maxSeconds());
        if (voice) request.addProperty("voice", VOICE);
        ConversationVoice.Card card = opening.card();
        if (card != null) {
            add(request, "name", card.name());
            add(request, "persona", card.persona());
            add(request, "gender", card.gender());
            add(request, "backchannel", card.backchannel());
            add(request, "other_name", card.otherName());
            add(request, "relationship", card.relationship());
            add(request, "situation", card.situation());
        }
        maxSeconds = opening.maxSeconds();
        send(request);
        return frame(120, "Haru hat nach zwei Minuten noch nicht begonnen.");
    }

    private static void add(JsonObject request, String option, String value) {
        if (value != null && !value.isBlank()) request.addProperty(option, value.strip());
    }

    /** Gives the model one frame of the microphone and returns its frame for it. */
    ConversationVoice.Frame step(float[] microphone) throws IOException, InterruptedException {
        if (microphone.length != model.frameSamples()) {
            throw new IllegalArgumentException("Ein Takt hat " + model.frameSamples() + " Abtastwerte, nicht "
                    + microphone.length);
        }
        JsonObject chunk = new JsonObject();
        chunk.addProperty("type", "chunk");
        chunk.addProperty("id", CONVERSATION);
        chunk.addProperty("seq", sent++);
        chunk.addProperty("pcm", encode(microphone));
        send(chunk);
        return frame(30, "Haru antwortet seit 30 Sekunden nicht mehr.");
    }

    private ConversationVoice.Frame frame(int seconds, String late) throws IOException, InterruptedException {
        JsonObject answer = next(seconds, late);
        String type = text(answer, "type");
        if ("chunk".equals(type)) {
            return new ConversationVoice.Frame(decode(text(answer, "pcm")), text(answer, "text"), true);
        }
        if ("error".equals(type)) throw new IOException(explain(answer.getAsJsonObject("error"), maxSeconds));
        throw new IOException("speech.cpp beendete das Gespräch mit „" + type + "“.");
    }

    /** What went wrong, in the user's language, with the worker's own words behind it. */
    static String explain(JsonObject error, int maxSeconds) {
        if (error == null) return "speech.cpp meldet einen Fehler ohne Angabe.";
        String code = text(error, "code"), option = text(error, "option"), message = text(error, "message");
        String cause = message.isEmpty() ? "" : " (speech.cpp: " + message + ")";
        return switch (code) {
            case "out_of_memory" -> "Der Grafikspeicher reicht für ein Gespräch von " + maxSeconds
                    + " Sekunden nicht. Die Obergrenze wurde nicht gesenkt." + cause;
            case "out_of_range" -> "max_seconds".equals(option)
                    ? "Das Gespräch hat die eingestellte Höchstdauer von " + maxSeconds + " Sekunden erreicht."
                    : "speech.cpp lehnt einen Wert ab" + (option.isEmpty() ? "" : " (" + option + ")") + "." + cause;
            case "device" -> "Die Grafikkarte ließ sich für Haru nicht benutzen." + cause;
            case "model_file" -> "Die Modelldatei ist nicht brauchbar." + cause;
            case "io" -> "Eine Datei ließ sich nicht lesen." + cause;
            default -> "speech.cpp meldet einen Fehler (" + code + ")." + cause;
        };
    }

    private static String text(JsonObject object, String member) {
        JsonElement value = object == null ? null : object.get(member);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static String shortened(String line) {
        return line.length() <= 120 ? line : line.substring(0, 120) + "…";
    }

    /** 16-bit little-endian samples in base64, as the worker reads them. */
    static String encode(float[] samples) {
        ByteBuffer pcm = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float sample : samples) {
            pcm.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(sample * 32768f))));
        }
        return Base64.getEncoder().encodeToString(pcm.array());
    }

    static float[] decode(String base64) {
        ByteBuffer pcm = ByteBuffer.wrap(Base64.getDecoder().decode(base64)).order(ByteOrder.LITTLE_ENDIAN);
        float[] samples = new float[pcm.remaining() / 2];
        for (int i = 0; i < samples.length; i++) samples[i] = pcm.getShort() / 32768f;
        return samples;
    }

    /** Ends the conversation and the worker; the graphics memory is free when this returns. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            JsonObject hangUp = new JsonObject();
            hangUp.addProperty("type", "hang_up");
            hangUp.addProperty("id", CONVERSATION);
            to.write((hangUp + "\n").getBytes(StandardCharsets.UTF_8));
            to.flush();
        } catch (IOException gone) {
            // It has ended by itself.
        }
        link.close();
    }
}
