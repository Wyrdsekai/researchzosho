package org.researchzosho.librarian;

import org.researchzosho.files.Layer;
import org.researchzosho.files.OnDisk;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.store.Directory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileLock;
import java.nio.channels.FileChannel;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.http.HttpClient;
import java.util.Random;
import java.util.Set;
import java.util.Map;
import java.net.http.HttpResponse;
import java.net.http.HttpRequest;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A kept picture's removal where it waits, or meets what is not an ordinary file (2026-12-06): an index another writer holds, waited for
 * five seconds of the removal's own and no more, with nothing done; the removals' lock another removal holds, waited for five seconds, and
 * one library under two spellings of its path; a named pipe on the shelves, among the reports, the claims, the conversations and the
 * translations, and as the picture's own entry, never opened; a claim and an entry past two gigabytes, read as a stream and by a bounded
 * head; two removals at once, one after the other; a hand-out at a random moment of a removal, three hundred times (2026-12-06), never
 * leaving a run holding a deleted entry; and a picture served so that a browser asks again, 304 when it is unchanged, on the library's
 * port and at the phone's door. These wait in real time or start a program (mkfifo), so they run at the release
 * gates ({@code librarian/gates-only-tests.txt}). Each call runs on a thread of its own with a bound, so a hang fails the test and holds
 * nothing up.
 */
class RemovePictureGatesTest {
    String home;

    @BeforeEach void isolate(@TempDir Path tmp) { home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate(); PictureStamps.CLOCK = RemovePictureTest.TIME::get; }
    @AfterEach void restore() {
        Removal.betweenPlanAndAct = null; Removal.insideTheLock = null; Removal.beforeTheFile = null; PictureStamps.CLOCK = System::currentTimeMillis;
        LibrarianIndex.INLINE_MOST_BYTES = RemovePictureTest.INLINE; IndexRewrites.duringRewrite = null; IndexRewrites.whileOthersAct = null; IndexRewrites.RETRY_MS = 2_000; IndexRewrites.ROUND_WAIT_MS = 10 * 60 * 1000L;
        Removal.beforeTheIndex = null; LibrarianCli.AWAIT_REWRITE_MS = 10 * 60 * 1000L; IndexRewrites.beatHook = null;
        System.setProperty("user.home", home); Config.invalidate();
    }

