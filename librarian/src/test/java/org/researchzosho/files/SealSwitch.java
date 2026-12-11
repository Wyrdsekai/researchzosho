package org.researchzosho.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * The test switch that encrypts every root ({@code -Player=encrypted}): strict mode, and the system property {@link #PROPERTY} set for the
 * run (child processes are given the same, as they are the strict folder). It lives in the test sources and is found by the layer through
 * {@link SwitchHooks} on the test class path: the program alone has no way to it, whatever property it is given.
 *
 * <p>Every root's key comes through the program's own roads (stage 3): a root with a record is opened as the program opens one (its key
 * from this process's keys, the account service's store through the run's master key, or the person's key file); a root the switch makes
 * encrypted gets a key of a person's own, written by the program's code as a key file into the run's key folder ({@code keys} in the
 * strict folder), and the program's record. A part of a home gets the home's key: the run's {@code home.key}, or in a library's process
 * the key its service handed it. The run's master key is made by the program's code in the strict folder when first asked for. So a
 * library folder moved or copied as it lies keeps its key, and a file copied from one library into another does not open there.
 */
final class SealSwitch {
    private SealSwitch() { }

    static final String PROPERTY = "researchzosho.layer.encrypted";

    private static volatile Boolean on;

    static boolean on() {
        Boolean o = on;
        if (o == null) { String v = System.getProperty(PROPERTY); on = o = v != null && !v.isBlank(); }
        return o && Strict.on();
    }

    /** The strict folder, which the run shares with the processes it starts. */
    static Path runFolder() { String f = System.getProperty(Strict.PROPERTY); return f == null || f.isBlank() ? null : Path.of(f.strip()); }

    /** The run's key folder: the person's key files of every root the switch made encrypted. */
    static Path keyFolder() { Path r = runFolder(); return r == null ? null : r.resolve("keys"); }

    /** The run's master key, made by the program's own code when first asked for (published whole, so another process reads all of it). */
    static synchronized Path masterKey() {
        Path r = runFolder();
        if (r == null) return null;
        Path f = r.resolve("accounts-master.key");
        if (Files.exists(f)) return f;
        Path tmp = r.resolve("accounts-master.key.t" + Long.toHexString(System.nanoTime() ^ ProcessHandle.current().pid()));
        try {
            MasterKey.make(tmp);
            try { Files.createLink(f, tmp); } catch (FileAlreadyExistsException another) { /* another process of the run made it first */ }
        } catch (IOException e) { throw new IllegalStateException("The run's master key could not be made: " + e.getMessage(), e); }
        finally { try { Files.deleteIfExists(tmp); } catch (IOException ignored) { } }
        return f;
    }

    private static final Map<String, SealedRoot.KeySource> SOURCES = new ConcurrentHashMap<>();

    /** The switch's key source for a root of {@code part}. */
    static SealedRoot.KeySource source(String part) { return SOURCES.computeIfAbsent(part, Source::new); }

    /** The keys of a root under the switch: by its record, made (a key file and a record) when the root folder is there and has none. */
    private static final class Source implements SealedRoot.KeySource {
        final String part;
        Source(String part) { this.part = part; }
        @Override public Seal.Keys keys(Path root) throws IOException { return SealSwitch.keys(root, part, true, false); }
        @Override public boolean switched() { return true; }
        @Override public boolean ownName(String name) { return Keys.ownedName(name); }
        @Override public String part() { return part; }
    }

    /**
     * The keys of a root as its record gives them, and none where it has none: the guard's, for a root another process said it encrypted.
     * The guard never makes a record, so it never takes in by itself what lies in a folder.
     */
    static SealedRoot.KeySource reading(String part) {
        return new SealedRoot.KeySource() {
            @Override public Seal.Keys keys(Path root) throws IOException { return SealSwitch.keys(root, part, false, true); }
            @Override public boolean switched() { return true; }
            @Override public boolean ownName(String name) { return Keys.ownedName(name); }
            @Override public String part() { return part; }
        };
    }

