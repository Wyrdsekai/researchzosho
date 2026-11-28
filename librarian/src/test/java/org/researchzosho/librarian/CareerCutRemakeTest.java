package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A cut the library must make again, and the model gives none (0.8.5): a change in how the library makes a cut makes every one again at the
 * next search, and a model that was down, out of time or answering something else failed that search, and the nightly watch, where the
 * cut made before would have served.
 */
class CareerCutRemakeTest {
    final CareerFindTest search = new CareerFindTest();

    @BeforeEach void standIns() { search.standIns(); CareerCut.NEAR = (city, within, km) -> new CareerCut.Towns("", List.of()); }
    @AfterEach void back() { search.back(); CareerCut.NEAR = CareerCut::nearFromWikidata; CareerCut.FELL_BACK.remove(); }

    /** The search's stand-in model, but for the cut, which gets the answer given (or the exception thrown). */
    void cutAnswers(Function<String, String> cut) {
        Researcher.Drive inner = search.new StandIn();
        Career.DRIVE = () -> new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { return inner.chat(m, t, x, y); }
            @Override public int contextWindow() { return inner.contextWindow(); }
            @Override public String prose(ArrayNode m, int max) { return inner.prose(m, max); }
            @Override public String classify(ArrayNode m, int max) {
                String p = m.get(0).path("content").asText();
                return p.startsWith("Turn what a person wants") ? cut.apply(p) : inner.classify(m, max);
            }
        };
    }

    static Cut madeBefore(List<String> searchTitles) {
        return new Cut(List.of("VP"), List.of(), List.of(), List.of(), List.of("Boston", "MA"), "fine", List.of("US", "United States"), List.of(), List.of(), 0, 0, "library",
                "2026-11-20", "made under 0.8.4", List.of(), 0, searchTitles, List.of());
    }

    Career.Seeker seeker(LibraryStore store, Path tmp) throws Exception {
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.setWant(store, s, "role", "decided", "Head of Hardware");
        return s;
    }

    @Test void aModelDownOrAnsweringSomethingElseLeavesTheCutMadeBefore(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, tmp);
        for (Function<String, String> model : List.<Function<String, String>>of(p -> "", p -> "I cannot help with that.", p -> { throw new IllegalStateException("timed out"); })) {
            CareerCut.save(store, s, madeBefore(List.of("VP of Hardware")));
            cutAnswers(model);
            Cut c = CareerCut.current(store, s);
            assertEquals(List.of("VP of Hardware"), c.searchTitles(), "the cut made before stands");
            String said = "Your search used the filter made on 2026-11-20, because the model did not answer; it is made again at the next search.";
            assertEquals(said, CareerCut.FELL_BACK.get());
            assertTrue(Files.readString(s.dir(store).resolve("log.jsonl")).contains(said));
            assertEquals("made under 0.8.4", CareerCut.kept(store, s).basis(), "left as it was: the next search tries again");
        }
        // a filter with no titles beside a decided role is none to fall back on
        Cut noTitles = new Cut(List.of(), List.of(), List.of(), List.of(), List.of("Boston"), "", List.of(), List.of(), List.of(), 0, 0, "library", "2026-11-20", "made under 0.8.4");
        CareerCut.save(store, s, noTitles);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> CareerCut.current(store, s));
        assertEquals("The search did not run: the model did not answer when the library made your filter again, and the filter made on 2026-11-20 has no titles to search with. "
                + "Check that the model server is running, then search again.", e.getMessage());
        // with no role decided, a filter of places only is a whole one
        Career.setWant(store, s, "role", "open", "");
        Career.setWant(store, s, "place", "decided", "Boston");
        assertEquals(List.of("Boston"), CareerCut.current(store, s).places());
        // no cut at all: the error as before
        Files.delete(CareerCut.file(store, s));
        Career.setWant(store, s, "role", "decided", "Head of Hardware");
        assertThrows(IllegalStateException.class, () -> CareerCut.current(store, s));
        assertEquals("", CareerCut.FELL_BACK.get());
    }

    @Test void theSearchAndTheNightlyWatchSayWhichFilterTheyUsed(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = search.seeker(store, tmp);
        CareerFind.run(store, s, x -> { }, () -> false);
        Cut made = CareerCut.kept(store, s);
        Cut old = new Cut(made.titles(), made.titlesAlso(), made.titlesNot(), made.areas(), made.places(), made.remote(), made.remoteWhere(), made.preferTitles(), made.preferPlaces(),
                made.maxPeople(), made.minPeople(), made.by(), "2026-11-20", "made under 0.8.4", made.nearby(), made.nearKm(), made.searchTitles(), made.alsoTitles(), made.placeGuess());
        CareerCut.save(store, s, old);
        cutAnswers(p -> "");
        String said = CareerFind.run(store, s, x -> { }, () -> false);
        assertTrue(said.contains("Your search used the filter made on 2026-11-20, because the model did not answer; it is made again at the next search."), said);
        int before = Files.readString(s.dir(store).resolve("log.jsonl")).split("Your search used the filter made on 2026-11-20", -1).length;
        assertEquals("made under 0.8.4", CareerCut.kept(store, s).basis());
        // the nightly watch remakes a cut when the model answers; down, it keeps the one made before and goes on
        assertTrue(CareerWatch.set(store, s, true).startsWith("The library will watch every night"));
        String night = CareerWatch.nightly(store, true, () -> false);
        assertFalse(night.contains("no watch due"), night);
        assertEquals("made under 0.8.4", CareerCut.kept(store, s).basis());
        String log = Files.readString(s.dir(store).resolve("log.jsonl"));
        assertEquals(before + 1, log.split("Your search used the filter made on 2026-11-20", -1).length, "the watch said so too");
    }
}
