package org.researchzosho.files;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The record an encrypted root holds, in clear, under the name {@link #NAME} (stage 3): "this folder is encrypted, with the key
 * such-and-such". It is not in the layer's form, so a listing of the root leaves it out, and it is removed last with the root. A missing
 * key is named by it without the key; a wrong key fails its tag before any file is read.
 *
 * <p>128 bytes: magic 89 52 5A 4B (0-3); version 1 (4-5); the layer's format 1 (6); the name scheme 1 (7); 1 = HKDF-SHA-512 (8); who
 * holds the key, 1 = a person's key file, 2 = a service's store (9); the length n of the key's id, 1 to 64 (10); zero (11-15); the key id
 * (16-31); the key's id (a library's id, or {@code home}), ASCII, zero-padded (32-95); the tag, the first 32 bytes of HMAC-SHA-512 under
 * the key's record key of bytes 0-95 and the PART the root is ("library", "recalls", ...), not the folder's name, so a folder renamed or
 * moved still checks (96-127).
 */
public final class RootRecord {
    /** The record's name in the root. */
    public static final String NAME = "researchzosho-encrypted";
    public static final int PERSON = 1, SERVICE = 2;
    static final byte[] MAGIC = {(byte) 0x89, 'R', 'Z', 'K'};
    static final int LENGTH = 128;
    /** A key's id: a library's ({@code lib_} and hex), or {@code home}, as a file's name and a store's row can carry it. */
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final byte[] bytes;
    private final int holder, scheme;
    private final String id, keyIdHex;

    private RootRecord(byte[] bytes) {
        this.bytes = bytes;
        this.scheme = bytes[7];
        this.holder = bytes[9];
        this.id = new String(bytes, 32, bytes[10], StandardCharsets.US_ASCII);
        this.keyIdHex = HexFormat.of().formatHex(bytes, 16, 32);
    }

    /** Who holds the key: {@link #PERSON} or {@link #SERVICE}. */
    public int holder() { return holder; }
    /** The key's id: the library's, or {@code home}. */
    public String id() { return id; }
    /** The key id in hex. */
    public String keyIdHex() { return keyIdHex; }
    int scheme() { return scheme; }
    byte[] bytes() { return bytes.clone(); }

    @Override public String toString() { return "the record of an encrypted root (key " + keyIdHex + " of " + id + ", held by " + (holder == PERSON ? "a person's key file" : "a service's store") + ")"; }

    /** Whether {@code s} is a key's id a record can carry. */
    public static boolean idOk(String s) { return s != null && ID.matcher(s).matches(); }

    /** The record's 128 bytes for {@code key}, held by {@code holder}, under the key's id {@code id}, for the root of {@code part}. */
    static byte[] make(LibraryKey key, int holder, String id, String part) {
        if (!idOk(id)) throw new IllegalArgumentException("not a key's id: " + id);
        if (holder != PERSON && holder != SERVICE) throw new IllegalArgumentException("holder " + holder);
        byte[] b = new byte[LENGTH];
        System.arraycopy(MAGIC, 0, b, 0, 4);
        b[4] = 0; b[5] = 1; b[6] = (byte) Seal.VERSION; b[7] = 1; b[8] = (byte) Seal.KDF_HKDF_SHA512; b[9] = (byte) holder;
        byte[] i = id.getBytes(StandardCharsets.US_ASCII);
        b[10] = (byte) i.length;
        System.arraycopy(key.id(), 0, b, 16, 16);
        System.arraycopy(i, 0, b, 32, i.length);
        System.arraycopy(key.recordTag(b, part), 0, b, 96, 32);
        return b;
    }

    /** Whether {@code name} is a record's temporary file, left in its folder when a crash stopped its writing. */
    public static boolean leftover(String name) { return name.startsWith(NAME + ".t"); }

    /** Whether {@code folder} holds a record (a file of that name; not looked into). */
    public static boolean in(Path folder) { return folder != null && Files.exists(Layer.platform(folder).resolve(NAME), LinkOption.NOFOLLOW_LINKS); }

