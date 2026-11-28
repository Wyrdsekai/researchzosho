package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Cut;
import org.researchzosho.librarian.CareerCut.PlaceKind;
import org.researchzosho.librarian.CareerCut.Placed;
import org.researchzosho.librarian.CareerSources.Opening;
import org.researchzosho.librarian.profiles.CareerProfile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The cut's places told apart as town, state or country without the model (0.8.5): every state and country of a cut was looked up as a
 * town ("Ontario" gave Ontario, Oregon; "Texas" a Mexican town, and with it Mexico as the country remote work must be based in), and a
 * state beside its town let every opening in the state through.
 */
class CareerPlacesTest {
    static final ObjectMapper M = new ObjectMapper();
    static String answer = "{}";
    static final List<String> looked = new ArrayList<>();

    static final class StandIn implements Researcher.Drive {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String y) { throw new UnsupportedOperationException(); }
        @Override public int contextWindow() { return 32_000; }
        @Override public String classify(ArrayNode m, int max) { return m.get(0).path("content").asText().startsWith("Turn what a person wants") ? answer : "{}"; }
    }

    /** Wikidata as a stand-in: where each name's settlement is, the way the real look-up finds a town of any name. */
    static CareerCut.Towns town(String city, List<String> within, int km) {
        looked.add(city);
        return switch (city) {
            case "Austin" -> new CareerCut.Towns("United States, Texas, Travis County, United States", List.of("Round Rock", "Cedar Park"));
            case "Toronto" -> new CareerCut.Towns("Canada, Ontario, Canada", List.of("Mississauga"));
            case "Ontario" -> new CareerCut.Towns("United States, Oregon, Malheur County, United States", List.of("Payette"));
            case "Texas" -> new CareerCut.Towns("Mexico, Hidalgo, Atotonilco de Tula Municipality, Mexico", List.of("Tula de Allende"));
            case "Deutschland" -> new CareerCut.Towns("Austria, Styria, Deutschlandsberg District, Austria", List.of("Leibnitz"));
            case "Valencia" -> within.contains("Spain") ? new CareerCut.Towns("Spain, Valencian Community, Valencia, Province of Valencia, Spain", List.of("Paterna"), 0, 0, "")
                    : new CareerCut.Towns("Venezuela, Carabobo, Venezuela", List.of("Guacara", "Tocuyito"), 0, 0, "Valencian Community, Spain");
            default -> new CareerCut.Towns("", List.of());
        };
    }

    @BeforeEach void standIn() { Career.DRIVE = StandIn::new; CareerCut.NEAR = CareerPlacesTest::town; looked.clear(); }
    @AfterEach void back() { Career.DRIVE = Explain::drive; CareerCut.NEAR = CareerCut::nearFromWikidata; answer = "{}"; }

    static String draft(String places, String remote, String remoteWhere, String searchTitles) {
        return "{\"role_titles\": [\"Engineer\"], \"ownership_titles\": [], \"titles_not\": [], \"areas\": [], \"places\": [" + places + "], \"remote\": \"" + remote + "\", \"remote_where\": ["
                + remoteWhere + "], \"max_people\": 0, \"min_people\": 0, \"search_titles\": [" + searchTitles + "], \"also_titles\": [], \"prefer_titles\": [], \"prefer_places\": []}";
    }

    static Opening at(String place, boolean remote) { return CareerSources.opening("Co", "Machine Learning Engineer", place, remote, "https://co.example/" + place.hashCode(), "", "", "t", "", "", ""); }

    @Test void aPlaceIsATownAStateOrACountryWithoutTheModel() {
        List<String> austin = List.of("Austin", "Texas", "TX");
        assertEquals(new Placed(PlaceKind.TOWN, ""), CareerCut.placeOf("Austin", austin));
        assertEquals(new Placed(PlaceKind.STATE, "United States"), CareerCut.placeOf("Texas", austin));
        assertEquals(new Placed(PlaceKind.STATE, "United States"), CareerCut.placeOf("TX", austin));
        assertEquals(new Placed(PlaceKind.STATE, "Canada"), CareerCut.placeOf("ON", List.of("Toronto", "Ontario", "ON")));
        assertEquals(new Placed(PlaceKind.COUNTRY, "Germany"), CareerCut.placeOf("Deutschland", List.of("Deutschland")), "a country by its name in the person's language");
        assertEquals(new Placed(PlaceKind.COUNTRY, "Spain"), CareerCut.placeOf("España", List.of("Valencia", "España")));
        assertEquals(new Placed(PlaceKind.COUNTRY, "Australia"), CareerCut.placeOf("AU", List.of("Perth", "Australia", "AU")));
        assertEquals(new Placed(PlaceKind.STATE, "Australia"), CareerCut.placeOf("WA", List.of("Perth", "WA", "Western Australia")), "WA beside Western Australia is no Washington");
        assertEquals(new Placed(PlaceKind.STATE, "United States"), CareerCut.placeOf("CA", List.of("San Jose", "California", "CA")));
        assertEquals(new Placed(PlaceKind.COUNTRY, "Canada"), CareerCut.placeOf("CA", List.of("Canada", "CA")));
        assertEquals(new Placed(PlaceKind.STATE, ""), CareerCut.placeOf("CA", List.of("San Jose", "CA")), "California or Canada: the library does not say");
        assertEquals(new Placed(PlaceKind.COUNTRY, "United Kingdom"), CareerCut.placeOf("UK", List.of("UK")));
        assertEquals(new Placed(PlaceKind.COUNTRY, "Georgia"), CareerCut.placeOf("Georgia", List.of("Tbilisi", "Georgia")));
        assertEquals(new Placed(PlaceKind.STATE, "United States"), CareerCut.placeOf("Georgia", List.of("Atlanta", "Georgia", "United States")));
        // the board's places the reader of where an employer hires takes now
        assertEquals("United States", CareerCut.countryOf("WI-Wausau 2nd Avenue"));
        assertEquals("United States", CareerCut.countryOf("Washington DC"));
        assertEquals("United States", CareerCut.countryOf("New York City"));
        assertEquals("United States", CareerCut.countryOf("San Juan, Puerto Rico"), "a territory of the United States is in it");
        List<String> board = new ArrayList<>(List.of("Georgia", "Remote - Puerto Rico", "Toronto, Canada"));
        for (int i = 0; i < 16; i++) board.add("Austin, TX");
        assertEquals("United States", CareerCut.hiresIn(board), "Georgia beside the United States is the state: 18 of 19, where 17 of 19 is short of nine in ten");
    }

    @Test void onlyTownsAreLookedUpAndAStateOrCountryGivesItsCountry(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.setWant(store, s, "place", "decided", "Anywhere within an hour of Toronto, Ontario");
        answer = draft("\"Toronto\", \"Ontario\", \"ON\"", "", "", "\"Paralegal\"");
        Cut c = CareerCut.make(store, s);
        assertEquals(List.of("Toronto"), looked, "Ontario is a province, never Ontario, Oregon");
        assertEquals(List.of("Mississauga"), c.nearby());
        looked.clear();
        Career.setWant(store, s, "place", "decided", "Deutschland");
        answer = draft("\"Deutschland\", \"Germany\"", "fine", "\"Deutschland\", \"Austria\", \"AT\", \"AUT\"", "\"HR Manager\", \"HR-Managerin\", \"HR Managerin\"");
        c = CareerCut.make(store, s);
        assertEquals(List.of(), looked, "a country is no town: no towns of Styria");
        assertEquals(List.of(), c.nearby());
        assertTrue(c.remoteWhere().contains("Germany") && !c.remoteWhere().contains("Austria"), "the country is Germany: " + c.remoteWhere());
        assertEquals(List.of("HR Manager", "HR-Managerin"), c.searchTitles(), "one title written with a hyphen and without is one");
        // remote from a state: the state's country, not where a town of the state's name is
        looked.clear();
        Career.setWant(store, s, "place", "open", "");
        Career.setWant(store, s, "remote", "decided", "It has to be fully remote, working from Texas");
        answer = draft("\"Texas\", \"TX\"", "only", "\"Mexico\", \"MX\", \"MEX\"", "\"Machine Learning Engineer\"");
        c = CareerCut.make(store, s);
        assertEquals(List.of(), looked);
        assertTrue(c.remoteWhere().contains("United States") && !c.remoteWhere().contains("Mexico"), c.remoteWhere().toString());
        assertTrue(CareerCut.judge(c, at("Remote, United States", true), List.of()).passes(), "remote in the United States");
        assertFalse(CareerCut.judge(c, at("Remote, Mexico", true), List.of()).passes(), "remote in Mexico");
    }

    @Test void aStateBesideItsTownIsWhereTheTownIsNotAPlaceOfItsOwn(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.setWant(store, s, "place", "decided", "Austin, Texas");
        Career.setWant(store, s, "remote", "decided", "No, I want to work on site");
        answer = draft("\"Austin\", \"Texas\", \"TX\"", "no", "", "\"Machine Learning Engineer\"");
        Cut c = CareerCut.make(store, s);
        assertEquals(List.of("Texas", "TX"), c.around());
        assertEquals(List.of("Austin"), c.ownPlaces());
        for (String p : List.of("Austin, TX", "Round Rock, Texas")) { assertTrue(CareerCut.judge(c, at(p, false), List.of()).passes(), p); assertEquals(0, CareerCut.group(c, at(p, false)), p); }
        assertTrue(Files.readString(s.dir(store).resolve("log.jsonl")).contains("Texas is where Austin is, not a place of its own"));
        assertEquals(c, CareerCut.kept(store, s), "kept with the cut");
        assertEquals(c, CareerCut.fromJson(CareerCut.json(c)));
        assertAroundAsChosen(c);
        assertEquals(List.of(), CareerCut.set(store, s, Map.of("places", "Austin; Texas")).around(), "a place list the person sets is all their own");
        // the person's words make the state a place of its own
        Career.setWant(store, s, "place", "decided", "Austin, or anywhere in Texas");
        c = CareerCut.make(store, s);
        assertEquals(List.of(), c.around());
        assertEquals(0, CareerCut.group(c, at("Houston, TX", false)), "anywhere in Texas: Houston is the place");
    }

    /** Where an opening elsewhere in the state lands, as chosen on the saved runs: a near miss, also when the state is a preferred place. */
    static void assertAroundAsChosen(Cut c) {
        Opening houston = at("Houston, TX", false);
        assertTrue(CareerCut.judge(c, houston, List.of()).passes(), "elsewhere in Texas: a near miss");
        assertEquals(2, CareerCut.group(c, houston));
        Cut preferring = new Cut(c.titles(), c.titlesAlso(), c.titlesNot(), c.areas(), c.places(), c.remote(), c.remoteWhere(), c.preferTitles(), List.of("Texas", "TX"), c.maxPeople(),
                c.minPeople(), c.by(), c.at(), c.basis(), c.nearby(), c.nearKm(), c.searchTitles(), c.alsoTitles(), c.placeGuess(), c.around());
        assertEquals(2, CareerCut.group(preferring, houston), "a preferred state around the town is no fit either");
    }

    @Test void ofTwoTownsOfOneNameTheOneWhereThePersonSaysComesFirst() {
        // Spain's Valencia is "City of Valencia" in Wikidata, and Venezuela's Valencia has more people
        List<CareerCut.Candidate> cs = List.of(new CareerCut.Candidate("Q54880", "Valencia", 1_484_430, "Venezuela; Carabobo; Venezuela"),
                new CareerCut.Candidate("Q24017120", "City of Valencia", 769_128, "Spain; Valencian Community; Province of Valencia; Spain"),
                new CareerCut.Candidate("Q2158", "Valencia", 223_620, "Philippines; Bukidnon; Philippines"));
        assertEquals("Q24017120", CareerCut.choose(cs, "Valencia", List.of("Spain", "España")).item());
        assertEquals("Q54880", CareerCut.choose(cs, "Valencia", List.of()).item(), "with nothing said, the most populous of the very name");
        assertEquals("Q2158", CareerCut.choose(cs, "Valencia", List.of("Philippines")).item(), "the very name first where it lies where they said");
    }

    @Test void theSummarySaysWhereTheLibraryTookTheTownToBeAndAnotherOfTheName(@TempDir Path tmp) throws Exception {
        // seeker 33 decided "Valencia" and was given Venezuela's, said nowhere but in one log line (0.8.5)
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = CareerInterviewTest.seeker(store, tmp);
        Career.setWant(store, s, "place", "decided", "Valencia");
        answer = draft("\"Valencia\"", "no", "", "\"Firmware Engineer\"");
        Cut c = CareerCut.make(store, s);   // placed in neither country, and asked which (0.8.5; CareerTownTest holds the rest)
        assertTrue(CareerCut.summary(c).contains("in Valencia (by the name alone, Venezuela's or Spain's)") && c.nearby().isEmpty(), CareerCut.summary(c));
        String asked = "There is a Valencia in Venezuela and one in Spain. Which do you mean?";
        assertTrue(CareerCut.townAsked(c, "/career").startsWith(asked), CareerCut.townAsked(c, "/career"));
        assertEquals(c, CareerCut.kept(store, s), "kept with the cut");
        assertTrue(new CareerProfile().chatReply(store, Patrons.Patron.PERSON, "terminal", "/career cut").contains(asked), "the chat's cut says it too");
        ObjectNode a = M.createObjectNode(); a.putObject("patron").put("did", "person").put("name", "p").put("runtime", "cli");
        assertTrue(new LibraryProtocol(store).career(a.put("op", "cut").put("seeker", s.name())).path("summary").asText().contains(asked), "the library tool's cut says it too");
        CareerFind.saveCompanies(store, s, List.of(M.createObjectNode().put("name", "Acme")));
        String listed = CareerFind.text(store, s, "/career", 3);
        assertTrue(listed.startsWith(asked) && listed.contains("in Valencia (by the name alone, Venezuela's or Spain's)"), "and the openings as the chat lists them: " + listed);
        // the person says which in their own words: the Spanish one, and nothing more to ask
        Career.setWant(store, s, "place", "decided", "Valencia, Spain");
        answer = draft("\"Valencia\", \"Spain\"", "no", "", "\"Firmware Engineer\"");
        c = CareerCut.make(store, s);
        assertTrue(CareerCut.summary(c).contains("in Valencia (Valencian Community, Spain) or Spain, or one of 1 towns within 30 km"), CareerCut.summary(c));
        assertEquals("", CareerCut.townAsked(c, "/career"));
        // where a town lies, said short
        assertEquals("Texas, United States", CareerCut.placedAt("Austin", "United States, Texas, Travis County, United States"));
        assertEquals("Auvergne-Rhône-Alpes, France", CareerCut.placedAt("Lyon", "France, metropolitan France, Metropolis of Lyon, Auvergne-Rhône-Alpes, France"));
        assertEquals("", CareerCut.placedAt("Springfield", ""));
    }

    @Test void anotherTownOfTheNameIsOneInAnotherCountryWithAThirdOfThePeople() {
        CareerCut.Candidate venezuela = new CareerCut.Candidate("Q54880", "Valencia", 1_484_430, "Venezuela; Carabobo; Venezuela"),
                spain = new CareerCut.Candidate("Q24017120", "City of Valencia", 769_128, "Spain; Valencian Community; Valencia; Province of Valencia; Spain"),
                philippines = new CareerCut.Candidate("Q2158", "Valencia", 223_620, "Philippines; Bukidnon; Philippines");
        assertEquals("Valencian Community, Spain", CareerCut.namesake(List.of(venezuela, spain, philippines), venezuela, "Valencia", List.of()));
        assertEquals("", CareerCut.namesake(List.of(venezuela, philippines), venezuela, "Valencia", List.of()), "a seventh of the people is no rival");
        assertEquals("", CareerCut.namesake(List.of(venezuela, spain), spain, "Valencia", List.of("Spain")), "the person named its country");
        CareerCut.Candidate missouri = new CareerCut.Candidate("Q28515", "Springfield", 169_176, "United States; Missouri; Greene County; United States"),
                illinois = new CareerCut.Candidate("Q28515x", "Springfield", 114_394, "United States; Illinois; Sangamon County; United States");
        assertEquals("", CareerCut.namesake(List.of(missouri, illinois), missouri, "Springfield", List.of()), "another of the name in the same country: a state beside it says which");
    }

    @Test void theCountryRemoteWorkIsBasedInStandsOnTheSameReading() {
        // seeker 90's cut: a state code was taken for a country, and the remote query named "TX"
        Cut c = new Cut(List.of("Analyst"), List.of(), List.of(), List.of(), List.of("Austin", "Texas", "TX"), "only", List.of("Austin", "Texas", "TX"), List.of(), List.of(), 0, 0, "library",
                "2026-11-27", "", List.of(), 0, List.of("Data Analyst"), List.of());
        assertEquals(List.of("United States"), CareerFind.remoteCountries(c));
        Cut australia = new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), List.of("Perth", "Australia", "AU"), "only", List.of("Australia", "AU", "AUS"), List.of(), List.of(), 0, 0,
                "library", "2026-11-27", "", List.of(), 0, List.of("Machine Learning Engineer"), List.of());
        assertEquals(List.of("Australia", "AU"), CareerFind.remoteCountries(australia), "a country as the cut writes it, as before");
    }
}
