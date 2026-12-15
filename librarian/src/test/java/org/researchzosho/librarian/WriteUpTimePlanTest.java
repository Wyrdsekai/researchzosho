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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * When a research run with a time limit stops its workers, and what its write-up is given: the run on the test's clock, with the stand-in
 * drive of {@link WriteUpPartsTest}, each model call taking the test's minutes. The write-up is reckoned at a turn of one minute.
 */
class WriteUpTimePlanTest {

    static final ObjectMapper J = new ObjectMapper();
    static final long MIN = 60_000L;
    static final String GAP = "what tools survive?";   // the critic's gap: the second round's one sub-question

    @TempDir Path home;
    private String realHome;
    private double scaleWas;
    private final AtomicLong clock = new AtomicLong(0);

    @BeforeEach void before() {
        scaleWas = Researcher.tokenScale; Researcher.tokenScale = 1.0;
        realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate();
        Researcher.Budget.NOW = clock::get;
        Researcher.TURN_MS = () -> MIN;
    }
    @AfterEach void after() {
        Researcher.tokenScale = scaleWas; Researcher.Budget.NOW = System::currentTimeMillis; Researcher.TURN_MS = null;
        System.setProperty("user.home", realHome); Config.invalidate();
    }

    /** What the stand-in was asked, when on the test's clock: its kind and the minute it was asked at. */
    record Call(String kind, long minute, String system, String user, String tools) { }

    /**
     * The stand-in on the test's clock: every model call moves the clock on. A first-round worker's turn and a writer's turn take a minute;
     * the second round's worker searches on, {@code roundTwoStep} minutes a turn, until the run offers it only {@code done} (its time is up),
     * which takes a minute. What the writer is asked is kept by {@code inner}, as {@link WriteUpPartsTest} reads it.
     */
    static final class Clocked implements Researcher.Drive {
        final WriteUpPartsTest.Reports inner;
        final AtomicLong clock;
        final List<Call> calls = new CopyOnWriteArrayList<>();
        long roundTwoStep = 4;
        /** A first-round lane that searches {@code lastExtra} more turns after its notes, so that it closes alone, after the others have ended. */
        String lastLane = null; int lastExtra = 0;
        Clocked(WriteUpPartsTest.Reports inner, AtomicLong clock) { this.inner = inner; this.clock = clock; inner.criticWantsMore = true; }

        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            List<String> n = ResearcherTest.ScriptedDrive.names(tools);
            String system = history.get(0).path("content").asText(), user = history.size() > 1 ? history.get(1).path("content").asText() : "";
            boolean writer = n.contains("write_section") || (n.equals(List.of("done")) && system.contains("write_section"));
            boolean onlyDone = n.equals(List.of("done"));
            long at = clock.get() / MIN;
            if (!writer && !n.equals(List.of("revise")) && GAP.equals(WriteUpPartsTest.Reports.sub(history))) {
                calls.add(new Call(onlyDone ? "stop" : "round-two", at, system, user, String.join(",", n)));
                clock.addAndGet((onlyDone ? 1 : roundTwoStep) * MIN);
                if (onlyDone) return inner.chat(history, tools, maxTokens, toolChoice);
                return ResearcherTest.ScriptedDrive.call("web_search", J.createObjectNode().put("query", "surviving tools " + ResearcherTest.ScriptedDrive.assistantTurns(history)));
            }
            if (!writer && !onlyDone && WriteUpPartsTest.Reports.sub(history).equals(lastLane)) {
                int turns = ResearcherTest.ScriptedDrive.assistantTurns(history);
                if (turns >= 3 && turns < 3 + lastExtra) {
                    calls.add(new Call("worker", at, system, user, String.join(",", n)));
                    clock.addAndGet(MIN);
                    return ResearcherTest.ScriptedDrive.call("web_search", J.createObjectNode().put("query", "more on " + lastLane + " " + turns));
                }
            }
            String kind = !writer ? "worker" : system.contains("You are writing one part of the detail") ? "part" : system.contains("You are writing the opening and the closing") ? "closing" : "writer";
            calls.add(new Call(kind, at, system, user, String.join(",", n)));
            clock.addAndGet(MIN);
            return inner.chat(history, tools, maxTokens, toolChoice);
        }
        @Override public String classify(ArrayNode messages, int maxTokens) { return inner.classify(messages, maxTokens); }
        @Override public int contextWindow() { return inner.contextWindow(); }

