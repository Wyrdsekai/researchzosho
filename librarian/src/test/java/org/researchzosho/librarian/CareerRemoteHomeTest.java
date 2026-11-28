package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.librarian.profiles.CareerProfile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Remote work with no place named for it (0.8.5): a person who wants remote work and said nowhere means remote work they can take, in
 * their own country. A posting remote in another country only is a near miss that says where, never a fit and never dropped; the person
 * is told what was taken and how to say anywhere; the search's own words do not change; a filter made before is judged so as it is.
 * Seen on a security engineer in Ohio who said "or remote": 11 of 70 openings shown as fits were remote in Mexico, Canada, Poland and
 * the rest of Europe.
 */
class CareerRemoteHomeTest {
    final CareerCut.Near near = CareerCut.NEAR;
    @BeforeEach void standIn() { CareerCut.NEAR = (city, within, km) -> { throw new IllegalStateException("nothing is looked up when openings are judged: " + city); }; }
    @AfterEach void back() { CareerCut.NEAR = near; }

    private static final ObjectMapper M = new ObjectMapper();

    private static ObjectNode opening(String id, String title, String location, boolean remote) {
        ObjectNode o = M.createObjectNode();
        o.put("id", id).put("company", "Quillfeather " + id).put("title", title).put("location", location).put("remote", remote).put("url", "https://example.org/jobs/" + id)
         .put("posted", "2026-11-20").put("source", "greenhouse").put("listed", "").put("first_seen", "2026-11-20").put("last_seen", "2026-11-20");
        return o;
    }

    /** A person in an Ohio town who takes on site or remote, with the openings of one search. */
    private static Career.Seeker ohio(LibraryStore store, String remote, List<String> places) throws Exception {
        Career.Seeker s = Career.provide(store, "I am a security engineer and I want to stay in security.", "Test Seeker", false).seeker();
        CareerCutTest.recordPlace(store, s, "Hilliard, Ohio");
        CareerCut.save(store, s, new Cut(List.of("Security"), List.of(), List.of(), List.of(), places, remote, List.of(), List.of(), List.of(), 0, 0, "library", "2026-11-27", "b",
                List.of(), 0, List.of("Security Engineer"), List.of(), "", List.of()));
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("pl", opening("pl", "Senior Security Engineer", "Remote - Poland", true));
        all.put("ch", opening("ch", "Security Engineer", "Pfäffikon SZ, Schweiz (remote)", true));
        all.put("eu", opening("eu", "Security Engineer", "Remote - EMEA", true));
        all.put("us", opening("us", "Security Engineer", "Remote - US: Select locations", true));
        all.put("na", opening("na", "Security Engineer", "Remote (United States | Canada)", true));
        all.put("am", opening("am", "Security Engineer", "Remote, North America", true));
        all.put("ca", opening("ca", "Security Engineer", "Campbell, CA", true));
        all.put("bare", opening("bare", "Security Engineer", "Remote", true));
        ObjectNode own = opening("own", "Security Engineer", "Remote", true); own.putArray("remote_countries").add("Poland");   // its own words name Poland for its remote work
        all.put("own", own);
        all.put("wa", opening("wa", "Security Engineer", "Warsaw, Poland", false));
        all.put("oh", opening("oh", "Security Engineer", "Hilliard, OH", false));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        return s;
    }

    private static CareerFind.Row row(CareerFind.View v, String id) { return v.passing().stream().filter(r -> r.opening().id().equals(id)).findFirst().orElse(null); }
    private static CareerFind.Row aside(CareerFind.View v, String id) { return v.aside().stream().filter(r -> r.opening().id().equals(id)).findFirst().orElse(null); }