    /**
     * The keys of a root of the switch's: the program's own view ({@code guard} false) finds its key as the program does, and nothing more;
     * the guard's ({@code guard} true) also by the key folders and master key files this process was given, and by the wrapped keys the
     * run's processes reported, and leaves a root whose key was destroyed unread (none: it is unreadable by design).
     */
    private static Seal.Keys keys(Path root, String part, boolean make, boolean guard) throws IOException {
        if (!on()) throw new IllegalStateException("the encryption switch is off");
        RootRecord r = RootRecord.read(root);
        if (guard && r != null && destroyedHere(r.keyIdHex())) return null;
        if (r == null) {
            if (!make || !Files.isDirectory(root)) return null;
            LibraryKey k = Layer.LIBRARY.equals(part) ? newOwnKey() : homeKey();
            Keys.Home h = Keys.home();
            boolean home = !Layer.LIBRARY.equals(part) && h != null && h.key == k;
            if (Keys.record(root, k, home ? h.holder : RootRecord.PERSON, home ? h.id : idOf(k), part)) adopt(root, k.rootKeys(part, 1));
            r = RootRecord.read(root);
            if (r == null) throw new IOException("The record of " + root + " could not be read back.");
        }
        LibraryKey k;
        try { k = Keys.find(r, root, part); }
        catch (KeyProblem p) { if (!guard) throw p; k = seen(r, part); if (k == null) throw p; }
        return k.rootKeys(part, r.scheme());
    }

    /** The guard's other roads to a root's key: the key folders and master key files this process was given, and what the run reported. */
    private static LibraryKey seen(RootRecord r, String part) throws IOException {
        if (r.holder() == RootRecord.PERSON) {
            for (Path folder : SwitchHooks.FOLDERS_SEEN) {
                try { LibraryKey k = new LibraryKey(KeyFile.read(KeyFile.of(folder, r.id()), r.id())); if (r.opensWith(k, part)) return k; }
                catch (IOException none) { /* not this folder's */ }
            }
            return null;
        }
        return reported(r);
    }

    /** The key ids destroyed in this run (their libraries removed for good), as this process and the processes it started said. */
    private static final Set<String> DESTROYED = ConcurrentHashMap.newKeySet();

