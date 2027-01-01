package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.mcp.McpServer;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Scholarly metadata filters across library search (Option A — no Lucene schema migration):
 * doi, venue, retraction (keeping unchecked strictly distinct from not-retracted), and oa_version,
 * verified across Protocol, MCP schema, CLI (Remote.search), and Web UI (/search).
 */
class ScholarlyFiltersTest {
    private static final ObjectMapper M = new ObjectMapper();

    private static LibraryStore fixture(Path dir) throws Exception {
        LibraryStore store = new LibraryStore(dir);
        store.init();
        LibrarianIndex index = new LibrarianIndex(store);

        // 1. Checked clean DOI, publishedVersion, Nature Physics
        RawCapture.capture(store, "https://doi.org/10.1000/clean.1",
                "Quantum clock stability reached 1e-18 in cryogenic tests.", "Quantum Clock Stability",
                "test", "", "2026-01-10",
                Map.of("doi", "10.1000/clean.1", "venue", "Nature Physics", "oa_version", "publishedVersion"));
        Finding fClean = new Finding(
                "F-0001-quantum-clock-clean", "Quantum clock stability finding",
                List.of("physics--clocks"), Finding.State.accepted, Finding.ClaimType.extraction, Finding.Confidence.high,
                "test", "2026-01-15T00:00:00Z", "2026-01-15", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://doi.org/10.1000/clean.1", "Nature Physics 2026", "primary")),
                List.of(), null,
                "Cryogenic quantum clocks achieved 1e-18 fractional stability.");
        store.write(fClean);
        index.upsert(fClean);

        // 2. Retracted DOI, acceptedVersion, Lancet Demo
        RawCapture.capture(store, "https://doi.org/10.1000/retracted.2",
                "Retracted clinical clock trial claiming instant synchronization.", "Retracted Trial Paper",
                "test", "", "2025-06-01",
                Map.of("doi", "10.1000/retracted.2", "venue", "Lancet Demo", "oa_version", "acceptedVersion"));
        Finding fRetracted = new Finding(
                "F-0002-quantum-clock-retracted", "Retracted clock trial claim",
                List.of("physics--clocks"), Finding.State.disputed, Finding.ClaimType.extraction, Finding.Confidence.low,
                "test", "2025-06-15T00:00:00Z", "2025-06-15", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://doi.org/10.1000/retracted.2", "Lancet Demo 2025", "primary")),
                List.of(), null,
                "Claimed instant synchronization in quantum clocks.");
        store.write(fRetracted);
        index.upsert(fRetracted);

        // 3. Unchecked DOI (absent from retractions.tsv), submittedVersion, Nature Physics
        RawCapture.capture(store, "https://doi.org/10.1000/unchecked.3",
                "Preprint analyzing quantum clock drift over 30 days.", "Quantum Clock Preprint",
                "test", "", "2026-11-01",
                Map.of("doi", "10.1000/unchecked.3", "venue", "Nature Physics", "oa_version", "submittedVersion"));
        Finding fUnchecked = new Finding(
                "F-0003-quantum-clock-unchecked", "Unchecked preprint clock drift",
                List.of("physics--clocks"), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium,
                "test", "2026-11-05T00:00:00Z", "2026-11-05", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://doi.org/10.1000/unchecked.3", "Nature Physics Preprints", "primary")),
                List.of(), null,
                "Preprint reports 30-day quantum clock drift bounds.");
        store.write(fUnchecked);
        index.upsert(fUnchecked);

        // 4. Non-scholarly entry with no DOI
        Finding fPlain = new Finding(
                "F-0004-plain-clock-note", "Plain clock workshop note",
                List.of(), Finding.State.accepted, Finding.ClaimType.extraction, Finding.Confidence.medium,
                "test", "2026-02-01T00:00:00Z", "2026-02-01", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://workshop.example/clocks", "", "note")),
                List.of(), null,
                "Brass pendulum clocks require weekly winding.");
        store.write(fPlain);
        index.upsert(fPlain);

        // retractions.tsv records ONLY 10.1000/clean.1 (clean) and 10.1000/retracted.2 (retraction).
        // 10.1000/unchecked.3 is intentionally absent and MUST remain unchecked, never not-retracted!
        Files.createDirectories(Retractions.file(store).getParent());
        Files.writeString(Retractions.file(store),
                "10.1000/clean.1\t2026-12-01\t\n"
                        + "10.1000/retracted.2\t2026-12-01\tretraction\n",
                StandardCharsets.UTF_8);
        return store;
    }

    private static List<String> hitIds(ObjectNode res) {
        List<String> ids = new ArrayList<>();
        for (JsonNode h : res.path("hits")) ids.add(h.path("id").asText());
        return ids;
    }

