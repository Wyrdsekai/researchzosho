package org.researchzosho.files;

import java.io.IOException;
import java.nio.file.Path;

/**
 * The names on the disk of a library root's clear names, for an act on its folder as it lies (a copy, a move, a backup) that must know
 * a few of its files by name: the lease, the search index, {@code catalog/library.md}. For a plain root they are the clear names; for an
 * encrypted one each name is sealed under the root's key (the name keys only: nothing of a file's contents is opened by this). The key
 * is found as an encrypted root's always is ({@link Keys}): a service's node through its master key, a person's program in their key
 * file. It holds the root's name keys, and never shows them.
 */
public final class DiskNames {
    private final Seal.Keys keys;

    private DiskNames(Seal.Keys keys) { this.keys = keys; }

    private static final DiskNames CLEAR = new DiskNames(null);

    /** The names of the library root {@code root} (any path of it: plain, as it lies, or the layer's). */
    public static DiskNames of(Path root) throws IOException {
        Path at = Layer.platform(root).toAbsolutePath().normalize();
        RootRecord r = RootRecord.read(at);
        if (r == null) return CLEAR;
        return new DiskNames(Keys.find(r, at, Layer.LIBRARY).rootKeys(Layer.LIBRARY, r.scheme()));
    }

    /** Whether the root is encrypted (its names on disk are sealed). */
    public boolean sealed() { return keys != null; }

    /** The relative path on disk of the clear relative path {@code clearRel} ("catalog/serve.lock"), name by name, with '/'. */
    public String disk(String clearRel) throws IOException {
        if (keys == null || clearRel.isEmpty()) return clearRel;
        StringBuilder b = new StringBuilder();
        for (String n : clearRel.split("/", -1)) {
            if (n.isEmpty()) throw new IllegalArgumentException("an empty name in " + clearRel);
            b.append(b.isEmpty() ? "" : "/").append(keys.diskName(n));
        }
        return b.toString();
    }

    /**
     * The file {@code clearRel} of the library root {@code root} as it lies on the disk, given to an act on the folder (a copy, a move, a
     * measure): by its name on disk, found through the key, as the act's own listing would give it.
     */
    public Path at(Path root, String clearRel) throws IOException {
        Path d = Layer.platform(root).resolve(disk(clearRel));
        return StrictDefaultProvider.installed() ? StrictDefaultProvider.asItLies(d) : d;
    }

    @Override public String toString() { return keys == null ? "the clear names of a plain root" : "the sealed names of an encrypted root"; }
}
