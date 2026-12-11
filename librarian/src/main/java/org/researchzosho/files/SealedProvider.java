package org.researchzosho.files;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.NotLinkException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/**
 * The provider of an encrypted root: stage 1's layer with the calls that carry a file's contents, its size and its names done through
 * {@link SealedRoot} and {@link SealedChannel}. Paths keep their clear names; each call works on the disk path. An error the platform
 * gives is said again with the clear path.
 */
final class SealedProvider extends LayerProvider {
    private static final Logger log = LoggerFactory.getLogger(SealedProvider.class);
    final SealedRoot sealed;

    /** What a desktop leaves in a folder a person looked at: removed with the folder (any other file the library did not write stops the removal). */
    static boolean dropping(String name) { return name.equals(".DS_Store") || name.equals("Thumbs.db") || name.equals("desktop.ini") || name.startsWith("._"); }

    SealedProvider(FileSystemProvider platform, SealedRoot sealed) { super(platform); this.sealed = sealed; }

    // ---- paths ----

    private Path diskOf(Path clear) throws IOException { return sealed.disk(clear); }

    private static String name(Path p) { Path n = p.getFileName(); return n == null ? "" : n.toString(); }

    private boolean isBase(Path disk) { return disk.equals(sealed.root) || disk.equals(sealed.real()); }

    /** An error of the platform's, said with the clear paths (the disk names mean nothing to a person). */
    static IOException clearly(IOException e, Path clearA, Path diskA, Path clearB, Path diskB) {
        if (!(e instanceof FileSystemException f) || e instanceof ChangedOnDisk) return e;
        String file = said(f.getFile(), clearA, diskA, clearB, diskB), other = said(f.getOtherFile(), clearA, diskA, clearB, diskB), r = f.getReason();
        FileSystemException n;
        if (f instanceof NoSuchFileException) n = new NoSuchFileException(file, other, r);
        else if (f instanceof FileAlreadyExistsException) n = new FileAlreadyExistsException(file, other, r);
        else if (f instanceof DirectoryNotEmptyException) n = new DirectoryNotEmptyException(file);
        else if (f instanceof AccessDeniedException) n = new AccessDeniedException(file, other, r);
        else if (f instanceof NotDirectoryException) n = new NotDirectoryException(file);
        else if (f instanceof NotLinkException) n = new NotLinkException(file, other, r);
        else if (f instanceof AtomicMoveNotSupportedException) n = new AtomicMoveNotSupportedException(file, other, r);
        else if (f instanceof FileSystemLoopException) n = new FileSystemLoopException(file);
        else if (f.getClass() == FileSystemException.class) n = new FileSystemException(file, other, r);
        else return e;
        n.setStackTrace(f.getStackTrace());
        return n;
    }

    private static String said(String s, Path clearA, Path diskA, Path clearB, Path diskB) {
        if (s == null) return null;
        if (diskA != null && s.equals(diskA.toString())) return String.valueOf(clearA);
        if (diskB != null && s.equals(diskB.toString())) return String.valueOf(clearB);
        return s;
    }

    private static IOException clearly(IOException e, Path clear, Path disk) { return clearly(e, clear, disk, null, null); }

    /**
     * A long name's record made before its entry (null when the name is short); an error in making it is said as the platform would say
     * it for the entry itself (its folder missing, or not a folder).
     */
    private boolean nameFile(Path diskDir, String name, Path clearEntry) throws IOException {
        try { return sealed.ensureNameFile(diskDir, name); }
        catch (FileSystemException e) {
            if (e instanceof ChangedOnDisk) throw e;
            String c = String.valueOf(clearEntry), r = e.getReason();
            FileSystemException n = e instanceof NoSuchFileException ? new NoSuchFileException(c, null, r) : e instanceof AccessDeniedException ? new AccessDeniedException(c, null, r)
                    : e instanceof NotDirectoryException ? new NotDirectoryException(c) : new FileSystemException(c, null, r);
            n.setStackTrace(e.getStackTrace());
            throw n;
        }
    }

    // ---- contents ----

