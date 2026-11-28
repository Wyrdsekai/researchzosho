package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.mcp.McpServer;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A past report found again (2026-11-27): a list of the reports, newest first and narrowed by words, days and subject, paged to the oldest;
 * runs found again by kind and page; a search that keeps to one kind and puts the reports before the saved pages they were written from;
 * the passage inside a report that holds the words, with its section. Every way in: the protocol, the chat's tools and commands, the
 * terminal, the pages and the HTTP API. Each test goes through a way in that was there before, so on the code before it fails on what it
 * checks.
 */
class ReportsFoundAgainTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static ObjectNode args(String json) throws Exception { return (ObjectNode) M.readTree(json); }

    private static List<String> ids(JsonNode array, String field) { List<String> out = new ArrayList<>(); for (JsonNode n : array) out.add(n.path(field).asText()); return out; }

    static final String HEAT = "I-0003-heat-pumps-in-cold-climates", FERRY = "I-0002-why-the-ferry-closed", CANAL = "I-0001-how-the-erie-canal-was-built",
            BATTERY = "I-0004-home-batteries-lfp-or-nmc", GRID = "I-0005-why-the-texas-grid-failed";

    private static Finding claim(String id, String title, String subject, String body) {
        return new Finding(id, title, List.of(subject), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium,
                "model:test", "2026-10-15T15:00:00Z", "2026-10-15", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://example.org/" + id, "n/a", "a page")), List.of(), null, body + "\n");
    }

    /** A long section of words that are about something else, as a real report has: a report is long, a saved page's part is short. */
    private static String filler(String topic, int paragraphs) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < paragraphs; i++) b.append("The ").append(topic).append(" record shows ledger entries, dated letters, survey notes and committee minutes from several archives, each read in turn and compared with the others for dates, names and sums. ")
                .append("Paragraph ").append(i + 1).append(" of the background keeps to the archives and their dates.\n\n");
        return b.toString();
    }

    /**
     * Five reports on different days, two of them about heating, one kept in Japanese too; their claims; and twelve saved pages dense with
     * the words of the heating report, as the pages a run reads are.
     */
    static LibraryStore library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(claim("F-0001-cold-climate-heat-pumps-heat-at-minus-25", "Cold-climate heat pumps heat at -25 C", "energy--heat-pumps", "Cold-climate air-source heat pumps keep heating at -25 C."));
        store.write(claim("F-0002-the-ferry-engines-failed", "The ferry's engines failed", "transport--ferries", "The ferry's engines failed in March."));
        store.write(claim("F-0003-the-canal-opened-in-1825", "The canal opened in 1825", "history--canals", "The Erie Canal opened in 1825."));
        store.write(claim("F-0004-gas-wells-froze", "Gas wells froze", "energy--grids", "Gas wells froze in the February 2021 storm."));
        store.write(new Investigation(CANAL, "How was the Erie Canal built?", Finding.State.accepted, "model:test", "2026-08-03T14:00:00Z",
                List.of("F-0003-the-canal-opened-in-1825"), List.of(), "## Question\n\nHow was the Erie Canal built?\n\n## Answer\n\nThe canal was dug by hand and opened in 1825 [1].\n\n## Background\n\n" + filler("canal", 30) + "## Sources\n\n[1] https://example.org/canal\n"));
        store.write(new Investigation(FERRY, "Why did the island ferry close?", Finding.State.draft, "model:test", "2026-09-10T14:00:00Z",
                List.of("F-0002-the-ferry-engines-failed"), List.of(), "## Question\n\nWhy did the island ferry close?\n\n## Answer\n\nThe ferry closed when both engines failed and no relief vessel was free [1].\n\n## Background\n\n" + filler("ferry", 30) + "## Sources\n\n[1] https://example.org/ferry\n"));
        store.write(new Investigation(HEAT, "How well do heat pumps work in cold climates?", Finding.State.draft, "model:test", "2026-10-15T14:00:00Z",
                List.of("F-0001-cold-climate-heat-pumps-heat-at-minus-25"), List.of(), "## Question\n\nHow well do heat pumps work in cold climates?\n\n## Answer\n\n"
                + "Cold-climate air-source heat pumps keep heating down to -25 C, with a coefficient of performance near 2 at -15 C [1].\n\n## Background\n\n" + filler("heating", 40)
                + "## Running costs\n\nAgainst a gas furnace, a heat pump costs less to run where electricity costs under three times as much as gas for the same heat [2].\n\n"
                + "## Sources\n\n[1] https://example.org/ccashp\n[2] https://example.org/costs\n"));
        store.write(new Investigation(BATTERY, "Are LFP or NMC batteries better for a home?", Finding.State.draft, "model:test", "2026-11-01T14:00:00Z",
                List.of(), List.of(), "## Question\n\nAre LFP or NMC batteries better for a home?\n\n## Answer\n\nLFP cells last longer and burn less readily [1].\n\n## Background\n\n" + filler("battery", 30) + "## Sources\n\n[1] https://example.org/lfp\n"));
        store.write(new Investigation(GRID, "Why did the Texas grid fail in February 2021?", Finding.State.draft, "model:test", "2026-11-20T14:00:00Z",
                List.of("F-0004-gas-wells-froze"), List.of(), "## Question\n\nWhy did the Texas grid fail in February 2021?\n\n## Answer\n\nGas wells and pipelines froze while demand rose to a winter record [1].\n\n"
                + "## Demand\n\nElectric resistance heaters and heat pumps drew more power than any winter before.\n\n## Background\n\n" + filler("grid", 30) + "## Sources\n\n[1] https://example.org/ercot\n"));
        Fields.record(store, HEAT, "J-0003", "science", "cli-flag");
        // the Japanese the library keeps of the ferry report, as Translate keeps it
        Path tr = store.root().resolve("translations").resolve(FERRY + ".ja.json");
        Files.createDirectories(tr.getParent());
        Files.writeString(tr, "{\"subject\":\"Why did the island ferry close?\",\"lang\":\"ja\",\"day\":\"2026-09-11\",\"from\":\"x\",\"glossary\":{},\"words\":{\"Why did the island ferry close?\":\"島のフェリーはなぜ運休したのか\",\"## Answer\":\"## 回答\\n\\nフェリーは両方のエンジンが故障して運休した。\"}}", StandardCharsets.UTF_8);
        for (int i = 1; i <= 12; i++)
            RawCapture.capture(store, "https://heating.example/page-" + i, "Heat pumps in cold climates. A heat pump in a cold climate keeps heating: cold-climate heat pumps, heat pump output in the cold, heat pumps against a gas furnace. Page " + i + ".",
                    "Heat pumps in the cold " + i, "test", "");
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return store;
    }

    /** A finished run of the ledger's first layout; the ledger sorts it into its month when it is next read. */
    static void ran(LibraryStore store, String id, String kind, String ended, String result) throws Exception {
        Path dir = store.root().resolve("catalog").resolve("jobs");
        Files.createDirectories(dir);
        ObjectNode j = M.createObjectNode();
        j.put("job_id", id); j.put("kind", kind); j.put("patron", "");
        j.putObject("args").put("question", "the question of " + id);
        j.put("state", "done"); j.put("queued_at", ended.replace("T15", "T14")); j.put("started_at", ended.replace("T15", "T14")); j.put("ended_at", ended);
        j.put("result", result); j.put("restarted", 0);
        Files.writeString(dir.resolve(id + ".json"), j.toString(), StandardCharsets.UTF_8);
    }

    private static String out(Runnable r) {
        PrintStream was = System.out;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        System.setOut(new PrintStream(b, true, StandardCharsets.UTF_8));
        try { r.run(); } finally { System.setOut(was); }
        return b.toString(StandardCharsets.UTF_8);
    }

    private static String terminal(LibraryStore store, String... words) {
        String[] a = new String[words.length + 1]; a[0] = "researchzosho"; System.arraycopy(words, 0, a, 1, words.length);
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        int rc = Remote.run(a, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8), Remote.local(store));
        return rc + "\n" + o.toString(StandardCharsets.UTF_8) + e.toString(StandardCharsets.UTF_8);
    }

    // ---- the list of reports: the chat's tool, newest first, narrowed, paged to the oldest ----

    @Test
    void theChatsToolListsTheReportsNewestFirstAndPagesToTheOldest(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        Librarian lib = new Librarian(store, null, Librarian.person(), Librarian.Session.open(store));
        JsonNode first = M.readTree(lib.call("library_reports", args("{\"k\":2}")));
        assertEquals(List.of(GRID, BATTERY), ids(first.path("reports"), "id"), first.toString());
        assertEquals(5, first.path("total").asInt());
        JsonNode row = first.path("reports").get(0);
        assertEquals("Why did the Texas grid fail in February 2021?", row.path("title").asText());
        assertEquals(1, row.path("claims").asInt());
        assertTrue(row.path("draft").asBoolean());
        assertFalse(row.path("day").asText().isEmpty());
        JsonNode second = M.readTree(lib.call("library_reports", args("{\"k\":2,\"cursor\":\"" + first.path("next_cursor").asText() + "\"}")));
        assertEquals(List.of(HEAT, FERRY), ids(second.path("reports"), "id"));
        assertEquals("science", second.path("reports").get(0).path("field").asText(), "the field's mode it ran in");
        JsonNode last = M.readTree(lib.call("library_reports", args("{\"k\":2,\"cursor\":\"" + second.path("next_cursor").asText() + "\"}")));
        assertEquals(List.of(CANAL), ids(last.path("reports"), "id"), "the oldest is reachable");
        assertTrue(last.path("next_cursor").isNull());
        assertFalse(last.path("reports").get(0).path("draft").asBoolean(), "an accepted report is no draft");
        // the ferry report, kept in Japanese too, is listed once, and a Japanese word finds it through that translation
        JsonNode ja = M.readTree(lib.call("library_reports", args("{\"words\":\"フェリー\"}")));
        assertEquals(List.of(FERRY), ids(ja.path("reports"), "id"), ja.toString());
        JsonNode september = M.readTree(lib.call("library_reports", args("{\"since\":\"2026-09-01\",\"before\":\"2026-10-01\"}")));
        assertEquals(List.of(FERRY), ids(september.path("reports"), "id"));
        assertEquals("ja", september.path("reports").get(0).path("kept_in").get(0).asText(), "and says the languages it is kept in");
    }

    @Test
    void wordsKeepTheReportsThatHoldThemBestMatchFirstWithThePassageAndItsSection(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        Librarian lib = new Librarian(store, null, Librarian.person(), Librarian.Session.open(store));
        JsonNode r = M.readTree(lib.call("library_reports", args("{\"words\":\"heat pumps\"}")));
        List<String> got = ids(r.path("reports"), "id");
        assertEquals(HEAT, got.get(0), r.toString());
        assertFalse(got.contains(CANAL) || got.contains(FERRY), "the reports that do not hold the words are not listed: " + got);
        JsonNode heat = r.path("reports").get(0);
        assertTrue(heat.path("in_question").asBoolean(), "the words are in its question");
        assertTrue(heat.path("passage").asText().contains("heat pump"), heat.toString());
        assertFalse(heat.path("section").asText().equalsIgnoreCase("question"), "a passage of the answer, never the question repeated");
        if (got.contains(GRID)) assertFalse(r.path("reports").get(got.indexOf(GRID)).path("in_question").asBoolean(), "the grid report only mentions them");
        // days and subject
        assertEquals(List.of(GRID, BATTERY, HEAT), ids(M.readTree(lib.call("library_reports", args("{\"since\":\"2026-10-01\"}"))).path("reports"), "id"));
        assertEquals(List.of(CANAL), ids(M.readTree(lib.call("library_reports", args("{\"before\":\"2026-09-01\"}"))).path("reports"), "id"));
        assertEquals(List.of(HEAT), ids(M.readTree(lib.call("library_reports", args("{\"subject\":\"energy--heat-pumps\"}"))).path("reports"), "id"));
        assertTrue(lib.call("library_reports", args("{\"since\":\"last Tuesday\"}")).contains("2026-11-20"), "a day it cannot read is refused with the forms it reads");
    }

    // ---- the search: one kind, and the reports first without one ----

    @Test
    void aSearchKeepsToOneKindAndAReportHitCarriesItsPassageAndSection(@TempDir Path tmp) throws Exception {
        LibraryProtocol p = new LibraryProtocol(library(tmp));
        JsonNode reports = p.search(args("{\"query\":\"heat pump running costs gas furnace\",\"kind\":\"report\"}")).path("hits");
        assertTrue(reports.size() > 0);
        for (JsonNode h : reports) assertEquals("investigation", h.path("kind").asText(), reports.toString());
        assertEquals(HEAT, reports.get(0).path("id").asText());
        assertEquals("Running costs", reports.get(0).path("section").asText(), reports.get(0).toString());
        assertTrue(reports.get(0).path("snippet").asText().contains("gas furnace"));
        for (JsonNode h : p.search(args("{\"query\":\"heat pumps\",\"kind\":\"claim\"}")).path("hits")) assertEquals("finding", h.path("kind").asText());
        JsonNode pages = p.search(args("{\"query\":\"heat pumps\",\"kind\":\"page\"}")).path("hits");
        assertTrue(pages.size() > 0);
        for (JsonNode h : pages) assertEquals("raw", h.path("kind").asText());
        ProtocolError e = assertThrows(ProtocolError.class, () -> p.search(args("{\"query\":\"heat pumps\",\"kind\":\"videos\"}")));
        assertEquals("invalid_args", e.code);
    }

    @Test
    void aSearchWithoutAKindPutsTheReportFirstAndKeepsTheClaimsAndPages(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        // the instrument first: when a report was one long text, in one ranking of every kind the twelve short pages outranked it (the
        // reason for the grouping); by its question (0.8.5) the report about the words leads even the one ranking
        List<String> mixed = new ArrayList<>();
        for (LibrarianIndex.Hit h : new LibrarianIndex(store, Embeddings.none()).search("heat pumps cold climates", 10)) mixed.add(h.id());
        assertEquals(HEAT, mixed.get(0), "by its question the report is first in one ranking of every kind: " + mixed);
        JsonNode hits = p.search(args("{\"query\":\"heat pumps cold climates\",\"k\":10}")).path("hits");
        assertEquals(HEAT, hits.get(0).path("id").asText(), hits.toString());
        List<String> kinds = ids(hits, "kind");
        // each kind's best in turn: the report, then the claim and the page, then the next of each, so the claims and pages keep places
        assertEquals("investigation", kinds.get(0), kinds.toString());
        // the claim says "climate", not "climates": since 0.8.5 a word is matched by its stem, and the claim holds every word; it comes next
        assertEquals("finding", kinds.get(1), kinds.toString());
        assertEquals("words", hits.get(1).path("match").asText(), hits.get(1).toString());
        assertTrue(kinds.stream().filter("raw"::equals).count() >= 4, "the saved pages keep their places: " + kinds);
        // the terminal groups them under headings, the reports first; --reports keeps to them
        String grouped = terminal(store, "search", "heat", "pumps", "cold", "climates");
        assertTrue(grouped.startsWith("0\n"), grouped);
        assertTrue(grouped.indexOf("Reports:") >= 0 && grouped.indexOf("Reports:") < grouped.indexOf("Saved pages:"), grouped);
        String only = terminal(store, "search", "--reports", "heat", "pumps");
        assertTrue(only.contains("[I-0003]") && !only.contains("heating.example"), only);
    }

    // ---- inside one report ----

    @Test
    void wordsFoundInsideAReportComeAsPassagesUnderTheirSections(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode e = p.get(args("{\"id\":\"" + HEAT + "\",\"find\":\"gas furnace\"}")).path("entry");
        assertEquals(1, e.path("found").asInt(), e.toString());
        assertEquals("Running costs", e.path("passages").get(0).path("section").asText());
        assertTrue(e.path("body").asText().startsWith("## Running costs"), e.path("body").asText());
        String t = terminal(store, "get", "I-0003", "--find", "heat", "pump");
        assertTrue(t.contains("## Answer") && t.contains("## Running costs") && !t.contains("Paragraph 3 of the background"), t);
    }

    // ---- the runs: by kind, paged, the report in one step ----

    @Test
    void theRunsAreFoundByKindAndPageAndEachLeadsToItsReport(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        ran(store, "J-0001", "research", "2026-08-03T15:00:00Z", "investigation " + CANAL + " filed");
        ran(store, "J-0002", "translation", "2026-08-04T15:00:00Z", "translated");
        ran(store, "J-0003", "research", "2026-10-15T15:00:00Z", "investigation " + HEAT + " filed");
        ran(store, "J-0004", "translation", "2026-10-16T15:00:00Z", "translated");
        ran(store, "J-0005", "research", "2026-11-20T15:00:00Z", "investigation " + GRID + " filed");
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode one = p.job(args("{\"limit\":2,\"kind\":\"research\"}"));
        assertEquals(List.of("J-0005", "J-0003"), ids(one.path("finished"), "job_id"), one.toString());
        JsonNode two = p.job(args("{\"limit\":2,\"kind\":\"research\",\"cursor\":\"" + one.path("next_cursor").asText() + "\"}"));
        assertEquals(List.of("J-0001"), ids(two.path("finished"), "job_id"), "the oldest research run is reachable: " + two);
        String lines = out(() -> { try { LibrarianCli.jobs(store, new String[]{"researchzosho", "jobs", "--kind", "research", "--limit", "2"}); } catch (Exception x) { throw new IllegalStateException(x); } });
        assertTrue(lines.contains("report I-0005") && lines.contains("report I-0003") && !lines.contains("J-0004"), lines);
        assertTrue(lines.contains("researchzosho jobs --kind research --limit 2 --after J-0003"), lines);
    }

    // ---- the chat's command, the tables, the phone ----

    @Test
    void theChatHasTheReportsAsACommandAndAToolOnEveryTable(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        Librarian.Session[] current = {Librarian.Session.open(store)};
        String said = ChatCommands.reply(store, Librarian.person(), "terminal", "/reports heat pumps", false, ChatCommandsTest.terminal(store, current));
        assertTrue(said != null && said.contains(HEAT) && !said.contains(CANAL), said);
        assertTrue(ChatCommands.reply(store, Librarian.person(), "terminal", "/help", false, ChatCommandsTest.terminal(store, current)).contains("/reports"));
        String all = ChatCommands.reply(store, Librarian.person(), "terminal", "/reports", false, ChatCommandsTest.terminal(store, current));
        assertTrue(all.indexOf(GRID) < all.indexOf(CANAL), all);
        assertTrue(Librarian.allToolNames().contains("library_reports"));
        assertTrue(Librarian.tools().toString().contains("\"library_reports\""));
        assertTrue(Librarian.TOOLS.contains("library_reports"));
        assertNull(PhoneRules.refusal(store, PhoneRules.patron(new Phones.Phone("p1", "pocket", "2026-11-01", "", "", List.of(), 10)), "library_reports", args("{\"words\":\"heat\"}")), "a phone reads the reports");
        assertTrue(new Librarian(store, null, Librarian.person(), current[0]).systemPrompt().contains("library_reports"));
        // and MCP: the tool, the kind of a search, the find of a get, the kind of the runs
        String tools = McpServer.allTools().toString();
        assertTrue(tools.contains("\"library_reports\""), "MCP lists the tool");
        JsonNode search = null, get = null, job = null;
        for (JsonNode t : McpServer.allTools()) switch (t.path("name").asText()) { case "library_search" -> search = t; case "library_get" -> get = t; case "library_job" -> job = t; default -> { } }
        assertTrue(search.path("inputSchema").path("properties").has("kind"));
        assertTrue(get.path("inputSchema").path("properties").has("find"));
        assertTrue(job.path("inputSchema").path("properties").has("kind"));
        // the phone's Read tab: thirty a page with the next page's cursor, each with its claims
        for (int i = 6; i <= 36; i++) store.write(new Investigation(String.format("I-%04d-question-%d", i, i), "Question " + i, Finding.State.draft, "model:test", String.format("2026-11-21T%02d:%02d:00Z", 10 + i / 60, i % 60), List.of(), List.of(), "## Answer\n\nAnswer " + i + ".\n"));
        JsonNode reads = PhonePage.reads(store);
        assertEquals(30, reads.path("reports").size());
        assertTrue(reads.hasNonNull("next"), "the phone reaches the older reports: " + reads.path("next"));
        assertTrue(reads.path("reports").get(0).has("claims"));
    }

    // ---- the pages and the HTTP API ----

    @Test
    void thePagesAndTheHttpApi(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        ran(store, "J-0001", "research", "2026-08-03T15:00:00Z", "investigation " + CANAL + " filed");
        ran(store, "J-0002", "translation", "2026-08-04T15:00:00Z", "translated");
        ran(store, "J-0003", "a-kind-added-later", "2026-08-05T15:00:00Z", "done its way");   // a kind of run this code has never heard of
        Explain.DRIVES = () -> null;
        Patrons.setDefault(store, Patrons.Level.read);   // a program with no token reads, as on a library shared for reading
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        String base = "http://127.0.0.1:" + d.port();
        try {
            var page = PagesTest.get(c, base + "/reports?q=" + Pages.enc("heat pumps"), null);
            assertEquals(200, page.statusCode(), page.body());
            assertTrue(page.body().contains("/entry/" + HEAT) && page.body().contains("Running costs") || page.body().contains("/entry/" + HEAT) && page.body().contains("Answer"), page.body());
            assertFalse(page.body().contains("/entry/" + CANAL));
            assertTrue(PagesTest.get(c, base + "/", null).body().contains("href=\"/reports\""), "the menu has the Reports page");
            var all = PagesTest.get(c, base + "/reports", null).body();
            assertTrue(all.indexOf("/entry/" + GRID) < all.indexOf("/entry/" + CANAL), "newest first");
            var search = PagesTest.get(c, base + "/search?q=" + Pages.enc("heat pumps cold climates"), null).body();
            assertTrue(search.indexOf("/entry/" + HEAT) >= 0 && search.indexOf("/entry/" + HEAT) < search.indexOf("heating.example") , "the report before the pages on the Search page");
            assertTrue(search.contains("kind=report"), "a link to every report that matches");
            var entry = PagesTest.get(c, base + "/entry/" + HEAT + "?find=" + Pages.enc("gas furnace"), null).body();
            assertTrue(entry.contains("Running costs") && entry.contains("name=\"find\""), entry);
            var runs = PagesTest.get(c, base + "/jobs?kind=translation", null).body();
            assertTrue(runs.contains("J-0002") && !runs.contains("/jobs/J-0001\""), runs);
            assertTrue(runs.contains("<option value=\"a-kind-added-later\""), "a kind the code does not know is on the choice like any other");
            var unknown = PagesTest.get(c, base + "/jobs?kind=a-kind-added-later", null).body();
            assertTrue(unknown.contains("/jobs/J-0003") && !unknown.contains("/jobs/J-0002\""), unknown);
            var api = c.send(HttpRequest.newBuilder(URI.create(base + "/v1/reports")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, api.statusCode(), api.body());
            assertTrue(M.readTree(api.body()).path("reports").size() == 5, api.body());
            var jobs = PagesTest.get(c, base + "/v1/jobs?kind=translation", null);
            assertEquals(List.of("J-0002"), ids(M.readTree(jobs.body()).path("finished"), "job_id"), jobs.body());
        } finally { d.stop(); Explain.DRIVES = null; }
        assertTrue(LibrarianDaemon.v1Routes().contains("reports"));
    }
}