    static boolean windows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }

    /** {@code call} on a daemon thread, waited for at most {@code seconds}: a call that does not come back fails the test. */
    static <T> T within(int seconds, Callable<T> call) throws Exception {
        AtomicReference<T> got = new AtomicReference<>(); AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> { try { got.set(call.call()); } catch (Throwable e) { failed.set(e); } }, "a removal under test");
        t.setDaemon(true); t.start(); t.join(seconds * 1000L);
        assertFalse(t.isAlive(), "the call did not come back within " + seconds + " s");
        if (failed.get() != null) throw new AssertionError(failed.get());
        return got.get();
    }

    static String fileName(Images.Kept k) { return k.file().substring(k.file().lastIndexOf('/') + 1); }

    static void mkfifo(Path f) throws Exception {
        // made where the file lies on the disk: with every library encrypted, under its encrypted name, as every file of the library lies
        Process made = new ProcessBuilder("mkfifo", OnDisk.file(f).getPath()).redirectErrorStream(true).start();
        assumeTrue(made.waitFor(10, TimeUnit.SECONDS) && made.exitValue() == 0, "mkfifo made " + f.getFileName());
    }

    @Test void anIndexAnotherWriterHoldsIsWaitedForFiveSecondsAndNothingIsDone(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        assertEquals(15 * 60 * 1000L, LibrarianIndex.WRITER_LOCK_WAIT_MS, "a writer's own wait, as it is");
        assertEquals(5_000L, Removal.INDEX_WAIT_MS, "the removal's own");
        ObjectNode r; long ms;
        try (Directory dir = LibrarianIndex.openDir(store.luceneDir()); IndexWriter held = new IndexWriter(dir, new IndexWriterConfig())) {
            long t0 = System.nanoTime();
            r = within(60, () -> p.remove(RemovePictureTest.ask(k.id(), false)));
            ms = (System.nanoTime() - t0) / 1_000_000;
        }
        assertTrue(ms >= 4_000 && ms < 60_000, "it waited its own five seconds, and came back: " + ms + " ms");
        assertEquals("The kept picture " + k.id() + " was not removed: the search index is being written by another program (a rebuild takes minutes), and nothing was done. Run the same call again later.", r.path("summary").asText());
        assertEquals("index_busy", r.path("stopped").asText()); assertEquals("Run the same call again later.", r.path("next").asText()); assertFalse(r.path("finished").asBoolean(true));
        assertTrue(Files.exists(k.raw()) && Images.kept(store, fileName(k)) != null && RemovePictureTest.indexed(store, "Zatkin lighthouse", k.id()), "the entry, the file and the row are all there");
        assertFalse(Files.exists(Changes.file(store)), "no change line: nothing was done");
        assertEquals("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", within(60, () -> p.remove(RemovePictureTest.ask(k.id(), false))).path("summary").asText());
    }

    @Test void theRemovalsLockAnotherRemovalHoldsIsWaitedForFiveSecondsUnderEitherSpellingOfTheLibrary(@TempDir Path tmp) throws Exception {
        assumeFalse(windows(), "a link to the library's folder");
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Images.Kept other = RemovePictureTest.keep(store, "Hollow Bay harbour", "harbour");
        Path link = Files.createSymbolicLink(tmp.resolve("the-same-lib"), tmp.resolve("lib"));
        LibraryStore again = new LibraryStore(link);   // the same library, its path spelled another way
        CountDownLatch inside = new CountDownLatch(1), go = new CountDownLatch(1);
        Removal.insideTheLock = () -> {
            if (!Thread.currentThread().getName().equals("the first removal")) return;
            inside.countDown();
            try { go.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        AtomicReference<ObjectNode> first = new AtomicReference<>();
        Thread a = new Thread(() -> { try { first.set(new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false))); } catch (Exception e) { throw new RuntimeException(e); } }, "the first removal");
        a.setDaemon(true); a.start();
        assertTrue(inside.await(30, TimeUnit.SECONDS), "the first removal holds the removals' lock");
        try {
            for (LibraryStore s : List.of(store, again)) {
                long t0 = System.nanoTime();
                ObjectNode r = within(60, () -> new LibraryProtocol(s).remove(RemovePictureTest.ask(other.id(), false)));
                long ms = (System.nanoTime() - t0) / 1_000_000;
                assertTrue(ms >= 4_000 && ms < 60_000, "waited five seconds: " + ms + " ms");
                assertEquals("The kept picture " + other.id() + " was not removed: another removal is running in this library, or a picture is being kept, and nothing was done. Run the same call again in a moment.", r.path("summary").asText(), "never a raw exception, whichever spelling: " + r);
                assertEquals("removal_running", r.path("stopped").asText()); assertFalse(r.path("finished").asBoolean(true));
                assertTrue(Files.exists(other.raw()));
            }
        } finally { go.countDown(); }
        a.join(30_000);
        assertEquals("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", first.get().path("summary").asText());
        assertEquals("Deleted the kept picture " + other.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", within(60, () -> new LibraryProtocol(again).remove(RemovePictureTest.ask(other.id(), false))).path("summary").asText());
    }

    @Test void aPipeOnTheShelvesAmongTheClaimsOrTheConversationsIsNeverOpened(@TempDir Path tmp) throws Exception {
        assumeFalse(windows(), "a named pipe is made by mkfifo");
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Images.Kept other = RemovePictureTest.keep(store, "Hollow Bay harbour", "harbour");
        LibraryProtocol p = new LibraryProtocol(store);
        Path chat = Librarian.Session.dir(store), translations = store.root().resolve("translations");
        for (Path d : List.of(store.findingsDir(), store.investigationsDir(), chat.resolve("readers").resolve("0123456789abcdef"), translations)) Files.createDirectories(d);
        List<Path> pipes = List.of(store.rawDir().resolve("2026-12-06-0000000000aa.md"), store.findingsDir().resolve("F-0400-a-pipe.md"), store.investigationsDir().resolve("I-0400-a-pipe.md"),
                chat.resolve("C-2026-12-06-10-00-00.jsonl"), chat.resolve("readers").resolve("0123456789abcdef").resolve("C-2026-12-06-11-00-00.jsonl"), translations.resolve("I-0400-a-pipe.ja.json"));
        for (Path f : pipes) mkfifo(f);
        ObjectNode dry = within(30, () -> p.remove(RemovePictureTest.ask(k.id(), true)));
        assertEquals("Delete the kept picture " + k.id() + " (Zatkin lighthouse at dusk): its entry on the shelves, its row and its words in the search index, and its file " + k.file() + ".", dry.path("plan").asText());
        assertEquals("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", within(30, () -> p.remove(RemovePictureTest.ask(k.id(), false))).path("summary").asText());
        assertEquals("Deleted the kept picture " + other.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", within(30, () -> p.remove(RemovePictureTest.ask(other.url(), false))).path("summary").asText());
        for (Path f : pipes) assertTrue(Files.exists(f), "a pipe is left as it was: " + f.getFileName());
        for (Path f : pipes) Files.delete(f);   // the test's own pipes taken away again: inside an encrypted library the guard after each test allows only the layer's files
    }

    @Test void aPipeAsThePicturesOwnEntryIsNoEntryAndIsNeverOpened(@TempDir Path tmp) throws Exception {
        assumeFalse(windows(), "a named pipe is made by mkfifo");
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Files.delete(k.raw());
        mkfifo(k.raw());   // the picture's own entry swapped for a pipe
        ProtocolError e = within(30, () -> assertThrows(ProtocolError.class, () -> new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false))));
        assertEquals("No entry has the id " + k.id() + ".", e.getMessage());
        assertTrue(Files.exists(k.raw()));
        Files.delete(k.raw());   // the test's own pipe taken away again, as above
    }

    @Test void aClaimAndAnEntryPastTwoGigabytesAreReadAsAStreamAndByABoundedHead(@TempDir Path tmp) throws Exception {
        assumeFalse(windows(), "a sparse file and a link");
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        long size = 2_500_000_000L;   // past what one array can hold: a file read whole could not be read at all
        // an entry on the shelves with no closing --- in its head and nothing of the picture: its head is read in 64 KB at most
        Path hugeEntry = store.rawDir().resolve("2026-12-06-00000000000b.md");
        try (RandomAccessFile f = new RandomAccessFile(Layer.asItLies(hugeEntry).toFile(), "rw")) { f.write("---\nurl: https://pages.example/huge\n".getBytes(StandardCharsets.UTF_8)); f.setLength(size); }
        ObjectNode plain = within(600, () -> p.remove(RemovePictureTest.ask(k.id(), true)));
        assertEquals("Delete the kept picture " + k.id() + " (Zatkin lighthouse at dusk): its entry on the shelves, its row and its words in the search index, and its file " + k.file() + ".", plain.path("plan").asText());
        Files.delete(hugeEntry);
        // a claim linked in that shows it 200 bytes from its end
        Path big = tmp.resolve("big.md");
        try (RandomAccessFile f = new RandomAccessFile(big.toFile(), "rw")) {   // sparse: its zeros take no room on the disk
            f.setLength(size);
            f.seek(size - 200);
            f.write(("![the lighthouse](" + k.url() + ")\n").getBytes(StandardCharsets.UTF_8));
        }
        Files.createDirectories(store.findingsDir());
        Files.createSymbolicLink(store.findingsDir().resolve("F-0500-huge.md"), big);
        ObjectNode dry = within(600, () -> p.remove(RemovePictureTest.ask(k.id(), true)));
        assertEquals("Replace the kept picture " + k.id() + " (Zatkin lighthouse at dusk) with an \"Image removed\" picture: it is shown in the claim F-0500-huge; there it will show an \"Image removed\" picture from now on. Its entry becomes a note of the removal, and its row and its words go from the search index.", dry.path("plan").asText(), "read to its end");
        assertTrue(Files.exists(k.raw()));
    }

    @Test void twoRemovalsAtOnceAreOneAfterTheOther(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        CountDownLatch inside = new CountDownLatch(1), go = new CountDownLatch(1);
        Removal.insideTheLock = () -> {
            if (!Thread.currentThread().getName().equals("the first removal")) return;
            inside.countDown();
            try { go.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        AtomicReference<ObjectNode> first = new AtomicReference<>(), second = new AtomicReference<>();
        Thread a = new Thread(() -> { try { first.set(p.remove(RemovePictureTest.ask(k.id(), false))); } catch (Exception e) { throw new RuntimeException(e); } }, "the first removal");
        a.setDaemon(true); a.start();
        assertTrue(inside.await(30, TimeUnit.SECONDS), "the first removal holds the removals' lock");
        Thread b = new Thread(() -> { try { second.set(p.remove(RemovePictureTest.ask(k.id(), false))); } catch (Exception e) { throw new RuntimeException(e); } }, "the second removal");
        b.setDaemon(true); b.start();
        // the second is waiting on the lock the first holds (its thread parked in the lock's timed wait): then the first goes on
        for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); b.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < until; ) Thread.sleep(2);
        assertEquals(Thread.State.TIMED_WAITING, b.getState(), "the second waits for the lock the first holds");
        assertTrue(Files.exists(k.raw()) && Images.kept(store, fileName(k)) != null);
        go.countDown();
        a.join(30_000); b.join(30_000);
        assertFalse(a.isAlive() || b.isAlive());
        // one of the two does it and the other finds it done: the removal's phases outside the lock may let either be the one
        // (2026-12-07: under load the second went first once in ten runs, which is correct)
        Set<String> said = Set.of(first.get().path("summary").asText(), second.get().path("summary").asText());
        assertEquals(Set.of("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.",
                "The kept picture " + k.id() + " was already removed; nothing was left to do."), said);
        assertFalse(IndexRewrites.actPending(store, k.id()), "neither is named any more");
        assertEquals(1, Files.readAllLines(Changes.file(store)).stream().filter(l -> l.contains("\tpicture\t" + k.id() + "\tremoved\t")).count(), "one change line");
    }

    @Test void aHandOutAtARandomMomentOfAClearRemovalNeverLeavesARunHoldingADeletedEntry(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Random random = new Random(20261206L);   // the reviewer's 300 trials, at moments that are the same every run
        int deleted = 0, replaced = 0, anew = 0, refused = 0;
        for (int i = 0; i < 300; i++) {
            byte[] bytes = Vision.square(32 + i % 128, 32 + i / 128, 200);   // a picture of its own each trial: no two alike
            String at = "https://pictures.example/trial-" + i + ".png", title = "Trial " + i;
            Images.Kept k = Images.keepBytes(store, bytes, "image/png", title, "A trial.", at, "", "", Map.of(), "Brave");
            RemovePictureTest.later();
            Removal.Plan plan = Removal.plan(store, k.id(), Removal.What.all);
            assertTrue(plan.picture().clean(), "nothing shows it: the plan is a deletion");
            int delay = random.nextInt(41);
            AtomicReference<Object> handed = new AtomicReference<>();
            Thread run = new Thread(() -> {
                try { Thread.sleep(delay); handed.set(Images.keepBytes(store, bytes, "image/png", title, "A trial.", at, "", "", Map.of(), "Brave")); }
                catch (Exception e) { handed.set(e); }
            }, "a run handed the picture");
            run.setDaemon(true); run.start();
            Removal.Done d = within(60, () -> Removal.applyPicture(store, plan, "person"));
            run.join(60_000);
            assertFalse(run.isAlive(), "the hand-out came back");
            assertTrue(d.finished(), d.toString());
            Object h = handed.get();
            if (h instanceof Images.Kept got) {
                if (!Files.exists(got.raw())) deleted++;
                else if (Images.REMOVED_KIND.equals(RawCapture.field(got.raw(), "kind"))) replaced++;   // handed out before the removal's last look: replaced, its address the tile
                else anew++;   // handed out after the deletion: kept again, as a picture deleted outright may be
            } else if (h instanceof Images.Removed) refused++;
            else fail("the hand-out failed otherwise: " + h);
        }
        String counts = deleted + " holding a deleted entry, " + replaced + " replaced, " + anew + " kept anew, " + refused + " refused";
        assertEquals(0, deleted, counts);
        assertEquals(300, replaced + anew + refused, counts);
        System.out.println("hand-outs during a removal, 300 trials: " + counts);
    }

    @Test void aPictureIsServedSoThatTheBrowserAsksAgainAndAnUnchangedOneAnswers304(@TempDir Path tmp) throws Exception {
        try (PhoneStandIns s = new PhoneStandIns(tmp)) {
            PictureStamps.CLOCK = RemovePictureTest.TIME::get;
            String cookie = s.pair("pixel");
            Images.Kept k = RemovePictureTest.keep(s.store, "Zatkin lighthouse at dusk", "lighthouse");
            RemovePictureTest.reportShows(s.store, k, "I-0001-the-lighthouse");
            // a collection's small copy, and its manifest, as a collection writes them
            byte[] small = ImagesTest.square("harbour");
            String copy = Images.sha256(small).substring(0, 16) + ".jpg";
            Files.createDirectories(Collection.dir(s.store, "J-0001"));
            Files.write(Collection.dir(s.store, "J-0001").resolve(copy), small);
            Files.writeString(Collection.manifestFile(s.store, "J-0001"), "{\"passed\":[{\"n\":1,\"thumb\":\"" + copy + "\",\"sha\":\"" + Images.sha256(small)
                    + "\",\"title\":\"Hollow Bay harbour\",\"image\":\"https://pictures.example/harbour.png\"}]}");
            String[][] addresses = {{s.main() + k.url(), null}, {s.main() + "/images/collections/J-0001/" + copy, null}, {s.door() + "/m/images/" + fileName(k), cookie}};
            String[] tags = new String[3];
            for (int i = 0; i < 3; i++) {
                HttpResponse<byte[]> r = get(s, addresses[i][0], addresses[i][1], null);
                assertEquals(200, r.statusCode(), addresses[i][0]);
                assertEquals("private, no-cache", r.headers().firstValue("Cache-Control").orElse(""), "the browser asks again before it shows its copy");
                tags[i] = r.headers().firstValue("ETag").orElse("");
                assertTrue(tags[i].matches("\"[0-9a-f]+-[0-9a-f]+-[0-9a-f]{8}\""), tags[i]);
                HttpResponse<byte[]> again = get(s, addresses[i][0], addresses[i][1], tags[i]);
                assertEquals(304, again.statusCode(), "unchanged: " + addresses[i][0]);
                assertEquals(0, again.body().length);
                // a HEAD: as the GET, its length said, no body
                HttpRequest.Builder hb = HttpRequest.newBuilder(URI.create(addresses[i][0])).method("HEAD", HttpRequest.BodyPublishers.noBody());
                if (addresses[i][1] != null) hb.header("Cookie", PhoneDoor.COOKIE + "=" + addresses[i][1]);
                HttpResponse<byte[]> head = s.c.send(hb.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (i == 2) assertEquals(404, head.statusCode(), "the phone's door answers the methods of its own table alone, a GET for a picture, as before");
                else {
                    assertEquals(200, head.statusCode());
                    assertEquals(tags[i], head.headers().firstValue("ETag").orElse(""));
                    assertEquals(Long.toString(r.body().length), head.headers().firstValue("Content-Length").orElse(""), "a HEAD says the length a GET sends");
                    assertEquals(r.headers().firstValue("Content-Type").orElse(""), head.headers().firstValue("Content-Type").orElse(""));
                    assertEquals(0, head.body().length);
                }
                assertEquals(200, get(s, addresses[i][0], addresses[i][1], "\"0000\"").statusCode(), "another validator: the picture again");
            }
            // a 304 reads nothing of the file: one that cannot be read answers it all the same
            Path keptFile = Images.kept(s.store, fileName(k));
            if (OnDisk.file(keptFile).setReadable(false, false) && !Files.isReadable(keptFile)) {
                try { assertEquals(304, get(s, addresses[0][0], null, tags[0]).statusCode(), "the validator is what the file system says of the file"); }
                finally { OnDisk.file(keptFile).setReadable(true, false); }
            }
            LibraryProtocol p = new LibraryProtocol(s.store);
            assertTrue(p.remove(RemovePictureTest.ask(k.id(), false)).path("replaced").asBoolean());
            assertTrue(p.remove(RemovePictureTest.ask("/images/collections/J-0001/" + copy, false)).path("finished").asBoolean());
            for (int i = 0; i < 3; i++) {
                HttpResponse<byte[]> r = get(s, addresses[i][0], addresses[i][1], tags[i]);
                assertEquals(200, r.statusCode(), "replaced: the browser's copy is not shown again: " + addresses[i][0]);
                assertTrue(RemovedTile.is(r.body()), "the tile");
                assertNotEquals(tags[i], r.headers().firstValue("ETag").orElse(""));
            }
        }
    }

    static HttpResponse<byte[]> get(PhoneStandIns s, String url, String cookie, String ifNoneMatch) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url));
        if (cookie != null) b.header("Cookie", PhoneDoor.COOKIE + "=" + cookie);
        if (ifNoneMatch != null) b.header("If-None-Match", ifNoneMatch);
        return s.c.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test void theAnswerComesBackWhileTheRewriteRunsAndASecondRemovalAndAKeepDoNotWaitForIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex.INLINE_MOST_BYTES = 0;   // the rewrite in the background, as on a large library
        Images.Kept a = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Images.Kept b = RemovePictureTest.keep(store, "Hollow Bay harbour", "harbour");
        RemovePictureTest.oneSegmentOfMany(store);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger rounds = new AtomicInteger();
        // the rewrite made slow by the test, in the rewrite's own thread: it holds the index's writer until the test lets it go
        IndexRewrites.duringRewrite = () -> { rounds.incrementAndGet(); entered.countDown(); try { release.await(120, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        LibraryProtocol p = new LibraryProtocol(store);
        Images.Kept c;
        try {
            ObjectNode ra = within(30, () -> p.remove(RemovePictureTest.ask(a.id(), false)));
            assertEquals("being_rewritten", ra.path("index_words").asText());
            assertEquals("Deleted the kept picture " + a.id() + " and its file. " + Removal.WORDS_BEING_WRITTEN_OUT + " This is recorded in the change log.", ra.path("summary").asText());
            assertTrue(IndexRewrites.owed(store, a.id()), "the record is there when the answer comes");
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the rewrite runs, after the answer");
            // its marker is kept fresh while it runs: written again within the beat, so another program counts it for as long as it lives
            Path marker = IndexRewrites.dir(store).resolve(IndexRewrites.RUNNING);
            String first = Files.readString(marker).strip();
            for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60); Files.readString(marker).strip().equals(first) && System.nanoTime() < until; ) Thread.sleep(100);
            assertNotEquals(first, Files.readString(marker).strip(), "written again while the rewrite runs");
            assertFalse(RemovePictureTest.indexed(store, "Zatkin lighthouse", a.id()), "no search finds it while its words are written out");
            assertTrue(RemovePictureTest.storedRows(store.luceneDir(), a.id()) > 0, "its words are still in the files: the rewrite is not done");
            // while it runs: a second removal answers, its row out through the rewrite's own writer, its rewrite queued behind
            ObjectNode rb = within(30, () -> p.remove(RemovePictureTest.ask(b.id(), false)));
            assertEquals("Deleted the kept picture " + b.id() + " and its file. " + Removal.WORDS_BEING_WRITTEN_OUT + " This is recorded in the change log.", rb.path("summary").asText());
            assertTrue(IndexRewrites.owed(store, b.id()));
            assertFalse(RemovePictureTest.indexed(store, "Hollow Bay harbour", b.id()));
            // and a keep writes its entry's row through the same writer: it waits for nothing
            c = within(30, () -> Images.keepBytes(store, ImagesTest.square("ferry"), "image/png", "The ferry at the pier", "The ferry.", "https://pictures.example/ferry.png", "", "", Map.of(), "Brave"));
            assertTrue(RemovePictureTest.indexed(store, "ferry pier", c.id()), "kept and searchable while the rewrite runs");
            assertEquals(1, rounds.get(), "one rewrite at a time");
        } finally { release.countDown(); }
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));
        assertEquals(2, rounds.get(), "the second removal's rewrite was the next round");
        assertFalse(IndexRewrites.owed(store, a.id()) || IndexRewrites.owed(store, b.id()), "the records go when their rewrites are done");
        assertEquals(0, RemovePictureTest.storedRows(store.luceneDir(), a.id()) + RemovePictureTest.storedRows(store.luceneDir(), b.id()), "and the files hold none of their words");
        assertTrue(RemovePictureTest.indexed(store, "ferry pier", c.id()), "the picture kept meanwhile stays in the index");
        List<String> lines = Files.readAllLines(Changes.file(store));
        for (Images.Kept k : List.of(a, b)) assertTrue(lines.stream().anyMatch(l -> l.endsWith("\tindex\t" + k.id() + "\twords removed\tits words are out of the search index's files")), k.id());
    }

    @Test void aServiceStartedWithARewriteOwedFinishesIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        for (String seed : List.of("harbour", "ferry", "pier", "dock", "quay", "buoy", "jetty", "slipway", "breakwater")) RemovePictureTest.keep(store, "Hollow Bay " + seed, seed);
        try (Directory dir = LibrarianIndex.openDir(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(LibrarianIndex.analyzer()))) { w.forceMerge(1); }
        // a process that removed the picture and ended before its rewrite: the record, the row out, the words still in the segment
        IndexRewrites.owe(store, k.id(), false);
        try (Directory dir = LibrarianIndex.openDir(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(LibrarianIndex.analyzer()).setMergePolicy(NoMergePolicy.INSTANCE))) { w.deleteDocuments(LibrarianIndex.terms(List.of(k.id()))); }
        assertTrue(RemovePictureTest.storedRows(store.luceneDir(), k.id()) > 0);
        IndexRewrites.RETRY_MS = 200;
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            assertEquals(200, HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + d.port() + "/healthz")).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "the service answers");
            assertEquals("", within(120, () -> IndexRewrites.awaitIdle(store, 60_000)));
            assertFalse(IndexRewrites.owed(store, k.id()));
            assertEquals(0, RemovePictureTest.storedRows(store.luceneDir(), k.id()), "the service's start wrote its words out");
        } finally { d.stop(); }
    }

    @Test void aRemovalNeverWaitsForAnotherProgramsRewriteAndAMarkerCountsOnlyWhileItIsKeptFresh(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        IndexRewrites.RETRY_MS = 50;
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Path dir = IndexRewrites.dir(store); Files.createDirectories(dir);
        Path running = dir.resolve(IndexRewrites.RUNNING);
        String here = Lease.hostName().replaceAll("\\s+", "_");
        // another program rewrites (its marker fresh, the index's writer held as its rewrite holds it): the removal waits its five
        // seconds for the index, does nothing, and says why; it never waits for the rewrite
        try (Directory d = LibrarianIndex.openDir(store.luceneDir()); IndexWriter theirs = new IndexWriter(d, new IndexWriterConfig())) {
            Files.writeString(running, "4242 1700000000000 elsewhere " + System.currentTimeMillis() + "\n");
            ObjectNode r = within(60, () -> new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false)));
            assertEquals("index_rewriting", r.path("stopped").asText(), r.toString());
            assertEquals("The kept picture " + k.id() + " was not removed: the library is writing a removed picture's words out of its search index, which can take a minute or two, and nothing was done. Run the same call again then.", r.path("summary").asText());
            assertEquals("Run the same call again in a minute or two.", r.path("next").asText());
            assertTrue(Files.readString(k.raw()).contains("kind: image\n") && !IndexRewrites.owed(store, k.id()) && !IndexRewrites.actPending(store, k.id()), "nothing done, nothing recorded");
            // a marker not kept fresh for half a minute is gone, whatever machine it names; on this machine, so is one of a process gone
            for (String stale : List.of("4242 1700000000000 elsewhere " + (System.currentTimeMillis() - 31_000), "1 1 " + here + " " + System.currentTimeMillis())) {
                Files.writeString(running, stale + "\n");
                assertFalse(IndexRewrites.runningElsewhere(store), stale);
                assertEquals("index_busy", within(60, () -> new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false))).path("stopped").asText(), "the index is busy, said as that: " + stale);
            }
        }
        Files.delete(running);
        // another program's removal acts: no round begins while its marker is fresh, and one begins once it is not
        LibrarianIndex.INLINE_MOST_BYTES = 0;
        Path theirs = dir.resolve(IndexRewrites.WAITING + "4242-1");
        Files.writeString(theirs, "4242 1700000000000 elsewhere " + System.currentTimeMillis() + "\n");
        CountDownLatch held = new CountDownLatch(1);
        IndexRewrites.whileOthersAct = held::countDown;
        assertEquals("being_rewritten", new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false)).path("index_words").asText());
        assertTrue(held.await(60, TimeUnit.SECONDS), "the round does not begin while the other program's removal acts");
        assertTrue(IndexRewrites.owed(store, k.id()));
        Files.writeString(theirs, "4242 1700000000000 elsewhere " + (System.currentTimeMillis() - 31_000) + "\n");   // that program stopped keeping it fresh
        assertEquals("", within(60, () -> IndexRewrites.awaitIdle(store, 60_000)));
        assertEquals(0, RemovePictureTest.storedRows(store.luceneDir(), k.id()));
    }

    @Test void aRoundThatCannotBeginWithinItsBoundEndsKeepingItsRecord(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex.INLINE_MOST_BYTES = 0;
        IndexRewrites.RETRY_MS = 50; IndexRewrites.ROUND_WAIT_MS = 1_000;   // ten minutes in the product
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Path theirs = IndexRewrites.dir(store).resolve(IndexRewrites.WAITING + "4242-1");
        Files.createDirectories(theirs.getParent());
        Files.writeString(theirs, "4242 1700000000000 elsewhere " + System.currentTimeMillis() + "\n");   // another program's removal, fresh for half a minute
        assertEquals("being_rewritten", new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false)).path("index_words").asText());
        assertEquals("the index could not be had in 1000 ms; another program was writing it, or acting on it", within(60, () -> IndexRewrites.awaitIdle(store, 60_000)));
        assertTrue(IndexRewrites.owed(store, k.id()), "its record stays for the next start or the next removal");
        Files.delete(theirs);
    }

    @Test void theCommandLineWaitsForTheRewriteAtMostItsBoundThenSaysItIsOwedAndEndsWithZero(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex.INLINE_MOST_BYTES = 0;
        LibrarianCli.AWAIT_REWRITE_MS = 1_000;   // ten minutes in the product
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        RemovePictureTest.oneSegmentOfMany(store);
        CountDownLatch release = new CountDownLatch(1);
        IndexRewrites.duringRewrite = () -> { try { release.await(120, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        Object[] r;
        try { r = within(60, () -> RemovePictureTest.cli(store, k.id())); }
        finally { release.countDown(); }
        String out = (String) r[1];
        assertEquals(0, r[0], out);
        assertTrue(out.contains("Its words are not out of the search index's files yet (it is still being written after 1 second); the library's service does it when it next starts, or the next removal does."), out);
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));
        assertEquals(0, RemovePictureTest.storedRows(store.luceneDir(), k.id()));
    }

    @Test void aKeepWaitingForTheIndexHoldsNoLockAndARemovalThenSaysTheIndexIsBusy(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept other = RemovePictureTest.keep(store, "Hollow Bay harbour", "harbour");
        byte[] bytes = ImagesTest.square("lighthouse");
        String name = Images.sha256(bytes).substring(0, 16) + ".png";
        AtomicReference<Object> kept = new AtomicReference<>();
        Thread keep;
        // the index's writer held, as a rebuild holds it for minutes
        try (Directory dir = LibrarianIndex.openDir(store.luceneDir()); IndexWriter held = new IndexWriter(dir, new IndexWriterConfig())) {
            keep = new Thread(() -> { try { kept.set(Images.keepBytes(store, bytes, "image/png", "Zatkin lighthouse at dusk", "The lighthouse.", "https://pictures.example/lighthouse.png", "", "", Map.of(), "Brave")); } catch (Exception e) { kept.set(e); } }, "a keep while the index is held");
            keep.setDaemon(true); keep.start();
            Path file = Images.imagesDir(store).resolve(name);
            for (int i = 0; i < 1200 && !Files.isRegularFile(file); i++) Thread.sleep(50);
            assertTrue(Files.isRegularFile(file), "the keep's file is written while the index is held");
            Path entry = null;
            for (int i = 0; i < 1200 && entry == null; i++) { entry = Images.onShelves(store).stream().filter(x -> x.file().endsWith(name)).map(Images.Shelved::raw).findFirst().orElse(null); if (entry == null) Thread.sleep(50); }
            assertNotNull(entry, "and its entry");
            assertTrue(keep.isAlive(), "the keep is still waiting for the index, for its row");
            assertTrue(within(10, () -> { try (Removal.Held free = Removal.take(store, 1_000)) { return free != null; } }), "while it waits it holds no lock: the removals' lock is free");
            AtomicReference<ObjectNode> waited = new AtomicReference<>();
            CountDownLatch atTheIndex = new CountDownLatch(1);
            Removal.beforeTheIndex = atTheIndex::countDown;
            Thread removal = new Thread(() -> { try { waited.set(new LibraryProtocol(store).remove(RemovePictureTest.ask(other.id(), false))); } catch (Exception e) { throw new RuntimeException(e); } }, "a removal waiting for the index");
            removal.setDaemon(true); removal.start();
            assertTrue(atTheIndex.await(60, TimeUnit.SECONDS), "the removal comes to its wait for the index");
            // within the five seconds the removal then waits for the index, the lock is had at once: it waits outside it
            assertTrue(within(30, () -> { try (Removal.Held free = Removal.take(store, 2_000)) { return free != null; } }), "and it waits outside the removals' lock: a keep meanwhile has it");
            removal.join(60_000);
            ObjectNode r = waited.get();
            assertEquals("index_busy", r.path("stopped").asText(), r.toString());
            assertEquals("The kept picture " + other.id() + " was not removed: the search index is being written by another program (a rebuild takes minutes), and nothing was done. Run the same call again later.", r.path("summary").asText());
        }
        keep.join(60_000);
        assertTrue(kept.get() instanceof Images.Kept, String.valueOf(kept.get()));
        assertTrue(RemovePictureTest.indexed(store, "Zatkin lighthouse", ((Images.Kept) kept.get()).id()), "its row is written once the index is let go");
    }

    @Test void aKeepThatCannotHaveTheLockSaysWhoHeldItOnlyWhenTheProgramKnows(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        RemovePictureTest.reportShows(store, k, "I-0001-the-lighthouse");
        List<ObjectNode> events = new ArrayList<>();
        RunPictures pictures = new RunPictures(store, l -> { }, (t, o) -> { if (t.equals("picture")) events.add(o); });
        // a removal of this program holds it
        CountDownLatch inside = new CountDownLatch(1), go = new CountDownLatch(1);
        Removal.insideTheLock = () -> { inside.countDown(); try { go.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        Thread a = new Thread(() -> { try { new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false)); } catch (Exception e) { throw new RuntimeException(e); } }, "a removal holding the lock");
        a.setDaemon(true); a.start();
        try {
            assertTrue(inside.await(30, TimeUnit.SECONDS));
            Images.Found f = new Images.Found("https://pictures.example/ferry.png", "https://pictures.example/ferry", "The ferry", "Brave", 0, 0, "");
            within(60, () -> pictures.keep(new Images.Judged(f, Images.Verdict.YES, "the ferry", "m", "a ferry"), new Images.Fetched(ImagesTest.square("ferry"), "image/png"), "the ferry", "asked"));
            assertEquals("kept without the removals' lock: a removal held the removals' lock for 5 seconds", events.get(0).path("removals_lock").asText());
        } finally { go.countDown(); Removal.insideTheLock = null; }
        a.join(30_000);
        // another program holds it (its lock on the lock's file): this program cannot tell what
        try (FileChannel ch = FileChannel.open(store.root().resolve("catalog").resolve(".lock-remove-picture"), StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock theirs = ch.lock()) {
            Images.Found g = new Images.Found("https://pictures.example/pier.png", "https://pictures.example/pier", "The pier", "Brave", 0, 0, "");
            within(60, () -> pictures.keep(new Images.Judged(g, Images.Verdict.YES, "the pier", "m", "a pier"), new Images.Fetched(ImagesTest.square("pier"), "image/png"), "the pier", "asked"));
            assertEquals("kept without the removals' lock: another program held the removals' lock for 5 seconds", events.get(1).path("removals_lock").asText());
        }
    }

    @Test void aCollectionsEntryWhoseRowCouldNotBeWrittenInTheCallIsWrittenByTheRewrite(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        RemovePictureCollectionTest stand = new RemovePictureCollectionTest();
        stand.tmp = tmp; stand.isolate();
        try {
            stand.collect(store, "J-0001", "https://a.example/kite.jpg", "Zatkin red kite over the harbour", false);
            String shelf = Collection.manifest(store, "J-0001").path("entry").asText();
            assertTrue(RemovePictureTest.indexed(store, "Zatkin", shelf));
            String address = "/images/collections/J-0001/" + RemovePictureCollectionTest.sha16() + ".jpg";
            ObjectNode r;
            // the index's writer held through the call: the picture is replaced, the entry's file written, its row left to the rewrite
            try (Directory dir = LibrarianIndex.openDir(store.luceneDir()); IndexWriter held = new IndexWriter(dir, new IndexWriterConfig())) {
                r = within(60, () -> new LibraryProtocol(store).remove(RemovePictureTest.ask(address, false)));
            }
            assertTrue(r.path("finished").asBoolean(), r.toString());
            assertEquals("being_rewritten", r.path("index_words").asText());
            assertTrue(IndexRewrites.owed(store, shelf) && IndexRewrites.reindexOwed(store, shelf), "its record asks for its row from its file");
            assertFalse(Files.readString(store.rawDir().resolve(shelf)).contains("Zatkin"), "the entry's file holds none of it");
            IndexRewrites.kick(store);
            assertEquals("", within(60, () -> IndexRewrites.awaitIdle(store, 60_000)));
            assertFalse(RemovePictureTest.indexed(store, "Zatkin", shelf), "the rewrite wrote its row from its file");
            assertFalse(IndexRewrites.owed(store, shelf));
        } finally { stand.restore(); }
    }

    /**
     * Moved from {@link RemovePictureTest} (2026-12-07): these name this live process by its id, for a lease of a live service and for a
     * hold of a live process, which the tiers' rule counts among the tests that start a program.
     */
    @Test void aRunOfALiveServiceIsGoingAndAHoldWithoutARealStartHoldsNothing(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibraryProtocol p = new LibraryProtocol(store);
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Path active = store.root().resolve("catalog").resolve("jobs").resolve("active"); Files.createDirectories(active);
        Files.writeString(active.resolve("J-0007.json"), "{\"job_id\":\"J-0007\",\"kind\":\"research\",\"state\":\"running\"}");
        Path trace = RunTrace.fileFor(store, "J-0007"); Files.createDirectories(trace.getParent());
        Files.writeString(trace, "{\"capture\":\"picture\",\"kept\":\"" + k.id() + "\"}\n");
        // a live service's lease, which is the library's own test of a job that is going
        Path lease = Lease.file(store);
        Files.writeString(lease, ProcessHandle.current().pid() + "\t" + Lease.hostName() + "\t" + Instant.now().plusSeconds(300) + "\n");
        assertTrue(p.remove(RemovePictureTest.ask(k.id(), true)).path("plan").asText().contains(": it is shown in the run J-0007, which is still going;"), "a live service: the run is going");
        Files.delete(active.resolve("J-0007.json")); Files.delete(lease);
        // a hold that gives no real start time holds nothing, though its process number is this live process's
        Path holds = PictureStamps.holdsDir(store); Files.createDirectories(holds);
        long me = ProcessHandle.current().pid();
        Path hold = holds.resolve("run-" + me + "-" + System.currentTimeMillis() + "-1.txt");
        Files.writeString(hold, "pid " + me + " 0 " + Lease.hostName().replaceAll("\\s+", "_") + "\n" + k.id() + "\n");
        assertTrue(p.remove(RemovePictureTest.ask(k.id(), true)).path("plan").asText().startsWith("Delete "), "start 0: holds nothing");
        // the control: the same hold with this process's real start time holds it
        long start = ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
        assumeTrue(start > 0, "the system gives this process's start time");
        Files.writeString(hold, "pid " + me + " " + start + " " + Lease.hostName().replaceAll("\\s+", "_") + "\n" + k.id() + "\n");
        assertTrue(p.remove(RemovePictureTest.ask(k.id(), true)).path("plan").asText().contains(": it is shown in a run that is still going (started "), "a real start: it holds");
    }

    @Test void theMarkersBeatGoesOnAfterAnythingThrownInOneRound(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        AtomicInteger thrown = new AtomicInteger();
        IndexRewrites.beatHook = p -> { if (thrown.getAndIncrement() == 0) throw new IllegalStateException("one beat that fails"); };
        CountDownLatch inside = new CountDownLatch(1), go = new CountDownLatch(1);
        Removal.insideTheLock = () -> { inside.countDown(); try { go.await(120, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        Thread a = new Thread(() -> { try { new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false)); } catch (Exception e) { throw new RuntimeException(e); } }, "a removal held");
        a.setDaemon(true); a.start();
        try {
            assertTrue(inside.await(30, TimeUnit.SECONDS));
            Path marker;
            try (var l = Files.list(IndexRewrites.dir(store))) { marker = l.filter(f -> f.getFileName().toString().startsWith(IndexRewrites.WAITING)).findFirst().orElseThrow(); }
            for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60); thrown.get() < 1 && System.nanoTime() < until; ) Thread.sleep(50);
            assertTrue(thrown.get() >= 1, "a beat threw");
            String after = Files.readString(marker).strip();
            for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60); Files.readString(marker).strip().equals(after) && System.nanoTime() < until; ) Thread.sleep(100);
            assertNotEquals(after, Files.readString(marker).strip(), "the marker is written again after the beat that threw");
            assertTrue(IndexRewrites.alive(marker));
        } finally { go.countDown(); Removal.insideTheLock = null; }
        a.join(60_000);
    }

    @Test void aRemovalHeldPastHalfAMinuteAndFinishedMeanwhileSaysSoWhenItWakes(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");   // planned as a deletion
        CountDownLatch named = new CountDownLatch(1), wake = new CountDownLatch(1);
        // held after it is named and before its row goes, as a stopped process is; only this call's own thread
        Removal.beforeTheIndex = () -> {
            if (!Thread.currentThread().getName().equals("a removal held")) return;
            named.countDown();
            try { wake.await(120, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        AtomicReference<ObjectNode> woken = new AtomicReference<>();
        Thread a = new Thread(() -> { try { woken.set(new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false))); } catch (Exception e) { throw new RuntimeException(e); } }, "a removal held");
        a.setDaemon(true); a.start();
        try {
            assertTrue(named.await(30, TimeUnit.SECONDS));
            Path held;
            try (var l = Files.list(IndexRewrites.dir(store))) { held = l.filter(x -> x.getFileName().toString().startsWith(IndexRewrites.WAITING)).findFirst().orElseThrow(); }
            // its marker not written again, as a stopped process's is not, and last written a minute ago
            IndexRewrites.beatHook = p -> { if (p.equals(held)) throw new IllegalStateException("this process is stopped"); };
            String[] w = Files.readString(held).strip().split(" ");
            for (long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60); !IndexRewrites.cut(store, k.id()) && System.nanoTime() < until; Thread.sleep(50))
                Files.writeString(held, w[0] + " " + w[1] + " " + w[2] + " " + (System.currentTimeMillis() - 60_000) + "\n");
            assertTrue(IndexRewrites.cut(store, k.id()));
            IndexRewrites.resume(store);   // a service's start
            assertEquals("", within(60, () -> IndexRewrites.awaitIdle(store, 60_000)));
            assertTrue(Files.readString(k.raw()).contains("kind: " + Images.REMOVED_KIND), "finished as a replacement");
            assertTrue(IndexRewrites.taken(held), "its marker set aside as taken over");
        } finally { wake.countDown(); }
        a.join(60_000);
        assertFalse(a.isAlive());
        try (var l = Files.list(IndexRewrites.dir(store))) { assertEquals(List.of(), l.map(x -> x.getFileName().toString()).filter(x -> !x.endsWith(IndexRewrites.OWED)).toList(), "no marker left"); }
        assertEquals("finished_elsewhere", woken.get().path("stopped").asText(), woken.get().toString());
        assertEquals("The kept picture " + k.id() + " was replaced by an \"Image removed\" picture while this call was held: held more than half a minute, this removal was taken for one that had stopped, and the library finished it as a replacement. Nothing was left to do.", woken.get().path("summary").asText());
        assertTrue(woken.get().path("finished").asBoolean());
    }

    @Test void aRemovalCutByTheLockAfterItsRowSaysTheSameCallAndTheNextStartFinishIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        // once the removal is outside the lock with its row, another thread takes the lock and holds it past the removal's five seconds
        CountDownLatch taken = new CountDownLatch(1), letGo = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try (Removal.Held h = Removal.take(store, 30_000)) { taken.countDown(); letGo.await(120, TimeUnit.SECONDS); }
            catch (Exception e) { throw new RuntimeException(e); }
        }, "the lock taken meanwhile");
        holder.setDaemon(true);
        Removal.beforeTheIndex = () -> { holder.start(); try { taken.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        ObjectNode r;
        try { r = within(60, () -> new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false))); }
        finally { letGo.countDown(); Removal.beforeTheIndex = null; }
        holder.join(30_000);
        assertFalse(r.path("finished").asBoolean(true), r.toString());
        assertTrue(r.path("summary").asText().contains("Not done: its file and its entry on the shelves (another removal was running in this library, or a picture was being kept). The same call finishes it, and so does the library's next start, as a replacement by an \"Image removed\" picture."), r.path("summary").asText());
        ObjectNode again = new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false));
        assertTrue(again.path("replaced").asBoolean() && again.path("finished").asBoolean(), "the same call finishes it, as a replacement: " + again);
    }
}
