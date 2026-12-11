package org.researchzosho.files;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

/**
 * One encrypted root: its keys (from a {@link KeySource}, resolved when first needed), and the translation of clear paths and names to the
 * names on disk and back. The root's own name is plain (it lies outside the layer); every name under it is encrypted ({@link Seal}).
 */
final class SealedRoot {
    /** Where a root's key comes from: its record and the key it names ({@link Keys}), the tests' switch, or a test's own 32 bytes. */
    interface KeySource {
        /** The root's keys; null when they cannot be known yet (the root folder is not there). */
        Seal.Keys keys(Path root) throws IOException;

        /** The tests' switch's, whose root follows its folder (a folder made again is another root) and whose test paths go through it. */
        default boolean switched() { return false; }

        /** A name of the key source's own at the root (its record): removed with the root, not one of the library's. */
        default boolean ownName(String name) { return false; }

        /** Whether the root's keys are read again when its folder is made again (another library there, another key). */
        default boolean followsFolder() { return switched(); }

        /** The part the root is ("library", or a home's part), which its key is derived for. */
        default String part() { return Layer.LIBRARY; }
    }

    /**
     * The key source of a folder that is not to be opened: its names are an encrypted library's and its record is gone, or it is in the middle
     * of a conversion. Every look says its sentence, and nothing in it is read or written.
     */
    static final class Lost implements KeySource {
        private final String sentence;
        Lost(String sentence) { this.sentence = sentence; }
        @Override public Seal.Keys keys(Path root) throws IOException { throw new KeyProblem(sentence); }
        @Override public boolean ownName(String name) { return Keys.ownedName(name); }
    }

    /** Whether every look into a root of {@code source} is refused in a sentence: a {@link Lost}, known by what it is (never by what a source says of itself). */
    static boolean refusing(KeySource source) { return source instanceof Lost; }

    /**
     * Whether a program without the tests' hooks opens a root of {@code source}: a refusing one, or a root's record and the key it names
     * ({@link Keys.RecordSource}), known by their classes. No other source, no key of a caller's own and no fixed nonces: those are the tests'.
     */
    static boolean admitted(KeySource source) { return refusing(source) || source instanceof Keys.RecordSource; }

    final Path root;
    private final KeySource source;

    /** The key source this root was opened with. */
    KeySource source() { return source; }
    /** A root the test switch encrypted (its key from the switch's record and key file). */
    final boolean switched;
    /** A root whose keys are read again when its folder is made again. */
    private final boolean follows;
    private volatile Seal.Keys keys;
    private volatile Path real;
    private final ConcurrentHashMap<String, String> toDisk = new ConcurrentHashMap<>(), toClear = new ConcurrentHashMap<>();
    private static final int NAMES_KEPT = 1 << 15;

    SealedRoot(Path root, KeySource source) {
        // the program alone opens a root by its record and the key it names, or refuses it; any other source is the tests'
        if (Layer.HOOKS == null && !admitted(source)) throw new IllegalStateException("An encrypted root is opened only by its record and the key it names.");
        this.root = root; this.source = source; this.switched = source.switched(); this.follows = source.followsFolder();
    }

    boolean ownName(String name) { return source.ownName(name); }

    /** The part the root is, which its key is derived for. */
    String part() { return source.part(); }

    static KeySource fixed(byte[] key, int nameScheme) {
        Seal.Keys k = new Seal.Keys(key, nameScheme);
        return r -> k;
    }

    /** The root folder's identity when its keys were read (a recorded root's): a folder removed and made again is another library, with another key. */
    private volatile Object folder;

    /** The keys, or null while the root folder is not there (then nothing under it is either). */
    Seal.Keys keysOrNull() throws IOException {
        Seal.Keys k = keys;
        if (k != null && (!follows || folderIsStill())) return k;
        synchronized (this) {
            if (keys != null && follows && !folderIsStill()) { keys = null; toDisk.clear(); toClear.clear(); OPEN.remove(this); }
            if (keys == null) { folder = identity(); keys = source.keys(root); if (keys != null) OPEN.add(this); }
            return keys;
        }
    }

