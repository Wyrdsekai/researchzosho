package org.researchzosho.files;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.util.List;
import java.util.Base64;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The key records of stage 3, byte for byte. The known answers were computed from DESIGN-STAGE3.md's text alone, by a separate program
 * (Python's hmac and hashlib, and the cryptography package's AES-GCM), not from this code: master key 01..20, library key 41..60, nonce
 * a0..ab, library {@code lib_0123456789abcdef}. Then every way a key or a record can be absent, wrong or changed: a plain sentence each,
 * never a key's bytes, never content.
 */
class KeyRecordsTest {
    static final HexFormat HEX = HexFormat.of();
    static final String LIB = "lib_0123456789abcdef";
    static byte[] mk() { byte[] b = new byte[32]; for (int i = 0; i < 32; i++) b[i] = (byte) (1 + i); return b; }
    static byte[] lk() { byte[] b = new byte[32]; for (int i = 0; i < 32; i++) b[i] = (byte) (0x41 + i); return b; }

    static final String MASTER_ID = "b383d3b9ca1ef52af3ff8f7abd9eddfa", KEY_ID = "7582633a3b8c0eedc59a11a209e7377d";
    static final String ROOT_LIBRARY = "22246a66891f5795d1d69852e260e97474f1904f2da0bbf6810e8d51ddf8a887";
    static final String ROOT_RECALLS = "e7097a3fa331917bc70125bbb28d19c5275f5ace9f1c6db3ff9055abe6d5558d";
    static final String WRAPPED = "89525a57000101010101000000000000b383d3b9ca1ef52af3ff8f7abd9eddfa7582633a3b8c0eedc59a11a209e7377da0a1a2a3a4a5a6a7a8a9aaabbcb79760aa461504a2ac3e60cf6eeb7da3b292fc16b2ec6b3dbd6c454a34b9c905edb330f746193c756935078ec558e2";
    static final String RECORD_LIBRARY = "89525a4b0001010101021400000000007582633a3b8c0eedc59a11a209e7377d6c69625f303132333435363738396162636465660000000000000000000000000000000000000000000000000000000000000000000000000000000000000000119eeaa54fbe955e58c7c7a4b3c4e552dd8357d2ff0ac0103640001e7c904e71";
    static final String RECORD_HOME_RECALLS = "89525a4b0001010101010400000000007582633a3b8c0eedc59a11a209e7377d686f6d650000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000006d88550a1a09c718919392bb1437c3bdd230191276d96a22535764fb45ce3775";
    static final String HAND_OVER = "89525a48000100004142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f60";
    static final String MASTER_LINE = "researchzosho-master-key 1 AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA\n";
    static final String KEY_LINE = "researchzosho-key 1 lib_0123456789abcdef QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVpbXF1eX2A\n";

    @TempDir Path tmp;

    @AfterEach void reset() { SwitchHooks.randomness = null; Keys.personFolder(null); }

    static void fixedNonce() { SwitchHooks.randomness = (b, off, len) -> { for (int i = 0; i < len; i++) b[off + i] = (byte) (0xA0 + i); }; }

