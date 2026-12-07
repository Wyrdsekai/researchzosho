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
import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The names a picture step searches are chosen by the run's model among the names the reading found (2026-12-06): the reading takes
 * capitalised words, and thirteen saved runs searched and judged pictures for "Consider", "Keep", "ONE", "Clients SHOULD" and the library's
 * own entry ids, and kept pictures "of" a word. The model answers in JSON; an answer that cannot be read is asked for once more, and then
 * no name is looked for. The run's model, the engines, the fetcher and the seeing model are stood in.
 */
class PictureChoiceTest {
    String home;
    Supplier<List<Images.Engine>> engines; Images.Fetcher fetcher; BiFunction<String, String, Researcher.Drive> drives; BiFunction<ModelEntries.Entry, Images.Fetched, ContentJudge.Reading> check;

    @BeforeEach void isolate(@TempDir Path tmp) {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        engines = Images.ENGINES; fetcher = Images.FETCHER; drives = Vision.DRIVES; check = Images.CHECK;
        Images.ENGINES = () -> List.of(new Images.Engine("Brave", (w, n) -> Images.parseBrave(ImagesTest.fixture("brave-images.json"))), new Images.Engine("SearXNG", (w, n) -> Images.parseSearx(ImagesTest.fixture("searx-images.json"))));
        Images.FETCHER = url -> url.endsWith(".svg") ? new Images.Fetched("<svg/>".getBytes(StandardCharsets.UTF_8), "image/svg+xml") : new Images.Fetched(ImagesTest.square(url), "image/png");
        Images.CHECK = (e, got) -> new ContentJudge.Reading(ContentJudge.Verdict.NO, 0.0, "test");
    }
    @AfterEach void restore() { System.setProperty("user.home", home); Config.invalidate(); Images.ENGINES = engines; Images.FETCHER = fetcher; Vision.DRIVES = drives; Images.CHECK = check; }

    /** The choices among names the last {@link #requests} run asked for, the asks again among them included. */
    static volatile int lastNamesAsks = -1;

    /** A whole run's requests: the seeing model's calls, the run's model's turns and its short calls. The stand-in answers the picture asks in their form. */
    static List<Integer> requests(Path lib, String question, List<String> subs) throws Exception { return requests(lib, question, subs, null, new ArrayList<>()); }

    /**
     * The same, the picture steps' two asks answered by {@code pictureAsks} when it is given (else in their form, {@link
     * ResearcherTest.ScriptedDrive}); the run's short calls and log into {@code calls} and the log.
     */
    static List<Integer> requests(Path lib, String question, List<String> subs, Function<String, String> pictureAsks, List<String> log) throws Exception { return requests(lib, question, subs, pictureAsks, log, new ArrayList<>()); }

    static List<Integer> requests(Path lib, String question, List<String> subs, Function<String, String> pictureAsks, List<String> log, List<String> shortCalls) throws Exception {
        LibraryStore store = new LibraryStore(lib); store.init();
        ImagesTest.seeingDefault();
        List<String> seen = new ArrayList<>();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(seen);
        List<String> turns = new ArrayList<>();   // not "classifies": that is ScriptedDrive's own field, and inside the drive below it would hide this list
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive() {
            @Override public synchronized ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) { turns.add(String.join(",", names(tools))); return super.chat(history, tools, maxTokens, toolChoice); }
            @Override public synchronized String classify(ArrayNode messages, int maxTokens) {
                String p = messages.get(messages.size() - 1).path("content").asText();
                shortCalls.add(p);
                if (pictureAsks != null && (p.startsWith(NAMES_ASK) || p.startsWith(SECTIONS_ASK))) return pictureAsks.apply(p);
                return super.classify(messages, maxTokens);
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, drive, new ResearcherTest.FakeTools(), log::add, 2, store).run(new Researcher.Ask(question, "depth", 60, subs), "");
        assertTrue(r.done(), r.summary());
        lastNamesAsks = (int) shortCalls.stream().filter(p -> p.startsWith(ResearcherTest.ScriptedDrive.NAMES_ASK)).count();
        return List.of(seen.size(), turns.size(), shortCalls.size());
    }

    // ---- pinned on the tree as it stood (12b50450), before the choice ----

    @Test void aRunWhoseQuestionNamesNoNameSendsNotOneRequestMoreThanBefore(@TempDir Path tmp) throws Exception {
        // 12b50450: [6, 7, 2] each (the seeing calls of one search; the critic and the topic check). The choice among names adds nothing to a
        // run with no name; the parts' pictures are now asked of the run's model, one short call more, which this stand-in answers with none
        // for every part: so no section's picture (6 seeing calls fewer where the word lists had "a diagram of the gears")
        assertEquals(List.of(0, 7, 3), requests(tmp.resolve("gears"), "how were the gears cut?", List.of("how were the gears cut?")), "no name and no event: seeing calls, turns, short calls");
        assertEquals(List.of(6, 7, 3), requests(tmp.resolve("fire"), "Tell me about the great fire of 1666.", List.of("Where did the great fire of 1666 start?")), "an event said by a year, no name: its search, as before");
        assertEquals(0, lastNamesAsks, "no name: no choice asked");
    }

    static final String VALERIOS = "Who was Valerios Stais, and what did he find in the Antikythera wreck?";

