package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.tools.Tool;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Who is a person is the run's model's to say (2026-12-06): once a picture of a name was kept, the later candidates were judged as "the same
 * person (New Zealand)" and "(Streamable HTTP)", since two capitalised words read as a person's name. The names ask also says which chosen
 * names are people, and the likeness pass is made only for those. The engines, the fetcher and the seeing model are stood in.
 */
class PicturePeopleTest {
    static final ObjectMapper M = new ObjectMapper();
    String home;
    Supplier<List<Images.Engine>> engines; Images.Fetcher fetcher; BiFunction<String, String, Researcher.Drive> drives; BiFunction<ModelEntries.Entry, Images.Fetched, ContentJudge.Reading> check;

    @BeforeEach void isolate(@TempDir Path tmp) throws Exception {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        engines = Images.ENGINES; fetcher = Images.FETCHER; drives = Vision.DRIVES; check = Images.CHECK;
        // the engines are the brave fixture's three candidates (set by PictureChoiceTest.pictures): the first page's title names its subject,
        // which the seeing model's yes says (a likeness's word), so a person's pass judges the other two beside it
        Images.ENGINES = () -> List.of(new Images.Engine("Brave", (w, n) -> Images.parseBrave(ImagesTest.fixture("brave-images.json"))));
        Images.FETCHER = url -> url.endsWith(".svg") ? new Images.Fetched("<svg/>".getBytes(StandardCharsets.UTF_8), "image/svg+xml") : new Images.Fetched(ImagesTest.square(url), "image/png");
        Images.CHECK = (e, got) -> new ContentJudge.Reading(ContentJudge.Verdict.NO, 0.0, "test");
        ImagesTest.seeingDefault();
        // the requests counted below include the probe of whether the model takes two pictures, which a process makes once an entry: an
        // earlier class in the same test process that probed the same entry would leave it made (2026-12-09: 3 requests where 4 were counted)
        Vision.TWO.clear(); Vision.TWO_IMAGES = null;
    }
    @AfterEach void restore() { System.setProperty("user.home", home); Config.invalidate(); Images.ENGINES = engines; Images.FETCHER = fetcher; Vision.DRIVES = drives; Images.CHECK = check; }

    /** One question's first part, the run's model answering the names ask with {@code answer}; the seeing model's questions into {@code asked}. */
    static PictureChoiceTest.Steps first(Path lib, String question, Function<String, String> answer, List<LikenessTest.Asked> asked) throws Exception {
        PictureChoiceTest.Steps s = PictureChoiceTest.pictures(lib, question, answer, p -> "unknown");
        Vision.DRIVES = (d, m) -> LikenessTest.doylesEyes(asked);
        Researcher.Budget budget = new Researcher.Budget(60); budget.hold(RunPictures.CHAIN_ENTITIES);
        s.pictures.first(new Researcher.Ask(question, "depth", 60, List.of()), budget, List.of());
        return s;
    }

    /** How many candidates of a part were judged beside a kept picture, by the picture_chain trace ("beside"); 0 when none were. */
    static int beside(PictureChoiceTest.Steps s, String entity) {
        for (ObjectNode o : s.events) if (o.path("type").asText().equals("picture_chain") && o.path("entity").asText().equals(entity)) return o.path("beside").asInt(0);
        throw new AssertionError("no part for " + entity + ": " + s.events);
    }

    static long twoPictureQuestions(List<LikenessTest.Asked> asked) { return asked.stream().filter(a -> a.pictures() == 2).count(); }

    @Test void aPlaceWithAKeptPictureIsJudgedOnItsOwnAndAPersonBesideItsLikeness(@TempDir Path tmp) throws Exception {
        // before: with no model to say it, two capitalised words read as a person, and the place's later candidates were judged beside the first
        List<LikenessTest.Asked> before = new ArrayList<>();
        PictureChoiceTest.Steps old = first(tmp.resolve("old"), "Where is Hollow Bay?", null, before);
        assertEquals(2, beside(old, "Hollow Bay"), "as the shape read it: " + old.events);
        assertTrue(before.stream().anyMatch(a -> a.text().contains("the SAME person (Hollow Bay)")), "the same person (Hollow Bay): " + before);
        // the run's model says Hollow Bay is no person: each candidate is judged on its own, as the first one is
        List<LikenessTest.Asked> place = new ArrayList<>();
        PictureChoiceTest.Steps bay = first(tmp.resolve("bay"), "Where is Hollow Bay?", p -> "{\"look_for\": [1], \"people\": []}", place);
        assertEquals(0, beside(bay, "Hollow Bay"));
        assertEquals(0, twoPictureQuestions(place), place.toString());
        assertTrue(place.stream().noneMatch(a -> a.text().contains("SAME person")), "no question whether it is the same person: " + place);
        assertTrue(bay.log.stream().anyMatch(l -> l.endsWith("; looked for: Hollow Bay")), bay.log.toString());
        // a person: the later candidates beside the likeness kept first, and the log says the model took the name for a person's
        List<LikenessTest.Asked> person = new ArrayList<>();
        PictureChoiceTest.Steps stais = first(tmp.resolve("stais"), "Who was Valerios Stais?", p -> "{\"look_for\": [1], \"people\": [1]}", person);
        assertEquals(2, beside(stais, "Valerios Stais"), stais.events.toString());
        assertTrue(person.stream().anyMatch(a -> a.pictures() == 2 && a.text().contains("the SAME person (Valerios Stais)")), person.toString());
        assertTrue(stais.log.stream().anyMatch(l -> l.endsWith("; looked for: Valerios Stais (a person)")), stais.log.toString());
        assertEquals("[\"Valerios Stais\"]", stais.names().path("people").toString());
        // the requests the seeing model was sent for the place: 4 before (the first judged, the probe of whether it takes two pictures, two
        // judged beside the first as "the same person (Hollow Bay)"), 3 now (each judged on its own)
        assertEquals(4, before.size(), before.toString()); assertEquals(2, twoPictureQuestions(before) - 1, "two beside the kept picture, besides the probe");
        assertEquals(3, place.size(), place.toString());
    }

