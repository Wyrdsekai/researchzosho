package org.researchzosho.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.spi.FileSystemProvider;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * The provider of a {@link LayerFileSystem}: every call handed to the platform's own provider, with the paths unwrapped on the way in and
 * wrapped on the way out. This version changes nothing in what is read or written; a later one (encryption) overrides the calls that
 * carry a file's contents, its size and its names, and the library does not know which it has.
 */
public class LayerProvider extends FileSystemProvider {
    /** The platform's own provider, which does the work. */
    final FileSystemProvider platform;
    LayerFileSystem fs;

    LayerProvider(FileSystemProvider platform) { this.platform = platform; }

    /** This world's file system (set once, by whoever makes the pair). */
    void fileSystem(LayerFileSystem fs) { this.fs = fs; }

    /** The platform path of a path given to this provider. */
    Path u(Path p) {
        if (!fs.plain) fs.real();   // the root known by its real place as soon as it is there
        if (p instanceof LayerPath l) {
            if (l.fs.plain != fs.plain) { Strict.mixed("a call of the other world's", p, fs.plain ? "the plain world" : "the layer"); throw new ProviderMismatchException(String.valueOf(l.d)); }
            return l.d;
        }
        if (fs.plain) return p;   // a platform path: plain
        Strict.mixed("a call of the layer", p, "the layer");
        throw new ProviderMismatchException(String.valueOf(p));
    }

    /**
     * Under the tests' switch that encrypts every root (only with {@link LayerHooks}): a test's own plain path that lies inside a root the switch
     * encrypted, as the layer's path. A test stands for the person, who sees a library through the layer: what it writes there is written,
     * and what it checks is read, as the library writes and reads it, and the program a test hands such a path to works through the layer
     * as it would on its own root. An act's or an exit's path, and one only the test framework uses (a test's folder removed after it),
     * see the disk; the program's own plain path inside a root is a step out, as ever. Null for every other path, and with the switch off.
     */
    Path routed(Path p) { return Layer.HOOKS == null || !fs.plain || !(p instanceof LayerPath l) || l.byText ? null : Layer.HOOKS.route(this, p); }   // a file opened by its text is the clear side, whoever looks

    /** As {@link #routed}, for an act on a file or folder by its name (made, moved, copied, removed): never the root itself, whose own name is plain and lies outside the layer. */
    Path routedInside(Path p) {
        Path r = routed(p);
        if (r == null) return null;
        SealedProvider s = (SealedProvider) ((LayerPath) r).fs.provider;
        Path d = ((LayerPath) r).d.toAbsolutePath().normalize();
        return d.equals(s.sealed.base(d)) ? null : r;
    }

    /** A path of the layer as the plain path of a test it stands for. */
    Path plainAgain(Path layer) { return layer == null ? null : new LayerPath(fs, Layer.platform(layer), true, false); }

    private static FileSystemProvider of(Path p) { return p.getFileSystem().provider(); }

    /** A plain path about to be used: in strict mode, refused inside a wrapped root (see {@link Strict#plainUse}). The layer's own paths pass. */
    void use(Path p, String op) { if (fs.plain) Strict.plainUse(p, op); }

    /** A path the platform gave for {@code like}'s sake (a listing's entry, a link's target): of {@code like}'s world, with its marks. */
    private Path w(Path platformPath, Path like) {
        if (platformPath == null) return null;
        if (like instanceof LayerPath l && l.fs == fs) return l.listed(platformPath);
        return fs.plain ? new LayerPath(fs, platformPath, false, false) : fs.wrap(platformPath);
    }

    @Override public String getScheme() { return fs != null && fs.plain ? platform.getScheme() : "rzlayer"; }
    @Override public FileSystem newFileSystem(URI uri, Map<String, ?> env) { throw new UnsupportedOperationException("A file layer is made by Layer, not by a URI."); }

    @Override public FileSystem getFileSystem(URI uri) {
        if (fs.plain) return fs;
        throw new UnsupportedOperationException("A file layer is reached through its root.");
    }

    @Override public Path getPath(URI uri) {
        if (fs.plain) return new LayerPath(fs, platform.getPath(uri), Strict.madeByATest(), false);
        throw new UnsupportedOperationException("A file layer is reached through its root.");
    }

