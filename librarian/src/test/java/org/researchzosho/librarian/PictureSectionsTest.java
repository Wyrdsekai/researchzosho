package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.Declined;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What picture a section of the report gets (2026-12-06): the word lists written around one question about an ancient mechanism made "a
 * photograph of SSE" of a part about server-sent events, and "a diagram of the mechanism" of one about polling. The run's model says, once
 * a run, what picture each planned part needs, and most need none; it answers in JSON, copies the thing from the part in the part's own
 * letters, and a portrait or a map names someone or somewhere. The run's model, the engines, the fetcher and the seeing model are stood in.
 */
class PictureSectionsTest {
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

    static final String JA_QUESTION = "アンティキティラ島の機械はどう動くのか？";
    static final List<String> JA_PARTS = List.of("ピンとスロット機構の仕組みは？", "アンティキティラの沈没船はどこで見つかった？", "なぜ歯車が重要なのか？");

    /** What the sections' asks are for a plan: each part's outcome, and for each ask the words searched and the criteria judged. */
    static List<String> sectionAsks(RunPictures pictures, List<ObjectNode> events, String question, List<String> parts) {
        Researcher.Ask ask = new Researcher.Ask(question, "depth", 60, parts);
        pictures.planSections(parts, ask);
        Researcher.Budget budget = new Researcher.Budget(60); budget.hold(RunPictures.FOR_AT_MOST);
        pictures.sections(ask, budget);
        List<String> out = new ArrayList<>();
        for (ObjectNode o : events) {
            if (!o.path("type").asText().equals("picture_for")) continue;
            out.add(o.path("section").asText() + " => " + (o.path("outcome").asText().startsWith("skipped") ? "skipped" : o.path("what").asText() + " | words \"" + o.path("words").asText() + "\" | criteria \"" + o.path("criteria").asText() + "\" | " + o.path("kind").asText()));
        }
        return out;
    }

    static RunPictures pictures(LibraryStore store, List<ObjectNode> events) {
        return new RunPictures(store, s -> { }, (t, o) -> { synchronized (events) { ObjectNode c = o.deepCopy(); c.put("type", t); events.add(c); } });
    }

    /** The answer the ask asks for, of the pictures given as part, kind, thing. */
    static String pictures(Object... partKindThing) {
        StringBuilder b = new StringBuilder("{\"pictures\": [");
        for (int i = 0; i < partKindThing.length; i += 3) b.append(i == 0 ? "" : ", ").append("{\"part\": ").append(partKindThing[i]).append(", \"kind\": \"").append(partKindThing[i + 1]).append("\", \"thing\": \"").append(((String) partKindThing[i + 2]).replace("\"", "\\\"")).append("\"}");
        return b.append("]}").toString();
    }

    // ---- pinned on the tree as it stood (12b50450, the word lists), before the run's model said what each part needs ----

    /** What the word lists gave a Japanese plan: the asks searched in Japanese, with the kind's Japanese word after the thing. */
    static final List<String> JA_TODAY = List.of(
            "ピンとスロット機構の仕組みは？ => ピンとスロット機構の図 | words \"ピンとスロット機構の図 diagram\" | criteria \"ピンとスロット機構の図\" | diagram",
            "アンティキティラの沈没船はどこで見つかった？ => アンティキティラの沈没船の地図 | words \"アンティキティラの沈没船の地図 map\" | criteria \"アンティキティラの沈没船の地図\" | map",
            "なぜ歯車が重要なのか？ => skipped");

