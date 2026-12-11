package org.researchzosho.files;

import org.junit.jupiter.api.Test;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Known answers for the primitives of the encrypting layer ({@link Seal}): HKDF built from HMAC as RFC 5869 says (the program's floor is
 * Java 21, where the JDK has no HKDF of its own), against the RFC's own vectors (Appendix A.1 to A.3, SHA-256: the same code with another
 * hash) and a dozen of Google's Wycheproof vectors for HKDF-SHA-512 (hkdf_sha512_test.json, version 0.9, Apache-2.0; by their test ids);
 * and the JDK's AES-256-GCM against the AES-256 cases with 12-byte nonces and 16-byte tags of the Go project's crypto/cipher/gcm_test.go (BSD-style
 * licence; aesGCMTests).
 */
class SealVectorsTest {
    private static byte[] h(String s) { return HexFormat.of().parseHex(s); }
    private static byte[] seq(int from, int n) { byte[] b = new byte[n]; for (int i = 0; i < n; i++) b[i] = (byte) (from + i); return b; }

    record Hkdf(int tcId, String ikm, String salt, String info, int size, String okm) { }
    record Gcm(String key, String nonce, String plaintext, String ad, String result) { }

    /** Wycheproof hkdf_sha512_test.json: tests 1, 2, 7, 8, 9, 23, 46 (valid), 73, 74 (two inputs with the same output), 22, 45, 68 (a size past 255 * 64: refused). */
    static final List<Hkdf> WYCHEPROOF = List.of(
        new Hkdf(1, "24aeff2645e3e0f5494a9a102778c43a",
            "",
            "",
            20, "dd2599840b09699c6200b5cba79002b3aa75c61b"),
        new Hkdf(2, "a23632e18ec76b59b1c87008da3f8a7e",
            "",
            "",
            42, "c4af93d4bae9ca2b45f590cd3d2f539ff5749d7b0864fbe44a438d38a2f8e5afe01641145e389c989766"),
        new Hkdf(7, "c27718560fae2515acb17a874991d357",
            "4487f538b65c9058625057b4bbdd93e7",
            "",
            20, "35f274d31948fc03ce2c06501aaefe1b033655e8"),
        new Hkdf(8, "be0df9811ad0bf3b08358a3dc4a05981",
            "c98618bfeb59295f8bf1dd3804b1bf2c",
            "",
            42, "c5cc73041ea99289bfbc39aaf64595129b461651c69d3de5297d66f844b4d59257be9a82bddf228630c8"),
        new Hkdf(9, "529e91a61895f1c4ceb5b6994f48783b",
            "12e4ae515328983bab2d88da3cb32a95",
            "",
            64, "9c40abb65d7ef9826758a9818668624907b2bc0d9ff6b80d60673d2fdd68418874f48bf1960d75e19c6594d7079b6b01"
            + "9d8e3ec98705a6b4886e122c9eab955e"),
        new Hkdf(23, "d04f44faa4542b34f958d8a863801f2c",
            "",
            "ff6b5b655cbf2421a66d2f28408395a2ce57264f76bd60befd51cbfd9474faa47a97a9aa0f0e4338635633023cb36da1"
            + "2a3051f1f369355b687304e74c5218b315",
            80, "76ebb3133cbf07afb653393bea4e4ecdab9d8e8fcc5e79e67d5346312ce9e46e937b3393170b811e25f7621923f74e51"
            + "9b604ae2b9884fe2d7202782ee9e20100f95341d8b6ff1f39db23bab7b7edcd6"),
        new Hkdf(46, "8e9dfcf668a8b7e22c8d403c35af78324dafeadf",
            "",
            "b4d6ce377ee98d0e1614e3865354cda02dfeb92010ffbade5d1f7e4329f166995a67415d56221128b04de3e8c49437b9"
            + "e322986b5fe1256c7f8c81021b99ea96ae",
            80, "dd84d95073c84cc9d3d059855c220d74f288642a9f73cc2f20be70bbaae251b4341a4f20a5a9ee1e79f976124e9e3293"
            + "f790c489a52a00b64089ba57dc73e0f81fcebbcb7f75c7f9d02f6dd4bc7b5466"),
        new Hkdf(73, "ddba77f227f237c791c07ee7e1ce9d933ecad3614212cc98d4f12afc90a3b21f4c7c3b4c54f44ad7d1e8ce45cd36aad5"
            + "cb0bbf84e90cb054a1e7dc558690c5fa",
            "",
            "6b478027231379b6bbed6c61732aad5636b5aab2",
            32, "1a4d9bb4aebb50780a57fe8e922dfbf5ba6018236b2196a0f96d704b063f739e"),
        new Hkdf(74, "ddba77f227f237c791c07ee7e1ce9d933ecad3614212cc98d4f12afc90a3b21f4c7c3b4c54f44ad7d1e8ce45cd36aad5"
            + "cb0bbf84e90cb054a1e7dc558690c5fa",
            "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
            + "00000000000000000000000000000000",
            "6b478027231379b6bbed6c61732aad5636b5aab2",
            32, "1a4d9bb4aebb50780a57fe8e922dfbf5ba6018236b2196a0f96d704b063f739e"),
        new Hkdf(22, "68563b0e902eb3cc65fbf7f115845b12",
            "c4aed79aa346a7914b43668ddc839a249652dcf11b8aa051bcd1796d1ef5e5f766380b4349333359a1177d0c082b1f0d"
            + "e90bdff1fb60646ede4f08a2b1f63786",
            "b0aaceb3b0b8c885",
            16321, ""),
        new Hkdf(45, "b20178d1f3663371d5d347d7aded2fbce4a9c17d",
            "4e9cdbfe449915347ce68713d9715cf8d0b255323310b086b9f49cc19c37107aae89cc732ea70cd0d7ab5dbb77fda8f5"
            + "f6e081de737d8675db5373d8fa34b327",
            "02f69f053fbe2102",
            16321, ""),
        new Hkdf(68, "27d5dad26540e3f65798c7b74b9157fe3593a5ab618648713d7d28df3c7c9c0c",
            "64600a75d1efe1f475218428fe0f93cbb935e5e3023b09a75fb422f5b1ad6865e2bee1d77943583337354e507eb5bb43"
            + "c532bb4072d88428d73f72d9e5f3e83d",
            "3d9732f5268f673d",
            16321, ""));

