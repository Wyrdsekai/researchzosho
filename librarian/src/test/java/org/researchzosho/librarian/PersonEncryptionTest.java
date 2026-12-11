package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.OnDisk;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A single person's encryption (stage 4b) through every surface in this process: the command line's two steps, the second only with the
 * person's typed yes at a terminal; the protocol (what MCP and the API call) giving the first step alone and refusing "off"; the settings
 * page's box and its button, sent once; the chat's first step and its own question; a new library while encryption is on, encrypted from
 * its birth; status; and the settings folder's own content encrypted and opened with the library. Every plain-library start is skipped
 * under the tests' switch, which encrypts every library from its birth (the conversion's own tests run in both).
 */
class PersonEncryptionTest {
    /** A stop where a kill would land. */
    static final class ConversionTestKill extends RuntimeException { ConversionTestKill() { super("stopped here by the test"); } }

    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path tmp;
    String realHome;
    Path lib, home;

    @BeforeEach void scratch() throws IOException {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        UseLock.forget(); Keys.noHome(); PersonEncryption.forget();
        home = Config.home();
        lib = tmp.resolve("lib");
        LibraryStore s = new LibraryStore(Layer.asItLies(lib));
        s.init();
        s.identity();
        Files.createDirectories(s.rawDir());
        Files.writeString(s.rawDir().resolve("lamp.md"), "the harbour lamp, written down", StandardCharsets.UTF_8);
        Files.writeString(s.findingsDir().resolve("F-0001.md"), "a claim about the lamp", StandardCharsets.UTF_8);
        Files.createDirectories(home.resolve("recalls"));
        Files.writeString(home.resolve("recalls").resolve("walk.md"), "a recall of a walk", StandardCharsets.UTF_8);
    }

    @AfterEach void back() throws IOException {
        StepAside.forget();
        if (realHome == null) return;
        Config.set(PersonEncryption.SETTING, "");
        UseLock.forget(); Keys.noHome(); PersonEncryption.forget();
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    LibraryStore store() { return new LibraryStore(Layer.asItLies(lib)); }

    record Said(int code, String out) { }

    Said command(String value, String typed) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(b, true, StandardCharsets.UTF_8);
        int rc = EncryptionCommand.set(store(), value, out, typed == null ? null : new BufferedReader(new StringReader(typed)), () -> false);
        return new Said(rc, b.toString(StandardCharsets.UTF_8));
    }

    Path keys() { return PersonEncryption.keysFolder(); }
    String id() throws IOException { return PersonEncryption.libraryId(lib); }

    @Test
    void theCommandLineTakesTwoStepsAndTheSecondOnlyFromAPersonAtATerminal() throws Exception {
        // with no terminal: the first step alone; the keys made, nothing encrypted
        Said first = command("on", null);
        assertEquals(0, first.code(), first.out());
        for (String s : new String[]{Pages.t(EncryptionWords.KEYS_HEAD), Pages.t(EncryptionWords.KEYS_MADE, keys()), Pages.t(EncryptionWords.KEYS_COPY), Pages.t(EncryptionWords.OLDER),
                Pages.t(EncryptionWords.NOTHING_YET), Pages.t(EncryptionWords.FREED), EncryptionWords.terminal(EncryptionWords.NOT_A_TERMINAL, EncryptionCommand.settingsPage(store()))})
            assertTrue(first.out().contains(s), "said: " + s + "\n" + first.out());
        assertTrue(first.out().contains(id() + ".key opens the library"), first.out());
        assertTrue(Files.exists(KeyFile.of(keys(), id())) && Files.exists(KeyFile.of(keys(), "home")), "the first step makes both key files");
        assertFalse(RootRecord.in(lib), "and encrypts nothing");
        assertFalse(PersonEncryption.on(), "and sets nothing");
        // a person who does not answer yes: nothing
        Said no = command("on", "not yet\n");
        assertTrue(no.out().contains(Pages.t(EncryptionWords.KEYS_THERE, keys())), "the keys are there from the first time: " + no.out());
        assertTrue(no.out().contains(Pages.t(EncryptionWords.NOT_YES, keys())), no.out());
        assertFalse(RootRecord.in(lib));
        // their yes: encrypted here and now (no service runs), with how far it has come and how long it took
        Said yes = command("on", "yes\n");
        assertEquals(0, yes.code(), yes.out());
        assertTrue(yes.out().contains("Encrypting: "), yes.out());
        assertTrue(yes.out().contains("The library is encrypted: "), yes.out());
        assertTrue(RootRecord.in(lib) && RootRecord.in(home.resolve("recalls")), "the library and the settings folder's own content");
        assertNull(Conversion.marked(lib));
        assertTrue(PersonEncryption.on());
        assertNull(PersonEncryption.owed(), "nothing owed once it is done");
        assertEquals("the harbour lamp, written down", Files.readString(store().rawDir().resolve("lamp.md")), "read through its key");
        assertEquals(EncryptionWords.terminal(EncryptionWords.STATUS_ON, keys()), PersonEncryption.statusLine(lib));
        Said again = command("on", "yes\n");
        assertTrue(again.out().contains(Pages.t(EncryptionWords.ALREADY_ON)), again.out());
        // off: with no terminal, refused; with the person's yes, opened, the keys left where they are
        Said refused = command("off", null);
        assertEquals(1, refused.code());
        assertTrue(refused.out().contains(Pages.t(EncryptionWords.AGENT_OFF, EncryptionCommand.settingsPage(store()))), refused.out());
        assertTrue(RootRecord.in(lib));
        Said off = command("off", "yes\n");
        assertEquals(0, off.code(), off.out());
        assertTrue(off.out().contains("The library is no longer encrypted: "), off.out());
        assertFalse(RootRecord.in(lib) || RootRecord.in(home.resolve("recalls")));
        assertTrue(Files.exists(KeyFile.of(keys(), id())), "the keys stay");
        assertEquals("the harbour lamp, written down", Files.readString(lib.resolve("raw").resolve("lamp.md")));
        assertEquals("a recall of a walk", Files.readString(home.resolve("recalls").resolve("walk.md")));
        assertEquals(EncryptionWords.STATUS_OFF, PersonEncryption.statusLine(lib));
    }

