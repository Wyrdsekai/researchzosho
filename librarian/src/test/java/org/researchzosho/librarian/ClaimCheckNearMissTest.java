package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A name a claim gives that its pages spell another way is not waved through (2026-12-01: "Hiraka Train Station is served by the Nara
 * Line", cited to a page about Hiraoka Station, was judged supported and carried a passage found word for word, the passage holding what was
 * said of the station and not its name). The rule needs no model: a capitalised word of five letters or more that none of the cited pages
 * holds as a whole word, while one of them holds a word with its first three letters and last two, within two edits, that is neither a
 * beginning of it nor begun by it.
 */
class ClaimCheckNearMissTest {

    static final String HIRAOKA = "Hiraoka Station is a railway station in Higashiosaka, Osaka Prefecture. Hiraoka Station is served by the Kintetsu Nara Line. "
            + "The station opened in 1914. Trains stop at Hiraoka every few minutes.";

    /** A judge that says yes to everything and copies the claim's own first words as its passage; every call counted. */
    static final class Judge implements Researcher.Drive {
        final AtomicInteger calls = new AtomicInteger();
        @Override public String classify(ArrayNode messages, int maxTokens) {
            calls.incrementAndGet();
            String p = messages.get(0).path("content").asText();
            return p.contains("\"quote\"") ? "{\"quote\": \"none\"}" : "{\"verdict\": \"supported\"}";
        }
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32768; }
    }

    static ClaimCheck.Source page(int n, String text) { return new ClaimCheck.Source(n, "https://stations.example/" + n, "Station " + n, text); }

    @Test
    void aNameItsPageSpellsAnotherWayIsCannotTellWithNoJudge() {
        Judge j = new Judge();
        ClaimCheck.Verdict v = ClaimCheck.check("Hiraka Train Station is served by the Nara Line", List.of(page(5, HIRAOKA)), j, () -> true);
        assertEquals(ClaimCheck.CANNOT_TELL, v.check());
        assertEquals("the cited page writes \"Hiraoka\" where the statement says \"Hiraka\"", v.why());
        assertEquals(0, j.calls.get(), "no model was asked");
    }

    @Test
    void aNameThePageHoldsGoesToTheJudgeHoweverItIsWritten() {
        for (String claim : List.of("Hiraoka Station is served by the Nara Line", "Hiraoka's trains run on the Nara Line", "HIRAOKA Station is served by the Nara Line")) {
            Judge j = new Judge();
            ClaimCheck.Verdict v = ClaimCheck.check(claim, List.of(page(1, HIRAOKA)), j, () -> true);
            assertEquals(ClaimCheck.SUPPORTED, v.check(), claim);
            assertEquals(true, j.calls.get() > 0, "the judge read it: " + claim);
        }
        // diacritics folded: the page writes Kōbe, the claim Kobe
        assertNull(ClaimCheck.nearMiss("Kobe Station is in Hyogo", List.of(page(1, "Kōbe Station is a railway station in Hyōgo Prefecture."))));
    }

    @Test
    void aLongerOrShorterFormOfTheSameWordIsTheSameWord() {
        // a plural the page does not write, and a shorter form of a word it does: one is a beginning of the other
        assertNull(ClaimCheck.nearMiss("The Hiraokas of the line are busy", List.of(page(1, HIRAOKA))));
        assertNull(ClaimCheck.nearMiss("Japan has many small stations", List.of(page(1, "Many Japanese stations are small, and most are served often."))));
        // a shorter form whose last letters do not tell it apart: only that one begins the other keeps it from being taken for another name
        assertNull(ClaimCheck.nearMiss("Kotaka Station is on the hill", List.of(page(1, "Kotakaka Station is on the hill above the town."))));
    }

    @Test
    void aWordInAScriptWithNoCapitalsIsLeftToTheJudge() {
        Judge j = new Judge();
        ClaimCheck.Verdict v = ClaimCheck.check("平岡駅は近鉄奈良線の駅である", List.of(page(1, "枚岡駅は近鉄奈良線の駅である。")), j, () -> true);
        assertEquals(ClaimCheck.SUPPORTED, v.check());
        assertEquals(true, j.calls.get() > 0);
    }

    @Test
    void aClaimCitingTwoPagesIsCaughtOnlyWhenTheNameIsOnNeither() {
        String other = "Hiraka is a small village in the hills. Its station is served by the Nara Line.";
        assertNull(ClaimCheck.nearMiss("Hiraka Station is served by the Nara Line", List.of(page(1, HIRAOKA), page(2, other))), "the second page has the name");
        Judge j = new Judge();
        ClaimCheck.Verdict v = ClaimCheck.check("Hiraka Station is served by the Nara Line", List.of(page(1, HIRAOKA), page(2, "The Nara Line runs from Fuse to Yamato-Saidaiji.")), j, () -> true);
        assertEquals(ClaimCheck.CANNOT_TELL, v.check());
        assertEquals("a cited page writes \"Hiraoka\" where the statement says \"Hiraka\"", v.why());
        assertEquals(0, j.calls.get());
    }
}
