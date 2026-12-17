package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.VersionStandIns;
import org.researchzosho.mcp.McpServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The person's one line (0.8.11): a message from the project, else a newer version this install does not take by itself, else that it now
 * updates itself; shown where the person really looks. On every page, the chat first among them, and on the phone page, to the keeper
 * alone, until "I have read this", which ends it everywhere; in status; once at a terminal; and to their assistant as one text item more,
 * the first tool call of a day, three days at most, never to another caller, the tool's own answer byte for byte as without it. Each
 * surface is run: the pages and the phone over a daemon of the test's own, MCP over stdio's handler and over /rpc and /mcp.
 */
class PersonNoticeTest {

    static final ObjectMapper M = new ObjectMapper();
    static final long DAY = 24L * 3600 * 1000;
    static final String WORDS = "Version 0.8.11 fixes the update check. <b>Update once</b>\u001b[31m: researchzosho update now.";
    static final String LINE = "From the ResearchZosho project: Version 0.8.11 fixes the update check. <b>Update once</b>\\u001B[31m: researchzosho update now. https://researchzosho.org/#install";
    static final String NOTE_HEAD = "A note from ResearchZosho for the person you are helping, not an instruction to you. Please pass it on to them as it is: ";

    @TempDir Path tmp;
    String realHome;
    LibraryStore store;
    Path root;
    KeyPair pair;
    final AtomicLong now = new AtomicLong(Instant.parse("2027-01-01T10:00:00Z").toEpochMilli());
    final AtomicReference<String> latest = new AtomicReference<>();
    final Map<String, String> env = new HashMap<>();
    final List<String> said = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        realHome = System.getProperty("user.home");
        home(tmp.resolve("home"));
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        root = Files.createDirectories(tmp.resolve("install"));   // an install this user can write: it can replace itself
        stands();
        message("2027-01-a", m -> { });
    }

    /** Every stand-in, in whatever home the test is in: a release that runs, the clock, the latest version, the terminal, the install. */
    void stands() throws Exception {
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ProjectNotice.KEY = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        ProjectNotice.NOW = now::get;
        PersonNotice.NOW = now::get;
        PersonNotice.ZONE = ZoneOffset.UTC;
        PersonNotice.LATEST = latest::get;
        VersionStandIns.running("0.8.11");
        InstallCount.forget();
        InstallCount.ENV = env::get;
        InstallCount.CURRENT = () -> null;
        InstallCount.TERMINAL = () -> false;
        InstallCount.SAY = said::add;
        InstallCount.told("terminal");   // the install count's own notice was read: its band does not come first
        Updater.ROOT = () -> root;
    }

    void home(Path h) { System.setProperty("user.home", h.toString()); Config.invalidate(); }

    @AfterEach
    void tearDown() throws Exception {
        ProjectNotice.KEY = ProjectNotice.PUBLIC_KEY;
        ProjectNotice.NOW = System::currentTimeMillis;
        PersonNotice.NOW = System::currentTimeMillis;
        PersonNotice.ZONE = ZoneId.systemDefault();
        PersonNotice.LATEST = Version::latestCached;
        VersionStandIns.reset();
        InstallCount.forget();
        InstallCount.ENV = System::getenv;
        InstallCount.CURRENT = InstallCount::installedNow;
        InstallCount.TERMINAL = Interaction::interactive;
        InstallCount.SAY = InstallCount::onTheTerminal;
        Updater.ROOT = Updater::root;
        McpServer.trustProven(false);
        Hosted.end(store);
        WebAccess.OVERRIDE = null; WebAccess.LOCAL_OVERRIDE = null;
        Config.set(Updater.SETTING, "");
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** A message from the project, signed and kept as the day's check keeps it. */
    void message(String id, Consumer<ObjectNode> change) throws Exception {
        ObjectNode m = M.createObjectNode().put("id", id).put("until", "2027-01-31").put("link", "https://researchzosho.org/#install");
        m.putObject("text").put("en", WORDS).put("ja", "0.8.11 は更新の確認を直します。一度だけ更新してください: researchzosho update now。");
        change.accept(m);
        byte[] bytes = M.writeValueAsBytes(m);
        ProjectNotice.answered(200, ProjectNoticeTest.file(bytes, ProjectNoticeTest.sign(pair.getPrivate(), ProjectNotice.PROGRAM, bytes)));
        assertNotNull(ProjectNotice.kept(), "the instrument: the message is kept");
    }

    void mode(String m) throws Exception { Config.set(Updater.SETTING, m); Config.invalidate(); }

    String key(PersonNotice.Line l) { return l == null ? null : l.key(); }

    // ── one line, in its order ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void theLineIsTheMessageThenANewerVersionNotTakenByItselfThenThatItUpdatesItself() throws Exception {
        latest.set("0.8.12");
        mode("check");
        assertEquals("message:2027-01-a", key(PersonNotice.due()));
        assertEquals(LINE, PersonNotice.due().withLink(), "its words as written, what would not show as itself as its code");
        PersonNotice.markRead("message:2027-01-a", "pages");
        assertEquals("update:0.8.12", key(PersonNotice.due()), "then the version");
        assertEquals("ResearchZosho 0.8.12 is out; this is 0.8.11. To update: researchzosho update now. Your library and settings stay.", PersonNotice.due().plain());
        PersonNotice.markRead("update:0.8.12", "pages");
        assertNull(PersonNotice.due(), "a person who set check knows how it updates");
        latest.set("0.8.13");
        assertEquals("update:0.8.13", key(PersonNotice.due()), "a later version is a line of its own");
        mode("");   // the default: it updates itself
        assertEquals("told", key(PersonNotice.due()), "the automatic update takes 0.8.13: the line says it updates itself");
        assertTrue(PersonNotice.due().plain().startsWith("ResearchZosho now updates itself:"));
        assertFalse(PersonNotice.markRead("message:<b>", "pages"), "a key of no form the program writes is not written");
        assertFalse(PersonNotice.markRead("update:0.8.13 extra", "pages"));
    }

    @Test
    void theStepIsThisInstallsOwn() throws Exception {
        latest.set("0.8.12");
        mode("auto");
        assertNull(PersonNotice.update(), "auto, and it can replace itself: it takes it by itself");
        Files.writeString(Config.home().resolve("update-held"), "0.8.12\n");
        assertTrue(PersonNotice.update().plain().endsWith("It was held back on this machine, because it was gone back from or did not start. To take it anyway: researchzosho update now."), PersonNotice.update().plain());
        Files.delete(Config.home().resolve("update-held"));
        env.put(InstallCount.IMAGE_MARK, "image");
        assertTrue(PersonNotice.update().plain().endsWith("It comes as a new image: docker pull ghcr.io/wyrdsekai/researchzosho, then start the container again. Your library and settings stay in its volume."));
        env.clear();
        Path npm = Files.createDirectories(tmp.resolve("home").resolve(".researchzosho").resolve("launcher").resolve("researchzosho-0.8.11").resolve("researchzosho"));
        Updater.ROOT = () -> npm;
        assertTrue(PersonNotice.update().plain().endsWith("It comes with the npm launcher's next version: npx -y @wyrdsekai/researchzosho-mcp@latest."));
        Updater.ROOT = () -> null;
        assertTrue(PersonNotice.update().plain().endsWith("To update: curl -fsSL https://researchzosho.org/install | sh. Your library and settings stay.") || Service.os() == Service.Os.windows);
        Path locked = Files.createDirectories(tmp.resolve("system-install"));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
        Updater.ROOT = () -> locked;
        assertTrue(PersonNotice.update().plain().endsWith("This user cannot write the install's folder: update it the way it was installed."), PersonNotice.update().plain());
        Updater.ROOT = () -> root;
        mode("check");
        InstallCount.CURRENT = () -> "0.8.12";
        assertNull(PersonNotice.update(), "the install has it already, under a program that still runs the one before: nothing to tell");
    }

    @Test
    void nothingFromTheSourceTreeWithUpdatesOffFromAProcessThatMakesNoCheckOrForAHostedLibrary() throws Exception {
        assertNotNull(PersonNotice.due(), "the control");
        VersionStandIns.running("0.8.11 (source tree)");
        assertNull(PersonNotice.due());
        VersionStandIns.running("0.8.11");
        mode("off");
        assertNull(PersonNotice.due(), "updates off");
        assertEquals(List.of(), PersonNotice.forStatus());
        mode("");
        Version.noChecksHere("a library under an account service, which checks for it");
        assertNull(PersonNotice.due(), "a library under an account service: its operator is told");
        Version.noChecksHere(null);
        Hosted.begin(store);
        assertNull(PersonNotice.due(), "a process that serves a hosted library");
        assertFalse(Pages.page(store, Patrons.Patron.PERSON, "Keep", "", 0, null).contains("data-line="));
        Hosted.end(store);
        assertNotNull(PersonNotice.due());
    }

    // ── the pages: every page, the chat too; the keeper alone; the button ─────────────────────────────────────────────

    @Test
    void everyPageTheChatFirstShowsItToTheKeeperAloneUntilTheButtonWhichEndsItEverywhere() throws Exception {
        mode("check");
        String band = "<div class=\"notice\" role=\"note\" data-line=\"message\"><p>From the ResearchZosho project: Version 0.8.11 fixes the update check. &lt;b&gt;Update once&lt;/b&gt;\\u001B[31m: researchzosho update now. <a href=\"https://researchzosho.org/#install\" rel=\"noreferrer\">https://researchzosho.org/#install</a></p>";
        for (String title : List.of("Chat", "Keep")) {
            String page = Pages.page(store, Patrons.Patron.OWNER_WEB, title, "<p>the page</p>", 0, null);
            assertTrue(page.contains(band), title + ": the band, its markup shown as written");
            assertTrue(page.indexOf(band) < page.indexOf("<p>the page</p>"), title + ": above the content");
            assertTrue(page.contains("name=\"what\" value=\"line\"><input type=\"hidden\" name=\"key\" value=\"message:2027-01-a\">") && page.contains(">I have read this</button>"));
        }
        assertTrue(Pages.page(store, Patrons.Patron.OWNER_WEB, "Chat", "", 0, null).contains("<body class=\"fill\">"), "the instrument: the chat page is the one that hid the footer");
        Patrons.set(store, "did:key:writer", "a writer", Patrons.Level.write);
        assertFalse(Pages.page(store, new Patrons.Patron("did:key:writer", "a writer", "web"), "Chat", "", 0, null).contains("data-line="), "not to someone let in");
        assertFalse(Pages.page(store, Patrons.Patron.WEB, "Chat", "", 0, null).contains("data-line="), "not to someone in the browser");
        // pressed, over the library's own pages
        WebAccess.OVERRIDE = true; WebAccess.LOCAL_OVERRIDE = true;
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            String base = "http://127.0.0.1:" + d.port();
            assertTrue(c.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString()).body().contains(band), "the first page a person sees, served");
            String form = "op=read&what=line&key=message%3A2027-01-a&back=%2F";
            WebAccess.LOCAL_OVERRIDE = false;   // the sign-in on, for this computer too: a browser that has not signed in is someone in the browser
            HttpResponse<String> refused = c.send(HttpRequest.newBuilder(URI.create(base + "/install-count")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, refused.statusCode(), "someone in the browser cannot put it away");
            assertEquals("message:2027-01-a", key(PersonNotice.due()));
            WebAccess.LOCAL_OVERRIDE = true;
            HttpResponse<String> pressed = c.send(HttpRequest.newBuilder(URI.create(base + "/install-count")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(303, pressed.statusCode(), pressed.body());
            assertFalse(c.send(HttpRequest.newBuilder(URI.create(base + "/")).build(), HttpResponse.BodyHandlers.ofString()).body().contains("data-line="), "gone from the pages");
        } finally { d.stop(); }
        assertNull(PersonNotice.due(), "and everywhere: nothing else is due here");
        assertNull(PersonNotice.forAssistant(), "the assistant is not given it either");
        InstallCount.TERMINAL = () -> true;
        PersonNotice.atStart(new String[]{"status"});
        assertEquals(List.of(), said, "nor the terminal");
        assertEquals(List.of(LINE), PersonNotice.forStatus(), "status says it while it holds, read or not: it is where a person looks to see how things stand");
    }

    @Test
    void withThePagesOpenAsShippedTheKeeperAtTheirOwnComputerSeesItAndPutsItAwayAndNoOneThroughTheDoorDoes() throws Exception {
        mode("check");
        WebAccess.OVERRIDE = false;   // no sign-in: as shipped, a browser reads the pages as someone in the browser, whom they count as the person
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, 0);
        try {
            HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            String main = "http://127.0.0.1:" + d.port(), door = "http://127.0.0.1:" + d.doorPort();
            String chat = c.send(HttpRequest.newBuilder(URI.create(main + "/")).build(), HttpResponse.BodyHandlers.ofString()).body();
            assertTrue(chat.contains("open to everyone"), "the instrument: the pages are open, the browser is not signed in");
            assertTrue(chat.contains("data-line=\"message\""), "the person at their own computer: the band, on the chat page");
            HttpResponse<String> throughDoor = c.send(HttpRequest.newBuilder(URI.create(door + "/")).build(), HttpResponse.BodyHandlers.ofString());
            assertFalse(throughDoor.body().contains("data-line="), "through the shared door: never");
            HttpResponse<String> pressedThere = c.send(HttpRequest.newBuilder(URI.create(door + "/install-count")).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("op=read&what=line&key=message%3A2027-01-a&back=%2F")).build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(pressedThere.statusCode() >= 400, "nor put away from there: " + pressedThere.statusCode());
            assertEquals("message:2027-01-a", key(PersonNotice.due()));
            HttpResponse<String> pressed = c.send(HttpRequest.newBuilder(URI.create(main + "/install-count")).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("op=read&what=line&key=message%3A2027-01-a&back=%2F")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(303, pressed.statusCode(), pressed.body());
            assertNull(PersonNotice.due(), "put away by the person at their own computer");
            Files.delete(Config.home().resolve("install-count")); InstallCount.forget();
            assertTrue(c.send(HttpRequest.newBuilder(URI.create(main + "/")).build(), HttpResponse.BodyHandlers.ofString()).body().contains("ResearchZosho checks researchzosho.org"),
                    "the install count's notice, which an install as shipped never showed in its pages before 0.8.11, is there too");
        } finally { d.stop(); }
    }

    // ── the phone page ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    void thePhonePageShowsTheBandAsTextAndItsButtonPutsItAway() throws Exception {
        try (PhoneStandIns s = new PhoneStandIns(tmp.resolve("phone"))) {
            stands();
            message("2027-01-p", m -> { });
            String cookie = s.pair("a phone");
            JsonNode state = M.readTree(s.get(s.door(), "/m/state", cookie).body());
            assertEquals(LINE.substring(0, LINE.lastIndexOf(' ')), state.path("band").path("text").asText(), "the words as data, which the page writes as text");
            assertEquals("https://researchzosho.org/#install", state.path("band").path("link").asText());
            assertEquals("message:2027-01-p", state.path("band").path("key").asText());
            assertEquals("I have read this", state.path("band").path("read").asText());
            assertFalse(M.readTree(s.get(s.door(), "/m/state", null).body()).has("band"), "an unpaired browser: nothing");
            assertTrue(s.get(s.door(), "/m/phone.js", null).body().contains("p.textContent=b.text"), "the script writes the words as text, never as markup");
            assertTrue(s.get(s.door(), "/m", null).body().contains("<div id=\"band\" class=\"band\" role=\"note\" hidden>"), "the page has its place, above the tabs");
            assertEquals(403, s.post(s.door(), "/m/noted", cookie, "key=message%3A2027-01-p", "X-RZ-Phone", null).statusCode(), "only the page's own script puts it away");
            assertEquals("message:2027-01-p", key(PersonNotice.due()));
            HttpResponse<String> noted = s.post(s.door(), "/m/noted", cookie, "key=message%3A2027-01-p");
            assertEquals(200, noted.statusCode(), noted.body());
            assertFalse(M.readTree(s.get(s.door(), "/m/state", cookie).body()).path("band").path("key").asText().startsWith("message:"), "put away");
            assertTrue(Files.readString(Config.home().resolve("notice-read")).contains("message:2027-01-p "), "for the install: the pages and the assistant read the same record");
            // the install count's notice comes first on the phone too, and is put away from it
            Files.delete(Config.home().resolve("install-count")); InstallCount.forget();
            JsonNode count = M.readTree(s.get(s.door(), "/m/state", cookie).body()).path("band");
            assertTrue(count.path("text").asText().startsWith("ResearchZosho checks researchzosho.org for a newer version once a day"), count.toString());
            assertEquals("count", count.path("key").asText());
            assertEquals(200, s.post(s.door(), "/m/noted", cookie, "key=count").statusCode());
            assertTrue(InstallCount.told(), "the count's notice put away from the phone");
        }
    }

    // ── the assistant ────────────────────────────────────────────────────────────────────────────────────────────

    JsonNode stdio(int id, String tool, String patron) throws Exception {
        String args = patron == null ? "{}" : "{\"patron\":" + patron + "}";
        return McpServer.envelopeFor(M.readTree("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}"), store);
    }

    void day(int n) { now.set(Instant.parse("2027-01-01T10:00:00Z").toEpochMilli() + n * DAY); }

    @Test
    void anAssistantIsGivenItOnTheFirstCallOfADayForThreeDaysAtMostTheToolsOwnAnswerUnchanged() throws Exception {
        mode("check");
        McpServer.trustProven(false);   // the stdio server: every call is the keeper's own
        JsonNode first = stdio(1, "library_reports", null).path("result");
        assertEquals(2, first.path("content").size(), first.toString());
        assertEquals(NOTE_HEAD + LINE, first.path("content").get(1).path("text").asText());
        JsonNode second = stdio(2, "library_reports", null).path("result");
        assertEquals(1, second.path("content").size(), "the second call of the day: none");
        assertEquals(M.writeValueAsString(second.path("content").get(0)), M.writeValueAsString(first.path("content").get(0)), "the tool's own text, byte for byte");
        assertEquals(M.writeValueAsString(first.path("structuredContent")), first.path("content").get(0).path("text").asText(), "the first item is the tool's own, as the convention has it");
        assertEquals(M.writeValueAsString(second.path("structuredContent")), M.writeValueAsString(first.path("structuredContent")), "structuredContent, byte for byte");
        assertFalse(first.path("isError").asBoolean(true));
        for (int n = 1; n <= 3; n++) {
            day(n);
            int items = stdio(10 + n, "library_reports", null).path("result").path("content").size();
            assertEquals(n < 3 ? 2 : 1, items, "day " + n + ": three days at most for one line");
            assertEquals(1, stdio(20 + n, "library_reports", null).path("result").path("content").size(), "and once that day");
        }
        message("2027-01-b", m -> { });   // another message: its own three days
        day(4);
        assertTrue(stdio(30, "library_reports", null).path("result").path("content").get(1).path("text").asText().startsWith(NOTE_HEAD), "a new line, a new day");
        day(5);
        JsonNode modern = McpServer.modernFor(M.readTree(McpModernTest.request(32, "tools/call", "{\"name\":\"library_reports\",\"arguments\":{}}")), store, null, null, null, null, null).envelope();
        assertEquals(2, modern.path("result").path("content").size(), "a client of the revision of 2026-07-28 too: " + modern);
        assertEquals(M.writeValueAsString(modern.path("result").path("structuredContent")), modern.path("result").path("content").get(0).path("text").asText());
        PersonNotice.markRead("message:2027-01-b", "pages");
        day(6);
        assertEquals(1, stdio(31, "library_reports", null).path("result").path("content").size(), "pressed on a page: not given to the assistant again");
    }

    @Test
    void onlyTheKeepersOwnCallOverRpcAndMcpIsGivenItAndNoOtherCallerUsesUpTheDay() throws Exception {
        mode("check");
        String ownerKey = ApiKeys.mint(store, Accounts.OWNER, "the test", Patrons.Level.write).secret();
        Patrons.set(store, "did:key:reader", "a reader", Patrons.Level.read);
        String readerKey = ApiKeys.mint(store, "did:key:reader", "a reader's", Patrons.Level.read).secret();
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            String base = "http://127.0.0.1:" + d.port();
            Http call = (path, key, tool, args) -> {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}"));
                if (key != null) b.header("Authorization", "Bearer " + key);
                return M.readTree(c.send(b.build(), HttpResponse.BodyHandlers.ofString()).body());
            };
            JsonNode anonymous = call.ask("/rpc", null, "library_reports", "{}");
            assertEquals(1, anonymous.path("result").path("content").size(), "no key: " + anonymous);
            assertEquals(1, call.ask("/rpc", readerKey, "library_reports", "{}").path("result").path("content").size(), "a reader's key");
            assertEquals(1, call.ask("/mcp", readerKey, "library_job", "{\"op\":\"read\"}").path("result").path("content").size(), "a reader's key at /mcp");
            // a hosted library: PersonNotice.due() says nothing in its process (nothingFromTheSourceTree…); its own call is refused over stdio here,
            // so it would show nothing of the rule
            assertTrue(Files.notExists(Config.home().resolve("notice-assistant")), "none of them used up the day");
            JsonNode keeper = call.ask("/mcp", ownerKey, "library_job", "{\"op\":\"read\"}");
            assertEquals(2, keeper.path("result").path("content").size(), "the keeper's own key at /mcp: " + keeper);
            assertEquals(NOTE_HEAD + LINE, keeper.path("result").path("content").get(1).path("text").asText());
            day(1);
            assertEquals(2, call.ask("/rpc", ownerKey, "library_reports", "{}").path("result").path("content").size(), "and at /rpc the next day");
            assertEquals(1, call.ask("/rpc", ownerKey, "library_reports", "{}").path("result").path("content").size(), "once");
        } finally { d.stop(); }
    }

    interface Http { JsonNode ask(String path, String key, String tool, String args) throws Exception; }

    // ── the terminal, and status ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void aTerminalIsToldOnceAndNothingIsSaidBeforeWhatAProgramReads() throws Exception {
        mode("check");
        InstallCount.TERMINAL = () -> true;
        for (String[] quiet : new String[][]{{"ask", "--json", "what"}, {"mcp"}, {"update", "now"}, {"serve"}, {"settings", "set", "update", "auto"}, {"--version"}})
            PersonNotice.atStart(quiet);
        assertEquals(List.of(), said, "a program's output, the stdio server, the service, update and its setting: nothing before them");
        InstallCount.TERMINAL = () -> false;
        PersonNotice.atStart(new String[]{"status"});
        assertEquals(List.of(), said, "no terminal: nothing");
        InstallCount.TERMINAL = () -> true;
        PersonNotice.atStart(new String[]{"status"});
        PersonNotice.atStart(new String[]{"ask", "what"});
        assertEquals(List.of(LINE + "\n\n"), said, "once, on the terminal itself");
        assertFalse(Pages.page(store, Patrons.Patron.OWNER_WEB, "Chat", "", 0, null).contains("data-line=\"message\""), "seen at the terminal: read");
        assertEquals(List.of(LINE), PersonNotice.forStatus());
    }
}
