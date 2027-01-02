package com.aresstack.hermes.speech;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * A model behind a small HTTP server of its own on a loopback port, as one program sees it: joined when another
 * program has it on the graphics card already, started otherwise ({@link GraphicsCard}), and loaded again when it
 * went away. The server takes the requests of all programs and computes them one after the other.
 *
 * <p>A speech model that comes with such a server needs nothing but this class: the call that starts it, and a
 * first request.</p>
 */
final class ModelServer implements AutoCloseable {
    /** The call that starts the server; it answers {@code GET /} on the port once the model is loaded. */
    @FunctionalInterface
    interface Command {
        ProcessBuilder on(int port) throws IOException;
    }

    /** A first request for nothing, so that the first real one does not have to wait. */
    @FunctionalInterface
    interface FirstRequest {
        void on(int port) throws IOException, InterruptedException;
    }

    private static final Logger LOG = Logger.getLogger(ModelServer.class.getName());
    /** A model that did not start is not tried again at once: most causes do not go away by themselves. */
    private static final Duration REST = Duration.ofMinutes(5);
    /** How long a card that had no room is not asked again: looking at it costs the start of a program. */
    private static final Duration FULL = Duration.ofSeconds(5);

    private final GraphicsCard card;
    private final GraphicsCard.Model model;
    private final Path log;
    private final Duration patience;
    private final Command command;
    private final FirstRequest firstRequest;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Object loading = new Object();
    private final AtomicBoolean waitingForRoom = new AtomicBoolean();
    private volatile GraphicsCard.Use use;
    private volatile boolean ready;
    private volatile boolean closed;
    private volatile Thread worker;
    /** True while somebody needs the model that is being loaded; false while it is only loaded ahead. */
    private volatile boolean wanted;
    private volatile boolean held;
    private volatile String problem;
    /** When the model may be loaded again without anybody waiting for it, as {@link System#nanoTime()}. */
    private volatile long notBefore = System.nanoTime();
    /** When somebody who needs the model may ask for room again. */
    private volatile long fullUntil = System.nanoTime();
    /** When it was last loaded again because it had gone; 0 before the first time. */
    private volatile long replaced;

    /**
     * @param log      where the server writes what it has to say; its last lines explain a failed start
     * @param patience how long loading the model may take
     */
    ModelServer(GraphicsCard card, GraphicsCard.Model model, Path log, Duration patience, Command command,
                FirstRequest firstRequest) {
        this.card = card;
        this.model = model;
        this.log = log;
        this.patience = patience;
        this.command = command;
        this.firstRequest = firstRequest;
    }

    /** True when the next request is computed without a wait for the model. */
    boolean ready() {
        GraphicsCard.Use running = use;
        return ready && running != null && running.alive();
    }

    /** True while the model is being loaded, here or by the program this one waits for. */
    boolean loading() {
        return worker != null;
    }

    /** Why the model could not be loaded the last time; null when it could. */
    String problem() {
        return problem;
    }

    /**
     * Loads the model in the background so that it is there when somebody needs it, into memory that nothing else
     * needs. When there is none, it is loaded as soon as another model has gone.
     */
    void ahead() {
        inBackground(false);
    }

    /**
     * Loads the model in the background because it is needed now: models that nobody is using make room. After a
     * failed start nothing happens for a while, so that asking often does no harm.
     */
    void wake() {
        if (System.nanoTime() - fullUntil >= 0) inBackground(true);
    }

    /**
     * Says that the model is needed without a break from now on, or no longer: until then no other one takes its
     * place. Loads nothing.
     */
    synchronized void held(boolean on) {
        held = on;
        GraphicsCard.Use running = use;
        if (running != null) running.held(on);
    }

    private synchronized void inBackground(boolean now) {
        if (ready() || closed) return;
        if (worker != null) {
            wanted |= now;
            return;
        }
        if (System.nanoTime() - notBefore < 0) return;
        wanted |= now;
        Thread thread = new Thread(() -> {
            boolean full = false;
            try {
                synchronized (loading) {
                    if (!ready()) load();
                }
            } catch (GraphicsCard.Refused refused) {
                full = true;
            } catch (IOException | RuntimeException failed) {
                // Kept in problem().
            } catch (InterruptedException ended) {
                // This program ends.
            } finally {
                synchronized (this) {
                    worker = null;
                    wanted = false;
                }
            }
            // Only now: what it waits for may be there already, and this thread would stand in its own way.
            if (full) waitForRoom();
        }, "hermes-load-" + model.id());
        thread.setDaemon(true);
        worker = thread;
        thread.start();
    }

    /**
     * Loads the model as soon as another one has left the card.
     *
     * @return false when there is none that could
     */
    private boolean waitForRoom() {
        if (closed || !waitingForRoom.compareAndSet(false, true)) return true;
        boolean told = false;
        try {
            told = card.whenRoom(model, () -> {
                waitingForRoom.set(false);
                ahead();
            });
        } catch (IOException unreadable) {
            // As below.
        } catch (InterruptedException ended) {
            Thread.currentThread().interrupt();
        }
        // Otherwise it is loaded when somebody needs it.
        if (!told) waitingForRoom.set(false);
        return told;
    }

    /** The port the model answers on, for a request now; loads the model and waits for it when it is not there. */
    int port() throws IOException, InterruptedException {
        if (!ready()) {
            // Before the turn: whoever is loading it ahead shall know that somebody is waiting.
            wanted = true;
            synchronized (loading) {
                wanted = true;
                try {
                    if (!ready()) load();
                } finally {
                    wanted = false;
                }
            }
        }
        GraphicsCard.Use running = use;
        if (running == null) throw over();
        running.used();
        return running.port();
    }