    @Test void aJapanesePlanStillSearchesInJapanese(@TempDir Path tmp) throws Exception {
        // pinned first on 12b50450, where the word lists made these asks with no model; now the run's model says them, the kind in English
        // and the thing copied from the part, and the asks come out as they were: the thing, the kind's Japanese word, searched in Japanese
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ImagesTest.seeingDefault();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(new ArrayList<>());
        List<ObjectNode> events = new ArrayList<>(); List<String> asked = new ArrayList<>();
        RunPictures pictures = pictures(store, events);
        pictures.sectionsBy(msgs -> { asked.add(msgs.get(0).path("content").asText()); return pictures(1, "diagram", "ピンとスロット機構", 2, "map", "アンティキティラの沈没船"); });
        List<String> got = sectionAsks(pictures, events, JA_QUESTION, JA_PARTS);
        got.sort(String::compareTo);
        List<String> want = new ArrayList<>(JA_TODAY); want.sort(String::compareTo);
        assertEquals(want, got);
        assertTrue(asked.get(0).contains(" Copy the thing from the part, in the part's own language and letters, untranslated.\n\nQUESTION:\n"), asked.get(0));
        assertTrue(asked.get(0).endsWith("\nAnswer with JSON only, in this form: {\"pictures\": [{\"part\": 2, \"kind\": \"map\", \"thing\": \"the Strait of Hormuz\"}]} where kind is one of map, diagram, portrait, photograph; {\"pictures\": []} when no part needs one."),
                "one example, the Latin one, for every language (measured on five scripts, 2026-12-06): " + asked.get(0));
        assertTrue(asked.get(0).contains("PARTS:\n1. ピンとスロット機構の仕組みは？\n2. アンティキティラの沈没船はどこで見つかった？\n3. なぜ歯車が重要なのか？\n"), asked.get(0));
        assertEquals("ピンとスロット機構の図", RunPictures.whatOf("diagram", "ピンとスロット機構の図"), "the kind's word said with the thing is said once");
        assertEquals("アンティキティラの沈没船の肖像", RunPictures.whatOf("portrait", "アンティキティラの沈没船"));
    }

    @Test void aRunWithNoPictureStepSendsNotOneRequestMoreThanBefore(@TempDir Path tmp) throws Exception {
        // and a plan with no parts, or no seeing model, asks nothing
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        List<String> asked = new ArrayList<>();
        RunPictures noEyes = new RunPictures(store, s -> { }, (t, o) -> { });
        noEyes.sectionsBy(msgs -> { asked.add("asked"); return "{\"pictures\": []}"; });
        assertEquals(0, noEyes.planSections(List.of("How does the gear train work?"), new Researcher.Ask("How does it work?", "depth", 60, List.of())));
        ImagesTest.seeingDefault();
        RunPictures noParts = new RunPictures(store, s -> { }, (t, o) -> { });
        noParts.sectionsBy(msgs -> { asked.add("asked"); return "{\"pictures\": []}"; });
        assertEquals(0, noParts.planSections(List.of(), new Researcher.Ask("How does it work?", "depth", 60, List.of())));
        assertTrue(asked.isEmpty(), asked.toString());
        Config.set(ModelEntries.SEES, "no"); Config.invalidate();
        Config.set(RunPictures.SETTING, "off");
        assertEquals(List.of(0, 11, 2), PictureChoiceTest.requests(tmp.resolve("off"), "How does the Antikythera Mechanism work, and where was its wreck found?", List.of("How does the gear train work?", "Where was the wreck found?")), "pictures off: seeing calls, turns, short calls");
    }

    // ---- what the run's model says each part needs ----

    static final String Q = "How do clients receive task updates over SSE, and who is Orin Zatkin?";
    static final List<String> PARTS = List.of(
            "Which clients support server-sent events (SSE) for task status updates?",
            "Where are the Zatkin Labs offices in Hollow Bay?",
            "Who is Orin Zatkin, and what did he build?",
            "How does the polling mechanism compare with push notifications?",
            "What does the Lantern Desk settings panel look like?",
            "Why does the extension matter for long tasks?");

    /** The steps' plan on {@link #PARTS} with the run's model answering {@code answer} (null: the call fails); the events of the plan and the asks. */
    static RunPictures planned(Path lib, String answer, List<ObjectNode> events, List<String> log, List<String> asked) throws Exception {
        LibraryStore store = new LibraryStore(lib); store.init();
        ImagesTest.seeingDefault();
        RunPictures pictures = new RunPictures(store, log::add, (t, o) -> { synchronized (events) { ObjectNode c = o.deepCopy(); c.put("type", t); events.add(c); } });
        pictures.sectionsBy(msgs -> { asked.add(msgs.get(0).path("content").asText()); if (answer == null) throw new IllegalStateException("the server went away"); return answer; });
        pictures.planSections(PARTS, new Researcher.Ask(Q, "depth", 60, PARTS));
        return pictures;
    }

    static ObjectNode traced(List<ObjectNode> events) { return events.stream().filter(o -> o.path("type").asText().equals("picture_sections")).findFirst().orElse(null); }

