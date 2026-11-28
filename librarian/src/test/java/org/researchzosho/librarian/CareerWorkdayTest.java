package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.researchzosho.librarian.CareerSources.Feed;
import org.researchzosho.librarian.CareerSources.Found;
import org.researchzosho.librarian.CareerSources.Opening;
import org.researchzosho.librarian.CareerSources.Page;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Workday's days and employers' names (0.8.5): "Posted 5 Days Ago" is counted in Workday's own days, so a row read after our midnight
 * was dated a day late and "Posted 30+ Days Ago" had no day, though the record says the day; a board named by its site's name was
 * "Kcura" for Relativity and "Progleasing" one night, "Prog Leasing, LLC" the next; a board's name kept its address's "%20".
 */
class CareerWorkdayTest {
    static final ObjectMapper M = new ObjectMapper();
    final Map<String, String> pages = new HashMap<>(), posts = new HashMap<>();
    final List<String> asked = new ArrayList<>();
    static final String API = "https://kcura.wd1.myworkdayjobs.com/wday/cxs/kcura/External_Career_Site";

    @BeforeEach void standIns() {
        CareerSources.reset();
        CareerSources.POLITE_MS = 0;
        CareerSources.RAW = url -> { asked.add(url); return pages.get(url); };
        CareerSources.RAW_PAGE = (url, h) -> { asked.add(url); String b = pages.get(url); return b == null ? new Page(url, 404, "") : new Page(url, 200, b); };
        CareerSources.RAW_POST = (url, json) -> {
            asked.add("POST " + url);
            try { var j = M.readTree(json); return posts.get(url + "|" + j.path("searchText").asText() + "|" + j.path("offset").asInt()); } catch (Exception e) { return null; }
        };
        CareerSources.SEARCH = q -> List.of();
        posts.put(API + "/jobs|Engineer|0", CareerSourcesTest.recorded("workday-list-several-places.json"));
        pages.put(API + "/job/Krakw/Staff-Software-Engineer---Engineering-Platform_26-0487-1", CareerSourcesTest.recorded("workday-record-several-places.json"));
    }

    @AfterEach void back() {
        CareerSources.RAW = CareerSources::fetch; CareerSources.RAW_PAGE = CareerSources::fetchPage; CareerSources.RAW_POST = CareerSources::post; CareerSources.SEARCH = CareerSources::search;
        CareerSources.POLITE_MS = 1000; CareerSources.reset();
    }

    static Opening titled(Found f, String prefix) { return f.openings().stream().filter(o -> o.title().startsWith(prefix)).findFirst().orElseThrow(); }

    /** A Workday record for a row: its title, the day it started, and the employer it names. */
    static String record(String title, String startDate, String org) {
        return "{\"jobPostingInfo\": {\"title\": \"" + title + "\", \"startDate\": \"" + startDate + "\", \"location\": \"Chicago, IL\", \"posted\": true, \"canApply\": true, \"jobDescription\": \"<p>Build.</p>\"},"
                + " \"hiringOrganization\": {\"name\": \"" + org + "\"}}";
    }

