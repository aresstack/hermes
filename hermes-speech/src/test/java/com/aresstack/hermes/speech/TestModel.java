package com.aresstack.hermes.speech;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * The process of a model for the tests: it says that it was started and what it takes of the card's memory, needs
 * a moment to load, and then answers on its port, one request after the other like the real ones.
 */
public final class TestModel {
    private TestModel() {
    }

    /** Arguments: the folder of the {@link TestCard}, its id, its megabytes, how long it loads, the port. */
    public static void main(String[] arguments) throws Exception {
        Path folder = Path.of(arguments[0]);
        long pid = ProcessHandle.current().pid();
        Files.writeString(folder.resolve(arguments[1] + ".starts"), pid + "\n", StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
        if (Files.exists(folder.resolve(arguments[1] + ".broken"))) {
            System.out.println("Die Modelldatei fehlt");
            System.exit(3);
        }
        Files.createDirectories(folder.resolve("memory"));
        Files.writeString(folder.resolve("memory").resolve(Long.toString(pid)), arguments[2]);
        Thread.sleep(Long.parseLong(arguments[3]));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(arguments[4])), 0);
        Object turn = new Object();
        server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().equals("/ask")) {
                synchronized (turn) {
                    pause(folder.resolve(arguments[1] + ".slow." + pid));
                }
            }
            byte[] answer = Long.toString(pid).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
    }

    /** How long a request takes, in milliseconds: what the file says. */
    private static void pause(Path slow) throws java.io.IOException {
        try {
            Thread.sleep(Files.exists(slow) ? Long.parseLong(Files.readString(slow)) : 20);
        } catch (InterruptedException ended) {
            Thread.currentThread().interrupt();
        }
    }

    /** The processes that were started for a model so far. */
    static List<Long> starts(Path folder, String id) throws Exception {
        Path starts = folder.resolve(id + ".starts");
        return Files.exists(starts) ? Files.readAllLines(starts).stream().map(Long::parseLong).toList() : List.of();
    }

    static boolean running(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }
}