    @Test void theRunsModelSaysWhatEachPartNeedsAndAPictureIsTakenOnlyWhenItsThingStandsInTheText(@TempDir Path tmp) throws Exception {
        List<ObjectNode> events = new ArrayList<>(); List<String> log = new ArrayList<>(), asked = new ArrayList<>();
        String answer = "```json\n" + pictures(1, "diagram", "the server-sent events", 2, "map", "Hollow Bay", 3, "portrait", "Orin Zatkin", 4, "diagram", "the polling mechanism and a map of the servers",
                5, "photograph", "the settings panel in Moonbase Studio", 7, "map", "Hollow Bay") + "\n```";
        RunPictures pictures = planned(tmp.resolve("lib"), answer, events, log, asked);
        // the ask: the question whole, the parts numbered, the wording measured on the run's model
        assertEquals(1, asked.size(), "an answer in the form is not asked for again");
        String ask = asked.get(0);
        assertEquals("A research report is being written for the question below, in the parts listed. For each part, say whether a reader would want to SEE something there, and what: a map of a named place, a diagram of a named system or process, a portrait of a named person, or a photograph of a named object. Use only names that stand in the part or in the question, and name the thing itself. Most parts of a report are argument, comparison or method and need no picture: leave those out. Copy the thing from the part, in the part's own language and letters, untranslated.\n\nQUESTION:\n"
                + Q + "\n\nPARTS:\n" + String.join("\n", List.of("1. " + PARTS.get(0), "2. " + PARTS.get(1), "3. " + PARTS.get(2), "4. " + PARTS.get(3), "5. " + PARTS.get(4), "6. " + PARTS.get(5)))
                + "\n\nAnswer with JSON only, in this form: {\"pictures\": [{\"part\": 2, \"kind\": \"map\", \"thing\": \"the Strait of Hormuz\"}]} where kind is one of map, diagram, portrait, photograph; {\"pictures\": []} when no part needs one.", ask, "the ask whole, a plan in the Latin script");
        // a picture of each kind, its thing standing in the part or the question; a portrait of the question's own subject is no second ask
        assertEquals(List.of("a diagram of the server-sent events", "a map of Hollow Bay"), pictures.planned().stream().map(RunPictures.SectionAsk::what).toList(), pictures.planned().toString());
        assertEquals(List.of("diagram", "map"), pictures.planned().stream().map(RunPictures.SectionAsk::kind).toList());
        ObjectNode t = traced(events);
        assertEquals(answer, t.path("answer").asText());
        assertEquals("{\"part\":3,\"kind\":\"portrait\",\"thing\":\"Orin Zatkin\"}", t.path("parts").get(2).path("said").asText());
        assertEquals("the run looks for pictures of orin zatkin already", t.path("parts").get(2).path("not_taken").asText(), "the question's own subject has the chain's pictures");
        assertEquals("it asks for two pictures", t.path("parts").get(3).path("not_taken").asText());
        assertEquals("\"Moonbase\" stands neither in the part nor in the question", t.path("parts").get(4).path("not_taken").asText(), "the model copies a name; it does not bring one");
        assertEquals(RunPictures.NONE_ASKED, t.path("parts").get(5).path("not_taken").asText());
        assertEquals("", t.path("parts").get(5).path("said").asText(), "a part the answer leaves out: none");
        assertEquals(6, t.path("parts").size(), "a picture whose number is no part's is ignored");
        assertEquals("pictures: the run's model asked for a picture for 2 of the 6 parts of the report: \"a diagram of the server-sent events\" for \"" + PARTS.get(0) + "\"; \"a map of Hollow Bay\" for \"" + PARTS.get(1) + "\", before the write-up; 2 more it asked for were not taken (the trace says why for each)", log.get(log.size() - 1));
        // a photograph of a thing; a kind that is none of the four; "none" said for a part; the kind said again in the thing and in the plural
        List<ObjectNode> e2 = new ArrayList<>();
        RunPictures p2 = planned(tmp.resolve("lib2"), pictures(5, "photograph", "the Lantern Desk settings panel", 1, "chart", "SSE streams", 2, "none", "", 3, "Portraits", "a portrait of Orin Zatkin"), e2, new ArrayList<>(), new ArrayList<>());
        assertEquals(List.of("a photograph of the Lantern Desk settings panel"), p2.planned().stream().map(RunPictures.SectionAsk::what).toList());
        assertEquals("photo", p2.planned().get(0).kind());
        assertEquals("its kind is none of the four: a map, a diagram, a portrait or a photograph", traced(e2).path("parts").get(0).path("not_taken").asText());
        assertEquals(RunPictures.NONE_ASKED, traced(e2).path("parts").get(1).path("not_taken").asText(), "\"none\" for a part");
        assertEquals("the run looks for pictures of orin zatkin already", traced(e2).path("parts").get(2).path("not_taken").asText(), "\"Portraits\" and \"a portrait of\" read as the kind once: " + traced(e2));
    }

