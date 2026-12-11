package org.researchzosho.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A file's time read through the path, so it may be a path of the file layer ({@link Layer}), in place of {@code toFile().lastModified()}. */
public final class FileTimes {
    private FileTimes() { }

    /** When a file or folder was last changed, in milliseconds; 0 when that cannot be read, as {@code java.io.File.lastModified} says. */
    public static long modified(Path p) { try { return Files.getLastModifiedTime(p).toMillis(); } catch (IOException e) { return 0; } }
}
