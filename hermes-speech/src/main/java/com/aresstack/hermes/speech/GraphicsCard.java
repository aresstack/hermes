package com.aresstack.hermes.speech;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The graphics card of this computer, which all programs that use this library share: a model lies in its memory
 * once, however many programs use it, whichever of them came first and however often one of them opens the library.
 *
 * <p>No service stands behind it. Every program looks into the same small folder, one at a time
 * ({@link MachineLock}): it says which model is loaded, in which process, on which port, and who uses it. The first
 * program that wants a model starts its process, the next ones find it there and send their requests to the same
 * port, where the model's own server takes them one after the other. The process belongs to none of them: it goes on
 * when the program that started it ends, and it ends with the last program that uses it, also when that one crashed
 * ({@link ProcessGuard}).</p>
 *
 * <p>The card also has an end. Before a model is loaded, its need is compared with what is free; models that nobody
 * is using right now make room, and come back when there is some again. When even that is not enough, loading is
 * refused ({@link Refused}) rather than forced: a card that is overfull makes everything on it slow, also what is
 * being talked with right now.</p>
 */
public final class GraphicsCard {
    /**
     * A model as all programs know it.
     *
     * @param id        the same wherever the same model is meant, e.g. {@code whisper-large-v3}
     * @param title     its name for the user
     * @param megabytes what it takes of the card's memory while it is loaded
     * @param shared    true when its process answers several programs on a port; false when it can serve only the
     *                  program that started it, so that only one can have it at a time
     */
    public record Model(String id, String title, int megabytes, boolean shared) {
        private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,80}");

        public Model {
            if (!ID.matcher(id).matches()) throw new IllegalArgumentException("Not a model id: " + id);
        }

