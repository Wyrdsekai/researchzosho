package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One posting listed more than once on an employer's board is one row on the page (0.8.5), its places together. A board gives each
 * requisition and each place its own address, and openings are told apart by their address: a bench seeker's page showed one employer's
 * posting four times, word for word the same, posted on four days (2026-11-27). Different jobs under one title stay apart.
 */
class CareerRepeatsTest {
    final CareerCut.Near near = CareerCut.NEAR;
    @BeforeEach void standIn() { CareerCut.NEAR = (city, within, km) -> { throw new IllegalStateException("nothing is looked up when openings are judged: " + city); }; }
    @AfterEach void back() { CareerCut.NEAR = near; }

    private static final ObjectMapper M = new ObjectMapper();

    private static ObjectNode opening(String id, String company, String title, String location, boolean remote, String posted, String firstSeenAt) {
        ObjectNode o = M.createObjectNode();
        o.put("id", id).put("company", company).put("title", title).put("location", location).put("remote", remote).put("url", "https://example.org/jobs/" + id)
         .put("posted", posted).put("source", "greenhouse:" + company.toLowerCase()).put("listed", company).put("first_seen", posted).put("first_seen_at", firstSeenAt).put("last_seen", "2026-11-27");
        return o;
    }

    /** The words of a made-up posting: the same body, with the line a board changes for each listing. */
    private static String words(String job, String line) {
        return "Quillfeather builds the tools that keep small clinics' records safe, and we are hiring a " + job + " to join the team that guards them. "
                + "You will find the weak places in our services before anyone else does, write up what you find so that the engineers who own each "
                + "service can mend it, and help them check the mends hold. You have done this kind of work for three years or more, you read code "
                + "in two languages at least, and you explain a risk plainly to the people who must act on it. We work in small teams, we review each "
                + "other's work, and we keep our promises to the clinics that trust us. " + line;
    }

    /** A security engineer in Ohio who takes on-site work there or remote work, with one search's openings and their words. */
    private static Career.Seeker seeker(LibraryStore store, Map<String, ObjectNode> all, Map<String, String> texts) throws Exception {
        Career.Seeker s = Career.provide(store, "I am a security engineer and I want to stay in security.", "Test Seeker", false).seeker();
        CareerCutTest.recordPlace(store, s, "Hilliard, Ohio");
        CareerCut.save(store, s, new Cut(List.of("Security"), List.of(), List.of(), List.of(), List.of("Hilliard", "Ohio", "OH"), "fine", List.of(), List.of(), List.of(), 0, 0, "library", "2026-11-27", "b",
                List.of(), 0, List.of("Security Engineer"), List.of(), "", List.of()));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        CareerFind.saveTexts(store, s, texts);
        return s;
    }

    private static CareerFind.Row row(CareerFind.View v, String id) { return v.passing().stream().filter(r -> r.ids().contains(id)).findFirst().orElse(null); }

