package com.aresstack.hermes.speech;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** speech.cpp's server as far as {@link QwenVoice} needs it: notes each request and answers it with a short WAV. */
public final class FakeSpeechServe {
    private FakeSpeechServe() {
    }

    /** Arguments: the folder for the notes, the port. */
    public static void main(String[] arguments) throws Exception {
        Path folder = Path.of(arguments[0]);
        Files.writeString(folder.resolve("no-update-check"), String.valueOf(System.getenv("SPEECH_NO_UPDATE_CHECK")));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(arguments[1])), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/v1/audio/speech", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Files.writeString(folder.resolve("request"), exchange.getRequestMethod() + " " + request);
            boolean refused = request.contains("unsprechbar");
            byte[] answer = refused ? "{\"error\":{\"message\":\"no speech\"}}".getBytes(StandardCharsets.UTF_8)
                    : Wav.encode(new float[2_400], 24_000);
            exchange.sendResponseHeaders(refused ? 400 : 200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
    }
}
