package org.researchzosho.files;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Where an encrypted root's key comes from in this process (stage 3). A root's record ({@link RootRecord}) names its key; the key is
 * looked for, in order, among the keys this process holds already (handed to it, made by it, or found before), by the program's finders
 * (an account service's store, through its master key), and in the person's key folder. A key not found, or not the one the record
 * names, is a {@link KeyProblem} in a plain sentence; nothing of the root is read or written then.
 *
 * <p>Since stage 4a the program opens an encrypted root whose key it finds, and makes keys where the program decides (an account service's
 * setting accounts_encryption; the commands of its master key). The tests' switch ({@link LayerHooks}) is one more input of that decision,
 * and its own roads: every root encrypted under a run's key.
 */
public final class Keys {
    private Keys() { }

    /** A finder of the program's: the key a record names when it is this finder's to give, else null. */
    public interface Finder { LibraryKey find(RootRecord record, Path root) throws IOException; }

    private static final Map<String, LibraryKey> HELD = new ConcurrentHashMap<>();
    /** The id of the key found for each record's id (a library's): what this process lets go of when it removes that library ({@link #letGoOf}). */
    private static final Map<String, String> KEY_OF = new ConcurrentHashMap<>();
    private static final List<Finder> FINDERS = new CopyOnWriteArrayList<>();
    private static volatile Supplier<Path> personFolder;
    private static volatile Home home;

    /** The key the parts of this process's home are encrypted with, who holds it and under which id. Not a record: it holds a key. */
    static final class Home {
        final LibraryKey key; final int holder; final String id;
        Home(LibraryKey key, int holder, String id) { this.key = key; this.holder = holder; this.id = id; }
        @Override public String toString() { return "the home's key, " + id; }
    }

    /** 32 new random bytes for a key, from the layer's randomness (the tests' fixed one for a known answer). The caller zeroes them. */
    public static byte[] newKeyBytes() { byte[] b = new byte[32]; Seal.fill(b, 0, 32); return b; }

    /** A key this process holds from now on (handed over, made, or read from a key file). */
    public static void hold(LibraryKey k) { HELD.put(k.idHex(), k); }

    /**
     * A key this process lets go of (its library was removed): not held, and every root of this process opened under it forgets it, with the
     * records it had opened. Another process that held it (a node, the service on another machine, the library's own process) keeps its
     * copy in memory until it restarts.
     */
    public static void letGo(String keyIdHex) {
        if (keyIdHex == null) return;
        HELD.remove(keyIdHex);
        KEY_OF.values().removeIf(keyIdHex::equals);
        Home h = home;
        if (h != null && h.key.idHex().equals(keyIdHex)) home = null;
        Layer.forget(keyIdHex);
    }

    /**
     * The key this process found for the library {@code id} let go of, when it found one ({@link #letGo}): a removal whose key's row another
     * process deleted first still leaves no copy of it here.
     */
    public static void letGoOf(String id) { if (id != null) letGo(KEY_OF.get(id)); }

    /** Whether this process's home is encrypted (a library's process given its key, or a person's home key held). */
    public static boolean homeHeld() { return home != null || Layer.HOOKS != null && Layer.HOOKS.homeEncrypted(); }

    /** The key with this id, when this process holds it. */
    static LibraryKey held(String keyIdHex) { return HELD.get(keyIdHex); }

    public static void finder(Finder f) { FINDERS.add(f); }
    public static void noFinder(Finder f) { FINDERS.remove(f); }

    /** Where the person's key files are: the program says (its settings folder's {@code keys}), the tests' switch for its run. */
    public static void personFolder(Supplier<Path> where) { personFolder = where; }

    /** Where the person's key files are when nothing else says: the program's settings folder's {@code keys}, as the program sets it up. */
    public static void personFolderDefault(Supplier<Path> where) { personFolderDefault = where; }
    private static volatile Supplier<Path> personFolderDefault;

    /**
     * The person's key folder now: the one named by {@link #personFolder(Supplier)}, else under the tests' switch the run's, else the
     * program's settings folder's {@code keys}; null when nothing names one.
     */
    public static Path personFolder() {
        Supplier<Path> s = personFolder;
        if (s != null) return s.get();
        if (Layer.HOOKS != null) { Path run = Layer.HOOKS.keyFolder(); if (run != null) return run; }
        s = personFolderDefault;
        return s == null ? null : s.get();
    }

    /** The key this process's home's parts ({@code recalls}, {@code prefs}, ...) are encrypted with, held by {@code holder} as {@code id}. */
    public static void home(LibraryKey k, int holder, String id) { hold(k); home = k == null ? null : new Home(k, holder, id); }

    /** Whether new parts of this process's home are encrypted. */
    static Home home() { return home; }

    /** Forgets the home's key (a test's). */
    public static void noHome() { home = null; }

    // ---- what the tests' switch adds to the program's decisions ----

    /** Whether the tests' switch makes every new library encrypted (-Player=encrypted): false in the program alone, whatever it is given. */
    public static boolean switchEncryptsNew() { return Layer.HOOKS != null && Layer.HOOKS.encryptNew(); }

    /** The master key's file a run of the tests uses when no setting names one; null outside the tests. */
    public static Path runMasterKey() { return Layer.HOOKS == null ? null : Layer.HOOKS.masterKeyFile(); }

    /** A service's key made for a library, wrapped under the master key in {@code masterFile}: said to the tests' switch, whose guard reads the root by it. */
    public static void wrapped(String libraryId, Path masterFile, byte[] wrapped) { if (Layer.HOOKS != null) Layer.HOOKS.keyWrapped(libraryId, masterFile, wrapped); }

    /** A library's key destroyed: let go here, and said to the tests' switch, whose guard leaves its roots unread from now on. */
    public static void destroyed(String keyIdHex) {
        if (keyIdHex == null) return;
        letGo(keyIdHex);
        if (Layer.HOOKS != null) Layer.HOOKS.keyDestroyed(keyIdHex);
    }

    // ---- finding the key a record names ----

    /** The key {@code record} at {@code root} names, for the root of {@code part}: found and checked, or a plain sentence. */
    static LibraryKey find(RootRecord record, Path root, String part) throws IOException {
        LibraryKey k = HELD.get(record.keyIdHex());
        if (k == null) for (Finder f : FINDERS) { k = f.find(record, root); if (k != null) break; }
        Path file = null;
        if (k == null && record.holder() == RootRecord.PERSON) {
            Path folder = personFolder();
            if (folder != null) {
                file = KeyFile.of(folder, record.id());
                try { k = new LibraryKey(KeyFile.readIn(folder, record.id())); }
                catch (NoSuchFileException none) { k = null; }
            }
        }
        if (k == null) throw missing(record, root, file);
        if (!record.opensWith(k, part)) throw wrong(record, root, file);
        hold(k);
        KEY_OF.put(record.id(), k.idHex());
        return k;
    }

    private static KeyProblem missing(RootRecord r, Path root, Path file) {
        if (r.holder() == RootRecord.SERVICE) return new KeyProblem("The library " + r.id() + " at " + root + " is encrypted, and no account service here keeps its key (it was removed, or the folder belongs to another service), so nothing in it was read.");
        String what = r.id().equals("home") ? "The folder at " + root + " holds your own content and is encrypted" : "The library at " + root + " is encrypted";
        return new KeyProblem(what + ", and its key is not on this computer" + (file == null ? "" : ": it belongs at " + file) + ". Put back that file (from the copy you keep of it); without it nothing in the folder can be read.");
    }

    private static KeyProblem wrong(RootRecord r, Path root, Path file) {
        if (r.holder() == RootRecord.SERVICE) return new KeyProblem("The key the account service has for the library " + r.id() + " does not open its folder at " + root + ": the folder belongs to another library, or its record was changed. Nothing in it was read.");
        return new KeyProblem("The key " + (file == null ? "found" : "at " + file) + " does not open the folder at " + root + ": it is another key, or one of the two was changed. Put back the right key file; nothing in the folder was read.");
    }

    // ---- records, made and changed: for a key that exists (made, handed over, read); a record makes no key ----

    /**
     * {@code key}'s record for the root {@code root} (a path of the platform) of {@code part}, written when it has none. True when written
     * here; false when one was there already, which must then be {@code key}'s (else a {@link KeyProblem}: two keys for one folder).
     */
    public static boolean record(Path root, LibraryKey key, int holder, String id, String part) throws IOException {
        Path at = Layer.platform(root);
        Files.createDirectories(at);
        if (RootRecord.writeNew(at, RootRecord.make(key, holder, id, part))) { hold(key); KEY_OF.put(id, key.idHex()); return true; }
        RootRecord there = RootRecord.read(at);
        if (there == null || !there.opensWith(key, part)) throw new KeyProblem("The folder at " + at + " holds the record of another key; it was left as it is.");
        hold(key);
        KEY_OF.put(id, key.idHex());
        return false;
    }

    /** The record of {@code root} (a path of the platform) rewritten for another holder of the same key ({@code key}), under {@code id}. */
    public static void rehold(Path root, LibraryKey key, int holder, String id, String part) throws IOException {
        Path at = Layer.platform(root);
        RootRecord there = RootRecord.read(at);
        if (there == null || !there.opensWith(key, part)) throw new KeyProblem("The folder at " + at + " does not hold the record of this key; it was left as it is.");
        RootRecord.replace(at, RootRecord.make(key, holder, id, part));
        KEY_OF.put(id, key.idHex());
    }

    /** The record of the encrypted root {@code root} (a path of the platform); null for a plain folder. */
    public static RootRecord recordOf(Path root) throws IOException { return RootRecord.read(Layer.platform(root)); }

    /** The key {@code root}'s record names, found as an encrypted root's would be (its library's, for the part "library"). */
    public static LibraryKey keyOf(Path root, String part) throws IOException {
        RootRecord r = recordOf(root);
        if (r == null) return null;
        return find(r, Layer.platform(root), part);
    }

    /** Whether a folder holds nothing yet but what a desktop drops into folders by itself (a new root may be made encrypted then). */
    static boolean empty(Path folder) throws IOException {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return true;
        try (DirectoryStream<Path> d = Files.newDirectoryStream(folder)) {
            for (Path x : d) if (!SealedProvider.dropping(x.getFileName().toString())) return false;
        }
        return true;
    }

    // ---- the source of a recorded root's keys ----

    /** How a new root of a part gets its record, when this process may make one there (the home's key, the tests' switch); null: none. */
    interface Maker { LibraryKey make(Path root, String part) throws IOException; }

    /**
     * The keys of a root with a record (or one this process makes encrypted): read from its record when first needed, found by {@link #find},
     * and read again when the folder is made again (another library, another key). A root not there yet has none.
     */
    static final class RecordSource implements SealedRoot.KeySource {
        final String part; final Maker maker;
        RecordSource(String part, Maker maker) { this.part = part; this.maker = maker; }

        @Override public Seal.Keys keys(Path root) throws IOException {
            RootRecord r = RootRecord.read(root);
            if (r == null) {
                if (!Files.isDirectory(root)) return null;
                LibraryKey made = maker == null ? null : maker.make(root, part);
                if (made == null) throw new KeyProblem("The folder at " + root + " was an encrypted one and holds no record of its key now; nothing in it was read or written.");
                r = RootRecord.read(root);
                if (r == null) throw new KeyProblem("The record of the encrypted folder at " + root + " could not be written.");
            }
            LibraryKey k = find(r, root, part);
            return k.rootKeys(part, r.scheme());
        }

        @Override public boolean followsFolder() { return true; }
        @Override public boolean ownName(String name) { return ownedName(name); }
        @Override public String part() { return part; }
    }

    /**
     * The mark of a folder being encrypted or opened in place (reserved for the conversion of a library that has files): a folder that holds
     * it is not opened, plain or encrypted, until the conversion has finished ({@link KeyProblem#CONVERTING}).
     */
    public static final String CONVERTING = "researchzosho-converting";

    /** The record's name, the conversion's mark, and the name of either being written: the key source's own at a root, not the library's. */
    static boolean ownedName(String name) {
        return name.equals(RootRecord.NAME) || name.startsWith(RootRecord.NAME + ".t") || name.equals(CONVERTING) || name.startsWith(CONVERTING + ".t");
    }

    /** The maker of the parts of this process's home: a new, empty part gets the home's key's record. */
    static final Maker HOME_MAKER = (root, part) -> {
        Home h = home;
        if (h == null || !empty(root)) return null;
        record(root, h.key, h.holder, h.id, part);
        return h.key;
    };
}