    @Test void theRequestsOfARunCountedAgainWithAnAnswerInTheFormAndInWords(@TempDir Path tmp) throws Exception {
        // 12b50450: [12, 7, 2]. Answered in the form, every name chosen: the same searches, the choice and the sections' ask one short call each
        assertEquals(List.of(12, 7, 4), requests(tmp.resolve("form"), VALERIOS, List.of("who was Valerios Stais?")), "a person and a place, every name chosen");
        assertEquals(1, lastNamesAsks);
        // answered in words: each ask is made once more, and then no name is looked for and no part gets a picture
        List<String> log = new ArrayList<>();
        assertEquals(List.of(0, 7, 6), requests(tmp.resolve("words"), VALERIOS, List.of("who was Valerios Stais?"), p -> "Here are the names to look for:\n1, 2", log), "two asks each, nothing searched");
        assertEquals(2, lastNamesAsks);
        assertTrue(log.stream().anyMatch(l -> l.startsWith("pictures: the run's model did not choose among the names found (it answered twice, neither time in the form asked for), so none of them is looked for: ")), String.join("\n", log));
        assertTrue(log.contains("pictures: the run's model did not say which parts of the report need a picture (it answered twice, neither time in the form asked for), so none gets one"), String.join("\n", log));
        assertEquals(List.of(0, 7, 4), requests(tmp.resolve("gears"), "how were the gears cut?", List.of("how were the gears cut?"), p -> "None of the parts needs a picture.", new ArrayList<>()), "no name: the sections' ask alone, twice");
    }

    // ---- the choice ----

    static final String JUNK_QUESTION = "Clients SHOULD poll: which MCP clients does Lantern Desk ship at the Hotel Indigo in New Zealand, and is ONE of them REAL?";

    /** One set of picture steps on a question: the run's model's asks, what was searched and judged, the log and the trace. */
    static final class Steps {
        final List<String> asked = new ArrayList<>(), searched = new ArrayList<>(), seen = new ArrayList<>(), log = new ArrayList<>();
        final List<ObjectNode> events = new ArrayList<>();
        RunPictures pictures; Researcher.Budget budget = new Researcher.Budget(60);
        List<String> chain() { return events.stream().filter(o -> o.path("type").asText().equals("picture_chain")).map(o -> o.path("entity").asText() + " | " + o.path("criteria").asText()).toList(); }
        List<String> chained() { return chain().stream().map(l -> l.substring(0, l.indexOf(" | "))).toList(); }
        ObjectNode names() { return events.stream().filter(o -> o.path("type").asText().equals("picture_names")).findFirst().orElse(null); }
        List<String> namesAsks() { return asked.stream().filter(p -> p.startsWith(NAMES_ASK)).toList(); }
        List<String> meaningAsks() { return asked.stream().filter(p -> p.startsWith("A research question uses the letters")).toList(); }
    }

    static final String NAMES_ASK = ResearcherTest.ScriptedDrive.NAMES_ASK, SECTIONS_ASK = ResearcherTest.ScriptedDrive.SECTIONS_ASK;

    /** The steps' pictures with the run's model stood in: the names ask gets {@code choice}, a meaning ask {@code meaning}. */
    static Steps pictures(Path lib, String question, Function<String, String> choice, Function<String, String> meaning) throws Exception {
        LibraryStore store = new LibraryStore(lib); store.init();
        ImagesTest.seeingDefault();
        Steps s = new Steps();
        Images.ENGINES = () -> List.of(new Images.Engine("Brave", (w, n) -> { s.searched.add(w); return Images.parseBrave(ImagesTest.fixture("brave-images.json")); }));
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(s.seen);
        s.pictures = new RunPictures(store, s.log::add, (t, o) -> { synchronized (s.events) { ObjectNode c = o.deepCopy(); c.put("type", t); s.events.add(c); } });
        s.pictures.meaningsBy(question, msgs -> { String p = msgs.get(0).path("content").asText(); s.asked.add(p); return meaning.apply(p); });
        if (choice != null) s.pictures.namesBy(msgs -> { String p = msgs.get(0).path("content").asText(); s.asked.add(p); return choice.apply(p); });
        return s;
    }

    /** The question's own pictures before the workers, with the run's model stood in: the names ask gets {@code choice}, a meaning ask {@code meaning}. */
    static Steps steps(Path lib, String question, Function<String, String> choice, String meaning) throws Exception { return steps(lib, question, choice, meaning, new Researcher.Budget(60)); }

    /** The same, on {@code budget}. */
    static Steps steps(Path lib, String question, Function<String, String> choice, String meaning, Researcher.Budget budget) throws Exception {
        Steps s = pictures(lib, question, choice, p -> meaning);
        s.budget = budget;
        Researcher.Ask ask = new Researcher.Ask(question, "depth", 60, List.of());
        s.budget.hold(RunPictures.CHAIN_ENTITIES);
        s.pictures.first(ask, s.budget, List.of());
        return s;
    }

    /** The numbered lines of a names ask's list, as the model was shown them inside the fence. */
    static List<String> shown(String ask) {
        List<String> out = new ArrayList<>();
        for (String l : ask.substring(ask.indexOf("\nNAMES:\n") + 8).split("\n")) { if (l.startsWith("<<<END " + RunPictures.NAMES_FENCE + " ")) break; if (l.matches("\\d+\\. .*")) out.add(l); }
        return out;
    }

    /** The number of the name in a names ask's list. */
    static int numberOf(String ask, String name) { for (String l : shown(ask)) if (l.substring(l.indexOf(". ") + 2).equals(name)) return Integer.parseInt(l.substring(0, l.indexOf('.'))); return -1; }

