package org.researchzosho.files;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * A library's key (stage 3), as a process holds it once it has the 32 bytes: PRK_K = HKDF-Extract("researchzosho key v1", the 32 bytes);
 * the key id = Expand(PRK_K, "researchzosho key v1 id", 16); each encrypted root's 32 bytes = Expand(PRK_K, "researchzosho key v1 root"
 * 00 part, 32), part being "library" or the name of a part of a home ("recalls", ...); the key of the root record's tag = Expand(PRK_K,
 * "researchzosho key v1 record", 64). The 32 bytes it is made from are zeroed by the constructor.
 *
 * <p>What is held instead is PRK_K (64 bytes), for the life of the process: the roots of a home are opened when first used, and each needs
 * its own 32 bytes derived then. It is never shown: {@link #toString} names the key id alone, and no record or log holds this object.
 */
public final class LibraryKey {
    private static final byte[] SALT = Seal.ascii("researchzosho key v1");

    private final byte[] prk;
    private final byte[] id;
    private final String idHex;

    /** The key made from its 32 bytes, which are zeroed here. */
    public LibraryKey(byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length != 32) throw new IllegalArgumentException("a library's key is 32 bytes");
        try {
            prk = Seal.extract(SALT, keyBytes);
            id = Seal.expand(prk, Seal.ascii("researchzosho key v1 id"), 16);
            idHex = HexFormat.of().formatHex(id);
        } finally { Arrays.fill(keyBytes, (byte) 0); }
    }

    /** The key id (16 bytes), which says which key this is and nothing of it. */
    byte[] id() { return id.clone(); }

    /** The key id in hex. */
    public String idHex() { return idHex; }

    /** The 32 bytes of the root of {@code part}, the format's input key (the caller zeroes them once used). */
    byte[] rootBytes(String part) {
        return Seal.expand(prk, Seal.concat(Seal.ascii("researchzosho key v1 root"), new byte[]{0}, part.getBytes(StandardCharsets.UTF_8)), 32);
    }

    /** The format's keys of the root of {@code part}, under the name scheme {@code scheme}. */
    Seal.Keys rootKeys(String part, int scheme) {
        byte[] b = rootBytes(part);
        try { Seal.Keys k = new Seal.Keys(b, scheme); k.keyId = idHex; return k; } finally { Arrays.fill(b, (byte) 0); }
    }

    /** The tag of a root record: the first 32 bytes of HMAC-SHA-512 under the record's key of its bytes 0-95 and the part. */
    byte[] recordTag(byte[] first96, String part) {
        byte[] k = Seal.expand(prk, Seal.ascii("researchzosho key v1 record"), 64);
        try { return Arrays.copyOf(Seal.hmac(k, Arrays.copyOf(first96, 96), part.getBytes(StandardCharsets.UTF_8)), 32); }
        finally { Arrays.fill(k, (byte) 0); }
    }

    /** The key id alone: never the key. */
    @Override public String toString() { return "a library key, id " + idHex; }
}
