package org.researchzosho.files;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Two processes on one encrypted root (a service beside a command line), and a writer killed at random points: what is read after the
 * kill is what a plain file may hold after the same kill (whole steps, and at most the one under way in part), never an error and never a
 * byte that was never written. The layer's own lock is not let go when this process closes another descriptor of the file (the review's
 * demonstration), and a program's own lock is let go under the layer exactly when it is on a plain disk. Starts programs: gates-only.
 */
class SealedProcessesTest {
    static Process child(String... args) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        for (String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) if (!a.startsWith("-Xmx") && !a.startsWith("-javaagent") && !a.startsWith("-agentlib")) cmd.add(a);
        cmd.addAll(List.of("-Xmx256m", "-cp", System.getProperty("java.class.path"), SealedChild.class.getName()));
        cmd.addAll(List.of(args));
        return new ProcessBuilder(cmd).redirectErrorStream(true).start();
    }

    @Test
    void twoProcessesAppendToOneLogAndEachLineLandsWhole(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(40));
        Files.createDirectories(root);
        int lines = 300;
        Process p = child("append", disk.toString(), "40", Integer.toString(lines));
        BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        assertEquals("ready", out.readLine());
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < lines; i++) {
            Files.writeString(root.resolve("changes.jsonl"), SealedChild.line("P", i), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            String s = Files.readString(root.resolve("changes.jsonl"), StandardCharsets.UTF_8);   // a reader while the other process writes
            String[] parts = s.split("\n", -1);
            for (int k = 0; k < parts.length - 1; k++) if (!parts[k].matches("\\{\"by\":\"[PC]\",\"n\":\\d+,\"pad\":\"q*\"}")) wrong.add(parts[k]);
        }
        String rest = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "the other process ended");
        assertEquals(0, p.exitValue(), rest);
        assertTrue(wrong.isEmpty(), "lines read that were never written whole: " + wrong);
        List<String> got = new ArrayList<>(Files.readAllLines(root.resolve("changes.jsonl"), StandardCharsets.UTF_8)), want = new ArrayList<>();
        for (String who : List.of("P", "C")) for (int i = 0; i < lines; i++) want.add(SealedChild.line(who, i).strip());
        Collections.sort(got);
        Collections.sort(want);
        assertEquals(want, got, "every line of both processes, each whole");
        assertTrue(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(SealedLayerTest.key(40), 1))).isEmpty());
    }

    @Test
    void aWriterKilledAtRandomLeavesWhatAPlainFileMayHold(@TempDir Path tmp) throws Exception {
        long seed = Long.getLong("seal.seed", new SplittableRandom().nextLong());
        SplittableRandom r = new SplittableRandom(seed);
        int rounds = Integer.getInteger("seal.kills", 24);
        for (int round = 0; round < rounds; round++) {
            Path disk = tmp.resolve("lib-" + round), root = SwitchHooks.seal(disk, SealedLayerTest.key(41));
            Process p = child("work", disk.toString(), "41", "0");
            BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("ready", out.readLine(), "seed " + seed);
            int wait = r.nextInt(60), last = -1;
            for (int k = 0; k < wait; k++) { String l = out.readLine(); if (l == null) break; if (l.startsWith("step ")) last = Integer.parseInt(l.substring(5)); }
            p.toHandle().destroyForcibly();   // killed (the process's own destroy would close its output too, and the steps it said last would be lost)
            assertTrue(p.waitFor(60, TimeUnit.SECONDS));
            for (String l; (l = out.readLine()) != null; ) if (l.startsWith("step ")) last = Integer.parseInt(l.substring(5));
            ChunkCache.clear();
            String where = "seed " + seed + " (-Dseal.seed), round " + round + ", killed after step " + last;
            check(root, disk, last, where);
        }
    }

    /** What a plain file may hold after a kill once step {@code k} was said done (step k + 1 may be done in part or whole). */
    static void check(Path root, Path disk, int k, String where) throws IOException {
        // the log: whole lines up to k, then part of line k + 1 at most
        StringBuilder all = new StringBuilder(), done = new StringBuilder();
        for (int i = 0; i <= k + 1; i++) { all.append(SealedChild.line("W", i)); if (i <= k) done.append(SealedChild.line("W", i)); }
        String log = Files.exists(root.resolve("log.jsonl")) ? Files.readString(root.resolve("log.jsonl"), StandardCharsets.UTF_8) : "";
        assertTrue(all.toString().startsWith(log) && log.length() >= done.length(), where + ": the log is not a prefix of what was written (" + log.length() + " chars)");
        // pos.bin: each byte as after step k, or as after step k + 1
        Path pos = root.resolve("pos.bin");
        if (Files.exists(pos) && k >= 0) {
            byte[] after = new byte[SealedChild.POS_SIZE];
            for (int i = 0; i <= k; i++) if (i % 3 == 0) System.arraycopy(SealedChild.posBytes(i), 0, after, SealedChild.posAt(i), SealedChild.posBytes(i).length);
            byte[] next = after.clone();
            if ((k + 1) % 3 == 0) System.arraycopy(SealedChild.posBytes(k + 1), 0, next, SealedChild.posAt(k + 1), SealedChild.posBytes(k + 1).length);
            byte[] got = Files.readAllBytes(pos);
            assertEquals(SealedChild.POS_SIZE, got.length, where + ": pos.bin's size");
            for (int b = 0; b < got.length; b++) if (got[b] != after[b] && got[b] != next[b]) fail(where + ": pos.bin byte " + b + " holds what was never written there");
        }
        // state.json, replaced whole: the last state written, or the one under way
        int lastState = -1;
        for (int i = 0; i <= k; i++) if (i % 5 == 0) lastState = i;
        Path st = root.resolve("state.json");
        if (Files.exists(st)) {
            String s = Files.readString(st, StandardCharsets.UTF_8);
            boolean ok = s.equals("{\"step\":" + lastState + "}") || (k + 1) % 5 == 0 && s.equals("{\"step\":" + (k + 1) + "}");
            assertTrue(ok, where + ": state.json is " + s);
        } else assertTrue(lastState < 0, where + ": state.json is gone");
        // rewrite.txt, emptied and written: the last one whole, or part of the one under way
        int lastRewrite = -1;
        for (int i = 0; i <= k; i++) if (i % 7 == 0) lastRewrite = i;
        Path rw = root.resolve("rewrite.txt");
        if (Files.exists(rw)) {
            String s = Files.readString(rw, StandardCharsets.UTF_8);
            boolean ok = lastRewrite >= 0 && s.equals(SealedChild.rewrite(lastRewrite)) || (k + 1) % 7 == 0 && SealedChild.rewrite(k + 1).startsWith(s) || lastRewrite < 0 && s.isEmpty();
            assertTrue(ok, where + ": rewrite.txt holds " + s.length() + " chars that were not a state of it");
        }
        // every file the layer's: whole, or empty (a file made and killed before its header, as a plain one is empty)
        List<String> problems = new ArrayList<>(SealGuard.check(new SealedRoot(disk, SealedRoot.fixed(SealedLayerTest.key(41), 1))));
        problems.removeIf(x -> x.endsWith("an empty file with no header (made round the layer)"));
        assertTrue(problems.isEmpty(), where + ": " + problems);
        try (Stream<Path> s = Files.walk(root)) {   // and every file reads, the half-written temporary files included
            for (Path f : s.filter(Files::isRegularFile).toList()) Files.readAllBytes(f);
        }
    }

    /** Another process that tries an exclusive lock on bytes of a file on disk when asked. */
    static final class Prober implements AutoCloseable {
        final Process p = child("probe");
        final BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        final PrintStream in = new PrintStream(p.getOutputStream(), true, StandardCharsets.UTF_8);

        Prober() throws IOException { assertEquals("ready", out.readLine()); }

        String tries(Path disk, long start, long length) {
            in.println(start + " " + length + " " + disk.toAbsolutePath());
            try { return out.readLine(); } catch (IOException e) { throw new UncheckedIOException(e); }
        }

        @Override public void close() { in.close(); p.destroy(); }
    }

    static Path onlyFile(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) { return s.findFirst().orElseThrow(); }
    }

    /** The key the layer takes its lock on {@code disk} under: its file key, else (Windows) its real path (SealedRoot.lockKey). */
    static Object lockKey(Path disk) throws IOException {
        Object k = Files.readAttributes(disk, BasicFileAttributes.class).fileKey();
        return k != null ? k : disk.toRealPath().toString();
    }

    @Test
    void theLayersLockIsNotLetGoWhenThisProcessClosesAnotherDescriptorOfTheFile(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(41));
        Files.createDirectories(root);
        Files.writeString(root.resolve("log.txt"), "a line\n", StandardCharsets.UTF_8);
        Path disk = onlyFile(tmp.resolve("lib"));
        Object key = lockKey(disk);
        try (Prober other = new Prober()) {
            // the review's sequence: the layer's lock held as the layer takes it, and a reader in this same thread opens the file and closes it
            List<String> seen = new ArrayList<>();
            try (FileChannel d = FileChannel.open(disk, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                SealedChannel.underLock(d, key, false, () -> {
                    seen.add("held: " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
                    try (SeekableByteChannel r = Files.newByteChannel(root.resolve("log.txt"), StandardOpenOption.READ)) { r.read(ByteBuffer.allocate(10)); }
                    seen.add("a reader opened and closed: " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
                    return null;
                });
            }
            seen.add("let go: " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
            assertEquals(List.of("held: refused", "a reader opened and closed: refused", "let go: got"), seen);

            // a writer of the layer in the middle of its step, and another thread that opens the file and closes it meanwhile
            List<String> during = new ArrayList<>();
            AtomicBoolean armed = new AtomicBoolean(true), closed = new AtomicBoolean();
            Thread[] reader = new Thread[1];
            SwitchHooks.midWrite = () -> {
                if (!armed.getAndSet(false)) return;
                during.add("held: " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
                reader[0] = new Thread(() -> {
                    try { Files.newByteChannel(root.resolve("log.txt"), StandardOpenOption.READ).close(); closed.set(true); }
                    catch (IOException e) { throw new UncheckedIOException(e); }
                });
                reader[0].start();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!SealedChannel.stripe(key).hasQueuedThread(reader[0]) && reader[0].isAlive() && System.nanoTime() < until) Thread.onSpinWait();
                during.add("the other thread's close waits: " + SealedChannel.stripe(key).hasQueuedThread(reader[0]) + ", closed " + closed.get());
                during.add("then: " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
            };
            try { Files.writeString(root.resolve("log.txt"), "another line\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND); }
            finally { SwitchHooks.midWrite = null; }
            reader[0].join(30_000);
            during.add("after the step: closed " + closed.get() + ", " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
            assertEquals(List.of("held: refused", "the other thread's close waits: true, closed false", "then: refused", "after the step: closed true, got"), during);
            assertEquals("a line\nanother line\n", Files.readString(root.resolve("log.txt"), StandardCharsets.UTF_8));
        }
    }

    /**
     * A time or a mode set on a file (the platform opens a descriptor of the file to set it, and closes it) while another thread of this
     * process holds the layer's lock on it: it waits for the step, so the lock is never let go in the middle of it (the file-system
     * review's probe, and the same for a mode).
     */
    @Test
    void aTimeOrAModeSetWhileAnotherThreadHoldsTheLayersLockWaitsForIt(@TempDir Path tmp) throws Exception {
        Path root = SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(44));
        Files.createDirectories(root);
        Files.writeString(root.resolve("log.txt"), "a line\n", StandardCharsets.UTF_8);
        Path disk = onlyFile(tmp.resolve("lib"));
        Object key = lockKey(disk);
        Map<String, Act> sets = new LinkedHashMap<>();
        sets.put("a time", () -> Files.setLastModifiedTime(root.resolve("log.txt"), FileTime.fromMillis(1_700_000_000_000L)));
        if (Seal.WINDOWS) {   // Windows has no modes: a file's access list and its attributes stand in their place (a read-only one would stop the next write)
            sets.put("an access list, through the file's own view", () -> { AclFileAttributeView v = Files.getFileAttributeView(root.resolve("log.txt"), AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS); v.setAcl(v.getAcl()); return null; });
            sets.put("an attribute by its name", () -> Files.setAttribute(root.resolve("log.txt"), "dos:hidden", true));
        } else sets.put("a mode, through the file's own descriptor", () -> { Files.getFileAttributeView(root.resolve("log.txt"), PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setPermissions(PosixFilePermissions.fromString("rw-r-----")); return null; });
        sets.put("a time by its attribute's name", () -> Files.setAttribute(root.resolve("log.txt"), "basic:lastModifiedTime", FileTime.fromMillis(1_600_000_000_000L)));
        try (Prober other = new Prober()) {
            for (Map.Entry<String, Act> set : sets.entrySet()) {
                List<String> during = new ArrayList<>();
                AtomicBoolean armed = new AtomicBoolean(true), done = new AtomicBoolean();
                Thread[] setter = new Thread[1];
                SwitchHooks.midWrite = () -> {
                    if (!armed.getAndSet(false)) return;
                    during.add("held: " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
                    setter[0] = new Thread(() -> { try { set.getValue().run(); done.set(true); } catch (IOException e) { throw new UncheckedIOException(e); } });
                    setter[0].start();
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (!SealedChannel.stripe(key).hasQueuedThread(setter[0]) && setter[0].isAlive() && System.nanoTime() < until) Thread.onSpinWait();
                    during.add("the setting waits: " + SealedChannel.stripe(key).hasQueuedThread(setter[0]) + ", done " + done.get());
                    during.add("then: " + other.tries(disk, SealedChannel.LAYER_BYTE, 1));
                };
                try { Files.writeString(root.resolve("log.txt"), "another line\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND); }
                finally { SwitchHooks.midWrite = null; }
                setter[0].join(30_000);
                during.add("after the step: done " + done.get());
                assertEquals(List.of("held: refused", "the setting waits: true, done false", "then: refused", "after the step: done true"), during, set.getKey());
            }
        }
        assertEquals(1_600_000_000_000L, Files.getLastModifiedTime(root.resolve("log.txt")).toMillis());
        if (Seal.WINDOWS) assertTrue(Files.isHidden(root.resolve("log.txt")));
        else assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("log.txt"))));
    }

    @Test
    void theProgramsOwnLockOnAFileIsAPlainFilesUnderTheLayer(@TempDir Path tmp) throws Exception {
        // what lets a program's own lock go is the same plain and encrypted: no look the layer makes closes a descriptor of the file. A read
        // of the same file (a second descriptor, closed) lets it go on Linux and macOS, plain and encrypted, as POSIX does; on Windows nothing
        // lets it go, and there the one difference is the rule's: a plain file refuses that read under the lock, an encrypted one reads
        List<List<String>> answers = new ArrayList<>();
        List<String> reads = new ArrayList<>();
        try (Prober other = new Prober()) {
            for (boolean encrypted : new boolean[]{false, true}) {
                Path root = encrypted ? SwitchHooks.seal(tmp.resolve("lib"), SealedLayerTest.key(42)) : tmp.resolve("plain");
                Files.createDirectories(root);
                Path lease = root.resolve("lease.json"), side = root.resolve("other.txt");
                Files.writeString(lease, "{\"held\":true}", StandardCharsets.UTF_8);
                Files.writeString(side, "x", StandardCharsets.UTF_8);
                Files.writeString(root.resolve("l".repeat(200)), "a long name in the same folder", StandardCharsets.UTF_8);
                Path disk = encrypted ? tmp.resolve("lib").resolve(new Seal.Keys(SealedLayerTest.key(42), 1).diskName("lease.json")) : lease;
                long at = encrypted ? SealedChannel.PROGRAM_BASE : 0;   // where the program's lock on bytes 0..100 lies on disk
                List<String> said = new ArrayList<>();
                List<Map.Entry<String, Act>> looks = List.of(
                        Map.entry("its size", () -> Files.size(lease)),
                        Map.entry("is it there", () -> Files.exists(lease) && Files.isRegularFile(lease) && Files.isReadable(lease)),
                        Map.entry("its times", () -> Files.getLastModifiedTime(lease)),
                        Map.entry("its attributes", () -> Files.readAttributes(lease, BasicFileAttributes.class).size()),
                        Map.entry("where it really lies", () -> lease.toRealPath()),
                        Map.entry("the same file", () -> Files.isSameFile(lease, root.resolve(".").resolve("lease.json"))),
                        Map.entry("the folder listed", () -> { try (Stream<Path> s = Files.list(root)) { return s.count(); } }),
                        Map.entry("the folder walked", () -> { try (Stream<Path> s = Files.walk(root)) { return s.count(); } }),
                        Map.entry("another file written", () -> { Files.writeString(side, "y", StandardCharsets.UTF_8); return Files.readString(side); }),
                        Map.entry("another file moved and back", () -> { Files.move(side, root.resolve("moved.txt")); return Files.move(root.resolve("moved.txt"), side); }),
                        Map.entry("a read of the same file", () -> {
                            try { return reads.add((encrypted ? "encrypted" : "plain") + ": " + Files.readString(lease, StandardCharsets.UTF_8)); }
                            catch (IOException refused) { return reads.add((encrypted ? "encrypted" : "plain") + ": refused"); }   // Windows, plain: the lock forbids it
                        }));
                try (FileChannel own = FileChannel.open(lease, StandardOpenOption.READ, StandardOpenOption.WRITE); FileLock held = own.lock(0, 100, false)) {
                    said.add("held: " + other.tries(disk, at, 100));
                    for (Map.Entry<String, Act> look : looks) {
                        look.getValue().run();
                        said.add(look.getKey() + ": " + other.tries(disk, at, 100));
                    }
                    assertTrue(held.isValid(), "the JDK still calls it held, on both");
                }
                answers.add(said);
            }
        }
        assertEquals(answers.get(0), answers.get(1), "plain, then encrypted");
        List<String> encrypted = answers.get(1);
        assertEquals("a read of the same file: " + (Seal.WINDOWS ? "refused" : "got"), encrypted.get(encrypted.size() - 1), "let go by the read's close on POSIX alone");
        assertTrue(encrypted.subList(0, encrypted.size() - 1).stream().allMatch(a -> a.endsWith(": refused")), encrypted.toString());
        assertEquals(List.of(Seal.WINDOWS ? "plain: refused" : "plain: {\"held\":true}", "encrypted: {\"held\":true}"), reads);
    }

    /**
     * Where the program's own lock lies on disk under the layer, seen by another process: above the layer's byte (2^62 + 1 + its position),
     * never on the file's own bytes and never on the layer's. So another process opens a lock file the program holds, reads it, and its
     * own try of the lock says the lock is held, as the program's lock files (FileLocks, a library's own) wait their turn; on Windows a lock
     * on the file's own bytes would refuse that very opening, which reads the header through the opener's own descriptor.
     */
    @Test
    void theProgramsLockLiesAboveTheLayersByteAndAnotherProcessOpensTheFileAndWaitsItsTurn(@TempDir Path tmp) throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(45));
        Files.createDirectories(root);
        Path guard = root.resolve(".lock-frontier");
        Path onDisk = disk.resolve(new Seal.Keys(SealedLayerTest.key(45), 1).diskName(".lock-frontier"));
        List<String> said = new ArrayList<>();
        try (Prober other = new Prober()) {
            try (FileChannel ch = FileChannel.open(guard, StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock held = ch.lock()) {
                said.add("the program's place, first byte: " + other.tries(onDisk, SealedChannel.PROGRAM_BASE, 1));
                said.add("the program's place, far on: " + other.tries(onDisk, SealedChannel.PROGRAM_BASE + (1L << 40), 1));
                said.add("the file's own bytes: " + other.tries(onDisk, 0, Seal.PAGE * 4L));
                said.add("the layer's byte: " + other.tries(onDisk, SealedChannel.LAYER_BYTE, 1));
                Process p = SealedProcessesTest.child("turn", disk.toString(), "45", ".lock-frontier");
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                assertTrue(p.waitFor(60, TimeUnit.SECONDS));
                said.add("another process, while it is held: " + out);
                assertTrue(held.isValid());
            }
            Process p = SealedProcessesTest.child("turn", disk.toString(), "45", ".lock-frontier");
            said.add("another process, once it is let go: " + new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip());
            assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        }
        assertEquals(List.of("the program's place, first byte: refused", "the program's place, far on: refused", "the file's own bytes: got", "the layer's byte: got",
                "another process, while it is held: opened, read 0 bytes, the lock is held by another", "another process, once it is let go: opened, read 0 bytes, the lock is its own"), said);
    }

    @FunctionalInterface interface Act { Object run() throws IOException; }

    /** {@code link} made a link to the folder {@code to}: a symbolic link, or on Windows, where one needs a privilege, a junction (which needs none). */
    static void linkTo(Path link, Path to) throws Exception {
        try { Files.createSymbolicLink(link, to); return; }
        catch (IOException | UnsupportedOperationException noLinks) { if (!Seal.WINDOWS) throw noLinks; }
        Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), to.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        if (!Files.isDirectory(link)) Assumptions.abort("no link and no junction could be made here: " + out.strip());
    }

    /**
     * A file reached by two spellings of its root (the path a library was given and its real place, a link or a junction on the way) is
     * written by two threads in turn: the layer's lock inside the process is taken under the file's key, which where the platform gives no
     * file key (Windows) is its path by the root's real place and its names on disk, one for both spellings. Java refuses a second
     * overlapping lock of one process on one file instead of waiting, so two keys would throw where one waits.
     */
    @Test
    void aFileReachedByTwoSpellingsOfItsRootIsWrittenInTurn(@TempDir Path tmp) throws Exception {
        Path real = Files.createDirectories(tmp.resolve("real").resolve("lib")), alias = tmp.resolve("alias");
        linkTo(alias, real);
        Path root = SwitchHooks.seal(alias, SealedLayerTest.key(46));
        Path viaAlias = root.resolve("log.txt"), viaReal = root.getFileSystem().getPath(real.toRealPath().resolve("log.txt").toString());
        Files.writeString(viaAlias, "one\n", StandardCharsets.UTF_8);
        SealedRoot sealed = new SealedRoot(LayerPath.bare(alias), SealedRoot.fixed(SealedLayerTest.key(46), 1));
        Path diskViaAlias = sealed.disk(Layer.platform(viaAlias)), diskViaReal = sealed.disk(Layer.platform(viaReal));
        assertNotEquals(diskViaAlias.toString(), diskViaReal.toString(), "two spellings of one file on disk");
        assertEquals(sealed.lockKey(null, diskViaAlias), sealed.lockKey(null, diskViaReal), "one key by the root's real place, where the platform gives no file key");
        assertEquals(diskViaReal.toRealPath().toString(), sealed.lockKey(null, diskViaAlias));
        Object key = sealed.lockKey(Files.readAttributes(diskViaReal, BasicFileAttributes.class), diskViaReal);
        AtomicBoolean armed = new AtomicBoolean(true);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<String> during = new ArrayList<>();
        Thread[] second = new Thread[1];
        SwitchHooks.midWrite = () -> {
            if (!armed.getAndSet(false)) return;
            second[0] = new Thread(() -> { try { Files.writeString(viaReal, "three\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND); } catch (Throwable t) { failed.set(t); } });
            second[0].start();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            // its write waits on the lock the first holds (a stream's step runs on the layer's own threads, so the waiter is one of those)
            while (SealedChannel.stripe(key).getQueueLength() == 0 && second[0].isAlive() && System.nanoTime() < until) Thread.onSpinWait();
            during.add("the other spelling waits: " + (SealedChannel.stripe(key).getQueueLength() > 0));
        };
        try { Files.writeString(viaAlias, "two\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND); }
        finally { SwitchHooks.midWrite = null; }
        second[0].join(30_000);
        assertNull(failed.get(), "the other spelling's write");
        assertEquals(List.of("the other spelling waits: true"), during);
        assertEquals("one\ntwo\nthree\n", Files.readString(viaAlias, StandardCharsets.UTF_8));
    }

    @Test
    void whatAChildTookInFromItsProgramReachesTheParentsGuard(@TempDir Path tmp) throws Exception {
        assumeTrue(SealSwitch.on(), "the test switch's taking-in (-Player=encrypted)");
        SealGuard.problems();   // what earlier tests of this process left is theirs
        Process p = child("takein", tmp.resolve("new-library").toString());
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, out);
        assertTrue(out.contains("the program's, round the layer"), out);
        List<String> said = SealGuard.problems();
        assertEquals(1, said.size(), said.toString());
        assertTrue(said.get(0).contains("made-by-the-program.md") && said.get(0).contains("made by the program round the layer at org.researchzosho.librarian.AtomicWrite"), said.get(0));
    }

    @Test
    void theGuardLooksAtTheRootsOfThisProcessAndOfThoseItStartedNotAtItsNeighbours() throws Exception {
        // the test task's other JVMs run their own tests beside this one: a root of theirs may be half made (fixtures not taken in yet)
        long self = ProcessHandle.current().pid(), above = ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(0L);
        assertEquals("sealed-roots-" + self + "-" + above + ".txt", SealGuard.said("sealed-roots-"), "each file says its process and the one that started it");
        assertTrue(SealGuard.fromHere("sealed-roots-" + self + "-" + above + ".txt"), "this process's");
        Process p = child("probe");
        try {
            assertEquals("ready", new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine());
            assertTrue(SealGuard.fromHere("taken-in-" + p.pid() + "-" + self + ".txt"), "a process this one started, running");
            assertTrue(SealGuard.fromHere("sealed-roots-" + (p.pid() + 7) + "-" + p.pid() + ".txt"), "and one that one started");
        } finally { p.destroy(); p.waitFor(30, TimeUnit.SECONDS); }
        assertTrue(SealGuard.fromHere("sealed-roots-" + p.pid() + "-" + self + ".txt"), "and once it has ended");
        assertTrue(!SealGuard.fromHere("sealed-roots-" + (self + 1) + "-" + above + ".txt"), "not another child of the one that started this one (the test task's other JVMs), running or ended");
        assertTrue(!SealGuard.fromHere("taken-in-" + (self + 2) + "-" + (self + 1) + ".txt"), "nor what such a one started");
    }
}
