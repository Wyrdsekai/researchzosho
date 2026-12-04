package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The passage of a claim that holds, when the model's copy is not in the page word for word or the model gave none: the program finds the
 * page's own sentence, with no model, from the longest run of the copy's words in the page (five or more), else of the claim's own; the
 * passage is the page's text as it stands. (2026-12-01: a small hosted model's copies of the passages of 13 true statements of 78 were not
 * in their pages word for word, and the answer lost them.) The report check does none of this.
 */
class ClaimPassageTest {

    static final String PAGE = "Brooklyn Bridge is a hybrid cable-stayed suspension bridge in New York City. The Brooklyn Bridge opened on May 24, 1883 [ 30 ] , after "
            + "fourteen years of work. Its main span is 1,595.5 feet (486.3 m) long, the longest of its day. The bridge was designed by John A. Roebling.";

    /** A judge that says yes, and copies {@code copy} when it is asked for the passage; every call counted. */
    static final class Judge implements Researcher.Drive {
        final AtomicInteger calls = new AtomicInteger();
        final String copy;
        Judge(String copy) { this.copy = copy; }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            calls.incrementAndGet();
            return messages.get(0).path("content").asText().contains("\"quote\"") ? "{\"quote\": \"" + copy + "\"}" : "{\"verdict\": \"supported\"}";
        }
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32768; }
    }

    static ClaimCheck.Verdict check(String claim, String copy) {
        return ClaimCheck.check(claim, List.of(new ClaimCheck.Source(1, "https://encyclopedia.example/bridge", "Brooklyn Bridge", PAGE)), new Judge(copy), () -> true);
    }

    @Test
    void aCopyThatLeavesOutAFootnoteMarkOrAParenthesisGetsThePagesOwnSentence() {
        ClaimCheck.Verdict v = check("The bridge first carried traffic in the spring of 1883 after years of work", "The Brooklyn Bridge opened on May 24, 1883, after fourteen years of work");
        assertEquals(ClaimCheck.SUPPORTED, v.check());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [ 30 ] , after fourteen years of work.", v.quote(), "the page's sentence, footnote mark and all");
        assertTrue(PAGE.contains(v.quote()));
        assertEquals(1, v.quoteSource());
        ClaimCheck.Verdict w = check("The main span of the bridge was the longest of its day", "Its main span is 1,595.5 feet long, the longest of its day");
        assertEquals("Its main span is 1,595.5 feet (486.3 m) long, the longest of its day.", w.quote());
        assertTrue(PAGE.contains(w.quote()));
    }

    @Test
    void aCopyAndAClaimWithNoRunOfFiveWordsInThePageGetNoPassageAndSaySo() {
        ClaimCheck.Verdict v = check("It carries both cars and walkers between the boroughs", "The deck holds six lanes and a raised walkway for people on foot");
        assertEquals(ClaimCheck.SUPPORTED, v.check(), "the judge's yes stands");
        assertEquals("", v.quote());
        assertEquals(ClaimCheck.UNMATCHED, v.why());
    }

    @Test
    void noCopyAndAClaimThatSharesFiveWordsInARowWithThePageGetsThePagesSentence() {
        for (String none : List.of("none", "")) {
            ClaimCheck.Verdict v = check("Records say the bridge was designed by John A. Roebling himself", none);
            assertEquals("The bridge was designed by John A. Roebling.", v.quote(), "copy \"" + none + "\"");
            assertTrue(PAGE.contains(v.quote()));
        }
    }

    @Test
    void noCopyAndNoSharedRunGetsNoPassageAndSaysTheModelGaveNone() {
        ClaimCheck.Verdict v = check("It carries both cars and walkers between the boroughs", "none");
        assertEquals("", v.quote());
        assertEquals(ClaimCheck.NO_COPY, v.why());
    }

    @Test
    void aLongSentenceGivesAboutSixtyWordsAroundTheRunAsThePageHasThem() {
        String longPage = "Opening day. " + "On that morning crowds gathered along both banks of the river to watch, ".repeat(6)
                + "and the Brooklyn Bridge opened on May 24, 1883 to great applause from everyone present, " + "while the bands played and boats sounded their horns, ".repeat(6) + "until night fell.";
        String q = CiteCheck.pageOwn(longPage, "the Brooklyn Bridge opened on May 24 1883 to great applause", "");
        assertTrue(longPage.contains(q), q);
        assertTrue(q.contains("the Brooklyn Bridge opened on May 24, 1883 to great applause"), q);
        int words = q.split("\\s+").length;
        assertTrue(words >= 55 && words <= 62, words + " words: " + q);
    }

    @Test
    void theReportPathMakesNoExtraCallAndFindsNoPassage() {
        Judge j = new Judge("none");
        CiteCheck.Ref ref = new CiteCheck.Ref(1, "https://encyclopedia.example/bridge", "", "Brooklyn Bridge");
        Map<CiteCheck.Ref, String> texts = new LinkedHashMap<>(Map.of(ref, PAGE));
        // a clause that shares a run of five words with the page: the caller's path would give the page's sentence; the report's gives nothing
        String clause = "Records say the bridge was designed by John A. Roebling himself";
        CiteCheck.Decision report = CiteCheck.decide(clause, List.of(ref), texts, j, () -> true, false);
        assertEquals(CiteCheck.SUPPORTED, report.verdict());
        assertEquals("", report.passage());
        assertFalse(report.copied());
        assertEquals(0, j.calls.get(), "settled by its words in the page, and no passage asked");
        CiteCheck.Decision caller = CiteCheck.decide(clause, List.of(ref), texts, j, () -> true, true);
        assertEquals("The bridge was designed by John A. Roebling.", caller.passage());
        assertEquals(1, j.calls.get(), "the caller's path asks the model for its copy once");
    }

    /**
     * A run of little words matches no passage: a statement about the sources that repeats a phrase of the question which the page has too,
     * and a run of function words around one noun. The same phrase inside a run that says something does.
     */
    @Test
    void aRunOfLittleWordsMatchesNoPassage() {
        String page = "Harry Bentley, the neighbour from across the hall, called them Mr. J and Mrs. J in every episode. He worked as an interpreter.";
        assertEquals("", CiteCheck.pageOwn(page, "", "The sources do not state who called George and Louise \"Mr. J\" and \"Mrs. J\""),
                "the nicknames are on the page; who used them is not what the statement says");
        assertEquals("", CiteCheck.pageOwn(page, "none", "The sources do not state who called George and Louise \"Mr. J\" and \"Mrs. J\""));
        assertEquals("Harry Bentley, the neighbour from across the hall, called them Mr. J and Mrs. J in every episode.",
                CiteCheck.pageOwn(page, "", "Bentley called them Mr. J and Mrs. J in every episode of the series"));
        String province = "South Sulawesi is a province in the southern peninsula of Sulawesi. Its capital is Makassar.";
        assertEquals("", CiteCheck.pageOwn(province, "", "The area is a province in the east of the country"), "five words in a row, one of them a noun");
        assertEquals("South Sulawesi is a province in the southern peninsula of Sulawesi.", CiteCheck.pageOwn(province, "", "South Sulawesi is a province in the region of Sulawesi"),
                "the same five with the name before them");
        assertTrue(CiteCheck.substantial(new String[]{"its", "main", "span", "is", "1", "595", "5", "feet"}, 0, 8), "a figure and the words around it");
        assertFalse(CiteCheck.substantial(new String[]{"mr", "j", "and", "mrs", "j"}, 0, 5));
        assertFalse(CiteCheck.substantial(new String[]{"the", "opening", "ceremonies", "of", "the"}, 0, 5), "two words that carry something are not three");
    }

    /**
     * Where the words of the model's copy stand in several places, the passage is the one that holds the most of the statement: a page's
     * title is five words of the award's name and nothing of who won it. And the statement's own words, with no copy to point at a passage,
     * are matched only to a passage that holds half of what the statement says.
     */
    @Test
    void ofSeveralPlacesThePassageIsTheOneThatSaysTheMostOfTheStatement() {
        String page = "Aga Khan Award for Architecture\nThe award is given every three years.\n"
                + "In the 1986 cycle the Yaama Mosque in Tahoua, Niger, received the Aga Khan Award for Architecture [ 34 ] with ten other projects.";
        String claim = "The Yaama Mosque in Niger won the 1986 Aga Khan Award for Architecture";
        // the copy's one run of five words stands in the title first, and in the sentence that says it
        assertEquals("In the 1986 cycle the Yaama Mosque in Tahoua, Niger, received the Aga Khan Award for Architecture [ 34 ] with ten other projects.",
                CiteCheck.pageOwn(page, "Aga Khan Award for Architecture: Yaama Mosque, Niger", claim));
        String titleOnly = "Aga Khan Award for Architecture\nThe award is given every three years to projects in many countries.";
        assertEquals("", CiteCheck.pageOwn(titleOnly, "", claim), "the title holds the award's name, less than half of what the statement says");
        assertEquals("", CiteCheck.pageOwn(titleOnly, "none", claim));
        assertEquals("Aga Khan Award for Architecture", CiteCheck.pageOwn(titleOnly, "the Aga Khan Award for Architecture (AKAA)", claim),
                "what the model itself pointed at is given as the page has it, as its copy would be were it word for word");
    }
}
