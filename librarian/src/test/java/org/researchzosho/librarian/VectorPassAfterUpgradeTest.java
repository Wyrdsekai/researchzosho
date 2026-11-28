package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The vectors of an upgrade really get made, and the status says what will happen (0.8.5). On the first real library brought over, the
 * words were done in six seconds and no vector was made in two periods the search model on a card was awake, while the status said "the
 * rest follow at night" on a library whose night's housekeeping is off: the index named the search model at the address it had when it was
 * made, the model now answers at another, and the pass made nothing at that and said nothing. Beside that: a sentence of 22 tokens was
 * judged as a part of 700, so a round trip of 31 ms marked a card slow for ever; the pass let the model stop after its five idle minutes;
 * a refused call was swallowed.
 *
 * <p>The stand-ins say how long each call took on a clock of the test's own ({@link TestClock}), at the program's real bounds: a verdict
 * on speed here is a function of the stand-in alone, never of the load of the machine the suite runs on, and no test waits on real time.
 */
class VectorPassAfterUpgradeTest {

    /** The pass's clock in a test: time moves only when a stand-in says a call took so long, or when the pass or the upkeep waits. */
    static final class TestClock implements LibrarianIndex.PassClock {
        private final AtomicLong nanos = new AtomicLong();
        private final long base = System.currentTimeMillis();
        @Override public long millis() { return base + nanos.get() / 1_000_000; }
        @Override public long nanos() { return nanos.get(); }
        @Override public void sleep(long ms) throws InterruptedException {
            if (Thread.interrupted()) throw new InterruptedException();
            nanos.addAndGet(ms * 1_000_000);
            Thread.yield();
        }
        void pass(double ms) { nanos.addAndGet(Math.round(ms * 1_000_000)); }
    }

    /** Every setting of the pass and the upkeep a test here or another class may change, kept and put back. */
    static final class Settings {
        final Path turns = IndexUpkeep.TURNS;
        final long keep = IndexUpkeep.KEEP_AWAKE_MS, look = IndexUpkeep.LOOK_MS, slice = IndexUpkeep.SLICE_MS, again = IndexUpkeep.AGAIN_MS, quiet = LibrarianIndex.QUIET_MS, recheck = LibrarianIndex.RECHECK_MS;
        final double fast = LibrarianIndex.FAST_PART_SECONDS, call = LibrarianIndex.CALL_SECONDS;
        final int measure = LibrarianIndex.MEASURE_TOKENS;
        final Supplier<Embeddings.Embedder> model = IndexUpkeep.MODEL;
        final BooleanSupplier awake = IndexUpkeep.awake;
        final LibrarianIndex.PassClock clock = LibrarianIndex.CLOCK;
        void back() {
            IndexUpkeep.TURNS = turns; IndexUpkeep.KEEP_AWAKE_MS = keep; IndexUpkeep.LOOK_MS = look; IndexUpkeep.SLICE_MS = slice; IndexUpkeep.AGAIN_MS = again;
            LibrarianIndex.QUIET_MS = quiet; LibrarianIndex.RECHECK_MS = recheck; LibrarianIndex.FAST_PART_SECONDS = fast; LibrarianIndex.CALL_SECONDS = call;
            LibrarianIndex.MEASURE_TOKENS = measure; IndexUpkeep.MODEL = model; IndexUpkeep.awake = awake; LibrarianIndex.CLOCK = clock;
            LibrarianIndex.lastQueryMs = 0; IndexUpkeep.awakeSince = 0;
        }
        /** The program's own bounds, whatever an earlier class left. */
        static void real(Path turns, TestClock clock) {
            IndexUpkeep.TURNS = turns; IndexUpkeep.KEEP_AWAKE_MS = 15 * 60_000L; IndexUpkeep.LOOK_MS = 60_000; IndexUpkeep.SLICE_MS = 50_000; IndexUpkeep.AGAIN_MS = 1_000;
            LibrarianIndex.QUIET_MS = 20_000; LibrarianIndex.RECHECK_MS = 3_600_000; LibrarianIndex.FAST_PART_SECONDS = 1.0; LibrarianIndex.CALL_SECONDS = 1.0;
            LibrarianIndex.MEASURE_TOKENS = 200; LibrarianIndex.CLOCK = clock; LibrarianIndex.lastQueryMs = 0; IndexUpkeep.awakeSince = 0;
        }
    }