    @Test
    void overTheProtocolTheFirstStepAloneAndOffIsThePersonsOwn() throws Exception {
        LibraryProtocol p = new LibraryProtocol(store());
        ObjectNode a = (ObjectNode) M.readTree("{\"op\":\"set\",\"name\":\"encryption\",\"value\":\"on\",\"patron\":{\"did\":\"person\",\"name\":\"\",\"runtime\":\"mcp\"}}");
        JsonNode r = p.settings(a);
        assertFalse(r.path("set").asBoolean(true), r.toString());
        assertEquals("keys", r.path("step").asText(), r.toString());
        assertTrue(r.path("note").asText().contains(Pages.t(EncryptionWords.KEYS_HEAD)), r.toString());
        assertTrue(r.path("note").asText().endsWith(Pages.t(EncryptionWords.AGENT_NOTE, EncryptionCommand.settingsPage(store()))), r.toString());
        assertTrue(Files.exists(KeyFile.of(keys(), id())));
        assertFalse(RootRecord.in(lib), "an agent's call never encrypts");
        assertNull(PersonEncryption.owed(), "nor owes it");
        a.put("value", "off");
        ProtocolError e = assertThrows(ProtocolError.class, () -> p.settings(a));
        assertEquals(Pages.t(EncryptionWords.AGENT_OFF, EncryptionCommand.settingsPage(store())), e.getMessage());
        a.put("value", "maybe");
        assertThrows(ProtocolError.class, () -> p.settings(a));
    }

    static final Pattern TOKEN = Pattern.compile("name=\"token\" value=\"([0-9a-f]+)\"");

