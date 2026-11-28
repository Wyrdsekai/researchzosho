package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.librarian.CareerSources.Discovered;
import org.researchzosho.librarian.CareerSources.Hit;
import org.researchzosho.tools.WebSearchTool;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The search of the hiring sites on whichever engine answers (0.8.5): a free engine's answer that holds no page of the sites a search
 * names is asked again in a simpler form, of the free engine only; a paid answer is never asked again; the search stops when the free
 * engine leaves the sites in every form; a posting found without the place words is judged by its board's place; a paid page that one
 * system filled gives the others the slots the titles leave; the summary, the run's record and the page say when the free engine did
 * not keep to the sites; a remote-only person's search names remote and their country, never their town. Stand-in engines and pages: no web, no model server.
 */
class CareerBySiteTest {

    final Map<String, String> pages = new HashMap<>();
    final List<String> asked = new CopyOnWriteArrayList<>();
    final List<Boolean> freeOnly = new CopyOnWriteArrayList<>();
    volatile String cutAnswer = "";

    static final String GROUP1 = "(site:jobs.ashbyhq.com OR site:greenhouse.io OR site:jobs.lever.co)";
    static final String GROUP2 = "(site:apply.workable.com OR site:myworkdayjobs.com OR site:recruitee.com)";
    static final String GROUP3 = "(site:jobs.personio.de OR site:jobs.personio.com OR site:jobs.smartrecruiters.com)";
    static final String PLACES = " (\"Columbus\" OR \"Ohio\" OR \"Remote\")";
    static final String GEARBOX = "https://jobs.lever.co/gearbox/5c4b3a29-aa10-4f00-8d3e-000000000003", FARAWAY = "https://jobs.lever.co/faraway/5c4b3a29-aa10-4f00-8d3e-000000000004";

    /** What a free engine answered on 2026-11-27 when it left the sites: the same help pages for every search. */
    static List<Hit> offTheSites() { return List.of(new Hit("Go to the Security & Compliance Center", "https://support.office.example/article/1"), new Hit("Security systems", "https://www.security-systems.example/")); }

    /** The engine: an answer for each query, and the engine that gave it, as the web search names it. */
    void engine(String name, Function<String, List<Hit>> answer) {
        CareerSources.SEARCH = q -> { asked.add(q); freeOnly.add(CareerSources.FREE_ONLY.get()); CareerSources.LAST_ENGINE.set(name); return answer.apply(q); };
    }

    @BeforeEach void standIns() {
        CareerSources.reset();
        CareerSources.POLITE_MS = 0;
        CareerSources.SEARCH_GAP_MS = 0;
        CareerSources.RAW = pages::get;
        CareerSources.RAW_PAGE = (url, headers) -> { String b = pages.get(url); return b == null ? null : new CareerSources.Page(url, 200, b); };
        CareerSources.RAW_POST = (u, j) -> null;
        Career.DRIVE = StandIn::new;
        long day = LocalDate.now().minusDays(3).toEpochDay() * 86_400_000L;
        pages.put("https://api.lever.co/v0/postings/gearbox?mode=json", """
                [{"text": "Security Engineer", "categories": {"location": "Columbus, OH"}, "createdAt": %d, "hostedUrl": "%s", "descriptionPlain": "Gearbox builds gearboxes."}]""".formatted(day, GEARBOX));
        pages.put("https://api.lever.co/v0/postings/faraway?mode=json", """
                [{"text": "Security Engineer", "categories": {"location": "Berlin, Germany"}, "createdAt": %d, "hostedUrl": "%s", "descriptionPlain": "Faraway builds far away."}]""".formatted(day, FARAWAY));
    }

    @AfterEach void back() {
        CareerSources.RAW = CareerSources::fetch; CareerSources.RAW_POST = CareerSources::post; CareerSources.SEARCH = CareerSources::search; CareerSources.RAW_PAGE = CareerSources::fetchPage;
        CareerSources.POLITE_MS = 1000; CareerSources.SEARCH_GAP_MS = 3000; CareerSources.reset(); CareerSources.PAID_SET = WebSearchTool::paidSet;
        Career.DRIVE = Explain::drive;
        CareerFind.SAID.remove(); CareerFind.BY_SITE.remove();
    }

