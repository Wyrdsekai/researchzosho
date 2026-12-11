package org.researchzosho.files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.AtomicWrite;

import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread interrupted while it writes or reads (a run's workers when the run is stopped): each way the library opens a file does under
 * the encrypting layer what it does on a plain disk. The JDK's streams, and what Files.readAllBytes reads by, are not stopped by an
 * interrupt (the write lands, the thread keeps its interrupt); a channel opened as a channel is closed by it (ClosedByInterruptException).
 * Measured on the plain disk side by side; an interrupt that comes in the middle of a write is put there by the layer's own hook, since
 * no test can place one inside the JDK's call.
 */
class SealedInterruptTest {
    @AfterEach void noHook() { SwitchHooks.midWrite = null; }

    interface Way { void run(Path p) throws Exception; }

    static Map<String, Way> writes() {
        Map<String, Way> w = new LinkedHashMap<>();
        w.put("Files.newOutputStream", p -> { try (OutputStream o = Files.newOutputStream(p)) { o.write("kept".getBytes(StandardCharsets.UTF_8)); } });
        w.put("Files.write", p -> Files.write(p, "kept".getBytes(StandardCharsets.UTF_8)));
        w.put("Files.writeString", p -> Files.writeString(p, "kept"));
        w.put("Files.newBufferedWriter (a checkpoint's)", p -> { try (BufferedWriter b = Files.newBufferedWriter(p, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) { b.write("kept"); b.flush(); } });
        w.put("Files.newByteChannel", p -> { try (SeekableByteChannel c = Files.newByteChannel(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { c.write(ByteBuffer.wrap("kept".getBytes(StandardCharsets.UTF_8))); } });
        w.put("FileChannel.open", p -> { try (FileChannel c = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { c.write(ByteBuffer.wrap("kept".getBytes(StandardCharsets.UTF_8))); } });
        w.put("AtomicWrite.text", p -> AtomicWrite.text(p, "kept"));
        return w;
    }

    static Map<String, Way> reads() {
        Map<String, Way> r = new LinkedHashMap<>();
        r.put("Files.newInputStream", p -> { try (InputStream i = Files.newInputStream(p)) { if (i.read() != 'k') throw new IllegalStateException("read wrong"); } });
        r.put("Files.readAllBytes", p -> { if (Files.readAllBytes(p).length != 4) throw new IllegalStateException("read wrong"); });
        r.put("Files.readString", p -> { if (!Files.readString(p).equals("kept")) throw new IllegalStateException("read wrong"); });
        r.put("Files.readAllLines", p -> { if (!Files.readAllLines(p).equals(List.of("kept"))) throw new IllegalStateException("read wrong"); });
        r.put("Files.newByteChannel (read)", p -> { try (SeekableByteChannel c = Files.newByteChannel(p)) { c.read(ByteBuffer.allocate(4)); } });
        r.put("FileChannel.open (read)", p -> { try (FileChannel c = FileChannel.open(p)) { c.read(ByteBuffer.allocate(4), 0); } });
        return r;
    }

    /** What happened on an already interrupted thread: the error's kind (or none), whether the words are there after, whether the thread kept its interrupt. */
    static String outcome(Way w, Path p, boolean write) throws Exception {
        if (!write) Files.writeString(p, "kept");
        Thread.currentThread().interrupt();
        String error;
        try { w.run(p); error = "none"; } catch (Exception e) { error = e.getClass().getSimpleName(); }
        boolean kept = Thread.interrupted();
        boolean there = Files.exists(p) && Files.readString(p).equals("kept");
        return error + ", " + (there ? "there" : "not there") + ", interrupt " + (kept ? "kept" : "lost");
    }

    @Test
    void eachWayOfWritingAndReadingDoesWhatThePlainDiskDoesOnAnInterruptedThread(@TempDir Path tmp) throws Exception {
        Path plain = Files.createDirectories(tmp.resolve("plain")), root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(60));
        Files.createDirectories(root);
        int i = 0;
        for (var e : writes().entrySet()) {
            String p = outcome(e.getValue(), plain.resolve("w" + i), true), s = outcome(e.getValue(), root.resolve("w" + i), true);
            assertEquals(p, s, e.getKey() + ": encrypted against plain");
            i++;
        }
        for (var e : reads().entrySet()) {
            String p = outcome(e.getValue(), plain.resolve("r" + i), false), s = outcome(e.getValue(), root.resolve("r" + i), false);
            assertEquals(p, s, e.getKey() + ": encrypted against plain");
            i++;
        }
        // what the plain disk does, said so the comparison is not of two wrong answers
        assertEquals("none, there, interrupt kept", outcome(writes().get("Files.newBufferedWriter (a checkpoint's)"), plain.resolve("check"), true));
        assertEquals("ClosedByInterruptException, not there, interrupt kept", outcome(writes().get("FileChannel.open"), plain.resolve("check2"), true));
    }

    /**
     * The calls whose work the layer does itself (a copy, a long name's record read at a listing's or a real path's first look, written
     * when a long-named entry is made or moved) on an interrupted thread: done whole, as the platform does them, and the thread keeps its
     * interrupt. Each in a folder of its own, so every long name is looked at for the first time.
     */
    @Test
    void theLayersOwnWorkCompletesOnAnInterruptedThreadAsThePlatformsDoes(@TempDir Path tmp) throws Exception {
        String longName = "a long name of a note kept on the shelf ".repeat(5) + ".md", otherLong = "another long name of a note kept on the shelf ".repeat(5) + ".md";
        Map<String, Way> calls = new LinkedHashMap<>();
        calls.put("Files.copy", root -> Files.copy(root.resolve("shelf").resolve("note.md"), root.resolve("copied.md")));
        calls.put("Files.copy, REPLACE_EXISTING", root -> Files.copy(root.resolve("shelf").resolve("note.md"), root.resolve("old.md"), StandardCopyOption.REPLACE_EXISTING));
        calls.put("Files.copy to a long name", root -> Files.copy(root.resolve("shelf").resolve("note.md"), root.resolve(otherLong)));
        calls.put("a listing of a folder that holds a long name", root -> { try (DirectoryStream<Path> d = Files.newDirectoryStream(root.resolve("shelf"))) { int n = 0; for (Path x : d) n++; if (n != 2) throw new IllegalStateException("listed " + n); } });
        calls.put("toRealPath of a long name", root -> root.resolve("shelf").resolve(longName).toRealPath());
        calls.put("a long-named file made", root -> Files.writeString(root.resolve(otherLong), "kept"));
        calls.put("a file moved to a long name", root -> Files.move(root.resolve("shelf").resolve("note.md"), root.resolve(otherLong)));
        calls.put("Files.createDirectories", root -> Files.createDirectories(root.resolve("new").resolve("deeper")));
        int i = 0;
        for (var e : calls.entrySet()) {
            List<String> said = new ArrayList<>();
            for (boolean encrypted : new boolean[]{false, true}) {
                Path root = encrypted ? SwitchHooks.seal(tmp.resolve("lib-" + i), SealedLayerTest.key(62)) : tmp.resolve("plain-" + i);
                Files.createDirectories(root.resolve("shelf"));
                Files.writeString(root.resolve("shelf").resolve("note.md"), "the note");
                Files.writeString(root.resolve("shelf").resolve(longName), "long");
                Files.writeString(root.resolve("old.md"), "the old words");
                if (encrypted) ChunkCache.clear();
                Path at = encrypted ? fresh(Layer.platform(root), SealedLayerTest.key(62)) : root;   // the same root, its names never looked at
                Thread.currentThread().interrupt();
                String error;
                try { e.getValue().run(at); error = "done"; } catch (Exception x) { error = x.getClass().getSimpleName(); }
                boolean kept = Thread.interrupted();
                String after;
                try (Stream<Path> l = Files.list(root)) { after = l.map(x -> x.getFileName().toString().length() > 60 ? "a long name" : x.getFileName().toString()).sorted().toList() + " old " + Files.readString(root.resolve("old.md")); }
                said.add(error + ", interrupt " + (kept ? "kept" : "lost") + ", then " + after);
            }
            assertEquals(said.get(0), said.get(1), e.getKey() + ": encrypted against plain");
            assertTrue(said.get(0).startsWith("done, interrupt kept"), e.getKey() + ": the plain disk " + said.get(0));
            i++;
        }
    }

    /** A layer of its own over an encrypted root, whose names it has never looked at (as a process that opens the library afresh). */
    static Path fresh(Path platformRoot, byte[] key) {
        SealedProvider p = new SealedProvider(StrictDefaultProvider.platform(), new SealedRoot(platformRoot, SealedRoot.fixed(key, 1)));
        LayerFileSystem fs = new LayerFileSystem(p, p.platform.getFileSystem(URI.create("file:///")), false, platformRoot);
        p.fileSystem(fs);
        return new LayerPath(fs, platformRoot, false, false);
    }

    @Test
    void anInterruptInTheMiddleOfAStreamsWriteLetsItLandAndOneInAChannelsClosesIt(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(61));
        Files.createDirectories(root);
        Thread me = Thread.currentThread();
        SwitchHooks.midWrite = me::interrupt;   // the stop comes while the records are being written
        try (OutputStream o = Files.newOutputStream(root.resolve("stream.jsonl"), StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            o.write("a line kept\n".getBytes(StandardCharsets.UTF_8));
            o.write("and the next\n".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(Thread.interrupted(), "the thread keeps its interrupt");
        SwitchHooks.midWrite = null;
        assertEquals("a line kept\nand the next\n", Files.readString(root.resolve("stream.jsonl")), "both lines landed, as on the JDK's own stream");
        SwitchHooks.midWrite = me::interrupt;
        FileChannel c = FileChannel.open(root.resolve("channel.bin"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        assertThrows(ClosedByInterruptException.class, () -> c.write(ByteBuffer.wrap("lost".getBytes(StandardCharsets.UTF_8)), 0));
        assertTrue(Thread.interrupted());
        assertFalse(c.isOpen(), "the channel is closed, as a plain one an interrupt closes");
    }
}
