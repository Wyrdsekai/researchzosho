package org.researchzosho.files;

import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.spi.FileSystemProvider;

/**
 * The process's own file system in strict mode (the tests'): Java is told to use it as the default with
 * {@code -Djava.nio.file.spi.DefaultFileSystemProvider=org.researchzosho.files.StrictDefaultProvider} on the command line, and every
 * path of the process (Path.of, a File's toPath, a test's folder) is then a plain path of {@link LayerFileSystem}. It hands every call to
 * the platform's provider, as the layer does. What it adds is that a plain path is no longer a stranger to a path of the layer: the
 * comparisons a platform path would answer {@code false} to without a word (a plain path's {@code equals}, {@code startsWith} of a
 * wrapped one) are seen and refused, and a plain path used inside a wrapped root by the program's own code is refused
 * ({@link Strict}). Never used outside a test run.
 */
public final class StrictDefaultProvider extends LayerProvider {
    private static volatile StrictDefaultProvider installed;

    /** Made by Java itself, with the platform's own provider, when the property names this class. */
    public StrictDefaultProvider(FileSystemProvider platform) {
        super(platform);
        fileSystem(new LayerFileSystem(this, platform.getFileSystem(URI.create("file:///")), true, null));
        installed = this;
    }

    /** Whether this process runs on this provider. */
    static boolean installed() { return installed != null && FileSystems.getDefault().provider() == installed; }

    /** The platform's own provider: under this one when it is installed, else the default. */
    static FileSystemProvider platform() { StrictDefaultProvider s = installed; return s != null ? s.platform : FileSystems.getDefault().provider(); }

    /** A plain path of this world for a platform path, given to an act on a folder as it lies. */
    static Path asItLies(Path platformPath) { return new LayerPath(installed.fs, platformPath, false, true, false); }

    /** A plain path of this world for a platform path, named as an exit from the layer. */
    static Path exit(Path platformPath) { return new LayerPath(installed.fs, platformPath, false, false, true); }

    /** A plain path of this world for a file a program opens by its text: an exit, and the clear side for good. */
    static Path byText(Path platformPath) { return new LayerPath(installed.fs, platformPath, false, false, true, true); }

    /** A plain path of this world for a platform path, with no mark: a test's when a test made it. */
    static Path plain(Path platformPath) { return new LayerPath(installed.fs, platformPath, Strict.madeByATest(), false); }
}