    /** Go's crypto/cipher/gcm_test.go, aesGCMTests: the cases with a 32-byte key, a 12-byte nonce and a 16-byte tag (result = ciphertext and tag). */
    static final List<Gcm> GCM = List.of(
        new Gcm("5394e890d37ba55ec9d5f327f15680f6a63ef5279c79331643ad0af6d2623525",
            "3c819d9a9bed087615030b65",
            "",
            "",
            "d9b260d4bc4630733ffb642f5ce45726"),
        new Gcm("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308",
            "54cc7dc2c37ec006bcc6d1da",
            "007c5e5b3e59df24a7c355584fc1518d",
            "",
            "d50b9e252b70945d4240d351677eb10f937cdaef6f2822b6a3191654ba41b197"),
        new Gcm("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308",
            "e1934f5db57cc983e6b180e7",
            "73ed042327f70fe9c572a61545eda8b2a0c6e1d6c291ef19248e973aee6c312012f490c2c6f6166f4a59431e182663fc"
            + "aea05a",
            "0a8a18a7150e940c3d87b38e73baee9a5c049ee21795663e264b694a949822b639092d0e67015e86363583fcf0ca645a"
            + "f9f43375f05fdb4ce84f411dcbca73c2220dea03a20115d2e51398344b16bee1ed7c499b353d6c597af8",
            "fc1ae2b5dcd2c4176c3f538b4c3cc21197f79e608cc3730167936382e4b1e5a7b75ae1678bcebd876705477eb0e0fdbb"
            + "cda92fb9a0dc58c8d8f84fb590e0422e6077ef"),
        new Gcm("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308",
            "e1934f5db57cc983e6b180e7",
            "67c6697351ff4aec29cdbaabf2fbe3467cc254f81be8e78d765a2e63339fc99a66320db73158a35a255d051758e95ed4"
            + "abb2cdc69bb454110e827441213ddc8770e93ea141e1fc673e017e97eadc6b968f385c2aecb03bfb32af3c54ec18db5c"
            + "021afe43fbfaaa3afb29d1e6053c7c9475d8be6189f95cbba8990f95b1ebf1b3aabbccddee",
            "0a8a18a7150e940c3d87b38e73baee9a5c049ee21795663e264b694a949822b639092d0e67015e86363583fcf0ca645a"
            + "f9f43375f05fdb4ce84f411dcbca73c2220dea03a20115d2e51398344b16bee1ed7c499b353d6c597af8",
            "e8318fe5aada811280804f35fb2a89e54bf32b4e55ba7b953547dadb39421d1dc39c7c127c6008b208010177f02fc093"
            + "c8bbb8b3834d0e060d96dda96ba386c7c01224a4cac1edebffda4f9a64692bfbffb9f7c2999069fab84205224978a10d"
            + "815d5ab8fa31e4e11630ba01c3b6cb99bef5772357ce86b83b4fb45ea7146402d560b6ad07de635b9366865e788a6bcd"
            + "b132dcd079"),
        new Gcm("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308",
            "12823ab601c350ea4bc2488c",
            "793cd125b0b84a043e3ac67717",
            "",
            "e796c39074c7783a38193e3f8d46b355adacca7198d16d879fbfeac6e3"),
        new Gcm("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308",
            "0870d4b28a2954489a0abcd5",
            "67c6697351ff4aec29cdbaabf2fbe3467cc254f81be8e78d765a2e63339fc99a66320db73158a35a255d051758e95ed4"
            + "abb2cdc69bb454110e827441213ddc8770e93ea141e1fc673e017e97eadc6b968f385c2aecb03bfb32af3c54ec18db5c"
            + "021afe43fbfaaa3afb29d1e6053c7c9475d8be6189f95cbba8990f95b1ebf1b3",
            "05eff700e9a13ae5ca0bcbd0484764bd1f231ea81c7b64c514735ac55e4b79633b706424119e09dcaad4acf21b10af3b"
            + "33cde3504847155cbb6f2219ba9b7df50be11a1c7f23f829f8a41b13b5ca4ee8983238e0794d3d34bc5f4e77facb6c05"
            + "ac86212baa1a55a2be70b5733b045cd33694b3afe2f0e49e4f321549fd824ea9",
            "e4f13934744125b9c35935ed4c5ac7d0c16434d52eadef1da91c6abb62bc757f01e3e42f628f030d750826adceb961f0"
            + "675b81de48376b181d8781c6a0ccd0f34872ef6901b97ff7c2e152426b3257fb91f6a43f47befaaf7a2136fd0c97de8c"
            + "48517ce047a5641141092c717b151b44f0794a164b5861f0a77271d1bdbc332e9e43d3b9828ccfdbd4ae338da5baf7a9"));