    @Test void aRemotePostingInAnotherCountryIsANearMissThatSaysWhereAndTheRestAreJudgedAsBefore(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = ohio(store, "fine", List.of("Hilliard", "Ohio", "OH"));
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals("United States", v.cut().remoteHome(), "Ohio, a state the person decided, is in the United States");
        for (String[] x : new String[][]{{"pl", "remote, but in Poland"}, {"ch", "remote, but in Switzerland"}, {"eu", "remote, but in EMEA"}, {"own", "remote, but in Poland"}}) {
            CareerFind.Row r = row(v, x[0]);
            assertTrue(r != null, x[0] + " passes: a near miss, never dropped");
            assertEquals(2, CareerCut.group(v.cut(), r.opening()), x[0] + " is a near miss on the page");
            assertEquals(x[1], r.verdict().why(), x[0]);
        }
        for (String id : List.of("us", "na", "am", "ca", "bare", "oh")) {
            CareerFind.Row r = row(v, id);
            assertTrue(r != null && CareerCut.group(v.cut(), r.opening()) == 0 && r.verdict().why().isEmpty(), id + " fits, as before: the person's country, several with it, a region that holds it, a state's code, or no place at all");
        }
        assertEquals("it is not in a place you want", aside(v, "wa").verdict().why(), "an office abroad is set aside as before");
        String page = CareerOpeningsPage.body(store, s, true);
        assertTrue(page.contains("remote, but in Poland"), "the page says why on the line");
        assertTrue(CareerFind.line(row(v, "pl")).endsWith(" · remote, but in Poland"), "and so does the terminal's: " + CareerFind.line(row(v, "pl")));
        assertFalse(CareerFind.line(row(v, "us")).contains(" · "), CareerFind.line(row(v, "us")));
        assertTrue(page.contains("<p class=\"notice\">Remote: taken to mean in your own country (United States), since you named no place for it. To see remote jobs anywhere, write anywhere in &quot;Remote, based in any of&quot; below and save.</p>"), page);
        assertEquals(1, page.split("Remote: taken to mean", -1).length - 1, "said once");
        assertTrue(CareerCut.summary(v.cut()).contains("remote counts when in United States (remote in another country is a near miss)"), CareerCut.summary(v.cut()));
        CareerFind.saveCompanies(store, s, List.of(M.createObjectNode().put("name", "Quillfeather pl")));
        String listed = CareerFind.text(store, s, "researchzosho career", 3);
        assertTrue(listed.contains("Remote: taken to mean in your own country (United States), since you named no place for it. To see remote jobs anywhere: researchzosho career cut remote-where anywhere"), listed);
        assertEquals(1, listed.split("Remote: taken to mean", -1).length - 1, "said once");
        assertTrue(new CareerProfile().chatReply(store, Patrons.Patron.PERSON, "terminal", "/career cut").contains("To see remote jobs anywhere: /career cut remote-where anywhere"), "the chat's cut says it, with the chat's way");
        ObjectNode a = M.createObjectNode(); a.putObject("patron").put("did", "person").put("name", "p").put("runtime", "cli");
        assertTrue(new LibraryProtocol(store).career(a.put("op", "cut").put("seeker", s.name())).path("summary").asText().contains("To see remote jobs anywhere: researchzosho career cut remote-where anywhere"),
                "the terminal's career cut says it");
        // the search's own words: nothing of the country taken, as before
        Cut kept = CareerCut.kept(store, s);
        assertEquals("", kept.remoteHome(), "nothing is kept with the filter");
        assertFalse(Files.readString(CareerCut.file(store, s), StandardCharsets.UTF_8).contains("United States"));
        assertEquals(List.of(), CareerFind.remoteCountries(v.cut()), "the search names no country for remote work");
        assertEquals(List.of("Security Engineer job posting in Hilliard, Ohio", "Security Engineer job posting, fully remote"), CareerFind.exaQueries(v.cut(), List.of("Security Engineer"), 4));
        assertEquals(List.of("Hilliard", "Ohio", "Remote"), CareerFind.searchPlaces(v.cut()));
    }

    @Test void remoteOnlyFromTheRecordsPlaceIsANearMissAbroadToo(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = ohio(store, "only", List.of());
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals("United States", v.cut().remoteHome(), "the record's place, Hilliard, Ohio");
        CareerFind.Row pl = row(v, "pl");
        assertTrue(pl != null && pl.verdict().why().equals("remote, but in Poland") && CareerCut.group(v.cut(), pl.opening()) == 2, "remote only: a near miss abroad, not set aside");
        assertEquals(0, CareerCut.group(v.cut(), row(v, "us").opening()));
        assertEquals("it is not remote", aside(v, "oh").verdict().why(), "remote only keeps an office out, as before");
        assertEquals(List.of("Remote"), CareerFind.searchPlaces(v.cut()), "the search by site names no country");
    }