    /** The roots of this process whose keys are loaded: what it can read of encrypted folders now. */
    private static final Set<SealedRoot> OPEN = ConcurrentHashMap.newKeySet();

    /**
     * Whether this process has an encrypted root open: its keys loaded, its folder still there (a root whose folder is gone is no longer
     * counted; one look at each until the first that is there).
     */
    static boolean anyOpen() {
        for (SealedRoot r : OPEN) {
            if (Files.isDirectory(r.root, LinkOption.NOFOLLOW_LINKS)) return true;
            OPEN.remove(r);
        }
        return false;
    }

    /**
     * The keys forgotten when they came from the library key {@code keyIdHex} (let go: its library was removed for good), with the names
     * and the records opened under them: the next look into the root finds its key again, or says it cannot.
     */
    synchronized void forget(String keyIdHex) {
        Seal.Keys k = keys;
        if (k == null || !keyIdHex.equals(k.keyId)) return;
        keys = null; toDisk.clear(); toClear.clear(); OPEN.remove(this);
        ChunkCache.drop(k);
    }

    private Object identity() {
        try { BasicFileAttributes a = Files.readAttributes(root, BasicFileAttributes.class); return a.fileKey() != null ? a.fileKey() : a.creationTime(); }
        catch (IOException e) { return null; }
    }

    private boolean folderIsStill() { Object now = identity(); return now != null && now.equals(folder); }

    Seal.Keys keys(Path forWhat) throws IOException {
        Seal.Keys k = keysOrNull();
        if (k == null) throw new NoSuchFileException(String.valueOf(forWhat));
        return k;
    }

    /** The root's real place (links followed) once it is there. */
    Path real() {
        Path r = real;
        if (r != null) return r;
        try { r = root.toRealPath(); } catch (IOException | SecurityException notYet) { return null; }
        return real = r;
    }

    // ---- where a clear path lies ----

    /** The root (by its name, else its real name) that {@code clearAbs} lies under or is; null when outside. */
    Path base(Path clearAbs) {
        if (clearAbs.startsWith(root)) return root;
        Path r = real();
        return r != null && !r.equals(root) && clearAbs.startsWith(r) ? r : null;
    }

    boolean inside(Path clearAbs) { return base(clearAbs.normalize()) != null; }

    /**
     * The key the layer's lock on the file {@code disk} under this root is taken under inside this process: its file key where the platform
     * gives one (Linux, macOS), else (Windows) its path by the root's real place and its names on disk, so that a file reached by two
     * spellings of the root (its given path and its real place, a short name, a junction) is waited on under one lock (Java refuses two
     * overlapping locks of one process on one file instead of waiting).
     */
    Object lockKey(BasicFileAttributes a, Path disk) {
        if (a != null && a.fileKey() != null) return a.fileKey();
        Path p = root.getFileSystem().getPath(disk.toAbsolutePath().normalize().toString()), b = base(p), r = real();   // in the root's own file system, whatever world the path came from
        return b != null && r != null ? r.resolve(b.relativize(p).toString()).toString() : p.toString();
    }

    // ---- names this system makes no path of, and names a plain folder on Windows cannot hold ----

    /**
     * Whether the file system {@code fs} makes a path of {@code name}, as one name and that name itself: its own path parser asked. A listing
     * leaves out exactly the names it does not (on Windows: a name with {@code < > : " | ? *}, a control character or a space at its end,
     * which its parser refuses, or with a backslash, which it reads as two names); whatever the program can make through the layer it can
     * list. A test sets another system's parser.
     */
    static volatile BiPredicate<FileSystem, String> PATH_OF = SealedRoot::pathOf;

    static boolean pathOf(FileSystem fs, String name) {
        try {
            Path p = fs.getPath(name);
            return p.getRoot() == null && p.getNameCount() == 1 && p.toString().equals(name);
        } catch (InvalidPathException refused) { return false; }
    }