    @Test
    void everyRecordIsTheKnownAnswerComputedFromTheDesignAlone() {
        MasterKey m = MasterKey.of(mk());
        LibraryKey k = new LibraryKey(lk());
        assertEquals(MASTER_ID, m.idHex());
        assertEquals(KEY_ID, k.idHex());
        assertEquals(ROOT_LIBRARY, HEX.formatHex(k.rootBytes("library")), "the root's 32 bytes, stage 2's input key");
        assertEquals(ROOT_RECALLS, HEX.formatHex(k.rootBytes("recalls")));
        fixedNonce();
        assertEquals(WRAPPED, HEX.formatHex(m.wrap(LIB, lk())));
        assertEquals(RECORD_LIBRARY, HEX.formatHex(RootRecord.make(k, RootRecord.SERVICE, LIB, "library")));
        assertEquals(RECORD_HOME_RECALLS, HEX.formatHex(RootRecord.make(k, RootRecord.PERSON, "home", "recalls")));
        assertEquals(HAND_OVER, HEX.formatHex(KeyFile.handOver(lk())));
        assertEquals(MASTER_LINE, new String(MasterKey.line(mk()), StandardCharsets.US_ASCII));
        assertEquals(KEY_LINE, new String(KeyFile.line(LIB, lk()), StandardCharsets.US_ASCII));
        // the names of a recorded root are the format's under the root's 32 bytes, and the key's 32 bytes are zeroed once taken
        byte[] given = lk();
        new LibraryKey(given);
        assertArrayEquals(new byte[32], given, "the 32 bytes a key is made from are zeroed");
        assertEquals(KEY_ID, MasterKey.keyIdOf(HEX.parseHex(WRAPPED)));
        assertEquals(MASTER_ID, MasterKey.masterIdOf(HEX.parseHex(WRAPPED)));
        assertFalse(k.toString().contains(HEX.formatHex(lk())) || m.toString().contains("0102030405"), "what a key says of itself is its id");
    }

    @Test
    void aWrappedKeyOpensOnlyForItsLibraryUnderItsMasterKeyAndAnyChangeIsSaid() throws Exception {
        MasterKey m = MasterKey.of(mk());
        byte[] w = HEX.parseHex(WRAPPED);
        assertArrayEquals(lk(), m.unwrap(LIB, w));
        assertTrue(m.wrapped(w));
        String other = "lib_ffffffffffffffff";
        KeyProblem lib = assertThrows(KeyProblem.class, () -> m.unwrap(other, w));
        assertEquals("The key the store keeps for the library " + other + " does not open: it was changed, or it is another library's.", lib.getMessage());
        byte[] another = mk(); another[0] ^= 1;
        MasterKey m2 = MasterKey.of(another);
        KeyProblem wrongMaster = assertThrows(KeyProblem.class, () -> m2.unwrap(LIB, w));
        assertEquals("The key of the library " + LIB + " was kept under the master key " + MASTER_ID + ", not under this one (" + m2.idHex() + ").", wrongMaster.getMessage());
        // a byte changed anywhere: the form, the ids, the nonce, the sealed key, the tag
        for (int at : new int[]{5, 9, 12, 20, 40, 50, 70, 100}) {
            byte[] c = w.clone(); c[at] ^= 0x10;
            KeyProblem p = assertThrows(KeyProblem.class, () -> m.unwrap(LIB, c), "byte " + at);
            assertFalse(p.getMessage().contains(HEX.formatHex(lk())) || p.getMessage().contains(HEX.formatHex(c)), "no key and no wrapped key in what is said");
        }
        assertThrows(KeyProblem.class, () -> m.unwrap(LIB, Arrays.copyOf(w, 107)));
    }

    @Test
    void aRootRecordBindsItsPartAndNotItsFolderAndSaysWhatIsWrong() throws Exception {
        LibraryKey k = new LibraryKey(lk());
        Path a = Files.createDirectories(tmp.resolve("a"));
        assertTrue(RootRecord.writeNew(a, HEX.parseHex(RECORD_LIBRARY)));
        assertFalse(RootRecord.writeNew(a, HEX.parseHex(RECORD_HOME_RECALLS)), "never over one that is there");
        Path renamed = Files.move(a, tmp.resolve("a renamed folder"));
        RootRecord r = RootRecord.read(renamed);
        assertEquals(LIB, r.id()); assertEquals(RootRecord.SERVICE, r.holder()); assertEquals(KEY_ID, r.keyIdHex());
        assertTrue(r.opensWith(k, "library"), "a folder renamed or moved still checks");
        assertFalse(r.opensWith(k, "recalls"), "another part does not");
        assertFalse(r.opensWith(new LibraryKey(mk()), "library"), "nor another key");
        byte[] changed = HEX.parseHex(RECORD_LIBRARY); changed[40] ^= 1;   // the id
        assertFalse(RootRecord.parse(changed, "x").opensWith(k, "library"));
        changed = HEX.parseHex(RECORD_LIBRARY); changed[100] ^= 1;   // the tag
        assertFalse(RootRecord.parse(changed, "x").opensWith(k, "library"));
        byte[] form = HEX.parseHex(RECORD_LIBRARY); form[5] = 2;
        KeyProblem p = assertThrows(KeyProblem.class, () -> RootRecord.parse(form, "the folder"));
        assertEquals("The record at the folder that says which key opens this encrypted folder cannot be read: it is in a form this version does not read (made by a newer version?). Put it back from a copy of the folder; without it the folder cannot be read.", p.getMessage());
        assertThrows(KeyProblem.class, () -> RootRecord.parse(Arrays.copyOf(HEX.parseHex(RECORD_LIBRARY), 127), "x"));
        assertNull(RootRecord.read(tmp), "a plain folder has none");
    }