    @Test void anAnswerWithoutPeopleOrWithANumberNotChosenMakesNoPerson(@TempDir Path tmp) throws Exception {
        List<LikenessTest.Asked> none = new ArrayList<>();
        PictureChoiceTest.Steps without = first(tmp.resolve("without"), "Who was Valerios Stais?", p -> "{\"look_for\": [1]}", none);
        assertEquals(0, beside(without, "Valerios Stais"), "no \"people\": no chosen name is a person");
        assertEquals(0, twoPictureQuestions(none));
        List<LikenessTest.Asked> other = new ArrayList<>();
        PictureChoiceTest.Steps notChosen = first(tmp.resolve("other"), "Who was Valerios Stais, and where is Hollow Bay?", p -> "{\"look_for\": [" + PictureChoiceTest.numberOf(p, "Hollow Bay") + "], \"people\": [" + PictureChoiceTest.numberOf(p, "Valerios Stais") + "]}", other);
        assertEquals(0, beside(notChosen, "Hollow Bay"));
        assertTrue(notChosen.chained().equals(List.of("Hollow Bay")), notChosen.chain().toString());
        assertEquals("[]", notChosen.names().path("people").toString(), "a person not chosen is no chosen person");
        // names for numbers in "people" (a likely slip): no person, and the name is looked for all the same
        List<LikenessTest.Asked> slip = new ArrayList<>();
        PictureChoiceTest.Steps named = first(tmp.resolve("slip"), "Who was Valerios Stais?", p -> "{\"look_for\": [1], \"people\": [\"Valerios Stais\"]}", slip);
        assertEquals(List.of("Valerios Stais"), named.chained(), named.chain().toString());
        assertEquals(0, beside(named, "Valerios Stais"));
        assertEquals("[]", named.names().path("people").toString());
    }

    @Test void aReferenceAWorkerNamesForAPlaceIsJudgedAsTheSamePlaceNotTheSamePerson(@TempDir Path tmp) throws Exception {
        // the run's model said Hollow Bay is no person; a worker then names the place's kept picture as the reference for more candidates
        List<LikenessTest.Asked> asked = new ArrayList<>();
        PictureChoiceTest.Steps bay = first(tmp.resolve("bay"), "Where is Hollow Bay?", p -> "{\"look_for\": [1], \"people\": []}", asked);
        String kept = bay.pictures.kept.get(0).kept().url();
        asked.clear();
        Tool judge = bay.pictures.toolsFor("where is it?").get(1);
        String said = judge.execute(M.createObjectNode().put("criteria", "Hollow Bay").put("reference", kept).set("images", M.createArrayNode().add("https://pictures.example/bay-two.png")));
        assertTrue(said.contains("beside the picture kept as"), said);
        assertTrue(asked.stream().anyMatch(a -> a.pictures() == 2 && a.text().contains("the SAME Hollow Bay as the first")), "the same place: " + asked);
        assertTrue(asked.stream().noneMatch(a -> a.text().contains("SAME person")), "not the same person: " + asked);
    }

    @Test void thePeopleOfAnAnswerAreReadAsTheNamesToLookForAre() {
        RunPictures.Choice c = RunPictures.choiceIn("{\"look_for\": [2, 5], \"people\": [5]}", 6);
        assertEquals(List.of(2, 5), c.lookFor()); assertEquals(Set.of(5), c.people());
        assertEquals(Set.of(), RunPictures.choiceIn("{\"look_for\": [2]}", 6).people(), "no key: no person");
        assertEquals(Set.of(), RunPictures.choiceIn("{\"look_for\": [2], \"people\": null}", 6).people());
        assertEquals(Set.of(), RunPictures.choiceIn("{\"look_for\": [2], \"people\": [5]}", 6).people(), "a person not among the chosen is left out");
        assertEquals(Set.of(2), RunPictures.choiceIn("{\"look_for\": [2, 9], \"people\": [\"2\", 9, 2]}", 6).people(), "a number as a string, once; one outside the list left out");
        // a "people" that is no list of whole numbers says no person, and the names to look for are read all the same
        for (String people : List.of("[\"Orla Venning\"]", "5", "\"2\"", "{}", "[true]", "[2, \"Orin\"]")) {
            RunPictures.Choice bad = RunPictures.choiceIn("{\"look_for\": [2, 5], \"people\": " + people + "}", 6);
            assertNotNull(bad, people); assertEquals(List.of(2, 5), bad.lookFor(), people); assertEquals(Set.of(), bad.people(), people);
        }
        assertNull(RunPictures.choiceIn("{\"look_for\": [2, \"Orin\"], \"people\": [2]}", 6), "a \"look_for\" that is no list of numbers is no readable answer");
        assertEquals(List.of(2), RunPictures.chosenNumbers("{\"look_for\": [2], \"people\": [2]}", 6));
        // a name no choice was made for: the shape decides, as it did; one the model chose: what it said
        RunPictures pictures = new RunPictures(null, l -> { }, (t, o) -> { });
        assertTrue(pictures.personOf("Hollow Bay"), "no choice made: two capitalised words, as before");
        assertFalse(pictures.personOf("Antikythera"));
    }
}