    /**
     * The page, over HTTP as a browser posts it: step two and the wish taken back only from the person's own browser (no key, the browser's
     * word that the form came from this page, the token this page gave that browser, used once); a write key, a script with no headers, a
     * token of another browser, or one used before: refused, nothing owed.
     */
    @Test
    void thePageTakesStepTwoOnlyFromThePersonsOwnBrowserWithItsOwnToken() throws Exception {
        LibraryStore st = store();
        LibrarianDaemon d = LibrarianDaemon.start(st, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            String base = "http://127.0.0.1:" + d.port();
            HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NEVER).build();
            HttpClient another = HttpClient.newBuilder().cookieHandler(new CookieManager()).followRedirects(HttpClient.Redirect.NEVER).build();
            String write = ApiKeys.mint(st, "person", "a program of mine", Patrons.Level.write).secret();
            // step one: the box, the button and its token
            HttpResponse<String> first = post(browser, base, "op=encryption_on", "Sec-Fetch-Site", "same-origin");
            assertEquals(200, first.statusCode(), first.body());
            assertTrue(first.body().contains(Pages.esc(Pages.t(EncryptionWords.PAGE_BOX, keys()))), first.body());
            Matcher m = TOKEN.matcher(first.body());
            assertTrue(m.find(), first.body());
            String token = m.group(1);
            // refused: a write key, a script that sends no headers, another browser with the same token, another site
            assertEquals(403, post(browser, base, "op=encryption_confirm&copied=1&token=" + token, "Sec-Fetch-Site", "same-origin", "Authorization", "Bearer " + write).statusCode(), "a program with the person's write key");
            assertEquals(403, post(browser, base, "op=encryption_confirm&copied=1&token=" + token).statusCode(), "a script with no headers at all");
            assertEquals(403, post(another, base, "op=encryption_confirm&copied=1&token=" + token, "Sec-Fetch-Site", "same-origin").statusCode(), "another browser with this one's token");
            assertEquals(403, post(browser, base, "op=encryption_confirm&copied=1&token=" + token, "Sec-Fetch-Site", "cross-site").statusCode(), "another site");
            assertNull(PersonEncryption.owed(), "nothing owed by any of them");
            // the person's own browser, the box not ticked: nothing; the token is spent
            HttpResponse<String> unticked = post(browser, base, "op=encryption_confirm&token=" + token, "Sec-Fetch-Site", "same-origin");
            assertTrue(unticked.body().contains(Pages.esc(Pages.t(EncryptionWords.PAGE_BOX_MISSING))), unticked.body());
            assertEquals(403, post(browser, base, "op=encryption_confirm&copied=1&token=" + token, "Sec-Fetch-Site", "same-origin").statusCode(), "a token is good once");
            assertNull(PersonEncryption.owed());
            // drawn again, ticked: owed; a program started by hand is asked to be started again
            m = TOKEN.matcher(post(browser, base, "op=encryption_on", "Sec-Fetch-Site", "same-origin").body());
            assertTrue(m.find());
            HttpResponse<String> go = post(browser, base, "op=encryption_confirm&copied=1&token=" + m.group(1), "Sec-Fetch-Site", "same-origin");
            assertEquals(200, go.statusCode(), go.body());
            assertTrue(go.body().contains(Pages.esc(Pages.t(EncryptionWords.RESTART_BY_HAND))), go.body());
            PersonEncryption.Owed o = PersonEncryption.owed();
            assertNotNull(o);
            assertEquals(Conversion.Way.ENCRYPT, o.way());
            assertEquals(lib.toAbsolutePath().normalize(), o.library());
            assertTrue(PersonEncryption.on(), "the setting is written with what is owed");
            assertTrue(EncryptionPage.section(store()).contains(Pages.esc(Pages.t(EncryptionPage.STATE_WANTED))), "the page says it is asked for and has not begun");
            // taken back, from the person's own browser
            m = TOKEN.matcher(post(browser, base, "op=encryption_off", "Sec-Fetch-Site", "same-origin").body());
            assertTrue(m.find());
            assertEquals(403, post(browser, base, "op=encryption_cancel&token=" + m.group(1), "Authorization", "Bearer " + write).statusCode(), "not by a key");
            m = TOKEN.matcher(post(browser, base, "op=encryption_off", "Sec-Fetch-Site", "same-origin").body());
            assertTrue(m.find());
            HttpResponse<String> back = post(browser, base, "op=encryption_cancel&token=" + m.group(1), "Sec-Fetch-Site", "same-origin");
            assertTrue(back.body().contains(Pages.esc(Pages.t(EncryptionWords.TAKEN_BACK, keys()))), back.body());
            assertNull(PersonEncryption.owed(), "nothing owed now");
            assertFalse(PersonEncryption.on());
            assertFalse(RootRecord.in(lib));
        } finally { d.stop(); }
    }

    static HttpResponse<String> post(HttpClient c, String base, String form, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/settings")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form));
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return c.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theChatShowsTheFirstStepAndTheSecondIsItsOwnQuestionTakenOnlyFromThePersonsOwnBrowser() throws Exception {
        JsonNode on = M.readTree("{\"op\":\"set\",\"name\":\"encryption\",\"value\":\"on\"}");
        assertTrue(Librarian.waitsForYes("library_settings", on), "held for the person's yes, as every setting");
        assertEquals(GoAhead.Kind.NEVER, GoAhead.kind("library_settings", on), "and no go-ahead reaches it");
        try {
            EncryptionChat.BROWSER.set(true);
            EncryptionChat.Step first = EncryptionChat.answer(store(), "library_settings", on, Patrons.Patron.OWNER_WEB);
            assertTrue(first.said().contains(Pages.t(EncryptionWords.KEYS_HEAD)), first.said());
            assertEquals(Pages.t(EncryptionWords.CHAT_ASK, keys()), first.ask(), "the library's own question");
            assertEquals(EncryptionChat.CONFIRM, first.own());
            assertNull(PersonEncryption.owed(), "the first step owes nothing");
            // not the person in their own browser: a reader let in, a program's chat, a terminal chat with no terminal
            assertEquals(Pages.t(EncryptionWords.CHAT_PERSON_ONLY), EncryptionChat.answer(store(), EncryptionChat.CONFIRM, M.createObjectNode(), new Patrons.Patron("did:key:reader", "a reader", "web")).said());
            EncryptionChat.BROWSER.set(false);
            assertEquals(Pages.t(EncryptionWords.CHAT_PERSON_ONLY), EncryptionChat.answer(store(), EncryptionChat.CONFIRM, M.createObjectNode(), Patrons.Patron.OWNER_WEB).said(), "a key's or a script's chat");
            assertEquals(Pages.t(EncryptionWords.CHAT_PERSON_ONLY), EncryptionChat.answer(store(), EncryptionChat.CONFIRM, M.createObjectNode(), Librarian.person()).said(), "a terminal chat with piped input");
            assertNull(PersonEncryption.owed());
            EncryptionChat.BROWSER.set(true);
            EncryptionChat.Step yes = EncryptionChat.answer(store(), EncryptionChat.CONFIRM, M.createObjectNode(), Patrons.Patron.OWNER_WEB);
            assertEquals(Pages.t(EncryptionWords.RESTART_BY_HAND), yes.said());
            assertEquals(Conversion.Way.ENCRYPT, PersonEncryption.owed().way());
            // off while it has not begun: taking it back, the library's own question
            EncryptionChat.Step off = EncryptionChat.answer(store(), "library_settings", M.readTree("{\"op\":\"set\",\"name\":\"encryption\",\"value\":\"off\"}"), Patrons.Patron.OWNER_WEB);
            assertEquals(EncryptionChat.CANCEL, off.own());
            assertEquals(Pages.t(EncryptionWords.TAKEN_BACK, keys()), EncryptionChat.answer(store(), EncryptionChat.CANCEL, M.createObjectNode(), Patrons.Patron.OWNER_WEB).said());
            assertNull(PersonEncryption.owed());
        } finally { EncryptionChat.BROWSER.remove(); }
    }

    @Test
    void aNewLibraryWhileEncryptionIsOnIsEncryptedFromItsBirth() throws Exception {
        Config.set(PersonEncryption.SETTING, "on");
        Path fresh = tmp.resolve("fresh");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        PrintStream was = System.out;
        System.setOut(new PrintStream(b, true, StandardCharsets.UTF_8));
        try { new LibraryStore(Layer.asItLies(fresh)).init(); } finally { System.setOut(was); }
        assertTrue(RootRecord.in(fresh), "its record before any file");
        String id = Keys.recordOf(fresh).id();
        assertTrue(Files.exists(KeyFile.of(keys(), id)), "its key file");
        assertTrue(b.toString(StandardCharsets.UTF_8).contains(Pages.t(EncryptionWords.NEW_KEY, KeyFile.of(keys(), id))), b.toString(StandardCharsets.UTF_8));
        LibraryStore s = new LibraryStore(Layer.asItLies(fresh));
        assertEquals(id, s.identity().id(), "the library's own id is its key's");
        assertTrue(Files.exists(s.frontierFile()), "made through its layer");
        Config.set(PersonEncryption.SETTING, "");
        Path plain = tmp.resolve("plain");
        new LibraryStore(Layer.asItLies(plain)).init();
        assertFalse(RootRecord.in(plain), "with encryption off, plain as before");
    }

    /** The folders on the settings folder's list of the libraries this install encrypted, which the way back to an older version reads. */
    static List<String> listed() { return PersonEncryption.encryptedFolders().stream().map(Path::toString).toList(); }

    /**
     * Every library this install encrypts is on the list the way back to an older version reads, also one encrypted from its start (the
     * reader's case: with encryption on, a second library made with init was not on it, so with the first one opened again the way back was
     * allowed while the second was encrypted). A library taken in from an archive while encryption is on is on it too, and the take names
     * the key file it made, as init does; taken in again with that key file there already, it uses that key and names none.
     */
    @Test
    void aLibraryEncryptedFromItsStartIsOnTheListTheWayBackReadsAndATakeNamesItsNewKeyFile() throws Exception {
        Config.set(PersonEncryption.SETTING, "on");
        Path fresh = tmp.resolve("fresh");
        PrintStream was = System.out;
        System.setOut(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        try { new LibraryStore(Layer.asItLies(fresh)).init(); } finally { System.setOut(was); }
        assertTrue(RootRecord.in(fresh));
        assertTrue(listed().contains(fresh.toAbsolutePath().normalize().toString()), "made encrypted by init: on the list " + listed());
        assertFalse(RootRecord.in(lib), "the person's own library is plain");
        assertTrue(Updater.encryptedHere(), "the way back sees the library encrypted from its start");
        // an archive of the person's plain library, taken in while encryption is on
        Path zip = tmp.resolve("lamp" + LibraryArchive.SUFFIX);
        try (var o = Files.newOutputStream(zip)) { LibraryArchive.write(o, Layer.asItLies(lib), null, id(), "lamp", "The lamp", 0, "the test"); }
        Path into = tmp.resolve("taken");
        ByteArrayOutputStream b = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        assertEquals(0, LibraryArchive.take(new String[]{"researchzosho", "take", zip.toString(), into.toString()}, new PrintStream(b, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8)), e.toString(StandardCharsets.UTF_8));
        String said = b.toString(StandardCharsets.UTF_8);
        assertTrue(RootRecord.in(into), "encrypted from its unpacking");
        assertTrue(Files.exists(KeyFile.of(keys(), id())), "its key file");
        assertTrue(said.contains("  " + Pages.t(EncryptionWords.NEW_KEY, KeyFile.of(keys(), id()))), "the take names the key file it made: " + said);
        assertTrue(listed().contains(into.toAbsolutePath().normalize().toString()), "on the list " + listed());
        // again, the key file there already: its key, and no new key file said
        Path again = tmp.resolve("taken-again");
        b.reset();
        assertEquals(0, LibraryArchive.take(new String[]{"researchzosho", "take", zip.toString(), again.toString()}, new PrintStream(b, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8)), e.toString(StandardCharsets.UTF_8));
        assertTrue(RootRecord.in(again));
        assertFalse(b.toString(StandardCharsets.UTF_8).contains(Pages.t(EncryptionWords.NEW_KEY, KeyFile.of(keys(), id()))), "no key file made, none said: " + b);
        assertTrue(listed().contains(again.toAbsolutePath().normalize().toString()), "on the list " + listed());
    }

    /** Counts are said rightly with one and with more: one second, one backup made before. */
    @Test
    void oneAndManyAreSaidRightly() throws Exception {
        assertEquals(Pages.t("1 second"), EncryptionWords.lasted(1));
        assertEquals(Pages.t("1 second"), EncryptionWords.lasted(0), "never 0 seconds");
        assertEquals(Pages.t("{0} seconds", 26), EncryptionWords.lasted(26));
        if (Keys.switchEncryptsNew()) return;   // the look of a plain library; under the switch every library is encrypted from its making
        Path backups = Backup.dir(store());
        Files.createDirectories(backups);
        Files.writeString(backups.resolve("lib-2026-12-10.zip"), "a backup made before");
        PersonEncryption.keys(Layer.asItLies(lib));
        List<String> one = PersonEncryption.look(Layer.asItLies(lib), Conversion.Way.ENCRYPT).said();
        assertTrue(one.contains(Pages.t(EncryptionWords.BACKUP_ONE, backups, Backup.KEEP)), String.join("\n", one));
        Files.writeString(backups.resolve("lib-2026-12-11.zip"), "another");
        List<String> two = PersonEncryption.look(Layer.asItLies(lib), Conversion.Way.ENCRYPT).said();
        assertTrue(two.contains(Pages.t(EncryptionWords.BACKUPS, 2, backups, Backup.KEEP)), String.join("\n", two));
    }

    /** The settings page is named at the address the library's service wrote down at its start; with none written, by its path alone, no port. */
    @Test
    void theSettingsPageIsNamedWhereTheServiceAnswersOrByItsPathAlone() throws Exception {
        assertEquals("/settings", EncryptionCommand.settingsPage(store()), "no address written down: no port named");
        ChatShown.recordAddress(store(), "http://0.0.0.0:4711");
        assertEquals("http://127.0.0.1:4711/settings", EncryptionCommand.settingsPage(store()));
        if (!Keys.switchEncryptsNew())   // the first step of a plain library; under the switch every library is encrypted from its making
            assertTrue(command("on", null).out().contains(EncryptionWords.terminal(EncryptionWords.NOT_A_TERMINAL, "http://127.0.0.1:4711/settings")), "the command says it there");
    }

    @Test
    void anOpenerFindsALibraryTheConversionHoldsRefusedInASentence() throws Exception {
        try (UseLock.Exclusive held = UseLock.exclusive(lib, 1000)) {
            assertNotNull(held, "nothing else of this process holds it");
            LibraryStore refused = new LibraryStore(Layer.asItLies(lib));
            IOException e = assertThrows(IOException.class, () -> Files.readString(refused.rawDir().resolve("lamp.md")));
            assertTrue(e.getMessage().contains(Pages.t(EncryptionWords.IN_USE_BY_CONVERSION, lib)), e.getMessage());
        }
        assertEquals("the harbour lamp, written down", Files.readString(store().rawDir().resolve("lamp.md")), "let go: open again");
    }

    /** A refusal at the service's start (a library stopped between its mark and its record, its key file gone) never stops the start, and is said where every surface reads it (A-M1). */
    @Test
    void aRefusalAtTheServicesStartIsSaidAndTheServiceStartsAllTheSame() throws Exception {
        PersonEncryption.keys(lib);
        Path at = Layer.asItLies(lib).toAbsolutePath().normalize();
        PersonEncryption.owe(Conversion.Way.ENCRYPT, at);
        AtomicInteger records = new AtomicInteger();
        SwitchHooks.converting = st -> { if (st.equals("record") && records.incrementAndGet() == 2) throw new ConversionTestKill(); };
        try { assertThrows(ConversionTestKill.class, () -> PersonEncryption.convert(at, Conversion.Way.ENCRYPT, null)); } finally { SwitchHooks.converting = null; }
        assertEquals(Conversion.Way.ENCRYPT, Conversion.marked(lib));
        assertFalse(RootRecord.in(lib), "the mark and no record");
        String id = Conversion.markOf(lib).id();
        assertEquals(PersonEncryption.libraryId(at), id, "the library's id read from its mark, without opening the library");
        Files.move(KeyFile.of(keys(), id), tmp.resolve("put-away.key"));   // its key file not here now
        LibraryStore after = ConvertingDoor.atServeStart(store(), "127.0.0.1", 0);
        assertNotNull(after, "the service starts");
        assertNotNull(PersonEncryption.progress().stopped(), "and why the conversion did not go on is written where every surface reads it");
        assertTrue(PersonEncryption.progress().stopped().contains(id), PersonEncryption.progress().stopped());
        Files.move(tmp.resolve("put-away.key"), KeyFile.of(keys(), id));
        ConvertingDoor.atServeStart(store(), "127.0.0.1", 0);
        assertTrue(RootRecord.in(lib), "with its key back, the next start finishes it");
        assertNull(Conversion.marked(lib));
    }

    /** A settings folder where the lock's file cannot be held: a library opens and reads as before, and no conversion begins there; it says why (A-L7). */
    @Test
    void aLockFileThatCannotBeHeldKeepsTheConversionFromBeginningAndSaysWhy() throws Exception {
        PersonEncryption.keys(lib);
        Path at = Layer.asItLies(lib).toAbsolutePath().normalize();
        UseLock.forget();
        Files.deleteIfExists(home.resolve(UseLock.FILE));
        Files.createDirectory(home.resolve(UseLock.FILE));   // a folder where the lock's file goes: it cannot be opened, on every system
        try {
            assertEquals("the harbour lamp, written down", Files.readString(store().rawDir().resolve("lamp.md")), "the library opens and reads as before");
            PersonEncryption.Refused r = assertThrows(PersonEncryption.Refused.class, () -> PersonEncryption.convert(at, Conversion.Way.ENCRYPT, null));
            assertTrue(r.getMessage().startsWith("The program cannot hold its lock file " + home.resolve(UseLock.FILE)), r.getMessage());
            assertFalse(RootRecord.in(lib));
            assertNull(Conversion.marked(lib));
        } finally { Files.delete(home.resolve(UseLock.FILE)); }
    }

    /**
     * An error of the disk in the middle of a conversion (here a folder of the library whose files cannot be removed, made so by its mode):
     * never the bare error, on any surface. The person's screen says where and what the disk said; the settings folder keeps only the kind
     * of error; nothing is lost, and once it is put right the conversion goes on from there.
     */
    @Test
    void anErrorOfTheDiskIsSaidInASentenceAndTheConversionGoesOnAfter() throws Exception {
        Path raw = Layer.asItLies(store().rawDir()).toAbsolutePath().normalize();
        Assumptions.assumeTrue(raw.getFileSystem().supportedFileAttributeViews().contains("posix"), "a folder made so by its mode (Linux and macOS)");
        PersonEncryption.keys(lib);
        Path at = Layer.asItLies(lib).toAbsolutePath().normalize();
        PersonEncryption.owe(Conversion.Way.ENCRYPT, at);
        AtomicReference<Path> twin = new AtomicReference<>();
        AtomicReference<Set<PosixFilePermission>> was = new AtomicReference<>();
        Set<PosixFilePermission> rawWas = Files.getPosixFilePermissions(raw);
        SwitchHooks.events = (w, p, q) -> { if (w.equals("copy") && Layer.asItLies(p).toAbsolutePath().normalize().equals(raw)) twin.set(q); };   // the folder's twin made
        SwitchHooks.converting = st -> {   // as a copy is written, the disk refuses the twin (made so here by its mode, behind the job's back)
            if (st.equals("write") && twin.get() != null) {
                try { if (was.get() == null) was.set(Files.getPosixFilePermissions(twin.get())); Files.setPosixFilePermissions(twin.get(), PosixFilePermissions.fromString("r-x------")); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }
        };
        try {
            PersonEncryption.Refused r = assertThrows(PersonEncryption.Refused.class, () -> PersonEncryption.convert(at, Conversion.Way.ENCRYPT, null));
            Assumptions.assumeFalse(Files.isWritable(twin.get()), "run by a user every folder is writable to (root)");
            String said = ": the disk said \"access denied\". Nothing is lost: it goes on from there the next time it is started.";
            assertTrue(r.getMessage().startsWith("The conversion stopped at " + raw) && r.getMessage().endsWith(said), "the person's screen: where, and what the disk said: " + r.getMessage());
            assertEquals(Pages.t(EncryptionWords.ERROR_OUTSIDE, "AccessDeniedException"), PersonEncryption.progress().stopped(), "outside: the kind of error alone");
            Said command = command("on", "yes\n");   // the person's own command, given again while the disk still refuses
            assertEquals(1, command.code(), command.out());
            assertTrue(command.out().contains("The conversion stopped at " + raw) && command.out().contains(said) && !command.out().contains("Exception:"), "the command says the sentence, never the bare error: " + command.out());
            assertEquals("the harbour lamp, written down", Files.readString(raw.resolve("lamp.md")), "nothing is lost");
        } finally {
            SwitchHooks.converting = null; SwitchHooks.events = null;
            if (was.get() != null) Files.setPosixFilePermissions(twin.get(), was.get());
            Files.setPosixFilePermissions(raw, rawWas);
        }
        PersonEncryption.convert(at, Conversion.Way.ENCRYPT, null);
        assertTrue(RootRecord.in(lib) && Conversion.marked(lib) == null, "it went on once put right");
    }

    /**
     * Step two stopped in the middle (a kill lands there) and given again at the command line: the command reaches the conversion and
     * finishes it. Before, what every writing command does first (finishing the removals that were cut) read the marked library and was
     * refused, so the command given again said "the conversion must finish" and never finished it.
     */
    @Test
    void stepTwoStoppedInTheMiddleIsFinishedByTheCommandGivenAgain() throws Exception {
        assertEquals(0, command("on", null).code());
        AtomicInteger removed = new AtomicInteger();
        SwitchHooks.converting = st -> { if (st.equals("remove") && removed.incrementAndGet() == 2) throw new ConversionTestKill(); };
        try { assertEquals(1, command("on", "yes\n").code()); } finally { SwitchHooks.converting = null; }
        assertEquals(Conversion.Way.ENCRYPT, Conversion.marked(lib), "stopped in the middle");
        assertDoesNotThrow(() -> LibrarianCli.finishCuts(store(), "settings"), "what a writing command does first leaves a library being converted alone");
        Said again = command("on", "yes\n");
        assertEquals(0, again.code(), again.out());
        assertTrue(RootRecord.in(lib) && Conversion.marked(lib) == null, "finished");
        assertEquals("the harbour lamp, written down", Files.readString(store().rawDir().resolve("lamp.md")));
    }

    /**
     * The caption tracks kept in the settings folder are a part of the person's own content: counted in the first step's look, encrypted
     * where they lie with the library and opened again with it, each way stopped in the middle of the captions' part (a kill lands there)
     * and finished by the command given again; the tracks read the same after each, and lie sealed on the disk while encrypted.
     */
    @Test
    void theCaptionsKeptAreEncryptedAndOpenedWithTheLibraryEachWayStoppedInTheMiddle() throws Exception {
        String en = "{\"events\":[{\"tStartMs\":12000,\"segs\":[{\"utf8\":\"the harbour lantern is lit at dusk\"}]}]}", de = "{\"events\":[{\"tStartMs\":12000,\"segs\":[{\"utf8\":\"die Laterne am Hafen\"}]}]}";
        assertEquals(0, command("on", null).code());
        long without = PersonEncryption.look(lib, Conversion.Way.ENCRYPT).look().allFiles();
        Path captions = home.resolve("video").resolve("captions");
        Files.createDirectories(captions);
        Files.writeString(captions.resolve("lanternwalk.en.json3"), en, StandardCharsets.UTF_8);
        Files.writeString(captions.resolve("lanternwalk.de.json3"), de, StandardCharsets.UTF_8);
        assertEquals(without + 2, PersonEncryption.look(lib, Conversion.Way.ENCRYPT).look().allFiles(), "the first step's look counts the captions");
        Path at = Layer.asItLies(captions).toAbsolutePath().normalize();
        AtomicBoolean inCaptions = new AtomicBoolean(), killed = new AtomicBoolean();
        SwitchHooks.events = (w, p, q) -> { if (w.equals("copy") && Layer.under(p, at)) inCaptions.set(true); };
        SwitchHooks.converting = st -> { if (st.equals("remove") && inCaptions.get() && !killed.getAndSet(true)) throw new ConversionTestKill(); };   // the captions' files written, none removed yet
        try {
            assertEquals(1, command("on", "yes\n").code());
            assertTrue(killed.get(), "stopped in the captions' part");
            assertEquals(Conversion.Way.ENCRYPT, Conversion.marked(captions), "stopped in the middle of the captions");
            Said again = command("on", "yes\n");
            assertEquals(0, again.code(), again.out());
        } finally { SwitchHooks.converting = null; SwitchHooks.events = null; }
        assertTrue(RootRecord.in(captions) && Conversion.marked(captions) == null, "the captions' part is encrypted, with the library");
        assertEquals(en, Files.readString(Video.keptCaption("lanternwalk", "en")), "read through its key");
        assertEquals(de, Files.readString(Video.keptCaption("lanternwalk", "de")));
        assertEquals(List.of(), EncryptedServiceTest.holding(at, List.of("lantern", "Laterne")), "no word of it on the disk");
        List<String> names = new ArrayList<>();
        LibraryKeysTest.rawNames(OnDisk.file(at), names);
        assertTrue(names.stream().noneMatch(n -> n.contains("lanternwalk")), "no clear name on the disk: " + names);
        // off, stopped in the middle of the captions' part the same way, and finished
        inCaptions.set(false); killed.set(false);
        SwitchHooks.events = (w, p, q) -> { if (w.equals("copy") && Layer.under(p, at)) inCaptions.set(true); };
        SwitchHooks.converting = st -> { if (st.equals("remove") && inCaptions.get() && !killed.getAndSet(true)) throw new ConversionTestKill(); };
        try {
            assertEquals(1, command("off", "yes\n").code());
            assertTrue(killed.get(), "stopped in the captions' part");
            assertEquals(Conversion.Way.OPEN, Conversion.marked(captions));
            Said again = command("off", "yes\n");
            assertEquals(0, again.code(), again.out());
        } finally { SwitchHooks.converting = null; SwitchHooks.events = null; }
        assertFalse(RootRecord.in(captions) || Conversion.marked(captions) != null, "opened again with the library");
        assertEquals(en, Files.readString(captions.resolve("lanternwalk.en.json3")), "plain again, where it lay");
        assertEquals(de, Files.readString(captions.resolve("lanternwalk.de.json3")));
    }

    /**
     * The small pictures and storyboards of the videos looked at, kept in the settings folder, are parts of the person's own content:
     * counted in the first step's look, encrypted where they lie with the library and opened again with it, the way there stopped in the
     * middle of the small pictures' part and the way back in the middle of the storyboards' (a kill lands there), each finished by the
     * command given again; the files read the same after each, and lie sealed on the disk while encrypted.
     */
    @Test
    void theSmallPicturesAndStoryboardsKeptAreEncryptedAndOpenedWithTheLibraryEachWayStoppedInTheMiddle() throws Exception {
        byte[] small = VideoRecallTest.sheet(VideoRecallTest.RED, VideoRecallTest.RED, VideoRecallTest.BLUE, VideoRecallTest.BLUE), other = VideoRecallTest.sheet(VideoRecallTest.GREEN, VideoRecallTest.GREEN, VideoRecallTest.RED, VideoRecallTest.RED);
        byte[] sheet = VideoRecallTest.webp(VideoRecallTest.sheet(VideoRecallTest.BLUE, VideoRecallTest.GREEN, VideoRecallTest.YELLOW, VideoRecallTest.WHITE));
        String grid = "{\"rows\":2,\"columns\":2,\"fps\":0.2,\"duration\":20.0,\"sheets\":1}\n";
        assertEquals(0, command("on", null).code());
        long without = PersonEncryption.look(lib, Conversion.Way.ENCRYPT).look().allFiles();
        Path thumbs = home.resolve("video").resolve("thumbs"), storyboards = home.resolve("video").resolve("storyboards"), board = storyboards.resolve("lanternwalk");
        Files.createDirectories(thumbs);
        Files.write(thumbs.resolve("lanternwalk.jpg"), small);
        Files.write(thumbs.resolve("harbourlamp.jpg"), other);
        Files.createDirectories(board);
        Files.write(board.resolve("sheet-000.webp"), sheet);
        Files.writeString(board.resolve("sheets.json"), grid, StandardCharsets.UTF_8);
        Files.createDirectories(storyboards.resolve("harbourlamp"));
        Files.writeString(storyboards.resolve("harbourlamp").resolve("none.txt"), "YouTube has no storyboard for this video.\n", StandardCharsets.UTF_8);
        assertEquals(without + 5, PersonEncryption.look(lib, Conversion.Way.ENCRYPT).look().allFiles(), "the first step's look counts the small pictures and the storyboards");
        Path thumbsAt = Layer.asItLies(thumbs).toAbsolutePath().normalize(), boardsAt = Layer.asItLies(storyboards).toAbsolutePath().normalize();
        AtomicBoolean inPart = new AtomicBoolean(), killed = new AtomicBoolean();
        SwitchHooks.events = (w, p, q) -> { if (w.equals("copy") && Layer.under(p, thumbsAt)) inPart.set(true); };
        SwitchHooks.converting = st -> { if (st.equals("remove") && inPart.get() && !killed.getAndSet(true)) throw new ConversionTestKill(); };   // the small pictures written, none removed yet
        try {
            assertEquals(1, command("on", "yes\n").code());
            assertTrue(killed.get(), "stopped in the small pictures' part");
            assertEquals(Conversion.Way.ENCRYPT, Conversion.marked(thumbs), "stopped in the middle of the small pictures");
            Said again = command("on", "yes\n");
            assertEquals(0, again.code(), again.out());
        } finally { SwitchHooks.converting = null; SwitchHooks.events = null; }
        for (Path part : List.of(thumbs, storyboards)) assertTrue(RootRecord.in(part) && Conversion.marked(part) == null, part + " is encrypted, with the library");
        assertTrue(Arrays.equals(small, Sift.thumbnail("lanternwalk")) && Arrays.equals(other, Sift.thumbnail("harbourlamp")), "read through its key");
        Storyboards.Sheets kept = Storyboards.kept("lanternwalk", VideoRecall.work());
        assertTrue(kept != null && Arrays.equals(sheet, Files.readAllBytes(kept.files().get(0))));
        Path video = Layer.asItLies(home.resolve("video"));
        assertEquals(List.of(), EncryptedServiceTest.holding(video, List.of("lanternwalk", "harbourlamp", "WEBP", "\u0089PNG", "storyboard")), "nothing of them in the clear on the disk");
        List<String> names = new ArrayList<>();
        LibraryKeysTest.rawNames(OnDisk.file(video), names);
        assertTrue(names.stream().noneMatch(n -> n.contains("lanternwalk") || n.contains("harbourlamp") || n.startsWith("sheet") || n.startsWith("none")), "no clear name on the disk: " + names);
        // off, stopped in the middle of the storyboards' part the same way, and finished
        inPart.set(false); killed.set(false);
        SwitchHooks.events = (w, p, q) -> { if (w.equals("copy") && Layer.under(p, boardsAt)) inPart.set(true); };
        SwitchHooks.converting = st -> { if (st.equals("remove") && inPart.get() && !killed.getAndSet(true)) throw new ConversionTestKill(); };
        try {
            assertEquals(1, command("off", "yes\n").code());
            assertTrue(killed.get(), "stopped in the storyboards' part");
            assertEquals(Conversion.Way.OPEN, Conversion.marked(storyboards));
            Said again = command("off", "yes\n");
            assertEquals(0, again.code(), again.out());
        } finally { SwitchHooks.converting = null; SwitchHooks.events = null; }
        for (Path part : List.of(thumbs, storyboards)) assertFalse(RootRecord.in(part) || Conversion.marked(part) != null, part + " opened again with the library");
        assertTrue(Arrays.equals(small, Files.readAllBytes(thumbs.resolve("lanternwalk.jpg"))) && Arrays.equals(other, Files.readAllBytes(thumbs.resolve("harbourlamp.jpg"))), "plain again, where they lay");
        assertTrue(Arrays.equals(sheet, Files.readAllBytes(board.resolve("sheet-000.webp"))));
        assertEquals(grid, Files.readString(board.resolve("sheets.json")));
        assertEquals("YouTube has no storyboard for this video.\n", Files.readString(storyboards.resolve("harbourlamp").resolve("none.txt")));
    }

    /** A key file the disk will not let the program read, at the command's "off": said in a sentence, never the file's path alone (Java names a refused file so). */
    @Test
    void aKeyFileTheDiskRefusesIsSaidInASentence() throws Exception {
        assertEquals(0, command("on", null).code());
        assertEquals(0, command("on", "yes\n").code());
        Path key = KeyFile.of(keys(), id());
        Assumptions.assumeTrue(key.getFileSystem().supportedFileAttributeViews().contains("posix"), "a key file made unreadable by its mode (Linux and macOS)");
        Layer.forgetRoot(Layer.asItLies(lib).toAbsolutePath().normalize());
        Keys.letGoOf(id());   // as a new process finds it: no key held
        Keys.noHome();
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("---------"));
        try {
            Assumptions.assumeFalse(Files.isReadable(key), "run by a user every file is readable to (root)");
            Said off = command("off", "yes\n");
            assertEquals(1, off.code());
            assertTrue(off.out().contains(": the disk said \"access denied\".") && !off.out().strip().equals(key.toString()), "a sentence, not the bare path: " + off.out());
        } finally { Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------")); }
    }

    /** Nothing outside the library keeps a clear name of an encrypted library: why a conversion stopped is written with paths on the disk; the person's screen may say the clear name (A-L4). */
    /**
     * A link to a long name (over 143 bytes) that is not there, at the terminal: turning encryption on says which link and what to do, and
     * encrypts nothing. Once the library is encrypted, a link whose long target was removed meanwhile is said before the yes that turns it
     * off, and the opening writes it back as a link that points at nothing, that name as the disk kept it.
     */
    @Test
    void aLinkToALongNameThatIsNotThereIsSaidAtTheTerminalBothWays() throws Exception {
        String diary = "灯台守の日記".repeat(9) + ".md";
        Files.createSymbolicLink(store().rawDir().resolve("diary"), Path.of(diary));
        Said refused = command("on", "yes\n");
        assertEquals(1, refused.code(), refused.out());
        assertTrue(refused.out().contains(Pages.t(EncryptionWords.LINK_LONG_MISSING, 1, "raw/diary", diary)), refused.out());
        assertFalse(RootRecord.in(lib), "nothing encrypted");
        Files.delete(store().rawDir().resolve("diary"));
        assertEquals(0, command("on", "yes\n").code());
        assertTrue(RootRecord.in(lib));
        Files.createSymbolicLink(store().rawDir().resolve("lost link"), Path.of(diary));   // through the layer: its long name has no entry, so no record
        Path at = Layer.asItLies(lib).toAbsolutePath().normalize();
        Layer.forgetRoot(at);
        String written;
        try (var w = Files.walk(at)) { written = Files.readSymbolicLink(w.filter(Files::isSymbolicLink).findFirst().orElseThrow()).toString(); }
        Said off = command("off", null);
        assertTrue(off.out().contains(Pages.t(EncryptionWords.LINK_TARGET_LOST, 1, "raw/lost link", written)), "said before the yes: " + off.out());
        assertTrue(RootRecord.in(lib), "and nothing opened without it");
        Said yes = command("off", "yes\n");
        assertEquals(0, yes.code(), yes.out());
        assertEquals(written, Files.readSymbolicLink(lib.resolve("raw").resolve("lost link")).toString(), "a link that points at nothing, under its own name");
        assertEquals("the harbour lamp, written down", Files.readString(lib.resolve("raw").resolve("lamp.md")));
    }

    @Test
    void whyAConversionStoppedIsWrittenOutsideByPathsOnTheDiskOnly() throws Exception {
        PersonEncryption.keys(lib);
        Path at = Layer.asItLies(lib).toAbsolutePath().normalize();
        PersonEncryption.owe(Conversion.Way.ENCRYPT, at);
        Path lamp = Layer.asItLies(at.resolve("raw").resolve("lamp.md")).toAbsolutePath().normalize();
        AtomicReference<Path> sealedLamp = new AtomicReference<>();
        SwitchHooks.events = (w, p, q) -> { if (w.equals("copy") && lamp.equals(p.toAbsolutePath().normalize())) sealedLamp.set(q); };   // where the conversion put it, on the disk
        try { PersonEncryption.convert(at, Conversion.Way.ENCRYPT, null); } finally { SwitchHooks.events = null; }
        Path disk = sealedLamp.get().toAbsolutePath().normalize();
        byte[] b = Files.readAllBytes(disk);
        b[50] ^= 1;   // in its header's tag
        Files.write(disk, b);
        Layer.forgetRoot(at);
        PersonEncryption.owe(Conversion.Way.OPEN, at);
        PersonEncryption.Refused r = assertThrows(PersonEncryption.Refused.class, () -> PersonEncryption.convert(at, Conversion.Way.OPEN, null));
        assertTrue(r.getMessage().contains("raw/lamp.md"), "the person's own screen, at the moment, says which file: " + r.getMessage());
        String outside = PersonEncryption.progress().stopped();
        assertFalse(outside.contains("lamp") || outside.contains("raw/"), "the settings folder keeps no clear name: " + outside);
        assertTrue(outside.contains(at.relativize(disk).toString().replace('\\', '/')), "it names the file by its path on the disk (with / on every system): " + outside);
    }

    /**
     * A long-lived process of the program (the stdio MCP server, a terminal chat) holding the library: when a conversion is wanted it lets
     * go of the library and answers at the door, the conversion runs, and once nothing is wanted it reads the library afresh (B-H1).
     */
    @Test
    void aLongLivedProcessStepsAsideForTheConversionAndComesBackAfter() throws Exception {
        PersonEncryption.keys(lib);
        Path at = Layer.asItLies(lib).toAbsolutePath().normalize();
        StepAside.longLived(at, null);
        assertEquals("the harbour lamp, written down", Files.readString(store().rawDir().resolve("lamp.md")));
        assertTrue(UseLock.holding(), "it holds the library");
        assertNull(StepAside.door(), "and serves it");
        long back = StepAside.cameBack();
        PersonEncryption.owe(Conversion.Way.ENCRYPT, at);
        String door = StepAside.door();
        assertEquals(Pages.t(EncryptionWords.DOOR, 0, 0), door, "a request is answered at the door: converting, how far");
        assertFalse(UseLock.holding(), "it let go of the library");
        PersonEncryption.convert(at, Conversion.Way.ENCRYPT, null);   // the conversion, which its holding would have kept out
        assertTrue(RootRecord.in(lib));
        assertNull(StepAside.door(), "nothing wanted now");
        assertEquals(back + 1, StepAside.cameBack(), "it came back");
        assertEquals("the harbour lamp, written down", Files.readString(store().rawDir().resolve("lamp.md")), "and reads the library afresh, in its new form");
    }


    /** The restart for a conversion goes by the service's own restart (stop and start, on every system), and only where a service is installed (B-M3). */
    @Test
    void theRestartForAConversionIsTheServicesOwnAndOnlyWhereOneIsInstalled() throws Exception {
        Service.Exec was = Service.EXEC;
        List<String> ran = new ArrayList<>();
        Service.EXEC = (cmd, o) -> { ran.add(String.join(" ", cmd)); return 0; };
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            assertFalse(Service.installedForRestart());
            assertEquals(1, Service.restartForConversion(new PrintStream(b, true, StandardCharsets.UTF_8), false), "nothing installed: nothing to restart");
            assertTrue(ran.isEmpty(), ran.toString());
            Service.Plan plan = Service.plan(Service.os(), "researchzosho", LibrarianDaemon.DEFAULT_PORT, 3, Path.of(System.getProperty("user.home")));
            Files.createDirectories(plan.definition().getParent());
            Files.writeString(plan.definition(), "the installed service's definition");
            assertTrue(Service.installedForRestart());
            assertEquals(0, Service.restartForConversion(new PrintStream(b, true, StandardCharsets.UTF_8), false));
            assertEquals(Service.os() == Service.Os.linux ? List.of("systemctl --user restart " + Service.NAME) : ran, ran, "the service's own restart: " + ran);
        } finally { Service.EXEC = was; }
    }


    /**
     * In the chat, the library's own question of encryption (B-M1): offered by the library after the person's yes to the model's call, and
     * answered by a yes typed to it alone; a yes that would answer it together with another act, or a message that is only a go-ahead, does
     * not answer it (it is asked again).
     */
    @Test
    void theChatsOwnQuestionIsAnsweredOnlyAloneAndOnlyByAYesTypedToIt() throws Exception {
        String own = Librarian.ACT + Base64.getUrlEncoder().withoutPadding().encodeToString(M.writeValueAsBytes(M.createObjectNode().put("name", EncryptionChat.CONFIRM).put("own", true)));
        String other = Librarian.ACT + Base64.getUrlEncoder().withoutPadding().encodeToString(M.writeValueAsBytes(M.createObjectNode().put("name", "library_settings")));
        assertTrue(Librarian.answeredAlone(own, 1, true), "alone, a typed yes");
        assertFalse(Librarian.answeredAlone(own, 2, true), "never together with another act");
        assertFalse(Librarian.answeredAlone(own, 1, false), "never by a go-ahead");
        assertTrue(Librarian.answeredAlone(other, 2, false), "every other act as before");
        try {
            EncryptionChat.BROWSER.set(true);   // the person, in their own browser
            Librarian lib = new Librarian(store(), LibrarianChatTest.scripted(List.of(
                    LibrarianChatTest.tool("library_settings", "{\"op\":\"set\",\"name\":\"encryption\",\"value\":\"on\"}"), LibrarianChatTest.say("Held for your yes.")), new ArrayList<>()), Patrons.Patron.OWNER_WEB, Librarian.Session.open(store()));
            lib.say("encrypt my library");
            String first = lib.say("yes");   // the model's call, held for the yes: the first step's words, and the library's own question
            assertTrue(first.contains(Pages.t(EncryptionWords.KEYS_HEAD)), first);
            assertNull(PersonEncryption.owed());
            String yes = new Librarian(store(), LibrarianChatTest.scripted(List.of(), new ArrayList<>()), Patrons.Patron.OWNER_WEB, lib.session()).say("yes");
            assertEquals(Conversion.Way.ENCRYPT, PersonEncryption.owed().way(), "the yes typed to it alone: " + yes);
        } finally { EncryptionChat.BROWSER.remove(); }
    }
}
