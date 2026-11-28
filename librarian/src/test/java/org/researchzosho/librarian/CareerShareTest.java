package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.tools.ExaSearchTool;
import org.researchzosho.tools.SearchTally;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An employer found with an opening that fits the person joins the list whatever share of it the search by site or Exa has used, and a
 * full share does not end a pass that still has searches planned (0.8.5). Found by the paid measurement of 2026-11-27: Exa's share left
 * off six employers with fitting openings for one bench seeker, which came only with the second search, and ended Exa's pass before its
 * planned searches for five. The share still holds the finds without such an opening. Exa, the hiring pages and the model stand in here.
 */
class CareerShareTest {

    static final ObjectMapper M = new ObjectMapper();
    static final String RECENT = LocalDate.now().minusDays(3).toString();

    final Map<String, String> pages = new HashMap<>();
    final Map<String, AtomicInteger> asks = new ConcurrentHashMap<>();
    final Set<String> laterOnce = ConcurrentHashMap.newKeySet();
    final Map<String, String> exaAnswers = new HashMap<>();
    final List<String> exaAsked = new CopyOnWriteArrayList<>();
    HttpServer server;
    String realHome;
    final Map<String, String> savedExa = new HashMap<>();

    /** The model: the person's filter, remote work with no country named for it; nothing else asked of it here. */
    static final class StandIn implements Researcher.Drive {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String classify(ArrayNode m, int max) {
            if (!m.get(0).path("content").asText().startsWith("Turn what a person wants")) return "[]";
            return """
                    {"role_titles": ["Engineer"], "ownership_titles": [], "titles_not": ["Sales"], "areas": [], "places": ["Columbus", "Ohio", "OH"], "remote": "fine",
                     "remote_where": [], "max_people": 0, "min_people": 0, "search_titles": ["Security Engineer"], "prefer_titles": [], "prefer_places": []}""";
        }
    }

