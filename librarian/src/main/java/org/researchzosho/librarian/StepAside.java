package org.researchzosho.librarian;

import org.researchzosho.files.Conversion;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;

/**
 * The program's own long-lived processes stepping aside for a conversion of a single person's library (stage 4b): the stdio MCP server an
 * agent host keeps open, a chat in a terminal. Each looks for a conversion that is wanted (the settings folder owes one, or a root of the
 * library holds the mark) at each request and every few seconds. When one is wanted it lets its requests under way end, answers every new
 * one with the door's sentence and how far the conversion has come, forgets the library's roots and lets its use lock go; once nothing is
 * wanted any more (the conversion has finished, or the wish was taken back) it opens the library again by itself at its next request.
 * Nothing is asked of the person for these. A single person's service converts at its own start and does not step aside.
 */
public final class StepAside {
    private StepAside() { }

    /** How often a long-lived process looks, when no request comes. */
    static final long LOOK_MS = 2_000;

    private static volatile boolean active;
    private static volatile boolean aside;
    private static volatile Path library;
    private static final AtomicLong BACK = new AtomicLong();
    private static final ReentrantReadWriteLock GATE = new ReentrantReadWriteLock(true);
    private static final List<Runnable> ON_ASIDE = new CopyOnWriteArrayList<>();
    private static Thread watcher;

    /**
     * This process lives past one command and holds the single person's library at {@code libraryFolder}: from now on it steps aside when a
     * conversion of it is wanted. {@code onAside}: what of its own it stops writing into the library then (a terminal's history); may be null.
     */
    public static synchronized void longLived(Path libraryFolder, Runnable onAside) {
        if (!UseLock.applies() || libraryFolder == null) return;
        library = Layer.asItLies(libraryFolder).toAbsolutePath().normalize();
        if (onAside != null) ON_ASIDE.add(onAside);
        if (active) return;
        active = true;
        watcher = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try { Thread.sleep(LOOK_MS); } catch (InterruptedException e) { return; }
                try { look(); } catch (RuntimeException e) { /* looked at again in a moment */ }
            }
        }, "step-aside");
        watcher.setDaemon(true);
        watcher.start();
    }

    /** Whether this process steps aside for a conversion (a long-lived process of a single person's). */
    public static boolean active() { return active; }

    /** The sentence a request is answered with now, while the library is being converted; null when the library may be used. */
    public static String door() {
        if (!active) return null;
        look();
        return aside ? said() : null;
    }

    /**
     * A request: carried out while the library may be used (a conversion that becomes wanted meanwhile waits for it to end), else answered
     * at the door ({@code atDoor} gets the sentence).
     */
    public static <T> T during(Callable<T> call, Function<String, T> atDoor) throws Exception {
        if (!active) return call.call();
        look();
        if (aside) return atDoor.apply(said());
        GATE.readLock().lock();
        try {
            if (aside) return atDoor.apply(said());
            return call.call();
        } finally { GATE.readLock().unlock(); }
    }

    /** One request held in: {@link #door} is the sentence when it is answered at the door instead; closing it lets a conversion that waits for it go on. */
    public static final class Held implements AutoCloseable {
        private final String door; private final boolean locked;
        private Held(String door, boolean locked) { this.door = door; this.locked = locked; }
        public String door() { return door; }
        @Override public void close() { if (locked) GATE.readLock().unlock(); }
    }

    /** A request entered (the same as {@link #during}, for a front that answers in its own way): carry it out when its door is null. */
    public static Held enter() {
        if (!active) return new Held(null, false);
        look();
        if (aside) return new Held(said(), false);
        GATE.readLock().lock();
        if (aside) { GATE.readLock().unlock(); return new Held(said(), false); }
        return new Held(null, true);
    }

    /** How many times this process has come back to its library after a conversion: a change means what it kept of the library's paths is old. */
    public static long cameBack() { return BACK.get(); }

    /** Looks whether a conversion is wanted, and steps aside or comes back. */
    static synchronized void look() {
        if (!active) return;
        boolean wanted = ConvertingDoor.owed(library) != null;
        if (wanted && !aside) stepAside();
        else if (!wanted && aside) { aside = false; BACK.incrementAndGet(); }
    }

    /** New requests answered at the door from here; those under way end first; then the library's roots forgotten and the use lock let go. */
    private static void stepAside() {
        aside = true;
        for (Runnable r : ON_ASIDE) { try { r.run(); } catch (RuntimeException ignored) { } }
        GATE.writeLock().lock();
        try {
            UseLock.release();
            Layer.forgetRoot(library);
            for (PersonEncryption.Part p : PersonEncryption.parts()) Layer.forgetRoot(p.at());
            Keys.noHome();
            PersonEncryption.forget();
        } finally { GATE.writeLock().unlock(); }
    }

    /** What the door says now: how far the conversion has come, and why it stopped when it did. */
    static String said() {
        Conversion.Way way = ConvertingDoor.owed(library);
        PersonEncryption.Progress p = PersonEncryption.progress();
        long fd = p == null ? 0 : p.filesDone(), f = p == null ? 0 : p.files();
        String s = EncryptionWords.door(way == null ? Conversion.Way.ENCRYPT : way, fd, f);
        if (p != null && p.stopped() != null && !p.stopped().isEmpty()) s = s + " " + p.stopped();
        return s;
    }

    /** Forgets that this process is long-lived (a test's, between two of its own). */
    static synchronized void forget() {
        if (watcher != null) watcher.interrupt();
        watcher = null; active = false; aside = false; library = null; ON_ASIDE.clear();
    }
}