    private static final Set<String> DEVICES = Set.of("con", "prn", "aux", "nul", "com0", "com1", "com2", "com3", "com4", "com5", "com6", "com7",
            "com8", "com9", "com¹", "com²", "com³", "lpt0", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9", "lpt¹",
            "lpt²", "lpt³");

    /**
     * Why a PLAIN folder on Windows cannot hold {@code name} as a name of its own (an encrypted library takes it, since a clear name never
     * reaches the disk there), in words a person reads; null when it can. Such a name: a character Windows keeps for paths
     * ({@code < > : " / \ | ? *}), a control character, a space or a dot at its end, or a name Windows keeps for a device (CON, PRN, AUX, NUL,
     * COM0-9, LPT0-9), alone or before an extension. What a listing leaves out is another rule: what this system cannot make a path of.
     */
    static String notAWindowsName(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20) return "holds a control character";
            if ("<>:\"/\\|?*".indexOf(c) >= 0) return "holds the character " + c;
        }
        if (name.endsWith(" ")) return "ends in a space";
        if (name.endsWith(".") && !name.equals(".") && !name.equals("..")) return "ends in a dot";
        int dot = name.indexOf('.');
        String stem = (dot < 0 ? name : name.substring(0, dot)).stripTrailing().toLowerCase(Locale.ROOT);
        if (DEVICES.contains(stem)) return "is a name Windows keeps for a device";
        return null;
    }

    /**
     * How many entries under this root a plain folder on Windows could not hold under their clear names ({@link #notAWindowsName}), and the
     * path on disk of one of them from the root (sealed names alone); none when {@code windows} is false, as on Linux and macOS, which take
     * every name a library holds. A folder that cannot be held counts once, for what is in it goes with it. A name of the layer's form that
     * does not open under the root's keys is not the library's (a clear name a stopped opening left that only looks sealed): this disk
     * holds it, and it is neither counted nor walked into. A walk of the names on disk (a long name's record beside its entry read for the
     * name): no file of the library's is read, nothing is written.
     */
    Layer.NotHeldPlain notHeldPlain(boolean windows) throws IOException {
        if (!windows || keysOrNull() == null) return new Layer.NotHeldPlain(0, null);
        int[] n = {0};
        String[] one = {null};
        notHeldPlain(root, n, one);
        return new Layer.NotHeldPlain(n[0], one[0]);
    }

    private void notHeldPlain(Path dir, int[] n, String[] one) throws IOException {
        List<Path> in = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) { for (Path x : s) in.add(x); }
        catch (NoSuchFileException gone) { return; }
        for (Path x : in) {
            String d = x.getFileName().toString();
            Form f = form(d);
            if (f != Form.INLINE && f != Form.LONG) continue;   // the layer's own files, a desktop's, the root's record
            String c;
            try { c = clearName(dir, d); }
            catch (ChangedOnDisk notTheLibrarys) { continue; }   // a name that only looks sealed (a clear one a stopped opening left), or not of this library: this disk holds it as it is, and what is in it
            if (c == null) continue;   // gone meanwhile
            if (notAWindowsName(c) != null) { if (n[0]++ == 0) one[0] = root.relativize(x).toString(); }
            else if (Files.isDirectory(x, LinkOption.NOFOLLOW_LINKS)) notHeldPlain(x, n, one);
        }
    }

    /** The disk path of a clear platform path (absolute or not); null when it lies outside the root. */
    Path disk(Path clear) throws IOException {
        Path p = clear.toAbsolutePath().normalize();
        Path b = base(p);
        if (b == null) return null;
        if (p.equals(b)) return b;
        Seal.Keys k = keys(clear);
        Path out = b;
        for (Path name : b.relativize(p)) {
            String n = name.toString();
            byte[] nb = Seal.nameBytes(n);
            if (nb == null || nb.length > Seal.NAME_MAX) {
                // refused by the layer itself, before anything is written, in the platform's words; looked at first as the platform walks a
                // path: a folder on the way that is missing, or a file, says so before the name does
                if (Files.isDirectory(out)) throw new FileSystemException(clear.toString(), null, nb == null ? Seal.NOT_TEXT : Seal.TOO_LONG);
                if (Files.exists(out) && !Seal.WINDOWS) throw new FileSystemException(clear.toString(), null, "Not a directory");
                throw new NoSuchFileException(clear.toString());   // Windows says this of a file on the way too, to every call
            }
            out = out.resolve(diskName(k, n));
        }
        return out;
    }

    /** The clear platform path of a disk path under the root; null when outside, or when a name in it is not one of the layer's. */
    Path clear(Path disk) throws IOException {
        Path p = disk.toAbsolutePath().normalize();
        Path b = base(p);
        if (b == null) return null;
        if (p.equals(b)) return b;
        Path out = b, at = b;
        for (Path name : b.relativize(p)) {
            String c = clearName(at, name.toString());
            if (c == null) return null;
            out = out.resolve(c);
            at = at.resolve(name);
        }
        return out;
    }

    String diskName(Seal.Keys k, String clear) throws IOException {
        if (clear.equals(".") || clear.equals("..")) return clear;
        String d = toDisk.get(clear);
        if (d != null) return d;
        d = k.diskName(clear);
        if (toDisk.size() > NAMES_KEPT) toDisk.clear();
        toDisk.put(clear, d);
        return d;
    }

    String diskName(String clear) throws IOException { return diskName(keys(root), clear); }

    // ---- the forms of a name on disk ----

    enum Form { INLINE, LONG, NAME_FILE, FOREIGN }

    static Form form(String disk) {
        int n = disk.length();
        if (n == 53 && disk.charAt(0) == '8' && Seal.isBase32(disk, 1)) return Form.LONG;
        if (n == 53 && disk.charAt(0) == '9' && Seal.isBase32(disk, 1)) return Form.NAME_FILE;
        if (n >= 28 && Seal.isBase32(disk, 0)) return Form.INLINE;
        return Form.FOREIGN;
    }

    /**
     * The clear name of a disk name in the folder {@code diskDir}: null for a name that is not the layer's (a desktop's file, the switch's
     * marker) or is the layer's own (a long name's name file); an error for a name of the layer's form that does not check.
     */
    String clearName(Path diskDir, String disk) throws IOException {
        switch (form(disk)) {
            case FOREIGN, NAME_FILE -> { return null; }
            case LONG -> { return longName(diskDir, disk); }
            default -> { }
        }
        String c = toClear.get(disk);
        if (c != null) return c;
        byte[] name = keys(diskDir).openName(Seal.unbase32(disk, 0));
        if (name == null) throw new ChangedOnDisk(diskDir.resolve(disk).toString(), "a name in this folder was changed outside the library, or belongs to another library");
        c = new String(name, StandardCharsets.UTF_8);
        if (toClear.size() > NAMES_KEPT) toClear.clear();
        toClear.put(disk, c);
        return c;
    }

    // ---- long names: the name file beside the entry ----

    static String nameFileOf(String longDisk) { return "9" + longDisk.substring(1); }

    /**
     * The pauses, in milliseconds, before the layer looks again at a long name's record it did not find, or that the system refused as one
     * being removed ({@link #beingRemoved}).
     */
    private static final long[] LOOKS = {2, 10, 50};

    /**
     * {@code step} on the long name's record {@code record}, done again after each pause of {@link #LOOKS} while the system refuses it as a
     * record being removed: on Windows a name another thread or process is removing refuses, for that moment, every open of it, a look at
     * it, a second removal of it and a rename onto it (ERROR_ACCESS_DENIED, the status STATUS_DELETE_PENDING); on Linux and macOS a
     * removal is never seen half done. A refusal that lasts past the pauses is said as it is: that record is refused, not being removed.
     */
    <T> T beingRemoved(Path record, SealedChannel.Step<T> step) throws IOException {
        for (int look = 0; ; look++) {
            try {
                if (Layer.HOOKS != null) Layer.HOOKS.recordStep(record);   // a test's own refusal, as Windows gives one
                return step.run();
            } catch (AccessDeniedException refused) {
                if (look >= LOOKS.length) throw refused;
                pause(LOOKS[look]);
            }
        }
    }

    /** A pause of the layer's own book-keeping: an interrupt does not cut it short, and the thread keeps its interrupt. */
    private static void pause(long ms) {
        long until = System.nanoTime() + ms * 1_000_000L;
        boolean interrupted = false;
        for (long left; (left = until - System.nanoTime()) > 0; ) {
            try { Thread.sleep(left / 1_000_000L, (int) (left % 1_000_000L)); } catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private String longName(Path diskDir, String disk) throws IOException {
        String c = toClear.get(disk);
        if (c != null) return c;
        Path nf = diskDir.resolve(nameFileOf(disk));
        byte[] sealed = null;
        for (int look = 0; sealed == null; look++) {
            try { sealed = readNameFile(nf); }
            catch (NoSuchFileException | AccessDeniedException gone) {
                // a move or a removal takes the entry away first and its record after: a listing between the two finds the entry gone too.
                // A make of the name, or a removal that met one, writes the record again just after its entry (madeEntry, dropNameFile): an
                // entry met without it is looked at again, after a short pause, before it is said changed. A record the system refuses as one
                // being removed (beingRemoved) is going the same way; one refused past the pauses is said as the system said it
                if (!Files.exists(diskDir.resolve(disk), LinkOption.NOFOLLOW_LINKS)) return null;
                if (look >= LOOKS.length) {
                    if (gone instanceof AccessDeniedException refused) throw refused;
                    throw new ChangedOnDisk(diskDir.resolve(disk).toString(), "the record of its long name is missing");
                }
                try { Thread.sleep(LOOKS[look]); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); throw new ChangedOnDisk(diskDir.resolve(disk).toString(), "the record of its long name is missing"); }
            }
        }
        Seal.Keys k = keys(diskDir);
        byte[] name = k.openName(sealed);
        if (name == null || !("8" + k.longHash(name)).equals(disk)) throw new ChangedOnDisk(nf.toString(), "the record of a long name was changed outside the library");
        c = new String(name, StandardCharsets.UTF_8);
        toClear.put(disk, c);
        return c;
    }

    /** The SIV and ciphertext a name file holds (one sealed record). */
    byte[] readNameFile(Path nf) throws IOException {
        Seal.Keys k = keys(nf);
        return SealedChannel.untouched(() -> readNameFile(nf, k));   // the layer's own book-keeping: an interrupt of the caller never stops it
    }

    private byte[] readNameFile(Path nf, Seal.Keys k) throws IOException {
        if (Layer.HOOKS != null) Layer.HOOKS.recordStep(nf);   // a test's own refusal, as Windows gives one for a record being removed
        BasicFileAttributes a = Files.readAttributes(nf, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Object lockKey = lockKey(a, nf);
        FileChannel ch = FileChannel.open(nf, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            long len = ch.size();
            long clear = Seal.clearSize(len);
            if (clear <= 0 || clear > Seal.FIRST) throw new ChangedOnDisk(nf.toString(), "the record of a long name was cut or changed");
            ByteBuffer b = ByteBuffer.allocate((int) len);
            while (b.hasRemaining()) if (ch.read(b, b.position()) < 0) throw new ChangedOnDisk(nf.toString(), "the record of a long name was cut");
            byte[] all = b.array(), h = Arrays.copyOf(all, Seal.HEADER);
            String why = k.headerProblem(h, Seal.KIND_NAME);
            if (why != null) throw new ChangedOnDisk(nf.toString(), why);
            byte[] out = new byte[(int) clear];
            if (!Seal.open(k.fileKey(h), h, 0, Arrays.copyOfRange(all, Seal.HEADER, all.length), all.length - Seal.HEADER, out)) throw new ChangedOnDisk(nf.toString(), "the record of a long name was changed outside the library");
            return out;
        } finally { SealedChannel.closeUnderLock(lockKey, ch); }   // as every descriptor the layer closes on a library's file
    }

    /**
     * Before an entry with a long clear name is made in {@code diskDir}: its name file, when not there yet (one record, sealed like any
     * file of the root). True when this call made it (so a failed make can take it away again).
     */
    boolean ensureNameFile(Path diskDir, String clear) throws IOException {
        byte[] nb = Seal.nameBytes(clear);
        if (!Seal.Keys.isLong(clear) || nb == null || nb.length > Seal.NAME_MAX) return false;   // a name the layer refuses has no record
        Seal.Keys k = keys(diskDir);
        String disk = diskName(k, clear);
        Path nf = diskDir.resolve(nameFileOf(disk));
        if (Files.exists(nf, LinkOption.NOFOLLOW_LINKS)) return false;
        byte[] sealed = k.sealName(nb);
        byte[] h = k.newHeader(Seal.KIND_NAME);
        byte[] rec = new byte[Seal.PAGE];
        int n = Seal.seal(k.fileKey(h), h, 0, sealed, 0, sealed.length, rec);
        byte[] file = Seal.concat(h, Arrays.copyOf(rec, n));
        Path tmp = diskDir.resolve(nameFileOf(disk) + ".t" + TEMP + Long.toHexString(TEMPS.incrementAndGet()));   // its own name, whoever else makes this record now
        return SealedChannel.untouched(() -> {   // the layer's own book-keeping: an interrupt of the caller never leaves it half done
            try {
                try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    ByteBuffer b = ByteBuffer.wrap(file);
                    while (b.hasRemaining()) ch.write(b);
                    forced(ch, nf);
                }
                try {
                    return beingRemoved(nf, () -> {   // onto a name another removal holds a moment longer (Windows): once that one has ended
                        try { Files.createLink(nf, tmp); return true; }   // published whole, and never over another process's
                        catch (FileAlreadyExistsException other) { return false; }
                        catch (AccessDeniedException refused) { throw refused; }
                        catch (UnsupportedOperationException | IOException noLinks) { return renamedInto(tmp, nf); }
                    });
                } catch (AccessDeniedException lasting) {
                    return renamedInto(tmp, nf);   // a link refused for good (a volume may answer a hard link with "access denied"): the rename, as on a disk with no links
                }
            } finally { Files.deleteIfExists(tmp); }
        });
    }

    /**
     * A long name's record forced to the disk before it is linked or renamed into place (A-H1): a force of its folder then carries the entry
     * and its name together, so a power cut never leaves a file of the library without its name, whoever wrote it. Said to a test's hook,
     * which checks the order of forces and removals.
     */
    private static void forced(FileChannel ch, Path record) throws IOException {
        ch.force(true);
        if (Layer.HOOKS != null) Layer.HOOKS.event("record forced", record, null);
    }

    /** The record {@code tmp} renamed to its name {@code nf}, never over another's: false when one is there already. */
    private static boolean renamedInto(Path tmp, Path nf) throws IOException {
        try { Files.move(tmp, nf); return true; } catch (FileAlreadyExistsException other) { return false; }
    }

    /**
     * The middle of a record's temporary name: this process's number and a random one. With the count after it, no two makings of a record
     * share a temporary name, in this process (its threads) or in another. The clock and the process's number alone could repeat for two
     * threads making one record at once, on Windows above all, whose clock moves in steps of 100 ns.
     */
    private static final String TEMP = Long.toHexString(ProcessHandle.current().pid()) + "-" + Integer.toHexString(ThreadLocalRandom.current().nextInt()) + "-";
    private static final AtomicLong TEMPS = new AtomicLong();

    /**
     * After an entry with a long clear name is gone from {@code diskDir}: its name file too. A maker of the same name may have made its entry
     * meanwhile, after its own look found this record still there: then the entry is there again, and keeps its record (made again here).
     * With {@link #madeEntry} after every make, no order of a removal and a make leaves an entry without its record, with no lock. Another
     * removal of the record under way (two removals of one name, Windows: {@link #beingRemoved}) is waited for: it is gone once that one ends,
     * and the look at the entry comes after.
     */
    void dropNameFile(Path diskDir, String clear) throws IOException {
        if (!Seal.Keys.isLong(clear)) return;
        String disk = diskName(clear);
        Path nf = diskDir.resolve(nameFileOf(disk));
        beingRemoved(nf, () -> Files.deleteIfExists(nf));
        if (Files.exists(diskDir.resolve(disk), LinkOption.NOFOLLOW_LINKS)) ensureNameFile(diskDir, clear);
    }

    /** After an entry with a long clear name was made in {@code diskDir}: its record, when a removal took it away meanwhile. */
    void madeEntry(Path diskDir, String clear) throws IOException {
        if (Seal.Keys.isLong(clear)) ensureNameFile(diskDir, clear);
    }

    // ---- link targets: names inside the root encrypted one by one, the rest as written ----

    /**
     * Where a link's target starts from: its root when it is absolute; the root of the link's own drive when it has a root and no drive
     * (Windows: "\notes" starts at the root of the drive the link is on); nowhere this layer knows when it names a drive and no root (Windows:
     * "C:notes", from that drive's current folder), so its names are kept as written; else the link's own folder.
     */
    private static Path startOf(Path linkClear, Path target) {
        Path r = target.getRoot();
        if (r == null) return linkClear.toAbsolutePath().normalize().getParent();
        if (target.isAbsolute()) return r;
        String t = r.toString();
        return t.equals("\\") || t.equals("/") ? linkClear.toAbsolutePath().getRoot() : null;
    }

    /** The target to write on disk for a link at {@code linkClear} (absolute, clear) whose clear target is {@code target}. */
    String diskTarget(Path linkClear, Path target) throws IOException {
        Path cur = startOf(linkClear, target);
        StringBuilder out = new StringBuilder(target.getRoot() == null ? "" : target.getRoot().toString());
        String sep = root.getFileSystem().getSeparator();
        boolean first = true;
        for (Path n : target) {
            String name = n.toString(), w;
            if (name.equals(".")) w = name;
            else if (name.equals("..")) { w = name; cur = cur == null ? null : cur.getParent(); }
            else {
                boolean in = cur != null && base(cur) != null;
                w = in ? diskName(name) : name;
                cur = cur == null ? null : cur.resolve(name);
            }
            if (!first) out.append(sep);
            out.append(w);
            first = false;
        }
        return out.toString();
    }

    /** The clear target of a link at {@code linkClear} whose target on disk is {@code disk}. */
    String clearTarget(Path linkClear, Path disk) throws IOException { return clearTarget(linkClear, disk, null); }

    /**
     * As {@link #clearTarget(Path, Path)}; {@code opened}, when given, is asked for a long name in it whose entry is not there in its sealed
     * form, and so has no record to read it by (its folder's clear path, its name on the disk): a conversion finds the entry it opened.
     */
    String clearTarget(Path linkClear, Path disk, BiFunction<Path, String, String> opened) throws IOException {
        Path cur = startOf(linkClear, disk);
        Path curDisk = disk.getRoot() == null ? disk(linkClear.toAbsolutePath().normalize().getParent()) : cur;   // from a root: outside the library, the same names
        StringBuilder out = new StringBuilder(disk.getRoot() == null ? "" : disk.getRoot().toString());
        String sep = root.getFileSystem().getSeparator();
        boolean first = true;
        for (Path n : disk) {
            String name = n.toString(), w;
            if (name.equals(".")) w = name;
            else if (name.equals("..")) { w = name; cur = cur == null ? null : cur.getParent(); curDisk = curDisk == null ? null : curDisk.getParent(); }
            else {
                boolean in = cur != null && base(cur) != null;
                if (in) {
                    w = form(name) == Form.FOREIGN ? null : clearName(curDisk, name);
                    if (w == null && opened != null && form(name) == Form.LONG) w = opened.apply(cur, name);
                    if (w == null) throw new ChangedOnDisk(linkClear.toString(), "the link's target was changed outside the library");
                } else w = name;
                cur = cur == null ? null : cur.resolve(w);
                curDisk = curDisk == null ? null : curDisk.resolve(name);
            }
            if (!first) out.append(sep);
            out.append(w);
            first = false;
        }
        return out.toString();
    }
}
