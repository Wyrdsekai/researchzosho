package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the picture steps take for a name (2026-12-06): a report cited a picture of a finger joint for claims about software, because the
 * run's subject was "Which MCP" (the question's opening word read into the name) and the plan's perspective labels at the end of its
 * sub-questions ("… [MCP Server Developer]") were asked for as portraits. What must not change is pinned in {@link PictureNamePinsTest}.
 * The engines, the fetcher and the seeing model are stood in.
 */
class PictureNamesTest {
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

    static final String QUESTION = "Which MCP client applications support the MCP tasks extension (io.modelcontextprotocol/tasks, SEP-4100) as of December 2026, and what does each require of a server that returns tasks?";
    static final String HANDSHAKE = "Does each client declare the 'io.modelcontextprotocol/tasks' capability during the initialization handshake? [MCP Protocol Standards Committee]",
            FIELDS = "What fields and status codes does each client require in the task handle response? [MCP Server Developer]",
            CANCEL = "Does the client require the server to support specific cancellation mechanisms or progress reporting intervals? [MCP Server Developer]",
            PROGRESS = "How do the clients expose task progress to the application layer? [End-User Application Developer]";
    /** The perspectives the plan of {@link #QUESTION} was made from: the labels at the ends of its sub-questions. */
    static final List<String> LABELS = List.of("MCP Protocol Standards Committee", "MCP Server Developer", "End-User Application Developer");

    // ---- the perspective's label ----

    @Test void theLabelIsTakenOffOnlyWhenItIsTheNameOfOneOfThisRunsPerspectives(@TempDir Path tmp) throws Exception {
        assertEquals("What fields and status codes does each client require in the task handle response?", Perspectives.unlabelled(FIELDS, LABELS));
        assertEquals(FIELDS, Perspectives.unlabelled(FIELDS, List.of()), "a plan made otherwise has no labels: nothing is taken off");
        for (String own : List.of("Was the figure revised [sic]", "Which version first had it [v2.1]", "What did it cost [in USD]", "Which proposal moved it [SEP-4100]", "Which figure does the table give [3]"))
            assertEquals(own, Perspectives.unlabelled(own, LABELS), "a bracket that is no perspective's name is the sub-question's own: " + own);
        assertEquals("Which printers work?", Perspectives.unlabelled("Which printers work? [3D Printing Hobbyist]", List.of("3D Printing Hobbyist")), "a perspective's name that starts with a digit is a label too");
        assertEquals("Does it hold?", Perspectives.unlabelled(Perspectives.questions(List.of(new Perspectives.Perspective("MCP Server Developer", "", List.of("Does it hold?"))), 1).get(0), List.of("MCP Server Developer")), "what the perspectives put on, they take off");
        // the sections: the label was asked for as a portrait or a photograph; now the parts reach the run's model without it
        ImagesTest.seeingDefault();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        List<ObjectNode> events = new ArrayList<>(); List<String> asked = new ArrayList<>();
        RunPictures pictures = new RunPictures(store, s -> { }, (t, o) -> { if (t.equals("picture_for")) events.add(o); });
        pictures.labels(LABELS);
        pictures.sectionsBy(msgs -> { asked.add(msgs.get(0).path("content").asText()); return "{\"pictures\": [{\"part\": 3, \"kind\": \"diagram\", \"thing\": \"the cancellation mechanisms\"}]}"; });
        assertEquals(1, pictures.planSections(List.of(HANDSHAKE, FIELDS, CANCEL, PROGRESS), new Researcher.Ask(QUESTION, "depth", 60, List.of())));
        assertTrue(asked.get(0).contains("PARTS:\n1. " + Perspectives.unlabelled(HANDSHAKE, LABELS) + "\n2. " + Perspectives.unlabelled(FIELDS, LABELS) + "\n3. " + Perspectives.unlabelled(CANCEL, LABELS) + "\n4. " + Perspectives.unlabelled(PROGRESS, LABELS) + "\n"), asked.get(0));
        assertFalse(asked.get(0).contains("[MCP") || asked.get(0).contains("[End-User"), "no label reaches the ask");
        assertEquals(List.of("a diagram of the cancellation mechanisms"), pictures.planned().stream().map(RunPictures.SectionAsk::what).toList());
        assertEquals(CANCEL, pictures.planned().get(0).sub(), "the section is the sub-question as the plan gave it");
        assertTrue(events.stream().noneMatch(o -> o.toString().contains("portrait") || o.toString().contains("photograph")), events.toString());
        // with no perspectives named, a plan made otherwise reaches the ask as it was written
        RunPictures plain = new RunPictures(store, s -> { }, (t, o) -> { }); List<String> plainAsked = new ArrayList<>();
        plain.sectionsBy(msgs -> { plainAsked.add(msgs.get(0).path("content").asText()); return "{\"pictures\": []}"; });
        plain.planSections(List.of(FIELDS), new Researcher.Ask(QUESTION, "depth", 60, List.of()));
        assertTrue(plainAsked.get(0).contains("1. " + FIELDS + "\n"), plainAsked.get(0));
    }

