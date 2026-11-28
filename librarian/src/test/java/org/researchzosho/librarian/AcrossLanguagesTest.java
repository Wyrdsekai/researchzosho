package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Searches in one language of reports written in another (0.8.5): a search none of whose words any entry holds in any form is decided by
 * meaning alone, by its own floor and margin, and its answer says so. The labelled rows of {@code search/across.txt}, both ways (12 of the
 * 114 measured, four of each group): Chinese and German searches of nine reports (eight asking their question in English, one in Japanese), and English searches of the eight English
 * questions put in Japanese; a row about a report must find it ABOUT the words, a row about nothing the library holds must find no report
 * about it. Two German searches hold a word one or two letters from a word the library holds ("Schottland", "Batterien"): with no other
 * word held, the nearest is offered and not used, and the search as typed still finds its report by meaning, the offer beside it. The vectors are the program's pinned search model's (2026-11-27), kept in the file in eight bits: no model in the suite.
 */
class AcrossLanguagesTest {

    private static final ObjectMapper M = new ObjectMapper();

    /** A search model that gives the kept vectors: a document's by its text, a search's (made with its instruction) by its words. */
    static final class Kept implements Embeddings.Embedder {
        final Map<String, float[]> vectors = new HashMap<>();
        @Override public float[] embed(String text) { return vectors.get(text); }
        @Override public float[] embedQuery(String text) { return vectors.get("?" + text); }
        @Override public boolean instructsQueries() { return true; }
        @Override public String modelId() { return "kept"; }
    }

    record Row(String id, String library, String search, String right, String expected, List<String> offered) { }

    @Test
    void aSearchNoEntryHoldsAWordOfIsDecidedByMeaningAloneBothWays(@TempDir Path tmp) throws Exception {
        Kept model = new Kept();
        Map<String, Map<String, String>> reports = new LinkedHashMap<>();
        List<Row> rows = new ArrayList<>();
        for (String line : lines()) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            switch (c[0]) {
                case "report" -> reports.computeIfAbsent(c[1], x -> new LinkedHashMap<>()).put(c[2], c[3]);
                case "vector" -> {
                    float scale = Float.parseFloat(c[2]); byte[] b = Base64.getDecoder().decode(c[3]); float[] v = new float[b.length];
                    for (int i = 0; i < b.length; i++) v[i] = b[i] * scale;
                    model.vectors.put(c[1].replace("\\n", "\n"), v);
                }
                case "row" -> rows.add(new Row(c[1], c[2], c[3], c[4], c[5], c.length > 6 && !c[6].isBlank() ? List.of(c[6].split(" ")) : List.of()));
                default -> throw new IllegalArgumentException(line);
            }
        }
        Map<String, LibraryProtocol> libraries = new HashMap<>();
        for (var lib : reports.entrySet()) {
            LibraryStore store = new LibraryStore(tmp.resolve(lib.getKey())); store.init();
            LibrarianIndex idx = new LibrarianIndex(store, model);
            for (var r : lib.getValue().entrySet()) {
                String lang = lib.getKey().equals("ja") || r.getKey().equals("I-0006") ? "ja" : "en";
                store.write(new Investigation(r.getKey() + "-" + lang, r.getValue(), Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                        "## Question\n\n" + r.getValue() + "\n\n## Answer\n\n" + r.getValue() + "\n", lang));
            }
            idx.rebuild();   // by words, then the questions' vectors, kept (a part's text has none: the pass stops there)
            idx.fillVectors(model, LibrarianIndex.Fill.toTheEnd(line -> { }));
            LibraryProtocol p = new LibraryProtocol(store);
            p.indexes = s -> new LibrarianIndex(s, model);
            libraries.put(lib.getKey(), p);
        }
        List<String> wrong = new ArrayList<>();
        int about = 0, none = 0;
        for (Row r : rows) {
            JsonNode answer = libraries.get(r.library()).search(M.readTree("{\"kind\":\"report\",\"query\":" + M.writeValueAsString(r.search()) + "}"));
            List<String> found = new ArrayList<>();   // the reports ABOUT the search: matched by meaning on their question
            for (JsonNode o : answer.path("hits")) if ("meaning".equals(o.path("match").asText()) && "question".equals(o.path("matched_in").asText())) found.add(o.path("id").asText().substring(0, 6));
            String got = found.isEmpty() ? "none" : found.equals(List.of(r.right())) ? "about" : "about:" + String.join(",", found);
            if (!got.equals(r.expected())) wrong.add(r.id() + " " + r.search() + ": " + got + ", labelled " + r.expected());
            List<String> offered = new ArrayList<>(); for (JsonNode o : answer.path("offered")) offered.add(o.path("offered").asText());
            if (!offered.equals(r.offered())) wrong.add(r.id() + " " + r.search() + ": offered " + offered + ", labelled " + r.offered());
            if (!offered.isEmpty() && answer.has("instead")) wrong.add(r.id() + ": a word offered is not also used");
            if (got.equals("about")) about++; else if (got.equals("none")) none++;
            assertEquals(Pages.t("Searched by meaning alone: no entry holds these words in any form."), answer.path("note").asText(), r.id() + " says it went by meaning alone: " + answer);
        }
        assertEquals(List.of(), wrong, "every row as labelled");
        assertEquals(12, rows.size());
        assertEquals(8, about, "the rows on a subject find their report, the German search for a blackout in a cold wave excepted");
        assertEquals(List.of("de01", "de05"), rows.stream().filter(x -> !x.offered().isEmpty()).map(Row::id).toList(), "Schottland and Batterien: the nearest word offered, the search by meaning as typed");
    }

    @Test
    void withTheSearchModelStartingASearchNoWordOfWhichIsHeldSaysItWentByWordsFindsNothingAndOffers(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Investigation inv = new Investigation("I-0001-en", "Why were CalMac ferry services in Scotland cancelled or closed so often in 2023, and what was done about it?",
                Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(), "## Question\n\nWhy were CalMac ferry services in Scotland cancelled?\n", "en");
        store.write(inv);
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        Embeddings.Embedder starting = new Embeddings.Embedder() {
            @Override public float[] embed(String text) { return null; }
            @Override public boolean starting() { return true; }
            @Override public String modelId() { return "starting"; }
        };
        LibraryProtocol p = new LibraryProtocol(store);
        p.indexes = s -> new LibrarianIndex(s, starting);
        JsonNode r = p.search(M.readTree("{\"query\":\"Fährausfälle Schottland\",\"kind\":\"report\"}"));
        assertEquals(Pages.t("Searched by words this time: search by meaning is starting."), r.path("note").asText(), r.toString());
        assertEquals(0, r.path("hits").size(), "by words, nothing: no entry holds the words as typed");
        assertEquals("scotland", r.path("offered").get(0).path("offered").asText(), "and the nearest word is offered: " + r);
        assertFalse(r.has("instead"));
    }

    private static List<String> lines() throws IOException {
        try (InputStream in = AcrossLanguagesTest.class.getResourceAsStream("/org/researchzosho/librarian/search/across.txt")) {
            assertNotNull(in);
            return List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n"));
        }
    }
}
