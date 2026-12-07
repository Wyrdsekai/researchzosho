package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What must not change when the picture steps read names more carefully (2026-12-06): each test here was written and run against the
 * tree as it stood before the change (5f0f424a), and passed there. What the picture steps ask for questions whose names are read
 * rightly already, and the names the cross-links read from a dossier's lines. The engines, the fetcher and the seeing model are stood in.
 */
class PictureNamePinsTest {
    String home;
    Supplier<List<Images.Engine>> engines; Images.Fetcher fetcher; BiFunction<String, String, Researcher.Drive> drives; BiFunction<ModelEntries.Entry, Images.Fetched, ContentJudge.Reading> check;

    @BeforeEach void isolate(@TempDir Path tmp) {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        engines = Images.ENGINES; fetcher = Images.FETCHER; drives = Vision.DRIVES; check = Images.CHECK;
        Images.ENGINES = () -> List.of(new Images.Engine("Brave", (w, n) -> Images.parseBrave(ImagesTest.fixture("brave-images.json"))));
        Images.FETCHER = url -> url.endsWith(".svg") ? new Images.Fetched("<svg/>".getBytes(StandardCharsets.UTF_8), "image/svg+xml") : new Images.Fetched(ImagesTest.square(url), "image/png");
        Images.CHECK = (e, got) -> new ContentJudge.Reading(ContentJudge.Verdict.NO, 0.0, "test");
    }
    @AfterEach void restore() { System.setProperty("user.home", home); Config.invalidate(); Images.ENGINES = engines; Images.FETCHER = fetcher; Vision.DRIVES = drives; Images.CHECK = check; }

    /**
     * What the picture steps ask for one question and its plan, said line by line: the subject, the entities, whether the chain runs, and
     * each search of the question's subjects with its words and criteria. The seeing model says no to everything, so nothing is kept. The
     * sections' asks the word lists made were pinned here too until the run's model said what each part needs (2026-12-06, {@link
     * PictureSectionsTest}): with no model to say it, the plan asks for no section's picture, and those lines are gone from these pins.
     */
    static List<String> asks(Path tmp, String question, List<String> subs) throws Exception { return asks(tmp, question, subs, null); }