    @Test
    void aHandOverIsFortyBytesAndNothingAfterThem() throws Exception {
        assertEquals(KEY_ID, KeyFile.readHandOver(new ByteArrayInputStream(HEX.parseHex(HAND_OVER))).idHex());
        String said = "The library's key did not come whole from the service, so the library did not start.";
        for (byte[] wrong : new byte[][]{Arrays.copyOf(HEX.parseHex(HAND_OVER), 39), Arrays.copyOf(HEX.parseHex(HAND_OVER), 41), new byte[0], HEX.parseHex(HAND_OVER.replace("89525a48", "89525a49"))})
            assertEquals(said, assertThrows(KeyProblem.class, () -> KeyFile.readHandOver(new ByteArrayInputStream(wrong))).getMessage());
        // its bytes 4 to 7 are its version, 00 01, and two zero bytes: pinned, and a reader takes no other
        assertEquals("89525a4800010000", HAND_OVER.substring(0, 16));
        assertEquals(HAND_OVER, HEX.formatHex(KeyFile.handOver(lk())));
        for (String version : List.of("00020000", "00000000", "01010000", "00010100", "00010001")) {
            byte[] other = HEX.parseHex("89525a48" + version + HAND_OVER.substring(16));
            assertEquals(said, assertThrows(KeyProblem.class, () -> KeyFile.readHandOver(new ByteArrayInputStream(other))).getMessage(), version);
        }
    }

