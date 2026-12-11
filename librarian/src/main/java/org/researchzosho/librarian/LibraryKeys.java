package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.LibraryKey;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.RootRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The keys of encrypted libraries, as the program keeps them (stage 3). Under an account service each library's key is wrapped under the
 * service's master key and kept in the service's store ({@code library_keys}); the master key is a file of its own on each machine that
 * runs libraries, never in the store and never handed to a library. A person's own library has its key in a file of the person's key
 * folder ({@code keys/} in the settings folder). A library's folder says it is encrypted, and with which key, by its record
 * ({@link RootRecord}).
 *
 * <p>What "destroyed" means: at a library's final removal its row is deleted first, then its folder, its copy and what was set aside for it,
 * as they lie. The live store then holds no key for it, and the process that removed it lets go of its own copy at once. Every other
 * process of the service that worked on the library (a node, the service on another machine, the library's own process) keeps the key in
 * its memory until it restarts. A copy of the store made before the removal still holds the wrapped key, which the master key opens; an
 * operator who must promise erasure makes a new master key after the removal ({@link #rotate}) and destroys every copy of the old one.
 *
 * <p>A library's key is made where the service decides ({@link Encryption}); the master key by {@code accounts master-key new}, and a new one
 * by {@code accounts master-key rotate} (MasterKeyCommand), while every process reads both by their ids meanwhile ({@link #ring}).
 */
final class LibraryKeys {
    private LibraryKeys() { }

    /** The setting that names the master key's file; unset: {@code accounts-master.key} in this program's home. */
    static final String MASTER = "RESEARCHZOSHO_ACCOUNTS_MASTER_KEY_FILE";

    static { Keys.personFolderDefault(() -> Config.home().resolve("keys")); }

    /** Makes sure the file layer knows where a person's key files are (this class's first use does it). */
    static void install() { }

    // ---- the master keys of this machine: the service's, a rotation's new one, a rotation's old one ----

    /** The master key's file on this machine: the setting's, else (a run of the tests) the run's, else {@code accounts-master.key} in this program's home. */
    static Path masterFile() {
        String set = Config.get(MASTER);
        if (set != null && !set.isBlank()) return Path.of(set.strip()).toAbsolutePath().normalize();
        Path run = Keys.runMasterKey();
        if (run != null) return run.toAbsolutePath().normalize();
        return Config.home().resolve("accounts-master.key").toAbsolutePath().normalize();
    }

    /** Where a rotation's new master key lies until the rotation ends: beside the master key's file, with {@code .new}. */
    static Path nextFile() { Path f = masterFile(); return f.resolveSibling(f.getFileName() + ".new"); }

    /** Where the master key a rotation replaced lies once it ends, until whoever runs the service destroys it: {@code .old}. */
    static Path oldFile() { Path f = masterFile(); return f.resolveSibling(f.getFileName() + ".old"); }

    /** The file's identity now (its place, size and time): a key read is used again while the file is the same. */
    private static String seen(Path f) {
        try {
            BasicFileAttributes a = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            String who = "";   // its mode and owner too: a file put right (chmod 600) is read again at once, and one opened to others is refused at once
            try { PosixFileAttributes p = Files.readAttributes(f, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS); who = PosixFilePermissions.toString(p.permissions()) + "|" + p.owner().getName(); }
            catch (UnsupportedOperationException notPosix) {
                try { AclFileAttributeView v = Files.getFileAttributeView(f, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS); if (v != null) who = v.getOwner().getName() + "|" + v.getAcl(); }
                catch (UnsupportedOperationException none) { /* neither */ }
            }
            return f + "|" + a.size() + "|" + a.lastModifiedTime().toMillis() + "|" + a.fileKey() + "|" + who;
        }
        catch (IOException none) { return f + "|none"; }
    }

    /** One master key file as last read: its key (null: no file), or what was wrong with it, while the file is the same. */
    private record Read(String seen, MasterKey key, KeyProblem problem) { }
    private static final Map<Path, Read> READ = new ConcurrentHashMap<>();

    /** The master key in {@code f}: null when no file is there; read again when the file changed. */
    private static MasterKey in(Path f) throws IOException {
        String now = seen(f);
        Read r = READ.get(f);
        if (r == null || !r.seen().equals(now)) {
            try { r = new Read(now, MasterKey.read(f), null); }
            catch (NoSuchFileException none) { r = new Read(now, null, null); }
            catch (KeyProblem p) { r = new Read(now, null, p); }
            READ.put(f, r);
        }
        if (r.problem() != null) throw new KeyProblem(r.problem().getMessage());
        return r.key();
    }

    /** The master key's file must lie outside the accounts' folder, where a copy of the libraries would carry it. */
    private static void outside(Path f) throws KeyProblem {
        Path root = AccountService.root().toAbsolutePath().normalize();
        if (f.startsWith(root)) throw new KeyProblem("The master key's file must lie outside the accounts' folder (" + root + "), where a copy of the libraries would carry it; set accounts_master_key_file to a place outside it.");
    }

    /**
     * The master keys this machine reads, by their ids: its file's (whose problem is said), and a rotation's new and old ones when they are
     * there (whose problems are said when a key that is not found is asked for). In the order of the files.
     */
    static synchronized Map<String, MasterKey> ring() throws IOException {
        Path f = masterFile();
        outside(f);
        Map<String, MasterKey> out = new LinkedHashMap<>();
        MasterKey m = in(f);
        if (m != null) out.put(m.idHex(), m);
        for (Path other : List.of(nextFile(), oldFile())) {
            try { MasterKey k = in(other); if (k != null) out.putIfAbsent(k.idHex(), k); }
            catch (KeyProblem p) { /* said when its key is asked for and not found */ }
        }
        return out;
    }

    /** The ids of the master keys this machine reads, comma-separated ("" for none): what a node says with its heartbeat. */
    static String ringIds() { try { return String.join(",", ring().keySet()); } catch (IOException e) { return ""; } }

    /**
     * The master key with the id {@code id} on this machine, for the library called {@code title}: in its file, or a rotation's new or old
     * one. Not here: a sentence that says where it belongs.
     */
    static MasterKey master(String title, String id) throws IOException {
        Map<String, MasterKey> ring = ring();
        MasterKey m = ring.get(id);
        if (m != null) return m;
        for (Path other : List.of(nextFile(), oldFile())) in(other);   // a rotation's file that cannot be read: said
        Path f = masterFile();
        if (ring.isEmpty()) throw new KeyProblem("The library \"" + title + "\" is encrypted, and its key is kept under this service's master key, which is not at " + f + " on this machine. Put that file back there (from the copy you keep of it, or from the service's machine); the library opens at its next request.");
        throw new KeyProblem("The master key at " + f + " (id " + String.join(", ", ring.keySet()) + ") is not the one the key of the library \"" + title + "\" was kept under (that one has the id " + id + "). Put back the master key with that id; nothing was changed.");
    }

    /**
     * The master key new keys are wrapped under: the one the service's store names as current, which is this machine's file's the first time
     * (the store has none yet), for the library called {@code title}. Not here: a sentence for a library being made.
     */
    static MasterKey current(AccountStore store, String title, String act) throws IOException {
        String id = store.master("current");
        Map<String, MasterKey> ring = ring();
        if (id == null) {
            MasterKey mine = in(masterFile());
            if (mine == null) throw notMade(title, null, act);
            id = store.masterFirst(mine.idHex());
            ring = ring();
        }
        MasterKey m = ring.get(id);
        if (m == null) throw notMade(title, id, act);
        return m;
    }

    /** {@code act}: what was not done, "made" or "taken in". */
    private static KeyProblem notMade(String title, String id, String act) {
        Path f = masterFile();
        String lead = act.equals("made") ? "The library \"" + title + "\" was not made: its key is kept under" : "The library \"" + title + "\" is encrypted, and its key is to be kept under";
        if (id == null) return new KeyProblem(lead + " this service's master key, which is not at " + f + ". Make it with: researchzosho accounts master-key new");
        return new KeyProblem(lead + " the service's master key (id " + id + "), which is not on this machine, at " + f + " or " + nextFile().getFileName() + " beside it. Copy it there from the service's machine.");
    }

    /** Forgets the master keys read, so the next use reads their files again (a test's). */
    static synchronized void forget() { READ.clear(); }

    /**
     * {@code keyBytes} (left as they are) kept as the library {@code id}'s key in the store, wrapped under the service's current master key;
     * wrapped again under the new one when a rotation switched in between. True when this call wrote the row; false when the library has one
     * already (another process made it a moment ago), which is then its key.
     */
    static boolean keep(AccountStore store, String id, String title, String act, byte[] keyBytes) throws IOException {
        for (int tries = 0; ; tries++) {
            MasterKey m = current(store, title, act);
            byte[] wrapped = m.wrap(id, keyBytes);
            try {
                boolean wrote = store.addLibraryKey(id, wrapped, m.idHex());
                if (wrote) Keys.wrapped(id, masterFile(), wrapped);
                return wrote;
            } catch (AccountStore.MasterNotCurrent switched) { if (tries >= 3) throw switched; }   // a rotation switched meanwhile: under the new one
            finally { Arrays.fill(wrapped, (byte) 0); }
        }
    }

    // ---- a library's key in the store ----

    private static String title(AccountStore store, String id) {
        try { AccountStore.Library l = store.library(id); return l == null || l.title().isBlank() ? id : l.title(); } catch (IOException e) { return id; }
    }

    /** Whether the library is encrypted: the store keeps a key for it. */
    static boolean encrypted(AccountStore store, String id) throws IOException { return store.libraryKey(id) != null; }

    /**
     * The library's key unwrapped: its 32 bytes, which the caller zeroes as soon as it has handed them on. A master key that is not the
     * one it was kept under is said, and nothing is changed: the right file put back opens it again.
     */
    static byte[] unwrapped(AccountStore store, String id) throws IOException {
        AccountStore.WrappedKey w = store.libraryKey(id);
        String title = title(store, id);
        if (w == null) throw new KeyProblem("The account service's store holds no key for the library \"" + title + "\": it was removed, or its folder belongs to another service. Its files cannot be read.");
        byte[] wrapped = w.wrapped();
        String under = MasterKey.masterIdOf(wrapped);
        MasterKey m = master(title, under == null ? w.master() : under);
        return m.unwrap(id, wrapped);
    }

    /** {@link #unwrapped}, also for a library opened again in place, whose key is kept for what was copied while it was encrypted. */
    static byte[] unwrappedKept(AccountStore store, String id) throws IOException {
        AccountStore.WrappedKey w = store.libraryKeyKept(id);
        if (w == null) return unwrapped(store, id);
        String under = MasterKey.masterIdOf(w.wrapped());
        return master(title(store, id), under == null ? w.master() : under).unwrap(id, w.wrapped());
    }

    /** The library's key, as this process holds it from now on. */
    static LibraryKey key(AccountStore store, String id) throws IOException {
        LibraryKey k = new LibraryKey(unwrappedKept(store, id));
        Keys.hold(k);
        return k;
    }

    /** How an encrypted root of this store's is found its key: a service's record whose key the store keeps. Null for any other. */
    static Keys.Finder finder(AccountStore store) {
        return (record, root) -> {
            if (record.holder() != RootRecord.SERVICE) return null;
            AccountStore.WrappedKey w;
            try { w = store.libraryKeyKept(record.id()); } catch (IOException closed) { return null; }   // a store closed meanwhile: not this one's; a key kept when its library was opened again still reads its copies
            if (w == null || !record.keyIdHex().equals(MasterKey.keyIdOf(w.wrapped()))) return null;
            return key(store, record.id());
        };
    }

    /**
     * A new library's key, encrypted from its birth, made before any of its files. Its 32 random bytes are wrapped under the master key and
     * written into the store FIRST; then its record into the library's folder ({@code library}, made here when it is not there). Of two
     * processes making it at once the store keeps one row, and both write that key's record: never two keys for one library. A crash
     * between the row and the record leaves a row whose folder has none: the library's start writes it while the folder is empty
     * ({@link #ready}), and refuses a folder that has files.
     */
    static LibraryKey make(AccountStore store, String id, String title, Path library) throws IOException { return made(store, id, title, library).key(); }

    /** A key made for a library by {@link #make}, and whether this call wrote its row (false: another process made it a moment ago). */
    record Made(LibraryKey key, boolean wrote) { }

    /** {@link #make}, saying whether this call wrote the row: only such a row is this call's to take away again. */
    static Made made(AccountStore store, String id, String title, Path library) throws IOException {
        current(store, title, "made");   // the master key is here, or nothing is made
        byte[] lk = Keys.newKeyBytes();
        try {
            boolean wrote = keep(store, id, title, "made", lk);
            if (!wrote) { Arrays.fill(lk, (byte) 0); lk = unwrapped(store, id); }   // another process made it a moment ago: that one is the library's
            LibraryKey k = new LibraryKey(lk.clone());
            Keys.record(library, k, RootRecord.SERVICE, id, Layer.LIBRARY);
            return new Made(k, wrote);
        } finally { Arrays.fill(lk, (byte) 0); }
    }

    /**
     * Before an encrypted library's start: its folder's record names the key the store keeps for it, and the master key here is the one it
     * was kept under. A folder with no record while it is still empty gets it (a crash between the row and the record); a record of the same
     * key that still names a person as its holder says the service now (a take in that stopped between the two); one with files and no
     * record, or with another key's record, is not started, and nothing is changed. A plain library: nothing to do. A record's temporary file
     * that a crash left at the folder's top is cleared first, whatever else is so.
     */
    static void ready(AccountStore store, AccountStore.Library lib, Path library) throws IOException {
        AccountStore.WrappedKey w = store.libraryKey(lib.id());
        RootRecord r = Keys.recordOf(library);
        if (w == null) {
            if (r != null) throw new KeyProblem("The library \"" + lib.title() + "\" is encrypted (its folder at " + library + " holds the file " + RootRecord.NAME + ", which says so), and the account service's store holds no key for it, so it is not started: it was removed, or the folder belongs to another service. If the folder is not an encrypted library, that file is not one this program wrote: move it out of the folder. Nothing else was changed.");
            return;
        }
        boolean empty = clearLeftovers(library);
        if (r == null) {
            if (!empty) throw new KeyProblem("The library \"" + lib.title() + "\" is encrypted, and its folder at " + library + " holds files and not the file " + RootRecord.NAME + " that says which key opens them, so it is not started. Put that file back from a copy of the folder. Nothing was changed.");
            Keys.record(library, key(store, lib.id()), RootRecord.SERVICE, lib.id(), Layer.LIBRARY);
            return;
        }
        if (!r.keyIdHex().equals(MasterKey.keyIdOf(w.wrapped())))
            throw new KeyProblem("The folder of the library \"" + lib.title() + "\" at " + library + " is encrypted under another key than the one the account service keeps for it, so it is not started. Nothing was changed.");
        if (r.holder() != RootRecord.SERVICE || !r.id().equals(lib.id())) {   // the same key, its record still a person's: a take in that stopped between the two
            Keys.rehold(library, key(store, lib.id()), RootRecord.SERVICE, lib.id(), Layer.LIBRARY);
            return;
        }
        byte[] lk = unwrapped(store, lib.id());   // the master key here is the right one: said now, before anything starts
        Arrays.fill(lk, (byte) 0);
    }

    /**
     * A record's temporary files at the top of {@code library}, left there by a crash inside its writing, removed (as they lie). Whether the
     * folder then holds nothing else (or is not there).
     */
    private static boolean clearLeftovers(Path library) throws IOException {
        boolean empty = true;
        try (var s = Files.list(Layer.asItLies(library))) {
            for (Path x : s.toList()) {
                if (RootRecord.leftover(x.getFileName().toString())) Files.deleteIfExists(x);
                else if (!x.getFileName().toString().equals(RootRecord.NAME)) empty = false;
            }
        } catch (NoSuchFileException none) { /* not there yet: empty */ }
        return empty;
    }

    /** What a person is told when their library cannot be opened for its key: whoever runs the service is told why, in the log. */
    static final String CANNOT_OPEN = "This library cannot be opened right now; whoever runs this service has been told why.";

    /**
     * A library's start that cannot be made for its key (the master key absent or another one, its record not its key's): the sentence for
     * whoever runs the service goes to the log once, and the person is told {@link #CANNOT_OPEN}, with no path of the service's machine in it.
     */
    static IOException cannotOpen(AccountStore.Library lib, KeyProblem p) {
        String key = lib.id() + "|" + p.getMessage();
        if (SAID.add(key)) LOG.warn("{}", p.getMessage());
        return new IOException(CANNOT_OPEN);
    }

    private static final Set<String> SAID = ConcurrentHashMap.newKeySet();
    private static final Logger LOG = LoggerFactory.getLogger(LibraryKeys.class);

    /** The 40 bytes that hand the library's key to its process: the caller writes them once and zeroes them. */
    static byte[] handOver(AccountStore store, String id) throws IOException {
        byte[] lk = unwrapped(store, id);
        try { return KeyFile.handOver(lk); } finally { Arrays.fill(lk, (byte) 0); }
    }

    /**
     * The library's key destroyed, at its final removal and before its folder goes: its row deleted from the store (in SQLite overwritten
     * where it lay, the write-ahead log cut, or that cut OWED to the next sweep while another program reads the store), and this process lets
     * go of its own copy at once, also when another process deleted the row first. Other processes that held it keep theirs until they
     * restart ({@link Keys#letGo}). What was done: no row, deleted, or deleted with the cut owed.
     */
    static AccountStore.KeyDeleted destroy(AccountStore store, String id) throws IOException {
        AccountStore.WrappedKey w = store.libraryKey(id);
        if (w == null) { Keys.letGoOf(id); return AccountStore.KeyDeleted.NONE; }
        AccountStore.KeyDeleted done = store.deleteLibraryKey(id);
        Keys.destroyed(MasterKey.keyIdOf(w.wrapped()));
        Keys.letGoOf(id);
        return done;
    }

    /** What the answer of a removal adds when its key's deletion owes the cut of the store's log ("" when it does not). */
    static String owedSentence(AccountStore.KeyDeleted d) {
        return d != AccountStore.KeyDeleted.OWED ? "" : "Its key is deleted from the account store. Another program was reading the store at that moment, so the store's log keeps the key's old bytes until the service's next sweep clears them.";
    }

    /**
     * Every library's key kept under the master key {@code from} wrapped again under {@code to}, until none is left under {@code from} (a
     * library made meanwhile under it is wrapped again too). The keys themselves do not change, so no library's file is touched; each row
     * names the master key it is under, so every process opens each row meanwhile. The libraries whose keys could not be wrapped again (their
     * row does not open under {@code from}) are left as they are and given back, by id; how many were wrapped again goes into {@code done[0]}.
     */
    static List<String> rotate(AccountStore store, MasterKey from, MasterKey to, int[] done) throws IOException {
        Set<String> failed = new TreeSet<>();
        while (true) {
            boolean any = false;
            for (AccountStore.WrappedKey w : store.libraryKeys()) {
                byte[] wrapped = w.wrapped();
                if (!from.wrapped(wrapped) || failed.contains(w.library())) continue;
                byte[] lk;
                try { lk = from.unwrap(w.library(), wrapped); }
                catch (KeyProblem p) { failed.add(w.library()); LOG.warn("The key of the library {} was not wrapped again: {}", w.library(), p.getMessage()); continue; }
                try { if (store.rewrapLibraryKey(w.library(), from.idHex(), to.wrap(w.library(), lk), to.idHex())) { done[0]++; any = true; } }
                finally { Arrays.fill(lk, (byte) 0); }
            }
            if (!any) return new ArrayList<>(failed);
        }
    }

    // ---- a person's own libraries: their key files ----

    /** The person's key folder: {@code keys} in the settings folder (a run of the tests: the run's). */
    static Path personFolder() { return Keys.personFolder(); }

    /**
     * A library of a person's own made encrypted from its birth, before any of its files: its key file written into their key folder FIRST
     * (never over one that is there), then its record into {@code library}, and the folder put on the settings folder's list of the libraries
     * this install encrypted, which the way back to an older version reads. Only while the person's setting encryption is on (or under the
     * tests' switch).
     */
    static LibraryKey makeOwn(Path library, String id) throws IOException {
        if (!Encryption.forPerson()) throw new KeyProblem("A library of a person's own is made encrypted only while the setting encryption is on: the library at " + library + " was not made encrypted.");
        byte[] lk = Keys.newKeyBytes();
        try {
            KeyFile.write(personFolder(), id, lk);
            LibraryKey k = new LibraryKey(lk.clone());
            Keys.record(library, k, RootRecord.PERSON, id, Layer.LIBRARY);
            PersonEncryption.remember(library, true);
            return k;
        } finally { Arrays.fill(lk, (byte) 0); }
    }

    /**
     * The key of a person's own settings folder's content ({@code keys/home.key}), made when there is none, and held as the home's key: new
     * parts of the home ({@code recalls}, {@code prefs}, ...) are encrypted from then on. Only where a person's library is made encrypted (in
     * this version: under the tests' switch alone).
     */
    static LibraryKey ownHome() throws IOException {
        if (!Encryption.forPerson()) throw new KeyProblem("A person's own settings folder is not made encrypted in this version: nothing was made encrypted.");
        Path f = KeyFile.of(personFolder(), "home");
        byte[] lk;
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) lk = KeyFile.readIn(personFolder(), "home");
        else { lk = Keys.newKeyBytes(); try { KeyFile.write(personFolder(), "home", lk); } catch (IOException e) { Arrays.fill(lk, (byte) 0); throw e; } }
        LibraryKey k = new LibraryKey(lk);
        Keys.home(k, RootRecord.PERSON, "home");
        return k;
    }

    /**
     * What a person is told when a key file goes with a library across to someone else's keeping (a library taken in by a service, or one
     * a service lets go of): the file and the folder together are all it takes to read the library.
     */
    static String keyFileSentence(Path file) {
        return "Its key is in " + file + ". That file and the library's folder together are all it takes to read the library: keep the file where only you can read it, and a copy of it somewhere else; without it the library cannot be read.";
    }
}
