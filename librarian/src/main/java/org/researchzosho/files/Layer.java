package org.researchzosho.files;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The file layer a library's files are kept through: where a library gets its root, and the few helpers for the places where a path of
 * the layer and a plain path have to meet. Generic: it knows folders and paths, not libraries.
 *
 * <p>A root is given to {@link #root}: as it is today, a plain path comes back, and nothing is in the way. When a layer is asked for (in
 * this version only strict mode, the tests', {@link Strict}; later, encryption), a path of a {@link LayerFileSystem} comes back, and
 * every path resolved from it is the layer's: {@code Files.readString}, {@code newInputStream}, a move, a listing go through the layer
 * with no change where they are called. What steps out of it (the old file API, a path turned into text and back, a comparison with a
 * plain path, a program outside the process) goes through the helpers here and in {@link PlainCopies} and {@link JsonFiles}.
 */
public final class Layer {
    private Layer() { }

    private static final Map<Path, LayerFileSystem> LAYERS = new ConcurrentHashMap<>();

    /** What only the tests add (the switch, the routing, fixed nonces): found on the class path, none in the program alone ({@link LayerHooks}). */
    static final LayerHooks HOOKS = ServiceLoader.load(LayerHooks.class, Layer.class.getClassLoader()).findFirst().orElse(null);

    /** The part a library's own root is (the key of its root is derived for it). */
    public static final String LIBRARY = "library";

    /**
     * The root to work in for the library folder {@code given}: through the layer when one is asked for, else {@code given} itself. A folder
     * that holds a record ({@link RootRecord}) is an encrypted library: through the encrypting layer, its key found as {@link Keys} says;
     * without its key every look into it says so in a sentence and nothing in it is read or written.
     */
    public static Path root(Path given) { return root(given, LIBRARY); }

    /**
     * The root of a part of a home ({@code recalls}, {@code prefs}, {@code dna}, {@code shelf}, {@code spellings}, the video recall's
     * {@code frames}, the videos' {@code captions}, {@code thumbs} and {@code storyboards}): the person's own content, kept in their settings
     * folder, or in a library's home under a service. As {@link #root};
     * besides, a new part (not there, or empty) of a process that holds its home's key ({@link Keys#home}) is made encrypted.
     */
    public static Path part(Path given, String part) { return root(given, part); }

    static Path root(Path given, String part) {
        if (given == null || given instanceof LayerPath l && !l.fs.plain) return given;
        Path at = platform(given).toAbsolutePath().normalize();
        Look look = look(at);
        if (look.converting) return wrap(given, new SealedRoot.Lost(KeyProblem.CONVERTING.replace("{0}", String.valueOf(at))));   // half one form, half the other: neither
        if (look.lost != null) return wrap(given, new SealedRoot.Lost(KeyProblem.RECORD_LOST.replace("{0}", String.valueOf(at)).replace("{1}", look.lost)));   // never plain, on any road
        SealedRoot.KeySource switched = HOOKS == null ? null : HOOKS.keySource(part);
        if (switched != null) return wrap(given, switched);   // the tests' switch: every root encrypted, a recorded one by the real road
        if (look.record) return wrap(given, new Keys.RecordSource(part, null));
        try { if (!LIBRARY.equals(part) && Keys.home() != null && Keys.empty(at)) return wrap(given, new Keys.RecordSource(part, Keys.HOME_MAKER)); }
        catch (IOException unreadable) { /* looked at again when it is opened */ }
        return Strict.on() ? wrap(given, null) : given;
    }

    /**
     * What one look at a root's folder found: its record; or, with none, a file the layer wrote (the record lost: that file); or neither. And
     * whether it holds the conversion's mark ({@link Keys#CONVERTING}).
     */
    record Look(boolean record, String lost, boolean converting) {
        Look(boolean record, String lost) { this(record, lost, false); }
    }

    /** How many clear names a look reads before it takes the folder for plain and only asks for the record by its name. */
    static final int CLEAR_NAMES = 64;
    /** How many names in the layer's form a look examines, how deep into a folder of that form, and how many names in all it reads there. */
    static final int EXAMINED = 8, DEPTH = 3, INSIDE = 32;

    /**
     * A root's folder looked at once, by one listing in place of the one look for its record that the plain road made before. The listing
     * stops at the record, or after {@link #CLEAR_NAMES} clear names (then the record is asked for by its name). A name in the layer's form
     * is not evidence by itself (a plain library may hold a file named with 28 lowercase letters, a hex id with no 0, 1, 8 or 9): the record
     * is asked for by its name, and with none, what the name names is looked at: a file must begin with a header the layer wrote (its magic,
     * its suite, its kind, its length; no key needed), a folder is looked into, a few levels and a few dozen names, for the first such file
     * under a name of that form. Found: the record is lost, and that file is named. Not found: the folder is plain, as before. A plain
     * folder with no name of that form costs the one listing.
     */
    static Look look(Path at) {
        int clear = 0, examined = 0;
        Boolean record = null;
        try (DirectoryStream<Path> d = Files.newDirectoryStream(at)) {
            for (Path x : d) {
                String n = x.getFileName().toString();
                if (n.equals(RootRecord.NAME)) return new Look(true, null, converting(at));
                if (n.equals(Keys.CONVERTING)) return new Look(false, null, true);
                if (Keys.ownedName(n) || SealedProvider.dropping(n)) continue;
                if (SealedRoot.form(n) != SealedRoot.Form.FOREIGN) {
                    if (record == null && (record = RootRecord.in(at))) return new Look(true, null, converting(at));
                    if (examined++ >= EXAMINED) continue;
                    String sealed = sealedUnder(x, n, DEPTH, new int[]{INSIDE});
                    if (sealed != null) return new Look(false, sealed, converting(at));   // a conversion's mark is said whatever the listing's order
                    continue;
                }
                if (++clear >= CLEAR_NAMES) break;
            }
        } catch (NoSuchFileException | NotDirectoryException none) { return new Look(false, null); }
        catch (IOException unreadable) { return new Look(RootRecord.in(at), null, converting(at)); }   // looked at again when it is opened
        if (record == null && clear >= CLEAR_NAMES) return new Look(RootRecord.in(at), null, converting(at));
        return new Look(false, null);
    }

    /** Whether a folder holds the conversion's mark (asked by its name, where the one listing did not read every name). */
    private static boolean converting(Path at) { return Files.exists(at.resolve(Keys.CONVERTING), LinkOption.NOFOLLOW_LINKS); }

    /**
     * The first file under {@code x} (named {@code rel} from the root) that the layer wrote, looked for by names in its form only: {@code x}
     * itself when it is such a file, else, for a folder, down {@code depth} levels and {@code budget[0]} names in all. Null when there is none.
     */
    private static String sealedUnder(Path x, String rel, int depth, int[] budget) {
        try {
            BasicFileAttributes a = Files.readAttributes(x, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (a.isRegularFile()) {
                byte[] head = new byte[16];
                int n = 0;
                try (InputStream in = Files.newInputStream(x, LinkOption.NOFOLLOW_LINKS)) { for (int r; n < 16 && (r = in.read(head, n, 16 - n)) > 0; ) n += r; }
                return n == 16 && Seal.sealedHeader(head, a.size()) ? rel : null;
            }
            if (!a.isDirectory() || depth <= 0) return null;
            try (DirectoryStream<Path> d = Files.newDirectoryStream(x)) {
                for (Path y : d) {
                    if (budget[0]-- <= 0) return null;
                    String n = y.getFileName().toString();
                    if (SealedRoot.form(n) == SealedRoot.Form.FOREIGN) continue;
                    String found = sealedUnder(y, rel + "/" + n, depth - 1, budget);
                    if (found != null) return found;
                }
            }
        } catch (IOException | RuntimeException unreadable) { /* not evidence */ }
        return null;
    }

    /**
     * {@code given} refused in {@code sentence}: every look into it says the sentence, and nothing in it is read or written (a library a
     * conversion holds, seen by another process of the program).
     */
    public static Path refused(Path given, String sentence) { return wrap(given, new SealedRoot.Lost(sentence)); }

    /**
     * The root for a single FILE (a setting of the person's kept as one file): as {@link #root}, but never encrypted, under the test switch
     * either. Replacing such a file writes its temporary file beside it, outside any layer, which would be a clear copy of what is
     * encrypted: the two such files (the search tally, the record sources) stay clear in this version (layer-outside.txt).
     */
    public static Path fileRoot(Path given) {
        if (given == null || given instanceof LayerPath l && !l.fs.plain) return given;
        if (!Strict.on()) return given;
        return wrap(given, null);
    }

    /** {@code given} through the layer, whatever is asked for (a test of the layer's own); encrypted under the tests' switch (only with {@link LayerHooks}). */
    public static Path wrap(Path given) { return wrap(given, HOOKS == null ? null : HOOKS.keySource(LIBRARY)); }

    /**
     * {@code given} through a layer with {@code keys}, an encrypting one when they are given. The program alone admits a root's record and the
     * key it names, and the refusing sources ({@link SealedRoot#admitted}); any other source is the tests' ({@link LayerHooks}), refused otherwise.
     */
    static Path wrap(Path given, SealedRoot.KeySource keys) {
        if (keys != null && !SealedRoot.admitted(keys) && HOOKS == null) throw new IllegalStateException("An encrypted root is opened only by its record and the key it names.");
        if (given instanceof LayerPath l && !l.fs.plain) return given;
        Path p = platform(given), at = p.toAbsolutePath().normalize();
        if (keys != null && keys.switched() && !LAYERS.containsKey(at)) {   // under the switch, a folder inside a root it encrypted is a folder of that root, under its key
            Path outer = HOOKS.outer(at);
            if (outer != null) return outer;
        }
        // a root known before as another kind (plain, and now with a record; encrypted, and now made again plain; refused, and now with its
        // record back; opened, and now with its record gone) is that kind now
        LayerFileSystem fs = LAYERS.compute(at, (k, was) -> {
            if (was == null) return layer(k, keys);
            SealedRoot.KeySource before = was.provider instanceof SealedProvider s ? s.sealed.source() : null;
            boolean same = (before != null) == (keys != null) && (before == keys || !SealedRoot.refusing(before) && !SealedRoot.refusing(keys));
            return same ? was : layer(k, keys);
        });
        Strict.root(at);
        fs.real();   // known by its real place too, when it is there
        return new LayerPath(fs, p, false, false);
    }

    private static LayerFileSystem layer(Path k, SealedRoot.KeySource keys) {
        SealedRoot sealed = keys == null ? null : new SealedRoot(k, keys);
        LayerProvider provider = sealed == null ? new LayerProvider(StrictDefaultProvider.platform()) : new SealedProvider(StrictDefaultProvider.platform(), sealed);
        FileSystem platform = provider.platform.getFileSystem(URI.create("file:///"));
        LayerFileSystem f = new LayerFileSystem(provider, platform, false, k);
        provider.fileSystem(f);
        if (sealed != null && keys.switched()) HOOKS.wrapped(k, sealed);
        return f;
    }

    /**
     * A root opened back to plain in place ({@link Conversion}): this process forgets its encrypting layer, by the root's name and by its real
     * place, and the keys it had loaded for it, so a path named under it is plain from now on.
     */
    static void letGoRoot(Path at, String keyIdHex) {
        LayerFileSystem fs = LAYERS.get(at);
        if (fs == null) return;
        if (fs.provider instanceof SealedProvider s && keyIdHex != null) s.sealed.forget(keyIdHex);
        LAYERS.entrySet().removeIf(e -> e.getValue() == fs);
    }

    /**
     * A root this process opened, forgotten: the next look at it reads its form afresh (a long-lived process that stepped aside while the
     * root was encrypted or opened in place, StepAside).
     */
    public static void forgetRoot(Path folder) { letGoRoot(platform(folder).toAbsolutePath().normalize(), null); }

    /** Every root of this process opened under the library key {@code keyIdHex} forgets it (Keys.letGo). */
    static void forget(String keyIdHex) {
        for (LayerFileSystem fs : LAYERS.values()) if (fs.provider instanceof SealedProvider s) s.sealed.forget(keyIdHex);
    }

    /**
     * Whether this process has an encrypted library's or home part's root open (its key loaded, its folder there): the program's own log, a
     * clear file, keeps no person's words then unless the setting says keep (LogWords).
     */
    public static boolean anyEncryptedOpen() { return SealedRoot.anyOpen(); }

    /** Whether {@code p} is a path of an encrypting layer. */
    static boolean sealed(Path p) { return p instanceof LayerPath l && l.fs.provider instanceof SealedProvider; }

    /**
     * Whether {@code p} is a path of an encrypted library's or home part's root, or of something under one: its names and its bytes on the
     * disk are sealed (an act on it as it lies copies them so; a vault, a clear view of it, is not made).
     */
    public static boolean encrypted(Path p) { return sealed(p); }

    /**
     * How many files and folders of the encrypted root that {@code p} is a path of a plain folder on this system could not hold under their
     * names, and one of them by its path on disk from the root: asked before an encrypted library is made plain. On Windows: a name its paths
     * refuse ({@code < > : " / \ | ? *}, a control character), a name it keeps for a device (CON, PRN, AUX, NUL, COM0-9, LPT0-9, alone or
     * before an extension), a name that ends in a dot or a space. On Linux and macOS: none. A folder counts once, for what is in it. The
     * names on disk are walked; no file of the library's is read, nothing is written, and no clear name is in the answer. None for a plain
     * path.
     */
    public static NotHeldPlain notHeldPlain(Path p) throws IOException {
        Boolean asked = ANSWER_AS_WINDOWS;
        return p instanceof LayerPath l && l.fs.provider instanceof SealedProvider s ? s.sealed.notHeldPlain(asked != null ? asked : Seal.WINDOWS) : new NotHeldPlain(0, null);
    }

    /** A test's own: {@link #notHeldPlain} answered as on Windows (true) on any system; null: as this system. The smallest seam for a conversion's test (stage 4b). */
    static volatile Boolean ANSWER_AS_WINDOWS;

    /** What {@link #notHeldPlain} answers: how many, and one of them by its path on disk from the root (null when none). */
    public record NotHeldPlain(int count, String oneOnDisk) {}

    /**
     * For a program that takes a path's real place and then opens files by it (Lucene's FSDirectory, a tool that reads a folder): that
     * real place when {@code p} is a path of an encrypted library and its real place lies outside the library (a link out of it on the
     * way), else null. An encrypted library does not follow such a link ({@link LinkOutOfTheLibrary}), and what lies beyond it is not to
     * be opened by its real path either, which would read or write the library's content in the clear outside it.
     */
    public static Path outsideItsLibrary(Path p) {
        if (!sealed(p)) return null;
        Path real;
        try { real = p.toRealPath(); } catch (IOException | SecurityException notThere) { return null; }
        return sealed(real) ? null : real;
    }

    /**
     * The repair primitive: a file of an encrypted root whose LAST record is torn (a disk that tore a write when the power went) cut back
     * to the end of the last record that checks; the most clear bytes that may have been lost. Refused when a record before the last does
     * not check. No command calls it yet.
     */
    static long cutTornEnd(Path file) throws IOException {
        if (!(file instanceof LayerPath l) || !(l.fs.provider instanceof SealedProvider s)) throw new IllegalArgumentException("not a file of an encrypted root: " + file);
        return s.cutTornEnd(file);
    }

    /** A layer's root known by a second name, its real place: {@link #within} and strict mode find the library by either. */
    static void alsoAt(Path real, LayerFileSystem fs) {
        LAYERS.putIfAbsent(real, fs);
        Strict.root(real);
    }

    /** A path of the platform as a path of the plain world (what a path of the layer becomes when it leaves its root). */
    static Path plainWorld(Path platformPath) { return StrictDefaultProvider.installed() ? StrictDefaultProvider.plain(platformPath) : platformPath; }

    /**
     * The same place as a plain path, for code that works BESIDE a library: the folder its root is in, a folder next to it (the backups'
     * and the vault's defaults). Nothing of the library is read through it; a file inside the root named through it is a plain path
     * inside a library, which strict mode refuses. Named in layer-outside.txt.
     */
    public static Path besideRoot(Path root) { return root == null ? null : plainWorld(platform(root)); }

    /**
     * The path a text names (a path kept in a record or a cache as its absolute text, where no library is at hand to read it against):
     * through the layer when it lies under a root this process works through the layer, else the plain path.
     */
    public static Path path(String text) { return within(Path.of(text)); }

    /** {@code p} through the layer when it lies under a root this process works through the layer (a folder a record or a person named), else {@code p}. */
    public static Path within(Path plain) {
        if (plain == null || LAYERS.isEmpty() || wrapped(plain)) return plain;
        Path p = platform(plain).toAbsolutePath().normalize();
        for (Path a = p; a != null; a = a.getParent()) {
            LayerFileSystem fs = LAYERS.get(a);
            if (fs != null) return fs.wrap(p);
        }
        return plain;
    }

    /** {@code p} through {@code root}'s layer when it lies under the root's place (a path a caller named by its text), else {@code p} itself. */
    public static Path through(Path root, Path p) {
        if (root == null || p == null || !wrapped(root)) return p;
        Path in = inside(root, platform(p).toAbsolutePath().normalize());
        return in != null ? in : p;
    }

    /** {@code a} (absolute, normalized) as a path under {@code root} when it lies there by the root's name or by its real place, else null. */
    private static Path inside(Path root, Path a) {
        Path r = platform(root).toAbsolutePath().normalize();
        if (a.startsWith(r)) return a.equals(r) ? root : root.resolve(r.relativize(a).toString());
        if (!wrapped(root)) return null;   // a plain root: the plain path names the same file whichever name it was written by
        Path real;
        try { real = r.toRealPath(); } catch (IOException | SecurityException notThere) { return null; }
        if (real.equals(r) || !a.startsWith(real)) return null;
        return a.equals(real) ? root : root.resolve(real.relativize(a).toString());
    }

    /** Whether {@code p} is a path of the layer (not plain). */
    public static boolean wrapped(Path p) { return p instanceof LayerPath l && !l.fs.plain; }

    /** The path on the platform's own file system, for this package. */
    static Path platform(Path p) { return p instanceof LayerPath l ? l.d : p; }

    /**
     * The same folder or file as a plain path, given to ONE act on it as it lies on the disk: a copy, a move, a measure, a removal, a
     * listing. What a listing of it gives is the act's too; a name looked up inside a library's root from it is not (that is an
     * {@link #exit}). Said where it is done, so each such act can be found.
     */
    public static Path asItLies(Path p) {
        if (p == null) return null;
        Path d = platform(p);
        return StrictDefaultProvider.installed() ? StrictDefaultProvider.asItLies(d) : d;
    }

    /**
     * A named exit from the layer: code that reads or writes what a file of a library holds, or finds one by its clear name, as it lies
     * on the disk, round any layer (the service's acts on a library that stage 3 does with the library's key). The same file as a plain
     * path; each such place is named in layer-outside.txt with its reason, and LayerSourceTest counts them.
     */
    public static Path exit(Path p) {
        if (p == null) return null;
        if (HOOKS != null) { Path in = HOOKS.exit(p); if (in != null) return in; }   // the tests' switch serves an exit through its root's layer
        Path d = platform(p);
        return StrictDefaultProvider.installed() ? StrictDefaultProvider.exit(d) : d;
    }

    /**
     * A named exit for a file a program opens by its text (SQLite), and every look at that file: the same file as a plain path, as
     * {@link #exit} gives, and never through the layer, under the test switch that encrypts every root either (no layer can be under a
     * program that opens by text): the one clear file the switch's guard allows, until stage 3 decides how such a file is kept.
     */
    public static Path textExit(Path p) {
        if (p == null) return null;
        Path d = platform(p);
        return StrictDefaultProvider.installed() ? StrictDefaultProvider.byText(d) : d;
    }

    /**
     * A file of a library read as it lies, round the layer, by an act on its folder (the copy pass, a move, a backup). On Linux and macOS a
     * process lets go every lock it holds on a file when it closes any descriptor of that file, the layer's own among them; this
     * descriptor is closed the way the layer closes its own, never while another thread of this process holds the layer's lock on that
     * file. {@code options}: {@code NOFOLLOW_LINKS} to refuse a link.
     */
    public static AsItLies readAsItLies(Path file, LinkOption... options) throws IOException {
        Path d = platform(file);
        BasicFileAttributes a = d.getFileSystem().supportedFileAttributeViews().contains("posix") ? Files.readAttributes(d, PosixFileAttributes.class, options)
                : Files.readAttributes(d, BasicFileAttributes.class, options);   // the one look it makes, with the file's mode where the disk keeps one
        Set<OpenOption> o = new HashSet<>(List.of(options));
        o.add(StandardOpenOption.READ);
        return closingUnderLock(FileChannel.open(d, o), lockKey(a, d), a instanceof PosixFileAttributes p ? p.permissions() : null);
    }

    /**
     * A file read as it lies, with the mode its file has on the disk (null where the disk keeps none): a copy of it is made with that mode,
     * as the platform's own copy makes one. Its descriptor is closed as the layer closes its own.
     */
    public static final class AsItLies extends FilterInputStream {
        private final SeekableByteChannel ch;
        private final Object fileKey;
        private final Set<PosixFilePermission> mode;
        private boolean closed;

        private AsItLies(SeekableByteChannel ch, Object fileKey, Set<PosixFilePermission> mode) { super(Channels.newInputStream(ch)); this.ch = ch; this.fileKey = fileKey; this.mode = mode; }

        /** The file's mode on the disk; null where the disk keeps none. */
        public Set<PosixFilePermission> mode() { return mode; }

        @Override public void close() throws IOException { if (closed) return; closed = true; SealedChannel.closeUnderLock(fileKey, ch); }
    }

    /** The same for a channel the act opened itself (through an open folder), on the file whose key the platform gave; with its mode, or null. */
    public static AsItLies closingUnderLock(SeekableByteChannel ch, Object fileKey, Set<PosixFilePermission> mode) { return new AsItLies(ch, fileKey, mode); }

    /** {@link #closingUnderLock(SeekableByteChannel, Object, Set)} with no mode. */
    public static AsItLies closingUnderLock(SeekableByteChannel ch, Object fileKey) { return new AsItLies(ch, fileKey, null); }

    /** The key the layer's lock on a file is taken under: the platform's key of the file, else its place. */
    public static Object lockKey(BasicFileAttributes a, Path p) { return a.fileKey() != null ? a.fileKey() : platform(p).toAbsolutePath().normalize().toString(); }

    /** Whether two paths name the same place, whichever world each is of (names only; no file is looked at). */
    public static boolean same(Path a, Path b) {
        if (a == null || b == null) return a == b;
        return platform(a).toAbsolutePath().normalize().equals(platform(b).toAbsolutePath().normalize());
    }

    /** Whether {@code p} is {@code folder} or lies under it, whichever world each is of (names only). */
    public static boolean under(Path p, Path folder) {
        if (p == null || folder == null) return false;
        return platform(p).toAbsolutePath().normalize().startsWith(platform(folder).toAbsolutePath().normalize());
    }

    /**
     * The text a record keeps for {@code p}: its absolute place, byte for byte what the released versions write, since a version a person
     * goes back to ({@code update back}) reads it with {@code Path.of} and resumes the work there. {@link #kept} reads this form and a form
     * relative to the root alike; writing the relative form waits until no version that reads {@code Path.of(text)} can come back.
     * {@code root} names the library the record belongs to.
     */
    public static String keep(Path root, Path p) {
        return platform(p).toAbsolutePath().normalize().toString();
    }

    /**
     * A path a record kept: an absolute one that lies under the root, by its name or its real place (what {@link #keep} writes, and every
     * released version) through the root; a relative one under {@code root} too; any other absolute one as the plain path it names.
     */
    public static Path kept(Path root, String text) {
        if (text == null || text.isBlank()) return null;
        Path t = platform(root).getFileSystem().getPath(text);
        if (!t.isAbsolute()) return root.resolve(text);
        Path in = inside(root, t.normalize());
        return in != null ? in : Path.of(text);
    }
}