    @Test void theStepAfterTheWorkersReadsNoNameFromTheLabelOfAPiecesSubQuestion(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ImagesTest.seeingDefault();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(new ArrayList<>());
        List<String> log = new ArrayList<>();
        RunPictures pictures = new RunPictures(store, log::add, (t, o) -> { });
        pictures.labels(List.of("Harbour Master Association"));
        Researcher.Ask ask = new Researcher.Ask("Who was Valerios Stais?", "depth", 60, List.of());
        // three pieces whose sub-questions carry one label: as a name the findings raise it is said three times, the findings' own full name twice
        String piece = "SUB-QUESTION: %s [Harbour Master Association]\nSUMMARY: s\nEVIDENCE:\n- %s — source: https://example.org/%d\n";
        String evidence = String.format(piece, "who was he?", "He worked with the National Archaeological Museum", 1) + "\n" + String.format(piece, "what did he see?", "The National Archaeological Museum kept the fragments", 2)
                + "\n" + String.format(piece, "when?", "In 1902 he saw a gear wheel", 3);
        assertTrue(RunPictures.withoutLabels(evidence, List.of("Harbour Master Association")).startsWith("SUB-QUESTION: who was he?\nSUMMARY: s"));
        assertEquals(evidence, RunPictures.withoutLabels(evidence, List.of()), "no perspectives, no labels");
        assertTrue(RunPictures.withoutLabels("- a note that ends [Harbour Master Association]", List.of("Harbour Master Association")).endsWith("[Harbour Master Association]"), "only a piece's sub-question line is read without its label");
        Researcher.Budget budget = new Researcher.Budget(60); budget.hold(3);
        pictures.later(ask, evidence, budget, List.of());
        assertTrue(log.stream().noneMatch(l -> l.contains("Harbour Master")), String.join("\n", log));
        assertTrue(log.stream().anyMatch(l -> l.startsWith("pictures: \"National Archaeological Museum Valerios Stais\" searched because the findings name National Archaeological Museum")), String.join("\n", log));
    }

    // ---- the question's opening word ----

