package org.researchzosho.files;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * The encrypted file format of the layer (version 1) and the keys of one root. Everything here is the JDK's own: AES-256-GCM and
 * AES-256-CTR ({@code javax.crypto.Cipher}), HMAC-SHA-512 ({@code Mac}), HKDF with HMAC-SHA-512.
 * No public-key step anywhere. HKDF is built from {@code Mac} exactly as RFC 5869 says, since the program's floor is Java 21 and the JDK's own
 * HKDF ({@code javax.crypto.KDF}) is final only from 25; it is tested against RFC 5869's vectors and Wycheproof's for SHA-512.
 *
 * <p>A file is a 64-byte header and then records. Header: magic {@code 89 52 5A 4C} (bytes 0-3); format version, big-endian, 1 (4-5);
 * content algorithm 1 = AES-256-GCM with a 12-byte nonce and a 16-byte tag (6); key derivation 1 = HKDF with HMAC-SHA-512 (7); the
 * record size as a power of two, 12 = 4096 (8); the file's kind, 0 = a file's contents, 1 = the record of a long name (9); zero (10-15);
 * the file id, 32 random bytes (16-47); the header tag, the first 16 bytes of
 * HMAC-SHA-512(K_header, bytes 0-47) (48-63). Record 0 starts at byte 64 and holds clear bytes 0-4003; record i of 1 or more starts at
 * 4096 * i and holds 4068 clear bytes from 4004 + 4068 * (i - 1). A record is its nonce (12 random bytes), its ciphertext and its GCM tag
 * (16), and lies inside one 4 KiB page of the file on disk. Every record is full but the last, which holds at least one byte. Each record
 * is AES-256-GCM under the file's key, with header bytes 0-47 and the record's number (8 bytes, big-endian) as the data it authenticates:
 * a record moved to another place, or into another file, or under another header, does not open for a reader that has read that header
 * (a reader that kept a file open while it was emptied and written again still holds the old header, until a part fails to open and it
 * reads the header again). The kind is in what each record authenticates and in the file's key, and each reader refuses the other kind:
 * a long name's record never reads as a file's contents, nor the other way round. A record this process opened is kept in memory and
 * answered again while its nonce on disk is the same: a byte changed elsewhere in it is seen when the record next leaves that memory.
 *
 * <p>Keys, all by HKDF with HMAC-SHA-512: PRK = Extract(salt "researchzosho layer v1", the root's 32-byte key); K_header =
 * Expand(PRK, "researchzosho layer v1 header", 64); K_name_siv = Expand(PRK, "researchzosho layer v1 name siv" 00 scheme, 64); K_name_ctr
 * = Expand(PRK, "researchzosho layer v1 name ctr" 00 scheme, 32); K_name_long = Expand(PRK, "researchzosho layer v1 name long" 00 scheme,
 * 64), where scheme is the root's name scheme (one byte, 1 today: names carry no version of their own, so a later scheme never shares a
 * key with this one); a file's key K_file = Expand(PRK, "researchzosho layer v1 file" 00 header bytes 0-15 file id, 32).
 *
 * <p>Nonces are 12 fresh random bytes for every record written, never a counter (a counter would need a second write that a crash or a
 * second process can lose). The bound that matters is per FILE, since every file has a key of its own: q records written to one file
 * repeat a nonce with a probability of at most q^2 / 2^97, which at 2^32 writes (NIST SP 800-38D's limit for random nonces) is 2^-33. The
 * layer does not count, and need not: one file reaches 2^32 record writes after one append a second for 136 years, a gigabyte written once
 * is 2^18 of them, and a file emptied and written again (a rewrite whole, {@code TRUNCATE_EXISTING}) gets a new file id and so a new key,
 * as does every file made anew (a temporary file moved into place, an index segment).
 *
 * <p>Names: the SIV of a name is the first 16 bytes of HMAC-SHA-512(K_name_siv, the name in UTF-8); it is encrypted by AES-256-CTR under
 * K_name_ctr with the SIV as the counter block; on disk, base32 (RFC 4648, lowercase, no padding) of SIV and ciphertext. Read back, the
 * SIV is computed again and compared: a name changed on disk does not come back. The same name gives the same disk name everywhere in the
 * root, which is how a file is found again (Rogaway and Shrimpton's deterministic authenticated encryption). A name of more than 143 bytes
 * does not fit in 255 characters: its disk name is "8" and base32 of the first 32 bytes of HMAC-SHA-512(K_name_long, the name), and a file
 * beside it, "9" and the same 52 characters, holds the SIV and ciphertext: a file of this format of kind 1, its own header and one record.
 * A name is at most 255 bytes, the most Linux takes (macOS and Windows count 255 characters), so that a library's names fit on every
 * system; a longer one is refused before anything is written.
 */
final class Seal {
    private Seal() { }

    static final int PAGE = 4096, HEADER = 64, NONCE = 12, TAG = 16, OVER = NONCE + TAG, FIRST = PAGE - HEADER - OVER, FULL = PAGE - OVER;
    static final byte[] MAGIC = {(byte) 0x89, 'R', 'Z', 'L'};
    static final int VERSION = 1, CONTENT_AES256_GCM = 1, KDF_HKDF_SHA512 = 1, RECORD_SHIFT = 12;
    /** A file's kind, header byte 9: a file's contents, or the record of a long name (a "9..." file). */
    static final int KIND_CONTENT = 0, KIND_NAME = 1;
    /** The longest clear name, in UTF-8 bytes, the layer takes: the most Linux takes, so that a library's names fit on every system. */
    static final int NAME_MAX = 255;
    /** Whether this runs on Windows, whose own words for a refused name the layer gives. */
    static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    /** The platform's own words for a name longer than that: Linux's and macOS's, or (Windows) those Windows gives a name over 255 characters. */
    static final String TOO_LONG = WINDOWS ? "The filename, directory name, or volume label syntax is incorrect" : "File name too long";
    /** The JDK's own words for a name that is not whole Unicode text (an unpaired surrogate), as Linux and macOS refuse such a path. */
    static final String NOT_TEXT = "Malformed input or input contains unmappable characters";

    /** A name in UTF-8; null when it is not whole Unicode text (an unpaired surrogate), which no two names may then share as "?". */
    static byte[] nameBytes(String name) {
        try {
            ByteBuffer b = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(name));
            byte[] out = new byte[b.remaining()];
            b.get(out);
            return out;
        } catch (CharacterCodingException notText) { return null; }
    }
    /** The longest clear name, in UTF-8 bytes, that is written inline (its disk name is 255 characters at most). */
    static final int INLINE_MAX = 143;
    static final int LONG_HASH = 32;

    // ---- records: where each lies, and the clear size from the length on disk ----

    static long clearStart(long i) { return i == 0 ? 0 : FIRST + (i - 1) * FULL; }
    static long recordAt(long i) { return i == 0 ? HEADER : i * PAGE; }
    static int capacity(long i) { return i == 0 ? FIRST : FULL; }
    static long recordOf(long clearPos) { return clearPos < FIRST ? 0 : 1 + (clearPos - FIRST) / FULL; }

    /**
     * Whether a file whose first 16 bytes are {@code head} and whose length on disk is {@code length} is one the layer wrote, as far as can
     * be told with no key: the format's magic, this version's suite, a kind it writes, the zeros after it, and a length that a whole file of
     * the format has. (Its tag needs the key.) Evidence that a folder is an encrypted root; a name alone is not.
     */
    static boolean sealedHeader(byte[] head, long length) {
        if (head.length < 16 || length < HEADER || clearSize(length) < 0 || !Arrays.equals(head, 0, 4, MAGIC, 0, 4)) return false;
        if (head[4] != 0 || head[5] != VERSION || head[6] != CONTENT_AES256_GCM || head[7] != KDF_HKDF_SHA512 || head[8] != RECORD_SHIFT) return false;
        if (head[9] != KIND_CONTENT && head[9] != KIND_NAME) return false;
        for (int i = 10; i < 16; i++) if (head[i] != 0) return false;
        return true;
    }

    /** The clear size of a file whose length on disk is {@code length}; -1 when no whole file has that length (it was cut). */
    static long clearSize(long length) {
        if (length == 0 || length == HEADER) return 0;
        if (length < HEADER + OVER + 1) return -1;
        if (length <= PAGE) return length - HEADER - OVER;
        long m = length - PAGE, full = m / PAGE, r = m % PAGE;
        if (r != 0 && r <= OVER) return -1;
        return FIRST + full * FULL + (r == 0 ? 0 : r - OVER);
    }

    /** The clear size for a look at a file (a listing's sizes, Files.size): of a file cut in a record, what its whole records hold. */
    static long clearSizeAtMost(long length) {
        long s = clearSize(length);
        if (s >= 0) return s;
        if (length <= PAGE) return 0;
        return FIRST + ((length - PAGE) / PAGE) * FULL;
    }

    /** The length on disk of a whole file of {@code clear} bytes. */
    static long diskLength(long clear) {
        if (clear == 0) return HEADER;
        if (clear <= FIRST) return HEADER + clear + OVER;
        long m = clear - FIRST, full = m / FULL, rem = m % FULL;
        return PAGE + full * PAGE + (rem == 0 ? 0 : rem + OVER);
    }

    // ---- randomness: the system's; a test's own only through LayerHooks (the format's known answer), never in the program alone ----

    interface Randomness { void fill(byte[] b, int off, int len); }

    private static final SecureRandom SYSTEM = new SecureRandom();

    static void fill(byte[] b, int off, int len) {
        Randomness r = Layer.HOOKS == null ? null : Layer.HOOKS.randomness();
        if (r != null) { r.fill(b, off, len); return; }
        byte[] x = new byte[len];
        SYSTEM.nextBytes(x);
        System.arraycopy(x, 0, b, off, len);
    }

    // ---- HKDF (RFC 5869), HMAC ----

    private static final byte[] SALT = ascii("researchzosho layer v1");
    private static final ThreadLocal<Mac> MACS = ThreadLocal.withInitial(() -> { try { return Mac.getInstance("HmacSHA512"); } catch (GeneralSecurityException e) { throw new IllegalStateException(e); } });
    private static final ThreadLocal<Cipher> GCM = ThreadLocal.withInitial(() -> { try { return Cipher.getInstance("AES/GCM/NoPadding"); } catch (GeneralSecurityException e) { throw new IllegalStateException(e); } });
    private static final ThreadLocal<Cipher> CTR = ThreadLocal.withInitial(() -> { try { return Cipher.getInstance("AES/CTR/NoPadding"); } catch (GeneralSecurityException e) { throw new IllegalStateException(e); } });

    static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    static byte[] concat(byte[]... parts) {
        int n = 0; for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n]; int at = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, at, p.length); at += p.length; }
        return out;
    }

    /** HKDF-Extract (RFC 5869 section 2.2) with HMAC-SHA-512: the HMAC of the input keying material under the salt (64 zero bytes when none). */
    static byte[] extract(byte[] salt, byte[] ikm) { return extract("HmacSHA512", salt, ikm); }

    static byte[] extract(String mac, byte[] salt, byte[] ikm) { return hmacWith(mac, salt == null || salt.length == 0 ? new byte[macLength(mac)] : salt, ikm); }

    /** HKDF-Expand (RFC 5869 section 2.3) with HMAC-SHA-512: T(i) = HMAC(PRK, T(i-1) | info | i), the first {@code length} bytes of T(1) T(2) ... */
    static byte[] expand(byte[] prk, byte[] info, int length) { return expand("HmacSHA512", prk, info, length); }

    static byte[] expand(String mac, byte[] prk, byte[] info, int length) {
        int h = macLength(mac);
        if (length < 0 || length > 255 * h) throw new IllegalArgumentException("HKDF gives at most 255 times the hash's length");
        byte[] out = new byte[length], t = new byte[0];
        for (int i = 1, at = 0; at < length; i++) {
            t = hmacWith(mac, prk, t, info, new byte[]{(byte) i});
            int n = Math.min(t.length, length - at);
            System.arraycopy(t, 0, out, at, n);
            at += n;
        }
        Arrays.fill(t, (byte) 0);
        return out;
    }

    private static int macLength(String mac) { return mac.equals("HmacSHA512") ? 64 : mac.equals("HmacSHA256") ? 32 : mac.equals("HmacSHA1") ? 20 : -1; }

    static byte[] hmac(byte[] key, byte[]... parts) { return hmacWith("HmacSHA512", key, parts); }

    static byte[] hmacWith(String mac, byte[] key, byte[]... parts) {
        Mac m = mac.equals("HmacSHA512") ? MACS.get() : macOf(mac);
        try { m.init(new SecretKeySpec(key, mac)); } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
        for (byte[] p : parts) m.update(p);
        return m.doFinal();
    }

    private static Mac macOf(String mac) { try { return Mac.getInstance(mac); } catch (GeneralSecurityException e) { throw new IllegalStateException(e); } }

    // ---- the keys of one root ----

    /** The keys of one root, derived from its 32 bytes and its name scheme. */
    static final class Keys {
        final byte[] prk, header, nameSiv, nameLong;
        final SecretKeySpec nameCtr;
        final int nameScheme;
        /** The id of the library key these were derived from (stage 3), when they were: what letting that key go finds them by. */
        volatile String keyId;

        Keys(byte[] rootKey, int nameScheme) {
            if (rootKey == null || rootKey.length != 32) throw new IllegalArgumentException("a root's key is 32 bytes");
            if (nameScheme != 1) throw new IllegalArgumentException("name scheme " + nameScheme + " is not one this version knows");
            this.nameScheme = nameScheme;
            prk = extract(SALT, rootKey);
            header = expand(prk, ascii("researchzosho layer v1 header"), 64);
            byte[] scheme = {0, (byte) nameScheme};
            nameSiv = expand(prk, concat(ascii("researchzosho layer v1 name siv"), scheme), 64);
            nameLong = expand(prk, concat(ascii("researchzosho layer v1 name long"), scheme), 64);
            byte[] ctr = expand(prk, concat(ascii("researchzosho layer v1 name ctr"), scheme), 32);
            nameCtr = new SecretKeySpec(ctr, "AES");
            Arrays.fill(ctr, (byte) 0);
        }

        /** A new header of {@code kind}: a fresh file id, tagged. */
        byte[] newHeader(int kind) {
            byte[] h = new byte[HEADER];
            System.arraycopy(MAGIC, 0, h, 0, 4);
            h[4] = 0; h[5] = VERSION; h[6] = CONTENT_AES256_GCM; h[7] = KDF_HKDF_SHA512; h[8] = RECORD_SHIFT; h[9] = (byte) kind;
            fill(h, 16, 32);
            System.arraycopy(hmac(header, Arrays.copyOf(h, 48)), 0, h, 48, 16);
            return h;
        }

        /** Why {@code h} is not a header of this root of {@code kind}, or null when it is. */
        String headerProblem(byte[] h, int kind) {
            if (!Arrays.equals(h, 0, 4, MAGIC, 0, 4)) return "it was not written by the library's file layer";
            if (h[4] != 0 || h[5] != VERSION || h[6] != CONTENT_AES256_GCM || h[7] != KDF_HKDF_SHA512 || h[8] != RECORD_SHIFT) return "it was written in a form this version does not read (made by a newer version?)";
            if (h[9] != KIND_CONTENT && h[9] != KIND_NAME) return "its header was changed";
            for (int i = 10; i < 16; i++) if (h[i] != 0) return "its header was changed";
            byte[] t = hmac(header, Arrays.copyOf(h, 48));
            if (!MessageDigest.isEqual(Arrays.copyOf(t, 16), Arrays.copyOfRange(h, 48, 64))) return "its header was changed, or it belongs to another library";
            if (h[9] != kind) return kind == KIND_CONTENT ? "it is the record of a long name, put where a file belongs" : "it is a file's contents, put where the record of a long name belongs";
            return null;
        }

        /** A file's key, from its header. */
        SecretKeySpec fileKey(byte[] h) {
            byte[] k = expand(prk, concat(ascii("researchzosho layer v1 file"), new byte[]{0}, Arrays.copyOf(h, 16), Arrays.copyOfRange(h, 16, 48)), 32);
            SecretKeySpec s = new SecretKeySpec(k, "AES");
            Arrays.fill(k, (byte) 0);
            return s;
        }

        // ---- names ----

        /** SIV and ciphertext of a clear name. */
        byte[] sealName(byte[] name) {
            byte[] siv = Arrays.copyOf(hmac(nameSiv, name), 16);
            byte[] out = Arrays.copyOf(siv, 16 + name.length);
            Cipher c = CTR.get();
            try {
                c.init(Cipher.ENCRYPT_MODE, nameCtr, new IvParameterSpec(siv));
                c.doFinal(name, 0, name.length, out, 16);
            } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
            return out;
        }

        /** The clear name in SIV and ciphertext; null when it does not check (changed, or another root's). */
        byte[] openName(byte[] sealed) {
            if (sealed == null || sealed.length < 17) return null;
            Cipher c = CTR.get();
            byte[] name;
            try {
                c.init(Cipher.DECRYPT_MODE, nameCtr, new IvParameterSpec(sealed, 0, 16));
                name = c.doFinal(sealed, 16, sealed.length - 16);
            } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
            byte[] siv = Arrays.copyOf(hmac(nameSiv, name), 16);
            return MessageDigest.isEqual(siv, Arrays.copyOf(sealed, 16)) ? name : null;
        }

        /** The disk name of a clear name: inline, or the long form's "8" name. A name of more than 255 bytes, or not whole Unicode text, is refused. */
        String diskName(String clear) throws FileSystemException {
            byte[] n = nameBytes(clear);
            if (n == null) throw new FileSystemException(clear, null, NOT_TEXT);
            if (n.length > NAME_MAX) throw new FileSystemException(clear, null, TOO_LONG);
            if (n.length <= INLINE_MAX) return base32(sealName(n));
            return "8" + longHash(n);
        }

        /** A long name's hash: HMAC-SHA-512 of the name alone under K_name_long, its first 32 bytes, in base32. */
        String longHash(byte[] name) { return base32(Arrays.copyOf(hmac(nameLong, name), LONG_HASH)); }

        /** Whether a clear name is written in the long form. */
        static boolean isLong(String clear) { byte[] n = nameBytes(clear); return n != null && n.length > INLINE_MAX; }
    }

    // ---- records ----

    /** {@code len} clear bytes sealed as record {@code i} into {@code out} at 0; the record's length. */
    static int seal(SecretKeySpec key, byte[] header, long i, byte[] plain, int off, int len, byte[] out) {
        fill(out, 0, NONCE);
        Cipher c = GCM.get();
        try {
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, out, 0, NONCE));
            c.updateAAD(aad(header, i));
            return NONCE + c.doFinal(plain, off, len, out, NONCE);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** Record {@code i} ({@code len} bytes of {@code rec}) opened into {@code out} at 0; false when it does not check. */
    static boolean open(SecretKeySpec key, byte[] header, long i, byte[] rec, int len, byte[] out) {
        if (len < OVER + 1) return false;
        Cipher c = GCM.get();
        try {
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, rec, 0, NONCE));
            c.updateAAD(aad(header, i));
            c.doFinal(rec, NONCE, len - NONCE, out, 0);
            return true;
        } catch (AEADBadTagException changed) {
            return false;
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private static byte[] aad(byte[] header, long i) {
        byte[] a = Arrays.copyOf(header, 56);
        for (int k = 0; k < 8; k++) a[48 + k] = (byte) (i >>> (56 - 8 * k));
        return a;
    }

    // ---- base32, RFC 4648, lowercase, no padding, canonical ----

    private static final char[] B32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();

    static String base32(byte[] b) {
        StringBuilder s = new StringBuilder((b.length * 8 + 4) / 5);
        int buf = 0, bits = 0;
        for (byte x : b) {
            buf = (buf << 8) | (x & 0xff); bits += 8;
            while (bits >= 5) { s.append(B32[(buf >>> (bits - 5)) & 31]); bits -= 5; }
        }
        if (bits > 0) s.append(B32[(buf << (5 - bits)) & 31]);
        return s.toString();
    }

    static boolean isBase32(String s, int from) {
        for (int i = from; i < s.length(); i++) { char c = s.charAt(i); if (!(c >= 'a' && c <= 'z' || c >= '2' && c <= '7')) return false; }
        return true;
    }

    /** The bytes a base32 text holds; null when it is not one this encoder writes. */
    static byte[] unbase32(String s, int from) {
        int chars = s.length() - from, n = chars * 5 / 8;
        if ((n * 8 + 4) / 5 != chars) return null;
        byte[] out = new byte[n];
        int buf = 0, bits = 0, o = 0;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            int v = c >= 'a' && c <= 'z' ? c - 'a' : c >= '2' && c <= '7' ? c - '2' + 26 : -1;
            if (v < 0) return null;
            buf = (buf << 5) | v; bits += 5;
            if (bits >= 8) { out[o++] = (byte) (buf >>> (bits - 8)); bits -= 8; }
        }
        if ((buf & ((1 << bits) - 1)) != 0) return null;
        return out;
    }
}