        long first(String kind) { return calls.stream().filter(c -> c.kind().equals(kind)).mapToLong(Call::minute).min().orElse(-1); }
        long last(String kind) { return calls.stream().filter(c -> c.kind().equals(kind)).mapToLong(Call::minute).max().orElse(-1); }
        long count(String kind) { return calls.stream().filter(c -> c.kind().equals(kind)).count(); }
        List<Long> minutes(String kind) { return calls.stream().filter(c -> c.kind().equals(kind)).map(Call::minute).toList(); }
    }

    static Researcher.Ask timed(int minutes, List<String> subs) { return new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 0, subs, "both", List.of(), minutes); }
    static final List<String> THREE = List.of("lane one", "lane two", "lane three");

    /** The run with one worker at a time, so that the write-up's estimate holds the closing turns of one: ten minutes at a turn of one. */
    static Researcher.Result run(Clocked d, Researcher.Ask ask, List<String> log) { return new Researcher(d, new ResearcherTest.FakeTools(), log::add, 1).run(ask, ""); }

    // ---- today's timing, pinned before the change ----

    /**
     * A 60-minute run whose reports fit the writer's room: the first round's three workers take twelve minutes, the critic sends one gap
     * round, and its worker searches four minutes a turn until its time is up, which is when the write-up's estimate (eight minutes: eight
     * sections at a minute each) and the worker's wind-down (five minutes: a turn in flight at the four minutes its turns took this round,
     * and its summary at the minute the first round's summaries took) no longer fit before the limit: offered only done at minute 48, the
     * first turn at or past 47. The write-up then starts at 49, in one conversation, from every report whole: by the 52 it was planned to
     * begin at. (Until 2026-12-14 the estimate held the worker's two closing turns at a minute each, the worker was offered only done at
     * 52, and the write-up began at 53, a minute after it was planned to.)
     */
    @Test
    void aTimedRunWhoseReportsFitStopsItsWorkersWhereTheOneConversationsWriteUpStillFits() {
        Clocked d = new Clocked(new WriteUpPartsTest.Reports(1, 0), clock);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = run(d, timed(60, THREE), log);
        assertEquals(12, d.count("worker"), "three workers of four turns: " + d.calls.stream().map(c -> c.kind() + "@" + c.minute()).toList());
        assertEquals(List.of(12L, 16L, 20L, 24L, 28L, 32L, 36L, 40L, 44L), d.minutes("round-two"), "the gap's worker searches on");
        assertEquals(List.of(48L), d.minutes("stop"), "its time is up at the first turn at or past 47: 60 minutes less the write-up's eight and the worker's wind-down of five");
        assertEquals(49, d.first("writer"), "the write-up starts when the worker has closed");
        assertEquals(0, d.count("part") + d.count("closing"), "one conversation");
        List<WriteUpPartsTest.Asked> w = d.inner.writer;
        assertEquals(3, w.size(), "Answer, Sources, done");
        List<String> pieces = WriteUpPartsTest.pieces(r.evidence());
        assertTrue(w.get(0).user().endsWith("EVIDENCE:\n" + Researcher.coverage(pieces) + "\n" + String.join("\n\n", pieces) + WriteUpPartsTest.WRITE_FIRST), "every report whole: " + w.get(0).user());
        assertTrue(log.stream().noneMatch(l -> l.contains("parts")), log.toString());
        assertTrue(r.answer().startsWith("## Answer"), r.answer());
    }

    // ---- the write-up's time, kept for the parts ----

    /** The stand-in whose workers' reports do not fit the writer's room: twenty notes of 600 characters each, two to a part. */
    Clocked large() { return new Clocked(new WriteUpPartsTest.Parted(), clock); }

    static void partsOff() throws IOException { Config.set(Researcher.PARTS_SETTING, "off"); Config.invalidate(); }

    /**
     * A 60-minute run whose reports will not fit: the forecast at the gap's worker (three reports in of about 3,100 tokens, one to come)
     * is two parts, the write-up in parts reckoned at fourteen minutes (the one conversation's eight, and six turns of the parts) beside the
     * worker's wind-down of five, so the workers stop at 44, four minutes before the 48 with the parts switched off. The two parts run, then
     * the closing, and the run ends within its hour. The log and the trace say what was kept and why, and how much of it is the wind-down.
     */
    @Test
    void aTimedRunWhoseReportsWillNotFitStopsItsWorkersEarlierByThePartsTimeAndWritesInParts(@TempDir Path tmp) throws Exception {
        Clocked off = large();
        partsOff();
        run(off, timed(60, THREE), new CopyOnWriteArrayList<>());
        assertEquals(List.of(48L), off.minutes("stop"), "with the parts off: the one conversation's eight minutes and the worker's wind-down of five");
        assertEquals(0, off.count("part"));
        Config.set(Researcher.PARTS_SETTING, "on"); Config.invalidate();

        clock.set(0);
        Clocked d = large();
        List<String> log = new CopyOnWriteArrayList<>();
        LibraryStore traces = new LibraryStore(tmp.resolve("traces")); traces.init();
        Researcher researcher = new Researcher(d, new ResearcherTest.FakeTools(), log::add, 1);
        researcher.trace(RunTrace.open(traces, "J-0001"));
        Researcher.Result r = researcher.run(timed(60, THREE), "");
        assertEquals(List.of(12L, 16L, 20L, 24L, 28L, 32L, 36L, 40L), d.minutes("round-two"));
        assertEquals(List.of(44L), d.minutes("stop"), "nineteen minutes before the limit: the one conversation's eight, the parts' six and the wind-down's five");
        assertEquals(List.of(45L, 46L, 47L, 48L, 49L, 50L), d.minutes("part"), "two parts of two sections and the close");
        assertEquals(List.of(51L, 52L, 53L, 54L), d.minutes("closing"));
        assertTrue(d.last("closing") + 1 <= 60, "the report is written within the hour");
        assertEquals(List.of("Answer", "Detail of lane one", "Detail of lane two", "Detail of lane three", "Detail of what tools survive?"), WriteUpPartsTest.headings(r.answer()).subList(0, 5), r.answer());
        String said = "write-up: time is kept for writing the report in parts: the 4 reports, 1 of them still to come, come to about ";
        String kept = log.stream().filter(l -> l.startsWith(said)).findFirst().orElseThrow(() -> new AssertionError(log.toString()));
        assertTrue(kept.endsWith(" characters, more than the writer reads at once, so the report is forecast in 2 parts; the workers stop 19.0 min before the limit instead of 13.0, keeping 6.0 min for the parts; "
                + "both times hold 5.0 min for the workers to finish the turn they are in and write their reports"), kept);
        assertTrue(log.contains("write-up: written in 2 parts from the workers' 4 reports, each read whole, and closed in one more"), log.toString());
        String traced = Files.readString(RunTrace.fileFor(traces, "J-0001"));
        String event = traced.lines().filter(l -> l.contains("\"capture\":\"write_up_time_kept\"")).findFirst().orElse("");
        assertTrue(event.startsWith("{\"capture\":\"write_up_time_kept\",\"parts\":2,\"parts_kept\":2,\"reports\":4,\"reports_to_come\":1,") && event.contains("\"kept_ms\":" + 6 * MIN + ",\"write_up_ms\":" + 8 * MIN)
                && event.contains("\"wind_down_ms\":" + 5 * MIN), "one line on the trace: " + event);
    }

    /**
     * The bound: a 45-minute run of five large reports and a gap round, its write-up in parts reckoned at seventeen minutes (three parts)
     * and its worker's wind-down at two, keeps the write-up's share, two fifths of 45, eighteen minutes, and no more: the workers stop at
     * 27, the first-round deadline, and the log says that of the three parts the kept time holds two. The first round is not cut. The parts
     * then run as the time allows.
     */
    @Test
    void theWriteUpKeepsAtMostTwoFifthsOfTheRunsTime() {
        Clocked d = large();
        d.roundTwoStep = 1;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = run(d, timed(45, List.of("lane one", "lane two", "lane three", "lane four", "lane five")), log);
        assertEquals(20, d.count("worker"), "the first round whole: five workers of four turns");
        assertEquals(List.of(27L), d.minutes("stop"), "45 less the share of 18: not 26, where the nineteen minutes reckoned would stop it");
        assertTrue(log.stream().anyMatch(l -> l.startsWith("write-up: time is kept for writing the report in parts: the 6 reports, 1 of them still to come,")
                && l.endsWith("so the report is forecast in 3 parts; the workers stop 18.0 min before the limit instead of 10.0, keeping 8.0 min for 2 of the parts (the write-up and the workers' last turns keep at most two fifths of the run's time; "
                        + "the parts it does not fit go to the closing); both times hold 2.0 min for the workers to finish the turn they are in and write their reports")), log.toString());
        assertTrue(d.count("part") > 0 && d.last("closing") + 1 <= 45, "parts as the time allows, within the limit: " + d.calls.stream().map(c -> c.kind() + "@" + c.minute()).toList());
        assertTrue(r.answer().startsWith("## Answer"), r.answer());
    }

    /**
     * The critic's round gives way to the parts: a 41-minute run of five large lanes, its first round 24 minutes, the last lane closing alone.
     * With the parts off its critic sends the gap round (41 - 8 - 24 leaves nine minutes, of which the round's own wind-down takes two: its
     * one reader's turn in flight and its summary, more than a round's four left). With the write-up in three parts reckoned at sixteen
     * minutes and the round's wind-down at two, the share of 16.4 leaves 0.6: no second round, and the line says what the time is kept for
     * before the critic says it has none.
     */
    @Test
    void theCriticsRoundGivesWayToTheParts() throws Exception {
        List<String> five = List.of("lane one", "lane two", "lane three", "lane four", "lane five");
        Clocked off = large();
        off.lastLane = "lane five"; off.lastExtra = 4;
        partsOff();
        run(off, timed(41, five), new CopyOnWriteArrayList<>());
        assertFalse(off.minutes("round-two").isEmpty(), "with the parts off, the gap round runs: " + off.calls.stream().map(c -> c.kind() + "@" + c.minute()).toList());
        Config.set(Researcher.PARTS_SETTING, "on"); Config.invalidate();
        clock.set(0);
        Clocked d = large();
        d.lastLane = "lane five"; d.lastExtra = 4;
        List<String> log = new CopyOnWriteArrayList<>();
        run(d, timed(41, five), log);
        assertEquals(24, d.count("worker"), "the first round whole");
        assertTrue(d.minutes("round-two").isEmpty() && d.minutes("stop").isEmpty(), "no gap round");
        int kept = -1, critic = -1;
        for (int i = 0; i < log.size(); i++) { if (log.get(i).startsWith("write-up: time is kept for writing the report in parts: the 5 reports come to about ")) kept = i; if (log.get(i).startsWith("critic: 1 gap(s) but ")) critic = i; }
        assertTrue(kept >= 0 && critic > kept, "said, then the critic: " + log);
        assertTrue(log.get(kept).endsWith("so the report is forecast in 3 parts; the workers stop 16.4 min before the limit instead of 10.0, keeping 6.4 min for 2 of the parts (the write-up and the workers' last turns keep at most two fifths "
                + "of the run's time; the parts it does not fit go to the closing); both times hold 2.0 min for the workers to finish the turn they are in and write their reports"), log.get(kept));
        assertTrue(d.count("part") > 0, "parts written: " + d.calls.stream().map(c -> c.kind() + "@" + c.minute()).toList());
    }

    /**
     * A 30-minute run too short for any part: the share, twelve minutes, leaves two beside the one conversation's ten, less than a part's
     * three. Nothing is kept: its workers stop at 20 as today, and its requests are those of the same run with the parts switched off,
     * request for request; no line says time was kept.
     */
    @Test
    void aRunTooShortForAnyPartIsTimedAsTodayRequestForRequest() throws Exception {
        Clocked on = large();
        on.roundTwoStep = 1;   // a minute a turn: the stop shows the minute it falls on
        List<String> log = new CopyOnWriteArrayList<>();
        run(on, timed(30, THREE), log);
        clock.set(0);
        partsOff();
        Clocked off = large();
        off.roundTwoStep = 1;
        run(off, timed(30, THREE), new CopyOnWriteArrayList<>());
        assertEquals(List.of(20L), on.minutes("stop"), "30 less the one conversation's ten: not 18, where the share's twelve would stop it");
        assertEquals(requests(off), requests(on), "request for request");
        assertTrue(log.stream().noneMatch(l -> l.startsWith("write-up: time is kept")), log.toString());
        assertEquals(0, on.count("part"));
    }

    /** A report asked for a length of its own is written in one conversation: no time is kept for parts, and its run is timed as today. */
    @Test
    void aReportAskedForALengthOfItsOwnKeepsTodaysTiming() {
        Clocked d = large();
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(d, new ResearcherTest.FakeTools(), log::add, 1);
        r.options(new ReportOptions("short", "", ""));
        r.run(timed(60, THREE), "");
        assertEquals(List.of(48L), d.minutes("stop"), "as with the parts off");
        assertTrue(log.stream().noneMatch(l -> l.startsWith("write-up: time is kept")), log.toString());
        assertEquals(0, d.count("part"));
    }

    /** Every request, the minute it was asked at (a first-round worker's turns in the order the threads took them, so without it), sorted. */
    static List<String> requests(Clocked d) {
        return d.calls.stream().map(c -> c.kind() + "@" + (c.kind().equals("worker") ? "-" : String.valueOf(c.minute())) + "|" + c.tools() + "|" + c.system() + "|" + c.user()).sorted().toList();
    }

    /**
     * The forecast: the reports in at their sizes, the ones to come at their mean, the run's own blocks, packed as the write-up packs them;
     * nothing before a report is in, when they fit whole, or make one group. It counts the groups {@link Researcher.Parts#of} makes of
     * reports of those sizes.
     */
    @Test
    void thePartsAreForecastFromTheReportsInAndTheOnesToCome() {
        assertEquals(0, Researcher.partsForecast(List.of(), 5, 0, 32_000), "no report in: no size to go by");
        assertEquals(0, Researcher.partsForecast(List.of(2000, 2000), 2, 0, 32_000), "8,000 tokens fit the room of 8,960");
        assertEquals(2, Researcher.partsForecast(List.of(3100, 3100, 3100), 1, 0, 32_000));
        assertEquals(3, Researcher.partsForecast(List.of(3100, 3100, 3100, 3100, 3100), 1, 0, 32_000));
        assertEquals(3, Researcher.partsForecast(List.of(3100, 3100), 1, 3000, 32_000), "the run's own blocks come off every part's room: one report a part");
        assertEquals(0, Researcher.partsForecast(List.of(12_000), 0, 0, 32_000), "one large report is one group");
        List<String> reports = new ArrayList<>();
        for (int i = 0; i < 5; i++) reports.add(WriteUpPartsTest.report("lane " + i, 3100, 1));
        assertEquals(Researcher.Parts.of(reports, 32_000).groups().size(), Researcher.partsForecast(reports.stream().map(Researcher::estTokens).toList(), 0, 0, 32_000));
    }

    /**
     * The kept time, on the test's clock: the write-up in parts reckoned whole, kept up to two fifths of the run's time beyond the one
     * conversation's; nothing without a time limit, for one group, or when the share has no room for one part; nothing after the write-up
     * starts, when the first part is still reckoned at the part's time.
     */
    @Test
    void theTimeKeptForThePartsIsBoundedAndSpentWhenTheWriteUpStarts() {
        Researcher.Budget b = new Researcher.Budget(0, 60);
        b.wrapUp(10 * MIN);
        b.keepForParts(16 * MIN, 10 * MIN, 3 * MIN, 2);
        assertEquals(6 * MIN, b.partsMs()); assertEquals(3 * MIN, b.partMs()); assertEquals(2, b.partsKept());
        assertEquals(24 * MIN, b.writeUpShareMs(), "two fifths of the hour");
        clock.set(43 * MIN); assertFalse(b.workersTimeUp(), "43 + 10 + 6 < 60");
        clock.set(44 * MIN); assertTrue(b.workersTimeUp(), "44 + 10 + 6 = 60"); assertTrue(b.keptBinds());
        clock.set(38 * MIN); assertEquals(6.0, b.minutesLeftForWorkers(), 1e-9, "60 - 10 - 6 - 38: the critic's round reckons with the parts' time too"); assertFalse(b.keptBinds());
        assertEquals(3 * MIN, b.readerShareMs(1, 2), "two waves of readers share the 6 minutes before the write-up's 16: 3 each");
        assertFalse(b.writeUpTimeUp(), "38 + 16 < 60: a picture step may start");
        clock.set(45 * MIN); assertTrue(b.writeUpTimeUp(), "45 + 16 > 60: the picture step does not eat the parts' time");
        b.keepForParts(40 * MIN, 10 * MIN, 3 * MIN, 5);
        assertEquals(14 * MIN, b.partsMs(), "the share: 24, of which the one conversation's 10"); assertEquals(4, b.partsKept(), "fourteen minutes hold four parts of three");
        b.keepForParts(16 * MIN, 10 * MIN, 3 * MIN, 1);
        assertEquals(0, b.partsMs(), "one group: no parts");
        Researcher.Budget shortRun = new Researcher.Budget(0, 30);
        shortRun.wrapUp(10 * MIN);
        shortRun.keepForParts(16 * MIN, 10 * MIN, 3 * MIN, 2);
        assertEquals(0, shortRun.partsMs(), "the share of twelve leaves two beside the ten: no room for a part of three");
        // the parts reckoned at their own scale, under the one conversation's: the closing at 5.5 and two parts of 2.5 in 10.5, of which the
        // one conversation's reserve holds 8.5: the workers stop 2 minutes sooner, and the kept time holds both parts
        Researcher.Budget calibrated = new Researcher.Budget(0, 60);
        calibrated.wrapUp(Math.round(8.5 * MIN));
        calibrated.keepForParts(Math.round(10.5 * MIN), Math.round(5.5 * MIN), Math.round(2.5 * MIN), 2);
        assertEquals(2 * MIN, calibrated.partsMs()); assertEquals(2, calibrated.partsKept());
        // and when the whole write-up in parts is reckoned within the one conversation's reserve: no minute more, the plan still stands
        calibrated.keepForParts(8 * MIN, 5 * MIN, Math.round(1.5 * MIN), 2);
        assertEquals(0, calibrated.partsMs(), "the workers stop as today"); assertEquals(Math.round(1.5 * MIN), calibrated.partMs()); assertEquals(2, calibrated.partsKept());
        assertFalse(calibrated.keptBinds(), "nothing kept: no line");
        Researcher.Budget untimed = new Researcher.Budget(0, 0);
        untimed.wrapUp(10 * MIN); untimed.keepForParts(16 * MIN, 10 * MIN, 3 * MIN, 2);
        assertEquals(0, untimed.partsMs());
        b.keepForParts(16 * MIN, 10 * MIN, 3 * MIN, 2);
        b.writing();
        assertEquals(0, b.partsMs(), "the write-up has started: nothing more is kept"); assertEquals(3 * MIN, b.partMs(), "the first part is reckoned at the part's time");
        b.keepForParts(40 * MIN, 10 * MIN, 3 * MIN, 5);
        assertEquals(0, b.partsMs(), "nor kept again");
    }

    /**
     * What the library records of its write-ups: a run in one conversation, its estimate and what it took, no parts; a run in parts, its
     * estimate as a write-up in parts (the one conversation's for the closing and the checks, the parts' turns beside it) and the parts it
     * wrote. Neither holds the workers' wind-down: the estimate is the write-up's own, and the time is the write-up's own, from its start.
     * Each kind has its own correction: the next run in one conversation is not scaled by the write-ups in parts, and a write-up in parts is
     * reckoned from the write-ups in parts (the parts' own overrun here keeps more time for them: the workers stop at 36, not 44).
     */
    @Test
    void theLibraryRecordsEachKindOfWriteUpApartAndEstimatesEachFromItsOwn(@TempDir Path tmp) throws Exception {
        LibraryStore oneLib = new LibraryStore(tmp.resolve("one")); oneLib.init();
        LibraryStore partsLib = new LibraryStore(tmp.resolve("parts")); partsLib.init();   // each run on a library of its own: a record scales the next run's estimate
        Clocked one = new Clocked(new WriteUpPartsTest.Reports(1, 0), clock);
        new Researcher(one, one, new ResearcherTest.FakeTools(), s -> { }, 1, oneLib).run(timed(60, THREE), "");
        clock.set(0);
        Clocked parts = large();
        List<String> log = new CopyOnWriteArrayList<>();
        new Researcher(parts, parts, new ResearcherTest.FakeTools(), log::add, 1, partsLib).run(timed(60, THREE), "");
        List<String> rowsOne = Files.readAllLines(WriteUpTimes.file(oneLib)), rowsParts = Files.readAllLines(WriteUpTimes.file(partsLib));
        assertEquals(1, rowsOne.size(), rowsOne.toString()); assertEquals(1, rowsParts.size(), rowsParts.toString());
        JsonNode first = J.readTree(rowsOne.get(0)), second = J.readTree(rowsParts.get(0));
        assertFalse(first.has("parts"), "one conversation: " + first);
        assertEquals(8 * MIN, first.path("estimate_ms").asLong() / MIN * MIN, "its estimate as the workers stopped: eight sections at a minute, the checks at a short call; the worker's closing turns are its wind-down: " + first);
        assertEquals(3 * MIN, first.path("actual_ms").asLong(), "Answer, Sources and done, a minute each, on the run's clock from the write-up's start");
        assertEquals(2, second.path("parts").asInt(), "in parts: " + second);
        assertEquals(14 * MIN, second.path("estimate_ms").asLong() / MIN * MIN, "the one conversation's eight, and the parts' four reports and two closes at a minute: " + second);
        assertEquals(10 * MIN, second.path("actual_ms").asLong(), "two parts of three calls and the closing's four");
        assertTrue(log.stream().anyMatch(l -> l.equals("write-up: took 10.0 min against an estimate of " + RunPictures.minutes(second.path("estimate_ms").asLong()) + " min for a write-up in 2 parts")), log.toString());
        assertEquals(1, WriteUpTimes.recorded(oneLib)); assertEquals(0, WriteUpTimes.recordedInParts(oneLib));
        assertEquals(0, WriteUpTimes.recorded(partsLib)); assertEquals(1, WriteUpTimes.recordedInParts(partsLib));
        // both rows in one library: each kind's correction from its own row
        WriteUpTimes.record(partsLib, "", first.path("estimate_ms").asLong(), first.path("actual_ms").asLong());
        assertEquals(0.5, WriteUpTimes.correction(partsLib), 1e-9, "the one conversation's own ratio, 3 of 8, clamped: not moved by the parts' 10 of 14");
        assertEquals(10.0 / 14, WriteUpTimes.partsCorrection(partsLib), 0.01, "the parts' own");

        // a library whose write-ups in parts overran their estimates: more time is kept for them
        LibraryStore slow = new LibraryStore(tmp.resolve("slow")); slow.init();
        for (int i = 0; i < 3; i++) WriteUpTimes.record(slow, "", 10 * MIN, 15 * MIN, 2);
        assertEquals(1.0, WriteUpTimes.correction(slow), "no write-up in one conversation recorded: as before");
        assertEquals(1.5, WriteUpTimes.partsCorrection(slow), 1e-9);
        clock.set(0);
        Clocked overrun = large();
        new Researcher(overrun, overrun, new ResearcherTest.FakeTools(), s -> { }, 1, slow).run(timed(60, THREE), "");
        assertEquals(List.of(36L), overrun.minutes("stop"), "fourteen minutes at one and a half, 21, of the share of 24 less the worker's wind-down of five: 19, so the workers stop at 36");

        // a library whose write-ups in parts took half their estimates, and its one conversations nine tenths: in a 61-minute run the write-up
        // in parts is reckoned at seven minutes, within the one conversation's reserve of 7.2, so the workers stop at 52 as they would without
        // it (its time up at 48.8: 61 less the reserve and the worker's wind-down of five); the first part is reckoned beside the closing at the
        // parts' scale (four minutes, not the one conversation's 7.2), so it is written
        LibraryStore quick = new LibraryStore(tmp.resolve("quick")); quick.init();
        for (int i = 0; i < 3; i++) { WriteUpTimes.record(quick, "", 10 * MIN, 9 * MIN); WriteUpTimes.record(quick, "", 10 * MIN, 5 * MIN, 2); }
        clock.set(0);
        Clocked calibrated = large();
        List<String> quickLog = new CopyOnWriteArrayList<>();
        new Researcher(calibrated, calibrated, new ResearcherTest.FakeTools(), quickLog::add, 1, quick).run(timed(61, THREE), "");
        assertEquals(List.of(52L), calibrated.minutes("stop"), "no minute more is kept: the parts fit the one conversation's reserve");
        assertEquals(List.of(53L, 54L, 55L), calibrated.minutes("part"), "the first part written: 53 + 1.5 + 4 is within the 61 minutes, 53 + 1.5 + 7.2 would not be; the second, at 56, is not");
        assertTrue(quickLog.stream().noneMatch(l -> l.startsWith("write-up: time is kept")), "nothing kept, nothing said: " + quickLog);
    }

    /** The record keeps the last twenty of each kind, and a row with no parts, as every row was before, is a write-up in one conversation. */
    @Test
    void theRecordKeepsTheLastTwentyOfEachKind(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        for (int i = 0; i < 25; i++) WriteUpTimes.record(store, "", 10 * MIN, 5 * MIN);
        for (int i = 0; i < 3; i++) WriteUpTimes.record(store, "", 10 * MIN, 12 * MIN, 3);
        assertEquals(20, WriteUpTimes.recorded(store)); assertEquals(3, WriteUpTimes.recordedInParts(store), "the parts' rows are not pushed out by the others, nor push them out");
        for (int i = 0; i < 25; i++) WriteUpTimes.record(store, "", 10 * MIN, 12 * MIN, 3);
        assertEquals(20, WriteUpTimes.recorded(store)); assertEquals(20, WriteUpTimes.recordedInParts(store));
        assertEquals(0.5, WriteUpTimes.correction(store), 1e-9); assertEquals(1.2, WriteUpTimes.partsCorrection(store), 1e-9);
        LibraryStore none = new LibraryStore(tmp.resolve("none")); none.init();
        WriteUpTimes.record(none, "", 10 * MIN, 8 * MIN);
        assertEquals(0.8, WriteUpTimes.partsCorrection(none), 1e-9, "before any write-up in parts: the one conversation's");
    }
}