    @Test
    void hkdfAsRfc5869SaysWithItsOwnVectors() {
        byte[] ikm = new byte[22];
        Arrays.fill(ikm, (byte) 0x0b);
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
                HexFormat.of().formatHex(Seal.expand("HmacSHA256", Seal.extract("HmacSHA256", seq(0, 13), ikm), seq(0xf0, 10), 42)), "A.1");
        assertEquals("b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87",
                HexFormat.of().formatHex(Seal.expand("HmacSHA256", Seal.extract("HmacSHA256", seq(0x60, 80), seq(0, 80)), seq(0xb0, 80), 82)), "A.2");
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
                HexFormat.of().formatHex(Seal.expand("HmacSHA256", Seal.extract("HmacSHA256", new byte[0], ikm), new byte[0], 42)), "A.3, no salt and no info");
    }

    @Test
    void hkdfSha512AsWycheproofSays() {
        for (Hkdf t : WYCHEPROOF) {
            byte[] prk = Seal.extract(h(t.salt()), h(t.ikm()));
            if (t.okm().isEmpty()) { assertThrows(IllegalArgumentException.class, () -> Seal.expand(prk, h(t.info()), t.size()), "test " + t.tcId() + " asks past the limit"); continue; }
            assertEquals(t.okm(), HexFormat.of().formatHex(Seal.expand(prk, h(t.info()), t.size())), "Wycheproof test " + t.tcId());
        }
    }

    @Test
    void aes256GcmAsTheVectorsSay() throws Exception {
        for (Gcm g : GCM) {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(h(g.key()), "AES"), new GCMParameterSpec(128, h(g.nonce())));
            c.updateAAD(h(g.ad()));
            assertEquals(g.result(), HexFormat.of().formatHex(c.doFinal(h(g.plaintext()))), "sealed, key " + g.key().substring(0, 8));
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(h(g.key()), "AES"), new GCMParameterSpec(128, h(g.nonce())));
            c.updateAAD(h(g.ad()));
            assertArrayEquals(h(g.plaintext()), c.doFinal(h(g.result())), "opened");
            byte[] bent = h(g.result());
            bent[bent.length - 1] ^= 1;
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(h(g.key()), "AES"), new GCMParameterSpec(128, h(g.nonce())));
            c.updateAAD(h(g.ad()));
            assertThrows(AEADBadTagException.class, () -> c.doFinal(bent), "one bit of the tag changed: refused");
        }
    }
}
