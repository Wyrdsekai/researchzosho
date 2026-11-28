package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerSources.Feed;
import org.researchzosho.librarian.CareerSources.Hit;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** A company's size is taken only when it is tied to the company's own website; a namesake's never passes for it. */
class CareerSizeTest {
    static final ObjectMapper M = new ObjectMapper();
    final Map<String, String> pages = new HashMap<>();
    final Map<String, List<Hit>> searches = new HashMap<>();

    @BeforeEach void standIns() {
        CareerSources.reset(); CareerSources.POLITE_MS = 0;
        CareerSources.RAW = pages::get;
        CareerSources.SEARCH = q -> searches.getOrDefault(q, List.of());
    }

    @AfterEach void back() { CareerSources.RAW = CareerSources::fetch; CareerSources.SEARCH = CareerSources::search; CareerSources.POLITE_MS = 1000; CareerSources.reset(); }

    @Test void theSiteIsConfirmedByTheBoardItLinksAndTheSizeComesFromTheSiteLinkedInOrWikidata() {
        // the site: a search for the name gives a namesake first; only the page that links the same hiring board is the company's own
        searches.put("Marble careers jobs", List.of(new Hit("Marble.com - countertops", "https://marble.com/"), new Hit("Careers | Marble", "https://careers.marble.example/open-roles")));
        pages.put("https://marble.com/", "<html>Countertops. <a href=\"https://jobs.lever.co/marblecountertops\">Jobs</a></html>");
        pages.put("https://careers.marble.example/open-roles", "<html>Physical AI for process industries. <a href=\"https://jobs.ashbyhq.com/marble\">Apply</a></html>");
        Feed feed = new Feed("ashby", "marble", "found in a search for its careers page");
        assertEquals("marble.example", CareerSize.findSite("Marble", feed));
        assertEquals("acme.example", CareerSize.findSite("Acme", new Feed("jobposting", "https://www.acme.example/careers", "the job data on its careers page")), "a careers page of its own names the site");
        assertEquals("acme.example", CareerSize.findSite("Acme", new Feed("greenhouse", "acme", "linked from its careers page, https://acme.example/jobs")));

        // the size from the company's own pages: the data it carries for search engines
        pages.put("https://marble.example/about", "<html><script type=\"application/ld+json\">{\"@type\": \"Organization\", \"name\": \"Marble\", \"numberOfEmployees\": {\"@type\": \"QuantitativeValue\", \"minValue\": 11, \"maxValue\": 50}}</script></html>");
        CareerSize.People p = CareerSize.lookup("Marble", "marble.example");
        assertEquals(11, p.low()); assertEquals(50, p.high()); assertEquals("its own site, marble.example", p.source()); assertEquals("about 11 to 50 people", p.words());

        // or its words; a bare number on a whole page does not count, a phrase that says it does
        pages.put("https://marble.example/about", "<html><p>We are a team of 40 people in Boston.</p></html>");
        p = CareerSize.lookup("Marble", "marble.example"); assertEquals(40, p.low()); assertEquals(40, p.high());
        pages.put("https://marble.example/about", "<html><p>Founded in 2019. 40 employees of our customers use it daily.</p></html>");
        pages.put("https://marble.example/", "<html><p>Physical AI.</p></html>");
        // then LinkedIn's result, only when it names the same website
        searches.put("Marble employees", List.of(new Hit("Marble - LinkedIn", "https://www.linkedin.com/company/puchicon", "About us; Website: https://www.marble.com. 51-200 employees"),
                new Hit("Marble | LinkedIn", "https://www.linkedin.com/company/marble-physical-ai", "Website: https://marble.example. Industry: Robotics. 11-50 employees. Boston, MA")));
        p = CareerSize.lookup("Marble", "marble.example");
        assertEquals("its LinkedIn page", p.source()); assertEquals(11, p.low()); assertEquals(50, p.high());

        // then Wikidata, when the website it records is the company's
        searches.put("Marble employees", List.of());
        pages.put("https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&type=item&limit=5&search=Marble",
                "{\"search\": [{\"id\": \"Q1\", \"label\": \"Marble\"}, {\"id\": \"Q2\", \"label\": \"Marble (company)\"}]}");
        pages.put("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=Q1&property=P856", "{\"claims\": {\"P856\": [{\"mainsnak\": {\"datavalue\": {\"value\": \"https://marble.com/\"}}}]}}");
        pages.put("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=Q2&property=P856", "{\"claims\": {\"P856\": [{\"mainsnak\": {\"datavalue\": {\"value\": \"https://www.marble.example/\"}}}]}}");
        pages.put("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=Q2&property=P1128",
                "{\"claims\": {\"P1128\": [{\"mainsnak\": {\"datavalue\": {\"value\": {\"amount\": \"+35\"}}}, \"qualifiers\": {\"P585\": [{\"datavalue\": {\"value\": {\"time\": \"+2024-01-01T00:00:00Z\"}}}]}},"
                        + " {\"mainsnak\": {\"datavalue\": {\"value\": {\"amount\": \"+48\"}}}, \"qualifiers\": {\"P585\": [{\"datavalue\": {\"value\": {\"time\": \"+2026-01-01T00:00:00Z\"}}}]}}]}}");
        p = CareerSize.lookup("Marble", "marble.example");
        assertEquals(48, p.low()); assertEquals("Wikidata, as of 2026", p.source());
        assertNull(CareerSize.lookup("Marble", ""), "no site, no size");
    }