    @Test void thingsAreHeldToTheTextWithAccentsFoldedApostrophesKeptAndNoNameGluedFromTwoPlaces() {
        // the review's refused cases, taken now
        assertNull(RunPictures.notHeld("O'Hare", "How busy is O'Hare at night?", ""));
        assertNull(RunPictures.notHeld("O’Hare", "How busy is O'Hare at night?", ""), "a curly apostrophe is the straight one");
        assertNull(RunPictures.notHeld("Xi'an", "What was found near Xi'an?", ""));
        assertEquals("\"Xi'an\" stands neither in the part nor in the question", RunPictures.notHeld("Xi'an", "What was found near Xining?", ""), "an apostrophe inside a word keeps it one word, of more than three letters, which must stand");
        assertNull(RunPictures.notHeld("den Hamburger Hafen", "Wo liegt der Hamburger Hafen?", ""), "a word of three letters or fewer is a small word");
        assertEquals("\"SSE\" stands neither in the part nor in the question", RunPictures.notHeld("the SSE streams", "How do the streams reach the client?", ""), "a short word in capitals is a name, which must stand");
        assertNull(RunPictures.notHeld("Côte d'Ivoire", "Where in Côte d'Ivoire was it built?", ""));
        assertNull(RunPictures.notHeld("Cote d'Ivoire", "Where in Côte d'Ivoire was it built?", ""), "an accent the model drops");
        assertNull(RunPictures.notHeld("Senso-ji", "When was Sensō-ji rebuilt?", ""));
        assertNull(RunPictures.notHeld("Sao Paulo", "Which lines run in São Paulo?", ""));
        assertNull(RunPictures.notHeld("São Paulo", "Which lines run in Sao Paulo?", ""), "an accent the model adds");
        assertNull(RunPictures.notHeld("ＭＣＰ Inspector", "What does the MCP Inspector show?", ""), "width folded");
        assertNull(RunPictures.notHeld("the Zatkin Labs offices", "Where are the Zatkin Labs offices in Hollow Bay?", ""));
        assertNull(RunPictures.notHeld("Hollow Bay", "Where are the Zatkin Labs offices in Hollow Bay?", ""));
        assertNull(RunPictures.notHeld("Orin Zatkin", "Who built it?", "Who is Orin Zatkin?"), "a run that stands in the question");
        // glued from two places, or from the part and the question: refused
        assertEquals("\"Zatkin Bay\" does not stand as one name in the part or in the question", RunPictures.notHeld("Zatkin Bay", "Where are the Zatkin Labs offices in Hollow Bay?", ""));
        assertEquals("\"Lantern Bay\" does not stand as one name in the part or in the question", RunPictures.notHeld("the Lantern Bay", "Lantern Desk ships in Hollow Bay", ""));
        assertEquals("\"Hollow Labs\" does not stand as one name in the part or in the question", RunPictures.notHeld("Hollow Labs", "Where is Hollow Bay?", "What does Zatkin Labs make?"));
        assertEquals("\"Zatkin Hollow\" does not stand as one name in the part or in the question", RunPictures.notHeld("Zatkin Hollow", "Zatkin, Hollow and Bay are three names.", ""), "a comma between is not one name");
        assertEquals("\"Moonbase\" stands neither in the part nor in the question", RunPictures.notHeld("Moonbase", "Where is Hollow Bay?", ""));
        assertEquals("\"gear\" stands neither in the part nor in the question", RunPictures.notHeld("the gear train", "アンティキティラ島の機械の歯車列は？", ""), "an English thing for a Japanese part");
        // a portrait is of a named person and a map of a named place; a diagram or a photograph may be of a thing said in plain words
        assertFalse(RunPictures.holdsAName("the target portrait")); assertFalse(RunPictures.holdsAName("the offices")); assertFalse(RunPictures.holdsAName("who is")); assertFalse(RunPictures.holdsAName("The offices"));
        assertTrue(RunPictures.holdsAName("Hollow Bay")); assertTrue(RunPictures.holdsAName("the Zatkin Labs offices")); assertTrue(RunPictures.holdsAName("ヴァレリオス・スタイス")); assertTrue(RunPictures.holdsAName("富岡製糸場"));
        List<String> parts = List.of("Who is the subject of the target portrait?", "Where are the offices?", "Who is Orin Zatkin?", "How does the agentic development flow work?", "Where are the Zatkin Labs offices?");
        List<RunPictures.PartAnswer> a = RunPictures.partAnswers(pictures(1, "portrait", "the target portrait", 2, "map", "the offices", 3, "portrait", "who is", 4, "diagram", "the agentic development flow", 5, "maps", "the Zatkin Labs offices"), parts, "How does the agentic development flow work?");
        assertEquals("a portrait is of a named person, and \"the target portrait\" names none", a.get(0).notTaken());
        assertEquals("a map is of a named place, and \"the offices\" names none", a.get(1).notTaken());
        assertEquals("a portrait is of a named person, and \"who is\" names none", a.get(2).notTaken());
        assertTrue(a.get(3).taken() && a.get(3).kind().equals("diagram"), a.get(3).toString());
        assertTrue(a.get(4).taken() && a.get(4).kind().equals("map"), "a plural kind: " + a.get(4));
    }

