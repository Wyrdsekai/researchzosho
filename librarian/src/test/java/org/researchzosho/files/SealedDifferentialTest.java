package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.AtomicWrite;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The encrypting layer against a plain folder: seeded random sequences of what the library does with files (create, write at a position,
 * append, truncate, read at a position, size, move, replace, copy, delete, list, walk, times, modes, temporary files and folders), the
 * same on both, every answer and the final clear tree with its modes compared (an error by its kind: its words name the folder each was given). The names include long ones (in Japanese among
 * them) and both sides of the 143-byte line, so a rename crosses it both ways, and both sides of the 255-byte line no system takes a
 * name past. The seed is said on a failure (SEAL_SEED=N and
 * SEAL_SEQUENCES=1 in the environment run it again). Then two threads on one root. On Windows the plain folder is NTFS and the modes are
 * its attributes (read-only, hidden, system): a copy there keeps its source's time and attributes, and with COPY_ATTRIBUTES its access
 * list, on both; where Windows answers otherwise than Linux (a file on the way of a path, a name too long), the layer answers as Windows.
 */
class SealedDifferentialTest {
    static final List<String> DIRS = List.of("", "catalog", "catalog/jobs", "灯台の記録を集めた長い名前の棚".repeat(4), "shelf");
    static final List<String> FILES = List.of("a.md", "b.json", "log.jsonl", ".hidden", "灯台守の日記.md", "x".repeat(143), "y".repeat(144),
            "調べものの長い題名".repeat(6) + ".ja.json", "jobs", "z".repeat(255), "w".repeat(256), "灯".repeat(85), "灯".repeat(86));
    static final int SEQUENCES = Integer.getInteger("seal.sequences", 2000), OPS = 40;

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void thousandsOfSequencesAnswerAsAPlainFolderDoes(@TempDir Path tmp) throws Exception { sequences(tmp); }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @Timeout(value = 30, unit = TimeUnit.MINUTES)   // 2,000 sequences take about 8 minutes on an NTFS disk (600 took 146 s), past the encrypted run's 5 for a test
    void thousandsOfSequencesAnswerAsAPlainFolderDoesOnWindows(@TempDir Path tmp) throws Exception { sequences(tmp); }

    private void sequences(Path tmp) throws Exception {
        String given = System.getenv("SEAL_SEED");
        long seed = given != null && !given.isBlank() ? Long.parseLong(given.strip()) : Long.getLong("seal.seed", new SplittableRandom().nextLong());
        int sequences = System.getenv("SEAL_SEQUENCES") != null ? Integer.parseInt(System.getenv("SEAL_SEQUENCES").strip()) : SEQUENCES;
        Path plain = tmp.resolve("plain"), sealedDisk = tmp.resolve("sealed"), sealed = SwitchHooks.seal(sealedDisk, SealedLayerTest.key(30));
        Files.createDirectories(plain);
        Files.createDirectories(sealed);
        // where the system counts a name in characters (macOS, Windows), a name of more than 255 bytes in fewer characters is the
        // system's and not the layer's (namesOf255And256Bytes...): the names written in letters of three bytes past 229 bytes are left
        // out here, as the temporary name AtomicWrite gives them crosses 255 bytes in fewer than 255 characters
        List<String> files = byCharacters(tmp) ? FILES.stream().filter(n -> n.getBytes(StandardCharsets.UTF_8).length <= 229 || n.length() > 229).toList() : FILES;
        for (int q = 0; q < sequences; q++) {
            long s = seed + q;
            empty(plain);
            empty(sealed);
            SplittableRandom r = new SplittableRandom(s);
            List<String> done = new ArrayList<>();
            for (int i = 0; i < OPS; i++) {
                Op op = Op.of(r, files);
                done.add(op.toString());
                String a = op.apply(plain), b = op.apply(sealed);
                if (System.getenv("SEAL_TRACE") != null && kind(a).equals(kind(b)) && !tree(plain).equals(tree(sealed)))
                    fail("seed " + s + ", step " + i + ", " + op + " answered alike (" + a + ") but the trees parted:\n  plain:     " + tree(plain) + "\n  encrypted: " + tree(sealed) + "\n  steps: " + String.join(" | ", done));
                if (!kind(a).equals(kind(b)) && !bothRefusedForALongName(op, a, b)) fail("seed " + s + " (SEAL_SEED=" + s + " SEAL_SEQUENCES=1 in the environment), step " + i + ", " + op + ":\n  plain:     " + a + "\n  encrypted: " + b + "\n  steps: " + String.join(" | ", done));
            }
            assertEquals(tree(plain), tree(sealed), "seed " + s + ": the clear trees at the end");
        }
        assertTrue(SealGuard.check(new SealedRoot(sealedDisk, SealedRoot.fixed(SealedLayerTest.key(30), 1))).isEmpty(), "every file and name on disk the layer's, seed " + seed);
    }

