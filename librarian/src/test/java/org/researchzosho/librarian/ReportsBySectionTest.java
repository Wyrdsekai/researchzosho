package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A report in the search index by its question and by its sections (0.8.5). On a library of 271 reports a question about a cable breaking
 * down matched a novelist's dossier that holds "cable", "atlantic" and "break" in different places of ten thousand words, and the index
 * could not tell a report ABOUT a subject (its question) from one that MENTIONS it, nor say which section says a thing. Here: a report is
 * about the words its question holds; it mentions the words one section holds with its question beside it (a section of a report about the
 * Texas grid says "the gas plants froze" and never "Texas"); words in two sections are no match; two words either side of a part's cut in
 * one section are; a hit carries the section and its passage from the index; a section is never a hit and never counted.
 */
class ReportsBySectionTest {

    private static final ObjectMapper M = new ObjectMapper();
    static final String GRID = "I-0005-why-the-texas-grid-failed", NOVEL = "I-0006-a-novelists-life", SHIP = "I-0007-cable-ships", LONG = "I-0008-a-long-history", CHEESE = "I-0004-how-cheeses-are-aged";

    static LibraryStore library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(new Investigation(GRID, "Why the Texas grid failed", Finding.State.draft, "model:test", "2026-11-05T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhy did the Texas grid fail in February 2021?\n\n## Answer\n\nThe grid lost power for days, and millions of homes were dark in the cold that week.\n\n## Generation\n\nThe gas plants froze and the wind turbines iced, so the supply fell as demand rose.\n\n## Sources cited\n\n- https://a.example/texas\n"));
        store.write(new Investigation(NOVEL, "A novelist's life", Finding.State.draft, "model:test", "2026-11-06T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWho was the novelist, and what did she write?\n\n## Early life\n\nShe grew up by the Atlantic, where her father laid telegraph lines along the coast road.\n\n## Work\n\nHer third book is about a cable that kept its secret, and the clerk at the station who read it.\n\n## Later\n\nShe took a break from writing in 1950, and went back to it ten years later.\n"));
        store.write(new Investigation(SHIP, "Cable ships", Finding.State.draft, "model:test", "2026-11-07T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhat did the cable ships of the nineteenth century do?\n\n## Answer\n\nA cable ship grappled a broken telegraph cable from the Atlantic floor and spliced it.\n"));
        StringBuilder history = new StringBuilder("## Question\n\nWhat happened in the town over a century?\n\n## The century\n\nThe first year brought a ferry across the alpha river.\n\n");
        for (int i = 0; i < 40; i++) history.append("Year y").append(i).append(" the town grew, its mill turning and its market filling, its school taking more children than the year before. ").append("\n\n");
        history.append("The last year brought the omega bridge.\n");
        store.write(new Investigation(LONG, "A long history", Finding.State.draft, "model:test", "2026-11-08T10:00:00Z", List.of(), List.of(), history.toString()));
        store.write(new Investigation(CHEESE, "How cheeses are aged", Finding.State.draft, "model:test", "2026-11-04T10:00:00Z", List.of(), List.of(),   // a fifth question: a search by meaning needs five to stand above
                "## Question\n\nHow are hard cheeses aged in a cellar?\n\n## Answer\n\nThey are turned and brushed for months in a cool damp room until the rind is firm.\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return store;
    }

    @Test
    void aReportIsAboutWhatItsQuestionHoldsAndMentionsWhatOneSectionHolds(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibrarianIndex idx = new LibrarianIndex(store, Embeddings.none());
        List<String> all = List.of(GRID, NOVEL, SHIP, LONG);
        Map<String, LibrarianIndex.Match> about = idx.matching("texas grid", all, null, false);
        assertEquals(Set.of(GRID), about.keySet());
        assertTrue(about.get(GRID).about(), about.toString());
        // a section with its report's question beside it: "texas" is the question's, "gas plants" the section's
        Map<String, LibrarianIndex.Match> gas = idx.matching("texas gas plants", all, null, false);
        assertEquals("section", gas.get(GRID).in(), gas.toString());
        assertEquals("Generation", gas.get(GRID).section());
        assertTrue(gas.get(GRID).passage().contains("gas plants froze"), gas.get(GRID).passage());
        // the words in three sections of ten thousand are no match; in one section they are
        Map<String, LibrarianIndex.Match> cable = idx.matching("atlantic telegraph cable", all, null, false);
        assertFalse(cable.containsKey(NOVEL), "words in three sections: " + cable);
        assertTrue(cable.containsKey(SHIP), cable.toString());
        // by words a section is not cut where its parts are cut for their vectors: two words either side of a part's cut are in it;
        // two words 900 words apart in it are not (0.8.5: the words stand within one passage of a section, LibrarianIndex.WINDOW)
        ReportSections.Cut c = ReportSections.of(store.investigation(LONG));
        assertTrue(c.parts().size() > 1, "the long section is in parts for its vectors: " + c.parts().size());
        String before = lastYear(c.parts().get(0).text()), after = firstYear(c.parts().get(1).text());
        Map<String, LibrarianIndex.Match> span = idx.matching(before + " " + after, all, null, false);
        assertEquals("The century", span.get(LONG).section(), before + " " + after + ": " + span);
        assertFalse(idx.matching("alpha omega", all, null, false).containsKey(LONG), "the first and the last paragraph of a long section");
    }

    /** The year-word ("y12") of a part's last paragraph, and of its first. */
    private static String lastYear(String part) { var m = YEAR.matcher(part); String y = ""; while (m.find()) y = m.group(); return y; }
    private static String firstYear(String part) { var m = YEAR.matcher(part); return m.find() ? m.group() : ""; }
    private static final Pattern YEAR = Pattern.compile("\\by\\d+\\b");

    @Test
    void theSearchAndTheListSayAboutAndMentionsApartAndNoSectionIsAHit(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode hits = p.search(args("{\"query\":\"texas gas plants\",\"kind\":\"report\"}")).path("hits");
        assertEquals(GRID, hits.get(0).path("id").asText(), hits.toString());
        assertEquals("section", hits.get(0).path("matched_in").asText(), hits.get(0).toString());
        assertEquals("Generation", hits.get(0).path("section").asText());
        assertTrue(hits.get(0).path("snippet").asText().contains("gas plants froze"));
        for (String q : List.of("cable", "texas", "alpha omega", "the", "atlantic telegraph cable"))
            for (JsonNode h : p.search(args("{\"query\":\"" + q + "\",\"k\":50}")).path("hits")) {
                assertFalse(h.path("id").asText().contains("#"), "a section is never a hit: " + h);
                assertTrue(Set.of("investigation", "finding", "raw", "article").contains(h.path("kind").asText()), h.toString());
            }
        // the list of reports: about first, then mentions with the section, then the partly ones apart; the count counts reports
        JsonNode list = p.reports(args("{\"words\":\"cable\"}"));
        List<String> ids = new ArrayList<>(); for (JsonNode r : list.path("reports")) ids.add(r.path("id").asText());
        assertEquals(List.of(SHIP, NOVEL), ids, list.toString());
        assertTrue(list.path("reports").get(0).path("in_question").asBoolean(), "the cable ships' question holds the word");
        assertEquals("question", list.path("reports").get(0).path("matched_in").asText());
        JsonNode mention = list.path("reports").get(1);
        assertFalse(mention.path("in_question").asBoolean());
        assertEquals("section", mention.path("matched_in").asText());
        assertEquals("Work", mention.path("section").asText());
        assertTrue(mention.path("passage").asText().contains("a cable that kept its secret"), mention.toString());
        assertEquals(2, list.path("total").asInt());
        JsonNode apart = p.reports(args("{\"words\":\"atlantic telegraph cable\"}"));
        List<String> partly = new ArrayList<>(); for (JsonNode r : apart.path("partly")) partly.add(r.path("id").asText());
        assertTrue(partly.contains(NOVEL), "the novelist's words lie in three sections: partly, apart: " + apart);
        assertEquals(1, apart.path("total").asInt(), apart.toString());
        // a section is no kind anyone can ask for
        ProtocolError e = assertThrows(ProtocolError.class, () -> p.search(args("{\"query\":\"cable\",\"kind\":\"section\"}")));
        assertEquals("invalid_args", e.code);
    }

    /** Axes: the grid's failure, cables at sea, a town's history; anything else a little of each. */
    static final Embeddings.Embedder MEANING = new Embeddings.Embedder() {
        @Override public float[] embed(String t) {
            String l = t.toLowerCase(Locale.ROOT);
            float a = l.contains("blackout") || l.contains("grid") || l.contains("froze") ? 1 : 0, b = l.contains("seabed") || l.contains("cable") ? 1 : 0, c = l.contains("ferry") || l.contains("bridge") ? 1 : 0;
            if (a + b + c == 0) return new float[]{0.05f, 0.05f, 0.05f, 1};
            float n = (float) Math.sqrt(a * a + b * b + c * c);
            return new float[]{a / n, b / n, c / n, 0};
        }
        @Override public String modelId() { return "meaning-stand-in"; }
    };

    @Test
    void byMeaningTheQuestionsVectorIsAboutAndAPartsMentions(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibrarianIndex idx = new LibrarianIndex(store, MEANING);
        idx.rebuild();
        idx.fillVectors(MEANING, LibrarianIndex.Fill.toTheEnd(line -> { }));
        List<String> all = List.of(GRID, NOVEL, SHIP, LONG, CHEESE);
        // "blackout" is in no report: the grid report's question is near it by meaning
        Map<String, LibrarianIndex.Match> m = idx.matching("blackout", all, null, true);
        assertEquals("question", m.get(GRID).in(), m.toString());
        assertEquals("meaning", m.get(GRID).how());
        // "seabed": the cable ships' question; the novelist's section on her book by its part's vector
        Map<String, LibrarianIndex.Match> s = idx.matching("seabed", all, null, true);
        assertEquals("question", s.get(SHIP).in(), s.toString());
        assertEquals("section", s.get(NOVEL).in(), s.toString());
        assertEquals("Work", s.get(NOVEL).section());
        List<LibrarianIndex.Hit> hits = idx.search("seabed", 10);
        for (LibrarianIndex.Hit h : hits) assertFalse(h.id().contains("#"), hits.toString());
        assertTrue(hits.stream().anyMatch(h -> h.id().equals(NOVEL) && h.section().equals("Work")), "a report found by a part carries the part's section: " + hits);
    }

    private static ObjectNode args(String json) throws Exception { return (ObjectNode) M.readTree(json); }
}