    @Test void anAnswerIsReadAsItsJsonObjectAndNothingElse() {
        List<String> parts = PARTS.subList(0, 3);
        assertEquals(List.of(RunPictures.NONE_ASKED, RunPictures.NONE_ASKED, RunPictures.NONE_ASKED), RunPictures.partAnswers("{\"pictures\": []}", parts, Q).stream().map(RunPictures.PartAnswer::notTaken).toList());
        assertTrue(RunPictures.partAnswers("Here they are: {\"pictures\": [{\"part\": \"2\", \"kind\": \"map\", \"thing\": \"Hollow Bay\"}]} Done.", parts, Q).get(1).taken(), "words around the object, a number as a string");
        List<RunPictures.PartAnswer> twice = RunPictures.partAnswers(pictures(2, "map", "Hollow Bay", 2, "map", "Moonbase"), parts, Q);
        assertTrue(twice.get(1).taken() && twice.get(1).thing().equals("Hollow Bay"), "of two for one part, the first is read");
        List<RunPictures.PartAnswer> echoed = RunPictures.partAnswers("The form is {\"pictures\": [{\"part\": 2, \"kind\": \"map\", \"thing\": \"the Strait of Hormuz\"}]}; my answer: " + pictures(2, "map", "Hollow Bay"), parts, Q);
        assertTrue(echoed.get(1).taken() && echoed.get(1).thing().equals("Hollow Bay"), "an answer that says the form over first is read by its answer: " + echoed);
        for (String unreadable : new String[]{"2: a map of Hollow Bay", "The parts need maps.", "[{\"part\": 2}]", "{\"pictures\": \"none\"}", "{\"pictures\": [{\"kind\": \"map\", \"thing\": \"Hollow Bay\"}]}",
                "{\"pictures\": [\"a map of Hollow Bay\"]}", "{\"maps\": []}", "{\"pictures\": [", "", null})
            assertNull(RunPictures.partAnswers(unreadable, parts, Q), String.valueOf(unreadable));
    }