    @Test void aQuestionsOpeningQuestionWordOrAuxiliaryIsNoPartOfTheNameAfterIt() {
        assertEquals(Set.of("MCP", "SEP-4100"), CrossLinks.names(QUESTION, ""), "was: Which MCP, MCP, SEP-4100");
        assertEquals(Set.of("Orin Zatkin", "Acme Corp"), CrossLinks.names("Does Orin Zatkin chair Acme Corp?", ""), "was: Does Orin Zatkin");
        assertEquals(Set.of("Acme Corp"), CrossLinks.names("- Did Acme Corp file it?", ""), "a question in a list's line");
        // a statement is read as it was; a joiner or a preposition is not dropped, question or not
        assertTrue(CrossLinks.names("When Acme Corp filed, it named Orin Zatkin.", "").contains("When Acme Corp"), "a statement keeps it, as before");
        assertTrue(CrossLinks.names("Can Example starred in it.", "").contains("Can Example"));
        assertTrue(CrossLinks.names("Under Hollow Outfitters: who runs it now?", "").contains("Under Hollow Outfitters"), "a preposition is no question word");
        assertTrue(CrossLinks.names("Readers of the magazine Which Computing ask: is it right?", "").contains("Which Computing"), "inside a sentence the capital is the name's");
        assertEquals(Set.of(), CrossLinks.names("Can Example: what did he star in?", ""), "the list spares no given name: a question that opens with one loses it (here all of it: one plain word before a colon is no name)");
        // what each reader of a question gets
        assertEquals(Set.of("MCP", "SEP-4100"), Set.copyOf(RunPictures.entities(QUESTION, "")), "was: Which MCP, SEP-4100");
    }

    // ---- the subject ----

    @Test void anIdentifierThatStandsOnlyInsideBracketsDoesNotOutrankANameOutsideThem() {
        assertEquals("MCP", RunPictures.subjectOf(QUESTION), "SEP-4100 is longer, one token with a digit, and stands only in the aside (was: Which MCP)");
        assertEquals("Acme Corp", RunPictures.subjectOf("What did Acme Corp change in its tasks extension (RFC-9110, SEP-4100)?"), "two identifiers in the aside");
        assertEquals("SEP-4100", RunPictures.subjectOf("What does SEP-4100 (RFC-91100) change?"), "an identifier outside is a name like any other");
        assertEquals("RFC-9110", RunPictures.subjectOf("What changed (in RFC-9110)?"), "when every name stands in an aside, the longest of them");
        // a person, a place, a work or a long form in brackets is the longest name, as it always was (pinned in PictureNamePinsTest)
        assertEquals("Orin Zatkin", RunPictures.subjectOf("How did the engineer (Orin Zatkin) change Acme Corp?"));
        assertEquals("Zatkin Robotics International", RunPictures.subjectOf("What does ZRI (Zatkin Robotics International) make, and who runs ZRI?"));
        assertEquals("Orin Zatkin", RunPictures.subjectOf("Why does Acme Corp's tool fail (see SEP-4100 :( and how does Orin Zatkin fix it?"), "a bracket left open makes nothing an aside");
        assertEquals("SEP-4100-ALPHA", RunPictures.subjectOf("Why did Acme Corp fail :( after SEP-4100-ALPHA?"), "the identifier after an open bracket is no aside: the longest name");
        assertEquals("SEP-4100-ALPHA", RunPictures.subjectOf("Does SEP-4100-ALPHA break Acme Corp (see SEP-4100-ALPHA)?"), "an identifier that stands outside too is no aside");
    }

    // ---- the run's own question is a question, whatever its end mark ----

    @Test void theRunsQuestionIsReadAsAQuestionWithoutItsQuestionMarkWithAnAbbreviationOrAFullWidthMark() {
        String bare = QUESTION.substring(0, QUESTION.length() - 1), eg = "Which MCP client applications, e.g. the desktop ones, support the MCP tasks extension as of December 2026?",
                wide = bare + "？", lines = "Which MCP client applications support\nthe MCP tasks extension, as of December 2026";
        for (String q : List.of(QUESTION, bare, eg, wide, lines)) {
            assertTrue(CrossLinks.questionNames(q).contains("MCP") && CrossLinks.questionNames(q).stream().noneMatch(n -> n.startsWith("Which")), q + " => " + CrossLinks.questionNames(q));
            assertEquals("MCP", RunPictures.subjectOf(q), q);
            assertTrue(RunPictures.entities(q, "").contains("MCP") && RunPictures.entities(q, "").stream().noneMatch(n -> n.startsWith("Which")), q + " => " + RunPictures.entities(q, ""));
        }
        assertTrue(CrossLinks.names(bare, "").contains("Which MCP"), "any other text keeps the question-mark rule: a line without one is a statement");
        assertTrue(CrossLinks.names("When Acme Corp filed, it named him.", "").contains("When Acme Corp"));
        assertEquals(Set.of("Acme Corp"), CrossLinks.questionNames("Does Acme Corp file it"), "the run's question without its mark");
    }