    @Test void anywhereFromThePersonOrTheModelIsAnywhere(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = ohio(store, "fine", List.of("Hilliard", "Ohio", "OH"));
        CareerCut.set(store, s, Map.of("remote_where", "anywhere"));   // the one step the note gives
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals("", v.cut().remoteHome());
        for (String id : List.of("pl", "ch", "eu", "us")) assertEquals(0, CareerCut.group(v.cut(), row(v, id).opening()), id + ": remote anywhere fits");
        assertTrue(row(v, "pl").verdict().why().isEmpty());
        assertTrue(CareerCut.summary(v.cut()).contains("remote counts wherever the posting says it is open"), CareerCut.summary(v.cut()));
        assertFalse(CareerOpeningsPage.body(store, s, true).contains("taken to mean"), "nothing was taken");
        assertEquals(List.of(), CareerFind.remoteCountries(v.cut()));
        // the model's word: "Worldwide" is never turned into the person's country
        Cut model = new Cut(List.of("Security"), List.of(), List.of(), List.of(), List.of("Hilliard", "Ohio", "OH"), "fine", List.of("Worldwide"), List.of(), List.of(), 0, 0, "library", "", "");
        assertEquals(List.of("Worldwide"), CareerCut.withRemoteCountry(store, s, model).remoteWhere());
        assertTrue(CareerCut.judge(model, CareerSources.opening("Kiln", "Security Engineer", "Remote - Poland", true, "https://example.org/k", "", "", "t", "", "", ""), List.of()).passes());
        for (String w : List.of("anywhere", "Worldwide", "any country", "weltweit", "partout", "n’importe où", "どこでも", "全球")) assertTrue(CareerCut.anywhere(List.of(w)), w);
        assertFalse(CareerCut.anywhere(List.of("anywhere in the US")), "a place with it is a place");
    }

    @Test void withNoCountryKnownRemoteCountsWhereverThePostingSaysAsBefore(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = ohio(store, "only", List.of());
        CareerCutTest.recordPlace(store, s, "");
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals("", v.cut().remoteHome());
        assertEquals(0, CareerCut.group(v.cut(), row(v, "pl").opening()));
        assertTrue(CareerCut.summary(v.cut()).contains("remote only, wherever the posting says it is open"), CareerCut.summary(v.cut()));
    }

    @Test void aFilterMadeByAnEarlierVersionIsJudgedSoAsItIsAndNothingIsWritten(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = ohio(store, "fine", List.of("Hilliard", "Ohio", "OH"));
        String old = "{\"titles\":[\"Security\"],\"titles_also\":[],\"titles_not\":[],\"areas\":[],\"places\":[\"Hilliard\",\"Ohio\",\"OH\"],\"remote\":\"fine\",\"remote_where\":[],"
                + "\"prefer_titles\":[],\"prefer_places\":[],\"max_people\":0,\"min_people\":0,\"by\":\"library\",\"at\":\"2026-11-26\",\"basis\":\"x\",\"nearby\":[],\"near_km\":0,\"near_lookup\":3,"
                + "\"search_titles\":[\"Security Engineer\"],\"also_titles\":[],\"place_guess\":\"\"}";   // the filter as 0.8.4 kept it: no towns placed, nothing of remote's country
        Files.writeString(CareerCut.file(store, s), old, StandardCharsets.UTF_8);
        CareerFind.View v = CareerFind.view(store, s);
        assertEquals("remote, but in Poland", row(v, "pl").verdict().why());
        assertEquals(2, CareerCut.group(v.cut(), row(v, "pl").opening()));
        CareerOpeningsPage.body(store, s, true);
        assertEquals(old, Files.readString(CareerCut.file(store, s), StandardCharsets.UTF_8), "nothing to do and nothing written");
        Files.delete(CareerCut.file(store, s));
        assertEquals(11, CareerFind.view(store, s).passing().size(), "a library with no filter yet: every opening, nothing thrown");
    }