    @Test void noneForEveryPartHoldsNoTurnAndAnUnreadableFailedOrDeclinedAnswerAsksForNoPicture(@TempDir Path tmp) throws Exception {
        List<String> log = new ArrayList<>();
        RunPictures none = planned(tmp.resolve("none"), "{\"pictures\": []}", new ArrayList<>(), log, new ArrayList<>());
        assertTrue(none.planned().isEmpty());
        assertEquals(0, none.sectionTurnsToReserve(new Researcher.Budget(60)), "none for every part: no turn held for sections");
        assertEquals("pictures: the run's model asked for no picture for any of the 6 parts of the report, so the sections get none of their own", log.get(log.size() - 1));
        List<String> refusedLog = new ArrayList<>();
        planned(tmp.resolve("refused"), pictures(2, "map", "the offices"), new ArrayList<>(), refusedLog, new ArrayList<>());
        assertEquals("pictures: none of the 6 parts of the report gets a picture of its own: 1 picture the run's model asked for was not taken (the trace says why for each)", refusedLog.get(refusedLog.size() - 1));
        // an answer that cannot be read: asked once more, then none; a failed call is not asked again
        for (String[] c : new String[][]{{"", "it gave no answer, asked twice", "2"}, {"The parts need maps.", "it answered twice, neither time in the form asked for", "2"},
                {"2: a map of Hollow Bay", "it answered twice, neither time in the form asked for", "2"}, {null, "the call to it failed", "1"}}) {
            List<String> l = new ArrayList<>(), asked = new ArrayList<>(); List<ObjectNode> e = new ArrayList<>();
            RunPictures p = planned(tmp.resolve("f" + (c[0] == null ? "null" : Integer.toHexString(c[0].hashCode()))), c[0], e, l, asked);
            assertTrue(p.planned().isEmpty(), c[1]);
            assertEquals(Integer.parseInt(c[2]), asked.size(), c[1]);
            if (asked.size() == 2) assertEquals(asked.get(0) + RunPictures.AGAIN, asked.get(1), "the same ask, and one sentence more");
            assertEquals("pictures: the run's model did not say which parts of the report need a picture (" + c[1] + "), so none gets one", l.get(l.size() - 1));
            assertEquals(c[1], traced(e).path("not_said").asText());
        }
        // read from the second answer
        List<String> secondAsked = new ArrayList<>();
        LibraryStore secondStore = new LibraryStore(tmp.resolve("second")); secondStore.init();
        ImagesTest.seeingDefault();
        RunPictures second = new RunPictures(secondStore, s -> { }, (t, o) -> { });
        second.sectionsBy(msgs -> { secondAsked.add("asked"); return secondAsked.size() == 1 ? "2: a map of Hollow Bay" : pictures(2, "map", "Hollow Bay"); });
        assertEquals(1, second.planSections(PARTS, new Researcher.Ask(Q, "depth", 60, PARTS)));
        assertEquals(List.of("a map of Hollow Bay"), second.planned().stream().map(RunPictures.SectionAsk::what).toList());
        // a run with no turn left asks nothing
        LibraryStore spentStore = new LibraryStore(tmp.resolve("spent")); spentStore.init();
        ImagesTest.seeingDefault();
        List<String> spentLog = new ArrayList<>(), spentAsked = new ArrayList<>();
        RunPictures spentPictures = new RunPictures(spentStore, spentLog::add, (t, o) -> { });
        spentPictures.sectionsBy(msgs -> { spentAsked.add("asked"); return pictures(2, "map", "Hollow Bay"); });
        Researcher.Budget spent = new Researcher.Budget(4); spent.take(); spent.take();
        assertEquals(0, spentPictures.planSections(PARTS, new Researcher.Ask(Q, "depth", 4, PARTS), spent));
        assertTrue(spentAsked.isEmpty());
        assertEquals("pictures: no turn left to ask which parts of the report need a picture, so none gets one", spentLog.get(spentLog.size() - 1));
        // a decline: not asked again, no part gets a picture, and it is no declined part of the run
        LibraryStore store = new LibraryStore(tmp.resolve("run")); store.init();
        ImagesTest.seeingDefault();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(new ArrayList<>());
        List<String> declinedAsks = new ArrayList<>();
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive() {
            @Override public synchronized String classify(ArrayNode messages, int maxTokens) {
                if (messages.get(messages.size() - 1).path("content").asText().startsWith(ResearcherTest.ScriptedDrive.SECTIONS_ASK)) { declinedAsks.add("asked"); throw new Declined("stand-in", "I will not.", Declined.How.WORDS); }
                return super.classify(messages, maxTokens);
            }
        };
        drive.criticWantsMore = false;
        List<String> runLog = new ArrayList<>();
        var r = new Researcher(drive, drive, new ResearcherTest.FakeTools(), runLog::add, 2, store).run(new Researcher.Ask("How were the gears cut?", "depth", 60, List.of("how were the gears cut?")), "");
        assertTrue(r.done(), r.summary());
        assertEquals(1, declinedAsks.size());
        assertTrue(runLog.contains("pictures: the run's model did not say which parts of the report need a picture (it declined to), so none gets one"), String.join("\n", runLog));
        assertTrue(r.declines().isEmpty(), r.declines().toString()); assertFalse(r.answer().contains("## Declined"), r.answer());
    }

