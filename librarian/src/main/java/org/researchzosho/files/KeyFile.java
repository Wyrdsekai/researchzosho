package org.researchzosho.files;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;

/**
 * A person's key file (stage 3), and the hand-over a library's process is given its key by.
 *
 * <p>A key file lies in the person's key folder ({@code keys/} in the settings folder, mode 0700), one file a key, mode 0600, made once
 * and never written again: {@code <id>.key} for a library's key, {@code home.key} for the key of the settings folder's own content. One
 * ASCII line: {@code researchzosho-key 1 <id> <base64url, no padding, of 32 bytes>} and a line break. That file and the library's folder
 * together are all it takes to read the library.
 *
 * <p>The hand-over, 40 bytes: magic 89 52 5A 48 (0-3); version 1 (4-5); zero (6-7); the library's key (8-39). Written once to the
 * library's process (its input, or its node's socket), and nothing after it.
 */
public final class KeyFile {
    private KeyFile() { }

    static final byte[] HEAD = Seal.ascii("researchzosho-key 1 ");
    static final byte[] HAND_MAGIC = {(byte) 0x89, 'R', 'Z', 'H'};
    public static final int HAND_OVER = 40;

    /** The file of the key {@code id} in the key folder {@code folder}. */
    public static Path of(Path folder, String id) {
        if (!RootRecord.idOk(id)) throw new IllegalArgumentException("not a key's id: " + id);
        return folder.resolve(id + ".key");
    }

    /** The line of a key file. */
    static byte[] line(String id, byte[] keyBytes) {
        byte[] b64 = Base64.getUrlEncoder().withoutPadding().encode(keyBytes);
        try { return Seal.concat(HEAD, id.getBytes(StandardCharsets.US_ASCII), new byte[]{' '}, b64, new byte[]{'\n'}); }
        finally { Arrays.fill(b64, (byte) 0); }
    }

    /**
     * The key {@code keyBytes} (left as they are) written as {@code id}'s file in {@code folder}: the folder made its owner's alone when it
     * is new (and refused when it is there and other users may read or change it), the file whole or not at all, never over one that is
     * there. The file.
     */
    public static Path write(Path folder, String id, byte[] keyBytes) throws IOException {
        Path f = of(folder, id);
        OwnerOnly.folderMade(folder);
        byte[] l = line(id, keyBytes);
        try { OwnerOnly.writeNew(f, l, "key file"); return f; }
        finally { Arrays.fill(l, (byte) 0); }
    }

    /**
     * The 32 bytes of the key in {@code file}, which must be {@code id}'s (the caller zeroes them): a file given (a person's key file handed to
     * a take). Absent: {@link NoSuchFileException}. A link, a file other users may read or change, a folder they may change, not a key file of
     * this program, or another key's: a {@link KeyProblem} that says so.
     */
    public static byte[] read(Path file, String id) throws IOException {
        Path f = file.toAbsolutePath().normalize();
        if (f.getParent() != null) OwnerOnly.folder(f.getParent(), false);
        return parsed(f, id);
    }

    /** The same for the key {@code id} in a person's key folder ({@code keys/}), which other users may neither read nor change. */
    public static byte[] readIn(Path folder, String id) throws IOException {
        OwnerOnly.folder(folder, true);
        return parsed(of(folder, id).toAbsolutePath().normalize(), id);
    }

    private static byte[] parsed(Path f, String id) throws IOException {
        byte[] all = OwnerOnly.read(f, "key file");
        try {
            byte[] k = MasterKey.parse(all, HEAD, id);
            if (k == null) throw new KeyProblem("The file at " + f + " is not the key file of " + id + " (it was changed, or it is another key's).");
            return k;
        } finally { Arrays.fill(all, (byte) 0); }
    }

    // ---- the hand-over ----

    /** The 40 bytes that hand {@code keyBytes} (left as they are) to a library's process; the caller zeroes them once written. */
    public static byte[] handOver(byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length != 32) throw new IllegalArgumentException("a library's key is 32 bytes");
        byte[] h = new byte[HAND_OVER];
        System.arraycopy(HAND_MAGIC, 0, h, 0, 4);
        h[5] = 1;
        System.arraycopy(keyBytes, 0, h, 8, 32);
        return h;
    }

    /**
     * The key a hand-over on {@code in} gives: exactly 40 bytes and then the end of what comes. Anything else (short, more, another form)
     * is a {@link KeyProblem}: "The library's key did not come whole".
     */
    public static LibraryKey readHandOver(InputStream in) throws IOException {
        byte[] h = new byte[HAND_OVER];
        try {
            int n = in.readNBytes(h, 0, HAND_OVER);
            boolean whole = n == HAND_OVER && Arrays.equals(h, 0, 4, HAND_MAGIC, 0, 4) && h[4] == 0 && h[5] == 1 && h[6] == 0 && h[7] == 0;
            if (!whole || in.read() != -1) throw new KeyProblem("The library's key did not come whole from the service, so the library did not start.");
            return new LibraryKey(Arrays.copyOfRange(h, 8, 40));
        } finally { Arrays.fill(h, (byte) 0); }
    }
}
