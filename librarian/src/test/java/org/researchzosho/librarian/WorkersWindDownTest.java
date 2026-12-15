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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The workers' wind-down in a run with a time limit: a worker that is stopped still ends the turn it is in and writes its report, and the
 * run counts that time when it stops them. Every run here is on the test's clock with the stand-ins of {@link WriteUpTimePlanTest} and
 * {@link WriteUpPartsTest}, no model and no network.
 */
class WorkersWindDownTest {

    static final long MIN = WriteUpTimePlanTest.MIN;
    static final ObjectMapper J = new ObjectMapper();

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

    /**
     * Every request a stand-in is sent, as the program sent it: a model turn's whole conversation and tools, a short call's messages, the
     * minute it was asked at (a worker's turn without it: the threads take their turns in their own order). The date the prompts begin with,
     * the stand-in's own call ids and the random mark of a fence around quoted text are written as placeholders, so the same run reads the
     * same on any day.
     */
    static final class Recorded implements Researcher.Drive {
        final Researcher.Drive inner;
        final AtomicLong clock;
        final List<String> requests = new CopyOnWriteArrayList<>();
        Recorded(Researcher.Drive inner, AtomicLong clock) { this.inner = inner; this.clock = clock; }

        private String at(String text) { return text.contains("YOUR SUB-QUESTION — research THIS") ? "worker" : "@" + clock.get(); }

        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            String h = history.toString();
            requests.add("chat " + at(h) + " " + maxTokens + " " + toolChoice + " " + normal(tools.toString()) + " " + normal(h));
            return inner.chat(history, tools, maxTokens, toolChoice);
        }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            String m = messages.toString();
            requests.add("classify " + at(m) + " " + maxTokens + " " + normal(m));
            return inner.classify(messages, maxTokens);
        }
        @Override public int contextWindow() { return inner.contextWindow(); }

        static String normal(String s) {
            return s.replaceAll("Today is \\d{4}-\\d{2}-\\d{2}\\. ", "Today is DATE. ").replaceAll("\"(c|n\\d+-)\\d{6,}\"", "\"$1#\"")
                    .replaceAll("<<<((?:END )?[A-Z][A-Z ]*) [0-9a-f]{8,}>>>", "<<<$1 #>>>");
        }

        /** The requests, sorted, as one digest. */
        String digest() throws Exception {
            List<String> all = new ArrayList<>(requests);
            all.sort(null);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(String.join("\n", all).getBytes(StandardCharsets.UTF_8)));
        }
    }

    static Researcher.Ask untimed(List<String> subs) { return WriteUpTimePlanTest.timed(0, subs); }

    // ---- what must not change, pinned before the wind-down was counted ----

    /**
     * A run with no time limit, in two rounds, written in parts: its three workers, the critic's gap and its worker, which searches on four
     * minutes a turn until its turns run out, the two parts and the closing. Every request it sends is the one it sent before the
     * workers' wind-down was counted, byte for byte (the digest of the requests as they were, 2026-12-14). A change to a prompt changes
     * the digest: read the requests' difference, and set it anew.
     */
    @Test
    void aRunWithNoTimeLimitSendsTheSameRequests() throws Exception {
        WriteUpTimePlanTest.Clocked clocked = new WriteUpTimePlanTest.Clocked(new WriteUpPartsTest.Parted(), clock);
        Recorded d = new Recorded(clocked, clock);
        Researcher.Result r = new Researcher(d, new ResearcherTest.FakeTools(), s -> { }, 1).run(untimed(WriteUpTimePlanTest.THREE), "");
        assertEquals(12, clocked.count("worker"));
        assertEquals(13, clocked.count("round-two"), "the gap's worker searches until its turns run out: " + clocked.minutes("round-two"));
        assertEquals(1, clocked.count("stop"));
        assertEquals(6, clocked.count("part"));
        assertEquals(4, clocked.count("closing"));
        assertTrue(r.answer().startsWith("## Answer"), r.answer());
        assertEquals(UNTIMED, d.digest(), "the requests changed: " + d.requests.size() + " of them");
    }
    static final String UNTIMED = "b66faf5c39cf0935b0feb71d824b83ef104e71db024d03abd5f95261c69f1945";

    /**
     * A run with an hour whose three workers finish by themselves in twelve minutes, long before their time is up, and whose critic sends no
     * second round: written in one conversation from reports that fit, and in parts from reports that do not. Every request is the one it
     * sent before the workers' wind-down was counted (digests of 2026-12-14).
     */
    @Test
    void aTimedRunWhoseWorkersFinishBeforeTheirStopSendsTheSameRequests() throws Exception {
        WriteUpTimePlanTest.Clocked fit = new WriteUpTimePlanTest.Clocked(new WriteUpPartsTest.Reports(1, 0), clock);
        fit.inner.criticWantsMore = false;
        Recorded one = new Recorded(fit, clock);
        new Researcher(one, new ResearcherTest.FakeTools(), s -> { }, 1).run(WriteUpTimePlanTest.timed(60, WriteUpTimePlanTest.THREE), "");
        assertEquals(12, fit.count("worker"));
        assertEquals(List.of(12L, 13L, 14L), fit.minutes("writer"), "Answer, Sources, done, from minute 12");
        assertEquals(FITS, one.digest(), "the requests changed: " + one.requests.size() + " of them");

        clock.set(0);
        WriteUpTimePlanTest.Clocked large = new WriteUpTimePlanTest.Clocked(new WriteUpPartsTest.Parted(), clock);
        large.inner.criticWantsMore = false;
        Recorded parts = new Recorded(large, clock);
        List<String> log = new CopyOnWriteArrayList<>();
        new Researcher(parts, new ResearcherTest.FakeTools(), log::add, 1).run(WriteUpTimePlanTest.timed(60, WriteUpTimePlanTest.THREE), "");
        assertEquals(12, large.count("worker"));
        assertEquals(List.of(12L, 13L, 14L, 15L, 16L), large.minutes("part"), "two parts: two sections and the close, one section and the close");
        assertEquals(List.of(17L, 18L, 19L, 20L), large.minutes("closing"));
        assertTrue(log.stream().noneMatch(l -> l.startsWith("write-up: time is kept")), "the workers ended before any time kept bound them: " + log);
        assertEquals(IN_PARTS, parts.digest(), "the requests changed: " + parts.requests.size() + " of them");
    }
    static final String FITS = "3fd8bc60140bdcf7ab56b1a2076f6e53dbf2a1a8f3ba43e2fb958ea22f32db8f", IN_PARTS = "80d306f443695e8b9ffaccb33ed4ddfce7e982675bfde5113b5aeb784f2ea40f";

    // ---- the wind-down counted ----

    /**
     * The stand-in on the test's clock with paces of its own, in milliseconds: a first-round worker's turn ({@code turn}), the turn a worker
     * writes its summary in ({@code summary}: it calls done, or is offered only done), a writer's turn ({@code write}). The critic's gap's
     * worker searches on, {@code gapTurn} a turn, until it is offered only done. Every model call is kept with the time it was asked at.
     */
    static final class Paced implements Researcher.Drive {
        final WriteUpPartsTest.Reports inner;
        final AtomicLong clock;
        final List<Call> calls = new CopyOnWriteArrayList<>();
        long turn = MIN, summary = MIN, write = MIN, gapTurn = 4 * MIN;
        record Call(String kind, long at) { }
        Paced(WriteUpPartsTest.Reports inner, AtomicLong clock, boolean gap) { this.inner = inner; this.clock = clock; inner.criticWantsMore = gap; }

        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            List<String> n = ResearcherTest.ScriptedDrive.names(tools);
            String system = history.get(0).path("content").asText();
            boolean writer = n.contains("write_section") || (n.equals(List.of("done")) && system.contains("write_section"));
            boolean onlyDone = n.equals(List.of("done"));
            long at = clock.get();
            if (!writer && !n.equals(List.of("revise")) && WriteUpTimePlanTest.GAP.equals(WriteUpPartsTest.Reports.sub(history))) {
                calls.add(new Call(onlyDone ? "stop" : "round-two", at));
                clock.addAndGet(onlyDone ? summary : gapTurn);
                if (onlyDone) return inner.chat(history, tools, maxTokens, toolChoice);
                return ResearcherTest.ScriptedDrive.call("web_search", J.createObjectNode().put("query", "surviving tools " + ResearcherTest.ScriptedDrive.assistantTurns(history)));
            }
            String kind = !writer ? "worker" : system.contains("You are writing one part of the detail") ? "part" : system.contains("You are writing the opening and the closing") ? "closing" : "writer";
            ObjectNode reply = inner.chat(history, tools, maxTokens, toolChoice);
            boolean summarised = !writer && "done".equals(reply.path("tool_calls").path(0).path("function").path("name").asText());
            calls.add(new Call(summarised ? "summary" : kind, at));
            clock.addAndGet(writer ? write : summarised ? summary : turn);
            return reply;
        }
        @Override public String classify(ArrayNode messages, int maxTokens) { return inner.classify(messages, maxTokens); }
        @Override public int contextWindow() { return inner.contextWindow(); }

        List<Long> at(String kind) { return calls.stream().filter(c -> c.kind().equals(kind)).map(Call::at).toList(); }
        long first(String kind) { return calls.stream().filter(c -> c.kind().equals(kind)).mapToLong(Call::at).min().orElse(-1); }
        long last(String kind) { return calls.stream().filter(c -> c.kind().equals(kind)).mapToLong(Call::at).max().orElse(-1); }
        String timeline() { return calls.stream().map(c -> c.kind() + "@" + c.at() / 1000).toList().toString(); }
    }

    static final long SECOND = 1000L;

    /**
     * The 25-minute run on the test's clock, a turn of 30 s: three first-round workers whose turns take 30 s and whose summaries take 90 s
     * (nine minutes), one critic's gap whose worker searches on a minute a turn until its time is up, and reports that will not fit (two
     * parts). The workers' time is up where the write-up (four minutes), the two parts (three) and the worker's wind-down (2.5: a turn in
     * flight at the minute its turns took, its summary at the 90 s the first round's took) no longer fit: its last turn starts at 15 and
     * ends at 16, its summary ends at 17.5, and the write-up begins there, by the 18 it was planned to begin at; both parts are written,
     * and the closing, within the 25 minutes. Before the wind-down was counted the worker was stopped at 17 and the write-up began at
     * 18.5, half a minute after the 18 it was planned to begin at (its estimate then held the worker's two closing turns at 30 s each), and
     * wrote one of its two parts ("the run's time ran out"), as the real 25-minute run did.
     */
    @Test
    void aTimedRunWhoseWorkersAreStoppedWithATurnInFlightBeginsItsWriteUpWhenPlannedAndWritesThePartsItKept() {
        Researcher.TURN_MS = () -> 30 * SECOND;
        Paced d = new Paced(new WriteUpPartsTest.Parted(), clock, true);
        d.turn = 30 * SECOND; d.summary = 90 * SECOND; d.write = 30 * SECOND; d.gapTurn = MIN;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = new Researcher(d, new ResearcherTest.FakeTools(), log::add, 1).run(WriteUpTimePlanTest.timed(25, WriteUpTimePlanTest.THREE), "");
        assertEquals(9 * MIN, d.first("round-two"), "the first round in nine minutes: " + d.timeline());
        assertEquals(List.of(16 * MIN), d.at("stop"), "the gap's worker is offered only done at 16, its last turn started at 15: " + d.timeline());
        String said = log.stream().filter(l -> l.startsWith("write-up: time is kept for writing the report in parts: the 4 reports, 1 of them still to come, come to about ")).findFirst().orElse("");
        assertTrue(said.endsWith(" so the report is forecast in 2 parts; the workers stop 9.5 min before the limit instead of 6.5, keeping 3.0 min for the parts; both times hold 2.5 min for the workers to finish the turn they are in and write their reports"), log.toString());
        long planned = 25 * MIN - 7 * MIN;   // the limit less what the line keeps for the write-up and the parts: 9.5 less the 2.5 of the wind-down
        assertEquals(17 * MIN + 30 * SECOND, d.first("part"), "the write-up begins when the worker's summary is in");
        assertTrue(d.first("part") <= planned, "by the time it was planned to begin: " + d.timeline());
        assertEquals(2, d.inner.writer.stream().filter(WriteUpPartsTest.Asked::part).map(WriteUpPartsTest.Asked::number).distinct().count(), "both parts written: " + d.timeline());
        assertTrue(log.contains("write-up: written in 2 parts from the workers' 4 reports, each read whole, and closed in one more"), log.toString());
        assertTrue(d.last("closing") + d.write <= 25 * MIN, "within the 25 minutes: " + d.timeline());
        assertTrue(r.answer().startsWith("## Answer"), r.answer());
    }

    /**
     * Long last turns: a 61-minute run whose critic's gap's worker takes four minutes a turn, its reports written in two parts. The worker
     * is offered only done at 44, the first turn at or past 42: 61 less the write-up's eight minutes, the parts' six and the wind-down's
     * five (its four-minute turn in flight and its one-minute summary). The write-up begins at 45, both parts are written and the closing
     * after them. Before the wind-down was counted the worker was stopped at 48, the write-up began at 49 with twelve minutes where it had
     * kept fourteen, and no part wrote a section ("the run's time ran out before the first part").
     */
    @Test
    void longLastTurnsNoLongerTakeTheFirstPartsTime() {
        WriteUpTimePlanTest.Clocked d = new WriteUpTimePlanTest.Clocked(new WriteUpPartsTest.Parted(), clock);
        List<String> log = new CopyOnWriteArrayList<>();
        new Researcher(d, new ResearcherTest.FakeTools(), log::add, 1).run(WriteUpTimePlanTest.timed(61, WriteUpTimePlanTest.THREE), "");
        assertEquals(List.of(12L, 16L, 20L, 24L, 28L, 32L, 36L, 40L), d.minutes("round-two"));
        assertEquals(List.of(44L), d.minutes("stop"));
        assertEquals(List.of(45L, 46L, 47L, 48L, 49L, 50L), d.minutes("part"), "two parts of two sections and the close: " + d.calls.stream().map(c -> c.kind() + "@" + c.minute()).toList());
        assertEquals(List.of(51L, 52L, 53L, 54L), d.minutes("closing"));
        assertTrue(log.stream().noneMatch(l -> l.contains("no part wrote a section")), log.toString());
    }

    /**
     * A second round that would end inside the wind-down is not started: a 33-minute run whose three first-round workers take a minute a
     * turn and three minutes for their summaries (eighteen minutes). The critic's gap would have 33 - 18 - 8 (the write-up) = 7 minutes,
     * of which the round's own wind-down, its reader's turn in flight at a minute and its summary at three, takes four: three are left,
     * fewer than a round's four. The gap is recorded as an open question, and the line says why. Counting no wind-down the critic would
     * read seven minutes and send the round. (Before the wind-down was counted, the critic read the write-up's estimate as the first round's
     * last turn had left it, with the closing turns of however many first-round workers were still running then: here six, fourteen
     * minutes, and one left.)
     */
    @Test
    void aSecondRoundThatWouldEndInsideTheWindDownIsNotStarted() {
        Paced d = new Paced(new WriteUpPartsTest.Reports(1, 0), clock, true);
        d.summary = 3 * MIN;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = new Researcher(d, new ResearcherTest.FakeTools(), log::add, 1).run(WriteUpTimePlanTest.timed(33, WriteUpTimePlanTest.THREE), "");
        assertTrue(d.at("round-two").isEmpty() && d.at("stop").isEmpty(), "no second round: " + d.timeline());
        assertTrue(log.contains("critic: 1 gap(s) but 3 minute(s) left for workers once 4.0 min are kept for them to finish their last turns and write their reports — recorded as open questions, not researched thinly"), log.toString());
        assertTrue(r.openQuestions().contains(WriteUpTimePlanTest.GAP), r.openQuestions().toString());
        assertEquals(18 * MIN, d.first("writer"), "the write-up begins when the critic has read the first round: " + d.timeline());
    }

    /**
     * The bound: a 32-minute run of one first-round worker (six minutes, its summary three) and a gap whose worker takes three minutes a
     * turn. Its wind-down, reckoned from its turns, is six minutes (a three-minute turn in flight and a three-minute summary), but the
     * write-up's share of the run, two fifths, 12.8 minutes, holds 4.8 of it beside the write-up's eight: the worker is offered only done at
     * 21, the first turn at or past 19.2, three fifths of the run, where six minutes would have stopped it at 18. The line says both.
     */
    @Test
    void slowTurnsTakeNoMoreFromTheResearchThanTheWriteUpsShareLeaves(@TempDir Path tmp) throws Exception {
        Paced d = new Paced(new WriteUpPartsTest.Reports(1, 0), clock, true);
        d.summary = 3 * MIN; d.gapTurn = 3 * MIN;
        List<String> log = new CopyOnWriteArrayList<>();
        LibraryStore traces = new LibraryStore(tmp.resolve("traces")); traces.init();
        Researcher researcher = new Researcher(d, new ResearcherTest.FakeTools(), log::add, 1);
        researcher.trace(RunTrace.open(traces, "J-0001"));
        researcher.run(WriteUpTimePlanTest.timed(32, List.of("lane one")), "");
        assertEquals(List.of(6 * MIN, 9 * MIN, 12 * MIN, 15 * MIN, 18 * MIN), d.at("round-two"), d.timeline());
        assertEquals(List.of(21 * MIN), d.at("stop"), "three fifths of 32 is 19.2: " + d.timeline());
        assertTrue(log.contains("workers: they stop 12.8 min before the limit: 4.8 min for them to finish the turn they are in and write their reports (reckoned at 6.0 min from this run's turns, "
                + "but the write-up and the workers' last turns keep at most two fifths of the run's time), 8.0 min for the write-up"), log.toString());
        String traced = Files.readString(RunTrace.fileFor(traces, "J-0001"));
        String event = traced.lines().filter(l -> l.contains("\"capture\":\"workers_wind_down\"")).findFirst().orElse("");
        assertTrue(event.contains("\"wind_down_ms\":" + Math.round(4.8 * MIN) + ",\"wind_down_reckoned_ms\":" + 6 * MIN + ",\"write_up_ms\":" + 8 * MIN + ",\"held_ms\":0,\"turn_ms\":" + 3 * MIN + ",\"closing_turn_ms\":" + 3 * MIN), "one line on the trace: " + event);
    }

    /**
     * What the library records of a write-up after workers that were stopped: the write-up's own estimate (eight sections at a minute, no
     * closing turns of the workers') and its own time, from its first request; the wind-down is in neither. In a library whose write-ups took
     * half their estimates, the write-up is reckoned at half and the wind-down is not: the worker of the 60-minute run of four-minute turns
     * stops at 52, 60 less the write-up's four and the wind-down's five, and the line says so.
     */
    @Test
    void theLibraryRecordsTheWriteUpsOwnTimeAndScalesNoWindDown(@TempDir Path tmp) throws Exception {
        LibraryStore lib = new LibraryStore(tmp.resolve("lib")); lib.init();
        WriteUpTimePlanTest.Clocked d = new WriteUpTimePlanTest.Clocked(new WriteUpPartsTest.Reports(1, 0), clock);
        new Researcher(d, d, new ResearcherTest.FakeTools(), s -> { }, 1, lib).run(WriteUpTimePlanTest.timed(60, WriteUpTimePlanTest.THREE), "");
        assertEquals(List.of(48L), d.minutes("stop"));
        List<String> rows = Files.readAllLines(WriteUpTimes.file(lib));
        assertEquals(1, rows.size(), rows.toString());
        JsonNode row = J.readTree(rows.get(0));
        assertEquals(8 * MIN, row.path("estimate_ms").asLong(), "the write-up's own estimate: " + row);
        assertEquals(3 * MIN, row.path("actual_ms").asLong(), "its own time, from 49 to 52: " + row);

        LibraryStore half = new LibraryStore(tmp.resolve("half")); half.init();
        for (int i = 0; i < 3; i++) WriteUpTimes.record(half, "", 10 * MIN, 5 * MIN);
        clock.set(0);
        WriteUpTimePlanTest.Clocked scaled = new WriteUpTimePlanTest.Clocked(new WriteUpPartsTest.Reports(1, 0), clock);
        List<String> log = new CopyOnWriteArrayList<>();
        new Researcher(scaled, scaled, new ResearcherTest.FakeTools(), log::add, 1, half).run(WriteUpTimePlanTest.timed(60, WriteUpTimePlanTest.THREE), "");
        assertEquals(List.of(52L), scaled.minutes("stop"), "the first turn at or past 51: " + scaled.calls.stream().map(c -> c.kind() + "@" + c.minute()).toList());
        assertTrue(log.contains("workers: they stop 9.0 min before the limit: 5.0 min for them to finish the turn they are in and write their reports, 4.0 min for the write-up"), log.toString());
    }
}
