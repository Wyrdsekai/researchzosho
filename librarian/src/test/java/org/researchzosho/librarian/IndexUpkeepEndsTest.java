package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The search index's upkeep (0.8.5) ends with its library: a library that another process holds now (a machine frozen, taken over and
 * let go) writes nothing into its index from the upkeep and asks no model anything for it, and the daemon that gives the library up
 * tells the upkeep to end at once and never waits for it. On a frozen machine the upkeep's look, due during the freeze, would otherwise
 * run the moment the machine is let go, beside the job workers the library is stopping.
 */
class IndexUpkeepEndsTest {

    @Test
    void aLibraryGivenUpGetsNoWriteAndNoCallFromTheUpkeep(@TempDir Path tmp) throws Exception {
        Path turnsWere = IndexUpkeep.TURNS;
        IndexUpkeep.TURNS = tmp;   // the turn files in the test's own folder
        try { givenUpOrHeld(tmp); } finally { IndexUpkeep.TURNS = turnsWere; }
    }

    private static void givenUpOrHeld(Path tmp) throws Exception {
        IndexShapeChangeTest.Stand model = new IndexShapeChangeTest.Stand();
        LibraryStore store = IndexShapeChangeTest.olderLibrary(tmp, new IndexShapeChangeTest.Stand());
        NotHolder.giveUp(store.root(), "another process holds this library");
        IndexUpkeep.look(store, model, () -> true);
        assertEquals(0, IndexUpkeep.convert(store, model, line -> { }));
        assertEquals(3, new LibrarianIndex(store, Embeddings.none()).shape().oldForm(), "nothing converted in a library given up");
        assertEquals(0, model.calls.get(), "nothing asked of a model for it");
        // the same library held: the look converts it and makes its vectors (a fast model, awake)
        LibraryStore held = IndexShapeChangeTest.olderLibrary(tmp.resolve("held"), new IndexShapeChangeTest.Stand());
        LibrarianIndex.lastQueryMs = 0;   // no person searched just now (another test's search in this process would hold the pass back for its quiet time)
        IndexUpkeep.look(held, model, () -> true);
        assertEquals(0, new LibrarianIndex(held, Embeddings.none()).shape().oldForm());
        assertTrue(model.calls.get() > 0, "the instrument: a library it holds gets the upkeep's work");
    }

    @Test
    void theServicesConversionOfALibraryWithASearchModelKeepsItsSearchByMeaning(@TempDir Path tmp) throws Exception {
        IndexShapeChangeTest.Stand model = new IndexShapeChangeTest.Stand();
        LibraryStore store = IndexShapeChangeTest.olderLibrary(tmp, new IndexShapeChangeTest.Stand());
        assertEquals(3, IndexUpkeep.convert(store, model, line -> { }));
        assertEquals(0, model.calls.get(), "the words need no call to the model");
        LibrarianIndex.Shape s = new LibrarianIndex(store, model).shape();
        assertEquals(3, s.questionsWaiting(), "the questions' vectors are due: " + s);
        assertTrue(s.partsWaiting() > 0, "and the sections': " + s);
        assertEquals(3, IndexShapeChangeTest.count(store, "sclass", "carry"), "the older entries' vectors carried until the sections have theirs");
        assertEquals(IndexShapeChangeTest.SHIPS, new LibrarianIndex(store, model).search("seabed", 5).get(0).id(), "by meaning as before, meanwhile");
    }

    @Test
    void aStoppedServicesUpkeepHasEndedWhenStopReturnsAndLooksAtNothingAfterIt(@TempDir Path tmp) throws Exception {
        // the upkeep's thread is held as it comes to run, as on a busy machine, until the service is stopped. Told to end and not waited
        // for, it went on to open the index after the stop, and put an .index folder back into a library's folder that had been removed
        // (62 of 400 in a probe, 2026-11-28; "Failed to delete temp directory" in the suite on a loaded machine)
        CountDownLatch never = new CountDownLatch(1);
        AtomicInteger looks = new AtomicInteger();
        IndexUpkeep.AT = where -> {
            if (where.equals("begins")) { try { never.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
            else looks.incrementAndGet();
        };
        try {
            LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
            LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
            Thread upkeep = d.indexUpkeep();
            d.stop();
            assertFalse(upkeep.isAlive(), "the upkeep has ended when stop returns");
            assertEquals(0, looks.get(), "and it looked at nothing: the service was told to end before it came to run");
        } finally { IndexUpkeep.AT = where -> { }; never.countDown(); }
    }

    @Test
    void theUpkeepOpensNothingOfALibraryWhoseFolderIsGone(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Checkpoint.deleteTree(store.root());
        AtomicInteger looks = new AtomicInteger();
        IndexUpkeep.AT = where -> { if (where.equals("looks")) looks.incrementAndGet(); };
        try {
            Thread t = IndexUpkeep.start(store, false);
            t.join(10_000);
            assertFalse(t.isAlive(), "it ends at once");
            assertEquals(0, looks.get(), "and looks at nothing");
            assertFalse(Files.exists(store.root()), "the folder is not put back");
        } finally { IndexUpkeep.AT = where -> { }; }
    }

    @Test
    void aDaemonThatGivesItsLibraryUpEndsTheUpkeepAtOnce(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        long least = LibrarianDaemon.GIVE_UP_LEAST_MS;
        LibrarianDaemon.GIVE_UP_LEAST_MS = 30_000;   // the daemon's own stop is a while off: only the giving up can end the upkeep in time
        try {
            Thread upkeep = d.indexUpkeep();
            assertTrue(upkeep != null && upkeep.isAlive());
            d.anotherHolds(new Lease.Holder(1, "another-machine", Instant.now().plusSeconds(60), 0, "", Instant.now()));
            upkeep.join(5_000);
            assertFalse(upkeep.isAlive(), "the upkeep ended when the library was given up, before the daemon stopped");
        } finally { LibrarianDaemon.GIVE_UP_LEAST_MS = least; d.stop(); }
    }
}
