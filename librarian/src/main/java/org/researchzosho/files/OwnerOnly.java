package org.researchzosho.files;

import com.sun.nio.file.ExtendedOpenOption;
import com.sun.security.auth.module.UnixSystem;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A key's file, and the folder it lies in, as the program reads or makes them (stage 4a): readable and changeable by the user who runs the
 * program alone. A folder's group that is the user's own private group (named as the user, their primary group) counts as the user.
 *
 * <p>A key file is opened without following a link (the system refuses a link at the open itself), the file opened is the file looked at
 * before the open (the same device and file number; on Windows the file is opened so that it cannot be renamed or removed while it is
 * open), and its owner and its permissions are those of a file of its owner's alone. Its bytes are read from the opened file. Java 21 has
 * no way to read the attributes of an open descriptor; the look after the open, compared with the look before, stands for it, and the
 * folder's check (nobody else may change it) leaves no one else a way to put another file in its place in between.
 *
 * <p>On Linux and macOS: the file's owner is this user, and its group and others have no permission; a key folder of the person's ({@code
 * keys/}) is this user's, and its group and others neither read nor write it; the folder of any other key file is not writable by its group
 * or others. On Windows, where files have access lists in place of permissions: the owner is this user, the system or the administrators,
 * and every entry that allows anything to anyone else is refused; a file or folder the program makes is given exactly those three.
 */
final class OwnerOnly {
    private OwnerOnly() { }

    /** The most a key's file holds: a key line is under a hundred bytes. */
    static final int MOST = 4096;

    /** Whether the disk {@code p} lies on keeps modes (Linux, macOS), asked of the platform's own file system, under any layer. */
    static boolean posix(Path p) { return Layer.platform(p).getFileSystem().supportedFileAttributeViews().contains("posix"); }
    /** Whether it keeps access lists in their place (Windows), asked the same way. */
    static boolean acl(Path p) { return !posix(p) && Layer.platform(p).getFileSystem().supportedFileAttributeViews().contains("acl"); }

