package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.NoLiveChecks;
import org.researchzosho.Stopping;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.tools.PageCheck;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A reader's own mark early in its prompt (2026-12-03): on a llama.cpp server that says its slots, every request of a run's reader begins
 * its system message and its first tool's description with "[reader <lane> of <job>]", so the server keeps the readers' conversations in
 * slots of their own. The mark is the same on every turn of a reader and after a park and a resume, differs for every reader, and is all
 * that changes; on a hosted server, a server that says no slots and with the order before asked for, every request is as it was. The
 * readers and the web of OpenReadersTest; nothing reaches a model server.
 */
class ReaderMarkTest {
    static final ObjectMapper J = new ObjectMapper();
    static final Pattern MARK = Pattern.compile("^\\[reader r(\\d)/[0-9a-f]{10}(#\\d+)? of (J-\\d{4}|run [0-9a-f]{8})\\] ");

    @TempDir Path tmp;
    String realHome;

    @BeforeEach void scratchHome() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        OpenReadersTest.drive(OpenReadersTest.ADDR);
        ModelSlots.OVERRIDE = ModelSlots.plan(4, ModelSlots.SAYS);
    }

    @AfterEach void back() {
        ModelSlots.OVERRIDE = null;
        ModelSlots.forget();
        PageCheck.useGetter(null);
        ContentJudge.use(NoLiveChecks.NO);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    /** One request of a reader as it was sent: its sub-question, its turn, its system message, its first tool's description, all of it. */
    record Sent(String sub, int turn, String system, String firstTool, String whole) {
        String mark() { var m = MARK.matcher(system); return m.find() ? m.group().strip() : null; }
    }

    /** The readers of OpenReadersTest, each request of a reader kept as it was sent before it is answered. */
    static final class Recording implements Researcher.Drive {
        final OpenReadersTest.Readers d;
        final List<Sent> sent = new CopyOnWriteArrayList<>();
        Recording(OpenReadersTest.Readers d) { this.d = d; }
        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            String sub = OpenReadersTest.Readers.subOf(history);
            if (sub != null && !d.parked())
                sent.add(new Sent(sub, ResearcherTest.ScriptedDrive.assistantTurns(history) + 1, history.get(0).path("content").asText(""),
                        tools.get(0).path("function").path("description").asText(""), sameIds(history.toString() + "\n" + tools.toString())));
            return d.chat(history, tools, maxTokens, toolChoice);
        }
        @Override public String classify(ArrayNode messages, int maxTokens) { return d.classify(messages, maxTokens); }
        @Override public int contextWindow() { return d.contextWindow(); }
        @Override public String model() { return d.model(); }

        /** Each request by its sub-question and turn, with every mark taken out. */
        Map<String, String> unmarked() {
            Map<String, String> out = new TreeMap<>();
            for (Sent s : sent) { String m = s.mark(); out.put(s.sub() + " #" + s.turn(), m == null ? s.whole() : s.whole().replace(m + " ", "")); }
            return out;
        }
        Map<String, String> whole() { Map<String, String> out = new TreeMap<>(); for (Sent s : sent) out.put(s.sub() + " #" + s.turn(), s.whole()); return out; }
    }

    /** A request with the stand-in's own call ids, which it makes up for each reply, made one: they are the test's, not the program's. */
    static String sameIds(String request) { return request.replaceAll("\"(id|tool_call_id)\":\"c\\d+\"", "\"$1\":\"c\""); }

    /** Where two sets of requests first differ: the request and the words around the first character that differs; "" when they are equal. */
    static String difference(Map<String, String> a, Map<String, String> b) {
        if (!a.keySet().equals(b.keySet())) return "requests: " + a.keySet() + " against " + b.keySet();
        for (String k : a.keySet()) {
            String x = a.get(k), y = b.get(k);
            if (x.equals(y)) continue;
            int i = 0; while (i < Math.min(x.length(), y.length()) && x.charAt(i) == y.charAt(i)) i++;
            return k + " at " + i + ": «" + x.substring(Math.max(0, i - 80), Math.min(x.length(), i + 120)) + "» against «" + y.substring(Math.max(0, i - 80), Math.min(y.length(), i + 120)) + "»";
        }
        return "";
    }

    static Recording run(Researcher.Ask ask, String drive) {
        OpenReadersTest.Readers d = new OpenReadersTest.Readers(OpenReadersTest.Way.PLAIN);
        d.gaps = OpenReadersTest.GAPS;
        Recording rec = new Recording(d);
        new Researcher(rec, rec, new OpenReadersTest.Pages(), s -> { }, 3, null).onDrive(drive).run(ask, "");
        return rec;
    }

    @Test
    void onFourSlotsEveryReaderRequestBeginsWithItsOwnMarkTheSameOnAllItsTurnsAndNothingElseChanges() throws Exception {
        Recording now = run(OpenReadersTest.ask(0, 0), OpenReadersTest.ADDR);
        assertEquals(12, now.sent.stream().map(Sent::sub).distinct().count(), "every reader of both rounds");
        Map<String, Set<String>> marksOf = new TreeMap<>();
        for (Sent s : now.sent) {
            String m = s.mark();
            assertNotNull(m, s.sub() + " turn " + s.turn() + ": the system message begins with the mark: " + s.system().substring(0, 60));
            assertTrue(s.firstTool().startsWith(m + " "), s.sub() + " turn " + s.turn() + ": and so does the first tool's description, on every turn, the closing one too: " + s.firstTool());
            assertEquals(2, s.whole().split(Pattern.quote(m), -1).length - 1, "in those two places and nowhere else");
            marksOf.computeIfAbsent(s.sub(), k -> new HashSet<>()).add(m);
        }
        for (Map.Entry<String, Set<String>> e : marksOf.entrySet()) assertEquals(1, e.getValue().size(), e.getKey() + ": the same mark on every turn: " + e.getValue());
        Set<String> all = new HashSet<>(); marksOf.values().forEach(all::addAll);
        assertEquals(12, all.size(), "every reader's mark is its own: " + marksOf);
        assertTrue(marksOf.get(OpenReadersTest.GAPS.get(0)).iterator().next().startsWith("[reader r2/"), "a second round's reader by its lane: " + marksOf);
        assertTrue(all.stream().allMatch(m -> m.length() < 40), "short: " + all);

        // the order before, every reader open at once: each request is what it is here with its mark taken out
        OpenReadersTest.openReaders("8");
        Recording before = run(OpenReadersTest.ask(0, 0), OpenReadersTest.ADDR);
        assertTrue(before.sent.stream().allMatch(s -> s.mark() == null && !s.whole().contains("[reader ")), "no mark there");
        assertEquals("", difference(before.whole(), now.unmarked()), "every request, turn by turn, but for its mark");
    }

    @Test
    void aHostedServerAServerThatSaysNoSlotsAndTheOrderBeforeSendEveryRequestAsItWas() throws Exception {
        OpenReadersTest.openReaders("8");
        Map<String, String> before = run(OpenReadersTest.ask(0, 0), OpenReadersTest.ADDR).whole();
        OpenReadersTest.openReaders("");
        assertFalse(before.isEmpty());
        record Case(String name, String drive, ModelSlots.Plan plan) { }
        for (Case c : List.of(new Case("hosted", "https://openrouter.ai/api/v1", ModelSlots.plan(4, ModelSlots.SAYS)),
                new Case("no slots said", OpenReadersTest.ADDR, ModelSlots.plan(4, "a guess for a vLLM-style server")))) {
            OpenReadersTest.drive(c.drive()); ModelSlots.OVERRIDE = c.plan();
            Map<String, String> got = run(OpenReadersTest.ask(0, 0), c.drive()).whole();
            assertTrue(got.values().stream().noneMatch(w -> w.contains("[reader ")), c.name() + ": no mark");
            assertEquals("", difference(before, got), c.name() + ": every request byte for byte as with the order before");
        }
    }

    @Test
    void aReadersMarkIsTheSameAfterTheJobParksAndResumesAndTheRecordGivesItsTurnsBack() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        OpenReadersTest.Readers d1 = new OpenReadersTest.Readers(OpenReadersTest.Way.PLAIN);
        d1.parkAfter = 14;
        Recording r1 = new Recording(d1);
        Checkpoint first = Checkpoint.open(store, "J-0001", "research", "q");
        Researcher p1 = new Researcher(r1, r1, new OpenReadersTest.Pages(), s -> { }, 3, null).onDrive(OpenReadersTest.ADDR).checkpoint(first);
        assertThrows(Stopping.Requested.class, () -> p1.run(OpenReadersTest.ask(0, 0), ""));
        first.close();
        Map<String, String> markBefore = new TreeMap<>();
        for (Sent s : r1.sent) markBefore.put(s.sub(), s.mark());
        assertTrue(markBefore.values().stream().allMatch(m -> m.endsWith(" of J-0001]")), "the job's own name: " + markBefore);

        OpenReadersTest.Readers d2 = new OpenReadersTest.Readers(OpenReadersTest.Way.PLAIN);
        Recording r2 = new Recording(d2);
        Checkpoint second = Checkpoint.open(store, "J-0001", "research", "q");
        new Researcher(r2, r2, new OpenReadersTest.Pages(), s -> { }, 3, null).onDrive(OpenReadersTest.ADDR).checkpoint(second).run(OpenReadersTest.ask(0, 0), "");
        assertTrue(second.resumedLine().matches("resumed.*: [1-9]\\d* call\\(s\\) given back from the work kept, .*"), "the kept turns matched their record, mark and all: " + second.resumedLine());
        second.close();
        boolean both = false;
        for (Sent s : r2.sent) {
            assertNotNull(s.mark(), s.sub());
            String was = markBefore.get(s.sub());
            if (was != null) { both = true; assertEquals(was, s.mark(), s.sub() + ": the same mark after the resume"); }
        }
        assertTrue(both, "a reader that was open when the job parked went on after the resume: " + markBefore.keySet());
        for (String sub : OpenReadersTest.SUBS) assertEquals(4, d1.turnsOf(sub) + d2.turnsOf(sub), sub + ": no turn asked twice");
    }

    @Test
    void theTraceAndTheRecordsLanesAreAsBefore() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        List<String> lanesNow = lanes(store, "J-mark"), lanesBefore;
        OpenReadersTest.openReaders("8");
        lanesBefore = lanes(store, "J-plain");
        assertEquals(lanesBefore, lanesNow, "the trace's lanes");
        // the trace keeps a reader call's messages as they were sent: with its reader's mark in its system message, or with none; its lines,
        // their lanes and their number are the same either way
        for (String id : List.of("J-mark", "J-plain")) {
            int calls = 0;
            for (String l : Files.readAllLines(RunTrace.fileFor(store, id), StandardCharsets.UTF_8)) {
                JsonNode j = J.readTree(l);
                if (!j.path("capture").asText().equals("llm_call") || !j.path("lane").asText().startsWith("worker:") || !j.has("messages")) continue;
                calls++;
                String system = j.path("messages").path(0).path("content").asText("");
                assertEquals(id.equals("J-mark"), MARK.matcher(system).find(), id + ": " + system.substring(0, 60));
                if (id.equals("J-plain")) assertFalse(l.contains("[reader "), l);
            }
            assertEquals(16, calls, id + ": four readers' four turns each");
        }
        // the record's lanes: the checkpoint's own name for each reader, which the mark is made from
        Checkpoint cp = Checkpoint.open(store, "J-0002", "research", "q");
        OpenReadersTest.openReaders("");
        Recording rec = new Recording(new OpenReadersTest.Readers(OpenReadersTest.Way.PLAIN));
        new Researcher(rec, rec, new OpenReadersTest.Pages(), s -> { }, 3, null).onDrive(OpenReadersTest.ADDR).checkpoint(cp).run(OpenReadersTest.ask(0, 0), "");
        cp.close();
        for (Sent s : rec.sent) assertTrue(s.mark().startsWith("[reader " + Checkpoint.laneFor("r1/", s.sub())), s.sub() + ": " + s.mark());
    }

    /** The lanes of a traced run's reader turns, in order. */
    List<String> lanes(LibraryStore store, String job) throws IOException {
        RunTrace trace = RunTrace.open(store, job);
        OpenReadersTest.Readers d = new OpenReadersTest.Readers(OpenReadersTest.Way.PLAIN);
        Researcher r = new Researcher(trace.wrap(d, "workers"), trace.wrap(d, "judge"), new OpenReadersTest.Pages(), s -> { }, 3, store).onDrive(OpenReadersTest.ADDR);
        r.trace(trace);
        r.run(new Researcher.Ask(OpenReadersTest.QUESTION, "broad", 0, OpenReadersTest.SUBS.subList(0, 4), "both", List.of(), 0), "");
        List<String> out = new ArrayList<>();
        for (String l : Files.readAllLines(RunTrace.fileFor(store, job), StandardCharsets.UTF_8)) {
            JsonNode j = J.readTree(l);
            if (j.path("capture").asText().equals("llm_call") && j.path("lane").asText().startsWith("worker:")) out.add(j.path("lane").asText());
        }
        out.sort(null);
        return out;
    }

    @Test
    void theMarkAndItsPlaces() {
        ArrayNode tools = J.createArrayNode();
        tools.addObject().put("type", "function").putObject("function").put("name", "web_search").put("description", "Search the web.");
        tools.addObject().put("type", "function").putObject("function").put("name", "done").put("description", "Finish.");
        assertSame(tools, Researcher.marked(tools, null));
        assertEquals("Search the web.", tools.get(0).path("function").path("description").asText(), "no mark: as it was");
        Researcher.marked(tools, "[reader r1/0123456789 of J-0042]");
        assertEquals("[reader r1/0123456789 of J-0042] Search the web.", tools.get(0).path("function").path("description").asText());
        assertEquals("Finish.", tools.get(1).path("function").path("description").asText(), "the first tool's alone");
    }
}