    // ---- sub-questions given to a run from outside, with their labels ----

    @Test void subQuestionsGivenWithTheirLabelsAreReadWithoutTheBracketAtTheirEnd(@TempDir Path tmp) throws Exception {
        // library_perspectives hands its sub-questions over with their labels; a run given them knows no perspective's name
        for (String sub : List.of(FIELDS, HANDSHAKE, "What did it cost [in USD]", "What did the divers bring up [Museum Curator]", "How does the gear train work [sic]"))
            assertEquals(sub.replaceFirst("\\s*\\[[^\\]]*\\]$", ""), RunPictures.asRead(sub, List.of(), true), "given: the bracket at the end is not read, whatever it holds: " + sub);
        assertEquals("Which printers work [3D Printing Hobbyist]", RunPictures.asRead("Which printers work [3D Printing Hobbyist]", List.of(), false), "a plan of the run's own, with no perspectives: nothing comes off");
        assertEquals("Which printers work [3D Printing Hobbyist]", RunPictures.asRead("Which printers work [3D Printing Hobbyist]", List.of("Museum Curator"), true), "with the run's own perspectives named, only their names come off");
        // the steps as a run makes them, the labelled sub-questions passed in as given: the parts reach the run's model without the brackets
        ImagesTest.seeingDefault();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        List<String> asked = new ArrayList<>();
        RunPictures pictures = new RunPictures(store, s -> { }, (t, o) -> { });
        pictures.labels(List.of(), true);
        pictures.sectionsBy(msgs -> { asked.add(msgs.get(0).path("content").asText()); return "{\"pictures\": []}"; });
        pictures.planSections(List.of(FIELDS, "What did it cost [in USD]", "How does the gear train work [sic]"), new Researcher.Ask(QUESTION, "depth", 60, List.of(FIELDS)));
        assertTrue(asked.get(0).contains("PARTS:\n1. What fields and status codes does each client require in the task handle response?\n2. What did it cost\n3. How does the gear train work\n"), asked.get(0));
        assertEquals("SUB-QUESTION: Does it hold?\nSUMMARY: s", RunPictures.withoutLabels("SUB-QUESTION: Does it hold? [MCP Server Developer]\nSUMMARY: s", List.of(), true), "the step after the workers reads the pieces the same way");
    }

    @Test void aRunGivenLabelledSubQuestionsAsksForNoPortraitOfALabel(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ImagesTest.seeingDefault();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(new ArrayList<>());
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive(); drive.criticWantsMore = false;
        List<String> log = new ArrayList<>();
        RunTrace trace = RunTrace.open(store, "J-given");
        Researcher researcher = new Researcher(drive, drive, new ResearcherTest.FakeTools(), log::add, 2, store);
        researcher.trace(trace);
        var r = researcher.run(new Researcher.Ask(QUESTION, "depth", 60, List.of(HANDSHAKE, FIELDS, CANCEL, PROGRESS)), "");
        assertTrue(r.done(), r.summary());
        String traced = Files.readString(RunTrace.fileFor(store, "J-given"));
        assertFalse(traced.contains("a portrait of") || traced.contains("a photograph of MCP"), traced);
        assertTrue(log.contains("pictures: the run's model asked for no picture for any of the 4 parts of the report, so the sections get none of their own"), "the stand-in asks for no part's picture: " + String.join("\n", log));
    }
}
