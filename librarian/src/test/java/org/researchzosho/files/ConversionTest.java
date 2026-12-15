package org.researchzosho.files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Encrypting a folder that has files, in place, and opening it again (stage 4b): seeded random trees with names of every awkward kind (long
 * ones on both sides of the 143-byte line, 255 bytes, Japanese, ones that look like the layer's own, the reserved names in a folder), empty
 * and large files, deep folders, links inside, modes and times; each way stopped at a random step (a test's hook throws where a kill would
 * land), run again, and compared with the tree as it was, byte for byte, with modes, times and link targets. At EVERY step, a look at the
 * root says "converting" once the mark is there, never "record lost", and every file exists whole in one form or the other. After
 * encrypting, the guard finds nothing clear; after opening, nothing sealed. The seed is said on a failure (CONV_SEED=N and CONV_SEQUENCES=1 in the environment run it again).
 */
class ConversionTest {
    @TempDir Path tmp;

    @AfterEach void off() { SwitchHooks.converting = null; SwitchHooks.folds = -1; SwitchHooks.free = -1; }

    static final List<String> FILES = List.of("a.md", "b.json", ".hidden", "灯台守の日記.md", "x".repeat(143), "y".repeat(144), "灯".repeat(85),
            "abcdefghijklmnopqrstuvwxyz23", "a".repeat(60), "8" + "b".repeat(52), "9" + "c".repeat(52), "9" + "d".repeat(52) + ".t1f", "notes.md", "Notes.md",
            "lamp 7.txt", "catalog.md");
    static final List<String> FOLDERS = List.of("raw", "catalog", "灯台の記録", "z".repeat(150), "abcdefghijklmnopqrstuvwxyz23ab", "jobs", "deep");
    /** In a folder below the top only: the reserved names are a person's own there. */
    static final List<String> BELOW = List.of(RootRecord.NAME, Conversion.MARK, Conversion.MARK + ".t12");
    static final int[] SIZES = {0, 1, 100, 4003, 4004, 4005, 8072, 8073, 20_000, 70_000};
    /** Modes of every kind, the group's and others' write among them, which a process's umask takes away where a copy is made with it (A-L2). */
    static final String[] MODES = {"rw-------", "rw-r--r--", "rw-r-----", "r--r--r--", "rw-rw-r--", "rw-rw-rw-", "rw-rw----"};
    /** A folder's modes, its owner's read-only among them (r-x): what is in it cannot be made or removed until the job opens it. */
    static final String[] FOLDER_MODES = {"rwx------", "rwxr-xr-x", "rwxrwxr-x", "rwxrwxrwx", "r-x------", "r-xr-xr-x"};

    static final class Killed extends RuntimeException { Killed() { super("stopped here by the test, as a kill would"); } }

    @Test
    void treesOfEveryKindGoEachWayAndBackWithAStopAnywhere() throws Exception {
        String given = System.getenv("CONV_SEED"), many = System.getenv("CONV_SEQUENCES");
        long seed = given != null && !given.isBlank() ? Long.parseLong(given.strip()) : new SplittableRandom().nextLong();
        int sequences = many != null && !many.isBlank() ? Integer.parseInt(many.strip()) : 24;
        System.out.println("ConversionTest: " + sequences + " random trees from seed " + seed);
        for (int q = 0; q < sequences; q++) {
            long s = seed + q;
            try { oneTree(s, q); }
            catch (Throwable t) { throw new AssertionError("seed " + s + " (CONV_SEED=" + s + " and CONV_SEQUENCES=1 in the environment run it again): " + t, t); }
        }
    }

    private void oneTree(long s, int q) throws Exception {
        SplittableRandom r = new SplittableRandom(s);
        Path at = Files.createDirectory(tmp.resolve("lib" + q));
        tree(at, at, r, 0, true);
        links(at, r);
        if (r.nextBoolean()) {
            Path catalog = Files.createDirectories(at.resolve("catalog"));
            Set<PosixFilePermission> was = Files.isWritable(catalog) ? null : Files.getPosixFilePermissions(catalog);   // a catalog its owner may not write: opened for these two, then as it was
            if (was != null) Files.setPosixFilePermissions(catalog, PosixFilePermissions.fromString("rwx------"));
            Files.writeString(at.resolve("catalog/spend-caps.db"), "caps " + s); Files.writeString(at.resolve("catalog/serve.lock"), "pid 1");
            if (was != null) Files.setPosixFilePermissions(catalog, was);
        }
        boolean stops = q % 4 != 3;   // one tree in four goes each way with no stop: its folders' times are compared too
        Map<String, String> before = snapshot(at, !stops);
        Map<String, byte[]> contents = contents(at);
        byte[] keyBytes = new byte[32];
        SplittableRandom own = new SplittableRandom(~s);   // a stream of the seed's own, so the tree and the stops are what the seed gave before it
        own.nextBytes(keyBytes);   // the key follows the seed too: the names on the disk, and so the order an opening meets them in, come again with the seed
        LibraryKey key = new LibraryKey(keyBytes);
        Conversion.Root root = new Conversion.Root(at, Layer.LIBRARY, key, RootRecord.PERSON, "lib_t" + q);

        // encrypt, stopped at a random step, looked at before every step
        int steps = stops ? 8 + before.size() * 6 : Integer.MAX_VALUE - 1;
        stopAt(at, contents, 1 + r.nextInt(steps));
        try { Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null); } catch (Killed k) { /* as a kill */ }
        newProcess(at);
        wholeSomewhere(at, contents);
        SwitchHooks.converting = null;
        Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
        assertNull(Conversion.marked(at), "no mark once it is done");
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
        assertEquals(List.of(), SealGuard.check(sr), "nothing clear under the encrypted root but the record and the caps database");
        sameTree(without(before, true), snapshot(sealed, !stops), "the same tree through the layer");
        if (Files.exists(at.resolve("catalog/spend-caps.db"))) assertEquals("caps " + s, Files.readString(at.resolve("catalog/spend-caps.db")), "the caps database stays clear where it was");
        assertFalse(Files.exists(sealed.resolve("catalog/serve.lock")), "the lease's file is let go, not carried");
        Seal.Keys k = sr.keys(at);
        Map<String, String> opened = without(before, false);
        if (stops && own.nextInt(3) == 0) {   // a link whose long target was removed while the library was encrypted: opened as a link to nothing
            List<String> folders = new ArrayList<>(List.of(""));
            for (var e : before.entrySet()) if (e.getValue().startsWith("folder ") && e.getValue().matches("folder .w.*")) folders.add(e.getKey());   // a folder its owner may write
            String in = folders.get(own.nextInt(folders.size())), lost = in.isEmpty() ? "lost link" : in + "/lost link";
            Files.createSymbolicLink(sealed.resolve(lost), Path.of(DIARY));
            opened.put(lost, "link " + Files.readSymbolicLink(sr.disk(Layer.platform(sealed.resolve(lost)))));
            newProcess(at);
        }

        // open, stopped at a random step, looked at before every step
        stopAt(at, contents, 1 + r.nextInt(steps));
        try { Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null); } catch (Killed killed) { /* as a kill */ }
        newProcess(at);
        wholeSomewhere(at, contents);
        SwitchHooks.converting = null;
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        assertFalse(Files.exists(at.resolve(RootRecord.NAME)) || Files.exists(at.resolve(Conversion.MARK)), "neither record nor mark once it is plain");
        sameTree(opened, snapshot(at, !stops), "the tree as it was");
        noSealed(at, k);
    }

    /**
     * After a stop, the next run meets the root as a new process does: its layer let go, with the names it had read. A stop here is a test's
     * throw inside one process, which keeps them; a kill does not, and the run after it reads every name from the disk again.
     */
    private static void newProcess(Path at) { Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null); }

    /** Before every step of the conversion of {@code at}: a look says converting once the mark is there and never "record lost"; every file is whole somewhere. Stop at step {@code k}. */
    private static void stopAt(Path at, Map<String, byte[]> contents, int k) {
        AtomicInteger n = new AtomicInteger();
        SwitchHooks.converting = step -> {
            Layer.Look look = Layer.look(at);
            assertNull(look.lost(), "a look at step " + n.get() + " (" + step + ") says the record is lost");
            if (Files.exists(at.resolve(Conversion.MARK), LinkOption.NOFOLLOW_LINKS)) assertTrue(look.converting(), "a look at step " + n.get() + " (" + step + ") does not say converting");
            if (n.incrementAndGet() == k) throw new Killed();
        };
    }

    /** Every file of the tree, whole, in one form or the other. */
    private static void wholeSomewhere(Path at, Map<String, byte[]> contents) throws IOException {
        Path sealed = null;
        for (Map.Entry<String, byte[]> e : contents.entrySet()) {
            Path plain = at.resolve(e.getKey());
            if (Files.isRegularFile(plain, LinkOption.NOFOLLOW_LINKS) && Arrays.equals(Files.readAllBytes(plain), e.getValue())) continue;
            if (sealed == null) sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
            Path in = sealed.resolve(e.getKey());
            assertTrue(Files.isRegularFile(in, LinkOption.NOFOLLOW_LINKS) && Arrays.equals(Files.readAllBytes(in), e.getValue()), e.getKey() + " is whole in neither form");
        }
    }

    // ---- what the look finds and what stops a run before it changes anything ----

    @Test
    void aLinkOutOfTheLibraryStopsItBeforeAnythingChanges() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib")), elsewhere = Files.createDirectory(tmp.resolve("elsewhere"));
        Files.writeString(at.resolve("a.md"), "lamp");
        Files.createDirectory(at.resolve("raw"));
        Files.createSymbolicLink(at.resolve("raw/out"), elsewhere);
        Files.createSymbolicLink(at.resolve("in"), Path.of("a.md"));
        Map<String, String> before = snapshot(at);
        Conversion.Look look = Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT);
        assertEquals(1, look.stops().size(), look.findings().toString());
        Conversion.Finding f = look.stops().get(0);
        assertEquals(Conversion.What.LINK_OUT, f.what());
        assertEquals("raw/out", f.path());
        assertEquals(elsewhere.toString(), f.other());
        Conversion.Stopped stopped = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null));
        assertEquals(Conversion.What.LINK_OUT, stopped.finding().what());
        assertEquals(before, snapshot(at), "nothing changed");
        assertFalse(Files.exists(at.resolve(RootRecord.NAME)) || Files.exists(at.resolve(Conversion.MARK)));
    }

    @Test
    void notRoomEnoughStopsItAndSaysHowMuch() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.write(at.resolve("big.bin"), new byte[300_000]);
        SwitchHooks.free = 1_000;
        Conversion.Look look = Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT);
        Conversion.Finding f = look.stops().get(0);
        assertEquals(Conversion.What.ROOM, f.what());
        assertEquals(1_000, f.m(), "what is free");
        assertEquals("300000", f.other(), "the largest file");
        assertEquals(300_000 + (Seal.diskLength(300_000) - 300_000) + Conversion.MARGIN, f.n(), "the largest, the growth, the margin");
        SwitchHooks.free = -1;
        assertTrue(Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT).clear(), "with the disk's own room it goes");
    }

    @Test
    void anUnreadableFileStopsIt() throws Exception {
        assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"), "a file made unreadable by its mode (Linux and macOS)");
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Path f = Files.writeString(at.resolve("shut.md"), "lamp");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("---------"));
        try {
            assumeTrue(!Files.isReadable(f), "run by a user every file is readable to (root)");
            Conversion.Finding found = Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT).stops().get(0);
            assertEquals(Conversion.What.UNREADABLE, found.what());
            assertEquals("shut.md", found.path());
        } finally { Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------")); }
        assertTrue(Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT).clear());
    }

    @Test
    void aDamagedFileStopsTheOpeningAndNothingOfItIsRemoved() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        Files.writeString(at.resolve("raw/a.md"), "lamp ".repeat(2000));
        Files.writeString(at.resolve("raw/b.md"), "harbour");
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
        Path disk = sr.disk(Layer.platform(sealed.resolve("raw/a.md")));
        byte[] b = Files.readAllBytes(disk);
        b[50] ^= 1;   // in the header's tag
        Files.write(disk, b);
        Conversion.Finding f = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN).stops().get(0);
        assertEquals(Conversion.What.DAMAGED, f.what());
        assertEquals("raw/a.md", f.path());
        assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null));
        assertTrue(Files.exists(disk), "the damaged file is left where it is");
        assertTrue(Files.exists(at.resolve(RootRecord.NAME)), "the library is left encrypted");
    }

    /**
     * Opening a library whose names a plain folder here cannot hold (written on Linux or a Mac, opened on Windows): the look stops it before
     * anything changes, and says how many and one disk name; the library stays encrypted and whole. The names are made here, where they can
     * be held; the layer's question (Layer.notHeldPlain) is asked to answer for them as Windows does, and the listing to leave out what
     * Windows's parser refuses (WindowsNamesTest's stand-in), the layer's own tests' seams. On Linux and macOS the same library opens.
     */
    @Test
    void namesThisSystemCannotHoldKeepTheLibraryEncryptedAndWhole() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        Files.writeString(at.resolve("raw/a.md"), "harbour");
        List<String> names = List.of("lamp: keeper.md", "con", "trail.");
        if (!Seal.WINDOWS) for (String n : names) Files.writeString(at.resolve("raw").resolve(n), "lamp");
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        if (Seal.WINDOWS) {   // a plain folder here cannot hold them: con and trail. made in the encrypted library, which can; the first, which Windows's paths refuse, as Linux leaves it on the disk
            Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
            for (String n : names.subList(1, 3)) Files.writeString(sealed.resolve("raw").resolve(n), "lamp");
            Files.writeString(sealed.resolve("raw").resolve("stand.md"), "lamp");
            SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
            Path rawDisk = Layer.platform(sr.disk(Layer.platform(sealed.resolve("raw"))));
            Files.move(rawDisk.resolve(sr.diskName("stand.md")), rawDisk.resolve(sr.diskName(names.get(0))));
        }
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        Map<String, String> before = snapshot(at);
        BiPredicate<FileSystem, String> parser = SealedRoot.PATH_OF;
        try {
            Layer.ANSWER_AS_WINDOWS = true;
            SealedRoot.PATH_OF = WindowsNamesTest::windowsParser;
            Conversion.Look look = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN);
            Conversion.Finding f = look.stops().get(0);
            assertEquals(Conversion.What.NOT_HERE, f.what(), look.findings().toString());
            assertEquals(names.size(), f.n());
            assertTrue(f.path().matches("([a-z2-9]{28,}/)*[a-z2-9]{28,}"), "a disk name, never a clear one: " + f.path());
            assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null));
            sameTree(before, snapshot(at), "nothing changed");
            assertTrue(Files.exists(at.resolve(RootRecord.NAME)), "the library is left encrypted");
        } finally { Layer.ANSWER_AS_WINDOWS = null; SealedRoot.PATH_OF = parser; }
        if (!Seal.WINDOWS) {   // here, where a plain folder holds those names, it opens whole
            Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
            Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
            assertEquals("lamp", Files.readString(at.resolve("raw").resolve("con")));
            assertEquals("lamp", Files.readString(at.resolve("raw").resolve("lamp: keeper.md")));
        }
    }

    /**
     * A file the job did not write under the name a file of the library is about to take (A-M2), both ways: opening, a plain file put by
     * hand into a folder of the encrypted library under the clear name of a file beside it; encrypting, a file put through the layer under
     * the name of a plain file the run has not yet reached. The look stops before anything changes and names both files on the disk; a run
     * stops the same; neither file is removed. The same name with the same bytes is a copy finished before a stop: it goes on.
     */
    @Test
    void twoFilesThatClaimOneNameStopItAndNeitherIsRemoved() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        Files.writeString(at.resolve("raw/notes.md"), "the library's own notes");
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
        Path rawDisk = sr.disk(Layer.platform(sealed.resolve("raw")));
        Files.writeString(rawDisk.resolve("notes.md"), "a note the person put here by hand");
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        Map<String, String> before = snapshot(at, false);
        Conversion.Look look = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN);
        Conversion.Finding f = look.stops().get(0);
        assertEquals(Conversion.What.TWO_CLAIM, f.what(), look.findings().toString());
        assertEquals("raw/notes.md", f.path(), "named for the person by its clear name");
        String rawRel = at.relativize(rawDisk).toString().replace('\\', '/');   // the program names paths on the disk with "/" on every system
        assertTrue(f.third().equals(rawRel + "/notes.md") && f.other().startsWith(rawRel) && !f.other().contains("notes"), "and both on the disk: " + f);
        assertFalse(f.outside().path().contains("raw/"), "outside the library by the disk only: " + f.outside());
        assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null));
        sameTree(before, snapshot(at, false), "nothing changed");
        assertEquals("a note the person put here by hand", Files.readString(rawDisk.resolve("notes.md")));

        // encrypting: stopped after its record, a file put through the layer under the name of a plain file not yet reached
        Path b = Files.createDirectory(tmp.resolve("lib2"));
        Files.writeString(b.resolve("letter.md"), "the person's letter");
        Conversion.Root rb = root(b);
        SwitchHooks.converting = st -> { if (st.equals("write")) throw new Killed(); };
        assertThrows(Killed.class, () -> Conversion.run(List.of(rb), Conversion.Way.ENCRYPT, null));
        SwitchHooks.converting = null;
        Keys.hold(rb.key());
        Path through = Layer.wrap(b, new Keys.RecordSource(Layer.LIBRARY, null));
        Files.writeString(through.resolve("letter.md"), "another letter, put there by hand");
        Layer.letGoRoot(Layer.platform(b).toAbsolutePath().normalize(), null);
        Map<String, String> before2 = snapshot(b, false);
        Conversion.Finding g = Conversion.look(List.of(rb), Conversion.Way.ENCRYPT).stops().get(0);
        assertEquals(Conversion.What.TWO_CLAIM, g.what());
        assertEquals("letter.md", g.path());
        assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(rb), Conversion.Way.ENCRYPT, null));
        sameTree(before2, snapshot(b, false), "nothing changed");
        assertEquals("the person's letter", Files.readString(b.resolve("letter.md")));
    }

    /**
     * A long name's record lost (emptied, as a power cut before it reached the disk leaves it, A-H1): the entry is never taken for a plain
     * file and encrypted again; its header decides, the look stops with DAMAGED naming the entry on the disk, and nothing is changed.
     */
    @Test
    void anEntryWhoseLongNameIsLostIsNeverEncryptedAgainAndStopsBothWays() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        String longName = "a page with a very long title ".repeat(6) + ".md";
        Files.writeString(at.resolve(longName), "the long page's words");
        Files.writeString(at.resolve("short.md"), "a short one");
        Conversion.Root r = root(at);
        SwitchHooks.converting = st -> { if (st.equals("unmark")) throw new Killed(); };   // everything done, the mark still there
        assertThrows(Killed.class, () -> Conversion.run(List.of(r), Conversion.Way.ENCRYPT, null));
        SwitchHooks.converting = null;
        Path record;
        try (var d = Files.newDirectoryStream(Layer.platform(at), "9*")) { record = d.iterator().next(); }
        Files.write(record, new byte[0]);   // the record's bytes never reached the disk
        Path entry = record.resolveSibling("8" + record.getFileName().toString().substring(1));
        Map<String, String> before = snapshot(at, false);
        Conversion.Finding f = Conversion.look(List.of(r), Conversion.Way.ENCRYPT).stops().get(0);
        assertEquals(Conversion.What.DAMAGED, f.what());
        assertEquals(entry.getFileName().toString(), f.path(), "the entry on the disk");
        assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(r), Conversion.Way.ENCRYPT, null));
        sameTree(before, snapshot(at, false), "nothing encrypted a second time");
        assertEquals(Conversion.Way.ENCRYPT, Conversion.marked(at));
        Conversion.Finding g = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN).stops().get(0);
        assertEquals(Conversion.What.OTHER_WAY, g.what(), "opening is the other way while the mark says encrypt");
    }

    /** Modes kept exactly both ways, whatever the process's umask takes away at the making (A-L2). */
    @Test
    void modesAreKeptExactlyBothWays() throws Exception {
        assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"), "the modes of Linux and macOS (Windows: its marks, windowsMarksAreKeptExactlyBothWays)");
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Path shared = Files.createDirectory(at.resolve("shared"));
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwxrwx"));
        int i = 0;
        for (String m : List.of("rw-rw-rw-", "rw-rw-r--", "rw-rw----", "rw-r-----", "r--------")) {
            Path f = Files.writeString(shared.resolve("f" + i++ + ".md"), "mode " + m);
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(m));
        }
        Map<String, String> before = snapshot(at);
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        assertEquals("rwxrwxrwx", PosixFilePermissions.toString(Files.getPosixFilePermissions(Layer.platform(((SealedProvider) ((LayerPath) sealed).fs.provider).sealed.disk(Layer.platform(sealed.resolve("shared")))))), "the encrypted folder's mode");
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        sameTree(before, snapshot(at), "every mode as it was");
    }

    /** Files that are hard links to one another inside the library: said by the look, and each kept under every name (A-L1). */
    @Test
    void hardLinksAreSaidAndEachNameKeepsItsContent() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Path a = Files.writeString(at.resolve("a.md"), "one page, two names");
        Files.createLink(at.resolve("b.md"), a);
        Files.writeString(at.resolve("c.md"), "alone");
        Conversion.Look look = Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT);
        if (Files.readAttributes(a, BasicFileAttributes.class).fileKey() != null) {
            Conversion.Finding f = look.said().stream().filter(x -> x.what() == Conversion.What.HARD_LINKS).findFirst().orElseThrow();
            assertEquals(2, f.n());
        } else assertTrue(look.said().stream().noneMatch(x -> x.what() == Conversion.What.HARD_LINKS), "Windows numbers no files: the look cannot say them there, and says nothing of them");
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        assertEquals("one page, two names", Files.readString(at.resolve("a.md")));
        assertEquals("one page, two names", Files.readString(at.resolve("b.md")));
    }

    /** A run gone on with another key than its mark's (an older or another keys folder): said as a wrong key, not as the other way (A-L5). */
    @Test
    void anotherKeyThanTheMarksIsSaidAsAWrongKey() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.writeString(at.resolve("a.md"), "lamp");
        SwitchHooks.converting = st -> { if (st.equals("record")) throw new Killed(); };
        assertThrows(Killed.class, () -> Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null));
        SwitchHooks.converting = null;
        Conversion.Root another = root(at);
        assertEquals(Conversion.What.WRONG_KEY, Conversion.look(List.of(another), Conversion.Way.ENCRYPT).stops().get(0).what());
        Conversion.Stopped s = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(another), Conversion.Way.ENCRYPT, null));
        assertEquals(Conversion.What.WRONG_KEY, s.finding().what());
        assertEquals("lamp", Files.readString(at.resolve("a.md")));
    }

    @Test
    void aMarkOfTheOtherWayIsNotGoneAgainst() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.writeString(at.resolve("a.md"), "lamp");
        LibraryKey key = new LibraryKey(Keys.newKeyBytes());
        Conversion.Root root = new Conversion.Root(at, Layer.LIBRARY, key, RootRecord.PERSON, "lib_w");
        SwitchHooks.converting = step -> { if (step.equals("write")) throw new Killed(); };
        assertThrows(Killed.class, () -> Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null));
        SwitchHooks.converting = null;
        assertEquals(Conversion.Way.ENCRYPT, Conversion.marked(at));
        Conversion.Finding f = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN).stops().get(0);
        assertEquals(Conversion.What.OTHER_WAY, f.what());
        assertEquals("encrypt", f.other());
        Conversion.Stopped s = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null));
        assertEquals(Conversion.What.OTHER_WAY, s.finding().what());
        Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
        assertNull(Conversion.marked(at));
    }

    @Test
    void aFileOfTheMarksNameThatIsNoMarkIsRefusedAsBefore() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.writeString(at.resolve(Conversion.MARK), "a note of my own");
        KeyProblem p = assertThrows(KeyProblem.class, () -> Conversion.marked(at));
        assertTrue(p.getMessage().contains("move it out of the folder"), p.getMessage());
    }

    @Test
    void aFileTheProgramDidNotWriteInsideIsKeptAndSaid() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        Files.writeString(at.resolve("raw/a.md"), "lamp");
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
        Path rawDisk = sr.disk(Layer.platform(sealed.resolve("raw")));
        Files.writeString(rawDisk.resolve("my note.txt"), "put here by hand");
        Files.writeString(rawDisk.resolve(".DS_Store"), "a desktop's");
        Conversion.Look look = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN);
        assertTrue(look.clear(), look.findings().toString());
        Conversion.Finding f = look.said().stream().filter(x -> x.what() == Conversion.What.FOREIGN_KEPT).findFirst().orElseThrow();
        assertEquals("raw/my note.txt", f.path());
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        assertEquals("put here by hand", Files.readString(at.resolve("raw/my note.txt")), "kept as it was, in the same folder");
        assertEquals("lamp", Files.readString(at.resolve("raw/a.md")));
        assertEquals("a desktop's", Files.readString(at.resolve("raw/.DS_Store")), "a desktop's own file is kept too: the job removes no file it did not write");
    }

    @Test
    void namesADiskTakesForOneAreKeptApartWhenOpening() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        Files.writeString(at.resolve("raw/Notes.md"), "first");
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        // inside the encrypted library the two names are two files, whatever the disk (their sealed names differ)
        Files.writeString(Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null)).resolve("raw/notes.md"), "second");
        boolean folds = Files.exists(at.resolve(RootRecord.NAME.toUpperCase(Locale.ROOT)));
        if (!folds) SwitchHooks.folds = 1;   // as a disk that takes Notes.md and notes.md for one (macOS and Windows: the disk's own)
        Conversion.Look look = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN);
        Conversion.Finding f = look.said().stream().filter(x -> x.what() == Conversion.What.CASE_PAIR).findFirst().orElseThrow();
        assertEquals("raw", f.path());
        assertTrue(f.other().equals("notes.md") || f.other().equals("Notes.md"), f.toString());
        String kept = f.other().equals("notes.md") ? "Notes.md" : "notes.md";
        assertEquals(f.other().equals("notes.md") ? "notes (2).md" : "Notes (2).md", f.third(), "numbered as the look says");
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        assertEquals(f.other().equals("notes.md") ? "second" : "first", Files.readString(at.resolve("raw/" + f.third())), "the second one met, under the name the look said");
        assertEquals(kept.equals("Notes.md") ? "first" : "second", Files.readString(at.resolve("raw/" + kept)), "the first one met, under its own name");
    }

    @Test
    void theProgressCountsEveryFileOnceAndAStopGoesOnFromWhereItStood() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        for (int i = 0; i < 600; i++) Files.writeString(at.resolve("raw/p" + i + ".md"), "page " + i);
        List<long[]> seen = new ArrayList<>();
        Conversion.Watch stopAfterOneBatch = new Conversion.Watch() {
            @Override public void progress(long fd, long f, long bd, long b) { seen.add(new long[]{fd, f, bd, b}); }
            @Override public boolean stop() { return !seen.isEmpty() && seen.get(seen.size() - 1)[0] >= Conversion.BATCH_FILES; }
        };
        Conversion.Root root = root(at);
        Conversion.Stopped s = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(root), Conversion.Way.ENCRYPT, stopAfterOneBatch));
        assertEquals(Conversion.What.STOPPED, s.finding().what());
        assertEquals(Conversion.BATCH_FILES, seen.get(seen.size() - 1)[0]);
        assertEquals(600, seen.get(0)[1]);
        Conversion.Look again = Conversion.look(List.of(root), Conversion.Way.ENCRYPT);
        assertEquals(Conversion.BATCH_FILES, again.filesDone(), "what was done is counted as done");
        assertEquals(600 - Conversion.BATCH_FILES, again.files());
        seen.clear();
        Conversion.run(List.of(root), Conversion.Way.ENCRYPT, (fd, f, bd, b) -> seen.add(new long[]{fd, f, bd, b}));
        long[] last = seen.get(seen.size() - 1);
        assertEquals(600, last[0]);
        assertEquals(600, last[1]);
        assertEquals(last[3], last[2], "every byte counted");
    }

    /**
     * A small tree of every kind of entry stopped at EVERY step of its conversion in turn, each way (a fresh copy each time), looked at
     * before every step, run again, and the same tree after: no step boundary is left to chance.
     */
    @Test
    void aStopAtEveryStepOfASmallTreeEachWay() throws Exception {
        Path template = Files.createDirectory(tmp.resolve("template"));
        Files.createDirectories(template.resolve("raw").resolve("灯台の記録"));
        Files.writeString(template.resolve("raw").resolve("a.md"), "lamp");
        Files.write(template.resolve("raw").resolve("big.bin"), new byte[9_000]);
        Files.writeString(template.resolve("raw").resolve("灯台の記録").resolve("y".repeat(150)), "a long name");
        Files.writeString(template.resolve("abcdefghijklmnopqrstuvwxyz23"), "looks sealed, is not");
        Files.createDirectories(template.resolve("catalog"));
        Files.writeString(template.resolve("catalog").resolve("spend-caps.db"), "caps");
        Files.writeString(template.resolve("catalog").resolve("serve.lock"), "pid 1");
        Files.writeString(template.resolve("catalog").resolve("INDEX.md"), "index");
        Files.createSymbolicLink(template.resolve("raw").resolve("to-a"), Path.of("a.md"));
        Files.write(template.resolve("empty.md"), new byte[0]);
        Map<String, String> before = snapshot(template, false);
        LibraryKey key = new LibraryKey(Keys.newKeyBytes());
        // how many steps each way
        AtomicInteger steps = new AtomicInteger();
        Path count = copyOf(template, tmp.resolve("count"));
        SwitchHooks.converting = s -> steps.incrementAndGet();
        Conversion.run(List.of(new Conversion.Root(count, Layer.LIBRARY, key, RootRecord.PERSON, "lib_k")), Conversion.Way.ENCRYPT, null);
        int encryptSteps = steps.getAndSet(0);
        Conversion.run(List.of(Conversion.Root.toOpen(count, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        int openSteps = steps.get();
        SwitchHooks.converting = null;
        assertTrue(encryptSteps > 10 && openSteps > 10, encryptSteps + " / " + openSteps);
        for (int k = 1; k <= encryptSteps; k++) {
            Path at = copyOf(template, tmp.resolve("e" + k));
            Map<String, byte[]> contents = contents(at);
            Conversion.Root root = new Conversion.Root(at, Layer.LIBRARY, key, RootRecord.PERSON, "lib_k");
            stopAt(at, contents, k);
            try { Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null); fail("not stopped at " + k); } catch (Killed killed) { /* as a kill */ }
            SwitchHooks.converting = null;
            wholeSomewhere(at, contents);
            Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
            Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
            SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
            assertEquals(List.of(), SealGuard.check(sr), "encrypting stopped at step " + k);
            sameTree(without(before, true), snapshot(sealed, false), "encrypting stopped at step " + k);
        }
        Path enc = copyOf(template, tmp.resolve("encrypted"));
        Conversion.run(List.of(new Conversion.Root(enc, Layer.LIBRARY, key, RootRecord.PERSON, "lib_k")), Conversion.Way.ENCRYPT, null);
        for (int k = 1; k <= openSteps; k++) {
            Path at = copyAsItLies(enc, tmp.resolve("o" + k));
            Layer.letGoRoot(at, null);
            Map<String, byte[]> contents = contents(template);
            stopAt(at, contents, k);
            try { Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null); fail("not stopped at " + k); } catch (Killed killed) { /* as a kill */ }
            SwitchHooks.converting = null;
            wholeSomewhere(at, contents);
            Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
            assertFalse(Files.exists(at.resolve(RootRecord.NAME)) || Files.exists(at.resolve(Conversion.MARK)), "opening stopped at step " + k);
            sameTree(without(before, false), snapshot(at, false), "opening stopped at step " + k);
        }
    }

    /**
     * A folder's own time is put back after each batch of its files is removed, so a run stopped between two of its batches and run again
     * gives its twin the folder's own time, not the time of the removals.
     */
    @Test
    void aFoldersTimeOutlivesAStopBetweenTwoOfItsBatches() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Path raw = Files.createDirectory(at.resolve("raw"));
        for (int i = 0; i < Conversion.BATCH_FILES + 40; i++) Files.writeString(raw.resolve("p" + i + ".md"), "page " + i);
        FileTime then = FileTime.fromMillis(1_600_000_000_000L);
        Files.setLastModifiedTime(raw, then);
        Conversion.Root root = root(at);
        AtomicInteger writes = new AtomicInteger();
        SwitchHooks.converting = s -> { if (s.equals("write") && writes.incrementAndGet() == Conversion.BATCH_FILES + 1) throw new Killed(); };   // the first write of its second batch
        assertThrows(Killed.class, () -> Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null));
        SwitchHooks.converting = null;
        assertEquals(then, Files.getLastModifiedTime(raw), "put back after its first batch was removed");
        Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        assertEquals(then, Files.getLastModifiedTime(sealed.resolve("raw")), "its twin has the folder's own time");
    }

    /** A name over 143 bytes: on the disk a hash of it, which reads back to the name only by its record beside the entry. */
    static final String DIARY = "灯台守の日記".repeat(9) + ".md";

    /**
     * Encrypting: a link to a file with a long name, met before that file (the tree of seed 6174320634083530749), stopped after the link's
     * encrypted form is in place and before its plain form is removed, the file still plain. The next run, a new process with the same key,
     * finds the two forms of the link one link and goes on; it points where it did, encrypted and opened again. A plain link put there by
     * hand meanwhile, to another target, is two claims on one name: the run stops and neither is removed.
     */
    @Test
    void aStopBetweenALinksTwoFormsGoesOnWhileItsTargetIsStillPlain() throws Exception {
        for (String step : List.of("force folder", "remove link", "changed")) for (boolean absolute : new boolean[]{false, true}) {
            Path at = Files.createDirectory(tmp.resolve("lib " + step + (absolute ? " absolute" : "")));
            Files.writeString(at.resolve(DIARY), "the keeper's diary");
            Files.createSymbolicLink(at.resolve("diary"), absolute ? at.resolve(DIARY) : Path.of(DIARY));
            Map<String, String> before = snapshot(at, false);
            Conversion.Root root = root(at);
            String kill = step.equals("changed") ? "remove link" : step;
            SwitchHooks.converting = st -> { if (st.equals(kill)) throw new Killed(); };   // the first of each is the link's: it is met before the file
            assertThrows(Killed.class, () -> Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null));
            SwitchHooks.converting = null;
            assertTrue(Files.isSymbolicLink(at.resolve("diary")) && Files.isRegularFile(at.resolve(DIARY), LinkOption.NOFOLLOW_LINKS), "the plain link and its target, still plain, beside the encrypted link");
            newProcess(at);
            if (step.equals("changed")) {
                Files.delete(at.resolve("diary"));
                Files.createSymbolicLink(at.resolve("diary"), Path.of("a letter.md"));
                Map<String, String> was = snapshot(at, false);
                Conversion.Finding f = Conversion.look(List.of(root), Conversion.Way.ENCRYPT).stops().get(0);
                assertEquals(Conversion.What.TWO_CLAIM, f.what(), f.toString());
                assertEquals("diary", f.path());
                assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null));
                sameTree(was, snapshot(at, false), "nothing changed");
                continue;
            }
            Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
            sameTree(before, snapshot(Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null)), false), "encrypted after a stop at " + step);
            newProcess(at);
            Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
            sameTree(before, snapshot(at, false), "opened again after a stop at " + step);
        }
    }

    /**
     * Opening: a stop after a file with a long name was opened, and its record with it, and before a link to it in a folder met after the
     * file; the next run a new process, which never read that name. The link's target is found all the same, among the names the folder
     * holds plain; a link stopped between its two forms is found one link. A plain link put there by hand meanwhile, to another target, is
     * two claims on one name: the run stops and neither is removed.
     */
    @Test
    void aStopAfterALinksTargetWasOpenedGoesOnInANewProcess() throws Exception {
        for (String step : List.of("folder", "remove link", "changed")) for (boolean absolute : new boolean[]{false, true}) {
            byte[] fixed = new byte[32];
            Arrays.fill(fixed, (byte) 1);   // a key of the test's own (the key takes its bytes): the names on the disk, and so the order the opening meets them in, are the same each time
            Path at = Files.createDirectory(tmp.resolve("lib " + step + (absolute ? " absolute" : "")));
            Files.writeString(at.resolve(DIARY), "the keeper's diary");
            Files.createSymbolicLink(Files.createDirectory(at.resolve("shelf")).resolve("diary"), absolute ? at.resolve(DIARY) : Path.of("..", DIARY));
            Map<String, String> before = snapshot(at, false);
            Conversion.run(List.of(new Conversion.Root(at, Layer.LIBRARY, new LibraryKey(fixed), RootRecord.PERSON, "lib_d")), Conversion.Way.ENCRYPT, null);
            Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
            SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
            Path file = sr.disk(Layer.platform(sealed.resolve(DIARY)));
            String folder = sr.disk(Layer.platform(sealed.resolve("shelf"))).getFileName().toString();
            assertTrue(file.getFileName().toString().compareTo(folder) < 0, "under this key the opening meets the long file before the folder: " + file.getFileName() + " " + folder);
            newProcess(at);
            String kill = step.equals("changed") ? "remove link" : step;
            SwitchHooks.converting = st -> { if (st.equals(kill)) throw new Killed(); };
            assertThrows(Killed.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null));
            SwitchHooks.converting = null;
            assertTrue(!Files.exists(file, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(at.resolve(DIARY), LinkOption.NOFOLLOW_LINKS), "the long file was opened before the stop");
            newProcess(at);
            if (step.equals("changed")) {
                Files.delete(at.resolve("shelf").resolve("diary"));
                Files.createSymbolicLink(at.resolve("shelf").resolve("diary"), Path.of("a letter.md"));
                Map<String, String> was = snapshot(at, false);
                Conversion.Finding f = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN).stops().get(0);
                assertEquals(Conversion.What.TWO_CLAIM, f.what(), f.toString());
                assertEquals("shelf/diary", f.path());
                assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null));
                sameTree(was, snapshot(at, false), "nothing changed");
                continue;
            }
            Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
            sameTree(before, snapshot(at, false), "opened after a stop at " + step);
        }
    }

    /**
     * Encrypting: a link to a long name that is not there (an encrypted link keeps a long name only as its hash, read back by the record beside
     * the entry it names) stops the look before anything changes, named with its target, and a run stops the same; a link to nothing with a
     * short name goes on. With what it points to made, it goes. A target taken away after the look stops the run at the link, and with the
     * target back the run goes on.
     */
    @Test
    void aLinkToALongNameThatIsNotThereStopsTheEncryptingBeforeAnythingChanges() throws Exception {
        for (boolean absolute : new boolean[]{false, true}) {
            Path at = Files.createDirectory(tmp.resolve("lib" + (absolute ? " absolute" : "")));
            Files.writeString(at.resolve("a.md"), "lamp");
            Path target = absolute ? at.resolve(DIARY) : Path.of("..", DIARY);
            Files.createSymbolicLink(Files.createDirectory(at.resolve("shelf")).resolve("diary"), target);
            Files.createSymbolicLink(at.resolve("to nothing"), Path.of("missing.md"));
            Map<String, String> before = snapshot(at, false);
            Conversion.Root root = root(at);
            Conversion.Look look = Conversion.look(List.of(root), Conversion.Way.ENCRYPT);
            assertEquals(1, look.stops().size(), look.findings().toString());
            Conversion.Finding f = look.stops().get(0);
            assertEquals(Conversion.What.LINK_LONG_MISSING, f.what());
            assertEquals("shelf/diary", f.path());
            assertEquals(target.toString(), f.other());
            Conversion.Stopped stopped = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null));
            assertEquals(Conversion.What.LINK_LONG_MISSING, stopped.finding().what());
            sameTree(before, snapshot(at, false), "nothing changed");
            assertFalse(Files.exists(at.resolve(RootRecord.NAME)) || Files.exists(at.resolve(Conversion.MARK)), "neither record nor mark");
            Files.writeString(at.resolve(DIARY), "the keeper's diary");
            Map<String, String> made = snapshot(at, false);
            Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
            sameTree(made, snapshot(Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null)), false), "with what it points to made, encrypted whole");
        }
        Path at = Files.createDirectory(tmp.resolve("lib taken"));
        Files.writeString(at.resolve(DIARY), "the keeper's diary");
        Files.createSymbolicLink(at.resolve("diary"), Path.of(DIARY));   // met before its target
        Map<String, String> before = snapshot(at, false);
        Conversion.Root root = root(at);
        SwitchHooks.converting = st -> {
            if (!st.equals("record")) return;
            try { Files.delete(at.resolve(DIARY)); } catch (IOException e) { throw new UncheckedIOException(e); }
        };
        Conversion.Stopped stopped = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null));
        SwitchHooks.converting = null;
        assertEquals(Conversion.What.LINK_LONG_MISSING, stopped.finding().what());
        assertEquals("diary", stopped.finding().path());
        assertTrue(Files.isSymbolicLink(at.resolve("diary")), "the link is left as it was");
        Files.writeString(at.resolve(DIARY), "the keeper's diary");
        Files.setLastModifiedTime(at.resolve(DIARY), FileTime.fromMillis(Long.parseLong(before.get(DIARY).split(" ")[4])));
        newProcess(at);
        Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
        sameTree(before, snapshot(Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null)), false), "with its target back, encrypted whole");
    }

    /**
     * Opening: an encrypted link whose target, a long name, was removed while the library was encrypted (its record with it) cannot be read
     * back. The look says so first, how many and one, on the disk only outside the library; the opening writes it back under its own name as
     * a link that points at nothing, that name as the disk kept it, and finishes, every other entry as it was. A stop at any step of that
     * opening goes on in a new process.
     */
    @Test
    void aLinkWhoseLongTargetWasRemovedIsOpenedAsALinkToNothing() throws Exception {
        Path template = Files.createDirectory(tmp.resolve("template"));
        Files.writeString(template.resolve("a.md"), "lamp");
        Files.writeString(Files.createDirectory(template.resolve("notes")).resolve(DIARY), "the keeper's diary");
        Path shelf = Files.createDirectory(template.resolve("shelf"));
        Files.createSymbolicLink(shelf.resolve("diary"), Path.of("..", "notes", DIARY));
        Files.createSymbolicLink(shelf.resolve("to a"), Path.of("..", "a.md"));
        Map<String, String> want = snapshot(template, false);
        Map<String, byte[]> contents = contents(template);
        contents.remove("notes/" + DIARY);
        Conversion.run(List.of(root(template)), Conversion.Way.ENCRYPT, null);
        Path sealed = Layer.wrap(template, new Keys.RecordSource(Layer.LIBRARY, null));
        SealedRoot sr = ((SealedProvider) ((LayerPath) sealed).fs.provider).sealed;
        Files.delete(sealed.resolve("notes").resolve(DIARY));   // removed while the library is encrypted, and its record with it
        Path link = sealed.resolve("shelf").resolve("diary");
        String onDisk = Files.readSymbolicLink(sr.disk(Layer.platform(link))).toString(), hash = Path.of(onDisk).getFileName().toString();
        String written = Path.of("..", "notes", hash).toString();
        want.remove("notes/" + DIARY);
        want.put("shelf/diary", "link " + written);
        newProcess(template);
        Path anew = Layer.wrap(template, new Keys.RecordSource(Layer.LIBRARY, null)).resolve("shelf").resolve("diary");
        assertThrows(ChangedOnDisk.class, () -> Files.readSymbolicLink(anew), "a new process's layer cannot read it back");
        newProcess(template);

        Path whole = copyAsItLies(template, tmp.resolve("whole"));
        newProcess(whole);
        Conversion.Look look = Conversion.look(List.of(Conversion.Root.toOpen(whole, Layer.LIBRARY)), Conversion.Way.OPEN);
        assertTrue(look.clear(), look.findings().toString());
        Conversion.Finding f = look.said().stream().filter(x -> x.what() == Conversion.What.LINK_TARGET_LOST).findFirst().orElseThrow();
        assertEquals(1, f.n());
        assertEquals("shelf/diary", f.path());
        assertEquals(written, f.other(), "its target as it is written back");
        Conversion.Finding outside = f.outside();
        assertEquals(onDisk, outside.other(), "outside the library, its target as it lies on the disk");
        assertFalse(outside.path().contains("shelf") || outside.other().contains("notes"), "and no clear name: " + outside);
        Conversion.run(List.of(Conversion.Root.toOpen(whole, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        sameTree(want, snapshot(whole, false), "opened, the link pointing at nothing");
        assertFalse(Files.exists(whole.resolve(RootRecord.NAME)) || Files.exists(whole.resolve(Conversion.MARK)));

        AtomicInteger steps = new AtomicInteger();
        Path count = copyAsItLies(template, tmp.resolve("count"));
        newProcess(count);
        SwitchHooks.converting = st -> steps.incrementAndGet();
        Conversion.run(List.of(Conversion.Root.toOpen(count, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        SwitchHooks.converting = null;
        assertTrue(steps.get() > 10, "steps: " + steps);
        for (int k = 1; k <= steps.get(); k++) {
            Path at = copyAsItLies(template, tmp.resolve("o" + k));
            newProcess(at);
            stopAt(at, contents, k);
            try { Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null); fail("not stopped at " + k); } catch (Killed killed) { /* as a kill */ }
            SwitchHooks.converting = null;
            newProcess(at);
            wholeSomewhere(at, contents);
            Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
            sameTree(want, snapshot(at, false), "opened after a stop at step " + k);
        }
    }

    private static Path copyOf(Path from, Path to) throws IOException {
        try (var s = Files.walk(from)) {
            for (Path p : s.toList()) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isSymbolicLink(p)) Files.createSymbolicLink(t, Files.readSymbolicLink(p));
                else if (Files.isDirectory(p)) Files.createDirectories(t);
                else Files.copy(p, t);
                if (!Files.isSymbolicLink(p)) Files.setLastModifiedTime(t, Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS));
            }
        }
        return to;
    }

    /** An encrypted folder copied as it lies (its sealed names and bytes, its record), for one more run of a test. */
    private static Path copyAsItLies(Path from, Path to) throws IOException {
        Path p0 = Layer.platform(from);
        try (var s = Files.walk(p0)) {
            for (Path p : s.toList()) {
                Path t = to.resolve(p0.relativize(p).toString());
                if (Files.isSymbolicLink(p)) Files.createSymbolicLink(t, Files.readSymbolicLink(p));
                else if (Files.isDirectory(p)) Files.createDirectories(t);
                else Files.copy(p, t, StandardCopyOption.COPY_ATTRIBUTES);   // its time with it: the layer keeps a file's time on its sealed file
            }
        }
        return to;
    }

    /**
     * A file written to after it was copied and before its source is removed (something that still writes the library) is not removed: the
     * next pass writes it again, with what was added; nothing it was given is lost.
     */
    @Test
    void aFileWrittenToDuringItsBatchIsWrittenAgainAndNothingIsLost() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Path log = Files.writeString(Files.createDirectory(at.resolve("catalog")).resolve("circulation.log"), "first line\n");
        AtomicBoolean once = new AtomicBoolean();
        SwitchHooks.converting = s -> {
            if (!s.equals("force folder") || once.getAndSet(true)) return;
            try { Files.writeString(log, "a line added meanwhile\n", StandardOpenOption.APPEND); } catch (IOException e) { throw new UncheckedIOException(e); }
        };
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        SwitchHooks.converting = null;
        assertTrue(once.get());
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        assertEquals("first line\na line added meanwhile\n", Files.readString(sealed.resolve("catalog").resolve("circulation.log")));
    }

    /**
     * Windows's marks kept exactly both ways (Q2), as modes are kept on Linux and macOS: a file and a folder read-only, hidden, system, or
     * all three, each with its time; the archive mark is left as Windows sets it. A read-only source is removed once its copy is in place
     * and carries the mark (Windows removes nothing read-only).
     */
    @Test
    void windowsMarksAreKeptExactlyBothWays() throws Exception {
        assumeTrue(Seal.WINDOWS, "Windows's own marks (Linux and macOS: modesAreKeptExactlyBothWays)");
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Path shelf = Files.createDirectory(at.resolve("shelf")), shut = Files.createDirectory(at.resolve("shut")), quiet = Files.createDirectory(at.resolve("quiet"));
        Files.writeString(shut.resolve("in a read-only folder.md"), "kept in");
        Files.writeString(quiet.resolve("in a hidden folder.md"), "kept quiet");
        int i = 0;
        for (String m : List.of("r--", "-h-", "--s", "-hs", "rhs", "---")) {
            Path f = Files.writeString(shelf.resolve("marks " + i++ + ".md"), "marks " + m);
            marks(f, m);
            Files.setLastModifiedTime(f, FileTime.fromMillis(1_600_000_000_000L + i * 1_000_123L));
        }
        marks(shut, "r--");
        marks(quiet, "-h-");
        Files.setLastModifiedTime(shut, FileTime.fromMillis(1_500_000_000_000L));
        Map<String, String> before = snapshot(at);
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        sameTree(before, snapshot(sealed), "every mark through the layer");
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        sameTree(before, snapshot(at), "every mark as it was");
    }

    private static void marks(Path x, String m) throws IOException {
        DosFileAttributeView v = Files.getFileAttributeView(x, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        v.setHidden(m.charAt(1) == 'h');
        v.setSystem(m.charAt(2) == 's');
        v.setReadOnly(m.charAt(0) == 'r');
    }

    /**
     * A removal or a move Windows refuses because a program holds the file (the tests' hook refuses it so on every system, Q3): tried again
     * after each pause, and done once it is let go; a refusal that lasts stops the run with IN_USE (the clear name for the person, the path
     * on the disk outside), nothing removed, and running it again goes on. Both ways.
     */
    @Test
    void aFileAProgramHoldsIsLookedAtAgainAndOnlyAHoldThatLastsStopsBothWays() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectory(at.resolve("raw"));
        Files.writeString(at.resolve("a.md"), "harbour");
        Files.writeString(at.resolve("raw").resolve("b.md"), "lamp");
        Files.writeString(at.resolve("raw").resolve("c.md"), "keeper");
        Map<String, String> before = snapshot(at, false);   // after a stop a folder's time may be the conversion's
        Map<String, byte[]> contents = contents(at);
        Conversion.Root r = root(at);
        Path a = Layer.platform(at.resolve("a.md")).toAbsolutePath().normalize(), b = Layer.platform(at.resolve("raw").resolve("b.md")).toAbsolutePath().normalize();
        AtomicInteger asked = new AtomicInteger();
        SwitchHooks.held = x -> Layer.platform(x).toAbsolutePath().normalize().equals(a) && asked.incrementAndGet() <= 2;   // let go after two looks
        try { Conversion.run(List.of(r), Conversion.Way.ENCRYPT, null); } finally { SwitchHooks.held = null; }
        assertEquals(3, asked.get(), "refused twice, done the third time");
        assertNull(Conversion.marked(at), "and the run went through");
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        Path sealed = Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null));
        Path bDisk = Layer.platform(((SealedProvider) ((LayerPath) sealed).fs.provider).sealed.disk(Layer.platform(sealed.resolve("raw").resolve("b.md")))).toAbsolutePath().normalize();
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        // opening, a hold that lasts on the sealed b.md: stopped, named, nothing lost; let go: it goes on
        SwitchHooks.held = x -> Layer.platform(x).toAbsolutePath().normalize().equals(bDisk);
        Conversion.Stopped st;
        try { st = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null)); }
        finally { SwitchHooks.held = null; }
        assertEquals(Conversion.What.IN_USE, st.finding().what());
        assertEquals("raw/b.md", st.finding().path(), "the clear name for the person");
        assertFalse(st.finding().outside().path().contains("b.md"), "the path on the disk outside: " + st.finding().outside());
        assertEquals(Conversion.Way.OPEN, Conversion.marked(at), "the mark kept");
        wholeSomewhere(at, contents);
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        sameTree(before, snapshot(at, false), "opened whole once it is let go");
        // encrypting, a hold that lasts on the plain b.md
        SwitchHooks.held = x -> Layer.platform(x).toAbsolutePath().normalize().equals(b);
        try { st = assertThrows(Conversion.Stopped.class, () -> Conversion.run(List.of(r), Conversion.Way.ENCRYPT, null)); }
        finally { SwitchHooks.held = null; }
        assertEquals(Conversion.What.IN_USE, st.finding().what());
        assertEquals("raw/b.md", st.finding().path());
        assertTrue(Files.isRegularFile(b), "the source stays");
        wholeSomewhere(at, contents);
        Conversion.run(List.of(r), Conversion.Way.ENCRYPT, null);
        assertNull(Conversion.marked(at));
        sameTree(before, snapshot(Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null)), false), "encrypted whole once it is let go");
    }

    /** The disk's kind, from its file store: one with no journal (FAT, exFAT) is said first and stops nothing (Q1); any other, nothing. */
    @Test
    void aDiskThatKeepsNoJournalIsSaidFirstAndStopsNothing() throws Exception {
        for (String none : List.of("vfat", "msdos", "exfat", "exFAT", "FAT", "FAT32")) assertTrue(Conversion.journalless(none), none);
        for (String kept : List.of("NTFS", "ReFS", "ext4", "xfs", "btrfs", "apfs", "hfs", "zfs", "tmpfs")) assertFalse(Conversion.journalless(kept), kept);
        assertFalse(Conversion.journalless(null));
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.writeString(at.resolve("a.md"), "harbour");
        try {
            SwitchHooks.storeKind = "exfat";
            Conversion.Look look = Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT);
            assertTrue(look.clear(), "nothing stops");
            Conversion.Finding f = look.said().stream().filter(x -> x.what() == Conversion.What.NO_JOURNAL).findFirst().orElseThrow();
            assertEquals("exfat", f.path(), "the disk's kind as its file store names it");
            SwitchHooks.storeKind = "NTFS";
            assertTrue(Conversion.look(List.of(root(at)), Conversion.Way.ENCRYPT).said().stream().noneMatch(x -> x.what() == Conversion.What.NO_JOURNAL));
        } finally { SwitchHooks.storeKind = null; }
    }

    /**
     * An opening stopped after its files were opened: the root holds clear names again, some of letters alone as a sealed name looks. On
     * Windows the look asks the layer which names a plain folder here cannot hold; such a clear name is not the library's, and the look and
     * the run go on (it once stopped them as "changed outside the library"). Here with the layer answering as on Windows.
     */
    @Test
    void anOpeningStoppedWithClearNamesThatLookSealedGoesOnOnWindows() throws Exception {
        Path at = Files.createDirectory(tmp.resolve("lib"));
        Files.createDirectories(at.resolve("abcdefghijklmnopqrstuvwxyz23"));
        Files.writeString(at.resolve("abcdefghijklmnopqrstuvwxyz23").resolve("in.md"), "in a folder named with letters alone");
        Files.writeString(at.resolve("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"), "a file named with letters alone");
        Files.writeString(at.resolve("a.md"), "harbour");
        Map<String, String> before = snapshot(at);
        Conversion.run(List.of(root(at)), Conversion.Way.ENCRYPT, null);
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        SwitchHooks.converting = st -> { if (st.equals("remove record")) throw new Killed(); };   // every file opened, the record still there
        try { assertThrows(Killed.class, () -> Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null)); }
        finally { SwitchHooks.converting = null; }
        Layer.letGoRoot(Layer.platform(at).toAbsolutePath().normalize(), null);
        try {
            Layer.ANSWER_AS_WINDOWS = true;
            Conversion.Look look = Conversion.look(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN);
            assertTrue(look.clear(), look.findings().toString());
            Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        } finally { Layer.ANSWER_AS_WINDOWS = null; }
        sameTree(before, snapshot(at), "opened whole");
    }

    /** A folder its owner may not write, with files, a long name and a folder of the same kind in it; and a file beside it. */
    private static void shutTree(Path at) throws IOException {
        Path shut = Files.createDirectories(at.resolve("raw").resolve("shut")), inner = Files.createDirectory(shut.resolve("inner"));
        Files.writeString(shut.resolve("a.md"), "lamp");
        Files.writeString(shut.resolve("y".repeat(150) + ".md"), "a long name");
        Files.writeString(inner.resolve("c.md"), "keeper");
        Files.setLastModifiedTime(Files.writeString(at.resolve("raw").resolve("open.md"), "beside it"), FileTime.fromMillis(1_650_000_000_000L));
        for (Path f : List.of(shut.resolve("a.md"), shut.resolve("y".repeat(150) + ".md"), inner.resolve("c.md"))) Files.setLastModifiedTime(f, FileTime.fromMillis(1_600_000_000_000L + f.getFileName().toString().length()));
        Files.setPosixFilePermissions(inner, PosixFilePermissions.fromString("r-x------"));
        Files.setLastModifiedTime(inner, FileTime.fromMillis(1_500_000_000_000L));
        Files.setPosixFilePermissions(shut, PosixFilePermissions.fromString("r-xr-x---"));
        Files.setLastModifiedTime(shut, FileTime.fromMillis(1_400_000_000_000L));
    }

    /**
     * A folder its owner may not write (r-x), on Linux and macOS: its twin is its owner's to write while the job fills it, and takes the
     * folder's own mode at the end of its step; its source is opened just before what is in it is removed. Each way, with every mode exact,
     * and with a stop at each step of it, the run going on in a new process.
     */
    @Test
    void aFolderItsOwnerMayNotWriteGoesEachWayWithEveryModeExactAndAStopAtEachStep() throws Exception {
        assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"), "the modes of Linux and macOS");
        Path at = Files.createDirectory(tmp.resolve("lib"));
        shutTree(at);
        Map<String, String> before = snapshot(at), stopped = snapshot(at, false);
        LibraryKey key = new LibraryKey(Keys.newKeyBytes());
        AtomicInteger steps = new AtomicInteger();
        SwitchHooks.converting = st -> steps.incrementAndGet();
        Conversion.run(List.of(new Conversion.Root(at, Layer.LIBRARY, key, RootRecord.PERSON, "lib_shut")), Conversion.Way.ENCRYPT, null);
        int encryptSteps = steps.getAndSet(0);
        newProcess(at);
        sameTree(before, snapshot(Layer.wrap(at, new Keys.RecordSource(Layer.LIBRARY, null))), "every mode exact through the layer");
        newProcess(at);
        Conversion.run(List.of(Conversion.Root.toOpen(at, Layer.LIBRARY)), Conversion.Way.OPEN, null);
        int openSteps = steps.get();
        SwitchHooks.converting = null;
        sameTree(before, snapshot(at), "every mode exact, opened again");
        for (int k = 1; k <= encryptSteps; k++) {
            Path e = Files.createDirectory(tmp.resolve("e" + k));
            shutTree(e);
            Conversion.Root root = new Conversion.Root(e, Layer.LIBRARY, key, RootRecord.PERSON, "lib_shut");
            int stop = k;
            AtomicInteger n = new AtomicInteger();
            SwitchHooks.converting = st -> { if (n.incrementAndGet() == stop) throw new Killed(); };
            try { Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null); fail("not stopped at " + k); } catch (Killed killed) { /* as a kill */ }
            finally { SwitchHooks.converting = null; }
            newProcess(e);
            Conversion.run(List.of(root), Conversion.Way.ENCRYPT, null);
            newProcess(e);
            sameTree(stopped, snapshot(Layer.wrap(e, new Keys.RecordSource(Layer.LIBRARY, null)), false), "encrypting stopped at step " + k);
            newProcess(e);
        }
        for (int k = 1; k <= openSteps; k++) {
            Path o = Files.createDirectory(tmp.resolve("o" + k));
            shutTree(o);
            Conversion.run(List.of(new Conversion.Root(o, Layer.LIBRARY, key, RootRecord.PERSON, "lib_shut")), Conversion.Way.ENCRYPT, null);
            newProcess(o);
            int stop = k;
            AtomicInteger n = new AtomicInteger();
            SwitchHooks.converting = st -> { if (n.incrementAndGet() == stop) throw new Killed(); };
            try { Conversion.run(List.of(Conversion.Root.toOpen(o, Layer.LIBRARY)), Conversion.Way.OPEN, null); fail("not stopped at " + k); } catch (Killed killed) { /* as a kill */ }
            finally { SwitchHooks.converting = null; }
            newProcess(o);
            Conversion.run(List.of(Conversion.Root.toOpen(o, Layer.LIBRARY)), Conversion.Way.OPEN, null);
            sameTree(stopped, snapshot(o, false), "opening stopped at step " + k);
        }
    }

    // ---- the trees ----

    private Conversion.Root root(Path at) { return new Conversion.Root(at, Layer.LIBRARY, new LibraryKey(Keys.newKeyBytes()), RootRecord.PERSON, "lib_x"); }

    private static void tree(Path root, Path dir, SplittableRandom r, int depth, boolean top) throws IOException {
        int n = 2 + r.nextInt(6);
        for (int i = 0; i < n; i++) {
            boolean folder = depth < 9 && r.nextInt(4) == 0;
            List<String> pool = folder ? FOLDERS : FILES;
            String name = !top && r.nextInt(12) == 0 ? BELOW.get(r.nextInt(BELOW.size())) : pool.get(r.nextInt(pool.size()));
            Path x = dir.resolve(name);
            if (Files.exists(x, LinkOption.NOFOLLOW_LINKS)) continue;
            if (folder) {
                Files.createDirectory(x);
                tree(root, x, r, depth + 1, false);
                setMode(x, r, true);
                Files.setLastModifiedTime(x, FileTime.fromMillis(1_600_000_000_000L + r.nextLong(100_000_000_000L)));
            } else {
                int size = r.nextInt(40) == 0 ? 2_000_000 + r.nextInt(1_000_000) : SIZES[r.nextInt(SIZES.length)];
                byte[] b = new byte[size];
                r.nextBytes(b);
                Files.write(x, b);
                setMode(x, r, false);
                Files.setLastModifiedTime(x, FileTime.fromMillis(1_600_000_000_000L + r.nextLong(100_000_000_000L)));
            }
        }
    }

    /** A file's or folder's mode where the disk keeps modes; on Windows its read-only, hidden and system marks. */
    static String mode(Path x) throws IOException {
        if (x.getFileSystem().supportedFileAttributeViews().contains("posix")) return PosixFilePermissions.toString(Files.readAttributes(x, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).permissions());
        DosFileAttributes d = Files.readAttributes(x, DosFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return (d.isReadOnly() ? "r" : "-") + (d.isHidden() ? "h" : "-") + (d.isSystem() ? "s" : "-");
    }

    /** A mode of every kind (A-L2); on Windows the marks at random, read-only among them. */
    static void setMode(Path x, SplittableRandom r, boolean folder) throws IOException {
        if (x.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(x, PosixFilePermissions.fromString(folder ? FOLDER_MODES[r.nextInt(FOLDER_MODES.length)] : MODES[r.nextInt(MODES.length)]));
            return;
        }
        DosFileAttributeView v = Files.getFileAttributeView(x, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        v.setHidden(r.nextInt(3) == 0);
        v.setSystem(r.nextInt(5) == 0);
        v.setReadOnly(r.nextInt(4) == 0);
    }

    /** Links inside the tree: relative, absolute, to a folder, to nothing. */
    private static void links(Path root, SplittableRandom r) throws IOException {
        List<Path> all = new ArrayList<>(), dirs = new ArrayList<>(List.of(root));
        try (var s = Files.walk(root)) { s.forEach(p -> { if (!p.equals(root)) all.add(p); if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !p.equals(root) && Files.isWritable(p)) dirs.add(p); }); }   // a link made where its owner may write
        for (int i = 0; i < 3 && !all.isEmpty(); i++) {
            Path to = all.get(r.nextInt(all.size())), in = dirs.get(r.nextInt(dirs.size())), at = in.resolve("link" + i);
            if (Files.exists(at, LinkOption.NOFOLLOW_LINKS) || to.equals(in)) continue;   // a folder's link to itself has an empty relative target
            Files.createSymbolicLink(at, r.nextBoolean() ? in.relativize(to) : to);
        }
        Path at = dirs.get(r.nextInt(dirs.size())).resolve("to nothing");
        if (!Files.exists(at, LinkOption.NOFOLLOW_LINKS)) Files.createSymbolicLink(at, Path.of("missing.md"));
    }

    /**
     * Every entry under {@code root}: a folder's mode (and its time, {@code folderTimes}: after a stop, a folder's time may be the
     * conversion's), a file's sum, size, mode and time, a link's target. The root's own record and mark are left out.
     */
    static Map<String, String> snapshot(Path root, boolean folderTimes) throws IOException {
        Map<String, String> out = new TreeMap<>();
        walk(root, root, "", out, folderTimes);
        return out;
    }

    static Map<String, String> snapshot(Path root) throws IOException { return snapshot(root, true); }

    private static void walk(Path root, Path dir, String rel, Map<String, String> out, boolean folderTimes) throws IOException {
        List<Path> kids = new ArrayList<>();
        try (DirectoryStream<Path> d = Files.newDirectoryStream(dir)) { for (Path x : d) kids.add(x); }
        for (Path x : kids) {
            String n = x.getFileName().toString(), r = rel.isEmpty() ? n : rel + "/" + n;
            if (rel.isEmpty() && Keys.ownedName(n)) continue;
            BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (a.isSymbolicLink()) out.put(r, "link " + Files.readSymbolicLink(x));
            else if (a.isDirectory()) {
                boolean stays = r.equals("catalog");   // the folder the caps database stays clear in: its time is the conversion's
                out.put(r, "folder " + mode(x) + (stays || !folderTimes ? "" : " " + a.lastModifiedTime().toMillis()));
                walk(root, x, r, out, folderTimes);
            } else out.put(r, "file " + sum(x) + " " + a.size() + " " + mode(x) + " " + a.lastModifiedTime().toMillis());
        }
    }

    /** {@code before} as a tree reads once encrypted ({@code sealed}: the caps database lies outside the layer) or plain again: the lease's files let go. */
    private static Map<String, String> without(Map<String, String> before, boolean sealed) {
        Map<String, String> out = new TreeMap<>(before);
        out.keySet().removeIf(k -> k.startsWith("catalog/serve.lock") || sealed && k.startsWith("catalog/spend-caps.db"));
        return out;
    }

    /** The two trees the same; else the entries that differ, named. */
    static void sameTree(Map<String, String> want, Map<String, String> got, String what) {
        if (want.equals(got)) return;
        List<String> d = new ArrayList<>();
        for (String k : want.keySet()) if (!got.containsKey(k)) d.add("missing " + k + " = " + want.get(k)); else if (!want.get(k).equals(got.get(k))) d.add("changed " + k + ": " + want.get(k) + " -> " + got.get(k));
        for (String k : got.keySet()) if (!want.containsKey(k)) d.add("extra " + k + " = " + got.get(k));
        fail(what + ": " + d.size() + " differ: " + String.join("\n", d.subList(0, Math.min(8, d.size()))));
    }

    private static Map<String, byte[]> contents(Path root) throws IOException {
        Map<String, byte[]> out = new TreeMap<>();
        try (var s = Files.walk(root)) {
            for (Path p : s.toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (rel.startsWith("catalog/serve.lock") || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                out.put(rel, Files.readAllBytes(p));
            }
        }
        return out;
    }

    private static String sum(Path f) throws IOException {
        try (InputStream in = Files.newInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[1 << 16];
            for (int k; (k = in.read(b)) > 0; ) md.update(b, 0, k);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** No name under {@code at} opens under the encrypted root's keys, and no file begins with the layer's magic. */
    private static void noSealed(Path at, Seal.Keys k) throws IOException {
        try (var s = Files.walk(at)) {
            for (Path p : s.toList()) {
                if (p.equals(at)) continue;
                String n = p.getFileName().toString();
                if (SealedRoot.form(n) == SealedRoot.Form.INLINE) { byte[] b = Seal.unbase32(n, 0); assertTrue(b == null || k.openName(b) == null, "a sealed name left: " + p); }
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Files.size(p) >= Seal.HEADER) {
                    byte[] h = new byte[Seal.HEADER];
                    try (InputStream in = Files.newInputStream(p)) { in.readNBytes(h, 0, h.length); }
                    assertNotNull(k.headerProblem(h, Seal.KIND_CONTENT), "a sealed file left: " + p);
                    assertNotNull(k.headerProblem(h, Seal.KIND_NAME), "a long name's record left: " + p);
                }
            }
        } catch (NoSuchFileException gone) { fail(gone); }
    }
}
