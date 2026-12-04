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
import org.researchzosho.NoLiveChecks;
import org.researchzosho.Stopping;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.ModelWait;
import org.researchzosho.drive.PageGuard;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;
import org.researchzosho.tools.Tool;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * On a model server that says how many calls it answers at once (llama.cpp's slots), a round's readers are opened a few at a time, each
 * keeping its place on the server to its end, and the next opens when one ends; what the run asks of that server outside the readers'
 * turns (the page check's questions, a picture, a tool's own question) goes one call at a time. Nothing else of a run changes: the turns
 * each reader takes, what each is first told, the shares of a turn or time ceiling, a stop, a job parked and resumed. A hosted model, a
 * server that does not say, or the setting at eight or more: everything as before. Stand-in drives, tools, pages and model servers on
 * 127.0.0.1; the slots are the fleet's reading, set by the test; the time ceiling runs on the test's clock.
 */
class OpenReadersTest {
    static final ObjectMapper J = new ObjectMapper();
    /** The run's model server: no call reaches it (the slots are set by the test, the drive is a stand-in); nothing listens there. */
    static final String ADDR = "http://127.0.0.1:9";
    static final String QUESTION = "How were the Antikythera gears made, and what do they show?";
    static final List<String> SUBS = List.of("how were the gears cut?", "who cut the gears?", "what tools survive from the workshop?", "what does the dividing plate show?",
            "how many teeth does the main wheel have?", "what bronze were the gears made of?", "when were the gears first studied?", "how were the gears dated?");
    static final List<String> GAPS = List.of("what did the 1902 divers bring up?", "which museum holds the fragments?", "what did the X-ray scans add?", "who first named the gear train?");
    static final String HTML = "<html><head><title>Gears</title></head><body><p>The Antikythera gears were cut by hand with files, and the teeth are irregular.</p></body></html>";

    @TempDir Path tmp;
    String realHome;
    final List<StandIn> standIns = new ArrayList<>();

    @BeforeEach void scratchHome() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());   // the settings below go to a scratch config, never the machine's own
        Config.invalidate();
        drive(ADDR);
        ModelSlots.OVERRIDE = ModelSlots.plan(4, ModelSlots.SAYS);
    }

    @AfterEach void back() {
        for (StandIn s : standIns) s.close();
        ModelSlots.OVERRIDE = null;
        ModelSlots.forget();
        Researcher.Budget.NOW = System::currentTimeMillis;
        PageCheck.useGetter(null);
        ContentJudge.use(NoLiveChecks.NO);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static void drive(String address) throws IOException { Config.set("RESEARCHZOSHO_DRIVE", address); Config.invalidate(); }
    static void openReaders(String n) throws IOException { Config.set(Researcher.OPEN_READERS, n); Config.invalidate(); }

    static String slug(String s) { return s.toLowerCase().replaceAll("\\W+", "-").replaceAll("^-|-$", ""); }
    static String page(String sub) { return "https://example.org/" + slug(sub); }

    /** How a stand-in reader works its sub-question. */
    enum Way {
        /** search, fetch, note, done: four turns. */
        PLAIN,
        /** search, fetch, done with nothing (bounced), done with no note (bounced), then searches to its last turn, a closing note, done. */
        BOUNCE,
        /** search, fetch, note, then searches until it is told to close. */
        LONG,
        /** the patents first (a pool is made), then search, fetch, note, done. */
        PRIOR_ART
    }

    /**
     * The model of the run. Each reader works as its {@link Way} says; the writer, the plan and the judge as the scripted drive of
     * ResearcherTest; the critic names {@link #gaps} after the first round. It counts each reader's turns by its sub-question, keeps what
     * each was first sent, and counts the readers' turns in flight. A latch can hold the first turns until that many are in flight at once,
     * or hold them in waves; a clock of the lanes can move two minutes with each reader's turn; from {@link #parkAfter} readers' turns on,
     * the model is away and the job parks.
     */
    static final class Readers extends ResearcherTest.ScriptedDrive {
        final Way way;
        final Map<String, AtomicInteger> turns = new ConcurrentHashMap<>();
        final Map<String, String> firstSent = new ConcurrentHashMap<>();
        final AtomicInteger inFlight = new AtomicInteger(), mostInFlight = new AtomicInteger(), readerTurns = new AtomicInteger(), critics = new AtomicInteger();
        volatile CountDownLatch together;
        volatile int[] waveSizes = {};
        volatile List<CountDownLatch> waves = List.of();
        final AtomicInteger firstTurns = new AtomicInteger();
        volatile LaneClock clock;
        volatile int parkAfter = -1;
        volatile List<String> gaps = List.of();
        volatile AtomicInteger onServer, mostOnServer;
        volatile Set<String> bouncing = Set.of();   // these readers bounce to the most, whatever the others do
        final AtomicInteger outsideATurn = new AtomicInteger();   // readers' calls made outside a turn of the workers' gate

        Readers(Way way) { this.way = way; }

        /** The run's model, as a run's drive names it: the model its gate holds at the run's address. */
        @Override public String model() { return "run-model"; }

        /** The readers' first turns go in waves of these sizes, in the order they come: each waits until the rest of its wave has come. */
        void inWaves(int... sizes) { List<CountDownLatch> l = new ArrayList<>(); for (int n : sizes) l.add(new CountDownLatch(n)); waves = l; waveSizes = sizes; }

        static String subOf(ArrayNode history) {
            for (JsonNode m : history) {
                if (!"user".equals(m.path("role").asText())) continue;
                String c = m.path("content").asText("");
                int at = c.indexOf("YOUR SUB-QUESTION — research THIS, and only this:\n");
                if (at < 0) return null;
                String rest = c.substring(at + "YOUR SUB-QUESTION — research THIS, and only this:\n".length());
                int nl = rest.indexOf('\n');
                return (nl < 0 ? rest : rest.substring(0, nl)).strip();
            }
            return null;
        }

        boolean parked() { return parkAfter >= 0 && readerTurns.get() >= parkAfter; }
        int turnsOf(String sub) { AtomicInteger n = turns.get(sub); return n == null ? 0 : n.get(); }
        Map<String, Integer> turnsBySub() { Map<String, Integer> m = new TreeMap<>(); turns.forEach((k, v) -> m.put(k, v.get())); return m; }

        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            if (parked()) throw new ModelWait.Parked();
            String sub = subOf(history);
            if (sub == null) return super.chat(history, tools, maxTokens, toolChoice);   // the writer's turns
            List<String> names = names(tools);
            int turn = assistantTurns(history) + 1;
            if (!DriveClient.inTurn()) outsideATurn.incrementAndGet();
            if (turn == 1) firstSent.put(sub, history.get(0).path("content").asText() + "\n----\n" + history.get(1).path("content").asText());
            int now = inFlight.incrementAndGet();
            mostInFlight.accumulateAndGet(now, Math::max);
            AtomicInteger on = onServer;
            if (on != null) mostOnServer.accumulateAndGet(on.incrementAndGet(), Math::max);
            try {
                CountDownLatch t = together;
                if (turn == 1 && t != null) { t.countDown(); t.await(10, TimeUnit.SECONDS); }
                if (turn == 1 && waveSizes.length > 0) {
                    int i = firstTurns.getAndIncrement(), at = 0;
                    for (int w = 0; w < waveSizes.length; w++) {
                        if (i < at + waveSizes[w]) { CountDownLatch l = waves.get(w); l.countDown(); l.await(10, TimeUnit.SECONDS); break; }
                        at += waveSizes[w];
                    }
                }
                LaneClock c = clock;
                if (c != null) c.advance(2 * 60_000L);
                ObjectNode reply = turn(sub, names, turn);
                turns.computeIfAbsent(sub, x -> new AtomicInteger()).incrementAndGet();
                readerTurns.incrementAndGet();
                return reply;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } finally {
                inFlight.decrementAndGet();
                if (on != null) on.decrementAndGet();
            }
        }

        ObjectNode turn(String sub, List<String> names, int turn) {
            Way way = bouncing.contains(sub) ? Way.BOUNCE : this.way;
            String url = page(sub);
            ObjectNode note = J.createObjectNode().put("claim", "the gears were cut by hand with files").put("source", url).put("quote", "cut by hand with files");
            if (names.equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "closed on the deadline: " + sub));
            if (names.size() == 2 && names.contains("note") && names.contains("done"))
                return way == Way.BOUNCE ? call("note", note) : call("done", J.createObjectNode().put("summary", "closed: " + sub));
            int step = way == Way.PRIOR_ART ? turn - 1 : turn;
            if (way == Way.PRIOR_ART && turn == 1) return call("patents", J.createObjectNode().put("query", "gear trains"));
            if (step == 1) return call("web_search", J.createObjectNode().put("query", slug(sub)));
            if (step == 2) return call("web_fetch", J.createObjectNode().put("url", url));
            return switch (way) {
                case BOUNCE -> step == 3 ? call("done", J.createObjectNode().put("summary", ""))
                        : step == 4 ? call("done", J.createObjectNode().put("summary", "one page read: " + sub))
                        : call("web_search", J.createObjectNode().put("query", slug(sub) + "-" + step));
                case LONG -> step == 3 ? call("note", note) : call("web_search", J.createObjectNode().put("query", slug(sub) + "-" + step));
                default -> step == 3 ? call("note", note) : call("done", J.createObjectNode().put("summary", "cut by hand: " + sub));
            };
        }

        @Override public String classify(ArrayNode messages, int maxTokens) {
            if (parked()) throw new ModelWait.Parked();
            String prompt = messages.get(messages.size() - 1).path("content").asText();
            if (prompt.contains("reviewing research COVERAGE")) {
                if (critics.incrementAndGet() > 1 || gaps.isEmpty()) return "{\"sufficient\": true}";
                ObjectNode v = J.createObjectNode(); v.put("sufficient", false);
                ArrayNode m = v.putArray("missing"); for (String g : gaps) m.add(g);
                return v.toString();
            }
            return super.classify(messages, maxTokens);
        }
    }

    /** The web of the test: a search that names the page of its query, a fetch (through the page check when {@code checked}), the patents of a class. */
    static final class Pages implements Researcher.Tools {
        final AtomicInteger searches = new AtomicInteger(), fetches = new AtomicInteger();
        volatile CountDownLatch together;   // the readers' searches wait here until this many readers are searching at once
        final boolean checked, patents;
        Pages(boolean checked, boolean patents) { this.checked = checked; this.patents = patents; }
        Pages() { this(false, false); }
        @Override public List<Tool> web(String focus) { return web(focus, ContentPolicy.defaults()); }
        @Override public List<Tool> web(String focus, ContentPolicy policy) {
            List<Tool> out = new ArrayList<>();
            out.add(ResearcherTest.tool("web_search", "search", "query", a -> {
                searches.incrementAndGet();
                CountDownLatch t = together;
                if (t != null) { t.countDown(); t.await(10, TimeUnit.SECONDS); }
                return "1. Gears — https://example.org/" + slug(a.path("query").asText("q"));
            }));
            out.add(ResearcherTest.tool("web_fetch", "fetch", "url", a -> {
                fetches.incrementAndGet();
                String url = a.path("url").asText();
                if (!checked) return "TEXT of " + url + ": the Antikythera gears were cut by hand with files.";
                PageCheck.Page p = PageCheck.fetch(url, Duration.ofSeconds(5), policy, focus);
                return p.kept() ? "source: " + url + " — Gears\n" + p.doc().text() : "left out: " + p.leftOut();
            }));
            if (patents) out.add(ResearcherTest.tool("patents", "the patents of a class", "query", a -> { Instruments.pool("pool-gears-1"); return "Twelve patents of the class, kept under pool-gears-1."; }));
            return out;
        }
        @Override public BooleanSupplier exhausted() { return () -> false; }
    }

    record Ran(Readers drive, Pages pages, Researcher r, Researcher.Result result, List<String> log) {
        boolean said(String start) { return log.stream().anyMatch(l -> l.startsWith(start)); }
        int shareTurns() {
            for (String l : log) { int at = l.indexOf("; each has "); if (l.startsWith("readers: ") && at > 0 && l.contains(" of the run's turns kept")) return Integer.parseInt(l.substring(at + 11, l.indexOf(' ', at + 11))); }
            return -1;
        }
    }

    static Ran run(Readers d, Pages p, Researcher.Ask ask, int gate) {
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(d, d, p, log::add, gate, null).onDrive(ADDR);
        Researcher.Result res = r.run(ask, "");
        return new Ran(d, p, r, res, log);
    }

    static Researcher.Ask ask(int maxTurns, int maxMinutes) { return new Researcher.Ask(QUESTION, "broad", maxTurns, SUBS, "both", List.of(), maxMinutes); }

    // ---- A: the readers open at once ----

    @Test
    void withFourSlotsAtMostThreeReadersAreOpenInBothRoundsEachWithTheTurnsItHasTodayAndTheTurnsInFlightReachTheGate() throws Exception {
        Readers d = new Readers(Way.PLAIN);
        d.gaps = GAPS;
        d.together = new CountDownLatch(3);   // the first turns wait until three are in flight
        Ran now = run(d, new Pages(), ask(0, 0), 3);
        assertEquals(2, now.result().rounds());
        assertTrue(now.said("readers: 3 of 8 open at once") && now.said("readers: 3 of 4 open at once"), "both rounds open three at a time: " + now.log());
        assertEquals(3, now.r().readersOpenMost.get(), "never more than three readers open, in either round");
        assertEquals(0, d.together.getCount());
        assertEquals(3, d.mostInFlight.get(), "the readers' turns in flight still reach the gate's three");
        assertEquals(0, d.outsideATurn.get(), "every reader's call is a turn inside the workers' gate, never held by the run's own");
        assertEquals(12, d.turns.size(), "every reader of both rounds ran");
        assertTrue(now.result().openQuestions().isEmpty(), String.valueOf(now.result().openQuestions()));

        // the order before: every reader of a round open at once
        openReaders("8");
        Readers t = new Readers(Way.PLAIN);
        t.gaps = GAPS;
        Ran today = run(t, new Pages(), ask(0, 0), 3);
        assertFalse(today.said("readers: "));
        assertEquals(t.turnsBySub(), d.turnsBySub(), "each reader takes the turns it takes today");
        assertTrue(d.turns.values().stream().allMatch(n -> n.get() == 4));
        assertEquals(today.result().evidence(), now.result().evidence(), "the same evidence, reader by reader");
        assertEquals(today.result().turnsUsed(), now.result().turnsUsed());
    }

    @Test
    void aServerOfThreeSlotsOpensAsManyReadersAsTheGateLetsThrough() throws Exception {
        ModelSlots.OVERRIDE = ModelSlots.plan(3, ModelSlots.SAYS);   // one fewer than its slots would be two, below the gate's three
        Readers d = new Readers(Way.PLAIN);
        d.together = new CountDownLatch(3);
        Ran now = run(d, new Pages(), ask(0, 0), 3);
        assertTrue(now.said("readers: 3 of 8 open at once"), String.valueOf(now.log()));
        assertEquals(3, d.mostInFlight.get(), "as many turns in flight as the gate lets through, as before");
        assertEquals(3, now.r().readersOpenMost.get());
    }

    @Test
    void everyReadersFirstMessageIsWordForWordWhatItIsWithEveryReaderOpen() throws Exception {
        Researcher.Ask priorArt = new Researcher.Ask(QUESTION, "broad", 0, SUBS, "both", List.of(), 0, List.of(), List.of(), List.of("prior-art"));
        // the order before, every first message sent before any reader made a pool: eight open, eight in flight
        openReaders("8");
        Readers before = new Readers(Way.PRIOR_ART);
        before.together = new CountDownLatch(8);
        Ran today = run(before, new Pages(false, true), priorArt, 8);
        assertEquals(0, before.together.getCount(), "all eight first turns were in flight together");
        today.r().beginRound();
        assertTrue(today.r().priorArtStart().contains("pool-gears-1"), "the readers made a pool: a round begun now would be told to go on from it");

        // three at a time: the readers opened after the first made its pool are told what the first three were
        openReaders("");
        Readers d = new Readers(Way.PRIOR_ART);
        Ran now = run(d, new Pages(false, true), priorArt, 3);
        assertTrue(now.said("readers: 3 of 8 open at once"));
        assertEquals(8, d.firstSent.size());
        assertTrue(d.firstSent.values().stream().allMatch(m -> m.contains(Researcher.PRIOR_ART_START)), "every reader starts from the class, as today");
        // each begins with its reader's own mark (2026-12-03: ReaderMarkTest), and after it is word for word what it is with every reader open
        Map<String, String> unmarked = new TreeMap<>();
        for (Map.Entry<String, String> e : d.firstSent.entrySet()) {
            assertTrue(e.getValue().startsWith("[reader r1/"), e.getKey() + ": " + e.getValue().substring(0, Math.min(80, e.getValue().length())));
            unmarked.put(e.getKey(), e.getValue().replaceFirst("^\\[reader [^\\]]+\\] ", ""));
        }
        assertEquals(new TreeMap<>(before.firstSent), unmarked, "every reader's first message, word for word but for its mark");
    }

    @Test
    void underATurnCeilingEveryReaderTakesItsShareWhileTheOthersBounceToTheMost() throws Exception {
        Readers d = new Readers(Way.BOUNCE);
        Ran now = run(d, new Pages(), ask(120, 0), 3);
        int share = now.shareTurns();
        assertTrue(share >= 6, "each reader's share is said: " + now.log());
        assertTrue(now.result().openQuestions().isEmpty(), "no reader is refused its first turn: " + now.result().openQuestions());
        assertEquals(8, d.turns.size());
        for (String sub : SUBS) assertTrue(d.turnsOf(sub) >= share + 1, sub + ": its share and its closing turn, " + d.turnsBySub());

        // the order before, every reader open at once: the ceiling cuts readers short there too (eight readers at the most would take 144
        // turns of the 120), but which reader, and by how much, is decided by which thread comes first, so no more than that is asserted of
        // it. Two lines here once expected one of them at its share or under, and every reader of today at least that many turns: a
        // whole-suite run of 2026-12-03 had all eight at 15, which the order before allows and those lines did not.
        openReaders("8");
        Readers t = new Readers(Way.BOUNCE);
        run(t, new Pages(), ask(120, 0), 3);
        int least = t.turnsBySub().values().stream().mapToInt(Integer::intValue).min().orElseThrow();
        assertTrue(least < Researcher.WORKER_TURNS + 4, "the ceiling cuts a reader short there too: " + t.turnsBySub());
        // a reader that does not bounce wants fewer than its share: unbounded, a bouncing reader takes its cap and four
        Readers free = new Readers(Way.BOUNCE);
        run(free, new Pages(), ask(0, 0), 3);
        assertTrue(free.turns.values().stream().allMatch(n -> n.get() == Researcher.WORKER_TURNS + 4), "every reader bounces to the most: " + free.turnsBySub());
    }

    @Test
    void underATurnCeilingWhatAReaderLeavesOfItsShareGoesToTheReadersAfterIt() throws Exception {
        // the first four readers need four turns each, the last four bounce to the most: today they take what the first four left
        Set<String> bouncing = Set.copyOf(SUBS.subList(4, 8));
        openReaders("8");
        Readers t = new Readers(Way.PLAIN);
        t.bouncing = bouncing;
        run(t, new Pages(), ask(120, 0), 3);
        openReaders("");
        Readers d = new Readers(Way.PLAIN);
        d.bouncing = bouncing;
        Ran now = run(d, new Pages(), ask(120, 0), 3);
        assertTrue(now.shareTurns() > 0, String.valueOf(now.log()));
        for (String sub : SUBS) assertEquals(t.turnsOf(sub), d.turnsOf(sub), sub + ": " + d.turnsBySub() + " against today's " + t.turnsBySub());
        int cap = Math.min(Researcher.WORKER_TURNS, Math.max(Researcher.MIN_WORKER_TURNS, now.shareTurns() - Researcher.BOUNCE_TURNS));
        for (String sub : bouncing) assertEquals(cap + 4, d.turnsOf(sub), "it bounced to the most, past its own share: " + d.turnsBySub());
    }

    @Test
    void aReadersShareIsKeptForItUntilItTakesItAndWhatItLeavesGoesToTheOthers() throws Exception {
        Researcher.Budget b = new Researcher.Budget(200);
        int avail = b.left() - b.kept(), share = avail / 3;
        for (int i = 0; i < avail - 3 * share; i++) assertTrue(b.take());   // nothing left beyond the three shares
        b.readersShare(3, share);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            b.readerOpens();
            for (int i = 0; i < share; i++) assertTrue(b.takeWorker(), "its own share, turn " + (i + 1));
            assertFalse(b.takeWorker(), "past its share, the two others' shares are kept for them");
            // a second reader takes one turn and ends: the rest of its share goes to the others
            assertTrue(other.submit(() -> { b.readerOpens(); try { return b.takeWorker(); } finally { b.readerEnds(); } }).get(10, TimeUnit.SECONDS));
            for (int i = 0; i < share - 1; i++) assertTrue(b.takeWorker(), "what the second left, turn " + (i + 1));
            assertFalse(b.takeWorker());
            // the third, opened last, still has its whole share
            assertEquals(share, other.submit(() -> { b.readerOpens(); try { int n = 0; while (b.takeWorker()) n++; return n; } finally { b.readerEnds(); } }).get(10, TimeUnit.SECONDS));
            b.readerEnds();
            assertEquals(0, b.reservedForReaders());
        } finally { other.shutdownNow(); }
        // eight readers taking their shares side by side, nothing beyond them: none is ever refused a turn of its own
        ExecutorService eight = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 200; round++) {
                Researcher.Budget c = new Researcher.Budget(200);
                int each = (c.left() - c.kept()) / 8;
                for (int i = 0; i < c.left() - c.kept() - 8 * each; i++) assertTrue(c.take());
                c.readersShare(8, each);
                CountDownLatch go = new CountDownLatch(8);
                List<Future<Integer>> refused = new ArrayList<>();
                for (int r = 0; r < 8; r++) refused.add(eight.submit(() -> {
                    c.readerOpens(); go.countDown(); go.await(10, TimeUnit.SECONDS);
                    int no = 0;
                    try { for (int i = 0; i < each; i++) if (!c.takeWorker()) no++; } finally { c.readerEnds(); }
                    return no;
                }));
                int no = 0; for (Future<Integer> f : refused) no += f.get(10, TimeUnit.SECONDS);
                assertEquals(0, no, "round " + round + ": a reader was refused a turn of its own share");
                assertEquals(0, c.reservedForReaders());
            }
        } finally { eight.shutdownNow(); }
    }

    @Test
    void theWriteUpAndTheSecondRoundCountTheReadersAsTheyGo() throws Exception {
        assertEquals(6, Researcher.closingTurns(3, 0, 0, 8), "every reader open: the eight running close, through three lanes, as before");
        assertEquals(2, Researcher.closingTurns(3, 3, 8, 3), "three open of eight: the three open close, the others' turns are in the round");
        assertEquals(2, Researcher.closingTurns(3, 3, 2, 3), "two readers left");
        assertEquals(2, Researcher.closingTurns(3, 1, 8, 1), "one open at a time: its closing turns through its one lane");
        Researcher r = new Researcher(new Readers(Way.PLAIN), new Pages(), s -> { }, 3);
        assertEquals(3, r.inFlight(8), "the gate's number");
        assertEquals(2, r.inFlight(2), "fewer open than the gate lets through: the waves are of those");
    }

    /**
     * The run's time as its lanes see it: each thread of the run has a clock of its own, moved only by the turns taken on it, as a lane of
     * the server is busy only with its own reader's turns. A pool thread that opens a reader in another's place goes on from where that
     * reader left the lane; the run's own thread stands still while the readers work.
     */
    static final class LaneClock {
        static final long BASE = 1_800_000_000_000L;
        final ThreadLocal<long[]> at = ThreadLocal.withInitial(() -> new long[1]);
        long now() { return BASE + at.get()[0]; }
        void advance(long ms) { at.get()[0] += ms; }
    }

    @Test
    void underATimeCeilingEveryReaderHasItsShareOfTheRoundOnTheTestsClock() throws Exception {
        LaneClock clock = new LaneClock();
        Researcher.Budget.NOW = clock::now;
        Readers d = new Readers(Way.LONG);
        d.clock = clock;   // each reader's turn takes two minutes of its lane
        d.inWaves(3, 3, 2);   // the lanes keep pace with one another: a reader opens on the lane that came free, as the server's time would have it
        // 100 minutes: the first round ends at 60; eight readers three at a time go in three waves of 20 minutes each
        Ran now = run(d, new Pages(), ask(0, 100), 3);
        assertTrue(now.said("readers: 3 of 8 open at once"), String.valueOf(now.log()));
        assertTrue(now.log().stream().anyMatch(l -> l.startsWith("readers: ") && l.contains("each has 20 minute(s) from its opening")), String.valueOf(now.log()));
        assertTrue(now.result().openQuestions().isEmpty(), "no reader is left without time: " + now.result().openQuestions());
        assertEquals(8, d.turns.size(), "every reader opened, and none went round again");
        // a reader of the first two waves: ten turns in its twenty minutes and its closing turn; the last wave opens two closing turns late
        // and the round's deadline binds it, so it has two turns fewer; without a share of its own the first readers ran to their cap
        List<Integer> turns = new ArrayList<>(d.turnsBySub().values());
        turns.sort(null);
        assertEquals(List.of(9, 9, 11, 11, 11, 11, 11, 11), turns, String.valueOf(d.turnsBySub()));
        for (String sub : SUBS) assertTrue(now.result().evidence().contains("SUB-QUESTION: " + sub));
    }

    @Test
    void aStopWithReadersNotYetOpenEndsTheRoundAndNoneOfThemOpens() throws Exception {
        Readers d = new Readers(Way.PLAIN);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(d, d, new Pages(), log::add, 3, null).onDrive(ADDR);
        r.stopWhen(() -> d.readerTurns.get() >= 2);
        assertThrows(Stopping.Requested.class, () -> r.run(ask(0, 0), ""));
        assertTrue(log.stream().anyMatch(l -> l.startsWith("readers: 3 of 8 open at once")), String.valueOf(log));
        assertTrue(d.turns.size() <= 3, "only the readers open when it stopped were asked: " + d.turns.keySet());
        assertTrue(d.readerTurns.get() <= 2 + 3, "the readers in a turn when it stopped end it, and no more: " + d.readerTurns.get());
        assertEquals(0, r.readersOpen.get(), "no reader is left open");
    }

    @Test
    void aJobParkedPartWayThroughARoundComesBackWithTheSameReadersDoneAndTheRestRunOnce() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        // the run nobody parked
        Readers d0 = new Readers(Way.PLAIN); Pages t0 = new Pages();
        Researcher.Result whole = new Researcher(d0, d0, t0, s -> { }, 3, null).onDrive(ADDR).run(ask(0, 0), "");

        // the same run as job J-0001, its model away once the readers have made fourteen turns: some readers done, some open, some not opened
        Readers d1 = new Readers(Way.PLAIN); Pages t1 = new Pages();
        d1.parkAfter = 14;
        Checkpoint first = Checkpoint.open(store, "J-0001", "research", "q");
        Researcher r1 = new Researcher(d1, d1, t1, s -> { }, 3, null).onDrive(ADDR).checkpoint(first);
        assertThrows(Stopping.Requested.class, () -> r1.run(ask(0, 0), ""));
        first.close();
        Set<String> done = new HashSet<>(), notOpened = new HashSet<>();
        for (String sub : SUBS) { if (d1.turnsOf(sub) == 4) done.add(sub); if (d1.turnsOf(sub) == 0) notOpened.add(sub); }
        assertFalse(done.isEmpty(), "readers ended before it parked: " + d1.turnsBySub());
        assertFalse(notOpened.isEmpty(), "readers had not opened when it parked: " + d1.turnsBySub());

        // the next process
        Readers d2 = new Readers(Way.PLAIN); Pages t2 = new Pages();
        Checkpoint second = Checkpoint.open(store, "J-0001", "research", "q");
        assertTrue(second.resumed());
        Researcher.Result resumed = new Researcher(d2, d2, t2, s -> { }, 3, null).onDrive(ADDR).checkpoint(second).run(ask(0, 0), "");
        second.close();
        assertEquals(whole.evidence(), resumed.evidence(), "the same evidence, reader by reader");
        assertEquals(whole.answer(), resumed.answer(), "the same report");
        for (String sub : done) assertEquals(0, d2.turnsOf(sub), sub + ": done before it parked, given back and never asked again");
        for (String sub : notOpened) assertEquals(4, d2.turnsOf(sub), sub + ": not opened before it parked, run once, whole");
        for (String sub : SUBS) assertEquals(4, d1.turnsOf(sub) + d2.turnsOf(sub), sub + ": no turn asked twice, " + d1.turnsBySub() + " then " + d2.turnsBySub());
        assertEquals(t0.fetches.get(), t1.fetches.get() + t2.fetches.get(), "no page fetched twice");
        assertEquals(t0.searches.get(), t1.searches.get() + t2.searches.get(), "no search made twice");
    }

    @Test
    void theTraceSaysAReaderOpenedInAnothersPlaceWaitedForThePlanAndForThatReader() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        RunTrace trace = RunTrace.open(store, "J-slots");
        Readers d = new Readers(Way.PLAIN);
        Researcher r = new Researcher(trace.wrap(d, "workers"), trace.wrap(d, "judge"), new Pages(), s -> { }, 3, store).onDrive(ADDR);
        r.trace(trace);
        r.run(new Researcher.Ask(QUESTION + " A brief answer.", "broad", 0, SUBS.subList(0, 4), "both", List.of(), 0), "");
        List<JsonNode> lines = new ArrayList<>();
        for (String l : Files.readAllLines(RunTrace.fileFor(store, "J-slots"), StandardCharsets.UTF_8)) lines.add(J.readTree(l));
        Map<String, List<JsonNode>> turnsOf = new TreeMap<>();
        for (JsonNode l : lines) if (l.path("capture").asText().equals("llm_call") && l.path("lane").asText().startsWith("worker:1.")) turnsOf.computeIfAbsent(l.path("lane").asText(), x -> new ArrayList<>()).add(l);
        assertEquals(Set.of("worker:1.1", "worker:1.2", "worker:1.3", "worker:1.4"), turnsOf.keySet());
        List<Long> plan = ids(turnsOf.get("worker:1.1").get(0).path("after"));
        assertFalse(plan.isEmpty(), "the first reader waited for the plan");
        for (String lane : List.of("worker:1.2", "worker:1.3")) assertEquals(plan, ids(turnsOf.get(lane).get(0).path("after")), lane + " opened with the first, after the plan");
        List<Long> fourth = ids(turnsOf.get("worker:1.4").get(0).path("after"));
        assertTrue(fourth.containsAll(plan), "the fourth waited for the plan: " + fourth);
        List<Long> extra = new ArrayList<>(fourth); extra.removeAll(plan);
        String took = null;
        for (String lane : List.of("worker:1.1", "worker:1.2", "worker:1.3")) {
            long last = lines.stream().filter(l -> l.path("lane").asText().equals(lane)).mapToLong(l -> l.path("id").asLong()).max().orElse(-1);
            if (extra.contains(last)) took = lane;
        }
        assertNotNull(took, "and for the last step of the reader whose place it took: " + extra);
        String tookLane = took;
        for (long id : extra) assertEquals(tookLane, lines.stream().filter(l -> l.path("id").asLong() == id).findFirst().orElseThrow().path("lane").asText(), "only that reader's: " + extra);
    }

    static List<Long> ids(JsonNode a) { List<Long> out = new ArrayList<>(); for (JsonNode x : a) out.add(x.asLong()); return out; }

    // ---- C: as before ----

    @Test
    void aHostedModelAServerThatDoesNotSayOrTheSettingAtEightOpensEveryReaderAtOnceAsBefore() throws Exception {
        record Case(String name, String drive, ModelSlots.Plan plan, String setting) { }
        for (Case c : List.of(new Case("hosted", "https://openrouter.ai/api/v1", ModelSlots.plan(4, ModelSlots.SAYS), ""),
                new Case("no slots said", ADDR, ModelSlots.plan(4, "a guess for a vLLM-style server"), ""),
                new Case("the setting at eight", ADDR, ModelSlots.plan(4, ModelSlots.SAYS), "8"))) {
            drive(c.drive()); ModelSlots.OVERRIDE = c.plan(); openReaders(c.setting());
            Readers d = new Readers(Way.PLAIN);
            Pages p = new Pages();
            p.together = new CountDownLatch(8);   // every reader's search waits until all eight are searching
            List<String> log = new CopyOnWriteArrayList<>();
            Researcher r = new Researcher(d, d, p, log::add, 3, null).onDrive(c.drive());
            r.run(ask(0, 0), "");
            assertEquals(0, p.together.getCount(), c.name() + ": all eight readers open at once");
            assertEquals(8, r.readersOpenMost.get(), c.name());
            assertTrue(log.stream().noneMatch(l -> l.startsWith("readers: ")), c.name() + ": " + log);
            assertNull(r.runGate, c.name() + ": no gate on the run's own calls");
            assertTrue(d.turns.values().stream().allMatch(n -> n.get() == 4), c.name());
        }
        // one slot: one reader at a time, the gate's one turn in flight as before
        drive(ADDR); ModelSlots.OVERRIDE = ModelSlots.plan(1, ModelSlots.SAYS); openReaders("");
        Readers d = new Readers(Way.PLAIN);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(d, d, new Pages(), log::add, 1, null).onDrive(ADDR);
        r.run(ask(0, 0), "");
        assertTrue(log.stream().anyMatch(l -> l.startsWith("readers: 1 of 8 open at once")), String.valueOf(log));
        assertEquals(1, r.readersOpenMost.get());
        assertEquals(8, d.turns.size());
        // the choice itself, on the run's server however its address is written
        assertEquals(1, new Researcher(new Readers(Way.PLAIN), new Pages(), s -> { }, 1).onDrive(ADDR + "/v1/").serverSlots());
        assertEquals(3, r.openReaders(8, 4));
        assertEquals(8, r.openReaders(8, null), "a server that does not say: every reader");
        openReaders("5");
        assertEquals(5, r.openReaders(8, 4), "the number set");
        assertEquals(8, r.openReaders(8, null), "the number set is for a server that says its slots");
        assertNotNull(r.sideGate(), "below eight, the run's own calls still go one at a time");
        openReaders("8");
        assertNull(r.sideGate());
    }

    // ---- B: the run's own calls outside the readers' turns ----

    /**
     * A model server of the test's own, an address that may serve several models (as llama-swap does): it answers every completion "no"
     * (a guard model's, that the page is safe). The completions of the model it watches ({@link #holding}; every model when null) are
     * counted in flight, and the first of them is held until a second caller shows itself, at the server or waiting at the run's gate
     * ({@link #release}), so two callers at once are seen as two at once when nothing holds them apart. Another model's are answered at once.
     */
    final class StandIn implements AutoCloseable {
        final HttpServer server;
        final ExecutorService handlers = Executors.newFixedThreadPool(16);
        final AtomicInteger inFlight = new AtomicInteger(), most = new AtomicInteger(), arrivals = new AtomicInteger(), others = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1), arrived = new CountDownLatch(1);
        volatile boolean holdFirst = true;
        volatile String holding, guardModel;
        volatile AtomicInteger onServer, mostOnServer;
        StandIn() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(handlers);
            server.start();
            standIns.add(this);
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private void handle(HttpExchange x) throws IOException {
            try (x) {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = x.getRequestURI().getPath();
                String out;
                String model = path.endsWith("/chat/completions") ? J.readTree(body).path("model").asText() : "";
                if (path.endsWith("/chat/completions") && holding != null && !holding.equals(model)) {
                    others.incrementAndGet();
                    String said = model.equals(guardModel) ? "Safety: Safe\\nCategories: None" : "no";
                    out = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"" + said + "\"}}],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":1}}";
                } else if (path.endsWith("/chat/completions")) {
                    most.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    AtomicInteger on = onServer;
                    if (on != null) mostOnServer.accumulateAndGet(on.incrementAndGet(), Math::max);
                    try {
                        if (arrivals.incrementAndGet() == 1) { arrived.countDown(); if (holdFirst) release.await(10, TimeUnit.SECONDS); }
                        else release.countDown();
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    finally { inFlight.decrementAndGet(); if (on != null) on.decrementAndGet(); }
                    out = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"no\"}}],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":1}}";
                } else if (path.equals("/props")) out = "{\"default_generation_settings\":{\"n_ctx\":16384,\"params\":{}},\"total_slots\":4}";
                else if (path.endsWith("/models")) out = "{\"data\":[{\"id\":\"stand-in\"}]}";
                else out = "{}";
                byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        }
        private boolean closed;
        @Override public synchronized void close() { if (!closed) { closed = true; server.stop(0); handlers.shutdownNow(); } }
    }

    static ArrayNode question() { ArrayNode m = J.createArrayNode(); m.addObject().put("role", "user").put("content", "Is this page about gears? Answer yes or no."); return m; }

    @Test
    void theRunsGateLetsOneCallAtATimeToItsServerFromAnyOfItsThreadsAndHoldsNothingElse() throws Exception {
        StandIn run = new StandIn(), other = new StandIn();
        other.holdFirst = false;
        DriveClient.RunGate gate = new DriveClient.RunGate(run.url(), "run-model");
        gate.whenWaited(run.release::countDown);
        ExecutorService threads = Executors.newFixedThreadPool(4);
        try {
            // a call of the run outside a turn reaches the server and is held there
            Future<String> a = threads.submit(() -> { DriveClient.runGate(gate); try { return new DriveClient(run.url(), "run-model").classify(question(), 4); } finally { DriveClient.runGate(null); } });
            assertTrue(run.arrived.await(10, TimeUnit.SECONDS));
            // a call to another server from a thread of the run is not held
            Future<String> elsewhere = threads.submit(() -> { DriveClient.runGate(gate); try { return new DriveClient(other.url(), "check-model").classify(question(), 4); } finally { DriveClient.runGate(null); } });
            assertEquals("no", elsewhere.get(10, TimeUnit.SECONDS));
            assertFalse(a.isDone(), "the first is still held at the run's server");
            assertEquals(0, gate.waited());
            // a thread the run's thread starts (a tool's own readers) carries the gate: its call waits for the first, and the wait lets the first go
            DriveClient.runGate(gate);
            Callable<String> child;
            try { child = Stopping.carried(() -> new DriveClient(run.url(), "run-model").classify(question(), 4)); } finally { DriveClient.runGate(null); }
            Future<String> b = threads.submit(child);
            assertEquals("no", a.get(10, TimeUnit.SECONDS));
            assertEquals("no", b.get(10, TimeUnit.SECONDS));
            assertEquals(1, run.most.get(), "never two of the run's own calls at once on its server");
            assertEquals(1, gate.waited(), "the second waited at the gate");
            assertEquals(1, gate.most());
        } finally { threads.shutdownNow(); }
    }

    @Test
    void aCallInsideAReadersTurnIsNotHeldByTheRunsGate() throws Exception {
        StandIn run = new StandIn();
        DriveClient.RunGate gate = new DriveClient.RunGate(run.url(), "run-model");
        gate.whenWaited(run.release::countDown);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<String> a = threads.submit(() -> { DriveClient.runGate(gate); try { return new DriveClient(run.url(), "run-model").classify(question(), 4); } finally { DriveClient.runGate(null); } });
            assertTrue(run.arrived.await(10, TimeUnit.SECONDS));
            Future<String> turn = threads.submit(() -> {
                DriveClient.runGate(gate); DriveClient.inTurn(true);
                try { return new DriveClient(run.url(), "run-model").classify(question(), 4); } finally { DriveClient.inTurn(false); DriveClient.runGate(null); }
            });
            assertEquals("no", turn.get(10, TimeUnit.SECONDS));
            assertEquals("no", a.get(10, TimeUnit.SECONDS));
            assertEquals(2, run.most.get(), "the turn's call went beside the held one: the workers' gate holds a turn, not the run's");
            assertEquals(0, gate.waited());
        } finally { threads.shutdownNow(); }
    }

    @Test
    void aGuardOrAPageChecksOwnModelAtTheRunsAddressGoesStraightThroughWhileTheRunsModelIsHeld() throws Exception {
        StandIn run = new StandIn();
        run.holding = "run-model"; run.guardModel = "guard-model";
        DriveClient.RunGate gate = new DriveClient.RunGate(run.url(), "run-model");
        gate.whenWaited(run.release::countDown);
        ExecutorService threads = Executors.newFixedThreadPool(4);
        try {
            // a page question on the run's own model holds the gate, and is held at the server
            Future<String> a = threads.submit(() -> { DriveClient.runGate(gate); try { return new DriveClient(run.url(), "run-model").classify(question(), 4); } finally { DriveClient.runGate(null); } });
            assertTrue(run.arrived.await(10, TimeUnit.SECONDS));
            // the guard model behind the same address, from a thread of the run: straight through, an answer inside its own limit (past it,
            // the guard's client says the time ran out instead of answering)
            Future<String> guard = threads.submit(() -> {
                DriveClient.runGate(gate);
                try { return new DriveClient(run.url() + "/v1", "guard-model").countedApart().guard(PageGuard.text("Gears", "The gears were cut by hand."), PageGuard.MAX_TOKENS, PageGuard.LIMIT); }
                finally { DriveClient.runGate(null); }
            });
            assertTrue(guard.get(10, TimeUnit.SECONDS).startsWith("Safety: Safe"));
            // a page check's own model behind the same address: not held either
            Future<String> check = threads.submit(() -> { DriveClient.runGate(gate); try { return new DriveClient(run.url(), "check-model").countedApart().classify(question(), 4); } finally { DriveClient.runGate(null); } });
            assertEquals("no", check.get(10, TimeUnit.SECONDS));
            assertFalse(a.isDone(), "the run's own question is still held");
            assertEquals(0, gate.waited(), "neither waited at the run's gate");
            // a second question on the run's own model does wait, one at a time
            Future<String> b = threads.submit(() -> { DriveClient.runGate(gate); try { return new DriveClient(run.url(), "run-model").classify(question(), 4); } finally { DriveClient.runGate(null); } });
            assertEquals("no", a.get(10, TimeUnit.SECONDS));
            assertEquals("no", b.get(10, TimeUnit.SECONDS));
            assertEquals(1, gate.waited());
            assertEquals(1, run.most.get(), "never two of the run's own model's calls at once");
            assertEquals(2, run.others.get(), "the guard's and the other model's calls reached the server beside it");
        } finally { threads.shutdownNow(); }
    }

    @Test
    void aRunsPageQuestionsGoOneAtATimeOnItsServerAndThatServerCarriesAtMostTheGateAndOne() throws Exception {
        StandIn run = new StandIn();
        AtomicInteger onServer = new AtomicInteger(), most = new AtomicInteger();   // the readers' turns and the questions on the run's own model
        run.onServer = onServer; run.mostOnServer = most;
        run.holding = "run-model"; run.guardModel = "guard-model";
        drive(run.url());
        // a guard model behind the same address screens each page first: another model there, with slots of its own
        Config.set(PageGuard.DRIVE, run.url()); Config.set(PageGuard.MODEL, "guard-model"); Config.invalidate();
        ContentJudge.use(null);
        PageCheck.useGetter((url, timeout, lists) -> new Fetch.Result(url, 200, HTML.getBytes(StandardCharsets.UTF_8), "text/html", null));
        Readers d = new Readers(Way.PLAIN);
        d.onServer = onServer; d.mostOnServer = most;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(d, d, new Pages(true, false), log::add, 3, null).onDrive(run.url());
        r.contentJudge(ContentJudge.pages(run.url(), "run-model"));
        // the first page question is held at the server until a second caller waits at the run's gate (with no gate, until it reaches the server)
        ExecutorService watch = Executors.newSingleThreadExecutor();
        Future<?> watched = watch.submit(() -> {
            if (!run.arrived.await(20, TimeUnit.SECONDS)) return null;
            DriveClient.RunGate g = r.runGate;
            if (g != null) { g.whenWaited(run.release::countDown); if (g.waited() > 0) run.release.countDown(); }
            return null;
        });
        Researcher.Result res;
        try { res = r.run(ask(0, 0), ""); watched.get(10, TimeUnit.SECONDS); } finally { watch.shutdownNow(); }
        assertTrue(log.stream().anyMatch(l -> l.startsWith("readers: 3 of 8 open at once")), String.valueOf(log));
        assertNotNull(r.runGate);
        assertTrue(run.others.get() >= 8, "the guard screened every reader's page at the same address: " + run.others.get());
        assertTrue(run.arrivals.get() >= 8, "every reader's page was asked about on the run's own model: " + run.arrivals.get());
        assertEquals(1, run.most.get(), "never two page questions at once on the run's own model");
        assertTrue(r.runGate.waited() >= 1, "a page question waited for another: they met");
        assertTrue(most.get() <= 3 + 1, "the run's own model carries at most the gate's turns and one more: " + most.get());
        assertEquals(8, d.turns.size());
        assertTrue(res.openQuestions().isEmpty());
    }

    @Test
    void aPageChecksOwnModelAtTheRunsAddressIsNotHeldByTheRunsGate() throws Exception {
        StandIn run = new StandIn();
        run.holding = "check-model";   // the first page question of the check's model is held until a second comes
        Config.set(ContentJudge.PAGE_DRIVE, run.url()); Config.set(ContentJudge.PAGE_MODEL, "check-model"); Config.invalidate();
        drive(run.url());
        ContentJudge.use(null);
        PageCheck.useGetter((url, timeout, lists) -> new Fetch.Result(url, 200, HTML.getBytes(StandardCharsets.UTF_8), "text/html", null));
        Readers d = new Readers(Way.PLAIN);
        Researcher r = new Researcher(d, d, new Pages(true, false), s -> { }, 3, null).onDrive(run.url());
        r.contentJudge(ContentJudge.pages(run.url(), "run-model"));
        r.run(ask(0, 0), "");
        assertNotNull(r.runGate);
        assertTrue(run.arrivals.get() >= 8, "the pages were asked about on the check's own model: " + run.arrivals.get());
        assertTrue(run.most.get() >= 2, "side by side: the first was held until a second came");
        assertEquals(0, run.others.get(), "nothing of the pages was asked of the run's own model");
        assertEquals(0, r.runGate.waited());
    }

    @Test
    void onAPageChecksOwnServerThePageQuestionsGoSideBySideAndTheRunsGateSeesNone() throws Exception {
        StandIn run = new StandIn(), check = new StandIn();
        run.holdFirst = false;
        Config.set(ContentJudge.PAGE_DRIVE, check.url()); Config.set(ContentJudge.PAGE_MODEL, "check-model"); Config.invalidate();
        drive(run.url());
        ContentJudge.use(null);
        PageCheck.useGetter((url, timeout, lists) -> new Fetch.Result(url, 200, HTML.getBytes(StandardCharsets.UTF_8), "text/html", null));
        Readers d = new Readers(Way.PLAIN);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(d, d, new Pages(true, false), log::add, 3, null).onDrive(run.url());
        r.contentJudge(ContentJudge.pages(run.url(), "run-model"));
        r.run(ask(0, 0), "");
        assertNotNull(r.runGate, "the run's own calls still have their gate");
        assertTrue(check.arrivals.get() >= 8, "the pages were asked about on the page check's server: " + check.arrivals.get());
        assertTrue(check.most.get() >= 2, "side by side there: the first was held until a second came");
        assertEquals(0, run.arrivals.get(), "nothing of the pages reached the run's server");
        assertEquals(0, r.runGate.waited());
    }
}
