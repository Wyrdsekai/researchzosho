package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.librarian.CareerCut.Candidate;
import org.researchzosho.librarian.CareerCut.Cut;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A remote opening's town placed in its country when the opening is read, and judged by that country (0.8.5): a remote-only person in
 * France had openings remote from "Paris" set aside as remote from a place they did not name, and a person in Ohio had "Remote
 * Cluj-Napoca" among the fits. Made-up employers; Wikidata is a stand-in that counts what it is asked.
 */
class CareerPlacingTest {
    static final ObjectMapper M = new ObjectMapper();
    final List<String> asked = new ArrayList<>();

    /** Wikidata as a stand-in: the settlements of each name it knows, each with its people and its country last. */
    void wikidata(Map<String, List<Candidate>> towns) { CareerCut.SETTLEMENTS = name -> { asked.add(name); return towns.getOrDefault(name, List.of()); }; }

    static Candidate town(String label, double people, String within) { return new Candidate("Q" + Math.abs((label + within).hashCode()), label, people, within); }

    static final Map<String, List<Candidate>> TOWNS = Map.of(
            "Paris", List.of(town("Paris", 2_100_000, "Île-de-France; France"), town("Paris", 25_000, "Lamar County; Texas; United States of America")),
            "Valencia", List.of(town("Valencia", 1_480_000, "Carabobo; Venezuela"), town("Valencia", 790_000, "Valencian Community; Spain")),
            "Cluj-Napoca", List.of(town("Cluj-Napoca", 286_000, "Cluj County; Romania")));

    private static ObjectNode opening(String id, String title, String location, boolean remote, String company) {
        return M.createObjectNode().put("id", id).put("company", company).put("listed", company).put("title", title).put("location", location).put("remote", remote)
                .put("url", "https://example.org/jobs/" + id).put("source", "lever:" + company.toLowerCase()).put("first_seen", "2026-11-20").put("last_seen", "2026-11-20");
    }

    private static Career.Seeker seeker(LibraryStore store, String remote, List<String> places, List<String> remoteWhere) throws Exception {
        Career.Seeker s = Career.provide(store, "I build mobile apps.", "Test Seeker", false).seeker();
        CareerCut.save(store, s, new Cut(List.of("Engineer"), List.of(), List.of(), List.of(), places, remote, remoteWhere, List.of(), List.of(), 0, 0, "library", "2026-11-27", "b"));
        return s;
    }

    private static CareerFind.Row row(CareerFind.View v, String id) {
        for (CareerFind.Row r : v.passing()) if (r.opening().id().equals(id)) return r;
        for (CareerFind.Row r : v.aside()) if (r.opening().id().equals(id)) return r;
        return null;
    }

    @Test void aRemoteOpeningInParisIsAFitForARemoteOnlyPersonInFrance(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "only", List.of(), List.of("France", "FR", "FRA"));
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("p1", opening("p1", "Senior iOS Engineer", "Paris", true, "Pinecone Apps"));
        all.put("o1", opening("o1", "Senior iOS Engineer", "Paris", false, "Pinecone Apps"));   // in the office: no country needed, none asked
        all.put("g1", opening("g1", "Android Engineer", "Global", true, "Kestrel Mobile"));
        CareerFind.saveOpenings(store, s, all, CareerFind.mentionsBasis(List.of()));
        assertEquals("it is remote from a place you did not name", row(CareerFind.view(store, s), "p1").verdict().why(), "an opening read before: judged as before, nothing to do");

        wikidata(TOWNS);
        CareerFind.saveAll(store, s, all, new HashMap<>());   // as a search saves what it read
        assertEquals(List.of("Paris"), asked, "one look-up, for the remote opening's town");
        ObjectNode kept = CareerFind.openings(store, s).get("p1");
        assertEquals("France", kept.path("country").asText()); assertEquals("Wikidata", kept.path("country_by").asText());
        assertFalse(CareerFind.openings(store, s).get("o1").has("country"));
        CareerFind.View v = CareerFind.view(store, s);
        CareerFind.Row p = row(v, "p1");
        assertTrue(v.passing().contains(p), "a fit, no longer set aside");
        assertEquals(0, CareerCut.group(v.cut(), p.opening()));
        assertEquals("Paris (France)", p.opening().location(), "the page says where it was placed");
        assertTrue(v.passing().contains(row(v, "g1")) && CareerCut.group(v.cut(), row(v, "g1").opening()) == 0, "\"Global\" is open to every country");

