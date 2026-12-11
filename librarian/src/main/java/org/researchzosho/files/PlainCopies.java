package org.researchzosho.files;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The one way a program outside the process (a helper in Python, git, a converter) is given files of the file layer: it opens files by
 * their text, which no layer sees. A path of the layer is given as a plain copy in a scratch folder of its own; a place it writes is a
 * plain place there, copied back into the layer when the call ends; the scratch folder is removed then, whatever happened. A plain path
 * is given as it is, so with no layer in the way nothing is copied and nothing changes.
 *
 * <pre>
 * try (PlainCopies plain = PlainCopies.open()) {
 *     run(List.of("helper", plain.in(image).toString(), plain.out(pieces).toString()));
 * }
 * </pre>
 */
public final class PlainCopies implements AutoCloseable {
    private Path scratch;
    private int n;
    /** The places written in scratch, each with the path of the layer it is copied back to. */
    private final List<Path[]> back = new ArrayList<>();
    private boolean failed;

    private PlainCopies() { }

    public static PlainCopies open() { return new PlainCopies(); }

    /** A plain place for {@code p}: its whole path again under a scratch folder of its own, so the program sees the same names and the same folders above the file. */
    private Path place(Path p) throws IOException {
        if (scratch == null) scratch = Files.createTempDirectory("rz-plain-");
        Path abs = Layer.platform(p).toAbsolutePath().normalize(), rel = abs.getRoot() == null ? abs : abs.getRoot().relativize(abs);
        Path to = scratch.resolve(String.valueOf(n++)).resolve(rel.toString());
        Files.createDirectories(to.getParent());
        return to;
    }

    /** A path the program reads by its text: {@code p} when it is plain, else a plain copy of the file or folder. */
    public Path in(Path p) throws IOException {
        if (!Layer.wrapped(p)) return p;
        Path to = place(p);
        copy(p, to);
        return to;
    }

    /**
     * A path the program writes by its text: {@code p} when it is plain, else a plain place in a scratch folder of its own; when this
     * closes, what the program wrote in that folder (the file or folder named, and anything it put beside it, as it would have beside
     * {@code p}) is copied back beside {@code p}.
     */
    public Path out(Path p) throws IOException {
        if (!Layer.wrapped(p)) return p;
        Path to = place(p);
        back.add(new Path[]{to.getParent(), p.getParent()});
        return to;
    }

    /** A path the program reads and writes: a plain copy, and what is in its scratch folder copied back beside {@code p} when this closes; {@code p} when it is plain. */
    public Path inOut(Path p) throws IOException {
        if (!Layer.wrapped(p)) return p;
        Path to = in(p);
        back.add(new Path[]{to.getParent(), p.getParent()});
        return to;
    }

    /**
     * Where a path the program named (in what it answered) lies in the file layer: a path under one of the places {@link #out} or
     * {@link #inOut} gave becomes the same path under the place it is copied back to; any other path is as it was.
     */
    public Path back(Path named) {
        for (Path[] b : back) {
            if (!named.equals(b[0]) && named.startsWith(b[0])) return b[1].resolve(b[0].relativize(named).toString());
        }
        return named;
    }

    /** What the program wrote is not wanted (it failed): nothing is copied back. */
    public void discard() { failed = true; }

    /** What the program wrote copied back into the layer, and the scratch folder removed. */
    @Override public void close() throws IOException {
        try {
            if (!failed) for (Path[] b : back) if (Files.isDirectory(b[0], LinkOption.NOFOLLOW_LINKS)) copy(b[0], b[1]);
        } finally {
            if (scratch != null) remove(scratch);
        }
    }

    /** A file, or a folder and what is under it, copied (replacing what is there), links not followed. */
    static void copy(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) {
            if (to.getParent() != null) Files.createDirectories(to.getParent());
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Path t = to.resolve(from.relativize(f).toString());
                if (a.isRegularFile()) Files.copy(f, t, StandardCopyOption.REPLACE_EXISTING);
                else if (a.isSymbolicLink()) {   // a link stays a link, pointing where it pointed (what git writes for a link in a repository)
                    Files.deleteIfExists(t);
                    Files.createSymbolicLink(t, t.getFileSystem().getPath(Files.readSymbolicLink(f).toString()));
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void remove(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
    }
}
