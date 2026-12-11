package org.researchzosho.files;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A key's file and its folder as the program reads them (stage 4a, the keys review's L6): a link is refused at the open, the file read is
 * the file looked at, its owner and its permissions are its owner's alone, a person's key folder is read and changed by nobody else and the
 * folder of any other key is changed by nobody else; each refusal says how to put it right. On Windows the file's access list stands for
 * its permissions: its owner's, the system's and the administrators' alone, set so when the program makes it.
 */
class KeyFileChecksTest {
    @TempDir Path tmp;
    static final String LIB = "lib_0123456789abcdef";

    static byte[] key(int b) { byte[] k = new byte[32]; Arrays.fill(k, (byte) b); return k; }

    @Test
    void aKeyFileIsReadAsItselfAndItsOwnersAloneOrRefusedWithWhatToDo() throws Exception {
        Path keys = tmp.resolve("keys");
        Path f = KeyFile.write(keys, LIB, key(7));
        assertArrayEquals(key(7), KeyFile.readIn(keys, LIB));
        assertArrayEquals(key(7), KeyFile.read(f, LIB));
        Assumptions.assumeTrue(OwnerOnly.posix(f), "the modes of Linux and macOS (Windows: its own test)");
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(keys)), "the folder made its owner's alone");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
        Path fa = f.toAbsolutePath().normalize();
        // a link in its place: refused at the open, by the system
        Path real = Files.move(f, tmp.resolve("elsewhere.key"));
        Files.createSymbolicLink(f, real);
        assertEquals("The key file at " + fa + " is not a file of its own (a link or a folder is not taken). Put the key file itself there.", assertThrows(KeyProblem.class, () -> KeyFile.readIn(keys, LIB)).getMessage());
        Files.delete(f);
        Files.move(real, f);
        // readable by others
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals("The key file at " + fa + " can be read or changed by other users of this machine. Make it readable by its owner alone (chmod 600 " + fa + "); until then it is not used.", assertThrows(KeyProblem.class, () -> KeyFile.readIn(keys, LIB)).getMessage());
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
        // the key folder read or changed by others
        Path ka = keys.toAbsolutePath().normalize();
        for (String mode : List.of("rwx---r-x", "rwx----w-", "rwx---rwx")) {
            Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString(mode));
            assertEquals("The key folder " + ka + " can be read or changed by other users of this machine. Make it its owner's alone (chmod 700 " + ka + "); until then no key in it is used.", assertThrows(KeyProblem.class, () -> KeyFile.readIn(keys, LIB)).getMessage(), mode);
            assertEquals("The key folder " + ka + " can be read or changed by other users of this machine. Make it its owner's alone (chmod 700 " + ka + "); until then no key in it is used.", assertThrows(KeyProblem.class, () -> KeyFile.write(keys, "lib_00000000000000aa", key(1))).getMessage(), mode + ": and nothing written into it");
        }
        // a group of the person's own (their private group): theirs; another group's read is others'
        Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rwxrwx---"));
        if (OwnerOnly.ownGroup(keys)) assertArrayEquals(key(7), KeyFile.readIn(keys, LIB), "the user's own private group is the user");
        else assertThrows(KeyProblem.class, () -> KeyFile.readIn(keys, LIB), "a group of others is others");
        Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rwx------"));
        // a key file given (a take's --key-file) lies in a folder others may read, not change
        Path given = Files.createDirectories(tmp.resolve("handed"));
        Files.setPosixFilePermissions(given, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path copy = Files.copy(f, given.resolve(LIB + ".key"));
        assertArrayEquals(key(7), KeyFile.read(copy, LIB));
        Files.setPosixFilePermissions(given, PosixFilePermissions.fromString("rwxr-xrwx"));
        Path ga = given.toAbsolutePath().normalize();
        assertEquals("The folder " + ga + " that holds a key can be changed by other users of this machine, who could put another key in its place. Make it writable by its owner alone (chmod go-w " + ga + "); until then the key is not used.", assertThrows(KeyProblem.class, () -> KeyFile.read(copy, LIB)).getMessage());
        // a file of another user's, where the machine has one to show (a system file): its owner is named
        Path theirs = Path.of("/etc/hosts");
        Assumptions.assumeTrue(Files.isRegularFile(theirs) && (Integer) Files.getAttribute(theirs, "unix:uid") != (Integer) Files.getAttribute(f, "unix:uid"), "a file of another user's to read");
        KeyProblem other = assertThrows(KeyProblem.class, () -> OwnerOnly.file(theirs, "key file"));
        assertTrue(other.getMessage().startsWith("The key file at /etc/hosts belongs to the user ") && other.getMessage().contains(", who runs this program. Make it theirs: chown "), other.getMessage());
    }

    @Test
    void theMasterKeyIsMadeWholeItsOwnersAloneAndReadAsItself() throws Exception {
        Path folder = Files.createDirectories(tmp.resolve("service")), m = folder.resolve("accounts-master.key");
        String id = MasterKey.make(m);
        assertEquals(id, MasterKey.read(m).idHex());
        try (var s = Files.list(folder)) { assertEquals(List.of(m), s.toList(), "nothing left beside it"); }
        Assumptions.assumeTrue(OwnerOnly.posix(m), "the modes of Linux and macOS");
        Path ma = m.toAbsolutePath().normalize();
        Path real = Files.move(m, tmp.resolve("kept-away.key"));
        Files.createSymbolicLink(m, real);
        assertEquals("The master key at " + ma + " is not a file of its own (a link or a folder is not taken). Put the master key itself there.", assertThrows(KeyProblem.class, () -> MasterKey.read(m)).getMessage());
        Files.delete(m);
        Files.move(real, m);
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxrwxrwx"));
        Path fa = folder.toAbsolutePath().normalize();
        String changed = "The folder " + fa + " that holds a key can be changed by other users of this machine, who could put another key in its place. Make it writable by its owner alone (chmod go-w " + fa + "); until then the key is not used.";
        assertEquals(changed, assertThrows(KeyProblem.class, () -> MasterKey.read(m)).getMessage());
        assertEquals(changed, assertThrows(KeyProblem.class, () -> MasterKey.make(folder.resolve("another.key"))).getMessage(), "and none is made there");
        assertFalse(Files.exists(folder.resolve("another.key")));
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertEquals(id, MasterKey.read(m).idHex(), "a folder others read and do not change is fine for a master key");
    }

    @Test
    void twoLooksAreOfOneFileByItsDeviceAndNumber() throws Exception {
        Path a = Files.writeString(tmp.resolve("a"), "one"), b = Files.writeString(tmp.resolve("b"), "one");
        BasicFileAttributes a1 = Files.readAttributes(a, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS), a2 = Files.readAttributes(a, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        BasicFileAttributes b1 = Files.readAttributes(b, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        assertTrue(OwnerOnly.same(a1, a2));
        Assumptions.assumeTrue(a1.fileKey() != null, "a system that numbers its files (Windows: the open file cannot be replaced)");
        assertFalse(OwnerOnly.same(a1, b1), "another file, the same size and content");
        Path c = Files.move(b, a, StandardCopyOption.REPLACE_EXISTING);
        assertFalse(OwnerOnly.same(a1, Files.readAttributes(c, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)), "a file put in its place");
    }

    /** Windows: what the program makes is its owner's, the system's and the administrators' alone; an entry for anyone else is refused. */
    @Test
    void onWindowsTheAccessListStandsForTheModes() throws Exception {
        Path keys = tmp.resolve("keys");
        Path f = KeyFile.write(keys, LIB, key(9));
        Assumptions.assumeTrue(OwnerOnly.acl(f), "Windows' access lists");
        assertNull(OwnerOnly.otherAllowed(f), "made its owner's alone");
        assertNull(OwnerOnly.otherAllowed(keys));
        assertArrayEquals(key(9), KeyFile.readIn(keys, LIB));
        AclFileAttributeView v = Files.getFileAttributeView(f, AclFileAttributeView.class);
        UserPrincipal users = f.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("Users");
        List<AclEntry> acl = new ArrayList<>(v.getAcl());
        acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(users).setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build());
        v.setAcl(acl);
        KeyProblem p = assertThrows(KeyProblem.class, () -> KeyFile.readIn(keys, LIB));
        assertTrue(p.getMessage().startsWith("The key file at " + f.toAbsolutePath().normalize() + " can be read or changed by other users of this computer (") && p.getMessage().contains("icacls"), p.getMessage());
        Path m = tmp.resolve("service").resolve("accounts-master.key");
        MasterKey.make(m);
        assertNull(OwnerOnly.otherAllowed(m));
        Path real = tmp.resolve("real.key");
        Files.copy(m, real);
        Files.delete(m);
        try { Files.createSymbolicLink(m, real); }
        catch (IOException | UnsupportedOperationException noLinks) { Assumptions.abort("this account may not make links"); }
        assertThrows(KeyProblem.class, () -> MasterKey.read(m), "a link is refused");
    }
}
