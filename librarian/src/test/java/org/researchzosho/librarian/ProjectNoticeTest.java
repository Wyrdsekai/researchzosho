package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.VersionStandIns;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The project's message (0.8.11): read only when its signature passes with the program's key, over the form's name, this program's name and
 * the message's exact bytes, and when every field is as the form says; anything else is no message. The forms agree with the owner's tool
 * both ways: a key and a notice made by scripts/site/write-notice (openssl) are read here, and signed again here to the same bytes; the
 * tool's own test reads a key and a notice the JDK made. Keys of the test's own; nothing here reaches the network.
 */
class ProjectNoticeTest {

    static final ObjectMapper M = new ObjectMapper();
    static final LocalDate TODAY = LocalDate.parse("2027-01-01");

    @TempDir Path home;
    String realHome;
    KeyPair pair, other;

    @BeforeEach
    void setUp() throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ProjectNotice.KEY = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        ProjectNotice.NOW = () -> TODAY.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + 3_600_000;
    }

    @AfterEach
    void tearDown() {
        ProjectNotice.KEY = ProjectNotice.PUBLIC_KEY;
        ProjectNotice.NOW = System::currentTimeMillis;
        VersionStandIns.reset();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    // ── the stand-ins: a message, signed ───────────────────────────────────────────────────────────────────────────

    static ObjectNode message() {
        ObjectNode m = M.createObjectNode().put("id", "2027-01-a").put("until", TODAY.plusDays(10).toString());
        m.putObject("text").put("en", "Please update once: researchzosho update now.").put("ja", "一度だけ更新してください。");
        return m;
    }

    static ObjectNode with(Consumer<ObjectNode> change) { ObjectNode m = message(); change.accept(m); return m; }

    static byte[] sign(PrivateKey k, String program, byte[] message) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(k);
        s.update(ProjectNotice.signedBytes(program, message));
        return s.sign();
    }

    static byte[] file(byte[] message, byte[] signature) {
        Base64.Encoder b = Base64.getEncoder();
        return ("{\"message\":\"" + b.encodeToString(message) + "\",\"signature\":\"" + b.encodeToString(signature) + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    byte[] signed(String messageJson) throws Exception {
        byte[] m = messageJson.getBytes(StandardCharsets.UTF_8);
        return file(m, sign(pair.getPrivate(), ProjectNotice.PROGRAM, m));
    }

    byte[] signed(ObjectNode m) throws Exception { return signed(M.writeValueAsString(m)); }

    ProjectNotice.Message read(byte[] f) { return ProjectNotice.read(f, ProjectNotice.KEY, TODAY); }

    // ── what is read, and what is no message ──────────────────────────────────────────────────────────────────────

    @Test
    void aSignedMessageIsReadWithItsFieldsAndAFieldItDoesNotKnowIsLeftAside() throws Exception {
        ProjectNotice.Message m = read(signed(with(x -> x.put("from", "0.8.8").put("to", "0.8.10").put("link", "https://researchzosho.org/#install").put("colour", "red"))));
        assertNotNull(m);
        assertEquals("2027-01-a", m.id());
        assertEquals(TODAY.plusDays(10), m.until());
        assertEquals("Please update once: researchzosho update now.", m.in("en"));
        assertEquals("一度だけ更新してください。", m.in("ja"));
        assertEquals("Please update once: researchzosho update now.", m.in("de"), "a language it is not written in: English");
        assertEquals("https://researchzosho.org/#install", m.link());
        assertTrue(m.forVersion("0.8.8") && m.forVersion("0.8.9") && m.forVersion("0.8.10"), "from and to included");
        assertFalse(m.forVersion("0.8.7") || m.forVersion("0.8.11") || m.forVersion("0.10.0"), "compared as numbers");
        assertFalse(m.forVersion("0.8.11 (source tree)"));
        assertTrue(read(signed(message())).forVersion("9.9.9"), "neither from nor to: every version");
    }

    @Test
    void aSignatureThatDoesNotPassIsNoMessage() throws Exception {
        byte[] good = signed(message());
        assertNotNull(read(good), "the control: the file as signed");
        byte[] m = M.writeValueAsBytes(message());
        byte[] changed = m.clone(); changed[changed.length - 5] ^= 1;
        assertNull(read(file(changed, sign(pair.getPrivate(), ProjectNotice.PROGRAM, m))), "a changed byte of the message");
        byte[] sig = sign(pair.getPrivate(), ProjectNotice.PROGRAM, m);
        byte[] bent = sig.clone(); bent[10] ^= 1;
        assertNull(read(file(m, bent)), "a changed byte of the signature");
        assertNull(read(file(m, Arrays.copyOf(sig, 63))), "a signature of 63 bytes");
        assertNull(read(file(m, sign(other.getPrivate(), ProjectNotice.PROGRAM, m))), "another key's");
        assertNull(read(file(m, sign(pair.getPrivate(), "codezaiku", m))), "signed by the project's key for CodeZaiku: not for this program");
        Signature bare = Signature.getInstance("Ed25519"); bare.initSign(pair.getPrivate()); bare.update(m);
        assertNull(read(file(m, bare.sign())), "the message's bytes alone, without the form's head");
        assertNull(ProjectNotice.read(good, "PLACEHOLDER-NO-KEY-YET", TODAY), "a program with no key: every message refused");
        assertNull(ProjectNotice.publicKey("PLACEHOLDER-NO-KEY-YET"), "the placeholder is no key");
        // the key the program carries is the project's: a key, and one this test cannot sign for
        assertNotNull(ProjectNotice.publicKey(ProjectNotice.PUBLIC_KEY), "the program carries a key");
        assertNull(ProjectNotice.read(good, ProjectNotice.PUBLIC_KEY, TODAY), "and refuses a message signed with any other");
    }

    @Test
    void everyFieldOutOfItsFormIsNoMessage() throws Exception {
        assertNotNull(read(signed(with(x -> x.put("until", TODAY.toString())))), "until today: shown today");
        assertNotNull(read(signed(with(x -> x.put("until", TODAY.plusDays(90).toString())))), "90 days ahead: taken");
        String four = "😀".repeat(400);
        assertNotNull(read(signed(with(x -> ((ObjectNode) x.get("text")).put("en", four)))), "400 characters, each of two Java chars: taken");
        assertNotNull(read(signed(with(x -> x.put("id", "a".repeat(64))))));
        String[][] amiss = {
                {"until", TODAY.minusDays(1).toString(), "over yesterday"}, {"until", TODAY.plusDays(91).toString(), "91 days ahead"}, {"until", "2027-02-30", "no such day"},
                {"until", "1 Feb 2027", "not YYYY-MM-DD"}, {"id", "Upper", "a capital in the id"}, {"id", "a".repeat(65), "an id of 65"}, {"id", "", "no id"},
                {"from", "0.9", "from not X.Y.Z"}, {"to", "next", "to not a version"}, {"link", "http://researchzosho.org/", "a link not https"},
                {"link", "https://example.org/", "a foreign link"}, {"link", "https://researchzosho.org.example.org/", "a foreign host that begins like ours"},
                {"link", "https://researchzosho.org/a b", "a space in the link"}, {"link", "https://researchzosho.org/\"onclick=x", "a quote in the link"},
                {"link", "https://researchzosho.org/" + "a".repeat(175), "a link of 201"}, {"link", "https://codezaiku.org/", "CodeZaiku's site"}};
        for (String[] a : amiss) assertNull(read(signed(with(x -> x.put(a[0], a[1])))), a[2]);
        assertNull(read(signed(with(x -> x.put("from", "0.9.0").put("to", "0.8.0")))), "from after to");
        assertNull(read(signed(with(x -> x.putNull("from")))), "from that is null");
        assertNull(read(signed(with(x -> x.put("until", 20270110)))), "until a number");
        assertNull(read(signed(with(x -> ((ObjectNode) x.get("text")).put("en", "😀".repeat(401))))), "401 characters");
        assertNull(read(signed(with(x -> ((ObjectNode) x.get("text")).put("en", "   ")))), "blank words");
        assertNull(read(signed(with(x -> { ((ObjectNode) x.get("text")).remove("en"); }))), "no English");
        assertNull(read(signed(with(x -> ((ObjectNode) x.get("text")).put("english", "w")))), "a language that is no code");
        assertNull(read(signed(with(x -> ((ObjectNode) x.get("text")).putObject("fr")))), "words that are no string");
        assertNull(read(signed(with(x -> x.remove("text")))), "no text");
        assertNull(read(signed("[1,2]")), "a message that is no object");
        String json = M.writeValueAsString(message());
        assertNull(read(signed(json.substring(0, json.length() - 1) + ",\"id\":\"other\"}")), "a key twice in the message");
        assertNull(read(signed(json + " {}")), "anything after the message");
        byte[] good = signed(message());
        String g = new String(good, StandardCharsets.UTF_8);
        assertNull(read((g.substring(0, g.length() - 1) + ",\"message\":\"e30=\"}").getBytes(StandardCharsets.UTF_8)), "a key twice in the file");
        assertNull(read(g.replace("\"message\":\"", "\"message\":\" ").getBytes(StandardCharsets.UTF_8)), "base64 with a blank in it");
        assertNull(read("{}".getBytes(StandardCharsets.UTF_8)), "the file write-notice down leaves");
        assertNull(read(new byte[0]));
        String head = g.substring(0, g.length() - 1);   // the file without its closing brace, blanks put before it
        byte[] most = (head + " ".repeat(ProjectNotice.MOST_BYTES - good.length) + "}").getBytes(StandardCharsets.UTF_8);
        byte[] over = (head + " ".repeat(ProjectNotice.MOST_BYTES - good.length + 1) + "}").getBytes(StandardCharsets.UTF_8);
        assertEquals(ProjectNotice.MOST_BYTES, most.length);
        assertNotNull(read(most), "8192 bytes: taken");
        assertNull(read(over), "8193 bytes: no message");
    }

    @Test
    void whatIsNotShownAsItselfIsShownAsItsCode() {
        assertEquals("plain words, 日本語, 😀", ProjectNotice.visible("plain words, 日本語, 😀"));
        assertEquals("a\\u001B[31mred\\u0007", ProjectNotice.visible("a\u001b[31mred\u0007"), "a terminal's colour and bell");
        assertEquals("one\\u000Atwo\\u2028three", ProjectNotice.visible("one\ntwo three"), "line breaks: one line");
        assertEquals("abc\\u202Edef\\u200B", ProjectNotice.visible("abc‮def​"), "text turned around, and an invisible space");
        assertEquals("hidden: \\u{E0041}\\u{E0042}", ProjectNotice.visible("hidden: 󠁁󠁂"), "tag characters, which a model reads and a person never sees");
        assertEquals("half \\uD800 a pair", ProjectNotice.visible("half \uD800 a pair"));
        assertEquals("<b>markup</b> stays as written", ProjectNotice.visible("<b>markup</b> stays as written"), "a page escapes it besides");
    }

    // ── the forms, with the owner's tool, both ways ──────────────────────────────────────────────────────────────────

    static byte[] resource(String name) throws Exception {
        try (InputStream in = ProjectNoticeTest.class.getResourceAsStream("notice/by-write-notice/" + name)) { return in.readAllBytes(); }
    }

    @Test
    void theKeysAndTheNoticeOfWriteNoticeAreJavasOwnFormsAndSignToTheSameBytes() throws Exception {
        // the standard's own vector (RFC 8032, test 2): the 44-byte X.509 form built from its public key verifies its signature
        byte[] x509 = HexFormat.of().parseHex("302a300506032b6570032100" + "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
        Signature v = Signature.getInstance("Ed25519");
        v.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(x509)));
        v.update(new byte[]{0x72});
        assertTrue(v.verify(HexFormat.of().parseHex("92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00")));
        assertNotNull(ProjectNotice.publicKey(Base64.getEncoder().encodeToString(x509)), "the program's own reading of the form");
        // the JDK's own encodings are the forms the tool writes: 44 and 48 bytes, the same heads
        assertEquals(44, pair.getPublic().getEncoded().length);
        assertEquals("302a300506032b6570032100", HexFormat.of().formatHex(pair.getPublic().getEncoded(), 0, 12));
        assertEquals("302e020100300506032b657004220420", HexFormat.of().formatHex(pair.getPrivate().getEncoded(), 0, 16));
        assertEquals(48, pair.getPrivate().getEncoded().length);
        // a key pair and a notice made by scripts/site/write-notice
        String pub = new String(resource("public"), StandardCharsets.US_ASCII).strip();
        byte[] notice = resource("notice");
        ProjectNotice.Message m = ProjectNotice.read(notice, pub, TODAY);
        assertNotNull(m, "the tool's notice reads here");
        assertEquals("made-by-write-notice", m.id());
        assertEquals("write-notice が署名し、Java が読みます。", m.in("ja"));
        assertEquals("0.9.0", m.to());
        assertNull(ProjectNotice.read(notice, ProjectNotice.KEY, TODAY), "with another key: nothing");
        PrivateKey theirs = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(new String(resource("private-key-for-tests-only"), StandardCharsets.US_ASCII).strip())));
        var outer = M.readTree(notice);
        byte[] message = Base64.getDecoder().decode(outer.get("message").asText());
        assertArrayEquals(Base64.getDecoder().decode(outer.get("signature").asText()), sign(theirs, ProjectNotice.PROGRAM, message),
                "the tool's private key file read by Java signs the same bytes to the same signature: one Ed25519, one form");
    }

    // ── kept, and checked again when read ───────────────────────────────────────────────────────────────────────────

    @Test
    void onlyAMessageThatPassesIsKeptAndItIsCheckedAgainEachTimeItIsRead() throws Exception {
        VersionStandIns.running("0.8.11");
        byte[] good = signed(with(x -> x.put("from", "0.8.11")));
        ProjectNotice.answered(200, good);
        assertArrayEquals(good, Files.readAllBytes(ProjectNotice.file()), "kept as it came");
        assertEquals("2027-01-a", ProjectNotice.kept().id());
        ProjectNotice.answered(404, null);
        assertFalse(Files.exists(ProjectNotice.file()), "a 404: taken down");
        ProjectNotice.answered(200, good);
        ProjectNotice.answered(200, signed(with(x -> x.put("link", "https://example.org/"))));
        assertFalse(Files.exists(ProjectNotice.file()), "an answer that does not pass: nothing kept, the one before dropped");
        ProjectNotice.answered(200, good);
        ProjectNotice.answered(-1, null);
        assertFalse(Files.exists(ProjectNotice.file()), "no answer at all: nothing");
        ProjectNotice.answered(200, good);
        byte[] onDisk = Files.readAllBytes(ProjectNotice.file());
        onDisk[20] ^= 1;
        Files.write(ProjectNotice.file(), onDisk);
        assertNull(ProjectNotice.kept(), "a kept file changed on the disk: its signature is checked again");
        ProjectNotice.answered(200, good);
        VersionStandIns.running("0.8.10");
        assertNull(ProjectNotice.kept(), "a version it is not for");
        VersionStandIns.running("0.8.11");
        ProjectNotice.NOW = () -> Instant.parse(TODAY.plusDays(11) + "T00:00:01Z").toEpochMilli();
        assertNull(ProjectNotice.kept(), "the day after until");
        ProjectNotice.NOW = () -> Instant.parse(TODAY.plusDays(10) + "T23:59:59Z").toEpochMilli();
        assertNotNull(ProjectNotice.kept(), "until's own day, to its end (UTC)");
    }
}
