package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;
import org.researchzosho.tools.Tool;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The run's trace says which step waited for which (2026-12-01): every model call of a run has its line, the judges' questions and the
 * tools' own time among them; every line has an id and a lane; a step names what it waited for when that is not the step before it in its
 * lane, and a tool action of a turn that needed nothing of the action before it is marked free. A stand-in run end to end: scripted
 * drive, judges and pages, a test clock of its own on each thread, no model and no network; nothing here reads real time.
 */
class RunShapeTest {
    static final ObjectMapper J = new ObjectMapper();
    static final String ASK = "How were the Antikythera gears cut? A brief answer.";   // "brief": the plan asks the judge what format the person asked for
    static final List<String> SUBS = List.of("first part: how were the gears cut?", "second part: with what tools?");
    static final String PAGE_1 = "https://example.org/gears-1", PAGE_2 = "https://example.org/gears-2";
    static final String ANSWER = "The gears were shaped by hand with simple files (" + PAGE_1 + ").";
    static final String REVISED = "The gears were finished by hand, as the source says (" + PAGE_1 + ").";
    static final String HTML = "<html><head><title>Gears</title></head><body><p>the Antikythera gears were cut by hand with files, and the teeth are irregular.</p></body></html>";

    @AfterEach void standInsOff() { PageCheck.useGetter(null); }

    /** A clock for each thread, moved only by the stand-ins: a step's time is what its stand-ins said it took, whatever ran beside it. */
    static final class Clock implements RunTrace.Clock {
        final ThreadLocal<long[]> at = ThreadLocal.withInitial(() -> new long[1]);
        final AtomicInteger reads = new AtomicInteger();
        void advance(long ms) { at.get()[0] += ms * 1_000_000L; }
        @Override public long nanos() { reads.incrementAndGet(); return at.get()[0]; }
        @Override public long millis() { reads.incrementAndGet(); return 1_800_000_000_000L + at.get()[0] / 1_000_000L; }
    }

    static ObjectNode calls(ObjectNode... fns) {
        ObjectNode m = J.createObjectNode(); m.put("role", "assistant"); m.putNull("content");
        ArrayNode cs = m.putArray("tool_calls");
        int i = 0;
        for (ObjectNode f : fns) { ObjectNode c = cs.addObject(); c.put("id", "c" + (++i) + "-" + System.identityHashCode(f)); c.put("type", "function"); c.set("function", f); }
        return m;
    }
    static ObjectNode fn(String name, ObjectNode args) { ObjectNode f = J.createObjectNode(); f.put("name", name); f.put("arguments", args.toString()); return f; }
    static ObjectNode args() { return J.createObjectNode(); }

