package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Written before the held-back rule (2026-12-14) and kept after it: a library whose ledger of what runs let in is empty gives every reader
 * what it gave before. Two ordinary reports on near questions, a claim filed from each, a page saved by each, an open question left by each:
 * the push to a run, a worker's shelf search, the chat's reading of a report, a search over the protocol, the list of reports, and an export
 * all hold both, as they did. {@code HELDBACK_DUMP}, when set, names a folder the readers' whole answers are written to, to be compared by
 * hand before and after a change; nothing asserted depends on it.
 */
class HeldBackPinTest {
    static final ObjectMapper J = new ObjectMapper();

    @TempDir Path home;
    private String realHome;
    @BeforeEach void before() { realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate(); }
    @AfterEach void after() { System.setProperty("user.home", realHome); Config.invalidate(); }

    static final String Q_ONE = "Which garden tools last longest?";
    static final String Q_TWO = "Which garden tools last longest outdoors?";
    static final String PUSHED = "Garden tools: which last longest outdoors before they crack?";

    /** The library both tests read: two ordinary reports on near questions, each with a claim, a saved page and an open question. */
    record Shelves(LibraryStore store, String one, String two, String claimOne, String claimTwo, Path pageOne, Path pageTwo) { }

    static Shelves shelves(Path dir) throws Exception {
        LibraryStore store = new LibraryStore(dir); store.init();
        LibrarianIndex index = new LibrarianIndex(store);
        Path pageOne = RawCapture.capture(store, "https://tools.example/spades", "Garden tools: steel spades last for decades when they are kept dry. Garden tools need oil.", "Spades that last", "researchzosho-web-fetch", "", "");
        Path pageTwo = RawCapture.capture(store, "https://tools.example/handles", "Garden tools outdoors: ash handles crack when garden tools are left in the rain.", "Handles left outdoors", "researchzosho-web-fetch", "", "");
        String one = Acquisitions.admit(store, index, Q_ONE, "## Answer\n\nGarden tools of forged steel last longest: steel spades last for decades [1].\n\n## References\n\n1. https://tools.example/spades", "patron:person",
                "SUB-QUESTION: which garden tools last longest\nSUMMARY: forged steel garden tools last longest\nEVIDENCE:\n- steel spades last for decades — source: https://tools.example/spades", id -> { }).id();
        String two = Acquisitions.admit(store, index, Q_TWO, "## Answer\n\nGarden tools left outdoors last less long: ash handles crack in the rain [1].\n\n## References\n\n1. https://tools.example/handles", "patron:person",
                "SUB-QUESTION: which garden tools last longest outdoors\nSUMMARY: garden tools outdoors crack\nEVIDENCE:\n- ash handles crack in the rain — source: https://tools.example/handles", id -> { }).id();
        String claimOne = claim(store, index, "F-0001-steel-spades-last-for-decades", "Steel spades last for decades", "Garden tools: steel spades last for decades when kept dry.", "https://tools.example/spades", one);
        String claimTwo = claim(store, index, "F-0002-ash-handles-crack-outdoors", "Ash handles crack outdoors", "Garden tools: ash handles crack when left outdoors in the rain.", "https://tools.example/handles", two);
        store.write(store.investigation(one).withFindings(List.of(claimOne)));
        store.write(store.investigation(two).withFindings(List.of(claimTwo)));
        index.upsert(store.investigation(one)); index.upsert(store.investigation(two));
        Frontier.fromReport(store, one, List.of("How long do forged garden forks last?"));
        Frontier.fromReport(store, two, List.of("Do oiled garden tool handles crack less outdoors?"));
        SearchLog.add(store, List.of(new SearchLog.Entry("2026-12-01", "Garden tools: which last longest?", "web", "garden tools last longest", 0, 0, 7, one),
                new SearchLog.Entry("2026-12-02", "Garden tools: which last longest outdoors?", "web", "garden tools outdoors crack", 0, 0, 5, two)));
        return new Shelves(store, one, two, claimOne, claimTwo, pageOne, pageTwo);
    }

    static String claim(LibraryStore store, LibrarianIndex index, String id, String title, String body, String page, String report) throws Exception {
        Finding f = new Finding(id, title, List.of(), Finding.State.accepted, Finding.ClaimType.extraction, Finding.Confidence.medium, "model:test",
                Instant.now().toString(), "2026-12-01", Finding.Volatility.stable, "", List.of(new Finding.Source(page, "n/a", "cited by " + report)), List.of(), null, body + "\n");
        store.write(f);
        index.upsert(f);
        return id;
    }

