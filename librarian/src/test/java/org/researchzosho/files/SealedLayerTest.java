package org.researchzosho.files;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.NIOFSDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.AtomicWrite;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The encrypting file layer (stage 2) through the calls the library makes, at their call sites unchanged: what it answers is what a plain
 * folder answers, and what lies on disk holds no clear name and no clear byte.
 */
class SealedLayerTest {
    static byte[] key(int n) { byte[] k = new byte[32]; Arrays.fill(k, (byte) n); k[0] = 7; return k; }

    /** Every name on disk under {@code disk}, and whether any file there holds {@code clear}. */
    static List<String> diskNames(Path disk) throws IOException {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(disk)) { s.filter(p -> !p.equals(disk)).forEach(p -> out.add(disk.relativize(p).toString())); }
        return out;
    }

    static boolean diskHolds(Path disk, byte[] clear) throws IOException {
        try (Stream<Path> s = Files.walk(disk)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                byte[] all = Files.readAllBytes(p);
                outer:
                for (int i = 0; i + clear.length <= all.length; i++) { for (int k = 0; k < clear.length; k++) if (all[i + k] != clear[k]) continue outer; return true; }
            }
        }
        return false;
    }

    @Test
    void whatTheLibraryDoesWorksAndTheDiskHoldsNothingClear(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(1));
        Files.createDirectories(root.resolve("catalog").resolve("jobs"));
        Files.writeString(root.resolve("catalog").resolve("library.md"), "name: a made-up library about lighthouses\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("catalog").resolve("changes.log"), "1\tone lighthouse\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("catalog").resolve("changes.log"), "2\ttwo lighthouses\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        AtomicWrite.text(root.resolve("catalog").resolve("frontier.md"), "- a question about lighthouses\n");
        assertEquals("1\tone lighthouse\n2\ttwo lighthouses\n", Files.readString(root.resolve("catalog").resolve("changes.log")));
        assertEquals("- a question about lighthouses\n", Files.readString(root.resolve("catalog").resolve("frontier.md")));
        assertEquals(35, Files.size(root.resolve("catalog").resolve("changes.log")), "the clear size");

        // a read by position, a write by position, truncation
        try (FileChannel ch = FileChannel.open(root.resolve("catalog").resolve("changes.log"), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer b = ByteBuffer.allocate(3);
            ch.read(b, 17);
            assertEquals("2\tt", new String(b.array(), StandardCharsets.UTF_8));
            ch.write(ByteBuffer.wrap("TWO".getBytes(StandardCharsets.UTF_8)), 19);
            ch.truncate(30);
            assertEquals(30, ch.size());
        }
        assertEquals("1\tone lighthouse\n2\tTWO lightho", Files.readString(root.resolve("catalog").resolve("changes.log")));

        // moves, copies, listing, walking, attributes, times
        Files.move(root.resolve("catalog").resolve("frontier.md"), root.resolve("catalog").resolve("jobs").resolve("J-1.md"), StandardCopyOption.ATOMIC_MOVE);
        Files.copy(root.resolve("catalog").resolve("library.md"), root.resolve("catalog").resolve("library.bak"), StandardCopyOption.COPY_ATTRIBUTES);
        assertEquals(Files.readString(root.resolve("catalog").resolve("library.md")), Files.readString(root.resolve("catalog").resolve("library.bak")));
        assertThrows(FileAlreadyExistsException.class, () -> Files.copy(root.resolve("catalog").resolve("library.md"), root.resolve("catalog").resolve("library.bak")));
        TreeSet<String> listed = new TreeSet<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(root.resolve("catalog"))) { for (Path p : s) listed.add(p.getFileName().toString()); }
        assertEquals(new TreeSet<>(List.of("changes.log", "jobs", "library.bak", "library.md")), listed);
        TreeSet<String> globbed = new TreeSet<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(root.resolve("catalog"), "*.md")) { for (Path p : s) globbed.add(p.getFileName().toString()); }
        assertEquals(new TreeSet<>(List.of("library.md")), globbed, "a glob matches the clear name");
        TreeSet<String> walked = new TreeSet<>();
        try (Stream<Path> s = Files.walk(root)) { s.forEach(p -> walked.add(root.relativize(p).toString().replace(root.getFileSystem().getSeparator(), "/"))); }   // Windows says '\'
        assertEquals(new TreeSet<>(List.of("", "catalog", "catalog/changes.log", "catalog/jobs", "catalog/jobs/J-1.md", "catalog/library.bak", "catalog/library.md")), walked);
        BasicFileAttributes a = Files.readAttributes(root.resolve("catalog").resolve("library.md"), BasicFileAttributes.class);
        assertEquals(42, a.size());
        assertEquals(42L, Files.readAttributes(root.resolve("catalog").resolve("library.md"), "size").get("size"));
        Files.setLastModifiedTime(root.resolve("catalog").resolve("library.md"), FileTime.fromMillis(1_000_000_000_000L));
        assertEquals(1_000_000_000_000L, Files.getLastModifiedTime(root.resolve("catalog").resolve("library.md")).toMillis());
        if (Seal.WINDOWS) {   // Windows hides a file by its attribute, set on the file on disk, never by its name
            Files.setAttribute(root.resolve("catalog").resolve("library.bak"), "dos:hidden", true);
            assertTrue(Files.isHidden(root.resolve("catalog").resolve("library.bak")) && !Files.isHidden(root.resolve("catalog")), "hidden by the attribute");
            Files.setAttribute(root.resolve("catalog").resolve("library.bak"), "dos:hidden", false);
        } else assertTrue(Files.isHidden(root.resolve(".index")) && !Files.isHidden(root.resolve("catalog")), "hidden by the clear name");
        assertTrue(Files.isSameFile(root.resolve("catalog"), root.resolve("catalog").resolve("jobs").getParent()));
        Path real = root.resolve("catalog").resolve("library.md").toRealPath();   // on macOS /var is /private/var: the real path is another name for the root's folder
        assertTrue(Layer.wrapped(real) && real.getFileName().toString().equals("library.md") && real.getParent().getFileName().toString().equals("catalog"), "a real path is the layer's, with clear names: " + real);

        // removal
        Files.delete(root.resolve("catalog").resolve("library.bak"));
        assertThrows(NoSuchFileException.class, () -> Files.delete(root.resolve("catalog").resolve("library.bak")));
        assertThrows(DirectoryNotEmptyException.class, () -> Files.delete(root.resolve("catalog")));
        assertFalse(Files.deleteIfExists(root.resolve("catalog").resolve("library.bak")));

        // the disk: no clear name, no clear byte; every name of the layer's form
        for (String n : diskNames(disk)) for (Path part : Path.of(n)) assertTrue(SealedRoot.form(part.toString()) != SealedRoot.Form.FOREIGN, "a disk name of the layer's form: " + n);
        for (String word : List.of("lighthouse", "catalog", "library", "changes", "frontier", "J-1")) assertFalse(diskHolds(disk, word.getBytes(StandardCharsets.UTF_8)), "no clear '" + word + "' in any file on disk");
        assertTrue(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(key(1), 1))).isEmpty(), "the guard finds every file the layer's");
    }

    /** The test goes on only where this account may make a link (on Windows a link needs a privilege, or the developer mode, that many accounts lack). */
    static void linksHere(Path tmp) throws IOException {
        Path probe = tmp.resolve("a-link-tried");
        try { Files.createSymbolicLink(probe, Path.of("nothing-there")); }
        catch (IOException | UnsupportedOperationException noLinks) { assumeTrue(false, "links need a privilege on Windows, which this account lacks"); }
        Files.delete(probe);
    }

    /** A second, independent layer on the same root, as another process has its own. */
    static Path anotherProcess(Path disk, byte[] key) {
        Path abs = LayerPath.bare(disk.toAbsolutePath().normalize());
        SealedProvider p = new SealedProvider(StrictDefaultProvider.platform(), new SealedRoot(abs, SealedRoot.fixed(key, 1)));
        LayerFileSystem fs = new LayerFileSystem(p, p.platform.getFileSystem(URI.create("file:///")), false, abs);
        p.fileSystem(fs);
        return new LayerPath(fs, abs, false, false);
    }

    @Test
    void aRecordAnotherProcessRewroteIsNeverAnsweredFromTheCache(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), mine = SwitchHooks.seal(disk, key(12)), theirs = anotherProcess(disk, key(12));
        Files.createDirectories(mine);
        byte[] first = new byte[3 * 4068];
        Arrays.fill(first, (byte) 'a');
        Files.write(mine.resolve("shared.bin"), first);
        try (FileChannel reader = FileChannel.open(mine.resolve("shared.bin"), StandardOpenOption.READ)) {
            ByteBuffer b = ByteBuffer.allocate(10);
            reader.read(b, 100);
            assertEquals("aaaaaaaaaa", new String(b.array(), StandardCharsets.US_ASCII), "record 0 read, and kept in the cache");
            try (FileChannel writer = FileChannel.open(theirs.resolve("shared.bin"), StandardOpenOption.WRITE)) { writer.write(ByteBuffer.wrap("bbbbbbbbbb".getBytes(StandardCharsets.US_ASCII)), 100); }
            b.clear();
            reader.read(b, 100);
            assertEquals("bbbbbbbbbb", new String(b.array(), StandardCharsets.US_ASCII), "the other's write, not what this process held");
        }
    }

    @Test
    void everyRecordWriteTakesAFreshNonce(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(13));
        Files.createDirectories(root);
        TreeSet<String> nonces = new TreeSet<>();
        Path onDisk = null;
        for (int i = 0; i < 50; i++) {
            try (FileChannel ch = FileChannel.open(root.resolve("same.bin"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { ch.write(ByteBuffer.wrap("the same bytes each time".getBytes(StandardCharsets.US_ASCII)), 0); }
            if (onDisk == null) try (Stream<Path> s = Files.list(disk)) { onDisk = s.findFirst().orElseThrow(); }
            nonces.add(HexFormat.of().formatHex(Files.readAllBytes(onDisk), 64, 64 + 12));
        }
        assertEquals(50, nonces.size(), "the same record written 50 times over, with the same bytes: 50 nonces");
    }

    @Test
    void aChannelOpenWhileAnotherWritesReadsAsAPlainOneDoes(@TempDir Path tmp) throws Exception {
        // a read wholly inside the length the channel last saw takes no new look at it (point 6 of round 2): what another channel wrote
        // past it, cut from it, or wrote again whole is read as a plain channel reads it
        List<String> answers = new ArrayList<>();
        Path plain = Files.createDirectories(tmp.resolve("plain")), sealed = SwitchHooks.seal(tmp.resolve("lib"), key(43));
        Files.createDirectories(sealed);
        for (Path root : List.of(plain, sealed)) {
            Path f = root.resolve("log.jsonl");
            byte[] first = AtomicWrite.class.getName().repeat(60).getBytes(StandardCharsets.US_ASCII);
            Files.write(f, first);
            StringBuilder said = new StringBuilder();
            try (FileChannel r = FileChannel.open(f, StandardOpenOption.READ)) {
                said.append(read(r, 0, 100)).append(' ');
                Files.write(f, "appended by another channel ".repeat(200).getBytes(StandardCharsets.US_ASCII), StandardOpenOption.APPEND);
                said.append(read(r, first.length + 10, 100)).append(' ').append(read(r, 0, 100)).append(' ');
                try (FileChannel w = FileChannel.open(f, StandardOpenOption.WRITE)) { w.truncate(10); }
                said.append(read(r, 50, 100)).append(' ').append(read(r, 0, 100)).append(' ');
                Files.writeString(f, "written again whole", StandardCharsets.US_ASCII);
                said.append(read(r, 0, 100)).append(' ').append(read(r, 5, 4)).append(' ').append(r.size());
            }
            answers.add(said.toString());
        }
        assertEquals(answers.get(0), answers.get(1), "plain, then encrypted");
    }

    static String read(FileChannel c, long at, int n) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(n);
        int got = c.read(b, at);
        return got + ":" + (got <= 0 ? "" : new String(b.array(), 0, got, StandardCharsets.US_ASCII).hashCode());
    }

    @Test
    void sizesAndLengthsFollowTheFormatAtEveryEdge(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), key(2));
        Files.createDirectories(root);
        for (int n : new int[]{0, 1, 4003, 4004, 4005, 4004 + 4068, 4004 + 4068 + 1, 3 * 4068 + 17}) {
            byte[] b = new byte[n];
            for (int i = 0; i < n; i++) b[i] = (byte) (i * 31 + 7);
            Path f = root.resolve("f" + n);
            Files.write(f, b);
            assertEquals(n, Files.size(f), "the clear size of " + n);
            assertArrayEquals(b, Files.readAllBytes(f), "read back, " + n);
            long onDisk;
            try (Stream<Path> s = Files.list(tmp.resolve("lib"))) { onDisk = s.mapToLong(p -> { try { return Files.size(p); } catch (IOException e) { return -1; } }).filter(x -> x == Seal.diskLength(n)).count(); }
            assertTrue(onDisk >= 1, "a file of the length the format gives for " + n + ": " + Seal.diskLength(n));
            assertEquals(n, Seal.clearSize(Seal.diskLength(n)));
        }
        for (long bad : new long[]{1, 63, 65, 92, 4096 + 4096 + 1, 4096 + 4096 + 28}) assertEquals(-1, Seal.clearSize(bad), "a length no whole file has: " + bad);
    }

    @Test
    void longNamesOnBothSidesOf143BytesAndInJapanese(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(3));
        Files.createDirectories(root);
        String at143 = "a".repeat(143), at144 = "b".repeat(144), japanese = "灯台の歴史と灯台守の暮らしについての長い題名の調べもの".repeat(2) + ".ja.json";
        assertTrue(japanese.getBytes(StandardCharsets.UTF_8).length > 143 && japanese.getBytes(StandardCharsets.UTF_8).length <= 255);
        Files.writeString(root.resolve(at143), "inline");
        Files.writeString(root.resolve(at144), "long");
        Files.createDirectories(root.resolve(japanese).resolve("下の段"));
        Files.writeString(root.resolve(japanese).resolve("下の段").resolve("note.md"), "under a long folder");
        assertEquals(new TreeSet<>(List.of(at143, at144, japanese)), names(root));
        assertEquals("under a long folder", Files.readString(root.resolve(japanese).resolve("下の段").resolve("note.md")));
        for (String n : diskNames(disk)) for (Path part : Path.of(n)) assertTrue(part.toString().length() <= 255);
        // a rename across the line, both ways, and a folder with a long name moved
        Files.move(root.resolve(at143), root.resolve("c".repeat(200)));
        Files.move(root.resolve(at144), root.resolve("short"));
        Files.move(root.resolve("c".repeat(200)), root.resolve("d".repeat(143)));
        assertTrue("また別の長い名前の調べものの棚".repeat(4).getBytes(StandardCharsets.UTF_8).length > 143);
        Files.move(root.resolve(japanese), root.resolve("また別の長い名前の調べものの棚".repeat(4)));
        assertEquals(new TreeSet<>(List.of("d".repeat(143), "short", "また別の長い名前の調べものの棚".repeat(4))), names(root));
        assertEquals("inline", Files.readString(root.resolve("d".repeat(143))));
        assertEquals("long", Files.readString(root.resolve("short")));
        long nameFiles;
        try (Stream<Path> s = Files.list(disk)) { nameFiles = s.filter(p -> p.getFileName().toString().startsWith("9")).count(); }
        assertEquals(1, nameFiles, "one name file, for the one long name left in the root; none left behind by the moves");
        Files.delete(root.resolve("また別の長い名前の調べものの棚".repeat(4)).resolve("下の段").resolve("note.md"));
        Files.delete(root.resolve("また別の長い名前の調べものの棚".repeat(4)).resolve("下の段"));
        Files.delete(root.resolve("また別の長い名前の調べものの棚".repeat(4)));
        try (Stream<Path> s = Files.list(disk)) { assertEquals(0, s.filter(p -> p.getFileName().toString().startsWith("9")).count(), "the name file went with its folder"); }
        assertTrue(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(key(3), 1))).isEmpty());
    }

    static TreeSet<String> names(Path dir) throws IOException {
        TreeSet<String> out = new TreeSet<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) { for (Path p : s) out.add(p.getFileName().toString()); }
        return out;
    }

    @Test
    void aFileTheLibraryDidNotWriteIsSkippedAndAFolderRemovalSaysWhichOne(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(4));
        Files.createDirectories(root.resolve("shelf"));
        Files.writeString(root.resolve("shelf").resolve("kept.md"), "kept");
        Path shelfDisk;
        try (Stream<Path> s = Files.list(disk)) { shelfDisk = s.findFirst().orElseThrow(); }
        Files.writeString(shelfDisk.resolve(".DS_Store"), "a desktop's");
        Files.writeString(shelfDisk.resolve("Thumbs.db"), "a desktop's");
        assertEquals(new TreeSet<>(List.of("kept.md")), names(root.resolve("shelf")), "a desktop's files are not in the listing");
        assertFalse(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(key(4), 1))).isEmpty(), "but the guard finds them");
        Files.delete(root.resolve("shelf").resolve("kept.md"));
        Files.delete(root.resolve("shelf"));   // the droppings go with it
        assertFalse(Files.exists(shelfDisk));
        Files.createDirectories(root.resolve("other"));
        Path otherDisk;
        try (Stream<Path> s = Files.list(disk)) { otherDisk = s.findFirst().orElseThrow(); }
        Files.writeString(otherDisk.resolve("notes-a-person-put-here.txt"), "a person's");
        FileSystemException e = assertThrows(FileSystemException.class, () -> Files.delete(root.resolve("other")));
        assertTrue(e.getMessage().contains("notes-a-person-put-here.txt") && e.getMessage().contains("did not write"), e.getMessage());
        assertTrue(Files.exists(otherDisk.resolve("notes-a-person-put-here.txt")), "nothing the library did not write is removed");
    }

    @Test
    void theProgramsOwnLocksWorkBesideTheLayersAsOnAPlainFile(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), key(5));
        Files.createDirectories(root);
        Path stamp = root.resolve("stamp");
        try (FileChannel ch = FileChannel.open(stamp, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE); FileLock held = ch.lock()) {   // as Video's stamp: lock, empty, write
            ch.truncate(0);
            ch.write(ByteBuffer.wrap("1234".getBytes(StandardCharsets.UTF_8)), 0);
            assertTrue(held.isValid());
            assertEquals(0, held.position());
            assertEquals(Long.MAX_VALUE, held.size(), "the program sees the range it asked for");
            // another channel opens, reads and writes the locked file: the program's lock lies above the file's bytes on every system (a
            // plain file on Windows would refuse this read and this write), and the layer's own lock does not meet the program's
            try (FileChannel other = FileChannel.open(stamp, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                assertThrows(OverlappingFileLockException.class, other::tryLock, "a second lock in one process, as on a plain file");
                assertEquals("1234", Files.readString(stamp), "read through another channel while it is locked");
                other.write(ByteBuffer.wrap("5".getBytes(StandardCharsets.UTF_8)), 4);
            }
        }
        assertEquals("12345", Files.readString(stamp));
        // a shared lock: its own channel still writes (a plain file on Windows forbids that to every descriptor, its own too)
        try (FileChannel ch = FileChannel.open(stamp, StandardOpenOption.READ, StandardOpenOption.WRITE); FileLock shared = ch.lock(0, 100, true)) {
            assertTrue(shared.isShared());
            ch.write(ByteBuffer.wrap("6".getBytes(StandardCharsets.UTF_8)), 5);
        }
        assertEquals("123456", Files.readString(stamp));
        try (FileChannel ch = FileChannel.open(stamp, StandardOpenOption.WRITE)) {
            assertThrows(IllegalArgumentException.class, () -> ch.lock(1L << 62, 1, false), "past the bytes a file of the layer can lock");
            assertThrows(IllegalArgumentException.class, () -> ch.lock(SealedChannel.PROGRAM_SPAN, 1, false));
            try (FileLock last = ch.lock(SealedChannel.PROGRAM_SPAN - 1, Long.MAX_VALUE - SealedChannel.PROGRAM_SPAN, false)) { assertTrue(last.isValid(), "up to the last byte it can"); }
        }
    }

    @Test
    void aFileEmptiedAndWrittenAgainGetsANewKeyAndAnOpenReaderFollows(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(6));
        Files.createDirectories(root);
        Path f = root.resolve("state.json");
        Files.writeString(f, "{\"n\":1}");
        Path onDisk;
        try (Stream<Path> s = Files.list(disk)) { onDisk = s.findFirst().orElseThrow(); }
        byte[] before = Arrays.copyOfRange(Files.readAllBytes(onDisk), 16, 48);
        try (FileChannel reader = FileChannel.open(f, StandardOpenOption.READ)) {
            ByteBuffer b = ByteBuffer.allocate(7);
            reader.read(b, 0);
            Files.writeString(f, "{\"n\":2}");   // TRUNCATE_EXISTING, then written
            byte[] after = Arrays.copyOfRange(Files.readAllBytes(onDisk), 16, 48);
            assertFalse(Arrays.equals(before, after), "a new file id, so a new key");
            b.clear();
            reader.read(b, 0);
            assertEquals("{\"n\":2}", new String(b.array(), StandardCharsets.UTF_8), "the reader opened before follows");
        }
    }

    @Test
    void linksInsideTheLibraryAreFollowedByTheSystemAndReadBackClear(@TempDir Path tmp) throws Exception {
        linksHere(tmp);
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(7));
        Files.createDirectories(root.resolve("repo").resolve("docs"));
        Files.writeString(root.resolve("repo").resolve("docs").resolve("guide.md"), "the guide");
        Files.createSymbolicLink(root.resolve("repo").resolve("README.md"), Path.of("docs/guide.md"));
        assertEquals("the guide", Files.readString(root.resolve("repo").resolve("README.md")), "followed by the system through the encrypted names");
        assertEquals(Path.of("docs/guide.md").toString(), Files.readSymbolicLink(root.resolve("repo").resolve("README.md")).toString());   // as the system writes it (Windows: docs\guide.md)
        assertTrue(Files.isSymbolicLink(root.resolve("repo").resolve("README.md")));
        Files.createSymbolicLink(root.resolve("out"), Path.of("/home/user/elsewhere"));
        assertEquals(Path.of("/home/user/elsewhere").toString(), Files.readSymbolicLink(root.resolve("out")).toString(), "a target outside the library is kept as written");
        // an encrypted library does not follow a link out of it: beyond it nothing is there for the library, and toRealPath alone answers,
        // with the plain real place (SealedDifferentialTest states the rule call by call)
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "outside");
        Files.createSymbolicLink(root.resolve("repo").resolve("elsewhere"), outside);
        Path through = root.resolve("repo").resolve("elsewhere").resolve("secret.txt");
        assertFalse(Files.exists(through));
        Path real = through.toRealPath();
        assertFalse(Layer.wrapped(real), "a plain path, as one that leaves the root is");
        assertTrue(Layer.same(real, outside.toRealPath().resolve("secret.txt")));
        LinkOutOfTheLibrary e = assertThrows(LinkOutOfTheLibrary.class, () -> Files.readString(through));
        assertEquals(root.resolve("repo").resolve("elsewhere") + " -> " + through + ": a link that leaves the encrypted library, which does not follow it", e.getMessage());
        assertTrue(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(key(7), 1))).isEmpty());
    }

    @Test
    void anIndexIsWrittenAndSearchedThroughTheLayer(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(8));
        Path idx = root.resolve(".index");
        Files.createDirectories(idx);
        try (Directory d = new NIOFSDirectory(idx); IndexWriter w = new IndexWriter(d, new IndexWriterConfig(new StandardAnalyzer()))) {
            for (int i = 0; i < 300; i++) {
                Document doc = new Document();
                doc.add(new StringField("id", "f_" + i, Field.Store.YES));
                doc.add(new TextField("body", "lighthouse keeper number " + i + (i % 3 == 0 ? " storm" : " calm"), Field.Store.NO));
                w.addDocument(doc);
                if (i == 150) w.commit();
            }
        }
        try (Directory d = new NIOFSDirectory(idx); DirectoryReader r = DirectoryReader.open(d)) {
            assertEquals(300, r.numDocs());
            assertEquals(100, new IndexSearcher(r).count(new TermQuery(new Term("body", "storm"))));
        }
        assertFalse(diskHolds(disk, "lighthouse".getBytes(StandardCharsets.UTF_8)));
        assertTrue(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(key(8), 1))).isEmpty());
    }

    @Test
    void theWrongKeyAndAFileWrittenRoundTheLayerAreSaid(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, key(9));
        Files.createDirectories(root);
        Files.writeString(root.resolve("a.md"), "written through the layer");
        Path other = SwitchHooks.seal(tmp.resolve("copy"), key(10));
        Files.createDirectories(tmp.resolve("copy"));
        try (Stream<Path> s = Files.list(disk)) { for (Path p : s.toList()) Files.copy(p, tmp.resolve("copy").resolve(p.getFileName())); }
        assertEquals(new TreeSet<>(), namesOrError(other).names, "under another key no name is the layer's");
        assertTrue(namesOrError(other).error != null && namesOrError(other).error.contains("another library"), String.valueOf(namesOrError(other).error));
        Files.writeString(disk.resolve("plain.md"), "written round the layer");
        assertFalse(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(key(9), 1))).isEmpty(), "the guard finds a file written round the layer");
        assertFalse(names(root).contains("plain.md"), "and the listing does not show it");
    }

    record Listed(TreeSet<String> names, String error) { }

    static Listed namesOrError(Path dir) {
        try { return new Listed(names(dir), null); } catch (RuntimeException | IOException e) { return new Listed(new TreeSet<>(), e.getMessage()); }
    }

    @Test
    void noAsynchronousChannelNoMappingNoOldFileApi(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), key(11));
        Files.createDirectories(root);
        Files.writeString(root.resolve("a"), "x");
        try (FileChannel ch = FileChannel.open(root.resolve("a"))) {
            if (Strict.on()) assertTrue(Strict.provoked(() -> { try { ch.map(FileChannel.MapMode.READ_ONLY, 0, 1); } catch (IOException e) { throw new UncheckedIOException(e); } }) != null, "a mapping is a step out, in strict mode");
            else assertThrows(UnsupportedOperationException.class, () -> ch.map(FileChannel.MapMode.READ_ONLY, 0, 1));
        }
        if (Strict.on()) assertTrue(Strict.provoked(() -> { try { AsynchronousFileChannel.open(root.resolve("a")).close(); } catch (IOException e) { throw new UncheckedIOException(e); } }) != null, "an asynchronous channel is a step out, in strict mode");
        else assertThrows(UnsupportedOperationException.class, () -> AsynchronousFileChannel.open(root.resolve("a")));
        try (InputStream in = Files.newInputStream(root.resolve("a"))) { assertEquals('x', in.read()); }
    }
}