    @Test void aSiteKeptAsAWholeAddressIsAskedByItsHost(@TempDir Path tmp) throws Exception {
        List<String> asked = new ArrayList<>();
        CareerSources.RAW = u -> { asked.add(u); return pages.get(u); };
        pages.put("https://acme.example/about", "<html><p>We are a team of 40 people in Boston.</p></html>");
        CareerSize.People p = CareerSize.lookup("Acme", "https://www.acme.example/");
        assertNotNull(p, asked.toString()); assertEquals(40, p.low());
        assertTrue(asked.stream().noneMatch(u -> u.startsWith("https://https://")), "never https://https://: " + asked);
        assertEquals("acme.example", CareerSize.site("acme.example"), "a host written alone");
        assertEquals("acme.example", CareerSize.site("https://www.acme.example/about"));
        assertEquals("", CareerSize.site("own website snippet"));
        assertEquals("acme.com.au", CareerSize.findSite("Acme", new Feed("links", "https://jobs.acme.com.au/careers", "the job links on its careers page")), "never com.au");
        // the field's research gives the page of a list for an employer's website: the list's host is never its site
        assertEquals("", CareerSize.ownSite("Cologix", "https://www.dc-map.example/usa/ohio/columbus/"));
        assertEquals("stoneenvironmental.example", CareerSize.ownSite("Stone Environmental", "https://stoneenvironmental.example/locations/columbus"));
        assertEquals("anyhost.example", CareerSize.ownSite("Acme", "anyhost.example"), "a host alone, as a register or a look-up kept it, is taken as given");
        // kept so before: the next read of its size puts it right
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ObjectNode list = M.createObjectNode().put("name", "Cologix").put("site", "https://www.dc-map.example/usa/ohio/columbus/");
        CareerFind.sizeOf(store, list, new CareerSources.Found("Cologix", null, List.of(), ""), LocalDate.now().toString());
        assertEquals("", list.path("site").asText(""), list.toString());
        ObjectNode own = M.createObjectNode().put("name", "Acme").put("site", "https://www.acme.example/about");
        CareerFind.sizeOf(store, own, new CareerSources.Found("Acme", null, List.of(), ""), LocalDate.now().toString());
        assertEquals("acme.example", own.path("site").asText(""));
        assertEquals(40, own.path("people").path("low").asInt(), own.toString());
    }

    @Test void aSizeIsReadOnlyFromWordsAboutTheWholeCompany() {
        String t = LocalDate.now().toString();
        for (String stray : List.of("Throughout all this growth, we've helped more than 125,000 people refinance over $6 billion in loans.",
                "Within a week, over 300 people joined what would become the movement.",
                "When her heart failed, over 50 team members across the hospital came together.",
                "Payments platform, 2021 to now. Team of 3 engineers. Skills: Go, Kafka."))
            assertNull(CareerSize.fromWords(stray, "its own site, x.example", t, true), stray);
        assertEquals(47000, CareerSize.fromWords("The system includes four institutes, and employs over 47,000 people. With more than 3,260 beds", "s", t, true).low());
        assertEquals(40, CareerSize.fromWords("We are a team of 40 people in Boston.", "s", t, true).low());
        assertEquals(16000, CareerSize.fromWords("Our team is comprised of more than 16,000 employees and 5,000 affiliated physicians", "s", t, true).low());
        assertEquals(350, CareerSize.fromWords("Who we are today. Size: Approximately 350 employees nationwide, remote first", "s", t, true).low());
        assertEquals(200, CareerSize.fromWords("We are 200 people strong.", "s", t, true).low());
        assertNull(CareerSize.fromWords("Founded in 2019. 40 employees of our customers use it daily.", "s", t, true), "a bare number still does not count");
    }

