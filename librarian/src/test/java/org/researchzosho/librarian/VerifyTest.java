package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A draft checked against the pages it cites (library_verify), with stand-ins for the pages and the model and timers of the test's own: no
 * program started, no socket opened, nothing sleeps, no real time measured. Each test pins one mechanism: what the citations are read as,
 * that a statement stands only on its page's words, that a page that cannot be read is said so with its statements unchecked, that an address
 * which is no web address or which the guard refuses is never fetched, the limits, the ceiling, the fence, nothing shelved, the ledger line,
 * the field names, and the command asking the library it is connected to.
 */
class VerifyTest {

    private static final ObjectMapper M = new ObjectMapper();
    // the home this test found, put back after it: taken when the test begins, never when the class is first used, which another class
    // can do with a home of its own swapped in (as QuickTurnTest did to QuickAnswerTest, whose
    // tests then all put back that class's scratch home, 2026-12-03)
    private String homeWas;
    @TempDir Path tmp;
    LibraryStore store;

    boolean loopbackWas;

    /** The fetcher's loopback switch, which tests of the fetch turn on: off here, so the guard refuses this machine as it does for a person. */
    static Field loopback() throws Exception { Field f = Fetch.class.getDeclaredField("allowLoopback"); f.setAccessible(true); return f; }

    @BeforeEach void home() throws Exception {
        homeWas = System.getProperty("user.home");
        loopbackWas = loopback().getBoolean(null);
        loopback().set(null, false);
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        store = new LibraryStore(tmp.resolve("lib"));
        store.init();
    }

    @AfterEach void restore() throws Exception { System.setProperty("user.home", homeWas); PageCheck.useGetter(null); Config.invalidate(); loopback().set(null, loopbackWas); }

    static final String BRIDGE = QuickAnswerTest.BRIDGE, RIVER = QuickAnswerTest.RIVER, COST = QuickAnswerTest.COST;
    static final String MERCURY = "https://encyclopedia.example/wiki/Mercury_(planet)";
    static final Map<String, String> PAGES = Map.of(BRIDGE, QuickAnswerTest.PAGES.get(BRIDGE), RIVER, QuickAnswerTest.PAGES.get(RIVER), COST, QuickAnswerTest.PAGES.get(COST),
            MERCURY, "Mercury is the first planet from the Sun and the smallest in the Solar System. It has no moons.");

    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final QuickAnswerTest.Timers timers = new QuickAnswerTest.Timers();
    final AtomicLong clock = new AtomicLong(1_000);
    final List<String> fetched = new CopyOnWriteArrayList<>(), checked = new CopyOnWriteArrayList<>();
    final QuickAnswer.Reader pages = url -> { fetched.add(url); return PAGES.containsKey(url) ? QuickAnswer.Page.read(url, "Title of " + url.replaceFirst("https://", ""), PAGES.get(url)) : QuickAnswer.Page.not(url, "HTTP 404"); };
    final QuickAnswer.Checker check = page -> { checked.add(page.url()); return null; };

    Verify.Parts parts(QuickAnswer.Reader reader) { return new Verify.Parts(model, reader, check, timers, () -> clock.addAndGet(5), new Semaphore(2)); }

