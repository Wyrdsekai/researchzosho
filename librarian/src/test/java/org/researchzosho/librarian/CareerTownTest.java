package org.researchzosho.librarian;

import org.researchzosho.files.JsonFiles;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.librarian.CareerCut.TownAt;
import org.researchzosho.librarian.CareerCut.Towns;
import org.researchzosho.librarian.CareerSources.Opening;
import org.researchzosho.librarian.profiles.CareerProfile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A town whose name is two countries' towns (0.8.5): the library took the more populous one whenever the person's words did not place it,
 * so a person in one country's town was given the other country's, its towns "near" and its country behind every judgement of place. It
 * now places the town in neither until something the person said or their record settles it, asks them once where they read the result,
 * and never stops or waits for the answer. Valdora is a made-up town; here it is in Chile (the larger) and in Spain.
 */
class CareerTownTest {
    static final ObjectMapper M = new ObjectMapper();
    static String answer = "{}";
    static final List<String> looked = new ArrayList<>();

    static final class StandIn implements Researcher.Drive {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String classify(ArrayNode m, int max) { return m.get(0).path("content").asText().startsWith("Turn what a person wants") ? answer : "{}"; }
    }

    static final String CHILE = "Chile, Maule, Chile", SPAIN = "Spain, Comarca Almedrina, Spain";

    /** Wikidata as a stand-in: Valdora in Chile and in Spain, the one the words name, else the larger, with the other as its namesake. */
    static Towns town(String city, List<String> within, int km) {
        looked.add(city + "/" + String.join("+", within));
        boolean spain = within.contains("Spain"), chile = within.contains("Chile");
        return switch (city) {
            case "Valdora" -> spain ? new Towns(SPAIN, List.of("Almedra", "Benicarlé"), 0, 0, "Maule, Chile", true)
                    : new Towns(CHILE, List.of("Quillarán", "Tenoya"), 0, 0, "Comarca Almedrina, Spain", chile);
            case "Marisco" -> new Towns("Peru, Ancash, Peru", List.of("Huarmeca"), 0, 0, "Sonora, Mexico", false);
            case "Lindmoor" -> new Towns("United Kingdom, England, United Kingdom", List.of("Ashby Vale"));
            default -> new Towns("", List.of());
        };
    }

    @BeforeEach void standIn() { Career.DRIVE = StandIn::new; CareerCut.NEAR = CareerTownTest::town; looked.clear(); }
    @AfterEach void back() { Career.DRIVE = Explain::drive; CareerCut.NEAR = (city, within, km) -> new Towns("", List.of()); answer = "{}"; CareerFind.JOB.remove(); }

    static String draft(String places, String remote, String remoteWhere) {
        return "{\"role_titles\": [\"Engineer\"], \"ownership_titles\": [], \"titles_not\": [], \"areas\": [], \"places\": [" + places + "], \"remote\": \"" + remote + "\", \"remote_where\": ["
                + remoteWhere + "], \"max_people\": 0, \"min_people\": 0, \"search_titles\": [\"Firmware Engineer\"], \"also_titles\": [], \"prefer_titles\": [], \"prefer_places\": []}";
    }

    static Career.Seeker seeker(LibraryStore store, String place, String record) throws Exception {
        Career.Seeker s = Career.provide(store, "I write firmware and want to keep writing it.", "Test Seeker", false).seeker();
        CareerCutTest.recordPlace(store, s, record);
        Career.setWant(store, s, "role", "decided", "Firmware Engineer");
        Career.setWant(store, s, "place", "decided", place);
        return s;
    }

    static ObjectNode opening(String id, String location) {
        return M.createObjectNode().put("id", id).put("company", "Quillfeather").put("title", "Firmware Engineer").put("location", location).put("remote", false).put("url", "https://example.org/jobs/" + id)
                .put("posted", "2026-11-20").put("source", "greenhouse:quillfeather").put("listed", "Quillfeather").put("first_seen", "2026-11-20").put("last_seen", "2026-11-27");
    }

    /** Four openings: in each country's Valdora, in a town near the larger and in a town near the other. */
    static void openings(LibraryStore store, Career.Seeker s) throws Exception {
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        for (String[] o : new String[][]{{"es", "Valdora, Spain"}, {"cl", "Valdora, Chile"}, {"near-es", "Almedra, Spain"}, {"near-cl", "Quillarán, Chile"}}) all.put(o[0], opening(o[0], o[1]));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
    }