    @TempDir Path turns;
    private Settings were;
    static volatile TestClock clock;

    @BeforeEach void own() { were = new Settings(); clock = new TestClock(); Settings.real(turns, clock); }
    @AfterEach void back() { were.back(); }

    /** A search model: a time for each call (its round trip), a time for each token, a first call slower still, a pause at a call of its count; it can refuse calls of too many texts. */
    static class Card implements Embeddings.Embedder {
        final String id; final boolean other;
        volatile double callMs, msPerToken, firstMs;
        volatile int refuseAbove = Integer.MAX_VALUE;   // a call of more texts than this is refused, as a server's limit
        volatile String refused = "";
        final Map<Integer, Double> pauses = new ConcurrentHashMap<>();   // at the call of this count, so many more milliseconds
        final AtomicInteger calls = new AtomicInteger(), refusedCalls = new AtomicInteger(), kept = new AtomicInteger(), texts = new AtomicInteger();
        final List<Integer> sizes = Collections.synchronizedList(new ArrayList<>());
        final List<Long> keptAt = Collections.synchronizedList(new ArrayList<>()), callAt = Collections.synchronizedList(new ArrayList<>());
        volatile Runnable onCall = () -> { };
        /** Counted down when the texts it answered reach {@code target}, at the test clock's {@code reachedAt}. */
        volatile CountDownLatch reached = null; volatile int target = Integer.MAX_VALUE; volatile long reachedAt = -1;
        Card(String id, double callMs, double msPerToken, double firstMs) { this(id, callMs, msPerToken, firstMs, false); }
        Card(String id, double callMs, double msPerToken, double firstMs, boolean other) { this.id = id; this.callMs = callMs; this.msPerToken = msPerToken; this.firstMs = firstMs; this.other = other; }

        /** The same text, the same vector; {@code other} is another model, whose vectors point elsewhere. */
        float[] vec(String t) { int h = t.hashCode(); float a = (h & 0xff) / 255f, b = ((h >> 8) & 0xff) / 255f; return other ? new float[]{-1, -a, -b} : new float[]{1, a, b}; }

        private boolean take(List<String> ts) {
            int n = calls.getAndIncrement();
            callAt.add(clock.millis());
            onCall.run();
            if (ts.size() > refuseAbove) { refusedCalls.incrementAndGet(); refused = "it answered 422: batch size " + ts.size() + " > maximum allowed batch size " + refuseAbove; return false; }
            refused = "";
            sizes.add(ts.size());
            int tk = 0; for (String t : ts) tk += LibrarianIndex.estTokens(t);
            clock.pass((n == 0 ? firstMs : callMs) + tk * msPerToken + pauses.getOrDefault(n, 0.0));   // what the call took
            if (texts.addAndGet(ts.size()) >= target && reached != null) { reachedAt = clock.millis(); reached.countDown(); }
            return true;
        }
        @Override public float[] embed(String t) { return take(List.of(t)) ? vec(t) : null; }
        @Override public List<float[]> embedAll(List<String> ts) {
            boolean ok = take(ts);
            List<float[]> out = new ArrayList<>();
            for (String t : ts) out.add(ok ? vec(t) : null);
            return out;
        }
        @Override public String refused() { return refused; }
        @Override public void keepAwake() { kept.incrementAndGet(); keptAt.add(clock.millis()); }
        @Override public String modelId() { return id; }
    }

