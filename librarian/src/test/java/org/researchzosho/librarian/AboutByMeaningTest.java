package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A report is ABOUT a search by meaning when its question's vector is near the search's (0.8.5), and a short search is near most short
 * texts alike: with the query's instruction, two-word searches off the subject reached 0.342 and on the subject sat at 0.30 to 0.37, so
 * one fixed floor told them apart by about 0.01. So the rule reads where a question stands among the library's questions: its cosine,
 * its place, how far it stands above the next and above the middle of the others. The rule's numbers are placeholders, to be set from the
 * measurement; this pins its shape.
 */
class AboutByMeaningTest {

    static List<LibrarianIndex.QuestionStanding> standings(double... cos) {
        List<String> ids = new ArrayList<>(); List<Double> c = new ArrayList<>();
        for (int i = 0; i < cos.length; i++) { ids.add("I-000" + (i + 1)); c.add(cos[i]); }
        return LibrarianIndex.standings(ids, c);
    }

    @Test
    void aQuestionThatStandsAboveTheMedianIsAboutAtAScoreTheDesksFloorWouldRefuse() {
        List<LibrarianIndex.QuestionStanding> s = standings(0.50, 0.12, 0.10, 0.09, 0.08, 0.07);
        assertTrue(0.50 < LibrarianIndex.MIN_COSINE_STRICT, "the desk's floor refuses it");
        assertTrue(LibrarianIndex.about(s.get(0), 8), s.get(0).toString());
        for (LibrarianIndex.QuestionStanding q : s.subList(1, s.size())) assertFalse(LibrarianIndex.about(q, 8), q.toString());
        assertEquals(1, s.get(0).place());
        assertEquals(0.38, s.get(0).aboveNext(), 1e-9);
        assertEquals(0.095, s.get(0).median(), 1e-9);
        assertEquals(0.405, s.get(0).aboveMedian(), 1e-9);
    }

    @Test
    void twoQuestionsLevelWithEachOtherAreBothAboutOrNeither() {
        List<LibrarianIndex.QuestionStanding> pair = standings(0.50, 0.50, 0.10, 0.09, 0.08, 0.07);
        assertTrue(LibrarianIndex.about(pair.get(0), 8) && LibrarianIndex.about(pair.get(1), 8), "level with each other, above the median: " + pair);
        List<LibrarianIndex.QuestionStanding> level = standings(0.50, 0.50, 0.50, 0.49, 0.49, 0.48);
        for (LibrarianIndex.QuestionStanding q : level) assertFalse(LibrarianIndex.about(q, 8), "level with the rest: none stands above the median " + q);
    }

    @Test
    void withFewerThanFiveQuestionsNothingIsAboutByMeaning() {
        assertFalse(LibrarianIndex.about(standings(0.90).get(0), 8), "a question alone has no median to stand above");
        assertFalse(LibrarianIndex.about(standings(0.90, 0.05, 0.05, 0.05).get(0), 8));
        assertTrue(LibrarianIndex.about(standings(0.90, 0.05, 0.05, 0.05, 0.05).get(0), 8));
    }

    @Test
    void theBandsGoByTheSearchsWords() {
        List<LibrarianIndex.QuestionStanding> s = standings(0.50, 0.10, 0.09, 0.08, 0.07, 0.06);
        assertTrue(LibrarianIndex.about(s.get(0), 2), "one to three words: 0.40 and 0.29");
        assertFalse(LibrarianIndex.about(s.get(0), 4), "four or five words: 0.59 and 0.40");
        assertTrue(LibrarianIndex.about(s.get(0), 6), "six or more: 0.46 and 0.34");
        List<LibrarianIndex.QuestionStanding> t = standings(0.42, 0.10, 0.09, 0.08, 0.07, 0.06);
        assertTrue(LibrarianIndex.about(t.get(0), 3));
        assertFalse(LibrarianIndex.about(t.get(0), 6));
        assertEquals(1, LibrarianIndex.searchWords("ferries"));
        assertEquals(5, LibrarianIndex.searchWords("ferries to the outer islands"));
        assertEquals(3, LibrarianIndex.searchWords("日本の年金"));
    }

    /** Questions at chosen cosines with the search "ferries": the search is the first axis, a question at c is (c, the rest on the second). */
    static final Embeddings.Embedder CHOSEN = new Embeddings.Embedder() {
        @Override public float[] embed(String t) {
            if (t.equals("ferries")) return new float[]{1, 0, 0};
            double c = t.contains("ferry") ? 0.45 : t.contains("canal") ? 0.12 : 0.08;
            return new float[]{(float) c, (float) Math.sqrt(1 - c * c), 0};
        }
        @Override public String modelId() { return "chosen"; }
    };

    @Test
    void theIndexGivesEachQuestionsStandingAndTheMatchUsesTheRule(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String[] questions = {"When did the island ferry stop running?", "Who dug the old canal?", "Which hub to buy?", "How are cheeses aged?", "Where do swifts sleep?", "What is a quatrain?"};
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < questions.length; i++) {
            String id = String.format("I-%04d-q%d", i + 1, i + 1);
            ids.add(id);
            store.write(new Investigation(id, questions[i], Finding.State.draft, "model:test", String.format("2026-11-%02dT10:00:00Z", i + 1), List.of(), List.of(),
                    "## Question\n\n" + questions[i] + "\n\n## Answer\n\nThe answer, written at enough length to be a passage of its own in the report.\n"));
        }
        LibrarianIndex idx = new LibrarianIndex(store, CHOSEN);
        idx.rebuild();
        idx.fillVectors(CHOSEN, LibrarianIndex.Fill.toTheEnd(line -> { }));
        Map<String, LibrarianIndex.Match> m = idx.matching("ferries", ids, null, true);
        assertEquals("question", m.get(ids.get(0)).in(), m.toString());
        assertEquals(1, m.size(), "the others stand level with each other: " + m);
        String said = idx.explain("ferries", 10);
        assertTrue(said.contains("report questions by meaning (6") && said.contains("place 1 of 6") && said.contains("ABOUT"), said);
    }
}
