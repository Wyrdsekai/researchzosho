package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.DiskNames;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.OnDisk;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;
import org.researchzosho.tools.VideoDetailsTool;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The keys' roads that need no process of their own (stage 3): a library's key made once whatever makes it at once, a new master key
 * wrapping every key again, a library removed for good losing its key before its files and a crash in between, a person's library taken
 * in and let go with its key file and the sentences said of it, a person's command with its key file present, absent and wrong, and
 * what lies beside an encrypted library: its backup as it lies, no vault, no word in the logs, not read as a person's notes.
 */
class LibraryKeysTest {
    @TempDir Path tmp;
    Path root;

    @BeforeEach void keys() throws IOException {
        root = tmp.resolve("accounts");
        Config.set(AccountService.ROOT, root.toString());
        LiveKeys.on(tmp);   // accounts_encryption required: new libraries are made encrypted
    }

    @AfterEach void back() throws IOException {
        LiveKeys.off();
        Config.set(AccountService.ROOT, ""); Config.set("RESEARCHZOSHO_LIBRARY", ""); Config.set(LogWords.SETTING, "");
        LibraryKeys.forget();
    }

    AccountStore.Library library(AccountStore store, String name) throws IOException { return AccountService.newAccount(store, root, name, "", false, "the test").library(); }

    interface Look { void run() throws Exception; }

    /** What a look into a folder that cannot be read says: a checked or (for a look that answers yes or no) an unchecked sentence. */
    static String unreadable(Look l) {
        try { l.run(); } catch (IOException | UncheckedIOException e) { return e.getMessage(); } catch (Exception e) { throw new AssertionError(e); }
        throw new AssertionError("it was read");
    }

    /** A copy of an SQLite store as a backup takes one: the file and its write-ahead log beside it (rows not yet checkpointed live there). */
    static Path copyOfStore(Path db, Path to) throws IOException {
        Files.copy(db, to);
        Path wal = db.resolveSibling(db.getFileName() + "-wal");
        if (Files.exists(wal)) Files.copy(wal, to.resolveSibling(to.getFileName() + "-wal"));
        return to;
    }

    @Test
    void aLibrarysKeyIsMadeOnceWhateverMakesItAtOnce() throws Exception {
        Path db = root.resolve("accounts.db");
        try (AccountStore one = AccountStore.open(db.toString()); AccountStore two = AccountStore.open(db.toString())) {
            String id = LibraryStore.newId();
            Path lib = Files.createDirectories(tmp.resolve("a-library"));
            CyclicBarrier together = new CyclicBarrier(8);
            List<Thread> makers = new ArrayList<>();
            Set<String> made = Collections.synchronizedSet(new HashSet<>());
            List<Throwable> failed = Collections.synchronizedList(new ArrayList<>());
            for (int i = 0; i < 8; i++) {
                AccountStore s = i % 2 == 0 ? one : two;   // two connections, as two processes of one service have
                Thread t = new Thread(() -> { try { together.await(); made.add(LibraryKeys.make(s, id, "A library", lib).idHex()); } catch (Throwable e) { failed.add(e); } });
                makers.add(t); t.start();
            }
            for (Thread t : makers) t.join();
            assertEquals(List.of(), failed);
            assertEquals(1, made.size(), "one key for the library, whoever made it");
            assertEquals(1, one.libraryKeys().size());
            RootRecord r = Keys.recordOf(lib);
            assertEquals(made.iterator().next(), r.keyIdHex(), "the folder's record names the store's key");
            assertEquals(MasterKey.keyIdOf(one.libraryKey(id).wrapped()), r.keyIdHex());
            assertEquals(RootRecord.SERVICE, r.holder()); assertEquals(id, r.id());
        }
    }

