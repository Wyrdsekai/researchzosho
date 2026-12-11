package org.researchzosho.files;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * An account service's master key (stage 3): the key every library's key is kept under, wrapped, in the service's store. A file of its
 * own, never in the store and never handed to a library: one ASCII line {@code researchzosho-master-key 1 <base64url, no padding, of 32
 * bytes>} and a line break, mode 0600 (on Windows its owner's, the system's and the administrators' alone), made only by {@link #make}:
 * {@code accounts master-key new} and {@code accounts master-key rotate}.
 *
 * <p>PRK_M = HKDF-Extract("researchzosho master v1", the 32 bytes); the master id = Expand(PRK_M, "researchzosho master v1 id", 16); the
 * key a library's key is wrapped with = Expand(PRK_M, "researchzosho master v1 wrap" 00 library id, 32).
 *
 * <p>The wrapped record, 108 bytes: magic 89 52 5A 57 (0-3); version 1 (4-5); 1 = AES-256-GCM with a 12-byte nonce and a 16-byte tag (6);
 * 1 = HKDF-SHA-512 (7); the layer's format 1 (8); the name scheme 1 (9); zero (10-15); the master id (16-31); the library key's id
 * (32-47); a random nonce (48-59); the library key sealed (60-91); the tag (92-107). What the seal authenticates besides: bytes 0-47 and
 * the library's id in UTF-8.
 *
 * <p>The 32 bytes read from the file are zeroed as soon as PRK_M is made; PRK_M is held for the life of the process. A wrapping key is
 * zeroed once the cipher has it (the cipher keeps its own copy, which Java does not let a program clear).
 */
public final class MasterKey {
    private static final byte[] SALT = Seal.ascii("researchzosho master v1");
    static final byte[] HEAD = Seal.ascii("researchzosho-master-key 1 ");
    static final byte[] MAGIC = {(byte) 0x89, 'R', 'Z', 'W'};
    /** The length of a wrapped record. */
    public static final int WRAPPED = 108;

    private final byte[] prk;
    private final byte[] id;
    private final String idHex;

    private MasterKey(byte[] keyBytes) {
        try {
            prk = Seal.extract(SALT, keyBytes);
            id = Seal.expand(prk, Seal.ascii("researchzosho master v1 id"), 16);
            idHex = HexFormat.of().formatHex(id);
        } finally { Arrays.fill(keyBytes, (byte) 0); }
    }

    /** The master key from its 32 bytes, which are zeroed here (a test's known answer). */
    static MasterKey of(byte[] keyBytes) { return new MasterKey(keyBytes); }

    /** Its id in hex: says which key it is, and nothing of it. */
    public String idHex() { return idHex; }

    @Override public String toString() { return "a master key, id " + idHex; }

    // ---- the file ----

    /** The line of the file for 32 bytes. */
    static byte[] line(byte[] keyBytes) {
        byte[] b64 = Base64.getUrlEncoder().withoutPadding().encode(keyBytes);
        try { return Seal.concat(HEAD, b64, new byte[]{'\n'}); } finally { Arrays.fill(b64, (byte) 0); }
    }

    /**
     * A new master key written to {@code file} (the command that makes the service's master key, and the next one of a rotation): written
     * beside it and then linked to its name, so the name holds the whole key or nothing, and never over one that is there; readable by its
     * owner alone. Its folder must not be writable by other users. Its id.
     */
    public static String make(Path file) throws IOException {
        Path f = file.toAbsolutePath().normalize();
        if (f.getParent() != null) { Files.createDirectories(f.getParent()); OwnerOnly.folder(f.getParent(), false); }
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) throw new KeyProblem("There is a master key at " + f + " already; it was left as it is.");
        byte[] k = new byte[32];
        Seal.fill(k, 0, 32);
        byte[] l = line(k);
        try {
            OwnerOnly.writeNew(f, l, "master key");
            return new MasterKey(k).idHex();
        } finally { Arrays.fill(k, (byte) 0); Arrays.fill(l, (byte) 0); }
    }

    /**
     * The master key in {@code file}. Absent: {@link NoSuchFileException} (the caller says where it belongs). A link, a file other users of
     * the machine may read or change, a folder they may change, or not a file this program made: a {@link KeyProblem} that says so.
     */
    public static MasterKey read(Path file) throws IOException {
        Path f = file.toAbsolutePath().normalize();
        if (f.getParent() != null) OwnerOnly.folder(f.getParent(), false);
        byte[] all = OwnerOnly.read(f, "master key");
        try {
            byte[] k = parse(all, HEAD, null);
            if (k == null) throw new KeyProblem("The file at " + f + " is not a master key this program made.");
            return new MasterKey(k);
        } finally { Arrays.fill(all, (byte) 0); }
    }

    /**
     * The 32 bytes of a key file's content: {@code head}, then (when {@code id} is not null) the id and a space, then base64url of 32 bytes
     * with NO padding (43 characters, in the one form that encodes them), then one line feed. Null when the content is anything else: a
     * padded or standard base64, a carriage return, no line feed or more than one, another form of the same bytes.
     */
    static byte[] parse(byte[] all, byte[] head, String id) {
        int n = all.length;
        if (n == 0 || all[n - 1] != '\n') return null;
        n--;
        if (n < head.length || !Arrays.equals(all, 0, head.length, head, 0, head.length)) return null;
        int at = head.length;
        if (id != null) {
            byte[] i = Seal.concat(id.getBytes(StandardCharsets.US_ASCII), new byte[]{' '});
            if (n - at < i.length || !Arrays.equals(all, at, at + i.length, i, 0, i.length)) return null;
            at += i.length;
        }
        if (n - at != 43) return null;
        byte[] b64 = Arrays.copyOfRange(all, at, n), again = null;
        try {
            byte[] k = Base64.getUrlDecoder().decode(b64);
            again = k.length == 32 ? Base64.getUrlEncoder().withoutPadding().encode(k) : null;   // the decoder takes the last letter's two spare bits as they come: only the form that encodes them is a key's
            if (again == null || !Arrays.equals(again, b64)) { Arrays.fill(k, (byte) 0); return null; }
            return k;
        } catch (IllegalArgumentException notBase64) { return null; }
        finally { Arrays.fill(b64, (byte) 0); if (again != null) Arrays.fill(again, (byte) 0); }
    }

    // ---- wrapping ----

    private byte[] wrapKey(String libraryId) {
        return Seal.expand(prk, Seal.concat(Seal.ascii("researchzosho master v1 wrap"), new byte[]{0}, libraryId.getBytes(StandardCharsets.UTF_8)), 32);
    }

    /** The first 48 bytes of a wrapped record for this master key and the library key {@code keyId}. */
    private byte[] head(byte[] keyId) {
        byte[] h = new byte[48];
        System.arraycopy(MAGIC, 0, h, 0, 4);
        h[4] = 0; h[5] = 1; h[6] = 1; h[7] = 1; h[8] = (byte) Seal.VERSION; h[9] = 1;
        System.arraycopy(id, 0, h, 16, 16);
        System.arraycopy(keyId, 0, h, 32, 16);
        return h;
    }

    /** A library's key (its 32 bytes, left as they are) wrapped for the library {@code libraryId}: the 108 bytes of the record. */
    public byte[] wrap(String libraryId, byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length != 32) throw new IllegalArgumentException("a library's key is 32 bytes");
        byte[] keyId = new LibraryKey(keyBytes.clone()).id();
        byte[] h = head(keyId), nonce = new byte[12];
        Seal.fill(nonce, 0, 12);
        byte[] wk = wrapKey(libraryId);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(wk, "AES"), new GCMParameterSpec(128, nonce));
            c.updateAAD(Seal.concat(h, libraryId.getBytes(StandardCharsets.UTF_8)));
            byte[] sealed = c.doFinal(keyBytes);
            byte[] out = Seal.concat(h, nonce, sealed);
            Arrays.fill(sealed, (byte) 0);
            return out;
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
        finally { Arrays.fill(wk, (byte) 0); }
    }

    /** The master id a wrapped record names (hex); null when it is not one. */
    public static String masterIdOf(byte[] wrapped) {
        return wrapped == null || wrapped.length != WRAPPED || !Arrays.equals(wrapped, 0, 4, MAGIC, 0, 4) ? null : HexFormat.of().formatHex(wrapped, 16, 32);
    }

    /** The library key id a wrapped record names (hex); null when it is not one. */
    public static String keyIdOf(byte[] wrapped) {
        return wrapped == null || wrapped.length != WRAPPED || !Arrays.equals(wrapped, 0, 4, MAGIC, 0, 4) ? null : HexFormat.of().formatHex(wrapped, 32, 48);
    }

    /** Whether this master key is the one {@code wrapped} was made under. */
    public boolean wrapped(byte[] wrapped) { return idHex.equals(masterIdOf(wrapped)); }

    /**
     * The 32 bytes of the library key {@code wrapped} holds for {@code libraryId} (the caller zeroes them). A record that is not one, of
     * another master key, of another library, or changed: a {@link KeyProblem}.
     */
    public byte[] unwrap(String libraryId, byte[] wrapped) throws KeyProblem {
        if (wrapped == null || wrapped.length != WRAPPED || !Arrays.equals(wrapped, 0, 4, MAGIC, 0, 4)) throw new KeyProblem("The key the store keeps for the library " + libraryId + " is not one this program wrote.");
        if (wrapped[4] != 0 || wrapped[5] != 1 || wrapped[6] != 1 || wrapped[7] != 1 || wrapped[8] != Seal.VERSION || wrapped[9] != 1)
            throw new KeyProblem("The key the store keeps for the library " + libraryId + " was written in a form this version does not read (by a newer version?).");
        for (int i = 10; i < 16; i++) if (wrapped[i] != 0) throw new KeyProblem("The key the store keeps for the library " + libraryId + " was changed.");
        if (!wrapped(wrapped)) throw new KeyProblem("The key of the library " + libraryId + " was kept under the master key " + masterIdOf(wrapped) + ", not under this one (" + idHex + ").");
        byte[] wk = wrapKey(libraryId);
        byte[] k;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(wk, "AES"), new GCMParameterSpec(128, wrapped, 48, 12));
            c.updateAAD(Seal.concat(Arrays.copyOf(wrapped, 48), libraryId.getBytes(StandardCharsets.UTF_8)));
            k = c.doFinal(wrapped, 60, 48);
        } catch (AEADBadTagException changed) {
            throw new KeyProblem("The key the store keeps for the library " + libraryId + " does not open: it was changed, or it is another library's.");
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
        finally { Arrays.fill(wk, (byte) 0); }
        byte[] check = new LibraryKey(k.clone()).id();
        if (!MessageDigest.isEqual(check, Arrays.copyOfRange(wrapped, 32, 48))) { Arrays.fill(k, (byte) 0); throw new KeyProblem("The key the store keeps for the library " + libraryId + " was changed."); }
        return k;
    }
}