    /** One step, made from the random numbers; applied to a root, it says what happened (an answer, or the kind of error). */
    record Op(int kind, String file, String other, long pos, int len, long seed) {
        static Op of(SplittableRandom r, List<String> files) {
            String dir = DIRS.get(r.nextInt(DIRS.size())), f = files.get(r.nextInt(files.size()));
            String dir2 = DIRS.get(r.nextInt(DIRS.size())), f2 = files.get(r.nextInt(files.size()));
            int kind = r.nextInt(20);
            long pos = r.nextInt(4) == 0 ? r.nextInt(3 * 4068 + 50) : r.nextInt(200);
            int len = r.nextInt(5) == 0 ? r.nextInt(9000) : r.nextInt(300);
            return new Op(kind, dir.isEmpty() ? f : dir + "/" + f, dir2.isEmpty() ? f2 : dir2 + "/" + f2, pos, len, r.nextLong());
        }

        byte[] bytes(int n) { byte[] b = new byte[n]; new SplittableRandom(seed).nextBytes(b); return b; }

        String apply(Path root) {
            Path p = root.resolve(file), q = root.resolve(other);
            try {
                switch (kind) {
                    case 0 -> { try (FileChannel ch = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { return "wrote " + ch.write(ByteBuffer.wrap(bytes(len)), pos) + ", size " + ch.size(); } }
                    case 1 -> { Files.write(p, bytes(len), StandardOpenOption.CREATE, StandardOpenOption.APPEND); return "appended, size " + Files.size(p); }
                    case 2 -> { try (FileChannel ch = FileChannel.open(p, StandardOpenOption.WRITE)) { ch.position(pos + 3); ch.truncate(pos); return "truncated, size " + ch.size() + ", at " + ch.position(); } }
                    case 3 -> { try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) { ByteBuffer b = ByteBuffer.allocate(len); int n = ch.read(b, pos); return "read " + n + " " + Arrays.hashCode(Arrays.copyOf(b.array(), Math.max(0, n))); } }
                    case 4 -> { return Files.isDirectory(p) ? "a folder" : "size " + Files.size(p); }
                    case 5 -> { Files.move(p, q); return "moved"; }
                    case 6 -> { Files.move(p, q, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); return "moved over"; }
                    case 7 -> { AtomicWrite.bytes(p, bytes(len)); return "replaced, size " + Files.size(p); }
                    case 8 -> { return "removed " + Files.deleteIfExists(p); }
                    case 9 -> { Files.copy(p, q, StandardCopyOption.REPLACE_EXISTING); return "copied, size " + (Files.isDirectory(q) ? "a folder" : Files.size(q)) + kept(p, q, false); }
                    case 10 -> { TreeSet<String> n = new TreeSet<>(); try (DirectoryStream<Path> s = Files.newDirectoryStream(p.getParent())) { for (Path x : s) n.add(x.getFileName() + (Files.isDirectory(x) ? "/" : "")); } return "listed " + n; }
                    case 11 -> { return "walked " + tree(root).keySet(); }
                    case 12 -> { Files.setLastModifiedTime(p, FileTime.fromMillis(1_700_000_000_000L + pos)); return "time " + Files.getLastModifiedTime(p).toMillis(); }
                    case 13 -> { return Files.isDirectory(p) ? "a folder" : "all " + Arrays.hashCode(Files.readAllBytes(p)); }
                    case 14 -> { Files.writeString(p, new String(bytes(len), StandardCharsets.ISO_8859_1), StandardCharsets.ISO_8859_1); return "rewritten, size " + Files.size(p); }
                    case 16 -> { Path t = Files.createTempFile(p.getParent(), "t", ".tmp"); String m = mode(t); Files.delete(t); return "a temporary file, " + m; }
                    case 17 -> { Path t = Files.createTempDirectory(p.getParent(), "t"); String m = mode(t); Files.delete(t); return "a temporary folder, " + m; }
                    case 18 -> { Files.copy(p, q, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES); return "copied with its attributes, " + mode(q) + kept(p, q, true); }
                    case 19 -> {
                        if (dos(p)) {   // Windows: its attributes in place of a mode
                            Files.setAttribute(p, "dos:readonly", pos % 4 >= 2);
                            Files.setAttribute(p, "dos:hidden", pos % 2 == 1);
                        } else Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(MODES.get((int) (pos % MODES.size()))));
                        return "mode set, " + mode(p);
                    }
                    default -> { Files.createDirectories(p); return "made a folder"; }
                }
            } catch (IOException | RuntimeException e) { return "! " + e.getClass().getSimpleName() + " (" + e.getMessage() + ")"; }
        }