    @Test void theSitesCountIsCheckedAgainstWikidatasAndWhatIsKeptSaysBoth() {
        String t = LocalDate.now().toString();
        CareerSize.People wd = new CareerSize.People(12000, 12000, "Wikidata, as of 2025", t);
        assertEquals(wd, CareerSize.agreed(new CareerSize.People(3, 3, "its own site, meters.example", t), wd), "a tenth of Wikidata's or less: not believed");
        assertEquals(wd, CareerSize.agreed(new CareerSize.People(155000, 155000, "its own site, meters.example", t), wd), "ten times or more: not believed");
        CareerSize.People both = CareerSize.agreed(new CareerSize.People(1050, 1050, "its own site, pay.example", t), new CareerSize.People(700, 700, "Wikidata, as of 2022", t));
        assertEquals(700, both.low()); assertEquals(1050, both.high());
        assertEquals("its own site, pay.example (1,050) and Wikidata, as of 2022 (700)", both.source());
        CareerSize.People overlap = new CareerSize.People(501, 1000, "its own site, pay.example", t);
        assertEquals(overlap, CareerSize.agreed(overlap, new CareerSize.People(800, 800, "Wikidata", t)), "where they agree, the site's own");
        // the order: Wikidata is asked although the site's words give a number, and a stray "team of 3 people" does not make a large company small
        pages.put("https://meters.example/", "<html><p>Our studio has a team of 3 people who design our meters.</p></html>");
        pages.put("https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&type=item&limit=5&search=Meters+Co", "{\"search\": [{\"id\": \"Q9\", \"label\": \"Meters Co\"}]}");
        pages.put("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=Q9&property=P856", "{\"claims\": {\"P856\": [{\"mainsnak\": {\"datavalue\": {\"value\": \"https://www.meters.example/\"}}}]}}");
        pages.put("https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=Q9&property=P1128",
                "{\"claims\": {\"P1128\": [{\"mainsnak\": {\"datavalue\": {\"value\": {\"amount\": \"+12000\"}}}, \"qualifiers\": {\"P585\": [{\"datavalue\": {\"value\": {\"time\": \"+2025-01-01T00:00:00Z\"}}}]}}]}}");
        CareerSize.People p = CareerSize.lookup("Meters Co", "meters.example");
        assertEquals(12000, p.low()); assertEquals("Wikidata, as of 2025", p.source());
    }

    @Test void aDecidedSizeCutsACompanyKnownToBeFarOutsideItAndOrdersOneThatMayBe() {
        CareerCut.Cut c = new CareerCut.Cut(List.of("CTO"), List.of(), List.of(), List.of(), List.of(), "", List.of(), List.of(), List.of(), 200, 0, "library", "", "");
        CareerSources.Opening o = CareerSources.opening("Big Co", "CTO", "Boston, MA", false, "https://big.example/1", "", "", "t", "", "", "");
        CareerCut.Verdict big = CareerCut.judge(c, o, List.of(), List.of(), new CareerCut.Company(new CareerSize.People(1001, 5000, "its LinkedIn page", "2026-10-29"), 12), 0);
        assertFalse(big.passes()); assertEquals("its company has about 1,001 to 5,000 people (its LinkedIn page), more than twice the 200 you decided", big.why());
        CareerCut.Verdict near = CareerCut.judge(c, o, List.of(), List.of(), new CareerCut.Company(new CareerSize.People(51, 200, "its LinkedIn page", "2026-10-29"), 12), 0);
        assertTrue(near.passes());
        CareerCut.Verdict maybe = CareerCut.judge(c, o, List.of(), List.of(), new CareerCut.Company(new CareerSize.People(201, 500, "its own site", "2026-10-29"), 12), 0);
        assertTrue(maybe.passes(), "within twice: passes, and the reading says what is known");
        assertTrue(CareerCut.rank(c, o, maybe, Set.of(), Set.of(), LocalDate.now(), new CareerCut.Company(new CareerSize.People(201, 500, "", ""), 12))
                < CareerCut.rank(c, o, near, Set.of(), Set.of(), LocalDate.now(), new CareerCut.Company(new CareerSize.People(51, 200, "", ""), 12)), "one that may be over comes after one within");
        CareerCut.Verdict busy = CareerCut.judge(c, o, List.of(), List.of(), new CareerCut.Company(null, 150), 0);
        assertFalse(busy.passes()); assertEquals("its own board lists 150 openings, more than a company of under 201 people has", busy.why());
        assertTrue(CareerCut.judge(c, o, List.of(), List.of(), new CareerCut.Company(null, 0), 0).passes(), "nothing known: passes");
        assertEquals("titles with CTO; at companies of up to 200 people, where the library knows the size", CareerCut.summary(c));
    }
}
