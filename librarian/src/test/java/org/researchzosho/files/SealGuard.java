package org.researchzosho.files;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Stream;

/**
 * The complete guard of the test switch: every file found on disk under an encrypted root is one the layer wrote (its header checks and
 * every record opens), and every name and every link's target inside the root decrypts, so a file written round the layer by any API
 * whatever is found. Run after each test, before its folders are removed ({@code LayerEscapes}), over the roots this process encrypted and
 * those the processes a test started report in the strict folder.
 *
 * <p>Allowed and named: a root's record ({@link RootRecord}); and the caps database {@code catalog/spend-caps.db}, its journal files and
 * the copies of it the program sets aside when it cannot read it, which SQLite opens by their text and which stay clear by the owner's
 * decision (layer-outside.txt), so they lie clear in a clear {@code catalog} folder beside the encrypted one.
 */
final class SealGuard {
    private SealGuard() { }

    private static final Set<Path> TRACKED = ConcurrentHashMap.newKeySet();
    private static final Map<Path, SealedRoot> ROOTS = new ConcurrentHashMap<>();
    /** The guard's own view of each root. */
    private static final Map<Path, SealedRoot> GUARD = new ConcurrentHashMap<>();
    /** The part each root is (its key is derived for it), as its process said. */
    private static final Map<Path, String> PARTS = new ConcurrentHashMap<>();
    /** Files found whole before, by where they lie and what the platform says of them (size, time, file key): not read again. */
    static final Map<Path, String> WHOLE = new ConcurrentHashMap<>();
    private static final Set<String> CLEAR_CAPS = Set.of("spend-caps.db", "spend-caps.db-journal", "spend-caps.db-wal", "spend-caps.db-shm");

    /** A root of the switch's, encrypted in this process (and said in the strict folder, for a parent process's guard). */
    static void track(Path root, SealedRoot sealed) {
        ROOTS.put(root, sealed);
        PARTS.put(root, sealed.part());
        if (!TRACKED.add(root)) return;
        String f = System.getProperty(Strict.PROPERTY);
        if (f == null || f.isBlank()) return;
        try {
            Path dir = Path.of(f.strip());
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(said("sealed-roots-")), root + "\t" + sealed.part() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) { /* this process's guard still has it */ }
    }