    static void destroyed(String keyIdHex) {
        DESTROYED.add(keyIdHex);
        Path r = runFolder();
        if (r == null) return;
        try { Files.writeString(r.resolve(SealGuard.said("destroyed-keys-")), keyIdHex + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (IOException | RuntimeException e) { /* this process's guard has it */ }
    }

    private static boolean destroyedHere(String keyIdHex) {
        if (DESTROYED.contains(keyIdHex)) return true;
        Path r = runFolder();
        if (r == null) return false;
        try (Stream<Path> s = Files.list(r)) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("destroyed-keys-") && SealGuard.fromHere(x.getFileName().toString())).toList())
                if (Files.readAllLines(p, StandardCharsets.UTF_8).contains(keyIdHex)) { DESTROYED.add(keyIdHex); return true; }
        } catch (IOException | RuntimeException e) { /* none said */ }
        return false;
    }

    /** The ids of the keys the switch made, by key id. */
    private static final Map<String, String> IDS = new ConcurrentHashMap<>();
    private static String idOf(LibraryKey k) { return IDS.get(k.idHex()); }

    /** A new key of a person's own for a root, written as a key file of the run (an id of the program's form, lib_ and 16 hex digits). */
    private static LibraryKey newOwnKey() throws IOException {
        byte[] b = new byte[8];
        Seal.fill(b, 0, 8);
        String id = "lib_" + HexFormat.of().formatHex(b);
        byte[] lk = new byte[32];
        Seal.fill(lk, 0, 32);
        try {
            KeyFile.write(keyFolder(), id, lk);
            LibraryKey k = new LibraryKey(lk.clone());
            IDS.put(k.idHex(), id);
            return k;
        } finally { Arrays.fill(lk, (byte) 0); }
    }

    /**
     * The key of a part of a home: the one this process's home is encrypted with (its library's, handed over by its service), else the run's
     * {@code home.key}, made when first asked for, and this process's home's key from then on.
     */
    private static synchronized LibraryKey homeKey() throws IOException {
        Keys.Home h = Keys.home();
        if (h != null) return h.key;
        Path f = KeyFile.of(keyFolder(), "home");
        byte[] lk;
        try { lk = KeyFile.read(f, "home"); }
        catch (NoSuchFileException none) {
            lk = new byte[32];
            Seal.fill(lk, 0, 32);
            try { KeyFile.write(keyFolder(), "home", lk); }
            catch (KeyProblem another) { Arrays.fill(lk, (byte) 0); lk = KeyFile.read(f, "home"); }   // another process of the run made it first
        }
        LibraryKey k = new LibraryKey(lk);
        IDS.put(k.idHex(), "home");
        Keys.home(k, RootRecord.PERSON, "home");
        return k;
    }

    // ---- a service's key made in another process: read by its wrapped record and the run's master key ----

    /** A service's key a process of the run made, wrapped, written to the strict folder for the guard of the process that started it. */
    static void reportWrapped(String libraryId, Path masterFile, byte[] wrapped) {
        Path r = runFolder();
        if (r == null) return;
        try { Files.writeString(r.resolve(SealGuard.said("sealed-keys-")), libraryId + "\t" + masterFile.toAbsolutePath().normalize() + "\t" + Base64.getEncoder().encodeToString(wrapped) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
        catch (IOException | RuntimeException e) { /* this process's keys hold it */ }
    }

    /** The key of a service's record the run reported, unwrapped with the run's master key; null when none was reported. */
    private static LibraryKey reported(RootRecord r) throws IOException {
        if (r.holder() != RootRecord.SERVICE || runFolder() == null) return null;
        try (Stream<Path> s = Files.list(runFolder())) {
            for (Path p : s.filter(x -> x.getFileName().toString().startsWith("sealed-keys-")).toList()) {
                for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                    String[] w = line.split("\t");
                    if (w.length != 3 || !w[0].equals(r.id())) continue;
                    byte[] wrapped = Base64.getDecoder().decode(w[2]);
                    if (!r.keyIdHex().equals(MasterKey.keyIdOf(wrapped))) continue;
                    try { return new LibraryKey(MasterKey.read(Path.of(w[1])).unwrap(r.id(), wrapped)); }
                    catch (IOException gone) { /* that master key file is gone, or another one is there now */ }
                }
            }
        }
        return null;
    }

    /**
     * What a folder held before the switch made it a root (a test's fixtures written before the library was opened): taken into the layer, encrypted under its new key, and the clear files
     * removed. The switch's device: stage 4 turns encryption on for a library that has files, with a person's say.
     */
    private static void adopt(Path root, Seal.Keys keys) throws IOException {
        List<Path> clear = new ArrayList<>();
        try (DirectoryStream<Path> d = Files.newDirectoryStream(root)) { for (Path x : d) { String n = x.getFileName().toString(); if (!Keys.ownedName(n) && !ownRoot(x)) clear.add(x); } }
        if (clear.isEmpty()) return;
        SealedProvider p = new SealedProvider(StrictDefaultProvider.platform(), new SealedRoot(root, r -> keys));
        LayerFileSystem fs = new LayerFileSystem(p, p.platform.getFileSystem(URI.create("file:///")), false, root);
        p.fileSystem(fs);
        Path into = new LayerPath(fs, root, false, false);
        for (Path x : clear) take(x, into.resolve(x.getFileName().toString()));
    }

    /** A folder that is a root of the switch's itself (made one before this one was): left as it lies, under its own key. */
    private static boolean ownRoot(Path dir) { return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && isRoot(dir); }

    /**
     * The plain paths the PROGRAM made or wrote round the layer in this process, with its place (SwitchHooks.plainWrite): a path a test
     * wrote last is not here. What the switch takes in from there is the case the device would hide, a program that writes a new library
     * by clear names before it opens it through the layer (unpacking, making, taking: stage 3's): the guard fails the test for it, unless
     * the writer's file is an exit named in layer-outside.txt (a library process a test started says it to the parent's guard). Not seen:
     * a file one process wrote and another took in, and a file written by its text round the layer (java.io, a program, a database),
     * which LayerSourceTest counts in the sources instead.
     */
    static final Map<String, String> WRITTEN = new ConcurrentHashMap<>();

    /** The source files layer-outside.txt names as exits, as it names them ("librarian/Holds.java"). */
    private static volatile Set<String> exits;

    static boolean namedExit(String place) {
        Set<String> e = exits;
        if (e == null) {
            Set<String> out = new HashSet<>();
            String given = System.getProperty("researchzosho.layer.outside");
            Path f = given != null && !given.isBlank() ? Path.of(given) : Path.of("layer-outside.txt");
            try { for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) { String[] w = l.split("\t"); if (w.length >= 2 && w[0].equals("exit")) out.add(w[1]); } }
            catch (IOException none) { /* none named */ }
            exits = e = out;
        }
        String cls = place.substring(0, place.lastIndexOf('.', place.lastIndexOf(':')));
        int inner = cls.indexOf('$');
        if (inner >= 0) cls = cls.substring(0, inner);
        String prefix = "org.researchzosho.";
        return cls.startsWith(prefix) && e.contains(cls.substring(prefix.length()).replace('.', '/') + ".java");
    }

    private static void take(Path clear, Path into) throws IOException {
        BasicFileAttributes a = Files.readAttributes(clear, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String by = WRITTEN.remove(clear.toAbsolutePath().normalize().toString());
        if (by != null && !namedExit(by)) SealGuard.takenIn(clear + ": made by the program round the layer at " + by + " before the library was opened through it, and taken in by the test switch");
        if (a.isSymbolicLink()) Files.createSymbolicLink(into, Files.readSymbolicLink(clear));
        else if (a.isDirectory()) {
            try { Files.createDirectory(into); } catch (FileAlreadyExistsException there) { /* made by the layer meanwhile */ }
            List<Path> in = new ArrayList<>();
            try (DirectoryStream<Path> d = Files.newDirectoryStream(clear)) { for (Path x : d) in.add(x); }
            for (Path x : in) if (!ownRoot(x)) take(x, into.resolve(x.getFileName().toString()));
        } else if (a.isRegularFile()) {
            try (InputStream i = Files.newInputStream(clear); OutputStream o = Files.newOutputStream(into, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) { i.transferTo(o); }
            Files.setLastModifiedTime(into, a.lastModifiedTime());
        } else return;   // a socket or the like: left as it lies
        if (a.isDirectory()) { try (DirectoryStream<Path> d = Files.newDirectoryStream(clear)) { if (d.iterator().hasNext()) return; } }   // a root inside it was left as it lies
        Files.delete(clear);
    }

    /**
     * Under the switch, the root a folder is to be a root inside of: a root the switch encrypted that holds it (in this process, or by its
     * record), so that a library's folder inside another's is a folder of that one, under its key; null when none holds it.
     */
    static Path outer(Path platformAt) {
        Path in = Layer.within(platformAt);
        if (in instanceof LayerPath l && l.fs.provider instanceof SealedProvider sp && sp.sealed.switched) return in;
        for (Path a = platformAt.getParent(); a != null; a = a.getParent()) {
            if (isRoot(a)) { Path root = Layer.wrap(a); return root.resolve(a.relativize(platformAt).toString()); }
        }
        return null;
    }

    /** Whether a folder is an encrypted root (it holds a record): the switch's, or one the program made by its own road. */
    static boolean isRoot(Path platformDir) { return Files.isRegularFile(platformDir.resolve(RootRecord.NAME), LinkOption.NOFOLLOW_LINKS); }

    /**
     * Under the switch, a named exit served through its root's layer: the path through the root it lies in, when that root is wrapped in
     * this process or holds a record; null when it lies in no encrypted root.
     */
    static Path through(Path p) {
        Path at = Layer.platform(p).toAbsolutePath().normalize();
        Path in = Layer.within(at);
        if (Layer.wrapped(in)) return in;
        for (Path a = at; a != null; a = a.getParent()) {
            if (isRoot(a)) { Path root = Layer.wrap(a); return a.equals(at) ? root : root.resolve(a.relativize(at).toString()); }
        }
        return null;
    }
}