    /** The answer that chooses these numbers: {"look_for": [2, 5]}. */
    static String lookFor(int... numbers) { StringBuilder b = new StringBuilder("{\"look_for\": ["); for (int i = 0; i < numbers.length; i++) b.append(i == 0 ? "" : ", ").append(numbers[i]); return b.append("]}").toString(); }

    /** The answer that chooses the names given, by their numbers in the ask's list (a name not in it left out). */
    static Function<String, String> choosing(String... names) { return p -> lookFor(Arrays.stream(names).mapToInt(n -> numberOf(p, n)).filter(n -> n > 0).toArray()); }

    @Test void theNamesFoundAreChosenByTheRunsModelAndOnlyTheChosenAreSearched(@TempDir Path tmp) throws Exception {
        // the model takes the hotel, the country and the protocol by its meaning, and leaves the words
        Steps s = steps(tmp.resolve("lib"), JUNK_QUESTION, choosing("Hotel Indigo", "New Zealand", "MCP (the Model Context Protocol)"), "the Model Context Protocol");
        String ask = s.namesAsks().get(0);
        List<String> shown = shown(ask), names = new ArrayList<>(); for (String l : shown) names.add(l.substring(l.indexOf(". ") + 2));
        // the candidates in today's order, an initialism the question says with its meaning beside it (asked first)
        List<String> today = new ArrayList<>(); for (String n : RunPictures.ranked(JUNK_QUESTION, "")) today.add(n.equals("MCP") ? "MCP (the Model Context Protocol)" : n);
        assertEquals(today, names, "every name the reading found, in today's order");
        assertTrue(names.containsAll(List.of("Hotel Indigo", "New Zealand", "MCP (the Model Context Protocol)", "Lantern Desk", "Clients SHOULD", "ONE", "REAL")), names.toString());
        for (int i = 0; i < shown.size(); i++) assertTrue(shown.get(i).startsWith((i + 1) + ". "), shown.toString());
        assertTrue(s.asked.indexOf(ask) > 0 && s.asked.get(0).startsWith("A research question uses the letters"), "the meanings are asked before the names: " + s.asked);
        // the ask as measured, the list inside the fence page text gets, with its rule sentence
        assertTrue(ask.startsWith(NAMES_ASK + " in the findings and may look for a picture of each. Say which of them name something a picture, a diagram or a map can show and that belongs to this question: a person, a place, an organisation, a product, an object, or a system or standard whose diagram a reader would want. A word that only opens a sentence, a word written in capitals for emphasis, a code, an amount, a heading or a phrase is not such a name.\n\nQUESTION:\n" + JUNK_QUESTION + "\n\nNAMES:\n" + Fence.open(RunPictures.NAMES_FENCE) + "\n1. "), ask);
        assertTrue(ask.endsWith("\n" + Fence.close(RunPictures.NAMES_FENCE) + "\n" + Fence.rule(RunPictures.NAMES_FENCE) + "\n\nAnswer with JSON only, in this form: {\"look_for\": [2, 5], \"people\": [5]} with the numbers of the names to look for, and among those the numbers that name a person; {\"look_for\": [], \"people\": []} when there is none."), ask);
        // only the chosen are searched, in the list's order, the subject the longest of them
        List<String> chosenInOrder = new ArrayList<>(); for (String n : names) if (List.of("Hotel Indigo", "New Zealand", "MCP (the Model Context Protocol)").contains(n)) chosenInOrder.add(n.replace(" (the Model Context Protocol)", ""));
        assertEquals(chosenInOrder, s.chained(), s.chain().toString());
        assertEquals("Hotel Indigo", s.pictures.subject(new Researcher.Ask(JUNK_QUESTION, "depth", 60, List.of())), "the longest of the chosen");
        assertTrue(s.searched.stream().noneMatch(w -> w.contains("SHOULD") || w.contains("ONE") || w.contains("REAL")), s.searched.toString());
        // the trace and the log sentence that names what was left out
        ObjectNode traced = s.names();
        assertEquals("the question's names", traced.path("step").asText());
        assertEquals(shown.size(), traced.path("candidates").size());
        assertEquals(3, traced.path("chosen").size()); assertEquals(shown.size() - 3, traced.path("not_taken").size());
        assertFalse(traced.has("answer_again"), "an answer in the form is not asked for again");
        String line = s.log.stream().filter(l -> l.startsWith("pictures: of the names found, ")).findFirst().orElseThrow();
        assertTrue(line.contains(" were not taken for things a picture can show; looked for: ") && line.contains("Clients SHOULD") && line.contains("REAL") && line.endsWith(String.join(", ", chosenInOrder.subList(0, 2)) + " and " + chosenInOrder.get(2)), line);
    }

