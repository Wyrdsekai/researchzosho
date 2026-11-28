package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A report holds a search's words when it holds every one of them (2026-11-27): on a library of 271 reports, `reports telegraph cable`
 * listed first a report on a USB-C hub (it holds "cable"), and `search transatlantic cable` put five such reports and five claims above
 * the saved page that is the subject. Here: a subject with pages and no report, reports that hold one word of two, a report whose
 * question holds both, a name that happens to be the word, and a word too common to be needed.
 */
class ReportsHoldTheWordsTest {

    private static final ObjectMapper M = new ObjectMapper();

    static final String HUB = "I-0001-which-usb-c-hub-to-buy", CLUB = "I-0002-who-chairs-the-cycling-club", SHIPS = "I-0003-how-is-a-broken-telegraph-cable-mended";

    private static ObjectNode args(String json) throws Exception { return (ObjectNode) M.readTree(json); }

    private static List<String> ids(JsonNode array) { List<String> out = new ArrayList<>(); for (JsonNode n : array) out.add(n.path("id").asText()); return out; }

    static LibraryStore library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(new Investigation(HUB, "Which USB-C hub to buy?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Answer\n\nA hub with power pass-through; check the cable, since a short cable carries the full current and a long cable may not. Every cable is rated.\n"));
        store.write(new Investigation(CLUB, "Who chairs the cycling club?", Finding.State.draft, "model:test", "2026-11-02T10:00:00Z", List.of(), List.of(),
                "## Answer\n\nChairman: Jim Cable, since 2019. The club rides on Sundays.\n"));
        store.write(new Investigation(SHIPS, "How is a broken telegraph cable mended at sea?", Finding.State.draft, "model:test", "2026-11-03T10:00:00Z", List.of(), List.of(),
                "## Answer\n\nA cable ship grapples the broken telegraph cable from the sea floor, splices it on deck and lays it again.\n"));
        for (int i = 1; i <= 5; i++)
            RawCapture.capture(store, "https://en.wikipedia.org/wiki/Transatlantic_telegraph_cable_" + i, "The transatlantic telegraph cable of 1858 joined Ireland and Newfoundland. "
                    + "The transatlantic cable failed after three weeks; a lasting transatlantic cable was laid in 1866. Also, page " + i + ".", "Transatlantic telegraph cable - Wikipedia " + i, "test", "");
        for (int i = 1; i <= 4; i++)
            RawCapture.capture(store, "https://example.org/other-" + i, "Also a page about rivers and also about bridges, number " + i + ".", "Rivers and bridges " + i, "test", "");
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return store;
    }

    @Test
    void theListHoldsTheReportsThatHoldEveryWordAndTheOthersApart(@TempDir Path tmp) throws Exception {
        LibraryProtocol p = new LibraryProtocol(library(tmp));
        JsonNode r = p.reports(args("{\"words\":\"telegraph cable\"}"));
        assertEquals(List.of(SHIPS), ids(r.path("reports")), r.toString());
        assertEquals(1, r.path("total").asInt(), "the count counts the reports that hold every word");
        assertTrue(ids(r.path("partly")).containsAll(List.of(HUB, CLUB)), "the ones that hold one of the words, apart: " + r.path("partly"));
        // no report holds both: none is listed as holding them
        JsonNode none = p.reports(args("{\"words\":\"transatlantic cable\"}"));
        assertEquals(0, none.path("total").asInt(), none.toString());
        assertEquals(0, none.path("reports").size());
        // in a library this small every word is needed: "also" is in 9 of its 21 documents, but so is "telegraph" in 11
        assertEquals(List.of(), ids(p.reports(args("{\"words\":\"telegraph cable also\"}")).path("reports")));
        // one word: the report whose question holds it first, then the one about cables, the name that is the word last
        assertEquals(List.of(SHIPS, HUB, CLUB), ids(p.reports(args("{\"words\":\"cable\"}")).path("reports")));
    }

    @Test
    void inALargeLibraryAWordInMoreThanAQuarterOfTheDocumentsIsNotNeeded(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        int was = LibrarianIndex.COMMON_FROM;
        try {
            LibrarianIndex.COMMON_FROM = 10;   // the fixture's 21 documents taken as a large library: "also" (9 of 21) is then common, "telegraph" and "cable" too
            assertEquals(List.of(SHIPS), ids(new LibraryProtocol(store).reports(args("{\"words\":\"broken telegraph cable also\"}")).path("reports")),
                    "every word that is not common: \"broken\" (1 of 21)");
        } finally { LibrarianIndex.COMMON_FROM = was; }
    }

    @Test
    void aProgramsSearchWithoutAKindLosesNothingAndPutsAMatchFirst(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        store.write(new Finding("F-0001-the-1866-transatlantic-cable-lasted", "The 1866 transatlantic cable lasted", List.of("history--telegraphy"), Finding.State.draft,
                Finding.ClaimType.extraction, Finding.Confidence.medium, "model:test", "2026-11-05T10:00:00Z", "2026-11-05", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://en.wikipedia.org/wiki/Transatlantic_telegraph_cable_1", "n/a", "a page")), List.of(), null,
                "The transatlantic cable laid in 1866 by the Great Eastern lasted.\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        LibraryProtocol p = new LibraryProtocol(store);
        // a question whose words the claim holds only in part ("who", "why" are not in it): the claim is there, marked, with the pages
        JsonNode asked = p.search(args("{\"query\":\"who laid the transatlantic cable in 1866 and why\",\"k\":20}")).path("hits");
        JsonNode claim = null;
        for (JsonNode h : asked) if ("finding".equals(h.path("kind").asText())) claim = h;
        assertNotNull(claim, "a program's search loses no claim: " + asked);
        assertEquals("partly", claim.path("match").asText());
        assertTrue(ids(asked).stream().anyMatch(id -> id.endsWith(".md")), "and the pages");
        // the words it holds every one of: it is a match and comes first, before the pages one ranking would put above it
        JsonNode held = p.search(args("{\"query\":\"transatlantic cable 1866\",\"k\":20}")).path("hits");
        assertEquals("F-0001-the-1866-transatlantic-cable-lasted", held.get(0).path("id").asText(), held.toString());
        assertEquals("words", held.get(0).path("match").asText());
        assertFalse(held.get(1).has("match") && !"partly".equals(held.get(1).path("match").asText()), "one match, then the rest: " + held);
    }

    @Test
    void aJapaneseSearchNeedsItsWordsAndNotThePairsAParticleMakes(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        store.write(new Investigation("I-0004-entry", "外国人が日本に住む場合、国民年金への加入義務はどうなっているか？", Finding.State.draft, "model:test", "2026-11-04T10:00:00Z", List.of(), List.of(),
                "## 回答\n\n日本に住所を有する20歳以上の外国人は国民年金に加入する義務がある。\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        JsonNode r = new LibraryProtocol(store).reports(args("{\"words\":\"日本の年金\"}"));
        assertEquals(List.of("I-0004-entry"), ids(r.path("reports")), "日本 and 年金 are held; 本の and の年 need not be: " + r);
    }

    @Test
    void aSearchStartsWithThePagesWhenNoReportOrClaimHoldsTheWords(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode hits = p.search(args("{\"query\":\"transatlantic cable\",\"k\":10}")).path("hits");
        assertEquals("raw", hits.get(0).path("kind").asText(), hits.toString());
        assertTrue(hits.get(0).path("title").asText().startsWith("Transatlantic telegraph cable"));
        for (JsonNode h : hits) if ("investigation".equals(h.path("kind").asText())) assertEquals("partly", h.path("match").asText(), "no report holds both words: " + hits);
        // kept to reports: the one that holds every word first, the others after, each marked
        JsonNode reports = p.search(args("{\"query\":\"telegraph cable\",\"kind\":\"report\"}")).path("hits");
        assertEquals(SHIPS, reports.get(0).path("id").asText());
        assertEquals("words", reports.get(0).path("match").asText());
        for (int i = 1; i < reports.size(); i++) assertEquals("partly", reports.get(i).path("match").asText(), reports.toString());
        // the terminal: no "Reports:" heading of reports that do not hold the words, and the list says what it holds
        String grouped = terminal(store, "search", "transatlantic", "cable");
        assertFalse(grouped.contains("Reports:"), grouped);
        assertTrue(grouped.indexOf("Saved pages:") >= 0 && grouped.indexOf("Saved pages:") < 80, grouped);
        String kept = terminal(store, "search", "--reports", "transatlantic", "cable");
        assertTrue(kept.contains("No report holds every one of these words. These hold only some of them:"), kept);
        String list = terminal(store, "reports", "telegraph", "cable");
        assertTrue(list.contains("1 report is about \"telegraph cable\"") && list.contains("2 reports hold only some of these words"), list);
        assertTrue(list.indexOf("I-0001") > list.indexOf("only some"), "the hub report comes after the line: " + list);
    }

    private static String terminal(LibraryStore store, String... words) {
        String[] a = new String[words.length + 1]; a[0] = "researchzosho"; System.arraycopy(words, 0, a, 1, words.length);
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        Remote.run(a, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8), Remote.local(store));
        return o.toString(StandardCharsets.UTF_8) + e.toString(StandardCharsets.UTF_8);
    }
}