    /** The same, the run's model choosing among the names found by {@code chooser} (2026-12-06); the subject then the one the step settled on. */
    static List<String> asks(Path tmp, String question, List<String> subs, Function<ArrayNode, String> chooser) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib-" + Integer.toHexString(question.hashCode()) + (chooser == null ? "" : "-chosen"))); store.init();
        ImagesTest.seeingDefault();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(new ArrayList<>());
        List<String> out = new ArrayList<>();
        RunPictures pictures = new RunPictures(store, s -> { }, (t, o) -> line(out, t, o));
        if (chooser != null) pictures.namesBy(chooser);
        Researcher.Ask ask = new Researcher.Ask(question, "depth", 60, subs);
        out.add("subject: " + RunPictures.subjectOf(question));
        out.add("entities: " + RunPictures.entities(question, ""));
        out.add("chain: " + pictures.chainFor(ask, List.of()));
        Researcher.Budget budget = new Researcher.Budget(60);
        pictures.planSections(subs, ask);
        budget.hold(RunPictures.CHAIN_ENTITIES + RunPictures.FOR_AT_MOST);
        pictures.first(ask, budget, List.of());
        if (chooser != null) out.set(0, "subject: " + pictures.subject(ask));
        pictures.sections(ask, budget);
        List<String> head = new ArrayList<>(out.subList(0, 3)), rest = new ArrayList<>(out.subList(3, out.size()));
        rest.sort(String::compareTo);
        head.addAll(rest);
        return head;
    }

    static void line(List<String> out, String type, ObjectNode o) {
        switch (type) {
            case "picture_chain" -> out.add("searched for " + o.path("entity").asText() + ": words \"" + o.path("words").asText() + "\", criteria \"" + o.path("criteria").asText() + "\"");
            case "picture_for" -> out.add(o.path("outcome").asText().startsWith("skipped: ")
                    ? "section \"" + o.path("section").asText() + "\": " + o.path("outcome").asText()
                    : "section \"" + o.path("section").asText() + "\": " + o.path("what").asText() + ", words \"" + o.path("words").asText() + "\", criteria \"" + o.path("criteria").asText() + "\"");
            default -> { }
        }
    }

    @Test void whatThePictureStepsAskForAPersonAPlaceAndAnEventDoesNotChange(@TempDir Path tmp) throws Exception {
        assertEquals(List.of(
                "subject: Valerios Stais",
                "entities: [Valerios Stais, Antikythera]",
                "chain: true",
                "searched for Antikythera: words \"Antikythera Valerios Stais\", criteria \"Antikythera, in connection with Valerios Stais\"",
                "searched for Valerios Stais: words \"Valerios Stais\", criteria \"Valerios Stais\""),
                asks(tmp, "Who was Valerios Stais, and what did he find in the Antikythera wreck?", List.of("who was Valerios Stais?", "Where exactly was the Antikythera wreck found?", "What do the inscriptions say?")), "a person");
        assertEquals(List.of(
                "subject: Antikythera",
                "entities: [Antikythera, Athens]",
                "chain: true",
                "searched for Antikythera: words \"Antikythera\", criteria \"Antikythera\"",
                "searched for Athens: words \"Athens Antikythera\", criteria \"Athens, in connection with Antikythera\""),
                asks(tmp, "Where in Athens are the fragments found off Antikythera kept today?", List.of("Which museum in Athens holds the fragments today?", "How does the gear train work?")), "a place");
        assertEquals(List.of(
                "subject: ",
                "entities: [great fire 1666]",
                "chain: true",
                "searched for great fire 1666: words \"great fire 1666\", criteria \"great fire 1666\""),
                asks(tmp, "Tell me about the great fire of 1666.", List.of("Where did the great fire of 1666 start?", "Why did the fire spread so far?", "Which bridge did the fire reach?")), "an event with a year");
    }

    @Test void aPersonBesideAPlaceOrACompanySaidTwiceStaysTheSubject(@TempDir Path tmp) throws Exception {
        assertEquals(List.of(
                "subject: Valerios Stais",
                "entities: [Valerios Stais, Antikythera]",
                "chain: true",
                "searched for Antikythera: words \"Antikythera Valerios Stais\", criteria \"Antikythera, in connection with Valerios Stais\"",
                "searched for Valerios Stais: words \"Valerios Stais\", criteria \"Valerios Stais\""),
                asks(tmp, "How did Valerios Stais work at Antikythera, and who dived at Antikythera before him?", List.of("Where is the wreck site at Antikythera?", "Who was Valerios Stais?")), "a person beside a place said twice");
        assertEquals(List.of(
                "subject: Orin Zatkin",
                "entities: [Orin Zatkin, Acme Corp]",
                "chain: true",
                "searched for Acme Corp: words \"Acme Corp Orin Zatkin\", criteria \"Acme Corp, in connection with Orin Zatkin\"",
                "searched for Orin Zatkin: words \"Orin Zatkin\", criteria \"Orin Zatkin\""),
                asks(tmp, "What role did Orin Zatkin play at Acme Corp, and when did he leave Acme Corp?", List.of("Where is the headquarters building of Acme Corp?", "Who is Orin Zatkin?")), "a person beside a company said twice");
    }

    @Test void aCompanyWithAnotherFormOfItsNameInParenthesesKeepsTheNameOutside(@TempDir Path tmp) throws Exception {
        assertEquals(List.of(
                "subject: Zatkin Robotics International",
                "entities: [ZRI, Zatkin Robotics International]",
                "chain: true",
                "searched for ZRI: words \"ZRI Zatkin Robotics International\", criteria \"ZRI, in connection with Zatkin Robotics International\"",
                "searched for Zatkin Robotics International: words \"Zatkin Robotics International\", criteria \"Zatkin Robotics International\""),
                asks(tmp, "What does Zatkin Robotics International (ZRI) make, and where are its plants?", List.of("Where are the plants of Zatkin Robotics International?")), "the short form in parentheses; no meaning is asked here (no run's model), so ZRI is searched by its letters");
    }

    @Test void aPersonAPlaceOrALongFormInBracketsIsTheLongestNameAsItWas(@TempDir Path tmp) throws Exception {
        List<String> subjects = new ArrayList<>();
        for (String q : List.of("How did the engineer (Orin Zatkin) change Acme Corp?", "What happened to the 1912 expedition (the Hollow Sound Expedition) at Zatkin Bay?",
                "Where was the painting (The Harbour Lanterns) restored at the Zatkin Museum?", "Why does Acme Corp's app crash :( and how does Orin Zatkin fix it?",
                "What does ZRI (Zatkin Robotics International) make, and who runs ZRI?"))
            subjects.add(q + " => " + asks(tmp, q, List.of()).subList(0, 2));
        assertEquals(List.of(
                "How did the engineer (Orin Zatkin) change Acme Corp? => [subject: Orin Zatkin, entities: [Orin Zatkin, Acme Corp]]",
                "What happened to the 1912 expedition (the Hollow Sound Expedition) at Zatkin Bay? => [subject: Hollow Sound Expedition, entities: [Zatkin Bay, Hollow Sound Expedition]]",
                "Where was the painting (The Harbour Lanterns) restored at the Zatkin Museum? => [subject: The Harbour Lanterns, entities: [Harbour Lanterns, Zatkin Museum]]",
                "Why does Acme Corp's app crash :( and how does Orin Zatkin fix it? => [subject: Orin Zatkin, entities: [Acme Corp, Orin Zatkin]]",
                "What does ZRI (Zatkin Robotics International) make, and who runs ZRI? => [subject: Zatkin Robotics International, entities: [ZRI, Zatkin Robotics International]]"), subjects,
                "a person, an event, a work or a long form in brackets is the longest name, as the tree read them before; a bracket left open makes no aside");
    }

    /** Every question the pins here ask, with the subject the tree gave it before the run's model chose among the names (12b50450). */
    static final List<String> SUBJECTS = List.of(
            "Who was Valerios Stais, and what did he find in the Antikythera wreck? => Valerios Stais",
            "Where in Athens are the fragments found off Antikythera kept today? => Antikythera",
            "Tell me about the great fire of 1666. => ",
            "How did Valerios Stais work at Antikythera, and who dived at Antikythera before him? => Valerios Stais",
            "What role did Orin Zatkin play at Acme Corp, and when did he leave Acme Corp? => Orin Zatkin",
            "What does Zatkin Robotics International (ZRI) make, and where are its plants? => Zatkin Robotics International",
            "How did the engineer (Orin Zatkin) change Acme Corp? => Orin Zatkin",
            "What happened to the 1912 expedition (the Hollow Sound Expedition) at Zatkin Bay? => Hollow Sound Expedition",
            "Where was the painting (The Harbour Lanterns) restored at the Zatkin Museum? => The Harbour Lanterns",
            "Why does Acme Corp's app crash :( and how does Orin Zatkin fix it? => Orin Zatkin",
            "What does ZRI (Zatkin Robotics International) make, and who runs ZRI? => Zatkin Robotics International");

    @Test void theSubjectOfEachPinnedQuestionDoesNotChange() {
        List<String> got = new ArrayList<>();
        for (String line : SUBJECTS) { String q = line.substring(0, line.indexOf(" => ")); got.add(q + " => " + RunPictures.subjectOf(q)); }
        assertEquals(SUBJECTS, got);
    }

    /** A stand-in for the run's model that chooses every name it is shown, in the form the ask asks for. */
    static final Function<ArrayNode, String> EVERY = msgs -> ResearcherTest.ScriptedDrive.everyName(msgs.get(0).path("content").asText());

    @Test void aModelThatChoosesEveryNameKeepsThePinnedAsksByteForByte(@TempDir Path tmp) throws Exception {
        List<String[]> cases = List.of(
                new String[]{"Who was Valerios Stais, and what did he find in the Antikythera wreck?", "who was Valerios Stais?", "Where exactly was the Antikythera wreck found?", "What do the inscriptions say?"},
                new String[]{"Where in Athens are the fragments found off Antikythera kept today?", "Which museum in Athens holds the fragments today?", "How does the gear train work?"},
                new String[]{"Tell me about the great fire of 1666.", "Where did the great fire of 1666 start?", "Why did the fire spread so far?", "Which bridge did the fire reach?"},
                new String[]{"How did Valerios Stais work at Antikythera, and who dived at Antikythera before him?", "Where is the wreck site at Antikythera?", "Who was Valerios Stais?"},
                new String[]{"What role did Orin Zatkin play at Acme Corp, and when did he leave Acme Corp?", "Where is the headquarters building of Acme Corp?", "Who is Orin Zatkin?"},
                new String[]{"What does Zatkin Robotics International (ZRI) make, and where are its plants?", "Where are the plants of Zatkin Robotics International?"});
        List<String> answers = new ArrayList<>();
        Function<ArrayNode, String> every = m -> { String a = EVERY.apply(m); answers.add(a); return a; };
        for (String[] c : cases) {
            List<String> subs = List.of(c).subList(1, c.length);
            assertEquals(asks(tmp, c[0], subs), asks(tmp, c[0], subs, every), c[0]);
        }
        assertEquals(5, answers.size(), "every question with names put them to the model, the event's none: " + answers);
        assertTrue(answers.stream().allMatch(a -> a.matches("\\{\"look_for\": \\[1(, \\d+)*]}")), "and each answer chose the numbers of the whole list: " + answers);
        for (String line : SUBJECTS) {
            String q = line.substring(0, line.indexOf(" => "));
            assertEquals(line, q + " => " + asks(tmp, q, List.of(), EVERY).get(0).substring("subject: ".length()), "the subject from the chosen names, every name chosen");
        }
    }

    @Test void theNamesTheCrossLinksReadFromADossiersLinesDoNotChange() {
        List<String> got = new ArrayList<>();
        for (String text : List.of("Employer: Under Hollow Outfitters", "- Under Hollow Outfitters (2010-2015), brand manager", "When Acme Corp filed, it named Orin Zatkin.",
                "Under Hollow Outfitters acquired Zatkin Labs in 2013.", "Patterson v. Under Hollow Outfitters Inc was settled.", "Can Example starred in it.",
                "Before Dawn Studios made the film. And Then There Were Others was its first.", "He said: Which Computing reviewed it.", "- [Which Computing](https://reviews.example/x) said so.",
                "Can Example starred in 'Who Am I?' in 2010."))
            got.add(text + " => " + new TreeSet<>(CrossLinks.names(text, "")));
        assertEquals(List.of(
                "Employer: Under Hollow Outfitters => [Under Hollow Outfitters]",
                "- Under Hollow Outfitters (2010-2015), brand manager => [Under Hollow Outfitters]",
                "When Acme Corp filed, it named Orin Zatkin. => [Orin Zatkin, When Acme Corp]",
                "Under Hollow Outfitters acquired Zatkin Labs in 2013. => [Under Hollow Outfitters, Zatkin Labs]",
                "Patterson v. Under Hollow Outfitters Inc was settled. => [Under Hollow Outfitters Inc]",
                "Can Example starred in it. => [Can Example]",
                "Before Dawn Studios made the film. And Then There Were Others was its first. => [And Then There Were Others, Before Dawn Studios]",
                "He said: Which Computing reviewed it. => [Which Computing]",
                "- [Which Computing](https://reviews.example/x) said so. => [Which Computing]",
                "Can Example starred in 'Who Am I?' in 2010. => [Can Example]"), got, "a statement's names, as the tree read them before");
    }
}
