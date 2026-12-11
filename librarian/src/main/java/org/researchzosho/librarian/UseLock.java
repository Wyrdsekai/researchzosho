package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.files.Layer;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A single person's library in use (stage 4b): what keeps a conversion from running while any other process of the program uses the
 * library, and every process from using it while it is converted.
 *
 * <p>Every process of the program that opens a single person's library takes a SHARED lock, where the library's root is opened
 * ({@link LibraryStore}), and keeps it as long as it uses the library: on one byte for the library and one for the settings folder's own
 * content (the home's parts, converted with the library), of the file {@link #FILE} in the settings folder (never in the library's folder,
 * which a copy, a backup or a move carries). The conversion takes both bytes EXCLUSIVE before it writes its mark and keeps them until it has
 * ended: while any process uses the library it is refused, and a process that opens the library meanwhile finds it refused in a sentence.
 *
 * <p>Whoever holds the lock says who it is: beside the file, in {@link #HOLDERS}, each holder leaves its process id, when it started and
 * what it is (its verb: mcp, chat, serve, a command's), removed when it lets go or ends; a holder that has ended is not counted. A
 * conversion that cannot have the library names what still holds it. The program's own long-lived processes let go of it when a
 * conversion is wanted ({@link StepAside}); a command that gave the yes lets go before it follows the service ({@link #release}).
 *
 * <p>The file is opened once per process and settings folder and never closed while the process lives: on Linux and macOS a close of ANY
 * descriptor of the file lets go every lock the process holds on it, so nothing else in the program opens it (UseLockSourceTest). Nobody
 * reads it: on Windows a lock keeps others from reading its bytes, and the bytes are past the file's end. What it costs a plain library:
 * one open and one lock per process. Under an account service it is not used: there the lease and the library's state in the store keep
 * everyone out. Where the file cannot be held (a settings folder that is not writable, a file another user made), a library opens and reads
 * as before, holding nothing, and no conversion begins there: it says why.
 */
final class UseLock {
    private UseLock() { }

    /** The lock's file in the settings folder. */
    static final String FILE = "library-in-use.lock";
    /** The folder beside it where each holder says who it is. */
    static final String HOLDERS = "library-in-use";
    /** Said to a library's process an account service starts: it is not a single person's, and takes no such lock. */
    static final String HOSTED = "RESEARCHZOSHO_HOSTED_LIBRARY";
    /** The byte of the settings folder's own content. */
    static final long HOME = 0;

    private static final Map<Path, FileChannel> FILES = new ConcurrentHashMap<>();
    /** The locks this process holds, by the file's place and the byte. */
    private static final Map<String, FileLock> HELD = new ConcurrentHashMap<>();
    /** This process's own entry among the holders, while it holds anything. */
    private static volatile Path registered;
    private static volatile boolean hooked;
    /** What this process is, as its holder's entry says: the verb it was started with. */
    private static volatile String verb = "";

    /** One holder of the library: its process, and what it is. */
    record Holder(long pid, String verb) { }

    /** The file cannot be held here: its place, and why. */
    static final class Unusable extends IOException {
        final Path file;
        Unusable(Path file, String why) { super(why); this.file = file; }
    }

    /** Whether this process is a single person's (not a library's process an account service started, nor the service or a node). */
    static boolean applies() { return Config.env(HOSTED) == null && !AccountService.on(); }

    /** What this process is, said by the command line at its start: its verb (letters, digits, dashes). */
    static void who(String v) { verb = v == null ? "" : v.replaceAll("[^A-Za-z0-9_-]", ""); }

    /**
     * The shared lock of an opener of the library at {@code library}: true when it is held (or not used here, or the file cannot be held),
     * false when a conversion holds the library (in another process, or in this one).
     */
    static synchronized boolean shared(Path library) {
        if (!applies() || library == null) return true;
        try {
            Path file = file();
            boolean ok = take(file, HOME, true) && take(file, region(library), true);
            if (!HELD.isEmpty()) register(file);
            return ok;
        } catch (IOException | RuntimeException cannot) { return true; }   // a settings folder that cannot hold the file: the library opens as before; no conversion begins there (exclusive says why)
    }

    /** The conversion's exclusive hold of a library and the settings folder's content; let go (and the process's shared hold taken again) when closed. */
    static final class Exclusive implements AutoCloseable {
        private final Path file; private final Path library;
        private Exclusive(Path file, Path library) { this.file = file; this.library = library; }
        @Override public void close() {
            synchronized (UseLock.class) {
                for (long at : List.of(HOME, region(library))) { FileLock l = HELD.remove(key(file, at)); if (l != null) try { l.release(); } catch (IOException ignored) { } }
                if (HELD.isEmpty()) unregister();
            }
        }
    }

    /**
     * Both bytes of {@code library} taken exclusive, asked again until {@code waitMs} has passed; null when another process still uses the
     * library (or the settings folder's content). This process's own shared hold is let go first. {@link Unusable} when the lock's file
     * cannot be held here: then no conversion may begin, since nothing would keep the others out.
     */
    static Exclusive exclusive(Path library, long waitMs) throws IOException {
        Path file;
        try { file = file(); channel(file); }
        catch (IOException | RuntimeException e) { throw new Unusable(Config.home().toAbsolutePath().normalize().resolve(FILE), e.getCause() != null && e.getCause().getMessage() != null ? e.getCause().getMessage() : String.valueOf(e.getMessage())); }
        long until = System.nanoTime() + waitMs * 1_000_000L;
        while (true) {
            synchronized (UseLock.class) {
                for (long at : List.of(HOME, region(library))) {   // this process's own shared hold is no use of the library's by another
                    FileLock l = HELD.get(key(file, at));
                    if (l != null && l.isShared()) { HELD.remove(key(file, at)); l.release(); }
                }
                List<Long> got = new ArrayList<>();
                boolean all = true;
                for (long at : List.of(HOME, region(library))) {
                    if (take(file, at, false)) got.add(at);
                    else { all = false; break; }
                }
                if (all) { register(file); return new Exclusive(file, library); }
                for (long at : got) { FileLock l = HELD.remove(key(file, at)); if (l != null) l.release(); }
                if (HELD.isEmpty()) unregister();
            }
            if (System.nanoTime() >= until) return null;
            try { Thread.sleep(100); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); return null; }
        }
    }

    /** One byte locked, held from now on; false when another process holds it the other way (or this one holds it exclusive while asking shared). */
    private static boolean take(Path file, long at, boolean shared) throws IOException {
        String k = key(file, at);
        FileLock had = HELD.get(k);
        if (had != null && had.isValid()) return had.isShared() == shared;   // held exclusive here (this process converts it): an opener is refused
        FileChannel ch = channel(file);
        FileLock l;
        try { l = ch.tryLock(Long.MAX_VALUE / 4 + at, 1, shared); }   // past the file's end, where nothing is ever read
        catch (OverlappingFileLockException mine) { return true; }
        if (l == null) return false;
        HELD.put(k, l);
        return true;
    }

    /** The file's one channel in this process, opened once and kept open (a close would let go every lock the process holds on it). */
    private static FileChannel channel(Path file) {
        return FILES.computeIfAbsent(file, f -> {
            try { return FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE); }
            catch (IOException e) { throw new IllegalStateException(e); }
        });
    }

    /** The lock's file in this process's settings folder now, made when it is not there. */
    private static Path file() throws IOException {
        Path f = Config.home().toAbsolutePath().normalize().resolve(FILE);
        if (!FILES.containsKey(f)) Files.createDirectories(f.getParent());   // once per settings folder: the file stays open from then on
        return f;
    }

    private static String key(Path file, long at) { return file + "|" + at; }

    /** The byte of a library: from its real place (the first folder of it that exists, followed, and the rest as named), never 0. */
    static long region(Path library) {
        Path p = Layer.asItLies(library).toAbsolutePath().normalize(), real = p, rest = null;
        while (real != null && !Files.exists(real, LinkOption.NOFOLLOW_LINKS)) { rest = rest == null ? real.getFileName() : real.getFileName().resolve(rest); real = real.getParent(); }
        String place;
        try { place = (real == null ? p : rest == null ? real.toRealPath() : real.toRealPath().resolve(rest.toString())).toString(); }
        catch (IOException e) { place = p.toString(); }
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(place.getBytes(StandardCharsets.UTF_8));
            long v = ((h[0] & 0x7fL) << 24) | ((h[1] & 0xffL) << 16) | ((h[2] & 0xffL) << 8) | (h[3] & 0xffL);
            return v == 0 ? 1 : v;
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    // ---- who holds it ----

    /** This process's entry among the holders, written once while it holds anything; removed when it lets go, and at its end. */
    private static void register(Path file) {
        if (registered != null) return;
        try {
            Path dir = file.resolveSibling(HOLDERS), me = dir.resolve(Long.toString(ProcessHandle.current().pid()));
            Files.createDirectories(dir);
            String started = ProcessHandle.current().info().startInstant().map(i -> Long.toString(i.toEpochMilli())).orElse("0");
            Path tmp = dir.resolve(me.getFileName() + ".t");
            Files.writeString(tmp, ProcessHandle.current().pid() + " " + started + " " + verb + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, me, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            registered = me;
            if (!hooked) { hooked = true; Runtime.getRuntime().addShutdownHook(new Thread(UseLock::unregister, "use-lock-holder")); }
        } catch (IOException | RuntimeException cannot) { /* the lock holds all the same; it is only not named */ }
    }

    private static void unregister() {
        Path me = registered;
        registered = null;
        if (me != null) try { Files.deleteIfExists(me); } catch (IOException ignored) { }
    }

    /** The processes that hold the library now, other than this one, that have not ended (an ended one's entry is not counted). */
    static List<Holder> holders() {
        List<Holder> out = new ArrayList<>();
        Path dir = Config.home().toAbsolutePath().normalize().resolve(HOLDERS);
        if (!Files.isDirectory(dir)) return out;
        long self = ProcessHandle.current().pid();
        try (DirectoryStream<Path> d = Files.newDirectoryStream(dir)) {
            for (Path e : d) {
                String[] w;
                try { w = Files.readString(e, StandardCharsets.UTF_8).strip().split(" ", 3); } catch (IOException gone) { continue; }
                if (w.length < 2) continue;
                long pid, started;
                try { pid = Long.parseLong(w[0]); started = Long.parseLong(w[1]); } catch (NumberFormatException bad) { continue; }
                if (pid == self || !alive(pid, started)) continue;
                out.add(new Holder(pid, w.length > 2 ? w[2] : ""));
            }
        } catch (IOException none) { /* none named */ }
        return out;
    }

    /** Whether the process {@code pid} that started at {@code started} (ms; 0: not known) still runs (a number used again by a new process is not it). */
    private static boolean alive(long pid, long started) {
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).map(h -> started == 0 || h.info().startInstant().map(Instant::toEpochMilli).map(s -> Math.abs(s - started) < 2_000).orElse(true)).orElse(false);
    }

    /**
     * Lets go of every lock this process holds, and its holder's entry (the file stays open, so nothing else lets go of anything later): the
     * command that gave the yes, before it restarts and follows the service; a long-lived process stepping aside for a conversion.
     */
    static synchronized void release() {
        for (FileLock l : HELD.values()) try { l.release(); } catch (IOException ignored) { }
        HELD.clear();
        unregister();
    }

    /** Whether this process holds the library now. */
    static boolean holding() { return !HELD.isEmpty(); }

    /** Lets go of every lock this process holds and closes the files (a test's, between two settings folders of its own). */
    static synchronized void forget() {
        release();
        for (FileChannel ch : FILES.values()) try { ch.close(); } catch (IOException ignored) { }
        FILES.clear();
    }
}
