package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A report as the index keeps it (0.8.5): its question, its sections by their headings and kinds, and the parts its sections' vectors are
 * made of, none longer than what the search model takes (6,000 characters: a longer text is embedded by its head alone, and its end is then
 * found by words only). A paragraph of 20,000 characters, one with no space at all, and a table of 300 lines are cut within it.
 */
class ReportSectionsTest {

    static final String BODY = "## Question\n\nWhy did the Texas grid fail in February 2021?\n\n"
            + "## Answer (as submitted by the run — draft until reviewed)\n\n"
            + "## Answer\n\nThe gas plants froze and the wind turbines iced, while demand for heat rose to a winter record.\n\n"
            + "## Evidence\n\n| claim | source | quote |\n|---|---|---|\n| plants froze | https://a.example | froze |\n\n"
            + "## Worker findings (fan sub-investigations, verbatim)\n\nWorker 1 read the regulator's report on the February outages and its list of plants.\n\n"
            + "## Sources cited\n\n- https://a.example\n";

    static Investigation report(String body) {
        return new Investigation("I-0005-why-the-texas-grid-failed", "Why the Texas grid failed", Finding.State.draft, "model:test", "2026-11-05T10:00:00Z", List.of(), List.of(), body);
    }

    @Test
    void aReportIsItsQuestionAndItsSectionsByKind() {
        ReportSections.Cut c = ReportSections.of(report(BODY));
        assertEquals("Why did the Texas grid fail in February 2021?", c.question());
        List<String> headings = c.sections().stream().map(ReportSections.Section::heading).toList();
        assertEquals(List.of("Answer", "Evidence", "Worker findings (fan sub-investigations, verbatim)", "Sources cited"), headings, "the empty frame heading is no section");
        assertEquals(List.of(ReportSections.Kind.OWN, ReportSections.Kind.EVIDENCE, ReportSections.Kind.PROSE, ReportSections.Kind.LIST),
                c.sections().stream().map(ReportSections.Section::kind).toList());
        // the words of a section are searched with its report's question beside them
        assertTrue(c.words(c.sections().get(0)).contains("Texas") && c.words(c.sections().get(0)).contains("gas plants froze"));
        // vectors for the write-up and the run's prose; the evidence table and the lists by words alone
        assertEquals(List.of("Answer", "Worker findings (fan sub-investigations, verbatim)"), c.parts().stream().map(p -> p.section().heading()).toList());
        assertTrue(c.embedded(c.parts().get(0)).startsWith("Why did the Texas grid fail in February 2021?\nAnswer\nThe gas plants froze"), c.embedded(c.parts().get(0)));
    }

    @Test
    void theQuestionIsTheQuestionAsAskedNotTheLinesTheRunAddsUnderIt() {
        String body = "## Question\n\nWhy did the Texas grid fail in February 2021?\n\nResearched by default (a-model via a-machine): 1.1 M prompt tokens, 52 % of it from the cache, 36,301 written.\n\n"
                + "Limits asked for: up to 30 turns. The run finished within them.\n\n## Answer\n\nThe gas plants froze and the wind turbines iced, while demand for heat rose to a winter record.\n";
        ReportSections.Cut c = ReportSections.of(report(body));
        assertEquals("Why did the Texas grid fail in February 2021?", c.question());
        assertEquals("Why did the Texas grid fail in February 2021?", c.asked(), "what the question's vector is made of");
        assertFalse(c.words(c.sections().get(0)).contains("prompt tokens"));
        assertFalse(c.embedded(c.parts().get(0)).contains("Limits asked for"));
    }

    @Test
    void noPartIsLongerThanTheSearchModelTakes() {
        StringBuilder words = new StringBuilder();   // one paragraph of 20,000 characters, no sentence end
        while (words.length() < 20_000) words.append("the cable ship grappled the line from the sea floor and spliced it ");
        StringBuilder cjk = new StringBuilder();     // one paragraph with no space at all
        while (cjk.length() < 20_000) cjk.append("海底電信ケーブルの修理船が引き上げて継ぎ直した");
        StringBuilder table = new StringBuilder("| row | what | where |\n|---|---|---|\n");   // a table of 300 lines as one block
        for (int i = 1; i <= 300; i++) table.append("| ").append(i).append(" | a cable repaired by the ship number ").append(i).append(" | the North Atlantic, off Valentia |\n");
        String body = "## Question\n\nHow is a broken telegraph cable mended at sea?\n\n## Answer\n\n" + words + "\n\n## Kanji\n\n" + cjk + "\n\n## Repairs\n\n" + table;
        ReportSections.Cut c = ReportSections.of(report(body));
        List<ReportSections.Part> parts = c.parts();
        assertTrue(parts.size() > 10, "cut into many parts: " + parts.size());
        for (ReportSections.Part p : parts) {
            String sent = c.embedded(p);
            assertTrue(sent.length() <= Embeddings.MAX_CHARS, p.section().heading() + " part " + p.number() + " sends " + sent.length() + " characters");
            assertTrue(LibrarianIndex.estTokens(p.text()) <= LibrarianIndex.CHUNK_TOKENS, p.section().heading() + " part " + p.number() + " is " + LibrarianIndex.estTokens(p.text()) + " tokens");
        }
        // every row of the table is in a part, whole
        StringBuilder repairs = new StringBuilder();
        for (ReportSections.Part p : parts) if (p.section().heading().equals("Repairs")) repairs.append(p.text()).append('\n');
        for (int i = 1; i <= 300; i++) assertTrue(repairs.indexOf("| " + i + " | a cable repaired by the ship number " + i + " | the North Atlantic, off Valentia |") >= 0, "row " + i);
        assertFalse(repairs.toString().contains("\n\n"), "a table's rows stay rows");
    }
}
