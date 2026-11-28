package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The passage of a report that holds a search's words, the days a list of reports is narrowed by, and the phone's Read tab narrowed. */
class ReportPassagesTest {

    static final String BODY = "## Question\n\nWhat do heat pumps cost to run?\n\n## Answer\n\nA heat pump costs less to run than a gas furnace where power is cheap [1].\n\n"
            + "The output falls in the cold.\n\n## Caveats\n\nPrices change by the month.\n\n## Sources\n\n[1] https://example.org/heat-pump-costs heat pump running costs\n";

    @Test
    void thePassageIsTheAnswersNotTheQuestionsAndTheListsComeLast() {
        List<Passages.Passage> best = Passages.best(BODY, "heat pump", 3);
        assertEquals("Answer", best.get(0).section(), best.toString());
        assertTrue(best.get(0).text().startsWith("A heat pump costs less"));
        for (Passages.Passage p : best) assertNotEquals("Question", p.section(), "the question repeated is never the passage");
        for (Passages.Passage p : best) assertNotEquals("Sources", p.section(), "a list of sources only when nothing else holds the words");
        assertEquals("Sources", Passages.best(BODY, "example.org", 1).get(0).section(), "and then it is given");
        assertTrue(Passages.best(BODY, "zeppelin", 3).isEmpty());
        List<Passages.Passage> inOrder = Passages.inOrder(BODY, "cold month", 5);
        assertEquals(List.of("Answer", "Caveats"), inOrder.stream().map(Passages.Passage::section).toList(), "in the order of the text");
    }

    @Test
    void aTableIsReadRowByRowAndDoesNotOutweighTheAnswerByItsLength() {
        String body = "## Answer\n\nA heat pump keeps heating to -25 C.\n\n## Evidence\n\n| claim | source | quote |\n|---|---|---|\n"
                + "| heat pump COP | [1] | \"the heat pump, the heat pump and the heat pump in the cold\" |\n".repeat(6) + "| a heat pump at -15 C | [2] | \"a heat pump\" |\n";
        Passages.Passage best = Passages.best(body, "heat pump", 1).get(0);
        assertEquals("Answer", best.section(), best.toString());
        List<Passages.Passage> rows = Passages.inOrder(body, "-15", 5);
        assertEquals(1, rows.size(), "one row, not the whole table: " + rows);
        assertTrue(rows.get(0).text().startsWith("| a heat pump at -15 C"), rows.toString());
    }

    @Test
    void aLongParagraphIsCutToAWindowAroundTheWordsAndJapaneseIsFoundByItsPairs() {
        String para = "Words before. ".repeat(80) + "The ferry closed in March. " + "Words after. ".repeat(80);
        String w = Passages.best("## Answer\n\n" + para, "ferry", 1).get(0).text();
        assertTrue(w.length() <= Passages.MAX_CHARS + 4 && w.contains("ferry closed") && w.startsWith("… ") && w.endsWith(" …"), w);
        assertEquals("回答", Passages.best("## 回答\n\n島のフェリーは三月に運休した。\n", "フェリー", 1).get(0).section());
    }

    @Test
    void theReportWhoseQuestionHoldsTheWordsComesBeforeOneThatOnlySaysThemOften(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(new Investigation("I-0001-why-did-the-ferry-close", "Why did the ferry close?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Answer\n\nBoth engines failed in March and no other vessel was free.\n\n## Background\n\n" + "The archive holds letters, minutes and ledgers. ".repeat(200) + "\n"));
        store.write(new Investigation("I-0002-island-transport-in-winter", "How do the islands travel in winter?", Finding.State.draft, "model:test", "2026-11-02T10:00:00Z", List.of(), List.of(),
                "## Answer\n\n" + "The ferry would close at dusk, and the ferry would close in a storm. ".repeat(5) + "\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        List<ReportList.Row> rows = ReportList.list(store, new ReportList.Narrow("ferry close", null, null, ""));
        assertEquals("I-0001-why-did-the-ferry-close", rows.get(0).report().id(), rows.stream().map(r -> r.report().id() + " " + r.score() + " " + r.inQuestion()).toList().toString());
        assertTrue(rows.get(0).inQuestion());
    }

    @Test
    void aDayIsADateAMonthOrATimeAgoAndAnythingElseIsRefusedWithTheForms() {
        LocalDate today = LocalDate.of(2026, 11, 27);
        assertEquals(LocalDate.of(2026, 11, 20), ReportList.parseDay("2026-11-20", "since", today));
        assertEquals(LocalDate.of(2026, 11, 1), ReportList.parseDay("2026-11", "since", today));
        assertEquals(LocalDate.of(2026, 11, 20), ReportList.parseDay("7 days", "since", today));
        assertEquals(LocalDate.of(2026, 11, 13), ReportList.parseDay("2 weeks ago", "since", today));
        assertEquals(LocalDate.of(2026, 8, 27), ReportList.parseDay("3 months", "since", today));
        assertNull(ReportList.parseDay(" ", "since", today));
        ProtocolError e = assertThrows(ProtocolError.class, () -> ReportList.parseDay("yesterday-ish", "before", today));
        assertTrue(e.getMessage().startsWith("before is a day"), e.getMessage());
    }

    @Test
    void thePhonesReadTabNarrowsByWordsAndGoesOnToTheNextPage(@TempDir Path tmp) throws Exception {
        LibraryStore store = ReportsFoundAgainTest.library(tmp);
        JsonNode heat = PhonePage.reads(store, Patrons.Patron.PERSON, Map.of("q", "heat pumps"));
        assertEquals(ReportsFoundAgainTest.HEAT, heat.path("reports").get(0).path("id").asText(), heat.toString());
        assertTrue(heat.path("reports").get(0).path("passage").asText().contains("heat pump"));
        for (int i = 6; i <= 36; i++) store.write(new Investigation(String.format("I-%04d-question-%d", i, i), "Question " + i, Finding.State.draft, "model:test", String.format("2026-11-21T10:%02d:00Z", i), List.of(), List.of(), "## Answer\n\nAnswer " + i + ".\n"));
        JsonNode first = PhonePage.reads(store, Patrons.Patron.PERSON, Map.of());
        JsonNode next = PhonePage.reads(store, Patrons.Patron.PERSON, Map.of("cursor", first.path("next").asText()));
        assertEquals(6, next.path("reports").size(), "36 reports: thirty, then six");
        assertEquals(ReportsFoundAgainTest.CANAL, next.path("reports").get(5).path("id").asText(), "the oldest last");
        assertFalse(next.has("next"));
    }
}