    @Test
    void aNewMasterKeyWrapsEveryKeyAgainAndOnlyTheOldOneOpensAnOlderCopyOfTheStore() throws Exception {
        Path db = root.resolve("accounts.db");
        try (AccountStore store = AccountStore.open(db.toString())) {
            AccountStore.Library ann = library(store, "Ann Example"), bo = library(store, "Bo Example");
            Files.writeString(new LibraryStore(LibraryPlaces.library(ann)).rawDir().resolve("harbour.md"), "The harbour was built in stages.\n");
            Path before = copyOfStore(db, tmp.resolve("store-before.db"));
            MasterKey old = MasterKey.read(LibraryKeys.masterFile());
            Path newer = tmp.resolve("service").resolve("accounts-master.key.new");
            MasterKey.make(newer);
            MasterKey next = MasterKey.read(newer);
            int[] done = {0};
            assertEquals(List.of(), LibraryKeys.rotate(store, old, next, done));
            assertEquals(2, done[0]);
            done[0] = 0;
            assertEquals(List.of(), LibraryKeys.rotate(store, old, next, done));
            assertEquals(0, done[0], "once: every key is under the new one");
            for (AccountStore.WrappedKey w : store.libraryKeys()) assertEquals(next.idHex(), w.master());
            Files.move(newer, LibraryKeys.masterFile(), StandardCopyOption.REPLACE_EXISTING);
            LibraryKeys.forget();
            for (String id : List.of(ann.id(), bo.id())) Keys.letGo(MasterKey.keyIdOf(store.libraryKey(id).wrapped()));   // read afresh
            Path moved = Files.move(LibraryPlaces.folder(ann), tmp.resolve("ann-moved"));   // another root: its key found afresh, through the new master key
            assertEquals("The harbour was built in stages.\n", Files.readString(new LibraryStore(LibraryPlaces.library(moved)).rawDir().resolve("harbour.md")), "the library's files are untouched: only the wrapping changed");
            LibraryKeys.key(store, bo.id());   // held again, through the new master key, while the store is open
            try (AccountStore older = AccountStore.open(before.toString())) {
                AccountStore.WrappedKey w = older.libraryKey(ann.id());
                assertEquals(old.idHex(), w.master());
                assertNotNull(old.unwrap(ann.id(), w.wrapped()), "an older copy of the store opens with the old master key");
                KeyProblem p = assertThrows(KeyProblem.class, () -> next.unwrap(ann.id(), w.wrapped()));
                assertEquals("The key of the library " + ann.id() + " was kept under the master key " + old.idHex() + ", not under this one (" + next.idHex() + ").", p.getMessage());
            }
        }
    }