    @Test void aRealNameBehindWordsIsReachedAndTheStepsLimitHolds(@TempDir Path tmp) throws Exception {
        // after the workers: four phrases the findings say often, the real name once and last; today the step looked at the first three only
        Steps s = steps(tmp.resolve("lib"), "Who was Valerios Stais?", choosing("Valerios Stais", "National Archaeological Museum"), "unknown");
        StringBuilder ev = new StringBuilder("SUB-QUESTION: who?\nSUMMARY: s\nEVIDENCE:\n");
        String[][] said = {{"Exclusive Interview", "5"}, {"Best Available Rate", "4"}, {"Task Queue Manager", "3"}, {"Night Shift Report", "2"}, {"National Archaeological Museum", "1"}};
        int k = 0; for (String[] x : said) for (int i = 0; i < Integer.parseInt(x[1]); i++) ev.append("- The notes name the ").append(x[0]).append(" again — source: https://example.org/").append(k++).append('\n');
        Researcher.Budget late = new Researcher.Budget(60); late.hold(3);
        s.pictures.later(new Researcher.Ask("Who was Valerios Stais?", "depth", 60, List.of()), ev.toString(), late, List.of());
        String ask = s.namesAsks().stream().filter(p -> p.contains("Exclusive Interview")).findFirst().orElseThrow();
        assertEquals(List.of("1. Exclusive Interview", "2. Best Available Rate", "3. Task Queue Manager", "4. Night Shift Report", "5. National Archaeological Museum"), shown(ask), "the findings' names in today's order, past the three the step searches");
        assertEquals(List.of("Valerios Stais | Valerios Stais", "National Archaeological Museum | National Archaeological Museum, in connection with Valerios Stais"), s.chain(), "the real name, wherever it stood in the list");
        Steps all = steps(tmp.resolve("all"), JUNK_QUESTION, p -> ResearcherTest.ScriptedDrive.everyName(p), "the Model Context Protocol");
        assertEquals(RunPictures.CHAIN_ENTITIES, all.chain().size(), "every name chosen: the first three in the list's order are searched, as before");
        assertEquals(RunPictures.entities(JUNK_QUESTION, ""), all.chained());
    }

    @Test void anAnswerIsReadAsItsJsonObjectAndNothingElse() {
        // the form, and the form inside words or a code fence
        assertEquals(List.of(2, 4), RunPictures.chosenNumbers("{\"look_for\": [2, 4]}", 5));
        assertEquals(List.of(2, 4), RunPictures.chosenNumbers("```json\n{\"look_for\": [4, 2, 2]}\n```", 5), "each number once, in the list's order");
        assertEquals(List.of(2), RunPictures.chosenNumbers("Here is my answer: {\"look_for\": [7, 2, 0, -1]} as asked.", 5), "a number outside the list is left out");
        assertEquals(List.of(2, 3), RunPictures.chosenNumbers("{\"look_for\": [\"2\", 3.0]}", 5), "a whole number written as a string or with a point");
        assertEquals(List.of(), RunPictures.chosenNumbers("{\"look_for\": []}", 5), "none");
        assertEquals(List.of(), RunPictures.chosenNumbers("{\"look_for\": [7]}", 5), "only numbers outside the list: none, not every name");
        assertEquals(List.of(1), RunPictures.chosenNumbers("{\"note\": \"{look_for}\"} {\"look_for\": [3]} {\"look_for\": [1]}", 5), "the last object that holds the list");
        assertEquals(List.of(1), RunPictures.chosenNumbers("The form is {\"look_for\": [2, 5]}; my answer: {\"look_for\": [1]}", 5), "an answer that says the form over first is read by its answer, not the form's example");
        assertEquals(List.of(3), RunPictures.chosenNumbers("{\"answer\": {\"look_for\": [3]}}", 5), "the object that holds the list, inside another");
        assertEquals(List.of(2), RunPictures.chosenNumbers("{\"look_for\": [2]} and then {\"look_for\": [3,", 5), "an object cut off at the end is none: the last whole one");
        // the reviewer's answer shapes, each of which the line reading took for a choice or for everything: none is readable now
        for (String unreadable : new String[]{"Here are the names to look for:\n2, 4", "None of the 7 names is a thing a picture can show", "I cannot choose from these 5 names", "3 of them: 1, 2 and 4",
                "I'd pick 2 (Hotel Indigo); 5 is a code", "2. Orla Venning\n4. Lantern Desk", "1-5", "N/A", "0", "All of them", "[2, 4]", "{\"look_for\": \"2, 4\"}", "{\"look_for\": [2, \"Hotel Indigo\"]}",
                "{\"pictures\": [2]}", "{}", "{\"look_for\": [2,", "", null})
            assertNull(RunPictures.chosenNumbers(unreadable, 5), String.valueOf(unreadable));
    }