        CareerCut.SETTLEMENTS = name -> { throw new IllegalStateException("asked again: " + name); };
        CareerFind.saveAll(store, s, CareerFind.openings(store, s), new HashMap<>());
        assertEquals("France", CareerFind.openings(store, s).get("p1").path("country").asText(), "the town's answer is kept for good");
    }

    @Test void aTownInAnotherCountryIsANearMissForAPersonInOhio(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "fine", List.of("Ohio", "OH"), List.of());
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("c1", opening("c1", "Security Engineer", "Remote Cluj-Napoca", true, "Larkspur Energy"));
        wikidata(TOWNS);
        CareerFind.saveAll(store, s, all, new HashMap<>());
        CareerFind.View v = CareerFind.view(store, s);
        CareerFind.Row c = row(v, "c1");
        assertEquals("remote, but in Romania", c.verdict().why());
        assertEquals(2, CareerCut.group(v.cut(), c.opening()));
    }

    @Test void aNameOfTwoCountriesIsSettledByTheEmployersOtherOpeningsElseLeftUnplaced(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "only", List.of(), List.of("Spain", "ES", "ESP"));
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("v1", opening("v1", "Android Engineer", "Valencia", true, "Saltmarsh Labs"));
        wikidata(TOWNS);
        CareerFind.saveAll(store, s, all, new HashMap<>());
        assertFalse(CareerFind.openings(store, s).get("v1").has("country"), "Venezuela's and Spain's: not placed, judged as before");
        for (int i = 0; i < 5; i++) all.put("m" + i, opening("m" + i, "Product Designer " + i, "Madrid, Spain", false, "Saltmarsh Labs"));
        CareerFind.saveAll(store, s, all, new HashMap<>());
        ObjectNode v1 = CareerFind.openings(store, s).get("v1");
        assertEquals("Spain", v1.path("country").asText(), "its employer hires in Spain");
        assertEquals("its employer's openings", v1.path("country_by").asText());
        assertEquals(List.of("Valencia"), asked, "looked up once, the answer kept");
    }

    @Test void theLibrarysOwnPlacesComeFirstAndTheLookUpsAreBounded(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Career.Seeker s = seeker(store, "only", List.of(), List.of("France", "FR", "FRA"));
        Path near = store.root().resolve("catalog").resolve("career-cache").resolve("near3-x.json");
        Files.createDirectories(near.getParent());
        Files.writeString(near, "{\"city\":\"Lyon\",\"km\":30,\"at\":\"2026-11-01\",\"where\":\"France, Auvergne-Rhône-Alpes, France\",\"towns\":[\"Villeurbanne\"]}", StandardCharsets.UTF_8);
        Map<String, ObjectNode> all = new LinkedHashMap<>();
        all.put("l1", opening("l1", "iOS Engineer", "Villeurbanne (remote)", true, "Pinecone Apps"));
        all.put("p1", opening("p1", "iOS Engineer", "Paris", true, "Pinecone Apps"));
        all.put("c1", opening("c1", "iOS Engineer", "Remote Cluj-Napoca", true, "Pinecone Apps"));
        wikidata(TOWNS);
        assertEquals(1, CareerPlacing.place(store, s, all, 1));
        assertEquals("the library's places", all.get("l1").path("country_by").asText(), "a town near the person's own: no look-up");
        assertEquals(1, all.values().stream().filter(o -> o.path("country_by").asText().equals("Wikidata")).count(), "one look-up, the bound");
        assertEquals(1, all.values().stream().filter(o -> !o.has("country")).count(), "the town over the bound stays unplaced, judged as before, never dropped");
        assertEquals("Spain", CareerPlacing.country(List.of(town("Madrid city", 3_332_035, "Community of Madrid; Spain"), town("Madrid", 16_872, "Caraga; Philippines")), "Madrid", ""),
                "the city as Wikidata labels it, not a town of the very name a hundredth its size");
        assertEquals("", CareerPlacing.country(List.of(town("England", 2_477, "Arkansas; United States of America"), town("Kosovo Polje", 12_919, "Kosovo")), "England", ""), "a hamlet of the name is no posting's town");
        ObjectNode comment = opening("h1", "iOS Engineer", "Remote Lisbon", true, "Ferngate"); comment.put("source", "hn:November 2026");
        asked.clear();
        CareerPlacing.place(store, s, new LinkedHashMap<>(Map.of("h1", comment)), 10);
        assertEquals(List.of(), asked, "a comment in the who-is-hiring thread: its first line is no board's place, nothing looked up");
        assertEquals(List.of("Cluj-Napoca"), CareerPlacing.towns("Remote Cluj-Napoca"));
        assertEquals(List.of("Altenstadt", "München"), CareerPlacing.towns("Remote, Altenstadt, München"));
        assertEquals(List.of("San Francisco"), CareerPlacing.towns("San Francisco Bay Area"));
        assertEquals(List.of(), CareerPlacing.towns("Multiple Locations"));
    }
}
