package org.researchzosho.librarian;

import org.researchzosho.files.DiskNames;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.LibraryKey;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.RootRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.Channels;
import java.nio.channels.FileLock;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Where a library under the account service lives (0.8.0, places): the one place in the code that builds a library's path. The
 * runners, the node and the commands ask it; nothing else puts a library's folder together.
 *
 * <p>This is the first form, a volume per machine. A library is a folder {@code <root>/libraries/<name>} holding the library itself
 * ({@code library/}), its own settings ({@code home/}), its temporary folder and its Java home, and its log. Its <b>copy</b> is
 * {@code <accounts_copies>/<library id>/}: the library and its settings as files, a list of what the copy holds (each file's size
 * and time), and a mark written last that says when the copy was whole. Bringing a copy up to date reads the library's side and
 * writes only what changed. A copy made while the library is stopped holds its search index too; one made while it runs leaves
 * the index as the last stopped copy had it, since an index is written to while it is read. A folder taken out of service (moved,
 * replaced by its copy, removed) is <b>set aside</b>, {@code <root>/aside/…}, and removed with what else was set aside for it when
 * its days of grace are over.
 *
 * <p>With a shared file system a second form would answer the same calls: one folder for every machine, and nothing to bring.
 */
public final class LibraryPlaces {
    private static final Logger SAY = LoggerFactory.getLogger(LibraryPlaces.class);

    /** The folder the libraries' copies are kept in (another disk, a mounted bucket). Unset: no copies. */
    public static final String COPIES = "RESEARCHZOSHO_ACCOUNTS_COPIES";
    /** After how many minutes a library's copy is brought up to date at a quiet moment when something changed. Unset: 10. */
    public static final String COPY_AFTER = "RESEARCHZOSHO_ACCOUNTS_COPY_AFTER";
    /** How long a folder set aside is kept before it is removed: 30 days; a test shortens it. */
    static volatile long GRACE_MS = 30L * 24 * 3_600_000;

    /** What a library's folder holds, by name. */
    static final String LIBRARY = "library", HOME = "home", TMP = "tmp", USER = "user", LOG = "serve.log";
    /** What a copy holds: the library and its settings; the rest of the folder is made again. */
    static final List<String> KEPT = List.of(LIBRARY, HOME);
    /** The search index, inside the library: copied only while the library is stopped. */
    static final String INDEX = LIBRARY + "/.index";
    /** An encrypted library's record (which key opens it), clear, inside its folder's library: copied, and not counted as one of its files. */
    static final String RECORD = LIBRARY + "/" + RootRecord.NAME;
    /** The note a library brought back from its copy finds in itself, and shows. */
    static final String BROUGHT_BACK = "brought-back.json";
    /** The note a library whose folder was moved finds in itself: where it was, so its jobs' own paths are put right at its start. */
    static final String MOVED_FROM = "moved-from.txt";

    /**
     * Writes where the library at {@code now} was before, for {@link #relocated} at its next start: into a plain library's catalog, as
     * ever; for an encrypted library into its folder's home, which is clear (a path, no content), so the service writes nothing into an
     * encrypted library and needs no key for it.
     */
    static void movedFrom(Path now, Path was) throws IOException {
        String text = library(was).toAbsolutePath().normalize() + "\n";
        if (encrypted(now)) { Files.createDirectories(home(now)); Files.writeString(home(now).resolve(MOVED_FROM), text, StandardCharsets.UTF_8); return; }
        Path catalog = Layer.exit(library(now).resolve("catalog"));   // exit: a note written into a plain library, by its clear name
        Files.createDirectories(catalog);
        Files.writeString(catalog.resolve(MOVED_FROM), text, StandardCharsets.UTF_8);
    }

    /** Whether the library in the folder {@code folder} (a library's folder: library, home, ...) is encrypted: it holds a record. */
    static boolean encrypted(Path folder) { return RootRecord.in(Layer.asItLies(library(folder))); }

    /**
     * Where a note the service wrote for the library {@code store} lies: in its catalog (a plain library), else in the home of its folder
     * (an encrypted one): beside its root ({@code <folder>/home}), or, in a container, where it sees its settings.
     */
    static Path note(LibraryStore store, String name) {
        Path in = store.root().resolve("catalog").resolve(name);
        if (Files.isRegularFile(in)) return in;
        Path root = Layer.besideRoot(store.root()).toAbsolutePath().normalize();
        if (root.getFileName() != null && root.getFileName().toString().equals(LIBRARY) && root.getParent() != null) {
            Path beside = home(root.getParent()).resolve(name);
            if (Files.isRegularFile(beside)) return beside;
        }
        Path home = Config.home().resolve(name);
        return Files.isRegularFile(home) ? home : null;
    }

    /**
     * At a library's start: when its folder was moved (another root, or brought back from its copy onto another machine), the paths its
     * jobs keep of their own files (the document a translation reads, where it writes) name the old place: they are put right, in the
     * job records and in the work each kept, so a job goes on from its kept work, reads its document where it is now, and writes there.
     * How many files were put right.
     */
    public static int relocated(LibraryStore store) throws IOException {
        Path note = note(store, MOVED_FROM);
        if (note == null) return 0;
        String was = Files.readString(note, StandardCharsets.UTF_8).strip(), now = store.root().toAbsolutePath().normalize().toString();
        int n = 0;
        Path jobs = store.root().resolve("catalog").resolve("jobs");
        if (!was.isEmpty() && !was.equals(now) && Files.isDirectory(jobs)) {
            try (Stream<Path> s = Files.walk(jobs)) {
                // the job records, and the work each kept (where it writes is kept there too: catalog/jobs/work/<job>/artifacts.jsonl)
                for (Path f : s.filter(p -> (p.toString().endsWith(".json") || p.toString().endsWith(".jsonl")) && !jobs.relativize(p).toString().startsWith("done")).toList()) {
                    String text = Files.readString(f, StandardCharsets.UTF_8), put = text.replace(was + "/", now + "/").replace(was + "\"", now + "\"");
                    if (!put.equals(text)) { writeWhole(f, put); n++; }
                }
            }
        }
        Files.delete(note);
        return n;
    }

    private final AccountStore store;
    /** The node of this machine that changes the places ("" on a machine that runs none): what it sets aside is written down for it, and swept by it (ROB 4). */
    private final String node;

    public LibraryPlaces(AccountStore store) { this(store, ""); }

    /** Places as the node {@code node} of this machine changes them ("" for a machine that runs none). */
    public LibraryPlaces(AccountStore store, String node) { this.store = store; this.node = node == null ? "" : node; }

    // ---- where ----

    /** The folder a new library named {@code name} is made in, under a root. */
    static Path newFolder(Path root, String name) { return Layer.asItLies(root.resolve("libraries").resolve(name)); }

    /** The folder a library is kept in. */
    /** The folder a library is kept in, as it lies on the disk: the service moves, copies, counts and removes it without reading what is in it (what it reads goes through a {@link LibraryStore}). */
    static Path folder(AccountStore.Library lib) { return Layer.asItLies(Path.of(lib.folder())); }
    static Path library(AccountStore.Library lib) { return library(folder(lib)); }
    static Path library(Path folder) { return folder.resolve(LIBRARY); }
    static Path home(Path folder) { return folder.resolve(HOME); }
    static Path tmp(Path folder) { return folder.resolve(TMP); }
    static Path user(Path folder) { return folder.resolve(USER); }
    static Path log(Path folder) { return folder.resolve(LOG); }

    /** The root a library's folder is under: {@code <root>/libraries/<name>}. */
    static Path rootOf(AccountStore.Library lib) { Path f = folder(lib).toAbsolutePath().normalize(); return f.getParent() == null || f.getParent().getParent() == null ? f : f.getParent().getParent(); }

    /** The folder the copies are kept in; null when none is set. */
    static Path copies() { String v = Config.get(COPIES); return v == null || v.isBlank() ? null : Path.of(v.strip()).toAbsolutePath().normalize(); }

    /** A library's copy; null when no folder for copies is set. An id that is not one is refused: no path is built from it. */
    static Path copy(String libraryId) {
        Path c = copies();
        if (c == null) return null;
        if (!idOk(libraryId)) throw new IllegalArgumentException(notAnId(libraryId));
        return Layer.asItLies(under(c, libraryId));   // a copy is written and read back as it lies, as the folder it copies is
    }

