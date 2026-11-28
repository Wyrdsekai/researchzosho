package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.researchzosho.librarian.CareerSources.Feed;
import org.researchzosho.librarian.CareerSources.Found;
import org.researchzosho.librarian.CareerSources.Hit;
import org.researchzosho.tools.Fetch;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A job board's page about an employer is never taken for the employer's own careers page or website (2026-11-27): the measurements of
 * 2026-11-26/27 took a job board's page about a nursing home for the home's careers page (twenty of its job pages kept as the home's own
 * openings) and job boards' pages for employers' websites, their sizes read from the job boards' own pages. The pages here are trimmed
 * from the kind of page read then, on made-up hosts: the rule reads what a page holds, never which host it is on. Nothing touches the web.
 */
class CareerJobBoardsTest {
    final Map<String, String> pages = new HashMap<>();
    final Map<String, List<Hit>> searches = new HashMap<>();
    Function<String, String> wikidataWas;

    static final String BOARD_PAGE = "https://jobs-board.example/us/companies/heritage-park-nursing-center";
    /** A job board's page about one employer: its job links, beside the words it says to employers. */
    static final String BOARD_HTML = "<html><head><title>Heritage Park Nursing Center - Jobs | Board</title></head><body><nav><a href=\"/us/jobs\">Search jobs</a>"
            + "<a href=\"/us/companies\">Companies</a></nav><h1>Heritage Park Nursing Center</h1><p>21 Active jobs</p>"
            + "<a href=\"/us/jobs/charge-nurse-evening-shift-austin-1a2b\">Charge Nurse (RN/LVN) - Evening Shift</a>"
            + "<a href=\"/us/jobs/nurse-aide-in-training-austin-3c4d\">Nurse Aide In Training</a>"
            + "<a href=\"/us/jobs/certified-nurse-aide-austin-5e6f\">Certified Nurse Aide (CNA)</a>"
            + "<a href=\"/us/jobs/compassionate-cna-resident-care-austin-7a8b\">Compassionate CNA - Resident Care</a>"
            + "<p>Are you from Heritage Park Nursing Center? <a href=\"/company/claim\">Claim this profile</a> to manage your jobs</p>"
            + "<footer><a href=\"/employers\">For employers</a><a href=\"/seekers\">For job seekers</a></footer></body></html>";

    @BeforeEach void standIns() {
        CareerSources.reset(); CareerSources.POLITE_MS = 0;
        CareerSources.RAW = pages::get;
        CareerSources.SEARCH = q -> searches.getOrDefault(q, List.of());
        wikidataWas = CareerPortals.WIKIDATA;
        CareerPortals.WIKIDATA = u -> u.contains("wbsearchentities") ? "{\"search\":[]}" : null;
    }

    @AfterEach void back() {
        CareerSources.RAW = CareerSources::fetch; CareerSources.SEARCH = CareerSources::search; CareerSources.POLITE_MS = 1000; CareerSources.reset();
        CareerPortals.WIKIDATA = wikidataWas;
    }