    /**
     * The roots to look at: this process's and those the processes it started have said (a library process a test started, running or
     * ended). Not those of the test task's other JVMs, which run their own tests beside this one: a root of theirs may be in the middle of
     * being made (a test's fixtures written in the clear, not taken in yet), and their own guard looks at it after their own test.
     */
    private static List<Path> roots() {
        List<Path> out = new ArrayList<>(TRACKED);
        String f = System.getProperty(Strict.PROPERTY);
        if (f == null || f.isBlank()) return out;
        try (Stream<Path> s = Files.list(Path.of(f.strip()))) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("sealed-roots-") && fromHere(x.getFileName().toString())).toList()) {
                for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) continue;
                    String[] w = line.strip().split("\t");
                    Path r = Path.of(w[0]);
                    PARTS.putIfAbsent(r, w.length > 1 ? w[1] : Layer.LIBRARY);
                    if (!out.contains(r)) out.add(r);
                }
            }
        } catch (IOException | RuntimeException e) { /* none said */ }
        return out;
    }

    /** A file of the strict folder this process writes: {@code kind}, its own number, the number of the process that started it. */
    static String said(String kind) {
        ProcessHandle me = ProcessHandle.current();
        return kind + me.pid() + "-" + me.parent().map(ProcessHandle::pid).orElse(0L) + ".txt";
    }

    /**
     * Whether a file "KIND-PID-PARENT.txt" of the strict folder was written by this process, or by one it started (its parent this one, or
     * one this one started, running or ended): not by the test task's other JVMs, nor by what they started.
     */
    static boolean fromHere(String file) {
        long pid, parent;
        try {
            String[] n = file.substring(file.indexOf('-', file.indexOf('-') + 1) + 1, file.length() - ".txt".length()).split("-");
            pid = Long.parseLong(n[0]);
            parent = Long.parseLong(n[1]);
        } catch (RuntimeException e) { return false; }
        long self = ProcessHandle.current().pid();
        if (pid == self || parent == self) return true;
        for (Optional<ProcessHandle> a = ProcessHandle.of(parent); a.isPresent(); a = a.get().parent()) if (a.get().pid() == self) return true;
        return false;
    }

    private static final Set<String> SAID = ConcurrentHashMap.newKeySet();

    /**
     * What is wrong under every root of the switch that is still there and was not said before (a test fails for what is wrong after it,
     * not for what an earlier test of its process left); empty when all is the layer's.
     */
    /** What the switch took into a new root's layer that the program had written round it (SealSwitch.take), not said yet. */
    private static final Queue<String> TAKEN = new ConcurrentLinkedQueue<>();

    /** Set in a process whose tests run with the guard after each (LayerEscapes); a process a test started has none. */
    static volatile boolean guardedHere;

    /** Said in this process's guard, or, in a process a test started (which has no guard), in the strict folder for the parent's. */
    static void takenIn(String what) {
        TAKEN.add(what);
        String f = System.getProperty(Strict.PROPERTY);
        if (guardedHere || f == null || f.isBlank()) return;
        try { Files.writeString(Path.of(f.strip(), said("taken-in-")), what.replace('\n', ' ') + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (IOException | RuntimeException e) { /* this process's guard still has it */ }
    }

    /** What the processes this one started took in that their program had written round the layer (their own guard never runs). */
    private static List<String> takenInByOthers() {
        List<String> out = new ArrayList<>();
        String f = System.getProperty(Strict.PROPERTY);
        if (f == null || f.isBlank()) return out;
        String own = said("taken-in-");
        try (Stream<Path> s = Files.list(Path.of(f.strip()))) {
            for (Path p : s.filter(x -> { String n = x.getFileName().toString(); return n.startsWith("taken-in-") && !n.equals(own) && fromHere(n); }).toList())
                for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) if (!line.isBlank()) out.add(line.strip());
        } catch (IOException | RuntimeException e) { /* none said */ }
        return out;
    }

    static List<String> problems() {
        List<String> out = new ArrayList<>();
        for (String t; (t = TAKEN.poll()) != null; ) out.add(t);
        for (String t : takenInByOthers()) if (SAID.add(t)) out.add(t);
        for (Path r : roots()) {
            Path platform = LayerPath.bare(r);
            if (!Files.isDirectory(platform, LinkOption.NOFOLLOW_LINKS)) continue;
            // every root read by the guard's own source (by its record, never given one; a destroyed key's root left unread), not by the program's
            SealedRoot sealed = GUARD.computeIfAbsent(platform, k -> new SealedRoot(k, SealSwitch.reading(PARTS.getOrDefault(r, PARTS.getOrDefault(platform, Layer.LIBRARY)))));
            for (String p : check(sealed)) if (SAID.add(p)) out.add(p);
        }
        return out;
    }

    /**
     * By root, how many names its last check found that a plain folder on Windows cannot hold (a character Windows keeps for paths, a space
     * or a dot at the end, a device's name). Not a fault: counted. On Windows the layer lists those its paths take and leaves out the others.
     */
    static final Map<Path, Integer> NOT_WINDOWS_NAMES = new ConcurrentHashMap<>();

    /** What is wrong under one encrypted root. */
    static List<String> check(SealedRoot root) {
        List<String> out = new ArrayList<>();
        int[] notWindows = {0};
        try {
            if (root.keysOrNull() == null) return out;
            walk(root, root.root, true, out, notWindows);
        } catch (IOException e) { out.add(root.root + ": " + e.getMessage()); }
        NOT_WINDOWS_NAMES.put(root.root, notWindows[0]);
        return out;
    }

    private static void walk(SealedRoot root, Path dir, boolean top, List<String> out, int[] notWindows) throws IOException {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) { for (Path x : s) entries.add(x); }
        catch (NoSuchFileException gone) { return; }   // removed meanwhile, by what the test left running
        for (Path x : entries) {
            String n = x.getFileName().toString();
            BasicFileAttributes a;
            try { a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); } catch (NoSuchFileException gone) { continue; }
            if (top && Keys.ownedName(n) && a.isRegularFile()) continue;   // the root's record, or one being written
            if (a.isDirectory() && SealSwitch.isRoot(x)) continue;   // a root of its own inside this one (a library's in another's folder, made a root before it): checked as its own
            switch (SealedRoot.form(n)) {
                case FOREIGN -> {
                    if (top && n.equals("catalog") && a.isDirectory()) { clearCaps(x, out); continue; }
                    out.add(x + ": a name the file layer did not write (written round it)");
                    continue;
                }
                case NAME_FILE -> {
                    if (!Files.exists(dir.resolve("8" + n.substring(1)), LinkOption.NOFOLLOW_LINKS)) out.add(x + ": the record of a long name whose entry is gone");
                    file(root, x, a, out);
                    continue;
                }
                default -> {
                    // every long-named entry has its record beside it (the layer keeps them so with no lock between them, whatever order a make
                    // and a removal of the name run in): without it no process could list this folder again
                    if (SealedRoot.form(n) == SealedRoot.Form.LONG && !Files.exists(dir.resolve(SealedRoot.nameFileOf(n)), LinkOption.NOFOLLOW_LINKS)) {
                        out.add(x + ": a long name's entry without its record");
                        continue;
                    }
                    String c;
                    try { c = root.clearName(dir, n); } catch (IOException e) { out.add(x + ": " + e.getMessage()); continue; }
                    if (c != null && SealedRoot.notAWindowsName(c) != null) notWindows[0]++;
                }
            }
            if (a.isDirectory()) walk(root, x, false, out, notWindows);
            else if (a.isRegularFile()) file(root, x, a, out);
            else if (a.isSymbolicLink()) {
                try {
                    Path clearDir = root.clear(dir);
                    if (clearDir == null) throw new IOException("its folder's names do not decrypt");
                    root.clearTarget(clearDir.resolve(root.clearName(dir, n)), Files.readSymbolicLink(x));
                } catch (IOException e) { out.add(x + ": " + e.getMessage()); }
            } else out.add(x + ": a special file (not a file, folder or link) inside an encrypted root");
        }
    }

    /** The clear catalog folder: the caps database's files and nothing else. */
    private static void clearCaps(Path dir, List<String> out) throws IOException {
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            for (Path x : s) { String n = x.getFileName().toString(); if (!CLEAR_CAPS.contains(n) && !n.startsWith("spend-caps.db.unreadable-")) out.add(x + ": a name the file layer did not write (written round it)"); }
        }
    }

    /**
     * One file: its header checks and every record opens. Read as a reader of the layer reads: what does not check is read again under the
     * layer's shared lock (a writer the test left running may have been half way through it). An empty file whose name is the layer's is
     * one the layer is making (its header is written under the lock just after the file is made), or one a crash left: no content either way.
     */
    private static void file(SealedRoot root, Path f, BasicFileAttributes a, List<String> out) {
        String seen = a.size() + "/" + a.lastModifiedTime().toMillis() + "/" + a.fileKey();
        if (seen.equals(WHOLE.get(f))) return;
        List<String> first = new ArrayList<>();
        int kind = SealedRoot.form(f.getFileName().toString()) == SealedRoot.Form.NAME_FILE ? Seal.KIND_NAME : Seal.KIND_CONTENT;
        Object key = root.lockKey(a, f);
        // a file the program holds a lock of its own on, in this process: a descriptor of the guard's closed on it would let that lock go
        // (POSIX), under a service that runs on; it is looked at after the next test instead, or at the run's end
        if (SealedChannel.programLocked(key)) return;
        FileChannel ch = null;
        try {
            ch = FileChannel.open(f, StandardOpenOption.READ);
            FileChannel c = ch;
            if (whole(root, f, c, kind, first)) { WHOLE.put(f, seen); return; }
            List<String> again = new ArrayList<>();
            if (SealedChannel.underLock(c, key, true, () -> whole(root, f, c, kind, again))) { WHOLE.put(f, seen); return; }
            out.addAll(again);
        } catch (NoSuchFileException gone) { /* removed meanwhile */ }
        catch (IOException e) { out.add(f + ": " + e.getMessage()); }
        finally { if (ch != null) try { SealedChannel.closeUnderLock(key, ch); } catch (IOException ignored) { } }   // never a close inside another's hold of the file's lock
    }

    private static boolean whole(SealedRoot root, Path f, FileChannel ch, int kind, List<String> out) throws IOException {
        long len = ch.size();
        if (len == 0) return true;
        if (len < Seal.HEADER) { out.add(f + ": shorter than a header"); return false; }
        ByteBuffer hb = ByteBuffer.allocate(Seal.HEADER);
        while (hb.hasRemaining()) if (ch.read(hb, hb.position()) < 0) break;
        byte[] h = hb.array();
        Seal.Keys k = root.keys(f);
        String why = k.headerProblem(h, kind);
        if (why != null) { out.add(f + ": " + why); return false; }
        long size = Seal.clearSize(len);
        if (size < 0) { out.add(f + ": its length is not a whole file's (cut)"); return false; }
        var key = k.fileKey(h);
        byte[] rec = new byte[Seal.PAGE], plain = new byte[Seal.PAGE];
        for (long i = 0; size > 0 && i <= Seal.recordOf(size - 1); i++) {
            int clen = (int) Math.min(Seal.capacity(i), size - Seal.clearStart(i));
            ByteBuffer rb = ByteBuffer.wrap(rec, 0, clen + Seal.OVER);
            while (rb.hasRemaining()) if (ch.read(rb, Seal.recordAt(i) + rb.position()) < 0) break;
            if (rb.hasRemaining() || !Seal.open(key, h, i, rec, clen + Seal.OVER, plain)) { out.add(f + ": record " + i + " does not open"); return false; }
        }
        Arrays.fill(plain, (byte) 0);
        return true;
    }
}