    /** A library's id as the last part of a path may hold it: letters, digits, _ and -, at most 64 (the program makes lib_ and 16 hex digits). */
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    static boolean idOk(String id) { return id != null && ID.matcher(id).matches(); }
    static String notAnId(String id) { return Pages.t("\"{0}\" is not a library's id: a library's id holds letters, digits, _ and - only. Nothing was taken in.", String.valueOf(id)); }

    /** {@code base} and one part under it, which must stay under it. */
    static Path under(Path base, String part) {
        Path b = base.toAbsolutePath().normalize(), p = b.resolve(part).normalize();
        if (!p.startsWith(b) || p.equals(b) || !p.getParent().equals(b)) throw new IllegalArgumentException(part + " is not one folder under " + b);
        return p;
    }

    /** After how long, in milliseconds, a copy is brought up to date at a quiet moment when something changed. */
    static long copyAfterMs() { Long t = COPY_AFTER_MS; return t != null ? t : Math.max(1, Config.getInt(COPY_AFTER, 10)) * 60_000L; }
    /** A test's own time, in milliseconds; null: the setting. */
    static volatile Long COPY_AFTER_MS = Long.getLong("researchzosho.accounts.copy_after_ms");

    // ---- the copy ----

    /** How long a pass or a change of a library's folder waits for another one of its copy to end; a test shortens it. */
    static volatile long COPY_WAIT_MS = 15 * 60_000L;
    private static final Map<String, ReentrantLock> COPY_HELD = new ConcurrentHashMap<>();

