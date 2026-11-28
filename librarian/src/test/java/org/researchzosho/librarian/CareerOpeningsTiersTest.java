package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The openings page in tiers: the ones that match the role and the place open first, the near misses and the rest closed, what the decisions set aside closed with its reason, and a big board capped. */
class CareerOpeningsTiersTest {
    final CareerCut.Near near = CareerCut.NEAR;
    final long polite = CareerSources.POLITE_MS;

    /** No place is asked of Wikidata (the places near a city: none known here), and the sources keep no pace: nothing here reaches a site. */
    @BeforeEach void standIn() { CareerCut.NEAR = (city, within, km) -> new CareerCut.Towns("", List.of()); CareerSources.POLITE_MS = 0; }
    @AfterEach void back() { CareerCut.NEAR = near; CareerSources.POLITE_MS = polite; }

    private static final ObjectMapper M = new ObjectMapper();

    private static ObjectNode opening(String id, String company, String title, String location, boolean remote) {
        ObjectNode o = M.createObjectNode();
        o.put("id", id).put("company", company).put("title", title).put("location", location).put("remote", remote).put("url", "https://example.org/jobs/" + id)
         .put("posted", "2026-10-20").put("source", "greenhouse").put("listed", "").put("first_seen", "2026-10-31").put("last_seen", "2026-10-31");
        return o;
    }

    @Test void theOpeningsThatMatchTheRoleAndThePlaceComeFirstAndTheRestStayClosed(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = Career.provide(store, "I want to build hardware in Boston.", "Jane Doe", false).seeker();
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("o1", opening("o1", "Formlabs", "Staff Engineer, Hardware", "Somerville, MA", false));          // role and place
        all.put("o2", opening("o2", "Verkada", "Staff Engineer, Firmware", "San Mateo, CA", false));           // the role elsewhere
        all.put("o3", opening("o3", "Okta", "Account Executive", "Boston, MA", false));                         // the place, another role
        all.put("o4", opening("o4", "Okta", "Payroll Specialist", "Sydney, Australia", false));                 // neither
        for (int i = 0; i < 20; i++) all.put("b" + i, opening("b" + i, "Bigboard", "Sales Development Representative " + i, "Tokyo, Japan", false));   // a board of its own
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        CareerCut.set(store, s, Map.of("prefer_titles", "Engineer, Engineering", "prefer_places", "Boston, MA, Massachusetts"));   // guesses only: nothing decided
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals(24, v.passing().size(), "a guess never drops an opening"); assertTrue(v.aside().isEmpty());
        assertEquals(0, CareerCut.tier(v.cut(), v.passing().stream().filter(r -> r.opening().id().equals("o1")).findFirst().get().opening()));
        assertEquals(1, CareerCut.tier(v.cut(), CareerFind.of(all.get("o2")))); assertEquals(1, CareerCut.tier(v.cut(), CareerFind.of(all.get("o3")))); assertEquals(2, CareerCut.tier(v.cut(), CareerFind.of(all.get("o4"))));
        String page = CareerOpeningsPage.body(store, s, true);
        int fit = page.indexOf("<h2>Openings that fit</h2>"), near = page.indexOf("<summary><b>Near misses</b>"), rest = page.indexOf("<summary><b>The rest</b>");
        assertTrue(fit > 0 && near > fit && rest > near, page);
        assertTrue(page.contains("1 opening matches both the role and the place, as the library guesses them until you decide"), page);
        assertTrue(page.substring(fit, near).contains("<details open><summary>Formlabs <span class=\"k\">1</span></summary>") && page.substring(fit, near).contains("Staff Engineer, Hardware"), page.substring(fit, near));
        String nearly = page.substring(near, rest);
        assertTrue(nearly.contains("2 openings: the role elsewhere or remote, or the place with another role") && nearly.contains("<details><summary>Verkada") && nearly.contains("Account Executive") && !nearly.contains("Payroll"), nearly);
        String far = page.substring(rest);
        assertTrue(far.contains("21 openings: neither the role nor the place") && far.contains("Payroll Specialist") && far.contains("<li class=\"k\">and 15 more at Bigboard, on its hiring pages</li>"), far);
        assertEquals(5, far.split("Sales Development Representative", -1).length - 1, "a board of twenty shows its first five");
        assertTrue(page.contains("The role and the place are not decided yet, so the library sorted them by its guesses"), page);
        assertFalse(page.contains("Set aside by what you decided"));
        // the person decides the title: what no longer passes is set aside, closed, each with its reason
        CareerCut.set(store, s, Map.of("titles", "Engineer", "prefer_places", "Boston, MA, Massachusetts"));
        v = CareerFind.view(store, s);
        assertEquals(2, v.passing().size()); assertEquals(22, v.aside().size());
        page = CareerOpeningsPage.body(store, s, true);
        assertTrue(page.contains("<summary><b>Set aside by what you decided</b> <span class=\"k\">22</span></summary>") && page.contains("Payroll Specialist</a>, Okta") && page.contains("— its title has none of the words you want"), page);
        assertFalse(page.contains("not decided yet, so the library sorted them by its guesses"), page);
        assertTrue(page.contains("<b>2 openings fit</b> what you decided"), page);
    }

