package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Keys;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.OnDisk;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;
import org.researchzosho.librarian.dna.Dna;
import org.researchzosho.librarian.dna.Labels;
import org.researchzosho.librarian.dna.Prefs;
import org.researchzosho.tools.Recalls;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.Layer;
import org.researchzosho.files.LibraryKey;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An account's library encrypted from its birth, through the service's real surfaces (stage 3), with its libraries as real processes:
 * its key wrapped in the store under a master key of the test's, handed to its process on its input; a research run on stand-ins and a
 * search; its copy, a move, sleep and wake, its archive taken home and read back plain; then the account removed, and no copy of its folder
 * readable, and a copy of the store taken after holds neither its key nor its wrapped key. On the way: no key or wrapped key in any process's
 * command line, the library's environment, its log or the audit log, and its input empty once it has its key. And a master key that is not
 * the right one changes nothing: the right one put back opens it again.
 */
class EncryptedServiceTest {
    static final ObjectMapper M = new ObjectMapper();
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    long lease = Node.LEASE_MS, renew = Node.RENEW_MS, soon = Node.DUE_SOON_MS;
    StandInModel model; AccountStore store; AccountService svc; volatile Node node; Path root;
    @TempDir Path tmp;

    /** The accounts mode runs on Linux alone in this release: elsewhere the service and its machines refuse to start, and say so. */
    @BeforeEach void onLinuxAlone() { String not = AccountsCli.notHere(System.getProperty("os.name", "")); Assumptions.assumeTrue(not == null, not); }

    void start() throws Exception {
        Node.LEASE_MS = 4_000; Node.RENEW_MS = 250; Node.SLEEP_AFTER_MS = 0L; Node.DUE_SOON_MS = 0;
        model = new StandInModel();
        Config.set("RESEARCHZOSHO_DRIVE", model.url()); Config.set("RESEARCHZOSHO_MODEL", "stand-in"); Config.set(Scheduler.NIGHTS, "off");
        Config.set(OwnKeys.FILE, tmp.resolve("own-keys").resolve("own.key").toString());
        root = tmp.resolve("accounts");
        Config.set(AccountService.ROOT, root.toString());
        Config.set(LibraryPlaces.COPIES, tmp.resolve("copies").toString());
        // the run's state is asked ten times a second, as a program on a public service may not: the account's limit (120 a minute, 30 at
        // once) was spent after some four seconds of a run, and its refusal read as no state. The limits are RateLimitsTest's
        Config.set(RateLimits.Limit.API.setting(), "off");
        LiveKeys.on(tmp);   // accounts_encryption required, the master key made where accounts_master_key_file says
        store = AccountStore.open(root.resolve("accounts.db").toString());
        store.setCap("*", Caps.JOBS_AT_ONCE, -1);
        svc = AccountService.start(store, "127.0.0.1", 0, self -> node = new Node(store, self, new ChildLibraries(store, self), "node_test", root));
        node.start();
    }

    @AfterEach void stop() throws Exception {
        try { if (svc != null) svc.stop(); if (store != null) store.close(); if (model != null) model.close(); }
        finally {
            Node.LEASE_MS = lease; Node.RENEW_MS = renew; Node.SLEEP_AFTER_MS = null; Node.DUE_SOON_MS = soon;
            for (String k : List.of("RESEARCHZOSHO_DRIVE", "RESEARCHZOSHO_MODEL", Scheduler.NIGHTS, OwnKeys.FILE, AccountService.ROOT, LibraryPlaces.COPIES, RateLimits.Limit.API.setting())) Config.set(k, "");
            LiveKeys.off();
            OwnKeys.forget(); LibraryKeys.forget();
        }
    }

    /** Every answer the service gave in this test, looked at for a key's form at its end. */
    final List<String> answers = new ArrayList<>();

    HttpResponse<String> api(String key, String path, String body) throws Exception {
        HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Authorization", "Bearer " + key).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        synchronized (answers) { answers.add(r.body()); }
        return r;
    }
    /** The service's last answer to a look at a run's state, whole (its status and its body): what a wait that gives up says it saw. */
    volatile String looked = "";