    @Test
    void aKeyLineIsBase64urlWithNoPaddingAndOneLineFeedAndNothingElse() throws Exception {
        Path f = tmp.resolve("keys").resolve(LIB + ".key"), m = tmp.resolve("accounts-master.key");
        Files.createDirectories(f.getParent());
        String b64 = KEY_LINE.substring(KEY_LINE.lastIndexOf(' ') + 1, KEY_LINE.length() - 1), mb64 = MASTER_LINE.substring(MASTER_LINE.lastIndexOf(' ') + 1, MASTER_LINE.length() - 1);
        assertEquals(43, b64.length(), "43 characters for 32 bytes");
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(lk()), b64);
        assertEquals(43, mb64.length());
        // the known lines read; every other form of them is refused
        writeOwner(f, KEY_LINE);
        assertArrayEquals(lk(), KeyFile.read(f, LIB));
        writeOwner(m, MASTER_LINE);
        assertEquals(MASTER_ID, MasterKey.read(m).idHex());
        char last = b64.charAt(42), sameBytes = (char) (last + 1);   // the last letter's two spare bits set: the decoder gives the same 32 bytes
        assertArrayEquals(lk(), Base64.getUrlDecoder().decode(b64.substring(0, 42) + sameBytes), "the other form decodes to the same bytes");
        for (String wrong : List.of(KEY_LINE.replace(b64, b64 + "="), KEY_LINE.replace("\n", "\r\n"), KEY_LINE.strip(), KEY_LINE + "\n", " " + KEY_LINE,
                KEY_LINE.replace(b64, b64.substring(0, 42) + sameBytes), KEY_LINE.replace(b64, b64.substring(0, 41) + "+" + b64.charAt(42)),
                KEY_LINE.replace(b64, Base64.getEncoder().encodeToString(lk())), KEY_LINE.replace(b64, b64.substring(1)))) {
            writeOwner(f, wrong);
            assertEquals("The file at " + f + " is not the key file of " + LIB + " (it was changed, or it is another key's).", assertThrows(KeyProblem.class, () -> KeyFile.read(f, LIB)).getMessage(), wrong);
        }
        char mlast = mb64.charAt(42);
        for (String wrong : List.of(MASTER_LINE.replace(mb64, mb64 + "="), MASTER_LINE.replace("\n", "\r\n"), MASTER_LINE.strip(), MASTER_LINE.replace(mb64, mb64.substring(0, 42) + (char) (mlast + 1)))) {
            writeOwner(m, wrong);
            assertEquals("The file at " + m + " is not a master key this program made.", assertThrows(KeyProblem.class, () -> MasterKey.read(m)).getMessage(), wrong);
        }
    }

    /** {@code text} as a key file's content, readable by its owner alone (on Windows its access list its owner's, the system's and the administrators'). */
    static void writeOwner(Path f, String text) throws IOException {
        Files.writeString(f, text, StandardCharsets.US_ASCII);
        if (OwnerOnly.acl(f)) OwnerOnly.made(f, false);
        else Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
    }

    /** That {@code p} is its owner's alone: its mode (Linux, macOS: {@code mode}), or on Windows its access list. */
    static void ownersAlone(Path p, String mode) throws IOException {
        if (OwnerOnly.acl(p)) assertNull(OwnerOnly.otherAllowed(p), p + "'s access list");
        else assertEquals(mode, PosixFilePermissions.toString(Files.getPosixFilePermissions(p)));
    }

    /** {@code f} made readable by other users of the machine: its mode, or on Windows an entry of its access list for the users' group. */
    static void openToOthers(Path f) throws IOException {
        if (!OwnerOnly.acl(f)) { Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--")); return; }
        AclFileAttributeView v = Files.getFileAttributeView(f, AclFileAttributeView.class);
        UserPrincipal users = f.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("Users");
        List<AclEntry> acl = new ArrayList<>(v.getAcl());
        acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(users).setPermissions(EnumSet.of(AclEntryPermission.READ_DATA)).build());
        v.setAcl(acl);
    }

    @Test
    void keyFilesAreTheOwnersAloneMadeOnceAndSayWhoseTheyAre() throws Exception {
        Path folder = tmp.resolve("keys");
        Path f = KeyFile.write(folder, LIB, lk());
        assertEquals(KEY_LINE, Files.readString(f));
        ownersAlone(f, "rw-------");
        ownersAlone(folder, "rwx------");
        assertArrayEquals(lk(), KeyFile.read(f, LIB));
        assertEquals("There is a key file at " + f + " already; it was left as it is.", assertThrows(KeyProblem.class, () -> KeyFile.write(folder, LIB, mk())).getMessage());
        assertEquals(KEY_LINE, Files.readString(f), "never written over");
        assertEquals("The file at " + f + " is not the key file of lib_ffffffffffffffff (it was changed, or it is another key's).", assertThrows(KeyProblem.class, () -> KeyFile.read(f, "lib_ffffffffffffffff")).getMessage());
        openToOthers(f);
        String refused = assertThrows(KeyProblem.class, () -> KeyFile.read(f, LIB)).getMessage();
        if (OwnerOnly.acl(f)) assertTrue(refused.startsWith("The key file at " + f + " can be read or changed by other users of this computer (") && refused.contains("icacls"), refused);
        else assertEquals("The key file at " + f + " can be read or changed by other users of this machine. Make it readable by its owner alone (chmod 600 " + f + "); until then it is not used.", refused);
        assertThrows(NoSuchFileException.class, () -> KeyFile.read(folder.resolve("none.key"), "none"));
        Path m = tmp.resolve("service").resolve("accounts-master.key");
        String id = MasterKey.make(m);
        assertEquals(id, MasterKey.read(m).idHex());
        ownersAlone(m, "rw-------");
        assertEquals("There is a master key at " + m.toAbsolutePath().normalize() + " already; it was left as it is.", assertThrows(KeyProblem.class, () -> MasterKey.make(m)).getMessage());
        Files.writeString(m, "researchzosho-master-key 1 not-a-key\n");
        assertEquals("The file at " + m.toAbsolutePath().normalize() + " is not a master key this program made.", assertThrows(KeyProblem.class, () -> MasterKey.read(m)).getMessage());
    }

    @Test
    void aPersonsLibraryOpensWithItsKeyFileAndSaysSoPlainlyWithoutIt() throws Exception {
        Path keys = tmp.resolve("keys"), lib = Files.createDirectories(tmp.resolve("own library"));
        Keys.personFolder(() -> keys);
        SwitchHooks.seen(keys);
        KeyFile.write(keys, LIB, lk());
        Keys.record(lib, new LibraryKey(lk()), RootRecord.PERSON, LIB, Layer.LIBRARY);
        Path root = Layer.root(lib);
        assertTrue(Layer.encrypted(root));
        Files.writeString(root.resolve("harbour.md"), "The harbour was built in stages.\n");
        assertEquals("The harbour was built in stages.\n", Files.readString(root.resolve("harbour.md")));
        assertEquals(HEX.formatHex(new LibraryKey(lk()).rootKeys("library", 1).diskName("harbour.md").getBytes(StandardCharsets.US_ASCII)), HEX.formatHex(DiskNames.of(lib).disk("harbour.md").getBytes(StandardCharsets.US_ASCII)), "the names on disk, through the record's key");
        // absent: the folder is read by no one, in a sentence that says where the key belongs
        Keys.letGo(KEY_ID);
        Path f = KeyFile.of(keys, LIB);
        Files.move(f, tmp.resolve("put aside.key"));
        Path again = Files.move(lib, tmp.resolve("own library, moved"));   // another root: read afresh
        String missing = "The library at " + again + " is encrypted, and its key is not on this computer: it belongs at " + f + ". Put back that file (from the copy you keep of it); without it nothing in the folder can be read.";
        IOException absent = assertThrows(IOException.class, () -> Files.readString(Layer.root(again).resolve("harbour.md")));
        assertEquals(missing, absent.getMessage());
        // a look that answers yes or no never says "not there", which would read as an empty library: it says the sentence too
        assertEquals(missing, assertThrows(UncheckedIOException.class, () -> Files.exists(Layer.root(again).resolve("harbour.md"))).getMessage());
        assertEquals(missing, assertThrows(UncheckedIOException.class, () -> Files.isDirectory(Layer.root(again).resolve("raw"))).getMessage());
        assertTrue(Files.isDirectory(Layer.root(again)), "the folder itself is a folder, key or none");
        // another library's key under its name: said, nothing read
        byte[] wrong = lk(); wrong[0] ^= 1;
        KeyFile.write(keys, LIB, wrong);
        Path third = Files.move(again, tmp.resolve("own library, third place"));
        IOException other = assertThrows(IOException.class, () -> Files.readString(Layer.root(third).resolve("harbour.md")));
        assertEquals("The key at " + f + " does not open the folder at " + third + ": it is another key, or one of the two was changed. Put back the right key file; nothing in the folder was read.", other.getMessage());
        // the right one back: read again
        Files.delete(f); Files.move(tmp.resolve("put aside.key"), f);
        Path fourth = Files.move(third, tmp.resolve("own library, back"));
        assertEquals("The harbour was built in stages.\n", Files.readString(Layer.root(fourth).resolve("harbour.md")));
    }
}
