package org.researchzosho.files;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * A path of a {@link LayerFileSystem}: a path of the platform's, {@link #d}, seen through the layer. Every name and every comparison is
 * the platform path's; what differs is that a path of the layer and a path of another world never quietly meet ({@link Strict}).
 *
 * <p>The layer ends at its root: a path of the layer that leaves it (the root's folder, a folder beside it, {@code ..} past it, an
 * absolute path outside it) is a plain path. Of the plain world's marks, a test's ({@link #testMade}) carries to whatever is made from the
 * path; a mark for an act on a folder as it lies ({@link #asItLies}) carries to what a listing of it gives and to the folders round a
 * library, never to a name looked up inside a library's root.
 */
public final class LayerPath implements Path {
    final LayerFileSystem fs;
    /** The same path on the platform's own file system. */
    final Path d;
    /** A plain path a test made ({@link Strict#madeByATest}), or one made from such a path. */
    final boolean testMade;
    /** A plain path given to an act on a folder as it lies ({@link Layer#asItLies}). */
    final boolean asItLies;
    /** A plain path named as an exit from the layer ({@link Layer#exit}): what is made from it (the temporary file a write makes beside it) is the exit's too. */
    final boolean exit;
    /** An exit for a file a program opens by its text ({@link Layer#textExit}): the clear side, never seen through a layer. */
    final boolean byText;

    LayerPath(LayerFileSystem fs, Path d, boolean testMade, boolean asItLies, boolean exit, boolean byText) { this.fs = fs; this.d = bare(d); this.testMade = testMade; this.asItLies = asItLies; this.exit = exit; this.byText = byText; }

    LayerPath(LayerFileSystem fs, Path d, boolean testMade, boolean asItLies, boolean exit) { this(fs, d, testMade, asItLies, exit, false); }

    LayerPath(LayerFileSystem fs, Path d, boolean testMade, boolean asItLies) { this(fs, d, testMade, asItLies, false); }

    /** The platform's own path under any wrapping: what the platform hands back may already be a path of the process's default world (a file URI of a folder is made into one through the default file system). */
    static Path bare(Path p) { while (p instanceof LayerPath l) p = l.d; return p; }

    /** A path made from this one by a name: of the layer while it stays under the root, plain once it leaves it. */
    private Path w(Path x) {
        if (x == null) return null;
        if (!fs.plain) return fs.wrap(x);
        return new LayerPath(fs, x, testMade, asItLies && !Strict.insideARoot(x), exit, byText);   // an act's mark never reaches a name looked up inside a library
    }

    /** A path made from this one with no new name in it (a folder up, a normalization, the absolute or real form): it keeps the marks. */
    private Path up(Path x) {
        if (x == null) return null;
        if (!fs.plain) return fs.wrap(x);
        return new LayerPath(fs, x, testMade, asItLies, exit, byText);
    }

    /** What a listing of this folder gives: it carries the folder's marks (an act on a folder as it lies walks what is in it). */
    Path listed(Path x) { return fs.plain ? new LayerPath(fs, x, testMade, asItLies, exit, byText) : fs.wrap(x); }

    /** The other path when it is of this path's world; otherwise the meeting is said ({@link Strict#mixed}) and null comes back. */
    private Path same(Object o, String op) {
        if (o instanceof LayerPath l && l.fs.plain == fs.plain) return l.d;
        if (!(o instanceof LayerPath) && fs.plain && o instanceof Path p) return p;   // a platform path is a plain one
        Strict.mixed(op, this, o);
        return null;
    }

    @Override public FileSystem getFileSystem() { return fs; }
    @Override public boolean isAbsolute() { return d.isAbsolute(); }
    @Override public Path getRoot() { return up(d.getRoot()); }
    @Override public Path getFileName() { return w(d.getFileName()); }
    @Override public Path getParent() { return up(d.getParent()); }
    @Override public int getNameCount() { return d.getNameCount(); }
    @Override public Path getName(int index) { return w(d.getName(index)); }
    @Override public Path subpath(int beginIndex, int endIndex) { return w(d.subpath(beginIndex, endIndex)); }
    @Override public boolean startsWith(Path other) { Path o = same(other, "startsWith"); return o != null && d.startsWith(o); }
    @Override public boolean startsWith(String other) { return d.startsWith(other); }
    @Override public boolean endsWith(Path other) { Path o = same(other, "endsWith"); return o != null && d.endsWith(o); }
    @Override public boolean endsWith(String other) { return d.endsWith(other); }
    @Override public Path normalize() { return up(d.normalize()); }

    @Override public Path resolve(Path other) {
        if (other instanceof LayerPath l && l.fs.plain == fs.plain) return w(d.resolve(l.d));
        if (!other.isAbsolute()) return w(d.resolve(other instanceof LayerPath l ? l.d.toString() : other.toString()));   // names, whatever world they were written in
        if (fs.plain && !(other instanceof LayerPath)) return w(d.resolve(other));
        Strict.mixed("resolve", this, other);
        throw new ProviderMismatchException("an absolute path of another world resolved onto " + d);
    }

    @Override public Path resolve(String other) { return w(d.resolve(other)); }
    @Override public Path resolveSibling(Path other) { Path p = getParent(); return p == null ? other : p.resolve(other); }
    @Override public Path resolveSibling(String other) { return w(d.resolveSibling(other)); }

    @Override public Path relativize(Path other) {
        Path o = same(other, "relativize");
        if (o == null) throw new ProviderMismatchException("a path of another world relativized against " + d);
        return w(d.relativize(o));
    }

    @Override public URI toUri() { return d.toUri(); }
    @Override public Path toAbsolutePath() { return up(d.toAbsolutePath()); }
    @Override public Path toRealPath(LinkOption... options) throws IOException {
        if (fs.plain) { Path r = fs.provider.routed(this); if (r != null) return fs.provider.plainAgain(r.toRealPath(options)); }   // a test's path into an encrypted root, under the switch
        if (fs.plain) Strict.plainUse(this, "toRealPath");
        if (fs.provider instanceof SealedProvider s) return s.realPath(this, options);   // through the names on disk, back to clear ones
        return up(d.toRealPath(options));
    }

    @Override public File toFile() {
        if (fs.plain) return new File(d.toString());   // the platform's own path would say it is not of the default file system, which this world is
        Strict.refused("toFile()", this);
        throw new UnsupportedOperationException("A path of the file layer has no java.io.File: " + d);
    }

    @Override public WatchKey register(WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) throws IOException {
        if (fs.plain) return d.register(watcher, events, modifiers);
        Strict.refused("a watch", this);
        throw new UnsupportedOperationException("A path of the file layer cannot be watched: " + d);
    }

    @Override public int compareTo(Path other) {
        Path o = same(other, "compareTo");
        if (o == null) throw new ClassCastException("a path of another world compared with " + d);
        return d.compareTo(o);
    }

    @Override public boolean equals(Object other) {
        if (other == this) return true;
        if (!(other instanceof Path)) return false;
        Path o = same(other, "equals");
        return o != null && d.equals(o);
    }

    @Override public int hashCode() { return d.hashCode(); }

    @Override public String toString() { return d.toString(); }

    @Override public Iterator<Path> iterator() { List<Path> names = new ArrayList<>(); for (Path n : d) names.add(w(n)); return names.iterator(); }
}
