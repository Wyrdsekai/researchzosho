package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The encrypted file format, version 1, pinned: files written through the layer under a fixed key, with the file ids and the nonces from
 * a fixed source (the tests' seam, SwitchHooks), are these bytes on disk under these names. A file of two records and one of three; a
 * long name (its "8..." name and its "9..." record, a file of the name kind); a name of more than one CTR block; the size rule at its
 * edges. A change to the format, the key derivation, the names or the order the layer draws its random bytes in fails it; the fields
 * are also checked one by one.
 */
class SealFormatTest {
    static final String NAME = "3lfiau2fer6e77nwl4b2uvhbp5w2nyb36psif4na74";
    static final String HEADER = "89525a4c000101010c00000000000000a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf52e9d8d14776b654bce97a068dd7b4ea";
    static final String RECORD0_START = "c0c1c2c3c4c5c6c7c8c9cacbc3a485ed109f2e2b9ba283e4f9f7e9256372cdb3f014435fd7292b024553bb4d108bf7016204986829e05f0afcbca67ecd30f742";
    static final String RECORD1 = "cccdcecfd0d1d2d3d4d5d6d740c70f7f748b270d11428f8dbd47b15776c5e2538f2611ce1f9278de2b143b7c08496484b41b10e8c9d2f82d96e341e8fcb3e3"
            + "9f11f413c133bc3bb6817424b4f53b32bd1ef83c1c682a292283c10b4e2ab6636d7ab2167cc9a412c25be2b45b93c8298095e47ee2fa1cdfa68de2770a";
    static final String SHA256 = "d3c86d697aacc43a429fdae1c520da81187fb4feb502ceb2bbf99c8f23e3725e";

    /** A name of 160 bytes: its disk name, its record (a file of the name kind, whole), and its contents file's digest. */
    static final String LONG_NAME = "a long name of a made-up record about the lighthouses of a made-up coast, kept to pin the long form of a name on disk, ".repeat(2).substring(0, 157) + ".md";
    static final String LONG_DISK = "8lerc2gwm4vff6citcbjuipae3vqhzcpt3z2xrtg4z7rwqa2gcwkq";
    static final String LONG_RECORD = "89525a4c000101010c01000000000000d8d9dadbdcdddedfe0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f779386280dcb53f5ccbb1d5e70983494e"
            + "f8f9fafbfcfdfeff00010203410bd813fe454766a9792c34cff64fbcea5a6d848c32078b6cb1de2622bae15a5029385e1a471ea56f780747a0812a58e4b64327"
            + "f12c53f8db341265f8c4a998e2ae5632d8724954f509470b23bddfb2979f649e8a0ec7a10214cf7729e66052f21cb798d67c6c8a0d823f0c7001da5e9a1b2b26"
            + "c38f95d77ab147037fb65c88288b0d1a48f8831cc375e7b7c4358bd79596710349958e861835142dc0d62fabadb844402d4a792e9afcd76665aab8fa46de67c8"
            + "7338bb63ff50e0cae7257a94";
    static final String LONG_CONTENT_SHA256 = "c184fb097c7ef3a7c2241a89549cc44d3119139165f02cccc0664fed22091afe";
    /** A name of 21 bytes: two CTR blocks. */
    static final String NAME_17 = "euw4npg5yyj3qsrgc5sjguqxs3z57lzqvpuaiizldqirqoheznzcnthmtuha";
    static final String NAME_17_SHA256 = "c5b710643f836d49f901f746c3493ed7e45f69af05b105a5b8ceed0ac9060e5e";
    /** A file of three records (4004 + 4068 + 100 bytes): its name, its digest, and record 2's first 64 bytes. */
    static final String THREE = "2s6wao2o2db6z6xk55dztocl5vlpj5ot376w3bctokofl7lfcvo5k";
    static final String THREE_SHA256 = "086130db63ef6569fcd0a422a7db11d3276b809daf53efb7924d06e2083f5bcf";
    static final String THREE_RECORD2 = "9495969798999a9b9c9d9e9f072cac12acd0dc409df9661b0c5cfdb11ec93fe7a8fa9a41a34578e78ca550332e90b0cbfe8e332cc7a4d8d12c6043fd5ecc975d";

    static String sha(byte[] b) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }

    @Test
    void filesAndNamesWrittenWithAFixedKeyAndFixedNoncesAreTheseBytes(@TempDir Path tmp) throws Exception {
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) key[i] = (byte) i;
        int[] c = {0};
        SwitchHooks.randomness = (b, off, len) -> { for (int i = 0; i < len; i++) b[off + i] = (byte) (0xa0 + c[0]++); };
        Path disk = tmp.resolve("lib");
        byte[] text = "A made-up record of the lighthouses on a made-up coast, kept to pin the format. ".repeat(200).getBytes(StandardCharsets.US_ASCII);
        try {
            Path root = SwitchHooks.seal(disk, key);
            Files.createDirectories(root);
            Files.write(root.resolve("pinned.txt"), Arrays.copyOf(text, 4100));
            Files.write(root.resolve(LONG_NAME), "long".getBytes(StandardCharsets.US_ASCII));
            Files.write(root.resolve("lighthouse-keepers.md"), "seventeen or more".getBytes(StandardCharsets.US_ASCII));
            Files.write(root.resolve("three-records.bin"), Arrays.copyOf(text, 4004 + 4068 + 100));
            assertArrayEquals(Arrays.copyOf(text, 4100), Files.readAllBytes(root.resolve("pinned.txt")));
            assertEquals("long", Files.readString(root.resolve(LONG_NAME)));
            assertArrayEquals(Arrays.copyOf(text, 8172), Files.readAllBytes(root.resolve("three-records.bin")));
        } finally { SwitchHooks.randomness = null; }
        HexFormat x = HexFormat.of();
        byte[] all = Files.readAllBytes(disk.resolve(NAME));
        assertEquals(4220, all.length, "64 + (12 + 4004 + 16) + (12 + 96 + 16)");
        assertEquals(HEADER, x.formatHex(all, 0, 64), "the header");
        assertEquals(RECORD0_START, x.formatHex(all, 64, 128), "record 0 begins with its nonce at byte 64");
        assertEquals(RECORD1, x.formatHex(all, 4096, all.length), "record 1 at byte 4096");
        assertEquals(SHA256, sha(all), "every byte");
        assertEquals(160, LONG_NAME.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(LONG_RECORD, x.formatHex(Files.readAllBytes(disk.resolve("9" + LONG_DISK.substring(1)))), "a long name's record, whole");
        assertEquals(LONG_CONTENT_SHA256, sha(Files.readAllBytes(disk.resolve(LONG_DISK))), "the file under the long name");
        assertEquals(NAME_17_SHA256, sha(Files.readAllBytes(disk.resolve(NAME_17))), "the file under a name of two CTR blocks");
        byte[] three = Files.readAllBytes(disk.resolve(THREE));
        assertEquals(8320, three.length, "4096 + 4096 + (12 + 100 + 16)");
        assertEquals(THREE_SHA256, sha(three));
        assertEquals(THREE_RECORD2, x.formatHex(three, 8192, 8256), "record 2 at byte 8192");

        // the fields one by one
        assertEquals("89525a4c", x.formatHex(all, 0, 4), "magic");
        assertEquals(1, ((all[4] & 0xff) << 8) | (all[5] & 0xff), "format version, big-endian");
        assertEquals(1, all[6], "AES-256-GCM");
        assertEquals(1, all[7], "HKDF with HMAC-SHA-512");
        assertEquals(12, all[8], "records of 2^12 bytes");
        assertEquals(0, all[9], "the kind: a file's contents");
        assertEquals(1, x.parseHex(LONG_RECORD)[9], "the kind: a long name's record");
        for (int i = 10; i < 16; i++) assertEquals(0, all[i], "reserved, zero");
        for (int i = 0; i < 32; i++) assertEquals((byte) (0xa0 + i), all[16 + i], "the file id, the first 32 random bytes drawn");
        Seal.Keys k = new Seal.Keys(key, 1);
        assertEquals(x.formatHex(Seal.hmac(k.header, Arrays.copyOf(all, 48)), 0, 16), x.formatHex(all, 48, 64), "the header tag: HMAC-SHA-512(K_header, bytes 0-47)");
        for (int i = 0; i < 12; i++) assertEquals((byte) (0xc0 + i), all[64 + i], "record 0's nonce, the next 12");
        for (int i = 0; i < 12; i++) assertEquals((byte) (0xcc + i), all[4096 + i], "record 1's nonce, the next 12");
        assertEquals(Seal.base32(k.sealName("pinned.txt".getBytes(StandardCharsets.UTF_8))), NAME, "a name: base32 of SIV and AES-CTR");
        // the long name's hash under its own key, K_name_long = Expand(PRK, "researchzosho layer v1 name long" 00 scheme, 64), over the name alone
        byte[] prk = Seal.hmac("researchzosho layer v1".getBytes(StandardCharsets.US_ASCII), key);
        byte[] kLong = Seal.expand(prk, Seal.concat("researchzosho layer v1 name long".getBytes(StandardCharsets.US_ASCII), new byte[]{0, 1}), 64);
        assertEquals("8" + Seal.base32(Arrays.copyOf(Seal.hmac(kLong, LONG_NAME.getBytes(StandardCharsets.UTF_8)), 32)), LONG_DISK, "the long form: 8 and the hash");

        // the size rule at its edges: the clear size of each length on disk, -1 where no whole file has that length
        long[][] table = {{0, 0}, {1, -1}, {63, -1}, {64, 0}, {65, -1}, {92, -1}, {93, 1}, {4095, 4003}, {4096, 4004}, {4097, -1}, {4124, -1}, {4125, 4005},
                {8192, 8072}, {8193, -1}, {8220, -1}, {8221, 8073}, {12288, 12140}, {4220, 4100}, {8320, 8172}};
        for (long[] row : table) assertEquals(row[1], Seal.clearSize(row[0]), "the clear size of a file " + row[0] + " bytes long on disk");
        for (long[] row : table) if (row[1] > 0) assertEquals(row[0], Seal.diskLength(row[1]), "and back, " + row[1]);
        for (long big : new long[]{(1L << 31) - 1, 1L << 31, (1L << 31) + 1, 1L << 32, 2_500_000_000L, 1L << 40})
            assertEquals(big, Seal.clearSize(Seal.diskLength(big)), "a file past what one array or an int holds: " + big);
    }
}
