package org.researchzosho.librarian;

import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.store.LockObtainFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The search index's files written again without a removed picture's words, after the removal has answered (2026-12-06). On the
 * owner's index a picture in its large segment took 75 seconds to write out, the segment's vectors built again, and a call that long
 * is no call: an assistant gives up, a person sees nothing, every writer waits without a word. So a removal deletes the row and commits
 * at once, so that no search finds it, and owes the rewrite: a record under {@code catalog/index-rewrites/}, one file an entry, which
 * only removals and this class write (no reader, no patron, no run), written before anything of the entry is deleted. A segment small
 * enough is written again inside the call ({@link LibrarianIndex#deleteNow}).
 *
 * <p>A record says, a line each: that the entry's words are owed ({@code words owed}); that its row is to be written again from its file
 * first ({@code reindex yes}, a collection's entry); and, while a removal's own work is not finished, the removal ({@code act}, with the
 * marker of the program doing it, and its picture's {@code file}). While a removal is named, its entry is what an unfinished replacement
 * is: not listed among the kept pictures, not handed out, not indexed by a refresh or a rebuild. A removal whose program is gone before it
 * ended is finished by the service's next start, as a replacement (2026-12-07, the sixth review).
 *
 * <p>The rewrites run one at a time a library, in the background of the process that removed, after its answer: each round takes every
 * entry owed, so a removal made while one runs is the next round's. A round starts only when no removal's own act runs: it takes the
 * removals' lock to open the index's writer, and not while another program's removal acts. While it runs, the other writers of this
 * process write through its writer and commit at once (a removal's row, a kept picture, a page), so none of them waits; another
 * program's writers wait for it as for any writer, and another program's removal waits its five seconds for the index, does nothing and
 * says why. Each entry whose words are out gets a change line. A round that fails leaves its records, and the crews' log says why in a
 * line; the service's start, and the next removal, try again.
 *
 * <p>Another program's markers count only while that program keeps them fresh: each is written again every {@link #BEAT_MS} while it
 * lives, and one older than {@link #FRESH_MS} is gone whatever machine it names; on this machine its process must live too. Every wait
 * here has a bound.
 */
final class IndexRewrites {
    private IndexRewrites() { }

    private static final Logger LOG = LoggerFactory.getLogger(IndexRewrites.class);

    /** Where the rewrites owed are recorded: written by removals and by this class alone. */
    static Path dir(LibraryStore store) { return store.root().resolve("catalog").resolve("index-rewrites"); }

    static final String OWED = ".owed", RUNNING = "running", WAITING = "waiting-";

    /** How often a live marker is written again, and how old one may be and still count. */
    static final long BEAT_MS = 5_000, FRESH_MS = 30_000;

    /** For a test: run in the rewrite's thread once its writer is the index's, before the segments are written again. */
    static volatile Runnable duringRewrite;

    /** For a test: run in the rewrite's thread each time a round does not begin because another program's removal acts. */
    static volatile Runnable whileOthersAct;

    /** How long a round waits before it looks again when the removals' lock or the index cannot be had (a product wait, never a test's). */
    static volatile long RETRY_MS = 2_000;

    /** The most a round waits to begin (the removals' lock, the index, another program's removal); then it ends, its records kept. */
    static volatile long ROUND_WAIT_MS = 10 * 60 * 1000L;

    /** How many rounds one worker gives an entry: a record that cannot be settled ends the worker, never keeps it going. */
    static final int ROUNDS_AN_ENTRY = 2;

    // ---- the records ----

    /** One record: the entry, when it was asked, and what is owed for it; {@code act} is the acting removal's marker's name ("-": none written). */
    record Rec(String id, String asked, boolean words, boolean reindex, String act, String file) {
        boolean empty() { return !words && act == null; }
    }

    static String name(String id) { return Images.sha256(id.getBytes(StandardCharsets.UTF_8)).substring(0, 16) + OWED; }

    private static final Object RECORDS = new Object();

    /** An entry's record as it is now, or null when there is none (or it cannot be read: said in the log). */
    static Rec read(LibraryStore store, String id) { return read(dir(store).resolve(name(id))); }

    private static Rec read(Path f) {
        if (!Files.isRegularFile(f)) return null;
        try {
            String id = "", asked = "", act = null, file = "";
            boolean words = false, reindex = false;
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.startsWith("id ")) id = line.substring(3).strip();
                else if (line.startsWith("asked ")) asked = line.substring(6).strip();
                else if (line.equals("words owed")) words = true;
                else if (line.equals("reindex yes")) reindex = true;
                else if (line.startsWith("act ")) act = line.substring(4).strip();
                else if (line.startsWith("file ")) file = line.substring(5).strip();
            }
            return id.isEmpty() || !f.getFileName().toString().equals(name(id)) ? null : new Rec(id, asked, words, reindex, act, file);
        } catch (NoSuchFileException gone) { return null; }
        catch (IOException e) { LOG.warn("a record of an index rewrite could not be read: {} ({})", f.getFileName(), e.getMessage()); return null; }
    }

    private static void write(LibraryStore store, Rec r) throws IOException {
        Path f = dir(store).resolve(name(r.id()));
        if (r.empty()) { Files.deleteIfExists(f); return; }
        Files.createDirectories(f.getParent());
        AtomicWrite.bytes(f, ("id " + r.id() + "\nasked " + r.asked() + "\n" + (r.words() ? "words owed\n" : "") + (r.reindex() ? "reindex yes\n" : "")
                + (r.act() == null ? "" : "act " + r.act() + "\n" + (r.file().isEmpty() ? "" : "file " + r.file() + "\n"))).getBytes(StandardCharsets.UTF_8));
    }

    /** What is owed for an entry, changed under one lock of this process so that a removal and a rewrite never write one record over another. */
    private interface Change { Rec on(Rec r); }

    private static void change(LibraryStore store, String id, Change c) throws IOException {
        synchronized (RECORDS) {
            Rec r = read(store, id);
            if (r == null) r = new Rec(id, Instant.now().toString(), false, false, null, "");
            write(store, c.on(r));
        }
    }

    /**
     * A record of the rewrite owed for an entry's words, written before anything of the entry is deleted; the same entry owed twice is
     * one record. {@code reindex}: the entry's row is written again from its file first (a collection's entry, written again without a
     * removed picture's line), and a record that says so keeps saying so until it is done.
     */
    static void owe(LibraryStore store, String id, boolean reindex) throws IOException {
        change(store, id, r -> new Rec(id, r.asked(), true, r.reindex() || reindex, r.act(), r.file()));
    }

    /**
     * A kept picture's removal begins: its words owed and the removal named, with the marker of the program doing it and its picture's
     * file, in one write before its row goes. Until {@link #actEnded} the entry is an unfinished replacement's.
     */
    static void removalBegins(LibraryStore store, String id, Path marker, String file) throws IOException {
        String mine = marker == null ? "-" : marker.getFileName().toString();
        change(store, id, r -> {
            // a removal named before this one whose program is gone is taken over: its marker is set aside as taken, so that if that removal
            // was only held and wakes, it says that the library finished it meanwhile (2026-12-07); a removal that lives is not touched
            if (r.act() != null && !r.act().equals("-") && !r.act().equals(mine)) {
                Path other = dir(store).resolve(r.act());
                if (!alive(other)) { try { Files.move(other, other.resolveSibling(TAKEN + other.getFileName())); } catch (IOException ignored) { } }
            }
            return new Rec(id, r.asked(), true, r.reindex(), mine, file == null ? "" : file);
        });
    }

    /** What a removal's marker is renamed to when another takes its removal over as stopped. */
    static final String TAKEN = "taken-";

    /** Whether this removal was taken for stopped and taken over by another (which finished it as a replacement) while it was held. */
    static boolean taken(Path marker) { return marker != null && Files.exists(marker.resolveSibling(TAKEN + marker.getFileName())); }

    /** The removal's own work ended (whatever its outcome, which it said): it is named no more; what it owes the index stays. */
    static void actEnded(LibraryStore store, String id) {
        try { change(store, id, r -> new Rec(id, r.asked(), r.words(), r.reindex(), null, "")); }
        catch (IOException e) { LOG.warn("the record of the removal of {} could not be written: {}", id, e.getMessage()); }
    }

    /** The same, only while the record names this removal, by its marker: one finished meanwhile by another is not touched. */
    static void actEnded(LibraryStore store, String id, Path marker) {
        try { change(store, id, r -> named(r, marker) ? new Rec(id, r.asked(), r.words(), r.reindex(), null, "") : r); }
        catch (IOException e) { LOG.warn("the record of the removal of {} could not be written: {}", id, e.getMessage()); }
    }

    private static boolean named(Rec r, Path marker) { return r.act() != null && r.act().equals(marker == null ? "-" : marker.getFileName().toString()); }

    /** Whether a removal of the entry was begun and is not finished, its program gone: the record names it and its marker is not alive. */
    static boolean cut(LibraryStore store, String id) {
        Rec r = read(store, id);
        return r != null && r.act() != null && (r.act().equals("-") || !alive(dir(store).resolve(r.act())));
    }

    /** What a removal begun and not finished is said with: a picture that is not removed, and is not handed out or kept meanwhile. */
    static final String BEGUN_SAID = "a removal of this picture was begun and is not finished; remove it again, or the library's next start finishes it";

    /** The removals begun and not finished whose program is gone, as status says them in a line; "" for none. */
    static String unfinishedSaid(LibraryStore store) {
        List<String> ids = cutIds(store);
        if (ids.isEmpty()) return "";
        return (ids.size() == 1 ? "A removal of the kept picture " + ids.get(0) + " was begun and is not finished" : ids.size() + " removals of kept pictures were begun and are not finished ("
                + String.join(", ", ids.subList(0, Math.min(3, ids.size()))) + (ids.size() > 3 ? ", …" : "") + ")")
                + ": the next command that writes to the library, the library's service when it starts, or remove of " + (ids.size() == 1 ? "it" : "each") + " again finishes "
                + (ids.size() == 1 ? "it" : "each") + ", as a replacement by an \"Image removed\" picture.";
    }

    /**
     * The removals begun and not finished whose program is gone, finished now in this thread, at the start of a program that may write the
     * library (a command that writes, 2026-12-07): each as a replacement, a sentence each for the person.
     */
    static List<String> finishCutsNow(LibraryStore store) {
        List<String> said = new ArrayList<>();
        for (String id : cutIds(store)) said.add(finishCut(store, id));
        return said;
    }

    /** The removal did nothing after all: what it wrote of the record is taken back; what was owed before it stays. */
    static void forget(LibraryStore store, String id, Rec before) throws IOException {
        synchronized (RECORDS) {
            if (before == null) Files.deleteIfExists(dir(store).resolve(name(id)));
            else write(store, before);
        }
    }

    /** Whether the entry's words are owed. */
    static boolean owed(LibraryStore store, String id) { Rec r = read(store, id); return r != null && r.words(); }

    /** Whether the entry's record asks for its row to be written again from its file. */
    static boolean reindexOwed(LibraryStore store, String id) { Rec r = read(store, id); return r != null && r.reindex(); }

    /** Whether a removal of the entry is named and not ended. */
    static boolean actPending(LibraryStore store, String id) {
        if (id == null || id.isEmpty() || !Files.isDirectory(dir(store))) return false;
        Rec r = read(store, id);
        return r != null && r.act() != null;
    }

    /** Whether a removal not ended names this file of the images' folder. */
    static boolean pendingFile(LibraryStore store, String file) {
        if (file == null || file.isEmpty()) return false;
        for (Rec r : all(store)) if (r.act() != null && file.equals(r.file())) return true;
        return false;
    }

    /** The entry's words are out of the files: no longer owed; the record goes when nothing else is in it. */
    static void settled(LibraryStore store, String id) throws IOException {
        change(store, id, r -> new Rec(id, r.asked(), false, false, r.act(), r.file()));
    }

    /** Every record, oldest asked first. */
    private static List<Rec> all(LibraryStore store) {
        Map<String, Rec> byAsked = new TreeMap<>();
        Path d = dir(store);
        if (!Files.isDirectory(d)) return List.of();
        try (var s = Files.list(d)) {
            for (Path f : s.filter(p -> p.getFileName().toString().endsWith(OWED)).toList()) {
                Rec r = read(f);
                if (r != null) byAsked.put(r.asked() + "\t" + r.id(), r);
            }
        } catch (IOException e) { return List.of(); }
        return new ArrayList<>(byAsked.values());
    }

    /** The entries whose words are owed, the oldest asked first. */
    static List<String> owedIds(LibraryStore store) { List<String> out = new ArrayList<>(); for (Rec r : all(store)) if (r.words()) out.add(r.id()); return out; }

    /** The removals named whose program is gone: its marker missing, or not fresh, or its process not alive. */
    static List<String> cutIds(LibraryStore store) {
        List<String> out = new ArrayList<>();
        for (Rec r : all(store)) if (r.act() != null && (r.act().equals("-") || !alive(dir(store).resolve(r.act())))) out.add(r.id());
        return out;
    }

    /**
     * An entry's row written again from its file, now, outside the removals' lock (a collection's entry), and its old words written out of
     * the index's files when the segments that hold them are small: whether nothing is owed for it after. When the row is written and
     * the files are not, the record stays for the rewrite alone; when the row could not be written, the record stays as it is.
     */
    static boolean reindexNow(LibraryStore store, String id) {
        try {
            Path raw = LibraryStore.safeName(id) ? LibraryStore.under(store.rawDir(), id) : null;
            LibrarianIndex index = new LibrarianIndex(store);
            if (raw != null && Files.isRegularFile(raw)) {
                String[] parts = RawCapture.read(raw);
                index.upsertRaw(id, parts[1], parts[0], parts[2], RawCapture.field(raw, "collection"), Removal.INDEX_WAIT_MS);
            }
            if (index.rewriteIfSmall(List.of(id), Removal.INDEX_WAIT_MS)) { settled(store, id); return true; }
            change(store, id, r -> new Rec(id, r.asked(), true, false, r.act(), r.file()));   // the row is right now: only the rewrite of the files is owed
            return false;
        } catch (IOException e) { return false; }
    }

    // ---- the worker ----

    /** One library's rewrites in this process: the writer while a round runs, the thread that runs them. */
    private static final class Library {
        final ReentrantReadWriteLock use = new ReentrantReadWriteLock();
        volatile IndexWriter writer;
        Thread worker;
        boolean again, finishCuts;
        String failed = "";
    }

    private static final Map<String, Library> LIBS = new ConcurrentHashMap<>();

    private static String key(Path luceneDir) { return luceneDir.toAbsolutePath().normalize().toString(); }

    private static Library of(LibraryStore store) { return LIBS.computeIfAbsent(key(store.luceneDir()), k -> new Library()); }

    /**
     * {@code work} on the writer of the rewrite running in this process for the index at {@code luceneDir}, committed at once; false when
     * none runs, and the caller opens a writer of its own.
     */
    static boolean onTheRewritesWriter(Path luceneDir, LibrarianIndex.Writing work) throws IOException {
        Library l = LIBS.get(key(luceneDir));
        if (l == null) return false;
        l.use.readLock().lock();
        try {
            IndexWriter w = l.writer;
            if (w == null) return false;
            work.on(w);
            w.commit();
            return true;
        } finally { l.use.readLock().unlock(); }
    }

    /** Whether a rewrite of the library runs in this process now. */
    static boolean runningHere(LibraryStore store) { Library l = LIBS.get(key(store.luceneDir())); return l != null && l.writer != null; }

    /** The rewrites owed, begun in the background if none runs here: after a removal, and at the service's start. */
    static void kick(LibraryStore store) { start(store, false); }

    /** The service's start: the removals an earlier process left unfinished, finished, and what it left owed. */
    static void resume(LibraryStore store) { start(store, true); }

    private static void start(LibraryStore store, boolean cuts) {
        if (owedIds(store).isEmpty() && (!cuts || cutIds(store).isEmpty())) return;
        Library l = of(store);
        synchronized (l) {
            l.finishCuts |= cuts;
            if (l.worker != null && l.worker.isAlive()) { l.again = true; return; }
            l.again = false; l.failed = "";
            Thread t = new Thread(() -> work(store, l), "index-rewrites");
            t.setDaemon(true);
            l.worker = t;
            t.start();
        }
    }

    /**
     * Waits until this process runs no rewrite of the library, at most {@code maxMs} (the command line waits ten minutes). "" when none is
     * owed then; else why the last round failed, or that the rewrite is still owed.
     */
    static String awaitIdle(LibraryStore store, long maxMs) throws InterruptedException {
        Library l = LIBS.get(key(store.luceneDir()));
        if (l != null) {
            Thread t;
            synchronized (l) { t = l.worker; }
            if (t != null) {
                t.join(Math.max(1, maxMs));
                if (t.isAlive()) {
                    long n = maxMs >= 60_000 ? maxMs / 60_000 : Math.max(1, maxMs / 1000);
                    return "it is still being written after " + n + (maxMs >= 60_000 ? (n == 1 ? " minute" : " minutes") : (n == 1 ? " second" : " seconds"));
                }
            }
        }
        if (owedIds(store).isEmpty()) return "";
        String why = l == null ? "" : l.failed;
        return why.isEmpty() ? "it is still owed" : why;
    }

    private static void work(LibraryStore store, Library l) {
        Map<String, Integer> rounds = new HashMap<>();
        while (true) {
            boolean cuts;
            synchronized (l) { cuts = l.finishCuts; l.finishCuts = false; }
            if (cuts) for (String id : cutIds(store)) finishCut(store, id);
            List<String> owed = owedIds(store), ids = new ArrayList<>();
            for (String id : owed) if (rounds.getOrDefault(id, 0) < ROUNDS_AN_ENTRY) ids.add(id);
            if (ids.isEmpty()) {
                if (!owed.isEmpty()) {   // written out and still recorded as owed: the record cannot be settled; said once, and this worker ends
                    failedWith(store, l, owed, "their records could not be settled");
                    return;
                }
                synchronized (l) { if (!l.again && !l.finishCuts) { l.worker = null; return; } l.again = false; }
                continue;
            }
            for (String id : ids) rounds.merge(id, 1, Integer::sum);
            String failed;
            try { failed = round(store, l, ids); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); synchronized (l) { l.worker = null; } return; }
            if (failed != null) { failedWith(store, l, ids, failed); return; }
        }
    }

    private static void failedWith(LibraryStore store, Library l, List<String> ids, String failed) {
        LOG.warn("the search index's files could not be written again for {} removed entr{}: {}", ids.size(), ids.size() == 1 ? "y" : "ies", failed);
        Crews.log(store, "index rewrite", "the words of " + String.join(", ", ids) + " could not be written out of the search index's files (" + failed
                + "); the records stay in catalog/index-rewrites, and the service's next start or the next removal tries again", 0);
        synchronized (l) { l.failed = failed; l.worker = null; }
    }

    /**
     * A removal whose program is gone before its own work ended (its row out of the index, its entry and file as they were): finished
     * here as a replacement, the safe one of the two, with its change line, and the crews' log says so.
     */
    private static String finishCut(LibraryStore store, String id) {
        try {
            Removal.Plan plan = Removal.plan(store, id, Removal.What.all);
            if (plan.picture() == null) { actEnded(store, id); return "The removal of " + id + ", begun earlier, had nothing left to do."; }
            Removal.Done d = Removal.finishCut(store, plan);
            String how = d.finished() ? "replaced by an \"Image removed\" picture" : "not done (" + Removal.summary(plan, d) + ")";
            Crews.log(store, "remove", "the removal of " + id + " stopped after its row left the search index, and its program ended; finished now: " + how, 0);
            return "The removal of the kept picture " + id + ", begun earlier and not finished, was finished now: " + how + ".";
        } catch (Removal.NotRemovable | Removal.NoEntry done) { actEnded(store, id); return "The removal of " + id + ", begun earlier, had nothing left to do."; }   // removed already, or gone
        catch (IOException e) {
            Crews.log(store, "remove", "the removal of " + id + " stopped part-way and could not be finished now: " + e.getMessage(), 0);
            return "The removal of the kept picture " + id + ", begun earlier and not finished, could not be finished now: " + e.getMessage();
        }
    }

    /** One round over the entries owed: null when their words are out of the files, else why not. Begins within {@link #ROUND_WAIT_MS}. */
    private static String round(LibraryStore store, Library l, List<String> ids) throws InterruptedException {
        LibrarianIndex.Rewrite rw = null;
        long t0 = System.currentTimeMillis(), deadline = t0 + ROUND_WAIT_MS;
        while (rw == null) {
            if (System.currentTimeMillis() > deadline) return "the index could not be had in " + (ROUND_WAIT_MS >= 60_000 ? ROUND_WAIT_MS / 60_000 + " minutes" : ROUND_WAIT_MS + " ms") + "; another program was writing it, or acting on it";
            if (othersWaiting(store)) {   // another program's removal acts: it goes first
                Runnable hook = whileOthersAct;
                if (hook != null) hook.run();
                Thread.sleep(RETRY_MS);
                continue;
            }
            Removal.Held held;
            try { held = Removal.take(store, Removal.LOCK_WAIT_MS, Removal.A_REWRITE); }
            catch (IOException e) { return "the removals' lock could not be taken (" + Removal.reason(e) + ")"; }
            if (held == null) continue;   // a removal's act runs: it goes first
            try (held) {
                if (!runningElsewhere(store) && !othersWaiting(store)) {
                    try {
                        rw = LibrarianIndex.Rewrite.open(store.luceneDir(), LibrarianIndex.analyzer(), ids, Removal.INDEX_WAIT_MS);
                        markRunning(store);
                        l.use.writeLock().lock();
                        try { l.writer = rw.writer; } finally { l.use.writeLock().unlock(); }
                    } catch (LockObtainFailedException busy) { /* another program writes the index: looked at again */ }
                    catch (IOException e) { return Removal.reason(e); }
                }
            }
            if (rw == null) Thread.sleep(RETRY_MS);
        }
        String failed = null;
        try {
            // the rows asked again first, from their files, through this rewrite's writer (published: the index's own upsert goes through it)
            for (String id : ids) {
                if (!reindexOwed(store, id)) continue;
                Path raw = LibraryStore.safeName(id) ? LibraryStore.under(store.rawDir(), id) : null;
                if (raw == null || !Files.isRegularFile(raw)) continue;
                String[] parts = RawCapture.read(raw);
                new LibrarianIndex(store).upsertRaw(id, parts[1], parts[0], parts[2], RawCapture.field(raw, "collection"), Removal.INDEX_WAIT_MS);
            }
            Runnable hook = duringRewrite;
            if (hook != null) hook.run();
            rw.run();
        } catch (IOException e) { failed = Removal.reason(e) + (e.getCause() instanceof IOException c ? " (" + Removal.reason(c) + ")" : ""); }
        catch (RuntimeException e) { failed = e.getMessage() == null ? "the system refused it" : e.getMessage(); }
        finally {
            l.use.writeLock().lock();
            try { l.writer = null; } finally { l.use.writeLock().unlock(); }
            try { rw.close(); } catch (IOException | RuntimeException e) { if (failed == null) failed = e.getMessage() == null ? "the system refused it" : e.getMessage(); }
            unmarkRunning(store);
        }
        if (failed != null) return failed;
        long ms = System.currentTimeMillis() - t0;
        for (String id : ids) {
            try { settled(store, id); } catch (IOException e) { return "its record could not be removed (" + Removal.reason(e) + ")"; }
            Changes.append(store, "index", id, "words removed", "its words are out of the search index's files");
        }
        Crews.log(store, "index rewrite", "the words of " + String.join(", ", ids) + " written out of the search index's files", ms);
        return null;
    }

    // ---- other programs ----

    /** This process, as a marker names it: its number, its start, its machine. */
    private static String me() {
        ProcessHandle p = ProcessHandle.current();
        return p.pid() + " " + p.info().startInstant().map(Instant::toEpochMilli).orElse(0L) + " " + Lease.hostName().replaceAll("\\s+", "_");
    }

    /** For a test: run at each marker's beat, before it is written again (a test throws from it). */
    static volatile Consumer<Path> beatHook;

    /** The markers this process keeps fresh, written again every {@link #BEAT_MS} by one thread of its own. */
    private static final Set<Path> BEATING = ConcurrentHashMap.newKeySet();
    private static volatile ScheduledExecutorService beat;

    private static void writeMarker(Path m) throws IOException {
        Files.createDirectories(m.getParent());
        AtomicWrite.bytes(m, (me() + " " + System.currentTimeMillis() + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void keepFresh(Path m) {
        BEATING.add(m);
        if (beat == null) {
            synchronized (BEATING) {
                if (beat == null) {
                    ScheduledExecutorService s = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "index-rewrites-markers"); t.setDaemon(true); return t; });
                    // a beat that meets anything thrown goes on to the next marker and the next beat: one failure never ends the schedule
                    s.scheduleWithFixedDelay(() -> { for (Path p : BEATING) { try { Consumer<Path> hook = beatHook; if (hook != null) hook.accept(p); if (Files.exists(p)) writeMarker(p); } catch (Throwable ignored) { } } }, BEAT_MS, BEAT_MS, TimeUnit.MILLISECONDS);
                    beat = s;
                }
            }
        }
    }

    private static void markRunning(LibraryStore store) {
        Path m = dir(store).resolve(RUNNING);
        try { writeMarker(m); keepFresh(m); }
        catch (IOException e) { LOG.warn("the marker of a running index rewrite could not be written: {}", e.getMessage()); }
    }

    private static void unmarkRunning(LibraryStore store) {
        Path f = dir(store).resolve(RUNNING);
        BEATING.remove(f);
        try { if (mine(f)) Files.deleteIfExists(f); } catch (IOException ignored) { }
    }

    /** Whether another program rewrites the library's index now. */
    static boolean runningElsewhere(LibraryStore store) { Path m = dir(store).resolve(RUNNING); return alive(m) && !mine(m); }

    /** Whether another program's removal acts on this library now. */
    static boolean othersWaiting(LibraryStore store) {
        Path d = dir(store);
        if (!Files.isDirectory(d)) return false;
        try (var s = Files.list(d)) { return s.filter(p -> p.getFileName().toString().startsWith(WAITING)).anyMatch(p -> alive(p) && !mine(p)); }
        catch (IOException e) { return false; }
    }

    private static String[] fields(Path f) { try { return Files.readString(f, StandardCharsets.UTF_8).strip().split(" "); } catch (IOException e) { return new String[0]; } }

    private static boolean mine(Path marker) { String[] w = fields(marker); return w.length >= 3 && (w[0] + " " + w[1] + " " + w[2]).equals(me()); }

    /**
     * Whether a marker's program lives: written again in the last {@link #FRESH_MS} by its writer's clock, whatever machine it names; and
     * on this machine its process lives too, by its number and its start. Nothing counts for longer than that.
     */
    static boolean alive(Path marker) {
        String[] w = fields(marker);
        if (w.length < 4) return false;
        try {
            long at = Long.parseLong(w[3]), age = System.currentTimeMillis() - at;
            if (age >= FRESH_MS || age <= -FRESH_MS) return false;
            if (!w[2].equals(Lease.hostName().replaceAll("\\s+", "_"))) return true;
            long pid = Long.parseLong(w[0]), start = Long.parseLong(w[1]);
            if (start <= 0) return false;
            Optional<ProcessHandle> h = ProcessHandle.of(pid);
            return h.isPresent() && h.get().isAlive() && h.get().info().startInstant().map(Instant::toEpochMilli).orElse(-1L) == start;
        } catch (NumberFormatException e) { return false; }
    }

    /**
     * A removal's marker, written as it begins, kept fresh while it acts, and removed when it ends ({@link #doneActing}): while it lives
     * no other program begins a rewrite of the library's index files, so the removal's own moment with the index's writer is not behind
     * one begun meanwhile. Null when it could not be written: the removal goes on, and may then wait its five seconds for the index.
     */
    static Path acting(LibraryStore store) {
        Path m = dir(store).resolve(WAITING + ProcessHandle.current().pid() + "-" + Thread.currentThread().threadId() + "-" + System.nanoTime());
        try { writeMarker(m); keepFresh(m); return m; }
        catch (IOException e) { return null; }
    }

    static void doneActing(Path marker) {
        if (marker == null) return;
        BEATING.remove(marker);
        try { Files.deleteIfExists(marker); Files.deleteIfExists(marker.resolveSibling(TAKEN + marker.getFileName())); } catch (IOException ignored) { }
    }
}
