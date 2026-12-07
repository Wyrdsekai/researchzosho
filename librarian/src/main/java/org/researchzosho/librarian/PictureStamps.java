package org.researchzosho.librarian;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * What a kept picture's removal reads to know that something is working with the picture now (2026-12-06; a run handed the same entry
 * again, between a removal's plan and its act, wrote nothing the removal could see):
 *
 * <ul>
 *   <li>A stamp: the moment the program last kept a picture or handed an entry already kept back to a caller, in a small file of its own
 *   ({@code catalog/picture-stamps/<entry id>}, the moment in milliseconds). Not the entry's modification time: the index catches up on
 *   the shelves by their files' times, and an archive keeps them, so touching an entry would index it again and carry the touch along.
 *   A removal reads it; the removal deletes it with the picture.</li>
 *   <li>A hold: for a run with no record of its own on the shelves (no trace: a run that is no job), the entries it kept or was handed, in
 *   {@code catalog/picture-holds/<holder>.txt} with the process that holds them, deleted when the run ends. A hold of a process that is
 *   gone holds nothing. A run that is a job names its pictures in its own trace, which a removal reads while the job is still going.</li>
 * </ul>
 */
final class PictureStamps {
    private PictureStamps() { }

    /** The clock the stamps are written and read by; a test sets its own. */
    static volatile LongSupplier CLOCK = System::currentTimeMillis;

    static Path stampsDir(LibraryStore store) { return store.root().resolve("catalog").resolve("picture-stamps"); }
    static Path holdsDir(LibraryStore store) { return store.root().resolve("catalog").resolve("picture-holds"); }

    /** Stamps this moment on a kept picture's entry: it was kept or handed out now. Never stops the keeping it stamps. */
    static void stamp(LibraryStore store, String entryId) {
        if (store == null || entryId == null || !LibraryStore.safeName(entryId)) return;
        try {
            Path f = stampsDir(store).resolve(entryId);
            Files.createDirectories(f.getParent());
            AtomicWrite.bytes(f, Long.toString(CLOCK.getAsLong()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException ignored) { /* a stamp is a guard for a removal, never a reason a keep fails */ }
    }

    /** The moment an entry was last stamped, in milliseconds; 0 when it never was. Throws when the stamp is there and cannot be read. */
    static long stampOf(LibraryStore store, String entryId) throws IOException {
        if (!LibraryStore.safeName(entryId)) return 0;
        Path f = stampsDir(store).resolve(entryId);
        try {
            if (!Files.isRegularFile(f) || Files.size(f) > 64) return 0;
            return Long.parseLong(Files.readString(f, StandardCharsets.UTF_8).strip());
        } catch (NoSuchFileException gone) { return 0; }
        catch (NumberFormatException e) { return 0; }
    }

    /** The stamp of an entry removed. */
    static void forget(LibraryStore store, String entryId) {
        if (!LibraryStore.safeName(entryId)) return;
        try { Files.deleteIfExists(stampsDir(store).resolve(entryId)); } catch (IOException ignored) { }
    }

    private static final AtomicLong HOLDERS = new AtomicLong();

    /** A run's hold on the pictures it keeps or is handed, while it runs; {@link #release} when it ends. */
    static final class Hold {
        final Path file;
        private boolean opened;
        Hold(Path file) { this.file = file; }

        /** Adds an entry to the hold; a hold that cannot be written is said nowhere: the stamp still guards the minute after it. */
        synchronized void hold(String entryId) {
            if (entryId == null || entryId.isBlank()) return;
            try {
                if (!opened) {
                    Files.createDirectories(file.getParent());
                    ProcessHandle me = ProcessHandle.current();
                    Files.writeString(file, "pid " + me.pid() + " " + me.info().startInstant().map(Instant::toEpochMilli).orElse(0L) + " " + Lease.hostName().replaceAll("\\s+", "_") + "\n", StandardCharsets.UTF_8);
                    opened = true;
                }
                Files.writeString(file, entryId.strip() + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            } catch (IOException ignored) { }
        }

        /** The run ended: it holds nothing any more. */
        synchronized void release() { try { Files.deleteIfExists(file); } catch (IOException ignored) { } opened = false; }
    }

    /** A new hold for a run of this library, named by this process and a count. */
    static Hold hold(LibraryStore store) {
        return new Hold(holdsDir(store).resolve("run-" + ProcessHandle.current().pid() + "-" + CLOCK.getAsLong() + "-" + HOLDERS.incrementAndGet() + ".txt"));
    }

    /**
     * A hold file's own words: the process that holds it, when it began, the machine it runs on, and whether it holds anything now: on
     * this machine while that process is the one running (a hold without a real start time holds nothing: a process number alone is
     * soon another process's); on another machine while the hold is younger than a day, since its process cannot be asked from here.
     */
    record Holder(Path file, long pid, long started, String host, boolean here, boolean alive, List<String> entries) { }

    /** How long a hold written on another machine counts. */
    static final long ELSEWHERE_MS = 24L * 60 * 60 * 1000;

    /** A hold file read: its process and the entries it holds. */
    static Holder read(Path f) throws IOException {
        List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
        long pid = -1, started = 0;
        String host = Lease.hostName().replaceAll("\\s+", "_");
        if (!lines.isEmpty() && lines.get(0).startsWith("pid ")) {
            String[] w = lines.get(0).split(" ");
            try { pid = Long.parseLong(w[1]); started = w.length > 2 ? Long.parseLong(w[2]) : 0; } catch (NumberFormatException ignored) { }
            if (w.length > 3 && !w[3].isBlank()) host = w[3];
        }
        boolean here = host.equals(Lease.hostName().replaceAll("\\s+", "_"));
        long p = pid, s = started;
        boolean alive;
        if (!here) alive = System.currentTimeMillis() - Files.getLastModifiedTime(f).toMillis() < ELSEWHERE_MS;   // the file's time is the wall clock's
        else {
            Optional<ProcessHandle> h = p < 0 || s <= 0 ? Optional.empty() : ProcessHandle.of(p);
            alive = h.isPresent() && h.get().isAlive() && h.get().info().startInstant().map(Instant::toEpochMilli).orElse(-1L) == s;
        }
        return new Holder(f, pid, started, host, here, alive, lines.size() > 1 ? new ArrayList<>(lines.subList(1, lines.size())) : List.of());
    }
}
