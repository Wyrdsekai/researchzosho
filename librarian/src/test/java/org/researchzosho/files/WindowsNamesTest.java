package org.researchzosho.files;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Names and Windows. A listing leaves out exactly what this system makes no path of, its own path parser asked: on Windows a name with
 * {@code < > : " | ? *}, a control character or a space at its end, or with a backslash, which an encrypted library written on Linux or macOS
 * may hold (its names are sealed on disk, so the disk takes them anywhere). Such an entry is left out, never thrown, and stays whole on the
 * disk; the layer says it once per folder in the program's log (how many and one name on disk, nothing of a clear name); a folder that holds
 * nothing else is not removed, with a sentence that says why. A name the parser takes, a device's or one that ends in a dot, never reaches
 * the disk in an encrypted library: the program makes it, lists it, reads it and removes it there like any other. What a PLAIN folder on
 * Windows could not hold is another question, the layer's for the program ({@link Layer#notHeldPlain}). Off Windows the tests take Windows's
 * parser as it was measured there; on Windows its own. The entries written on another system are made as that system leaves them: a file of
 * the layer's whose name on disk is changed to the sealed name.
 */
class WindowsNamesTest {
    @TempDir Path tmp;
    private final BiPredicate<FileSystem, String> was = SealedRoot.PATH_OF;

    @AfterEach void back() { SealedRoot.PATH_OF = was; }

    /** Windows's path parser as measured there: it refuses {@code < > : " | ? *}, a control character and a space at a name's end, and reads a backslash or a slash as two names. */
    static boolean windowsParser(FileSystem fs, String name) {
        for (char c : name.toCharArray()) if (c < 0x20 || "<>:\"|?*\\/".indexOf(c) >= 0) return false;
        return !name.isEmpty() && !name.endsWith(" ");
    }

    /** Windows's rule for a listing: its own parser on Windows, the stand-in for it elsewhere. */
    static void windowsRule() { if (!Seal.WINDOWS) SealedRoot.PATH_OF = WindowsNamesTest::windowsParser; }

    /** Names Windows's paths refuse, written on another system: a file each, a folder with a file in it, and a long one (its record beside it). */
    static final String LONG_REFUSED = "a long name written on another system, with a question in it? ".repeat(3) + "notes.md";
    static final List<String> REFUSED = List.of("what?.md", "ends in a space ", "tab\there.md", "back\\slash.md", LONG_REFUSED);
    static final String REFUSED_FOLDER = "notes: old";
    /** Names Windows's paths take, though a plain folder there cannot hold them: in an encrypted library they are names like any. */
    static final List<String> TAKEN = List.of("con.md", "ends in a dot.", "aux");
    static final List<String> KEPT = List.of("kept.md", "灯台守の日記.md", "console.md", "a long name that any system takes, kept on a shelf ".repeat(4) + "kept.md");

    @Test
    void theNamesAPlainFolderOnWindowsCannotHold() {
        Map<String, String> refused = Map.ofEntries(
                Map.entry("what?.md", "holds the character ?"), Map.entry("notes: old", "holds the character :"), Map.entry("say \"so\".md", "holds the character \""),
                Map.entry("a<b.md", "holds the character <"), Map.entry("a>b.md", "holds the character >"), Map.entry("a|b.md", "holds the character |"),
                Map.entry("a*b.md", "holds the character *"), Map.entry("back\\slash.md", "holds the character \\"), Map.entry("tab\there.md", "holds a control character"),
                Map.entry("ends in a space ", "ends in a space"), Map.entry("ends in a dot.", "ends in a dot"), Map.entry("con", "is a name Windows keeps for a device"),
                Map.entry("CON.txt", "is a name Windows keeps for a device"), Map.entry("nul.md", "is a name Windows keeps for a device"),
                Map.entry("Com1", "is a name Windows keeps for a device"), Map.entry("lpt9.log", "is a name Windows keeps for a device"),
                Map.entry("aux", "is a name Windows keeps for a device"), Map.entry("com¹", "is a name Windows keeps for a device"),
                Map.entry("nul .txt", "is a name Windows keeps for a device"), Map.entry("prn.tar.gz", "is a name Windows keeps for a device"));
        for (Map.Entry<String, String> e : refused.entrySet()) assertEquals(e.getValue(), SealedRoot.notAWindowsName(e.getKey()), e.getKey());
        for (String fine : List.of("notes.md", "console.md", "con-notes.md", "connect", "comet", "lpt", "com10", ".hidden", "a.b.c", "灯台守の日記.md", "x".repeat(200), "a name with spaces.md"))
            assertNull(SealedRoot.notAWindowsName(fine), fine);
    }

    /** The listing's rule is this system's own parser: what it makes a path of, as that one name, is listed. On Windows the stand-in answers as the parser does. */
    @Test
    void theListingAsksThisSystemsOwnParser() {
        FileSystem fs = FileSystems.getDefault();
        for (String n : List.of("con.md", "notes.", "aux.txt", "nul", "kept.md", "灯台守の日記.md")) assertTrue(SealedRoot.pathOf(fs, n), n);
        assertFalse(SealedRoot.pathOf(fs, "a/b.md"), "two names");
        for (String n : REFUSED) assertEquals(!Seal.WINDOWS, SealedRoot.pathOf(fs, n), n);
        assertEquals(!Seal.WINDOWS, SealedRoot.pathOf(fs, REFUSED_FOLDER));
        if (Seal.WINDOWS) {
            List<String> all = new ArrayList<>(REFUSED);
            all.addAll(TAKEN);
            all.addAll(KEPT);
            all.addAll(List.of(REFUSED_FOLDER, "c:notes", "a/b.md", "notes.", "nul", "a<b.md", "a|b.md", "say \"so\".md", "a*b.md"));
            for (String n : all) assertEquals(SealedRoot.pathOf(fs, n), windowsParser(fs, n), "the stand-in answers as Windows's parser: " + n);
        }
    }

    /** {@code name} made in the folder {@code clear} of the root on {@code disk}, as another system leaves it: a file's sealed name on disk changed to its. */
    static void madeElsewhere(Path disk, byte[] key, Path clear, String name, boolean folder) throws Exception {
        SealedRoot view = new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(key, 1));
        Seal.Keys k = new Seal.Keys(key, 1);
        Path dirOnDisk = view.disk(Layer.platform(clear));
        String stand = "made-" + Integer.toHexString(name.hashCode());
        if (folder) Files.writeString(Files.createDirectories(clear.resolve(stand)).resolve("inner.md"), "a note in it");
        else Files.writeString(clear.resolve(stand), "the words of " + name.length() + " letters", StandardCharsets.UTF_8);
        if (Seal.Keys.isLong(name)) view.ensureNameFile(dirOnDisk, name);   // its record, as the other system made it
        Files.move(dirOnDisk.resolve(k.diskName(stand)), dirOnDisk.resolve(k.diskName(name)));
    }

    static Set<String> listed(Path dir) throws Exception {
        try (Stream<Path> s = Files.list(dir)) { return s.map(p -> p.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new)); }
    }

    static ListAppender<ILoggingEvent> listen() {
        ListAppender<ILoggingEvent> said = new ListAppender<>();
        said.start();
        ((Logger) LoggerFactory.getLogger(SealedProvider.class)).addAppender(said);
        return said;
    }

    static void stop(ListAppender<ILoggingEvent> said) { ((Logger) LoggerFactory.getLogger(SealedProvider.class)).detachAppender(said); }

    /**
     * A name Windows's paths take never reaches the disk in an encrypted library: made there by the program (written, moved onto, a folder
     * made), it is listed, read back and removed like any other, and a folder that holds such names is removed with them. Nothing is said.
     */
    @Test
    void aNameItsPathsTakeIsMadeListedReadAndRemovedLikeAnyOther() throws Exception {
        windowsRule();
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(65));
        Path shelf = Files.createDirectories(root.resolve("shelf"));
        ListAppender<ILoggingEvent> said = listen();
        try {
            Files.writeString(shelf.resolve("con.md"), "a note on consoles");
            Files.writeString(shelf.resolve("notes."), "a note with a dot");
            Files.writeString(shelf.resolve("draft.md"), "a draft");
            Files.move(shelf.resolve("draft.md"), shelf.resolve("aux.txt"));
            Files.writeString(Files.createDirectory(shelf.resolve("nul")).resolve("inner.md"), "a note in a folder");
            assertEquals(Set.of("aux.txt", "con.md", "notes.", "nul"), listed(shelf));
            assertEquals(Set.of("inner.md"), listed(shelf.resolve("nul")));
            assertEquals("a note on consoles", Files.readString(shelf.resolve("con.md")));
            assertEquals("a note with a dot", Files.readString(shelf.resolve("notes.")));
            assertEquals("a draft", Files.readString(shelf.resolve("aux.txt")));
            assertEquals("a note in a folder", Files.readString(shelf.resolve("nul").resolve("inner.md")));
            Files.delete(shelf.resolve("con.md"));
            Files.delete(shelf.resolve("notes."));
            assertEquals(Set.of("aux.txt", "nul"), listed(shelf));
            try (Stream<Path> w = Files.walk(shelf)) { for (Path x : w.sorted(Comparator.reverseOrder()).toList()) Files.delete(x); }   // the folder that holds them, removed with them
            assertFalse(Files.exists(shelf));
            assertEquals(Set.of(), listed(root));
            assertEquals(List.of(), said.list, "nothing left out, nothing said");
        } finally { stop(said); }
        try (Stream<Path> s = Files.list(disk)) { assertTrue(s.allMatch(x -> SealedRoot.form(x.getFileName().toString()) == SealedRoot.Form.FOREIGN), "nothing of theirs left on the disk"); }
    }

    @Test
    void namesItsPathsRefuseAreLeftOutSaidOnceAndKeptWholeAndTheOthersListed() throws Exception {
        windowsRule();
        byte[] key = SealedLayerTest.key(71);
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key);
        Path shelf = Files.createDirectories(root.resolve("shelf"));
        for (String n : KEPT) Files.writeString(shelf.resolve(n), "kept: " + n.length(), StandardCharsets.UTF_8);
        for (String n : REFUSED) madeElsewhere(disk, key, shelf, n, false);
        madeElsewhere(disk, key, shelf, REFUSED_FOLDER, true);
        for (String n : TAKEN) madeElsewhere(disk, key, shelf, n, false);
        Seal.Keys k = new Seal.Keys(key, 1);
        Set<String> refusedOnDisk = new TreeSet<>();
        for (String n : REFUSED) refusedOnDisk.add(k.diskName(n));
        refusedOnDisk.add(k.diskName(REFUSED_FOLDER));
        TreeSet<String> shown = new TreeSet<>(KEPT);
        shown.addAll(TAKEN);
        SealedRoot view = new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(key, 1));
        ListAppender<ILoggingEvent> said = listen();
        try {
            assertEquals(shown, listed(shelf), "the names its paths take listed, the others left out, never thrown");
            assertEquals(1, said.list.size(), said.list.toString());
            // how many, the folder on disk and one name on disk: nothing of a clear name, not a character of it, not why
            String line = said.list.get(0).getFormattedMessage(), at = "On disk one of them is ", end = ". They stay as they are and open there.";
            String one = line.contains(at) && line.endsWith(end) ? line.substring(line.indexOf(at) + at.length(), line.length() - end.length()) : "";
            assertTrue(refusedOnDisk.contains(one), "one name on disk of those left out: " + line);
            assertEquals("6 files or folders in the encrypted folder " + view.disk(Layer.platform(shelf)) + " are left out of its listing here: they were written on "
                    + "another system under names this system makes no path of. " + at + one + end, line);
            assertEquals(shown, listed(shelf));
            assertEquals(1, said.list.size(), "said once for the folder");
        } finally { stop(said); }
        // a walk passes them; what is listed reads, those written elsewhere under the names its paths take among them
        try (Stream<Path> w = Files.walk(root)) { assertEquals(2 + KEPT.size() + TAKEN.size(), w.count(), "the root, the shelf and what it lists"); }
        for (String n : KEPT) assertEquals("kept: " + n.length(), Files.readString(shelf.resolve(n)));
        for (String n : TAKEN) assertEquals("the words of " + n.length() + " letters", Files.readString(shelf.resolve(n)));
        // the guard finds every file the layer's, and counts the names a plain folder on Windows cannot hold (the folder's own and those of the shelf)
        assertTrue(SealGuard.check(view).isEmpty());
        assertEquals(REFUSED.size() + 1 + TAKEN.size(), SealGuard.NOT_WINDOWS_NAMES.get(view.root));
        // a folder that holds nothing else: not removed, with the sentence; what it holds stays
        Path box = Files.createDirectories(root.resolve("box"));
        madeElsewhere(disk, key, box, "what?.md", false);
        madeElsewhere(disk, key, box, "a|b", true);
        assertEquals(Set.of(), listed(box));
        FileSystemException refused = assertThrows(FileSystemException.class, () -> Files.delete(box));
        assertEquals(box + ": the folder is not empty: it holds 2 files or folders written on another system under names this system makes no path of, which its "
                + "listing here leaves out. It is not removed. Rename or remove them where the library was written, then remove the folder again", refused.getMessage());
        assertTrue(Files.isDirectory(box));
        try (Stream<Path> s = Files.list(view.disk(Layer.platform(box)))) { assertEquals(2, s.count(), "both stay on the disk"); }
    }

    @Test
    void offWindowsEveryNameIsListed() throws Exception {
        assumeFalse(Seal.WINDOWS, "Windows's own rule (the tests above)");
        byte[] key = SealedLayerTest.key(72);
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key);
        Path shelf = Files.createDirectories(root.resolve("shelf"));
        for (String n : KEPT) Files.writeString(shelf.resolve(n), "kept", StandardCharsets.UTF_8);
        List<String> written = new ArrayList<>(REFUSED);
        written.addAll(TAKEN);
        for (String n : written) Files.writeString(shelf.resolve(n), "the words of " + n.length() + " letters", StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectories(shelf.resolve(REFUSED_FOLDER)).resolve("inner.md"), "a note in it");
        TreeSet<String> all = new TreeSet<>(KEPT);
        all.addAll(written);
        all.add(REFUSED_FOLDER);
        assertEquals(all, listed(shelf));
        for (String n : written) assertEquals("the words of " + n.length() + " letters", Files.readString(shelf.resolve(n)));
        assertInstanceOf(DirectoryNotEmptyException.class, assertThrows(FileSystemException.class, () -> Files.delete(shelf)));
        SealedRoot view = new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(key, 1));
        assertTrue(SealGuard.check(view).isEmpty());
        assertEquals(written.size() + 1, SealGuard.NOT_WINDOWS_NAMES.get(view.root), "counted here too: a plain folder on Windows could not hold them");
        assertEquals(new Layer.NotHeldPlain(0, null), Layer.notHeldPlain(root), "a plain folder here holds them all");
    }

    /** Each file and folder under {@code disk} by its path, with its size and time: what a walk that writes nothing leaves as it was. */
    static Map<String, String> asTheyLie(Path disk) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> w = Files.walk(disk)) {
            for (Path x : w.toList()) {
                BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class);
                out.put(disk.relativize(x).toString(), a.size() + " " + a.lastModifiedTime());
            }
        }
        return out;
    }

    /**
     * The layer's question for the program before an encrypted library is made plain: how many of its files and folders a plain folder on
     * this system could not hold, and one of them by its path on disk. On Windows both kinds count, the names its paths refuse and the names
     * they take (a device's, a dot at the end); a folder counts once, with what is in it. On Linux and macOS none. A walk of the names on
     * disk: nothing written, no clear name in the answer.
     */
    @Test
    void howManyAPlainFolderHereCouldNotHold() throws Exception {
        windowsRule();
        byte[] key = SealedLayerTest.key(73);
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key);
        Path shelf = Files.createDirectories(root.resolve("shelf")), jobs = Files.createDirectories(root.resolve("catalog").resolve("jobs"));
        for (String n : KEPT) Files.writeString(shelf.resolve(n), "kept", StandardCharsets.UTF_8);
        for (String n : REFUSED) madeElsewhere(disk, key, shelf, n, false);
        madeElsewhere(disk, key, shelf, REFUSED_FOLDER, true);
        Files.writeString(shelf.resolve("con.md"), "made here");
        Files.writeString(Files.createDirectory(shelf.resolve("nul")).resolve("aux.txt"), "in a folder that counts once");
        Files.writeString(jobs.resolve("notes."), "deeper down");
        Files.writeString(jobs.resolve("J-1.md"), "a job");
        int expected = REFUSED.size() + 1 + 3;   // the refused, their folder, con.md, nul (once, with aux.txt in it), catalog/jobs/notes.
        SealedRoot view = new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(key, 1));
        Map<String, String> before = asTheyLie(disk);
        Layer.NotHeldPlain onWindows = view.notHeldPlain(true);
        assertEquals(expected, onWindows.count());
        String one = onWindows.oneOnDisk();
        for (String part : one.split("[/\\\\]")) assertTrue(SealedRoot.form(part) != SealedRoot.Form.FOREIGN, "names on disk alone: " + one);
        assertTrue(Files.exists(disk.resolve(one), LinkOption.NOFOLLOW_LINKS), one);
        List<String> clear = new ArrayList<>(REFUSED);
        clear.addAll(List.of(REFUSED_FOLDER, "con.md", "nul", "aux.txt", "notes.", "shelf", "catalog", "jobs"));
        for (String n : clear) assertFalse(one.contains(n.strip()), "no clear name in the answer: " + one);
        assertEquals(new Layer.NotHeldPlain(0, null), view.notHeldPlain(false), "on Linux and macOS: none");
        assertEquals(Seal.WINDOWS ? expected : 0, Layer.notHeldPlain(root).count(), "the layer asks this system");
        assertEquals(Seal.WINDOWS ? expected : 0, Layer.notHeldPlain(jobs).count(), "any path of the root asks for the whole root");
        assertEquals(new Layer.NotHeldPlain(0, null), Layer.notHeldPlain(tmp), "a plain folder: none");
        assertEquals(before, asTheyLie(disk), "nothing written, nothing changed");
    }

    /**
     * A name of the layer's form that does not open under the root's keys (a clear one a stopped opening leaves, of letters alone as a sealed
     * name looks) is not the library's: the plain-folder question neither counts it nor walks into it, and never stops on it as "changed
     * outside the library". The library's own names are counted as before.
     */
    @Test
    void aNameThatOnlyLooksSealedIsNotTheLibrarysAndTheQuestionGoesOn() throws Exception {
        byte[] key = SealedLayerTest.key(74);
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key);
        Files.writeString(Files.createDirectories(root.resolve("shelf")).resolve("con.md"), "made here");   // the library's: counted
        Path clear = Files.createDirectories(disk.resolve("abcdefghijklmnopqrstuvwxyz23"));   // on the disk as it lies, of letters alone
        Files.writeString(clear.resolve("aux.md"), "a clear file in it");
        Files.writeString(disk.resolve("z".repeat(30)), "a clear file of letters alone");
        SealedRoot view = new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(key, 1));
        assertEquals(1, view.notHeldPlain(true).count(), "the library's own con.md alone");
    }
}