    final class StandIn implements Researcher.Drive {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String prose(ArrayNode m, int max) { return CareerInterviewTest.READING; }
        @Override public String classify(ArrayNode m, int max) { return m.get(0).path("content").asText().startsWith("Turn what a person wants") ? cutAnswer : "[]"; }
    }

    static Cut cut(List<String> places, String remote, List<String> remoteWhere) {
        return new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), places, remote, remoteWhere, List.of(), List.of(), 0, 0, "library", "", "", List.of(), 0,
                List.of("Security Engineer"), List.of());
    }

    static Predicate<Discovered> inPlaceBy(Cut c) {
        return d -> { CareerSources.Opening o = CareerSources.foundRow(d, c.titles()); return o == null || CareerCut.judge(c, o, List.of(), List.of()).passes(); };
    }

    @Test void aFreeAnswerOffTheSitesIsAskedAgainInSimplerFormsOfTheFreeEngineOnlyAndTheNextSearchStartsWhereItKept() {
        // Yahoo through SearXNG on 2026-11-27: off the sites for the place group and for the group; Naver kept to one site at a time
        engine("SearXNG", q -> q.endsWith(" site:jobs.lever.co") ? List.of(new Hit("Gearbox - Security Engineer", GEARBOX)) : offTheSites());
        int[] made = new int[5];
        List<Discovered> found = CareerSources.discover(List.of("\"Security Engineer\"", "\"Security Architect\""), List.of("Columbus", "Ohio", "Remote"), 20, t -> true, d -> true, made);
        String t = "\"Security Engineer\"";
        assertEquals(List.of(t + PLACES + " " + GROUP1, t + " " + GROUP1, t + " site:jobs.ashbyhq.com", t + " site:greenhouse.io", t + " site:jobs.lever.co",
                t + " site:apply.workable.com", t + " site:myworkdayjobs.com", t + " site:recruitee.com",
                t + " site:jobs.personio.de", t + " site:jobs.personio.com", t + " site:jobs.smartrecruiters.com"), asked,
                "the fullest form first, then simpler ones; the next group starts at the form that kept to its site; after two groups in a row that no form kept to, the search stops");
        assertEquals(false, freeOnly.get(0), "the first form of a search may go to a paid place");
        assertTrue(freeOnly.subList(1, freeOnly.size()).stream().allMatch(x -> x), "every simpler form goes to the free engine only: " + freeOnly);
        assertEquals(List.of("Gearbox"), found.stream().map(Discovered::company).toList());
        assertFalse(found.get(0).feed().how().contains(" in Columbus"), "found by a form without the place words: the way it was found does not say the place: " + found.get(0).feed().how());
        assertArrayEquals(new int[]{11, 0, 1, 10, 11}, made, "searches, unanswered, answers with a page of a site named, asked again, answered by the free engine");
    }

    @Test void theSearchStopsWhenTheFreeEngineLeavesTheSitesInEveryFormTwiceInARowAndSaysSo(@TempDir Path tmp) throws Exception {
        engine("SearXNG", q -> offTheSites());
        int[] made = new int[5];
        assertEquals(List.of(), CareerSources.discover(List.of("\"Security Engineer\"", "\"Security Architect\""), List.of("Columbus", "Ohio", "Remote"), 20, t -> true, d -> true, made));
        assertEquals(10, asked.size(), "two groups, five forms each, then no more: " + asked);
        assertEquals(0, made[2], "no answer held a page of the hiring sites");

        // the career search says what happened, in its summary, its run's record and the page
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        cutAnswer = """
                {"role_titles": ["Engineer"], "places": ["Columbus", "Ohio"], "remote": "fine", "remote_where": ["US"], "search_titles": ["Security Engineer"]}""";
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.setWant(store, s, "role", "decided", "Security engineer");
        Career.setWant(store, s, "place", "decided", "Columbus, Ohio, or remote in the US");
        Cut c = CareerCut.make(store, s);
        CareerShape.Shape posted = new CareerShape.Shape(List.of("posted"), List.of("none"), "", "", "", "", "security engineer", "Columbus, Ohio", "", "the model", "", LocalDate.now().toString());
        CareerFind.SAID.remove();
        CareerFind.companyList(store, s, c, posted, x -> { }, () -> false, null, false);
        assertEquals(List.of(CareerFind.LEFT_SITES), CareerFind.SAID.get(), "not \"gave no employer\": the free engine did not keep to the sites");
        assertTrue(CareerFind.LEFT_SITES.contains("serper_key") && CareerFind.LEFT_SITES.contains("brave_key") && CareerFind.LEFT_SITES.contains("were still read"), CareerFind.LEFT_SITES);
        assertEquals("left", CareerFind.BY_SITE.get().path("state").asText(), CareerFind.BY_SITE.get().toString());
        JsonNode run = new ObjectMapper().createObjectNode().set("by_site", CareerFind.BY_SITE.get());
        assertTrue(CareerPage.ways(run).contains("the free search engine did not keep to the hiring sites"), CareerPage.ways(run));
        assertTrue(Career.logTail(store, s, 100).stream().anyMatch(l -> l.contains("asked again in a simpler form") && l.contains("no answer held a page of a hiring site it named")), String.join("\n", Career.logTail(store, s, 100)));

        // some searches kept to the sites and found nobody: the sentence as before, and, as the free engine did it, that it is the weak way
        engine("SearXNG", q -> q.endsWith(" site:jobs.lever.co") ? List.of(new Hit("Lever - Careers", "https://jobs.lever.co/gearbox")) : offTheSites());
        CareerFind.SAID.remove();
        CareerFind.companyList(store, s, c, posted, x -> { }, () -> false, null, false);
        assertEquals(List.of("The search of the hiring sites for the titles you want gave no employer this time.", CareerFind.FREE_WEAK), CareerFind.SAID.get());
        assertTrue(CareerFind.FREE_WEAK.contains("free search engine") && CareerFind.FREE_WEAK.contains("serper_key (Serper) or brave_key (Brave)"), CareerFind.FREE_WEAK);
        assertEquals("none", CareerFind.BY_SITE.get().path("state").asText());
        assertEquals("", CareerPage.ways(new ObjectMapper().createObjectNode().set("by_site", CareerFind.BY_SITE.get())));

        // a person who has a key, whose paid engine did not answer these searches: what happened, and no advice to set a key (0.8.5)
        CareerSources.PAID_SET = () -> true;
        engine("SearXNG", q -> offTheSites());
        CareerFind.SAID.remove();
        CareerFind.companyList(store, s, c, posted, x -> { }, () -> false, null, false);
        assertEquals(List.of(CareerFind.LEFT_SITES_KEYED), CareerFind.SAID.get());
        String keyedWays = CareerPage.ways(new ObjectMapper().createObjectNode().set("by_site", CareerFind.BY_SITE.get()));
        assertTrue(keyedWays.contains("the free search engine did not keep to the hiring sites") && !keyedWays.contains("search key"), keyedWays);
        engine("SearXNG", q -> q.endsWith(" site:jobs.lever.co") ? List.of(new Hit("Lever - Careers", "https://jobs.lever.co/gearbox")) : offTheSites());
        CareerFind.SAID.remove();
        CareerFind.companyList(store, s, c, posted, x -> { }, () -> false, null, false);
        assertEquals(List.of("The search of the hiring sites for the titles you want gave no employer this time."), CareerFind.SAID.get(), "never the weakness of the free engine with its advice to a person who has a key");
    }

    @Test void anEmptyPaidAnswerIsAnAnswerAndEverySearchAfterItMayGoToThePaidEngine() {
        // seeker 50, 2026-11-27: Serper answered its first search with nothing, the ladder went on to SearXNG, and all 19 searches after it went to SearXNG
        CareerSources.PAID_SET = () -> true;
        String t = "\"Security Engineer\"";
        CareerSources.SEARCH = q -> {   // every paid answer is "nothing", and the ladder goes on to the free engine, which leaves the sites
            asked.add(q); freeOnly.add(CareerSources.FREE_ONLY.get());
            if (!CareerSources.FREE_ONLY.get()) CareerSources.PAID_NONE.set("Serper");
            CareerSources.LAST_ENGINE.set("SearXNG"); return offTheSites();
        };
        int[] made = new int[6];
        CareerSources.discover(List.of(t, "\"Security Architect\""), List.of("Columbus", "Ohio", "Remote"), 20, x -> true, d -> true, made);
        assertTrue(asked.stream().allMatch(q -> q.contains(PLACES)), "each search its fullest form: the empty answer stood, nothing was asked again in a simpler form: " + asked);
        assertEquals(6, asked.size(), "two titles, three groups, and the search did not stop for the free engine's pages off the sites: " + asked);
        assertTrue(freeOnly.stream().noneMatch(x -> x), "every search may go to the paid engine: " + freeOnly);
        assertArrayEquals(new int[]{6, 0, 0, 0, 6, 6}, made, "searches, unanswered, with a page of a site named, asked again, answered by the free engine, answered by a paid engine with nothing");

        // the paid engine failed (an error, a refusal): the free engine goes on for that search, from the form it keeps to the sites at, and the next search asks the paid engine again
        asked.clear(); freeOnly.clear();
        CareerSources.SEARCH = q -> {
            asked.add(q); freeOnly.add(CareerSources.FREE_ONLY.get());
            boolean failed = CareerSources.FREE_ONLY.get() || !q.contains(GROUP2);
            CareerSources.LAST_ENGINE.set(failed ? "SearXNG" : "Google, through Serper");
            return failed && (q.endsWith(" site:jobs.lever.co") || q.endsWith(" site:jobs.smartrecruiters.com")) ? List.of(new Hit("Gearbox - Security Engineer", GEARBOX)) : offTheSites();
        };
        CareerSources.discover(List.of(t), List.of("Columbus", "Ohio", "Remote"), 20, x -> true, d -> true, new int[6]);
        assertEquals(List.of(t + PLACES + " " + GROUP1, t + " " + GROUP1, t + " site:jobs.ashbyhq.com", t + " site:greenhouse.io", t + " site:jobs.lever.co",
                t + PLACES + " " + GROUP2,
                t + PLACES + " " + GROUP3, t + " site:jobs.personio.de", t + " site:jobs.personio.com", t + " site:jobs.smartrecruiters.com"), asked,
                "each group's first search its fullest form; after a failure, the free engine's forms, from the one it kept to the sites at");
        assertEquals(List.of(false, true, true, true, true, false, false, true, true, true), freeOnly);

        // Serper answered with nothing and the free engine too, so the fallback answered: an answer all the same, never "not answered", and the fallback's pages are no postings
        asked.clear(); freeOnly.clear();
        CareerSources.SEARCH = q -> { asked.add(q); CareerSources.PAID_NONE.set("Serper"); CareerSources.LAST_ENGINE.set(WebSearchTool.FALLBACK_NAME); return List.of(new Hit("Gearbox - Security Engineer", GEARBOX)); };
        int[] fell = new int[6];
        assertEquals(List.of(), CareerSources.discover(List.of(t), List.of("Columbus", "Ohio", "Remote"), 20, x -> true, d -> true, fell));
        assertArrayEquals(new int[]{3, 0, 0, 0, 0, 3}, fell, "three searches, each answered by Serper with nothing");
    }

    @Test void theFreeEnginesWeaknessIsNotSaidWhenAPaidPlaceAnsweredOrAnEmployerWasFound(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        cutAnswer = """
                {"role_titles": ["Engineer"], "places": ["Columbus", "Ohio"], "remote": "fine", "remote_where": ["US"], "search_titles": ["Security Engineer"]}""";
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.setWant(store, s, "role", "decided", "Security engineer");
        Career.setWant(store, s, "place", "decided", "Columbus, Ohio, or remote in the US");
        Cut c = CareerCut.make(store, s);
        CareerShape.Shape posted = new CareerShape.Shape(List.of("posted"), List.of("none"), "", "", "", "", "security engineer", "Columbus, Ohio", "", "the model", "", LocalDate.now().toString());

        engine("Brave", q -> List.of(new Hit("Lever - Careers", "https://jobs.lever.co/gearbox")));   // a paid place kept to the sites and found nobody
        CareerFind.SAID.remove();
        CareerFind.companyList(store, s, c, posted, x -> { }, () -> false, null, false);
        assertEquals(List.of("The search of the hiring sites for the titles you want gave no employer this time."), CareerFind.SAID.get(), "a paid answer: the sentence alone");

        engine("SearXNG", q -> q.endsWith(" site:jobs.lever.co") ? List.of(new Hit("Gearbox - Security Engineer", GEARBOX)) : offTheSites());   // the free engine found an employer
        CareerFind.SAID.remove();
        CareerFind.companyList(store, s, c, posted, x -> { }, () -> false, null, false);
        assertEquals(1, CareerFind.BY_SITE.get().path("employers").asInt(), CareerFind.BY_SITE.get().toString());
        assertFalse(CareerFind.SAID.get().contains(CareerFind.FREE_WEAK), CareerFind.SAID.get().toString());
        assertFalse(CareerFind.SAID.get().contains(CareerFind.LEFT_SITES), CareerFind.SAID.get().toString());
    }

    @Test void aPaidAnswerIsNeverAskedAgainAndTheDayTheFreeEngineKeepsToThePlaceFormNothingIsAskedTwice() {
        engine("Brave", q -> offTheSites());
        int[] made = new int[5];
        CareerSources.discover(List.of("\"Security Engineer\""), List.of("Columbus", "Ohio", "Remote"), 20, t -> true, d -> true, made);
        String t = "\"Security Engineer\"";
        assertEquals(List.of(t + PLACES + " " + GROUP1, t + PLACES + " " + GROUP2, t + PLACES + " " + GROUP3), asked, "one paid search a group, whatever it answered");
        assertTrue(freeOnly.stream().noneMatch(x -> x));
        assertEquals(0, made[3]);

        asked.clear(); freeOnly.clear();
        Map<String, List<Hit>> ownSites = Map.of(   // the night before: the place group kept to the sites, each of them
                GROUP1, List.of(new Hit("Gearbox - Security Engineer", GEARBOX), new Hit("Security Engineer", "https://jobs.ashbyhq.com/acme/5c4b3a29-aa10-4f00-8d3e-000000000005"), new Hit("Security Engineer", "https://job-boards.greenhouse.io/acme/jobs/4000000001")),
                GROUP2, List.of(new Hit("Security Engineer", "https://acme.wd5.myworkdayjobs.com/en-US/Careers/job/Columbus/Security-Engineer_R001"), new Hit("Security Engineer", "https://apply.workable.com/acme/j/A1B2C3D4E5/"), new Hit("Security Engineer", "https://acme.recruitee.com/o/security-engineer")),
                GROUP3, List.of(new Hit("Security Engineer", "https://jobs.smartrecruiters.com/Acme/744000012345678"), new Hit("Security Engineer", "https://acme.jobs.personio.de/job/1000001"), new Hit("Security Engineer", "https://acme.jobs.personio.com/job/1000002")));
        engine("SearXNG", q -> q.contains(PLACES) ? ownSites.get(q.substring(q.indexOf(PLACES) + PLACES.length() + 1)) : offTheSites());
        CareerSources.discover(List.of("\"Security Engineer\""), List.of("Columbus", "Ohio", "Remote"), 20, x -> false, d -> true, made = new int[5]);
        assertEquals(List.of(t + PLACES + " " + GROUP1, t + PLACES + " " + GROUP2, t + PLACES + " " + GROUP3), asked, "the fullest form reached every system: no simpler one asked");
        assertArrayEquals(new int[]{3, 0, 3, 0, 3}, made);
    }

    @Test void theSystemsAFreeAnswerDidNotReachAreAskedInTheSimplerFormsAndNoOthers() {
        // Yahoo on 2026-11-27 answered every search for "Security Engineer" with the same seven Lever postings, whatever sites it named
        engine("SearXNG", q -> q.endsWith(" site:jobs.ashbyhq.com") ? List.of(new Hit("Security Engineer", "https://jobs.ashbyhq.com/acme/5c4b3a29-aa10-4f00-8d3e-000000000005"))
                : List.of(new Hit("Gearbox - Security Engineer", GEARBOX)));
        CareerSources.discover(List.of("\"Security Engineer\""), List.of(), 20, x -> false, d -> true, new int[5]);
        String t = "\"Security Engineer\"";
        assertEquals(List.of(t + " " + GROUP1, t + " site:jobs.ashbyhq.com", t + " site:greenhouse.io"), asked.subList(0, 3), "Lever was reached; Ashby and Greenhouse are asked alone: " + asked);
        assertEquals(t + " site:apply.workable.com", asked.get(3), "the next group starts at the form that reached the last of its systems");
    }

    @Test void aPostingFoundWithoutThePlaceWordsIsKeptOnlyWhenItsBoardPutsItInAPlaceTheCutLetsThrough() {
        engine("SearXNG", q -> q.endsWith(" site:jobs.lever.co") ? List.of(new Hit("Faraway - Security Engineer", FARAWAY), new Hit("Gearbox - Security Engineer", GEARBOX)) : offTheSites());
        Cut c = cut(List.of("Columbus", "Ohio"), "fine", List.of("US"));
        List<Discovered> found = CareerSources.discover(List.of("\"Security Engineer\""), List.of("Columbus", "Ohio", "Remote"), 20, t -> true, d -> CareerSources.stillListed(d, c.titles()), inPlaceBy(c), new int[5]);
        assertEquals(List.of("Gearbox"), found.stream().map(Discovered::company).toList(), "Faraway's posting is in Berlin, which the cut does not let through");

        asked.clear();
        engine("SearXNG", q -> q.contains(PLACES) && q.endsWith(GROUP1) ? List.of(new Hit("Faraway - Security Engineer", FARAWAY)) : List.of());
        found = CareerSources.discover(List.of("\"Security Engineer\""), List.of("Columbus", "Ohio", "Remote"), 20, t -> true, d -> CareerSources.stillListed(d, c.titles()), inPlaceBy(c), new int[5]);
        assertEquals(List.of("Faraway"), found.stream().map(Discovered::company).toList(), "found by the form with the place words: kept as before, its openings judged when they are read");
    }

    @Test void aPaidPageOneSystemFilledGivesTheSystemsItLeftOutTheSlotsTheTitlesLeaveAndNoMore() {
        List<Hit> workday = new ArrayList<>();
        for (int i = 0; i < 10; i++) workday.add(new Hit("Security Engineer", "https://acme.wd5.myworkdayjobs.com/en-US/Careers/job/Columbus/Security-Engineer_R00" + i));
        engine("Google, through Serper", q -> q.endsWith(GROUP2) ? workday : List.of());   // Serper answers ten, whatever more is asked
        int[] made = new int[5];
        CareerSources.discover(List.of("\"Security Engineer\""), List.of("Columbus", "Ohio", "Remote"), 20, t -> false, d -> false, made);
        String t = "\"Security Engineer\"";
        assertEquals(List.of(t + PLACES + " " + GROUP1, t + PLACES + " " + GROUP2, t + PLACES + " " + GROUP3, t + PLACES + " (site:apply.workable.com OR site:recruitee.com)"), asked,
                "Workday filled the page: Workable and Recruitee searched without it, in a slot the one title left");
        assertTrue(freeOnly.stream().noneMatch(x -> x));

        asked.clear();
        CareerSources.discover(List.of("\"Security Engineer\"", "\"Security Architect\"", "\"Security Analyst\""), List.of(), 20, x -> false, d -> false, new int[5]);
        assertEquals(CareerSources.discoverQueries(), asked.size(), "three titles take every slot: no paid search beyond the nine");
        assertTrue(asked.stream().noneMatch(q -> q.endsWith("(site:apply.workable.com OR site:recruitee.com)")));
    }

    @Test void aRemoteOnlyPersonsSearchNamesRemoteAndTheirCountryAndNoTown() {
        // seeker 01 of the bench, 2026-11-27: "fully remote, working from Columbus, Ohio"; the cut the model wrote that morning named the town
        assertEquals(List.of("United States", "Remote"), CareerFind.searchPlaces(cut(List.of("Columbus", "Ohio", "OH"), "only", List.of("US", "USA", "United States"))),
                "the country a remote opening must be based in, and remote; never the town");
        assertEquals(List.of("United Kingdom", "UK", "Remote"), CareerFind.searchPlaces(cut(List.of("United Kingdom", "UK"), "only", List.of("United Kingdom", "UK", "GB", "GBR"))), "the country as the cut writes it");
        assertEquals(List.of("Australia", "AU", "Remote"), CareerFind.searchPlaces(cut(List.of("Perth", "Australia", "AU"), "only", List.of("Australia", "AU", "AUS"))));
        assertEquals(List.of("France", "Remote"), CareerFind.searchPlaces(cut(List.of("Lyon"), "only", List.of("Lyon", "France", "FR", "FRA"))), "the town the person named for remote is still a town");
        assertEquals(List.of("Remote"), CareerFind.searchPlaces(cut(List.of("Perth", "Australia"), "only", List.of())), "remote from anywhere: remote alone");
        assertEquals(List.of("Columbus", "Ohio", "Remote"), CareerFind.searchPlaces(cut(List.of("Columbus", "Ohio", "OH"), "fine", List.of("US"))), "on site or remote: the place and remote");
        assertEquals(List.of("Austin", "Texas"), CareerFind.searchPlaces(cut(List.of("Austin", "Texas", "TX"), "no", List.of())), "on site: the place alone");
        Cut guessed = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of("Columbus"), 0, 0, "library", "", "", List.of(), 0,
                List.of("Security Engineer"), List.of(), "Columbus, Ohio");
        assertEquals(List.of(), CareerFind.searchPlaces(guessed), "a guessed place names nothing");
    }

    @Test void anEmployersInternalCodeBeforeItsNameGoesAndANameThatBeginsWithDigitsStays() {
        assertEquals("First American Title Insurance Co", CareerSystems.organisation("95-2566122 First American Title Insurance Co", "firstam"));
        assertEquals("Varian Medical Systems, Inc.", CareerSystems.organisation("591x Varian Medical Systems, Inc.", "onehealthineers"));
        assertEquals("The Huntington National Bank", CareerSystems.organisation("0101 The Huntington National Bank", "huntington"));
        assertEquals("Quality Technology Services, LLC", CareerSystems.organisation("LE043 Quality Technology Services, LLC", "qtsdatacenters"));
        assertEquals("10x Genomics", CareerSystems.organisation("10x Genomics", "10xgenomics"), "the code is in its own site's name: it is the name");
        assertEquals("3M Company", CareerSystems.organisation("3M Company", "3m"));
        assertEquals("24 Hour Fitness", CareerSystems.organisation("24 Hour Fitness", "24hourfitness"));
        assertEquals("Procore Technologies, Inc.", CareerSystems.organisation("Procore Technologies, Inc.", "procore"));
    }

    @Test void aPaidAnswerKeepsWhatItFoundAsBefore() {
        // a paid answer is taken as it is: the same queries asked, the same postings kept, the place in the way it was found
        Map<String, List<Hit>> recorded = new HashMap<>();
        String t = "\"Security Engineer\"";
        recorded.put(t + PLACES + " " + GROUP1, List.of(new Hit("Gearbox - Security Engineer", GEARBOX)));
        for (String engine : List.of("Brave", "Google, through Serper")) {
            asked.clear();
            engine(engine, q -> recorded.getOrDefault(q, List.of()));
            Cut c = cut(List.of("Columbus", "Ohio"), "fine", List.of("US"));
            List<Discovered> found = CareerSources.discover(List.of(t), List.of("Columbus", "Ohio", "Remote"), 20, x -> true, d -> CareerSources.stillListed(d, c.titles()), inPlaceBy(c), new int[5]);
            assertEquals(List.of("Gearbox"), found.stream().map(Discovered::company).toList(), engine);
            assertEquals(3, asked.size(), engine);
            assertTrue(found.get(0).feed().how().contains(" in Columbus or Ohio or Remote"), found.get(0).feed().how());
        }
    }
}