    @Test void aJobBoardsPageAboutAnInstitutionIsNotItsCareersPage() {
        searches.put("Heritage Park Nursing Center careers jobs", List.of(new Hit("Heritage Park Nursing Center - Jobs | Board", BOARD_PAGE)));
        pages.put(BOARD_PAGE, BOARD_HTML);
        Found f = CareerSources.openings("Heritage Park Nursing Center", List.of("Nurse"));
        assertNull(f.feed(), "the job board's job links are not the home's openings: " + f.feed());
        assertTrue(f.openings().isEmpty());
        assertEquals("no careers page of its own turned up, only a job board's page about it (jobs-board.example), whose postings the library does not take as the employer's", f.note());

        // one posting on a job board, whose job data names the home and gives the job board's own page about it as the home's address
        String posting = "https://postings.example/jobs/charge-nurse-brush-creek-nursing-and-rehabilitation-x1y2";
        searches.put("Brush Creek Nursing and Rehabilitation careers jobs", List.of(new Hit("Charge Nurse - Brush Creek Nursing and Rehabilitation", posting)));
        pages.put(posting, "<html><script type=\"application/ld+json\">{\"@context\":\"https://schema.org\",\"@type\":\"JobPosting\",\"title\":\"Charge Nurse RN\","
                + "\"hiringOrganization\":{\"@type\":\"Organization\",\"name\":\"Brush Creek Nursing and Rehabilitation\",\"sameAs\":\"https://postings.example/companies/brush-creek-nursing-and-rehabilitation\"},"
                + "\"jobLocation\":{\"address\":{\"addressLocality\":\"Austin\",\"addressRegion\":\"TX\"}},\"datePosted\":\"2026-11-20\"}</script><body>Charge Nurse RN</body></html>");
        Found brush = CareerSources.openings("Brush Creek Nursing and Rehabilitation", List.of("Nurse"));
        assertNull(brush.feed(), "a job board's copy of one posting: " + brush.feed());
        assertTrue(brush.note().startsWith("no careers page of its own turned up, only a job board's page about it (postings.example)"), brush.note());

        // the careers site of the organisation a surgery centre belongs to names that organisation in its job data, and is taken
        String parent = "https://careers.parenthealth.example/jobs/48495";
        searches.put("Lakeside Surgery Center of Dallas careers jobs", List.of(new Hit("Front Office Clerk - Lakeside Surgery Center of Dallas", parent)));
        pages.put(parent, "<html><script type=\"application/ld+json\">{\"@type\":\"JobPosting\",\"title\":\"Front Office Clerk\",\"hiringOrganization\":{\"@type\":\"Organization\","
                + "\"name\":\"Parent Health\",\"sameAs\":\"https://careers.parenthealth.example\"},\"jobLocation\":{\"address\":{\"addressLocality\":\"Dallas\",\"addressRegion\":\"TX\"}}}</script></html>");
        Found lakeside = CareerSources.openings("Lakeside Surgery Center of Dallas", List.of("Clerk"));
        assertNotNull(lakeside.feed(), lakeside.note()); assertEquals("jobposting", lakeside.feed().kind()); assertEquals(1, lakeside.openings().size());

        // a job board's page that links the employer's own board on a hiring system leads to it: that board is the employer's
        String linking = "https://remote-board.example/company/acme-clinic/";
        searches.put("Acme Clinic careers jobs", List.of(new Hit("Acme Clinic Careers: 3 Remote Jobs", linking)));
        pages.put(linking, "<html><body><a href=\"/post\">Post a job</a><h1>Acme Clinic</h1><a href=\"https://boards.greenhouse.io/acmeclinic/jobs/4001\">Nurse Practitioner</a></body></html>");
        pages.put("https://boards-api.greenhouse.io/v1/boards/acmeclinic/jobs?content=true", "{\"jobs\":[{\"title\":\"Nurse Practitioner\",\"location\":{\"name\":\"Austin, TX\"},\"absolute_url\":\"https://boards.greenhouse.io/acmeclinic/jobs/4001\",\"content\":\"Clinic work.\"}]}");
        Found acme = CareerSources.openings("Acme Clinic", List.of("Nurse"));
        assertNotNull(acme.feed(), acme.note()); assertEquals("greenhouse", acme.feed().kind()); assertEquals("acmeclinic", acme.feed().token());
        assertEquals("linked from a job board's page about it, " + linking, acme.feed().how(), "never called its careers page, so the job board is not taken for its website");
        assertEquals("", CareerSize.findSite("Acme Clinic", acme.feed()), "no search in this test confirms a site: the job board is not one");
    }

    @Test void aJobBoardsPageThatLinksTheBoardIsNotTheWebsite() {
        String board = "https://www.rocket-board.example/company/distantco/", own = "https://careers.distantco.example/";
        searches.put("DistantCo careers jobs", List.of(new Hit("Remote Jobs at DistantCo", board), new Hit("Careers | DistantCo", own)));
        pages.put(board, "<html><body><header><a href=\"/post-a-job\">Post a job</a></header><h1>Remote Jobs at DistantCo</h1>"
                + "<a href=\"https://boards.greenhouse.io/distantco/jobs/77\">Apply</a><p>51-200 employees</p></body></html>");
        pages.put(own, "<html><body>We hire remote developers. <a href=\"https://boards.greenhouse.io/distantco\">Open roles</a></body></html>");
        Feed feed = new Feed("greenhouse", "distantco", "found hiring");
        assertEquals("distantco.example", CareerSize.findSite("DistantCo", feed), "the job board's page links the board first; the employer's own page is its site");
        // an employer's own site whose host carries its name only as initials, and one whose host carries no word of it, are taken: neither shows a job board's marks
        searches.put("Lakeside County General Hospital careers jobs", List.of(new Hit("Careers — Lakeside County Health System", "https://www.lcgh.example/careers")));
        pages.put("https://www.lcgh.example/careers", "<html><body>Join our team. <a href=\"https://job-boards.greenhouse.io/lakesidecountygeneralhospital\">Openings</a></body></html>");
        assertEquals("lcgh.example", CareerSize.findSite("Lakeside County General Hospital", new Feed("greenhouse", "lakesidecountygeneralhospital", "x")));
        searches.put("Horizon Industries careers jobs", List.of(new Hit("Careers – Horizon Industries, Limited", "https://hil.example/careers/")));
        pages.put("https://hil.example/careers/", "<html><body>Careers. <a href=\"https://job-boards.greenhouse.io/horizonindustrieslimited\">See openings</a></body></html>");
        assertEquals("hil.example", CareerSize.findSite("Horizon Industries", new Feed("greenhouse", "horizonindustrieslimited", "x")));
    }