    /** What each reader gives, by name: the run's push, the worker's shelf search, the chat's reading, the protocol's search, the list, the export. */
    static Map<String, String> readers(Shelves s) throws Exception {
        LibraryProtocol p = new LibraryProtocol(s.store());
        String push = Researcher.known(s.store(), PUSHED);
        String shelf = new Researcher.ShelfSearchTool(s.store(), List.of()).execute(J.readTree("{\"query\":\"garden tools last\"}"));
        ObjectNode chat = p.get(J.readTree("{\"id\":\"" + s.two() + "\"}"));
        ObjectNode search = p.search(J.readTree("{\"query\":\"garden tools\"}"));
        ObjectNode list = p.reports(J.readTree("{}"));
        String export = new String(Export.markdown(s.store(), s.two(), null).bytes(), StandardCharsets.UTF_8);
        Map<String, String> vault = Vault.notes(s.store());
        return Map.of("push", push, "shelf", shelf, "chat", chat.toPrettyString(), "search", search.toPrettyString(), "list", list.toPrettyString(), "export", export, "vault", String.join("\n=====\n", vault.keySet()));
    }

    static List<String> ids(JsonNode arr, String field) { List<String> out = new ArrayList<>(); for (JsonNode n : arr) out.add(n.path(field).asText()); return out; }

    @Test
    void anEmptyLedgerGivesEveryReaderBothReportsAsBefore() throws Exception {
        Shelves s = shelves(home.resolve("lib"));
        assertFalse(Files.exists(s.store().root().resolve("catalog").resolve("run-content.tsv")), "nothing let in: the ledger is not there");
        Map<String, String> got = readers(s);
        String dump = System.getenv("HELDBACK_DUMP");
        if (dump != null && !dump.isBlank()) { Files.createDirectories(Path.of(dump)); for (var e : got.entrySet()) Files.writeString(Path.of(dump).resolve(e.getKey() + ".txt"), mask(e.getValue(), s)); }

        assertTrue(got.get("push").contains("Steel spades last for decades") && got.get("push").contains("Ash handles crack outdoors"), "the push to a run holds both claims:\n" + got.get("push"));
        assertTrue(got.get("push").contains("garden tools outdoors crack") && got.get("push").contains("garden tools last longest"), "and the search log of both runs:\n" + got.get("push"));
        assertTrue(got.get("shelf").contains(s.one()) || got.get("shelf").contains("Steel spades"), "a worker's shelf search finds the first report's work:\n" + got.get("shelf"));
        assertTrue(got.get("shelf").contains("Ash handles") || got.get("shelf").contains("tools.example/handles"), "and the second's:\n" + got.get("shelf"));
        JsonNode chat = J.readTree(got.get("chat"));
        assertEquals(s.two(), chat.path("entry").path("id").asText(), "the chat reads the second report by its id");
        assertTrue(chat.path("entry").path("body").asText().contains("ash handles crack"), got.get("chat"));
        JsonNode search = J.readTree(got.get("search"));
        List<String> hits = ids(search.path("hits"), "id");
        assertTrue(hits.contains(s.one()) && hits.contains(s.two()), "a protocol search finds both reports: " + hits);
        assertTrue(hits.contains(s.claimOne()) && hits.contains(s.claimTwo()), "and both claims: " + hits);
        JsonNode list = J.readTree(got.get("list"));
        assertEquals(List.of(s.two(), s.one()), ids(list.path("reports"), "id"), "the list holds both, newest first");
        assertEquals(2, list.path("total").asInt());
        assertFalse(list.has("held_back"), "and says nothing of anything held back");
        assertTrue(got.get("export").contains("ash handles crack"), "the report exports whole");
        assertTrue(got.get("vault").contains(s.one()) && got.get("vault").contains(s.two()), "the vault writes both reports:\n" + got.get("vault"));
        assertTrue(got.get("vault").contains(s.claimTwo()), "and both claims");
        assertTrue(got.get("vault").contains(s.pageTwo().getFileName().toString().replace(".md", "")), "and both pages");
    }

    /** A reader's answer with its moments set aside, so two runs of it compare line for line. */
    static String mask(String text, Shelves s) {
        return text.replaceAll("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?Z", "<instant>").replaceAll("\"took_ms\" : \\d+", "\"took_ms\" : 0")
                .replaceAll("\"elapsed_ms\" : \\d+", "\"elapsed_ms\" : 0").replaceAll("\"score\" : [0-9.E-]+", "\"score\" : 0");
    }
}