    @Override public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        Path r = routed(path); if (r != null) return of(r).newByteChannel(r, options, attrs);
        use(path, "a channel");
        SeekableByteChannel c = platform.newByteChannel(u(path), options, attrs);
        if (writes(options)) wrote(path);
        return c;
    }

    /** A plain write by a plain path, told to the tests' hooks (the switch knows then who wrote what it takes in); nothing without them. */
    private void wrote(Path p) { if (fs.plain && Layer.HOOKS != null) Layer.HOOKS.plainWrite(u(p)); }

    private static boolean writes(Set<? extends OpenOption> o) { return o.contains(StandardOpenOption.WRITE) || o.contains(StandardOpenOption.APPEND); }

    @Override public FileChannel newFileChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        Path r = routed(path); if (r != null) return of(r).newFileChannel(r, options, attrs);
        use(path, "a file channel");
        FileChannel c = platform.newFileChannel(u(path), options, attrs);
        if (writes(options)) wrote(path);
        return fs.plain ? c : new LayerChannel(c, path);
    }

    @Override public AsynchronousFileChannel newAsynchronousFileChannel(Path path, Set<? extends OpenOption> options, ExecutorService executor, FileAttribute<?>... attrs) throws IOException {
        use(path, "an asynchronous channel");
        if (!fs.plain) Strict.refused("an asynchronous channel", path);
        return platform.newAsynchronousFileChannel(u(path), options, executor, attrs);
    }

    @Override public InputStream newInputStream(Path path, OpenOption... options) throws IOException { Path r = routed(path); if (r != null) return of(r).newInputStream(r, options); use(path, "a read"); return platform.newInputStream(u(path), options); }
    @Override public OutputStream newOutputStream(Path path, OpenOption... options) throws IOException { Path r = routed(path); if (r != null) return of(r).newOutputStream(r, options); use(path, "a write"); OutputStream o = platform.newOutputStream(u(path), options); wrote(path); return o; }

    @Override public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
        Path r = routed(dir);
        if (r != null) {   // the listing through the layer, its names clear, given back as the test's plain paths
            DirectoryStream<Path> s = of(r).newDirectoryStream(r, x -> filter.accept(plainAgain(x)));
            return new DirectoryStream<>() {
                @Override public Iterator<Path> iterator() { Iterator<Path> it = s.iterator(); return new Iterator<>() { public boolean hasNext() { return it.hasNext(); } public Path next() { return plainAgain(it.next()); } }; }
                @Override public void close() throws IOException { s.close(); }
            };
        }
        use(dir, "a listing");
        DirectoryStream<Path> s = platform.newDirectoryStream(u(dir), x -> filter.accept(w(x, dir)));
        return s instanceof SecureDirectoryStream<Path> secure ? new SecureStream(secure, dir) : new Stream(s, dir);
    }

    @Override public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        Path r = routedInside(dir); if (r != null) { of(r).createDirectory(r, attrs); return; }
        use(dir, "a new folder");
        Path d = u(dir);
        if (fs.plain) { platform.createDirectory(d, attrs); wrote(dir); return; }
        try { platform.createDirectory(d, attrs); }
        catch (NoSuchFileException missing) {
            // a folder of the layer is made with the folders above it, as Files.createDirectories would make them: that method otherwise
            // climbs out of the layer to the first folder that exists and makes the rest by plain paths into the library
            Path above = d.toAbsolutePath().getParent();
            if (above == null) throw missing;
            Files.createDirectories(above);   // a path of the platform: its own provider makes them
            platform.createDirectory(d, attrs);
        }
    }

    @Override public void createSymbolicLink(Path link, Path target, FileAttribute<?>... attrs) throws IOException {
        Path r = routedInside(link); if (r != null) { of(r).createSymbolicLink(r, target, attrs); return; }
        use(link, "a new link");
        platform.createSymbolicLink(u(link), target instanceof LayerPath l ? l.d : fs.platform.getPath(target.toString()), attrs);   // a link's target is text
        wrote(link);
    }

    @Override public void createLink(Path link, Path existing) throws IOException {
        Path r = routedInside(link), e = routedInside(existing); if (r != null || e != null) { Files.createLink(r != null ? r : link, e != null ? e : existing); return; }
        use(link, "a new link"); use(existing, "a link's target"); platform.createLink(u(link), u(existing)); wrote(link);
    }
    @Override public Path readSymbolicLink(Path link) throws IOException { Path r = routed(link); if (r != null) return plainAgain(of(r).readSymbolicLink(r)); use(link, "a link read"); return w(platform.readSymbolicLink(u(link)), link); }
    @Override public void delete(Path path) throws IOException { Path r = routedInside(path); if (r != null) { of(r).delete(r); return; } use(path, "a removal"); platform.delete(u(path)); }
    @Override public boolean deleteIfExists(Path path) throws IOException { Path r = routedInside(path); if (r != null) return of(r).deleteIfExists(r); use(path, "a removal"); return platform.deleteIfExists(u(path)); }
    @Override public void copy(Path source, Path target, CopyOption... options) throws IOException {
        Path rs = routedInside(source), rt = routedInside(target); if (rs != null || rt != null) { Files.copy(rs != null ? rs : source, rt != null ? rt : target, options); return; }
        use(source, "a copy"); use(target, "a copy"); platform.copy(u(source), u(target), options); wrote(target);
    }
    @Override public void move(Path source, Path target, CopyOption... options) throws IOException {
        Path rs = routedInside(source), rt = routedInside(target); if (rs != null || rt != null) { Files.move(rs != null ? rs : source, rt != null ? rt : target, options); return; }
        use(source, "a move"); use(target, "a move"); platform.move(u(source), u(target), options); wrote(target);
    }

    @Override public boolean isSameFile(Path path, Path path2) throws IOException {
        Path ra = routed(path), rb = routed(path2);
        if (ra != null || rb != null) return Files.isSameFile(ra != null ? ra : path, rb != null ? rb : path2);
        boolean sameWorld = path2 instanceof LayerPath l ? l.fs.plain == fs.plain : fs.plain;
        if (!sameWorld) { Strict.mixed("isSameFile", path, path2); return false; }
        use(path, "a comparison of files"); use(path2, "a comparison of files");
        return platform.isSameFile(u(path), u(path2));
    }

    @Override public boolean isHidden(Path path) throws IOException { Path r = routed(path); if (r != null) return of(r).isHidden(r); return platform.isHidden(u(path)); }
    @Override public FileStore getFileStore(Path path) throws IOException { Path r = routed(path); if (r != null) return of(r).getFileStore(r); return platform.getFileStore(u(path)); }
    @Override public void checkAccess(Path path, AccessMode... modes) throws IOException { Path r = routed(path); if (r != null) { of(r).checkAccess(r, modes); return; } use(path, "a look"); platform.checkAccess(u(path), modes); }
    @Override public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) { Path r = routed(path); if (r != null) return of(r).getFileAttributeView(r, type, options); use(path, "a look"); return platform.getFileAttributeView(u(path), type, options); }
    @Override public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException { Path r = routed(path); if (r != null) return of(r).readAttributes(r, type, options); use(path, "a look"); return platform.readAttributes(u(path), type, options); }
    @Override public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException { Path r = routed(path); if (r != null) return of(r).readAttributes(r, attributes, options); use(path, "a look"); return platform.readAttributes(u(path), attributes, options); }
    @Override public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException { Path r = routed(path); if (r != null) { of(r).setAttribute(r, attribute, value, options); return; } use(path, "a change of attributes"); platform.setAttribute(u(path), attribute, value, options); }
    @Override public boolean exists(Path path, LinkOption... options) { Path r = routed(path); if (r != null) return of(r).exists(r, options); use(path, "a look"); return platform.exists(u(path), options); }
    @Override public <A extends BasicFileAttributes> A readAttributesIfExists(Path path, Class<A> type, LinkOption... options) throws IOException { Path r = routed(path); if (r != null) return of(r).readAttributesIfExists(r, type, options); use(path, "a look"); return platform.readAttributesIfExists(u(path), type, options); }

    // ---- listings ----

    private class Stream implements DirectoryStream<Path> {
        final DirectoryStream<Path> s; final Path dir;
        Stream(DirectoryStream<Path> s, Path dir) { this.s = s; this.dir = dir; }
        @Override public Iterator<Path> iterator() {
            Iterator<Path> it = s.iterator();
            return new Iterator<>() {
                @Override public boolean hasNext() { return it.hasNext(); }
                @Override public Path next() { return w(it.next(), dir); }
            };
        }
        @Override public void close() throws IOException { s.close(); }
    }

    /** A listing that opens what is in it relative to itself, as the platform's does (what keeps a folder swapped for a link from being read through). */
    private final class SecureStream extends Stream implements SecureDirectoryStream<Path> {
        final SecureDirectoryStream<Path> sec;
        SecureStream(SecureDirectoryStream<Path> sec, Path dir) { super(sec, dir); this.sec = sec; }
        private Path rel(Path p) { return p instanceof LayerPath l ? l.d : p; }
        @Override public SecureDirectoryStream<Path> newDirectoryStream(Path path, LinkOption... options) throws IOException { return new SecureStream(sec.newDirectoryStream(rel(path), options), dir.resolve(path.toString())); }
        @Override public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException { return sec.newByteChannel(rel(path), options, attrs); }
        @Override public void deleteFile(Path path) throws IOException { sec.deleteFile(rel(path)); }
        @Override public void deleteDirectory(Path path) throws IOException { sec.deleteDirectory(rel(path)); }
        @Override public void move(Path srcpath, SecureDirectoryStream<Path> targetdir, Path targetpath) throws IOException {
            sec.move(rel(srcpath), targetdir instanceof SecureStream t ? t.sec : targetdir, rel(targetpath));
        }
        @Override public <V extends FileAttributeView> V getFileAttributeView(Class<V> type) { return sec.getFileAttributeView(type); }
        @Override public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) { return sec.getFileAttributeView(rel(path), type, options); }
    }
}