    @Test void aJobBoardsPageKeptBeforeAsACareersPageIsNotReadAgain() {
        pages.put(BOARD_PAGE, BOARD_HTML);
        assertNull(CareerSources.read(new Feed("links", BOARD_PAGE, "the job links on its careers page"), "Heritage Park Nursing Center", List.of()),
                "kept before 2026-11-27: not read, so the employer is looked up again");
        String ownPage = "https://www.heritageparknursing.example/careers";
        pages.put(ownPage, BOARD_HTML.replace("/us/jobs/", "/careers/jobs/"));
        assertNotNull(CareerSources.read(new Feed("links", ownPage, "the job links on its careers page"), "Heritage Park Nursing Center", List.of()),
                "the same words on a host that carries its name: its own");
    }

    @Test void theMarksOfAJobBoardAndTheNameInAHost() {
        assertTrue(CareerPortals.jobBoard(BOARD_PAGE, BOARD_HTML, "Heritage Park Nursing Center").startsWith("it says"));
        String many = "<html>" + "<a href=\"https://jobs.ashbyhq.com/alpha\">a</a><a href=\"https://boards.greenhouse.io/beta\">b</a><a href=\"https://jobs.lever.co/gamma\">c</a></html>";
        assertEquals("it links the boards of 3 employers", CareerPortals.jobBoard("https://web3-jobs.example/", many, "Alpha"));
        assertEquals("", CareerPortals.jobBoard("https://web3-jobs.example/", many.replace("<a href=\"https://jobs.lever.co/gamma\">c</a>", ""), "Alpha"), "two is no list of many employers");
        assertEquals("it is the site's page about one employer, beside its pages about others",
                CareerPortals.jobBoard("https://interns.example/c/nordwest", "<html><a href=\"/c/apple\">Apple</a><a href=\"/c/nordwest\">Nordwest</a></html>", "Nordwest"));
        assertEquals("", CareerPortals.jobBoard("https://startups.example/companies/spot-lab/jobs", "<html><h1>Jobs at Spot Lab</h1><a href=\"/companies/spot-lab\">Spot Lab</a><a href=\"https://spotlab.example\">site</a></html>", "Spot Lab"),
                "a small employer's own postings on a platform's page about it: no other employer's page, no board elsewhere, no words to employers");
        String umich = "<html><script type=\"application/ld+json\">{\"@type\":\"JobPosting\",\"hiringOrganization\":{\"name\":\"University of Michigan\",\"sameAs\":\"https://umich.example\"}}</script></html>";
        assertEquals("", CareerPortals.jobBoard("https://careers.umich.example/job/1", umich, "University of Michigan"), "an institution's job data giving its own site");
        assertEquals("its job data names University of Michigan, whose site it is not", CareerPortals.jobBoard("https://anyjobs.example/job/1", umich, "University of Michigan"));

        assertTrue(CareerPortals.carriesName("lcgh.example", "Lewis County General Hospital"), "initials");
        assertTrue(CareerPortals.carriesName("rbc.example", "Royal Bank of Canada"), "initials, the small word left out");
        assertTrue(CareerPortals.carriesName("wvumedicine.example", "WVUH West Virginia University Hospitals"), "begins with the initials");
        assertTrue(CareerPortals.carriesName("glacier.osu.example", "Glacier Polar and Climate Research Center"), "a word of the name in the host");
        assertTrue(CareerPortals.carriesName("careers.parenthealth.example", "Parent Health"));
        assertFalse(CareerPortals.carriesName("jobs-board.example", "Heritage Park Nursing Center"));
        assertFalse(CareerPortals.carriesName("datacentermap.example", "QTS Data Centers"), "a kind word is no name");
        assertFalse(CareerPortals.carriesName("annuaire-des-entreprises-france.example", "Alous France"), "a country is no name");
    }

    @Test void anInstitutionWhoseOwnLookUpSaidLaterKeepsThatNote() {
        BiFunction<String, Map<String, String>, Fetch.Result> getWas = CareerSources.GET;
        CareerSources.RAW = CareerSources::fetch;   // the library's own read, the network stood in: the own name's guessed board says "later"
        CareerSources.GET = (url, h) -> url.equals("https://apply.workable.com/api/v1/widget/accounts/ascensionsetonmedicalcenteraustin")
                ? new Fetch.Result(url, 429, "Too many requests".getBytes(StandardCharsets.UTF_8), "text/plain", "60")
                : new Fetch.Result(url, 404, new byte[0], "text/plain", "");
        try {
            Found f = CareerSources.wanting(new CareerSources.Wanted(t -> true, p -> true, 60),
                    () -> CareerPortals.find("Ascension Seton Medical Center Austin", List.of("Austin"), List.of("Nurse"), List.of()));
            assertNull(f.feed());
            assertEquals(CareerSources.NOT_KNOWN_YET, f.note(), "the tries under its organisation's names found nothing, and that is not \"no hiring page turned up\"");
        } finally { CareerSources.GET = getWas; }
    }
}