    @Test void theCountryIsFoundWithoutALookUp(@TempDir Path tmp) throws Exception {
        Cut town = new Cut(List.of(), List.of(), List.of(), List.of(), List.of("Lyon"), "fine", List.of(), List.of(), List.of(), 0, 0, "library", "", "", List.of(), 0, List.of(), List.of(), "", List.of(),
                Map.of("Lyon", new CareerCut.TownAt("France, metropolitan France, Metropolis of Lyon, Auvergne-Rhône-Alpes, France", "")));
        Cut none = new Cut(List.of(), List.of(), List.of(), List.of(), List.of(), "only", List.of(), List.of(), List.of(), 0, 0, "library", "", "");
        Cut country = new Cut(List.of(), List.of(), List.of(), List.of(), List.of("Deutschland"), "fine", List.of(), List.of(), List.of(), 0, 0, "library", "", "");
        assertEquals("France", CareerCut.remoteHome(town, "", x -> "", ""), "the decided town, where the library placed it");
        assertEquals("Germany", CareerCut.remoteHome(country, "", x -> "", ""), "a country decided, in its own language");
        assertEquals("Australia", CareerCut.remoteHome(none, "Perth", x -> x.equals("Perth") ? "Australia, Western Australia, Australia" : "", ""), "the record's town, as a kept look-up placed it");
        assertEquals("United States", CareerCut.remoteHome(none, "Austin, Texas", x -> "", ""), "the record's own words");
        assertEquals("France", CareerCut.remoteHome(none, "Lyon, Frankreich", x -> "", ""), "the record's country in another language");
        assertEquals("United States", CareerCut.remoteHome(none, "New York City", x -> "", ""), "a state's name inside the record's place");
        assertEquals("Japan", CareerCut.remoteHome(none, "", x -> "", "Fully remote, from Japan"), "the person's decided words");
        assertEquals("", CareerCut.remoteHome(none, "Perth", x -> "", ""), "nothing known");
        // a kept look-up is read whatever its age, and nothing is asked
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path f = store.root().resolve("catalog").resolve("career-cache").resolve("near3-" + CareerSources.id("perth|30") + ".json");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{\"city\":\"Perth\",\"km\":30,\"at\":\"2025-01-01\",\"where\":\"Australia, Western Australia, Australia\",\"towns\":[]}", StandardCharsets.UTF_8);
        assertEquals("Australia, Western Australia, Australia", CareerCut.keptWhere(store, "Perth", 0, 30));
        assertEquals("", CareerCut.keptWhere(store, "Darwin", 30));
        Career.Seeker s = Career.provide(store, "I design posters.", "Test Seeker", false).seeker();
        CareerCutTest.recordPlace(store, s, "Perth");
        CareerCut.save(store, s, none);
        assertEquals("Australia", CareerFind.view(store, s).cut().remoteHome(), "the record's town as the kept look-up placed it, as the openings are judged");
    }

    @Test void whereARemotePostingSaysItsWorkIs() {
        assertEquals(List.of("Canada"), CareerCut.abroad("Remote - Canada: Select locations", "United States"));
        assertEquals(List.of("Mexico"), CareerCut.abroad("Remote - Mexico", "United States"));
        assertEquals(List.of("United Kingdom"), CareerCut.abroad("London, England (Remote)", "United States"), "a nation of the United Kingdom");
        assertEquals(List.of("Europe"), CareerCut.abroad("Remote - Europe", "United States"));
        assertEquals(List.of("Poland"), CareerCut.abroad("Remote (hires in Poland)", "United States"), "what the library added for a bare Remote counts");
        assertEquals(List.of(), CareerCut.abroad("Remote (hires in United States)", "United States"));
        assertEquals(List.of(), CareerCut.abroad("USA, California, Remote", "United States"), "a code of the country");
        assertEquals(List.of(), CareerCut.abroad("Remote, Georgia", "United States"), "beside the United States, Georgia is the state");
        assertEquals(List.of(), CareerCut.abroad("Remote - Puerto Rico", "United States"));
        assertEquals(List.of(), CareerCut.abroad("Toronto, ON", "Canada"));
        assertEquals(List.of(), CareerCut.abroad("Remote, CA", "Canada"), "its own code: Canada, not California");
        assertEquals(List.of(), CareerCut.abroad("Remote - Asia-Pacific", "Australia"), "a region that holds the country");
        assertEquals(List.of("Asia"), CareerCut.abroad("Remote - Asia", "Australia"));
        assertEquals(List.of(), CareerCut.abroad("Remote - EMEA", "Germany"));
        assertEquals(List.of(), CareerCut.abroad("Homeoffice, Deutschland", "Germany"));
        assertEquals(List.of(), CareerCut.abroad("Remote Cluj-Napoca", "United States"), "a town without its country names none: judged as before");
        assertEquals(List.of(), CareerCut.abroad("Remote - Poland", ""), "no country known");
    }
}