    /** The record in {@code folder} (a path of the platform); null when there is none. One that is not a record: a {@link KeyProblem}. */
    public static RootRecord read(Path folder) throws IOException {
        Path f = Layer.platform(folder).resolve(NAME);
        byte[] b;
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) throw changed(folder, "it is not a file");
                return null;
            }
            b = Files.readAllBytes(f);
        } catch (NoSuchFileException gone) { return null; }
        return parse(b, folder);
    }

    static RootRecord parse(byte[] b, Object folder) throws KeyProblem {
        if (b.length < 4 || !Arrays.equals(b, 0, 4, MAGIC, 0, 4)) throw new KeyProblem(FOREIGN.replace("{0}", String.valueOf(folder)));   // not a record at all: a file of someone's own of that name
        if (b.length != LENGTH) throw changed(folder, "it was cut or changed");
        if (b[4] != 0 || b[5] != 1 || b[6] != Seal.VERSION || b[8] != Seal.KDF_HKDF_SHA512) throw changed(folder, "it is in a form this version does not read (made by a newer version?)");
        if (b[7] != 1) throw changed(folder, "its names are in a form this version does not read (made by a newer version?)");
        if (b[9] != PERSON && b[9] != SERVICE) throw changed(folder, "it was changed");
        for (int i = 11; i < 16; i++) if (b[i] != 0) throw changed(folder, "it was changed");
        int n = b[10];
        if (n < 1 || n > 64) throw changed(folder, "it was changed");
        for (int i = 32 + n; i < 96; i++) if (b[i] != 0) throw changed(folder, "it was changed");
        if (!idOk(new String(b, 32, n, StandardCharsets.US_ASCII))) throw changed(folder, "it was changed");
        return new RootRecord(b.clone());
    }

    /** The sentence of a folder that holds a file of the record's name which is no record ({0}: the folder): a person's own note, say. */
    public static final String FOREIGN = "The folder at {0} holds a file named " + NAME + " that this program did not write, so nothing in it was read or written. If this folder is not an encrypted library, that file is not one this program wrote: move it out of the folder.";

    private static KeyProblem changed(Object folder, String why) {
        return new KeyProblem("The record at " + folder + " that says which key opens this encrypted folder cannot be read: " + why + ". Put it back from a copy of the folder; without it the folder cannot be read.");
    }

    /** Whether {@code key} is the one this record names, for the root of {@code part}: its id and its tag check. */
    public boolean opensWith(LibraryKey key, String part) {
        if (!MessageDigest.isEqual(key.id(), Arrays.copyOfRange(bytes, 16, 32))) return false;
        return MessageDigest.isEqual(key.recordTag(bytes, part), Arrays.copyOfRange(bytes, 96, 128));
    }

    /**
     * The record written into {@code folder} when it has none: whole or not at all (written beside it, then linked to its name, so a
     * reader never sees half of one and two writers never both win). True when this call wrote it; false when one was there.
     */
    static boolean writeNew(Path folder, byte[] record) throws IOException {
        Path f = folder.resolve(NAME), tmp = folder.resolve(NAME + ".t" + Long.toHexString(System.nanoTime() ^ ProcessHandle.current().pid()));
        try {
            Files.write(tmp, record, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            try { Files.createLink(f, tmp); return true; }
            catch (FileAlreadyExistsException another) { return false; }
            catch (UnsupportedOperationException | IOException noLinks) {
                if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) return false;
                try { Files.move(tmp, f); return true; } catch (FileAlreadyExistsException another) { return false; }
            }
        } finally { Files.deleteIfExists(tmp); }
    }

    /** The record in {@code folder} replaced by {@code record} (another holder of the same key): whole, by a rename. */
    static void replace(Path folder, byte[] record) throws IOException {
        Path f = folder.resolve(NAME), tmp = folder.resolve(NAME + ".t" + Long.toHexString(System.nanoTime() ^ ProcessHandle.current().pid()));
        try {
            Files.write(tmp, record, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            try { Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }
}
