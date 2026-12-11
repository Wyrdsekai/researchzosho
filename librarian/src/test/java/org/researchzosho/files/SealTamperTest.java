package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A file of an encrypted root changed on disk by someone without the key: every change is an error that says the file was changed (an
 * IOException, {@link ChangedOnDisk}), never clear rubbish. Each case is the disk read later by a process that has not read it before
 * (the cache of opened records is emptied first): a process that holds a record opened answers from memory while the record's nonce on
 * disk is the same. And what the format does NOT detect, pinned so it is not believed: a file cut at a record boundary reads shorter.
 * Then the repair of a torn last record.
 */
class SealTamperTest {
    static byte[] content(int n, int seed) { byte[] b = new byte[n]; new SplittableRandom(seed).nextBytes(b); return b; }

    /** The root, a file of {@code n} bytes in it, and the file on disk. */
    record Made(Path root, Path file, Path disk, byte[] clear) { }

    static Made made(Path tmp, String dir, int n) throws IOException {
        Path root = SwitchHooks.seal(tmp.resolve(dir), SealedLayerTest.key(20));
        Files.createDirectories(root);
        byte[] c = content(n, n);
        Files.write(root.resolve("record.bin"), c);
        Path d;
        try (Stream<Path> s = Files.list(tmp.resolve(dir))) { d = s.findFirst().orElseThrow(); }
        return new Made(root, root.resolve("record.bin"), d, c);
    }

    static Throwable readError(Path p) {
        ChunkCache.clear();
        try { byte[] got = Files.readAllBytes(p); return new AssertionError("read " + got.length + " bytes with no error"); }
        catch (IOException e) { return e; }
    }

    @Test
    void oneFlippedBitAnywhereIsAnError(@TempDir Path tmp) throws Exception {
        Made m = made(tmp, "lib", 3 * 4068 + 900);   // four records
        byte[] good = Files.readAllBytes(m.disk());
        SplittableRandom r = new SplittableRandom(4);
        int tried = 0;
        for (int at = 0; at < good.length; at += (at < 80 ? 1 : 1 + r.nextInt(53))) {
            byte[] bent = good.clone();
            bent[at] ^= (byte) (1 << r.nextInt(8));
            Files.write(m.disk(), bent);
            Throwable t = readError(m.file());
            assertInstanceOf(ChangedOnDisk.class, t, "a bit flipped at byte " + at + ": " + t);
            tried++;
        }
        Files.write(m.disk(), good);
        ChunkCache.clear();
        assertArrayEquals(m.clear(), Files.readAllBytes(m.file()), "put back, it reads");
        assertTrue(tried > 300, "bits flipped: " + tried);
    }

    @Test
    void aRecordMovedOrFromAnotherFileOrAHeaderSwappedIsAnError(@TempDir Path tmp) throws Exception {
        Made a = made(tmp, "lib", 4 * 4068), b = made(tmp, "lib2", 4 * 4068 + 1);
        byte[] ga = Files.readAllBytes(a.disk()), gb = Files.readAllBytes(b.disk());
        // record 1 and record 2 swapped in place
        byte[] swapped = ga.clone();
        System.arraycopy(ga, 2 * 4096, swapped, 4096, 4096);
        System.arraycopy(ga, 4096, swapped, 2 * 4096, 4096);
        Files.write(a.disk(), swapped);
        assertInstanceOf(ChangedOnDisk.class, readError(a.file()), "records swapped");
        // record 2 of another file of the same library at the same place
        byte[] foreign = ga.clone();
        System.arraycopy(gb, 2 * 4096, foreign, 2 * 4096, 4096);
        Files.write(a.disk(), foreign);
        assertInstanceOf(ChangedOnDisk.class, readError(a.file()), "a record of another file");
        // the other file's header (genuine, same library)
        byte[] header = ga.clone();
        System.arraycopy(gb, 0, header, 0, 64);
        Files.write(a.disk(), header);
        assertInstanceOf(ChangedOnDisk.class, readError(a.file()), "another file's header");
        // a file of another library under this name (its key unknown here)
        Path c = SwitchHooks.seal(tmp.resolve("lib3"), SealedLayerTest.key(21));
        Files.createDirectories(c);
        Files.write(c.resolve("x"), a.clear());
        Path cd;
        try (Stream<Path> s = Files.list(tmp.resolve("lib3"))) { cd = s.findFirst().orElseThrow(); }
        Files.copy(cd, a.disk(), StandardCopyOption.REPLACE_EXISTING);
        Throwable t = readError(a.file());
        assertInstanceOf(ChangedOnDisk.class, t);
        assertTrue(t.getMessage().contains("another library"), t.getMessage());
        // a file written round the layer
        Files.writeString(a.disk(), "clear words written round the layer", StandardCharsets.UTF_8);
        assertTrue(readError(a.file()).getMessage().contains("not written by the library"), "said so");
    }