    /**
     * The model of the run. A reader's first turn asks for three actions at once (a search, a fetch, a note), its second closes. The writer
     * writes two sections in one turn and closes. The critic answers in words that sound like a decline, so the decline judge is asked.
     * The check finds the answer's clause unsupported, so the revision runs and its revised sentence is checked again.
     */
    static final class ShapeDrive implements Researcher.Drive {
        final Clock clock;
        final AtomicInteger calls = new AtomicInteger();
        ShapeDrive(Clock clock) { this.clock = clock; }
        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            calls.incrementAndGet(); clock.advance(500);
            List<String> names = new ArrayList<>(); for (JsonNode t : tools) names.add(t.path("function").path("name").asText());
            if (names.equals(List.of("done"))) return calls(fn("done", args().put("summary", "closed on the deadline")));
            int turn = 1; for (JsonNode m : history) if ("assistant".equals(m.path("role").asText())) turn++;
            if (names.contains("revise")) return calls(fn("revise", args().put("n", 1).put("revised", REVISED).put("why", "the source says by hand")));
            if (names.contains("write_section")) return turn == 1
                    ? calls(fn("write_section", args().put("heading", "Answer").put("text", ANSWER)), fn("write_section", args().put("heading", "Sources").put("text", PAGE_1)))
                    : calls(fn("done", args().put("summary", "one source for each part")));
            String page = history.toString().contains("first part") ? PAGE_1 : PAGE_2;
            if (turn == 1) return calls(fn("web_search", args().put("query", "antikythera gears")), fn("web_fetch", args().put("url", page)),
                    fn("note", args().put("claim", "the gears were cut by hand").put("source", page).put("quote", "cut by hand with files")));
            return calls(fn("done", args().put("summary", "cut by hand, one source")));
        }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            calls.incrementAndGet(); clock.advance(100);
            String prompt = messages.get(messages.size() - 1).path("content").asText();
            if (prompt.contains("Split this research request")) return "{\"task\": \"how the gears were cut\", \"format\": \"brief\"}";
            if (prompt.contains("reviewing research COVERAGE")) return "Sorry, I cannot review this.";
            if (prompt.contains("whether the report's answer is about what was asked")) return "{\"verdict\": \"yes\", \"why\": \"it says how they were cut\"}";
            if (prompt.contains("Does the source support the sentence")) return prompt.contains("finished by hand") ? "{\"verdict\": \"supported\"}" : "{\"verdict\": \"unsupported\"}";
            return "";
        }
        @Override public int contextWindow() { return 32_000; }
    }

    /** Pages of the run's own: a search that names both, a fetch through the page check (its fetch a stand-in), the page kept in the library. */
    static final class ShapeTools implements Researcher.Tools {
        final LibraryStore store; final Clock clock;
        ShapeTools(LibraryStore store, Clock clock) { this.store = store; this.clock = clock; }
        @Override public List<Tool> web(String focus) { return web(focus, ContentPolicy.defaults()); }
        @Override public List<Tool> web(String focus, ContentPolicy policy) {
            Tool search = ResearcherTest.tool("web_search", "search", "query", a -> { clock.advance(30); return "1. Gears — " + PAGE_1 + "\n2. Gears — " + PAGE_2; });
            Tool fetch = ResearcherTest.tool("web_fetch", "fetch", "url", a -> {
                String url = a.path("url").asText();
                PageCheck.Page p = PageCheck.fetch(url, Duration.ofSeconds(5), policy, focus);
                if (!p.kept()) return "left out: " + p.leftOut();
                RawCapture.capture(store, url, p.doc().text(), "Gears", "test", "");
                return "source: " + url + " — Gears\n" + p.doc().text();
            });
            return List.of(search, fetch);
        }
        @Override public BooleanSupplier exhausted() { return () -> false; }
    }

    record Run(ShapeDrive drive, AtomicInteger pageAsks, AtomicInteger declineAsks, Clock clock, RunTrace trace, List<JsonNode> lines) {
        List<JsonNode> calls() { return lines.stream().filter(l -> l.path("capture").asText().equals("llm_call")).toList(); }
        List<JsonNode> tools() { return lines.stream().filter(l -> l.path("capture").asText().equals("tool")).toList(); }
        JsonNode byId(long id) { return lines.stream().filter(l -> l.path("id").asLong() == id).findFirst().orElseThrow(); }
        /** The steps of a lane (not the lines inside another step), in the order written. */
        List<JsonNode> lane(String name) { return lines.stream().filter(l -> l.path("lane").asText().equals(name) && (l.has("latency_ms") || l.has("ms"))).toList(); }
    }

    static Run run(Path dir, boolean traceOn) throws Exception {
        LibraryStore store = new LibraryStore(dir); store.init();
        GivenAddresses.received("1. Gears — " + PAGE_1 + "\n2. Gears — " + PAGE_2);   // the library opens only an address a result gave
        Clock clock = new Clock();
        PageCheck.useGetter((url, timeout, lists) -> { clock.advance(40); return new Fetch.Result(url, 200, HTML.getBytes(StandardCharsets.UTF_8), "text/html", null); });
        AtomicInteger pageAsks = new AtomicInteger(), declineAsks = new AtomicInteger();
        ShapeDrive drive = new ShapeDrive(clock);
        RunTrace trace = RunTrace.open(traceOn ? store : null, "J-shape");
        trace.clock(clock);
        Researcher.Drive watched = Declines.watch(drive, "workers", "stand-in", new DeclineJudge(null, m -> { declineAsks.incrementAndGet(); clock.advance(7); return "no"; }), trace);
        Researcher r = new Researcher(trace.wrap(watched, "workers"), trace.wrap(watched, "judge"), new ShapeTools(store, clock), s -> { }, 2, store);
        r.contentJudge(new ContentJudge(null, m -> { pageAsks.incrementAndGet(); clock.advance(5); return "no"; }));
        r.trace(trace);
        Researcher.file(store, r, new Researcher.Ask(ASK, "broad", 0, SUBS, "web", List.of(), 0), "patron:did:key:test", "J-shape", "asked");
        List<JsonNode> lines = new ArrayList<>();
        Path f = RunTrace.fileFor(store, "J-shape");
        if (Files.exists(f)) for (String l : Files.readAllLines(f, StandardCharsets.UTF_8)) lines.add(J.readTree(l));
        return new Run(drive, pageAsks, declineAsks, clock, trace, lines);
    }

    @Test
    void everyModelCallOfTheRunHasItsLineAndEveryLineItsPlace(@TempDir Path tmp) throws Exception {
        Run run = run(tmp, true);
        assertTrue(run.pageAsks().get() > 0 && run.declineAsks().get() > 0, "the run asked both judges: " + run.pageAsks() + ", " + run.declineAsks());
        // every call: the drive's, each question of the page check and of the decline check
        assertEquals(run.drive().calls.get() + run.pageAsks().get() + run.declineAsks().get(), run.calls().size(), "one line per model call");
        assertEquals(run.pageAsks().get(), run.calls().stream().filter(l -> l.path("seat").asText().equals("page-check")).count());
        assertEquals(run.declineAsks().get(), run.calls().stream().filter(l -> l.path("seat").asText().equals("decline-check")).count());
        assertEquals(run.drive().calls.get(), run.trace().totals().path("calls").asInt(), "the ledger's count is the drives' calls, as before");
        for (JsonNode l : run.calls()) if (!l.path("kind").asText().matches("chat|classify|prose")) assertFalse(l.has("messages"), "a judge's question keeps no text: " + l);

        // ids unique and rising in the order written; every line has a lane; every step says when it began
        long last = 0;
        for (JsonNode l : run.lines()) {
            assertTrue(l.path("id").asLong() > last, "ids rise: " + l); last = l.path("id").asLong();
            assertFalse(l.path("lane").asText().isEmpty(), "every line has a lane: " + l);
            if (l.has("latency_ms") || l.has("ms")) assertTrue(l.has("began"), "a step says when it began: " + l);
        }

        // a reader's turns share a lane; the two readers' lanes differ
        Set<String> readers = new HashSet<>();
        for (JsonNode l : run.calls()) if (l.path("seat").asText().equals(RunTrace.WORKERS)) readers.add(l.path("lane").asText());
        assertEquals(Set.of("worker:1.1", "worker:1.2"), readers);
        for (String reader : readers) {
            List<JsonNode> steps = run.lane(reader);
            List<JsonNode> turns = steps.stream().filter(l -> l.path("capture").asText().equals("llm_call")).toList();
            assertEquals(2, turns.size(), reader + ": " + steps);
            // its first step names what it waited for: the plan, whose one call here asked the judge for the format, in a lane of its own
            // beside the plan's (only the writer reads the format)
            JsonNode plan = run.lane("plan/format").get(0);
            assertEquals(List.of(plan.path("id").asLong()), ids(turns.get(0).path("after")), "a reader's first turn waited for the plan");
            // the first turn's actions: the search follows the call, the fetch and the note needed only the call, not the action before
            List<JsonNode> first = steps.subList(1, 4);
            assertEquals(List.of("web_search", "web_fetch", "note"), first.stream().map(l -> l.path("name").asText()).toList());
            long call = turns.get(0).path("id").asLong();
            assertFalse(first.get(0).has("free"), "the first action follows the call it needs");
            for (JsonNode action : first.subList(1, 3)) {
                assertTrue(action.path("free").asBoolean(), "free: " + action);
                assertEquals(List.of(call), ids(action.path("after")), "it needs the turn's call: " + action);
            }
            // their milliseconds are the test clock's: the search 30, the fetch 40 and three page questions of 5, the note nothing
            assertEquals(30, first.get(0).path("ms").asLong());
            assertEquals(55, first.get(1).path("ms").asLong());
            assertEquals(0, first.get(2).path("ms").asLong());
            JsonNode fetch = first.get(1);
            assertEquals(40, fetch.path("parts").path("fetch_ms").asLong()); assertEquals(15, fetch.path("parts").path("check_ms").asLong());
            assertEquals(200, fetch.path("did").path("status").asInt()); assertTrue(fetch.path("did").path("page_chars").asInt() > 0);
            assertEquals(2, first.get(0).path("did").path("results").asInt(), "the search's results, counted");
            // the page check's questions are lines of their own, inside the fetch, in a lane of that page
            assertEquals(3, fetch.path("inner").size());
            for (JsonNode in : fetch.path("inner")) {
                JsonNode q = run.byId(in.asLong());
                assertEquals("page-check", q.path("seat").asText()); assertEquals(reader + "/page:2", q.path("lane").asText()); assertEquals(5, q.path("latency_ms").asLong());
            }
            // the next turn read every answer of the first: it names the two actions before the last
            assertEquals(idsOf(first.get(0), first.get(1)), ids(turns.get(1).path("after")));
        }

        // the critic waited for both readers' last steps; its decline check is inside its call
        JsonNode critic = run.lane("critic").get(0);
        List<Long> readerEnds = new ArrayList<>(); for (String reader : List.of("worker:1.1", "worker:1.2")) { List<JsonNode> s = run.lane(reader); readerEnds.add(s.get(s.size() - 1).path("id").asLong()); }
        assertEquals(readerEnds.stream().sorted().toList(), ids(critic.path("after")));
        assertEquals(1, critic.path("inner").size());
        JsonNode decline = run.byId(critic.path("inner").get(0).asLong());
        assertEquals("decline-check", decline.path("seat").asText()); assertEquals("critic/decline-check", decline.path("lane").asText());
        assertEquals(107, critic.path("latency_ms").asLong(), "the call's time holds the check of its reply");

        // the writer's two sections of one turn: the second needs the first (their count and the report's order)
        List<JsonNode> writer = run.lane("writer");
        JsonNode second = writer.stream().filter(l -> l.path("name").asText().equals("write_section")).toList().get(1);
        assertFalse(second.has("free"));
        assertEquals(List.of(critic.path("id").asLong()), ids(writer.get(0).path("after")), "the writer waited for what came before it");

        // the check's clauses are lanes of their own, each after the write-up's end; the revision's second check too
        List<String> checkLanes = run.calls().stream().map(l -> l.path("lane").asText()).filter(l -> l.matches("(recheck:\\d+/)?check:\\d+")).distinct().toList();
        assertEquals(List.of("check:1", "recheck:1/check:1"), checkLanes);
        long topic = run.lane("topic-check").get(0).path("id").asLong();
        assertEquals(List.of(topic), ids(run.lane("check:1").get(0).path("after")), "the first clause waited for the write-up and its topic check");
        JsonNode revise = run.lane("revise").get(0);
        assertEquals(idsOf(run.lane("check:1").get(run.lane("check:1").size() - 1)), ids(revise.path("after")), "the revision waited for the checks");
        assertEquals(List.of(revise.path("id").asLong()), ids(run.lane("recheck:1/check:1").get(0).path("after")), "the second check waited for the revision");
    }

    @Test
    void withTheTraceOffNothingIsWrittenAndNoClockIsRead(@TempDir Path tmp) throws Exception {
        Run run = run(tmp, false);
        assertTrue(run.drive().calls.get() > 5 && run.pageAsks().get() > 0, "the run ran");
        assertTrue(run.lines().isEmpty());
        assertEquals(0, run.clock().reads.get(), "no clock is read for the trace when it is off");
        assertFalse(Files.exists(tmp.resolve("catalog").resolve("traces").resolve("J-shape.jsonl")));
    }

    @Test
    void aCallLineSaysTheCachedPromptTokensOnlyWhereTheServerSaidThem(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp); store.init();
        RunTrace trace = RunTrace.open(store, "J-cache");
        Map<String, long[]> said = new LinkedHashMap<>();   // in the order of the turns: prompt, completion, cached (-1: the server did not say)
        said.put("first", new long[]{1200, 40, -1}); said.put("second", new long[]{1500, 60, 1200}); said.put("third", new long[]{900, 10, 0});
        Researcher.Drive standIn = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
                long[] u = said.get(messages.get(0).path("content").asText());
                DriveClient.restore(new DriveClient.UsageNow(new long[]{u[0], u[1]}, u[2]));   // what the server's answer said, as the model client reads it
                return J.createObjectNode().put("role", "assistant").put("content", "ok");
            }
            @Override public String classify(ArrayNode messages, int maxTokens) { return ""; }
            @Override public int contextWindow() { return 16_000; }
        };
        Researcher.Drive d = trace.wrap(standIn, "workers");
        try (var lane = trace.enter(trace.lane("worker:1.1"))) {
            for (String turn : said.keySet()) { ArrayNode m = J.createArrayNode(); m.addObject().put("role", "user").put("content", turn); d.chat(m, J.createArrayNode(), 100, "auto"); }
        }
        List<JsonNode> lines = new ArrayList<>(); for (String l : Files.readAllLines(RunTrace.fileFor(store, "J-cache"), StandardCharsets.UTF_8)) lines.add(J.readTree(l));
        assertEquals(3, lines.size());
        assertFalse(lines.get(0).path("usage").has("cached_tokens"), "a server that did not say: no figure, never 0");
        assertEquals(1200, lines.get(1).path("usage").path("cached_tokens").asLong());
        assertEquals(0, lines.get(2).path("usage").path("cached_tokens").asLong(), "a server that said none read from its cache: 0");
        assertEquals(1500, lines.get(1).path("usage").path("prompt_tokens").asLong());
        // the figure the model client reads, from the answer's own fields
        assertEquals(800, DriveClient.cachedSaid(J.readTree("{\"prompt_tokens\": 1000, \"prompt_tokens_details\": {\"cached_tokens\": 800}}")));
        assertEquals(300, DriveClient.cachedSaid(J.readTree("{\"input_tokens\": 10, \"cache_read_input_tokens\": 300}")));
        assertEquals(-1, DriveClient.cachedSaid(J.readTree("{\"prompt_tokens\": 1000}")));
    }

    @Test
    void aSendNoLineCoversIsALineOfItsOwnAndOneACallCoversIsNot(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp); store.init();
        RunTrace trace = RunTrace.open(store, "J-sends");
        Clock clock = new Clock(); trace.clock(clock);
        String answer = "{\"choices\": [], \"usage\": {\"prompt_tokens\": 700, \"completion_tokens\": 20, \"prompt_tokens_details\": {\"cached_tokens\": 512}}}";
        DriveClient.Send<String> send = () -> { clock.advance(250); return answer; };
        Researcher.Drive covering = new Researcher.Drive() {   // a drive whose call sends through the model client, as a real one does
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
                try { DriveClient.billed("http://model.example:8080", "m", "{}", Duration.ofSeconds(5), send, s -> new DriveClient.Sent(200, s == null ? "" : s, "application/json")); }
                catch (Exception e) { throw new IllegalStateException(e); }
                return J.createObjectNode().put("role", "assistant").put("content", "ok");
            }
            @Override public String classify(ArrayNode messages, int maxTokens) { return ""; }
            @Override public int contextWindow() { return 16_000; }
        };
        try (var lane = trace.enter(trace.lane("pictures"))) {
            // a send on a run's thread outside any line: the pictures' eyes, a tool's own model
            DriveClient.billed("http://model.example:8080", "eyes-model", "{\"messages\": []}", Duration.ofSeconds(5), send, s -> new DriveClient.Sent(200, s == null ? "" : s, "application/json"));
            // a send inside a call through a drive the trace sees: that call's line is its line
            trace.wrap(covering, "workers").chat(J.createArrayNode(), J.createArrayNode(), 10, "auto");
            // a send inside a tool action: a line inside the action
            RunTrace.Step step = trace.tool("image_judge");
            DriveClient.billed("http://model.example:8080", "eyes-model", "{}", Duration.ofSeconds(5), send, s -> new DriveClient.Sent(200, s == null ? "" : s, "application/json"));
            trace.tool(step, null, false);
        }
        List<JsonNode> lines = new ArrayList<>(); for (String l : Files.readAllLines(RunTrace.fileFor(store, "J-sends"), StandardCharsets.UTF_8)) lines.add(J.readTree(l));
        assertEquals(4, lines.size(), lines.toString());
        JsonNode own = lines.get(0);
        assertEquals("send", own.path("kind").asText()); assertEquals("pictures", own.path("seat").asText()); assertEquals("pictures", own.path("lane").asText());
        assertEquals(250, own.path("latency_ms").asLong()); assertEquals(700, own.path("usage").path("prompt_tokens").asLong()); assertEquals(512, own.path("usage").path("cached_tokens").asLong());
        assertEquals("chat", lines.get(1).path("kind").asText(), "the call's own send is not a second line");
        assertEquals(250, lines.get(1).path("latency_ms").asLong());
        JsonNode inTool = lines.get(2), tool = lines.get(3);
        assertEquals("image_judge", inTool.path("seat").asText()); assertEquals("pictures/image_judge:1", inTool.path("lane").asText());
        assertEquals(List.of(inTool.path("id").asLong()), ids(tool.path("inner")));
        assertEquals(250, tool.path("ms").asLong());
        assertFalse(lines.get(1).has("after"), "the second step of a lane follows the first, and names nothing more");
    }

    @Test
    void aJudgesQuestionTakesItsTokensFromItsOwnAnswers(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp); store.init();
        RunTrace trace = RunTrace.open(store, "J-judge");
        Clock clock = new Clock(); trace.clock(clock);
        // the typed judge on llama.cpp: its answer carries the usage, and the model client counts it and leaves no reading behind
        String answer = "{\"choices\": [], \"usage\": {\"prompt_tokens\": 1400, \"completion_tokens\": 1, \"prompt_tokens_details\": {\"cached_tokens\": 1024}}}";
        DriveClient.Send<String> send = () -> { clock.advance(40); return answer; };
        DriveClient.forgetUsage();
        try (var lane = trace.enter(trace.lane("worker:1.1"))) {
            Object q = trace.asking("page-check", 3_000);
            DriveClient.billed("http://model.example:8080", "m", "{}", Duration.ofSeconds(5), send, x -> new DriveClient.Sent(200, x == null ? "" : x, "application/json"));
            DriveClient.billed("http://model.example:8080", "m", "{}", Duration.ofSeconds(5), send, x -> new DriveClient.Sent(200, x == null ? "" : x, "application/json"));
            trace.asked(q, "judge", null);
        }
        assertNull(DriveClient.lastUsage(), "the reading a caller reads next is not touched");
        List<String> raw = Files.readAllLines(RunTrace.fileFor(store, "J-judge"), StandardCharsets.UTF_8);
        assertEquals(1, raw.size(), "the question's sends are its own line's: " + raw);
        JsonNode line = J.readTree(raw.get(0));
        assertEquals("page-check", line.path("seat").asText()); assertEquals(80, line.path("latency_ms").asLong());
        assertEquals(2800, line.path("usage").path("prompt_tokens").asLong(), "both sends' tokens"); assertEquals(2, line.path("usage").path("completion_tokens").asLong());
        assertEquals(2048, line.path("usage").path("cached_tokens").asLong());
    }

    @Test
    void whatATurnsActionsNeedOfOneAnother() {
        List<Researcher.Acted> turn = List.of(new Researcher.Acted(11, "web_search", true, null), new Researcher.Acted(12, "web_fetch", true, "https://a.example/x"),
                new Researcher.Acted(13, "note", true, null), new Researcher.Acted(14, "web_fetch", true, "https://b.example/y"));
        assertEquals(List.of(), Researcher.actionNeeds("web_fetch", null, false, false, "https://c.example/z", turn), "another page needs no earlier fetch");
        assertEquals(List.of(12L), Researcher.actionNeeds("web_fetch", null, false, false, "https://a.example/x", turn), "the same page: the fetch before it");
        assertEquals(List.of(12L, 14L), Researcher.actionNeeds("web_fetch", null, false, true, "https://c.example/z", turn), "served from a page the run read: every action that may have read one");
        assertEquals(List.of(13L), Researcher.actionNeeds("note", null, false, false, null, turn));
        assertEquals(List.of(11L), Researcher.actionNeeds("web_search", null, false, false, null, turn), "the steerer reads the searches before it");
        assertEquals(List.of(12L, 14L), Researcher.actionNeeds("read_pages", null, false, false, "https://a.example/x", turn), "a page saved before it in the turn");
        assertEquals(List.of(11L, 12L, 13L, 14L), Researcher.actionNeeds("done", null, false, false, null, turn), "a reader's done reads the notebook and the pages read");
        assertEquals(List.of(), Researcher.actionNeeds("done", null, true, false, null, turn), "the writer's done reads nothing");
        assertEquals(List.of(11L, 12L, 13L, 14L), Researcher.actionNeeds("archive_search", null, false, false, null, turn), "a tool not read here: every action before it");
        assertEquals(List.of(), Researcher.actionNeeds("web_fetch", "deadline", false, false, null, turn));
        assertEquals(List.of(12L, 14L), Researcher.actionNeeds("web_fetch", "spin", false, false, null, turn), "the spin guard read the identical call before it");
        assertEquals(List.of(), Researcher.actionNeeds(Brain.FILE, "decision", false, false, null, turn));
    }

    static List<Long> ids(JsonNode arr) { List<Long> out = new ArrayList<>(); for (JsonNode x : arr) out.add(x.asLong()); return out; }
    static List<Long> idsOf(JsonNode... lines) { List<Long> out = new ArrayList<>(); for (JsonNode l : lines) out.add(l.path("id").asLong()); return out; }
}