    @Test void onePostingListedMoreThanOnceIsOneRowWithItsPlacesTogetherAndDifferentJobsUnderOneTitleStayApart(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        Map<String, String> texts = new HashMap<>();
        String[] days = {"2026-11-20", "2026-11-03", "2026-10-22", "2026-10-12"};
        for (int i = 0; i < 4; i++) {   // one posting, four requisitions, word for word the same
            all.put("re" + i, opening("re" + i, "Quillfeather", "Security Engineer, Product", "Remote - US: Select locations", true, days[i], days[i] + "T10:00:00Z"));
            texts.put("re" + i, words("Security Engineer", "Requisition number " + (102113 - 20 * i) + "."));
        }
        all.get("re3").put("company", "Quillfeather, Inc.").put("title", "Security Engineer - Product");   // the board's employer named by its entity, the title punctuated otherwise
        all.put("mx", opening("mx", "Quillfeather", "Application Security Engineer", "Remote - Mexico", true, "2026-11-12", "2026-11-12T10:00:00Z"));   // first in the order, a near miss
        all.put("us", opening("us", "Quillfeather", "Application Security Engineer", "Remote - US: Select locations", true, "2026-11-12", "2026-11-12T10:00:00Z"));
        texts.put("us", words("Application Security Engineer", "US Zone 2 $193,500 to $261,900 USD; US Zone 3 $172,000 to $232,800 USD."));
        texts.put("mx", words("Application Security Engineer", ""));
        all.put("sre1", opening("sre1", "Lanternwick", "Security Engineer II", "Hilliard, OH", false, "2026-11-01", "2026-11-01T10:00:00Z"));   // two jobs under one title
        all.put("sre2", opening("sre2", "Lanternwick", "Security Engineer II", "Hilliard, OH", false, "2026-11-01", "2026-11-01T10:00:00Z"));
        texts.put("sre1", "Lanternwick's payments team needs an engineer to run its vulnerability reports, the dashboards for its executives, privileged access for its staff and the reports of incidents to the people who hold a stake in them.");
        texts.put("sre2", "As a level two engineer you will keep the availability, the scale and the speed of the bank's core systems, build the automation that deploys them and stand on call for the services you build.");
        all.put("nw1", opening("nw1", "Brindlemoor", "Security Engineer III", "Hilliard, OH", false, "2026-11-02", "2026-11-02T10:00:00Z"));   // no words kept: the same place is one row
        all.put("nw2", opening("nw2", "Brindlemoor", "Security Engineer III", "Hilliard, OH", false, "2026-11-05", "2026-11-05T10:00:00Z"));
        all.put("nw3", opening("nw3", "Brindlemoor", "Security Engineer III", "Columbus, OH", false, "2026-11-05", "2026-11-05T10:00:00Z"));   // another place, no words: apart
        all.put("off", opening("off", "Brindlemoor", "Office Manager", "Hilliard, OH", false, "2026-11-05", "2026-11-05T10:00:00Z"));   // set aside by its title
        all.put("np1", opening("np1", "Marrowgate", "Security Engineer", "", false, "2026-11-05", "2026-11-05T10:00:00Z"));   // no words and no place: nothing says they are one
        all.put("np2", opening("np2", "Marrowgate", "Security Engineer", "", false, "2026-11-04", "2026-11-04T10:00:00Z"));
        all.put("tw1", opening("tw1", "Thistlecombe", "Security Engineer", "Hilliard, OH; Dublin, OH", false, "2026-11-05", "2026-11-05T10:00:00Z"));   // the same places, in another order
        all.put("tw2", opening("tw2", "Thistlecombe", "Security Engineer", "Dublin, OH; Hilliard, OH", false, "2026-11-04", "2026-11-04T10:00:00Z"));
        Career.Seeker s = seeker(store, all, texts);

        CareerFind.View v = CareerFind.view(store, s);
        CareerFind.Row re = row(v, "re0");
        assertNotNull(re);
        assertEquals(List.of("re0", "re1", "re2", "re3"), re.ids(), "four listings of one posting are one row, the newest shown");
        assertEquals(1, v.passing().stream().filter(r -> r.opening().title().equals("Security Engineer, Product")).count());
        assertEquals("Remote - US: Select locations", CareerOpeningsPage.places(re), "the place is said once");
        assertEquals("listed 4 times with this title", CareerOpeningsPage.listedSaid(re));
        String line = CareerOpeningsPage.line(re, Map.of());
        for (int i = 1; i < 4; i++) assertTrue(line.contains("https://example.org/jobs/re" + i + "\" rel=\"noopener\">" + (i + 1) + "</a>"), "the other listings' addresses are on the row, by number: " + line);
        List<CareerFind.Row> forty = new ArrayList<>();
        for (int i = 0; i < 41; i++) forty.add(re.also().get(0));
        String long41 = CareerOpeningsPage.line(new CareerFind.Row(re.opening(), re.kept(), re.verdict(), re.rank(), re.reading(), re.reaction(), forty), Map.of());
        assertTrue(long41.contains("listed 42 times with this title") && long41.contains(">13</a> <details class=\"inline\"><summary>and 29 more</summary> <a "), "twelve listings linked on the line, the rest under and 29 more: " + long41);
        for (int i = 2; i <= 42; i++) assertTrue(long41.contains(">" + i + "</a>"), "every listing can be opened from the page, " + i + ": " + long41);
        assertTrue(long41.indexOf("</details>") > long41.indexOf(">42</a>"), long41);
        assertTrue(Pages.CSS.contains("details.inline,details.inline summary{display:inline"), "the rest open on the row's own line");
        assertTrue(CareerFind.line(re).contains("listed 4 times with this title"), CareerFind.line(re));

        CareerFind.Row app = row(v, "mx");
        assertNotNull(app);
        assertEquals("us", app.opening().id(), "the listing that fits is the row shown, the one in another country with it");
        assertEquals(0, CareerCut.group(v.cut(), app.opening()));
        assertEquals("Remote - US: Select locations; Remote - Mexico", CareerOpeningsPage.places(app), "one row, its places together");

        assertTrue(row(v, "sre1") != row(v, "sre2") && row(v, "sre1") != null && row(v, "sre2") != null, "two jobs under one title, their words unlike, stay two rows");
        assertTrue(row(v, "nw1") == row(v, "nw2") && row(v, "nw1") != null, "no words kept, the same title and place: one row");
        assertTrue(row(v, "nw3") != row(v, "nw1"), "no words kept and another place: its own row");
        assertTrue(row(v, "np1") != row(v, "np2") && row(v, "np1") != null && row(v, "np2") != null, "no words kept and no place given: two rows");
        assertTrue(row(v, "tw1") == row(v, "tw2") && row(v, "tw1") != null, "no words kept, the same places in another order: one row");
        assertEquals("Hilliard, OH; Dublin, OH", CareerOpeningsPage.places(row(v, "tw1")), "each place said once");

        assertEquals(9, v.passing().size(), "the rows: the posting, the application job, two jobs under one title, the third engineers' two rows, two with no place, one with two places");
        assertEquals(15, v.passingOpenings(), "what the filter let through still counts every listing");
        assertEquals(1, v.aside().size());
        assertEquals(" Of the 16 openings read, 1 has a title other than the ones you want.", CareerFind.whyNone(v), "the openings read count every listing");
        List<CareerFind.Row> many = new ArrayList<>();
        for (int i = 0; i < 796; i++) many.add(v.aside().get(0));
        CareerFind.View thin = new CareerFind.View(v.cut(), v.companies(), List.of(re), v.openings(), 0, Map.of(), "", many);
        assertEquals(List.of(4, 800), Arrays.stream(CareerFind.almostNoneThrough(thin)).boxed().toList(), "the filter let 4 of 800 through: one row of four listings");
        assertEquals(2, CareerWatch.arrivedRows(v, Set.of("re0", "us", "mx", "sre1")), "tonight's rows are the ones all of whose listings arrived (the application job, one of the two jobs): a posting listed again is not new");
    }