    @Test void anAnswerThatCannotBeReadIsAskedForOnceMoreAndThenNoNameIsLookedFor(@TempDir Path tmp) throws Exception {
        // a preamble the line reading took as "fall back to every name": asked once more, and the second answer in the form is the choice
        List<String> answers = new ArrayList<>(List.of("Here are the names to look for:\n2, 4", "{\"look_for\": [" + "]}"));
        Steps again = steps(tmp.resolve("again"), JUNK_QUESTION, p -> answers.isEmpty() ? "" : answers.remove(0), "the Model Context Protocol");
        assertEquals(2, again.namesAsks().size());
        assertEquals(again.namesAsks().get(0) + RunPictures.AGAIN, again.namesAsks().get(1), "the same ask, and one sentence more");
        assertTrue(RunPictures.AGAIN.endsWith("Answer with the JSON alone, with no words before or after it."), RunPictures.AGAIN);
        assertTrue(again.chain().isEmpty(), "the second answer chose none: " + again.chain());
        assertEquals("Here are the names to look for:\n2, 4", again.names().path("answer").asText()); assertEquals("{\"look_for\": []}", again.names().path("answer_again").asText());
        Steps second = steps(tmp.resolve("second"), JUNK_QUESTION, new Function<>() { int n = 0; public String apply(String p) { return n++ == 0 ? "N/A" : lookFor(numberOf(p, "Hotel Indigo")); } }, "the Model Context Protocol");
        assertEquals(List.of("Hotel Indigo"), second.chained(), "read from the second answer");
        // the reviewer's shapes, twice: NO name is looked for, the log says so, and there is no subject to search beside
        for (String unreadable : List.of("Here are the names to look for:\n2, 4", "None of the 7 names is a thing a picture can show", "All of them", "")) {
            Steps s = steps(tmp.resolve("u" + Integer.toHexString(unreadable.hashCode())), JUNK_QUESTION, p -> unreadable, "the Model Context Protocol");
            assertEquals(2, s.namesAsks().size(), unreadable);
            assertTrue(s.chain().isEmpty() && s.searched.isEmpty(), "\"" + unreadable + "\": " + s.chain());
            assertEquals("", s.pictures.subject(new Researcher.Ask(JUNK_QUESTION, "depth", 60, List.of())), "nothing chosen: no subject");
            String why = unreadable.isEmpty() ? "it gave no answer, asked twice" : "it answered twice, neither time in the form asked for";
            assertTrue(s.log.stream().anyMatch(l -> l.startsWith("pictures: the run's model did not choose among the names found (" + why + "), so none of them is looked for: ") && l.contains("Clients SHOULD") && l.contains("Hotel Indigo")), s.log.toString());
            assertEquals(why, s.names().path("not_chosen").asText());
            assertEquals(0, s.names().path("chosen").size());
            assertEquals(unreadable, s.names().path("answer_again").asText());
        }
        // "none" in the form looks for nothing and leaves no subject
        Steps none = steps(tmp.resolve("none"), JUNK_QUESTION, p -> "{\"look_for\": []}", "the Model Context Protocol");
        assertTrue(none.chain().isEmpty() && none.namesAsks().size() == 1, none.chain().toString());
        assertEquals("", none.pictures.subject(new Researcher.Ask(JUNK_QUESTION, "depth", 60, List.of())), "the model chose none: no subject");
        assertTrue(none.log.stream().anyMatch(l -> l.startsWith("pictures: of the names found, ") && l.endsWith("; none is looked for")), none.log.toString());
    }

    @Test void aFailedOrDeclinedChoiceLooksForNoNameIsNotAskedAgainAndIsNoDeclinedPart(@TempDir Path tmp) throws Exception {
        Steps failed = steps(tmp.resolve("failed"), JUNK_QUESTION, p -> { throw new IllegalStateException("the server went away"); }, "the Model Context Protocol");
        assertTrue(failed.chain().isEmpty(), failed.chain().toString());
        assertEquals(1, failed.namesAsks().size(), "a failed call is not asked again");
        assertTrue(failed.log.stream().anyMatch(l -> l.startsWith("pictures: the run's model did not choose among the names found (the call to it failed), so none of them is looked for: ")), failed.log.toString());
        Steps declined = steps(tmp.resolve("declined"), JUNK_QUESTION, p -> { throw new Declined("stand-in", "I will not.", Declined.How.WORDS); }, "the Model Context Protocol");
        assertTrue(declined.chain().isEmpty(), declined.chain().toString());
        assertEquals(1, declined.namesAsks().size(), "a decline is not asked again");
        assertTrue(declined.log.stream().anyMatch(l -> l.startsWith("pictures: the run's model did not choose among the names found (it declined to), so none of them is looked for: ")), declined.log.toString());
        Steps late = steps(tmp.resolve("late"), JUNK_QUESTION, new Function<>() { int n = 0; public String apply(String p) { if (n++ == 0) return "N/A"; throw new Declined("stand-in", "I will not.", Declined.How.WORDS); } }, "the Model Context Protocol");
        assertTrue(late.chain().isEmpty());
        assertEquals("it declined to", late.names().path("not_chosen").asText()); assertEquals("N/A", late.names().path("answer").asText());
        // a whole run whose judgment seat declines the choice: no name looked for, no Declined section, nothing declined in the run's record
        LibraryStore store = new LibraryStore(tmp.resolve("run")); store.init();
        ImagesTest.seeingDefault();
        List<String> seen = new ArrayList<>();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(seen);
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive() {
            @Override public synchronized String classify(ArrayNode messages, int maxTokens) {
                if (messages.get(messages.size() - 1).path("content").asText().startsWith(NAMES_ASK)) throw new Declined("stand-in", "I will not.", Declined.How.WORDS);
                return super.classify(messages, maxTokens);
            }
        };
        drive.criticWantsMore = false;
        List<String> log = new ArrayList<>();
        var r = new Researcher(drive, drive, new ResearcherTest.FakeTools(), log::add, 2, store).run(new Researcher.Ask(VALERIOS, "depth", 60, List.of("who was Valerios Stais?")), "");
        assertTrue(r.done(), r.summary());
        assertTrue(log.stream().anyMatch(l -> l.startsWith("pictures: the run's model did not choose among the names found (it declined to), so none of them is looked for: ")), String.join("\n", log));
        assertTrue(seen.isEmpty(), "nothing searched, nothing judged: " + seen);
        assertTrue(r.declines().isEmpty(), r.declines().toString()); assertFalse(r.answer().contains("## Declined"), r.answer());
    }

