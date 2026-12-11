package org.researchzosho.librarian;

import org.researchzosho.files.JsonFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.tools.ExaSearchTool;
import org.researchzosho.tools.SearchTally;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The career search's pass through Exa (0.8.4): asked only with a key, only in a person's own search, as many times as the setting says and
 * the month's limit allows; sent the title and the place and nothing else of the person; only on the hiring systems of the one table and
 * for the last thirty days; and every hit through the checks any opening goes through. Exa stands in on the loopback, the hiring pages and
 * the model stand in too: no web, no model server, no key of anyone's.
 */
class CareerExaPassTest {

    static final ObjectMapper M = new ObjectMapper();
    static final String RIVER = "https://jobs.ashbyhq.com/river/c3c320bf-0313-44fa-879c-b66b0c7385d9";
    static final String RECENT = LocalDate.now().minusDays(4).toString();

    final Map<String, String> pages = new HashMap<>();
    final List<String> exaBodies = new CopyOnWriteArrayList<>();
    volatile String exaAnswer = "{\"results\": []}";
    HttpServer server;
    String realHome;
    final Map<String, String> savedExa = new HashMap<>();

    final class StandIn implements Researcher.Drive {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String prose(ArrayNode m, int max) {
            String p = m.get(0).path("content").asText();
            if (p.contains("Write a short reading of the opening")) return "Fits: the role.\nAgainst: nothing.\nUnknown: the team.";
            return CareerInterviewTest.READING;
        }
        @Override public String classify(ArrayNode m, int max) {
            if (!m.get(0).path("content").asText().startsWith("Turn what a person wants")) return "[]";
            return """
                    {"role_titles": ["Engineer", "Architect"], "ownership_titles": [], "titles_not": ["Sales"], "areas": [], "places": ["Columbus", "Ohio", "OH"], "remote": "fine",
                     "remote_where": ["US"], "max_people": 0, "min_people": 0, "search_titles": ["Security Engineer", "Security Architect", "Cloud Security Engineer"], "prefer_titles": [], "prefer_places": []}""";
        }
    }