    @Test void aPastSearchAndTheWatchCountAPostingListedAgainAsTheSameOne(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        Map<String, String> texts = new HashMap<>();
        for (String[] x : new String[][]{{"a", "2026-10-12"}, {"b", "2026-11-20"}, {"c", "2026-11-26"}}) {
            all.put(x[0], opening(x[0], "Quillfeather", "Security Engineer, Product", "Remote - US: Select locations", true, x[1], x[1] + "T10:00:00Z"));
            texts.put(x[0], words("Security Engineer", ""));
        }
        Career.Seeker s = seeker(store, all, texts);
        Path runs = CareerFind.dir(store, s).resolve("runs");
        Files.createDirectories(runs);
        Files.writeString(runs.resolve("2026-11-21T100000.json"), "{\"at\":\"2026-11-21T10:00:00\",\"cut\":\"security\",\"companies\":[],\"passing\":[\"a\",\"b\"],\"read\":[]}");
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals(1, v.passing().size());
        String past = CareerOpeningsPage.pastSearch(store, s, v, "2026-11-21T100000", false);
        assertTrue(past.contains("<b>2 openings passed</b>") && past.contains("Of those, 2 still pass what you decided now. "), "both listings of then are in the one row now, none gone: " + past);
        Files.writeString(CareerFind.dir(store, s).resolve("readings.json"), "{\"a\":{\"at\":\"2026-11-21\",\"fits\":\"The title.\"}}");
        assertEquals("a", CareerFind.view(store, s).passing().get(0).opening().id(), "the listing the model read is the row shown, so it is not read again");
        Files.writeString(CareerFind.dir(store, s).resolve("reactions.json"), "{\"b\":{\"reaction\":\"like\",\"why\":\"\"}}");
        assertEquals("b", CareerFind.view(store, s).passing().get(0).opening().id(), "the listing the person reacted to is the row shown");
        Files.delete(CareerFind.dir(store, s).resolve("readings.json")); Files.delete(CareerFind.dir(store, s).resolve("reactions.json"));

        Files.writeString(CareerWatch.file(store, s), "{\"on\":true,\"looked_at\":\"2026-11-25T00:00:00Z\"}");
        assertEquals(List.of(), CareerWatch.fresh(store, s, v), "the listing that arrived on 2026-11-26 is the same posting as two older ones: nothing new");
        all.remove("a"); all.remove("b");
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        assertEquals(1, CareerWatch.fresh(store, s, CareerFind.view(store, s)).size(), "alone, it is new");
    }

