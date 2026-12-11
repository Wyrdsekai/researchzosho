package org.researchzosho.files;

import java.io.IOException;
import java.nio.file.Path;

/**
 * What only the tests may add to the file layer: the switch that encrypts every root ({@code -Player=encrypted}), the routing of a
 * test's own paths, fixed nonces for the format's known answer. Found once, by {@link java.util.ServiceLoader}, among the classes on the
 * class path: the program's own jar holds no implementation, so with the program alone there is none, and no setting, property or
 * command line reaches any of this. A library process a test starts runs on the test's class path, and finds the same.
 */
interface LayerHooks {
    /** The key source for a root of {@code part} the layer wraps (every root, under the switch); null for a root the switch leaves to the program. */
    SealedRoot.KeySource keySource(String part);

    /** Under the switch, the folder of the person's key files of this run; null: the program's own (its settings folder's {@code keys}). */
    Path keyFolder();

    /** Under the switch, the master key file of this run, made when first asked for; null: the program's own setting and default. */
    Path masterKeyFile();

    /** Whether a new library (an account's, one unpacked from an archive) is made encrypted: the switch's word, a setting's in stage 4. */
    boolean encryptNew();

    /** A service's key made for a library, wrapped (never the key itself), under the master key in {@code masterFile}: the switch's guard reads that library's root by it. */
    void keyWrapped(String libraryId, Path masterFile, byte[] wrapped);

    /** Whether this process's home is encrypted whatever it has opened so far: under the switch, every process's is. */
    boolean homeEncrypted();

    /** A library's key destroyed (its library removed for good): its roots are unreadable from now on, which the switch's guard knows. */
    void keyDestroyed(String keyIdHex);

    /** A root the switch encrypted has been made (the guard looks at it after each test). */
    void wrapped(Path platformRoot, SealedRoot sealed);

    /** Under the switch, the path of a folder inside a root the switch encrypted, through that root; null when it lies in none. */
    Path outer(Path platformAt);

    /** Under the switch, a named exit served through its root's layer; null when it lies in no encrypted root. */
    Path exit(Path p);

    /** Under the switch, a test's own plain path inside an encrypted root, as the layer's path; null for every other. */
    Path route(LayerProvider plain, Path p);

    /** A test's own source of the nonces and file ids (the format's known answer); null for the system's. */
    Seal.Randomness randomness();

    /** A test's hook in the middle of a write, between the layer's lock and the records' write. */
    void midWrite();

    /**
     * A test's hook before each step of the layer's on a long name's record (a read of it, its removal, its publishing): a test refuses it
     * there as Windows refuses a record another thread or process is removing.
     */
    void recordStep(Path record) throws IOException;

    /** A file, folder or link made or written by a plain path round any layer (the plain world's write roads), as the platform's path. */
    void plainWrite(Path platformPath);

    /** Before each change a conversion makes on the disk ({@link Conversion}): a test's hook may stop it there, as a kill would. */
    default void converting(String step) { }

    /**
     * What a conversion did on the disk ({@link Conversion}), for a test that checks the ORDER of forces and removals: {@code forced} a file,
     * {@code forced folder}, {@code record forced} (a long name's record, by the layer), {@code moved} (from, to), {@code copy} (a source and
     * its other form), {@code removed}; each a path on the disk, {@code q} the second where there is one.
     */
    default void event(String what, Path p, Path q) { }

    /** A test's own answer to how a disk folds names (1: capital letters, 2: the form of accented letters, 3: both, 0: none); -1: the disk is asked. */
    default int folds() { return -1; }

    /** A test's own room on the disk of {@code at} for a conversion's look; -1: the disk is asked. */
    default long freeSpace(Path at) { return -1; }

    /** A test's own kind of the disk that holds {@code at} (as its file store names it); null: the disk's own. */
    default String storeKind(Path at) { return null; }

    /** Whether a test has the conversion's removal or move of {@code file} refused as Windows refuses one a program holds open. */
    default boolean held(Path file) { return false; }
}