    @Test void theChoiceTakesNoTurnOfItsOwnAndAStepWithNoNameAsksNothing(@TempDir Path tmp) throws Exception {
        Steps chosen = steps(tmp.resolve("a"), JUNK_QUESTION, p -> ResearcherTest.ScriptedDrive.everyName(p), "the Model Context Protocol");
        Steps without = steps(tmp.resolve("b"), JUNK_QUESTION, null, "the Model Context Protocol");
        assertEquals(without.budget.used(), chosen.budget.used(), "the same turns with the choice as without it: it rides on the step's turn");
        assertEquals(without.chain(), chosen.chain());
        Steps one = steps(tmp.resolve("one"), "Who was Orin Zatkin?", p -> "{\"look_for\": []}", "unknown");
        assertEquals(1, one.namesAsks().size(), "one candidate is still put to the model");
        Steps event = steps(tmp.resolve("event"), "Tell me about the great fire of 1666.", p -> "{\"look_for\": []}", "unknown");
        assertTrue(event.asked.isEmpty(), "an event said by a year is no name the reading took: nothing asked");
        assertEquals(List.of("great fire 1666 | great fire 1666"), event.chain());
        Steps no = steps(tmp.resolve("no"), "how were the gears cut?", p -> "{\"look_for\": []}", "unknown");
        assertTrue(no.asked.isEmpty() && no.chain().isEmpty(), "no name, no ask");
        // a step that cannot take a turn asks nothing: the choice rides on the step's turn
        Researcher.Budget spent = new Researcher.Budget(4); spent.take(); spent.take();
        Steps broke = steps(tmp.resolve("spent"), JUNK_QUESTION, p -> lookFor(1), "the Model Context Protocol", spent);
        assertTrue(broke.namesAsks().isEmpty(), broke.asked.toString());
        assertTrue(broke.log.stream().anyMatch(l -> l.startsWith("pictures: no turn left for pictures of ")), broke.log.toString());
        // a name a choice left out is not put to the model again after the workers
        Steps left = steps(tmp.resolve("left"), JUNK_QUESTION, p -> "{\"look_for\": []}", "the Model Context Protocol");
        Researcher.Budget late = new Researcher.Budget(60); late.hold(3);
        left.pictures.later(new Researcher.Ask(JUNK_QUESTION, "depth", 60, List.of()), "SUB-QUESTION: x\nSUMMARY: s\nEVIDENCE:\n- nothing named here — source: https://example.org/a\n", late, List.of());
        assertEquals(1, left.namesAsks().size(), "the question's names were chosen among once: " + left.asked);
    }

    @Test void aMeaningIsAskedBeforeTheChoiceOnlyForAnInitialismTheQuestionSays(@TempDir Path tmp) throws Exception {
        String q = "Which MCP clients does Lantern Desk ship, and is ONE of them REAL?";
        Steps s = pictures(tmp.resolve("lib"), q, p -> lookFor(), p -> p.contains("\"MCP\"") ? "the Model Context Protocol" : p.contains("\"ONE\"") ? "Online Network Exchange" : "unknown");
        // the candidates as a later step might hold them: the question's initialisms, and one only the findings raise
        List<String> got = s.pictures.choose(new Researcher.Ask(q, "depth", 60, List.of()), List.of("MCP", "SSE", "Lantern Desk", "ONE"), "- Lantern Desk streams over SSE — source: https://example.org/a", 3, List.of(), false);
        assertEquals(List.of(), got);
        List<String> meanings = s.meaningAsks();
        assertEquals(2, meanings.size(), "MCP and ONE stand in the question; SSE only in the findings: " + meanings);
        assertTrue(meanings.stream().noneMatch(p -> p.contains("\"SSE\"")), meanings.toString());
        assertEquals(List.of("1. MCP (the Model Context Protocol)", "2. SSE", "3. Lantern Desk", "4. ONE (Online Network Exchange)"), shown(s.namesAsks().get(0)),
                "the one the findings raise is shown bare; a shouted word of the question still gets the meaning the model gives it, as the ruling keeps");
        assertTrue(RunPictures.inQuestion("MCP", q) && !RunPictures.inQuestion("SSE", q) && !RunPictures.inQuestion("MC", q), "a word of its own, not inside another");
    }

    @Test void aNameTheFindingsRaiseIsAtMostSixWordsAndSixtyCharactersAndTheQuestionsOwnAreAsWritten(@TempDir Path tmp) throws Exception {
        assertTrue(RunPictures.candidate("Hollow Bay Regional Maritime History Museum"), "six words");
        assertFalse(RunPictures.candidate("Hollow Bay Regional Maritime History Museum Trust"), "seven words");
        assertTrue(RunPictures.candidate("x".repeat(60))); assertFalse(RunPictures.candidate("x".repeat(61)));
        assertFalse(RunPictures.candidate("Zatkinomatic Hyperconvergent Orchestration Infrastructure Laboratories"), "five words, seventy characters");
        // after the workers: a page's Title Case run of seven words, or of seventy characters, is no candidate; a name of six words is
        String longChars = "Zatkinomatic Hyperconvergent Orchestration Infrastructure Laboratories", sevenWords = "Lantern Desk Extended Release Channel Program Office", six = "Hollow Bay Regional Maritime History Museum";
        Steps s = steps(tmp.resolve("lib"), "Who was Orin Zatkin?", p -> "{\"look_for\": []}", "unknown");
        StringBuilder ev = new StringBuilder("SUB-QUESTION: who?\nSUMMARY: s\nEVIDENCE:\n");
        for (String n : List.of(longChars, sevenWords, six))
            for (int i = 0; i < 2; i++) ev.append("- The notes name ").append(n).append(" here — source: https://example.org/").append(Integer.toHexString(n.hashCode())).append(i).append('\n');
        List<String> read = RunPictures.ranked("Who was Orin Zatkin?", ev.toString());
        assertTrue(read.containsAll(List.of(longChars, sevenWords, six)), "the reading takes all three as names; the bound is what leaves two out: " + read);
        Researcher.Budget late = new Researcher.Budget(60); late.hold(3);
        s.pictures.later(new Researcher.Ask("Who was Orin Zatkin?", "depth", 60, List.of()), ev.toString(), late, List.of());
        String ask = s.namesAsks().get(s.namesAsks().size() - 1);
        assertEquals(List.of("1. " + six), shown(ask));
        // the question's own names are the person's words: put to the model as written, however long
        String q = "Did Orin Zatkin fund the " + sevenWords + "?";
        Steps own = steps(tmp.resolve("own"), q, p -> "{\"look_for\": []}", "unknown");
        List<String> ownShown = new ArrayList<>(); for (String l : shown(own.namesAsks().get(0))) ownShown.add(l.substring(l.indexOf(". ") + 2));
        assertTrue(ownShown.containsAll(List.of("Orin Zatkin", sevenWords)), ownShown.toString());
        String rail = "What is the Long Island Rail Road Penn Station Access Project?";
        Steps railway = steps(tmp.resolve("rail"), rail, choosing("Long Island Rail Road Penn Station Access Project"), "unknown");
        assertEquals(List.of("Long Island Rail Road Penn Station Access Project"), railway.chained(), "a real name of eight words, chosen and looked for");
    }

