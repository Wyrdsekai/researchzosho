package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One write call of any length, from anywhere in a file, through the encrypting layer: what a plain file holds after it. A file's first
 * record is shorter than a page (its header lies before it), and a single write that began in it and went on past 64 records ran past
 * the layer's batch (a write of 260,325 bytes from the start threw, 2026-12-10); the program's own writers go in pieces of a few
 * kilobytes, so no test had made one.
 */
class SealedLongWriteTest {

    static byte[] made(long seed, int n) { byte[] b = new byte[n]; new Random(seed).nextBytes(b); return b; }

    @Test
    void oneLongWriteFromTheStartOfAFileIsWhatAPlainFileHolds(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(21)), plain = Files.createDirectories(tmp.resolve("plain"));
        Files.createDirectories(root);
        // the edge itself (64 records from the start hold 4,004 + 63 * 4,068 = 260,288 clear bytes), a megabyte, and several megabytes
        int[] sizes = {260_287, 260_288, 260_289, 260_324, 260_325, 262_144, 1 << 20, 5 * (1 << 20) + 17};
        for (int n : sizes) {
            byte[] data = made(n, n);
            Path a = root.resolve("long-" + n + ".bin"), b = plain.resolve("long-" + n + ".bin");
            try (FileChannel c = FileChannel.open(a, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) { assertEquals(n, c.write(ByteBuffer.wrap(data)), "one call takes it all: " + n); }
            Files.write(b, data);
            assertEquals(Files.size(b), Files.size(a), "the size of " + n);
            assertArrayEquals(Files.readAllBytes(b), Files.readAllBytes(a), "the bytes of " + n);
        }
        // the same through a stream given one array, as a program that saves what it holds in memory does
        byte[] whole = made(7, 3 * (1 << 20));
        try (OutputStream out = Files.newOutputStream(root.resolve("stream.bin"))) { out.write(whole); }
        assertArrayEquals(whole, Files.readAllBytes(root.resolve("stream.bin")), "a stream given one array");
    }

    @Test
    void longWritesFromAnywhereOverWhatIsThereAreWhatAPlainFileHolds(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(22)), plain = Files.createDirectories(tmp.resolve("plain"));
        Files.createDirectories(root);
        Random r = new Random(20261210L);
        for (int round = 0; round < 40; round++) {
            Path a = root.resolve("f" + round), b = plain.resolve("f" + round);
            int had = r.nextInt(3) == 0 ? 0 : r.nextInt(700_000);
            byte[] first = made(round, had);
            Files.write(a, first);
            Files.write(b, first);
            for (int w = 0; w < 3; w++) {
                // a start in the first record, at a record's edge, or anywhere; a length from a few records to past two batches
                long pos = switch (r.nextInt(4)) { case 0 -> r.nextInt(4_100); case 1 -> 4_004L + 4_068L * r.nextInt(70); case 2 -> r.nextInt(had + 1); default -> r.nextInt(600_000); };
                byte[] data = made(round * 31L + w, 200_000 + r.nextInt(500_000));
                for (Path p : new Path[]{a, b}) {
                    try (FileChannel c = FileChannel.open(p, StandardOpenOption.WRITE)) {
                        ByteBuffer buf = ByteBuffer.wrap(data);
                        long at = pos;
                        while (buf.hasRemaining()) at += c.write(buf, at);
                    }
                }
                String said = "round " + round + " write " + w + " at " + pos + " of " + data.length + " over " + had;
                assertEquals(Files.size(b), Files.size(a), "the size, " + said);
                assertArrayEquals(Files.readAllBytes(b), Files.readAllBytes(a), "the bytes, " + said);
            }
            Arrays.fill(first, (byte) 0);
        }
    }
}
