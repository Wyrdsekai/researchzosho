package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the chat takes from a report is cited with the report's id and the section it comes from (0.8.5). Asked "what did my reports say
 * about X", the model gave the report's words with its id and named the section in 5 of 10 answers, though every passage it was given
 * carried its section; a small model copies a citation it is handed as it is. So every passage of a report carries its citation ready:
 * the list of reports, a search kept to reports, and a find or a section inside one report.
 */
class ReportCiteTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String ID = "I-0001-why-did-the-ferries-stop";

    static LibraryProtocol library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(new Investigation(ID, "Why did the ferries stop?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhy did the ferries stop?\n\n## Answer\n\nThe fleet is old.\n\n## Causes\n\nThe gearbox of the oldest vessel failed in the spring, and no spare vessel was free.\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return new LibraryProtocol(store);
    }

    @Test void everyPassageOfAReportCarriesItsCitation(@TempDir Path tmp) throws Exception {
        LibraryProtocol p = library(tmp);
        String cite = "[" + ID + ", section \"Causes\"]";
        JsonNode row = p.reports(M.readTree("{\"words\":\"gearbox vessel\"}")).path("reports").get(0);
        assertEquals("Causes", row.path("section").asText(), row.toString());
        assertEquals(cite, row.path("cite").asText());
        JsonNode hit = p.search(M.readTree("{\"query\":\"gearbox vessel\",\"kind\":\"report\"}")).path("hits").get(0);
        assertEquals(cite, hit.path("cite").asText(), hit.toString());
        JsonNode found = p.get(M.readTree("{\"id\":\"" + ID + "\",\"find\":\"gearbox\"}")).path("entry").path("passages").get(0);
        assertEquals(cite, found.path("cite").asText(), found.toString());
        assertEquals(cite, p.get(M.readTree("{\"id\":\"" + ID + "\",\"section\":\"Causes\"}")).path("entry").path("cite").asText());
        assertEquals("[" + ID + "]", LibraryProtocol.cite(ID, ""), "a passage before the first heading is cited by the id alone");
    }

    /**
     * The list gives the reports about the words and those that only mention them apart (0.8.5): asked "which reports do I have about X",
     * the model listed, from the one list, the reports that only mention X after the ones about it, in 7 of 13 answers where both were there.
     */
    @Test void theReportsAboutTheWordsAndThoseThatMentionThemComeApart(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String about = "I-0001-why-did-the-ferries-stop", mentions = "I-0002-how-are-islands-supplied";
        store.write(new Investigation(about, "Why did the ferries stop?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhy did the ferries stop?\n\n## Answer\n\nThe fleet is old and the ferries broke down.\n"));
        store.write(new Investigation(mentions, "How are the islands supplied?", Finding.State.draft, "model:test", "2026-11-02T10:00:00Z", List.of(), List.of(),
                "## Question\n\nHow are the islands supplied?\n\n## Answer\n\nBy lorry and by air.\n\n## Freight\n\nWhen the ferries stop, the shops run short.\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        JsonNode r = new LibraryProtocol(store).reports(M.readTree("{\"words\":\"ferries\"}"));
        assertEquals(2, r.path("reports").size(), "a program's list keeps every row: " + r);
        assertEquals(about, r.path("about").get(0).path("id").asText(), r.toString());
        assertEquals(1, r.path("about").size());
        JsonNode m = r.path("mentions").get(0);
        assertEquals(mentions, m.path("id").asText());
        assertEquals("[" + mentions + ", section \"Freight\"]", m.path("cite").asText());
        assertFalse(m.has("title"), "beside a report about the words, a mention is which report and where: " + m);
        JsonNode chat = Librarian.forTheChat((ObjectNode) r.deepCopy());
        assertEquals(List.of(about), List.of(chat.path("reports").get(0).path("id").asText()), "the chat's reports are the ones about the words: " + chat);
        assertEquals(1, chat.path("reports").size());
        assertEquals(mentions, chat.path("mentions").get(0).path("id").asText(), "and the mentions apart");
        assertFalse(chat.has("partly") || chat.has("about"), chat.toString());
        // with no report about the words, the mentions are whole rows: they are then the answer
        JsonNode only = new LibraryProtocol(store).reports(M.readTree("{\"words\":\"shops\"}"));
        assertEquals(0, only.path("about").size(), only.toString());
        assertEquals("How are the islands supplied?", only.path("mentions").get(0).path("title").asText());
    }
}
