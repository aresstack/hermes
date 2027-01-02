package com.aresstack.hermes.speech;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * A graphics card in a folder for the tests: its memory is what {@code total.txt} says, and what the running
 * {@link TestModel}s say they take of it. Also a program of its own that uses this card ({@link #main}), because
 * what the library promises is about several programs.
 */
public final class TestCard {
    /** A model counts as in use for this long after it was used. */
    static final Duration IN_USE = Duration.ofSeconds(2);

    private TestCard() {
    }

    static GraphicsCard of(Path folder, String program) {
        return of(folder, program, IN_USE);
    }

    static GraphicsCard of(Path folder, String program, Duration inUse) {
        return new GraphicsCard(folder.resolve("graphics-card"), program, ProcessGuard.ofThisSystem(),
                () -> memory(folder), inUse);
    }

    /** What is in use; null when the test does not say how many megabytes the card has. */
    private static GraphicsMemory.Use memory(Path folder) {
        try {
            if (!Files.exists(folder.resolve("total.txt"))) return null;
            long total = Long.parseLong(Files.readString(folder.resolve("total.txt")).strip());
            long used = 0;
            for (Path taken : list(folder.resolve("memory"))) {
                long pid = Long.parseLong(taken.getFileName().toString());
                if (TestModel.running(pid)) used += Long.parseLong(Files.readString(taken).strip());
            }
            return new GraphicsMemory.Use(used << 20, total << 20);
        } catch (IOException unreadable) {
            throw new java.io.UncheckedIOException(unreadable);
        }
    }

    static List<Path> list(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return List.of();
        try (Stream<Path> files = Files.list(folder)) {
            return files.toList();
        }
    }

    /** A model server as a program uses it; its process is a {@link TestModel}. */
    static ModelServer server(Path folder, GraphicsCard card, String id, int megabytes, int loadMillis) {
        return new ModelServer(card, new GraphicsCard.Model(id, "Modell " + id, megabytes, true),
                folder.resolve(id + ".log"), Duration.ofSeconds(30),
                port -> process(folder, id, megabytes, loadMillis, port), port -> { });
    }

    static ProcessBuilder process(Path folder, String id, int megabytes, int loadMillis, int port) {
        return java(TestModel.class, folder.toString(), id, Integer.toString(megabytes),
                Integer.toString(loadMillis), Integer.toString(port))
                .redirectErrorStream(true).redirectOutput(folder.resolve(id + ".log").toFile());
    }

    /** Waits until nothing goes on in the background any more, so that the test's folder can be deleted. */
    static void quiet() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (Thread.getAllStackTraces().keySet().stream().map(Thread::getName).anyMatch(name ->
                name.startsWith("hermes-load-") || name.equals("hermes-graphics-card"))) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("A model is still being loaded");
            Thread.sleep(20);
        }
    }

    /** A request to the model; the answer is the process that gave it. */
    static long ask(ModelServer server) throws IOException, InterruptedException {
        return Long.parseLong(new String(server.post(server.port(), "/ask", "text/plain", new byte[0],
                Duration.ofSeconds(20)), StandardCharsets.UTF_8));
    }

    /** A program file that runs a class of the tests, for what starts a program by its file. */
    static Path program(Path folder, Class<?> program) throws IOException {
        boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        StringBuilder call = new StringBuilder(windows ? "@" : "#!/bin/sh\nexec ");
        for (String word : java(program).command()) call.append('"').append(word).append("\" ");
        Path file = folder.resolve(program.getSimpleName() + (windows ? ".cmd" : ".sh"));
        Files.writeString(file, call.append(windows ? "%*\r\n" : "\"$@\"\n"));
        file.toFile().setExecutable(true);
        return file;
    }

    /** The call that runs a class of the tests in a process of its own. */
    static ProcessBuilder java(Class<?> program, String... arguments) {
        Set<String> places = new LinkedHashSet<>();
        for (Class<?> needed : List.of(program, GraphicsCard.class, com.google.gson.JsonObject.class,
                com.sun.jna.Native.class)) {
            try {
                places.add(Path.of(needed.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
            } catch (java.net.URISyntaxException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-preview",
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xmx64m", "-cp",
                String.join(File.pathSeparator, places), program.getName()));
        command.addAll(List.of(arguments));
        return new ProcessBuilder(command);
    }

    /** Another program that uses the library, as the test drives it. */
    static final class Program implements AutoCloseable {
        private final Process process;
        private final BufferedWriter in;
        private final BufferedReader out;

        Program(Path folder, String name) throws IOException {
            process = java(TestCard.class, folder.toString(), name)
                    .redirectError(ProcessBuilder.Redirect.appendTo(folder.resolve("program-" + name + ".log").toFile()))
                    .start();
            in = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        }

        /** Gives the command without waiting for what becomes of it. */
        Program tell(String command) throws IOException {
            in.write(command);
            in.newLine();
            in.flush();
            return this;
        }

        String answer() throws IOException {
            String line = out.readLine();
            if (line == null) throw new IOException("The program has ended");
            return line;
        }

        String say(String command) throws IOException {
            return tell(command).answer();
        }

        /** Ends as a program does that closes what it has opened. */
        void end() throws Exception {
            tell("end");
            process.waitFor();
        }

        /** Ends in the middle of whatever it is doing, without a chance to clean up. */
        void kill() throws Exception {
            process.destroyForcibly().waitFor();
        }

        @Override
        public void close() {
            process.destroyForcibly();
        }
    }

    /**
     * A program that uses models of the card in the folder: {@code ask <model>}, {@code ahead <model>},
     * {@code ready <model>}, {@code leave <model>}, {@code describe}, {@code end}. Every model takes 4 GB.
     */
    public static void main(String[] arguments) throws Exception {
        Path folder = Path.of(arguments[0]);
        GraphicsCard card = of(folder, arguments[1]);
        Map<String, ModelServer> models = new ConcurrentHashMap<>();
        BufferedReader commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        java.io.PrintStream answers = new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8);
        for (String line; (line = commands.readLine()) != null; ) {
            String[] words = line.split(" ");
            ModelServer model = words.length < 2 ? null
                    : models.computeIfAbsent(words[1], id -> server(folder, card, id, 4_096, 500));
            try {
                switch (words[0]) {
                    case "ask" -> answers.println(ask(model));
                    case "ahead" -> {
                        model.ahead();
                        answers.println("ok");
                    }
                    case "ready" -> answers.println(model.ready());
                    case "leave" -> {
                        models.remove(words[1]).close();
                        answers.println("ok");
                    }
                    case "describe" -> answers.println(card.describe());
                    case "end" -> {
                        models.values().forEach(ModelServer::close);
                        return;
                    }
                    default -> answers.println("? " + line);
                }
            } catch (IOException failed) {
                answers.println(failed.getMessage());
            }
        }
    }
}