    /** A run's state as the service answers it; "" for an answer that is not a run's (a refusal, an error), which {@link #looked} keeps. */
    String state(String key, String job) {
        try {
            HttpResponse<String> r = api(key, "/v1/job", "{\"job_id\":\"" + job + "\"}");
            looked = r.statusCode() + " " + r.body();
            return M.readTree(r.body()).path("job").path("state").asText();
        } catch (Exception e) { looked = e.toString(); return ""; }
    }

    static void until(String what, long ms, BooleanSupplier is) throws InterruptedException { until(what, ms, is, () -> ""); }

    /** Waits for {@code is}, at most {@code ms}; when it gives up it says what it waited for and, from {@code seen}, what it last saw. */
    static void until(String what, long ms, BooleanSupplier is, Supplier<String> seen) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!is.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < end, () -> "within " + ms + " ms: " + what + (seen.get().isEmpty() ? "" : "; the last answer: " + seen.get()));
            Thread.sleep(100);
        }
    }

    /** Every form a key's bytes or a wrapped key's could take in a text: hex, base64 and base64url, whole. */
    static List<String> forms(byte[]... secrets) {
        List<String> out = new ArrayList<>();
        for (byte[] b : secrets) {
            out.add(HexFormat.of().formatHex(b)); out.add(HexFormat.of().withUpperCase().formatHex(b));
            out.add(Base64.getEncoder().encodeToString(b)); out.add(Base64.getUrlEncoder().withoutPadding().encodeToString(b));
        }
        return out;
    }

    /** Whether any file under {@code dir} (as it lies) holds any of {@code words}, in its bytes. */
    static List<String> holding(Path dir, List<String> words) throws IOException {
        List<String> found = new ArrayList<>();
        if (!Files.exists(dir)) return found;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.toList()) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                String text;
                try (InputStream in = new FileInputStream(OnDisk.file(p))) { text = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1); }   // the bytes on the disk, by java.io
                for (String w : words) if (text.contains(w)) found.add(dir.relativize(p) + " holds " + (w.length() > 12 ? "a key's form" : w));
            }
        }
        return found;
    }

    /** Whether this machine keeps its processes in /proc (Linux): their environments and their inputs are looked at there. */
    static boolean proc() { return Files.isDirectory(Path.of("/proc", "self")); }

    /** A process's command line as the system keeps it (its words, by the null byte between them); "" when it is gone or not ours to read. */
    static String commandLine(long pid) {
        if (!proc()) return ProcessHandle.of(pid).flatMap(h -> h.info().commandLine()).orElse("");   // macOS: as the system tells it
        try { return new String(Files.readAllBytes(Path.of("/proc", String.valueOf(pid), "cmdline")), StandardCharsets.UTF_8).replace('\0', ' '); }
        catch (IOException | RuntimeException e) { return ""; }
    }

    /** The library's process: the one started with this library's id. */
    static ProcessHandle libraryProcess(String id) {
        return ProcessHandle.allProcesses().filter(p -> { String l = commandLine(p.pid()); return l.contains(" --library-id " + id) && l.contains(" serve "); }).findFirst().orElse(null);
    }

    /** A copy of an SQLite store as a backup takes one: the file and its write-ahead log beside it. */
    static byte[] storeBytes(Path db) throws IOException {
        byte[] a = Files.readAllBytes(db);
        Path wal = db.resolveSibling(db.getFileName() + "-wal");
        byte[] b = Files.exists(wal) ? Files.readAllBytes(wal) : new byte[0];
        byte[] all = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }

    static boolean holds(byte[] hay, byte[] needle) {
        outer: for (int i = 0; i + needle.length <= hay.length; i++) { for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer; return true; }
        return false;
    }

    @Test
    void anAccountsLibraryIsEncryptedFromItsBirthWorksOnEveryRoadAndNoCopyOfItIsReadAfterTheAccountIsRemoved() throws Exception {
        start();
        AccountService.Made ann = AccountService.newAccount(store, root, "Ann Example", "", false, "the test");
        AccountStore.Library lib = ann.library();
        String id = lib.id(), key = store.mintKey(ann.account().id(), id, "write", "the test").secret();
        // encrypted from its birth: its key wrapped in the store, its folder's record names that key
        AccountStore.WrappedKey w = store.libraryKey(id);
        assertNotNull(w);
        RootRecord r = Keys.recordOf(LibraryPlaces.library(lib));
        assertEquals(RootRecord.SERVICE, r.holder()); assertEquals(id, r.id()); assertEquals(MasterKey.keyIdOf(w.wrapped()), r.keyIdHex());
        byte[] lk = LibraryKeys.unwrapped(store, id);
        List<String> keyForms = forms(lk, w.wrapped());
        byte[] lkBytes = lk.clone(), wrappedBytes = w.wrapped();
        Arrays.fill(lk, (byte) 0);

        // started with its key on its input: a research run on stand-ins, and a search
        assertEquals(200, api(key, "/v1/status", "{}").statusCode());
        String job = M.readTree(api(key, "/v1/research", "{\"question\":\"When was the lighthouse of the harbour first lit?\"}").body()).path("job_id").asText();
        String[] ended = {""};   // the state the wait ended on: the run's end is read once, by the wait
        until("the run finished", 300_000, () -> { ended[0] = state(key, job); return ended[0].equals("done") || ended[0].equals("failed"); }, () -> looked);
        assertEquals("done", ended[0], () -> "the service's last answer: " + looked);
        // what the run kept (with no web here it fetched no sources, so its question waits among the open ones), read back through the
        // service from the library's encrypted folder; and a search through its encrypted index answers
        HttpResponse<String> open = api(key, "/v1/frontier", "{}");
        assertEquals(200, open.statusCode(), open.body());
        assertTrue(open.body().contains("lighthouse"), "read whole, in the clear, through the service: " + open.body());
        HttpResponse<String> searched = api(key, "/v1/search", "{\"query\":\"lighthouse harbour\"}");
        assertEquals(200, searched.statusCode(), searched.body());

        // its process: no key in any command line here, nor in its environment; its input empty once its key was read
        ProcessHandle child = libraryProcess(id);
        assertNotNull(child, "the library runs as a process of its own");
        for (ProcessHandle p : ProcessHandle.allProcesses().toList()) {
            String line = commandLine(p.pid());
            for (String f : keyForms) assertFalse(line.contains(f), "a process's command line holds a key's form: " + p.pid());
        }
        assertTrue(commandLine(child.pid()).contains(" --key stdin"), "its key came on its input; its command line names the road, not the key");
        if (proc()) {   // where the system shows a process's environment and its input (Linux)
            String env = new String(Files.readAllBytes(Path.of("/proc", String.valueOf(child.pid()), "environ")), StandardCharsets.ISO_8859_1);
            for (String f : keyForms) assertFalse(env.contains(f), "the library's environment holds a key's form");
            // what a program the library runs would find on that input: nothing, its end reached (bounded: a test of the program, not of time)
            CompletableFuture<Integer> read = CompletableFuture.supplyAsync(() -> { try (InputStream in = Files.newInputStream(Path.of("/proc", String.valueOf(child.pid()), "fd", "0"))) { return in.read(); } catch (IOException e) { return -2; } });
            assertEquals(-1, read.get(30, TimeUnit.SECONDS), "the library's input is at its end: the hand-over was read whole, and nothing is left for a program it starts");
        }

        Path folder = LibraryPlaces.folder(lib);
        // the folder on disk holds none of its words in the clear (its library, its home's parts), nor does its log; each part's own writes
        // under the library's key: aLibrarysProcessKeepsEveryPartOfItsHomeUnderTheLibrarysKey
        List<String> words = List.of("lighthouse", "harbour");
        assertEquals(List.of(), holding(LibraryPlaces.library(folder), words));
        for (String part : List.of("recalls", "prefs", "dna", "shelf", "spellings")) assertEquals(List.of(), holding(LibraryPlaces.home(folder).resolve(part), words));
        assertEquals(List.of(), holding(folder, keyForms), "no key's form in any file of its folder, its log and its clear home among them");
        String log = Files.exists(LibraryPlaces.log(folder)) ? Files.readString(LibraryPlaces.log(folder)) : "";
        assertFalse(log.contains("lighthouse"), "its log keeps no word of the person's (log_words unset)");
        for (AccountStore.Audit a : store.audits(ann.account().id(), 0, 1000)) for (String f : keyForms) assertFalse(a.detail().contains(f), "the audit log holds a key's form");

        // its copy: the files as they lie, its record with them, none of its words
        new LibraryPlaces(store).bringUp(lib, store.placement(id).epoch(), false);
        Path files = LibraryPlaces.copy(id).resolve("files");
        assertTrue(OnDisk.file(files.resolve("library").resolve(RootRecord.NAME)).isFile(), "the copy holds the record");
        assertEquals(List.of(), holding(files, words));

        // moved to another root by the command while it runs, served from there; asleep, and awake again at the next request
        Path other = tmp.resolve("second-disk");
        AccountsCliTest.Ran moved = AccountsCliTest.run("move", lib.name(), other.toString());
        assertEquals(0, moved.code(), moved.err());
        assertEquals(200, api(key, "/v1/status", "{}").statusCode());
        lib = store.library(id);
        Node.SLEEP_AFTER_MS = 1_000L;
        until("asleep", 30_000, () -> !node.awake(id));
        Node.SLEEP_AFTER_MS = 0L;
        assertEquals(200, api(key, "/v1/status", "{}").statusCode());
        assertTrue(node.awake(id));

        // its archive taken home is plain, and reads back as a library of one's own
        HttpResponse<byte[]> archive = c.send(HttpRequest.newBuilder(URI.create(svc.url() + AccountService.ARCHIVE)).header("Authorization", "Bearer " + key).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, archive.statusCode());
        Path zip = Files.write(tmp.resolve("taken-home" + LibraryArchive.SUFFIX), archive.body());
        boolean clear = false;
        try (ZipInputStream z = new ZipInputStream(Files.newInputStream(zip))) { for (ZipEntry e; (e = z.getNextEntry()) != null; ) if (new String(z.readAllBytes(), StandardCharsets.UTF_8).contains("lighthouse")) clear = true; }
        assertTrue(clear, "the archive taken home is plain");
        LibraryArchive.Unpacked home = LibraryArchive.unpack(zip, tmp.resolve("at-home"));
        assertEquals(id, new LibraryStore(home.folder()).identity().id());

        // a copy of its folder as it lies, as a disk's backup holds it; then the account removed: its key first, then its folder and copy
        Path kept = tmp.resolve("kept-folder");
        LibraryPlaces.copyTree(LibraryPlaces.folder(lib), kept, rel -> true);
        AccountsCliTest.Ran removed = AccountsCliTest.run("remove", "Ann Example");
        assertEquals(0, removed.code(), removed.err());
        assertNull(store.libraryKey(id), "its key is gone from the store");
        assertFalse(Files.exists(LibraryPlaces.folder(lib)));
        assertFalse(Files.exists(LibraryPlaces.copy(id)));
        String said = LibraryKeysTest.unreadable(() -> new LibraryStore(LibraryPlaces.library(kept)).identity());
        assertEquals("The library " + id + " at " + LibraryPlaces.library(kept).toAbsolutePath().normalize() + " is encrypted, and no account service here keeps its key (it was removed, or the folder belongs to another service), so nothing in it was read.", said);
        // a copy of the store taken now holds neither its key nor its wrapped key, in any form
        byte[] after = storeBytes(root.resolve("accounts.db"));
        for (byte[] b : List.of(lkBytes, wrappedBytes)) assertFalse(holds(after, b), "a copy of the store after the removal holds a key's bytes");
        for (String f : keyForms) assertFalse(holds(after, f.getBytes(StandardCharsets.US_ASCII)), "a copy of the store after the removal holds a key's form");
        // and no answer of the service's, the archive taken home among them, held one
        synchronized (answers) { for (String a : answers) for (String f : keyForms) assertFalse(a.contains(f), "an answer of the service holds a key's form"); }
        for (byte[] b : List.of(lkBytes, wrappedBytes)) assertFalse(holds(archive.body(), b), "the archive taken home holds a key's bytes");
        for (String f : keyForms) assertFalse(holds(archive.body(), f.getBytes(StandardCharsets.US_ASCII)), "the archive taken home holds a key's form");
        Arrays.fill(lkBytes, (byte) 0);
    }

    /**
     * A library's process takes its key as serve --key does, and every part of its home it writes is under that key, held by the service
     * for that library: its person's preference, the DNA store, the shelf's authors, a recall feed, the person's spellings, a video's frame,
     * a video's caption track, a video's small picture and its first storyboard sheet, each written and read back by the road its feature uses. (Under a service the owner's own writes are not the account's to make, and
     * the others come from the web or by hand, so they are written here in the process itself.)
     */
    @Test
    void aLibrarysProcessKeepsEveryPartOfItsHomeUnderTheLibrarysKey() throws Exception {
        String homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("library-home").toString());   // the library's home, as its process has it
        Config.invalidate(); NameSpellings.forget();
        try {
            String id = LibraryStore.newId();
            byte[] keyBytes = Keys.newKeyBytes();
            String keyId = new LibraryKey(keyBytes.clone()).idHex();
            ByteArrayInputStream input = new ByteArrayInputStream(KeyFile.handOver(keyBytes));
            Path folder = tmp.resolve("the library's folder");   // as its service made it: the service's record of this very key
            Keys.record(folder, new LibraryKey(keyBytes.clone()), RootRecord.SERVICE, id, Layer.LIBRARY);
            Arrays.fill(keyBytes, (byte) 0);
            LibrarianCli.takeKey("stdin", id, "the service", null, input, folder);
            assertEquals(0, input.available(), "the hand-over read whole");
            Prefs.load(Dna.BOOK).set("words", "histories of a lighthouse", "the test");
            ObjectNode doc = Dna.fresh(Dna.BOOK, "title:the-harbour-lighthouse-keeper", M.createObjectNode().put("title", "The harbour lighthouse keeper"));
            doc.putObject("labelled").put("version", Labels.VERSION).put("windows", 1);
            Dna.write(doc);
            Files.createDirectories(ShelfAuthors.dir());
            Files.writeString(ShelfAuthors.file("the-lighthouse-keeper"), "{\"author\":\"The lighthouse keeper\",\"fetchedAt\":" + System.currentTimeMillis() + ",\"works\":[]}");
            Files.createDirectories(Recalls.dir());
            Files.writeString(Recalls.dir().resolve("cpsc.jsonl"), "{\"title\":\"a lighthouse lamp that overheats\"}\n");
            Path spellings = Layer.part(Config.home().resolve("spellings"), "spellings");
            Files.createDirectories(spellings);
            Files.writeString(spellings.resolve("xq.txt"), "name: Lighthouse speech\nfold ae: e\n");
            Path frames = VideoRecall.framesOf("harbourvideo");
            Files.createDirectories(frames);
            Files.write(frames.resolve("t-12.jpg"), "a lighthouse at night".getBytes(StandardCharsets.UTF_8));
            Video.keepCaption("harbourvide", "en", "{\"events\":[{\"tStartMs\":12000,\"segs\":[{\"utf8\":\"the lighthouse at night\"}]}]}");
            byte[] small = ("a small picture of a lighthouse at night, " + "and the harbour below it ".repeat(4)).getBytes(StandardCharsets.UTF_8);
            Sift.Pictures picturesWas = Sift.PICTURES;
            long paceWas = Sift.paceMs;
            Sift.PICTURES = url -> small; Sift.paceMs = 0;
            try { assertArrayEquals(small, Sift.thumbnail("harbourvide")); } finally { Sift.PICTURES = picturesWas; Sift.paceMs = paceWas; }
            Sift.keepFirstSheet("harbourvide", new Sift.FirstSheet(2, 2, 5, 30, VideoRecallTest.webp("the lighthouse at night, its first sheet".getBytes(StandardCharsets.UTF_8))));
            // read back by each feature
            assertEquals("histories of a lighthouse", Prefs.load(Dna.BOOK).of("words").get(0).value());
            assertNotNull(Dna.read(Dna.BOOK, "title:the-harbour-lighthouse-keeper"));
            assertNotNull(ShelfAuthors.cached("the-lighthouse-keeper"));
            assertEquals(1, Recalls.count("cpsc"));
            NameSpellings.forget();
            assertTrue(NameSpellings.all().stream().anyMatch(l -> l.code().equals("xq")));
            assertNotNull(VideoRecall.frameAt("harbourvideo", 12, false));
            assertTrue(Files.readString(Video.keptCaption("harbourvide", "en")).contains("the lighthouse at night"));
            Sift.PICTURES = url -> { throw new IOException("no second fetch in this test"); };
            try { assertArrayEquals(small, Sift.thumbnail("harbourvide")); } finally { Sift.PICTURES = picturesWas; }
            assertTrue(new String(Files.readAllBytes(Sift.keptFirstSheet("harbourvide")), StandardCharsets.UTF_8).contains("its first sheet"));
            // each part: under the library's key, which the service holds for it; none of its words on the disk
            for (Path part : List.of(Prefs.dir(), Dna.dir(), ShelfAuthors.dir().getParent(), Recalls.dir(), spellings, frames.getParent(), Video.captionsDir(), Sift.thumbFile("harbourvide").getParent(), Storyboards.dir(VideoRecall.work(), "harbourvide").getParent())) {
                RootRecord r = Keys.recordOf(part);
                assertNotNull(r, part + " is encrypted");
                assertEquals(RootRecord.SERVICE, r.holder(), part + ": its key held by the service");
                assertEquals(id, r.id(), part + ": for this library");
                assertEquals(keyId, r.keyIdHex(), part + ": under the library's own key");
                assertEquals(List.of(), holding(Layer.asItLies(part), List.of("lighthouse", "harbour")), part + ": no word of the person's on the disk");
            }
        } finally {
            System.setProperty("user.home", homeWas);
            Config.invalidate(); NameSpellings.forget(); Keys.noHome();
        }
    }

    /** What lies in a folder as it lies: each file's place, size and time. */
    static List<String> asItLies(Path folder) throws IOException {
        try (Stream<Path> s = Files.walk(OnDisk.file(folder).toPath())) {
            return s.map(p -> { try { BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); return p + " " + a.size() + " " + a.lastModifiedTime().toMillis(); } catch (IOException e) { return p + " gone"; } }).sorted().toList();
        }
    }

    @Test
    void aMasterKeyThatIsNotTheRightOneChangesNothingAndTheRightOnePutBackOpensItAgain() throws Exception {
        start();
        AccountService.Made ann = AccountService.newAccount(store, root, "Ann Example", "", false, "the test");
        AccountStore.Library lib = ann.library();
        String id = lib.id(), key = store.mintKey(ann.account().id(), id, "write", "the test").secret();
        assertEquals(200, api(key, "/v1/status", "{}").statusCode());
        // asked until it is taken: the service counts the request it has just answered until a moment after its answer is out, and a
        // library with a request open is not put to sleep (nothing else puts this one to sleep: SLEEP_AFTER_MS is 0)
        until("asleep", 30_000, () -> node.sleep(id, "the test") || !node.awake(id));
        byte[] wrapped = store.libraryKey(id).wrapped();
        List<String> before = asItLies(LibraryPlaces.folder(lib));
        Path master = LibraryKeys.masterFile(), right = Files.move(master, tmp.resolve("the-right-master.key"));
        // another master key where the right one was
        MasterKey.make(master);
        LibraryKeys.forget();
        HttpResponse<String> wrong = api(key, "/v1/status", "{}");
        assertEquals(503, wrong.statusCode(), wrong.body());
        assertEquals(LibraryKeys.CANNOT_OPEN, M.readTree(wrong.body()).path("error").path("message").asText(), "the person is told it cannot be opened, with no path of the machine");
        // none at all
        Files.delete(master);
        LibraryKeys.forget();
        HttpResponse<String> none = api(key, "/v1/status", "{}");
        assertEquals(503, none.statusCode(), none.body());
        assertEquals(LibraryKeys.CANNOT_OPEN, M.readTree(none.body()).path("error").path("message").asText());
        // nothing was changed: its row, its folder, no key made for it, nothing set aside
        assertArrayEquals(wrapped, store.libraryKey(id).wrapped());
        assertEquals(1, store.libraryKeys().size());
        assertEquals(before, asItLies(LibraryPlaces.folder(lib)));
        assertTrue(store.asides(id).isEmpty());
        assertEquals("active", store.library(id).state());
        // the right one put back: it opens, as it was
        Files.move(right, master);
        LibraryKeys.forget();
        assertEquals(200, api(key, "/v1/status", "{}").statusCode());
    }
}