    @BeforeEach void standIns(@TempDir Path tmp) throws Exception {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", QuietHome.quiet(tmp.resolve("home")).toString());
        Config.invalidate();
        SearchTally.override = tmp.resolve("tally.json");
        CareerSources.reset();
        CareerSources.POLITE_MS = 0;
        CareerSources.RAW = pages::get;
        CareerSources.RAW_PAGE = (url, headers) -> { String b = pages.get(url); return b == null ? null : new CareerSources.Page(url, 200, b); };   // a posting's own page, as the readers of 0.8.4 ask it
        CareerSources.RAW_POST = (u, j) -> null;
        CareerSources.SEARCH = q -> List.of();   // the search by site finds nothing here: what the list holds came by Exa
        Career.DRIVE = StandIn::new;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/exa/search", x -> {
            exaBodies.add(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            send(x, exaAnswer);
        });
        server.start();
        savedExa.putAll(ExaSearchTool.BASE);
        ExaSearchTool.BASE.put("search", "http://127.0.0.1:" + server.getAddress().getPort() + "/exa/search");
        // River's own board still lists the posting Exa found; Electrosoft's no longer does
        pages.put("https://api.ashbyhq.com/posting-api/job-board/river?includeCompensation=true", """
                {"jobs": [{"title": "Staff Security Engineer", "location": "Remote - US", "isRemote": true, "jobUrl": "%s", "descriptionPlain": "River keeps bitcoin safe.", "publishedAt": "%sT00:00:00.000+00:00"}]}"""
                .formatted(RIVER, RECENT));
        pages.put("https://boards-api.greenhouse.io/v1/boards/electrosoft/jobs?content=true", """
                {"jobs": [{"id": 1, "title": "Network Engineer", "location": {"name": "Reston, VA"}, "absolute_url": "https://job-boards.greenhouse.io/electrosoft/jobs/1", "first_published": "%sT09:00:00Z", "content": ""}]}""".formatted(RECENT));
        pages.put("https://api.ashbyhq.com/posting-api/job-board/quilter?includeCompensation=true", """
                {"jobs": [{"title": "Sales Engineer", "location": "Remote - US", "isRemote": true, "jobUrl": "https://jobs.ashbyhq.com/quilter/d56fd7c9-d5ef-4601-a983-bcccd04a11b9", "descriptionPlain": "Sell.", "publishedAt": "%sT00:00:00.000+00:00"}]}""".formatted(RECENT));
        pages.put("https://api.lever.co/v0/postings/refusedco?mode=json", """
                [{"text": "Security Engineer", "categories": {"location": "Columbus, OH"}, "hostedUrl": "https://jobs.lever.co/refusedco/5c4b3a29-aa10-4f00-8d3e-000000000009", "descriptionPlain": "Refused Co."}]""");
        exaAnswer = """
                {"results": [
                  {"title": "Staff Security Engineer at River", "url": "%s", "publishedDate": "%sT00:00:00.000Z"},
                  {"title": "Cybersecurity Engineer - Intrusion Detection at Electrosoft", "url": "https://job-boards.greenhouse.io/electrosoft/jobs/4373461009", "publishedDate": "%sT00:00:00.000Z"},
                  {"title": "Avertium", "url": "https://jobs.lever.co/avertium"},
                  {"title": "Security Architect Job In Columbus, OH", "url": "https://www.glassdoor.com/job-listing/jv?jl=1010241957263"},
                  {"title": "Sales Engineer at Quilter", "url": "https://jobs.ashbyhq.com/quilter/d56fd7c9-d5ef-4601-a983-bcccd04a11b9"},
                  {"title": "Security Engineer at Refusedco", "url": "https://jobs.lever.co/refusedco/5c4b3a29-aa10-4f00-8d3e-000000000009"}],
                 "costDollars": {"total": 0.007}}""".formatted(RIVER, RECENT, RECENT);
    }

    static void send(HttpExchange x, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(200, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    @AfterEach void back() {
        server.stop(0);
        ExaSearchTool.BASE.putAll(savedExa);
        CareerSources.RAW = CareerSources::fetch; CareerSources.RAW_POST = CareerSources::post; CareerSources.SEARCH = CareerSources::search; CareerSources.RAW_PAGE = CareerSources::fetchPage;
        CareerSources.POLITE_MS = 1000; CareerSources.reset();
        Career.DRIVE = Explain::drive;
        SourceRules.OVERRIDE = null;
        SearchTally.override = null;
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    static final CareerShape.Shape POSTED = new CareerShape.Shape(List.of("posted"), List.of("none"), "", "", "", "", "security engineer", "Columbus, Ohio", "", "the model", "", LocalDate.now().toString());

    Career.Seeker seeker(LibraryStore store, Path tmp) throws Exception {
        Files.createDirectories(tmp);
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);   // Jane Doe, an engineering lead at Globex, before that at Acme Widgets, in Chicago
        Career.setWant(store, s, "role", "decided", "Security engineer or security architect, hands-on, without a team to run");
        Career.setWant(store, s, "place", "decided", "Columbus, Ohio, or remote in the US");
        return s;
    }

    @Test void exaIsSentTheTitleAndThePlaceOnlyOnTheTablesHostsForTheLastThirtyDays(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, tmp);
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        Cut cut = CareerCut.make(store, s);
        CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);

        // a person who takes on site or remote: one search on site and one remote for each title, the place's first, four by default (0.8.5)
        assertEquals(4, exaBodies.size(), "four searches by default");
        JsonNode first = M.readTree(exaBodies.get(0));
        assertEquals("Security Engineer job posting in Columbus, Ohio", first.path("query").asText());
        assertEquals("Security Engineer job posting, fully remote, open to candidates in United States", M.readTree(exaBodies.get(1)).path("query").asText());
        assertEquals("Security Architect job posting in Columbus, Ohio", M.readTree(exaBodies.get(2)).path("query").asText());
        assertEquals("Security Architect job posting, fully remote, open to candidates in United States", M.readTree(exaBodies.get(3)).path("query").asText());
        assertEquals("auto", first.path("type").asText());
        assertEquals(25, first.path("numResults").asInt(), "25 postings a search (0.8.5): results 11 to 25 paid as well as the first ten in the trial of 2026-11-27");
        List<String> hosts = new ArrayList<>();
        for (JsonNode h : first.path("includeDomains")) hosts.add(h.asText());
        assertEquals(CareerSources.siteHosts(), hosts, "the hosts of the one table the search by site reads");
        assertEquals(LocalDate.now().minusDays(30) + "T00:00:00.000Z", first.path("startPublishedDate").asText());
        Set<String> fields = new TreeSet<>();
        for (Iterator<String> it = first.fieldNames(); it.hasNext(); ) fields.add(it.next());
        assertEquals(Set.of("query", "type", "numResults", "includeDomains", "startPublishedDate", "moderation"), fields, "no passages, no fresh fetch, no place hint: " + first);
        for (String b : exaBodies)
            for (String personal : List.of("Jane", "Doe", "Globex", "Acme Widgets", "State University", "Chicago", "Java", "hands-on", "team to run", "Engineering lead"))
                assertFalse(b.contains(personal), "nothing of the person but the title and the place goes to Exa: " + personal + " in " + b);
        assertEquals(List.of("Security Engineer job posting in Columbus, Ohio", "Security Engineer job posting, fully remote, open to candidates in United States", "Security Architect job posting in Columbus, Ohio"),
                CareerFind.exaQueries(new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of("Columbus", "Ohio"), "fine", List.of("US"), List.of(), List.of(), 0, 0, "library", "", ""),
                        List.of("Security Engineer", "Security Architect", "Cloud Security Engineer"), 3), "career_exa 3: the first title's two, then the second title on site");
        assertEquals(List.of("Payroll Clerk job posting, fully remote, open to candidates in United Kingdom"),
                CareerFind.exaQueries(new Cut(List.of("Clerk"), List.of(), List.of(), List.of(), List.of(), "fine", List.of("UK", "GB"), List.of(), List.of(), 0, 0, "library", "", ""), List.of("Payroll Clerk"), 4),
                "no place decided: the remote search alone, the country named from its code");
        assertEquals(List.of("Payroll Clerk job posting, fully remote, open to candidates in United Kingdom"),
                CareerFind.exaQueries(new Cut(List.of("Clerk"), List.of(), List.of(), List.of(), List.of("United Kingdom", "UK"), "only", List.of("United Kingdom", "UK", "GB"), List.of(), List.of(), 0, 0, "library", "", ""), List.of("Payroll Clerk"), 3));
        assertEquals(List.of("Embedded Firmware Engineer job posting in Valencia"),
                CareerFind.exaQueries(new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of("Valencia"), "no", List.of(), List.of(), List.of(), 0, 0, "library", "", ""), List.of("Embedded Firmware Engineer"), 3));
    }

    @Test void everyExaHitGoesThroughTheChecksAnyOpeningGoesThrough(@TempDir Path tmp) throws Exception {
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        LibraryStore control = new LibraryStore(tmp.resolve("control")); control.init();
        SourceRules.OVERRIDE = control;
        Career.Seeker c0 = seeker(control, tmp.resolve("c"));
        List<String> unrefused = CareerFind.companyList(control, c0, CareerCut.make(control, c0), POSTED, x -> { }, () -> false, null, true).stream()
                .filter(c -> c.path("from").asText().equals("exa")).map(c -> c.path("name").asText()).toList();
        assertEquals(List.of("River", "Refusedco"), unrefused, "the control: both postings their boards still list, whose titles pass the cut");

        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        SourceRules.OVERRIDE = store;
        SourceRules.set(store, "refuse", "jobs.lever.co", "a site the person refused");
        Career.Seeker s = seeker(store, tmp.resolve("s"));
        Cut cut = CareerCut.make(store, s);
        List<ObjectNode> list = CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);
        List<String> byExa = list.stream().filter(c -> c.path("from").asText().equals("exa")).map(c -> c.path("name").asText()).toList();
        assertEquals(List.of("River"), byExa, "the posting its board still lists; not the one Electrosoft's board no longer lists, not a board's front page, not a job board's page, not a title the cut leaves out, not a refused site's");
        ObjectNode river = list.stream().filter(c -> c.path("name").asText().equals("River")).findFirst().orElseThrow();
        assertEquals("It is hiring for Staff Security Engineer, found by a search by meaning through Exa.", river.path("why").asText(), "Exa's \"at River\" is not part of the title");
        assertEquals("ashby", river.path("feed").path("kind").asText());
        assertTrue(river.path("feed").path("how").asText().startsWith("found hiring: a search by meaning through Exa of Ashby's job pages gave Staff Security Engineer"), river.path("feed").path("how").asText());
        assertTrue(Career.logTail(store, s, 100).stream().anyMatch(l -> l.contains("Exa was asked 4 times for postings on the hiring systems the library reads, published in the last 30 days, and gave 1 employer more, each with a posting of a title you want that its own board still lists; whether their openings are in your place is judged when they are read with the rest.")), String.join("\n", Career.logTail(store, s, 100)));
    }

    @Test void theSystemsReadSince084AreReachedByExaAndCheckedOnTheirOwnBoards() throws Exception {
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        pages.put("https://statsperform.teamtailor.com/jobs.rss", CareerSourcesTest.recorded("teamtailor-jobs.rss"));
        exaAnswer = """
                {"results": [
                  {"title": "Payroll Administrator at Stats Perform", "url": "https://statsperform.teamtailor.com/jobs/8621163-payroll-administrator", "publishedDate": "%sT00:00:00.000Z"},
                  {"title": "Payroll Clerk at Stats Perform", "url": "https://statsperform.teamtailor.com/jobs/8000001-payroll-clerk", "publishedDate": "%sT00:00:00.000Z"}],
                 "costDollars": {"total": 0.007}}""".formatted(RECENT, RECENT);
        CareerSources.ByMeaning bm = CareerSources.byMeaning(List.of("Payroll Clerk job posting, fully remote, open to candidates in UK"), 10, t -> true, d -> CareerSources.stillListed(d, List.of()));
        assertEquals(1, bm.searches());
        assertEquals(List.of("Stats Perform"), bm.found().stream().map(CareerSources.Discovered::company).toList(), "the posting its feed still lists; not the one it no longer does");
        assertEquals("teamtailor:statsperform", bm.found().get(0).feed().label());
        assertEquals("Payroll Administrator", bm.found().get(0).posting(), "Exa's \"at Stats Perform\" is not part of the title");
        assertEquals("exa", bm.found().get(0).way());
        assertTrue(exaBodies.get(0).contains("\"*.teamtailor.com\"") && exaBodies.get(0).contains("\"*.bamboohr.com\""), "every row of the table, a \"*.\" host as Exa takes it: " + exaBodies.get(0));
    }

    @Test void aCompanyWhosePostingExaGaveFirstIsGoneIsKeptByTheNextOfItsPostings() throws Exception {
        // Exa gave two postings of one employer and its board no longer listed the first: the second was passed over as a company found already
        // (2026-11-27, in the recorded answers: Expedia's two, Bayada's three, Allina's three)
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        pages.put("https://statsperform.teamtailor.com/jobs.rss", CareerSourcesTest.recorded("teamtailor-jobs.rss"));
        exaAnswer = """
                {"results": [
                  {"title": "Payroll Clerk at Stats Perform", "url": "https://statsperform.teamtailor.com/jobs/8000001-payroll-clerk", "publishedDate": "%sT00:00:00.000Z"},
                  {"title": "Payroll Administrator at Stats Perform", "url": "https://statsperform.teamtailor.com/jobs/8621163-payroll-administrator", "publishedDate": "%sT00:00:00.000Z"}],
                 "costDollars": {"total": 0.007}}""".formatted(RECENT, RECENT);
        CareerSources.ByMeaning bm = CareerSources.byMeaning(List.of("Payroll Clerk job posting, fully remote, open to candidates in UK"), 10, t -> true, d -> CareerSources.stillListed(d, List.of()));
        assertEquals(List.of("Stats Perform"), bm.found().stream().map(CareerSources.Discovered::company).toList());
        assertEquals("Payroll Administrator", bm.found().get(0).posting(), "the posting its board still lists");
    }

    @Test void aPostingTheSearchBySiteFoundGoneIsNotCheckedAgainWhenExaGivesItInTheSameSearch() throws Exception {
        // an address given again, by another search of the same pass or by Exa after the search by site, was checked again once an
        // employer's later postings were checked in turn (2026-11-27): a search checks a posting once
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        pages.put("https://statsperform.teamtailor.com/jobs.rss", CareerSourcesTest.recorded("teamtailor-jobs.rss"));
        String gone = "https://statsperform.teamtailor.com/jobs/8000001-payroll-clerk";
        CareerSources.SEARCH = q -> List.of(new CareerSources.Hit("Payroll Clerk - Stats Perform", gone));   // each of the three searches by site gives it
        exaAnswer = """
                {"results": [{"title": "Payroll Clerk at Stats Perform", "url": "%s", "publishedDate": "%sT00:00:00.000Z"}], "costDollars": {"total": 0.007}}""".formatted(gone, RECENT);
        List<String> checked = new CopyOnWriteArrayList<>();
        Predicate<CareerSources.Discovered> live = d -> { checked.add(d.url()); return CareerSources.stillListed(d, List.of()); };
        CareerSources.ByMeaning bm = CareerSources.wanting(new CareerSources.Wanted(t -> true, p -> true, 60), () -> {
            CareerSources.discover(List.of("\"Payroll\""), List.of(), 5, t -> true, live);
            return CareerSources.byMeaning(List.of("Payroll Clerk job posting, fully remote, open to candidates in UK"), 10, t -> true, live);
        });
        assertEquals(1, bm.searches());
        assertTrue(bm.found().isEmpty());
        assertEquals(List.of(gone), checked, "one check for the one address, in the whole search");
    }

    @Test void exasRemoteSearchNamesTheCountryRemoteMustBeBasedInNeverTheTown() {
        // seeker 04 of the trial of 2026-11-27, fully remote from Toronto: the cut's remote places began with the town, and Exa was asked for
        // "Backend Software Engineer job posting, fully remote, open to candidates in Toronto"; the country, by the search by site's own rule
        Cut toronto = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of("Toronto", "Ontario", "ON", "Canada"), "only", List.of("Toronto", "Ontario", "Canada", "CA", "CAN"),
                List.of(), List.of(), 0, 0, "library", "", "");
        assertEquals(List.of("Backend Software Engineer job posting, fully remote, open to candidates in Canada"), CareerFind.exaQueries(toronto, List.of("Backend Software Engineer"), 4));
        assertEquals(List.of("Canada", "Remote"), CareerFind.searchPlaces(toronto), "the search by site names the same country");
        Cut perth = new Cut(List.of("Designer"), List.of(), List.of(), List.of(), List.of("Perth", "Australia"), "fine", List.of("Perth", "Australia", "AU"), List.of(), List.of(), 0, 0, "library", "", "");
        assertEquals(List.of("Graphic Designer job posting in Perth, Australia", "Graphic Designer job posting, fully remote, open to candidates in Australia"),
                CareerFind.exaQueries(perth, List.of("Graphic Designer"), 4), "on site or remote: the remote half names the country too");
        Cut codes = new Cut(List.of("Scientist"), List.of(), List.of(), List.of(), List.of(), "only", List.of("US", "USA"), List.of(), List.of(), 0, 0, "library", "", "");
        assertEquals(List.of("United States", "Remote"), CareerFind.searchPlaces(codes), "remote places given only as codes: the country they stand for");
        assertEquals(List.of("Data Scientist job posting, fully remote, open to candidates in United States"), CareerFind.exaQueries(codes, List.of("Data Scientist"), 4));
        Cut region = new Cut(List.of("Scientist"), List.of(), List.of(), List.of(), List.of(), "only", List.of("California", "CA"), List.of(), List.of(), 0, 0, "library", "", "");
        assertEquals(List.of("United States", "Remote"), CareerFind.searchPlaces(region), "a code beside a state's name is the state's: California's CA is not Canada, and California is in the United States (0.8.5)");
        assertEquals(List.of("Data Scientist job posting, fully remote, open to candidates in United States"), CareerFind.exaQueries(region, List.of("Data Scientist"), 4));
    }

    @Test void anEmployerIsFoundByATitleThatIsANearMissByTheWordsOfAnOtherTitle() throws Exception {
        // "Cloud Security Engineer" has the words of the other title Cloud Engineer and is another job: a near miss on the page (0.8.5), and
        // Exa still finds its employer by it (the saved Exa trial of 2026-11-27: 34 hit titles of that shape, 25 read as fitting or near)
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        exaAnswer = """
                {"results": [
                  {"title": "Cloud Security Engineer at Northwind", "url": "https://jobs.ashbyhq.com/northwind/7d1c8f0e-1111-4a2b-9c3d-000000000001", "publishedDate": "%sT00:00:00.000Z"},
                  {"title": "Account Executive at Southwind", "url": "https://jobs.ashbyhq.com/southwind/7d1c8f0e-1111-4a2b-9c3d-000000000002", "publishedDate": "%sT00:00:00.000Z"}],
                 "costDollars": {"total": 0.007}}""".formatted(RECENT, RECENT);
        Cut sre = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of(), 0, 0, "library", "", "",
                List.of(), 0, List.of("Site Reliability Engineer"), List.of("Cloud Engineer"));
        CareerSources.ByMeaning bm = CareerSources.byMeaning(List.of("Site Reliability Engineer job posting in Columbus, Ohio"), 10, CareerFind.titleOk(sre, List.of()), d -> true);
        assertEquals(List.of("Cloud Security Engineer"), bm.found().stream().map(CareerSources.Discovered::posting).toList(), "found by it; not by a title of none of the work");
    }

    @Test void aSearchOf25PostingsCostsWhatExaSaysElseItsPriceWithTheResultsPastTen() throws Exception {
        // Exa's answer says what a search cost (costDollars); when it does not, the price as read on 2026-11-27: $0.007 for up to ten
        // results and $0.001 for each past ten, so a career search's search of 25 is $0.022, never the $0.007 of a search of ten
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        exaAnswer = "{\"results\": []}";
        CareerSources.byMeaning(List.of("Payroll Clerk job posting, fully remote, open to candidates in UK"), 10, t -> true, d -> true);
        assertEquals(0.022, ExaSearchTool.lastCost, 1e-9);
        exaAnswer = "{\"results\": [], \"costDollars\": {\"total\": 0.023}}";
        CareerSources.byMeaning(List.of("Payroll Clerk job posting, fully remote, open to candidates in UK"), 10, t -> true, d -> true);
        assertEquals(0.023, ExaSearchTool.lastCost, 1e-9, "Exa's own figure when it gives one");
    }

    @Test void exaKeepsToItsSettingAndTheMonthsLimitAndIsOffWithoutAKeyAtZeroAndAtNight(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, tmp);
        Cut cut = CareerCut.make(store, s);
        CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);
        assertEquals(0, exaBodies.size(), "no key, no call");
        assertTrue(Career.logTail(store, s, 100).stream().anyMatch(l -> l.endsWith("Exa, the search by meaning, was not asked: no Exa key is set (exa_key).")), "and the log says why");

        Config.set(ExaSearchTool.KEY, "exa-test-key");
        Config.set(CareerFind.EXA_KEY, "0");
        CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);
        assertEquals(0, exaBodies.size(), "career_exa 0 turns it off");
        assertTrue(Career.logTail(store, s, 100).stream().anyMatch(l -> l.endsWith("Exa, the search by meaning, was not asked: career_exa is 0.")));

        Config.set(CareerFind.EXA_KEY, "2");
        CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, false);
        assertEquals(0, exaBodies.size(), "the nightly watch's list makes no search through Exa");
        CareerFind.companyList(store, s, cut, POSTED, x -> { }, () -> false, null, true);
        assertEquals(2, exaBodies.size(), "as many as the setting says, though three titles are searched by site");

        Config.set(ExaSearchTool.LIMIT, "3");   // two used this month: one is left
        CareerFind.SAID.remove();
        CareerFind.companyList(store, s, CareerCut.kept(store, s), POSTED, x -> { }, () -> false, null, true);
        assertTrue(CareerFind.SAID.get().stream().anyMatch(l -> l.startsWith("This month's 3 searches through Exa are used")), "the summary says Exa's limit, as it says Brave's: " + CareerFind.SAID.get());
        CareerFind.SAID.remove();
        assertEquals(3, exaBodies.size(), "the month's limit stops the second");
        assertTrue(Career.logTail(store, s, 100).stream().anyMatch(l -> l.contains("Exa was asked 1 time") && l.contains("This month's 3 searches through Exa are used")), String.join("\n", Career.logTail(store, s, 100)));
        assertEquals(0.021, SearchTally.dollarsThisMonth(ExaSearchTool.TALLY), 1e-9, "each counted with its dollars as every Exa search is");
    }

    @Test void theSummaryTheRecordAndThePageSayHowManyOpeningsCameByEachWay(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, tmp);
        Config.set(ExaSearchTool.KEY, "exa-test-key");
        Config.set(CareerCompany.CARDS_KEY, "0");
        String summary = CareerFind.run(store, s, x -> { }, () -> false);
        assertTrue(summary.contains("2 of them are at employers found by Exa's search by meaning, in this search or an earlier one."), summary);
        Path runs = CareerFind.dir(store, s).resolve("runs");
        JsonNode run;
        try (var files = Files.list(runs)) { run = JsonFiles.read(M, files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow()); }
        assertEquals(0, run.path("ways").path("search").asInt());
        assertEquals(2, run.path("ways").path("exa").asInt());
        assertTrue(CareerPage.body(store, s, true).contains("<span class=\"k\">(2 by Exa)</span>"), "the searches table says it");
        String stem;
        try (var files = Files.list(runs)) { stem = files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow().getFileName().toString().replaceFirst("\\.json$", ""); }
        assertTrue(CareerOpeningsPage.body(store, s, true, stem).contains("what counted as a fit then (2 at employers found by Exa's search by meaning)"), "and so does the search's own page");
    }
}