    @Test void whereThePersonWorksNowIsLeftOutUnlessTheyNameIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path json = tmp.resolve("profile.json"); Files.writeString(json, CareerTest.linkedin(), StandardCharsets.UTF_8);
        Career.Seeker s = Career.provide(store, json.toString(), "Jane Doe", true).seeker();   // the file's latest role runs to now
        List<String> now = Career.currentEmployers(store, s);
        assertEquals(1, now.size(), now.toString());
        String employer = now.get(0);
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("o1", opening("o1", employer, "Staff Engineer", "Boston, MA", false));
        all.put("o2", opening("o2", "Formlabs", "Staff Engineer", "Somerville, MA", false));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        CareerCut.set(store, s, Map.of("titles", "Engineer", "places", "Boston, MA, Massachusetts"));
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals(List.of("o2"), v.passing().stream().map(r -> r.opening().id()).toList(), "the current employer's opening is set aside");
        assertTrue(v.aside().get(0).verdict().why().contains("where you work now"), v.aside().get(0).verdict().why());
        // named by the person, it counts
        CareerSearch.addCompany(store, s, employer, "");
        v = CareerFind.view(store, s);
        assertEquals(2, v.passing().size(), "named by the person, it counts");
    }

    @Test void aSearchWithAChangeOfItsOwnIsJudgedByItsOwnCutOnItsPage(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = Career.provide(store, "I want to build hardware in Boston.", "Jane Doe", false).seeker();
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("o1", opening("o1", "Formlabs", "Staff Engineer, Hardware", "Somerville, MA", false));
        all.put("o2", opening("o2", "Granite State Robotics", "Staff Engineer", "Manchester, NH", false));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        CareerCut.set(store, s, Map.of("titles", "Engineer", "places", "Boston, MA, Massachusetts"));   // the standing cut: Massachusetts
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals(List.of("o1"), v.passing().stream().map(r -> r.opening().id()).toList()); assertEquals(1, v.aside().size());
        // the run of one search with New Hampshire added for that search only, recorded with its own cut
        CareerCut.Cut own = new CareerCut.Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of("Boston", "MA", "New Hampshire", "NH"), "", List.of(), List.of(), List.of(), 0, 0, "library", "2026-10-31", "this search");
        CareerFind.snapshot(store, s, CareerFind.view(store, s, own, null), own, "and New Hampshire as well");
        String stem = Files.list(CareerFind.dir(store, s).resolve("runs")).findFirst().orElseThrow().getFileName().toString().replaceFirst("\\.json$", "");
        String past = CareerOpeningsPage.body(store, s, true, stem);
        assertTrue(past.contains("<b>For that search only:</b> and New Hampshire as well.") && past.contains("<b>2 openings passed</b>") && past.contains("2 still pass that search's filter") && past.contains("the openings here are judged by that search's own filter.") && past.contains("Granite State Robotics"), past);
        assertFalse(past.contains("Set aside by what you decided"), past);
        String now = CareerOpeningsPage.body(store, s, true);
        assertTrue(now.contains("<b>1 opening fits</b> what you decided") && now.contains("Set aside by what you decided"), "the openings as they stand keep the standing cut: " + now);
        String person = CareerPage.body(store, s, true);
        assertTrue(person.contains("<td class=\"k\">and New Hampshire as well</td>"), "the Searches table says what that search changed: " + person);
    }

    /** A cut whose search looks for Machine Learning Engineer and whose model named Data Scientist and AI Engineer as other titles of the same work, in Perth or remote. */
    static CareerCut.Cut mlCut(String by) {
        return new CareerCut.Cut(List.of("Engineer", "ML"), List.of(), List.of("Junior", "Intern"), List.of(), List.of("Perth"), "fine", List.of(), List.of(), List.of(), 0, 0, by, "2026-11-27", "",
                List.of(), 0, List.of("Machine Learning Engineer", "ML Engineer"), List.of("Data Scientist", "AI Engineer"));
    }

    @Test void whatPassesOnlyByAnOtherTitleOfTheSameWorkIsAGroupOfItsOwnAfterTheFits(@TempDir Path tmp) throws Exception {
        // seeker 43 on 2026-11-27: of 50 openings that fit, 30 "no", 26 of them by the model's Data Scientist and AI Engineer (0.8.4)
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = Career.provide(store, "I am a machine learning engineer in Perth.", "Jane Doe", false).seeker();
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("o1", opening("o1", "Canva", "Senior Machine Learning Engineer", "Perth, WA", false));
        all.put("o2", opening("o2", "Entefy", "Data Scientist (Remote)", "Remote", true));
        all.put("o3", opening("o3", "Xero", "Senior Engineer - AI Enablement", "Perth, WA", false));
        all.put("o4", opening("o4", "Atlassian", "ML Engineer", "", false));
        all.put("o5", opening("o5", "Okta", "Account Executive", "Perth, WA", false));
        all.put("o6", opening("o6", "Northwind Money", "Product Engineer - AI Investing", "Perth, WA", false));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        CareerCut.save(store, s, mlCut("library"));
        CareerFind.View v = CareerFind.view(store, s);
        CareerCut.Cut c = v.cut();
        assertEquals(0, CareerCut.group(c, CareerFind.of(all.get("o1"))), "a title the search looks for, in the place");
        assertEquals(1, CareerCut.group(c, CareerFind.of(all.get("o2"))), "only by the model's Data Scientist");
        assertEquals(1, CareerCut.group(c, CareerFind.of(all.get("o3"))), "only by AI Engineer, its words in two parts of the title: kept, in the group");
        assertEquals("its title has the words of AI Engineer, but it is another job", CareerCut.judge(c, CareerFind.of(all.get("o6")), List.of()).why(),
                "a product engineer's title with AI as its team: a near miss, said so (0.8.5)");
        assertEquals(2, CareerCut.group(c, CareerFind.of(all.get("o6"))));
        assertEquals(2, CareerCut.group(c, CareerFind.of(all.get("o4"))), "no place given: a near miss");
        assertEquals(0, CareerCut.tier(c, CareerFind.of(all.get("o2"))), "the tiers as before: the group is the page's");
        String page = CareerOpeningsPage.body(store, s, true);
        int fit = page.indexOf("<h2>Openings that fit</h2>"), same = page.indexOf("<summary><b>Other titles of the same work</b>"), near = page.indexOf("<summary><b>Near misses</b>");
        assertTrue(fit > 0 && same > fit && near > same, page);
        String group = page.substring(same, near);
        assertTrue(group.contains("Data Scientist (Remote)") && group.contains("Senior Engineer - AI Enablement") && !group.contains("Senior Machine Learning Engineer") && !group.contains("Product Engineer - AI Investing"), group);
        assertTrue(page.substring(near).contains("Product Engineer - AI Investing") && page.substring(near).contains("its title has the words of AI Engineer, but it is another job"),
                "among the near misses, with the reason");
        assertTrue(group.contains("These carry one of the other titles the library takes for the same work (Data Scientist, AI Engineer), not a title you search for. The library guessed these titles; "
                + "to drop one, take it out of the other titles of the same work in the form below."), group);
        assertTrue(page.substring(fit, same).contains("1 opening matches both the role and the place"), page.substring(fit, same));
        String said = CareerFind.summary(v, 5, 0, 0, 0);
        assertTrue(said.contains("1 opening fits what you decided, at 1 employer. 2 more carry another title of the same work (Data Scientist, AI Engineer), the library's guess at the titles of your work."), said);
        // the person's own other titles: said as theirs
        CareerCut.save(store, s, mlCut("you"));
        assertTrue(CareerOpeningsPage.body(store, s, true).contains("These carry one of the other titles of the same work in your filter (Data Scientist, AI Engineer), not a title you search for."));
        // the library reads the person's own titles first
        CareerCut.Verdict ok = CareerCut.judge(c, CareerFind.of(all.get("o1")), List.of());
        assertTrue(CareerCut.rank(c, CareerFind.of(all.get("o1")), ok, Set.of(), Set.of(), LocalDate.of(2026, 11, 27)) > CareerCut.rank(c, CareerFind.of(all.get("o2")), ok, Set.of(), Set.of(), LocalDate.of(2026, 11, 27)));
    }
}