    @Test
    void aRecordOpenedForOneLibraryIsNeverAnsweredForAnother(@TempDir Path tmp) throws Exception {
        // the review's case: someone who knows library B's key, and has seen library A's file id and nonce on A's disk, plants a file in
        // B that carries both, while A's record is held opened in this process
        byte[] ka = SealedLayerTest.key(0x0a), kb = SealedLayerTest.key(0x0b);
        Path a = SwitchHooks.seal(tmp.resolve("lib-a"), ka), b = SwitchHooks.seal(tmp.resolve("lib-b"), kb);
        Files.createDirectories(a);
        Files.createDirectories(b);
        byte[] words = "private words kept in library A. ".repeat(90).getBytes(StandardCharsets.US_ASCII);
        Files.write(a.resolve("secret.txt"), words);
        ChunkCache.clear();
        assertArrayEquals(words, Files.readAllBytes(a.resolve("secret.txt")), "A's record 0 is now held opened");
        byte[] da;
        try (Stream<Path> s = Files.list(tmp.resolve("lib-a"))) { da = Files.readAllBytes(s.findFirst().orElseThrow()); }
        Seal.Keys keysB = new Seal.Keys(kb, 1);
        byte[] h = Arrays.copyOf(da, 64);
        System.arraycopy(Seal.hmac(keysB.header, Arrays.copyOf(h, 48)), 0, h, 48, 16);
        assertEquals(null, keysB.headerProblem(h, Seal.KIND_CONTENT), "a header B's layer takes, with A's file id");
        byte[] planted = new byte[da.length];
        System.arraycopy(h, 0, planted, 0, 64);
        System.arraycopy(da, 64, planted, 64, 12);   // A's nonce, the rest anything
        Files.write(tmp.resolve("lib-b").resolve(keysB.diskName("mine.txt")), planted);
        try { byte[] got = Files.readAllBytes(b.resolve("mine.txt")); throw new AssertionError(Arrays.equals(got, words) ? "library A's words read through library B" : "read " + got.length + " bytes"); }
        catch (ChangedOnDisk expected) { /* the cache answers a record only to the root whose keys opened it */ }
        // and within one library: two files whose ids share their first 16 bytes are two entries
        Files.write(a.resolve("second.txt"), words);
        Path second;
        try (Stream<Path> s = Files.list(tmp.resolve("lib-a"))) { second = s.filter(p -> !Arrays.equals(read(p), da)).findFirst().orElseThrow(); }
        byte[] d2 = Files.readAllBytes(second), h2 = Arrays.copyOf(d2, 64);
        System.arraycopy(da, 16, h2, 16, 16);   // the first 16 bytes of A's id, the last 16 its own
        System.arraycopy(Seal.hmac(new Seal.Keys(ka, 1).header, Arrays.copyOf(h2, 48)), 0, h2, 48, 16);
        byte[] p2 = new byte[da.length];
        System.arraycopy(h2, 0, p2, 0, 64);
        System.arraycopy(da, 64, p2, 64, 12);
        Files.write(second, p2);
        assertArrayEquals(words, Files.readAllBytes(a.resolve("secret.txt")), "A's record still held opened");
        assertInstanceOf(ChangedOnDisk.class, assertThrows(IOException.class, () -> Files.readAllBytes(a.resolve("second.txt"))), "the whole id keys an entry");
    }

    static byte[] read(Path p) { try { return Files.readAllBytes(p); } catch (IOException e) { return new byte[0]; } }

    @Test
    void aLongNamesRecordAndAFilesContentsNeverReadAsEachOther(@TempDir Path tmp) throws Exception {
        Made m = made(tmp, "lib", 300);
        String longName = "a name of a made-up record about the lighthouses of a made-up coast, long enough to need the long form on disk. ".repeat(2).strip();   // no space at its end: Windows takes no such name
        Files.writeString(m.root().resolve(longName), "kept under a long name", StandardCharsets.UTF_8);
        Path nine;
        try (Stream<Path> s = Files.list(tmp.resolve("lib"))) { nine = s.filter(p -> p.getFileName().toString().startsWith("9")).findFirst().orElseThrow(); }
        byte[] record = Files.readAllBytes(nine), contents = Files.readAllBytes(m.disk());
        // a long name's record put under a file's name: refused, not read as 224 bytes of contents
        Files.write(m.disk(), record);
        Throwable t = readError(m.file());
        assertInstanceOf(ChangedOnDisk.class, t);
        assertTrue(t.getMessage().contains("record of a long name"), t.getMessage());
        Files.write(m.disk(), contents);
        // a file's contents put where a long name's record belongs: refused in the listing
        Files.write(nine, contents);
        DirectoryIteratorException e = assertThrows(DirectoryIteratorException.class, () -> { try (DirectoryStream<Path> s = Files.newDirectoryStream(m.root())) { for (Path p : s) p.getFileName(); } });
        assertInstanceOf(ChangedOnDisk.class, e.getCause());
        Files.write(nine, record);
        ChunkCache.clear();
        assertEquals("kept under a long name", Files.readString(m.root().resolve(longName)), "each put back, both read");
        assertArrayEquals(m.clear(), Files.readAllBytes(m.file()));
    }

