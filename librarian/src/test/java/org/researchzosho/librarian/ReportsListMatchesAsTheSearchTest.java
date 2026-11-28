package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The list of reports decides which report is about a search's words and which mentions them exactly as the search does, by meaning
 * too (0.8.5): on a library with vectors, for a whole question whose report the search found by meaning on its question, library_reports
 * gave a total of 0 and put every report under "partly", because the list matched by words alone (2026-11-27). Both now go through one
 * call ({@link LibrarianIndex#found}); the list says when it went by words because the search model is starting, as the search says it;
 * a list without words asks the search model nothing.
 */
class ReportsListMatchesAsTheSearchTest {

    private static final ObjectMapper M = new ObjectMapper();

    static final String WIRE = "I-0001-how-is-a-broken-undersea-wire-spliced", HARBOUR = "I-0002-what-did-the-harbour-board-spend",
            CABLE = "I-0003-how-is-a-broken-telegraph-cable-mended";

    /**
     * Three axes: a text or a search about undersea or submarine wires on the first; any other text on the second; any other search on the
     * third, so that it is near nothing. It counts what it is asked to embed.
     */
    static final class StandIn implements Embeddings.Embedder {
        final AtomicInteger asked = new AtomicInteger();
        boolean starting;
        @Override public float[] embed(String t) { return vector(t, new float[]{0, 1, 0}); }
        @Override public float[] embedQuery(String q) { return vector(q, new float[]{0, 0, 1}); }
        private float[] vector(String t, float[] otherwise) {
            asked.incrementAndGet();
            if (starting) return null;
            String l = t.toLowerCase(Locale.ROOT);
            return l.contains("undersea") || l.contains("submarine") ? new float[]{1, 0, 0} : otherwise;
        }
        @Override public String modelId() { return "stand-in"; }
        @Override public boolean starting() { return starting; }
    }

    static LibraryStore library(Path tmp, StandIn model) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        report(store, WIRE, "How is a broken undersea wire spliced at sea?", "## Answer\n\nA ship lifts the two ends to its deck, joins the cores and seals the join before it is lowered again.\n");
        report(store, HARBOUR, "What did the harbour board spend in 1900?", "## Answer\n\nIt spent most on dredging and a new crane for the quay.\n\n"
                + "## The telegraph\n\nA small part went on the submarine line to the island, whose shore end had to be dug up and laid again twice that winter.\n");
        report(store, CABLE, "How is a broken telegraph cable mended at sea?", "## Answer\n\nA cable ship grapples the broken telegraph cable from the sea floor and splices it on deck.\n");
        report(store, "I-0004-which-bread-rises-best", "Which bread rises best in a cold kitchen?", "## Answer\n\nA rye sourdough, left overnight.\n");
        report(store, "I-0005-who-chairs-the-cycling-club", "Who chairs the cycling club?", "## Answer\n\nThe club's chair is elected each spring.\n");
        report(store, "I-0006-what-do-the-night-buses-cost", "What do the night buses cost?", "## Answer\n\nA flat fare at every hour.\n");
        LibrarianIndex idx = new LibrarianIndex(store, model);
        idx.rebuild();
        idx.fillVectors(model, LibrarianIndex.Fill.toTheEnd(line -> { }));   // the questions' and the sections' vectors, as the pass after a rebuild makes them
        return store;
    }

    private static void report(LibraryStore store, String id, String question, String body) throws Exception {
        store.write(new Investigation(id, question, Finding.State.draft, "model:test", "2026-11-0" + id.charAt(5) + "T10:00:00Z", List.of(), List.of(),
                "## Question\n\n" + question + "\n\n" + body));
    }

    static LibraryProtocol protocol(LibraryStore store, StandIn model) {
        LibraryProtocol p = new LibraryProtocol(store);
        p.indexes = s -> new LibrarianIndex(s, model);
        return p;
    }

    /** Each report the answer marks as a match, with how and where: "meaning question", "words section". */
    private static Map<String, String> marks(JsonNode rows) {
        Map<String, String> out = new TreeMap<>();
        for (JsonNode o : rows) if (!o.path("match").asText("partly").equals("partly")) out.put(o.path("id").asText(), o.path("match").asText() + " " + o.path("matched_in").asText());
        return out;
    }

    static final String BY_MEANING = "repairing submarine communication links after a fault";

    @Test
    void aReportAboutTheWordsByMeaningIsListedAsAboutAndOneThatMentionsThemAsAMention(@TempDir Path tmp) throws Exception {
        StandIn model = new StandIn();
        LibraryProtocol p = protocol(library(tmp, model), model);
        JsonNode list = p.reports(M.readTree("{\"words\":\"" + BY_MEANING + "\"}"));
        assertEquals(Map.of(WIRE, "meaning question", HARBOUR, "meaning section"), marks(list.path("reports")), list.toString());
        assertEquals(2, list.path("total").asInt());
        for (JsonNode o : list.path("reports")) {
            assertEquals(o.path("id").asText().equals(WIRE), o.path("in_question").asBoolean(), "about: its question; a mention: not: " + o);
            if (o.path("id").asText().equals(HARBOUR)) assertEquals("The telegraph", o.path("section").asText(), o.toString());
        }
        assertFalse(list.has("note"), "the search model answered");
    }

    @Test
    void theListAndTheSearchAgree(@TempDir Path tmp) throws Exception {
        StandIn model = new StandIn();
        LibraryProtocol p = protocol(library(tmp, model), model);
        for (String words : List.of(BY_MEANING, "telegraph cable", "broken cable", "harbour crane", "cable crane", "bread")) {
            Map<String, String> listed = marks(p.reports(M.readTree("{\"words\":\"" + words + "\"}")).path("reports"));
            Map<String, String> found = marks(p.search(M.readTree("{\"query\":\"" + words + "\",\"kind\":\"report\"}")).path("hits"));
            assertEquals(found, listed, "\"" + words + "\": the list marks what the search marks");
        }
        assertEquals(Map.of(CABLE, "words question"), marks(p.reports(M.readTree("{\"words\":\"telegraph cable\"}")).path("reports")));
    }

    @Test
    void theListSaysWhenItWentByWordsAndAsksNothingWithoutWords(@TempDir Path tmp) throws Exception {
        StandIn model = new StandIn();
        LibraryProtocol p = protocol(library(tmp, model), model);
        model.asked.set(0);
        assertEquals(6, p.reports(M.readTree("{}")).path("total").asInt());
        assertEquals(0, model.asked.get(), "a list without words asks the search model nothing");
        p.reports(M.readTree("{\"words\":\"telegraph cable\"}"));
        assertEquals(1, model.asked.get(), "with words, one vector: the words' own");
        model.starting = true;
        JsonNode list = p.reports(M.readTree("{\"words\":\"" + BY_MEANING + "\"}"));
        assertEquals("Searched by words this time: search by meaning is starting.", list.path("note").asText(), list.toString());
        assertEquals(0, list.path("total").asInt(), "by words nothing holds these words");
        assertEquals(list.path("note").asText(), p.search(M.readTree("{\"query\":\"" + BY_MEANING + "\",\"kind\":\"report\"}")).path("note").asText(), "as the search says it");
    }
}