    /** Reports whose question and sections are long enough to be measured: each section one part of about 250 tokens. */
    static LibraryStore library(Path tmp, int reports, int sections, Embeddings.Embedder builder) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        for (int r = 1; r <= reports; r++) {
            StringBuilder b = new StringBuilder("## Question\n\nWhat does part " + r + " of the matter hold, and what follows from it for the rest of the reports?\n\n");
            for (int s = 1; s <= sections; s++) b.append("## Section ").append(s).append("\n\n").append(("Section " + s + " of report " + r + " says one thing about the matter at hand, and then another thing beside it. ").repeat(11)).append("\n\n");
            store.write(new Investigation(String.format("I-%04d-part-%d", r, r), "Part " + r, Finding.State.draft, "model:test", String.format("2026-11-%02dT10:00:00Z", r), List.of(), List.of(), b.toString()));
        }
        new LibrarianIndex(store, builder).rebuild();   // the vectors wait for the pass; the stamp names the builder and keeps its probe's vector
        return store;
    }

    static LibrarianIndex.Fill beside() { return new LibrarianIndex.Fill(clock.millis() + 3_600_000, true, () -> true, true, line -> { }); }
    static LibrarianIndex.Fill night() { return new LibrarianIndex.Fill(clock.millis() + 3_600_000, true, () -> true, false, line -> { }); }
    static String log(LibraryStore store) throws Exception { Path f = store.root().resolve("catalog").resolve("crews.log"); return Files.exists(f) ? Files.readString(f, StandardCharsets.UTF_8) : ""; }
    static int count(String in, String what) { int n = 0; for (int i = in.indexOf(what); i >= 0; i = in.indexOf(what, i + 1)) n++; return n; }

    @Test
    void anIndexWhoseSearchModelMovedIsTakenAsItsOwnWhenItGivesTheSameVectorsAndSaidWhenNot(@TempDir Path tmp) throws Exception {
        Card then = new Card("embed@http://127.0.0.1:9", 2, 0.001, 2);   // an address where nothing answers: the old one is gone
        Card moved = new Card("embed@http://127.0.0.1:1", 2, 0.001, 2);   // the same model, answering at another address
        LibraryStore store = library(tmp, 2, 3, then);
        assertTrue(IndexUpkeep.shapeNow(store).vectorsWait());
        IndexUpkeep.look(store, moved, () -> true);
        LibrarianIndex idx = new LibrarianIndex(store, moved);
        assertFalse(idx.shape().vectorsWait(), "every vector made by the model at its new address: " + idx.shape() + "; " + log(store));
        assertEquals(moved.modelId(), idx.indexedWith(), "the index is the moved model's now");
        assertTrue(log(store).contains("moved from http://127.0.0.1:9 to http://127.0.0.1:1 and gives the same vectors"), log(store));
        assertEquals(1, then.calls.get(), "the old model was asked only when it built the index: the kept sentence stands for it");

        Card another = new Card("embed@http://127.0.0.1:1", 2, 0.001, 2, true);   // another model at that address
        LibraryStore other = library(tmp.resolve("b"), 2, 3, then);
        IndexUpkeep.look(other, another, () -> true);
        IndexUpkeep.look(other, another, () -> true);
        LibrarianIndex o = new LibrarianIndex(other, another);
        assertEquals(2, o.shape().questionsWaiting(), "nothing made: the vectors of two models must not meet in one index");
        assertEquals(then.modelId(), o.indexedWith());
        assertEquals(1, count(log(other), "gives other vectors: researchzosho rebuild makes the index again with it"), "said once in the library's log, not at every look: " + log(other));
        IndexUpkeep.Standing st = IndexUpkeep.standing(other, another);
        assertEquals(IndexUpkeep.BLOCKED, st.follow(), st.toString());
        assertTrue(st.sentence(Chrome.in("en")).contains("researchzosho rebuild"), st.sentence(Chrome.in("en")));
        assertFalse(st.sentence(Chrome.in("en")).contains("at night"), st.sentence(Chrome.in("en")));
    }

    @Test
    void aCardBehindAContainersNetworkIsFastAndAColdFirstCallDoesNotMakeItSlow(@TempDir Path tmp) throws Exception {
        // 40 ms a call, round trip included: a sentence of 22 tokens took longer than 22/700 of a part's second, which read as slow
        Card card = new Card("card", 40, 0.002, 40);
        LibraryStore store = library(tmp, 2, 3, card);
        LibrarianIndex idx = new LibrarianIndex(store, card);
        LibrarianIndex.Filled f = idx.fillVectors(card, beside());
        assertEquals("", f.stopped(), f.toString());
        assertFalse(idx.shape().vectorsWait());
        assertTrue(idx.fast("card"), "kept as fast: " + idx.speed("card"));
        // a server that has just started: its first answer takes a second and a half, the rest 5 ms
        Card cold = new Card("cold", 5, 0.002, 1500);
        LibraryStore other = library(tmp.resolve("b"), 2, 3, cold);
        cold.calls.set(0);   // the next call is the first the server answers after its start
        LibrarianIndex o = new LibrarianIndex(other, cold);
        LibrarianIndex.Filled g = o.fillVectors(cold, beside());
        assertEquals("", g.stopped(), "a slow first round is asked again, and the least time decides: " + g + " " + cold.sizes);
        assertFalse(o.shape().vectorsWait());
        assertTrue(o.fast("cold"), "one slow first call does not make it slow: " + o.speed("cold"));
        // a pass whose calls are all too short to measure keeps the probe's verdict, so the next look does not ask its sentences again
        Card q = new Card("questions", 40, 0.002, 40);
        LibraryStore asked = new LibraryStore(tmp.resolve("q")); asked.init();
        asked.write(new Investigation("I-0001-q", "Q", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(), "## Question\n\nWhat is in it?\n\n## Note\n\nShort.\n\n"));
        new LibrarianIndex(asked, q).rebuild();
        LibrarianIndex a = new LibrarianIndex(asked, q);
        assertEquals("", a.fillVectors(q, beside()).stopped());
        assertTrue(a.fast("questions"), "the probe's verdict is kept: " + a.speed("questions"));
    }

    @Test
    void oneSlowCallNeverDecidesAndASlowMeasureIsTakenAgainAfterAnHour(@TempDir Path tmp) throws Exception {
        // the night: the first call, the question, is slow and the next fast: the least is kept, and it is fast
        Card card = new Card("card", 5, 0.002, 5);
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String para = "The question asks about the matter at hand, at length, so that its call is long enough to measure. ".repeat(10);
        store.write(new Investigation("I-0001-one", "One", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\n" + para + "\n\n## Section 1\n\n" + ("The one section says one thing about the matter at hand, and another thing beside it. ").repeat(11) + "\n\n"));
        new LibrarianIndex(store, card).rebuild();
        card.firstMs = 1500; card.calls.set(0);   // the server has just started: its first answer is slow
        LibrarianIndex idx = new LibrarianIndex(store, card);
        LibrarianIndex.Filled f = idx.fillVectors(card, night());
        assertEquals("", f.stopped(), f.toString());
        assertTrue(idx.fast("card"), "a slow first call is not the measure: " + idx.speed("card"));
        // one measured call alone, slow by a pause: nothing is kept, as a pause makes any call slow
        Card paused = new Card("paused", 5, 0.002, 5);
        LibraryStore one = new LibraryStore(tmp.resolve("one")); one.init();
        one.write(new Investigation("I-0001-one", "One", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhat is in it?\n\n## Section 1\n\n" + ("The one section says one thing about the matter at hand, and another thing beside it. ").repeat(11) + "\n\n"));
        new LibrarianIndex(one, paused).rebuild();
        paused.pauses.put(paused.calls.get() + 1, 3000.0);   // the call after the question's: the one part, which is the one measured
        LibrarianIndex p = new LibrarianIndex(one, paused);
        assertEquals("", p.fillVectors(paused, night()).stopped());
        assertNull(p.speed("paused"), "one slow call is not kept as the model's speed");
        // beside a person's use, one paused call among fast ones does not stop the pass
        Card hiccup = new Card("hiccup", 5, 0.002, 5);
        LibraryStore many = library(tmp.resolve("many"), 1, 30, hiccup);
        hiccup.pauses.put(hiccup.calls.get() + 6, 30_000.0);   // a call among the parts, of sixteen of them: slow by the token even so
        LibrarianIndex h = new LibrarianIndex(many, hiccup);
        LibrarianIndex.Filled hf = h.fillVectors(hiccup, beside());
        assertEquals("", hf.stopped(), "one slow call does not stop the pass: " + hf + " " + hiccup.sizes);
        assertTrue(h.fast("hiccup"), String.valueOf(h.speed("hiccup")));
        // a slow measure an hour old: the next look beside a person's use measures the model again; one made now leaves it alone
        LibraryStore other = library(tmp.resolve("b"), 1, 2, card);
        LibrarianIndex o = new LibrarianIndex(other, card);
        Files.writeString(o.speedFile(), "card\t0.05\t" + Instant.ofEpochMilli(clock.millis()).minusSeconds(7_200) + "\t3\n");
        int before = card.calls.get();
        IndexUpkeep.look(other, card, () -> true);
        assertTrue(card.calls.get() > before, "measured again after an hour");
        assertTrue(o.fast("card"), String.valueOf(o.speed("card")));
        LibraryStore third = library(tmp.resolve("c"), 1, 2, card);
        Files.writeString(new LibrarianIndex(third, card).speedFile(), "card\t0.05\t" + Instant.ofEpochMilli(clock.millis()) + "\t3\n");
        before = card.calls.get();
        IndexUpkeep.look(third, card, () -> true);
        assertEquals(before, card.calls.get(), "measured slow just now: left alone beside a person's use");
    }

    @Test
    void aCallOfTooManyTextsThatIsRefusedIsSaidAndNotSentAgain(@TempDir Path tmp) throws Exception {
        Card card = new Card("card", 1, 0, 1);
        card.refuseAbove = 4;
        LibraryStore store = library(tmp, 1, 30, card);
        LibrarianIndex idx = new LibrarianIndex(store, card);
        IndexUpkeep.look(store, card, () -> true);
        assertFalse(idx.shape().vectorsWait(), "every vector made, one at a time and then at most four a call: " + card.sizes);
        assertEquals(1, card.refusedCalls.get(), "the refused size is not sent again: " + card.sizes);
        assertTrue(log(store).contains("the search model refused a call of 8 texts (it answered 422: batch size 8 > maximum allowed batch size 4)"), log(store));
        // a model that refuses every call: the pass stops, says why in the log once, and the status says it
        Card refuses = new Card("refuses", 1, 0, 1);
        LibraryStore other = library(tmp.resolve("b"), 1, 3, refuses);
        refuses.refuseAbove = 0;
        IndexUpkeep.look(other, refuses, () -> true);
        IndexUpkeep.look(other, refuses, () -> true);
        assertEquals(1, count(log(other), "the search model refused the call: it answered 422"), log(other));
        IndexUpkeep.Standing st = IndexUpkeep.standing(other, refuses);
        assertEquals(IndexUpkeep.BLOCKED, st.follow(), st.toString());
        assertTrue(st.sentence(Chrome.in("en")).contains("The rest wait, because the search model refused the call"), st.sentence(Chrome.in("en")));
    }

    @Test
    void theStatusSaysWhatWillReallyHappenWithTheNightsOffOrOn(@TempDir Path tmp) throws Exception {
        Card card = new Card("card", 1, 0, 1);
        LibraryStore store = library(tmp, 2, 3, card);
        LibrarianIndex idx = new LibrarianIndex(store, card);
        Chrome en = Chrome.in("en");
        IndexUpkeep.State.nights(store, false);
        IndexUpkeep.Standing unmeasured = IndexUpkeep.standing(store, card);
        assertEquals(IndexUpkeep.NOT_MEASURED, unmeasured.follow());
        assertFalse(unmeasured.sentence(en).contains("at night"), unmeasured.sentence(en));
        assertTrue(unmeasured.sentence(en).contains("`researchzosho refresh` makes them"), unmeasured.sentence(en));
        Instant now = Instant.ofEpochMilli(clock.millis());
        Files.writeString(idx.speedFile(), "card\t0.0107\t" + now + "\t40\n");   // four processor cores: about 93 tokens a second
        IndexUpkeep.Standing slow = IndexUpkeep.standing(store, card);
        assertEquals(IndexUpkeep.BY_REFRESH, slow.follow());
        assertTrue(slow.minutes() > 0, slow.toString());
        assertTrue(slow.sentence(en).contains("the nightly housekeeping is off: run `researchzosho refresh` to make them now; it takes about " + en.n(slow.minutes(), "{0} minute", "{0} minutes")), slow.sentence(en));
        IndexUpkeep.State.nights(store, true);
        IndexUpkeep.Standing atNight = IndexUpkeep.standing(store, card);
        assertEquals(IndexUpkeep.AT_NIGHT, atNight.follow());
        assertTrue(atNight.sentence(en).contains("The rest are made at night"), atNight.sentence(en));
        Files.writeString(idx.speedFile(), "card\t0.00005\t" + now + "\t40\n");
        assertEquals(IndexUpkeep.NEXT_ON, IndexUpkeep.standing(store, card).follow());
        IndexUpkeep.State.write(store, o -> o.put("model", "card").put("state", "making").put("at", now.toString()).put("tokens_left", 2_000_000).put("seconds_per_token", 0.00005));
        IndexUpkeep.Standing making = IndexUpkeep.standing(store, card);
        assertEquals(IndexUpkeep.NOW, making.follow());
        assertTrue(making.sentence(en).contains("The rest are being made now, about 2 minutes left"), making.sentence(en));
        for (String lang : Chrome.available()) assertFalse(making.sentence(Chrome.in(lang)).isBlank(), lang);
        // the service's start says whether it has nights; the conversion's line does not promise the night
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);   // the service as `serve --crew-hour -1` starts it
        try { assertFalse(IndexUpkeep.State.nights(store), "a service started with no nights says so"); } finally { d.stop(); }
        IndexShapeChangeTest.olderUpsert(store, store.investigation("I-0001-part-1"), card);
        assertTrue(IndexUpkeep.convert(store, card, line -> { }) > 0);
        assertTrue(log(store).contains("their search by meaning is made next"), log(store));
        assertFalse(log(store).contains("at night"), log(store));
    }

    @Test
    void aFastModelIsKeptAwakeForTheVectorsWithinItsBoundAndThenLetGo(@TempDir Path tmp) throws Exception {
        long idle = 4_000;   // the idle rule, scaled with the bound: the model stops this long after it came on or was last used
        // 20 ms a call and half a millisecond a token: fast, and about eight seconds of work, longer than the idle time, shorter than the bound
        Card card = new Card("card", 20, 0.5, 20);
        LibraryStore store = library(tmp, 4, 12, card);
        LibrarianIndex.lastQueryMs = clock.millis();   // a person searched and woke the model
        clock.pass(LibrarianIndex.QUIET_MS);   // the look comes after the search's quiet time
        long on = clock.millis();
        CountDownLatch stopped = new CountDownLatch(1);
        BooleanSupplier awake = () -> {
            long last = Math.max(on, card.keptAt.isEmpty() ? 0 : card.keptAt.get(card.keptAt.size() - 1));
            boolean up = clock.millis() - last < idle;
            if (!up) stopped.countDown();
            return up;
        };
        IndexUpkeep.KEEP_AWAKE_MS = 60_000;
        IndexUpkeep.look(store, card, awake);
        assertFalse(IndexUpkeep.shapeNow(store).vectorsWait(), "made to the end with the model kept awake: " + IndexUpkeep.shapeNow(store) + ", " + card.calls + " calls");
        assertTrue(clock.millis() - on > idle, "the work outlasted the idle time: " + (clock.millis() - on) + " ms");
        assertTrue(card.kept.get() > 0);
        assertEquals(1, stopped.getCount(), "the model was never let stop while the pass worked");
        // a bound shorter than the work: no call and no use written after it, and the model stops by its idle rule
        Card second = new Card("second", 20, 0.5, 20);
        LibraryStore other = library(tmp.resolve("b"), 4, 12, second);
        IndexUpkeep.awakeSince = 0;
        IndexUpkeep.KEEP_AWAKE_MS = 3_000;
        LibrarianIndex.lastQueryMs = clock.millis();
        clock.pass(LibrarianIndex.QUIET_MS);
        long on2 = clock.millis();
        CountDownLatch let = new CountDownLatch(1);
        BooleanSupplier awake2 = () -> {
            long last = Math.max(on2, second.keptAt.isEmpty() ? 0 : second.keptAt.get(second.keptAt.size() - 1));
            boolean up = clock.millis() - last < idle;
            if (!up) let.countDown();
            return up;
        };
        assertTrue(IndexUpkeep.look(other, second, awake2), "the pass's slice ended at the bound");
        long bound = IndexUpkeep.keepUntil();
        int calls = second.calls.get();
        assertFalse(IndexUpkeep.look(other, second, awake2), "the next look, past the bound, sends nothing");
        assertEquals(calls, second.calls.get());
        clock.pass(idle);   // the idle rule's next look
        awake2.getAsBoolean();
        assertTrue(let.await(0, TimeUnit.SECONDS), "the model stopped after the bound and its idle time");
        assertTrue(second.keptAt.stream().allMatch(at -> at <= bound), "no use written after the bound: " + second.keptAt + " > " + bound);
        assertTrue(second.callAt.stream().allMatch(at -> at <= bound), "no call sent after the bound: " + second.callAt + " > " + bound);
        assertTrue(IndexUpkeep.shapeNow(other).vectorsWait(), "the rest wait for the next time it is on");
    }

    @Test
    void aPersonsSearchInTheMiddleGoesFirst(@TempDir Path tmp) throws Exception {
        Card card = new Card("card", 2, 0, 2);
        LibraryStore store = library(tmp, 2, 6, card);
        card.onCall = () -> { if (card.callAt.size() == 5) LibrarianIndex.lastQueryMs = clock.millis(); };   // a person's search's question, while the pass works
        new LibrarianIndex(store, card).fillVectors(card, beside());
        List<Long> at = card.callAt;
        assertTrue(at.size() > 5, at.toString());
        assertTrue(at.get(5) - at.get(4) >= LibrarianIndex.QUIET_MS, "the next call waited the person's search's quiet time: " + (at.get(5) - at.get(4)) + " ms");
    }

    @Test
    void theServiceLooksAgainAtOnceWhileThePassIsStillMakingVectors(@TempDir Path tmp) throws Exception {
        Card card = new Card("card", 20, 0.5, 20);   // fast: the probe's two sentences take 95 ms, a part 170
        LibraryStore store = library(tmp, 2, 6, card);
        int texts = 2 + 2 + 12;   // the probe's two sentences, two questions, twelve parts
        CountDownLatch all = new CountDownLatch(1);
        IndexUpkeep.SLICE_MS = 45;   // a slice the probe uses up, as on a machine under load: it makes no vector, and the next look comes all the same
        IndexUpkeep.AGAIN_MS = 100;
        IndexUpkeep.MODEL = () -> card; IndexUpkeep.awake = () -> true;
        Thread t = null;
        try {
            card.sizes.clear(); card.texts.set(0); card.target = texts; card.reached = all;
            long started = clock.millis();
            t = IndexUpkeep.start(store, false);
            assertTrue(all.await(30, TimeUnit.SECONDS), "every text sent: " + card.texts + " of " + texts + ", " + card.sizes);
            long took = card.reachedAt - started;
            // the first look comes a minute after the start; then each slice is followed by the next at once, not a minute later
            assertTrue(took < IndexUpkeep.LOOK_MS + 40_000, "the slices followed one another: " + took + " ms by the test's clock, " + card.sizes);
            assertEquals(texts, card.texts.get(), "the probe's verdict was kept: its sentences were asked once, not at every slice");
        } finally {
            if (t != null) { t.interrupt(); t.join(5_000); }
        }
    }

    @Test
    void theEmbeddingsClientKeepsWhatARefusingServerSaid() throws Exception {
        // the program's own server's limits and words, as read from it on four processor cores (text-embeddings-inference 1.9.4)
        ObjectMapper m = new ObjectMapper();
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", x -> {
            JsonNode in = m.readTree(x.getRequestBody().readAllBytes()).path("input");
            int n = in.isArray() ? in.size() : 1;
            boolean loading = x.getRequestURI().getPath().startsWith("/loading");
            int code; String body;
            if (loading) { code = 503; body = "{\"error\":\"Loading model\"}"; }
            else if (n > 4) { code = 422; body = "{\"message\":\"batch size " + n + " > maximum allowed batch size 4\",\"code\":422,\"type\":\"Validation\"}"; }
            else {
                code = 200;
                StringBuilder b = new StringBuilder("{\"data\":[");
                for (int i = 0; i < n; i++) b.append(i == 0 ? "" : ",").append("{\"index\":").append(i).append(",\"embedding\":[1,0.5,0.25]}");
                body = b.append("]}").toString();
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(code, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        });
        s.start();
        try {
            String url = "http://127.0.0.1:" + s.getAddress().getPort();
            Embeddings.Embedder e = Embeddings.http(url, "embed", false);
            List<float[]> refused = e.embedAll(List.of("a one", "a two", "a three", "a four", "a five"));
            assertTrue(refused.stream().allMatch(v -> v == null), "no vector from a refused call");
            assertEquals("it answered 422: batch size 5 > maximum allowed batch size 4", e.refused());
            assertEquals(2, e.embedAll(List.of("a one", "a two")).stream().filter(v -> v != null).count());
            assertEquals("", e.refused(), "an answered call clears it");
            Embeddings.Embedder loading = Embeddings.http(url + "/loading", "embed", false);
            assertEquals(null, loading.embed("ready"));
            assertEquals("", loading.refused(), "a server loading its model does not refuse: it is not answering yet");
        } finally { s.stop(0); }
    }
}