    /**
     * The bytes of the key file {@code file} ({@code what}: "master key", "key file"), checked: a link, a folder, a file another user may
     * read or change, or a file that changed between the look and the open, is a {@link KeyProblem}. Absent: {@link NoSuchFileException}.
     */
    static byte[] read(Path file, String what) throws IOException {
        Path f = file.toAbsolutePath().normalize();
        BasicFileAttributes before = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);   // absent: NoSuchFileException
        if (!before.isRegularFile()) throw notItself(f, what);
        List<OpenOption> o = new ArrayList<>(List.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        if (acl(f)) o.add(ExtendedOpenOption.NOSHARE_DELETE);   // Windows: not renamed or removed while it is open
        FileChannel ch;
        try { ch = FileChannel.open(f, o.toArray(new OpenOption[0])); }
        catch (NoSuchFileException gone) { throw gone; }
        catch (FileSystemException link) {   // a link put there since the look: the system refuses it at the open
            if (Files.isSymbolicLink(f)) throw notItself(f, what);
            throw link;
        }
        try (ch) {
            BasicFileAttributes after = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || !same(before, after)) throw new KeyProblem("The " + what + " at " + f + " changed while it was read, so it was not used. Read it again when nothing else is changing it.");
            file(f, what);
            long size = ch.size();
            if (size > MOST) return new byte[0];   // not a key's file: its reader says so
            ByteBuffer b = ByteBuffer.allocate((int) size);
            while (b.hasRemaining() && ch.read(b) >= 0) { }
            byte[] out = Arrays.copyOf(b.array(), b.position());
            Arrays.fill(b.array(), (byte) 0);
            return out;
        }
    }

    private static KeyProblem notItself(Path f, String what) {
        return new KeyProblem("The " + what + " at " + f + " is not a file of its own (a link or a folder is not taken). Put the " + what + " itself there.");
    }

    /** Whether two looks are of one file: its device and number where the system gives them, else its making time, size and change time. */
    static boolean same(BasicFileAttributes a, BasicFileAttributes b) {
        if (a.fileKey() != null || b.fileKey() != null) return Objects.equals(a.fileKey(), b.fileKey());
        return a.creationTime().equals(b.creationTime()) && a.size() == b.size() && a.lastModifiedTime().equals(b.lastModifiedTime());
    }

    /** A key's file of its owner's alone, or a {@link KeyProblem} that says how to make it so. */
    static void file(Path f, String what) throws IOException {
        if (posix(f)) {
            int uid = (Integer) Files.getAttribute(f, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            if (uid != me()) throw new KeyProblem("The " + what + " at " + f + " belongs to the user " + ownerName(f) + ", not to " + myName() + ", who runs this program. Make it theirs: chown " + myName() + " " + f + "; until then it is not used.");
            for (PosixFilePermission x : Files.getPosixFilePermissions(f, LinkOption.NOFOLLOW_LINKS))
                if (x != PosixFilePermission.OWNER_READ && x != PosixFilePermission.OWNER_WRITE && x != PosixFilePermission.OWNER_EXECUTE)
                    throw new KeyProblem("The " + what + " at " + f + " can be read or changed by other users of this machine. Make it readable by its owner alone (chmod 600 " + f + "); until then it is not used.");
        } else if (acl(f)) {
            String other = otherAllowed(f);
            if (other != null) throw new KeyProblem("The " + what + " at " + f + " can be read or changed by other users of this computer (" + other + "). Give it to its owner alone: icacls \"" + f + "\" /inheritance:r /grant:r \"%USERNAME%:F\" SYSTEM:F Administrators:F; until then it is not used.");
        }
    }

    /**
     * A folder of key files checked: not a link, this user's on Linux and macOS, and, with {@code secret} (the person's {@code keys/}), its
     * group and others neither read nor write it; else (the folder of a master key or of a key file given) not writable by them.
     */
    static void folder(Path folder, boolean secret) throws IOException {
        Path d = folder.toAbsolutePath().normalize();
        BasicFileAttributes a;
        try { a = Files.readAttributes(d, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException none) { return; }   // not there: nothing in it to read
        String said = secret ? "The key folder " + d : "The folder " + d + " that holds a key";
        if (!a.isDirectory()) throw new KeyProblem(said + " is not a folder of its own (a link is not taken). Put the folder itself there.");
        if (posix(d)) {
            int uid = (Integer) Files.getAttribute(d, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            if (secret && uid != me()) throw new KeyProblem(said + " belongs to the user " + ownerName(d) + ", not to " + myName() + ", who runs this program. Make it theirs: chown " + myName() + " " + d + "; until then no key in it is used.");
            if (!secret && uid != me() && uid != 0) throw new KeyProblem(said + " belongs to the user " + ownerName(d) + ", who could put another key in its place. Keep the key in a folder of " + myName() + "'s; until then it is not used.");
            Set<PosixFilePermission> p = Files.getPosixFilePermissions(d, LinkOption.NOFOLLOW_LINKS);
            if (ownGroup(d)) { p = EnumSet.copyOf(p); p.remove(PosixFilePermission.GROUP_READ); p.remove(PosixFilePermission.GROUP_WRITE); }   // a group of this user's alone, as most Linux systems give each user
            if (secret) {
                for (PosixFilePermission x : List.of(PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE))
                    if (p.contains(x)) throw new KeyProblem(said + " can be read or changed by other users of this machine. Make it its owner's alone (chmod 700 " + d + "); until then no key in it is used.");
            } else if (p.contains(PosixFilePermission.GROUP_WRITE) || p.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new KeyProblem(said + " can be changed by other users of this machine, who could put another key in its place. Make it writable by its owner alone (chmod go-w " + d + "); until then the key is not used.");
            }
        } else if (acl(d) && secret) {
            String other = otherAllowed(d);
            if (other != null) throw new KeyProblem(said + " can be read or changed by other users of this computer (" + other + "). Give it to its owner alone: icacls \"" + d + "\" /inheritance:r /grant:r \"%USERNAME%:(OI)(CI)F\" SYSTEM:(OI)(CI)F Administrators:(OI)(CI)F; until then no key in it is used.");
        }
    }

    /**
     * {@code content} written as the new file {@code f}, readable by its owner alone: written beside it, then linked to its name, so the name
     * holds all of it or nothing, and never over a file that is there ({@code what} names it in the sentence then).
     */
    static void writeNew(Path f, byte[] content, String what) throws IOException {
        Path tmp = f.resolveSibling(f.getFileName() + ".t" + Long.toHexString(System.nanoTime() ^ ProcessHandle.current().pid()));
        try {
            try { Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); }
            catch (UnsupportedOperationException notPosix) { Files.createFile(tmp); }
            made(tmp, false);
            Files.write(tmp, content, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
            try { Files.createLink(f, tmp); }
            catch (FileAlreadyExistsException there) { throw new KeyProblem("There is a " + what + " at " + f + " already; it was left as it is."); }
            catch (UnsupportedOperationException | FileSystemException noLinks) {   // a disk with no hard links: the move refuses a name that is there
                try { Files.move(tmp, f); } catch (FileAlreadyExistsException there) { throw new KeyProblem("There is a " + what + " at " + f + " already; it was left as it is."); }
            }
        } finally { Files.deleteIfExists(tmp); }
    }

    /** A key folder made, its owner's alone (0700; on Windows its access list), or checked when it is there. */
    static void folderMade(Path folder) throws IOException {
        if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) { folder(folder, true); return; }
        try { Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))); }
        catch (UnsupportedOperationException notPosix) { Files.createDirectories(folder); }
        made(folder, true);
        folder(folder, true);
    }

    /** A file the program has just made, before anything is written into it: on Windows its access list made its owner's, the system's and the administrators' alone. */
    static void made(Path p, boolean folder) throws IOException {
        if (!acl(p)) return;
        AclFileAttributeView v = Files.getFileAttributeView(p, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        Set<AclEntryFlag> flags = folder ? EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT) : EnumSet.noneOf(AclEntryFlag.class);
        List<AclEntry> acl = new ArrayList<>();
        for (UserPrincipal u : allowed()) acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(u).setPermissions(EnumSet.allOf(AclEntryPermission.class)).setFlags(flags).build());
        v.setAcl(acl);
        String other = otherAllowed(p);
        if (other != null) throw new KeyProblem("The access list of " + p + " could not be made its owner's alone (" + other + " keeps access); nothing was written into it.");
    }

    /** The first principal other than this user, the system and the administrators that an entry allows to read or change {@code p}; null for none. */
    static String otherAllowed(Path p) throws IOException {
        AclFileAttributeView v = Files.getFileAttributeView(p, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        List<UserPrincipal> ok = allowed();
        Set<AclEntryPermission> reach = EnumSet.of(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA, AclEntryPermission.WRITE_ACL,
                AclEntryPermission.WRITE_OWNER, AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD);
        UserPrincipal owner = v.getOwner();
        if (!ok.contains(owner)) return "its owner " + owner.getName();
        for (AclEntry e : v.getAcl()) {
            if (e.type() != AclEntryType.ALLOW || e.flags().contains(AclEntryFlag.INHERIT_ONLY) || ok.contains(e.principal())) continue;
            for (AclEntryPermission x : e.permissions()) if (reach.contains(x)) return e.principal().getName();
        }
        return null;
    }

    /** This user, the system and the administrators, as the platform names them (Windows). */
    private static List<UserPrincipal> allowed() throws IOException {
        UserPrincipalLookupService l = Path.of("").toAbsolutePath().getFileSystem().getUserPrincipalLookupService();
        List<UserPrincipal> out = new ArrayList<>();
        out.add(l.lookupPrincipalByName(System.getProperty("user.name")));
        for (String[] names : new String[][]{{"S-1-5-18", "NT AUTHORITY\\SYSTEM", "SYSTEM"}, {"S-1-5-32-544", "BUILTIN\\Administrators", "Administrators"}}) {
            for (String n : names) { try { out.add(l.lookupPrincipalByName(n)); break; } catch (IOException | UnsupportedOperationException notThatName) { /* the next form */ } }
        }
        return out;
    }

    /**
     * Whether a folder's group is this user's own group: the user's primary group, named as the user is (the private group most Linux
     * systems make for each user, which nobody else is in). Its read and write bits are then the owner's own; any other group's are others'.
     */
    static boolean ownGroup(Path d) {
        try {
            UnixSystem u = new UnixSystem();
            int gid = (Integer) Files.getAttribute(d, "unix:gid", LinkOption.NOFOLLOW_LINKS);
            return gid == u.getGid() && Files.readAttributes(d, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS).group().getName().equals(u.getUsername());
        } catch (IOException | RuntimeException unknown) { return false; }
    }

    private static int me() { return (int) new UnixSystem().getUid(); }
    private static String myName() { return new UnixSystem().getUsername(); }
    private static String ownerName(Path p) { try { return Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName(); } catch (IOException e) { return "?"; } }
}
