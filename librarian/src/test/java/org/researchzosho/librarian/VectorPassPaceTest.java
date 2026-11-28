package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How the vectors' pass paces itself (0.8.5), so that a person's own search never goes by words because the pass is embedding: on four CPU
 * cores a part takes about eight seconds and the server answers in order, so a question that comes in the middle waits for it, and the
 * status's look, which waits ten seconds, says "not answering". So: a slow model is never used beside a person's use, only in the night and
 * in a person's commands, one part a call; a fast one is, many parts a call while calls stay short, fewer when a call grows long (the card
 * taken by another program); and the pass stands back after a person's search. The times are scaled down here: a call of a fifth of a
 * second stands for one of a second. The stand-ins say how long each call took on the test's own clock
 * ({@link VectorPassAfterUpgradeTest.TestClock}), so the verdicts are theirs and not the machine's load.
 */
class VectorPassPaceTest {

    @TempDir Path turns;
    private VectorPassAfterUpgradeTest.Settings were;
    static volatile VectorPassAfterUpgradeTest.TestClock clock;

    @BeforeEach void scale() {
        were = new VectorPassAfterUpgradeTest.Settings();
        clock = new VectorPassAfterUpgradeTest.TestClock();
        VectorPassAfterUpgradeTest.Settings.real(turns, clock);
        LibrarianIndex.CALL_SECONDS = 0.2; LibrarianIndex.FAST_PART_SECONDS = 0.2;
        LibrarianIndex.MEASURE_TOKENS = 20;   // the stand-ins have no round trip worth the name: a short call measures them
    }
    @AfterEach void back() { were.back(); }

    /** A search model that takes a millisecond a call and {@code msPerToken} for each token it is sent, and keeps the size of each call and when it came. */
    static class Timed implements Embeddings.Embedder {
        volatile double msPerToken;
        final List<Integer> sizes = Collections.synchronizedList(new ArrayList<>());
        final List<Long> at = Collections.synchronizedList(new ArrayList<>());
        Timed(double msPerToken) { this.msPerToken = msPerToken; }
        private void take(List<String> ts) {
            at.add(clock.millis()); sizes.add(ts.size());
            int tk = 0; for (String t : ts) tk += LibrarianIndex.estTokens(t);
            clock.pass(1 + tk * msPerToken);   // what the call took
        }
        @Override public float[] embed(String t) { take(List.of(t)); return new float[]{1, 0.5f, 0.25f}; }
        @Override public List<float[]> embedAll(List<String> ts) { take(ts); List<float[]> out = new ArrayList<>(); for (String t : ts) out.add(new float[]{1, 0.5f, 0.25f}); return out; }
        @Override public String modelId() { return "timed"; }
    }

