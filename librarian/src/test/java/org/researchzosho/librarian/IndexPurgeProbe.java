package org.researchzosho.librarian;

import org.apache.lucene.store.Directory;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.store.Lock;
import org.apache.lucene.store.LockObtainFailedException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * The index purge a kept picture's removal does, timed on a COPY of an index folder (2026-12-06, the brief's item 3): the row and its
 * chunks deleted, and the segments that held them written again without them ({@link LibrarianIndex#purgeIn}). Prints the time, the
 * folder's size before and after, how many documents of the folder (deleted ones too) held the id before and after, and what a reader
 * and another writer met meanwhile: a reader opened and searched again and again for as long as the purge ran (its longest answer),
 * and a writer that asked for the index's lock once the purge had it.
 *
 * <p>Run on a copy, never on a library in use: {@code java -cp <the test classpath> org.researchzosho.librarian.IndexPurgeProbe
 * <copy of an index folder> <entry id> [service]}. It sleeps and measures time, so no test runs it; {@code RemovePictureTest} checks the
 * purge itself and {@link #rows}.
 *
 * <p>With {@code service} it does what a removal does since its answer comes first (2026-12-06): the row out of the index and committed,
 * timed, with the size of the segments that hold it and whether the call would write them again itself ({@link
 * LibrarianIndex#INLINE_MOST_BYTES}); then the rewrite the service runs after the answer ({@link LibrarianIndex.Rewrite}), timed, with
 * what a reader and another writer met meanwhile.
 */
public final class IndexPurgeProbe {
    private IndexPurgeProbe() { }

    /** What one run measured. */
    record Result(long ms, long bytesBefore, long bytesAfter, int rowsBefore, int rowsAfter, int searches, long longestSearchMs, String writer) { }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3 || args.length == 3 && !args[2].equals("service")) { System.err.println("usage: IndexPurgeProbe <copy of an index folder> <entry id> [service]"); System.exit(2); }
        Path folder = Path.of(args[0]);
        if (!Files.isDirectory(folder)) { System.err.println("no folder " + folder); System.exit(2); }
        if (args.length == 3) { service(folder, args[1]); return; }
        Result r = run(folder, args[1]);
        System.out.println("index folder (a copy): " + folder);
        System.out.println("entry: " + args[1]);
        System.out.println("documents holding it, deleted ones too: " + r.rowsBefore() + " before, " + r.rowsAfter() + " after");
        System.out.println("folder size: " + r.bytesBefore() + " bytes before, " + r.bytesAfter() + " after");
        System.out.println("the purge took " + r.ms() + " ms");
        System.out.println("a reader meanwhile: " + r.searches() + " searches, the longest " + r.longestSearchMs() + " ms");
        System.out.println("a writer meanwhile: " + r.writer());
    }

    /** The service's two steps, each timed: the row out and committed, then the rewrite after the answer. */
    static void service(Path folder, String id) throws Exception {
        System.out.println("index folder (a copy): " + folder);
        System.out.println("entry: " + id);
        System.out.println("documents holding it, deleted ones too, before: " + rows(folder, id) + "; folder size " + size(folder) + " bytes");
        Set<String> holding = new HashSet<>();
        long t0 = System.nanoTime(), bytes;
        try (Directory dir = LibrarianIndex.openDir(folder);
             IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(LibrarianIndex.analyzer()).setMergePolicy(LibrarianIndex.onlyThose(holding)))) {
            bytes = LibrarianIndex.holdingBytes(w, LibrarianIndex.terms(List.of(id)), holding);
            w.deleteDocuments(LibrarianIndex.terms(List.of(id)));
            w.commit();
        }
        long deleted = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("step 1, the call: the row out of the index and committed in " + deleted + " ms (the writer opened and closed with it); "
                + holding.size() + " segment(s) hold it, " + bytes + " bytes on disk together: "
                + (holding.isEmpty() || bytes <= LibrarianIndex.INLINE_MOST_BYTES ? "at most " + LibrarianIndex.INLINE_MOST_BYTES + ", so the call writes them again itself" : "more than " + LibrarianIndex.INLINE_MOST_BYTES + ", so the rewrite is left to the background"));
        Result r = run(folder, id, () -> {
            try (LibrarianIndex.Rewrite rw = LibrarianIndex.Rewrite.open(folder, LibrarianIndex.analyzer(), List.of(id), 5_000)) { rw.run(); }
        });
        System.out.println("step 2, after the answer: the rewrite took " + r.ms() + " ms");
        System.out.println("documents holding it, deleted ones too, after: " + r.rowsAfter() + "; folder size " + r.bytesAfter() + " bytes");
        System.out.println("a reader meanwhile: " + r.searches() + " searches, the longest " + r.longestSearchMs() + " ms");
        System.out.println("a writer meanwhile: " + r.writer());
    }

    /** What may fail with a reason. */
    interface Work { void run() throws IOException; }

    static Result run(Path folder, String id) throws Exception { return run(folder, id, () -> LibrarianIndex.purgeIn(folder, LibrarianIndex.analyzer(), id, 5_000)); }

    static Result run(Path folder, String id, Work purge) throws Exception {
        long before = size(folder);
        int rowsBefore = rows(folder, id);
        AtomicBoolean going = new AtomicBoolean(true);
        AtomicInteger searches = new AtomicInteger();
        AtomicLong longest = new AtomicLong();
        Thread reader = new Thread(() -> {
            while (going.get()) {
                long t0 = System.nanoTime();
                try (Directory dir = LibrarianIndex.openDir(folder); DirectoryReader r = DirectoryReader.open(dir)) {
                    new IndexSearcher(r).count(new MatchAllDocsQuery());
                } catch (IOException e) { /* a commit between listing and opening: asked again */ }
                longest.accumulateAndGet((System.nanoTime() - t0) / 1_000_000, Math::max);
                searches.incrementAndGet();
            }
        }, "probe-reader");
        String[] writer = {"the purge ended before a writer asked"};
        Path lockFile = folder.resolve(IndexWriter.WRITE_LOCK_NAME);
        try { Files.deleteIfExists(lockFile); } catch (IOException ignored) { }   // a copy's own: its appearing is the purge taking the lock
        Thread other = new Thread(() -> {
            while (going.get() && !Files.exists(lockFile)) Thread.onSpinWait();   // asked only once the purge holds the lock, so the purge never waits for it
            if (!going.get()) return;
            try (Directory dir = LibrarianIndex.openDir(folder); Lock held = dir.obtainLock(IndexWriter.WRITE_LOCK_NAME)) {
                writer[0] = going.get() ? "had the lock while the purge ran" : "had the lock once the purge was done";
            } catch (LockObtainFailedException e) { writer[0] = "refused the lock while the purge held it: a writer of the library waits for the purge (up to its fifteen minutes), as for any writer"; }
            catch (IOException e) { writer[0] = "could not open the index: " + e.getMessage(); }
        }, "probe-writer");
        reader.start(); other.start();
        long t0 = System.nanoTime();
        try { purge.run(); }
        finally { going.set(false); }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        reader.join(); other.join();
        return new Result(ms, before, size(folder), rowsBefore, rows(folder, id), searches.get(), longest.get(), writer[0]);
    }

    /** The documents of the folder, deleted ones too, whose stored id or parent is {@code id}. */
    static int rows(Path folder, String id) throws IOException {
        int n = 0;
        try (Directory dir = LibrarianIndex.openDir(folder); DirectoryReader r = DirectoryReader.open(dir)) {
            for (LeafReaderContext leaf : r.leaves()) {
                StoredFields stored = leaf.reader().storedFields();
                for (int i = 0; i < leaf.reader().maxDoc(); i++) { Document d = stored.document(i); if (id.equals(d.get("id")) || id.equals(d.get("parent"))) n++; }
            }
        }
        return n;
    }

    static long size(Path folder) throws IOException {
        try (Stream<Path> s = Files.list(folder)) { return s.filter(Files::isRegularFile).mapToLong(p -> { try { return Files.size(p); } catch (IOException e) { return 0; } }).sum(); }
    }
}