    @Test void aWorkdayDayComesFromItsRecordAndACountedBackDayIsSaidAsAbout() {
        pages.put(API + "/job/Illinois/Principal-Engineer_26-0277", record("Principal Engineer", "2026-09-29", "LE0001 Relativity ODA LLC"));
        Found f = CareerSources.read(new Feed("workday", "kcura/wd1/External_Career_Site", "t"), "Relativity", List.of("Engineer"));
        Opening staff = titled(f, "Staff Full Stack"), principal = titled(f, "Principal Engineer"), software = titled(f, "Software Engineer");
        assertEquals("2026-11-18", staff.posted(), "the record read for its places says its day");
        assertEquals("", staff.postedNote());
        assertEquals("2026-09-29", principal.posted(), "\"Posted 30+ Days Ago\": the record's day");
        assertEquals(LocalDate.now().minusDays(9).toString(), software.posted(), "no record read: counted back from \"Posted 9 Days Ago\"");
        assertEquals("posted about " + LocalDate.now().minusDays(9), CareerSources.postedSaid(software), "in Workday's days: about that day");
        assertEquals("posted 2026-11-18", CareerSources.postedSaid(staff));
        assertEquals("Relativity", staff.company(), "a name the list gave stands");
        // a record read for an opening's words says its day too, and a later read of the list keeps it
        Opening counted = CareerSources.opening("Relativity", "Software Engineer", "Illinois", false, "https://kcura.wd1.myworkdayjobs.com/External_Career_Site/job/x", LocalDate.now().minusDays(9).toString(),
                "about", "workday:kcura/wd1/External_Career_Site", "", API + "/job/Illinois/Software-Engineer_26-0246", "");
        pages.put(API + "/job/Illinois/Software-Engineer_26-0246", record("Software Engineer", "2026-11-17", "LE0001 Relativity ODA LLC"));
        CareerSources.READ_DAYS.remove();
        assertFalse(CareerSources.detail(counted).isBlank());
        assertEquals("2026-11-17", CareerSources.READ_DAYS.get().get(counted.id()));
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put(counted.id(), CareerFind.json(counted.withText("")).put("posted", "2026-11-17").put("posted_note", "").put("first_seen", "2026-11-20"));
        CareerFind.merge(all, new HashMap<>(), List.of(counted), "Relativity", false, LocalDate.now().toString());
        assertEquals("2026-11-17", all.get(counted.id()).path("posted").asText(), "the record's day stands over the list's counted-back one");
        CareerSources.READ_DAYS.remove();
    }

    @Test void aBoardNamedByItsSiteTakesTheNameItsFirstRecordGives() {
        pages.put(API + "/job/Illinois/Software-Engineer_26-0246", record("Software Engineer", "2026-11-17", "LE0001 Relativity ODA LLC"));
        Found f = CareerSources.read(new Feed("workday", "kcura/wd1/External_Career_Site", "t"), "Kcura", List.of("Engineer"));
        assertTrue(f.openings().stream().allMatch(o -> o.company().equals("Relativity ODA LLC")), f.openings().stream().map(Opening::company).toList().toString());
        // its codes go by one rule: a code, a dash, the name
        assertEquals("CSG Systems US", CareerSystems.organisation("US05 - CSG Systems US", "csgi"));
        assertEquals("Royal Bank of Canada", CareerSystems.organisation("0000050007 Royal Bank of Canada", "rbc"));
        assertEquals("10x Genomics", CareerSystems.organisation("10x Genomics", "10xgenomics"), "the site's name holds it: a name");
        // a posting's legal entity in a country names its employer, the board's (0.8.5)
        assertEquals("Acme Devices", CareerSystems.organisation("Acme Devices Turkey Mikroelektronik Tasarim ve Gelistirme Limited Sirketi", "acmedevices"));
        assertEquals("Quillfeather", CareerSystems.organisation("Quillfeather UK Limited", "quillfeather"));
        assertEquals("Brightwave", CareerSystems.organisation("Brightwave, India Technology Services Pvt Ltd", "brightwave"), "without the comma after the name");
        assertEquals("Quillfeather", CareerSystems.organisation("0101 Quillfeather Australia Pty Limited", "quillfeather"), "a code, then the entity");
        assertEquals("Red Lantern", CareerSystems.organisation("Red Lantern Asia-Pacific PTE LTD", "redlantern"), "a region");
        assertEquals("Rockport Automation", CareerSystems.organisation("Rockport Automation (USA)", "rockportautomation"));
        assertEquals("Quillfeather Technologies, Inc.", CareerSystems.organisation("Quillfeather Technologies, Inc.", "quillfeather"), "no country after the name: as it is");
        assertEquals("Northern Bank of Canada", CareerSystems.organisation("Northern Bank of Canada", "nbc"), "words that do not spell the board's name: as they are");
        assertEquals("Air Norland Ltd", CareerSystems.organisation("Air Norland Ltd", "airnorland"), "a country in the name itself stays");
        // a board's name decoded from its address
        assertEquals("Local infusion", CareerSystems.nameOf("Local%20infusion"));
        assertEquals("Local infusion", CareerSources.nameFromHit(new CareerSources.Hit("Jobs", "https://jobs.ashbyhq.com/Local%20infusion", ""), new Feed("ashby", "Local%20infusion", "t")));
    }
}
