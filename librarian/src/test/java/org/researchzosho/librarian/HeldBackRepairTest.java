package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one-time repair (2026-12-15): what was made from a let-in run's filings before they were held back is put as it would have been had
 * they always been. Stand-ins only: the library of {@link HeldBackTest}, its second report about garden tools SAID by its ledger line to have
 * let in {@code explicit}; its claim fed a summary article, a subject, a triple and the catalog's index file, and an ordinary claim gained a
 * source and a note from it.
 */
class HeldBackRepairTest {
    @TempDir Path home;
    private String realHome;
    @BeforeEach void before() { realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate(); HeldBack.forget(); }
    @AfterEach void after() { System.setProperty("user.home", realHome); Config.invalidate(); HeldBack.forget(); }

    static final String HELD_WORDS = "Ash handles crack outdoors";

    @Test
    void whatWasMadeFromAHeldRunIsMadeAsIfItHadAlwaysBeenHeldBackOnceAndNeverAgain(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        LibrarianIndex index = new LibrarianIndex(store);
        // the held claim, as the review left it before the rule: a subject and a triple
        Finding two = store.finding(h.s().claimTwo());
        Finding catalogued = new Finding(two.id(), two.title(), List.of("garden-tools"), two.state(), two.claimType(), two.confidence(), two.writer(), two.recordedAt(), two.validAsOf(),
                two.volatility(), two.reviewBy(), two.sources(), two.supersedes(), two.review(), two.body(), new Finding.Triple("ash handles", "crack in", "rain"), two.notes());
        store.write(catalogued); index.upsert(catalogued);
        // an ordinary claim on the same subject, which gained a source and a note from the held run
        Finding own = new Finding("F-0006-oiled-spades-last", "Oiled spades last", List.of("garden-tools"), Finding.State.accepted, Finding.ClaimType.extraction, Finding.Confidence.medium,
                "model:test", "2026-12-01T00:00:00Z", "2026-12-01", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://tools.example/spades", "n/a", "cited by " + h.s().one()), new Finding.Source("https://tools.example/handles", "n/a", "corroborates, from " + h.s().two())),
                List.of(), null, "Oiled spades last.\n", null, List.of(new Finding.Note("corroborated", "librarian:test", "2026-12-02", "the same claim from an independent source, https://tools.example/handles (" + h.s().two() + "); 2 independent source(s) now")));
        own = new Finding(own.id(), own.title(), own.subjects(), own.state(), own.claimType(), own.confidence(), own.writer(), own.recordedAt(), own.validAsOf(), own.volatility(), own.reviewBy(),
                own.sources(), own.supersedes(), new Finding.Review(2, "librarian:test", "accepted", own.contentHash(), "2026-12-02T00:00:00Z"), own.body(), own.triple(), own.notes());
        store.write(own); index.upsert(own);
        // a summary article written from both claims, and one written from the ordinary claim alone
        Files.createDirectories(store.articlesDir());
        Path mixed = store.articlesDir().resolve("A-garden-tools.md"), plain = store.articlesDir().resolve("A-spades.md");
        Files.writeString(mixed, "---\ntitle: Garden tools\nshelf_hash: sha256:0\n---\nSpades last [" + h.s().claimOne() + "]. " + HELD_WORDS + " [" + h.s().claimTwo() + "].\n", StandardCharsets.UTF_8);
        Files.writeString(plain, "---\ntitle: Spades\nshelf_hash: sha256:0\n---\nSpades last [" + h.s().claimOne() + "].\n", StandardCharsets.UTF_8);
        // the index file as an earlier version wrote it, with the held claim's title
        Files.writeString(store.indexFile(), "# Index\n\n- [accepted] " + h.s().claimTwo() + " — " + HELD_WORDS + "\n", StandardCharsets.UTF_8);

        String said = HeldBack.repair(store);
        assertEquals("held back: 1 ordinary claim lost the 1 source and 1 note they had gained from runs that let in what the library leaves out by default; 1 summary that cited such runs' "
                + "claims dropped, to be written again by the nightly summaries; the catalog's index file written again without them", said, "one plain line, counts and no content");
        Finding after = store.finding(own.id());
        assertEquals(List.of("https://tools.example/spades"), after.sources().stream().map(Finding.Source::locator).toList(), "the ordinary claim keeps its own source only");
        assertEquals(List.of(), after.notes(), "and loses the note it gained");
        assertEquals(Finding.State.accepted, after.state());
        assertFalse(after.reviewStale(), "and nothing else: its review stands for it as it now is");
        assertFalse(Files.exists(mixed), "the summary that cited the held claim is dropped, for the nightly summaries to write again");
        assertTrue(Files.exists(plain), "one that did not stays");
        String indexFile = Files.readString(store.indexFile());
        assertFalse(indexFile.contains(HELD_WORDS) || indexFile.contains(h.s().two()), indexFile);
        assertTrue(indexFile.contains(h.s().claimOne()), "the ordinary claims are listed: " + indexFile);
        assertEquals(1, new LibrarianIndex(store).subjectCounts().getOrDefault("garden-tools", 0), "the subject counts the ordinary claim alone");
        assertTrue(Graph.build(store).edges().stream().noneMatch(e -> h.s().claimTwo().equals(e.findingId())), "the map holds no edge of the held claim's triple");
        assertTrue(Files.readString(HeldBack.repairMarker(store)).contains("held back: 1 ordinary claim"), "it records that it ran, and what it did");

        String before = Files.readString(store.findingsDir().resolve(own.id() + ".md"));
        assertNull(HeldBack.repair(store), "never again once it has run");
        Files.delete(HeldBack.repairMarker(store));
        assertTrue(HeldBack.repair(store).startsWith("held back: 0 ordinary claims lost the 0 sources and 0 notes"), "and run again by hand it changes nothing");
        assertEquals(before, Files.readString(store.findingsDir().resolve(own.id() + ".md")));
    }

    @Test
    void aLibraryWhoseLedgerIsEmptyIsNotLookedAt(@TempDir Path tmp) throws Exception {
        HeldBackPinTest.Shelves s = HeldBackPinTest.shelves(tmp.resolve("lib"));
        long reads = FindingsCache.READS.get();
        assertNull(HeldBack.repair(s.store()));
        assertEquals(reads, FindingsCache.READS.get(), "not a claim read");
        assertFalse(Files.exists(HeldBack.repairMarker(s.store())), "and nothing written: a ledger that gains a line later is repaired then");
    }
}