    @Override public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        return channel(path, options, attrs, READ_ALL.walk(f -> f.limit(12).anyMatch(SealedProvider::readsAll)));   // Files.readAllBytes makes the platform's own channel one an interrupt does not stop
    }

    /** A channel of this layer; {@code calm} for a stream's (see {@link SealedChannel#calm}). */
    private FileChannel channel(Path path, Set<? extends OpenOption> options, FileAttribute<?>[] attrs, boolean calm) throws IOException {
        Path clear = u(path), disk = diskOf(clear);
        if (disk == null) return super.newFileChannel(path, options, attrs);
        notOut(clear, disk, !options.contains(LinkOption.NOFOLLOW_LINKS));
        return open(clear, disk, options, attrs, null, calm);
    }

    private static final StackWalker READ_ALL = StackWalker.getInstance();

    // ---- modes as a plain folder gives them ----

    /**
     * The JDK makes a temporary file (Files.createTempFile, and what AtomicWrite writes by) the owner's alone, rw-------, and a temporary
     * folder rwx------, but only on its own default file system; a root's is not that one, and its files lie on the platform's. So the layer
     * gives them the same, when the folder's file system is a POSIX one and the caller gave no attributes of its own.
     */
    private static final FileAttribute<?> OWNER_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            OWNER_FOLDER = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));

    private boolean posix() { return fs.platform.supportedFileAttributeViews().contains("posix"); }

    private static boolean byTempFiles() { return READ_ALL.walk(f -> f.limit(16).anyMatch(x -> x.getClassName().equals("java.nio.file.TempFileHelper"))); }

    private static boolean readsAll(StackWalker.StackFrame f) { return f.getClassName().equals("java.nio.file.Files") && f.getMethodName().equals("readAllBytes"); }

    @Override public FileChannel newFileChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException { return channel(path, options, attrs, false); }

    /** {@code disk} opened through the layer; {@code within} is a secure listing to open it in, or null. */
    FileChannel open(Path clear, Path disk, Set<? extends OpenOption> options, FileAttribute<?>[] attrs, SecureDirectoryStream<Path> within, boolean calm) throws IOException {
        boolean write = options.contains(StandardOpenOption.WRITE) || options.contains(StandardOpenOption.APPEND);
        boolean read = options.contains(StandardOpenOption.READ) || !write;
        boolean append = options.contains(StandardOpenOption.APPEND), truncate = write && options.contains(StandardOpenOption.TRUNCATE_EXISTING);
        if (append && options.contains(StandardOpenOption.READ)) throw new IllegalArgumentException("READ + APPEND not allowed");
        if (append && options.contains(StandardOpenOption.TRUNCATE_EXISTING)) throw new IllegalArgumentException("APPEND + TRUNCATE_EXISTING not allowed");
        boolean creates = write && (options.contains(StandardOpenOption.CREATE) || options.contains(StandardOpenOption.CREATE_NEW));
        if (attrs.length == 0 && write && options.contains(StandardOpenOption.CREATE_NEW) && posix() && byTempFiles()) attrs = new FileAttribute<?>[]{OWNER_FILE};   // a temporary file: the owner's alone, as the JDK makes one on its own file system
        Set<OpenOption> plat = new HashSet<>();
        for (OpenOption o : options) if (o != StandardOpenOption.APPEND && o != StandardOpenOption.TRUNCATE_EXISTING && o != StandardOpenOption.SPARSE) plat.add(o);
        plat.add(StandardOpenOption.READ);
        if (write) plat.add(StandardOpenOption.WRITE); else { plat.remove(StandardOpenOption.CREATE); plat.remove(StandardOpenOption.CREATE_NEW); }
        String n = name(clear);
        boolean madeName = false;
        FileChannel d;
        try {
            if (creates) madeName = nameFile(disk.getParent(), n, clear);
            if (within != null) {
                SeekableByteChannel c = within.newByteChannel(disk.getFileName(), plat, attrs);
                if (!(c instanceof FileChannel fc)) { c.close(); throw new UnsupportedOperationException("a secure listing's channel that is not a file channel"); }
                d = fc;
            } else d = platform.newFileChannel(disk, plat, attrs);
            if (creates) sealed.madeEntry(disk.getParent(), n);   // its record, when a removal took it away meanwhile
        } catch (IOException e) {
            if (madeName) try { sealed.dropNameFile(disk.getParent(), n); } catch (IOException ignored) { }
            throw clearly(e, clear, disk);
        }
        BasicFileAttributes a = null;
        try {
            a = within != null ? within.getFileAttributeView(disk.getFileName(), BasicFileAttributeView.class).readAttributes() : platform.readAttributes(disk, BasicFileAttributes.class);
        } catch (IOException | UnsupportedOperationException unknown) { /* read as a file */ }
        if (a != null && a.isDirectory()) return new LayerChannel(d, clear);   // a folder's channel (to force it to disk): the platform's, as a plain one is
        SealedChannel s = new SealedChannel(sealed, d, clear, read, write, append, sealed.lockKey(a, disk));
        if (calm) s.calm();
        if (write) {
            try { s.opened(truncate); }
            catch (IOException | RuntimeException e) { s.close(); throw e; }
        }
        return s;
    }

    @Override public InputStream newInputStream(Path path, OpenOption... options) throws IOException {
        for (OpenOption o : options) if (o == StandardOpenOption.APPEND || o == StandardOpenOption.WRITE) throw new UnsupportedOperationException("'" + o + "' not allowed");
        Set<OpenOption> set = new HashSet<>(Arrays.asList(options));
        set.add(StandardOpenOption.READ);
        return Channels.newInputStream(channel(path, set, new FileAttribute<?>[0], true));   // a stream's channel is not stopped by an interrupt, as the JDK's own are not
    }

    @Override public OutputStream newOutputStream(Path path, OpenOption... options) throws IOException {
        Set<OpenOption> set = new HashSet<>();
        if (options.length == 0) { set.add(StandardOpenOption.CREATE); set.add(StandardOpenOption.TRUNCATE_EXISTING); }
        else for (OpenOption o : options) { if (o == StandardOpenOption.READ) throw new IllegalArgumentException("READ not allowed"); set.add(o); }
        set.add(StandardOpenOption.WRITE);
        return Channels.newOutputStream(channel(path, set, new FileAttribute<?>[0], true));   // a stream's channel is not stopped by an interrupt, as the JDK's own are not
    }

    @Override public AsynchronousFileChannel newAsynchronousFileChannel(Path path, Set<? extends OpenOption> options, ExecutorService executor, FileAttribute<?>... attrs) {
        Strict.refused("an asynchronous channel", path);
        throw new UnsupportedOperationException("A file of an encrypted library is not opened asynchronously: " + u(path));
    }

    // ---- listings ----

    @Override public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
        Path clear = u(dir), disk = diskOf(clear);
        if (disk == null) return super.newDirectoryStream(dir, filter);
        notOut(clear, disk, true);
        DirectoryStream<Path> s;
        try { s = platform.newDirectoryStream(disk, x -> true); } catch (IOException e) { throw clearly(e, clear, disk); }
        return s instanceof SecureDirectoryStream<Path> sec ? new SecureListing(sec, dir, clear, disk, filter) : new Listing(s, dir, clear, disk, filter);
    }

    private class Listing implements DirectoryStream<Path> {
        final DirectoryStream<Path> s; final Path dir, clear, disk; final DirectoryStream.Filter<? super Path> filter;
        /** The entries left out because this system makes no path of their names, and one of them by its disk name. */
        private int leftOut;
        private String oneOnDisk;
        Listing(DirectoryStream<Path> s, Path dir, Path clear, Path disk, DirectoryStream.Filter<? super Path> filter) { this.s = s; this.dir = dir; this.clear = clear; this.disk = disk; this.filter = filter; }

        Path entry(String clearName) {
            Path p = clear.resolve(clearName);
            return dir instanceof LayerPath l && l.fs == fs ? l.listed(p) : fs.wrap(p);
        }

        @Override public Iterator<Path> iterator() {
            Iterator<Path> it = s.iterator();
            return new Iterator<>() {
                Path next;
                @Override public boolean hasNext() {
                    while (next == null && it.hasNext()) {
                        String n = it.next().getFileName().toString();
                        try {
                            String c = sealed.clearName(disk, n);
                            if (c == null) continue;
                            if (!SealedRoot.PATH_OF.test(clear.getFileSystem(), c)) {   // written where paths take more: left out here, whole on the disk, read again there
                                if (leftOut++ == 0) oneOnDisk = n;
                                continue;
                            }
                            Path p = entry(c);
                            if (filter.accept(p)) next = p;
                        } catch (IOException e) { throw new DirectoryIteratorException(e); }
                    }
                    if (next == null) said();
                    return next != null;
                }
                @Override public Path next() { if (!hasNext()) throw new NoSuchElementException(); Path p = next; next = null; return p; }
            };
        }

        /** The entries left out, said once in the program's log for this folder (the first listing of it that meets them). */
        private void said() {
            if (leftOut == 0 || !LEFT_OUT_SAID.add(disk.toString())) return;
            if (LEFT_OUT_SAID.size() > 4096) LEFT_OUT_SAID.clear();
            // nothing of a clear name in the log (an encrypted library's names are its own): how many, and one of them by its name on disk
            if (leftOut == 1) log.warn("1 file or folder in the encrypted folder {} is left out of its listing here: it was written on another system under a name "
                    + "this system makes no path of. On disk it is {}. It stays as it is and opens there.", disk, oneOnDisk);
            else log.warn("{} files or folders in the encrypted folder {} are left out of its listing here: they were written on another system under names "
                    + "this system makes no path of. On disk one of them is {}. They stay as they are and open there.", leftOut, disk, oneOnDisk);
        }

        @Override public void close() throws IOException { said(); s.close(); }
    }

    /** The folders (by their path on disk) whose entries left out this process has said, so each is said once. */
    private static final Set<String> LEFT_OUT_SAID = ConcurrentHashMap.newKeySet();

    /** A listing that opens what is in it relative to itself, as the platform's does; names given to it are clear. */
    private final class SecureListing extends Listing implements SecureDirectoryStream<Path> {
        final SecureDirectoryStream<Path> sec;
        SecureListing(SecureDirectoryStream<Path> sec, Path dir, Path clear, Path disk, DirectoryStream.Filter<? super Path> filter) { super(sec, dir, clear, disk, filter); this.sec = sec; }

        /** The disk name of a name given to this listing (a name, or names, relative to it). */
        private Path rel(Path p) throws IOException {
            Path given = Layer.platform(p);
            if (given.isAbsolute()) { Path d = diskOf(given); if (d == null) throw new IOException("a path outside the library given to its listing: " + given); return d; }
            Path out = null;
            for (Path n : given) { Path x = disk.getFileSystem().getPath(sealed.diskName(n.toString())); out = out == null ? x : out.resolve(x); }
            return out == null ? disk.getFileSystem().getPath("") : out;
        }

        private Path clearOf(Path p) { Path given = Layer.platform(p); return given.isAbsolute() ? given : clear.resolve(given.toString()); }

        @Override public SecureDirectoryStream<Path> newDirectoryStream(Path path, LinkOption... options) throws IOException {
            Path r = rel(path);
            notOut(clearOf(path), disk.resolve(r), !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS));
            return new SecureListing(sec.newDirectoryStream(r, options), dir.resolve(path.toString()), clearOf(path), disk.resolve(r), x -> true);
        }

        @Override public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
            Path r = rel(path);
            if (r.getNameCount() != 1) throw new IllegalArgumentException("a secure listing opens a name of its own folder");
            notOut(clearOf(path), disk.resolve(r), !options.contains(LinkOption.NOFOLLOW_LINKS));
            return open(clearOf(path), disk.resolve(r), options, attrs, sec, false);
        }

        @Override public void deleteFile(Path path) throws IOException { Path r = rel(path); sec.deleteFile(r); sealed.dropNameFile(disk, name(clearOf(path))); }
        @Override public void deleteDirectory(Path path) throws IOException { Path r = rel(path); sec.deleteDirectory(r); sealed.dropNameFile(disk, name(clearOf(path))); }

        @Override public void move(Path srcpath, SecureDirectoryStream<Path> targetdir, Path targetpath) throws IOException {
            if (!(targetdir instanceof SecureListing t)) throw new IllegalArgumentException("a secure listing of another file system");
            Path rs = rel(srcpath), rt = t.rel(targetpath);
            String tn = name(t.clearOf(targetpath));
            boolean made = nameFile(t.disk, tn, t.clearOf(targetpath));
            try { sec.move(rs, t.sec, rt); } catch (IOException e) { if (made) sealed.dropNameFile(t.disk, tn); throw e; }
            sealed.madeEntry(t.disk, tn);
            if (!(disk.resolve(rs).equals(t.disk.resolve(rt)))) sealed.dropNameFile(disk, name(clearOf(srcpath)));
        }

        @Override public <V extends FileAttributeView> V getFileAttributeView(Class<V> type) { return sized(sec.getFileAttributeView(type), type); }

        @Override public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
            try { Path r = rel(path); return guarded(sized(sec.getFileAttributeView(r, type, options), type), type, clearOf(path), disk.resolve(r), options); }
            catch (IOException e) { return null; }
        }
    }

    // ---- folders, links ----

    @Override public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        Path clear = u(dir).toAbsolutePath().normalize();
        if (sealed.base(clear) == null) { super.createDirectory(dir, attrs); return; }
        if (clear.equals(sealed.base(clear))) {   // the root itself: its own name is plain, the folders above it are the platform's
            try { platform.createDirectory(clear, attrs); }
            catch (NoSuchFileException missing) { Path above = clear.getParent(); if (above == null) throw missing; Files.createDirectories(above); platform.createDirectory(clear, attrs); }
            return;
        }
        Path parent = clear.getParent();
        if (sealed.keysOrNull() == null || !Files.isDirectory(sealed.root)) makeParents(parent);   // the root is not there: made with the folders up to here, as Files.createDirectories would (it would climb out of the layer)
        else if (!exists(parent)) throw new NoSuchFileException(clear.toString());   // otherwise as a plain folder answers
        Path disk = diskOf(clear);
        notOut(clear, disk, false);
        if (attrs.length == 0 && posix() && byTempFiles()) attrs = new FileAttribute<?>[]{OWNER_FOLDER};   // a temporary folder: the owner's alone, as the JDK makes one
        String n = name(clear);
        boolean made = nameFile(disk.getParent(), n, clear);
        try { platform.createDirectory(disk, attrs); }
        catch (IOException e) {
            if (made && !(e instanceof FileAlreadyExistsException)) sealed.dropNameFile(disk.getParent(), n);
            throw clearly(e, clear, disk);
        }
        sealed.madeEntry(disk.getParent(), n);
    }

    /** The folders above a folder of the layer, made as Files.createDirectories would make them, through the layer. */
    private void makeParents(Path clear) throws IOException {
        if (sealed.base(clear) == null || clear.equals(sealed.base(clear))) {
            if (!Files.isDirectory(clear)) Files.createDirectories(clear);
            return;
        }
        if (sealed.keysOrNull() != null && exists(clear)) return;
        makeParents(clear.getParent());
        try { createDirectory(fs.wrap(clear)); } catch (FileAlreadyExistsException made) { /* another made it meanwhile */ }
    }

    private boolean exists(Path clear) throws IOException {
        Path disk = sealed.keysOrNull() == null ? null : diskOf(clear);
        return disk != null && Files.exists(disk, LinkOption.NOFOLLOW_LINKS);
    }

    @Override public void createSymbolicLink(Path link, Path target, FileAttribute<?>... attrs) throws IOException {
        Path clear = u(link), disk = diskOf(clear);
        if (disk == null) { super.createSymbolicLink(link, target, attrs); return; }
        notOut(clear, disk, false);
        String text = sealed.diskTarget(clear, fs.platform.getPath(Layer.platform(target).toString()));
        String n = name(clear);
        boolean made = nameFile(disk.getParent(), n, clear);
        try { platform.createSymbolicLink(disk, fs.platform.getPath(text), attrs); }
        catch (IOException e) { if (made) sealed.dropNameFile(disk.getParent(), n); throw clearly(e, clear, disk); }
        sealed.madeEntry(disk.getParent(), n);
    }

    @Override public void createLink(Path link, Path existing) throws IOException {
        Path cl = u(link), dl = diskOf(cl), ce = u(existing), de = diskOf(ce);
        if (dl == null || de == null) { super.createLink(link, existing); return; }
        notOut(cl, dl, false);
        notOut(ce, de, false);
        String n = name(cl);
        boolean made = nameFile(dl.getParent(), n, cl);
        try { platform.createLink(dl, de); }
        catch (IOException e) { if (made) sealed.dropNameFile(dl.getParent(), n); throw clearly(e, cl, dl, ce, de); }
        sealed.madeEntry(dl.getParent(), n);
    }

    @Override public Path readSymbolicLink(Path link) throws IOException {
        Path clear = u(link), disk = diskOf(clear);
        if (disk == null) return super.readSymbolicLink(link);
        notOut(clear, disk, false);
        Path t;
        try { t = platform.readSymbolicLink(disk); } catch (IOException e) { throw clearly(e, clear, disk); }
        return fs.wrap(fs.platform.getPath(sealed.clearTarget(clear, t)));
    }

    // ---- removal ----

    @Override public void delete(Path path) throws IOException {
        Path clear = u(path), disk = diskOf(clear);
        if (disk == null) { super.delete(path); return; }
        notOut(clear, disk, false);
        remove(clear, disk);
    }

    @Override public boolean deleteIfExists(Path path) throws IOException {
        Path clear = u(path);
        if (rootless(clear)) return false;   // the root is not there, nor anything under it
        Path disk;
        try { disk = diskOf(clear); } catch (NoSuchFileException gone) { return false; }   // a folder on the way is missing (before a name too long)
        if (disk == null) return super.deleteIfExists(path);
        notOut(clear, disk, false);
        try { remove(clear, disk); return true; } catch (NoSuchFileException gone) { return false; }
    }

    private void remove(Path clear, Path disk) throws IOException {
        try { platform.delete(disk); }
        catch (DirectoryNotEmptyException full) {
            if (!clearForRemoval(clear, disk)) throw clearly(full, clear, disk);
            try { platform.delete(disk); } catch (IOException e) { throw clearly(e, clear, disk); }
        } catch (IOException e) { throw clearly(e, clear, disk); }
        if (!isBase(disk)) sealed.dropNameFile(disk.getParent(), name(clear));
    }

    /**
     * A folder that holds nothing of the library's (as its listing shows it) emptied of what is left: a desktop's droppings, the layer's own
     * files (a long name's record whose entry is gone, the test switch's marker). False when it holds a file or folder of the library's;
     * an error that names it when it holds a file the library did not write. A folder whose only entries of the library's are ones its
     * listing leaves out (this system makes no path of their names) is not empty: an error that says so.
     */
    private boolean clearForRemoval(Path clear, Path disk) throws IOException {
        List<Path> away = new ArrayList<>();
        int unlisted = 0;
        try (DirectoryStream<Path> s = platform.newDirectoryStream(disk, x -> true)) {
            for (Path x : s) {
                String n = x.getFileName().toString();
                switch (SealedRoot.form(n)) {
                    case INLINE, LONG -> {
                        String c = sealed.clearName(disk, n);
                        if (c == null || SealedRoot.PATH_OF.test(clear.getFileSystem(), c)) return false;
                        unlisted++;
                    }
                    case NAME_FILE -> { if (!Files.exists(disk.resolve("8" + n.substring(1)), LinkOption.NOFOLLOW_LINKS)) away.add(x); }   // its entry, when there, decides
                    case FOREIGN -> {
                        if (dropping(n) || isBase(disk) && sealed.ownName(n)) away.add(x);
                        else throw new FileSystemException(clear.toString(), null, "the folder holds " + n + ", a file the library did not write, so it is not removed. Move that file away, then remove the folder again");
                    }
                }
            }
        }
        if (unlisted > 0) throw new FileSystemException(clear.toString(), null, "the folder is not empty: it holds " + unlisted + (unlisted == 1 ? " file or folder" : " files or folders")
                + " written on another system under names this system makes no path of, which its listing here leaves out. It is not removed. Rename or remove "
                + (unlisted == 1 ? "it" : "them") + " where the library was written, then remove the folder again");
        for (Path x : away) sealed.beingRemoved(x, () -> Files.deleteIfExists(x));   // a record another removal is taking away meanwhile (Windows): gone once it ends
        return true;
    }

    // ---- copies and moves ----

    @Override public void copy(Path source, Path target, CopyOption... options) throws IOException {
        boolean follow = !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS);
        Path cs = u(source), ct = u(target), ds = diskOf(cs), dt = diskOfTarget(cs, ds, ct, false, follow);
        if (ds == null || dt == null) { super.copy(source, target, options); return; }
        notOut(cs, ds, follow);
        notOut(ct, dt, false);
        boolean replace = false, attrs = false;
        for (CopyOption o : options) {
            if (o == StandardCopyOption.REPLACE_EXISTING) replace = true;
            else if (o == StandardCopyOption.COPY_ATTRIBUTES) attrs = true;
            else if (o == StandardCopyOption.ATOMIC_MOVE) throw new UnsupportedOperationException("Unsupported copy option: " + o);
        }
        BasicFileAttributes a;
        try { a = follow ? platform.readAttributes(ds, BasicFileAttributes.class) : platform.readAttributes(ds, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (IOException e) { throw clearly(e, cs, ds); }
        if (ds.equals(dt) || platform.exists(dt, LinkOption.NOFOLLOW_LINKS) && sameFile(ds, dt)) return;
        if (platform.exists(dt, LinkOption.NOFOLLOW_LINKS)) {
            if (!replace) throw new FileAlreadyExistsException(ct.toString());
            remove(ct, dt);
        }
        // the source's mode goes with it, as the platform's copy makes the new file or folder with it (the umask taking its part); with
        // COPY_ATTRIBUTES it is set exactly, and the times
        Set<PosixFilePermission> mode = null;
        if (posix() && !a.isSymbolicLink()) {
            try { mode = (follow ? platform.readAttributes(ds, PosixFileAttributes.class) : platform.readAttributes(ds, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS)).permissions(); }
            catch (IOException | UnsupportedOperationException none) { /* made as a new one is */ }
        }
        FileAttribute<?>[] made = mode == null ? new FileAttribute<?>[0] : new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(mode)};
        if (a.isSymbolicLink()) createSymbolicLink(target, readSymbolicLink(source));
        else if (a.isDirectory()) createDirectory(target, made);
        else {
            // calm channels: a copy completes on an interrupted thread, as the platform's own copy does (and with REPLACE_EXISTING the old
            // target is gone already)
            try (FileChannel in = channel(source, Set.of(StandardOpenOption.READ), new FileAttribute<?>[0], true);
                 FileChannel out = channel(target, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), made, true)) {
                ByteBuffer b = ByteBuffer.allocate(64 * 1024);
                for (long at = 0; ; ) {
                    b.clear();
                    int n = in.read(b, at);
                    if (n < 0) break;
                    b.flip();
                    while (b.hasRemaining()) out.write(b);
                    at += n;
                }
                Arrays.fill(b.array(), (byte) 0);
            }
        }
        if (dos() && !a.isSymbolicLink()) asWindowsCopies(ds, dt, a, attrs, follow);
        else if (attrs) {
            Set<PosixFilePermission> exact = a.isSymbolicLink() ? null : mode;
            SealedChannel.underStripe(keyOf(dt, false), () -> {   // the platform opens a descriptor of the file to set them
                if (exact != null) platform.getFileAttributeView(dt, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setPermissions(exact);
                platform.getFileAttributeView(dt, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setTimes(a.lastModifiedTime(), a.lastAccessTime(), a.creationTime());
                return null;
            });
        }
    }

    /**
     * Whether a copy's source and target are one file. A target that cannot be opened to compare is not the source, as the platform's own
     * copy takes it (on Windows a file another thread or process is removing refuses every open for that moment).
     */
    private boolean sameFile(Path ds, Path dt) {
        try { return platform.isSameFile(ds, dt); } catch (IOException cannotOpen) { return false; }
    }

    /** Whether the platform keeps Windows's attributes in place of modes. */
    private boolean dos() { Set<String> v = fs.platform.supportedFileAttributeViews(); return v.contains("dos") && !v.contains("posix"); }

    /**
     * On Windows, a copy's target given what the platform's own copy gives it (a sealed file has the mode a plain one would, in Windows's
     * terms): a file keeps its source's time of last change and its read-only, hidden and system attributes; with COPY_ATTRIBUTES a file or
     * a folder keeps those attributes and its access list too (a folder's time is its own, as the platform leaves it). Set through the
     * platform's views under the file's lock stripe (the platform opens a descriptor of the file to set them); read-only last, as it
     * forbids what comes after it.
     */
    private void asWindowsCopies(Path ds, Path dt, BasicFileAttributes a, boolean attrs, boolean follow) throws IOException {
        if (!a.isRegularFile() && !(a.isDirectory() && attrs)) return;
        LinkOption[] how = follow ? new LinkOption[0] : new LinkOption[]{LinkOption.NOFOLLOW_LINKS};
        DosFileAttributes from = platform.readAttributes(ds, DosFileAttributes.class, how);
        AclFileAttributeView acl = attrs ? platform.getFileAttributeView(ds, AclFileAttributeView.class, how) : null;
        List<AclEntry> list = acl == null ? null : acl.getAcl();
        SealedChannel.underStripe(keyOf(dt, false), () -> {
            if (a.isRegularFile()) platform.getFileAttributeView(dt, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setTimes(a.lastModifiedTime(), null, null);
            if (list != null) platform.getFileAttributeView(dt, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).setAcl(list);
            DosFileAttributeView to = platform.getFileAttributeView(dt, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (from.isHidden()) to.setHidden(true);
            if (from.isSystem()) to.setSystem(true);
            if (from.isReadOnly()) to.setReadOnly(true);
            return null;
        });
    }

    /**
     * The disk path of a copy's or a move's target. A name the layer refuses in it (too long, not whole text) is said after the source,
     * which the platform looks at first: a missing source is the error (for the pair when the move is atomic, as a rename says it); then
     * the pair for a move, and for a copy the target alone (Linux, macOS) or the pair (Windows, whose copy names both). {@code flag}: the
     * source looked at through a link (a copy), or atomically (a move).
     */
    private Path diskOfTarget(Path cs, Path ds, Path ct, boolean move, boolean flag) throws IOException {
        try { return diskOf(ct); }
        catch (FileSystemException e) {
            if (e instanceof ChangedOnDisk || !(Seal.TOO_LONG.equals(e.getReason()) || Seal.NOT_TEXT.equals(e.getReason()))) throw e;
            boolean there = ds == null || (move || !flag ? platform.exists(ds, LinkOption.NOFOLLOW_LINKS) : platform.exists(ds));
            if (!there) throw move && flag ? new NoSuchFileException(cs.toString(), ct.toString(), null) : new NoSuchFileException(cs.toString());
            if (!move && !Seal.WINDOWS) throw e;
            FileSystemException n = new FileSystemException(cs.toString(), ct.toString(), e.getReason());
            n.setStackTrace(e.getStackTrace());
            throw n;
        }
    }

    @Override public void move(Path source, Path target, CopyOption... options) throws IOException {
        boolean atomic = Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE);
        Path cs = u(source), ct = u(target), ds;
        try { ds = diskOf(cs); }
        catch (FileSystemException e) {
            // a source name the layer refuses, said as an atomic move's rename says it: for the pair, after it has found both folders
            if (atomic && (Seal.TOO_LONG.equals(e.getReason()) || Seal.NOT_TEXT.equals(e.getReason()))) {
                Path up = ct.toAbsolutePath().normalize().getParent(), upDisk = up == null ? null : diskOf(up);
                if (up != null && !Files.isDirectory(upDisk == null ? up : upDisk)) throw new NoSuchFileException(cs.toString(), ct.toString(), null);
                throw new FileSystemException(cs.toString(), ct.toString(), e.getReason());
            }
            throw e;
        }
        Path dt = diskOfTarget(cs, ds, ct, true, atomic);
        if (ds == null || dt == null) { super.move(source, target, options); return; }
        notOut(cs, ds, false);
        notOut(ct, dt, false);
        if (!atomic) try { platform.readAttributes(ds, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); } catch (IOException e) { throw clearly(e, cs, ds); }   // the source first, as the platform's own move looks (an atomic one goes straight to the rename)
        String tn = name(ct);
        IOException noRecord = null;
        boolean made = false;
        try { made = nameFile(dt.getParent(), tn, ct); } catch (IOException e) { noRecord = e; }   // the rename's own error says first, as on a plain disk
        try { platform.move(ds, dt, options); }
        catch (IOException e) { if (made) sealed.dropNameFile(dt.getParent(), tn); throw clearly(e, cs, ds, ct, dt); }
        if (noRecord == null) sealed.madeEntry(dt.getParent(), tn);
        if (noRecord != null) {   // moved where its long name's record could not be made a moment ago: made now, or the move taken back
            try { nameFile(dt.getParent(), tn, ct); }
            catch (IOException again) { try { platform.move(dt, ds, StandardCopyOption.ATOMIC_MOVE); } catch (IOException ignored) { } throw noRecord; }
        }
        if (!ds.equals(dt) && !isBase(ds)) sealed.dropNameFile(ds.getParent(), name(cs));
    }

    // ---- a link out of the library ----

    /** Refused (LinkOutOfTheLibrary, naming the link) when the way to {@code disk} passes a link out of the library; see {@link #linkOut}. */
    private void notOut(Path clear, Path disk, boolean last) throws IOException {
        Path link = linkOut(clear, disk, last);
        if (link != null) throw new LinkOutOfTheLibrary(link.toString(), link.equals(clear.toAbsolutePath().normalize()) ? null : clear.toString());
    }

    /**
     * The clear path of the link that points outside the root on the way to {@code disk} (through its last name too when {@code last}),
     * null when the way stays inside: an encrypted library does not follow such a link ({@link LinkOutOfTheLibrary}). One look at the real
     * place of the folder the path lies in (the platform follows every link) answers most calls; only when that lies outside the root, or
     * a name on the way is missing, are the names looked at one by one.
     */
    Path linkOut(Path clear, Path disk, boolean last) throws IOException {
        Path c = clear.toAbsolutePath().normalize(), b = sealed.base(c), real = sealed.real();
        if (b == null || c.equals(b) || real == null) return null;
        Path probe = last ? disk : disk.getParent();
        if (probe == null) return null;
        try { if (probe.toRealPath().startsWith(real)) return null; } catch (IOException missingOrNowhere) { /* looked at name by name */ }
        Path rel = b.relativize(c), relDisk = b.relativize(disk.toAbsolutePath().normalize()), at = b;
        int n = Math.min(rel.getNameCount(), relDisk.getNameCount()), upTo = last ? n : n - 1;
        for (int i = 0; i < upTo; i++) {
            Path next = at.resolve(relDisk.getName(i).toString());
            BasicFileAttributes a = platform.readAttributesIfExists(next, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (a == null) return null;   // nothing beyond a name that is not there
            if (!a.isSymbolicLink()) { at = next; continue; }
            Path t = realish(next.getParent().resolve(platform.readSymbolicLink(next).toString()).normalize());
            if (!t.startsWith(real) && !t.startsWith(sealed.root)) return b.resolve(rel.subpath(0, i + 1).toString());
            at = t;   // a link inside the library: on from where it leads
        }
        return null;
    }

    /** A path with its links followed as far as the names on it are there, the rest as written. */
    private static Path realish(Path p) {
        Path rest = null;
        for (Path a = p; a != null; a = a.getParent()) {
            try { Path r = a.toRealPath(); return rest == null ? r : r.resolve(rest.toString()); }
            catch (IOException notThere) { Path f = a.getFileName(); if (f == null) break; rest = rest == null ? f : f.resolve(rest); }
        }
        return p;
    }

    /**
     * For toRealPath alone, when the names on disk of {@code clear} do not resolve: the plain path beyond a link out of the library on its
     * way (its real place, with the names past the link as written); null when there is none. Every other call is refused there.
     */
    Path beyondLinkOut(Path clear) {
        Path c = clear.toAbsolutePath().normalize(), b = sealed.base(c);
        if (b == null || c.equals(b)) return null;
        Path rel = b.relativize(c), at = b;
        int n = rel.getNameCount();
        try {
            for (int i = 0; i < n - 1; i++) {
                Path next = at.resolve(sealed.diskName(rel.getName(i).toString()));
                BasicFileAttributes a = platform.readAttributesIfExists(next, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (a == null) return null;
                if (!a.isSymbolicLink()) { at = next; continue; }
                Path t = next.toRealPath();
                if (sealed.base(t) != null) { at = t; continue; }   // a link inside the library: on by the names on disk
                Path out = t;
                for (int k = i + 1; k < n; k++) out = out.resolve(rel.getName(k).toString());
                return out;
            }
        } catch (IOException | RuntimeException none) { return null; }
        return null;
    }

    // ---- looks ----

    @Override public boolean isSameFile(Path path, Path path2) throws IOException {
        if (!(path2 instanceof LayerPath l) || l.fs != fs) return super.isSameFile(path, path2);
        Path a = diskOf(u(path)), b = diskOf(u(path2));
        if (a == null || b == null) return super.isSameFile(path, path2);
        notOut(u(path), a, true);
        notOut(u(path2), b, true);
        return a.equals(b) || platform.isSameFile(a, b);
    }

    @Override public boolean isHidden(Path path) throws IOException {
        Path clear = u(path);
        if (fs.platform.getSeparator().equals("\\")) { Path disk = diskOf(clear); return platform.isHidden(disk == null ? clear : disk); }
        return name(clear).startsWith(".");
    }

    @Override public FileStore getFileStore(Path path) throws IOException {
        Path clear = u(path), disk = diskOf(clear);
        if (disk != null) notOut(clear, disk, true);
        try { return platform.getFileStore(disk == null ? clear : disk); } catch (IOException e) { throw clearly(e, clear, disk); }
    }

    @Override public void checkAccess(Path path, AccessMode... modes) throws IOException {
        Path clear = u(path);
        if (rootless(clear)) throw new NoSuchFileException(clear.toString());
        Path disk = diskOf(clear);
        if (disk == null) { super.checkAccess(path, modes); return; }
        notOut(clear, disk, true);
        try { platform.checkAccess(disk, modes); } catch (IOException e) { throw clearly(e, clear, disk); }
    }

    @Override public boolean exists(Path path, LinkOption... options) {
        try {
            Path clear = u(path);
            if (rootless(clear)) return Files.exists(clear, options);
            Path disk = diskOf(clear);
            if (disk == null) return super.exists(path, options);
            if (linkOut(clear, disk, !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS)) != null) return false;   // beyond a link out of the library: not there for it
            return platform.exists(disk, options);
        } catch (KeyProblem p) { throw loud(p); }
        catch (IOException e) { return false; }
    }

    /**
     * A key that cannot be found, for a look that answers yes or no ({@code exists}, {@code isDirectory}): never "not there", which would
     * read as an empty library; the key's own sentence, unchecked, so it reaches whoever asked.
     */
    static UncheckedIOException loud(KeyProblem p) { return new UncheckedIOException(p.getMessage(), p); }

    /**
     * Whether {@code clear} lies under the root while the root is not there (it has no keys then, and nothing under it is there either).
     * The root itself is looked at without its keys: its own name is plain, and a root whose key cannot be found is still a folder.
     */
    private boolean rootless(Path clear) throws IOException {
        Path c = clear.toAbsolutePath().normalize(), b = sealed.base(c);
        return b != null && !c.equals(b) && sealed.keysOrNull() == null;
    }

    /** The disk path for a look; the clear path itself (which is not there) while the root is not, so the platform says so. */
    private Path lookAt(Path clear) throws IOException {
        if (rootless(clear)) return clear;
        Path disk = diskOf(clear);
        return disk == null ? clear : disk;
    }

    @Override public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
        Path clear = u(path);
        Path at;
        try { at = lookAt(clear); } catch (IOException e) { at = clear; }
        return guarded(sized(platform.getFileAttributeView(at, type, options), type), type, clear, at, options);
    }

    /**
     * A file's view as the layer gives it: each call that may touch the disk refused past a link out of the library, and each setting (a
     * time, a mode, an owner: the platform opens a descriptor of the file and closes it) run under the file's lock stripe, as the layer's
     * own closes are, so it never lets go another thread's held lock on the file.
     */
    @SuppressWarnings("unchecked")
    private <V> V guarded(V view, Class<V> type, Path clear, Path at, LinkOption... options) {
        if (view == null || !type.isInterface() || sealed.base(clear.toAbsolutePath().normalize()) == null) return view;
        boolean follow = !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS);
        return (V) Proxy.newProxyInstance(SealedProvider.class.getClassLoader(), new Class<?>[]{type}, (proxy, m, args) -> {
            boolean io = Arrays.asList(m.getExceptionTypes()).contains(IOException.class);
            try {
                if (io) notOut(clear, at, follow);
                if (io && m.getName().startsWith("set")) return SealedChannel.underStripe(keyOf(at, follow), () -> { try { return m.invoke(view, args); } catch (InvocationTargetException e) { throw unwrapped(e); } catch (IllegalAccessException e) { throw new IOException(e); } });
                return m.invoke(view, args);
            } catch (InvocationTargetException e) { throw e.getCause(); }
        });
    }

    private static IOException unwrapped(InvocationTargetException e) {
        Throwable c = e.getCause();
        if (c instanceof IOException io) return io;
        if (c instanceof RuntimeException r) throw r;
        if (c instanceof Error err) throw err;
        return new IOException(c);
    }

    /** The key the layer's lock on a file is taken under: its file key, else its path by the root's real place ({@link SealedRoot#lockKey}). */
    private Object keyOf(Path disk, boolean follow) {
        BasicFileAttributes a = null;
        try { a = follow ? platform.readAttributes(disk, BasicFileAttributes.class) : platform.readAttributes(disk, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (IOException none) { /* by its path */ }
        return sealed.lockKey(a, disk);
    }

    @Override public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
        Path clear = u(path), at = lookAt(clear);
        notOut(clear, at, !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS));
        try { return sized(platform.readAttributes(at, type, options), type); }
        catch (IOException e) { throw clearly(e, clear, at); }
    }

    @Override public <A extends BasicFileAttributes> A readAttributesIfExists(Path path, Class<A> type, LinkOption... options) throws IOException {
        Path clear = u(path), at;
        try { at = lookAt(clear); }
        catch (NoSuchFileException gone) { return null; }   // a folder on the way is missing (before a name too long)
        catch (KeyProblem p) { throw loud(p); }   // a look the platform's callers read as "not there" (Files.isDirectory) says the key's sentence instead
        notOut(clear, at, !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS));
        try { return sized(platform.readAttributesIfExists(at, type, options), type); }
        catch (IOException e) { throw clearly(e, clear, at); }
    }

    @Override public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        Path clear = u(path), at = lookAt(clear);
        notOut(clear, at, !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS));
        Map<String, Object> m;
        try { m = platform.readAttributes(at, attributes, options); } catch (IOException e) { throw clearly(e, clear, at); }
        if (!m.containsKey("size")) return m;
        BasicFileAttributes b = platform.readAttributes(at, BasicFileAttributes.class, options);
        if (!b.isRegularFile()) return m;
        Map<String, Object> out = new HashMap<>(m);
        out.put("size", Seal.clearSizeAtMost(b.size()));
        return out;
    }

    @Override public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
        Path clear = u(path), at = lookAt(clear);
        boolean follow = !Arrays.asList(options).contains(LinkOption.NOFOLLOW_LINKS);
        notOut(clear, at, follow);
        try { SealedChannel.underStripe(keyOf(at, follow), () -> { platform.setAttribute(at, attribute, value, options); return null; }); }   // the platform may open a descriptor of the file to set it
        catch (IOException e) { throw clearly(e, clear, at); }
    }

    // ---- the clear size in what is read of a file ----

    /** {@code a} with the clear size in place of the size on disk, for a regular file. */
    @SuppressWarnings("unchecked")
    static <A> A sized(A a, Class<?> type) {
        if (a == null || !type.isInterface()) return a;
        if (a instanceof BasicFileAttributes b && !b.isRegularFile()) return a;
        boolean attrs = a instanceof BasicFileAttributes, view = a instanceof BasicFileAttributeView;
        if (!attrs && !view) return a;
        return (A) Proxy.newProxyInstance(SealedProvider.class.getClassLoader(), new Class<?>[]{type}, (proxy, m, args) -> {
            try {
                if (attrs && m.getName().equals("size") && m.getParameterCount() == 0) return Seal.clearSizeAtMost(((BasicFileAttributes) a).size());
                Object r = m.invoke(a, args);
                if (view && m.getName().equals("readAttributes") && m.getParameterCount() == 0 && r != null) {
                    Class<?> t = r instanceof PosixFileAttributes ? PosixFileAttributes.class : r instanceof DosFileAttributes ? DosFileAttributes.class : BasicFileAttributes.class;
                    return sized(r, t);
                }
                return r;
            } catch (InvocationTargetException e) { throw e.getCause(); }
        });
    }

    // ---- real names ----

    /** A path of this layer with links followed: through the disk, its names back to clear ones; a plain path when it leads out of the root. */
    Path realPath(LayerPath p, LinkOption... options) throws IOException {
        Path clear = p.d, disk = diskOf(clear);
        if (disk == null) return fs.wrap(clear.toRealPath(options));
        Path real;
        try { real = disk.toRealPath(options); }
        catch (NoSuchFileException e) {
            Path out = beyondLinkOut(clear);   // beyond a link out of the library: a plain path, as stage 1 makes one that leaves the root
            if (out == null) throw clearly(e, clear, disk);
            return fs.wrap(out.toRealPath(options));
        } catch (IOException e) { throw clearly(e, clear, disk); }
        Path c = sealed.clear(real);
        if (c != null) return fs.wrap(c);
        if (sealed.base(real) == null) return fs.wrap(real);
        throw new ChangedOnDisk(clear.toString(), "a name on its way was not written by the library");
    }

    /** The repair primitive ({@link SealedChannel#cutTornEnd}) for a file of this layer. */
    long cutTornEnd(Path path) throws IOException {
        try (FileChannel ch = newFileChannel(path, Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE))) { return ((SealedChannel) ch).cutTornEnd(); }
    }
}