    /** An office the employer names by its own name is judged by its town (0.8.5: fault 17's judging; its rule in CareerBoardNamesTest). */
    @Test void anOfficeNamedByItsEmployerIsJudgedByTheTownItStandsFor(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("a", opening("a", "Lanternwick", "Security Engineer II", "Hilliard, OH", false, "2026-11-20", "2026-11-20T10:00:00Z"));
        all.put("b", opening("b", "Lanternwick", "Security Engineer III", "Cleveland, OH", false, "2026-11-20", "2026-11-20T10:00:00Z"));
        all.put("c", opening("c", "Lanternwick", "Security Engineer IV", "Westgate Ops Hlrd Oh", false, "2026-11-20", "2026-11-20T10:00:00Z"));
        Career.Seeker s = seeker(store, all, new HashMap<>());
        assertEquals("Westgate Ops Hlrd Oh (Hilliard, OH)", row(CareerFind.view(store, s), "c").opening().location());
    }

    /**
     * The program's own sentences of the filter (0.8.5): a title searched for is said once, not again among the other titles of the same
     * work; remote work is said by the country it is open to, never "based in" the person's town; a town of the same name in another country
     * is said in the search's summary too. Seen on 2026-11-27: "Security Engineer or Security Architect, or of Information Security Engineer,
     * Information Security Architect, Security Engineer or Security Architect"; "remote only, based in Lyon, France, FR or FRA".
     */
    @Test void theFiltersSentenceSaysEachTitleOnceAndRemoteWorkByTheCountryItIsOpenTo(@TempDir Path tmp) throws Exception {
        Cut c = new Cut(List.of("Security"), List.of(), List.of(), List.of(), List.of(), "only", List.of("Lyon", "France", "FR", "FRA"), List.of(), List.of(), 0, 0, "library", "2026-11-27", "b",
                List.of(), 0, List.of("Security Engineer", "Security Architect"), List.of("Information Security Engineer", "Security Engineer", "security architect"), "", List.of(),
                Map.of("Valencia", new CareerCut.TownAt("", "", List.of("Carabobo, Venezuela", "Valencian Community, Spain"), "", "", "")));
        String said = CareerCut.summary(c);
        assertTrue(said.startsWith("titles that hold every word of Security Engineer or Security Architect, or of Information Security Engineer, in any order"), said);
        assertTrue(said.contains("remote only, open to people in France") && !said.contains("based in"), said);
        Cut fine = new Cut(List.of("Security"), List.of(), List.of(), List.of(), List.of(), "fine", List.of("UK", "GB"), List.of(), List.of(), 0, 0, "library", "2026-11-27", "b",
                List.of(), 0, List.of("Security Engineer"), List.of(), "", List.of(), Map.of());
        assertTrue(CareerCut.summary(fine).contains("remote counts when open to people in United Kingdom"), CareerCut.summary(fine));
        Cut town = new Cut(List.of("Security"), List.of(), List.of(), List.of(), List.of(), "only", List.of("Springfield"), List.of(), List.of(), 0, 0, "library", "2026-11-27", "b",
                List.of(), 0, List.of("Security Engineer"), List.of(), "", List.of(), Map.of());
        assertTrue(CareerCut.summary(town).contains("remote only, open to people in Springfield"), "no country named: the words as they are, " + CareerCut.summary(town));
        Cut code = new Cut(List.of("Security"), List.of(), List.of(), List.of(), List.of(), "only", List.of("AUS"), List.of(), List.of(), 0, 0, "library", "2026-11-27", "b",
                List.of(), 0, List.of("Security Engineer"), List.of(), "", List.of(), Map.of());
        assertTrue(CareerCut.summary(code).contains("remote only, open to people in Australia"), "a code of three letters: its country, " + CareerCut.summary(code));
        assertEquals("There is a Valencia in Venezuela and one in Spain. Which do you mean? Until you say, the search goes by the name alone and adds no towns near it. "
                + "To answer, type researchzosho career town Venezuela or researchzosho career town Spain.", CareerCut.townAsked(c, "researchzosho career"), "the search's summary asks it first (CareerTownTest)");
    }
}