    @Test
    void aLibraryRemovedForGoodLosesItsKeyBeforeItsFilesAndACrashBetweenLeavesThemForTheSweep() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            LibraryPlaces places = new LibraryPlaces(store);
            // removed now: the key first, then the folder
            AccountStore.Library ann = library(store, "Ann Example");
            Path kept = tmp.resolve("ann-as-it-was");
            LibraryPlaces.copyTree(LibraryPlaces.folder(ann), kept, rel -> true);   // a copy of the folder as it lies, as a disk backup holds it
            ByteArrayOutputStream said = new ByteArrayOutputStream();
            assertEquals(0, AccountsCli.places(store, ann, "delete", null, true, new PrintStream(said, true, StandardCharsets.UTF_8)));
            assertNull(store.libraryKey(ann.id()), "its key is gone from the store");
            assertFalse(Files.exists(LibraryPlaces.folder(ann)));
            assertTrue(store.asides(ann.id()).isEmpty(), "nothing left written down");
            assertEquals("The library " + ann.id() + " at " + LibraryPlaces.library(kept).toAbsolutePath().normalize() + " is encrypted, and no account service here keeps its key (it was removed, or the folder belongs to another service), so nothing in it was read.",
                    unreadable(() -> new LibraryStore(LibraryPlaces.library(kept)).identity()), "a copy of its folder is read by no one");
            // a crash after the key went and before the folder: the folder is written down to go, and goes at the next sweep without its key
            AccountStore.Library bo = library(store, "Bo Example");
            Path folder = LibraryPlaces.folder(bo);
            store.libraryState(bo.id(), "removed");
            store.aside(folder.toString(), bo.id(), "removed", System.currentTimeMillis(), "");
            assertEquals(AccountStore.KeyDeleted.DONE, LibraryKeys.destroy(store, bo.id()));
            assertTrue(unreadable(() -> new LibraryStore(LibraryPlaces.library(folder)).identity()).contains("is encrypted, and no account service here keeps its key"), "between the two: unreadable, in this process too");
            assertEquals(1, places.sweep());
            assertFalse(Files.exists(folder), "removed as it lies, with no key");
            // a removal that fails half way: its key is gone, what is left stays written down, and the next sweep finishes it
            AccountStore.Library cy = library(store, "Cy Example");
            Path cyFolder = LibraryPlaces.folder(cy);
            Path held = OnDisk.file(LibraryPlaces.library(cy)).toPath();
            store.libraryState(cy.id(), "removed");
            store.aside(cyFolder.toString(), cy.id(), "removed", System.currentTimeMillis(), "");
            File stuck = cannotBeTakenAway(held);   // what is in it cannot be taken away
            try { assertThrows(IOException.class, places::sweep); }
            finally { canBeTakenAway(held, stuck); }
            assertNull(store.libraryKey(cy.id()), "the key went first");
            assertEquals(1, store.asides(cy.id()).size(), "what is left is still written down");
            assertEquals(1, places.sweep());
            assertFalse(Files.exists(cyFolder));
        }
    }

    @Test
    void aPersonsLibraryTakenInAndLetGoCarriesItsKeyFileAndSaysSo() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Account keeper = AccountService.newAccount(store, root, "Ann Example", "", false, "the test", false).account();
            // a library of a person's own, encrypted, its key in their key folder
            Path own = tmp.resolve("own-library");
            String id = LibraryStore.newId();
            Files.createDirectories(own);
            LiveKeys.own(own, id);
            LibraryStore ls = new LibraryStore(own); ls.mint(id); ls.init(); ls.setName("Harbour history");
            Files.writeString(ls.rawDir().resolve("harbour.md"), "The harbour was built in stages.\n");
            Path keyFile = KeyFile.of(LibraryKeys.personFolder(), id);
            Keys.letGo(Keys.recordOf(own).keyIdHex());   // the service reads it afresh, from the file it is given
            LibraryPlaces.Taken t = new LibraryPlaces(store).take(own, keeper, root, null, keyFile);
            assertEquals("Its key came from " + keyFile + ", and the service keeps it from now on, wrapped under its master key. That file and the library's folder, or any copy of it, are all it takes to read the library: keep the file where only you can read it, or destroy it once the library is in the service's keeping.", t.keySaid());
            AccountStore.Library lib = t.library();
            assertNotNull(store.libraryKey(id), "its key in the store, wrapped");
            RootRecord r = Keys.recordOf(LibraryPlaces.library(lib));
            assertEquals(RootRecord.SERVICE, r.holder()); assertEquals(id, r.id());
            assertEquals("The harbour was built in stages.\n", Files.readString(new LibraryStore(LibraryPlaces.library(lib)).rawDir().resolve("harbour.md")));
            // let go on the service's machine, whose key folder is another: the key file is written there, the store keeps nothing of it
            Path other = tmp.resolve("service-person").resolve("keys");
            Keys.personFolder(() -> other);
            SwitchHooks.seen(other);
            store.libraryState(lib.id(), "released");
            LibraryPlaces.Released rel = new LibraryPlaces(store).released(lib, tmp.resolve("let-go"));
            Path written = KeyFile.of(LibraryKeys.personFolder(), id);
            assertEquals("Its key is in " + written + ". That file and the library's folder together are all it takes to read the library: keep the file where only you can read it, and a copy of it somewhere else; without it the library cannot be read.", rel.keySaid());
            assertTrue(Files.isRegularFile(written));
            assertNull(store.libraryKey(id));
            RootRecord after = Keys.recordOf(rel.at());
            assertEquals(RootRecord.PERSON, after.holder());
            Keys.letGo(after.keyIdHex());
            assertEquals("The harbour was built in stages.\n", Files.readString(new LibraryStore(rel.at()).rawDir().resolve("harbour.md")), "read with the key file on this machine");
            // a folder of a person's own with no key file given and none here: said, nothing taken
            Path another = tmp.resolve("another-own");
            Files.createDirectories(another);
            String id2 = LibraryStore.newId();
            LiveKeys.own(another, id2);
            new LibraryStore(another).mint(id2);
            Files.delete(KeyFile.of(LibraryKeys.personFolder(), id2));
            Keys.letGo(Keys.recordOf(another).keyIdHex());
            KeyProblem none = assertThrows(KeyProblem.class, () -> new LibraryPlaces(store).take(another, keeper, root, null, null));
            assertEquals("The library at " + another.toRealPath() + " is encrypted with a key of its own, and its key file is not given: give the file " + id2 + ".key from the key folder of the computer it was made on (researchzosho accounts take " + another.toRealPath() + " --for \"<name>\" --key-file <file>). Nothing was taken in.", none.getMessage());
            LibraryPlaces.remove(another);   // its key is gone for good here: nobody reads it after
        }
    }

    /** The names on the disk under a folder, by java.io (round any layer, as someone with the disk sees them). */
    @Test
    void theProgramsOwnLogKeepsNoWordsWhileAnyEncryptedRootIsOpen() throws Exception {
        // a person's own library encrypted and their home not: the program's own log, a clear file, keeps none of their words
        Path lib = Files.createDirectories(tmp.resolve("own-library"));
        String id = LibraryStore.newId();
        LiveKeys.own(lib, id);
        LibraryStore ls = new LibraryStore(lib); ls.mint(id); ls.init();
        assertTrue(Layer.encrypted(ls.root()));
        assertFalse(LogWords.kept(), "an encrypted library open: log_words unset keeps no words");
        assertEquals("(an address)", LogWords.address("https://lighthouse.example/harbour"));
        Config.set(LogWords.SETTING, "keep");
        assertTrue(LogWords.kept(), "whoever keeps it may say keep");
        Config.set(LogWords.SETTING, "");
        assertTrue(LogWords.kept(ls), "the logs inside the library are sealed with it");
        // its key let go and its folder gone: no root of it open any more
        Keys.letGo(Keys.recordOf(lib).keyIdHex());
        LibraryPlaces.remove(lib);
        if (!OnDisk.encrypted()) assertTrue(LogWords.kept(), "no encrypted root open: a library of one's own keeps its words again");   // under the switch every root and home is encrypted
    }

    static void rawNames(File dir, List<String> out) {
        File[] in = dir.listFiles();
        if (in == null) return;
        for (File f : in) { out.add(f.getName()); if (f.isDirectory()) rawNames(f, out); }
    }

    /** A person's command, in this process: its code, and what it printed and said. */
    /**
     * {@code folder} made so that what is in it cannot be taken away: its mode on Linux and macOS (r-x), on Windows the read-only attribute of
     * a file in it, set on the disk as it lies by the old file API (Windows refuses to remove a read-only file); that file, or null.
     */
    static File cannotBeTakenAway(Path folder) throws IOException {
        if (folder.getFileSystem().supportedFileAttributeViews().contains("posix")) { Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-x------")); return null; }
        File f = firstFile(OnDisk.file(folder));
        assertTrue(f != null && f.setWritable(false), "a file made read-only in " + folder);
        return f;
    }

    static void canBeTakenAway(Path folder, File stuck) throws IOException {
        if (stuck == null) Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        else assertTrue(stuck.setWritable(true));
    }

    private static File firstFile(File dir) {
        File[] in = dir.listFiles();
        if (in == null) return null;
        for (File f : in) if (f.isFile()) return f;
        for (File f : in) { File g = f.isDirectory() ? firstFile(f) : null; if (g != null) return g; }
        return null;
    }

    static String[] command(String... words) {
        PrintStream out = System.out, err = System.err;
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        System.setOut(new PrintStream(o, true, StandardCharsets.UTF_8)); System.setErr(new PrintStream(e, true, StandardCharsets.UTF_8));
        int rc;
        try { rc = LibrarianCli.run(words, "http://127.0.0.1:1", "m"); }
        finally { System.setOut(out); System.setErr(err); }
        return new String[]{String.valueOf(rc), o.toString(StandardCharsets.UTF_8), e.toString(StandardCharsets.UTF_8)};
    }

    @Test
    void aPersonsCommandReadsTheirLibraryWithItsKeyFileAndSaysPlainlyWhenItIsMissingOrWrong() throws Exception {
        Path lib = Files.createDirectories(tmp.resolve("my-library"));
        String id = LibraryStore.newId();
        LiveKeys.own(lib, id);
        LibraryStore ls = new LibraryStore(lib); ls.mint(id); ls.init();
        Frontier.demand(ls, "When was the lighthouse of the harbour first lit?", "the test");
        Config.set("RESEARCHZOSHO_LIBRARY", lib.toString());
        String[] ran = command("researchzosho", "questions");
        assertEquals("0", ran[0], ran[2]);
        assertTrue(ran[1].contains("lighthouse"), ran[1]);
        Path keyFile = KeyFile.of(LibraryKeys.personFolder(), id);
        Path aside = Files.move(keyFile, tmp.resolve("aside.key"));
        Keys.letGo(Keys.recordOf(lib).keyIdHex());
        Path moved = Files.move(lib, tmp.resolve("my-library, moved"));   // opened afresh, where nothing of it is held
        Config.set("RESEARCHZOSHO_LIBRARY", moved.toString());
        ran = command("researchzosho", "questions");
        assertTrue((ran[1] + ran[2]).contains("The library at " + moved + " is encrypted, and its key is not on this computer: it belongs at " + keyFile + ". Put back that file (from the copy you keep of it); without it nothing in the folder can be read."), ran[0] + "\n" + ran[1] + "\n" + ran[2]);
        assertFalse(ran[1].contains("lighthouse") || ran[2].contains("lighthouse"), "nothing of it is shown");
        byte[] other = Keys.newKeyBytes();
        KeyFile.write(LibraryKeys.personFolder(), id, other);
        Path third = Files.move(moved, tmp.resolve("my-library, third"));
        Config.set("RESEARCHZOSHO_LIBRARY", third.toString());
        ran = command("researchzosho", "questions");
        assertTrue((ran[1] + ran[2]).contains("The key at " + keyFile + " does not open the folder at " + third + ": it is another key, or one of the two was changed. Put back the right key file; nothing in the folder was read."), ran[1] + ran[2]);
        assertFalse(ran[1].contains("lighthouse") || ran[2].contains("lighthouse"), "nothing of it is shown");
        Files.delete(keyFile); Files.move(aside, keyFile);
        Path back = Files.move(third, tmp.resolve("my-library, back"));
        Config.set("RESEARCHZOSHO_LIBRARY", back.toString());
        ran = command("researchzosho", "questions");
        assertTrue(ran[0].equals("0") && ran[1].contains("lighthouse"), ran[1] + ran[2]);
    }

    @Test
    void aVideosFramesAreKeptInAnEncryptedPartOfTheHomeAndCutThroughAScratchFolderThatGoes() throws Exception {
        LiveKeys.home();   // the person's home's content encrypted from now on (stage 4's setting; the tests until then)
        Path work = tmp.resolve("video");
        VideoRecall.workDir = work;
        Video.Runner was = VideoRecall.FFMPEG;
        List<String> cutInto = new ArrayList<>();
        VideoRecall.FFMPEG = (cmd, t) -> { Path out = Path.of(cmd.get(cmd.size() - 1)); cutInto.add(out.getParent().toString()); Files.writeString(out, "a frame of the video"); return new Video.Result(0, ""); };
        try {
            Path copy = Files.createDirectories(work.resolve("tmp")).resolve("vvvvvvvvvvv.mp4");
            Files.writeString(copy, "not really a video");
            byte[] frame = VideoRecall.cutFrame("vvvvvvvvvvv", 7, new HashMap<>(Map.of("vvvvvvvvvvv", copy)), new VideoRecall.Tally());
            assertEquals("a frame of the video", new String(frame, StandardCharsets.UTF_8));
            Path frames = work.resolve("frames");
            assertTrue(Keys.recordOf(frames) != null, "the frames' part is encrypted, under the home's key");
            assertEquals("a frame of the video", new String(VideoRecall.frameAt("vvvvvvvvvvv", 7, false), StandardCharsets.UTF_8), "kept, and read back through the layer");
            List<String> onDisk = new ArrayList<>();
            rawNames(OnDisk.file(frames), onDisk);
            assertTrue(onDisk.stream().noneMatch(n -> n.contains("vvvvvvvvvvv") || n.startsWith("t-")), "no clear name on the disk: " + onDisk);
            assertTrue(cutInto.size() == 1 && !cutInto.get(0).startsWith(frames.toString()), "ffmpeg cut it into a scratch folder: " + cutInto);
            assertFalse(Files.exists(Path.of(cutInto.get(0))), "which is gone");
        } finally { VideoRecall.FFMPEG = was; VideoRecall.workDir = null; Keys.noHome(); }
    }

    /**
     * A video's caption tracks, which yt-dlp writes by their text, are written into the video tools' temporary folder and taken from there
     * into an encrypted part of the home of their own: sealed on the disk, no word of them in the clear anywhere in the settings folder once
     * taken in (the temporary folder included), and read back through the layer the next time without asking for them again.
     */
    @Test
    void aVideosCaptionsAreTakenFromTheTemporaryFolderIntoAnEncryptedPartOfTheHome() throws Exception {
        String homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("person-home").toString());
        Config.invalidate();
        Video.Runner runnerWas = Video.runner; Video.Fetcher fetcherWas = Video.fetcher;
        BooleanSupplier installedWas = Video.installedProbe, providerWas = Video.providerProbe;
        long paceWas = Video.readPaceMs;
        String track = "{\"events\":[{\"tStartMs\":12000,\"dDurationMs\":2000,\"segs\":[{\"utf8\":\"the harbour lantern is lit at dusk\"}]}]}";
        List<List<String>> ran = new ArrayList<>();
        try {
            LiveKeys.home();   // the person's home's content encrypted from now on
            Video.installedProbe = () -> true; Video.providerProbe = () -> true; Video.readPaceMs = 0;   // a stand-in for yt-dlp needs no pacing
            Video.fetcher = (url, t) -> { throw new IOException("no fetch in this test"); };
            Video.runner = (cmd, t) -> {   // yt-dlp's stand-in: the details on its output, the track where -o says, by its text with java.io, as a program outside the process writes it
                ran.add(cmd);
                int o = cmd.indexOf("-o");
                if (o > 0) try (FileOutputStream out = new FileOutputStream(cmd.get(o + 1).replace("%(id)s", "lanternwalk") + ".en.json3")) { out.write(track.getBytes(StandardCharsets.UTF_8)); }
                return new Video.Result(0, "{\"id\":\"lanternwalk\",\"title\":\"An evening walk\",\"language\":\"en\",\"subtitles\":{},\"automatic_captions\":{}}");
            };
            String read = new VideoDetailsTool().execute(new ObjectMapper().createObjectNode().put("video", "lanternwalk").put("transcript", true));
            assertTrue(read.contains("[0:12] the harbour lantern is lit at dusk"), read);
            Path home = Config.home(), captions = home.resolve("video").resolve("captions");
            assertTrue(Keys.recordOf(captions) != null, "the captions' part is encrypted, under the home's key");
            assertEquals(track, Files.readString(Video.keptCaption("lanternwalk", "en")), "kept, and read back through the layer");
            assertEquals(List.of(), EncryptedServiceTest.holding(Layer.asItLies(home), List.of("lantern", "harbour")), "no word of it in the clear in the settings folder, its temporary folder included");
            List<String> names = new ArrayList<>();
            rawNames(OnDisk.file(home), names);
            assertTrue(names.stream().noneMatch(n -> n.contains("lanternwalk")), "no clear name on the disk: " + names);
            assertTrue(names.stream().anyMatch(n -> n.startsWith("captions-")), "the tool wrote into the temporary folder: " + names);
            String again = new VideoDetailsTool().execute(new ObjectMapper().createObjectNode().put("video", "lanternwalk").put("transcript", true).put("language", "en"));
            assertTrue(again.contains("[0:12] the harbour lantern is lit at dusk") && !ran.get(1).contains("-o"), "read from the part, not asked for again: " + ran.get(1));
        } finally {
            Video.runner = runnerWas; Video.fetcher = fetcherWas; Video.installedProbe = installedWas; Video.providerProbe = providerWas; Video.readPaceMs = paceWas;
            System.setProperty("user.home", homeWas);
            Config.invalidate(); Keys.noHome();
        }
    }

    /**
     * A video's small picture and its storyboards are kept in encrypted parts of the home of their own: a look makes no folder; the picture
     * is fetched and kept by the program itself; yt-dlp writes the storyboard into a folder of its own in the video tools' temporary folder
     * and ffmpeg opens each sheet from one, both by their text, as programs outside the process do, and the program takes the sheets in and
     * hands them out through the layer. Sealed on the disk: no video's id, name of a sheet or picture in the clear anywhere in the settings
     * folder, the temporary folder included; read back through the layer without a second fetch.
     */
    @Test
    void aVideosSmallPictureAndStoryboardsAreKeptInEncryptedPartsAndTheToolsGoByTheTemporaryFolder() throws Exception {
        String homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("person-home").toString());
        Config.invalidate();
        Video.Runner runnerWas = Video.runner, ffmpegWas = VideoRecall.FFMPEG;
        BooleanSupplier installedWas = Video.installedProbe, providerWas = Video.providerProbe;
        long paceWas = Video.readPaceMs, siftPaceWas = Sift.paceMs;
        Sift.Pictures picturesWas = Sift.PICTURES;
        byte[] small = VideoRecallTest.sheet(VideoRecallTest.RED, VideoRecallTest.RED, VideoRecallTest.BLUE, VideoRecallTest.BLUE);
        byte[] first = VideoRecallTest.webp(VideoRecallTest.sheet(VideoRecallTest.BLUE, VideoRecallTest.GREEN, VideoRecallTest.RED, VideoRecallTest.RED));
        byte[] second = VideoRecallTest.webp(VideoRecallTest.sheet(VideoRecallTest.YELLOW, VideoRecallTest.WHITE, VideoRecallTest.BLACK, VideoRecallTest.GRAY));
        byte[] sb = VideoRecallTest.mhtml(first, second);
        List<String> wrote = new ArrayList<>(), opened = new ArrayList<>();
        boolean[] has = {false};
        try {
            LiveKeys.home();   // the person's home's content encrypted from now on
            Video.installedProbe = () -> true; Video.providerProbe = () -> true; Video.readPaceMs = 0; Sift.paceMs = 0;
            Sift.PICTURES = url -> { if (!has[0]) throw new IOException("HTTP 404"); return small; };
            Video.runner = (cmd, t) -> {   // yt-dlp's stand-in: the storyboard file and its details beside where -o says, by their text with java.io
                String o = cmd.get(cmd.indexOf("-o") + 1);
                wrote.add(o);
                if (!has[0]) return new Video.Result(1, "ERROR: the storyboard could not be had this time");
                try (FileOutputStream out = new FileOutputStream(o.replace("sb.%(ext)s", "sb.mhtml"))) { out.write(sb); }
                try (FileOutputStream out = new FileOutputStream(o.replace("sb.%(ext)s", "sb.info.json"))) { out.write("{\"id\": \"lanternwalk\", \"title\": \"The harbour lantern\", \"duration\": 30, \"formats\": [{\"format_id\": \"sb0\", \"rows\": 2, \"columns\": 2, \"fps\": 0.2}]}".getBytes(StandardCharsets.UTF_8)); }
                return new Video.Result(0, "");
            };
            VideoRecall.FFMPEG = (cmd, t) -> {   // ffmpeg's stand-in: the WebP read and the PNG written by their text with java.io
                String in = cmd.get(cmd.indexOf("-i") + 1);
                opened.add(in);
                byte[] b;
                try (FileInputStream f = new FileInputStream(in)) { b = f.readAllBytes(); }
                try (FileOutputStream out = new FileOutputStream(cmd.get(cmd.size() - 1))) { out.write(Arrays.copyOfRange(b, 12, b.length)); }
                return new Video.Result(0, "");
            };
            Path home = Config.home(), thumbs = home.resolve("video").resolve("thumbs"), storyboards = home.resolve("video").resolve("storyboards");
            Path temporary = Layer.asItLies(home).resolve("video").resolve("tmp");
            // looks, and fetches that came to nothing, make no folder
            assertNull(Sift.thumbnail("lanternwalk"));
            assertNull(Storyboards.fetch("lanternwalk", VideoRecall.work(), VideoRecall.FFMPEG));
            assertTrue(Sift.keptFirstSheet("harbourlamp") == null && Sift.gridOf("harbourlamp") == null && Storyboards.kept("lanternwalk", VideoRecall.work()) == null);
            assertFalse(Files.exists(Layer.asItLies(thumbs)) || Files.exists(Layer.asItLies(storyboards)), "no part made by a look");
            // kept: the small picture, a whole storyboard as the look fetches it, a first sheet as the sift keeps it
            has[0] = true;
            assertTrue(Arrays.equals(small, Sift.thumbnail("lanternwalk")));
            Storyboards.Sheets s = Storyboards.fetch("lanternwalk", VideoRecall.work(), VideoRecall.FFMPEG);
            assertNotNull(s, "the storyboard the tool wrote into the temporary folder, taken in");
            assertEquals(List.of(VideoRecallTest.BLUE, VideoRecallTest.GREEN, VideoRecallTest.RED, VideoRecallTest.RED, VideoRecallTest.YELLOW, VideoRecallTest.WHITE, VideoRecallTest.BLACK),
                    Storyboards.tiles(s, VideoRecall.FFMPEG).stream().map(x -> x.image().getRGB(5, 5) & 0xFFFFFF).toList(), "each tile opened from a plain copy");
            Sift.keepFirstSheet("harbourlamp", new Sift.FirstSheet(2, 2, 5, 30, first));
            assertTrue(Sift.sheetPicture(Sift.keptFirstSheet("harbourlamp")) != null && Sift.gridOf("harbourlamp").tiles() == 4);
            assertNotNull(Keys.recordOf(thumbs), "the small pictures' part is encrypted, under the home's key");
            assertNotNull(Keys.recordOf(storyboards), "and the storyboards'");
            // read back through the layer, nothing fetched again
            has[0] = false; wrote.clear();
            assertTrue(Arrays.equals(small, Sift.thumbnail("lanternwalk")), "kept, and read back");
            assertEquals(2, Storyboards.fetch("lanternwalk", VideoRecall.work(), VideoRecall.FFMPEG).files().size());
            assertTrue(wrote.isEmpty(), "not asked for again");
            // the tools went by the temporary folder, each into a folder of its own that is gone
            assertEquals(3, opened.size(), "two sheets for the tiles, one for the model");
            for (String p : opened) assertTrue(p.startsWith(temporary.resolve(Storyboards.SCRATCH).toString()) && !Files.exists(Path.of(p).getParent()), p);
            // nothing in the clear in the settings folder, the temporary folder included
            assertEquals(List.of(), EncryptedServiceTest.holding(Layer.asItLies(home), List.of("lanternwalk", "harbourlamp", "harbour", "WEBP", "\u0089PNG")), "no video's id and no picture in the clear");
            List<String> names = new ArrayList<>();
            rawNames(OnDisk.file(home), names);
            assertTrue(names.stream().noneMatch(n -> n.contains("lanternwalk") || n.contains("harbourlamp") || n.startsWith("sheet") || n.startsWith("first") || n.startsWith("sb.")), "no clear name on the disk: " + names);
            assertEquals(List.of(), VideoRecallTest.filesUnder(temporary), "nothing left in the temporary folder");
        } finally {
            Video.runner = runnerWas; VideoRecall.FFMPEG = ffmpegWas; Video.installedProbe = installedWas; Video.providerProbe = providerWas; Video.readPaceMs = paceWas;
            Sift.PICTURES = picturesWas; Sift.paceMs = siftPaceWas;
            System.setProperty("user.home", homeWas);
            Config.invalidate(); Keys.noHome();
        }
    }

    @Test
    void besideAnEncryptedLibraryItsBackupLiesSealedAndThereIsNoVaultNoWordInTheLogsAndNoNotesRead() throws Exception {
        Path lib = Files.createDirectories(tmp.resolve("my-library"));
        String id = LibraryStore.newId();
        LiveKeys.own(lib, id);
        LibraryStore ls = new LibraryStore(lib); ls.mint(id); ls.init();
        Files.writeString(ls.rawDir().resolve("harbour.md"), "The harbour was built in stages.\n");
        Files.writeString(ls.luceneDir().resolve("segments_1"), "an index");
        // the backup: the files as they lie, the record with them, the index left out, nothing clear
        Path zip = Backup.run(ls, tmp.resolve("backups"), 7);
        Set<String> names = new HashSet<>();
        String disk = DiskNames.of(lib).disk("raw/harbour.md");
        try (ZipInputStream z = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                names.add(e.getName());
                String bytes = new String(z.readAllBytes(), StandardCharsets.ISO_8859_1);
                assertFalse(bytes.contains("harbour") || bytes.contains("an index"), e.getName() + " holds clear words");
            }
        }
        assertTrue(names.contains(RootRecord.NAME), names.toString());
        assertTrue(names.contains(disk), "the file by its name on disk");
        assertFalse(names.stream().anyMatch(n -> Arrays.stream(n.split("/")).anyMatch(part -> part.equals("raw") || part.contains("harbour"))), "no clear name: " + names);   // whole names: a random disk name may hold the letters r, a, w
        String index = DiskNames.of(lib).disk(".index");
        assertFalse(names.stream().anyMatch(n -> n.startsWith(index)), "the index is left out");
        // restored as a person restores a zip: the folder opens with the library's key
        Path restored = tmp.resolve("restored");
        try (ZipInputStream z = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {   // by java.io and the entries' names, as an unzip program writes them: round any layer
                File to = new File(restored.toString(), e.getName());
                to.getParentFile().mkdirs();
                try (FileOutputStream o = new FileOutputStream(to)) { o.write(z.readAllBytes()); }
            }
        }
        assertEquals("The harbour was built in stages.\n", Files.readString(new LibraryStore(restored).rawDir().resolve("harbour.md")));
        // no vault
        IOException vault = assertThrows(IOException.class, () -> Vault.generate(ls, tmp.resolve("vault")));
        assertEquals("This library is encrypted, so it keeps no clear copy of itself in a vault: the vault is off for it.", vault.getMessage());
        assertFalse(Files.exists(tmp.resolve("vault")));
        assertFalse(Vault.exists(ls));
        // the program's own log (a clear file) keeps no words of a process whose home is encrypted, unless the setting says keep; the logs in the
        // library are sealed with it and keep what a library of one's own keeps
        assertTrue(LogWords.kept(ls), "its own logs, sealed");
        LiveKeys.home();
        try {
            assertFalse(LogWords.kept(), "the program's own log");
            Config.set(LogWords.SETTING, "keep");
            assertTrue(LogWords.kept());
        } finally { Keys.noHome(); Config.set(LogWords.SETTING, ""); }
        // a person's notes folder that holds it: what lies in it is not read as notes
        Path inside = Layer.asItLies(ls.root()).resolve(disk);
        assertTrue(FamilyFolder.inEncrypted(tmp, inside));
        assertFalse(FamilyFolder.inEncrypted(tmp, tmp.resolve("notes.md")));
    }
}
