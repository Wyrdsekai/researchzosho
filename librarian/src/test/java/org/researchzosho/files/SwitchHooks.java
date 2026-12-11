package org.researchzosho.files;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The tests' additions to the file layer ({@link LayerHooks}), found by the layer on the test class path (META-INF/services): the switch
 * that encrypts every root ({@link SealSwitch}, {@code -Player=encrypted}), the routing of a test's own paths through it, the guard's
 * roots, and the seams of the layer's own tests: a root under a key the test gives, fixed nonces, an interrupt in the middle of a write.
 * The program's jar holds none of this.
 */
public final class SwitchHooks implements LayerHooks {
    /** A test's own source of the nonces and file ids (the format's known answer); null for the system's. */
    static volatile Seal.Randomness randomness;
    /** A test's hook in the middle of a write. */
    static volatile Runnable midWrite;
    /** A test's hook before each step of the layer's on a long name's record: it may refuse the step as Windows refuses a record being removed. */
    static volatile RecordStep recordStep;

    /** A step on a long name's record, seen by a test. */
    @FunctionalInterface interface RecordStep { void at(Path record) throws IOException; }

    /** {@code given} through an encrypting layer under {@code key} (32 bytes): a test of the layer gives a root its key. */
    static Path seal(Path given, byte[] key) { return Layer.wrap(given, SealedRoot.fixed(key, 1)); }

    @Override public SealedRoot.KeySource keySource(String part) { return SealSwitch.on() ? SealSwitch.source(part) : null; }

    /**
     * The key folders and master key files this process was given (a test's own among them, said by {@link #seen}): the switch's guard,
     * which runs after a test has let go of its own, reads the roots made under them by them.
     */
    static final Set<Path> FOLDERS_SEEN = ConcurrentHashMap.newKeySet(), MASTERS_SEEN = ConcurrentHashMap.newKeySet();

    @Override public Path keyFolder() {
        Path out = SealSwitch.on() ? SealSwitch.keyFolder() : null;
        if (out != null) FOLDERS_SEEN.add(out);
        return out;
    }

    @Override public Path masterKeyFile() {
        Path out = SealSwitch.on() ? SealSwitch.masterKey() : null;
        if (out != null) MASTERS_SEEN.add(out.toAbsolutePath().normalize());
        return out;
    }

    /** A person's key folder a test names (the program's own road, Keys.personFolder), seen by the switch's guard as the folders it is given. */
    public static void seen(Path folder) { if (folder != null) FOLDERS_SEEN.add(folder); }

    /** A master key file a test names (the setting accounts_master_key_file), seen by the switch's guard. */
    public static void seenMaster(Path file) { if (file != null) MASTERS_SEEN.add(file.toAbsolutePath().normalize()); }

    @Override public boolean encryptNew() { return SealSwitch.on(); }

    @Override public boolean homeEncrypted() { return SealSwitch.on(); }

    @Override public void keyWrapped(String libraryId, Path masterFile, byte[] wrapped) { if (SealSwitch.on()) SealSwitch.reportWrapped(libraryId, masterFile, wrapped); }

    @Override public void keyDestroyed(String keyIdHex) { if (SealSwitch.on()) SealSwitch.destroyed(keyIdHex); }

    @Override public void wrapped(Path platformRoot, SealedRoot sealed) { SealGuard.track(platformRoot, sealed); }

    @Override public Path outer(Path platformAt) { return SealSwitch.on() ? SealSwitch.outer(platformAt) : null; }

    @Override public Path exit(Path p) { return SealSwitch.on() ? SealSwitch.through(p) : null; }

    /**
     * Under the switch, a test stands for the person, who sees a library through the layer: whatever plain path a test's own code uses inside
     * a root the switch encrypted (its own, or one the program gave it, an act's or an exit's among them) writes and reads as the library
     * does, and the program a test hands its path to works through the layer as on its own root. The program's own act and exit paths, and
     * the test framework's own (a test's folder removed after it), see the disk; the program's own plain path inside a root is a step out,
     * as ever.
     */
    @Override public Path route(LayerProvider plain, Path p) {
        if (!SealSwitch.on() || !(p instanceof LayerPath l)) return null;
        Class<?> c = Strict.caller();
        if (c == null) return null;
        if (!Strict.test(c) && (!l.testMade || l.asItLies || l.exit)) return null;
        Path in = SealSwitch.through(l.d);
        if (!(in instanceof LayerPath w) || !(w.fs.provider instanceof SealedProvider s) || !s.sealed.switched) return null;
        return in;
    }

    @Override public Seal.Randomness randomness() { return randomness; }

    @Override public void midWrite() { Runnable r = midWrite; if (r != null) r.run(); }

    /** A test's hook before each change a conversion makes (it may throw there, as a kill would). */
    public static volatile Consumer<String> converting;
    /** A test's answer to how a disk folds names (as LayerHooks.folds), -1 for the disk's own. */
    static volatile int folds = -1;
    /** A test's room on a disk for a conversion's look, -1 for the disk's own. */
    static volatile long free = -1;

    @Override public void converting(String step) { Consumer<String> c = converting; if (c != null) c.accept(step); }

    @Override public int folds() { return folds; }

    /** What a test hears of a conversion's acts on the disk, in order (LayerHooks.event); null: nothing. */
    public interface Events { void on(String what, Path p, Path q); }
    public static volatile Events events;

    @Override public void event(String what, Path p, Path q) { Events e = events; if (e != null) e.on(what, p, q); }

    @Override public long freeSpace(Path at) { return free; }

    /** A test's kind of the disk that holds a library (as its file store names it); null: the disk's own. */
    static volatile String storeKind;

    @Override public String storeKind(Path at) { return storeKind; }

    /** A test's refusal of a conversion's removal or move of a file, as Windows refuses one a program holds open; null: none. */
    static volatile Predicate<Path> held;

    @Override public boolean held(Path file) { Predicate<Path> h = held; return h != null && h.test(file); }

    @Override public void recordStep(Path record) throws IOException { RecordStep s = recordStep; if (s != null) s.at(record); }

    /**
     * Under the switch, who made or wrote a plain path round the layer: the program's place is kept for the path (a test's write forgets
     * it), so that what the switch takes into a new root's layer is known for what it is (SealSwitch.take): a test's fixtures, the
     * device's own case, or the program's own write round the layer, which the guard reports.
     */
    @Override public void plainWrite(Path platformPath) {
        if (!SealSwitch.on()) return;
        String at = platformPath.toAbsolutePath().normalize().toString();
        StackWalker.StackFrame f = Strict.callerFrame();
        if (f == null || Strict.test(f.getDeclaringClass())) SealSwitch.WRITTEN.remove(at);
        else SealSwitch.WRITTEN.put(at, f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber());
    }
}