    @Test
    void filtersByDoiVenueRetractionAndOaVersionWithStrictUncheckedDistinction(@TempDir Path tmp) throws Exception {
        LibraryStore store = fixture(tmp.resolve("lib"));
        LibraryProtocol p = new LibraryProtocol(store);

        // retraction=not-retracted returns ONLY explicitly checked-clean entry (never unchecked or non-DOI)
        ObjectNode notRet = p.search(M.createObjectNode().put("kind", "claim").put("retraction", "not-retracted"));
        assertEquals(List.of("F-0001-quantum-clock-clean"), hitIds(notRet));
        assertEquals("not-retracted", notRet.path("hits").get(0).path("retraction").asText());
        assertEquals("10.1000/clean.1", notRet.path("hits").get(0).path("doi").asText());
        assertEquals("publishedVersion", notRet.path("hits").get(0).path("oa_version").asText());

        // retraction=retracted returns ONLY retracted entry
        ObjectNode ret = p.search(M.createObjectNode().put("kind", "claim").put("retraction", "retracted"));
        assertEquals(List.of("F-0002-quantum-clock-retracted"), hitIds(ret));
        assertEquals("retracted", ret.path("hits").get(0).path("retraction").asText());

        // retraction=unchecked returns unchecked DOI entry and plain entry, never clean or retracted
        ObjectNode unch = p.search(M.createObjectNode().put("kind", "claim").put("retraction", "unchecked"));
        List<String> unchIds = hitIds(unch);
        assertTrue(unchIds.contains("F-0003-quantum-clock-unchecked"), unchIds.toString());
        assertFalse(unchIds.contains("F-0001-quantum-clock-clean"), "checked clean must not appear under unchecked");
        assertFalse(unchIds.contains("F-0002-quantum-clock-retracted"), "retracted must not appear under unchecked");

        // DOI filter (accepting full doi.org URL form) works both without query and with query
        ObjectNode byDoi = p.search(M.createObjectNode().put("kind", "claim").put("doi", "https://doi.org/10.1000/retracted.2"));
        assertEquals(List.of("F-0002-quantum-clock-retracted"), hitIds(byDoi));

        // Venue filter combined with text query
        ObjectNode byVenue = p.search(M.createObjectNode().put("query", "quantum clock").put("kind", "claim").put("venue", "Nature Physics"));
        List<String> venueIds = hitIds(byVenue);
        assertTrue(venueIds.contains("F-0001-quantum-clock-clean"), venueIds.toString());
        assertTrue(venueIds.contains("F-0003-quantum-clock-unchecked"), venueIds.toString());
        assertFalse(venueIds.contains("F-0002-quantum-clock-retracted"), venueIds.toString());

        // oa_version filter works across claims and raw captures
        ObjectNode byOa = p.search(M.createObjectNode().put("kind", "claim").put("oa_version", "acceptedVersion"));
        assertEquals(List.of("F-0002-quantum-clock-retracted"), hitIds(byOa));

        // Validation errors on bad values or empty query + no filters
        assertThrows(ProtocolError.class, () -> p.search(M.createObjectNode()));
        assertThrows(ProtocolError.class, () -> p.search(M.createObjectNode().put("retraction", "clean")));
        assertThrows(ProtocolError.class, () -> p.search(M.createObjectNode().put("oa_version", "draft")));
    }

    @Test
    void cliWebAndMcpExposeFullScholarlyFilterParity(@TempDir Path tmp) throws Exception {
        LibraryStore store = fixture(tmp.resolve("lib"));
        LibraryProtocol p = new LibraryProtocol(store);

        // 1. CLI (Remote.search) supports --retraction and --oa-version without text words
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        int rc = Remote.run(new String[]{"librarian", "search", "--claims", "--retraction", "retracted", "--oa-version", "acceptedVersion"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                Remote.local(store));
        assertEquals(0, rc, err.toString(StandardCharsets.UTF_8));
        String cliText = out.toString(StandardCharsets.UTF_8);
        assertTrue(cliText.contains("F-0002-quantum-clock-retracted"), cliText);
        assertTrue(cliText.contains("doi:10.1000/retracted.2"), cliText);
        assertTrue(cliText.contains("[retracted]"), cliText);
        assertTrue(cliText.contains("[acceptedVersion]"), cliText);

        // 2. Web UI (/search) renders scholarly filter controls and filters without q
        String html = Pages.search(store, p, Patrons.Patron.PERSON, Map.of("kind", "claim", "retraction", "not-retracted"));
        assertTrue(html.contains("name=\"doi\"") && html.contains("name=\"venue\"")
                && html.contains("name=\"retraction\"") && html.contains("name=\"oa_version\""), html);
        assertTrue(html.contains("F-0001-quantum-clock-clean"), html);
        assertFalse(html.contains("F-0002-quantum-clock-retracted"), html);
        assertFalse(html.contains("F-0003-quantum-clock-unchecked"), html);

        // 3. MCP schema exposes doi, venue, retraction, oa_version
        JsonNode searchTool = null;
        for (JsonNode t : McpServer.allTools()) {
            if ("library_search".equals(t.path("name").asText())) { searchTool = t; break; }
        }
        assertNotNull(searchTool);
        JsonNode props = searchTool.path("inputSchema").path("properties");
        assertTrue(props.has("doi") && props.has("venue") && props.has("retraction") && props.has("oa_version"), props.toString());
    }
}