    /** Each opening's group on the page (0 fits, 2 near miss), or why it is set aside. */
    static Map<String, String> judged(LibraryStore store, Career.Seeker s) throws Exception {
        CareerFind.View v = CareerFind.view(store, s);
        Map<String, String> out = new LinkedHashMap<>();
        for (CareerFind.Row r : v.passing()) out.put(r.opening().id(), "group " + CareerCut.group(v.cut(), r.opening()));
        for (CareerFind.Row r : v.aside()) out.put(r.opening().id(), r.verdict().why());
        return out;
    }

    static final String ASKED = "There is a Valdora in Chile and one in Spain. Which do you mean? Until you say, the search goes by the name alone and adds no towns near it.";

    @Test void aTownOfTwoCountriesNameThatNothingSettlesIsPlacedInNeither(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "Valdora, or remote", "");
        answer = draft("\"Valdora\"", "fine", "\"Chile\"");   // the model's remote country, which the person never wrote
        Cut c = CareerCut.make(store, s);
        TownAt at = c.townsAt().get("Valdora");
        assertTrue(at.unplaced() && at.where().isEmpty() && at.country().isEmpty(), at.toString());
        assertEquals(List.of("Maule, Chile", "Comarca Almedrina, Spain"), at.either(), "the larger first");
        assertEquals(List.of(), c.nearby(), "no towns near it");
        assertEquals(List.of(), c.remoteWhere(), "no country taken from it for remote work, and the model's own dropped");
        assertEquals("", CareerCut.withRemoteHome(store, s, c).remoteHome(), "nor as the person's own country");
        assertEquals("", CareerCut.remoteHome(c, "", x -> CHILE, ""), "whatever a kept look-up says of the name");
        assertTrue(CareerCut.summary(c).contains("in Valdora (by the name alone, Chile's or Spain's)"), CareerCut.summary(c));
        assertTrue(Files.readString(s.dir(store).resolve("log.jsonl")).contains("so the search goes by the name Valdora alone, with no towns near it, until you say which"));
        // the name finds postings in either country's town; the towns near the larger are no place of the person's
        openings(store, s);
        Map<String, String> j = judged(store, s);
        assertEquals("group 0", j.get("es")); assertEquals("group 0", j.get("cl"));
        assertEquals("it is not in a place you want", j.get("near-cl")); assertEquals("it is not in a place you want", j.get("near-es"));
        // the look-up kept: its town and its towns are no country's for the openings' own placing, nor for a remote person's country
        assertEquals("", CareerCut.keptWhere(store, "Valdora", 30));
        Map<String, String> known = CareerPlacing.known(store, s);
        assertFalse(known.containsKey("valdora") || known.containsKey("quillarán"), known.toString());
        // the record's town while no place is decided: no towns near it either, and no country from it
        Career.setWant(store, s, "place", "open", "");
        CareerCutTest.recordPlace(store, s, "Valdora");
        answer = draft("", "fine", "");
        Cut guessed = CareerCut.make(store, s);
        assertEquals("Valdora", guessed.guessedPlace());
        assertEquals(List.of(), guessed.nearby());
        assertEquals("", CareerCut.withRemoteHome(store, s, guessed).remoteHome());
    }

    @Test void whatThePersonSaidOrTheirRecordSettlesItInThisOrderWithNoQuestion(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        // their decided words name the other one's country, in their own language: it is looked up again with it
        Career.Seeker s = seeker(store, "Valdora, en España", "");
        answer = draft("\"Valdora\"", "no", "");
        Cut c = CareerCut.make(store, s);
        assertEquals(SPAIN, c.townsAt().get("Valdora").where());
        assertEquals("Maule, Chile", c.townsAt().get("Valdora").other());
        assertEquals(List.of("Almedra", "Benicarlé"), c.nearby());
        assertEquals("", CareerCut.townAsked(c, "/career"));
        // a region of one of them
        Career.setWant(store, s, "place", "decided", "Valdora, in Maule");
        assertEquals(CHILE, CareerCut.make(store, s).townsAt().get("Valdora").where());
        // the record's own place, when the decided words say nothing
        Career.setWant(store, s, "place", "decided", "Valdora");
        CareerCutTest.recordPlace(store, s, "Valdora, Chile");
        c = CareerCut.make(store, s);
        assertEquals(CHILE, c.townsAt().get("Valdora").where());
        assertEquals("Comarca Almedrina, Spain", c.townsAt().get("Valdora").other());
        // and when the look-up kept from then holds the other one, the record still says which
        CareerCutTest.recordPlace(store, s, "Valdora, Spain");
        assertEquals(SPAIN, CareerCut.make(store, s).townsAt().get("Valdora").where());
        // the country they named for remote work, in a filter they set
        CareerCutTest.recordPlace(store, s, "");
        Cut mine = CareerCut.set(store, s, Map.of("places", "Valdora", "remote", "fine", "remote_where", "España"));
        assertEquals(SPAIN, mine.townsAt().get("Valdora").where());
        // words that name both settle nothing
        Career.setWant(store, s, "place", "decided", "Valdora: Chile or Spain, I do not mind");
        assertTrue(CareerCut.make(store, s).townsAt().get("Valdora").unplaced());
        // the order: the first text that names one and not the other
        assertEquals(1, CareerCut.settles("Valdora", CHILE, "Comarca Almedrina, Spain", List.of("", "Chile", "Spain")));
        assertEquals(2, CareerCut.settles("Valdora", CHILE, "Comarca Almedrina, Spain", List.of("Chile and Spain", "Spanien", "Chile")));
        assertEquals(0, CareerCut.settles("Valdora", CHILE, "Comarca Almedrina, Spain", List.of("Valdora", "")));
        assertEquals(0, CareerCut.settles("Valdora", CHILE, "Maule, Chile", List.of("Chile")), "two towns in one country are no question of country");
    }

    @Test void theLookUpNotesTheOtherTownWhateverTheWordsSayAndWhetherTheySettledIt() {
        String settlements = "{\"results\":{\"bindings\":["
                + "{\"c\":{\"value\":\"http://www.wikidata.org/entity/Q901\"},\"cLabel\":{\"value\":\"Valdora\"},\"cpop\":{\"value\":\"900000\"},\"within\":{\"value\":\"Maule\"},\"countryLabel\":{\"value\":\"Chile\"},\"at\":{\"value\":\"Point(-71.6 -35.4)\"}},"
                + "{\"c\":{\"value\":\"http://www.wikidata.org/entity/Q902\"},\"cLabel\":{\"value\":\"Valdora\"},\"cpop\":{\"value\":\"400000\"},\"within\":{\"value\":\"Comarca Almedrina\"},\"countryLabel\":{\"value\":\"Spain\"},\"at\":{\"value\":\"Point(-0.4 39.5)\"}}]}}";
        String near = "{\"results\":{\"bindings\":[{\"tLabel\":{\"value\":\"Tenoya\"},\"pop\":{\"value\":\"20000\"},\"town\":{\"value\":\"true\"}}]}}";
        var was = CareerSources.RAW;
        var pace = CareerSources.POLITE_MS;
        CareerSources.reset(); CareerSources.POLITE_MS = 0;
        CareerSources.RAW = url -> url.contains("query.wikidata.org/sparql") ? (url.contains("EntitySearch") ? settlements : near) : null;
        try {
            Towns none = CareerCut.nearFromWikidata("Valdora", List.of(), 30);
            assertEquals(List.of("Maule, Chile", "Comarca Almedrina, Spain", "false"), List.of(none.where(), none.namesake(), String.valueOf(none.settled())), "the larger, the other, and nothing settled");
            Towns spain = CareerCut.nearFromWikidata("Valdora", List.of("Spain"), 30);
            assertEquals(List.of("Comarca Almedrina, Spain", "Maule, Chile", "true"), List.of(spain.where(), spain.namesake(), String.valueOf(spain.settled())), "the one the words name, the other kept for the judging");
        } finally { CareerSources.RAW = was; CareerSources.POLITE_MS = pace; CareerSources.reset(); }
    }

    @Test void aSearchThatFindsTheTownInItsMiddleEndsNormallyAndAsksInItsSummary(@TempDir Path tmp) throws Exception {
        CareerFindTest search = new CareerFindTest();
        search.standIns();
        try {
            LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
            Career.Seeker s = search.seeker(store, tmp);
            Career.setWant(store, s, "place", "decided", "Valdora");
            CareerCutTest.recordPlace(store, s, "");
            Researcher.Drive inner = search.new StandIn();
            Career.DRIVE = () -> new Researcher.Drive() {
                @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { return inner.chat(m, t, x, y); }
                @Override public int contextWindow() { return inner.contextWindow(); }
                @Override public String prose(ArrayNode m, int max) { return inner.prose(m, max); }
                @Override public String classify(ArrayNode m, int max) { return m.get(0).path("content").asText().startsWith("Turn what a person wants") ? draft("\"Valdora\"", "fine", "") : inner.classify(m, max); }
            };
            CountDownLatch found = new CountDownLatch(1);
            List<String> after = new ArrayList<>();
            CareerCut.NEAR = (city, within, km) -> { Towns t = town(city, within, km); if (city.equals("Valdora")) found.countDown(); return t; };
            String said = CareerFind.run(store, s, line -> { if (found.getCount() == 0) after.add(line); }, () -> false);
            assertEquals(0, found.getCount(), "the town was first looked up inside the run");
            assertTrue(after.stream().anyMatch(l -> l.startsWith("Reading the companies' openings")), "and the run went on past it: " + after);
            assertTrue(said.startsWith(ASKED + " To answer, type researchzosho career town Chile or researchzosho career town Spain. The search looked at "), said);
            assertFalse(said.contains("stopped"), said);
            assertTrue(CareerCut.kept(store, s).townsAt().get("Valdora").unplaced(), "the filter kept the town unplaced");
            // a run of the library's service: the answer is a button on the page its summary links to
            CareerFind.JOB.set("J-0007");
            String job = CareerFind.run(store, s, line -> { }, () -> false);
            assertTrue(job.startsWith(ASKED + " To answer, use the buttons at the top of the openings page. The search looked at "), job);
        } finally { search.back(); }
    }

    @Test void thePersonIsAskedWhereTheyReadTheResultWithOneStepToAnswer(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "Valdora", "");
        answer = draft("\"Valdora\"", "no", "");
        CareerCut.make(store, s);
        openings(store, s);
        CareerFind.saveCompanies(store, s, List.of(M.createObjectNode().put("name", "Quillfeather")));
        String page = CareerOpeningsPage.body(store, s, true);
        int top = page.indexOf(ASKED);
        assertTrue(top > 0 && top < page.indexOf("Searched "), "at the top of the openings page");
        assertTrue(page.contains("<input type=\"hidden\" name=\"op\" value=\"town\"><input type=\"hidden\" name=\"seeker\" value=\"" + s.slug() + "\"><input type=\"hidden\" name=\"town\" value=\"Valdora\">"
                + "<button name=\"country\" value=\"Chile\">The one in Chile</button> <button name=\"country\" value=\"Spain\">The one in Spain</button>"), page);
        assertFalse(CareerOpeningsPage.body(store, s, false).contains("name=\"country\""), "a reader sees the question and no button");
        assertTrue(CareerFind.text(store, s, "/career", 3).startsWith(ASKED + " To answer, type Chile or Spain.\n\nOpenings for"), "the chat: a word");
        assertTrue(new CareerProfile().chatReply(store, Patrons.Patron.PERSON, "web:x", "/career openings").startsWith(ASKED));
        ObjectNode a = M.createObjectNode(); a.putObject("patron").put("did", "person").put("name", "p").put("runtime", "cli");
        assertTrue(new LibraryProtocol(store).career(a.put("op", "cut").put("seeker", s.name()).put("how", "researchzosho career")).path("summary").asText()
                .contains(ASKED + " To answer, type researchzosho career town Chile or researchzosho career town Spain."), "the terminal: a command");
        // a word that names neither, or both, is not taken for an answer
        assertNull(CareerCut.answerByWord(store, "what about Peru"));
        assertNull(CareerCut.answerByWord(store, "Chile or Spain"));
        for (String line : List.of("wine from Spain", "Spain travel tips", "weather in Chile", "tell me about the companies in Spain that make firmware tools"))
            assertNull(new CareerProfile().chatReply(store, Patrons.Patron.PERSON, "web:x", line), "a line about a country is a question for the library: " + line);
        assertEquals(1, CareerCut.asked(CareerCut.kept(store, s)).size(), "and the question still waits");
        IllegalArgumentException wrong = assertThrows(IllegalArgumentException.class, () -> CareerCut.answerTown(store, s, "", "Peru"));
        assertEquals("Say Chile or Spain.", wrong.getMessage());
    }

    @Test void theAnswerTakesEffectAtOnceForWhatIsFoundAndIsNeverAskedAgain(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "Valdora", "");
        answer = draft("\"Valdora\"", "no", "");
        CareerCut.make(store, s);
        openings(store, s);
        // the button on the page, as the web app posts it: the page sorts again with the country known, and no search runs
        CareerProfile p = new CareerProfile();
        p.page(store, Patrons.Patron.PERSON, "/career/openings", "POST", Map.of(), Map.of("op", "town", "seeker", s.slug(), "town", "Valdora", "country", "Spain"));
        Map<String, String> j = judged(store, s);
        assertEquals("group 0", j.get("es"));
        assertEquals("it is not in a place you want", j.get("cl"), "the other country's town of the name is not the person's");
        assertEquals("group 2", j.get("near-es"), "elsewhere in Spain: a near miss, as for a person who wrote the country");
        assertEquals("it is not in a place you want", j.get("near-cl"));
        Cut c = CareerCut.kept(store, s);
        Cut remote = new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), c.places(), "fine", List.of(), c.preferTitles(), c.preferPlaces(), 0, 0, "library", c.at(), c.basis(),
                c.nearby(), c.nearKm(), c.searchTitles(), c.alsoTitles(), "", c.around(), c.townsAt()).homeForRemote("Spain");
        Opening away = CareerSources.opening("Quillfeather", "Firmware Engineer", "Valdora, Chile", true, "https://example.org/jobs/rm", "", "", "t", "", "", "");
        assertEquals("remote, but in Chile", CareerCut.judge(remote, away, List.of()).why());
        assertEquals(2, CareerCut.group(remote, away), "a remote job in the other town of the name is a near miss on the page too, never a fit");
        assertEquals(List.of("Valdora", "Spain"), c.places());
        assertEquals(List.of("Spain"), c.around());
        assertEquals("Spain", c.townsAt().get("Valdora").later());
        String later = "Valdora is taken as the one in Spain. The openings already found are sorted with it now. From your next search, the towns near it count too, and the search looks for openings in Valdora, Spain.";
        assertEquals(later + " To change it, type /career town Valdora, Chile.", CareerCut.townAsked(c, "/career"));
        assertTrue(CareerOpeningsPage.body(store, s, true).contains("<p class=\"notice\">" + later + " <form method=\"post\" action=\"/career/openings\" class=\"inline\">"
                + "<input type=\"hidden\" name=\"op\" value=\"town\"><input type=\"hidden\" name=\"seeker\" value=\"" + s.slug() + "\"><input type=\"hidden\" name=\"town\" value=\"Valdora\">"
                + "<button name=\"country\" value=\"Chile\">It is the one in Chile</button></form></p>"), "and on the page a button that changes it");
        assertFalse(CareerOpeningsPage.body(store, s, false).contains("name=\"country\""), "for those who may write");
        assertFalse(CareerOpeningsPage.body(store, s, true).contains("The one in Spain</button>"), "nothing is asked");
        assertEquals("Spain", JsonFiles.read(M, CareerCut.answersFile(store, s)).path("towns").path("Valdora").path("country").asText(), "kept with the person's answers");
        assertEquals(List.of("Valdora/"), looked, "nothing looked up yet");
        // the next search: the towns near it are looked up with the country, and nothing is asked
        Cut next = CareerCut.current(store, s);
        assertEquals("Valdora/Spain", looked.get(looked.size() - 1));
        assertEquals(List.of("Almedra", "Benicarlé"), next.nearby());
        assertEquals("", next.townsAt().get("Valdora").later());
        assertEquals("", CareerCut.townAsked(next, "/career"));
        assertEquals("group 0", judged(store, s).get("near-es"), "a town near it is the place now");
        assertEquals(List.of("Valdora", "Spain"), CareerFind.searchPlaces(next), "the search's own words name it");
        // what the person wants changes and the model makes the filter again: the answer holds, never asked again
        Career.setWant(store, s, "domain", "decided", "medical devices");
        Cut again = CareerCut.make(store, s);
        assertEquals(List.of("Valdora", "Spain"), again.places());
        assertEquals(SPAIN, again.townsAt().get("Valdora").where());
        assertEquals("", CareerCut.townAsked(again, "/career"));
        // a new town is asked about only when it too is two countries' name
        assertEquals("", CareerCut.townAsked(CareerCut.set(store, s, Map.of("places", "Lindmoor")), "/career"));
        assertTrue(CareerCut.townAsked(CareerCut.set(store, s, Map.of("places", "Marisco")), "/career").startsWith("There is a Marisco in Peru and one in Mexico. Which do you mean?"));
        assertEquals(List.of("Valdora", "Spain"), CareerCut.set(store, s, Map.of("places", "Valdora")).places(), "and the answer given stays given");
    }

    @Test void theChatTakesTheAnswerAloneAndTheTerminalACommand(@TempDir Path tmp) throws Exception {
        int n = 0;
        for (String word : List.of("Spain", "spain.", "España", "The one in Spain")) {   // the answer and nothing else, case and its end aside, in any of the languages, or its button's words
            LibraryStore store = new LibraryStore(tmp.resolve("word" + n++)); store.init();
            Career.Seeker s = seeker(store, "Valdora", "");
            answer = draft("\"Valdora\"", "no", "");
            CareerCut.make(store, s);
            String said = new CareerProfile().chatReply(store, Patrons.Patron.PERSON, "web:x", word);
            assertTrue(said != null && said.startsWith("Valdora is taken as the one in Spain.") && said.endsWith("To change it, type /career town Valdora, Chile."), word + ": " + said);
            assertEquals(List.of("Valdora", "Spain"), CareerCut.kept(store, s).places(), word);
            assertNull(CareerCut.answerByWord(store, "Chile"), word + ": nothing is asked any more, so a word is a word");
        }
        for (String how : List.of("chat", "terminal")) {
            LibraryStore store = new LibraryStore(tmp.resolve(how)); store.init();
            Career.Seeker s = seeker(store, "Valdora", "");
            answer = draft("\"Valdora\"", "no", "");
            CareerCut.make(store, s);
            String said;
            if (how.equals("chat")) said = new CareerProfile().chatReply(store, Patrons.Patron.PERSON, "web:x", "/career town Chile");
            else {
                ObjectNode a = M.createObjectNode(); a.putObject("patron").put("did", "person").put("name", "p").put("runtime", "cli");
                said = new LibraryProtocol(store).career(a.put("op", "town").put("seeker", s.name()).put("country", "Chile").put("how", "researchzosho career")).path("summary").asText();
            }
            assertTrue(said.startsWith("Valdora is taken as the one in Chile.") && said.endsWith(how.equals("chat") ? "To change it, type /career town Valdora, Spain."
                    : "To change it, type researchzosho career town Valdora, Spain."), how + ": " + said);
            assertEquals(List.of("Valdora", "Chile"), CareerCut.kept(store, s).places(), how);
        }
    }

    @Test void aWrongAnswerIsChangedWhereItWasGivenAndNothingIsAskedAgain(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "Valdora", "");
        answer = draft("\"Valdora\"", "no", "");
        CareerCut.make(store, s);
        openings(store, s);
        CareerProfile p = new CareerProfile();
        p.page(store, Patrons.Patron.PERSON, "/career/openings", "POST", Map.of(), Map.of("op", "town", "seeker", s.slug(), "town", "Valdora", "country", "Spain"));   // the wrong button
        assertTrue(CareerCut.townAsked(CareerCut.kept(store, s), "researchzosho career").endsWith("To change it, type researchzosho career town Valdora, Chile."));
        // the page's button beside what was taken
        p.page(store, Patrons.Patron.PERSON, "/career/openings", "POST", Map.of(), Map.of("op", "town", "seeker", s.slug(), "town", "Valdora", "country", "Chile"));
        assertEquals("Chile", JsonFiles.read(M, CareerCut.answersFile(store, s)).path("towns").path("Valdora").path("country").asText(), "the answer replaced");
        Cut c = CareerCut.kept(store, s);
        assertEquals(List.of("Valdora", "Chile"), c.places());
        assertEquals(List.of("Chile"), c.around());
        assertEquals(List.of("Maule, Chile", "Comarca Almedrina, Spain", "Chile"), List.of(c.townsAt().get("Valdora").where(), c.townsAt().get("Valdora").other(), c.townsAt().get("Valdora").later()));
        assertEquals(List.of(), CareerCut.asked(c), "no question comes back");
        Map<String, String> j = judged(store, s);
        assertEquals("group 0", j.get("cl")); assertEquals("group 2", j.get("near-cl"));
        assertEquals("it is not in a place you want", j.get("es")); assertEquals("it is not in a place you want", j.get("near-es"));
        assertTrue(CareerOpeningsPage.body(store, s, true).contains("<button name=\"country\" value=\"Spain\">It is the one in Spain</button>"), "and the way back is on the page");
        // after its next search, the chat's command: the towns near the one before go too
        assertEquals(List.of("Quillarán", "Tenoya"), CareerCut.current(store, s).nearby());
        String said = p.chatReply(store, Patrons.Patron.PERSON, "web:x", "/career town Valdora, Spain");
        assertTrue(said.startsWith("Valdora is taken as the one in Spain.") && said.endsWith("To change it, type /career town Valdora, Chile."), said);
        c = CareerCut.kept(store, s);
        assertEquals(List.of(List.of("Valdora", "Spain"), List.of("Spain"), List.of()), List.of(c.places(), c.around(), c.nearby()));
        assertEquals("group 0", judged(store, s).get("es"));
        // the same country again says so; with no town named and nothing asked there is nothing to say which of
        assertEquals("Valdora is the one in Spain already.", CareerCut.answerTown(store, s, "Valdora", "Spain"));
        assertEquals("There is no town to say which of: the filter has placed every town it holds.", assertThrows(IllegalArgumentException.class, () -> CareerCut.answerTown(store, s, "", "Chile")).getMessage());
        // a town the person's own words placed is changed where they said it, in their places
        LibraryStore words = new LibraryStore(tmp.resolve("words")); words.init();
        Career.Seeker w = seeker(words, "Valdora, en España", "");
        CareerCut.make(words, w);
        assertEquals("There is no town to say which of: the filter has placed every town it holds.", assertThrows(IllegalArgumentException.class, () -> CareerCut.answerTown(words, w, "Valdora", "Chile")).getMessage());
        // remote work the filter had taken to be in the country of the answer before goes with it
        Cut remote = new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), List.of("Valdora", "Spain"), "fine", List.of("Spain", "ES", "ESP"), List.of(), List.of(), 0, 0, "library", c.at(), c.basis(),
                List.of(), 0, c.searchTitles(), c.alsoTitles(), "", List.of("Spain"), Map.of("Valdora", new TownAt(SPAIN, "", List.of(), "Maule, Chile", "", "")));
        CareerCut.save(store, s, remote);
        CareerCut.answerTown(store, s, "Valdora", "Chile");
        assertEquals(List.of(), CareerCut.kept(store, s).remoteWhere());
    }

    @Test void aFilterMadeBeforeIsAskedAboutAtItsNextUseSayingItHadTakenTheLarger(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "Valdora", "");
        String basis = CareerCut.basis(store, s);
        String old = "{\"titles\":[\"Firmware\"],\"titles_also\":[],\"titles_not\":[],\"areas\":[],\"places\":[\"Valdora\"],\"remote\":\"no\",\"remote_where\":[],\"prefer_titles\":[],\"prefer_places\":[],"
                + "\"max_people\":0,\"min_people\":0,\"by\":\"library\",\"at\":\"2026-11-27\",\"basis\":\"" + basis + "\",\"nearby\":[\"Quillarán\",\"Tenoya\"],\"near_km\":30,\"near_lookup\":3,"
                + "\"search_titles\":[\"Firmware Engineer\"],\"also_titles\":[],\"place_guess\":\"\",\"around\":[],\"towns_at\":{\"Valdora\":{\"where\":\"" + CHILE + "\",\"namesake\":\"Comarca Almedrina, Spain\"}}}";
        Files.createDirectories(CareerCut.file(store, s).getParent());
        Files.writeString(CareerCut.file(store, s), old, StandardCharsets.UTF_8);   // the filter as the rule before this kept it: the larger, its towns near it
        openings(store, s);
        Cut c = CareerCut.kept(store, s);
        assertTrue(c.townsAt().get("Valdora").unplaced());
        assertEquals(List.of(), c.nearby(), "the larger's towns go");
        String had = "Your filter had taken Valdora to be the one in Chile, the larger of the two. " + ASKED;
        assertTrue(CareerCut.townAsked(c, "/career").startsWith(had), CareerCut.townAsked(c, "/career"));
        assertTrue(CareerOpeningsPage.body(store, s, true).contains(had));
        assertEquals("it is not in a place you want", judged(store, s).get("near-cl"), "a town near the larger is no longer the place");
        assertEquals(old, Files.readString(CareerCut.file(store, s), StandardCharsets.UTF_8), "a read writes nothing");
        // its next search places it again by the new rule, keeps what it had taken, and still asks
        Cut next = CareerCut.current(store, s);
        assertTrue(next.townsAt().get("Valdora").unplaced());
        assertTrue(CareerCut.townAsked(next, "/career").startsWith(had));
        assertEquals(CareerCut.NEAR_LOOKUP, JsonFiles.read(M, CareerCut.file(store, s)).path("near_lookup").asInt());
        // a filter of 0.8.4, which kept no places: its towns near the town are the larger's, so it had taken the larger
        String v084 = old.replaceFirst(",\"around\":\\[\\],\"towns_at\":\\{.*\\}\\}$", "}");
        assertFalse(v084.contains("towns_at"), v084);
        Files.writeString(CareerCut.file(store, s), v084, StandardCharsets.UTF_8);
        assertTrue(CareerCut.current(store, s).townsAt().get("Valdora").assumed().startsWith("Maule"), "said at its next search");
        // remote work had been taken to be in the larger's country: that goes too; and words that name one settle it with no question
        Files.writeString(CareerCut.file(store, s), old.replace("\"remote\":\"no\",\"remote_where\":[]", "\"remote\":\"fine\",\"remote_where\":[\"Chile\",\"CL\",\"CHL\"]"), StandardCharsets.UTF_8);
        assertEquals(List.of(), CareerCut.kept(store, s).remoteWhere());
        Career.setWant(store, s, "place", "decided", "Valdora, en España");
        Files.writeString(CareerCut.file(store, s), old, StandardCharsets.UTF_8);
        TownAt spain = CareerCut.kept(store, s).townsAt().get("Valdora");
        assertEquals(List.of("Comarca Almedrina, Spain", "", "Maule, Chile"), List.of(spain.where(), spain.later(), spain.other()), "their words, not an answer: " + spain);
        Career.setWant(store, s, "place", "decided", "Valdora");
        // the one town's towns near it go even when the look-up kept since holds other towns
        Path near = store.root().resolve("catalog").resolve("career-cache").resolve("near3-" + CareerSources.id("valdora|30") + ".json");
        Files.writeString(near, "{\"city\":\"Valdora\",\"km\":30,\"at\":\"" + LocalDate.now() + "\",\"where\":\"" + SPAIN + "\",\"namesake\":\"Maule, Chile\",\"settled\":true,\"towns\":[\"Benicarlé\"],\"decided\":[\"Spain\"]}", StandardCharsets.UTF_8);
        assertEquals(List.of(), CareerCut.kept(store, s).nearby());
        // a kept look-up from before the library noted another country's town is looked up again
        Files.writeString(near, "{\"city\":\"Valdora\",\"km\":30,\"at\":\"" + LocalDate.now() + "\",\"where\":\"" + CHILE + "\",\"towns\":[\"Quillarán\"],\"decided\":[]}", StandardCharsets.UTF_8);
        looked.clear();
        CareerCut.near(store, "Valdora", List.of(), List.of(), 30);
        assertEquals(List.of("Valdora/"), looked);
        // filters of every earlier shape read as they did, and nothing throws
        for (String towns : List.of("", ",\"towns_at\":{}", ",\"towns_at\":{\"Valdora\":{\"where\":\"" + CHILE + "\"}}", ",\"towns_at\":{\"Valdora\":{\"either\":[\"Maule, Chile\"]}}",
                ",\"towns_at\":[]", ",\"towns_at\":\"Valdora\"", ",\"towns_at\":{\"Valdora\":{\"namesake\":\"Comarca Almedrina, Spain\"}}")) {
            Files.writeString(CareerCut.file(store, s), "{\"titles\":[\"Firmware\"],\"places\":[\"Valdora\"],\"remote\":\"no\",\"by\":\"library\",\"basis\":\"" + basis + "\"" + towns + "}", StandardCharsets.UTF_8);
            Cut read = assertDoesNotThrow(() -> CareerCut.kept(store, s), towns);
            assertDoesNotThrow(() -> CareerFind.view(store, s), towns);
            assertDoesNotThrow(() -> CareerOpeningsPage.body(store, s, true), towns);
            assertNotNull(read, towns);
        }
    }
}
