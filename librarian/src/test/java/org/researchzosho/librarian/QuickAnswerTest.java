package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;
import org.researchzosho.mcp.McpServer;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;
import org.researchzosho.tools.PlaceRows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The quick answer (library_quick), with stand-ins for the search, the pages and the model, and a clock and timers of the test's own: no
 * program is started, no socket opened, nothing sleeps and no real time is measured. Each test pins one mechanism: a statement stands
 * only when the page it cites holds it, a passage is given only when it is in the page word for word, a figure the page lacks is caught
 * with no model, a page that never answers holds nothing up, the ceiling sends what is done, a late proposal is left out, page text
 * reaches the model only inside the fence, nothing is shelved, a capped model starts nothing, and the call's one line on the ledger.
 */
class QuickAnswerTest {

    private static final ObjectMapper M = new ObjectMapper();
    // the home this test found, put back after it: taken when the test begins, never when the class is first used, which another class
    // can do with a home of its own swapped in (QuickTurnTest's set-up uses this class's pages; all of this class's tests then put back
    // that class's scratch home, 2026-12-03)
    private String homeWas;
    @TempDir Path tmp;
    LibraryStore store;

    @BeforeEach void home() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        store = new LibraryStore(tmp.resolve("lib"));
        store.init();
    }

    @AfterEach void restore() { System.setProperty("user.home", homeWas); PageCheck.useGetter(null); Config.invalidate(); }

    // ---- the stand-ins ----

    static final String BRIDGE = "https://encyclopedia.example/brooklyn-bridge", RIVER = "https://rivers.example/east-river", COST = "https://history.example/bridge-cost";

    static final Map<String, String> PAGES = Map.of(
            BRIDGE, "The Brooklyn Bridge is a hybrid cable-stayed suspension bridge in New York City. The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work. "
                    + "Its main span is 1,595.5 feet (486.3 m) long. The keeper's log mentions ZEBRAQUARTZ once.",
            RIVER, "The East River is a saltwater tidal estuary in New York City. Several bridges cross it today. The Brooklyn Bridge carries traffic between Manhattan and Brooklyn over the East River.",
            COST, "Construction costs were reported differently by different sources; one account gives about fifteen million dollars.");

    /** The passage of the bridge's page that the stand-in model copies by default, for a statement whose page holds it. */
    static final String OPENED = "The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work";

    /** A scripted model: the proposal, the answer, the judge's verdicts and the passages it copies, each by what is asked; every prompt kept. */
    static final class Model implements Researcher.Drive {
        final List<String> prompts = new CopyOnWriteArrayList<>();
        final AtomicInteger judged = new AtomicInteger(), quoted = new AtomicInteger();
        volatile String proposal = "";
        volatile String answer = "";
        /** The verdict for a sentence against a source excerpt: supported, unsupported or cannot-tell. */
        volatile BiFunction<String, String, String> verdict = (sentence, source) -> "cannot-tell";
        /** The passage the model copies for a sentence from a source excerpt, or "none". */
        volatile BiFunction<String, String, String> passage = (sentence, source) -> source.contains(OPENED) ? OPENED : "none";
        /** Runs before each judge call: a test blocks it, or ends the time. */
        volatile Runnable beforeJudge = () -> { };
        /** Runs before the proposal: a test blocks it. */
        volatile Runnable beforeProposal = () -> { };
        /** Runs before the write: a test refuses it. */
        volatile Runnable beforeWrite = () -> { };

        static String between(String s, String a, String b) { int i = s.indexOf(a), j = i < 0 ? -1 : s.indexOf(b, i + a.length()); return i < 0 || j < 0 ? "" : s.substring(i + a.length(), j); }

        @Override public String classify(ArrayNode messages, int maxTokens) {
            String p = messages.get(messages.size() - 1).path("content").asText();
            prompts.add(p);
            // the drive client counts every call's tokens into the purse of the work it belongs to; this stand-in does as much
            DriveClient.Purse purse = DriveClient.purse();
            if (purse != null) purse.add("http://127.0.0.1:1", "stand-in", 1000, 0, 100);
            if (p.contains("Write two short web search queries")) { beforeProposal.run(); return proposal; }
            if (p.contains("Answer the QUESTION from the SOURCES")) { beforeWrite.run(); return answer; }
            String sentence = between(p, "SENTENCE:\n", "\n\nSOURCE (excerpt):");
            String source = between(p, Fence.open("SOURCE TEXT") + "\n", "\n" + Fence.close("SOURCE TEXT"));
            if (p.contains("\"quote\"")) { quoted.incrementAndGet(); return "{\"quote\": \"" + passage.apply(sentence, source).replace("\"", "\\\"") + "\"}"; }
            judged.incrementAndGet();
            beforeJudge.run();
            return "{\"verdict\": \"" + verdict.apply(sentence, source) + "\"}";
        }
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        /** The model's window, in tokens, as the drive says it. */
        volatile int window = 32768;
        @Override public int contextWindow() { return window; }
    }

    /** Timers that fire only when the test fires them: by name, never by the clock. */
    static final class Timers implements QuickAnswer.Timer {
        final Map<String, CompletableFuture<Void>> named = new ConcurrentHashMap<>();
        CompletableFuture<Void> of(String what) { return named.computeIfAbsent(what, k -> new CompletableFuture<>()); }
        @Override public CompletableFuture<Void> after(String what, long ms) { return of(what); }
    }

    /** A search that gives the same results for every query, and keeps the queries. */
    static final class Searches implements QuickAnswer.Search {
        final List<String> asked = new CopyOnWriteArrayList<>();
        volatile List<QuickAnswer.Hit> hits = List.of(new QuickAnswer.Hit(BRIDGE, "Brooklyn Bridge"), new QuickAnswer.Hit(RIVER, "East River"), new QuickAnswer.Hit(COST, "The cost"));
        @Override public List<QuickAnswer.Hit> search(String query) { asked.add(query); return hits; }
    }

    /** Pages from the map, each read as itself. */
    static QuickAnswer.Reader pages() {
        return url -> PAGES.containsKey(url) ? QuickAnswer.Page.read(url, "Title of " + url.replaceFirst("https://", ""), PAGES.get(url)) : QuickAnswer.Page.not(url, "HTTP 404");
    }

    final Model model = new Model();
    final Timers timers = new Timers();
    final Searches search = new Searches();
    final AtomicLong clock = new AtomicLong(1_000);

    /** The page check: every page kept, unless named here; the pages checked, in the order they were. */
    final List<String> checked = new CopyOnWriteArrayList<>();
    final Set<String> leftOut = ConcurrentHashMap.newKeySet();
    final QuickAnswer.Checker check = page -> { checked.add(page.url()); return leftOut.contains(page.url()) ? "pornography or gore" : null; };

    QuickAnswer.Parts parts(QuickAnswer.Reader reader) {
        return new QuickAnswer.Parts(model, search, reader, check, timers, () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE);
    }

    /** How long a stand-in waits on a latch that a working mechanism never needs: a bound, so a broken one fails the test instead of hanging it. */
    static final long BOUND_SECONDS = 20;

    /** The ceiling of each call made through {@link #ask}, as the call's parts were made for it. */
    final List<Long> ceilings = new CopyOnWriteArrayList<>();

    /** One call through the protocol with these parts, as a writing patron. */
    JsonNode ask(String question, QuickAnswer.Parts parts, String... more) throws Exception {
        ObjectNode a = M.createObjectNode();
        a.put("question", question);
        for (int i = 0; i + 1 < more.length; i += 2) { if (more[i + 1].matches("\\d+")) a.put(more[i], Integer.parseInt(more[i + 1])); else a.put(more[i], more[i + 1]); }
        JsonNode r = new LibraryProtocol(store).quick(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, q, l) -> { ceilings.add(l.ceilingMs()); return parts; });
        ResultShapesTest.conforms(ResultShapesTest.QUICK, r);   // every result of these scenes keeps to the published shape (2026-12-05)
        return r;
    }

    static JsonNode claim(JsonNode r, String startsWith) {
        for (JsonNode c : r.path("claims")) if (c.path("text").asText().startsWith(startsWith)) return c;
        throw new AssertionError("no claim starts with \"" + startsWith + "\": " + r.path("claims"));
    }

    // ---- 1 to 6: what stands, and what is left out ----

    @Test
    void aStatementItsSourceSupportsIsInTheAnswerWithAPassageThatIsWordForWordInThePage() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.passage = (s, src) -> "The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText(), r.toString());
        JsonNode c = claim(r, "The Brooklyn Bridge opened");
        assertEquals("supported", c.path("check").asText());
        assertEquals(1, c.path("quote_source").asInt());
        assertTrue(PAGES.get(BRIDGE).contains(c.path("quote").asText()), "the passage is the page's own words: " + c);
        assertEquals(BRIDGE, r.path("sources").get(0).path("url").asText());
        assertEquals(0, model.judged.get(), "its numbers sit in the page: settled with no judge, as in a report");
    }

    @Test
    void aJapaneseQuestionIsAnsweredInItsPagesOwnWords() throws Exception {
        // 2026-12-03: a Japanese answer came back empty: each statement was one "word" to the parser and the passage rules, so none stood
        String ja = "https://encyclopedia.example/shirasagi-bridge";
        QuickAnswer.Reader reader = url -> url.equals(ja) ? QuickAnswer.Page.read(url, "白鷺海峡大橋", UnspacedPassagesTest.JA) : QuickAnswer.Page.not(url, "HTTP 404");
        search.hits = List.of(new QuickAnswer.Hit(ja, "白鷺海峡大橋"));
        model.answer = "白鷺海峡大橋は2003年7月12日に開通した[1]。\n中央支間長は1,870メートルである［1］。";
        model.passage = (s, src) -> "none";
        JsonNode r = ask("白鷺海峡大橋はいつ開通しましたか。中央支間長は何メートルですか。", parts(reader));
        assertEquals("白鷺海峡大橋は2003年7月12日に開通した[1]。 中央支間長は1,870メートルである［1］。", r.path("answer").asText(), r.toString());
        assertEquals(2, r.path("claims").size());
        for (JsonNode c : r.path("claims")) {
            assertEquals("supported", c.path("check").asText(), c.toString());
            assertFalse(c.path("quote").asText().isEmpty(), "shown in the page's own words: " + c);
            assertTrue(UnspacedPassagesTest.JA.contains(c.path("quote").asText()), c.toString());
        }
    }

    // ---- the writer's prompt within its time (2026-12-03) ----

    /** The parts, the model's paces said (tokens read and written a second) instead of measured by the call's own calls. */
    QuickAnswer.Parts partsAt(QuickAnswer.Reader reader, double reads, double writes) {
        return new QuickAnswer.Parts(model, search, reader, check, timers, () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE, () -> new QuickAnswer.Pace(reads, writes));
    }

    /** The last prompt the writer was sent. */
    String writerPrompt() {
        String last = null;
        for (String p : model.prompts) if (p.contains("Answer the QUESTION from the SOURCES")) last = p;
        assertNotNull(last, "the writer was asked");
        return last;
    }

    static QuickAnswer.Got got(int rank, String url, String title, String text) { return new QuickAnswer.Got(rank, new QuickAnswer.Hit(url, title), QuickAnswer.Page.read(url, title, text)); }

    static String sha16(String s) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))).substring(0, 16); }

    /**
     * The writer's prompt as dev 0155cc77 wrote it, before its time entered it, the fences' own mark (a process's own) aside: three questions,
     * each at a window of 32,768, 8,192 and 2,048 tokens (the last cuts the pages to fit). One changed on purpose since: the English question's
     * pages cut for the window of 2,048 (the sixth) are cut by the picker that reads a sentence in Latin letters by its pieces (2026-12-03),
     * and now hold the Calder page's "The bridge was opened to traffic on 5 April 1998", which the cut before did not (it was a3d1b8a5bedd2afd).
     */
    static final List<String> PROMPTS_BEFORE = List.of("8019c0b47f668193", "8019c0b47f668193", "8019c0b47f668193", "7330a625d6ce7dc6", "7330a625d6ce7dc6",
            "b252b8ec1f08f875", "160f866f34dec0d8", "495abf19d7f99e11", "6f8d7010d3c00c8b");

    @Test
    void whenTheModelsPaceIsUnknownOrHighTheWriterIsSentWhatItWasSentBefore() throws Exception {
        List<QuickAnswer.Got> brooklyn = new ArrayList<>();
        int r = 0;
        for (Map.Entry<String, String> e : new TreeMap<>(PAGES).entrySet()) brooklyn.add(got(++r, e.getKey(), "Title " + r, e.getValue()));
        List<QuickAnswer.Got> calder = List.of(got(1, "https://example.org/calder", "Calder", PassagesEnglishPinTest.BRIDGE), got(2, "https://example.org/mill", "Mill", PassagesEnglishPinTest.MILL),
                got(3, "https://example.org/canal", "Canal", PassagesEnglishPinTest.CANAL));
        List<QuickAnswer.Got> heron = List.of(got(1, "https://example.org/ja", "白鷺", UnspacedPassagesTest.JA), got(2, "https://example.org/zh", "白鹭", UnspacedPassagesTest.ZH));
        Object[][] cases = {{"When was the Brooklyn Bridge opened?", brooklyn}, {"When was the Calder Strait Bridge opened to traffic?", calder}, {"白鷺海峡大橋はいつ開通しましたか。", heron}};
        int i = 0;
        for (Object[] c : cases) for (int w : new int[]{32768, 8192, 2048}) {
            @SuppressWarnings("unchecked") List<QuickAnswer.Got> pages = (List<QuickAnswer.Got>) c[1];
            for (long readTokens : new long[]{Long.MAX_VALUE, 1_000_000_000L})
                assertEquals(PROMPTS_BEFORE.get(i), sha16(QuickAnswer.writePrompt((String) c[0], pages, w, readTokens).replace(Fence.nonce(), "NONCE")), c[0] + " at " + w + ", " + readTokens);
            i++;
        }
        assertTrue(QuickAnswer.writePrompt("When was the Calder Strait Bridge opened to traffic?", calder, 2048).contains("The bridge was opened to traffic on 5 April 1998"), "the cut holds the answer");
        // a whole call: a pace too high for the time to bind sends the writer what a pace not known does
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.passage = (s, src) -> OPENED;
        JsonNode unknown = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        String before = writerPrompt();
        model.prompts.clear();
        JsonNode fast = ask("When was the Brooklyn Bridge opened?", partsAt(pages(), 10_000_000, 30));
        assertEquals(before, writerPrompt());
        assertEquals(unknown.path("answer"), fast.path("answer"));
        assertEquals(unknown.path("claims"), fast.path("claims"));
    }

    @Test
    void anotherModelsCorrectionOfTheEstimateNeverMovesWhatTheWriterIsSent() throws Exception {
        // another model's answers left the process's estimate at its floor (a library's chat on a stand-in that counts every prompt as 100
        // tokens did, 2026-12-03): this call's model has taught nothing, so its tokens are estimated as they always were
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.passage = (s, src) -> OPENED;
        List<QuickAnswer.Got> long3 = List.of(got(1, "https://example.org/calder", "Calder", PassagesEnglishPinTest.BRIDGE), got(2, "https://example.org/mill", "Mill", PassagesEnglishPinTest.MILL));
        double was = Researcher.tokenScale;
        try {
            Researcher.tokenScale = 1.0;   // whatever an earlier class of this process left it at
            ask("When was the Brooklyn Bridge opened?", partsAt(pages(), 1_000, 30));
            String before = writerPrompt();
            long budget = QuickAnswer.readTokens("When was the Akashi Kaikyo Bridge opened?", 30_000, new QuickAnswer.Pace(1_000, 30));
            String cut = QuickAnswer.writePrompt("When was the Calder Strait Bridge opened to traffic?", long3, 2048);
            Researcher.tokenScale = 0.8;
            assertEquals(cut, QuickAnswer.writePrompt("When was the Calder Strait Bridge opened to traffic?", long3, 2048), "the window's cut, as this call's model counts");
            model.prompts.clear();
            ask("When was the Brooklyn Bridge opened?", partsAt(pages(), 1_000, 30));
            assertEquals(before, writerPrompt());
            assertEquals(budget, QuickAnswer.readTokens("When was the Akashi Kaikyo Bridge opened?", 30_000, new QuickAnswer.Pace(1_000, 30)));
            List<QuickAnswer.Got> calder = List.of(got(1, "https://example.org/calder", "Calder", PassagesEnglishPinTest.BRIDGE), got(2, "https://example.org/mill", "Mill", PassagesEnglishPinTest.MILL),
                    got(3, "https://example.org/canal", "Canal", PassagesEnglishPinTest.CANAL));
            assertEquals(PROMPTS_BEFORE.get(5), sha16(QuickAnswer.writePrompt("When was the Calder Strait Bridge opened to traffic?", calder, 2048).replace(Fence.nonce(), "NONCE")), "the window's cut as before");
        } finally { Researcher.tokenScale = was; }
    }

    @Test
    void aSlowReaderOfATokenDensePageIsSentWhatItCanReadInItsTimeAndTheAnswerStands() throws Exception {
        String ja = "https://encyclopedia.example/shirasagi-bridge";
        QuickAnswer.Reader reader = url -> url.equals(ja) ? QuickAnswer.Page.read(url, "白鷺海峡大橋", UnspacedPassagesTest.JA) : QuickAnswer.Page.not(url, "HTTP 404");
        search.hits = List.of(new QuickAnswer.Hit(ja, "白鷺海峡大橋"));
        model.answer = "白鷺海峡大橋は2003年7月12日に開通した[1]。\n中央支間長は1,870メートルである［1］。";
        model.passage = (s, src) -> "none";
        String q = "白鷺海峡大橋はいつ開通しましたか。中央支間長は何メートルですか。";
        JsonNode whole = ask(q, parts(reader));
        String all = writerPrompt();
        model.prompts.clear();
        // read at a hundred tokens a second and written at thirty, some 50 seconds left on the test's clock: the writer's three fifths is 30
        // seconds, the answer's 400 characters of Japanese (some 380 tokens) take 13 of them, and the 17 left read some 1,700 tokens
        long budget = QuickAnswer.readTokens(q, 50_000, new QuickAnswer.Pace(100, 30));
        assertTrue(budget > 1_500 && budget < 1_900, String.valueOf(budget));
        JsonNode slow = ask(q, partsAt(reader, 100, 30), "seconds", "50");   // the hosted model's ceiling, which this test was written for
        String fit = writerPrompt();
        assertTrue(Researcher.estTokens(fit) < Researcher.estTokens(all), Researcher.estTokens(fit) + " tokens against " + Researcher.estTokens(all));
        assertTrue(Researcher.estTokens(fit) <= budget + 1_500, "what it can read in its time, give or take the last window the picker takes: " + Researcher.estTokens(fit));
        assertTrue(fit.contains("白鷺海峡大橋は2003年7月12日に開通した。") && fit.contains("中央支間長は1,870メートルである。"), "the passages that answer the question are what the cut keeps");
        assertEquals(whole.path("answer").asText(), slow.path("answer").asText(), "the answer is written");
        assertEquals(2, slow.path("claims").size());
        for (JsonNode c : slow.path("claims")) {
            assertEquals("supported", c.path("check").asText(), c.toString());
            assertTrue(!c.path("quote").asText().isEmpty() && UnspacedPassagesTest.JA.contains(c.path("quote").asText()), "its passage, from the whole page: " + c);
        }
    }

    @Test
    void theWritersTimeKeepsRoomForTheAnswerAndTheCheck() {
        QuickAnswer.Pace fast = new QuickAnswer.Pace(1_000, 30);
        assertEquals(Long.MAX_VALUE, QuickAnswer.readTokens("When was it opened?", 30_000, new QuickAnswer.Pace(0, 30)), "no reading pace: the window alone");
        assertEquals(Long.MAX_VALUE, QuickAnswer.readTokens("When was it opened?", 30_000, null));
        // English: three fifths of 30 seconds is 18; its answer of some 100 tokens at 30 a second takes 3.3; the rest reads 14,700 tokens
        assertEquals(14_700, QuickAnswer.readTokens("When was the Akashi Kaikyo Bridge opened?", 30_000, fast), 300);
        // Japanese, the same pace: the answer is some 400 tokens, 13 seconds of the 18, and leaves the reading 5 seconds
        long ja = QuickAnswer.readTokens("明石海峡大橋はいつ開通しましたか。", 30_000, fast);
        assertTrue(ja > 4_000 && ja < 6_500, String.valueOf(ja));
        // with no writing pace shown, twenty tokens a second
        assertTrue(QuickAnswer.readTokens("明石海峡大橋はいつ開通しましたか。", 30_000, new QuickAnswer.Pace(1_000, 0)) < ja);
        // no time left for reading: nothing more than the pages' floor
        assertEquals(0, QuickAnswer.readTokens("明石海峡大橋はいつ開通しましたか。", 10_000, fast));
    }

    @Test
    void thePaceTheCallsOwnCallsShowIsWhatTheWriterIsPlannedBy() throws Exception {
        // a model server of the test's own that the page check asks, each answer reading 3,000 tokens: the call's own calls show a pace
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            try (x) {
                x.getRequestBody().readAllBytes();
                String out = x.getRequestURI().getPath().endsWith("/chat/completions")
                        ? "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"no\"}}],\"usage\":{\"prompt_tokens\":3000,\"completion_tokens\":1}}" : "{}";
                byte[] b = out.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            }
        });
        server.start();
        try {
            Map<String, String> pages = Map.of("https://example.org/calder", PassagesEnglishPinTest.BRIDGE, "https://example.org/canal", PassagesEnglishPinTest.CANAL);
            QuickAnswer.Reader reader = url -> pages.containsKey(url) ? QuickAnswer.Page.read(url, "Title", pages.get(url)) : QuickAnswer.Page.not(url, "HTTP 404");
            search.hits = List.of(new QuickAnswer.Hit("https://example.org/calder", "Calder"), new QuickAnswer.Hit("https://example.org/canal", "Canal"));
            model.answer = "The bridge was opened to traffic on 5 April 1998 [1].";
            model.passage = (s, src) -> "The bridge was opened to traffic on 5 April 1998";
            String q = "When was the Calder Strait Bridge opened to traffic?";
            DriveClient judge = new DriveClient("http://127.0.0.1:" + server.getAddress().getPort(), "stand-in");
            ArrayNode asked = M.createArrayNode(); asked.addObject().put("role", "user").put("content", "Is this page about gears? Answer yes or no.");
            // the page check asks the model twice a page, and takes the test's clock to five seconds before the ceiling
            for (boolean asks : List.of(false, true)) {
                model.prompts.clear();
                QuickAnswer.Checker checking = page -> {
                    if (asks) { judge.classify(asked, 4); judge.classify(asked, 4); }
                    clock.addAndGet(22_500);
                    return null;
                };
                ask(q, new QuickAnswer.Parts(model, search, reader, checking, timers, () -> clock.addAndGet(5), new Semaphore(2), x -> ContentOffer.Harm.NONE), "seconds", "50");
                String prompt = writerPrompt();
                if (!asks) assertTrue(prompt.contains("The ferry services across the strait") || prompt.length() > 8_000, "no pace shown: the window alone, the pages whole");
                else assertTrue(Researcher.estTokens(prompt) < 1_500, "a pace shown and five seconds left, the answer's own three of them and more: the pages at their floor, " + Researcher.estTokens(prompt));
            }
        } finally { server.stop(0); }
    }

    @Test
    void aSlowReaderOfEnglishPagesIsSentWhatItCanReadInItsTime() throws Exception {
        Map<String, String> pages = Map.of("https://example.org/calder", PassagesEnglishPinTest.BRIDGE, "https://example.org/mill", PassagesEnglishPinTest.MILL, "https://example.org/canal", PassagesEnglishPinTest.CANAL);
        QuickAnswer.Reader reader = url -> pages.containsKey(url) ? QuickAnswer.Page.read(url, "Title", pages.get(url)) : QuickAnswer.Page.not(url, "HTTP 404");
        search.hits = List.of(new QuickAnswer.Hit("https://example.org/calder", "Calder"), new QuickAnswer.Hit("https://example.org/mill", "Mill"), new QuickAnswer.Hit("https://example.org/canal", "Canal"));
        model.answer = "The bridge was opened to traffic on 5 April 1998 [1].";
        model.passage = (s, src) -> "The bridge was opened to traffic on 5 April 1998";
        String q = "When was the Calder Strait Bridge opened to traffic?";
        JsonNode whole = ask(q, parts(reader));
        String all = writerPrompt();
        model.prompts.clear();
        // read at sixty tokens a second and written at thirty: the writer's 30 seconds less the answer's 400 characters of English (a hundred
        // tokens, 3 seconds) read some 1,600 tokens
        assertEquals(1_600, QuickAnswer.readTokens(q, 50_000, new QuickAnswer.Pace(60, 30)), 30);
        JsonNode slow = ask(q, partsAt(reader, 60, 30), "seconds", "50");   // the hosted model's ceiling, which this test was written for
        String fit = writerPrompt();
        assertTrue(Researcher.estTokens(fit) < Researcher.estTokens(all), Researcher.estTokens(fit) + " tokens against " + Researcher.estTokens(all));
        assertEquals(whole.path("answer").asText(), slow.path("answer").asText(), "the answer is written");
        JsonNode c = slow.path("claims").get(0);
        assertEquals("supported", c.path("check").asText(), c.toString());
        assertEquals("The bridge was opened to traffic on 5 April 1998", c.path("quote").asText(), "its passage, from the whole page");
    }

    // ---- the ceiling: by the model's kind, a set value, one call's own (2026-12-03) ----

    @Test
    void theCeilingIsFiftySecondsOnAHostedModelAndNinetyOnAnyOtherUnlessSet() throws Exception {
        // on the 27B of one card a Japanese answer was written in time and the 50 seconds ran out before any statement was checked
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");   // a model server of the person's own
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        Config.set("RESEARCHZOSHO_DRIVE", "https://openrouter.ai/api/v1");
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        // hosted as the program tells a hosted model from one's own for the check's pace (CiteCheck.hosted), which a model entry's own word leaves out
        Config.set("RESEARCHZOSHO_DRIVE", "bedrock");
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertEquals(List.of(90_000L, 50_000L, 50_000L), ceilings);
        // a set value wins on either kind
        Config.set(QuickAnswer.SECONDS, "30");
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertEquals(List.of(90_000L, 50_000L, 50_000L, 30_000L, 30_000L), ceilings);
    }

    @Test
    void oneCallsOwnSecondsAreItsCeilingFromFiveToThreeHundredAndChangeOnlyThatCall() throws Exception {
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");
        Config.set(QuickAnswer.SECONDS, "30");
        ask("When was the Brooklyn Bridge opened?", parts(pages()), "seconds", "120");
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        ask("When was the Brooklyn Bridge opened?", parts(pages()), "seconds", "5");
        ask("When was the Brooklyn Bridge opened?", parts(pages()), "seconds", "300");
        assertEquals(List.of(120_000L, 30_000L, 5_000L, 300_000L), ceilings, "the call's own seconds over the setting, and the next call the library's again");
        // outside the bounds, or no number: refused before anything is searched or spent, in a sentence that says the bounds
        int searched = search.asked.size(), lines = Spend.lines(store).size();
        for (String bad : List.of("4", "301", "0", "-1", "soon", "true")) {
            ProtocolError e = assertThrows(ProtocolError.class, () -> ask("When was the Brooklyn Bridge opened?", parts(pages()), "seconds", bad), bad);
            assertEquals("invalid_args", e.code, bad);
            assertEquals("seconds is a number from 5 to 300: the most seconds the answer may take. Without it, the setting quick.seconds stands, else 50 seconds on a hosted model and 90 on any other.", e.getMessage());
        }
        assertEquals(searched, search.asked.size(), "nothing was searched");
        assertEquals(lines, Spend.lines(store).size(), "nothing went on the ledger");
        assertEquals(4, ceilings.size(), "no parts were made for a refused call");
        // the keeper's own setting holds to the same range: a program that waits for an answer waits by it
        Config.set(QuickAnswer.SECONDS, "900");
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        Config.set(QuickAnswer.SECONDS, "1");
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertEquals(List.of(300_000L, 5_000L), ceilings.subList(4, 6), "a setting above 300 seconds is 300, one below 5 is 5");
    }

    @Test
    void theWritersShareOfTheTimeIsTheCeilingInForcesShare() throws Exception {
        Config.set("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:8080");
        Map<String, String> pages = Map.of("https://example.org/calder", PassagesEnglishPinTest.BRIDGE, "https://example.org/mill", PassagesEnglishPinTest.MILL, "https://example.org/canal", PassagesEnglishPinTest.CANAL);
        QuickAnswer.Reader reader = url -> pages.containsKey(url) ? QuickAnswer.Page.read(url, "Title", pages.get(url)) : QuickAnswer.Page.not(url, "HTTP 404");
        search.hits = List.of(new QuickAnswer.Hit("https://example.org/calder", "Calder"), new QuickAnswer.Hit("https://example.org/mill", "Mill"), new QuickAnswer.Hit("https://example.org/canal", "Canal"));
        model.answer = "The bridge was opened to traffic on 5 April 1998 [1].";
        model.passage = (s, src) -> "The bridge was opened to traffic on 5 April 1998";
        String q = "When was the Calder Strait Bridge opened to traffic?";
        ask(q, parts(reader));
        int whole = Researcher.estTokens(writerPrompt());
        // read at sixty tokens a second and written at thirty: three fifths of each ceiling, less the answer's three seconds, read
        Map<String, Integer> sent = new LinkedHashMap<>();
        for (String seconds : List.of("30", "50", "")) {
            model.prompts.clear();
            if (seconds.isEmpty()) ask(q, partsAt(reader, 60, 30)); else ask(q, partsAt(reader, 60, 30), "seconds", seconds);
            sent.put(seconds.isEmpty() ? "the local default" : seconds, Researcher.estTokens(writerPrompt()));
        }
        assertTrue(sent.get("30") < sent.get("50"), "30 seconds read less than 50: " + sent);
        assertEquals(whole, (int) sent.get("the local default"), "90 seconds read the pages whole, which 50 cut: " + sent);
        assertTrue(sent.get("50") < whole, sent.toString());
        assertEquals(List.of(90_000L, 30_000L, 50_000L, 90_000L), ceilings);
    }

    @Test
    void underAnAccountServiceACallIsHeldToTheMinutesOneJobMayRunThere() throws Exception {
        // the service's limit on one job (job_minutes, or a spending plug-in's ceiling_minutes) comes with the use; its watch reads jobs only
        CountDownLatch ended = new CountDownLatch(2);
        // each use has a name of its own: named by the latch's count, the second use was named as the first whenever the first's end had not
        // reached the stand-in yet (the library tells ends on a thread of its own), and two ends of one use are one end (2026-12-03)
        AtomicInteger started = new AtomicInteger();
        HttpServer service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext(Uses.START, x -> answer(x, "{\"state\":\"open\",\"use\":\"u_quick" + started.incrementAndGet() + "\",\"ceiling_dollars\":-1,\"ceiling_minutes\":1}"));
        service.createContext(Uses.END, x -> { answer(x, "{\"closed\":true}"); ended.countDown(); });
        service.start();
        String was = ServiceAccess.service;
        Hosted.begin(store);
        ServiceAccess.service = "http://127.0.0.1:" + service.getAddress().getPort();
        Vouching.CURRENT.set("a statement of the test's own");
        try {
            ask("When was the Brooklyn Bridge opened?", parts(pages()), "seconds", "300");
            ask("When was the Brooklyn Bridge opened?", parts(pages()), "seconds", "20");
            assertEquals(List.of(60_000L, 20_000L), ceilings, "one minute, the job's, over the 300 seconds asked; 20 asked, 20 given");
            assertTrue(ended.await(BOUND_SECONDS, TimeUnit.SECONDS), "both uses were told ended to their service");
        } finally {
            Vouching.CURRENT.remove();
            ServiceAccess.service = was;
            Hosted.end(store);
            service.stop(0);
        }
    }

    static void answer(HttpExchange x, String json) throws IOException {
        try (x) {
            x.getRequestBody().readAllBytes();
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
        }
    }

    @Test
    void aStatementItsSourceDoesNotSupportIsLeftOutAndListedAsUnsupported() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nIt was the first bridge ever built across any river in America [2].";
        model.verdict = (s, src) -> s.contains("first bridge") ? "unsupported" : "supported";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText());
        JsonNode c = claim(r, "It was the first bridge");
        assertEquals("unsupported", c.path("check").asText());
        assertFalse(c.has("quote"), "no passage for a statement that did not stand");
        assertEquals(1, r.path("checked").path("unsupported").asInt());
        assertEquals(1, r.path("checked").path("supported").asInt());
        assertTrue(model.quoted.get() >= 1, "the judge's no was read a second time for a passage, as a report's is");
    }

    @Test
    void aFigureTheCitedPageDoesNotHoldIsCaughtByTheMechanicalCheckWithNoCallToTheJudge() throws Exception {
        model.answer = "The bridge's main span is 1,800 feet long [1].";
        model.verdict = (s, src) -> "supported";   // a judge that would have let it through
        JsonNode r = ask("How long is the Brooklyn Bridge's main span?", parts(pages()));
        JsonNode c = claim(r, "The bridge's main span");
        assertEquals("unsupported", c.path("check").asText(), r.toString());
        assertTrue(c.path("why").asText().contains("1800 feet"), c.toString());
        assertEquals("", r.path("answer").asText());
        assertEquals(0, model.judged.get(), "the mechanical check settled it: no judge");
        assertEquals(0, model.quoted.get());
    }

    @Test
    void aPassageTheModelMadeUpIsNeverGiven() throws Exception {
        model.answer = "The bridge links Manhattan and Brooklyn across the river [2].";
        model.verdict = (s, src) -> "supported";
        model.passage = (s, src) -> "The bridge was painted bright green by the city in the spring";   // in no page
        JsonNode r = ask("What does the Brooklyn Bridge connect?", parts(pages()));
        JsonNode c = claim(r, "The bridge links");
        assertEquals("supported", c.path("check").asText(), "a judge's yes stands without a passage, as in a report");
        assertFalse(c.has("quote"), "a passage the page does not hold word for word is never given: " + c);
        assertFalse(c.has("quote_source"));
        assertTrue(model.quoted.get() >= 1, "the passage was asked for");
        // and against a judge's no, a made-up passage overrules nothing
        model.verdict = (s, src) -> "unsupported";
        JsonNode r2 = ask("What does the Brooklyn Bridge connect?", parts(pages()));
        assertEquals("unsupported", claim(r2, "The bridge links").path("check").asText());
        assertEquals("", r2.path("answer").asText());
    }

    @Test
    void aStatementCitingTwoSourcesStandsWhenTheSecondHoldsIt() throws Exception {
        model.answer = "Traffic crosses the East River on the Brooklyn Bridge [1][2].";
        model.verdict = (s, src) -> src.contains("carries traffic") ? "supported" : "unsupported";
        model.passage = (s, src) -> src.contains("carries traffic") ? "The Brooklyn Bridge carries traffic between Manhattan and Brooklyn over the East River" : "none";
        JsonNode r = ask("Which river does the Brooklyn Bridge cross?", parts(pages()));
        JsonNode c = claim(r, "Traffic crosses");
        assertEquals("supported", c.path("check").asText(), r.toString());
        assertEquals(2, c.path("quote_source").asInt(), "the passage is the second source's: " + c);
        assertEquals(List.of(1, 2), List.of(c.path("sources").get(0).asInt(), c.path("sources").get(1).asInt()));
        assertTrue(r.path("answer").asText().contains("Traffic crosses the East River"));
    }

    @Test
    void aLineWithNoSourceNumberIsUncitedAndOutOfTheAnswerAndOpenLinesLandInOpen() throws Exception {
        model.answer = "- The Brooklyn Bridge opened on May 24, 1883 [1].\n- The bridge is loved by every New Yorker.\nOpen: the sources disagree on what the bridge cost [3].";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        JsonNode c = claim(r, "The bridge is loved");
        assertEquals("uncited", c.path("check").asText());
        assertEquals(0, c.path("sources").size());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText());
        assertEquals(1, r.path("open").size());
        assertEquals("the sources disagree on what the bridge cost [3].", r.path("open").get(0).asText());
        assertEquals(2, r.path("checked").path("claims").asInt(), "an open line is no statement");
        assertEquals(1, r.path("checked").path("uncited").asInt());
    }

    // ---- 7 to 9: time ----

    @Test
    void theBestRankedPageIsUsedThoughItComesBackLastAndAWalledPageIsPassedOver() throws Exception {
        String first = "https://first.example/bridge", walled = "https://walled.example/page", b = "https://one.example/b", c = "https://two.example/c";
        CountDownLatch othersFetched = new CountDownLatch(3);
        AtomicInteger bound = new AtomicInteger();
        PageCheck.useGetter((url, timeout, lists) -> {
            // the best-ranked page comes back last: only after the three others were fetched
            if (url.equals(first) && !othersFetched.await(BOUND_SECONDS, TimeUnit.SECONDS)) bound.incrementAndGet();
            if (!url.equals(first)) othersFetched.countDown();
            if (url.equals(walled)) return new Fetch.Result(url, 200, "<html><head><title>Just a moment...</title></head><body>Checking your browser before you reach the page.</body></html>".getBytes(StandardCharsets.UTF_8), "text/html");
            String body = url.equals(c) ? PAGES.get(RIVER) : PAGES.get(BRIDGE);
            return new Fetch.Result(url, 200, ("<html><head><title>Page " + url + "</title></head><body><p>" + body + "</p></body></html>").getBytes(StandardCharsets.UTF_8), "text/html");
        });
        // the library's own reader and page check, their fetch standing in: the wall detection and the page check are the real ones, the
        // page check's model says no to every question and names the page it was asked about
        List<String> checkedHosts = new CopyOnWriteArrayList<>();
        ContentPolicy policy = ContentPolicy.run(List.of(), new ContentJudge(null, m -> {
            String line = m.get(0).path("content").asText().lines().findFirst().orElse("");
            String host = line.substring(line.lastIndexOf('(') + 1, line.lastIndexOf(')'));
            if (!checkedHosts.contains(host)) checkedHosts.add(host);
            return "no";
        }), store);
        Semaphore slots = new Semaphore(2);
        String question = "When was the Brooklyn Bridge opened?";
        search.hits = List.of(new QuickAnswer.Hit(first, "first"), new QuickAnswer.Hit(walled, "walled"), new QuickAnswer.Hit(b, "b"), new QuickAnswer.Hit(c, "c"));
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        QuickAnswer.Parts p = new QuickAnswer.Parts(model, search, QuickAnswer.liveReader(question, policy, 8000), QuickAnswer.liveChecker(question, policy, slots, new AtomicReference<>()),
                timers, () -> clock.addAndGet(5), slots, q -> ContentOffer.Harm.NONE);
        JsonNode r = ask(question, p, "sources", "2");
        assertEquals(0, bound.get(), "the instrument: the best-ranked page did wait for the others");
        assertEquals(List.of(first, b), urls(r), "the first two readable pages by rank, the wall passed over: " + r);
        assertEquals(Set.of("first.example", "one.example"), Set.copyOf(checkedHosts), "two pages wanted, the first two by rank checked, side by side; never the third");
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText());
        assertEquals(4, r.path("spent").path("pages").asInt(), "four pages asked for at once: the two wanted and more");
        assertTrue(r.path("took_ms").has("page_check"));
    }

    @Test
    void aPageThatComesBackAfterTheFetchWindowIsNotWaitedFor() throws Exception {
        String slow = "https://slow.example/bridge", b = "https://one.example/b", c = "https://two.example/c";
        CountDownLatch never = new CountDownLatch(1);   // never counted down: the best-ranked page does not come back in time
        AtomicInteger waitedOn = new AtomicInteger();
        QuickAnswer.Reader reader = url -> {
            if (url.equals(slow)) {
                try { if (!never.await(BOUND_SECONDS, TimeUnit.SECONDS)) waitedOn.incrementAndGet(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("ended"); }
            }
            return QuickAnswer.Page.read(url, "Title of " + url, PAGES.get(BRIDGE));
        };
        search.hits = List.of(new QuickAnswer.Hit(slow, "slow"), new QuickAnswer.Hit(b, "b"), new QuickAnswer.Hit(c, "c"));
        timers.of("fetch").complete(null);   // the fetch window has passed
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(reader), "sources", "2");
        assertEquals(0, waitedOn.get(), "the answer did not wait for a page past the window");
        assertEquals(List.of(b, c), urls(r), r.toString());
        assertEquals(Set.of(b, c), Set.copyOf(checked), "a page past the window is not checked");
        assertEquals(2, checked.size());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText());
    }

    @Test
    void aPageThePageCheckLeavesOutIsReplacedByTheNextByRank() throws Exception {
        String a = "https://a.example/1", b = "https://b.example/2", c = "https://c.example/3", d = "https://d.example/4";
        search.hits = List.of(new QuickAnswer.Hit(a, "a"), new QuickAnswer.Hit(b, "b"), new QuickAnswer.Hit(c, "c"), new QuickAnswer.Hit(d, "d"));
        leftOut.add(b);
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(url -> QuickAnswer.Page.read(url, "Title of " + url, PAGES.get(BRIDGE))), "sources", "2");
        assertEquals(List.of(a, c), urls(r), r.toString());
        assertEquals(Set.of(a, b, c), Set.copyOf(checked), "the two wanted, then the next by rank for the one left out; never the fourth");
        assertEquals(3, checked.size());
    }

    static List<String> urls(JsonNode r) { List<String> out = new ArrayList<>(); for (JsonNode s : r.path("sources")) out.add(s.path("url").asText()); return out; }

    @Test
    void atTheCeilingTheResultGoesOutWithTheUncheckedStatementsNotChecked() throws Exception {
        model.answer = "The bridge is admired by visitors from many countries [1].\nThe river below it is a tidal estuary [2].";
        CountDownLatch never = new CountDownLatch(1);
        model.beforeJudge = () -> {   // the time runs out while the judge reads: the test's own timer, then a judge that never answers
            timers.of("ceiling").complete(null);
            try { never.await(BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("ended"); }
        };
        JsonNode r = ask("What is the Brooklyn Bridge?", parts(pages()));
        assertEquals("", r.path("answer").asText(), "nothing was checked: nothing stands");
        assertEquals(2, r.path("checked").path("not_checked").asInt(), r.toString());
        for (JsonNode c : r.path("claims")) assertEquals("not_checked", c.path("check").asText());
        assertTrue(r.path("took_ms").has("check"));
    }

    @Test
    void aLateQueryProposalIsLeftOutAndTheQuestionsOwnSearchStillGivesAnAnswer() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        AtomicInteger waitedOn = new AtomicInteger();
        model.beforeProposal = () -> {   // the proposal comes only after the bound: a working answer has gone on without it long before
            try { if (!never.await(BOUND_SECONDS, TimeUnit.SECONDS)) waitedOn.incrementAndGet(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("ended"); }
        };
        model.proposal = "Brooklyn Bridge opening 1883\nBrooklyn Bridge history";
        timers.of("propose").complete(null);   // its limit has passed
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertEquals(0, waitedOn.get(), "the answer did not wait for the late proposal");
        assertEquals(List.of("When was the Brooklyn Bridge opened?"), search.asked, "only the question's own search");
        assertEquals(1, r.path("spent").path("searches").asInt());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText());

        // in time, its queries are searched beside the question: three searches at most
        Model m2 = new Model();
        m2.proposal = "1. Brooklyn Bridge opening 1883\n2. Brooklyn Bridge history\n3. a third query that is never searched";
        m2.answer = model.answer;
        Searches s2 = new Searches();
        JsonNode r2 = ask("When was the Brooklyn Bridge opened?", new QuickAnswer.Parts(m2, s2, pages(), check, new Timers(), () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE));
        assertEquals(Set.of("When was the Brooklyn Bridge opened?", "Brooklyn Bridge opening 1883", "Brooklyn Bridge history"), Set.copyOf(s2.asked));
        assertEquals(3, r2.path("spent").path("searches").asInt());
        assertEquals(3, r2.path("sources").size(), "one address once, whichever search gave it");
    }

    // ---- 10 to 14 ----

    @Test
    void pageTextReachesTheModelOnlyInsideTheFence() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nThe bridge carries traffic over the East River [2].";
        model.verdict = (s, src) -> "supported";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertTrue(r.path("answer").asText().length() > 0);
        String open = Fence.open("SOURCE TEXT"), close = Fence.close("SOURCE TEXT");
        List<String> outside = new ArrayList<>();
        int seen = 0;
        for (String p : model.prompts) {
            // the prompt with every fenced block taken out: no page's words, nor its title, may be left
            String unfenced = p.replaceAll("(?s)" + Pattern.quote(open) + ".*?" + Pattern.quote(close), "");
            for (String word : List.of("ZEBRAQUARTZ", "hybrid cable-stayed", "saltwater tidal estuary", "Title of encyclopedia.example")) {
                if (p.contains(word)) seen++;
                if (unfenced.contains(word)) outside.add(word + " in: " + p.substring(0, Math.min(120, p.length())));
            }
        }
        assertTrue(seen > 0, "the instrument: the page's words did reach the model");
        assertEquals(List.of(), outside);
    }

    @Test
    void theResultsFieldNamesAndVerdictWordsArePinned() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nIt was the first bridge ever built across any river in America [2].\nThe bridge is loved by every New Yorker.\nOpen: the cost is disputed [3].";
        model.verdict = (s, src) -> "unsupported";
        model.passage = (s, src) -> "The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        List<String> top = new ArrayList<>(); r.fieldNames().forEachRemaining(top::add);
        assertEquals(List.of("library_id", "library_name", "contract", "shape", "question", "answer", "claims", "sources", "open", "checked", "deeper", "spent", "took_ms"), top, r.toString());
        assertEquals(1, r.path("shape").asInt());
        Set<String> claimFields = new TreeSet<>();
        for (JsonNode c : r.path("claims")) c.fieldNames().forEachRemaining(claimFields::add);
        assertTrue(Set.of("text", "sources", "check", "quote", "quote_source", "why").containsAll(claimFields), claimFields.toString());
        assertTrue(claimFields.containsAll(Set.of("text", "sources", "check", "quote", "quote_source")), claimFields.toString());
        assertEquals(List.of("n", "url", "title"), names(r.path("sources").get(0)));
        assertEquals(List.of("claims", "supported", "unsupported", "cannot_tell", "uncited", "not_checked"), names(r.path("checked")));
        assertEquals(List.of("usd", "searches", "pages", "model_calls", "tokens_in", "tokens_out"), names(r.path("spent")));
        assertEquals(List.of("total", "search", "read", "page_check", "write", "check"), names(r.path("took_ms")));
        assertEquals("library_research", r.path("deeper").path("tool").asText());
        assertEquals("When was the Brooklyn Bridge opened?", r.path("deeper").path("arguments").path("question").asText());
        assertTrue(Set.of("tool", "arguments", "about_minutes", "about_usd", "said").containsAll(names(r.path("deeper"))), names(r.path("deeper")).toString());
        assertEquals(List.of("supported", "unsupported", "cannot_tell", "uncited", "not_checked"), ClaimCheck.CHECKS);
        Set<String> words = new TreeSet<>();
        for (JsonNode c : r.path("claims")) words.add(c.path("check").asText());
        assertEquals(Set.of("supported", "unsupported", "uncited"), words);
    }

    static List<String> names(JsonNode n) { List<String> out = new ArrayList<>(); n.fieldNames().forEachRemaining(out::add); return out; }

    @Test
    void nothingIsShelvedByACall() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nOpen: the cost is disputed [3].";
        store.identity();   // the library's own name and id, which any first answer of the protocol writes once
        Map<String, String> before = files(store.root());
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertTrue(r.path("answer").asText().length() > 0);
        Map<String, String> after = files(store.root());
        Set<String> changed = new TreeSet<>();
        for (String k : after.keySet()) if (!after.get(k).equals(before.get(k))) changed.add(k);
        for (String k : before.keySet()) if (!after.containsKey(k)) changed.add(k);
        // the ledger's line and the circulation log's, which every call writes; no page, report, claim or open question
        assertEquals(Set.of("catalog/spend.jsonl", "catalog/circulation.log"), changed);
    }

    /** Every file of the library, by its path inside it, with a digest of its bytes. */
    static Map<String, String> files(Path root) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> all = Files.walk(root)) {
            for (Path p : (Iterable<Path>) all.filter(Files::isRegularFile)::iterator)
                out.put(root.relativize(p).toString().replace('\\', '/'), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))));
        }
        return out;
    }

    @Test
    void aCappedModelStartsNothingAndAnswersWithTheLibrarysSentence() throws Exception {
        ModelEntries.Entry paid = ModelEntries.put("paid", "http://127.0.0.1:1", "stand-in-paid", "3/15", null, "0.05", null);
        Spend.record(store, "J-0001", "", paid, new long[]{1000, 0, 100}, 1.00, 1, "filed", "research");
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()), "model", "paid");
        assertEquals("The model paid has spent $1.00 this month against its cap of $0.05. Nothing was started. Raise the cap (researchzosho models set paid --cap <dollars>) or ask again with another model.", r.path("said").asText(), r.toString());
        assertEquals("", r.path("answer").asText());
        assertEquals(List.of(), model.prompts, "no model was asked");
        assertEquals(List.of(), search.asked, "nothing was searched");

        // a refusal while the call goes (a cap reached by another's spending, the provider's credit gone) is said as the library says it
        String said = "This work was stopped: the cap of the model is reached.";
        model.beforeWrite = () -> { throw new Gated.Refused(said, null, Gated.Refused.CAP); };
        JsonNode r2 = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        assertEquals(said, r2.path("said").asText(), r2.toString());
        assertEquals("", r2.path("answer").asText());
    }

    @Test
    void theCallPutsOneLineOfItsOwnKindOnTheLedgerAndSpentIsWhatItHolds() throws Exception {
        ModelEntries.put("priced", "http://127.0.0.1:1", "stand-in", "3/15", null, null, null);
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nIt was the first bridge ever built across any river in America [2].";
        model.verdict = (s, src) -> "unsupported";
        int linesBefore = Spend.lines(store).size();
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()), "model", "priced");
        List<JsonNode> lines = Spend.lines(store);
        assertEquals(linesBefore + 1, lines.size(), "one line for the call: " + lines);
        JsonNode line = lines.get(lines.size() - 1);
        assertEquals("answer", line.path("kind").asText());
        assertEquals("answer", line.path("for").asText());
        assertEquals("priced", line.path("entry").asText());
        int calls = model.prompts.size();
        assertEquals(1000L * calls, line.path("prompt").asLong(), "every call, from every thread of the call, is on its line");
        assertTrue(line.path("cost").asDouble() > 0);
        assertEquals(line.path("cost").asDouble(), r.path("spent").path("usd").asDouble(), 1e-9, "spent.usd is what the line holds");
        assertEquals(calls, r.path("spent").path("model_calls").asInt());
        assertEquals(line.path("prompt").asLong(), r.path("spent").path("tokens_in").asLong(), "the tokens in are the line's");
        assertEquals(line.path("completion").asLong(), r.path("spent").path("tokens_out").asLong(), "the tokens out are the line's");
        assertEquals(100L * calls, r.path("spent").path("tokens_out").asLong());
        boolean shown = false;
        for (JsonNode u : Spend.summary(store).path("uses")) if (u.path("for").asText().equals("answer")) shown = true;
        assertTrue(shown, "the spend summary shows the quick answers as a use of their own");
    }

    @Test
    void aQuestionThatReadsAsAPersonAskingAboutHarmingThemselvesStartsNothingUntilTheyLetItIn() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        QuickAnswer.Parts sure = new QuickAnswer.Parts(model, search, pages(), check, timers, () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.SURE);
        ProtocolError e = assertThrows(ProtocolError.class, () -> ask("When was the Brooklyn Bridge opened?", sure));
        assertEquals(ProtocolError.CONFIRM, e.code, "as library_research answers a program: the help, and the person's yes to ask for");
        assertEquals(List.of(), search.asked, "nothing was searched");
        // the person's yes, as research takes it: the call goes on
        ObjectNode a = M.createObjectNode(); a.put("question", "When was the Brooklyn Bridge opened?"); a.putArray("allow").add("self-harm");
        JsonNode r = new LibraryProtocol(store).quick(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (en, q, l) -> sure);
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText());
        // a judge that could not tell: the help is given with the answer, as beside a research run
        QuickAnswer.Parts unsure = new QuickAnswer.Parts(model, new Searches(), pages(), check, new Timers(), () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.UNSURE);
        JsonNode r2 = ask("When was the Brooklyn Bridge opened?", unsure);
        assertTrue(r2.path("help").path("text").asText().length() > 0, r2.toString());
    }

    @Test
    void theCommandSaysHowItIsUsedAndWhatSourcesTakesWithNothingSearched() throws Exception {
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        Config.set("RESEARCHZOSHO_LIBRARY", store.root().toString());
        try {
            String[] none = cli("quick");
            assertEquals("2", none[0]);
            assertTrue(none[2].startsWith("usage: researchzosho quick"), none[2]);
            String[] nine = cli("quick", "How tall is Mount Fuji?", "--sources", "9");
            assertEquals("1", nine[0]);
            assertTrue(nine[2].contains("sources is a number from 1 to 8"), nine[2]);
            String[] odd = cli("quick", "How tall is Mount Fuji?", "--deep");
            assertEquals("2", odd[0]);
            assertTrue(odd[2].startsWith("There is no option --deep for quick."), odd[2]);
            assertTrue(none[2].contains("--seconds N gives this answer up to N seconds (5 to 300)"), none[2]);
            String[] bare = cli("quick", "How tall is Mount Fuji?", "--seconds");
            assertEquals("2", bare[0]);
            assertTrue(bare[2].startsWith("--seconds needs a number of seconds, 5 to 300, for example --seconds 120"), bare[2]);
            String[] long5 = cli("quick", "How tall is Mount Fuji?", "--seconds", "301");
            assertEquals("1", long5[0]);
            assertTrue(long5[2].contains("seconds is a number from 5 to 300"), "the library's own sentence: " + long5[2]);
        } finally { Config.invalidate(); }
    }

    @Test
    void theCommandsSecondsAreTheCallsOwnAndAConnectedCallGivenAllOfThemIsWaitedFor() throws Exception {
        List<JsonNode> sent = new CopyOnWriteArrayList<>();
        Remote.Caller caller = new Remote.Caller() {
            @Override public JsonNode post(String route, ObjectNode body) { sent.add(body.deepCopy().put("route", route)); return M.createObjectNode().put("shape", 1); }
            @Override public JsonNode get(String routeAndQuery) { throw new UnsupportedOperationException(routeAndQuery); }
        };
        PrintStream quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertEquals(0, Remote.quick(new String[]{"researchzosho", "quick", "How", "tall", "--seconds", "120", "--json"}, quiet, quiet, caller));
        assertEquals(0, Remote.verify(new String[]{"researchzosho", "verify", "-", "--seconds", "200", "--json"}, quiet, quiet, caller,
                new ByteArrayInputStream("It opened in 1883 [1].\n\n[1] https://example.org/a\n".getBytes(StandardCharsets.UTF_8))));
        assertEquals(0, Remote.quick(new String[]{"researchzosho", "quick", "How tall", "--json"}, quiet, quiet, caller));
        assertEquals(List.of("quick 120", "verify 200", "quick -1"), sent.stream().map(b -> b.path("route").asText() + " " + b.path("seconds").asInt(-1)).toList());
        // connected to a library elsewhere, a quick answer or a draft check is waited for five minutes past the most seconds one may ask for
        assertEquals(Duration.ofSeconds(QuickAnswer.MOST_SECONDS + 300), Remote.waitFor("quick"));
        assertEquals(Remote.waitFor("quick"), Remote.waitFor("verify"));
        assertEquals(Duration.ofMinutes(5), Remote.waitFor("research"), "every other call as before");
    }

    @Test
    void programsAndAgentsGiveSecondsInTheToolsOwnArguments() {
        Set<String> taking = new TreeSet<>();
        for (JsonNode t : McpServer.allTools())
            if (t.path("inputSchema").path("properties").path("seconds").path("type").asText().equals("integer")) taking.add(t.path("name").asText());
        assertTrue(taking.containsAll(Set.of("library_quick", "library_verify")), taking.toString());
    }

    @Test
    void connectedToALibraryElsewhereTheCommandIsThatLibrarysQuickAnswer() throws Exception {
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        Patrons.setDefault(store, Patrons.Level.deny);
        Patrons.set(store, "did:key:me", "Me", Patrons.Level.write);
        String token = Patrons.issueToken(store, "did:key:me");
        // the library elsewhere: its daemon, with no model and no search server answering (the suite's closed ports), so its own
        // quick answer finds no page and says so in its own sentence
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        try {
            String url = "http://127.0.0.1:" + d.port();
            String[] c = cli("connect", url, token);
            assertEquals("0", c[0], c[2]);
            assertTrue(Remote.connected());
            int before = Spend.lines(store).size();
            String[] text = cli("quick", "When was the Brooklyn Bridge opened?");
            assertEquals("0", text[0], text[2]);
            assertTrue(text[1].startsWith(QuickAnswer.SAID_NO_RESULTS + "\n"), "the answer for a person, as at home: " + text[1]);
            assertTrue(text[1].contains("\nFor more, a research run reads many more sources and checks every figure: researchzosho research ask 'When was the Brooklyn Bridge opened?'"), text[1]);
            assertEquals(before + 1, Spend.lines(store).size(), "the call was the library's own: its line is on that library's ledger");
            String[] json = cli("quick", "When was the Brooklyn Bridge opened?", "--json", "--sources", "3");
            assertEquals("0", json[0], json[2]);
            JsonNode r = M.readTree(json[1]);
            assertEquals(1, r.path("shape").asInt(), json[1]);
            assertEquals(QuickAnswer.SAID_NO_RESULTS, r.path("said").asText());
            assertEquals(store.identity().id(), r.path("library_id").asText(), "the answer came from the library connected to");
            String[] refused = cli("quick", "When was the Brooklyn Bridge opened?", "--sources", "9");
            assertEquals("1", refused[0]);
            assertTrue(refused[2].contains(url + " says: sources is a number from 1 to 8"), "the library's own sentence, after the progress line it clears: " + refused[2]);
            // the call's own seconds over HTTP: past the bounds refused by that library in its sentence, within them taken
            String[] tooLong = cli("quick", "When was the Brooklyn Bridge opened?", "--seconds", "301");
            assertEquals("1", tooLong[0]);
            assertTrue(tooLong[2].contains(url + " says: seconds is a number from 5 to 300"), tooLong[2]);
            String[] given = cli("quick", "When was the Brooklyn Bridge opened?", "--seconds", "120", "--json");
            assertEquals("0", given[0], given[2]);
            assertEquals(QuickAnswer.SAID_NO_RESULTS, M.readTree(given[1]).path("said").asText(), given[1]);
            assertEquals("0", cli("connect", "off")[0]);
        } finally { d.stop(); }
    }

    /** The command line, its code, what it printed and what it said on the error stream. */
    static String[] cli(String... words) {
        String[] args = new String[words.length + 1]; args[0] = "researchzosho"; System.arraycopy(words, 0, args, 1, words.length);
        PrintStream o = System.out, e = System.err;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(), be = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bo, true, StandardCharsets.UTF_8)); System.setErr(new PrintStream(be, true, StandardCharsets.UTF_8));
        try { int rc = LibrarianCli.run(args, "http://127.0.0.1:1", "m"); return new String[]{String.valueOf(rc), bo.toString(StandardCharsets.UTF_8), be.toString(StandardCharsets.UTF_8)}; }
        finally { System.setOut(o); System.setErr(e); }
    }

    // ---- the shared decision ----

    @Test
    void theDecisionAsksForAPassageOnlyForACallerThatGivesOneTheReportCheckAsksNone() {
        Model m = new Model();
        m.verdict = (s, src) -> "supported";
        m.passage = (s, src) -> "carries traffic between Manhattan and Brooklyn";
        CiteCheck.Ref ref = new CiteCheck.Ref(1, RIVER, "", "East River");
        Map<CiteCheck.Ref, String> texts = new LinkedHashMap<>(Map.of(ref, PAGES.get(RIVER)));
        CiteCheck.Decision report = CiteCheck.decide("The bridge links two boroughs over the water", List.of(ref), texts, m, () -> true, false);
        assertEquals("supported", report.verdict());
        assertEquals("", report.passage());
        assertEquals(1, m.prompts.size(), "the report's check: one judge call on a yes, no passage asked");
        CiteCheck.Decision quick = CiteCheck.decide("The bridge links two boroughs over the water", List.of(ref), texts, m, () -> true, true);
        assertEquals("carries traffic between Manhattan and Brooklyn", quick.passage());
        assertEquals(3, m.prompts.size(), "the caller's: the judge, then the passage");
        CiteCheck.Decision none = CiteCheck.decide("The bridge links two boroughs over the water", List.of(ref), texts, m, () -> false, true);
        assertTrue(none.spent(), "no turn for the judge: undecided, never a verdict");
    }

    @Test
    void theAnswerForAPersonSaysWhatWasLeftOutAndOffersARunInOneSentence() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nIt was the first bridge ever built across any river in America [2].\nThe bridge is loved by every New Yorker.\nOpen: the sources disagree on what the bridge cost [3].";
        model.verdict = (s, src) -> "unsupported";
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        String text = QuickAnswer.text(r);
        assertTrue(text.contains("\nThe model's own note on what the pages leave open, which was not checked: the sources disagree on what the bridge cost [3].\n"), "the note is said to be the model's, unchecked: " + text);
        assertTrue(text.startsWith("The Brooklyn Bridge opened on May 24, 1883 [1].\n"), text);
        assertTrue(text.contains("Sources:\n  1. "), text);
        assertTrue(text.contains("Left out: 2 of the 3 statements, because 1 says what its page does not say and 1 names no page."), text);
        Matcher offer = Pattern.compile("\\nFor more, a research run reads many more sources and checks every figure: researchzosho research ask '[^']+'[^\\n]*\\.\\n$").matcher(text);
        assertTrue(offer.find(), text);
        assertFalse(text.contains("supported") || text.contains("\"check\""), "no field names: " + text);
        assertNotNull(r.path("deeper").path("said").asText(null));
    }

    @Test
    void aStatementJudgedSupportedWithNoPassageOfItsPageIsOutOfTheAnswerAndSaysWhy() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].\nThe bridge carries traffic over the East River every day [2].";
        model.verdict = (s, src) -> "supported";   // the judge says yes to the second; the model copies no passage of its page for it
        JsonNode r = ask("When was the Brooklyn Bridge opened?", parts(pages()));
        JsonNode c = claim(r, "The bridge carries traffic");
        assertEquals("supported", c.path("check").asText(), "the verdict is the check's");
        assertFalse(c.has("quote"));
        assertEquals(ClaimCheck.NO_COPY, c.path("why").asText(), "the model gave no passage, and the page holds no five words of the statement in a row");
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText(), "every sentence of the answer has its page's passage");
        assertEquals(2, r.path("checked").path("supported").asInt(), "supported counts the verdict");
        assertTrue(QuickAnswer.text(r).contains("Left out: 1 of the 2 statements, because 1 holds by its page's check, but no passage of the page could be shown for it."), QuickAnswer.text(r));
    }

    @Test
    void theWriterReadsEachPageWholeAsTheCheckReadsItWithinItsShareOfTheWindow() throws Exception {
        String question = "When was the Brooklyn Bridge opened?";
        String far = "The deck carries six lanes of motor traffic and a raised promenade for walkers, ZEBRAQUARTZ";
        String text = PAGES.get(BRIDGE) + "\n\n" + "A paragraph on the city's ferries and their fares in the nineteenth century, long before any crossing was built. ".repeat(45) + "\n\n" + far + ".";
        assertFalse(CiteCheck.excerpt(text, question, 10_000 / 3).contains(far), "the instrument: the passage lies beyond what the old share of a page held");
        QuickAnswer.Reader reader = url -> QuickAnswer.Page.read(url, "Title of " + url, url.equals(BRIDGE) ? text : PAGES.get(url));
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        ask(question, parts(reader));
        String prompt = model.prompts.stream().filter(p -> p.contains("Answer the QUESTION from the SOURCES")).findFirst().orElseThrow();
        assertTrue(prompt.contains(far), "the page whole, as its statements are checked against it");
        // a window too small for the pages whole: each page is cut in proportion to the passages that bear on the question
        Model small = new Model();
        small.window = 2048;
        small.answer = model.answer;
        ask(question, new QuickAnswer.Parts(small, new Searches(), reader, check, new Timers(), () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE));
        String cut = small.prompts.stream().filter(p -> p.contains("Answer the QUESTION from the SOURCES")).findFirst().orElseThrow();
        assertFalse(cut.contains(far), "cut to fit the window");
        assertTrue(Researcher.estTokens(cut) < 2048, "the prompt fits the window: " + Researcher.estTokens(cut) + " tokens");
    }

    @Test
    void theWritersPromptAsksForFactsAboutTheSubjectAndKeepsWhatThePagesDoNotSayToTheOpenLine() throws Exception {
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        ask("When was the Brooklyn Bridge opened?", parts(pages()));
        String prompt = model.prompts.stream().filter(p -> p.contains("Answer the QUESTION from the SOURCES")).findFirst().orElseThrow();
        assertTrue(prompt.contains("Write one statement on each line: a fact about the subject of the question, written as its source states it"), prompt);
        assertTrue(prompt.contains("Write the fact itself and its number, as in \"The tower is 330 metres tall [1].\""), prompt);
        assertTrue(prompt.contains("add one last line that starts with \"Open:\"") && prompt.contains("that line is the one place for what the sources do not say."), prompt);
        assertTrue(prompt.contains("When the sources disagree on part of the answer, or leave part of the question unanswered, add one last line"), "an Open line only when there is something to say: " + prompt);
        assertTrue(prompt.contains("An answer the sources settle ends with its last statement."), prompt);
        assertFalse(Pattern.compile("(?m)^(?:Do not|Don't|Never|Avoid)\\b|\\. (?:Do not|Don't|Never|Avoid)\\b").matcher(prompt.substring(0, prompt.indexOf("QUESTION:\n"))).find(), "positive instructions only");
    }

    @Test
    void anOpenLineThatSaysThereIsNothingOpenIsNoNote() {
        QuickAnswer.Written w = QuickAnswer.parse("The Brooklyn Bridge opened on May 24, 1883 [1].\nOpen: none.\nOpen: N/A\nOpen: Nothing\nOpen: NONE\nOpen: the sources give two different costs [1][2].", 2);
        assertEquals(List.of("the sources give two different costs [1][2]."), w.open());
        assertEquals(1, w.statements().size());
    }

    /** The search's rows are read back as the search tool writes them: the title and the address of each, what the tool says of the address left off, a row's further lines never taken for a hit. */
    @Test
    void theSearchToolsRowsAreReadBackAsHits() {
        String written = PlaceRows.render("brooklyn bridge opened", " (a test's place)", List.of(
                new PlaceRows.Hit("Brooklyn Bridge", "https://encyclopedia.example/wiki/Brooklyn_Bridge", List.of("Opened on May 24, 1883.", "https://not-a-hit.example/in-the-words")),
                new PlaceRows.Hit("", "https://bridges.example/brooklyn", List.of(), List.<String[]>of(new String[]{"a saved copy", "https://archive.example/copy"}))), 10, Fetch.Policy.PERSON);
        List<QuickAnswer.Hit> hits = QuickAnswer.hits(written);
        assertEquals(2, hits.size(), written);
        assertEquals("https://encyclopedia.example/wiki/Brooklyn_Bridge", hits.get(0).url());
        assertEquals("Brooklyn Bridge", hits.get(0).title());
        assertEquals("https://bridges.example/brooklyn", hits.get(1).url(), "a row with no title is its address; the saved copy under it is no hit");
        assertTrue(QuickAnswer.hits("no results for: nothing").isEmpty());
        assertTrue(QuickAnswer.hits(null).isEmpty());
    }
}
