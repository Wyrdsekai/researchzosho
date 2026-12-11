package org.researchzosho.files;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.WatchService;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A file system that is the platform's own, seen through a layer ({@link LayerProvider}). Two worlds use it: a library's root and what is
 * under it (the layer proper, which a later version encrypts), and, in strict mode only, every other path of the process
 * ({@link StrictDefaultProvider}, the "plain" world), so that the two cannot meet without being seen.
 */
public class LayerFileSystem extends FileSystem {
    final LayerProvider provider;
    final FileSystem platform;
    /** The plain world (every path of a process in strict mode), or a layer over a library's root. */
    final boolean plain;
    /** The root the layer is over (a path of the platform, absolute and normalized); null for the plain world. */
    final Path root;

    LayerFileSystem(LayerProvider provider, FileSystem platform, boolean plain, Path root) { this.provider = provider; this.platform = platform; this.plain = plain; this.root = root; }

    private volatile Path real;

    /**
     * The root's real place, links followed, once the root exists: a library folder that is a link, or one under a folder that is (on
     * macOS /var is /private/var). From then on Layer.within and strict mode's list of roots know the root by that name too. Null while
     * the root is not made.
     */
    Path real() {
        Path r = real;
        if (r != null || root == null) return r;
        try { r = root.toRealPath(); } catch (IOException | SecurityException notYet) { return null; }
        real = r;
        if (!r.equals(root)) Layer.alsoAt(r, this);
        return r;
    }

    /** Whether a path of the platform lies outside this layer's root: an absolute path that, normalized, is not the root or under it, by its name or its real place. */
    boolean outside(Path platformPath) {
        if (root == null || !platformPath.isAbsolute()) return false;
        Path p = platformPath.normalize();
        if (p.startsWith(root)) return false;
        Path r = real();
        return r == null || !p.startsWith(r);   // a root not made yet has no other name
    }

    /** A path of the platform in this world: a path of the layer under the root, a plain one outside it (the layer ends at its root). */
    Path wrap(Path platformPath) {
        if (platformPath == null) return null;
        if (!plain && outside(platformPath)) return Layer.plainWorld(platformPath);
        return new LayerPath(this, platformPath, false, false);
    }

    @Override public FileSystemProvider provider() { return provider; }
    @Override public void close() throws IOException { throw new UnsupportedOperationException("The file layer stays open as long as the process."); }
    @Override public boolean isOpen() { return true; }
    @Override public boolean isReadOnly() { return false; }
    @Override public String getSeparator() { return platform.getSeparator(); }
    @Override public Iterable<Path> getRootDirectories() { List<Path> l = new ArrayList<>(); for (Path r : platform.getRootDirectories()) l.add(plain ? new LayerPath(this, r, false, false) : wrap(r)); return l; }
    @Override public Iterable<FileStore> getFileStores() { return platform.getFileStores(); }
    @Override public Set<String> supportedFileAttributeViews() { return platform.supportedFileAttributeViews(); }
    @Override public Path getPath(String first, String... more) {
        Path p = platform.getPath(first, more);
        return plain ? new LayerPath(this, p, Strict.madeByATest(), false) : wrap(p);   // a plain path made from a text: a test's, or the program's own
    }

    @Override public PathMatcher getPathMatcher(String syntaxAndPattern) {
        PathMatcher m = platform.getPathMatcher(syntaxAndPattern);
        return p -> m.matches(p instanceof LayerPath l ? l.d : p);
    }

    @Override public UserPrincipalLookupService getUserPrincipalLookupService() { return platform.getUserPrincipalLookupService(); }
    @Override public WatchService newWatchService() throws IOException { return platform.newWatchService(); }
}