        @Override public String toString() { return "op " + kind + " " + shorten(file) + " -> " + shorten(other) + " at " + pos + " len " + len; }
        private static String shorten(String s) { return s.length() > 40 ? s.substring(0, 20) + "…(" + s.length() + ")" : s; }
    }

    static final List<String> MODES = List.of("rwx------", "rwxr-x---", "rwxr-xr-x");   // the owner keeps rwx, so a folder stays one the test can list and empty

    /** A file's mode, where the system has modes; on Windows its attributes that stand in their place (read-only, hidden, system). */
    static String mode(Path p) throws IOException {
        if (dos(p)) { DosFileAttributes d = Files.readAttributes(p, DosFileAttributes.class, LinkOption.NOFOLLOW_LINKS); return (d.isReadOnly() ? "r" : "-") + (d.isHidden() ? "h" : "-") + (d.isSystem() ? "s" : "-"); }
        if (!p.getFileSystem().supportedFileAttributeViews().contains("posix")) return "";
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    /** Whether the system keeps Windows's attributes in place of modes. */
    static boolean dos(Path p) { Set<String> v = p.getFileSystem().supportedFileAttributeViews(); return v.contains("dos") && !v.contains("posix"); }

    /**
     * On Windows, what a copy kept of its source: a file its time of last change, and with COPY_ATTRIBUTES ({@code all}) its access list
     * (a plain copy keeps them there; the attributes are in its mode). Nothing on Linux and macOS, whose answers stay as they were.
     */
    static String kept(Path p, Path q, boolean all) throws IOException {
        if (!dos(p)) return "";
        String out = Files.isRegularFile(q, LinkOption.NOFOLLOW_LINKS) ? ", time " + (Files.getLastModifiedTime(p).equals(Files.getLastModifiedTime(q)) ? "kept" : "its own") : "";
        if (all) out += ", access list " + (Files.getFileAttributeView(p, AclFileAttributeView.class).getAcl().equals(Files.getFileAttributeView(q, AclFileAttributeView.class).getAcl()) ? "the source's" : "its own");
        return out + ", " + mode(q);
    }

    /**
     * Whether both refused a step whose path holds a name over 255 bytes, one saying no such file and the other a name too long. Which of
     * the two the system says first when a folder on the way is missing differs by system call (Linux: unlink and an atomic rename say no
     * such file; chmod says the name is too long); the layer looks at the folder first and says no such file, as most calls do.
     */
    static boolean bothRefusedForALongName(Op op, String a, String b) {
        boolean longName = false;
        for (String f : List.of(op.file(), op.other())) for (String n : f.split("/")) if (n.getBytes(StandardCharsets.UTF_8).length > 255) longName = true;
        Set<String> kinds = Set.of(kind(a), kind(b));
        return longName && kinds.equals(Set.of("! NoSuchFileException", "! FileSystemException"));
    }

    /** An answer without the words of an error (they name the folder each was given). */
    static String kind(String answer) { int at = answer.startsWith("! ") ? answer.indexOf(" (") : -1; return at < 0 ? answer : answer.substring(0, at); }

    /** Every path under a root with what it holds (a folder, or the hash of a file's bytes). */
    static TreeMap<String, String> tree(Path root) throws IOException {
        TreeMap<String, String> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(x -> !x.equals(root)).toList()) out.put(root.relativize(p).toString(), (Files.isDirectory(p) ? "/" : Integer.toString(Arrays.hashCode(Files.readAllBytes(p)))) + " " + mode(p));
        }
        return out;
    }

    static void empty(Path root) throws IOException {
        List<Path> all;
        try (Stream<Path> s = Files.walk(root)) { all = s.filter(x -> !x.equals(root)).sorted(Comparator.reverseOrder()).toList(); }
        for (Path p : all) {
            if (dos(p)) Files.setAttribute(p, "dos:readonly", false);   // Windows does not remove a read-only file
            Files.delete(p);
        }
    }

    /**
     * Whether this system takes a name by its characters, not by its UTF-8 bytes: macOS and Windows take up to 255 characters, Linux up to
     * 255 bytes. The layer takes 255 bytes everywhere, so that a library's names fit on every system.
     */
    static boolean byCharacters(Path tmp) {
        Path probe = tmp.resolve("é".repeat(128));
        try { Files.createFile(probe); Files.delete(probe); return true; } catch (IOException | RuntimeException refused) { return false; }
    }

    @Test
    void namesOf255And256BytesAnswerAsOnAPlainDisk(@TempDir Path tmp) throws Exception {
        Path plain = Files.createDirectories(tmp.resolve("plain")), sealedDisk = tmp.resolve("sealed"), sealed = SwitchHooks.seal(sealedDisk, SealedLayerTest.key(31));
        Files.createDirectories(sealed);
        boolean byCharacters = byCharacters(tmp);
        if (byCharacters) {   // macOS, Windows: 'é' x 128 is 256 bytes in 128 characters, the system's and refused by the layer before anything is written
            Path between = sealed.resolve("é".repeat(128));
            FileSystemException e = assertThrows(FileSystemException.class, () -> Files.writeString(between, "words"));
            assertEquals(between + ": " + Seal.TOO_LONG, e.getMessage());   // in the system's own words: Linux's and macOS's, or Windows's
            assertFalse(Files.exists(between));
            try (Stream<Path> s = Files.list(sealedDisk)) { assertEquals(0, s.count(), "nothing written"); }
            Files.writeString(plain.resolve("é".repeat(128)), "the system's own");
            Files.delete(plain.resolve("é".repeat(128)));
        }
        List<String> answers = new ArrayList<>();
        for (Path root : List.of(plain, sealed)) {
            StringBuilder said = new StringBuilder();
            Files.writeString(root.resolve("a.md"), "words");
            for (String n : byCharacters ? List.of("q".repeat(255), "q".repeat(256), "é".repeat(127) + "q") : List.of("q".repeat(255), "q".repeat(256), "é".repeat(127) + "q", "é".repeat(128))) {
                Path p = root.resolve(n);
                List<Act> acts = List.of(
                        () -> { Files.writeString(p, "a name of " + n.getBytes(StandardCharsets.UTF_8).length + " bytes"); return "wrote"; },
                        () -> Files.readString(p),
                        () -> "exists " + Files.exists(p) + ", not " + Files.notExists(p),
                        () -> "size " + Files.size(p),
                        () -> { Files.move(root.resolve("a.md"), p, StandardCopyOption.REPLACE_EXISTING); Files.move(p, root.resolve("a.md")); return "moved there and back"; },
                        () -> { Files.copy(root.resolve("a.md"), p, StandardCopyOption.REPLACE_EXISTING); return "copied"; },
                        () -> { Files.createDirectories(root.resolve("shelf").resolve(n).resolve("inner")); return "folders made"; },
                        () -> { Files.delete(p); return "deleted"; });
                for (Act a : acts) {
                    String r;
                    try { r = a.run(); } catch (IOException | RuntimeException e) { r = "! " + e.getClass().getSimpleName() + " " + e.getMessage(); }
                    said.append(r.replace(root.toString(), "<root>")).append('\n');
                }
            }
            // a name too long with a file on the way: what the system says of a file there (Linux and macOS: not a folder; Windows: no such file)
            Path under = root.resolve("a.md").resolve("w".repeat(269));
            for (Act a : List.<Act>of(() -> { Files.writeString(under, "words"); return "wrote"; }, () -> Files.readString(under), () -> "exists " + Files.exists(under), () -> "removed " + Files.deleteIfExists(under))) {
                String r;
                try { r = a.run(); } catch (IOException | RuntimeException e) { r = "! " + e.getClass().getSimpleName() + " " + e.getMessage(); }
                said.append("under a file: ").append(r.replace(root.toString(), "<root>")).append('\n');
            }
            said.append(tree(root).keySet().stream().map(k -> k.length() > 30 ? k.substring(0, 10) + "(" + k.length() + ")" : k).toList());
            answers.add(said.toString());
        }
        assertEquals(answers.get(0), answers.get(1), "plain, then encrypted");
        assertTrue(answers.get(1).contains(Seal.TOO_LONG), answers.get(1));
        try (Stream<Path> s = Files.list(sealedDisk)) { for (Path d : s.toList()) assertTrue(d.getFileName().toString().length() <= 255); }
    }

    @FunctionalInterface interface Act { String run() throws IOException; }

    /**
     * A copy onto a target its own look cannot open to compare with the source (here a link to a name that is not there; on Windows a file
     * another thread is removing): the target is not the source, and the copy replaces it, as the platform's own copy does.
     */
    @Test
    void aCopyOntoATargetThatCannotBeOpenedToCompareReplacesItAsOnAPlainDisk(@TempDir Path tmp) throws Exception {
        Path plain = Files.createDirectories(tmp.resolve("plain")), sealed = SwitchHooks.seal(tmp.resolve("sealed"), SealedLayerTest.key(34));
        Files.createDirectories(sealed);
        List<String> answers = new ArrayList<>();
        for (Path root : List.of(plain, sealed)) {
            Files.writeString(root.resolve("a.md"), "the words of a");
            try { Files.createSymbolicLink(root.resolve("to-nothing"), Path.of("missing.md")); }
            catch (IOException | UnsupportedOperationException noLinks) { assumeTrue(false, "links need a privilege on Windows, which this account lacks"); }
            answers.add(run(() -> { Files.copy(root.resolve("a.md"), root.resolve("to-nothing"), StandardCopyOption.REPLACE_EXISTING); return "copied: " + Files.readString(root.resolve("to-nothing")) + ", a link " + Files.isSymbolicLink(root.resolve("to-nothing")); }));
        }
        assertEquals(List.of("copied: the words of a, a link false", "copied: the words of a, a link false"), answers);
    }

    /**
     * A link that points outside the root (to a folder, to a file, a link to such a link): here plain and encrypted differ by rule. A plain
     * folder follows it; an encrypted library does not. Beyond it, every call that reads, writes, makes, lists or looks fails with one
     * error of the layer's, LinkOutOfTheLibrary, that names the link; exists is false; nothing is ever written outside. The link itself is
     * a link on both: its own attributes, its target as text, its removal. toRealPath answers alike on both, with the real place.
     */
    @Test
    void aLinkOutOfTheLibraryIsNotFollowedAndNothingIsWrittenBeyondIt(@TempDir Path tmp) throws Exception {
        SealedLayerTest.linksHere(tmp);
        Path plain = Files.createDirectories(tmp.resolve("plain")), sealedDisk = tmp.resolve("sealed"), sealed = SwitchHooks.seal(sealedDisk, SealedLayerTest.key(32));
        Files.createDirectories(sealed);
        Map<Path, Path> away = new HashMap<>();
        for (Path root : List.of(plain, sealed)) {
            Path out = Files.createDirectories(tmp.resolve("away-" + root.getFileName()));
            Files.writeString(out.resolve("there.md"), "a plain file beyond the link");
            Files.writeString(tmp.resolve("one-" + root.getFileName() + ".md"), "a plain file a link points at");
            Files.createSymbolicLink(root.resolve("to-a-folder"), out);
            Files.createSymbolicLink(root.resolve("to-a-file"), tmp.resolve("one-" + root.getFileName() + ".md"));
            Files.createDirectories(root.resolve("shelf"));
            Files.createSymbolicLink(root.resolve("shelf").resolve("to-a-link"), Path.of("../to-a-folder"));
            away.put(root, out);
        }
        Map<String, Act> beyond = new TreeMap<>();
        Map<String, Act> theLinkItself = new TreeMap<>();
        for (String via : List.of("to-a-folder", "shelf/to-a-link")) {
            beyond.put(via + ": read a file", () -> Files.readString(at(via).resolve("there.md")));
            beyond.put(via + ": its size", () -> "" + Files.size(at(via).resolve("there.md")));
            beyond.put(via + ": its attributes", () -> "" + Files.readAttributes(at(via).resolve("there.md"), BasicFileAttributes.class).isRegularFile());
            String own = "-" + via.length();   // each way its own names beyond the link (both ways lead to one folder)
            beyond.put(via + ": write a new file", () -> { Files.writeString(at(via).resolve("new" + own + ".md"), "written through the link"); return "written"; });
            beyond.put(via + ": make a folder", () -> { Files.createDirectory(at(via).resolve("made" + own)); return "made"; });
            beyond.put(via + ": list the folder", () -> { try (Stream<Path> l = Files.list(at(via))) { return "listed " + l.count(); } });
            beyond.put(via + ": copy a file into it", () -> { Files.copy(at("shelf").resolveSibling("note.md"), at(via).resolve("copied" + own + ".md")); return "copied"; });
            beyond.put(via + ": remove a folder beyond it", () -> { Files.delete(at(via).resolve("made" + own)); return "removed"; });
            beyond.put(via + ": set a file's time", () -> { Files.setLastModifiedTime(at(via).resolve("there.md"), FileTime.fromMillis(1_700_000_000_000L)); return "set"; });
            beyond.put(via + ": is it readable", () -> { at(via).resolve("there.md").getFileSystem().provider().checkAccess(at(via).resolve("there.md")); return "readable"; });
        }
        beyond.put("to-a-file: read it", () -> Files.readString(at("to-a-file")));
        beyond.put("to-a-file: write it", () -> { Files.writeString(at("to-a-file"), "written through the link"); return "written"; });
        beyond.put("to-a-file: its size", () -> "" + Files.size(at("to-a-file")));
        beyond.put("to-a-folder: list it", () -> { try (Stream<Path> l = Files.list(at("to-a-folder"))) { return "listed " + l.count(); } });
        for (String link : List.of("to-a-folder", "to-a-file", "shelf/to-a-link")) {
            theLinkItself.put(link + ": its target", () -> Files.readSymbolicLink(at(link)).toString().replace(tmp.toString(), "<tmp>").replace("-plain", "-*").replace("-sealed", "-*"));
            theLinkItself.put(link + ": a link, not followed", () -> Files.isSymbolicLink(at(link)) + " " + Files.exists(at(link), LinkOption.NOFOLLOW_LINKS));
            theLinkItself.put(link + ": its real place", () -> at(link).toRealPath().toString().replace(tmp.toRealPath().toString(), "<tmp>").replace("-plain", "-*").replace("-sealed", "-*"));
        }
        Map<String, List<String>> said = new TreeMap<>();
        for (Path root : List.of(plain, sealed)) {
            Files.writeString(root.resolve("note.md"), "a note of the library");
            current = root;
            for (Map.Entry<String, Act> a : theLinkItself.entrySet()) said.computeIfAbsent("the link itself, " + a.getKey(), k -> new ArrayList<>()).add(run(a.getValue()));
            for (Map.Entry<String, Act> a : beyond.entrySet()) said.computeIfAbsent(a.getKey(), k -> new ArrayList<>()).add(run(a.getValue()));
            said.computeIfAbsent("exists beyond to-a-folder", k -> new ArrayList<>()).add("" + Files.exists(root.resolve("to-a-folder").resolve("there.md")));
            said.computeIfAbsent("exists through to-a-file", k -> new ArrayList<>()).add("" + Files.exists(root.resolve("to-a-file")));
        }
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : said.entrySet()) {
            String p = e.getValue().get(0), x = e.getValue().get(1), k = e.getKey();
            if (k.startsWith("the link itself")) { if (!p.equals(x)) wrong.add(k + ": plain " + p + ", encrypted " + x); }
            else if (k.startsWith("exists")) { if (!p.equals("true") || !x.equals("false")) wrong.add(k + ": plain " + p + ", encrypted " + x + " (the rule: false beyond a link out)"); }
            else {
                String link = k.substring(0, k.indexOf(':'));
                String want = "! LinkOutOfTheLibrary " + sealed.resolve(link.startsWith("shelf") ? "shelf/to-a-link" : link);
                if (p.startsWith("! ") || !x.startsWith(want)) wrong.add(k + ": plain " + p + ", encrypted " + x + " (the rule: plain follows, encrypted is refused naming " + link + ")");
            }
        }
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
        // nothing was written beyond a link out of the encrypted library; the plain side, which follows, changed its own
        try (Stream<Path> l = Files.list(away.get(sealed))) { assertEquals(List.of("there.md"), l.map(x -> x.getFileName().toString()).sorted().toList(), "the folder beyond the encrypted library's link"); }
        assertEquals("a plain file a link points at", Files.readString(tmp.resolve("one-sealed.md")));
        assertEquals("a plain file beyond the link", Files.readString(away.get(sealed).resolve("there.md")));
        // the links themselves go as links do
        for (Path root : List.of(plain, sealed)) { Files.delete(root.resolve("to-a-folder")); Files.delete(root.resolve("to-a-file")); assertFalse(Files.exists(root.resolve("to-a-folder"), LinkOption.NOFOLLOW_LINKS)); }
        assertTrue(SealGuard.check(new SealedRoot(sealedDisk, SealedRoot.fixed(SealedLayerTest.key(32), 1))).isEmpty());
    }

    /**
     * The file-system review's stress, seeded and bounded: workers in one root copy files both ways, move long-named entries away and back,
     * append, set times and list, a fixed number of steps each. A listing that meets a long-named entry a move or a removal has just taken
     * away (the record goes after the entry) passes it, as a plain listing passes an entry renamed meanwhile; it is never "changed
     * outside the library". Nothing waits for ever, and every file on disk after is the layer's.
     */
    @Test
    void listingsBesideMovesAndRemovalsOfLongNamedEntriesNeverSayChanged(@TempDir Path tmp) throws Exception {
        String given = System.getenv("SEAL_SEED");
        long seed = given != null && !given.isBlank() ? Long.parseLong(given.strip()) : new SplittableRandom().nextLong();
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(33));
        Path shelf = Files.createDirectories(root.resolve("shelf"));
        String longA = "the first long name of a note kept on a shelf ".repeat(4) + "a.md", longB = "the second long name of a note kept on a shelf ".repeat(4) + "b.md";
        for (String n : List.of("a.md", "b.md", longA, longB)) Files.writeString(shelf.resolve(n), "words of " + n.length());
        List<Act> work = List.of(
                () -> { Files.copy(shelf.resolve("a.md"), shelf.resolve("b.md"), StandardCopyOption.REPLACE_EXISTING); return ""; },
                () -> { Files.copy(shelf.resolve(longA), shelf.resolve(longB), StandardCopyOption.REPLACE_EXISTING); return ""; },
                () -> { Files.move(shelf.resolve(longA), root.resolve("moving-a"), StandardCopyOption.REPLACE_EXISTING); Files.move(root.resolve("moving-a"), shelf.resolve(longA), StandardCopyOption.REPLACE_EXISTING); return ""; },
                () -> { Files.move(shelf.resolve(longB), root.resolve("moving-b"), StandardCopyOption.REPLACE_EXISTING); Files.move(root.resolve("moving-b"), shelf.resolve(longB), StandardCopyOption.REPLACE_EXISTING); return ""; },
                () -> { Files.writeString(root.resolve("log.jsonl"), "{\"line\":1}\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND); return ""; },
                () -> { Files.setLastModifiedTime(root.resolve("log.jsonl"), FileTime.fromMillis(1_700_000_000_000L)); return ""; },
                () -> { try (DirectoryStream<Path> l = Files.newDirectoryStream(shelf)) { for (Path p : l) Files.size(p); } return ""; },
                () -> { try (Stream<Path> w = Files.walk(root)) { w.forEach(p -> { }); } return ""; });
        int workers = 8, steps = 300;
        ConcurrentLinkedQueue<String> wrong = new ConcurrentLinkedQueue<>();
        List<Thread> ts = new ArrayList<>();
        for (int k = 0; k < workers; k++) {
            SplittableRandom r = new SplittableRandom(seed + k);
            Thread t = new Thread(() -> {
                for (int i = 0; i < steps; i++) {
                    int pick = r.nextInt(work.size());
                    try { work.get(pick).run(); }
                    catch (UncheckedIOException race) { if (!LongNameRaceTest.theOtherWentFirst(race.getCause())) wrong.add("step " + i + " of " + pick + ": " + race); }   // a plain walk says so too
                    catch (Exception e) { if (!LongNameRaceTest.theOtherWentFirst(e)) wrong.add("step " + i + " of " + pick + ": " + e); }   // as on a plain disk: another worker moved it meanwhile
                }
            }, "worker-" + k);
            ts.add(t);
            t.start();
        }
        List<String> stuck = new ArrayList<>();
        for (Thread t : ts) { t.join(120_000); if (t.isAlive()) stuck.add(t.getName()); }
        assertTrue(stuck.isEmpty(), "seed " + seed + ": still working after two minutes: " + stuck);
        assertTrue(wrong.isEmpty(), "seed " + seed + " (SEAL_SEED=" + seed + "): " + wrong.stream().limit(5).toList());
        assertTrue(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(SealedLayerTest.key(33), 1))).isEmpty());
    }

    private Path current;

    private Path at(String rel) { return current.resolve(rel); }

    private static String run(Act a) {
        try { return a.run(); } catch (IOException | RuntimeException e) { return "! " + e.getClass().getSimpleName() + " " + e.getMessage(); }
    }

    @Test
    void twoThreadsOnOneRootAndAReaderWhileTheyAppend(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(31));
        Files.createDirectories(root);
        Path log = root.resolve("changes.jsonl");
        int lines = 400;
        CountDownLatch go = new CountDownLatch(1);
        AtomicBoolean writing = new AtomicBoolean(true);
        ConcurrentLinkedQueue<String> wrong = new ConcurrentLinkedQueue<>();
        List<Thread> ts = new ArrayList<>();
        for (String who : List.of("A", "B")) {
            ts.add(new Thread(() -> {
                try {
                    go.await();
                    Path own = root.resolve("own-" + who);
                    for (int i = 0; i < lines; i++) {
                        Files.writeString(log, "{\"by\":\"" + who + "\",\"n\":" + i + ",\"pad\":\"" + "p".repeat(i % 97) + "\"}\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                        try (FileChannel ch = FileChannel.open(own, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { ch.write(ByteBuffer.wrap(("<" + i + ">").getBytes(StandardCharsets.UTF_8)), (long) i * 37 % 9000); }
                    }
                } catch (Exception e) { wrong.add(who + ": " + e); }
            }));
        }
        Thread reader = new Thread(() -> {
            try {
                go.await();
                while (writing.get()) {
                    if (!Files.exists(log)) continue;
                    String s = Files.readString(log, StandardCharsets.UTF_8);
                    String[] parts = s.split("\n", -1);
                    for (int i = 0; i < parts.length - 1; i++) if (!parts[i].matches("\\{\"by\":\"[AB]\",\"n\":\\d+,\"pad\":\"p*\"}")) wrong.add("a line read that was never written whole: " + parts[i]);
                }
            } catch (Exception e) { wrong.add("reader: " + e); }
        });
        ts.forEach(Thread::start);
        reader.start();
        go.countDown();
        for (Thread t : ts) t.join();
        writing.set(false);
        reader.join();
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
        List<String> got = new ArrayList<>(Files.readAllLines(log, StandardCharsets.UTF_8));
        assertEquals(2 * lines, got.size(), "every line, each whole");
        List<String> want = new ArrayList<>();
        for (String who : List.of("A", "B")) for (int i = 0; i < lines; i++) want.add("{\"by\":\"" + who + "\",\"n\":" + i + ",\"pad\":\"" + "p".repeat(i % 97) + "\"}");
        Collections.sort(got);
        Collections.sort(want);
        assertEquals(want, got);
        for (String who : List.of("A", "B")) {
            byte[] expect = new byte[0];
            for (int i = 0; i < lines; i++) {
                byte[] w = ("<" + i + ">").getBytes(StandardCharsets.UTF_8);
                int at = i * 37 % 9000;
                if (expect.length < at + w.length) expect = Arrays.copyOf(expect, at + w.length);
                System.arraycopy(w, 0, expect, at, w.length);
            }
            assertEquals(Arrays.hashCode(expect), Arrays.hashCode(Files.readAllBytes(root.resolve("own-" + who))), "thread " + who + "'s writes by position");
        }
    }
}