    @Test void aJapaneseAndAGermanPlanAnsweredAsTheRealModelDidTakeTheirOwnLettersAndRefuseEnglish(@TempDir Path tmp) throws Exception {
        // the coordinator's measured parts (2026-12-06): with the copy sentence the run's model wrote the things in the parts' own letters
        String ja = "アンティキティラ島の機械はどこで発見され、その歯車列はどのように天体の動きを示したのか。";
        List<String> jaParts = List.of("アンティキティラ島の沈没船はどこで、いつ発見されたのか。", "アンティキティラ島の機械の歯車列はどのように月の動きを再現したのか。", "この機械の製作者については、どのような仮説があり、なぜ論争が続いているのか。", "発見者のヴァレリオス・スタイスはどのような人物だったのか。");
        String de = "Wo wurde der Mechanismus von Antikythera gefunden, und wie zeigte sein Räderwerk die Bewegung des Mondes?";
        List<String> deParts = List.of("Wo und wann wurde das Wrack von Antikythera gefunden?", "Wie bildete das Räderwerk des Mechanismus von Antikythera die Bewegung des Mondes nach?", "Warum streiten Forscher noch, wer den Mechanismus gebaut hat?");
        List<String> asked = new ArrayList<>();
        RunPictures jaPlan = plan(tmp.resolve("ja"), ja, jaParts, pictures(1, "map", "アンティキティラ島の沈没船", 2, "diagram", "アンティキティラ島の機械の歯車列", 4, "portrait", "ヴァレリオス・スタイス"), asked);
        assertEquals(List.of("アンティキティラ島の沈没船の地図", "アンティキティラ島の機械の歯車列の図", "ヴァレリオス・スタイスの肖像"), jaPlan.planned().stream().map(RunPictures.SectionAsk::what).toList(), "taken in its own letters, searched in Japanese");
        assertTrue(asked.get(0).contains("\"thing\": \"the Strait of Hormuz\"") && !asked.get(0).contains("ホルムズ"), "a Japanese plan: the one example");
        RunPictures dePlan = plan(tmp.resolve("de"), de, deParts, pictures(1, "map", "das Wrack von Antikythera", 2, "diagram", "das Räderwerk des Mechanismus von Antikythera"), asked);
        assertEquals(List.of("a map of das Wrack von Antikythera", "a diagram of das Räderwerk des Mechanismus von Antikythera"), dePlan.planned().stream().map(RunPictures.SectionAsk::what).toList(), "taken in German");
        assertTrue(asked.get(1).contains("\"thing\": \"the Strait of Hormuz\"") && asked.get(1).contains("Copy the thing from the part, in the part's own language and letters, untranslated."), "German is written in Latin letters: the Latin example, the copy sentence");
        // the same plans answered in English, as the ask without the copy sentence had them: refused, each with why
        assertTrue(plan(tmp.resolve("ja-en"), ja, jaParts, pictures(1, "map", "the Antikythera wreck", 2, "diagram", "the gear train of the Antikythera mechanism", 4, "portrait", "Valerios Stais"), new ArrayList<>()).planned().isEmpty(), "English things for Japanese parts");
        assertTrue(plan(tmp.resolve("de-en"), de, deParts, pictures(1, "map", "the Antikythera wreck", 2, "diagram", "the gear train of the Antikythera mechanism"), new ArrayList<>()).planned().isEmpty(), "English things for German parts");
        // Korean, Arabic, Russian and Chinese, as the coordinator measured them: the thing as the part writes it, a particle or a prefix around
        // it in the part left where it is; the same plans in English, or a thing the parts do not hold, refused
        String ko = "서울과 부산의 지하철은 어떻게 다른가?"; List<String> koParts = List.of("서울의 지도는?", "경복궁에서 무엇을 볼 수 있나?", "인천 공항은 어디에 있나?");
        assertEquals(List.of("a map of 서울", "a photograph of 경복궁"), plan(tmp.resolve("ko"), ko, koParts, pictures(1, "map", "서울", 2, "photograph", "경복궁"), new ArrayList<>()).planned().stream().map(RunPictures.SectionAsk::what).toList());
        assertTrue(plan(tmp.resolve("ko-en"), ko, koParts, pictures(1, "map", "Seoul", 2, "photograph", "Gyeongbokgung"), new ArrayList<>()).planned().isEmpty(), "English things for Korean parts");
        assertEquals("\"인천 국제공항\" does not stand as it is written in the part or in the question", RunPictures.notHeld("인천 국제공항", koParts.get(2), ko), "a Korean thing the part does not write");
        assertEquals(List.of("a map of القاهرة"), plan(tmp.resolve("ar"), "ما تاريخ القاهرة؟", List.of("ما أشهر المساجد بالقاهرة؟"), pictures(1, "map", "القاهرة"), new ArrayList<>()).planned().stream().map(RunPictures.SectionAsk::what).toList());
        assertEquals(List.of("a map of Красной площади"), plan(tmp.resolve("ru"), "Что находится на Красной площади?", List.of("Где стоит собор на Красной площади?"), pictures(1, "map", "Красной площади"), new ArrayList<>()).planned().stream().map(RunPictures.SectionAsk::what).toList(), "an inflected Russian phrase, copied whole");
        assertEquals(1, plan(tmp.resolve("zh"), "故宫在哪里？", List.of("故宫博物院有哪些建筑？"), pictures(1, "photograph", "故宫博物院"), new ArrayList<>()).planned().size());
        assertTrue(plan(tmp.resolve("ru-en"), "Что находится на Красной площади?", List.of("Где стоит собор на Красной площади?"), pictures(1, "map", "Red Square"), new ArrayList<>()).planned().isEmpty(), "English for a Russian part");
    }