    /**
     * Sends one request to the model and returns the answer's body.
     *
     * @param port     where the model answers, see {@link #port()}
     * @param patience how long the answer may take, with the requests of other programs before it; a server that
     *                 takes longer is ended and started anew
     */
    byte[] post(int port, String path, String contentType, byte[] body, Duration patience)
            throws IOException, InterruptedException {
        GraphicsCard.Use asked = use;
        HttpResponse<byte[]> response;
        try {
            response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(patience).header("Content-Type", contentType)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (HttpTimeoutException hanging) {
            // Whoever asks next gets a new one; its end is noticed like any other.
            if (ready && asked != null && asked.port() == port) asked.discard();
            throw new IOException(model.title() + " hat nach " + patience.toSeconds() + " Sekunden nicht geantwortet");
        }
        // The first request of a model that is only loaded ahead is no use of it.
        if (ready && asked != null) asked.used();
        if (response.statusCode() != 200) {
            String reason = new String(response.body(), StandardCharsets.UTF_8).replaceAll("\\s+", " ").strip();
            throw new IOException(model.title() + " antwortet mit HTTP " + response.statusCode() + ": "
                    + (reason.length() > 300 ? reason.substring(0, 300) + "…" : reason));
        }
        return response.body();
    }

    private void load() throws IOException, InterruptedException {
        try {
            loadNow();
            problem = null;
        } catch (GraphicsCard.Refused refused) {
            // That can be different before long.
            problem = refused.getMessage();
            fullUntil = System.nanoTime() + FULL.toNanos();
            throw refused;
        } catch (IOException | RuntimeException failed) {
            problem = failed.getMessage() == null ? failed.toString() : failed.getMessage();
            notBefore = System.nanoTime() + REST.toNanos();
            throw failed;
        }
    }

    private void loadNow() throws IOException, InterruptedException {
        for (boolean again = false; ; ) {
            ready = false;
            leave();
            if (closed) throw over();
            boolean now = wanted;
            GraphicsCard.Use found;
            try {
                GraphicsCard.Start start = port -> command.on(port).start();
                found = now ? card.use(model, start) : card.ahead(model, start);
            } catch (GraphicsCard.Refused refused) {
                // Somebody has come to need it meanwhile, which weighs more than having it ready.
                if (!now && wanted) continue;
                throw refused;
            }
            use = found;
            try {
                awaitAnswer(found);
                firstRequest.on(found.port());
                found.loaded();
                if (wanted) found.used();
                synchronized (this) {
                    if (held) found.held(true);
                }
                found.whenEnded(() -> ended(found));
                ready = true;
                return;
            } catch (IOException failed) {
                if (closed) {
                    leave();
                    throw over();
                }
                if (found.madeRoom()) {
                    // Another program needed the card more; whoever needs this model now asks for room in turn.
                    if (wanted) continue;
                    leave();
                    throw new GraphicsCard.Refused(model.title() + " hat auf der Grafikkarte Platz gemacht.");
                }
                // One that runs but does not answer helps nobody, whoever started it: it is ended for all of them.
                boolean died = !found.alive();
                found.discard();
                // Another program's server that went away, or a port that somebody else was quicker to take.
                if (again || !(died || !found.started())) throw failed;
                again = true;
                LOG.info(model.title() + " antwortet nicht (" + failed.getMessage() + "), wird neu geladen");
            } catch (InterruptedException | RuntimeException failed) {
                leave();
                throw failed;
            }
        }
    }

    private static IOException over() {
        return new IOException("Hermes ist beendet.");
    }

    private void awaitAnswer(GraphicsCard.Use running) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + patience.toNanos();
        while (System.nanoTime() < deadline) {
            if (closed) throw over();
            if (!running.alive()) {
                throw new IOException(model.title() + " hat sich beim Laden beendet: " + lastLines(log));
            }
            if (wanted) running.used();
            try {
                // One that another program has loaded may be computing for that one right now.
                http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + running.port() + "/"))
                        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.discarding());
                return;
            } catch (IOException notYet) {
                Thread.sleep(300);
            }
        }
        throw new IOException(model.title() + " war nach " + patience.toMinutes() + " Minuten nicht geladen: "
                + lastLines(log));
    }

    /** The server has gone. When nobody took it off the card, it crashed or was ended along with its starter. */
    private void ended(GraphicsCard.Use gone) {
        if (closed || use != gone) return;
        ready = false;
        if (gone.madeRoom()) {
            LOG.info(model.title() + " hat auf der Grafikkarte Platz gemacht und kommt wieder, sobald dort Platz ist");
            // The one it has left for may be gone again already.
            if (!waitForRoom()) ahead();
            return;
        }
        // Once, at once: whoever speaks next shall not wait for it. One that keeps crashing waits until it is asked.
        long now = System.nanoTime();
        if (replaced != 0 && now - replaced < REST.toNanos()) return;
        replaced = now;
        LOG.info(model.title() + " ist beendet worden und wird neu geladen");
        ahead();
    }

    private void leave() {
        GraphicsCard.Use running = use;
        use = null;
        if (running != null) running.close();
    }

    static String lastLines(Path log) {
        try {
            List<String> lines = List.of(new String(Files.readAllBytes(log), StandardCharsets.UTF_8).split("\\R"));
            String text = String.join(" | ", lines.subList(Math.max(0, lines.size() - 6), lines.size()))
                    .replaceAll("\\s+", " ").strip();
            return text.length() > 400 ? "…" + text.substring(text.length() - 400) : text;
        } catch (IOException | RuntimeException unreadable) {
            return "kein Protokoll lesbar";
        }
    }

    /** Leaves the model; its server ends when no other program uses it. */
    @Override
    public void close() {
        closed = true;
        Thread loader = worker;
        if (loader != null) loader.interrupt();
        leave();
    }
}
