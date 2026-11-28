package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A report mentions a search's words in a section only when they stand within one passage of it (0.8.5): on a library of 271 reports
 * the question "how did the first cable across the atlantic break down" listed, as a report that mentions it, a long dossier about a
 * novelist whose one section of several thousand words held "cable", "atlantic" and "break" far apart; `reports telegraph cable` listed
 * it too, by a newspaper's name in one place of its timeline and "cable" in another (2026-11-27). The words the report's question holds
 * are not asked of the passage; the passage shown is the paragraph where the words stand together.
 */
class MentionWithinOnePassageTest {

    private static final ObjectMapper M = new ObjectMapper();

    static final String FAR = "I-0001-what-is-the-history-of-the-harbour", NEAR = "I-0002-why-did-the-first-undersea-telegraph-fail",
            ACROSS = "I-0003-who-paid-for-the-second-attempt", ASKED = "I-0004-how-was-the-atlantic-crossed-by-wire", LATER = "I-0005-what-happened-to-the-old-line";

    /** Paragraphs of words none of the searches holds, about {@code words} words in all. */
    static String filler(int words) {
        StringBuilder b = new StringBuilder();
        for (int n = 0; n < words; n += 10) b.append("The tide came in over the sand and went out again slowly.\n\n");
        return b.toString();
    }

    static LibraryStore library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        report(store, FAR, "What is the history of the harbour town?", "## Timeline\n\n1821: a cable is laid across the harbour mouth.\n\n" + filler(300)
                + "1880: an Atlantic emigrant office opens on the quay.\n\n" + filler(300) + "1950: the thaw lets the ice break up at last.\n");
        report(store, NEAR, "Why did the first undersea telegraph between the continents fail?", "## What went wrong\n\n" + filler(300)
                + "The Atlantic cable of 1858 carried messages for three weeks before a break in its insulation silenced it.\n\n" + filler(300));
        report(store, ACROSS, "Who paid for the second attempt to join the continents by wire?", "## The money\n\nThe merchants lost what they had put into the Atlantic cable.\n\n"
                + "After the break they raised the money again.\n");
        report(store, ASKED, "How was the Atlantic crossed by wire?", "## The crossing\n\n" + filler(500) + "The cable was mended after a break in mid-ocean.\n");
        report(store, LATER, "What happened to the old line?", "## The line\n\nThe Atlantic cable, the Atlantic cable, the Atlantic cable: so the papers called it for a year.\n\n"
                + filler(500) + "In 1870 a ship lifted the Atlantic cable off the Irish coast.\n\nThe break was found a mile further out.\n");
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return store;
    }

    private static void report(LibraryStore store, String id, String question, String body) throws Exception {
        store.write(new Investigation(id, question, Finding.State.draft, "model:test", "2026-11-0" + id.charAt(5) + "T10:00:00Z", List.of(), List.of(),
                "## Question\n\n" + question + "\n\n" + body));
    }

    private static List<String> ids(JsonNode array) { List<String> out = new ArrayList<>(); for (JsonNode n : array) out.add(n.path("id").asText()); return out; }

    @Test
    void theWordsFarApartInOneLongSectionAreNoMentionAndWithinOnePassageAre(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        Map<String, LibrarianIndex.Match> m = new LibrarianIndex(store, Embeddings.none()).matching("atlantic cable break", List.of(FAR, NEAR, ACROSS, ASKED, LATER), Set.of("investigation"), false);
        assertFalse(m.containsKey(FAR), "three words hundreds of words apart: " + m.keySet());
        for (String id : List.of(NEAR, ACROSS, LATER)) assertEquals("section", m.get(id).in(), id + ": " + m.keySet());
        assertEquals("section", m.get(ASKED).in(), "its question holds \"atlantic\", 500 words before the passage that holds the other two: " + m.keySet());

        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode list = p.reports(M.readTree("{\"words\":\"atlantic cable break\"}"));
        assertFalse(ids(list.path("reports")).contains(FAR), list.toString());
        assertTrue(ids(list.path("partly")).contains(FAR), "listed apart, as one that holds only some of them: " + list.path("partly"));
        assertTrue(ids(list.path("reports")).containsAll(List.of(NEAR, ACROSS, ASKED, LATER)), list.toString());
        for (JsonNode h : p.search(M.readTree("{\"query\":\"atlantic cable break\",\"kind\":\"report\"}")).path("hits"))
            assertEquals(h.path("id").asText().equals(FAR) ? "partly" : "words", h.path("match").asText(), "the search says the same: " + h);
    }

    @Test
    void thePassageShownIsWhereTheWordsStandTogether(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        // the paragraph that holds two of the words three times each, 500 words before the place where all three stand, is not the passage
        String together = "In 1870 a ship lifted the Atlantic cable off the Irish coast.";
        JsonNode list = p.reports(M.readTree("{\"words\":\"atlantic cable break\"}"));
        int seen = 0;
        for (JsonNode o : list.path("reports")) if (o.path("id").asText().equals(LATER)) { seen++; assertEquals(together, o.path("passage").asText(), "the best paragraph where the words stand together: " + o); }
        for (JsonNode h : p.search(M.readTree("{\"query\":\"atlantic cable break\",\"kind\":\"report\"}")).path("hits"))
            if (h.path("id").asText().equals(LATER)) { seen++; assertEquals(together, h.path("snippet").asText(), h.toString()); assertEquals("The line", h.path("section").asText()); }
        assertEquals(2, seen, "the report is on the list and among the search's hits");
        String across = new LibrarianIndex(store, Embeddings.none()).windowOf("The merchants lost what they had put into the Atlantic cable.\n\nAfter the break they raised the money again.\n", List.of("atlantic", "cable", "break"));
        assertEquals("The merchants lost what they had put into the Atlantic cable.\n\nAfter the break they raised the money again.", across, "either side of a paragraph break: both paragraphs");
    }
}