    @Test
    void aCutInsideARecordIsAnErrorAndACutAtARecordBoundaryIsNotDetected(@TempDir Path tmp) throws Exception {
        Made m = made(tmp, "lib", 3 * 4068 + 900);
        byte[] good = Files.readAllBytes(m.disk());
        for (int cut : new int[]{1, 40, 63, 70, 4096 + 10, 2 * 4096 + 28, good.length - 1}) {
            Files.write(m.disk(), Arrays.copyOf(good, cut));
            assertInstanceOf(ChangedOnDisk.class, readError(m.file()), "cut to " + cut + " bytes on disk");
        }
        Files.write(m.disk(), Arrays.copyOf(good, 2 * 4096));   // two whole records
        ChunkCache.clear();
        assertArrayEquals(Arrays.copyOf(m.clear(), 4004 + 4068), Files.readAllBytes(m.file()), "NOT detected: a cut at a record boundary reads as a shorter file");
    }

    @Test
    void aNameChangedOnDiskIsAnErrorInTheListing(@TempDir Path tmp) throws Exception {
        Made m = made(tmp, "lib", 10);
        String n = m.disk().getFileName().toString();
        char last = n.charAt(n.length() - 2);
        Path moved = m.disk().resolveSibling(n.substring(0, n.length() - 2) + (last == 'a' ? 'b' : 'a') + n.charAt(n.length() - 1));
        Files.move(m.disk(), moved);
        DirectoryIteratorException e = assertThrows(DirectoryIteratorException.class, () -> { try (DirectoryStream<Path> s = Files.newDirectoryStream(m.root())) { for (Path p : s) p.getFileName(); } });
        assertInstanceOf(ChangedOnDisk.class, e.getCause());
        assertTrue(e.getCause().getMessage().contains("changed outside the library"), e.getCause().getMessage());
        assertThrows(NoSuchFileException.class, () -> Files.readAllBytes(m.file()), "and the clear name finds nothing");
    }

    @Test
    void aTornLastRecordIsCutBackAndAnEarlierOneIsNot(@TempDir Path tmp) throws Exception {
        Made m = made(tmp, "lib", 3 * 4068 + 900);   // records 0..3, the last holds 900 - (4004 - 4068) bytes
        byte[] good = Files.readAllBytes(m.disk());
        assertEquals(0, Layer.cutTornEnd(m.file()), "nothing torn, nothing cut");
        // the last record torn, as a disk that tore a write would leave it
        byte[] torn = good.clone();
        for (int i = 3 * 4096 + 100; i < 3 * 4096 + 300; i++) torn[i] = 0;
        Files.write(m.disk(), torn);
        assertInstanceOf(ChangedOnDisk.class, readError(m.file()));
        long lost = Layer.cutTornEnd(m.file());
        assertEquals(4068, lost, "at most what the torn record could hold");
        ChunkCache.clear();
        assertArrayEquals(Arrays.copyOf(m.clear(), 4004 + 2 * 4068), Files.readAllBytes(m.file()), "cut back to the last record that checks");
        // the length torn inside the last record
        Files.write(m.disk(), Arrays.copyOf(good, 3 * 4096 + 20));
        assertEquals(4068, Layer.cutTornEnd(m.file()));
        ChunkCache.clear();
        assertEquals(4004 + 2 * 4068, Files.size(m.file()));
        // a record before the last torn: refused, the file as it was
        byte[] early = good.clone();
        early[4096 + 50] ^= 1;
        Files.write(m.disk(), early);
        assertInstanceOf(ChangedOnDisk.class, assertThrows(IOException.class, () -> Layer.cutTornEnd(m.file())));
        assertArrayEquals(early, Files.readAllBytes(m.disk()), "left as it was");
        try (FileChannel ch = FileChannel.open(m.disk(), StandardOpenOption.READ)) { assertEquals(good.length, ch.size()); }
    }
}
