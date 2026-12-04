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
import org.researchzosho.Stopping;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.Declined;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The report's cite-check reads its clauses side by side when its judge is a hosted model, and applies what was decided in the order of
 * the sentences: the report, its marks, its counts and its problem lines come out as they would have one clause after another
 * (2026-12-02). A stand-in judge that answers by the words of each sentence, latches where the test needs reads to meet, a library of the
 * test's own; no model, no network, and no wait on time but a bounded latch.
 */
class CiteCheckSideBySideTest {
    static final ObjectMapper J = new ObjectMapper();
    @TempDir Path tmp;
    private String realHome;

    @BeforeEach void scratchHome() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
    }
    @AfterEach void back() { System.setProperty("user.home", realHome); Config.invalidate(); PageCheck.useGetter(null); }

    static final String PAGE = "The old town kept its grain in a stone hall near the river. " + "Plain filler words follow here and say nothing more. ".repeat(30);
    /** A passage of the page: what the second read of a "bridge" sentence gives, which sets the judge's no aside. */
    static final String OVERRULE = "kept its grain in a stone hall";
    static final String[] KINDS = {"harbour", "granary", "bridge", "quarry"};
    static final String[] SITES = {"alder", "birch", "cedar", "dogwood", "elm", "fir", "ginkgo", "hazel", "ivy", "juniper", "larch", "maple", "oak", "pine",
            "rowan", "spruce", "teak", "walnut", "willow", "yew", "aspen", "beech", "cypress", "holly", "laurel", "myrtle", "olive", "poplar"};

    /** The test's library: pages [1] to [8] read this run, [9] the writer's own address that nobody read, [10] a reference with no page. */
    record Fixture(LibraryStore store, List<CiteCheck.Ref> refs, Set<Integer> unread) { }

    Fixture fixture() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        List<CiteCheck.Ref> refs = new ArrayList<>();
        for (int n = 1; n <= 10; n++) {
            String url = "https://example.org/page-" + n;
            if (n <= 8) RawCapture.capture(store, url, PAGE, "Town page", "test", "");
            refs.add(new CiteCheck.Ref(n, url, "", "Town page"));
        }
        return new Fixture(store, refs, Set.of(9));
    }

    /**
     * A report of {@code n} cited sentences, a harbour (supported), a granary (unsupported, no passage), a bridge (unsupported, then set
     * aside by the passage of the second read) and a quarry (cannot tell) in turn; after the first, a sentence the mechanical pass settles
     * and one that cites the writer's own address (neither may hold a place among the most while the first is read), and later a sentence
     * of two clauses and one whose reference has no page.
     */
    static String report(int n) {
        StringBuilder b = new StringBuilder("## Answer\n\n");
        for (int i = 0; i < n; i++) {
            b.append("The ").append(KINDS[i % KINDS.length]).append(" in ward ").append(SITES[i]).append(" held grain through the long winter [").append(1 + i % 8).append("]. ");
            if (i == 0) b.append("The old town kept its grain in a stone hall near the river [2]. The quarry in ward omega was cut by the writer's own reckoning [9]. ");
            if (i == 5) b.append("The harbour in ward kappa was dredged by hand [3], and the granary in ward sigma was enlarged by the guild [4]. ");
            if (i == 9) b.append("The bridge in ward zeta stood on old piles [10]. ");
        }
        return b.toString();
    }

    /** The sites of a text in the order its sentences name them: the order the check meets their clauses. */
    static List<String> sitesOf(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("ward (\\p{L}+)").matcher(text);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    static String siteOf(String sentence) { Matcher m = Pattern.compile("ward (\\p{L}+)").matcher(sentence); return m.find() ? m.group(1) : ""; }

    /** Each clause of {@code text} the check decides, by its words, with its number among them: what the lane of its reads is named after. */
    static Map<String, Integer> numbers(Fixture fx, String text) {
        Map<String, Integer> out = new HashMap<>();
        int k = 0;
        for (String s : CiteCheck.statements(text)) {
            if (s.length() < 25 || CiteCheck.markers(s).isEmpty()) continue;
            CiteCheck.Split sp = CiteCheck.split(s, fx.refs());
            if (!sp.mapped()) continue;
            for (CiteCheck.Clause c : sp.clauses()) if (!CiteCheck.read(fx.store(), c, fx.unread()).readable().isEmpty()) out.put(c.claim(), ++k);
        }
        return out;
    }

    /** One read of the stand-in judge: the sentence, whether it asked for the passage, and what its thread carried. */
    record Call(String sentence, boolean quote, Thread thread, Declines.Step step, String keptIn, String stage, String phone) { }

    /** A judge that answers by the words of the sentence it is asked about, counting its reads and how many are in it at once. */
    static final class Judge implements Researcher.Drive {
        final AtomicInteger calls = new AtomicInteger(), inside = new AtomicInteger(), most = new AtomicInteger();
        final List<Call> seen = new CopyOnWriteArrayList<>();
        /** Run with the sentence before the answer: a latch to wait on, a decline, a stop. */
        volatile Consumer<String> before = s -> { };
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try {
                calls.incrementAndGet();
                String prompt = messages.get(0).path("content").asText();
                String sentence = prompt.substring(prompt.indexOf("SENTENCE:\n") + "SENTENCE:\n".length(), prompt.indexOf("\n\nSOURCE"));
                boolean quote = prompt.contains("\"quote\"");
                seen.add(new Call(sentence, quote, Thread.currentThread(), Declines.currentStep(), Checkpoint.laneNow(), RunTrace.stageNow(), Spend.PHONE.get()));
                spend();
                before.accept(sentence);
                if (sentence.contains("granary")) return quote ? "{\"quote\": \"none\"}" : "{\"verdict\": \"unsupported\"}";
                if (sentence.contains("bridge")) return quote ? "{\"quote\": \"" + OVERRULE + "\"}" : "{\"verdict\": \"unsupported\"}";
                if (sentence.contains("quarry")) return "{\"verdict\": \"cannot-tell\"}";
                return "{\"verdict\": \"supported\"}";
            } finally { inside.decrementAndGet(); }
        }
        /** What the read cost, put where a model client puts it: the run's count when the thread works for one, else the purse of its work. */
        private static void spend() {
            long[] acc = DriveClient.counting();
            if (acc != null) { synchronized (acc) { acc[0] += 100; acc[2] += 10; } return; }
            DriveClient.Purse p = DriveClient.purse();
            if (p != null) p.add("https://openrouter.ai/api", "stand-in", 100, 0, 10);
        }
        Set<String> sites() { Set<String> s = new LinkedHashSet<>(); for (Call c : seen) s.add(siteOf(c.sentence())); return s; }
    }

    /** A budget that counts the turns it grants and is given back, and the threads it refuses one on. */
    static final class Turns extends Researcher.Budget {
        final AtomicInteger granted = new AtomicInteger(), back = new AtomicInteger();
        final List<String> refusedOn = new CopyOnWriteArrayList<>();
        /** When set, a clause's thread takes no turn until it is let go. */
        volatile CountDownLatch gate;
        Turns(int total) { super(total); }
        @Override boolean take() {
            CountDownLatch g = gate;
            if (g != null && Thread.currentThread().getName().equals("cite-check")) await(g);
            boolean t = super.take(); if (t) granted.incrementAndGet(); else refusedOn.add(Thread.currentThread().getName()); return t;
        }
        @Override void giveBack(int n) { back.addAndGet(n); super.giveBack(n); }
    }

    /** Whether {@code t} is waiting for a clause read beside it (in the check's await). */
    static boolean waitsForAClause(Thread t) {
        Thread.State st = t.getState();
        if (st != Thread.State.WAITING && st != Thread.State.TIMED_WAITING) return false;
        for (StackTraceElement f : t.getStackTrace()) if (f.getClassName().endsWith("CiteCheck$Ahead") && f.getMethodName().equals("await")) return true;
        return false;
    }

    static void await(CountDownLatch l) {
        try { assertTrue(l.await(20, TimeUnit.SECONDS), "a latch the test waits on was never released"); }
        catch (InterruptedException e) { throw new IllegalStateException(e); }
    }

    static CiteCheck.Outcome check(Fixture fx, String text, Judge j, Researcher.Budget b, int atOnce) {
        return CiteCheck.run(fx.store(), text, fx.refs(), j, b, fx.unread(), atOnce);
    }

    /** Every part of two outcomes but the decline itself, which is the model's answer, compared on its own. */
    static void sameBut(CiteCheck.Outcome a, CiteCheck.Outcome b) {
        assertEquals(a.text(), b.text()); assertEquals(a.problems(), b.problems());
        assertEquals(List.of(a.checked(), a.supported(), a.unsupported(), a.unmapped(), a.mechanical(), a.overruled(), a.unretrieved()),
                List.of(b.checked(), b.supported(), b.unsupported(), b.unmapped(), b.mechanical(), b.overruled(), b.unretrieved()));
    }

    // 1.
    @Test
    void theReportItsMarksItsCountsAndItsProblemLinesAreTheSameAsOneAfterAnother() throws Exception {
        Fixture fx = fixture();
        String text = report(24);
        Judge one = new Judge(), side = new Judge();
        Researcher.Budget b1 = new Researcher.Budget(0), b8 = new Researcher.Budget(0);
        CiteCheck.Outcome a = check(fx, text, one, b1, 1), b = check(fx, text, side, b8, 8);
        assertEquals(a, b);
        // the report the fixture was made for: every kind of decision and of mark is in it
        assertEquals(1, a.mechanical(), a.toString()); assertEquals(1, a.unretrieved()); assertEquals(1, a.unmapped());
        assertTrue(a.supported() > a.mechanical() && a.unsupported() > 0 && a.overruled() > 0 && a.checked() > a.supported() + a.unsupported(), a.toString());
        assertTrue(a.text().contains("[not supported by the cited source on check]") && a.text().contains("[cites a source that was not read this run]"));
        assertEquals(one.calls.get(), side.calls.get(), "the same reads"); assertEquals(b1.used(), b8.used(), "the same turns");
        assertTrue(side.seen.stream().noneMatch(c -> c.thread() == Thread.currentThread()), "side by side, each read on a thread of its clause");
        assertTrue(one.seen.stream().allMatch(c -> c.thread() == Thread.currentThread()), "one after another, every read on the check's own thread: no pool");
    }

    // 2. and the mechanical pass, and a source nobody read, take no place among the eight
    @Test
    void eightClausesAreInTheJudgeAtOnceAndNeverMoreAndOnALocalModelOne() throws Exception {
        Fixture fx = fixture();
        String text = report(24);
        assertEquals(8, CiteCheck.atOnce("https://openrouter.ai/api/v1"));
        Judge side = new Judge();
        CountDownLatch eight = new CountDownLatch(8);
        side.before = s -> { eight.countDown(); await(eight); };   // the first eight wait for one another; every read after them goes at once
        CiteCheck.Outcome b = check(fx, text, side, new Researcher.Budget(0), CiteCheck.atOnce("https://openrouter.ai/api/v1"));
        assertEquals(8, side.most.get(), "eight in the judge at once, never more");

        assertEquals(1, CiteCheck.atOnce("http://127.0.0.1:8080"));
        Judge one = new Judge();
        CiteCheck.Outcome a = check(fx, text, one, new Researcher.Budget(0), CiteCheck.atOnce("http://127.0.0.1:8080"));
        assertEquals(1, one.most.get());
        assertTrue(one.seen.stream().allMatch(c -> c.thread() == Thread.currentThread()));
        assertEquals(a, b);
    }

    // 3.
    @Test
    void whenTheBudgetRunsOutPartWayTheMarksCountsAndTurnsAreThoseOfOneAfterAnother() throws Exception {
        Fixture fx = fixture();
        String text = report(24);
        for (int turns : new int[]{6, 12, 19}) {
            Judge one = new Judge(), side = new Judge();
            Researcher.Budget b1 = new Researcher.Budget(turns);
            Turns b8 = new Turns(turns);
            // no clause's thread takes a turn until the check waits for its first clause: whatever the first fill started, it started on the
            // turns as they stood before any of them was taken (the order the rule must hold against, made certain rather than left to timing)
            b8.gate = new CountDownLatch(1);
            Thread check = Thread.currentThread();
            Thread opener = new Thread(() -> {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (System.nanoTime() < end && !waitsForAClause(check)) Thread.onSpinWait();
                b8.gate.countDown();
            });
            opener.setDaemon(true);
            CiteCheck.Outcome a = check(fx, text, one, b1, 1);
            opener.start();
            CiteCheck.Outcome b = check(fx, text, side, b8, 8);
            assertEquals(a, b, "with " + turns + " turns");
            // the rule that makes it so, whatever the threads' timing: a clause is started only while the turns left cover every clause
            // going, so no turn is ever refused on a clause's own thread; only the check's own thread meets the end of the budget
            assertEquals(List.of(), b8.refusedOn.stream().filter(n -> n.equals("cite-check")).toList(), "a turn refused on a clause's thread, with " + turns + " turns");
            assertFalse(b8.refusedOn.isEmpty(), "the end of the budget was met, on the check's thread");
            assertTrue(a.problems().stream().anyMatch(p -> p.startsWith("cite-check stopped after ")), "the turns ran out part-way: " + a.problems());
            // the turns counter shows what one after another shows: every turn there was, and not one read more than it made
            assertEquals(b1.used(), b8.used()); assertEquals(turns, b8.used());
            assertEquals(one.calls.get(), side.calls.get()); assertEquals(one.sites(), side.sites(), "the same clauses read");
            // a clause whose most the turns left no longer covered was read one after another, on the check's own thread; with 12 the turns
            // run out at the end of a clause, so the one after it is refused its first turn and reads nothing
            assertTrue(side.seen.stream().anyMatch(c -> c.thread() != Thread.currentThread()));
            assertEquals(turns != 12, side.seen.stream().anyMatch(c -> c.thread() == Thread.currentThread()), "with " + turns + " turns");
        }
    }

    // 4.
    @Test
    void aDeclineLeavesThatClauseAndEveryOneAfterItUncheckedThoughLaterOnesWereDecided() throws Exception {
        Fixture fx = fixture();
        String text = report(24);
        List<String> order = new ArrayList<>(sitesOf(text));   // alder, birch, cedar, dogwood, elm, fir, kappa, sigma, ginkgo, hazel…
        order.remove("omega");   // the writer's own address: not read
        Declined no = new Declined("stand-in", "I will not check this sentence.", Declined.How.WORDS);
        Judge one = new Judge();
        one.before = s -> { if (s.contains("cedar")) throw no; };
        Researcher.Budget b1 = new Researcher.Budget(0);
        CiteCheck.Outcome a = check(fx, text, one, b1, 1);

        // side by side, the cedar clause (the third the judge reads) declines only once the seven after it have been asked: five started at
        // first with it, and the two the window took in as the check applied the first two
        Judge side = new Judge();
        List<String> after = order.subList(order.indexOf("dogwood"), order.indexOf("hazel") + 1);
        CountDownLatch later = new CountDownLatch(after.size());
        Set<String> asked = ConcurrentHashMap.newKeySet();
        side.before = s -> {
            if (after.contains(siteOf(s)) && asked.add(siteOf(s))) later.countDown();
            if (s.contains("cedar")) { await(later); throw no; }
        };
        Turns b8 = new Turns(0);
        RunTrace trace = RunTrace.open(fx.store(), "J-decline");
        Map<String, Integer> number = numbers(fx, text);
        CiteCheck.Outcome b;
        try (var run = trace.enter(trace.lane("run")); var lanes = trace.then("cite-check", true)) { b = check(fx, text, side, b8, 8); }

        sameBut(a, b);
        assertNotNull(a.declined()); assertNotNull(b.declined());
        assertTrue(b.problems().get(b.problems().size() - 1).startsWith("the model declined to check the citation of this sentence (see Declined); it and the sentences after it are unchecked"), b.problems().toString());
        assertEquals(3, b.checked() - b.mechanical(), "the two before it, as decided, and the cedar clause counted as read; nothing after it");
        assertEquals(Set.of("alder", "birch", "cedar"), one.sites());
        assertEquals(new LinkedHashSet<>(order.subList(order.indexOf("alder"), order.indexOf("hazel") + 1)), new HashSet<>(side.sites()), "the clauses after it were read, and their decisions dropped");
        // the turns of the dropped clauses go back to the budget (dogwood 1, elm 1, fir 2, kappa 1, sigma 2, ginkgo 2, hazel 1): the turns
        // left after the check are the ones one after another leaves, though those reads were made
        assertEquals(4, b1.used(), "alder 1, birch 2, cedar 1 (its first read, declined)");
        assertEquals(4, b8.used());
        assertEquals(10, b8.back.get()); assertEquals(14, b8.granted.get());
        // the trace says of each dropped clause's lane that it was read ahead and dropped, with the turns it gave back
        Map<String, Integer> droppedLanes = new HashMap<>();
        for (String l : Files.readAllLines(RunTrace.fileFor(fx.store(), "J-decline"), StandardCharsets.UTF_8)) {
            JsonNode j = J.readTree(l);
            if (j.path("dropped").asBoolean(false)) droppedLanes.put(j.path("lane").asText(), j.path("turns_back").asInt());
        }
        Map<String, Integer> want = new HashMap<>();
        for (Map.Entry<String, Integer> e : number.entrySet()) if (after.contains(siteOf(e.getKey()))) want.put("check:" + e.getValue(), e.getKey().contains("granary") || e.getKey().contains("bridge") ? 2 : 1);
        assertEquals(want, droppedLanes);
    }

    // 5.
    @Test
    void maxChecksKeepsTheFirstOnesAndNothingPastItIsRead() throws Exception {
        Fixture fx = fixture();
        String text = report(24);
        int had = CiteCheck.MAX_CHECKS;
        CiteCheck.MAX_CHECKS = 6;
        try {
            Judge one = new Judge(), side = new Judge();
            CiteCheck.Outcome a = check(fx, text, one, new Researcher.Budget(0), 1), b = check(fx, text, side, new Researcher.Budget(0), 8);
            assertEquals(a, b);
            assertEquals(6, a.checked());
            assertEquals(one.sites(), side.sites(), "no clause past the sixth was read beside the others");
            assertEquals(one.calls.get(), side.calls.get());
        } finally { CiteCheck.MAX_CHECKS = had; }
    }

    // 6.
    @Test
    void aRefusedCallAndAStopAskedMidCheckLeaveRunAsTheyDoOneAfterAnother() throws Exception {
        Fixture fx = fixture();
        String text = report(24);
        // a cap refuses the elm clause's read: that clause cannot be told, the check goes on, and nothing leaves run
        Consumer<String> refuse = s -> { if (s.contains("elm")) throw new Gated.Refused("The monthly cap of the entry is reached.", null, Gated.Refused.CAP); };
        Judge one = new Judge(), side = new Judge();
        one.before = refuse; side.before = refuse;
        CiteCheck.Outcome a = check(fx, text, one, new Researcher.Budget(0), 1), b = check(fx, text, side, new Researcher.Budget(0), 8);
        assertEquals(a, b);
        assertEquals(one.calls.get(), side.calls.get());

        // a person stops the run while the elm clause is read: every read after it meets the stop on its own thread, and run returns. Side
        // by side, the elm clause waits for every read before it, and every read after it waits for the stop, as one after another they
        // come before and after it
        List<String> order = sitesOf(text);
        int elm = order.indexOf("elm");
        CiteCheck.Outcome[] outs = new CiteCheck.Outcome[2];
        int[] before = {0};
        int i = 0;
        for (int most : new int[]{1, 8}) {
            AtomicBoolean asked = new AtomicBoolean();
            CountDownLatch stopped = new CountDownLatch(1), earlier = new CountDownLatch(before[0]);
            Judge j = new Judge();
            j.before = s -> {
                int at = order.indexOf(siteOf(s));
                if (at == elm) { await(earlier); asked.set(true); stopped.countDown(); }
                else if (at > elm) await(stopped);
                Stopping.check();
                if (at < elm) earlier.countDown();
            };
            outs[i++] = Stopping.within(asked::get, () -> check(fx, text, j, new Researcher.Budget(0), most));
            if (most == 1) for (Call c : j.seen) if (order.indexOf(siteOf(c.sentence())) < elm) before[0]++;
        }
        assertTrue(before[0] >= 4, "reads before the stop: " + before[0]);
        assertEquals(outs[0], outs[1]);
        assertTrue(outs[1].checked() > outs[1].supported() + outs[1].unsupported() + 10, "the reads after the stop could not be told: " + outs[1]);
    }

    // 7.
    @Test
    void theSecondChecksOfTheRevisedSentencesAreReadSideBySideAndAppliedInTheLoopsOrder() throws Exception {
        Fixture fx = fixture();
        List<String> revisions = List.of(
                "The harbour in ward alder held grain through the long winter [1].",
                "The granary in ward birch held grain through the long winter [2], and the bridge in ward cedar was mended [3].",
                "The quarry in ward dogwood held grain through the long winter [4].",
                "The bridge in ward elm was cut by the writer's own reckoning [9].",
                "The granary in ward fir held grain through the long winter [5].");
        for (int turns : new int[]{0, 5}) {
            Judge one = new Judge(), side = new Judge();
            Researcher.Budget b1 = new Researcher.Budget(turns), b8 = new Researcher.Budget(turns);
            List<CiteCheck.Outcome> a = new ArrayList<>(), b = new ArrayList<>();
            for (String r : revisions) a.add(CiteCheck.run(fx.store(), r, fx.refs(), one, b1, fx.unread()));
            if (turns == 0) {   // with turns enough, the first reads of the five clauses the judge reads are in it together
                CountDownLatch all = new CountDownLatch(5);
                side.before = s -> { all.countDown(); await(all); };
            }
            try (CiteCheck.Ahead ahead = new CiteCheck.Ahead(fx.store(), fx.refs(), side, b8, fx.unread(), 8)) {
                for (int k = 0; k < revisions.size(); k++) ahead.add(revisions.get(k), "recheck:" + (revisions.size() - k) + "/");
                for (String r : revisions) b.add(ahead.run(r));
            }
            assertEquals(a, b, "with " + turns + " turns");
            assertEquals(b1.used(), b8.used()); assertEquals(one.calls.get(), side.calls.get());
            if (turns == 0) assertTrue(side.most.get() >= 5, "beside one another: " + side.most.get());
            else assertTrue(b.get(b.size() - 1).problems().stream().anyMatch(p -> p.startsWith("cite-check stopped after ")), "the turns ran out among them");
        }
    }

    // 8.
    @Test
    void onTheTraceEachClausesReadsAreInItsLaneBesideTheOthersAndNoneOutside() throws Exception {
        Fixture fx = fixture();
        String text = report(16);
        Map<String, Set<String>> lanesBy = new HashMap<>();
        List<JsonNode> sideLines = null;
        for (int most : new int[]{1, 8}) {
            RunTrace trace = RunTrace.open(fx.store(), "J-side-" + most);
            AtomicLong at = new AtomicLong();   // one clock for every thread, moved only by the judge
            trace.clock(new RunTrace.Clock() {
                @Override public long nanos() { return at.get() * 1_000_000L; }
                @Override public long millis() { return 1_800_000_000_000L + at.get(); }
            });
            Judge j = new Judge();
            CountDownLatch eight = new CountDownLatch(8);
            j.before = s -> { if (most > 1) { eight.countDown(); await(eight); } at.addAndGet(100); };
            Researcher.Drive traced = trace.wrap(j, "judge");
            try (var run = trace.enter(trace.lane("run")); var lanes = trace.then("cite-check", true); var seat = RunTrace.stage(RunTrace.CITE_CHECK)) {
                CiteCheck.run(fx.store(), text, fx.refs(), traced, new Researcher.Budget(0), fx.unread(), most);
            }
            List<JsonNode> lines = new ArrayList<>();
            for (String l : Files.readAllLines(RunTrace.fileFor(fx.store(), "J-side-" + most), StandardCharsets.UTF_8)) lines.add(J.readTree(l));
            Set<String> pairs = new HashSet<>();
            for (JsonNode l : lines) {
                assertNotEquals("outside", l.path("lane").asText(), "a line outside every lane: " + l);
                if (!"classify".equals(l.path("kind").asText())) continue;
                assertEquals(RunTrace.CITE_CHECK, l.path("seat").asText(), "in the stage of the cite-check: " + l);
                String prompt = l.path("messages").path(0).path("content").asText();
                pairs.add(l.path("lane").asText() + " " + siteOf(prompt.substring(prompt.indexOf("SENTENCE:"))));
            }
            lanesBy.put("" + most, pairs);
            if (most > 1) sideLines = lines;
        }
        assertFalse(lanesBy.get("1").isEmpty());
        assertEquals(lanesBy.get("1"), lanesBy.get("8"), "each read in the lane of its clause, check:1, check:2…, as one after another names them");
        // side by side, the first reads of the first eight clauses the judge reads (check:2 is the one the mechanical pass settles) began
        // together and overlap on the test's clock
        List<JsonNode> firsts = new ArrayList<>();
        Set<String> eight = new HashSet<>(), seenLanes = new HashSet<>();
        for (int k = 1; k <= 9; k++) if (k != 2) eight.add("check:" + k);
        for (JsonNode l : sideLines) if ("classify".equals(l.path("kind").asText()) && eight.contains(l.path("lane").asText()) && seenLanes.add(l.path("lane").asText())) firsts.add(l);
        assertEquals(8, firsts.size());
        for (JsonNode x : firsts) for (JsonNode y : firsts) if (x != y)
            assertTrue(x.path("began").asLong() < y.path("began").asLong() + y.path("latency_ms").asLong(), "beside one another: " + x + " / " + y);
    }

    // 9.
    @Test
    void eachClausesThreadCarriesTheRunsCountThePursePhoneStepAndLanes() throws Exception {
        Fixture fx = fixture();
        String text = report(12);
        Map<String, Integer> number = numbers(fx, text);
        long[][] counts = new long[2][];
        int i = 0;
        for (int most : new int[]{1, 8}) {
            Judge j = new Judge();
            long[] count = new long[6], purse = new long[3];
            DriveClient.Purse p = (drive, model, prompt, cached, completion) -> { synchronized (purse) { purse[0] += prompt; purse[2] += completion; } };
            DriveClient.Purse had = DriveClient.useFor(p);
            DriveClient.countInto(count);
            Spend.PHONE.set("phone-test");
            try (var keeps = Checkpoint.lane("run"); var step = Declines.step("write and check a report", true); var seat = RunTrace.stage(RunTrace.CITE_CHECK)) {
                check(fx, text, j, new Researcher.Budget(0), most);
            } finally { DriveClient.countInto(null); DriveClient.useFor(had); Spend.PHONE.remove(); }
            assertEquals(100L * j.calls.get(), count[0]); assertEquals(10L * j.calls.get(), count[2]);
            assertEquals(0, purse[0], "a run's reads go into its count and not into a purse besides");
            counts[i++] = count;
            for (Call c : j.seen) {
                assertEquals("phone-test", c.phone());
                assertTrue(c.step().ends(), "the bar of the step the check is inside: " + c.step());
                assertTrue(c.step().what().startsWith(c.quote() ? "copy the passage of a source" : "say whether a source supports"), c.step().what());
                assertEquals(RunTrace.CITE_CHECK, c.stage());
                assertEquals(most == 1 ? "run" : "run/check:" + number.get(c.sentence()), c.keptIn(), "the job's record keeps each clause's reads in a lane of its own: " + c.sentence());
            }
        }
        assertArrayEquals(counts[0], counts[1], "the run's count is what it is one after another");

        // a check outside a run: the purse of the work takes the reads, on every clause's thread
        Judge j = new Judge();
        long[] purse = new long[3];
        DriveClient.Purse had = DriveClient.useFor((drive, model, prompt, cached, completion) -> { synchronized (purse) { purse[0] += prompt; purse[2] += completion; } });
        try { check(fx, text, j, new Researcher.Budget(0), 8); } finally { DriveClient.useFor(had); }
        assertEquals(100L * j.calls.get(), purse[0]); assertEquals(10L * j.calls.get(), purse[2]);
    }

    // 10.
    @Test
    void howManyAtOnceIsASettingEightOnAHostedJudgeAndOneOnAnyOther() throws Exception {
        for (String hosted : List.of("https://openrouter.ai/api/v1", "https://api.anthropic.com", "https://api.openai.com/v1", "bedrock:us-east-1", "https://api.deepseek.com"))
            assertEquals(8, CiteCheck.atOnce(hosted), hosted);
        for (String local : List.of("http://127.0.0.1:8080", "http://localhost:11434", "", "http://192.168.1.20:8080")) assertEquals(1, CiteCheck.atOnce(local), local);
        Settings.Setting s = Settings.KNOWN.stream().filter(x -> x.key().equals(CiteCheck.AT_ONCE)).findFirst().orElseThrow();
        assertEquals(Settings.Kind.number, s.kind());

        // the run's judge: the judge seat when one is set, else the drive the run is on
        Researcher local = new Researcher(new Judge(), new Judge(), null, x -> { }, 2, null).onDrive("http://127.0.0.1:8080");
        Researcher hosted = new Researcher(new Judge(), new Judge(), null, x -> { }, 2, null).onDrive("https://openrouter.ai/api/v1");
        assertEquals(1, local.checksAtOnce()); assertEquals(8, hosted.checksAtOnce());
        Config.set("RESEARCHZOSHO_JUDGE_DRIVE", "https://api.anthropic.com"); Config.invalidate();
        assertEquals(8, local.checksAtOnce(), "a hosted judge seat beside a local drive");

        Config.set(CiteCheck.AT_ONCE, "3"); Config.invalidate();
        assertEquals(3, CiteCheck.atOnce("https://openrouter.ai/api/v1")); assertEquals(3, CiteCheck.atOnce("http://127.0.0.1:8080"));
        Config.set(CiteCheck.AT_ONCE, "1"); Config.invalidate();
        assertEquals(1, CiteCheck.atOnce("https://openrouter.ai/api/v1"));
        Config.set(CiteCheck.AT_ONCE, "500"); Config.invalidate();
        assertEquals(32, CiteCheck.atOnce("https://openrouter.ai/api/v1"));

        // set by hand to 1, a run's check reads one clause after another on its own thread, whatever the drive
        Config.set(CiteCheck.AT_ONCE, "1"); Config.invalidate();
        Fixture fx = fixture();
        Judge one = new Judge();
        check(fx, report(8), one, new Researcher.Budget(0), hosted.checksAtOnce());
        assertTrue(one.seen.stream().allMatch(c -> c.thread() == Thread.currentThread()));
    }

    /** A report of three sentences, each flagged by the check and revised, each revision passing its second check. */
    static final String ANSWER3 = "The first gears were shaped with simple files (" + RunShapeTest.PAGE_1 + "). The second gears were cut on a lathe ("
            + RunShapeTest.PAGE_1 + "). The third gears were cast in bronze moulds (" + RunShapeTest.PAGE_1 + ").";
    static String revisedOf(String which) { return "The " + which + " gears were finished by hand, as the source says (" + RunShapeTest.PAGE_1 + ")."; }

    // 7 and 8, through a run: the report's check and the second checks of its three revised sentences go side by side when the setting says
    // so, the revisions in the order the revision's loop applies them, and the run comes out as it does one after another
    @Test
    void aRunsTwoChecksReadTheirClausesOnThreadsOfTheirOwnAndTheRunIsTheSame() throws Exception {
        Map<String, Researcher.Filed> filed = new HashMap<>();
        Map<String, List<String>> threads = new HashMap<>();
        Map<String, List<JsonNode>> traces = new HashMap<>();
        for (String most : List.of("1", "8")) {
            Config.set(CiteCheck.AT_ONCE, most); Config.invalidate();
            Path dir = tmp.resolve("run-" + most);
            LibraryStore store = new LibraryStore(dir); store.init();
            GivenAddresses.received("1. Gears — " + RunShapeTest.PAGE_1 + "\n2. Gears — " + RunShapeTest.PAGE_2);
            RunShapeTest.Clock clock = new RunShapeTest.Clock();
            PageCheck.useGetter((url, timeout, lists) -> { clock.advance(40); return new Fetch.Result(url, 200, RunShapeTest.HTML.getBytes(StandardCharsets.UTF_8), "text/html", null); });
            RunShapeTest.ShapeDrive shape = new RunShapeTest.ShapeDrive(clock);
            List<String> on = new CopyOnWriteArrayList<>();
            Researcher.Drive drive = new Researcher.Drive() {
                @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int x, String c) {
                    List<String> names = new ArrayList<>(); for (JsonNode t : tools) names.add(t.path("function").path("name").asText());
                    int turn = 1; for (JsonNode m : history) if ("assistant".equals(m.path("role").asText())) turn++;
                    if (names.contains("revise")) {
                        shape.calls.incrementAndGet(); clock.advance(500);
                        return RunShapeTest.calls(RunShapeTest.fn("revise", RunShapeTest.args().put("n", 1).put("revised", revisedOf("first")).put("why", "by hand")),
                                RunShapeTest.fn("revise", RunShapeTest.args().put("n", 2).put("revised", revisedOf("second")).put("why", "by hand")),
                                RunShapeTest.fn("revise", RunShapeTest.args().put("n", 3).put("revised", revisedOf("third")).put("why", "by hand")));
                    }
                    if (names.contains("write_section") && turn == 1) {
                        shape.calls.incrementAndGet(); clock.advance(500);
                        return RunShapeTest.calls(RunShapeTest.fn("write_section", RunShapeTest.args().put("heading", "Answer").put("text", ANSWER3)),
                                RunShapeTest.fn("write_section", RunShapeTest.args().put("heading", "Sources").put("text", RunShapeTest.PAGE_1)));
                    }
                    return shape.chat(history, tools, x, c);
                }
                @Override public String classify(ArrayNode m, int x) {
                    String prompt = m.get(m.size() - 1).path("content").asText();
                    if (prompt.contains("Does the source support the sentence")) {
                        on.add(Thread.currentThread().getName());
                        return prompt.contains("finished by hand") ? "{\"verdict\": \"supported\"}" : "{\"verdict\": \"unsupported\"}";
                    }
                    return shape.classify(m, x);
                }
                @Override public int contextWindow() { return shape.contextWindow(); }
            };
            RunTrace trace = RunTrace.open(store, "J-run");
            trace.clock(clock);
            Researcher.Drive watched = Declines.watch(drive, "workers", "stand-in", new DeclineJudge(null, m -> "no"), trace);
            Researcher r = new Researcher(trace.wrap(watched, "workers"), trace.wrap(watched, "judge"), new RunShapeTest.ShapeTools(store, clock), x -> { }, 2, store);
            r.contentJudge(new ContentJudge(null, m -> "no"));
            r.trace(trace);
            filed.put(most, Researcher.file(store, r, new Researcher.Ask(RunShapeTest.ASK, "broad", 0, RunShapeTest.SUBS, "web", List.of(), 0), "patron:did:key:test", "J-run", "asked"));
            threads.put(most, on);
            List<JsonNode> lines = new ArrayList<>();
            for (String l : Files.readAllLines(RunTrace.fileFor(store, "J-run"), StandardCharsets.UTF_8)) lines.add(J.readTree(l));
            traces.put(most, lines);
            PageCheck.useGetter(null);
        }
        assertEquals(6, threads.get("1").size(), "the report's three clauses and the three revised sentences': " + threads);
        assertTrue(threads.get("1").stream().noneMatch(t -> t.equals("cite-check")), "one after another, on the run's own thread");
        assertEquals(Collections.nCopies(6, "cite-check"), threads.get("8"), "side by side, each on a thread of the check's own: the three second checks read ahead in the loop's order, none passed over");
        for (String stat : List.of("cite_checked", "cite_supported", "cite_unsupported", "cite_unmapped", "revised", "revision_kept"))
            assertEquals(filed.get("1").result().stats().path(stat), filed.get("8").result().stats().path(stat), stat);
        assertEquals(3, filed.get("8").result().stats().path("cite_unsupported").asInt(), "the report's three sentences were flagged");
        assertEquals(3, filed.get("8").result().stats().path("revised").asInt(), "the three revisions passed their second checks");
        assertEquals(filed.get("1").result().answer().replaceAll("\\d+(\\.\\d+)? min", "#"), filed.get("8").result().answer().replaceAll("\\d+(\\.\\d+)? min", "#"));
        // the trace names the same lanes, after the same steps
        for (String most : List.of("1", "8")) {
            List<JsonNode> lines = traces.get(most);
            assertTrue(lines.stream().noneMatch(l -> l.path("lane").asText().equals("outside")), most);
            Set<String> checkLanes = new TreeSet<>(lines.stream().filter(l -> l.path("capture").asText().equals("llm_call")).map(l -> l.path("lane").asText()).filter(l -> l.matches("(recheck:\\d+/)?check:\\d+")).toList());
            assertEquals(Set.of("check:1", "check:2", "check:3", "recheck:1/check:1", "recheck:2/check:1", "recheck:3/check:1"), checkLanes, most);
            JsonNode topic = lane(lines, "topic-check").get(0), revise = lane(lines, "revise").get(0);
            for (int k = 1; k <= 3; k++) {
                assertEquals(List.of(topic.path("id").asLong()), ids(lane(lines, "check:" + k).get(0).path("after")), most + ": clause " + k + " waited for the write-up and its topic check");
                assertEquals(List.of(revise.path("id").asLong()), ids(lane(lines, "recheck:" + k + "/check:1").get(0).path("after")), most + ": second check " + k + " waited for the revision");
            }
        }
    }

    static List<JsonNode> lane(List<JsonNode> lines, String name) { return lines.stream().filter(l -> l.path("lane").asText().equals(name) && (l.has("latency_ms") || l.has("ms"))).toList(); }
    static List<Long> ids(JsonNode a) { List<Long> out = new ArrayList<>(); for (JsonNode x : a) out.add(x.asLong()); return out; }
}