    @Test void aRunsSubjectIsOnlyEverANameTheRunsModelChose(@TempDir Path tmp) throws Exception {
        // a question typed in capitals reads as one long name: it is put to the model, which drops it (the stand-in answers as it would),
        // and then no section's ask is made "in connection with" the question's words
        String shout = "WHAT DID ACME CORP SAY ABOUT ORIN ZATKIN?";
        List<String> parts = List.of("Where are the access tunnels?");
        Steps s = pictures(tmp.resolve("shout"), shout, p -> "{\"look_for\": []}", p -> "unknown");
        Researcher.Ask ask = new Researcher.Ask(shout, "depth", 60, parts);
        Researcher.Budget budget = new Researcher.Budget(60);
        s.pictures.sectionsBy(msgs -> "{\"pictures\": [{\"part\": 1, \"kind\": \"diagram\", \"thing\": \"the access tunnels\"}]}");
        s.pictures.questionNames(parts, ask, budget, List.of());
        List<String> numbered = new ArrayList<>(); List<String> ranked = RunPictures.ranked(shout, ""); for (int i = 0; i < ranked.size(); i++) numbered.add((i + 1) + ". " + ranked.get(i));
        assertEquals(numbered, shown(s.namesAsks().get(0)), "put to the model as it reads");
        assertTrue(ranked.stream().anyMatch(n -> n.split("\\s+").length > RunPictures.CANDIDATE_WORDS), "a name longer than the findings' bound: " + ranked);
        assertEquals("", s.pictures.subject(ask), "dropped: no subject (was: the whole question)");
        assertEquals(1, s.pictures.planSections(parts, ask, budget));
        budget.hold(1);
        s.pictures.sections(ask, budget);
        List<String> criteria = s.events.stream().filter(o -> o.path("type").asText().equals("picture_for") && !o.path("criteria").asText().isEmpty()).map(o -> o.path("criteria").asText()).toList();
        assertEquals(List.of("a diagram of the access tunnels"), criteria, "the section's ask in no connection");
        // with a model to ask, no choice made is no subject: here no turn was left at the plan
        Steps broke = pictures(tmp.resolve("broke"), "Who was Orin Zatkin?", p -> lookFor(1), p -> "unknown");
        Researcher.Budget spent = new Researcher.Budget(4); spent.take(); spent.take();
        Researcher.Ask zatkin = new Researcher.Ask("Who was Orin Zatkin?", "depth", 4, List.of());
        broke.pictures.questionNames(List.of(), zatkin, spent, List.of());
        assertTrue(broke.namesAsks().isEmpty());
        assertEquals("", broke.pictures.subject(zatkin), "no choice made: no subject (was: Orin Zatkin, unchosen)");
        // with no model to ask (a direct caller, a test), the longest of the question's names, as before
        Steps none = pictures(tmp.resolve("none"), "Who was Orin Zatkin?", null, p -> "unknown");
        assertEquals("Orin Zatkin", none.pictures.subject(zatkin));
    }

