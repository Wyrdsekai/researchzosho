package org.researchzosho.files;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A folder that has files encrypted in place, or an encrypted one opened in place (stage 4b): every root of a library, one after the other,
 * stoppable at any moment and finished by running it again, with no byte lost.
 *
 * <p>The mark. A root being converted holds {@link #MARK} at its top, a clear file of one line, {@code researchzosho-converting 1 <way>
 * <key id> <holder> <library id>}, written whole and forced before anything else and removed after everything else: a look at the root
 * meanwhile (Layer.root) refuses it, whatever else it holds. It carries what a run that goes on needs to find the key without opening the
 * library: the key's id, who holds the key (a person's key file, or a service's store) and the library's id. Encrypting: the mark, the
 * record, the files, the mark removed. Opening: the mark, the files, the record removed, the mark removed. With no mark, the record alone
 * says the form of the whole root.
 *
 * <p>A file. Its other form is written under the job's own temporary name in the folder where it belongs (encrypting: through the layer;
 * opening: plainly), forced to the disk, and only then moved to its own name: so a file under a clear name the job gives is either a
 * finished copy of this job or not the job's at all. Once a batch of a folder (256 files or 64 MB) is in place the folder is forced too,
 * and each source that is unchanged since it was read (size, time, file key) is removed. A stop at any point leaves every source whole:
 * alone, beside its finished copy, or beside a temporary of the job's, which the next run removes. A folder: its twin in the other form is
 * made and its own folder forced, what it holds is converted, the twin is forced, and the source is removed once empty. Only the root's
 * own folder holds both forms at once; every folder under it is all one form or all the other. The job never removes a file it did not
 * write: where a file it did not write already holds the name a file is about to take, it stops and says so (TWO_CLAIM), and nothing of
 * either is removed.
 *
 * <p>Done or not: the NAME decides, for files and folders alike. Under the root's name keys a sealed name opens (its 128-bit check passes; a
 * long name by its record, which opens and hashes back to it); a clear name that only looks sealed does not, but with odds of 2^-128. An
 * entry of the long form whose record is missing or damaged is judged by its header: one that checks under the root's keys is a file of the
 * library whose name is lost, which stops the run and is never taken for a plain file. A sealed file's header is the second look: one that
 * does not check stops the run, and nothing of it is removed.
 *
 * <p>What stays as it is: the caps database at the top of a library ({@code catalog/spend-caps.db} and its journals, clear by the owner's
 * decision); what is let go: the lease's files ({@code catalog/serve.lock}, its guard), made again at the next start.
 *
 * <p>Everything a person reads of this comes back as a {@link Finding}, put in words by the program in one place. A finding names an entry
 * by its clear path for the person who is converting it at the moment, and by its path on the disk ({@link Finding#onDisk}) for every
 * place outside the library that keeps it: a log, a store, a file in the settings folder.
 */
public final class Conversion {
    private Conversion() { }

    /** Which way: encrypt a plain root, or open an encrypted one. */
    public enum Way {
        ENCRYPT("encrypt"), OPEN("open");
        private final String word;
        Way(String word) { this.word = word; }
        /** The word the mark carries. */
        public String word() { return word; }
        static Way of(String w) { for (Way x : values()) if (x.word.equals(w)) return x; return null; }
    }

    /**
     * One root of a library: its folder, the part it is ({@code library}, {@code recalls}, ...), and, to encrypt it, the key, who holds it
     * ({@link RootRecord#PERSON} or {@link RootRecord#SERVICE}) and under which id. To open it the record names its key.
     */
    public record Root(Path folder, String part, LibraryKey key, int holder, String id) {
        public Root { Objects.requireNonNull(folder); Objects.requireNonNull(part); }
        /** A root to open: its record names the key. */
        public static Root toOpen(Path folder, String part) { return new Root(folder, part, null, 0, null); }
    }

    /** What a look found, or what stopped a run. The program puts each in words (with the fields it names). */
    public enum What {
        /** Links out of the library: n how many, path the first (from the library's folder), other its target. */
        LINK_OUT(true),
        /**
         * Encrypting: links whose target names, inside the library, a long name (over 143 bytes) that is not there: n how many, path the first,
         * other its target. An encrypted link keeps such a name only as its hash, read back by the record beside the entry it names: with no
         * entry it could never be read again, nor opened.
         */
        LINK_LONG_MISSING(true),
        /** A name longer than 255 bytes: path, n its bytes. */
        NAME_TOO_LONG(true),
        /** A name that is not whole text: path. */
        NAME_NOT_TEXT(true),
        /** A file or folder that cannot be read: path, other why, third "folder" for a folder, n how many. */
        UNREADABLE(true),
        /** Not a file, a folder or a link: path, n how many. */
        SPECIAL(true),
        /** Not room enough: path the folder, n bytes needed, m bytes free, other the largest file's size in bytes. */
        ROOM(true),
        /** A file of the encrypted library that does not open: path (on the disk when its name is lost), other why. */
        DAMAGED(true),
        /** The mark says the other way: path the folder, other the way it says. */
        OTHER_WAY(true),
        /** The mark was written under another key than the one given now (an older or another keys folder): path the folder. */
        WRONG_KEY(true),
        /** Two files claim the name a file of the library is about to take: path that name, other the library's file on the disk, third the other file on the disk. */
        TWO_CLAIM(true),
        /** A file changed each time it was read (something wrote it meanwhile): path. */
        CHANGING(true),
        /** The run was asked to stop: n files done, m files in all. */
        STOPPED(true),
        /** Opening only: names written on another system that a plain folder on this one cannot hold (see {@link #notHere}): n how many, path the disk name of one. */
        NOT_HERE(true),
        /** This disk takes two names that differ only by capital letters (or by how an accented letter is written) for one: said, nothing stops. */
        FOLDS(false),
        /** Two names of the encrypted library that this disk would take for one: path the folder, other the first, the second kept as the third. */
        CASE_PAIR(false),
        /** Files the program did not write inside the encrypted library, kept as they are: n how many, path the first. */
        FOREIGN_KEPT(false),
        /** Files that are hard links to one another inside the library: n how many; each becomes a file of its own. */
        HARD_LINKS(false),
        /**
         * Opening: encrypted links whose target holds a long name that is no longer there, so it cannot be read back: n how many, path the first,
         * other its target as it is written back (that name as the disk kept it), third its target on the disk, disk its path on the disk. Each
         * is written back as a link that points at nothing.
         */
        LINK_TARGET_LOST(false),
        /** The disk that holds the root keeps no journal of its own changes (FAT, exFAT): path its kind, as its file store names it. Said, nothing stops. */
        NO_JOURNAL(false),
        /** Windows refused to remove or move a file because a program holds it open, and went on refusing: path the file (on the disk: disk). */
        IN_USE(true);

        private final boolean stops;
        What(boolean stops) { this.stops = stops; }
        public boolean stops() { return stops; }
    }

    /** One thing found: what, and its fields (each What says which it uses); {@code disk}: its path on the disk when that is not {@code path}. */
    public record Finding(What what, String path, String other, String third, long n, long m, String disk) {
        public Finding(What what, String path, String other, String third, long n, long m) { this(what, path, other, third, n, m, null); }
        static Finding of(What w, String path) { return new Finding(w, path, null, null, 1, 0); }
        static Finding of(What w, String path, String other) { return new Finding(w, path, other, null, 1, 0); }
        /** The entry's path on the disk, as every place outside the library names it (never a clear name of an encrypted library). */
        public String onDisk() { return disk != null ? disk : path; }
        /** The same finding with its path as it lies on the disk, for a place outside the library. */
        public Finding outside() {
            if (disk == null) return this;
            if (what == What.LINK_TARGET_LOST) return new Finding(what, disk, third, null, n, m, null);   // the link and its target as they lie on the disk
            return new Finding(what, disk, what == What.CASE_PAIR ? null : other, what == What.CASE_PAIR ? null : third, n, m, null);
        }
    }

    /** A run stopped by what it met: nothing of the file it names was removed, and running it again goes on from where it stood. */
    public static final class Stopped extends IOException {
        private final transient Finding finding;
        public Stopped(Finding f) { super(f.what() + (f.onDisk() == null ? "" : ": " + f.onDisk())); this.finding = f; }
        public Finding finding() { return finding; }
    }

    /**
     * What a look before a run found: the files to convert and their bytes, what is done already (a run that was stopped), the largest file,
     * and the findings (those that stop first).
     */
    public record Look(Way way, long files, long bytes, long filesDone, long bytesDone, long largest, List<Finding> findings) {
        /** Whether nothing stands in the way. */
        public boolean clear() { return findings.stream().noneMatch(f -> f.what().stops()); }
        public List<Finding> stops() { return findings.stream().filter(f -> f.what().stops()).toList(); }
        public List<Finding> said() { return findings.stream().filter(f -> !f.what().stops()).toList(); }
        /** Every file of the roots, done or not; and their bytes. */
        public long allFiles() { return files + filesDone; }
        public long allBytes() { return bytes + bytesDone; }
    }

    /** What a run tells as it goes, and whether it is asked to stop (looked at between files). */
    public interface Watch {
        void progress(long filesDone, long files, long bytesDone, long bytes);
        default boolean stop() { return false; }
    }

    /** The mark's name (reserved by stage 4a). */
    public static final String MARK = Keys.CONVERTING;
    private static final Pattern MARK_LINE = Pattern.compile("researchzosho-converting 1 (encrypt|open) ([0-9a-f]{32}) (person|service) ([A-Za-z0-9_.-]{1,64})\n");
    /** A name-file temporary the layer leaves when a stop met it between its writing and its linking. */
    private static final Pattern LEFTOVER = Pattern.compile("9[a-z2-7]{52}\\.t[0-9a-f]+");
    /** The job's own temporary names begin so, then the first 16 hex digits of the key's id and a dash: no other file is named so. */
    static final String TEMP = ".researchzosho-converting-";
    /** A batch: so many files, or so many bytes, written before their folder is forced and their sources removed. */
    static final int BATCH_FILES = 256;
    static final long BATCH_BYTES = 64L << 20;
    /** Room kept free beyond what a run needs. */
    static final long MARGIN = 64L << 20;
    /** The pieces a file is copied in. */
    static final int PIECE = 1 << 20;
    /** How many passes a root gets before a file that keeps changing stops the run. */
    static final int PASSES = 5;

    // ---- the mark ----

    record Mark(Way way, String keyIdHex, int holder, String id) { }

    /** What a root's mark says: which way it is being converted, who holds its key and the library's id. */
    public record MarkSays(Way way, int holder, String id) { }

    /** Which way the folder {@code folder} is being converted (its mark), or null when it is not. A file of the mark's name that is no mark: a {@link KeyProblem}. */
    public static Way marked(Path folder) throws IOException { Mark m = mark(at(folder)); return m == null ? null : m.way(); }

    /** What the mark of {@code folder} says, or null when it holds none. A file of the mark's name that is no mark: a {@link KeyProblem}. */
    public static MarkSays markOf(Path folder) throws IOException { Mark m = mark(at(folder)); return m == null ? null : new MarkSays(m.way(), m.holder(), m.id()); }

    static Mark mark(Path at) throws IOException {
        Path f = at.resolve(MARK);
        if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.size(f) > 256) throw notOurs(at);
            Matcher m = MARK_LINE.matcher(new String(Files.readAllBytes(f), StandardCharsets.US_ASCII));
            if (!m.matches()) throw notOurs(at);
            return new Mark(Way.of(m.group(1)), m.group(2), m.group(3).equals("person") ? RootRecord.PERSON : RootRecord.SERVICE, m.group(4));
        } catch (NoSuchFileException gone) { return null; }
    }

    private static KeyProblem notOurs(Path at) { return new KeyProblem(KeyProblem.CONVERTING.replace("{0}", String.valueOf(at))); }

    /** The mark written whole into {@code at} (beside it, forced, then linked to its name), and the folder forced. */
    private static void writeMark(Path at, Way way, String keyIdHex, int holder, String id) throws IOException {
        if (id == null || !id.matches("[A-Za-z0-9_.-]{1,64}")) throw new IllegalArgumentException("a library's id of letters, digits, _ . -");
        byte[] line = ("researchzosho-converting 1 " + way.word() + " " + keyIdHex + " " + (holder == RootRecord.SERVICE ? "service" : "person") + " " + id + "\n").getBytes(StandardCharsets.US_ASCII);
        Path f = at.resolve(MARK), tmp = at.resolve(MARK + ".t" + Long.toHexString(System.nanoTime() ^ ProcessHandle.current().pid()));
        step("mark");
        try {
            Files.write(tmp, line, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            try { Files.createLink(f, tmp); }
            catch (FileAlreadyExistsException there) { /* looked at by the caller */ }
            catch (UnsupportedOperationException | IOException noLinks) { if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) Files.move(tmp, f); }
        } finally { Files.deleteIfExists(tmp); }
        syncFolder(at);
    }

    private static void removeMark(Path at) throws IOException {
        step("unmark");
        Files.deleteIfExists(at.resolve(MARK));
        syncFolder(at);
    }

    /** The temporary files of a record or a mark that a stop left at a root's top, and the job's own plain temporaries there (opening). */
    private static void clearOwnLeftovers(Path at, String tag) throws IOException {
        try (DirectoryStream<Path> d = Files.newDirectoryStream(at)) {
            for (Path x : d) {
                String n = x.getFileName().toString();
                if (RootRecord.leftover(n) || n.startsWith(MARK + ".t") || tag != null && isTemp(n, tag)) dropOwn(x);
            }
        }
    }

    // ---- the tests' step and events, and the root's own keys ----

    /** Before each change on the disk: a test's hook may stop the run there (a stop at any step must be safe). */
    static void step(String what) { if (Layer.HOOKS != null) Layer.HOOKS.converting(what); }

    /**
     * What was done on the disk, for a test that checks the ORDER of forces and removals (a power cut cannot be made here): {@code forced} a
     * file, {@code forced folder}, {@code moved} (from, to), {@code copy} (a source, its other form), {@code removed}; each a path on the disk.
     */
    private static void event(String what, Path p, Path q) { if (Layer.HOOKS != null) Layer.HOOKS.event(what, p, q); }

    private static Path at(Path folder) { return Layer.platform(folder).toAbsolutePath().normalize(); }

    private static SealedRoot sealedRoot(Path layerRoot) { return ((SealedProvider) ((LayerPath) layerRoot).fs.provider).sealed; }

    /** A root in the middle of being converted, as one run works on it. */
    private static final class Ctx {
        final Root root; final Path at; final Path sealed; final SealedRoot sr; final Seal.Keys k; final Count count; final Fold fold; final String tag;
        final AtomicLong seq = new AtomicLong(System.nanoTime() & 0xffffffffL);
        Ctx(Root root, Path at, Path sealed, Count count, Fold fold, String keyIdHex) throws IOException {
            this.root = root; this.at = at; this.sealed = sealed; this.sr = sealed == null ? null : sealedRoot(sealed); this.k = sr == null ? null : sr.keys(at);
            this.count = count; this.fold = fold; this.tag = keyIdHex == null ? null : keyIdHex.substring(0, 16);
        }
        /** A temporary name of this job's, new each time. */
        String temp() { return TEMP + tag + "-" + Long.toHexString(seq.incrementAndGet()); }
        /** A layer path's place on the disk (for the tests' events). */
        Path disk(Path layer) { try { return sr.disk(Layer.platform(layer)); } catch (IOException | RuntimeException e) { return Layer.platform(layer); } }
        /** A disk path from the root's folder, as a finding names it. */
        String rel(Path disk) { return at.relativize(disk.toAbsolutePath().normalize()).toString().replace('\\', '/'); }
    }

    private static boolean isTemp(String n, String tag) { return n.startsWith(TEMP + tag + "-"); }

    /** The root's own layer, past its mark (only a conversion opens a marked root). */
    private static Path layerOf(Path at, String part) { return Layer.wrap(at, new Keys.RecordSource(part, null)); }

    // ---- what stays and what is let go ----

    /** The caps database and its journals at the top of a library: clear, where they are, by the owner's decision (layer-outside.txt). */
    public static boolean staysClear(String part, String rel) {
        if (!Layer.LIBRARY.equals(part) || !rel.startsWith("catalog/")) return false;
        String n = rel.substring("catalog/".length());
        return n.equals("spend-caps.db") || n.equals("spend-caps.db-journal") || n.equals("spend-caps.db-wal") || n.equals("spend-caps.db-shm") || n.startsWith("spend-caps.db.unreadable-");
    }

    /** The lease's files ({@code catalog/serve.lock}, its guard and temporary): let go, not converted; the next start makes them again. */
    static boolean letGo(String part, String rel) { return Layer.LIBRARY.equals(part) && rel.startsWith("catalog/serve.lock"); }

    // ---- what a name is, under the root's name keys ----

    /** CLEAR: a plain entry; SEALED: the library's, by its name; NAME_FILE, LEFTOVER: the layer's own; NAMELESS: the library's whose long name's record is lost. */
    enum Kind { CLEAR, SEALED, NAME_FILE, LEFTOVER, NAMELESS }

    /** What the entry {@code n} of the disk folder {@code diskDir} is: decided by its name, under the root's keys, and never by its looks alone. */
    static Kind kind(SealedRoot sr, Seal.Keys k, Path diskDir, String n) {
        switch (SealedRoot.form(n)) {
            case FOREIGN -> {
                if (!LEFTOVER.matcher(n).matches()) return Kind.CLEAR;
                Path x = diskDir.resolve(n);
                try { return Files.size(x) >= Seal.HEADER && header(x, k, Seal.KIND_NAME) == null ? Kind.LEFTOVER : Kind.CLEAR; }   // a long name's record, never a file of the person's
                catch (IOException e) { return Kind.CLEAR; }
            }
            case INLINE -> { byte[] s = Seal.unbase32(n, 0); return s != null && k.openName(s) != null ? Kind.SEALED : Kind.CLEAR; }
            case LONG -> {
                try {
                    byte[] name = k.openName(sr.readNameFile(diskDir.resolve(SealedRoot.nameFileOf(n))));
                    if (name != null && ("8" + k.longHash(name)).equals(n)) return Kind.SEALED;
                } catch (IOException | RuntimeException noRecord) { /* its header decides */ }
                return sealedWithoutName(sr, k, diskDir.resolve(n)) ? Kind.NAMELESS : Kind.CLEAR;
            }
            case NAME_FILE -> { try { return header(diskDir.resolve(n), k, Seal.KIND_NAME) == null ? Kind.NAME_FILE : Kind.CLEAR; } catch (IOException e) { return Kind.CLEAR; } }
            default -> { return Kind.CLEAR; }
        }
    }

    /**
     * Whether an entry of the long form whose record is missing or does not open is the library's all the same: a file whose header checks
     * under the root's keys, or a folder that holds an entry of the library's. Never taken for a plain file, so never encrypted twice.
     */
    private static boolean sealedWithoutName(SealedRoot sr, Seal.Keys k, Path x) {
        try {
            BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (a.isRegularFile()) return a.size() >= Seal.HEADER && header(x, k, Seal.KIND_CONTENT) == null;
            if (!a.isDirectory()) return false;
            try (DirectoryStream<Path> d = Files.newDirectoryStream(x)) {
                for (Path y : d) {
                    Kind inside = kind(sr, k, x, y.getFileName().toString());
                    if (inside == Kind.SEALED || inside == Kind.NAMELESS || inside == Kind.NAME_FILE) return true;
                }
            }
            return false;
        } catch (IOException e) { return false; }
    }

    /** Why the file {@code x} (a disk path) is not one of this root of {@code kind}; null when its header checks. */
    static String header(Path x, Seal.Keys k, int kind) throws IOException {
        byte[] h = new byte[Seal.HEADER];
        int got = 0;
        try (InputStream in = Files.newInputStream(x, LinkOption.NOFOLLOW_LINKS)) { for (int r; got < h.length && (r = in.read(h, got, h.length - got)) > 0; ) got += r; }
        if (got < h.length) return "it is shorter than its header";
        return k.headerProblem(h, kind);
    }

    // ---- names a disk takes for one ----

    /** Whether a disk takes names that differ only by capital letters, or by how an accented letter is written, for one name. */
    record Fold(boolean caseFolds, boolean formFolds) {
        boolean any() { return caseFolds || formFolds; }
        String key(String name) {
            String s = caseFolds ? name.toLowerCase(Locale.ROOT) : name;
            return formFolds ? Normalizer.normalize(s, Normalizer.Form.NFC) : s;
        }
    }

    /** How the disk of {@code at} folds names: asked with a name it holds written in capitals; the form of accented letters, on macOS. */
    static Fold fold(Path at) {
        int given = Layer.HOOKS == null ? -1 : Layer.HOOKS.folds();
        if (given >= 0) return new Fold((given & 1) != 0, (given & 2) != 0);
        boolean mac = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
        boolean caseFolds = false;
        try (DirectoryStream<Path> d = Files.newDirectoryStream(at)) {
            for (Path x : d) {
                String n = x.getFileName().toString(), up = n.toUpperCase(Locale.ROOT);
                if (up.equals(n)) continue;
                caseFolds = Files.exists(at.resolve(up), LinkOption.NOFOLLOW_LINKS);
                break;
            }
        } catch (IOException e) { caseFolds = mac || System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows"); }
        return new Fold(caseFolds, mac);
    }

    /** {@code name} as the {@code k}th of its kind: "notes (2).md". */
    static String numbered(String name, int k) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + " (" + k + ")" + name.substring(dot) : name + " (" + k + ")";
    }

    /** The names a clear folder holds, by the key the disk finds them by. */
    private static final class Names {
        final Fold fold; final Map<String, String> taken = new HashMap<>();
        Names(Fold fold, Path dir) throws IOException {
            this.fold = fold;
            if (!fold.any()) return;
            try (DirectoryStream<Path> d = Files.newDirectoryStream(dir)) { for (Path x : d) { String n = x.getFileName().toString(); taken.putIfAbsent(fold.key(n), n); } }
            catch (NoSuchFileException none) { /* not made yet */ }
        }
        /** The clear name {@code c} is kept as: itself, or numbered when the disk would take it for another name the folder holds. */
        String place(String c) {
            if (!fold.any()) return c;
            String was = taken.get(fold.key(c));
            String use = c;
            for (int i = 2; was != null && !was.equals(use); i++) { use = numbered(c, i); was = taken.get(fold.key(use)); }
            taken.put(fold.key(use), use);
            return use;
        }
    }

    // ---- the look before a run: reads, changes nothing ----

    /** What stands in the way of converting {@code roots} the way {@code way}, and how much there is: reads every name, changes nothing. */
    public static Look look(List<Root> roots, Way way) throws IOException {
        LookSum s = new LookSum();
        Map<FileStore, long[]> room = new LinkedHashMap<>();   // need, largest
        Map<FileStore, Path> where = new HashMap<>();
        for (Root r : roots) {
            Path at = at(r.folder());
            if (!Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) continue;
            Mark m = mark(at);
            if (m != null && m.way() != way) { s.add(new Finding(What.OTHER_WAY, at.toString(), m.way().word(), null, 1, 0)); continue; }
            if (m != null && way == Way.ENCRYPT && r.key() != null && !m.keyIdHex().equals(r.key().idHex())) { s.add(Finding.of(What.WRONG_KEY, at.toString())); continue; }
            boolean recorded = RootRecord.in(at);
            if (way == Way.ENCRYPT && m == null && recorded) continue;   // encrypted already
            if (way == Way.OPEN && m == null && !recorded) continue;     // plain already
            if (way == Way.OPEN && !recorded) { countClear(at, s, m.keyIdHex().substring(0, 16)); continue; }   // stopped between the record's removal and the mark's: nothing sealed is left
            long before = s.largest, growthBefore = s.growth;
            s.largest = 0;
            String keyId = way == Way.ENCRYPT ? (r.key() == null ? null : r.key().idHex()) : RootRecord.read(at).keyIdHex();
            Ctx c = way == Way.OPEN || recorded ? new Ctx(r, at, layerOf(at, r.part()), null, fold(at), keyId) : new Ctx(r, at, null, null, fold(at), keyId);
            if (way == Way.ENCRYPT) { lookEncrypt(c, at, "", true, s); if (c.fold.any()) s.add(Finding.of(What.FOLDS, at.toString())); }
            else {
                Finding notHere = notHere(c.sealed);
                if (notHere != null) { s.add(notHere); s.largest = before; continue; }   // no path of those names can be made here (Windows): nothing further is looked at
                lookOpen(c, at, at, "", true, s, new Names(c.fold, at));
            }
            FileStore store = Files.getFileStore(at);
            if (!room.containsKey(store)) {
                String kind = Layer.HOOKS == null ? null : Layer.HOOKS.storeKind(at);
                if (kind == null) kind = store.type();
                if (journalless(kind)) s.add(new Finding(What.NO_JOURNAL, kind, null, null, 1, 0));
            }
            long[] need = room.computeIfAbsent(store, x -> new long[2]);
            need[0] += s.growth - growthBefore;
            need[1] = Math.max(need[1], s.largest);
            where.putIfAbsent(store, at);
            s.largest = Math.max(before, s.largest);
        }
        long linked = s.linked();
        if (linked > 0) s.add(new Finding(What.HARD_LINKS, null, null, null, linked, 0));
        for (Map.Entry<FileStore, long[]> e : room.entrySet()) {
            long given = Layer.HOOKS == null ? -1 : Layer.HOOKS.freeSpace(where.get(e.getKey()));
            long need = e.getValue()[0] + e.getValue()[1] + MARGIN, free = given >= 0 ? given : e.getKey().getUsableSpace();
            if (free < need) s.add(new Finding(What.ROOM, where.get(e.getKey()).toString(), String.valueOf(e.getValue()[1]), null, need, free));
        }
        List<Finding> out = new ArrayList<>(s.findings.values());
        out.sort((a, b) -> Boolean.compare(b.what().stops(), a.what().stops()));
        return new Look(way, s.files, s.bytes, s.filesDone, s.bytesDone, s.largest, List.copyOf(out));
    }

    /**
     * Whether a disk of the kind {@code type} (as its file store names it) keeps no journal of its own changes: FAT and exFAT, by any of
     * their names on Linux, macOS and Windows. Null and every other kind: not known to lack one, and nothing is said.
     */
    static boolean journalless(String type) {
        if (type == null) return false;
        String t = type.toLowerCase(Locale.ROOT);
        return t.equals("vfat") || t.equals("msdos") || t.equals("exfat") || t.startsWith("fat");
    }

    /**
     * The layer's question, asked before a root is opened to plain ({@link Layer#notHeldPlain}): how many entries of the encrypted root have
     * clear names that a plain folder on this system cannot hold, and the disk path of one of them, never a clear name. On Windows: names
     * written on Linux or a Mac with a : ? * " < > | or \, a control character, a trailing space or dot, or a device name such as con; on
     * Linux and macOS none. Opening such a root here would write those files where this system refuses them, or into a device, and then
     * remove what was sealed; so a NOT_HERE finding stops the job before it begins, and stops a stopped job before it goes on, and the
     * library stays encrypted and whole. The conversion walks the names on the disk, never a listing (on Windows a listing holds names a
     * plain folder cannot, such as con.md): this question is what keeps them, not the listing.
     */
    static Finding notHere(Path layerRoot) throws IOException {
        Layer.NotHeldPlain n = Layer.notHeldPlain(layerRoot);
        String one = n.count() == 0 ? null : n.oneOnDisk().replace('\\', '/');   // a path on the disk with "/", as every finding names one
        return one == null ? null : new Finding(What.NOT_HERE, one, null, null, n.count(), 0, one);
    }

    private static final class LookSum {
        long files, bytes, filesDone, bytesDone, largest, growth;
        /** One finding of each kind and place: the first met, with how many. */
        final Map<String, Finding> findings = new LinkedHashMap<>();
        /** Regular files with more than one name, by their file key: how many names of each lie in the library. */
        final Map<Object, Integer> links = new HashMap<>();
        void add(Finding f) {
            String key = f.what() == What.CASE_PAIR || f.what() == What.ROOM || f.what() == What.OTHER_WAY ? f.what() + "|" + f.path() + "|" + f.other() : f.what().name();
            Finding was = findings.get(key);
            findings.put(key, was == null ? f : new Finding(was.what(), was.path(), was.other(), was.third(), was.n() + f.n(), was.m(), was.disk()));
        }
        void file(long size) { files++; bytes += size; largest = Math.max(largest, size); growth += Seal.diskLength(size) - size; }
        /** How many files of the library share their content with another name inside it. */
        long linked() { long n = 0; for (int c : links.values()) if (c > 1) n += c; return n; }
    }

    private static String rel(String rel, String n) { return rel.isEmpty() ? n : rel + "/" + n; }

    private static List<Path> list(Path dir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> d = Files.newDirectoryStream(dir)) { for (Path x : d) out.add(x); }
        out.sort((a, b) -> a.getFileName().toString().compareTo(b.getFileName().toString()));
        return out;
    }

    /** The clear names of the library's entries in the encrypted disk folder {@code diskDir} (none when it is not there), with their disk paths. */
    private static Map<String, Path> sealedNames(Ctx c, Path diskDir) throws IOException {
        Map<String, Path> out = new HashMap<>();
        if (c.sr == null || diskDir == null || !Files.isDirectory(diskDir, LinkOption.NOFOLLOW_LINKS)) return out;
        for (Path x : list(diskDir)) {
            String n = x.getFileName().toString();
            if (kind(c.sr, c.k, diskDir, n) == Kind.SEALED) out.put(c.sr.clearName(diskDir, n), x);
        }
        return out;
    }

    /** The disk folder of a twin through the layer, or null when it is not there. */
    private static Path twinDisk(Ctx c, String rel) {
        if (c.sealed == null) return null;
        Path d = rel.isEmpty() ? c.at : c.disk(c.sealed.resolve(rel));
        return Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS) ? d : null;
    }

    private static void lookEncrypt(Ctx c, Path dir, String rel, boolean top, LookSum s) throws IOException {
        List<Path> entries;
        try { entries = list(dir); }
        catch (AccessDeniedException e) { s.add(new Finding(What.UNREADABLE, rel.isEmpty() ? "." : rel, "permission denied", "folder", 1, 0)); return; }
        Map<String, Path> twins = sealedNames(c, twinDisk(c, rel));
        for (Path x : entries) {
            String n = x.getFileName().toString(), r = rel(rel, n);
            if (top && Keys.ownedName(n)) continue;
            if (top && c.k != null) {
                Kind kind = kind(c.sr, c.k, dir, n);
                if (kind == Kind.SEALED) { if (!isTemp(c.sr.clearName(dir, n), c.tag)) countSealed(c, dir.resolve(n), s); continue; }
                if (kind == Kind.NAMELESS) { s.add(new Finding(What.DAMAGED, n, "the record of its long name is missing", null, 1, 0, n)); continue; }
                if (kind != Kind.CLEAR) continue;
            }
            byte[] nb = Seal.nameBytes(n);
            if (nb == null) { s.add(Finding.of(What.NAME_NOT_TEXT, r)); continue; }
            if (nb.length > Seal.NAME_MAX) { s.add(new Finding(What.NAME_TOO_LONG, r, null, null, nb.length, 0)); continue; }
            if (staysClear(c.root.part(), r) || letGo(c.root.part(), r)) continue;
            BasicFileAttributes a;
            try { a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (NoSuchFileException gone) { continue; }
            catch (IOException e) { s.add(Finding.of(What.UNREADABLE, r, why(e))); continue; }
            Path twin = twins.get(n);
            if (a.isDirectory()) {
                if (twin != null && !Files.isDirectory(twin, LinkOption.NOFOLLOW_LINKS)) s.add(claim(c, r, twin, x));
                lookEncrypt(c, x, r, false, s);
            } else if (a.isSymbolicLink()) {
                Path t = Files.readSymbolicLink(x);
                if (out(c.at, x, t)) s.add(Finding.of(What.LINK_OUT, r, t.toString()));
                else if (longMissing(c, x, t)) s.add(Finding.of(What.LINK_LONG_MISSING, r, t.toString()));
                else if (twin != null && !sealedLinkTo(c, twin, c.sealed.resolve(r), t)) s.add(claim(c, r, twin, x));
            } else if (a.isRegularFile()) {
                if (!Files.isReadable(x)) { s.add(Finding.of(What.UNREADABLE, r, "permission denied")); continue; }
                if (twin != null && !(Files.isRegularFile(twin, LinkOption.NOFOLLOW_LINKS) && sameBytes(x, c.sealed.resolve(r)))) { s.add(claim(c, r, twin, x)); continue; }
                s.file(a.size());
                linked(x, a, s);
            } else s.add(Finding.of(What.SPECIAL, r));
        }
    }

    /** A regular file with more than one name: counted by its file key, so the look can say how many are hard links to one another. */
    private static void linked(Path x, BasicFileAttributes a, LookSum s) {
        if (a.fileKey() == null) return;
        try {
            Object nlink = Files.getAttribute(x, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (nlink instanceof Integer i && i > 1) s.links.merge(a.fileKey(), 1, Integer::sum);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException noLinks) { /* a disk that has none */ }
    }

    /** Two files claim one name: the library's ({@code ours}, a disk path) and another ({@code other}, a disk path); named for the person by {@code r}. */
    private static Finding claim(Ctx c, String r, Path ours, Path other) {
        String a = c.rel(ours), b = c.rel(other);
        return new Finding(What.TWO_CLAIM, r, a, b, 1, 0, a);
    }

    /** A folder or file in the encrypted form, counted as done (a run that was stopped): its files and their clear bytes. */
    private static void countSealed(Ctx c, Path x, LookSum s) throws IOException {
        BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (a.isRegularFile()) { s.filesDone++; s.bytesDone += Math.max(0, Seal.clearSizeAtMost(a.size())); return; }
        if (!a.isDirectory()) return;
        for (Path y : list(x)) countSealed(c, y, s);
    }

    /** A plain folder or file of a root being opened, counted as done (a root's own record and mark are not, nor the job's temporaries). */
    private static void countClear(Path x, LookSum s, String tag) throws IOException {
        BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String n = x.getFileName().toString();
        if (a.isRegularFile()) { if (!Keys.ownedName(n) && !isTemp(n, tag)) { s.filesDone++; s.bytesDone += a.size(); } return; }
        if (!a.isDirectory()) return;
        for (Path y : list(x)) countClear(y, s, tag);
    }

    /** Whether a link at {@code link} with target {@code t} points out of the root at {@code at} (by its names, and by its real place when it is there). */
    static boolean out(Path at, Path link, Path t) {
        Path to = link.getParent().resolve(t).normalize();
        if (!to.startsWith(at)) return true;
        try { Path real = to.toRealPath(), realAt = at.toRealPath(); return !real.startsWith(realAt); }
        catch (IOException notThere) { return false; }   // a link to nothing inside the library: it stays a link to nothing
    }

    private static String why(IOException e) { return e instanceof AccessDeniedException ? "permission denied" : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }

    /** One sealed folder's entries, read before any of them is acted on: what each is, and the clear names its library entries take. */
    private record Folder(List<Path> entries, Map<Path, Kind> kinds, Map<Path, String> clear, Map<String, Path> sealedKeys) { }

    private static Folder read(Ctx c, Path diskDir, boolean top) throws IOException {
        List<Path> entries = list(diskDir);
        Map<Path, Kind> kinds = new HashMap<>();
        Map<Path, String> clear = new HashMap<>();
        Map<String, Path> keys = new HashMap<>();
        Fold f = c.fold == null ? new Fold(false, false) : c.fold;
        for (Path x : entries) {
            String n = x.getFileName().toString();
            if (top && Keys.ownedName(n)) continue;
            Kind k = kind(c.sr, c.k, diskDir, n);
            kinds.put(x, k);
            if (k == Kind.SEALED) { String cn = c.sr.clearName(diskDir, n); clear.put(x, cn); keys.put(f.key(cn), x); }
        }
        return new Folder(entries, kinds, clear, keys);
    }

    private static void lookOpen(Ctx c, Path diskDir, Path clearDir, String rel, boolean top, LookSum s, Names names) throws IOException {
        Folder folder = read(c, diskDir, top);
        Fold f = c.fold;
        for (Path x : folder.entries()) {
            String n = x.getFileName().toString();
            Kind kind = folder.kinds().get(x);
            if (kind == null || kind == Kind.NAME_FILE || kind == Kind.LEFTOVER) continue;
            if (kind == Kind.NAMELESS) { s.add(new Finding(What.DAMAGED, c.rel(x), "the record of its long name is missing", null, 1, 0, c.rel(x))); continue; }
            if (kind == Kind.CLEAR) {
                if (top) { countClear(x, s, c.tag); continue; }   // opened already, or kept clear (the caps database)
                if (SealedRoot.form(n) != SealedRoot.Form.FOREIGN) { s.add(new Finding(What.DAMAGED, rel(rel, n), "its name was changed outside the library, or belongs to another library", null, 1, 0, c.rel(x))); continue; }
                Path ours = folder.sealedKeys().get(f.key(n));
                if (ours != null) { s.add(claim(c, rel(rel, n), ours, x)); continue; }   // a file put by hand under a name of the library's
                if (!SealedProvider.dropping(n)) s.add(Finding.of(What.FOREIGN_KEPT, rel(rel, n)));
                continue;
            }
            String clear = folder.clear().get(x), r = rel(rel, clear);
            String placed = names.place(clear);
            if (!placed.equals(clear)) s.add(new Finding(What.CASE_PAIR, rel.isEmpty() ? "." : rel, clear, placed, 1, 0));
            BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (letGo(c.root.part(), r)) continue;
            Path twin = clearDir.resolve(placed);
            boolean there = Files.exists(twin, LinkOption.NOFOLLOW_LINKS);
            if (a.isDirectory()) {
                if (there && !Files.isDirectory(twin, LinkOption.NOFOLLOW_LINKS)) { s.add(claim(c, r, x, twin)); continue; }
                lookOpen(c, x, twin, r, false, s, new Names(c.fold, twin));
            } else if (a.isSymbolicLink()) {
                boolean[] lost = {false};
                String target = clearTarget(c, x, c.sealed.resolve(r), lost);
                if (lost[0]) s.add(new Finding(What.LINK_TARGET_LOST, r, target, Files.readSymbolicLink(x).toString(), 1, 0, c.rel(x)));
                if (there && !openedLink(c, x, c.sealed.resolve(r), twin)) s.add(claim(c, r, x, twin));
            } else if (a.isRegularFile()) {
                long size = Seal.clearSize(a.size());
                String why = a.size() == 0 ? null : size < 0 ? "it was cut" : header(x, c.k, Seal.KIND_CONTENT);
                if (why != null) { s.add(new Finding(What.DAMAGED, r, why, null, 1, 0, c.rel(x))); continue; }
                if (there && !(Files.isRegularFile(twin, LinkOption.NOFOLLOW_LINKS) && sameBytes(c.sealed.resolve(r), twin))) { s.add(claim(c, r, x, twin)); continue; }
                s.file(size);
                s.growth -= Seal.diskLength(size) - size;   // opening frees what sealing took
            }
        }
    }

    // ---- the run ----

    /** The counts a run goes by, and how it tells them. */
    private static final class Count {
        final Watch watch; final long files, bytes; long filesDone, bytesDone;
        Count(Look l, Watch watch) { this.watch = watch; files = l.allFiles(); bytes = l.allBytes(); filesDone = l.filesDone(); bytesDone = l.bytesDone(); }
        void done(long size) { filesDone++; bytesDone += size; if (watch != null) watch.progress(Math.min(filesDone, files), files, Math.min(bytesDone, bytes), bytes); }
        void stopIfAsked() throws Stopped { if (watch != null && watch.stop()) throw new Stopped(new Finding(What.STOPPED, null, null, null, filesDone, files)); }
    }

    /**
     * Converts {@code roots} the way {@code way}, one after the other, each finished before the next (a root already in that form is left
     * as it is; one that was stopped goes on from where it stood). Looks first: what stands in the way stops it before anything changes
     * ({@link Stopped} with the first such finding). The caller makes sure nothing else uses the roots meanwhile.
     */
    public static Look run(List<Root> roots, Way way, Watch watch) throws IOException {
        Look look = look(roots, way);
        if (!look.clear()) throw new Stopped(look.stops().get(0));
        Count count = new Count(look, watch);
        if (watch != null) watch.progress(count.filesDone, count.files, count.bytesDone, count.bytes);
        for (Root r : roots) {
            if (way == Way.ENCRYPT) encrypt(r, count);
            else open(r, count);
        }
        return look;
    }

    private static void encrypt(Root r, Count count) throws IOException {
        if (r.key() == null || r.id() == null) throw new IllegalArgumentException("a root is encrypted with a key, its holder and its id");
        Path at = at(r.folder());
        if (!Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) return;
        Mark m = mark(at);
        if (m == null && RootRecord.in(at)) {
            RootRecord there = RootRecord.read(at);
            if (there == null || !there.opensWith(r.key(), r.part())) throw new KeyProblem("The folder at " + at + " holds the record of another key; it was left as it is.");
            return;
        }
        if (m != null && m.way() != Way.ENCRYPT) throw new Stopped(new Finding(What.OTHER_WAY, at.toString(), m.way().word(), null, 1, 0));
        if (m != null && !m.keyIdHex().equals(r.key().idHex())) throw new Stopped(Finding.of(What.WRONG_KEY, at.toString()));
        clearOwnLeftovers(at, null);
        if (m == null) writeMark(at, Way.ENCRYPT, r.key().idHex(), r.holder(), r.id());
        step("record");
        Keys.record(at, r.key(), r.holder(), r.id(), r.part());
        Ctx c = new Ctx(r, at, layerOf(at, r.part()), count, null, r.key().idHex());
        for (int pass = 0; encryptFolder(c, at, "", true, null); pass++) if (pass >= PASSES) throw new Stopped(Finding.of(What.CHANGING, at.toString()));
        sweep(c, at, true);
        removeMark(at);
    }

    /**
     * One pass over the plain folder {@code dir} (named {@code rel} in the root; its time {@code time}, put back after each change in it, so a
     * pass after a stop carries the folder's own time to its twin): whether it changed anything.
     */
    private static boolean encryptFolder(Ctx c, Path dir, String rel, boolean top, FileTime time) throws IOException {
        boolean did = false;
        List<Item> batch = new ArrayList<>();
        long batchBytes = 0;
        Map<String, Path> twins = sealedNames(c, twinDisk(c, rel));
        Path here = top ? null : twinDisk(c, rel);   // this folder's twin on the disk (none for the root's own folder)
        if (here != null) { intoTwin(dir, here); sweep(c, here, false, false); }   // a folder its owner may not write: its twin open for the job; what a stop left in it removed now
        for (Path x : list(dir)) {
            String n = x.getFileName().toString();
            if (gone(x)) continue;
            if (top) {
                if (Keys.ownedName(n)) continue;
                Kind kind = kind(c.sr, c.k, dir, n);
                if (kind == Kind.SEALED || kind == Kind.NAME_FILE) continue;   // a target made already, or the job's own temporary (swept at the end)
                if (kind == Kind.LEFTOVER) { step("leftover"); Files.deleteIfExists(x); continue; }
                if (kind == Kind.NAMELESS) throw new Stopped(new Finding(What.DAMAGED, n, "the record of its long name is missing", null, 1, 0, n));
            }
            String r = rel(rel, n);
            BasicFileAttributes a;
            try { a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); } catch (NoSuchFileException gone) { continue; }
            if (staysClear(c.root.part(), r)) continue;
            if (letGo(c.root.part(), r)) { step("let go"); if (here != null) outOfSource(dir, here); Files.deleteIfExists(x); did = true; continue; }
            Path twin = c.sealed.resolve(r), there = twins.get(n);
            if (a.isDirectory()) {
                if (!batch.isEmpty()) { flushEncrypt(c, rel, batch); batch.clear(); batchBytes = 0; did = true; keepTime(dir, time); }
                if (there != null && !Files.isDirectory(there, LinkOption.NOFOLLOW_LINKS)) throw new Stopped(claim(c, r, there, x));
                if (!Files.isDirectory(twin, LinkOption.NOFOLLOW_LINKS)) {
                    step("folder");
                    if (here != null) intoTwin(dir, here);
                    Files.createDirectory(twin, attribute(working(modeOf(x))));
                    setMode(twin, working(modeOf(x)));   // its own mode at the end of its step: until then its owner writes in it
                    setMarks(twin, marksOf(x));   // Windows: a folder marked read-only still takes what is made in it
                    event("copy", x, c.disk(twin));
                    Path up = rel.isEmpty() ? c.sealed : c.sealed.resolve(rel);
                    step("force folder");
                    forceFolder(c, up);
                }
                did |= encryptFolder(c, x, r, false, a.lastModifiedTime());
                settle(x, c.disk(twin));   // its twin's own mode, its entries in place
                if (isEmpty(x)) {
                    Files.setLastModifiedTime(twin, a.lastModifiedTime());
                    setMarks(twin, marksOf(x));
                    step("force folder");
                    forceFolder(c, twin);
                    step("remove folder");
                    if (here != null) outOfSource(dir, here);
                    remove(x, r, c.rel(x));
                    event("removed", x, null);
                    did = true;
                    keepTime(dir, time);
                }
            } else if (a.isSymbolicLink()) {
                Path target = Files.readSymbolicLink(x);
                if (out(c.at, x, target)) throw new Stopped(Finding.of(What.LINK_OUT, r, target.toString()));
                if (there == null && longMissing(c, x, target)) throw new Stopped(Finding.of(What.LINK_LONG_MISSING, r, target.toString()));
                Path up = rel.isEmpty() ? c.sealed : c.sealed.resolve(rel);
                if (there != null) { if (!sealedLinkTo(c, there, twin, target)) throw new Stopped(claim(c, r, there, x)); }
                else {
                    Path temp = up.resolve(c.temp());
                    step("link");
                    if (here != null) intoTwin(dir, here);
                    Files.createSymbolicLink(temp, target);
                    step("move");
                    moveInto(c, temp, twin, r, x);
                }
                event("copy", x, c.disk(twin));
                step("force folder");
                forceFolder(c, up);
                step("remove link");
                if (here != null) outOfSource(dir, here);
                unlessHeld(x, r, c.rel(x), () -> Files.delete(x));
                event("removed", x, null);
                did = true;
                keepTime(dir, time);
            } else if (a.isRegularFile()) {
                boolean finished = false;
                if (there != null) {
                    if (!Files.isRegularFile(there, LinkOption.NOFOLLOW_LINKS) || !sameBytes(x, twin)) throw new Stopped(claim(c, r, there, x));
                    finished = true;   // its copy was put in place before a stop: the source goes once the folder is forced
                }
                batch.add(new Item(x, r, a, modeOf(x), marksOf(x), finished));
                batchBytes += a.size();
                if (batch.size() >= BATCH_FILES || batchBytes >= BATCH_BYTES) { flushEncrypt(c, rel, batch); batch.clear(); batchBytes = 0; did = true; keepTime(dir, time); }
            } else throw new Stopped(Finding.of(What.SPECIAL, r));
        }
        if (!batch.isEmpty()) { flushEncrypt(c, rel, batch); did = true; keepTime(dir, time); }
        return did;
    }

    /**
     * A file met by a pass: where it lies, its name in the root, what the platform said of it when it was read, its mode, its marks on
     * Windows ({@link #marksOf}), and whether its copy is in place already.
     */
    private record Item(Path source, String rel, BasicFileAttributes seen, Set<PosixFilePermission> mode, int marks, boolean finished) { }

    /** A copy moved from its temporary name to its own, never over a file there: one there is not the job's, and stops it. */
    private static void moveInto(Ctx c, Path temp, Path to, String r, Path source) throws IOException {
        try { unlessHeld(temp, r, c.rel(temp.getFileSystem() == source.getFileSystem() ? temp : c.disk(temp)), () -> Files.move(temp, to)); }
        catch (FileAlreadyExistsException someone) { dropOwn(temp); throw new Stopped(claim(c, r, to.getFileSystem() == source.getFileSystem() ? to : c.disk(to), source)); }
        if (Layer.HOOKS != null) event("moved", temp.getFileSystem() == source.getFileSystem() ? temp : c.disk(temp), to.getFileSystem() == source.getFileSystem() ? to : c.disk(to));
    }

    /** A batch of plain files of one folder written encrypted under temporary names, each forced and moved to its own name, the folder forced; then each source that is unchanged removed. */
    private static void flushEncrypt(Ctx c, String folderRel, List<Item> batch) throws IOException {
        Path up = folderRel.isEmpty() ? c.sealed : c.sealed.resolve(folderRel);
        Path from = batch.get(0).source().getParent(), to = folderRel.isEmpty() ? null : twinDisk(c, folderRel);
        if (to != null) intoTwin(from, to);
        for (Item i : batch) {
            c.count.stopIfAsked();
            Path twin = c.sealed.resolve(i.rel());
            if (i.finished()) { if (Layer.HOOKS != null) event("copy", i.source(), c.disk(twin)); continue; }
            Path temp = up.resolve(c.temp());
            step("write");
            try (FileChannel in = FileChannel.open(i.source(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                 FileChannel out = FileChannel.open(temp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), attribute(i.mode()))) {
                copy(in, out);
                step("force");
                force(out, Layer.HOOKS != null ? c.disk(temp) : null);
            }
            setMode(temp, i.mode());
            Files.setLastModifiedTime(temp, i.seen().lastModifiedTime());
            setMarks(temp, i.marks());
            step("move");
            moveInto(c, temp, twin, i.rel(), i.source());
            if (Layer.HOOKS != null) event("copy", i.source(), c.disk(twin));
        }
        step("force folder");
        forceFolder(c, up);
        if (to != null) outOfSource(from, to);
        for (Item i : batch) {
            if (!unchanged(i)) continue;   // written meanwhile: the next pass writes it again
            step("remove");
            remove(i.source(), i.rel(), c.rel(i.source()));
            event("removed", i.source(), null);
            c.count.done(i.seen().size());
        }
    }

    private static boolean unchanged(Item i) throws IOException {
        BasicFileAttributes now;
        try { now = Files.readAttributes(i.source(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); } catch (NoSuchFileException gone) { return false; }
        return now.size() == i.seen().size() && now.lastModifiedTime().equals(i.seen().lastModifiedTime()) && Objects.equals(now.fileKey(), i.seen().fileKey());
    }

    private static void open(Root r, Count count) throws IOException {
        Path at = at(r.folder());
        if (!Files.isDirectory(at, LinkOption.NOFOLLOW_LINKS)) return;
        Mark m = mark(at);
        RootRecord rec = RootRecord.read(at);
        if (m == null && rec == null) return;   // plain already
        if (m != null && m.way() != Way.OPEN) throw new Stopped(new Finding(What.OTHER_WAY, at.toString(), m.way().word(), null, 1, 0));
        String keyId = rec != null ? rec.keyIdHex() : m.keyIdHex();
        clearOwnLeftovers(at, keyId.substring(0, 16));
        if (rec != null) {
            if (m == null) writeMark(at, Way.OPEN, rec.keyIdHex(), rec.holder(), rec.id());
            Path sealed = layerOf(at, r.part());
            Ctx c = new Ctx(r, at, sealed, count, fold(at), keyId);
            for (int pass = 0; openFolder(c, at, at, "", true, null); pass++) if (pass >= PASSES) throw new Stopped(Finding.of(What.CHANGING, at.toString()));
            Layer.letGoRoot(at, c.k.keyId);
            step("remove record");
            Files.delete(at.resolve(RootRecord.NAME));
            syncFolder(at);
        }
        removeMark(at);
    }

    /** One pass over the encrypted folder {@code diskDir} (its plain twin {@code clearDir}, named {@code rel} in the root): whether it changed anything. */
    private static boolean openFolder(Ctx c, Path diskDir, Path clearDir, String rel, boolean top, FileTime time) throws IOException {
        boolean did = false;
        List<Item> batch = new ArrayList<>();
        List<Path> targets = new ArrayList<>();
        long batchBytes = 0;
        if (!top) { intoTwin(diskDir, clearDir); dropTemps(c, clearDir); }   // a folder its owner may not write: its twin open for the job
        Names names = new Names(c.fold, clearDir);
        Folder folder = read(c, diskDir, top);
        for (Path x : folder.entries()) {
            String n = x.getFileName().toString();
            Kind kind = folder.kinds().get(x);
            if (kind == null || gone(x)) continue;
            if (kind == Kind.LEFTOVER) { step("leftover"); Files.deleteIfExists(x); continue; }
            if (kind == Kind.NAME_FILE) {
                if (!Files.exists(diskDir.resolve("8" + n.substring(1)), LinkOption.NOFOLLOW_LINKS)) { step("leftover"); Files.deleteIfExists(x); }
                continue;
            }
            if (kind == Kind.NAMELESS) throw new Stopped(new Finding(What.DAMAGED, c.rel(x), "the record of its long name is missing", null, 1, 0, c.rel(x)));
            if (kind == Kind.CLEAR) {
                if (top) continue;   // opened already, or kept clear
                if (SealedRoot.form(n) != SealedRoot.Form.FOREIGN) throw new Stopped(new Finding(What.DAMAGED, rel(rel, n), "its name was changed outside the library, or belongs to another library", null, 1, 0, c.rel(x)));
                Path ours = folder.sealedKeys().get(c.fold.key(n));
                if (ours != null) throw new Stopped(claim(c, rel(rel, n), ours, x));
                step("foreign");
                Path to = clearDir.resolve(n);   // a file the program did not write: kept as it is, in the same folder, never over another
                Set<PosixFilePermission> own = top ? null : exactOf(diskDir, clearDir);
                if (own != null) { intoTwin(diskDir, clearDir); keepMode(diskDir, working(own)); }   // both forms open for the move
                try { unlessHeld(x, rel(rel, n), c.rel(x), () -> Files.move(x, to)); } catch (FileAlreadyExistsException someone) { throw new Stopped(claim(c, rel(rel, n), x, to)); }
                if (own != null) keepMode(diskDir, own);
                did = true;
                keepTime(diskDir, time);
                continue;
            }
            String clear = folder.clear().get(x), r = rel(rel, clear);
            Path layer = c.sealed.resolve(r);
            BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (letGo(c.root.part(), r)) { step("let go"); if (!top) outOfSource(diskDir, clearDir); Files.deleteIfExists(layer); did = true; continue; }
            Path twin = clearDir.resolve(names.place(clear));
            boolean there = Files.exists(twin, LinkOption.NOFOLLOW_LINKS);
            if (a.isDirectory()) {
                if (!batch.isEmpty()) { flushOpen(c, clearDir, batch, targets); batch.clear(); targets.clear(); batchBytes = 0; did = true; keepTime(diskDir, time); }
                if (there && !Files.isDirectory(twin, LinkOption.NOFOLLOW_LINKS)) throw new Stopped(claim(c, r, x, twin));
                if (!there) {
                    step("folder");
                    if (!top) intoTwin(diskDir, clearDir);
                    Files.createDirectory(twin, attribute(working(modeOf(x))));
                    setMode(twin, working(modeOf(x)));   // its own mode at the end of its step
                    setMarks(twin, marksOf(x));
                    event("copy", x, twin);
                    step("force folder");
                    syncFolder(clearDir);
                }
                did |= openFolder(c, x, twin, r, false, a.lastModifiedTime());
                settle(x, twin);   // its twin's own mode, its entries in place
                if (isEmptyThroughLayer(layer)) {
                    Files.setLastModifiedTime(twin, a.lastModifiedTime());
                    setMarks(twin, marksOf(x));
                    step("force folder");
                    syncFolder(twin);
                    step("remove folder");
                    readOnlyOff(x);
                    if (!top) outOfSource(diskDir, clearDir);
                    unlessHeld(x, r, c.rel(x), () -> Files.delete(layer));
                    event("removed", x, null);
                    did = true;
                    keepTime(diskDir, time);
                }
            } else if (a.isSymbolicLink()) {
                if (there) { if (!openedLink(c, x, layer, twin)) throw new Stopped(claim(c, r, x, twin)); }
                else {
                    Path target = twin.getFileSystem().getPath(clearTarget(c, x, layer, null));   // the clear target, as the platform's path
                    Path temp = clearDir.resolve(c.temp());
                    step("link");
                    if (!top) intoTwin(diskDir, clearDir);
                    Files.createSymbolicLink(temp, target);
                    step("move");
                    moveInto(c, temp, twin, r, x);
                }
                event("copy", x, twin);
                step("force folder");
                syncFolder(clearDir);
                step("remove link");
                if (!top) outOfSource(diskDir, clearDir);
                unlessHeld(x, r, c.rel(x), () -> Files.delete(layer));
                event("removed", x, null);
                did = true;
                keepTime(diskDir, time);
            } else if (a.isRegularFile()) {
                long size = Seal.clearSize(a.size());
                String why = a.size() == 0 ? null : size < 0 ? "it was cut" : header(x, c.k, Seal.KIND_CONTENT);
                if (why != null) throw new Stopped(new Finding(What.DAMAGED, r, why, null, 1, 0, c.rel(x)));
                boolean finished = false;
                if (there) {
                    if (!Files.isRegularFile(twin, LinkOption.NOFOLLOW_LINKS) || !sameBytes(layer, twin)) throw new Stopped(claim(c, r, x, twin));
                    finished = true;   // its copy was put in place before a stop: the source goes once the folder is forced
                }
                batch.add(new Item(x, r, a, modeOf(x), marksOf(x), finished));
                targets.add(twin);
                batchBytes += size;
                if (batch.size() >= BATCH_FILES || batchBytes >= BATCH_BYTES) { flushOpen(c, clearDir, batch, targets); batch.clear(); targets.clear(); batchBytes = 0; did = true; keepTime(diskDir, time); }
            }
        }
        if (!batch.isEmpty()) { flushOpen(c, clearDir, batch, targets); did = true; keepTime(diskDir, time); }
        return did;
    }

    /** The job's own plain temporaries a stop left in a folder it writes to: removed (they are named with this job's key). */
    private static void dropTemps(Ctx c, Path clearDir) throws IOException {
        if (!Files.isDirectory(clearDir, LinkOption.NOFOLLOW_LINKS)) return;
        for (Path y : list(clearDir)) if (isTemp(y.getFileName().toString(), c.tag)) { step("leftover"); dropOwn(y); }
    }

    /** A batch of encrypted files of one folder written plain under temporary names, each forced and moved to its own name, the folder forced; then each source that is unchanged removed. */
    private static void flushOpen(Ctx c, Path clearDir, List<Item> batch, List<Path> targets) throws IOException {
        Path source = batch.get(0).source().getParent();
        boolean opened = !source.equals(c.at);   // the root's own folder needs no opening
        if (opened) intoTwin(source, clearDir);
        for (int j = 0; j < batch.size(); j++) {
            c.count.stopIfAsked();
            Item i = batch.get(j);
            Path twin = targets.get(j), from = c.sealed.resolve(i.rel());
            if (i.finished()) { event("copy", i.source(), twin); continue; }
            Path temp = clearDir.resolve(c.temp());
            step("write");
            try (FileChannel in = FileChannel.open(from, StandardOpenOption.READ);
                 FileChannel out = FileChannel.open(temp, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), attribute(i.mode()))) {
                copy(in, out);
                step("force");
                force(out, temp);
            }
            setMode(temp, i.mode());
            Files.setLastModifiedTime(temp, Files.getLastModifiedTime(from));
            setMarks(temp, i.marks());
            step("move");
            moveInto(c, temp, twin, i.rel(), i.source());
            event("copy", i.source(), twin);
        }
        step("force folder");
        syncFolder(clearDir);
        if (opened) outOfSource(source, clearDir);
        for (Item i : batch) {
            if (!unchanged(i)) continue;
            step("remove");
            readOnlyOff(i.source());
            Path from = c.sealed.resolve(i.rel());
            unlessHeld(i.source(), i.rel(), c.rel(i.source()), () -> Files.delete(from));
            event("removed", i.source(), null);
            c.count.done(Seal.clearSize(i.seen().size()));
        }
    }

    /** The layer's own leftovers in the encrypted tree (a long name's record a stop left behind) and the job's own temporaries: removed. */
    private static void sweep(Ctx c, Path diskDir, boolean top) throws IOException { sweep(c, diskDir, top, true); }

    /** The same, in {@code diskDir} alone ({@code deep}: and in every folder under it). */
    private static void sweep(Ctx c, Path diskDir, boolean top, boolean deep) throws IOException {
        for (Path x : list(diskDir)) {
            String n = x.getFileName().toString();
            if (top && Keys.ownedName(n) || gone(x)) continue;
            Kind kind = kind(c.sr, c.k, diskDir, n);
            if (kind == Kind.LEFTOVER) { step("leftover"); Files.deleteIfExists(x); continue; }
            if (kind == Kind.NAME_FILE && !Files.exists(diskDir.resolve("8" + n.substring(1)), LinkOption.NOFOLLOW_LINKS)) { step("leftover"); Files.deleteIfExists(x); continue; }
            if (kind != Kind.SEALED) continue;
            boolean folder = Files.isDirectory(x, LinkOption.NOFOLLOW_LINKS);
            if (!folder && isTemp(c.sr.clearName(diskDir, n), c.tag)) { step("leftover"); dropOwn(x); continue; }
            if (folder && deep) sweep(c, x, false, true);
        }
    }

    // ---- the platform's pieces ----

    private static void copy(FileChannel in, FileChannel out) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(PIECE);
        while (true) {
            b.clear();
            if (in.read(b) < 0) break;
            b.flip();
            while (b.hasRemaining()) out.write(b);
        }
    }

    /** Whether two files hold the same bytes (each read through its own path: the layer's opens what it seals). */
    private static boolean sameBytes(Path a, Path b) throws IOException {
        try (InputStream x = Files.newInputStream(a, LinkOption.NOFOLLOW_LINKS); InputStream y = Files.newInputStream(b, LinkOption.NOFOLLOW_LINKS)) {
            byte[] p = new byte[64 << 10], q = new byte[64 << 10];
            while (true) {
                int n = x.readNBytes(p, 0, p.length), m = y.readNBytes(q, 0, q.length);
                if (n != m) return false;
                if (n == 0) return true;
                if (!Arrays.equals(p, 0, n, q, 0, n)) return false;
            }
        }
    }

    /**
     * Whether the encrypted link {@code disk} (on the disk; {@code layer}, the same through the layer) is a link to the clear target
     * {@code target}: its target as it lies on the disk against the one the layer writes for {@code target}. Read through the layer, a long
     * name in a link's target opens only by the record beside the entry it names, which is not there before that entry is encrypted, nor
     * after it is opened: a stop between a link's two forms is gone on with, whatever was done of its target meanwhile.
     */
    private static boolean sealedLinkTo(Ctx c, Path disk, Path layer, Path target) throws IOException {
        if (!Files.isSymbolicLink(disk)) return false;
        Path clear = Layer.platform(layer);
        String written = c.sr.diskTarget(clear, clear.getFileSystem().getPath(target.toString()));
        return Files.readSymbolicLink(disk).toString().equals(disk.getFileSystem().getPath(written).toString());
    }

    /**
     * Opening: the clear target of the encrypted link {@code disk} ({@code layer} through the layer). A long name in it whose entry this job
     * opened already, and its record with it, is the long name of the plain folder it was opened into that is that name under the root's key.
     * One that is in neither form any more (its target was removed while the library was encrypted) is written as the disk kept it, so the
     * link points at nothing; {@code lost}, when given, is set then.
     */
    private static String clearTarget(Ctx c, Path disk, Path layer, boolean[] lost) throws IOException {
        return c.sr.clearTarget(Layer.platform(layer), Files.readSymbolicLink(disk), (folder, onDisk) -> {
            String opened = openedAs(c, folder, onDisk);
            if (opened != null) return opened;
            if (lost != null) lost[0] = true;
            return onDisk;
        });
    }

    /**
     * Opening: whether the plain link {@code twin} is the encrypted link {@code disk} ({@code layer}) opened already: the same target on the
     * disk, or the target this job writes for it (that of a link whose target was lost points at nothing).
     */
    private static boolean openedLink(Ctx c, Path disk, Path layer, Path twin) throws IOException {
        if (!Files.isSymbolicLink(twin)) return false;
        Path t = Files.readSymbolicLink(twin);
        return sealedLinkTo(c, disk, layer, t) || t.toString().equals(twin.getFileSystem().getPath(clearTarget(c, disk, layer, null)).toString());
    }

    /**
     * Encrypting: whether the link {@code link} (a plain path) with the target {@code t} names, inside the root, a long name (over 143 bytes)
     * that is not there in either form. Its target's names are walked from where the layer starts them (SealedRoot.startOf).
     */
    private static boolean longMissing(Ctx c, Path link, Path t) {
        Path root = t.getRoot(), realAt;
        Path cur = root == null ? link.toAbsolutePath().normalize().getParent() : t.isAbsolute() ? root
                : root.toString().equals("/") || root.toString().equals("\\") ? link.toAbsolutePath().getRoot() : null;
        try { realAt = c.at.toRealPath(); } catch (IOException notThere) { realAt = null; }
        for (Path n : t) {
            if (cur == null) return false;
            String name = n.toString();
            if (name.equals(".")) continue;
            if (name.equals("..")) { cur = cur.getParent(); continue; }
            boolean in = cur.startsWith(c.at) || realAt != null && cur.startsWith(realAt);
            Path next = cur.resolve(name);
            if (in && Seal.Keys.isLong(name) && !inEitherForm(c, next, realAt)) return true;
            cur = next;
        }
        return false;
    }

    /** Whether the plain path {@code p} inside the root is there, plain or already encrypted (a run that was stopped). */
    private static boolean inEitherForm(Ctx c, Path p, Path realAt) {
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return true;
        if (c.sealed == null) return false;
        Path base = p.startsWith(c.at) ? c.at : realAt;
        return Files.exists(c.sealed.resolve(base.relativize(p).toString()), LinkOption.NOFOLLOW_LINKS);
    }

    /** The long name of the plain folder {@code folder} whose name on the disk, under the root's key, is {@code onDisk}; null when none is. */
    private static String openedAs(Ctx c, Path folder, String onDisk) {
        try (DirectoryStream<Path> d = Files.newDirectoryStream(folder)) {
            for (Path y : d) {
                String n = y.getFileName().toString();
                if (Seal.Keys.isLong(n) && onDisk.equals("8" + c.k.longHash(Seal.nameBytes(n)))) return n;
            }
        } catch (IOException notThere) { /* nothing was opened into it */ }
        return null;
    }

    /** The mode of {@code x} where the disk keeps modes, else null. */
    private static Set<PosixFilePermission> modeOf(Path x) throws IOException {
        if (!x.getFileSystem().supportedFileAttributeViews().contains("posix")) return null;
        return Files.readAttributes(x, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).permissions();
    }

    /** A mode as the attribute a file or folder is made with (the process's umask may take bits away; {@link #setMode} puts them back). */
    private static FileAttribute<?>[] attribute(Set<PosixFilePermission> mode) {
        return mode == null ? new FileAttribute<?>[0] : new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(mode)};
    }

    /** The mode set exactly, whatever the umask took at the making. */
    private static void setMode(Path p, Set<PosixFilePermission> mode) throws IOException {
        if (mode != null && p.getFileSystem().supportedFileAttributeViews().contains("posix")) Files.setPosixFilePermissions(p, mode);
    }

    /** Whether {@code p} lies on a disk that keeps Windows's marks (read-only, hidden, system) in place of modes. */
    private static boolean windowsMarks(Path p) { Set<String> v = p.getFileSystem().supportedFileAttributeViews(); return v.contains("dos") && !v.contains("posix"); }

    /** On Windows: the read-only, hidden and system marks of {@code x} (1, 2, 4), kept as a mode is kept elsewhere; elsewhere -1. */
    private static int marksOf(Path x) throws IOException {
        if (!windowsMarks(x)) return -1;
        DosFileAttributes d = Files.readAttributes(x, DosFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return (d.isReadOnly() ? 1 : 0) | (d.isHidden() ? 2 : 0) | (d.isSystem() ? 4 : 0);
    }

    /** The marks {@link #marksOf} read, set exactly on a copy or a twin (read-only last); the archive mark is left as Windows sets it. */
    private static void setMarks(Path p, int marks) throws IOException {
        if (marks < 0) return;
        Files.setAttribute(p, "dos:hidden", (marks & 2) != 0, LinkOption.NOFOLLOW_LINKS);
        Files.setAttribute(p, "dos:system", (marks & 4) != 0, LinkOption.NOFOLLOW_LINKS);
        Files.setAttribute(p, "dos:readonly", (marks & 1) != 0, LinkOption.NOFOLLOW_LINKS);
    }

    /** On Windows: a source's read-only mark taken off just before it is removed (Windows removes nothing read-only); its copy, in place and forced, carries it. */
    private static void readOnlyOff(Path p) throws IOException {
        if (windowsMarks(p) && Boolean.TRUE.equals(Files.getAttribute(p, "dos:readonly", LinkOption.NOFOLLOW_LINKS))) Files.setAttribute(p, "dos:readonly", false, LinkOption.NOFOLLOW_LINKS);
    }

    /** One of the job's own temporaries a stop left, removed: its read-only mark off first, which the job sets on a copy before its move (Windows). */
    private static void dropOwn(Path x) throws IOException {
        try { readOnlyOff(x); } catch (NoSuchFileException gone) { return; }
        Files.deleteIfExists(x);
    }

    /** A source removed once its other form is in place: its read-only mark off first (Windows), and a hold looked at again ({@link #unlessHeld}). */
    private static void remove(Path p, String r, String disk) throws IOException {
        readOnlyOff(p);
        unlessHeld(p, r, disk, () -> Files.delete(p));
    }

    /** The pauses, in milliseconds, before a removal or a move Windows refused because a program holds the file is tried again. */
    static final long[] HELD = {50, 200, 500, 1000};

    @FunctionalInterface private interface Act { void run() throws IOException; }

    /**
     * {@code act} on the file {@code x} (named {@code r} for the person, {@code disk} on the disk), tried again after each pause of {@link #HELD}
     * while Windows refuses it because a program holds the file open (a scanner, an indexer or a sync tool holds one for a moment): a refusal
     * that lasts stops the run (IN_USE), with nothing lost, and running it again goes on.
     */
    private static void unlessHeld(Path x, String r, String disk, Act act) throws IOException {
        for (int look = 0; ; look++) {
            try {
                if (Layer.HOOKS == null || !Layer.HOOKS.held(x)) { act.run(); return; }
            } catch (FileSystemException e) { if (!held(e)) throw e; }
            if (look >= HELD.length) throw new Stopped(new Finding(What.IN_USE, r, null, null, 1, 0, disk));
            try { Thread.sleep(HELD[look]); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); throw new Stopped(new Finding(What.IN_USE, r, null, null, 1, 0, disk)); }
        }
    }

    /** Whether Windows refused a removal or a move because another program holds the file open: its sharing violation, which Java gives as a bare FileSystemException. */
    private static boolean held(FileSystemException e) { return Seal.WINDOWS && e.getClass() == FileSystemException.class; }

    // ---- a folder its owner may not write (Linux, macOS): open for the job while it works in it ----

    /** A folder's working mode while the job fills its twin or empties its source: its own, with its owner's read, write and search. */
    private static Set<PosixFilePermission> working(Set<PosixFilePermission> own) {
        if (own == null) return null;
        Set<PosixFilePermission> w = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
        w.addAll(own);
        return w;
    }

    /**
     * A folder's own mode, from its two forms on the disk, the source {@code from} and its twin {@code to}: while the job works in the folder
     * only one of them has the working mode at any moment, so what both have is the folder's own, after a stop anywhere as well. Null where
     * the disk keeps no modes.
     */
    private static Set<PosixFilePermission> exactOf(Path from, Path to) throws IOException {
        Set<PosixFilePermission> a = modeOf(from);
        if (a == null || to == null || !Files.isDirectory(to, LinkOption.NOFOLLOW_LINKS)) return a;
        Set<PosixFilePermission> both = a.isEmpty() ? EnumSet.noneOf(PosixFilePermission.class) : EnumSet.copyOf(a);
        both.retainAll(modeOf(to));
        return both;
    }

    /** The folder open for what is made in its twin: its source given its own mode first, then the twin the working one. */
    private static void intoTwin(Path from, Path to) throws IOException {
        Set<PosixFilePermission> own = exactOf(from, to);
        if (own == null || to == null || !Files.isDirectory(to, LinkOption.NOFOLLOW_LINKS)) return;
        keepMode(from, own);
        keepMode(to, working(own));
    }

    /** The folder open for what is removed from its source: its twin given its own mode first, then the source the working one. */
    private static void outOfSource(Path from, Path to) throws IOException {
        Set<PosixFilePermission> own = exactOf(from, to);
        if (own == null || to == null || !Files.isDirectory(to, LinkOption.NOFOLLOW_LINKS)) return;
        keepMode(to, own);
        keepMode(from, working(own));
    }

    /** The end of a folder's step, its entries in place: both forms given its own mode. */
    private static void settle(Path from, Path to) throws IOException {
        Set<PosixFilePermission> own = exactOf(from, to);
        if (own == null || to == null || !Files.isDirectory(to, LinkOption.NOFOLLOW_LINKS)) return;
        keepMode(to, own);
        keepMode(from, own);
    }

    private static void keepMode(Path p, Set<PosixFilePermission> mode) throws IOException {
        if (!mode.equals(modeOf(p))) Files.setPosixFilePermissions(p, mode);
    }

    /** An entry of a listing that is not there any more (a long name's record goes with its entry, which may be met first). */
    private static boolean gone(Path x) { return !Files.exists(x, LinkOption.NOFOLLOW_LINKS); }

    private static boolean isEmpty(Path dir) throws IOException {
        try (DirectoryStream<Path> d = Files.newDirectoryStream(dir)) { return !d.iterator().hasNext(); }
    }

    /** Whether a folder of the layer holds nothing of the library's (the layer's own names and a desktop's droppings are not counted). */
    private static boolean isEmptyThroughLayer(Path layerDir) throws IOException { return isEmpty(layerDir); }

    /** A source folder's own time put back after a change in it (none for a root's own folder). */
    private static void keepTime(Path dir, FileTime time) throws IOException { if (time != null) Files.setLastModifiedTime(dir, time); }

    /** A file's bytes forced to the disk; said to a test's hook ({@code disk}: its place on the disk), which checks the order of forces and removals. */
    private static void force(FileChannel out, Path disk) throws IOException {
        out.force(true);
        if (disk != null) event("forced", disk, null);
    }

    /** A folder's entries forced to the disk (where the platform opens a folder; Windows does not, and keeps its folders' entries itself). */
    static void syncFolder(Path dir) {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) { ch.force(true); event("forced folder", dir, null); }
        catch (IOException | UnsupportedOperationException notHere) { /* Windows */ }
    }

    /** A folder of the layer forced to the disk, as {@link #syncFolder} (said with its place on the disk). */
    private static void forceFolder(Ctx c, Path layerDir) {
        try (FileChannel ch = FileChannel.open(layerDir, Set.<OpenOption>of(StandardOpenOption.READ))) { ch.force(true); if (Layer.HOOKS != null) event("forced folder", c.disk(layerDir), null); }
        catch (IOException | UnsupportedOperationException notHere) { /* Windows */ }
    }
}