    /** A library with reports of many short sections: enough parts for the calls to grow. */
    static LibraryStore library(Path tmp, int reports, int sections, Timed model) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex idx = new LibrarianIndex(store, model);
        for (int r = 1; r <= reports; r++) {
            StringBuilder b = new StringBuilder("## Question\n\nWhat is in part " + r + "?\n\n");
            for (int s = 1; s <= sections; s++) b.append("## Section ").append(s).append("\n\nThe text of section ").append(s).append(" of report ").append(r).append(", long enough to be a passage of its own in the index of the library.\n\n");
            Investigation inv = new Investigation(String.format("I-%04d-part-%d", r, r), "Part " + r, Finding.State.draft, "model:test", String.format("2026-11-%02dT10:00:00Z", r), List.of(), List.of(), b.toString());
            store.write(inv);
        }
        idx.rebuild();   // the reports' vectors wait; the stamp asked the model one sentence, forgotten here
        model.sizes.clear(); model.at.clear();
        return store;
    }

    static LibrarianIndex.Fill beside(AtomicBoolean awake) { return new LibrarianIndex.Fill(clock.millis() + 600_000, true, awake::get, true, line -> { }); }
    static LibrarianIndex.Fill night() { return new LibrarianIndex.Fill(clock.millis() + 600_000, true, () -> true, false, line -> { }); }

    @Test
    void aFastModelGetsManyPartsACallBesideAPersonsUse(@TempDir Path tmp) throws Exception {
        Timed card = new Timed(0);
        LibraryStore store = library(tmp, 2, 40, card);
        LibrarianIndex idx = new LibrarianIndex(store, card);
        idx.shape();
        LibrarianIndex.Filled f = idx.fillVectors(card, beside(new AtomicBoolean(true)));
        assertEquals("", f.stopped(), f.toString());
        assertEquals(LibrarianIndex.MAX_BATCH, f.largestBatch(), "the calls grow to the bound: " + card.sizes);
        assertTrue(card.sizes.stream().allMatch(n -> n <= LibrarianIndex.MAX_BATCH), card.sizes.toString());
        assertFalse(idx.shape().vectorsWait());
        assertTrue(idx.fast("timed"), "the speed is kept for the next look");
    }

    @Test
    void aSlowModelIsNeverUsedBesideAPersonsUseOnlyAtNightOnePartACall(@TempDir Path tmp) throws Exception {
        Timed cpu = new Timed(2.0);   // a part of 700 tokens would take 1.4 s: slow by the scaled measure
        LibraryStore store = library(tmp, 2, 6, cpu);
        LibrarianIndex idx = new LibrarianIndex(store, cpu);
        LibrarianIndex.Filled beside = idx.fillVectors(cpu, beside(new AtomicBoolean(true)));
        assertEquals(0, beside.made(), beside.toString());
        assertEquals(List.of(1, 1, 1, 1), cpu.sizes, "two rounds of two sentences to measure it (the sentence, and four times as long), and no part: " + cpu.sizes);
        assertTrue(beside.stopped().contains("slow"), beside.stopped());
        assertFalse(idx.fast("timed"));
        // the service's look knows it now and sends nothing at all
        cpu.sizes.clear();
        IndexUpkeep.look(store, cpu, () -> true);
        assertEquals(List.of(), cpu.sizes, "beside a person's use a slow model gets nothing");
        // the night's time is bounded: a pass whose time is up stops and the rest wait
        LibrarianIndex.Filled bounded = idx.fillVectors(cpu, new LibrarianIndex.Fill(clock.millis() + 150, true, () -> true, false, line -> { }));
        assertEquals("its time was up", bounded.stopped(), bounded.toString());
        assertTrue(idx.shape().vectorsWait());
        // the night: one part a call, to the end
        LibrarianIndex.Filled n = idx.fillVectors(cpu, night());
        assertEquals("", n.stopped(), n.toString());
        assertEquals(1, n.largestBatch(), cpu.sizes.toString());
        assertFalse(idx.shape().vectorsWait());
    }

    @Test
    void aModelThatTurnsSlowInTheMiddleGetsFewerPartsACall(@TempDir Path tmp) throws Exception {
        Timed card = new Timed(0) {
            @Override public List<float[]> embedAll(List<String> ts) { if (sizes.size() == 6) msPerToken = 1.0; return super.embedAll(ts); }   // another program takes the card
            @Override public float[] embed(String t) { if (sizes.size() == 6) msPerToken = 1.0; return super.embed(t); }
        };
        LibraryStore store = library(tmp, 2, 60, card);
        LibrarianIndex idx = new LibrarianIndex(store, card);
        LibrarianIndex.Filled f = idx.fillVectors(card, night());
        assertEquals("", f.stopped(), f.toString());
        List<Integer> s = new ArrayList<>(card.sizes);
        int peak = s.indexOf(Collections.max(s));
        assertTrue(Collections.max(s) >= 16, "it grew while fast: " + s);
        assertTrue(s.subList(peak, s.size()).stream().anyMatch(n -> n < Collections.max(s) / 2), "and shrank when calls grew long: " + s);
        assertTrue(s.get(s.size() - 1) <= 8, "a slow card gets small calls: " + s);
        // beside a person's use, a model that turns slow stops the pass
        Timed turning = new Timed(0) {
            @Override public List<float[]> embedAll(List<String> ts) { if (sizes.size() == 3) msPerToken = 3.0; return super.embedAll(ts); }
            @Override public float[] embed(String t) { if (sizes.size() == 3) msPerToken = 3.0; return super.embed(t); }
        };
        LibraryStore other = library(tmp.resolve("b"), 1, 30, turning);
        LibrarianIndex o = new LibrarianIndex(other, turning);
        LibrarianIndex.Filled b = o.fillVectors(turning, beside(new AtomicBoolean(true)));
        assertTrue(b.stopped().contains("slow"), b.toString());
        assertTrue(o.shape().vectorsWait(), "the rest wait for the night");
    }

    @Test
    void thePassStandsBackAfterAPersonsSearchAndStopsWhenTheModelSleeps(@TempDir Path tmp) throws Exception {
        Timed card = new Timed(0);
        LibraryStore store = library(tmp, 1, 4, card);
        LibrarianIndex idx = new LibrarianIndex(store, card);
        LibrarianIndex.QUIET_MS = 400;
        long started = clock.millis();
        LibrarianIndex.lastQueryMs = started;   // a person searched just now
        idx.fillVectors(card, beside(new AtomicBoolean(true)));
        assertTrue(card.at.get(0) - started >= 350, "nothing is sent while a person searches: " + (card.at.get(0) - started) + " ms");
        // asleep for a person's searches: the service's look sends nothing
        Timed asleep = new Timed(0);
        LibraryStore other = library(tmp.resolve("b"), 1, 4, asleep);
        LibrarianIndex.lastQueryMs = 0;
        new LibrarianIndex(other, asleep).fillVectors(asleep, night());   // measured fast once
        new LibrarianIndex(other, Embeddings.none()).rebuild();   // the vectors to make again: made by another model, then by this one
        new LibrarianIndex(other, asleep).rebuild();
        asleep.sizes.clear();
        IndexUpkeep.look(other, asleep, () -> false);
        assertEquals(List.of(), asleep.sizes, "a model asleep is not woken by the look");
        IndexUpkeep.look(other, asleep, () -> true);
        assertFalse(asleep.sizes.isEmpty(), "awake and fast: the look makes vectors");
    }
}