        /** A model's id made of its name somewhere else, e.g. on Hugging Face. */
        static String id(String name) {
            return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-").replaceAll("^[^a-z0-9]+", "");
        }
    }

    /** Starts the process that loads a model. */
    @FunctionalInterface
    public interface Start {
        /** @param port the loopback port a shared model shall answer on */
        Process on(int port) throws IOException;
    }

    /** The card says no for now: no room, or the model serves another program. Asking again later may help. */
    public static final class Refused extends IOException {
        Refused(String reason) {
            super(reason);
        }
    }

    /** How much a program needs a model. */
    private enum Need {
        /** Not yet: it is to be there when it is needed, in memory that nothing else uses. */
        AHEAD,
        /** Now: what nobody is using makes room for it. */
        NOW,
        /** Now, and whoever asked for it has been told that there may be too little room. */
        ANYWAY
    }

    private static final Logger LOG = Logger.getLogger(GraphicsCard.class.getName());
    /** How long a program may keep the others waiting: starting and ending processes takes seconds, not minutes. */
    private static final Duration TURN = Duration.ofSeconds(60);
    /** A program that ends does not wait long for the others. */
    private static final Duration LAST_TURN = Duration.ofSeconds(5);
    /** A model used within this time is in use, so nobody takes it away between two sentences. */
    private static final Duration IN_USE = Duration.ofSeconds(10);
    /** How long a model that was just started counts as still taking its memory. */
    private static final Duration LOADING = Duration.ofMinutes(3);
    /** So much of the desktop's own graphics memory Windows moves out of the way without anyone noticing. */
    private static final int SLACK = 512;
    private static final String NOTE = ".model";
    private static final String MADE_ROOM = ".gewichen";
    private static final String USERS = ".users";
    private static final Pattern USER = Pattern.compile("(\\d+)-(\\d+)-[0-9a-f]+");
    /** Where news of a process that ended is told: on a thread of its own, the system's has hardly any stack. */
    private static final Executor ASIDE = news -> {
        Thread thread = new Thread(news, "hermes-graphics-card");
        thread.setDaemon(true);
        thread.start();
    };

    private final Path folder;
    private final String program;
    private final ProcessGuard guard;
    private final Supplier<GraphicsMemory.Use> gauge;
    private final Duration inUse;

    /**
     * The one card of this computer. Its folder is the same for all programs, also for one that keeps its models
     * somewhere else.
     *
     * @param program this program's name, for the others and the user
     */
    public static GraphicsCard ofThisComputer(String program) {
        return new GraphicsCard(Path.of(System.getProperty("user.home"), ".hermes", "graphics-card"), program,
                ProcessGuard.ofThisSystem(), GraphicsMemory::now, IN_USE);
    }

    /** @param gauge says how full the card is, or null when it cannot tell */
    GraphicsCard(Path folder, String program, ProcessGuard guard, Supplier<GraphicsMemory.Use> gauge, Duration inUse) {
        this.folder = folder;
        this.program = program;
        this.guard = guard;
        this.gauge = gauge;
        this.inUse = inUse;
    }

    /**
     * What the folder says about a loaded model. Programs with another version of this library read it as well, so
     * fields may be added but never change their meaning or go.
     *
     * @param loadingSince when it was started, in milliseconds; 0 once it is loaded
     * @param freeBefore   the card's free megabytes right before it was started; -1 when nobody knows
     */
    private record Loaded(String id, String title, int megabytes, boolean shared, long pid, long started, int port,
                          String guard, long loadingSince, long freeBefore) {
        Optional<ProcessHandle> process() {
            return living(pid, started);
        }

        boolean loading() {
            return System.currentTimeMillis() - loadingSince < LOADING.toMillis();
        }

        String json() {
            JsonObject note = new JsonObject();
            note.addProperty("title", title);
            note.addProperty("megabytes", megabytes);
            note.addProperty("shared", shared);
            note.addProperty("pid", pid);
            note.addProperty("started", started);
            note.addProperty("port", port);
            note.addProperty("guard", guard);
            note.addProperty("loadingSince", loadingSince);
            note.addProperty("freeBefore", freeBefore);
            return note.toString();
        }

        static Loaded of(String id, String json) {
            JsonObject note = JsonParser.parseString(json).getAsJsonObject();
            return new Loaded(id, note.get("title").getAsString(), note.get("megabytes").getAsInt(),
                    note.get("shared").getAsBoolean(), note.get("pid").getAsLong(), note.get("started").getAsLong(),
                    note.get("port").getAsInt(), note.get("guard").getAsString(),
                    note.get("loadingSince").getAsLong(),
                    note.has("freeBefore") ? note.get("freeBefore").getAsLong() : -1);
        }
    }

    /**
     * One program's share in a model.
     *
     * @param used when it last used the model, in milliseconds: 0 when it only has it ready, and {@link #HELD}
     *             while it needs it without a break
     */
    private record User(String program, long used) {
        static final long HELD = Long.MAX_VALUE;
    }

    /**
     * Uses a model now: joins the process that has it loaded, or starts one. Returns as soon as the process runs;
     * the model may still be loading, in this program's process or in one that another program has just started.
     * Models that nobody is using right now make room for it where that is needed.
     *
     * @param start starts the process if there is none yet
     * @throws Refused when there is no room for the model, or when it can serve one program only and does
     */
    public Use use(Model model, Start start) throws IOException, InterruptedException {
        return use(model, start, Need.NOW);
    }

    /**
     * As {@link #use}, but ahead of any use, so that it is there when it is needed: no other model makes room for
     * that, and this one makes room at once for one that is needed, until it has been used itself.
     *
     * @throws Refused also when it would fit only if another model left
     */
    public Use ahead(Model model, Start start) throws IOException, InterruptedException {
        return use(model, start, Need.AHEAD);
    }

    /**
     * As {@link #use}, for somebody who knows that there is too little room ({@link #shortage}) and wants it all the
     * same: what nobody is using makes room, and when that is not enough the model is loaded nevertheless. The
     * system then moves memory of other programs off the card, or the model's own program says that it does not fit.
     *
     * @throws Refused when the model can serve one program only and does
     */
    public Use insist(Model model, Start start) throws IOException, InterruptedException {
        return use(model, start, Need.ANYWAY);
    }

    private Use use(Model model, Start start, Need need) throws IOException, InterruptedException {
        boolean now = need != Need.AHEAD;
        // Long enough for a model that is loading to have taken its memory and for one in use to have come to rest.
        long deadline = System.nanoTime() + inUse.toNanos() * 3 / 2;
        while (true) {
            try (MachineLock turn = turn(TURN)) {
                if (turn == null) {
                    throw new IOException("Ein anderes Programm gibt die Grafikkarte nicht frei (" + folder + ").");
                }
                tidy(model.id());
                Loaded loaded = read(model.id());
                if (loaded != null) {
                    if (!model.shared() || !loaded.shared()) {
                        throw new Refused(loaded.title() + " wird schon benutzt von " + names(loaded.id()) + ".");
                    }
                    Use joined = join(loaded, now);
                    if (joined != null) return joined;
                    forget(loaded.id());
                }
                Room room = room();
                Shortage shortage = room == null ? null : room.shortage(model, now);
                if (shortage == null || !now || !shortage.passing() || System.nanoTime() >= deadline) {
                    if (shortage != null && need != Need.ANYWAY) throw new Refused(shortage.reason());
                    if (room != null) makeRoom(room, model);
                    return begin(model, start, now);
                }
            }
            Thread.sleep(1_000);
        }
    }

    private MachineLock turn(Duration patience) throws IOException, InterruptedException {
        return MachineLock.take(folder.resolve("card.lock"), patience);
    }

    /** Joins a running model; null when its process has ended meanwhile. */
    private Use join(Loaded loaded, boolean now) throws IOException {
        Optional<ProcessHandle> process = loaded.process();
        if (process.isEmpty()) return null;
        ProcessGuard.Hold hold = null;
        if (!loaded.guard().isEmpty()) {
            hold = guard.open(loaded.guard());
            // No guard by that name any more: its last holder has just crashed and the process ends with it. If it
            // does not, the guard is only out of reach (a program in another Windows session), which does no harm.
            if (hold == null && ended(process.get(), 2_000)) return null;
        }
        try {
            Path file = enter(loaded.id(), now);
            LOG.info(loaded.title() + " liegt schon auf der Grafikkarte (Prozess " + loaded.pid() + "), " + program
                    + " benutzt es mit");
            return new Use(loaded, process.get(), hold, file, false, now);
        } catch (IOException | RuntimeException failed) {
            if (hold != null) hold.close();
            throw failed;
        }
    }

    private Use begin(Model model, Start start, boolean now) throws IOException {
        int port = model.shared() ? freePort() : 0;
        GraphicsMemory.Use before = gauge.get();
        // Before the process, so that it is under the guard from its first moment on.
        String name = "hermes-" + model.id() + "-" + UUID.randomUUID();
        ProcessGuard.Hold hold = guard.create(name);
        Process process = null;
        try {
            process = start.on(port);
            boolean guarded = hold != null && hold.take(process.pid());
            Files.deleteIfExists(folder.resolve(model.id() + MADE_ROOM));
            Path file = enter(model.id(), now);
            Loaded loaded = new Loaded(model.id(), model.title(), model.megabytes(), model.shared(), process.pid(),
                    startedAt(process.toHandle()), port, guarded ? name : "", System.currentTimeMillis(),
                    before == null ? -1 : before.free() >> 20);
            write(loaded);
            LOG.info(model.title() + " wird auf die Grafikkarte geladen (Prozess " + process.pid() + ") für " + program);
            return new Use(loaded, process.toHandle(), hold, file, true, now);
        } catch (IOException | RuntimeException failed) {
            if (process != null) end(process.toHandle());
            if (hold != null) hold.close();
            forget(model.id());
            throw failed;
        }
    }

    /**
     * Why a model cannot be loaded.
     *
     * @param passing true when waiting a moment may change it
     */
    private record Shortage(String reason, boolean passing) {
    }

    /**
     * What the card has for another model, in megabytes.
     *
     * @param idle    the models that nobody is using right now, the longest unused one first
     * @param used    what the others take that can come to rest as well
     * @param loading true when a model has not taken all of its memory yet
     * @param holders who has loaded what, for the user
     */
    private record Room(long total, long free, List<Loaded> idle, long used, boolean loading, String holders) {
        /** Null when there is enough for the model, counting what nobody is using if that may go. */
        Shortage shortage(Model model, boolean idleMayGo) {
            long wanted = model.megabytes() - SLACK, possible = free;
            for (Loaded loaded : idle) possible += loaded.megabytes();
            if ((idleMayGo ? possible : free) >= wanted) return null;
            return new Shortage("Auf der Grafikkarte ist kein Platz für " + model.title() + ": gebraucht werden etwa "
                    + gigabytes(model.megabytes()) + ", frei sind " + gigabytes(Math.max(0, free)) + " von "
                    + gigabytes(total) + holders + ".", loading || possible + used >= wanted);
        }
    }

    /** What there is room for right now; null when nobody can say, e.g. because it is not an NVIDIA card. */
    private Room room() {
        GraphicsMemory.Use memory = gauge.get();
        if (memory == null) return null;
        long free = memory.free() >> 20, before = free, coming = 0, used = 0;
        List<Loaded> idle = new ArrayList<>();
        List<String> holders = new ArrayList<>();
        for (Loaded loaded : all()) {
            holders.add(loaded.title() + " (" + names(loaded.id()) + ")");
            if (loaded.loading()) {
                coming += loaded.megabytes();
                before = Math.max(before, loaded.freeBefore());
            }
            // One that serves a single program stays for as long as that program has it.
            if (!loaded.shared()) continue;
            if (lastUsed(loaded.id()) > System.currentTimeMillis() - inUse.toMillis()) used += loaded.megabytes();
            else idle.add(loaded);
        }
        idle.sort(Comparator.comparingLong(loaded -> lastUsed(loaded.id())));
        // What models that are still loading have not taken yet is free now and no longer before long.
        free -= Math.max(0, coming - (before - free));
        return new Room(memory.total() >> 20, free, idle, used, coming > 0,
                holders.isEmpty() ? "" : "; geladen: " + String.join(", ", holders));
    }

    /** Takes as many models as needed off the card that nobody is using. */
    private void makeRoom(Room room, Model model) throws IOException {
        long free = room.free();
        for (Loaded loaded : room.idle()) {
            if (free >= model.megabytes() - SLACK) return;
            LOG.info(loaded.title() + " macht auf der Grafikkarte Platz für " + model.title());
            // Its users are to know that it did not crash.
            Files.writeString(folder.resolve(loaded.id() + MADE_ROOM), Long.toString(loaded.pid()));
            loaded.process().ifPresent(GraphicsCard::end);
            forget(loaded.id());
            free += loaded.megabytes();
        }
    }

    /**
     * Why there is too little room for a model right now, also when everything went that nobody is using, in the
     * user's language; null when there is enough, when the model is loaded already, or when nobody can say.
     */
    public String shortage(Model model) {
        Loaded loaded = read(model.id());
        if (loaded != null && loaded.process().isPresent()) return null;
        Room room = room();
        Shortage shortage = room == null ? null : room.shortage(model, true);
        return shortage == null ? null : shortage.reason();
    }

    private static String gigabytes(long megabytes) {
        return GraphicsMemory.gigabytes(megabytes << 20);
    }

    /**
     * Tells once when it is worth trying again to have a model on the card ready: at once when there is room for it
     * by now or another program has loaded it meanwhile, otherwise when one of those that lie on it now has gone.
     *
     * @return false when nothing lies on it, so that nothing will be told; what else fills the card is not known here
     */
    boolean whenRoom(Model model, Runnable told) throws IOException, InterruptedException {
        List<CompletableFuture<ProcessHandle>> ends = new ArrayList<>();
        // In turn, so that whoever has just made another model leave has its own on the card by then.
        try (MachineLock turn = turn(TURN)) {
            Loaded meanwhile = read(model.id());
            Room room = room();
            if (meanwhile != null && meanwhile.process().isPresent()
                    || room != null && room.shortage(model, false) == null) {
                ASIDE.execute(told);
                return true;
            }
            for (Loaded loaded : all()) loaded.process().ifPresent(process -> ends.add(process.onExit()));
        }
        if (ends.isEmpty()) return false;
        CompletableFuture.anyOf(ends.toArray(CompletableFuture[]::new)).thenRunAsync(told, ASIDE);
        return true;
    }

    /**
     * Drops what dead processes have left: notes of models whose process is gone, users whose program is gone, and
     * models that run on without a user.
     *
     * @param wanted the model that is about to be used: if it can serve another program, it is kept also when its
     *               last user has gone
     */
    private void tidy(String wanted) throws IOException {
        for (Loaded loaded : all()) {
            Optional<ProcessHandle> process = loaded.process();
            if (process.isEmpty()) {
                forget(loaded.id());
            } else if (users(loaded.id()).isEmpty() && !(loaded.shared() && loaded.id().equals(wanted))) {
                LOG.info(loaded.title() + " hat keinen Benutzer mehr und wird von der Grafikkarte genommen");
                end(process.get());
                forget(loaded.id());
            }
        }
    }

    /** The models the folder names, readable ones only. */
    private List<Loaded> all() {
        List<Loaded> models = new ArrayList<>();
        try (DirectoryStream<Path> notes = Files.newDirectoryStream(folder, "*" + NOTE)) {
            for (Path note : notes) {
                String name = note.getFileName().toString();
                Loaded loaded = read(name.substring(0, name.length() - NOTE.length()));
                if (loaded != null) models.add(loaded);
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException none) {
            // No folder yet, so nothing is loaded.
        }
        return models;
    }

    private Loaded read(String id) {
        try {
            return Loaded.of(id, Files.readString(folder.resolve(id + NOTE), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException none) {
            return null;
        }
    }

    private void write(Loaded loaded) throws IOException {
        Path note = folder.resolve(loaded.id() + NOTE);
        for (int attempt = 1; ; attempt++) {
            try {
                Files.writeString(note, loaded.json(), StandardCharsets.UTF_8);
                return;
            } catch (IOException busy) {
                // Windows refuses a file that was just deleted while somebody, a virus scanner say, still reads it.
                if (attempt == 10) throw busy;
                pause(50);
            }
        }
    }

    /** Forgets a model whose process is gone, with the users of that process. */
    private void forget(String id) throws IOException {
        Files.deleteIfExists(folder.resolve(id + NOTE));
        for (Path file : files(id)) remove(file);
    }

    private static void remove(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException inUseElsewhere) {
            // It names a program that is gone or a process that is; either way it no longer counts.
        }
    }

    private List<Path> files(String id) {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> folder = Files.newDirectoryStream(this.folder.resolve(id + USERS))) {
            for (Path file : folder) files.add(file);
        } catch (IOException | java.nio.file.DirectoryIteratorException none) {
            // Nobody has used it yet.
        }
        return files;
    }

    /** The programs that use a model and are still running; what the others have left is removed. */
    private List<User> users(String id) {
        List<User> users = new ArrayList<>();
        for (Path file : files(id)) {
            Matcher name = USER.matcher(file.getFileName().toString());
            if (!name.matches() || living(Long.parseLong(name.group(1)), Long.parseLong(name.group(2))).isEmpty()) {
                remove(file);
                continue;
            }
            try {
                JsonObject user = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                users.add(new User(user.get("program").getAsString(), user.get("used").getAsLong()));
            } catch (NoSuchFileException leftMeanwhile) {
                // No user any more.
            } catch (IOException | RuntimeException beingWritten) {
                users.add(new User("Prozess " + name.group(1), System.currentTimeMillis()));
            }
        }
        return users;
    }

    private long lastUsed(String id) {
        return users(id).stream().mapToLong(User::used).max().orElse(0);
    }

    private String names(String id) {
        List<String> names = users(id).stream().map(User::program).distinct().sorted().toList();
        return names.isEmpty() ? "niemandem" : names.size() == 1 ? names.get(0)
                : String.join(", ", names.subList(0, names.size() - 1)) + " und " + names.get(names.size() - 1);
    }

    /**
     * Notes this program as a user of the model.
     *
     * @param now false when it only wants to have it ready
     */
    private Path enter(String id, boolean now) throws IOException {
        ProcessHandle self = ProcessHandle.current();
        Path file = folder.resolve(id + USERS).resolve(self.pid() + "-" + startedAt(self) + "-"
                + UUID.randomUUID().toString().substring(0, 8));
        Files.createDirectories(file.getParent());
        Files.writeString(file, user(now ? System.currentTimeMillis() : 0), StandardCharsets.UTF_8);
        return file;
    }

    private String user(long used) {
        JsonObject user = new JsonObject();
        user.addProperty("program", program);
        user.addProperty("used", used);
        return user.toString();
    }

    private static int freePort() throws IOException {
        try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return free.getLocalPort();
        }
    }

    private static long startedAt(ProcessHandle process) {
        return process.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);
    }

    /** The process, if it is still the one that was noted: process ids are given away again. */
    private static Optional<ProcessHandle> living(long pid, long started) {
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).filter(process -> {
            long now = startedAt(process);
            return started == 0 || now == 0 || Math.abs(now - started) <= 2_000;
        });
    }

    /** Ends a process with everything it has started, and waits until its memory is free. */
    private static void end(ProcessHandle process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        ended(process, 10_000);
    }

    private static boolean ended(ProcessHandle process, long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (process.isAlive() && System.nanoTime() < deadline) {
            if (!pause(20)) break;
        }
        return !process.isAlive();
    }

    /** False when somebody told this thread to stop. */
    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** How full the card is, which models lie on it and who uses them, in the user's language. */
    public String describe() {
        StringBuilder text = new StringBuilder();
        GraphicsMemory.Use memory = gauge.get();
        if (memory != null) {
            text.append(GraphicsMemory.gigabytes(memory.used())).append(" von ")
                    .append(GraphicsMemory.gigabytes(memory.total())).append(" belegt");
        }
        for (Loaded loaded : all()) {
            if (loaded.process().isEmpty()) continue;
            text.append(text.isEmpty() ? "" : "; ").append(loaded.title()).append(" (")
                    .append(gigabytes(loaded.megabytes())).append("), benutzt von ").append(names(loaded.id()));
        }
        return text.isEmpty() ? "kein Modell geladen" : text.toString();
    }

    /** This program's share in a loaded model. Closing it ends the model's process when nobody else uses it. */
    public final class Use implements AutoCloseable {
        private final Loaded loaded;
        private final ProcessHandle process;
        private final ProcessGuard.Hold hold;
        private final Path file;
        private final boolean started;
        private boolean used;
        private boolean held;
        private int requests;
        private long noted = System.nanoTime();
        private boolean left;

        private Use(Loaded loaded, ProcessHandle process, ProcessGuard.Hold hold, Path file, boolean started,
                    boolean used) {
            this.loaded = loaded;
            this.process = process;
            this.hold = hold;
            this.file = file;
            this.started = started;
            this.used = used;
        }

        /** The loopback port a shared model answers on. */
        public int port() {
            return loaded.port();
        }

        /** True when this program started the process, false when it found it. */
        public boolean started() {
            return started;
        }

        /** True while the model's process runs. */
        public boolean alive() {
            return process.isAlive();
        }

        /** Tells when the model's process has ended, for whatever reason. */
        void whenEnded(Runnable told) {
            process.onExit().thenRunAsync(told, ASIDE);
        }

        /** Says that the model is loaded: what the card shows as used now includes it. */
        public void loaded() {
            try (MachineLock turn = turn(TURN)) {
                Loaded now = turn == null ? null : read(loaded.id());
                if (now == null || now.pid() != loaded.pid() || now.loadingSince() == 0) return;
                write(new Loaded(now.id(), now.title(), now.megabytes(), now.shared(), now.pid(), now.started(),
                        now.port(), now.guard(), 0, now.freeBefore()));
            } catch (IOException unwritable) {
                // It counts as loading a little longer.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        /** Says that the model is being used right now, so that it does not make room for another one. */
        public synchronized void used() {
            // Often enough to count as in use, and not every time.
            if (needed() || used && System.nanoTime() - noted < inUse.toNanos() / 6) return;
            used = true;
            note();
        }

        /** Says that a request to the model begins or has ended: nobody takes the model away in the middle of one. */
        synchronized void computing(boolean on) {
            boolean before = needed();
            requests += on ? 1 : -1;
            used = true;
            if (needed() != before) note();
        }

        /**
         * Says that the model is needed without a break, used or not, e.g. as long as a microphone is open, or that
         * this is over.
         */
        public synchronized void held(boolean on) {
            boolean before = needed();
            held = on;
            if (needed() != before) note();
        }

        private boolean needed() {
            return held || requests > 0;
        }

        private void note() {
            noted = System.nanoTime();
            try {
                // Only into the file that is there: a model that was taken off the card has no users any more.
                Files.writeString(file, user(needed() ? User.HELD : System.currentTimeMillis()),
                        StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException gone) {
                // The next request finds out.
            }
        }

        /** True when the model was taken off the card in good order, to make room for another one. */
        boolean madeRoom() {
            try {
                return Files.readString(folder.resolve(loaded.id() + MADE_ROOM)).strip()
                        .equals(Long.toString(loaded.pid()));
            } catch (IOException none) {
                return false;
            }
        }

        /** Ends the model's process for everybody, because it no longer answers. The next one who asks starts anew. */
        void discard() {
            boolean interrupted = Thread.interrupted();
            try (MachineLock turn = turn(TURN)) {
                end(process);
                Loaded now = turn == null ? null : read(loaded.id());
                if (now != null && now.pid() == loaded.pid()) forget(loaded.id());
            } catch (IOException unwritable) {
                // The next one who looks tidies up.
            } catch (InterruptedException again) {
                interrupted = true;
            } finally {
                close();
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        @Override
        public synchronized void close() {
            if (left) return;
            left = true;
            // Also a thread that was told to stop leaves in good order.
            boolean interrupted = Thread.interrupted();
            try (MachineLock turn = turn(LAST_TURN)) {
                remove(file);
                Loaded now = turn == null ? null : read(loaded.id());
                if (now != null && now.pid() == loaded.pid() && users(loaded.id()).isEmpty()) {
                    end(process);
                    forget(loaded.id());
                }
            } catch (IOException unwritable) {
                // The guard ends the process, or the next program that looks does.
            } catch (InterruptedException again) {
                interrupted = true;
            } finally {
                remove(file);
                if (hold != null) hold.close();
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