    /**
     * The library's copy held for one pass or one change of its folder, whatever process makes it (0.8.0 review, ROB 7): a lock of this
     * process, and a lock on a file in the copy's folder that another process (the node, the command line) waits on as well. Taken again
     * by the same thread, it is the same hold. Null when no folder for copies is set.
     */
    static Closeable holdCopy(String libraryId) throws IOException {
        Path c = copy(libraryId);
        if (c == null) return null;
        ReentrantLock mine = COPY_HELD.computeIfAbsent(libraryId, k -> new ReentrantLock());
        try { if (!mine.tryLock(COPY_WAIT_MS, TimeUnit.MILLISECONDS)) throw new IOException(Pages.t("The copy of the library {0} is being written by another task; ask again in a few minutes.", libraryId)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
        if (mine.getHoldCount() > 1) return mine::unlock;   // this thread holds it already
        FileChannel ch = null;
        try {
            Path holds = copies().resolve(HOLDS);   // beside the copies, not in one: a copy removed leaves its hold, and one waiting finds nothing to copy
            Files.createDirectories(holds);
            ch = FileChannel.open(under(holds, libraryId), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            long until = System.currentTimeMillis() + COPY_WAIT_MS;
            FileLock lock;
            while ((lock = ch.tryLock()) == null) {
                if (System.currentTimeMillis() > until) throw new IOException(Pages.t("The copy of the library {0} is being written by another task; ask again in a few minutes.", libraryId));
                try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("interrupted"); }
            }
            FileLock held = lock; FileChannel open = ch;
            return () -> { try { held.release(); open.close(); } finally { mine.unlock(); } };
        } catch (IOException | RuntimeException e) {
            if (ch != null) { try { ch.close(); } catch (IOException ignored) { } }
            mine.unlock();
            throw e;
        }
    }

    /** The folder of the copies' holds, a file a library, beside the copies. */
    static final String HOLDS = ".holds";

    /** One pass that brought a copy up to date: from when to when, of which start, whether the library was stopped (the index came too), and what it found. */
    public record Copy(String library, long began, long ended, long epoch, boolean stopped, int files, long bytes, int changed, int removed, boolean interrupted) {
        /** When the copy was made, as a person reads it. */
        String when() { return DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm z", Locale.ENGLISH).format(Instant.ofEpochMilli(ended > 0 ? ended : began).atZone(ZoneId.systemDefault())); }   // with its zone: a service in a container tells UTC
    }

    /** A file as the copy last saw it on the library's side: its size and its time; a folder has size -1. */
    private record Seen(long size, long time) { }

    /**
     * The names on disk an act on a library's folder knows a few of its files by: the lease, the search index, {@code catalog/library.md}.
     * A plain library's are its clear names; an encrypted library's are sealed under its key (its name keys only: nothing of a file is
     * opened), found as an encrypted root's key always is: through the service's master key, or the person's key file.
     */
    static final class Names {
        private final DiskNames lib;
        private final String lease, guard;
        private Names(DiskNames lib) throws IOException {
            this.lib = lib;
            this.lease = lib.sealed() ? lib.disk("serve.lock") : null;
            this.guard = lib.sealed() ? lib.disk("serve.lock.guard") : null;
        }
        /** The names of the library in the library's folder {@code folder} ({@code library/} under it). */
        static Names of(Path folder) throws IOException { return new Names(DiskNames.of(library(folder))); }
        /** The names of the library whose own root is {@code library}. */
        static Names ofLibrary(Path library) throws IOException { return new Names(DiskNames.of(library)); }
        boolean sealed() { return lib.sealed(); }
        /** A path relative to the library's folder ({@code library/catalog/library.md}, {@code home/config}) as it lies on disk. */
        String inFolder(String rel) throws IOException { return rel.startsWith(LIBRARY + "/") ? LIBRARY + "/" + lib.disk(rel.substring(LIBRARY.length() + 1)) : rel; }
        /** A path relative to the library's own root ({@code catalog/library.md}) as it lies on disk. */
        String inLibrary(String rel) throws IOException { return lib.disk(rel); }
        /** The file {@code rel} of the library whose own root is {@code library}, as it lies, by its name on disk. */
        Path at(Path library, String rel) throws IOException { return lib.at(library, rel); }
        /** Whether a path's last name is the folder's own lease, which names a process of this machine and is never part of a copy. */
        boolean never(String rel) {
            String n = rel.substring(rel.lastIndexOf('/') + 1);
            return lease == null ? n.startsWith("serve.lock") : n.equals(lease) || n.equals(guard);
        }
        /** The lease's two files of the library whose own root is {@code library}, as they lie. */
        List<Path> leases(Path library) throws IOException { return List.of(at(library, "catalog/serve.lock"), at(library, "catalog/serve.lock.guard")); }
        @Override public String toString() { return lib.toString(); }
    }

    /** Whether a path inside a plain library's folder is never part of a copy: the folder's own lease (its file names begin so). */
    static boolean never(String rel) { String n = rel.substring(rel.lastIndexOf('/') + 1); return n.startsWith("serve.lock"); }

    /**
     * Brings the library's copy up to date: every file of the library and its settings whose size or time changed is written (to a
     * name of its own, then put in place, so each file in the copy is whole), what is gone is removed, the list of what the copy
     * holds is written, and the mark last. {@code stopped}: the library is not running, so its index comes too. Null when no folder
     * for copies is set. A pass interrupted (the machine stopped) leaves a mark that says when it began; the next pass finishes it.
     */
    public Copy bringUp(AccountStore.Library lib, long epoch, boolean stopped) throws IOException {
        if (copy(lib.id()) == null) return null;
        try (Closeable held = holdCopy(lib.id())) { return bringUpHeld(lib, epoch, stopped); }   // one pass at a time, whatever process (ROB 7)
    }

    private Copy bringUpHeld(AccountStore.Library lib, long epoch, boolean stopped) throws IOException {
        Path to = copy(lib.id());
        if (to == null) return null;
        Path from = folder(lib);
        if (converting(from)) throw new IOException(convertingSaid(lib));   // a copy never carries a conversion's mark
        // a library that cannot be seen (its disk unmounted, a network mount lost) is not a library with nothing in it: its copy is left as it was
        if (!Files.isDirectory(library(from), LinkOption.NOFOLLOW_LINKS))
            throw new IOException(Pages.t("The library {0} cannot be seen at {1} (it has no catalog/library.md there), so its copy was left as it was.", lib.title(), from));
        Names names = Names.of(from);   // the lease, the index and the catalog by their names on disk: an encrypted library's through its key
        String index = names.inFolder(INDEX);
        if (!Files.isRegularFile(names.at(library(from), "catalog/library.md"), LinkOption.NOFOLLOW_LINKS))
            throw new IOException(Pages.t("The library {0} cannot be seen at {1} (it has no catalog/library.md there), so its copy was left as it was.", lib.title(), from));
        Path files = to.resolve("files");
        Files.createDirectories(files);
        long began = System.currentTimeMillis();
        Path updating = to.resolve("updating");
        boolean wasInterrupted = Files.exists(updating);
        Files.writeString(updating, Instant.ofEpochMilli(began) + "\n", StandardCharsets.UTF_8);
        if (wasInterrupted) clearHalfWritten(files);
        Map<String, Seen> had = manifest(to), now = new TreeMap<>();
        List<String> unread = new ArrayList<>();
        int[] changed = {0}; long[] bytes = {0};
        for (String top : KEPT) {
            Path base = from.resolve(top);
            if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) continue;
            Files.walkFileTree(base, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) throws IOException {
                    String rel = rel(from, dir);
                    if (!listable(rel)) return FileVisitResult.SKIP_SUBTREE;   // a name with a line break or a tab would write lines of its own into the list
                    if (!stopped && rel.equals(index)) return FileVisitResult.SKIP_SUBTREE;   // written to while it runs: left as the last stopped copy had it
                    now.put(rel, new Seen(-1, 0));
                    Files.createDirectories(Layer.asItLies(files.resolve(rel)));   // the act's own name, from its listing, in the copy it writes
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                    if (!a.isRegularFile()) return FileVisitResult.CONTINUE;   // a link is not followed, and not copied
                    String rel = rel(from, f);
                    if (names.never(rel) || !listable(rel) || rel.startsWith(RECORD + ".t")) return FileVisitResult.CONTINUE;   // nor a record being written
                    Seen s = new Seen(a.size(), a.lastModifiedTime().toMillis());
                    Seen before = had.get(rel);
                    Path into = Layer.asItLies(files.resolve(rel));   // the act's own name, from its listing, in the copy it writes
                    if (before == null || !before.equals(s) || !Files.exists(into)) {
                        try { putFrom(from, rel, into, s.time()); if (!rel.equals(RECORD)) changed[0]++; }
                        catch (NoSuchFileException gone) { return FileVisitResult.CONTINUE; }   // removed while the pass ran: not in the copy
                        catch (LinkOnTheWay link) { return FileVisitResult.CONTINUE; }   // a folder on its way was swapped for a link: not read through, not copied
                        catch (IOException e) { unread.add(rel); return FileVisitResult.CONTINUE; }   // could not be read: the copy keeps what it had of it
                    }
                    now.put(rel, s);
                    if (!rel.equals(RECORD)) bytes[0] += s.size();
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path f, IOException e) {
                    if (!(e instanceof NoSuchFileException)) unread.add(rel(from, f));   // gone while the pass ran is nothing; not read is something
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        if (!unread.isEmpty()) {
            // what could be read is written; nothing is removed from the copy, the list keeps what the copy holds, and the copy is not called whole
            for (Map.Entry<String, Seen> e : had.entrySet()) now.putIfAbsent(e.getKey(), e.getValue());
            writeManifest(to, now);
            throw new IOException(Pages.t("Part of the library {0} could not be read ({1} files or folders, the first {2}): what could be read is in its copy, nothing was removed from the copy, and the copy is not marked whole.",
                    lib.title(), unread.size(), unread.get(0)));
        }
        int removed = 0;
        List<String> goneDirs = new ArrayList<>();
        for (Map.Entry<String, Seen> e : had.entrySet()) {
            String rel = e.getKey();
            if (now.containsKey(rel)) continue;
            if (!stopped && (rel.equals(index) || rel.startsWith(index + "/"))) {   // the index of the last stopped copy is kept
                now.put(rel, e.getValue()); if (e.getValue().size() >= 0) bytes[0] += e.getValue().size(); continue; }   // the index of the last stopped copy is kept
            if (e.getValue().size() < 0) { goneDirs.add(rel); continue; }
            Files.deleteIfExists(Layer.asItLies(files.resolve(rel)));   // a name of the act's own list, gone from the library
            removed++;
        }
        goneDirs.sort(Comparator.reverseOrder());
        for (String rel : goneDirs) { try { Files.deleteIfExists(Layer.asItLies(files.resolve(rel))); } catch (DirectoryNotEmptyException kept) { /* something of it is still in the copy */ } }   // a folder of the act's own list
        writeManifest(to, now);
        int count = 0; for (Map.Entry<String, Seen> e : now.entrySet()) if (e.getValue().size() >= 0 && !e.getKey().equals(RECORD)) count++;   // the record is in the copy and its list, and is not one of the library's files
        long ended = System.currentTimeMillis();
        Copy c = new Copy(lib.id(), began, ended, epoch, stopped, count, bytes[0], changed[0], removed, false);
        ObjectNode m = Statement.M.createObjectNode();
        m.put("library_id", lib.id()); m.put("title", lib.title()); m.put("began", began); m.put("ended", ended); m.put("epoch", epoch); m.put("stopped", stopped);
        m.put("files", count); m.put("bytes", bytes[0]); m.put("changed", changed[0]); m.put("removed", removed);
        writeWhole(to.resolve("whole.json"), Statement.M.writerWithDefaultPrettyPrinter().writeValueAsString(m));
        Files.deleteIfExists(updating);
        store.copied(lib.id(), ended, epoch);
        return c;
    }

    /** The copy as its mark says, and whether a pass was under way when it was last written to; null when there is none. */
    public static Copy lastCopy(String libraryId) throws IOException {
        Path to = copy(libraryId);
        if (to == null || !Files.isRegularFile(to.resolve("whole.json"))) return null;
        JsonNode m = Statement.M.readTree(Files.readString(to.resolve("whole.json"), StandardCharsets.UTF_8));
        boolean interrupted = Files.exists(to.resolve("updating"));
        long began = m.path("began").asLong(), ended = m.path("ended").asLong();
        if (interrupted) { try { began = Instant.parse(Files.readString(to.resolve("updating"), StandardCharsets.UTF_8).strip()).toEpochMilli(); } catch (RuntimeException e) { /* the mark's own */ } }
        return new Copy(m.path("library_id").asText(""), began, interrupted ? 0 : ended, m.path("epoch").asLong(), m.path("stopped").asBoolean(), m.path("files").asInt(), m.path("bytes").asLong(),
                m.path("changed").asInt(), m.path("removed").asInt(), interrupted);
    }

    /**
     * The library brought back from its copy into its folder: what is in the folder now is set aside first. The library finds a note
     * in itself that says which copy it is, and shows it. A sentence for whoever asked.
     */
    public String bring(AccountStore.Library lib) throws IOException { return bringTo(lib, folder(lib)); }

    /**
     * The same into another folder ({@code to}: on a machine that takes the library over from one that is gone): the registry is
     * pointed at it. What is at {@code to} is set aside first.
     */
    public String bringTo(AccountStore.Library lib, Path to) throws IOException {
        if (copy(lib.id()) == null) return bringToHeld(lib, to);
        try (Closeable held = holdCopy(lib.id())) { return bringToHeld(lib, to); }   // no pass writes the copy while it is read back (ROB 7)
    }

    private String bringToHeld(AccountStore.Library lib, Path to) throws IOException {
        Copy c = lastCopy(lib.id());
        if (c == null) throw new IOException("The library " + lib.title() + " has no copy" + (copies() == null ? ": no folder for copies is set (accounts_copies)." : " in " + copies() + "."));
        Path files = copy(lib.id()).resolve("files"), target = to.toAbsolutePath().normalize();
        // the copy is written beside the folder first and checked; only then is the folder set aside and the copy put in its place, so a
        // restore that fails part-way leaves the library's folder as it was
        Path arriving = target.resolveSibling(target.getFileName() + ".arriving");
        remove(arriving);
        try {
            Map<String, Seen> held = manifest(copy(lib.id()));
            long[] put = {0, 0};
            for (Map.Entry<String, Seen> e : held.entrySet()) {
                Path into = Layer.asItLies(arriving.resolve(e.getKey())), source = Layer.asItLies(files.resolve(e.getKey()));   // the names of the copy's own list
                if (e.getValue().size() < 0) { Files.createDirectories(into); continue; }
                if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) continue;
                put[1] += Files.size(source);
                put(source, into, e.getValue().time());
                put[0]++;
            }
            long[] there = {0, 0};
            for (String top : KEPT) { long[] n = count(arriving.resolve(top)); there[0] += n[0]; there[1] += n[1]; }
            if (there[0] != put[0] || there[1] != put[1])
                throw new IOException(Pages.t("The library {0} was not brought back: what was written from its copy ({1} files) is not what the copy holds ({2} files). Its folder is as it was.", lib.title(), there[0], put[0]));
            for (Path p : new Path[]{library(arriving), home(arriving), tmp(arriving), user(arriving)}) Files.createDirectories(p);
            ObjectNode note = Statement.M.createObjectNode();
            note.put("copy_began", c.began()); note.put("copy_ended", c.ended()); note.put("interrupted", c.interrupted()); note.put("with_index", c.stopped()); note.put("brought_at", System.currentTimeMillis());
            String noted = Statement.M.writerWithDefaultPrettyPrinter().writeValueAsString(note);
            if (encrypted(arriving)) Files.writeString(home(arriving).resolve(BROUGHT_BACK), noted, StandardCharsets.UTF_8);   // an encrypted library's note: in its clear home
            else {
                Path catalog = Layer.exit(library(arriving).resolve("catalog"));   // exit: a note written into a plain library, by its clear name
                Files.createDirectories(catalog);
                Files.writeString(catalog.resolve(BROUGHT_BACK), noted, StandardCharsets.UTF_8);
            }
            boolean elsewhere = !target.equals(folder(lib).toAbsolutePath().normalize());
            if (elsewhere) movedFrom(arriving, folder(lib));
            Path setAside = Files.exists(target, LinkOption.NOFOLLOW_LINKS) ? aside(lib, target, "replaced-by-its-copy") : null;
            try { move(arriving, target); }
            catch (IOException e) {   // the folder put back where it was, and not written down to be removed
                if (setAside != null) { move(setAside, target); store.asideGone(setAside.toString()); }
                throw e;
            }
            if (elsewhere) store.libraryFolder(lib.id(), target.toString());
            keepCopy(lib);
            return "The library " + lib.title() + " is brought back from its copy of " + c.when() + (c.interrupted() ? " (a copy that was being brought up to date when it was last written to)" : "") + "."
                    + (setAside == null ? "" : " What was in its folder is set aside at " + setAside + ".");
        } catch (IOException | RuntimeException e) {
            try { remove(arriving); } catch (IOException kept) { e.addSuppressed(kept); }
            throw e;
        }
    }

    /** A library in service again keeps its copy: it is no longer written down to be removed with what was set aside. */
    void keepCopy(AccountStore.Library lib) throws IOException {
        Path c = copy(lib.id());
        if (c != null) store.asideGone(c.toString());
    }

    /** How long a library brought back from its copy says so on its page. */
    static final long SAYS_BROUGHT_BACK_MS = 7L * 24 * 3_600_000;

    /**
     * What a library read from its own folder says of the copy it was brought back from, for a week after: the copy's time, whether
     * that copy was being brought up to date when it was last written to, and when it was brought back. Null otherwise. The library
     * reads this; the service writes it.
     */
    public static JsonNode broughtBack(LibraryStore store) {
        try {
            Path f = note(store, BROUGHT_BACK);
            if (f == null) return null;
            JsonNode n = Statement.M.readTree(Files.readString(f, StandardCharsets.UTF_8));
            return System.currentTimeMillis() - n.path("brought_at").asLong(0) > SAYS_BROUGHT_BACK_MS ? null : n;
        } catch (IOException | RuntimeException e) { return null; }
    }

    // ---- set aside, and removed when the grace is over ----

    /** A folder of a library's set aside under its root ({@code <root>/aside/<when>-<name>-<why>}), and written down to be removed when the grace is over. Where it went. */
    public Path aside(AccountStore.Library lib, Path what, String why) throws IOException {
        Path root = rootOf(lib), place = root.resolve("aside").resolve(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.now().atZone(ZoneId.systemDefault())) + "-" + lib.name() + "-" + why);
        for (int n = 2; Files.exists(place); n++) place = place.resolveSibling(place.getFileName() + "-" + n);
        Files.createDirectories(place.getParent());
        move(what, place);
        store.aside(place.toString(), lib.id(), why, System.currentTimeMillis() + GRACE_MS, node);
        return place;
    }

    /** A library's copy set aside where it is: written down to be removed with the rest when the grace is over. */
    void copyAside(AccountStore.Library lib, String why) throws IOException {
        Path c = copy(lib.id());
        if (c != null && Files.exists(c)) store.aside(c.toString(), lib.id(), why, System.currentTimeMillis() + GRACE_MS, node);
    }

    /** What was set aside on this machine's disk and whose grace is over, removed: another machine's is its own node's to remove (ROB 4). How many. */
    public int sweep() throws IOException {
        int n = 0;
        for (AccountStore.Aside a : store.asidesDue(System.currentTimeMillis(), node)) {
            AccountStore.Library lib = idOk(a.library()) ? store.library(a.library()) : null;
            if (lib != null && lib.active() && copies() != null && a.path().equals(copy(lib.id()).toString())) { store.asideGone(a.path()); continue; }   // the copy of a library in service again is its own
            // a library's own final removal (the aside of its folder or its copy whose reason is "removed", the library removed): its key
            // first, so what is left of its folder (here, in a copy, on a crash) is unreadable before it goes. An older aside of the same
            // library (a move's old folder, a folder replaced by its copy) that comes due while the library is in its grace leaves the key:
            // until then the library can be taken back. Removed as it lies, which needs no key
            if (a.why().equals("removed") && (lib == null || lib.state().equals("removed"))) LibraryKeys.destroy(store, a.library());
            remove(Path.of(a.path()));
            store.asideGone(a.path());
            n++;
        }
        long dayAgo = System.currentTimeMillis() - 86_400_000L;
        for (AccountStore.WrappedKey w : store.libraryKeys()) {
            AccountStore.Library lib = store.library(w.library());
            // a key whose library was never written down (a making that stopped between its key and its row) goes after a day
            if (lib == null) { if (w.madeAt() < dayAgo) LibraryKeys.destroy(store, w.library()); continue; }
            // a release that stopped after the person's key file and the record and before the row's deletion: the row goes once the library
            // has been out for a day, its folder has left the service, and the key file here holds that same key (never in neither)
            if (lib.state().equals("released") && store.libraryRemovedAt(lib.id()) < dayAgo && releasedWithItsKey(lib, w)) LibraryKeys.destroy(store, lib.id());
        }
        // a key's deletion that another reader of the store kept from cutting the store's log: cut now, or said once more
        List<String> owed = store.cutOwed();
        if (!owed.isEmpty()) SAY.warn("The account store's log still holds the deleted keys of {} removed librar{}: another program has been reading the store since. It is cleared at the next sweep once that program lets go of it.", owed.size(), owed.size() == 1 ? "y" : "ies");
        return n;
    }

    /** Whether a library let go has left the service's folder and the person's key file on this machine holds its key (the one the store keeps). */
    private static boolean releasedWithItsKey(AccountStore.Library lib, AccountStore.WrappedKey w) throws IOException {
        if (Files.exists(Layer.asItLies(library(lib)), LinkOption.NOFOLLOW_LINKS)) return false;
        Path folder = LibraryKeys.personFolder();
        Path f = folder == null ? null : KeyFile.of(folder, lib.id());
        if (f == null || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return false;
        try { return new LibraryKey(KeyFile.readIn(folder, lib.id())).idHex().equals(MasterKey.keyIdOf(w.wrapped())); }
        catch (KeyProblem unreadable) { return false; }
    }

    /** A folder and everything under it removed, following no link. */
    static void remove(Path dir) throws IOException {
        dir = Layer.asItLies(dir);   // removed as it lies: nothing in it is read
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) { Files.deleteIfExists(dir); return; }
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (UncheckedIOException e) { if (!(e.getCause() instanceof NoSuchFileException)) throw e.getCause(); }   // gone meanwhile: another removal of it ran too
        catch (NoSuchFileException gone) { /* the same */ }
    }

    /** What a folder holds removed, as it lies, the folder kept (an encrypted library's temporary folder at its start: clear leftovers). */
    static void empty(Path dir) throws IOException {
        Path d = Layer.asItLies(dir);   // emptied as it lies: nothing in it is read
        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> in = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(d)) { for (Path x : s) in.add(x); }
        for (Path x : in) remove(x);
    }

    // ---- out of service, while a folder is moved, brought back, removed or released ----

    /** How long a command waits for the service to stop a library it took out of service; a test shortens it. */
    static volatile long STOP_WAIT_MS = 60_000;

    /**
     * Takes a library out of service and waits until nothing runs it: the registry says {@code state}, so the node holding it stops
     * it at its next round and gives its lease back; and no process of this machine holds the library's own lease. When that does
     * not come within a minute, the library is put back in service and the sentence says so.
     */
    /**
     * Whether a library's folder (its library and its home's parts) is in the middle of being encrypted or opened again (a conversion's mark
     * at any of its roots): no copy, move, archive or backup is made of it then, so none carries the mark (stage 4b).
     */
    static boolean converting(Path folder) {
        if (ServiceEncryption.marked(library(folder))) return true;
        Path home = home(folder);
        for (String part : PersonEncryption.PARTS) if (ServiceEncryption.marked(home.resolve(part))) return true;
        for (String part : PersonEncryption.VIDEO_PARTS) if (ServiceEncryption.marked(home.resolve("video").resolve(part))) return true;
        return false;
    }

    /** The sentence of a copy road that meets a folder in the middle of a conversion. */
    static String convertingSaid(AccountStore.Library lib) { return Pages.t("The library {0} is in the middle of being encrypted or opened, so no copy of it was made and nothing was moved; that waits until it has finished.", lib.title()); }

    public void outOfService(AccountStore.Library lib, String state) throws IOException {
        AccountStore.Library now = store.library(lib.id());
        if (now != null && now.state().equals("converting")) throw new IOException(ServiceEncryption.waitsSaid(store, now));   // being encrypted or opened again: that finishes first (stage 4b)
        if (!store.libraryStateUnlessConverting(lib.id(), state)) {   // a conversion began in between: it finishes first
            AccountStore.Library again = store.library(lib.id());
            throw new IOException(again == null ? Pages.t("Nothing was changed.") : ServiceEncryption.waitsSaid(store, again));
        }
        long until = System.currentTimeMillis() + STOP_WAIT_MS;
        while (true) {
            // the store's lease is the service's own word on who serves it; the lease file in the library's folder is the library's to write,
            // any host and any time in it, so it decides nothing here (round F: a file naming another host blocked every removal)
            AccountStore.Placement p = store.placement(lib.id());
            if (p == null || p.leaseUntil() <= store.clock()) return;
            if (System.currentTimeMillis() > until) {
                store.libraryState(lib.id(), "active");
                throw new IOException("The library " + lib.title() + " did not stop within " + STOP_WAIT_MS / 1000 + " seconds of being taken out of service, so nothing was changed and it is served as before.");
            }
            try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); store.libraryState(lib.id(), "active"); throw new IOException("interrupted"); }
        }
    }

    // ---- moving a folder, here or to another root ----

    /** The library's folder copied to a new root of this machine, the registry pointed at it, the old folder set aside. The library must be out of service. The new folder. */
    public Path moveTo(AccountStore.Library lib, Path root) throws IOException {
        Path from = folder(lib), to = newFolder(root.toAbsolutePath().normalize(), lib.name());
        if (converting(from)) throw new IOException(convertingSaid(lib));
        if (Files.exists(to)) throw new IOException("There is a folder at " + to + " already; nothing was moved.");
        if (to.startsWith(from) || from.startsWith(to)) throw new IOException("The new place is inside the old one, or the other way round; nothing was moved.");
        Files.createDirectories(to.getParent());
        Path partial = to.resolveSibling(to.getFileName() + ".arriving");
        remove(partial);
        Names names = Names.of(from);   // the lease by its name on disk: an encrypted library's through its key
        long[] copied = copyTree(from, partial, rel -> !names.never(rel) && (rel.equals(LIBRARY) || rel.startsWith(LIBRARY + "/") || rel.equals(HOME) || rel.startsWith(HOME + "/") || rel.equals(LOG)));
        long[] there = count(library(partial)), here = count(library(from)), lease = leases(library(from), names);
        if (there[0] != here[0] - lease[0] || there[1] != here[1] - lease[1]) {
            remove(partial);
            throw new IOException("The copy at the new place does not hold what the old folder holds (" + there[0] + " files against " + here[0] + "); nothing was moved.");
        }
        Files.createDirectories(tmp(partial)); Files.createDirectories(user(partial));
        move(partial, to);
        movedFrom(to, from);
        store.libraryFolder(lib.id(), to.toString());
        aside(lib, from, "moved");
        return to;
    }

    /** Files and bytes under a folder, following no link. */
    static long[] count(Path dir) throws IOException {
        long[] n = {0, 0};
        if (!Files.isDirectory(dir)) return n;
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) { if (a.isRegularFile()) { n[0]++; n[1] += a.size(); } return FileVisitResult.CONTINUE; }
        });
        return n;
    }

    /** The files and bytes of the library's lease (its two files, by their names on disk), which a copy leaves out. */
    private static long[] leases(Path library, Names names) throws IOException {
        long[] n = {0, 0};
        for (Path p : names.leases(library)) if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) { n[0]++; n[1] += Files.size(p); }
        return n;
    }

    /** A whole tree copied, the times kept, links not followed; {@code keep} decides by the path inside it. Files and bytes copied. */
    static long[] copyTree(Path from, Path to, Predicate<String> keep) throws IOException {
        long[] n = {0, 0};
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) throws IOException {
                String rel = rel(from, dir);
                if (!rel.isEmpty() && !keep.test(rel)) return FileVisitResult.SKIP_SUBTREE;
                Files.createDirectories(rel.isEmpty() ? to : Layer.asItLies(to.resolve(rel)));   // the act's own name, from its listing
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                String rel = rel(from, f);
                if (!a.isRegularFile() || !keep.test(rel)) return FileVisitResult.CONTINUE;
                put(f, Layer.asItLies(to.resolve(rel)), a.lastModifiedTime().toMillis());   // the act's own name, from its listing
                n[0]++; n[1] += a.size();
                return FileVisitResult.CONTINUE;
            }
        });
        return n;
    }

    /** A folder moved: renamed where it can be, else copied whole and the original removed. */
    static void move(Path from, Path to) throws IOException {
        try { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE); return; }
        catch (AtomicMoveNotSupportedException other) { /* another file system: copied below */ }
        copyTree(from, to, rel -> true);
        remove(from);
    }

    // ---- taking in a library of a person's own machine, and letting one go ----

    /**
     * A library taken in: as it is written down now, whether its folder was moved (renamed) or copied, its own readers and keys (not
     * carried), the settings of its own that came with it, and, for an encrypted library whose key came in a key file, what is said of
     * that file ("" otherwise).
     */
    public record Taken(AccountStore.Library library, Path from, boolean renamed, List<String> readers, List<String> keys, List<String> settings, String keySaid) { }

    /**
     * An ordinary library's folder taken in as a library of the service, for {@code keeper}: its own lease is taken first, to prove
     * that nothing serves it; then it is moved under the root (renamed where it can be, else copied and the original left where it
     * is), with its id and its jobs. Its own settings that a hosted keeper may set come with it from this process's settings; nothing
     * else of them. Its own readers and the keys of their programs stay in its files and are not used under the service: they are
     * listed, so its keeper lets the people in again. A library the service once had and took out (removed, released) comes back to
     * the account that kept it.
     */
    public Taken take(Path folder, AccountStore.Account keeper, Path root) throws IOException { return take(folder, keeper, root, null); }

    /** The same, with the library's own settings given ({@code own}: from its archive, stage 4) in place of this process's. */
    public Taken take(Path folder, AccountStore.Account keeper, Path root, Map<String, String> own) throws IOException { return take(folder, keeper, root, own, null); }

    /**
     * The same for a library that may be encrypted (stage 3): its key from {@code keyFile} (a person's key file, {@code keys/<id>.key}),
     * else found as any encrypted root's is (this service's store, this machine's key folder). Its key is wrapped under the service's
     * master key into the store, and its folder's record says the service holds it; the key file is left where it is, and what is said of
     * it comes back with the library ({@code accounts take <folder> --key-file <file>}).
     */
    public Taken take(Path folder, AccountStore.Account keeper, Path root, Map<String, String> own, Path keyFile) throws IOException {
        Path given = Layer.asItLies(folder.toAbsolutePath().normalize());   // moved or copied as it lies; what is read of it goes through its LibraryStore
        // a link would be moved in place of the library, which would stay where it is and be served from there, with no copy of it made
        if (Files.isSymbolicLink(given)) throw new IOException(Pages.t("{0} is a link to {1}; nothing was taken in. Take in the library's own folder: {1}", given, given.toRealPath()));
        Path from = Files.exists(given) ? given.toRealPath() : given;
        // an encrypted library: its key, from the key file given or found as any encrypted root's is, before anything of it is read
        RootRecord record = Keys.recordOf(from);
        LibraryKey key = null;
        byte[] keyBytes = null;
        String keySaid = "";
        if (record != null) {
            if (keyFile != null) {
                keyBytes = KeyFile.read(keyFile.toAbsolutePath().normalize(), record.id());
                key = new LibraryKey(keyBytes.clone());
                if (!record.opensWith(key, Layer.LIBRARY)) { Arrays.fill(keyBytes, (byte) 0); throw new KeyProblem("The key at " + keyFile + " does not open the library at " + from + ": it is another library's key, or one of the two was changed. Nothing was taken in."); }
                Keys.hold(key);
                keySaid = "Its key came from " + keyFile.toAbsolutePath().normalize() + ", and the service keeps it from now on, wrapped under its master key. That file and the library's folder, or any copy of it, are all it takes to read the library: keep the file where only you can read it, or destroy it once the library is in the service's keeping.";
            } else if (record.holder() == RootRecord.PERSON) {
                Path f = KeyFile.of(LibraryKeys.personFolder(), record.id());
                if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) throw new KeyProblem("The library at " + from + " is encrypted with a key of its own, and its key file is not given: give the file " + record.id() + ".key from the key folder of the computer it was made on (researchzosho accounts take " + from + " --for \"<name>\" --key-file <file>). Nothing was taken in.");
                keyBytes = KeyFile.readIn(LibraryKeys.personFolder(), record.id());
                key = new LibraryKey(keyBytes.clone());
                if (!record.opensWith(key, Layer.LIBRARY)) { Arrays.fill(keyBytes, (byte) 0); throw new KeyProblem("The key at " + f + " does not open the library at " + from + ": it is another library's key, or one of the two was changed. Nothing was taken in."); }
                Keys.hold(key);
                keySaid = LibraryKeys.keyFileSentence(f) + " The service keeps the key from now on, wrapped under its master key.";
            } else key = Keys.keyOf(from, Layer.LIBRARY);   // the service's own (a library taken back within its grace)
        }
        try {
            return taken(given, from, keeper, root, own, record, key, keyBytes, keySaid);
        } finally { if (keyBytes != null) Arrays.fill(keyBytes, (byte) 0); }
    }

    private Taken taken(Path given, Path from, AccountStore.Account keeper, Path root, Map<String, String> own, RootRecord record, LibraryKey libraryKey, byte[] keyBytes, String keySaid) throws IOException {
        if (ServiceEncryption.marked(from)) throw new IOException(Pages.t("The library at {0} is in the middle of being encrypted or opened, so it was not taken in; that must finish first.", from));   // a take never carries a conversion's mark
        Names names = Names.ofLibrary(from);   // its catalog and its lease by their names on disk: an encrypted library's through its key
        // a folder is opened as a library only once it is one: an ordinary library on this machine, found by its catalog
        if (!Files.isRegularFile(names.at(from, "catalog/library.md"), LinkOption.NOFOLLOW_LINKS)) throw new IOException("There is no library at " + from + ": a library's folder has catalog/library.md.");
        LibraryStore source = new LibraryStore(from);
        LibraryStore.Identity id = source.identity();
        if (!idOk(id.id())) throw new IOException(notAnId(id.id()));
        // a library with no name of its own is called by its folder's name, and its folder is called "library" under the service: it keeps the name it had
        if (Files.readAllLines(source.libraryFile(), StandardCharsets.UTF_8).stream().noneMatch(l -> l.startsWith("name: ") && !l.substring(6).isBlank())) source.setName(id.name());
        AccountStore.Library known = store.library(id.id());
        if (known != null && known.active()) throw new IOException("The service has this library already, as " + known.name() + " (\"" + known.title() + "\").");
        AccountStore.WrappedKey kept = store.libraryKey(id.id());
        if (record != null && kept != null && !record.keyIdHex().equals(MasterKey.keyIdOf(kept.wrapped())))
            throw new KeyProblem("The service keeps another key for the library " + id.id() + " than the one its folder at " + from + " is encrypted with, so nothing was taken in.");
        if (record == null && kept != null) throw new KeyProblem("The service keeps a key for the library " + id.id() + ", and its folder at " + from + " is not encrypted, so nothing was taken in.");
        if (record != null && kept == null && keyBytes == null) throw new KeyProblem("The library at " + from + " is encrypted, and the service keeps no key for it and was given none; nothing was taken in. Give its key file.");
        if (known != null && keeper != null && !known.owner().equals(keeper.id())) throw new IOException("This library was " + known.title() + " of the service, kept by another account; it comes back to that account. Leave out --for.");
        if (known == null && keeper == null) throw new IOException("Say whose library it is: --for \"<name>\".");
        String name = known != null ? known.name() : AccountService.freeName(store, keeper);
        Path to = newFolder(root.toAbsolutePath().normalize(), name);
        if (Files.exists(to)) throw new IOException("There is a folder at " + to + " already; nothing was taken in.");
        // what is listed: read before anything moves
        List<String> readers = new ArrayList<>(), keys = new ArrayList<>();
        Patrons.Policy policy = Patrons.load(source);
        for (Accounts.Account a : Accounts.list(source)) {
            if (a.did().equals(Accounts.OWNER)) continue;
            String level = ""; for (Patrons.Entry e : policy.listed()) if (e.did().equals(a.did())) level = e.level().name();
            readers.add(a.name() + (level.isEmpty() ? "" : ", " + (level.equals("write") ? "reads and writes" : level.equals("read") ? "reads" : level)));
        }
        for (Patrons.Entry e : policy.listed()) if (Accounts.list(source).stream().noneMatch(a -> a.did().equals(e.did())) && !e.did().equals(Accounts.OWNER)) readers.add(e.name() + ", " + (e.level() == Patrons.Level.write ? "reads and writes" : "reads") + " (with a reader's link)");
        for (ApiKeys.Key k : ApiKeys.list(source, null)) keys.add(k.label().isBlank() ? k.prefix() + "…" : k.label() + " (" + k.prefix() + "…)");
        // an encrypted library's key settled before anything moves: the master key read, and the key wrapped under it into the store. A master
        // key that is not here stops the take with the library where it was; whatever stops it after takes that row away again
        boolean wroteKey = false;
        if (record != null && kept == null) {
            // a service that keeps no encrypted library (accounts_encryption off) takes none in: it would need a master key it does not keep
            if (Encryption.value().equals(Encryption.OFF) && !Keys.switchEncryptsNew())
                throw new KeyProblem("The library at " + from + " is encrypted, and this service takes no encrypted library in while accounts_encryption is off. Nothing was taken in.");
            try { wroteKey = LibraryKeys.keep(store, id.id(), id.name(), "taken in", keyBytes); }
            catch (KeyProblem p) { throw new KeyProblem(p.getMessage() + " Nothing was taken in: the library is where it was, at " + from + "."); }
        }
        boolean renamed;
        long[] there = null, here = null;
        try {
            Files.createDirectories(to);
            try (Lease held = Lease.acquire(source)) {   // nothing serves it while it is taken in
                renamed = Files.getFileStore(from).equals(Files.getFileStore(to));
                if (!renamed) {
                    copyTree(from, library(to), rel -> !names.never(rel));
                    there = count(library(to)); here = count(from);
                    long[] lease = leases(from, names);
                    here[0] -= lease[0]; here[1] -= lease[1];
                }
            } catch (IOException e) { remove(to); throw new IOException("The library at " + from + " is being served, or could not be read: " + e.getMessage()); }
            if (there != null && (there[0] != here[0] || there[1] != here[1])) {   // copied, not moved: the copy must hold what the library holds
                remove(to);
                throw new IOException(Pages.t("The library at {0} was not taken in: what was copied under the service ({1} files) is not what the library holds ({2} files). It is where it was.", from, there[0], here[0]));
            }
            if (renamed) {
                try { Files.move(from, library(to), StandardCopyOption.ATOMIC_MOVE); }
                catch (IOException e) { remove(to); throw new IOException("The library at " + from + " could not be moved: " + e.getMessage()); }
            }
        } catch (IOException | RuntimeException e) {
            if (wroteKey) { try { store.deleteLibraryKey(id.id()); } catch (IOException also) { e.addSuppressed(also); } }   // its key stays the person's, where it was
            throw e;
        }
        for (Path p : new Path[]{home(to), tmp(to), user(to)}) Files.createDirectories(p);
        List<String> carried = new ArrayList<>();
        StringBuilder config = new StringBuilder("# The library's own settings, taken in with it.\n");
        for (String key : new TreeSet<>(Hosted.OWN_SETTINGS)) {
            if (key.equals(ResearchSettings.PAUSE) || key.equals("RESEARCHZOSHO_EXPLORER_TONIGHT")) continue;   // a state of the moment (paused; tonight's choice), not how the library is kept
            String v = own != null ? own.get(key) : Config.get(key);
            if (v == null || v.isBlank()) continue;
            config.append(key).append(" = ").append(v.strip()).append('\n');
            Settings.Setting s = Settings.named(key);
            carried.add((s == null ? key.substring("RESEARCHZOSHO_".length()).toLowerCase(Locale.ROOT) : s.shortName()) + " = " + v.strip());
        }
        if (!carried.isEmpty()) Files.writeString(home(to).resolve("config"), config.toString(), StandardCharsets.UTF_8);
        // its folder's record says the service holds the key it keeps since before the move (a crash between leaves the same key under both,
        // which the library's start puts right: LibraryKeys.ready)
        if (record != null && (record.holder() != RootRecord.SERVICE || !record.id().equals(id.id()))) Keys.rehold(library(to), libraryKey, RootRecord.SERVICE, id.id(), Layer.LIBRARY);
        if (known != null) { store.libraryFolder(known.id(), to.toString()); store.libraryState(known.id(), "active"); keepCopy(known); }
        else store.addLibrary(id.id(), name, id.name(), keeper.id(), to.toString());
        // taken back from where it was set aside: what is left of that folder (its home, tmp, its log) goes with it, and its record. The record
        // names the folder as it was written down, which may be reached through a link (macOS's /var is /private/var, a root on a linked disk):
        // looked up as the library's real place and as it was given (round G: on macOS the folder was left, its record with it)
        Path set = null;
        for (Path p : new Path[]{from.getParent(), given.getParent()}) if (set == null && p != null && store.asideAt(p.toString()) != null) set = p;
        if (renamed && set != null) { remove(set); store.asideGone(set.toString()); }
        return new Taken(store.library(id.id()), from, renamed, readers, keys, carried, keySaid);
    }

    /**
     * A library let go: out of the service, its library folder moved to {@code to} as an ordinary library, where it is served as any
     * library of a person's own is; its own readers and keys, which were never removed from its files, work there again. The rest of
     * its folder here (its settings under the service, its log) and its copy are set aside. The library must be out of service.
     */
    public Path release(AccountStore.Library lib, Path to) throws IOException { return released(lib, to).at(); }

    /** Whether a library's own folder is still at its place under the service (a release that stopped before it moved leaves it there). */
    static boolean stillThere(AccountStore.Library lib) { return Files.isDirectory(Layer.asItLies(library(lib)), LinkOption.NOFOLLOW_LINKS); }

    /** A library let go: where it is now, and, for an encrypted one, what is said of its key file ("" for a plain one). */
    public record Released(Path at, String keySaid) { }

    /**
     * {@link #release}, saying where the library is and what of its key. An encrypted library leaves the service with its key: written as a
     * key file into this machine's key folder (never over one that is there), its folder's record then saying a person holds it, and
     * the store's row deleted last, so the service keeps nothing of it. The library stays encrypted.
     */
    public Released released(AccountStore.Library lib, Path to) throws IOException {
        Path dest = Layer.asItLies(to.toAbsolutePath().normalize());   // an ordinary library from now on: its folder as it lies
        if (Files.exists(dest) && !(Files.isDirectory(dest) && isEmpty(dest))) throw new IOException("There is something at " + dest + " already; nothing was let go.");
        Names names = Names.of(folder(lib));   // its lease by its name on disk, and whether it is encrypted, while the service holds its key
        byte[] keyBytes = names.sealed() ? LibraryKeys.unwrapped(store, lib.id()) : null;   // a master key that is not the right one stops it here, before anything moves
        Path keyFile = keyBytes == null ? null : KeyFile.of(LibraryKeys.personFolder(), lib.id());
        boolean keyThere = false;
        if (keyFile != null && Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS)) {   // this library's key file here already: the same key is used as it is, another key's stops it
            byte[] there = KeyFile.readIn(LibraryKeys.personFolder(), lib.id());
            boolean same = Arrays.equals(there, keyBytes);
            Arrays.fill(there, (byte) 0);
            if (!same) { Arrays.fill(keyBytes, (byte) 0); throw new KeyProblem("There is another key's file at " + keyFile + " for this library; nothing was let go. Move that file away first."); }
            keyThere = true;
        }
        try {
            // its key settled before anything moves: the key file written, then its record saying a person holds it. Whatever stops the
            // release after takes both back and leaves the library where it was; a crash leaves the key in the file and the store, never in
            // neither, and the sweep deletes the row a day after the folder has gone with its key file here (sweep)
            if (keyBytes != null) {
                if (!keyThere) KeyFile.write(LibraryKeys.personFolder(), lib.id(), keyBytes);
                try { Keys.rehold(library(lib), new LibraryKey(keyBytes.clone()), RootRecord.PERSON, lib.id(), Layer.LIBRARY); }
                catch (IOException | RuntimeException e) { unsettled(lib, keyBytes, keyThere ? null : keyFile, false, e); throw e; }
            }
            try {
                if (Files.isDirectory(dest)) Files.delete(dest);
                Files.createDirectories(dest.getParent());
                move(library(lib), dest);
            } catch (IOException | RuntimeException e) {
                if (keyBytes != null) unsettled(lib, keyBytes, keyThere ? null : keyFile, true, e);
                throw new IOException("The library \"" + lib.title() + "\" was not let go: " + e.getMessage() + " It is where it was.", e);
            }
            for (Path lease : names.leases(dest)) Files.deleteIfExists(lease);
            String said = "";
            if (keyBytes != null) {
                AccountStore.KeyDeleted d = LibraryKeys.destroy(store, lib.id());   // the key file and the record first: a crash before this leaves the key in both, never in neither
                said = LibraryKeys.keyFileSentence(keyFile);
                String owed = LibraryKeys.owedSentence(d).replace("Its key is deleted from the account store.", "The service's copy of its key is deleted from the account store.");
                if (!owed.isEmpty()) said += " " + owed;
            }
            aside(lib, folder(lib), "released");
            copyAside(lib, "released");
            return new Released(dest, said);
        } finally { if (keyBytes != null) Arrays.fill(keyBytes, (byte) 0); }
    }

    /**
     * A release stopped before its library moved: its record says the service holds its key again ({@code reheld}: it was changed), and the
     * key file it wrote ({@code wrote}, null when it found one) is removed. What cannot be put back is added to {@code e}.
     */
    private void unsettled(AccountStore.Library lib, byte[] keyBytes, Path wrote, boolean reheld, Exception e) {
        if (reheld) { try { Keys.rehold(library(lib), new LibraryKey(keyBytes.clone()), RootRecord.SERVICE, lib.id(), Layer.LIBRARY); } catch (IOException | RuntimeException also) { e.addSuppressed(also); } }
        if (wrote != null) { try { Files.deleteIfExists(wrote); } catch (IOException also) { e.addSuppressed(also); } }
    }

    private static boolean isEmpty(Path dir) throws IOException { try (Stream<Path> s = Files.list(dir)) { return s.findAny().isEmpty(); } }

    // ---- small things ----

    static String rel(Path base, Path p) { return base.relativize(p).toString().replace('\\', '/'); }

    /** One file written to a name of its own beside its place and then put there, so the place never holds half a file; its time kept. */
    static void put(Path from, Path to, long time) throws IOException {
        Files.createDirectories(to.getParent());
        Path half = Layer.asItLies(to.resolveSibling(to.getFileName() + HALF));   // the act's own half-written file beside its target
        // read as it lies, its descriptor closed as the layer closes its own: never a close inside another thread's hold of the layer's lock
        try (Layer.AsItLies in = Layer.readAsItLies(from, LinkOption.NOFOLLOW_LINKS)) { written(in, half, in.mode()); }
        Files.setLastModifiedTime(half, FileTime.fromMillis(time));
        try { Files.move(half, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(half, to, StandardCopyOption.REPLACE_EXISTING); }
    }

    /**
     * {@code in} written into {@code half}, made new (one an earlier act left there replaced) with {@code mode}, the mode of the file it is
     * a copy of, the umask taking its part, as the platform's own copy makes it: a file the program made the owner's alone (a library's
     * database passwords, its spending caps) stays so in its copy and after a move. With no mode (a disk that keeps none): made as a new file is.
     */
    static void written(InputStream in, Path half, Set<PosixFilePermission> mode) throws IOException {
        Files.deleteIfExists(half);
        FileAttribute<?>[] made = mode == null ? new FileAttribute<?>[0] : new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(mode)};
        try (SeekableByteChannel ch = Files.newByteChannel(half, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), made);
             OutputStream out = Channels.newOutputStream(ch)) { in.transferTo(out); }
    }

    /** A name the copy's list can hold: no line break, carriage return or tab, each of which is a line or a column of the list. */
    static boolean listable(String rel) { return rel.indexOf('\n') < 0 && rel.indexOf('\r') < 0 && rel.indexOf('\t') < 0; }

    /** A path read back from the list that stays inside the folder it is under: relative, with no part that is "..", "." or empty. */
    static boolean safeRel(String rel) {
        if (rel == null || rel.isEmpty() || !listable(rel) || rel.startsWith("/") || rel.indexOf('\\') >= 0 || rel.indexOf('\0') >= 0 || rel.matches("^[A-Za-z]:.*")) return false;
        for (String part : rel.split("/", -1)) if (part.isEmpty() || part.equals("..") || part.equals(".")) return false;
        return true;
    }

    /** A folder on the way to a file was a link when it was opened: the file is not read through it. */
    static final class LinkOnTheWay extends IOException {
        LinkOnTheWay(String rel) { super("a link on the way to " + rel); }
    }

    /**
     * A file of a library that may be running copied into its copy, opened from the library's folder one name at a time with no link
     * followed at any step, so a folder the library swaps for a link after the walk saw it is never read through (round F, the second
     * review: a container's link to another library's folder landed in its own copy and take-home archive).
     */
    static void putFrom(Path root, String rel, Path to, long time) throws IOException {
        if (!safeRel(rel)) throw new LinkOnTheWay(rel);
        Files.createDirectories(to.getParent());
        Path half = Layer.asItLies(to.resolveSibling(to.getFileName() + HALF));   // the act's own half-written file beside its target
        try (Layer.AsItLies in = openNoFollow(root, rel)) { written(in, half, in.mode()); }
        Files.setLastModifiedTime(half, FileTime.fromMillis(time));
        try { Files.move(half, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(half, to, StandardCopyOption.REPLACE_EXISTING); }
    }

    /** Whether the copy pass's reader goes through the system's open folders (openat) where it has them; off, it takes the other road, as a test does. */
    static volatile boolean OPEN_FOLDERS = true;

    /**
     * {@code rel} under {@code root}, read with no link followed: through the open folders where the system can (openat), else by looking
     * at each part first. Part of the act on the library's folder as it lies (the copy pass): the names come from the act's own listing,
     * and each place it looks at under the folder is the act's.
     */
    static Layer.AsItLies openNoFollow(Path root, String rel) throws IOException {
        String[] parts = rel.split("/");
        try (DirectoryStream<Path> top = Files.newDirectoryStream(root)) {
            if (OPEN_FOLDERS && top instanceof SecureDirectoryStream<Path> at) {
                List<SecureDirectoryStream<Path>> opened = new ArrayList<>();
                try {
                    SecureDirectoryStream<Path> here = at;
                    for (int i = 0; i < parts.length - 1; i++) {
                        try { here = here.newDirectoryStream(Path.of(parts[i]), LinkOption.NOFOLLOW_LINKS); }
                        catch (NoSuchFileException gone) { throw gone; }
                        catch (IOException notAFolder) { throw new LinkOnTheWay(rel); }   // a link (ELOOP) or no longer a folder
                        opened.add(here);
                    }
                    SeekableByteChannel ch;
                    Path last = Path.of(parts[parts.length - 1]);
                    try { ch = here.newByteChannel(last, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)); }
                    catch (NoSuchFileException gone) { throw gone; }
                    catch (IOException link) { if (Files.isSymbolicLink(Layer.asItLies(root.resolve(rel)))) throw new LinkOnTheWay(rel); throw link; }   // the act's own name
                    try {   // its descriptor closed as the layer closes its own: never inside another thread's hold of the layer's lock on that file
                        PosixFileAttributeView posix = here.getFileAttributeView(last, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                        BasicFileAttributes a = posix != null ? posix.readAttributes() : here.getFileAttributeView(last, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
                        return Layer.closingUnderLock(ch, Layer.lockKey(a, root.resolve(rel)), a instanceof PosixFileAttributes p ? p.permissions() : null);
                    } catch (IOException | RuntimeException e) { ch.close(); throw e; }
                } finally { for (SecureDirectoryStream<Path> d : opened) d.close(); }
            }
        }
        Path p = root;
        for (String part : parts) { p = Layer.asItLies(p.resolve(part)); if (Files.isSymbolicLink(p)) throw new LinkOnTheWay(rel); }   // the act's own names, one at a time
        return Layer.readAsItLies(p, LinkOption.NOFOLLOW_LINKS);
    }

    /** The ending of a file being written into a copy. */
    static final String HALF = ".rz-copying";

    /** A pass that was interrupted left files half written: they go. */
    private static void clearHalfWritten(Path files) throws IOException {
        try (Stream<Path> s = Files.walk(files)) { for (Path p : s.filter(p -> p.getFileName().toString().endsWith(HALF)).toList()) Files.deleteIfExists(p); }
        catch (UncheckedIOException e) { throw e.getCause(); }
    }

    /** What the copy holds, by its list: a line a path, with its size (-1: a folder) and its time. */
    private static Map<String, Seen> manifest(Path copy) throws IOException {
        Map<String, Seen> m = new LinkedHashMap<>();
        Path f = copy.resolve("manifest.tsv");
        if (!Files.isRegularFile(f)) return m;
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            String[] p = line.split("\t");
            if (p.length != 3 || !safeRel(p[2])) continue;   // a line that names a place outside the folder is no line of the list
            try { m.put(p[2], new Seen(Long.parseLong(p[0]), Long.parseLong(p[1]))); } catch (NumberFormatException skip) { /* a line of another kind */ }
        }
        return m;
    }

    private static void writeManifest(Path copy, Map<String, Seen> m) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Seen> e : m.entrySet()) b.append(e.getValue().size()).append('\t').append(e.getValue().time()).append('\t').append(e.getKey()).append('\n');
        writeWhole(copy.resolve("manifest.tsv"), b.toString());
    }

    private static void writeWhole(Path f, String text) throws IOException {
        Path half = f.resolveSibling(f.getFileName() + HALF);
        Files.writeString(half, text, StandardCharsets.UTF_8);
        try { Files.move(half, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(half, f, StandardCopyOption.REPLACE_EXISTING); }
    }
}