    @BeforeEach void standIns(@TempDir Path tmp) throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", QuietHome.quiet(tmp.resolve("home")).toString());
        Config.invalidate();
        SearchTally.override = tmp.resolve("tally.json");
        CareerSources.reset();
        CareerSources.POLITE_MS = 0;
        CareerSources.RAW = u -> { int n = asks.computeIfAbsent(u, k -> new AtomicInteger()).incrementAndGet(); return laterOnce.contains(u) && n == 1 ? null : pages.get(u); };   // such a board does not answer the first time it is asked
        CareerSources.RAW_PAGE = (u, h) -> null;
        CareerSources.RAW_POST = (u, j) -> null;
        CareerSources.SEARCH = q -> List.of();
        Career.DRIVE = StandIn::new;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/exa/search", x -> {
            String q = M.readTree(x.getRequestBody().readAllBytes()).path("query").asText();
            exaAsked.add(q);
            byte[] b = exaAnswers.getOrDefault(q, "{\"results\": []}").getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length); x.getResponseBody().write(b); x.close();
        });
        server.start();
        savedExa.putAll(ExaSearchTool.BASE);
        ExaSearchTool.BASE.put("search", "http://127.0.0.1:" + server.getAddress().getPort() + "/exa/search");
        Config.set(CareerFind.COMPANIES_KEY, "6");   // a list of 6: the search by site's own part 2, Exa's 1
    }

    @AfterEach void back() {
        server.stop(0);
        ExaSearchTool.BASE.putAll(savedExa);
        CareerSources.RAW = CareerSources::fetch; CareerSources.RAW_POST = CareerSources::post; CareerSources.SEARCH = CareerSources::search; CareerSources.RAW_PAGE = CareerSources::fetchPage;
        CareerSources.POLITE_MS = 1000; CareerSources.reset();
        Career.DRIVE = Explain::drive;
        SearchTally.override = null;
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static final CareerShape.Shape POSTED = new CareerShape.Shape(List.of("posted"), List.of("none"), "", "", "", "", "security engineer", "Columbus, Ohio", "", "the model", "", LocalDate.now().toString());

    /** An employer's Ashby board with one posting; {@code later}: its board does not answer the first time it is asked. */
    String board(String token, String title, String location, boolean remote, boolean later) {
        String url = "https://jobs.ashbyhq.com/" + token + "/" + String.format("%08x", Math.abs(token.hashCode())) + "-1111-4a2b-9c3d-" + String.format("%012x", Math.abs((token + title).hashCode()));
        String api = "https://api.ashbyhq.com/posting-api/job-board/" + token + "?includeCompensation=true";
        if (later) laterOnce.add(api);
        ObjectNode j = M.createObjectNode();
        j.putArray("jobs").addObject().put("title", title).put("location", location).put("isRemote", remote).put("jobUrl", url).put("descriptionPlain", "We make things.").put("publishedAt", RECENT + "T00:00:00.000+00:00");
        pages.merge(api, j.toString(), (a, b) -> {   // a second posting on the same board
            try { ObjectNode had = (ObjectNode) M.readTree(a); ((ArrayNode) had.path("jobs")).add(M.readTree(b).path("jobs").get(0)); return had.toString(); } catch (Exception e) { throw new IllegalStateException(e); }
        });
        return url;
    }

    static String hits(String... titleUrl) {
        StringBuilder b = new StringBuilder("{\"results\": [");
        for (int i = 0; i < titleUrl.length; i += 2) b.append(i == 0 ? "" : ",").append(M.createObjectNode().put("title", titleUrl[i]).put("url", titleUrl[i + 1]).put("publishedDate", RECENT + "T00:00:00.000Z"));
        return b.append("], \"costDollars\": {\"total\": 0.022}}").toString();
    }

    Career.Seeker seeker(LibraryStore store, Path tmp) throws Exception {
        Files.createDirectories(tmp);
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);   // the interview tests' seeker, an engineering lead in Chicago
        Career.setWant(store, s, "role", "decided", "Security engineer, hands-on");
        Career.setWant(store, s, "place", "decided", "Columbus, Ohio, or remote in the US");
        return s;
    }

    static List<String> names(List<ObjectNode> list, String from) { return list.stream().filter(c -> c.path("from").asText().equals(from)).map(c -> c.path("name").asText()).toList(); }

    @Test void anEmployerExaFindsWithAnOpeningThatFitsJoinsWhateverItsShareHoldsAndEverySearchPlannedIsMade(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, tmp);
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        Cut cut = CareerCut.make(store, s);
        List<String> queries = CareerFind.exaQueries(cut, List.of("Security Engineer"), 4);
        assertEquals(2, queries.size(), "one on site and one remote: " + queries);
        // the first search: a board that answers only when asked again (it fits), three postings of the title elsewhere, which fill Exa's share
        // of 3, then one that fits; the second: the first posting of an employer elsewhere, then its other one in the place; another elsewhere; a
        // posting that gives no place; a remote one abroad, for a person remote in the US; and one remote in the US
        exaAnswers.put(queries.get(0), hits(
                "Security Engineer at Juniperhowe", board("juniperhowe", "Security Engineer", "Columbus, OH", false, true),
                "Security Engineer at Quellmoor", board("quellmoor", "Security Engineer", "Berlin, Germany", false, false),
                "Security Engineer at Brindlegate", board("brindlegate", "Security Engineer", "Berlin, Germany", false, false),
                "Security Engineer at Corvenna", board("corvenna", "Security Engineer", "Berlin, Germany", false, false),
                "Security Engineer at Dunhallow", board("dunhallow", "Security Engineer", "Columbus, OH", false, false)));
        exaAnswers.put(queries.get(1), hits(
                "Security Engineer at Elmscrae", board("elmscrae", "Security Engineer", "Berlin, Germany", false, false),
                "Senior Security Engineer at Elmscrae", board("elmscrae", "Senior Security Engineer", "Columbus, OH", false, false),
                "Security Engineer at Fernwyck", board("fernwyck", "Security Engineer", "Berlin, Germany", false, false),
                "Security Engineer at Larkspurne", board("larkspurne", "Security Engineer", "", false, false),
                "Security Engineer at Mossfenn", board("mossfenn", "Security Engineer", "Remote - Germany", true, false),
                "Security Engineer at Ivorybend", board("ivorybend", "Security Engineer", "Remote - US", true, false)));
        List<ObjectNode> list = CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);

        assertEquals(queries, exaAsked, "every search planned, though the share was full after the first one's third posting");
        List<String> byExa = names(list, "exa");
        for (String fits : List.of("Juniperhowe", "Dunhallow", "Elmscrae", "Ivorybend")) assertTrue(byExa.contains(fits), fits + ": an opening that fits, past the share: " + byExa);
        assertTrue(byExa.containsAll(List.of("Quellmoor", "Brindlegate", "Corvenna")), "the share holds the finds without one: " + byExa);
        for (String not : List.of("Fernwyck", "Larkspurne", "Mossfenn")) assertFalse(byExa.contains(not), not + ": elsewhere, no place given (a near miss), or remote from another country than the person's: the share was full: " + byExa);
        assertEquals(7, byExa.size(), byExa.toString());
        assertTrue(list.stream().filter(CareerFind::lookedAt).count() > CareerFind.companiesMax(), "the list holds more than career_companies by employers with an opening that fits");
        assertTrue(Career.logTail(store, s, 100).stream().noneMatch(l -> l.startsWith("The library proposes nothing")), "and nothing without such evidence joins after them: the model's choice has no room");
    }

    @Test void anEmployerTheSearchBySiteFindsWithAnOpeningThatFitsJoinsWhateverItsShareHoldsAndTheNextSearchIsMade(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, tmp);
        Cut cut = CareerCut.make(store, s);
        List<String> asked = new CopyOnWriteArrayList<>();
        // the search by site's share is 4 of the list of 6: four postings of the title elsewhere fill it, then one that fits; the second search
        // gives one that fits, a board that answers when asked again, another posting elsewhere, and an employer's posting elsewhere before
        // its other one in the place
        List<CareerSources.Hit> first = new ArrayList<>();
        for (String t : List.of("quellmoor", "brindlegate", "corvenna", "fernwyck")) first.add(new CareerSources.Hit("Security Engineer @ " + Character.toUpperCase(t.charAt(0)) + t.substring(1), board(t, "Security Engineer", "Berlin, Germany", false, false)));
        first.add(new CareerSources.Hit("Security Engineer @ Dunhallow", board("dunhallow", "Security Engineer", "Columbus, OH", false, false)));
        List<CareerSources.Hit> second = List.of(new CareerSources.Hit("Security Engineer @ Glimmerholt", board("glimmerholt", "Security Engineer", "Columbus, OH", false, false)),
                new CareerSources.Hit("Security Engineer @ Kestrelby", board("kestrelby", "Security Engineer", "Remote - US", true, true)),
                new CareerSources.Hit("Security Engineer @ Hartsedge", board("hartsedge", "Security Engineer", "Berlin, Germany", false, false)),
                new CareerSources.Hit("Security Engineer @ Elmscrae", board("elmscrae", "Security Engineer", "Berlin, Germany", false, false)),
                new CareerSources.Hit("Senior Security Engineer @ Elmscrae", board("elmscrae", "Senior Security Engineer", "Columbus, OH", false, false)));
        CareerSources.SEARCH = q -> {   // the first search names Ashby's site, the second Workable's
            asked.add(q);
            return q.contains("site:jobs.ashbyhq.com") ? first : q.contains("site:apply.workable.com") ? second : List.of();
        };
        List<ObjectNode> list = CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);

        List<String> bySite = names(list, "search");
        assertTrue(bySite.containsAll(List.of("Dunhallow", "Glimmerholt", "Kestrelby", "Elmscrae")), "openings that fit, past the share: " + bySite);
        assertEquals(List.of("Quellmoor", "Brindlegate", "Corvenna", "Fernwyck"), bySite.stream().filter(n -> !List.of("Dunhallow", "Glimmerholt", "Kestrelby", "Elmscrae").contains(n)).toList(), "the share holds the four without one; not the fifth");
        assertTrue(asked.size() > 1, "the search goes on past a full share: " + asked);
    }

    @Test void aFindFitsWhenItsPostingAsItsBoardGivesItPassesTheFilterAndIsAmongTheOpeningsThatFit() {
        // a person who works only remotely, from Columbus, in the United States
        Cut cut = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of("Columbus", "Ohio", "OH"), "only", List.of("United States", "US"), List.of(), List.of(), 0, 0, "library", "", "",
                List.of(), 0, List.of("Security Engineer"), List.of());
        CareerSources.Discovered remote = found("quellmoor", board("quellmoor", "Security Engineer", "Remote - US", true, false));
        CareerSources.Discovered onSite = found("brindlegate", board("brindlegate", "Security Engineer", "Columbus, OH", false, false));
        CareerSources.Discovered noPlace = found("corvenna", board("corvenna", "Security Engineer", "", false, false));
        assertTrue(CareerFind.fits(cut, List.of(), remote), "remote in their country: among the openings that fit");
        assertFalse(CareerFind.fits(cut, List.of(), onSite), "in their town, but not remote: their filter leaves it out");
        assertTrue(CareerCut.judge(cut, CareerSources.foundRow(noPlace, cut.titles()), List.of(), List.of()).passes(), "a posting that gives no place passes, as a near miss");
        assertFalse(CareerFind.fits(cut, List.of(), noPlace), "and is not among the openings that fit");
    }

    @Test void whenTheEmployersNamedLeaveExaNoShareAnEmployerItFindsWithAnOpeningThatFitsStillJoins(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, tmp);
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        for (String n : List.of("Oakhallow", "Pinewhistle", "Quillstone", "Rowanmere")) CareerSearch.addCompany(store, s, n, "the person");   // 4 of the list of 6
        Cut cut = CareerCut.make(store, s);
        CareerSources.SEARCH = q -> q.contains("site:jobs.ashbyhq.com") ? List.of(new CareerSources.Hit("Security Engineer @ Quellmoor", board("quellmoor", "Security Engineer", "Berlin, Germany", false, false)),
                new CareerSources.Hit("Security Engineer @ Brindlegate", board("brindlegate", "Security Engineer", "Berlin, Germany", false, false))) : List.of();   // the search by site takes the last room
        exaAnswers.put(CareerFind.exaQueries(cut, List.of("Security Engineer"), 4).get(0), hits(
                "Security Engineer at Corvenna", board("corvenna", "Security Engineer", "Berlin, Germany", false, false),
                "Security Engineer at Dunhallow", board("dunhallow", "Security Engineer", "Columbus, OH", false, false)));
        List<ObjectNode> list = CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);
        assertEquals(List.of("Quellmoor", "Brindlegate"), names(list, "search"));
        assertEquals(List.of("Dunhallow"), names(list, "exa"), "Exa's share is none: the employer with an opening that fits, and not the one elsewhere");
    }

    static CareerSources.Discovered found(String token, String url) {
        return new CareerSources.Discovered(Character.toUpperCase(token.charAt(0)) + token.substring(1), new CareerSources.Feed("ashby", token, "found hiring"), "Security Engineer", url, "exa");
    }
}
