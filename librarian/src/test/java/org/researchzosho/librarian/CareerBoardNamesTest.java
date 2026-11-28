package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerSources.Discovered;
import org.researchzosho.librarian.CareerSources.Feed;
import org.researchzosho.librarian.CareerSources.Hit;
import org.researchzosho.librarian.CareerSources.Page;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An employer is never named by its board's identifier (0.8.5): a board on Ashby addressed by a UUID was listed as "F3e1d2c4 a5b6 4c7d
 * 8e9f 0a1b2c3d4e5f", made-up here. Its name comes from the board's own page, else from the posting's title; an address part that is an identifier is no
 * name on any system; a list kept under such a name is named again at the next search. Made-up employers; no network.
 */
class CareerBoardNamesTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String UUID = "0c4f2a1e-7b3d-4e9a-9f10-5a6b7c8d9e0f", POSTING = "https://jobs.ashbyhq.com/" + UUID + "/1a2b3c4d-0000-4000-8000-123456789abc";
    final Map<String, String> pages = new HashMap<>();

    @BeforeEach void standIns() {
        CareerSources.reset();
        CareerSources.POLITE_MS = 0;
        CareerSources.RAW = pages::get;
        CareerSources.RAW_PAGE = (url, h) -> { String b = pages.get(url); return b == null ? new Page(url, 404, "") : new Page(url, 200, b); };
        CareerSources.SEARCH = q -> List.of();
    }

    @AfterEach void back() {
        CareerSources.RAW = CareerSources::fetch; CareerSources.RAW_PAGE = CareerSources::fetchPage; CareerSources.SEARCH = CareerSources::search;
        CareerSources.POLITE_MS = 1000; CareerSources.reset();
    }

    /** The board's page as Ashby serves it: the organisation in the data the page carries. */
    static String boardPage(String name) {
        return "<html><head><title>" + name + " Jobs</title></head><body><script>window.__appData = {\"organization\":{\"organizationId\":\"" + UUID + "\",\"name\":\"" + name
                + "\",\"publicWebsite\":\"https://example.org\",\"hostedJobsPageSlug\":\"" + UUID + "\",\"theme\":{\"colors\":{}}},\"jobBoard\":{}};</script></body></html>";
    }

    @Test void anAddressPartThatIsAnIdentifierIsNoName() {
        for (String id : List.of(UUID, UUID.replace("-", ""), "F3e1d2c4-a5b6-4c7d-8e9f-0a1b2c3d4e5f", "84c3f9a0b2e17d", "1029384756")) assertTrue(CareerSystems.identifier(id), id);
        for (String name : List.of("proximo", "1password", "37signals", "quillfeather-labs", "acme2024", "cafe")) assertFalse(CareerSystems.identifier(name), name);
        assertEquals("", CareerSystems.nameOf(UUID));
        assertEquals("", CareerSystems.nameOf(UUID + ".wd5.myworkdayjobs.com/External"), "on any system");
        assertEquals("Quillfeather labs", CareerSystems.nameOf("quillfeather-labs"), "a name stays a name");
        assertTrue(CareerSystems.identifierName("F3e1d2c4 a5b6 4c7d 8e9f 0a1b2c3d4e5f"), "the name an earlier version made of one");
        assertFalse(CareerSystems.identifierName("Tallow Health"));
        assertEquals("Tallow \"Health\"", CareerSystems.ashbyOrganization(boardPage("Tallow \\\"Health\\\"")));
        assertEquals("", CareerSystems.ashbyOrganization("<html>no data</html>"));
    }

    @Test void theNameComesFromTheBoardsOwnPageElseFromThePostingsTitle() {
        Feed f = new Feed("ashby", UUID, "");
        assertEquals("Tallow Health", CareerSources.nameFromHit(new Hit("Tallow Health - Application Security Engineer II", POSTING), f, x -> x.contains("Engineer")));
        assertEquals("Tallow Health", CareerSources.nameFromHit(new Hit("Application Security Engineer II - Tallow Health", POSTING), f, x -> x.contains("Engineer")));
        assertEquals("Tallow Health", CareerSources.nameFromHit(new Hit("Application Security Engineer II at Tallow Health", POSTING), f, x -> x.contains("Engineer")));
        assertEquals("", CareerSources.nameFromHit(new Hit("Application Security Engineer II", POSTING), f, x -> x.contains("Engineer")), "the identifier is never the name");
        assertEquals("Quillfeather", CareerSources.nameFromHit(new Hit("Security Engineer", "https://jobs.ashbyhq.com/quillfeather/1a2b3c4d-0000"), new Feed("ashby", "quillfeather", ""), x -> true), "a name in the address, as before");

        pages.put("https://jobs.ashbyhq.com/" + UUID, boardPage("Tallow Health"));
        Discovered d = CareerSources.hiring(new Hit("Application Security Engineer II", POSTING), "Application Security Engineer II", List.of(), x -> true, new HashSet<>(), "found hiring: ", "exa");
        assertEquals("Tallow Health", d.company(), "the board's own page names it");
        pages.clear();
        assertNull(CareerSources.hiring(new Hit("Application Security Engineer II", POSTING), "Application Security Engineer II", List.of(), x -> true, new HashSet<>(), "found hiring: ", "exa"),
                "nothing names it: not listed under its identifier");
    }

    @Test void aListKeptUnderAnIdentifierIsNamedAgainWithItsOpenings(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = Career.provide(store, "I am a security engineer.", "Test Seeker", false).seeker();
        String old = "0c4f2a1e 7b3d 4e9a 9f10 5a6b7c8d9e0f";   // the name an earlier version made of the board's identifier
        ObjectNode c = M.createObjectNode().put("name", old).put("by", "library").put("from", "exa").put("state", "");
        c.putObject("feed").put("kind", "ashby").put("token", UUID).put("how", "found hiring").put("system", "Ashby");
        CareerFind.saveCompanies(store, s, List.of(c, M.createObjectNode().put("name", "Quillfeather Labs")));
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("o1", M.createObjectNode().put("id", "o1").put("company", old).put("listed", old).put("title", "Application Security Engineer II").put("location", "Remote").put("url", POSTING));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        pages.put("https://jobs.ashbyhq.com/" + UUID, boardPage("Tallow Health"));
        List<ObjectNode> cs = CareerFind.companies(store, s);
        CareerFind.namedAgain(store, s, cs);
        assertEquals(List.of("Tallow Health", "Quillfeather Labs"), CareerFind.companies(store, s).stream().map(x -> x.path("name").asText()).toList());
        ObjectNode o = CareerFind.openings(store, s).get("o1");
        assertEquals("Tallow Health", o.path("listed").asText()); assertEquals("Tallow Health", o.path("company").asText());
        assertTrue(Files.readString(s.dir(store).resolve("log.jsonl")).contains("An employer on your list is now named as its hiring board names it: Tallow Health."));
        assertFalse(Files.readString(CareerFind.dir(store, s).resolve("companies.json")).contains("0c4f2a1e 7b3d"));
    }

    @Test void aWorkdayListKeptUnderAPostingsEntityInACountryIsNamedAsItsBoard(@TempDir Path tmp) throws Exception {   // 0.8.5
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = Career.provide(store, "I am a firmware engineer.", "Test Seeker", false).seeker();
        String old = "Acme Devices Turkey Mikroelektronik Tasarim ve Gelistirme Limited Sirketi";
        ObjectNode c = M.createObjectNode().put("name", old).put("by", "library").put("from", "exa").put("state", "");
        c.putObject("feed").put("kind", "workday").put("token", "acmedevices/wd1/External").put("how", "found hiring").put("system", "Workday");
        ObjectNode yours = M.createObjectNode().put("name", "Quillfeather UK Limited").put("by", "you").put("state", "");
        yours.putObject("feed").put("kind", "workday").put("token", "quillfeather/wd3/Careers").put("how", "you named it").put("system", "Workday");
        CareerFind.saveCompanies(store, s, List.of(c, yours));
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("o1", M.createObjectNode().put("id", "o1").put("company", old).put("listed", old).put("title", "Firmware Engineer").put("location", "Valencia, Spain").put("url", "https://acmedevices.wd1.myworkdayjobs.com/External/job/Valencia/Firmware-Engineer_R1"));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        CareerFind.namedAgain(store, s, CareerFind.companies(store, s));
        assertEquals(List.of("Acme Devices", "Quillfeather UK Limited"), CareerFind.companies(store, s).stream().map(x -> x.path("name").asText()).toList(), "a name the person gave stands");
        ObjectNode o = CareerFind.openings(store, s).get("o1");
        assertEquals("Acme Devices", o.path("listed").asText()); assertEquals("Acme Devices", o.path("company").asText());
    }

    /**
     * A Workday organisation's internal code before its name, a job's number before its title, and an office named by the employer's own
     * name for it (0.8.5): seen on the lists of 2026-11-27 as "KDS ..." before a retailer's name at its own board, "RIH ..." before a
     * hospital's, "88678 - Registered Nurse", and an office written as "... Ops Cols C Oh" for a town in Ohio. Made-up names throughout.
     */
    @Test void anInternalCodeBeforeANameGoesAndAnOfficeNamedByItsEmployerIsReadAsItsTown(@TempDir Path tmp) throws Exception {
        assertEquals("Quillfeather, Inc.", CareerSystems.organisation("QDS Quillfeather, Inc.", "quillfeather"), "the words after it are the board's own name");
        assertEquals("Lanternwick Life Insurance Co", CareerSystems.organisation("AB3 Lanternwick Life Insurance Co", "lanternwick"), "a capital code with a digit");
        assertEquals("Brindlemoor Health System", CareerSystems.organisation("MM_QF01 Brindlemoor Health System", "northwell"), "a code with an underscore");
        assertEquals("Brindlemoor Memorial Hospital", CareerSystems.organisation("BMH Brindlemoor Memorial Hospital", "northwell"), "the initials of the name after it");
        assertEquals("Quillfeather Learning Inc.", CareerSystems.organisation("QFR Quillfeather Learning Inc.", "cambium"), "its letters in the name after it, in order");
        for (String[] kept : new String[][]{{"QSAA Insurance Services, Inc.", "aaaqs"}, {"TELLO Health (Canada) Ltd.", "lifeworks"}, {"H. Lee Quill Center", "quill"},
                {"BHQ, Inc dba Global Parts", "globalparts"}, {"RMQ Hotels Co., Ltd.", "minorq"}, {"QUILL", "other"}, {"Ab3 Lanternwick", "lanternwick"}, {"A1 Quillfeather", "a1quillfeather"}, {"QC, Quill Center", "other"}, {"A Quillfeather Company", "quillfeather"}, {"Q Lanternwick Group", "lanternwick"}})
            assertEquals(kept[0], CareerSystems.organisation(kept[0], kept[1]), "a name, not a code: " + kept[0]);
        assertEquals("MARROW", CareerSystems.organisation("MARROW USA", "marrow"), "the board's own name in capitals is the name; the country after it goes, as before");

        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = Career.provide(store, "I am a nurse.", "Test Seeker", false).seeker();
        ObjectNode c = M.createObjectNode().put("name", "QDS Quillfeather, Inc.").put("by", "library").put("from", "search").put("state", "");
        c.putObject("feed").put("kind", "workday").put("token", "quillfeather/wd5/careers").put("how", "found hiring").put("system", "Workday");
        CareerFind.saveCompanies(store, s, List.of(c));
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("o1", M.createObjectNode().put("id", "o1").put("company", "QDS Quillfeather, Inc.").put("listed", "QDS Quillfeather, Inc.").put("title", "Nurse").put("location", "Hilliard, OH").put("url", "https://quillfeather.example/1"));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        CareerFind.namedAgain(store, s, CareerFind.companies(store, s));
        assertEquals("Quillfeather, Inc.", CareerFind.companies(store, s).get(0).path("name").asText(), "a list kept under the code is named again at the next search");
        assertEquals("Quillfeather, Inc.", CareerFind.openings(store, s).get("o1").path("company").asText());

        assertEquals("Registered Nurse", CareerSources.opening("Quillfeather", "88678 - Registered Nurse", "", false, "https://quillfeather.example/2", "", "", "workday:quillfeather", "", "", "").title(), "a job's number before its title");
        for (String t : List.of("2027 | Americas | Engineering | Summer Analyst", "L3 - Support Engineer", "#5 - Senior Backend Engineer", "12345 Registered Nurse", "1234 - Registered Nurse", "12345 - "))
            assertEquals(t, CareerSources.withoutCode(t), "a year, a level, a number with no dash, a short number: " + t);

        List<ObjectNode> board = new ArrayList<>();
        for (String place : List.of("Columbus, OH", "Columbus OH (+3)", "Cleveland, OH", "Akron, OH", "Cincinnati, OH", "Dallas, TX", "Norwood Ops Cols C Oh", "London, UK",
                "Mercy Ward Clinic - Muskegon, MI", "Tower Offices Cols C OH", "Grove City, OH"))
            board.add(M.createObjectNode().put("company", "Lanternwick").put("listed", "Lanternwick").put("location", place));
        Map<String, Map<String, Set<String>>> towns = CareerFind.townsIn(board);
        Map<String, Set<String>> lw = towns.get(CareerSearch.key("Lanternwick"));
        assertEquals(Set.of("Columbus", "Cleveland", "Akron", "Cincinnati", "Grove City"), lw.get("OH"), "the employer's towns in Ohio, from its own openings: a town is one to three words");
        CareerSources.Opening o = CareerSources.opening("Lanternwick", "Platform Engineer", "Norwood Ops Cols C Oh (+7); Dallas, TX", false, "https://lanternwick.example/1", "", "", "workday:lanternwick", "", "", "");
        assertEquals("Norwood Ops Cols C Oh (Columbus, OH) (+7); Dallas, TX", CareerFind.officeTown(o, lw).location(), "the one town of the employer's in Ohio its words abbreviate");
        for (String same : List.of("Columbus Ops Oh", "Westerville Ops Oh", "Norwood Ops Cols C", "Dublin, OH", "Ldn Ops Uk", "Cols Campus - Clevedon, Oh", "Akron Campus Oh", "Grove Ops Oh")) assertEquals(same, CareerFind.officeTown(o.withLocation(same), lw).location(), "named, unknown, no state, a town, no US state: " + same);
        assertEquals("Norwood Ak Cols Oh (Columbus, OH)", CareerFind.officeTown(o.withLocation("Norwood Ak Cols Oh"), lw).location(), "a word of two letters stands for no town");
        assertEquals("Tower Offices Cols C OH (Columbus, OH)", CareerFind.officeTown(o.withLocation("Tower Offices Cols C OH"), lw).location(), "the state in capitals: an office all the same");
        lw.get("OH").add("Coshocton");
        assertEquals("Norwood Ops Cos C Oh", CareerFind.officeTown(o.withLocation("Norwood Ops Cos C Oh"), lw).location(), "two towns it may stand for: as it is");
    }
}