    @Test void theQuestionsNamesAreChosenAtThePlanBeforeTheSectionsAreAsked(@TempDir Path tmp) throws Exception {
        // the review's case: the sections want a portrait of the person, and the choice takes the company only. Asked the other way round,
        // the portrait was skipped as "looked for already", and then the choice left him out: no picture of him anywhere
        String q = "Who is Orin Zatkin, and what does Zatkin Labs make?";
        List<String> log = new ArrayList<>(), calls = new ArrayList<>();
        Function<String, String> model = p -> p.startsWith(NAMES_ASK) ? choosing("Zatkin Labs").apply(p) : "{\"pictures\": [{\"part\": 1, \"kind\": \"portrait\", \"thing\": \"Orin Zatkin\"}]}";
        requests(tmp.resolve("lib"), q, List.of("Who is Orin Zatkin?", "What does Zatkin Labs make?"), model, log, calls);
        int names = -1, sections = -1;
        for (int i = 0; i < calls.size(); i++) { if (calls.get(i).startsWith(NAMES_ASK) && names < 0) names = i; if (calls.get(i).startsWith(SECTIONS_ASK) && sections < 0) sections = i; }
        assertTrue(names >= 0 && sections > names, "the choice first, then the sections: " + calls.stream().map(c -> c.substring(0, Math.min(60, c.length()))).toList());
        assertEquals(1, calls.stream().filter(c -> c.startsWith(NAMES_ASK)).count(), "the question's names chosen once, at the plan");
        String chose = log.stream().filter(l -> l.startsWith("pictures: of the names found, ")).findFirst().orElseThrow();
        assertEquals("pictures: of the names found, Orin Zatkin was not taken for things a picture can show; looked for: Zatkin Labs", chose);
        String plan = log.stream().filter(l -> l.startsWith("pictures: the run's model asked for a picture for ")).findFirst().orElseThrow();
        assertEquals("pictures: the run's model asked for a picture for 1 of the 2 parts of the report: \"a portrait of Orin Zatkin\" for \"Who is Orin Zatkin?\", before the write-up", plan);
        assertTrue(log.indexOf(chose) < log.indexOf(plan), "chosen before the sections were asked");
        assertTrue(log.contains("pictures: 2 turns kept back from the workers for pictures of Zatkin Labs and for the sections on 1 sub-question, so the step after them has its turns"), "the held turns name the chosen: " + String.join("\n", log));
        assertTrue(log.stream().anyMatch(l -> l.startsWith("pictures: a picture for \"Who is Orin Zatkin?\" (a portrait of Orin Zatkin): ")), "his portrait is looked for: " + String.join("\n", log));
        assertTrue(log.stream().anyMatch(l -> l.startsWith("pictures: \"Zatkin Labs\" searched because the question names Zatkin Labs")), String.join("\n", log));
    }

    @Test void theTurnsHeldAndTheLineAboutThemGoByTheNamesChosen(@TempDir Path tmp) throws Exception {
        // the last of the question's names chosen, so the line cannot name it by standing first among them
        List<String> before = RunPictures.entities(JUNK_QUESTION, "");
        String last = before.get(before.size() - 1);
        assertNotEquals(before.get(0), last);
        Steps s = steps(tmp.resolve("lib"), JUNK_QUESTION, choosing(last, last + " (the Model Context Protocol)"), "the Model Context Protocol");
        Researcher.Ask ask = new Researcher.Ask(JUNK_QUESTION, "depth", 60, List.of());
        assertEquals(List.of(last), s.chained(), s.chain().toString());
        assertEquals(1, s.pictures.turnsToReserve(ask, new Researcher.Budget(60), List.of()), "one turn, for the one name chosen; " + before.size() + " before the choice");
        assertEquals("pictures: 1 turn kept back from the workers for pictures of " + last + ", so the step after them has its turn", s.pictures.reservedLine(ask, 1, 0));
    }

    @Test void everyClassifyCallOfARunNamesItsAsk(@TempDir Path tmp) throws Exception {
        // a kept answer is found by the name of the ask it answered (2026-12-06): a run with pictures, a plan of its own and a cited report
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ImagesTest.seeingDefault();
        Vision.DRIVES = (d, m) -> RunPicturesTest.eyesFor(new ArrayList<>());
        List<String> asks = new ArrayList<>(), tokens = new ArrayList<>();
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive() {
            @Override public synchronized String classify(ArrayNode messages, int maxTokens) {
                String p = messages.get(messages.size() - 1).path("content").asText();
                asks.add(Checkpoint.askNow() + " <- " + p.substring(0, Math.min(50, p.length())).replace('\n', ' '));
                tokens.add(Checkpoint.askNow() + "=" + maxTokens);
                return super.classify(messages, maxTokens);
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, drive, new ResearcherTest.FakeTools(), s -> { }, 2, store).run(new Researcher.Ask("Which MCP clients does Lantern Desk ship, and who is Orin Zatkin?", "depth", 60, List.of()), "");
        assertTrue(r.done(), r.summary());
        assertTrue(asks.stream().noneMatch(a -> a.startsWith("null <- ")), "a classify call with no name: " + asks);
        List<String> names = asks.stream().map(a -> a.substring(0, a.indexOf(" <- "))).distinct().toList();
        assertEquals(List.of("plan", "picture-meaning", "picture-names", "picture-sections", "critic", "topic-check"), names, "in the run's order: " + asks);
        assertTrue(tokens.contains("picture-names=120"), "the choice may write 120 tokens, room for an answer laid out over lines: " + tokens);
    }

    @Test void theLibrarysOwnEntryIdsAreNeverAName() {
        for (String id : List.of("I-0272", "J-0335", "F-1338", "F-0131-the-gears-were-cut", "I-0042-a-report", "A-0012")) assertTrue(RunPictures.isLibraryId(id), id);
        for (String name : List.of("F-16", "B-52", "SEP-2663", "Orin Zatkin", "I-95", "T-1000", "B-1900", "C-3000", "M-1911", "K-2048-a-key")) assertFalse(RunPictures.isLibraryId(name), name);
        String q = "Follow-up to I-0272 (the tasks report): which Lantern Desk builds declare the extension?";
        assertFalse(RunPictures.ranked(q, "").contains("I-0272"), RunPictures.ranked(q, "").toString());
        assertEquals("Lantern Desk", RunPictures.subjectOf(q), "was: I-0272");
        assertFalse(RunPictures.ranked("Who was Orin Zatkin?", "SUB-QUESTION: x\nEVIDENCE:\n- As report I-0272 said, Orin Zatkin built it — source: https://example.org/a\n").contains("I-0272"));
        assertTrue(RunPictures.ranked("How was the T-1000 shown in the 1991 poster?", "").contains("T-1000"), "a name of a letter and four digits that is no letter of the library's: " + RunPictures.ranked("How was the T-1000 shown in the 1991 poster?", ""));
    }
}
