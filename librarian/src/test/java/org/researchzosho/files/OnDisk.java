package org.researchzosho.files;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * For a test that changes a file as it lies on the disk (makes it unreadable, unwritable, older) to see what the program does: the java.io
 * file of a path as it lies. Without encryption, and for a file kept clear (the caps database), the path itself, as
 * {@code Layer.asItLies(p).toFile()} gives it; under the encryption switch, a file of a library is on the disk by its encrypted names, and
 * this is that file.
 */
public final class OnDisk {
    private OnDisk() { }

    /** {@code folder} as an encrypted library's root under a fixed test key, whatever the run: for a test of another package. */
    public static Path sealed(Path folder) {
        byte[] k = new byte[32];
        Arrays.fill(k, (byte) 5);
        return SwitchHooks.seal(folder, k);
    }

    /** Whether the suite runs with every library's root encrypted (-Player=encrypted). */
    public static boolean encrypted() { return SealSwitch.on(); }

    public static File file(Path p) {
        Path d = Layer.platform(p).toAbsolutePath().normalize();
        if (!SealSwitch.on() || Files.exists(d, LinkOption.NOFOLLOW_LINKS)) return Layer.asItLies(p).toFile();
        Path in = SealSwitch.through(d);
        if (!(in instanceof LayerPath l) || !(l.fs.provider instanceof SealedProvider s)) return Layer.asItLies(p).toFile();
        try { Path disk = s.sealed.disk(l.d); return disk == null ? Layer.asItLies(p).toFile() : Layer.asItLies(disk).toFile(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