    /** One call through the protocol with these parts, as a writing patron; {@code sources} the addresses given, or none. */
    JsonNode verify(String text, Verify.Parts parts, String... sources) throws Exception {
        ObjectNode a = M.createObjectNode();
        a.put("text", text);
        if (sources.length > 0) { var s = a.putArray("sources"); for (String u : sources) s.add(u); }
        JsonNode r = new LibraryProtocol(store).verify(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, l) -> parts);
        ResultShapesTest.conforms(ResultShapesTest.VERIFY, r);   // every result of these scenes keeps to the published shape (2026-12-05)
        return r;
    }

    static JsonNode claim(JsonNode r, String startsWith) {
        for (JsonNode c : r.path("claims")) if (c.path("text").asText().startsWith(startsWith)) return c;
        throw new AssertionError("no statement starts with \"" + startsWith + "\": " + r.path("claims"));
    }

    /** The address of the source a statement cites first. */
    static String urlOf(JsonNode r, JsonNode claim) {
        int n = claim.path("sources").get(0).asInt();
        for (JsonNode s : r.path("sources")) if (s.path("n").asInt() == n) return s.path("url").asText();
        throw new AssertionError("no source " + n + ": " + r.path("sources"));
    }

    static JsonNode source(JsonNode r, String url) {
        for (JsonNode s : r.path("sources")) if (s.path("url").asText().equals(url)) return s;
        throw new AssertionError("no source " + url + ": " + r.path("sources"));
    }

    // ---- 1 and 2: what stands ----

    @Test
    void aStatementItsPageSaysIsSupportedWithAPassageFoundWordForWord() throws Exception {
        model.passage = (s, src) -> "The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work";
        JsonNode r = verify("The Brooklyn Bridge opened on May 24, 1883 [1].\n\n[1] " + BRIDGE, parts(pages));
        JsonNode c = claim(r, "The Brooklyn Bridge opened");
        assertEquals("supported", c.path("check").asText(), r.toString());
        assertTrue(PAGES.get(BRIDGE).contains(c.path("quote").asText()), c.toString());
        assertEquals(1, c.path("quote_source").asInt());
        assertTrue(source(r, BRIDGE).path("read").asBoolean());
        assertEquals("Title of encyclopedia.example/brooklyn-bridge", source(r, BRIDGE).path("title").asText());
        assertEquals(1, r.path("claims").size(), "the source list is no statement");
    }

    @Test
    void aStatementItsPageDoesNotSayIsUnsupportedAndAFigureItLacksIsCaughtWithNoJudge() throws Exception {
        model.verdict = (s, src) -> s.contains("first bridge") ? "unsupported" : "supported";
        model.passage = (s, src) -> "none";   // the second read finds no passage for it
        JsonNode r = verify("It was the first bridge ever built across any river in America [1]. Its main span is 1,800 feet long [1].\n\n[1] " + BRIDGE, parts(pages));
        assertEquals("unsupported", claim(r, "It was the first bridge").path("check").asText(), r.toString());
        JsonNode fig = claim(r, "Its main span");
        assertEquals("unsupported", fig.path("check").asText());
        assertTrue(fig.path("why").asText().contains("1800 feet"), fig.toString());
        assertEquals(1, model.judged.get(), "the judge read the first statement only: the figure was caught mechanically");
    }

    // ---- 3 and 4: the citations, and a statement that has none ----

    @Test
    void eachFormOfCitationIsReadAsTheCitationItIs() throws Exception {
        model.verdict = (s, src) -> "supported";
        String draft = """
                The [Brooklyn Bridge](%s) opened on May 24, 1883, after fourteen years of work.
                Several bridges cross the East River today [2].
                Construction costs were reported differently by different sources (%s).
                [Mercury](%s) has no moons.

                Sources:
                1. The bridge — %s
                2. %s
                """.formatted(BRIDGE, COST, MERCURY, BRIDGE, RIVER);
        JsonNode r = verify(draft, parts(pages));
        assertEquals(BRIDGE, urlOf(r, claim(r, "The [Brooklyn Bridge]")), "a markdown link inside a sentence: its page is the sentence's source");
        assertEquals("The [Brooklyn Bridge](" + BRIDGE + ") opened on May 24, 1883, after fourteen years of work.", claim(r, "The [Brooklyn Bridge]").path("text").asText(), "the clause runs to the sentence's end");
        assertEquals(RIVER, urlOf(r, claim(r, "Several bridges")), "a bracketed number, from the source list at the draft's end");
        assertEquals(COST, urlOf(r, claim(r, "Construction costs")), "an address in round brackets is its own source");
        assertEquals(MERCURY, urlOf(r, claim(r, "[Mercury]")), "a link whose address holds parentheses");
        for (JsonNode c : r.path("claims")) assertEquals("supported", c.path("check").asText(), c.toString());
        assertEquals(4, r.path("claims").size(), "the source list's lines are no statements: " + r.path("claims"));
        // a numbered list at the end: a line whose address is a citation in round brackets is a statement; a markdown link's line is a source
        Verify.Draft listed = Verify.read("Mercury is small [1].\n\n1. Mercury has no moons at all (" + MERCURY + ").\n1. [Mercury](" + MERCURY + ")\n", null);
        assertEquals(List.of("Mercury is small [1].", "Mercury has no moons at all (" + MERCURY + ")."), listed.statements().stream().map(Verify.Statement::text).toList());
        assertEquals(MERCURY, listed.sources().get(0).url());
        // a number given by the caller's sources
        JsonNode given = verify("Several bridges cross the East River today [1].", parts(pages), RIVER);
        assertEquals(RIVER, urlOf(given, claim(given, "Several bridges")));
        assertEquals("supported", claim(given, "Several bridges").path("check").asText());
    }

    @Test
    void aStatementWithNoCitationIsUncitedAndNothingIsSearched() throws Exception {
        JsonNode r = verify("It is the most beautiful bridge in the world. The Brooklyn Bridge opened on May 24, 1883 [7].", parts(pages));
        JsonNode none = claim(r, "It is the most beautiful");
        assertEquals("uncited", none.path("check").asText());
        assertEquals("it names no source that was read", none.path("why").asText());
        assertEquals("uncited", claim(r, "The Brooklyn Bridge opened").path("check").asText(), "a number no source has names no page");
        assertEquals(List.of(), fetched, "nothing was fetched");
        assertEquals(List.of(), model.prompts, "nothing was asked");
        for (RecordComponent rc : Verify.Parts.class.getRecordComponents()) assertFalse(rc.getType() == QuickAnswer.Search.class, "the draft check has no search among its parts");
    }

    // ---- 5 and 6: pages that are not read ----

    @Test
    void aPageThatCannotBeReadIsSaidSoAndItsStatementsAreNotCheckedTheOthersAre() throws Exception {
        String gone = "https://gone.example/page";
        model.verdict = (s, src) -> "supported";
        JsonNode r = verify("The bridge was painted green in 1900 [1]. The Brooklyn Bridge opened on May 24, 1883 [2].\n\n[1] " + gone + "\n[2] " + BRIDGE, parts(pages));
        JsonNode s1 = source(r, gone);
        assertFalse(s1.path("read").asBoolean());
        assertEquals("HTTP 404", s1.path("why").asText());
        JsonNode c = claim(r, "The bridge was painted");
        assertEquals("not_checked", c.path("check").asText());
        assertEquals("its page was not read: HTTP 404", c.path("why").asText());
        assertEquals("supported", claim(r, "The Brooklyn Bridge opened").path("check").asText(), "the other statement is checked");
        assertEquals(List.of(BRIDGE), checked, "only the page that was read is page-checked");
    }

    @Test
    void anAddressThatIsNoWebAddressOrThatTheGuardRefusesIsNeverFetched() throws Exception {
        JsonNode r = verify("The bridge was painted green in 1900 [1]. The bridge was painted red in 1901 [2].", parts(pages), "ftp://files.example/bridge.txt", "file:///etc/hosts");
        assertEquals(List.of(), fetched, "neither was fetched");
        for (JsonNode s : r.path("sources")) { assertFalse(s.path("read").asBoolean()); assertEquals("only web addresses (http or https) are read", s.path("why").asText()); }
        for (JsonNode c : r.path("claims")) assertEquals("not_checked", c.path("check").asText());
        // the library's own reader behind its address guard: an address on this machine, or on a private network where the library says so, is
        // refused before any request; a public one is fetched (the fetch a stand-in)
        Config.set("RESEARCHZOSHO_FETCH_PRIVATE", "deny");
        List<String> got = new CopyOnWriteArrayList<>();
        PageCheck.useGetter((url, timeout, lists) -> { got.add(url); return new Fetch.Result(url, 200, ("<html><body><p>" + PAGES.get(BRIDGE) + "</p></body></html>").getBytes(StandardCharsets.UTF_8), "text/html"); });
        QuickAnswer.Reader live = Verify.guarded(QuickAnswer.liveReader("", ContentPolicy.person(null), Integer.MAX_VALUE));
        String loop = "http://127.0.0.1:9/page", lan = "http://10.0.0.5/page", open = "http://93.184.215.14/page";
        JsonNode g = verify("The Brooklyn Bridge opened on May 24, 1883 [1]. The bridge opened in 1883 after fourteen years of work [2]. The Brooklyn Bridge opened on May 24, 1883, after fourteen years [3].",
                parts(live), loop, lan, open);
        assertEquals(List.of(open), got, "only the public address was asked for");
        assertTrue(source(g, loop).path("why").asText().startsWith("the library does not fetch it: "), source(g, loop).toString());
        assertTrue(source(g, lan).path("why").asText().contains("private network"), source(g, lan).toString());
        assertTrue(source(g, open).path("read").asBoolean());
    }

    // ---- 7 and 8: limits and time ----

    @Test
    void eachLimitIsSaidWhenItIsPassedAndNothingIsRead() {
        ProtocolError longer = assertThrows(ProtocolError.class, () -> verify("x".repeat(60_001), parts(pages)));
        assertEquals("A draft is checked up to 60,000 characters at a time; this one has 60,001. Send it in parts.", longer.getMessage());
        StringBuilder many = new StringBuilder();
        for (int i = 1; i <= 41; i++) many.append("The bridge has a fact numbered ").append(i).append(" [1]. ");
        many.append("\n\n[1] ").append(BRIDGE);
        ProtocolError statements = assertThrows(ProtocolError.class, () -> verify(many.toString(), parts(pages)));
        assertEquals("A draft is checked up to 40 statements that cite a page at a time; this one has 41. Send it in parts.", statements.getMessage());
        StringBuilder wide = new StringBuilder();
        for (int i = 1; i <= 13; i++) wide.append("The bridge is described on page ").append(i).append(" (https://site").append(i).append(".example/bridge). ");
        ProtocolError pages13 = assertThrows(ProtocolError.class, () -> verify(wide.toString(), parts(pages)));
        assertEquals("A draft is checked against up to 12 pages at a time; this one cites 13. Send it in parts.", pages13.getMessage());
        assertEquals(List.of(), fetched);
    }

    @Test
    void atTheCeilingTheResultGoesOutWithTheRestNotChecked() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        model.beforeJudge = () -> {   // the time runs out while the judge reads: the test's own timer, then a judge that does not answer
            timers.of("ceiling").complete(null);
            try { never.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("ended"); }
        };
        JsonNode r = verify("The bridge is admired by visitors from many countries [1]. The river below it is a tidal estuary [2].\n\n[1] " + BRIDGE + "\n[2] " + RIVER, parts(pages));
        assertEquals(2, r.path("checked").path("not_checked").asInt(), r.toString());
        for (JsonNode c : r.path("claims")) assertEquals(ClaimCheck.TIME_RAN_OUT, c.path("why").asText());
    }

    /** One check of a one-statement draft through the protocol, with {@code seconds} when given; the ceiling its parts were made for goes into {@code ceilings}. */
    JsonNode checkIn(List<Long> ceilings, String seconds) throws Exception {
        ObjectNode a = M.createObjectNode();
        a.put("text", "The Brooklyn Bridge opened on May 24, 1883 [1].\n\n[1] " + BRIDGE);
        if (seconds != null) { if (seconds.matches("\\d+")) a.put("seconds", Integer.parseInt(seconds)); else a.put("seconds", seconds); }
        JsonNode r = new LibraryProtocol(store).verify(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, l) -> { ceilings.add(l.ceilingMs()); return parts(pages); });
        ResultShapesTest.conforms(ResultShapesTest.VERIFY, r);
        return r;
    }

    @Test
    void theCeilingIsFiftySecondsOnAHostedModelAndNinetyOnAnyOtherUnlessSetAndOneChecksOwnSecondsChangeOnlyIt() throws Exception {
        List<Long> ceilings = new ArrayList<>();
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");
        checkIn(ceilings, null);
        Config.set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1");
        checkIn(ceilings, null);
        Config.set("RESEARCHZOSHO_DRIVE", "bedrock");
        checkIn(ceilings, null);
        Config.set(Verify.SECONDS, "40");   // a set value wins
        checkIn(ceilings, null);
        checkIn(ceilings, "240");   // the check's own seconds, over the setting, for that check only
        checkIn(ceilings, null);
        assertEquals(List.of(90_000L, 50_000L, 50_000L, 40_000L, 240_000L, 40_000L), ceilings);
        for (String bad : List.of("4", "301", "soon")) {
            ProtocolError e = assertThrows(ProtocolError.class, () -> checkIn(ceilings, bad), bad);
            assertEquals("invalid_args", e.code);
            assertEquals("seconds is a number from 5 to 300: the most seconds the check may take. Without it, the setting verify.seconds stands, else 50 seconds on a hosted model and 90 on any other.", e.getMessage());
        }
        assertEquals(6, ceilings.size(), "nothing was started for a refused check");
    }

    @Test
    void underAnAccountServiceACheckIsHeldToTheMinutesOneJobMayRunThere() throws Exception {
        CountDownLatch ended = new CountDownLatch(1);
        HttpServer service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext(Uses.START, x -> QuickAnswerTest.answer(x, "{\"state\":\"open\",\"use\":\"u_verify\",\"ceiling_dollars\":-1,\"ceiling_minutes\":2}"));
        service.createContext(Uses.END, x -> { QuickAnswerTest.answer(x, "{\"closed\":true}"); ended.countDown(); });
        service.start();
        String was = ServiceAccess.service;
        Hosted.begin(store);
        ServiceAccess.service = "http://127.0.0.1:" + service.getAddress().getPort();
        Vouching.CURRENT.set("a statement of the test's own");
        try {
            List<Long> ceilings = new ArrayList<>();
            checkIn(ceilings, "300");
            assertEquals(List.of(120_000L), ceilings, "the job's two minutes over the 300 seconds asked");
            assertTrue(ended.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the use was told ended to its service");
        } finally {
            Vouching.CURRENT.remove();
            ServiceAccess.service = was;
            Hosted.end(store);
            service.stop(0);
        }
    }

    // ---- 9 and 10 ----

    @Test
    void pageTextReachesTheModelOnlyInsideTheFence() throws Exception {
        model.verdict = (s, src) -> "supported";
        model.passage = (s, src) -> "carries traffic between Manhattan and Brooklyn";
        verify("The bridge links two boroughs over the water [1]. The bridge carries traffic between two boroughs [2].\n\n[1] " + BRIDGE + "\n[2] " + RIVER, parts(pages));
        String open = Fence.open("SOURCE TEXT"), close = Fence.close("SOURCE TEXT");
        List<String> outside = new ArrayList<>();
        int seen = 0;
        for (String p : model.prompts) {
            String unfenced = p.replaceAll("(?s)" + Pattern.quote(open) + ".*?" + Pattern.quote(close), "");
            for (String word : List.of("ZEBRAQUARTZ", "hybrid cable-stayed", "saltwater tidal estuary")) {
                if (p.contains(word)) seen++;
                if (unfenced.contains(word)) outside.add(word);
            }
        }
        assertTrue(seen > 0, "the instrument: the pages' words did reach the model");
        assertEquals(List.of(), outside);
    }

    @Test
    void nothingIsShelvedTheCallPutsOneLineOfItsOwnKindOnTheLedgerAndTheFieldsArePinned() throws Exception {
        ModelEntries.put("priced", "http://127.0.0.1:1", "stand-in", "3/15", null, null, null);
        model.verdict = (s, src) -> "unsupported";
        model.passage = (s, src) -> s.contains("opened") ? "The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work" : "none";
        store.identity();
        Map<String, String> before = QuickAnswerTest.files(store.root());
        ObjectNode a = M.createObjectNode();
        a.put("text", "The Brooklyn Bridge opened on May 24, 1883 [1]. It was the first bridge ever built across any river in America [1]. It is loved by every visitor. "
                + "It was painted green in 1900 [2].\n\n[1] " + BRIDGE + "\n[2] https://gone.example/page");
        a.put("model", "priced");
        JsonNode r = new LibraryProtocol(store).verify(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, l) -> parts(pages));
        ResultShapesTest.conforms(ResultShapesTest.VERIFY, r);
        Map<String, String> after = QuickAnswerTest.files(store.root());
        Set<String> changed = new TreeSet<>();
        for (String k : after.keySet()) if (!after.get(k).equals(before.get(k))) changed.add(k);
        for (String k : before.keySet()) if (!after.containsKey(k)) changed.add(k);
        assertEquals(Set.of("catalog/spend.jsonl", "catalog/circulation.log"), changed, "no page, report, claim or open question");
        List<JsonNode> lines = Spend.lines(store);
        assertEquals(1, lines.size());
        JsonNode line = lines.get(0);
        assertEquals("verify", line.path("kind").asText());
        assertEquals("verify", line.path("for").asText());
        assertEquals("priced", line.path("entry").asText());
        assertEquals(line.path("cost").asDouble(), r.path("spent").path("usd").asDouble(), 1e-9);
        assertTrue(line.path("cost").asDouble() > 0);
        assertEquals(line.path("prompt").asLong(), r.path("spent").path("tokens_in").asLong());
        assertEquals(line.path("completion").asLong(), r.path("spent").path("tokens_out").asLong());
        assertEquals(model.prompts.size(), r.path("spent").path("model_calls").asInt());
        // the field names and the verdict words
        assertEquals(List.of("library_id", "library_name", "contract", "shape", "claims", "sources", "checked", "spent", "took_ms"), QuickAnswerTest.names(r), r.toString());
        assertEquals(1, r.path("shape").asInt());
        Set<String> claimFields = new TreeSet<>();
        for (JsonNode c : r.path("claims")) c.fieldNames().forEachRemaining(claimFields::add);
        assertTrue(Set.of("text", "sources", "check", "quote", "quote_source", "why").containsAll(claimFields), claimFields.toString());
        assertEquals(List.of("n", "url", "title", "read"), QuickAnswerTest.names(source(r, BRIDGE)));
        assertEquals(List.of("n", "url", "read", "why"), QuickAnswerTest.names(source(r, "https://gone.example/page")));
        assertEquals(List.of("claims", "supported", "unsupported", "cannot_tell", "uncited", "not_checked"), QuickAnswerTest.names(r.path("checked")));
        assertEquals(List.of("usd", "pages", "model_calls", "tokens_in", "tokens_out"), QuickAnswerTest.names(r.path("spent")));
        assertEquals(List.of("total", "read", "page_check", "check"), QuickAnswerTest.names(r.path("took_ms")));
        Set<String> words = new TreeSet<>();
        for (JsonNode c : r.path("claims")) words.add(c.path("check").asText());
        assertEquals(Set.of("supported", "unsupported", "uncited", "not_checked"), words);
        boolean shown = false;
        for (JsonNode u : Spend.summary(store).path("uses")) if (u.path("for").asText().equals("verify")) shown = true;
        assertTrue(shown, "the spend summary shows the draft checks as a use of their own");
        // and for a person: each statement in plain words, the pages, the counts
        String text = Verify.text(r);
        assertTrue(text.startsWith("1. The Brooklyn Bridge opened on May 24, 1883 [1].\n   Holds: page 1 says \"The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work\"\n"), text);
        assertTrue(text.contains("   No source: it names no source that was read.\n"), text);
        assertTrue(text.contains("  2. https://gone.example/page — not read: HTTP 404\n"), text);
        assertTrue(text.endsWith("\nOf 4 statements, 1 holds, 1 does not hold, 1 cites no page and 1 was not checked.\n"), text);
    }

    // ---- the report check reads a link as it always has ----

    @Test
    void theReportCheckSplitsAndMarksASentenceWithALinkInsideItAsItDidBefore() throws Exception {
        String museum = "https://museum.example/bridge", city = "https://city.example/report";
        RawCapture.capture(store, museum, "A museum page about old ferries and their timetables. " + "filler words ".repeat(30), "The museum", "test", "");
        RawCapture.capture(store, city, "A city page about the budget of the parks department. " + "filler words ".repeat(30), "The city", "test", "");
        List<CiteCheck.Ref> refs = List.of(new CiteCheck.Ref(1, museum, ""), new CiteCheck.Ref(2, city, ""));
        List<String> judged = new CopyOnWriteArrayList<>();
        Researcher.Drive judge = new Researcher.Drive() {
            @Override public String classify(ArrayNode messages, int maxTokens) {
                String p = messages.get(0).path("content").asText();
                if (p.contains("\"quote\"")) return "{\"quote\": \"none\"}";
                judged.add(QuickAnswerTest.Model.between(p, "SENTENCE:\n", "\n\nSOURCE (excerpt):"));
                return "{\"verdict\": \"unsupported\"}";
            }
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
            @Override public int contextWindow() { return 32768; }
        };
        String sentence = "The [Brooklyn Bridge](" + museum + ") opened to traffic in the spring of that year after fourteen years of work [2].";
        CiteCheck.Outcome out = CiteCheck.run(store, sentence, refs, judge, new Researcher.Budget(20));
        // as at 8a72a202: the link's address closes the clause it ends, and the number closes the rest; each clause is marked where it ends
        assertEquals(List.of("The [Brooklyn Bridge](" + museum + ")", "opened to traffic in the spring of that year after fourteen years of work [2]"), judged);
        assertEquals("The [Brooklyn Bridge](" + museum + ") [not supported by the cited source on check] opened to traffic in the spring of that year after fourteen years of work [2]. [not supported by the cited source on check]", out.text());
        assertEquals(2, out.checked()); assertEquals(2, out.unsupported());
        // the draft check reads the same sentence as one clause, the link's page an alternative for it
        CiteCheck.Split asDraft = CiteCheck.split(sentence, refs, true);
        assertEquals(1, asDraft.clauses().size());
        assertEquals(List.of(2, 1), asDraft.clauses().get(0).refs().stream().map(CiteCheck.Ref::n).toList());
    }

    // ---- 12: connected to a library elsewhere ----

    @Test
    void connectedToALibraryElsewhereTheCommandIsThatLibrarysCheck() throws Exception {
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        Patrons.setDefault(store, Patrons.Level.deny);
        Patrons.set(store, "did:key:me", "Me", Patrons.Level.write);
        String token = Patrons.issueToken(store, "did:key:me");
        // the library elsewhere: its daemon, with no model answering; the draft cites an address on that machine, which its guard refuses
        // before any request, and a statement that cites nothing, so no page is fetched and no model is asked
        Path draft = tmp.resolve("draft.md");
        Files.writeString(draft, "The bridge opened in 1883 after fourteen years of work (http://127.0.0.1:1/bridge). It is loved by every visitor.\n");
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            String url = "http://127.0.0.1:" + d.port();
            String[] c = QuickAnswerTest.cli("connect", url, token);
            assertEquals("0", c[0], c[2]);
            int before = Spend.lines(store).size();
            String[] text = QuickAnswerTest.cli("verify", draft.toString());
            assertEquals("0", text[0], text[2]);
            assertTrue(text[1].startsWith("1. The bridge opened in 1883 after fourteen years of work (http://127.0.0.1:1/bridge).\n   Not checked: its page was not read: the library does not fetch it: "), text[1]);
            assertTrue(text[1].endsWith("\nOf 2 statements, 1 cites no page and 1 was not checked.\n"), text[1]);
            assertEquals(before + 1, Spend.lines(store).size(), "the check was that library's own: its line is on that library's ledger");
            String[] json = QuickAnswerTest.cli("verify", draft.toString(), "--json");
            assertEquals("0", json[0], json[2]);
            JsonNode r = M.readTree(json[1]);
            assertEquals(1, r.path("shape").asInt(), json[1]);
            assertEquals(store.identity().id(), r.path("library_id").asText(), "the answer came from the library connected to");
            assertEquals("0", QuickAnswerTest.cli("connect", "off")[0]);
        } finally { d.stop(); }
        // the standard input, on this computer's own library
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        int rc = Remote.verify(new String[]{"researchzosho", "verify", "-"}, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8), Remote.local(store),
                new ByteArrayInputStream("It is loved by every visitor of the city.\n".getBytes(StandardCharsets.UTF_8)));
        assertEquals(0, rc, e.toString(StandardCharsets.UTF_8));
        assertTrue(o.toString(StandardCharsets.UTF_8).startsWith("1. It is loved by every visitor of the city.\n   No source: "), o.toString(StandardCharsets.UTF_8));
        Config.set("RESEARCHZOSHO_LIBRARY", store.root().toString());
        String[] none = QuickAnswerTest.cli("verify");
        assertEquals("2", none[0]);
        assertTrue(none[2].startsWith("usage: researchzosho verify"), none[2]);
    }
}