    /** A plan of {@code parts} under {@code question} with the run's model answering {@code answer}; the asks into {@code asked}. */
    static RunPictures plan(Path lib, String question, List<String> parts, String answer, List<String> asked) throws Exception {
        LibraryStore store = new LibraryStore(lib); store.init();
        ImagesTest.seeingDefault();
        RunPictures pictures = new RunPictures(store, s -> { }, (t, o) -> { });
        pictures.sectionsBy(msgs -> { asked.add(msgs.get(0).path("content").asText()); return answer; });
        pictures.planSections(parts, new Researcher.Ask(question, "depth", 60, parts));
        return pictures;
    }

    @Test void anInitialismInAThingGetsItsMeaningAndTheCallTakesNoTurn(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ImagesTest.seeingDefault();
        List<String> seen = new ArrayList<>();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(seen);
        List<String> asked = new ArrayList<>();
        RunPictures pictures = new RunPictures(store, s -> { }, (t, o) -> { });
        pictures.meaningsBy(Q, msgs -> { String p = msgs.get(0).path("content").asText(); asked.add(p); return p.contains("\"SSE\"") ? "server-sent events" : "unknown"; });
        pictures.sectionsBy(msgs -> pictures(1, "diagram", "the SSE updates"));
        Researcher.Budget budget = new Researcher.Budget(60);
        Researcher.Ask ask = new Researcher.Ask(Q, "depth", 60, PARTS);
        assertEquals(1, pictures.planSections(PARTS, ask, budget));
        assertEquals(0, budget.used(), "the call at the plan takes no turn of its own");
        budget.hold(pictures.sectionTurnsToReserve(budget));
        assertEquals(1, budget.held(), "one turn held, for the one ask");
        pictures.sections(ask, budget);
        assertTrue(seen.stream().anyMatch(q -> q.startsWith("Does this picture show a diagram of the SSE updates, in connection with ") && q.substring(0, q.indexOf('?')).endsWith("(SSE: server-sent events)")), seen.toString());
        assertEquals(1, asked.stream().filter(p -> p.contains("\"SSE\"")).count(), "the meaning asked once, on the ask's own held turn");
    }
}
