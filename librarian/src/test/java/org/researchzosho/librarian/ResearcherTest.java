package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.researchzosho.tools.Tool;
import org.junit.jupiter.api.Test;
import org.researchzosho.drive.DriveClient;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.Set;
import java.util.TreeSet;
/**
 * The library's own overnight runner, scripted end to end without a model or a network: the plan
 * comes from the brief, workers note evidence with locators, the critic owns the second round, the
 * synthesis writes sections, the shared budget is honest, and the shelf admits or refuses.
 */
class ResearcherTest {

    private static final ObjectMapper J = new ObjectMapper();

    /** Fake web tools: a search that lists one URL, a fetch that returns text for it. */
    static final class FakeTools implements Researcher.Tools {
        final AtomicInteger fetches = new AtomicInteger();
        @Override public List<Tool> web(String focus) {
            Tool search = tool("web_search", "search", "query", a -> "1. Example source — https://example.org/" + a.path("query").asText("q").replaceAll("\\W+", "-"));
            Tool fetch = tool("web_fetch", "fetch", "url", a -> { fetches.incrementAndGet(); return "TEXT of " + a.path("url").asText() + ": the Antikythera gears were cut by hand with files."; });
            return List.of(search, fetch);
        }
        @Override public BooleanSupplier exhausted() { return () -> false; }
    }

    interface Exec { String run(JsonNode a) throws Exception; }

    static Tool tool(String name, String desc, String arg, Exec exec) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return desc; }
            @Override public ObjectNode parametersSchema(ObjectMapper j) {
                ObjectNode p = j.createObjectNode(); p.put("type", "object");
                p.putObject("properties").putObject(arg).put("type", "string");
                p.putArray("required").add(arg); return p;
            }
            @Override public String execute(JsonNode a) throws Exception { return exec.run(a); }
            @Override public boolean fromOutside(JsonNode a) { return true; }   // a stand-in for a tool of the web: what it answers came from outside
        };
    }

    /**
     * A scripted drive. Each worker: search → fetch → note → done. The synthesis: two sections → done.
     * Only-`done` turns are honoured. Every call is recorded (tool names offered + history size).
     */
    static class ScriptedDrive implements Researcher.Drive {
        // the page its reader opens, as a real search would have named it (the stand-in searches name their pages by the query): the library
        // opens for a model only an address a result gave (2026-11-18)
        { GivenAddresses.received("1. Example source — https://example.org/gears"); }
        final List<String> offered = new CopyOnWriteArrayList<>();
        final List<String> classifies = new CopyOnWriteArrayList<>();
        final List<ArrayNode> histories = new CopyOnWriteArrayList<>();
        int criticRounds = 0;
        boolean criticWantsMore = true;

        /** How the picture steps' two asks begin: which of the names found a picture is looked for, and what picture each part needs. */
        static final String NAMES_ASK = "A research report is being written for the question below. The program found these names", SECTIONS_ASK = "A research report is being written for the question below, in the parts listed";

        /** The names this stand-in says are people when it chooses among names: none unless a test names them. */
        Set<String> people = Set.of();

        /** The answer that chooses every name of a names ask's list: {"look_for": [1, 2, …]}, no name a person. */
        static String everyName(String prompt) { return everyName(prompt, Set.of()); }

        /** The same, saying which of the names are people: {"look_for": [1, 2, …], "people": [2]}. */
        static String everyName(String prompt, Set<String> people) {
            List<String> listed = prompt.substring(prompt.indexOf("\nNAMES:\n")).lines().filter(l -> l.matches("\\d+\\. .*")).toList();
            StringBuilder b = new StringBuilder("{\"look_for\": ["), p = new StringBuilder();
            for (int i = 1; i <= listed.size(); i++) {
                b.append(i == 1 ? "" : ", ").append(i);
                if (people.contains(listed.get(i - 1).substring(listed.get(i - 1).indexOf(". ") + 2))) p.append(p.isEmpty() ? "" : ", ").append(i);
            }
            return b.append("]").append(people.isEmpty() ? "" : ", \"people\": [" + p + "]").append("}").toString();
        }

        static List<String> names(ArrayNode tools) {
            List<String> n = new ArrayList<>();
            for (JsonNode t : tools) n.add(t.path("function").path("name").asText());
            return n;
        }

        static int assistantTurns(ArrayNode history) {
            int n = 0;
            for (JsonNode m : history) if ("assistant".equals(m.path("role").asText())) n++;
            return n;
        }

        static ObjectNode call(String name, ObjectNode args) {
            ObjectNode m = J.createObjectNode(); m.put("role", "assistant"); m.putNull("content");
            ObjectNode c = m.putArray("tool_calls").addObject();
            c.put("id", "c" + System.nanoTime()); c.put("type", "function");
            ObjectNode f = c.putObject("function"); f.put("name", name); f.put("arguments", args.toString());
            return m;
        }

        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            List<String> n = names(tools);
            offered.add(String.join(",", n));
            histories.add(history.deepCopy());
            if (n.equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "closed on the deadline"));
            int turn = assistantTurns(history) + 1;
            if (n.contains("write_section")) {
                return switch (turn) {
                    case 1 -> call("write_section", J.createObjectNode().put("heading", "Answer").put("text", "The gears were cut by hand (https://example.org/gears). "
                            + "The source describes files and a dividing plate; the tooth profiles are triangular and irregular, which is what hand "
                            + "cutting leaves. No source claims a machine, and none names the workshop, so who cut them stays open."));
                    case 2 -> call("write_section", J.createObjectNode().put("heading", "Sources").put("text", "https://example.org/gears"));
                    default -> call("done", J.createObjectNode().put("summary", "one source only"));
                };
            }
            return switch (turn) {
                case 1 -> call("web_search", J.createObjectNode().put("query", "antikythera gears"));
                case 2 -> call("web_fetch", J.createObjectNode().put("url", "https://example.org/gears"));
                case 3 -> call("note", J.createObjectNode().put("claim", "the gears were cut by hand with files").put("source", "https://example.org/gears").put("quote", "cut by hand with files"));
                default -> call("done", J.createObjectNode().put("summary", "hand-cut, one source"));
            };
        }

        @Override public String classify(ArrayNode messages, int maxTokens) {
            String prompt = messages.get(messages.size() - 1).path("content").asText();
            classifies.add(prompt.substring(0, Math.min(40, prompt.length())));
            if (prompt.contains("Decompose")) return "[\"how were the gears cut?\", \"who cut them?\"]";
            if (prompt.contains("reviewing research COVERAGE")) {
                criticRounds++;
                return criticWantsMore && criticRounds == 1 ? "{\"sufficient\": false, \"missing\": [\"what tools survive?\"]}" : "{\"sufficient\": true}";
            }
            // the picture steps' two asks, answered in the form they ask for (2026-12-06): every name found is chosen, as a run looked for each
            // before the run's model chose among them, and no part of the report asks for a picture of its own
            if (prompt.startsWith(NAMES_ASK)) return everyName(prompt, people);
            if (prompt.startsWith(SECTIONS_ASK)) return "{\"pictures\": []}";
            return "FALLBACK PROSE: the gears were cut by hand (https://example.org/gears).";
        }

        @Override public int contextWindow() { return 32_000; }
    }

    @Test
    void briefSubQuestionsArePlanAndTheCriticOwnsTheSecondRound() {
        ScriptedDrive drive = new ScriptedDrive();
        FakeTools tools = new FakeTools();
        var r = new Researcher(drive, tools, null, 2).run(
                new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 60,
                        List.of("how were the gears cut?", "who cut them?")), "");
        assertTrue(drive.classifies.stream().noneMatch(c -> c.contains("Decompose")), "the brief's sub-questions ARE the plan — no decompose call");
        assertEquals(2, r.rounds(), "the critic asked for a gap → a second round");
        assertEquals(3, r.subQuestions());
        assertTrue(r.done());
        assertTrue(r.answer().startsWith("## Answer"), r.answer());
        assertTrue(r.answer().contains("## Sources") && r.answer().contains("## Caveats"), r.answer());
        assertTrue(r.evidence().contains("SUB-QUESTION: who cut them?"));
        assertTrue(r.evidence().contains("SUB-QUESTION: what tools survive?"), "the critic's gap was researched");
        assertTrue(r.evidence().contains("- the gears were cut by hand with files — source: https://example.org/gears — quote: \"cut by hand with files\""));
        assertEquals(3, tools.fetches.get(), "one fetch per worker");
        // 3 workers × 4 turns + critic 1 + synthesis 3 + the topic check 1 = 17 turns, all counted
        assertEquals(17, r.turnsUsed(), "the check of the write-up against the question is a turn of the ask's, like the critic's");
    }

    @Test
    void anOrganisationsReportGetsItsAnalysisLayerInAPassOfItsOwnWhenTheWriterStoppedBeforeIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                boolean layer = history.get(0).path("content").asText().contains("writing the analysis layer");
                if (layer) assertTrue(history.get(0).path("content").asText().contains("these 6 and no other, in this order: Judgments, Conjectures, Forecasts, Implications and options, What would change this view, Source summary"), history.get(0).path("content").asText());
                if (layer) {   // the second pass: the facts are in the prompt, the layer is asked for
                    offered.add("analysis-pass");
                    return assistantTurns(history) == 0
                            ? call("write_section", J.createObjectNode().put("heading", "Judgments").put("text", "The gears were cut by hand, by someone the record does not name [1]."))
                            : call("done", J.createObjectNode().put("summary", ""));
                }
                return super.chat(history, tools, maxTokens, toolChoice);
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, drive, new FakeTools(), s -> { }, 2, store).run(
                new Researcher.Ask("Corporate history of Acme Gears, Inc.: a full dossier.", "broad", 60, List.of("how were the gears cut?")).withFields(List.of("organization")), "");
        assertTrue(r.answer().contains("## Answer") && r.answer().contains("## Judgments\n\nThe gears were cut by hand"), "the layer, written in its own pass: " + r.answer());
        assertTrue(r.answer().indexOf("## Judgments") < r.answer().indexOf("## Caveats"), "before the caveats");
        assertTrue(drive.offered.contains("analysis-pass"));
        // an ordinary run has no layer and no pass
        ScriptedDrive plain = new ScriptedDrive(); plain.criticWantsMore = false;
        var r2 = new Researcher(plain, plain, new FakeTools(), s -> { }, 2, store).run(new Researcher.Ask("How were the Antikythera gears cut?", "depth", 60, List.of()), "");
        assertFalse(r2.answer().contains("## Judgments"));
        assertTrue(plain.histories.stream().noneMatch(h -> h.get(0).path("content").asText().contains("writing the analysis layer")), "no pass for a run of no field");
    }

    @Test
    void aWorkerThatDiesOfAnErrorIsNamedWithWhereItDied() {
        List<String> logged = new ArrayList<>();
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                if (!names(tools).contains("write_section") && history.toString().contains("who cut them?")) throw new StackOverflowError();
                return super.chat(history, tools, maxTokens, toolChoice);
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, drive, new FakeTools(), logged::add, 2, null).run(new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 60, List.of("how were the gears cut?", "who cut them?")), "");
        assertTrue(r.evidence().contains("SUMMARY: unavailable (worker failed: java.lang.StackOverflowError)"), r.evidence());
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("worker: who cut them? — StackOverflowError at ResearcherTest")), "the log names the error and the first frame of ours: " + logged);
        assertEquals("", Researcher.where(new RuntimeException()).replaceAll(" at ResearcherTest.*", ""), "only our frames, once each");
    }

    @Test
    void withoutABriefTheRunnerDecomposes() {
        ScriptedDrive drive = new ScriptedDrive();
        drive.criticWantsMore = false;
        var r = new Researcher(drive, new FakeTools(), null, 2).run(new Researcher.Ask("How were the Antikythera gears cut?", "depth", 60, List.of()), "");
        assertTrue(drive.classifies.stream().anyMatch(c -> c.contains("Decompose")));
        assertEquals(2, r.subQuestions());
        assertEquals(1, r.rounds());
        assertTrue(r.done());
    }

    @Test
    void theBudgetIsHonestAndTheDeadlineOffersOnlyDone() {
        ScriptedDrive drive = new ScriptedDrive();
        drive.criticWantsMore = false;
        var r = new Researcher(drive, new FakeTools(), null, 2).run(
                new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 14,
                        List.of("how were the gears cut?", "who cut them?")), "");
        // 14 budgeted turns; the reserve scales to 7 for a tiny ask, so one worker at four turns plus bounces is affordable, not two
        assertTrue(r.turnsUsed() <= 14 + 3, "used " + r.turnsUsed());
        assertEquals(List.of("who cut them?"), r.openQuestions(), "the budget affords one worker at four turns; the other sub-question is an open question");
        assertTrue(r.done(), "the synthesis reserve was kept");
        assertTrue(r.evidence().contains("SUB-QUESTION: how were the gears cut?"));
        assertFalse(r.answer().isBlank(), "a spent budget still leaves an answer (fallback prose or sections)");
    }

    @Test
    void aRoundsCapIsFixedWhenItStartsAndUnaffordableSubQuestionsBecomeOpenQuestions() {
        ScriptedDrive drive = new ScriptedDrive();
        drive.criticWantsMore = false;
        // 30 turns: the reserve keeps 15, so 15 remain — two sub-questions at 4 turns + 2 bounce turns each fit, the third does not
        var r = new Researcher(drive, new FakeTools(), null, 3).run(new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 30,
                List.of("how were the gears cut?", "who cut them?", "what tools survive?")), "");
        assertEquals(List.of("what tools survive?"), r.openQuestions(), "the third sub-question is an open question, not a two-turn worker");
        assertTrue(r.evidence().contains("SUB-QUESTION: who cut them?"));
        assertFalse(r.evidence().contains("SUB-QUESTION: what tools survive?"));
        long deadlineOnly = drive.offered.stream().filter("done"::equals).count();
        assertTrue(deadlineOnly <= 2, "each running worker had its fair four turns: " + drive.offered);
    }

    @Test
    void workersCannotEatTheSynthesisReserve() {
        // a worker that keeps asking for turns: the budget refuses it once only the synthesis reserve is left
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                List<String> n = names(tools);
                offered.add(String.join(",", n));
                if (n.equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "closed"));
                if (n.contains("write_section")) return super.chat(history, tools, maxTokens, toolChoice);
                return call("web_search", J.createObjectNode().put("query", "q" + assistantTurns(history)));
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, new FakeTools(), null, 3).run(new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 20,
                List.of("a?", "b?", "c?")), "");
        assertTrue(r.done(), "the synthesis finished: its reserve was kept for it");
        assertTrue(r.answer().startsWith("## Answer"), r.answer());
    }

    @Test
    void aWorkerWithNoTurnLeftIsAnOpenQuestionNotASummaryFromMemory() {
        // measured (J-0007): the seventh worker started on a spent budget, got the done-only turn and summarised 444 chars from memory
        ScriptedDrive drive = new ScriptedDrive();
        var r = new Researcher(drive, new FakeTools(), null, 1);
        Researcher.Budget spent = new Researcher.Budget(20);
        while (spent.take()) { }
        Researcher.Ask ask = new Researcher.Ask("How were the Antikythera gears cut?", "broad", 20, List.of("how?"));
        assertNull(r.investigate(ask, "how?", spent), "no turn to read anything: no worker, no summary");
        assertTrue(drive.offered.isEmpty(), "the drive was never asked");
        Researcher.Budget fresh = new Researcher.Budget(40);
        assertNotNull(r.investigate(ask, "how?", fresh));
    }

    @Test
    void withNoCeilingEveryPlannedSubQuestionRunsAndNothingIsAnOpenQuestionForBudget() {
        ScriptedDrive drive = new ScriptedDrive();
        drive.criticWantsMore = false;
        var r = new Researcher(drive, new FakeTools(), null, 3).run(new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 0,
                List.of("how were the gears cut?", "who cut them?", "what tools survive?")), "");
        assertEquals(List.of(), r.openQuestions(), "no ceiling: nothing is dropped for budget");
        assertTrue(r.evidence().contains("SUB-QUESTION: what tools survive?"));
        assertTrue(r.done());
        assertEquals(3 * 4 + 1 + 3 + 1, r.turnsUsed(), "the turns are still counted: 3 workers × 4, the critic, 3 synthesis, the check of the write-up against the question");
        assertEquals(0, drive.offered.stream().filter("done"::equals).count(), "no deadline turn was ever forced");
    }

    @Test
    void aTimeCeilingStopsTheWorkersEarlyEnoughForTheWriteUp() {
        Researcher.Budget b = new Researcher.Budget(0, 1);   // one minute
        assertTrue(b.unbounded(), "no turn ceiling");
        assertFalse(b.workersTimeUp());
        b.wrapUp(60_000L * 2);   // the write-up would take two minutes at this run's turn time
        assertTrue(b.workersTimeUp(), "the workers stop when the write-up no longer fits before the deadline");
        assertFalse(b.takeWorker(), "a worker turn is refused");
        assertTrue(b.take(), "the synthesis and the cite-check still take their turns");
        Researcher.Budget none = new Researcher.Budget(0, 0);
        none.wrapUp(Long.MAX_VALUE / 4);
        assertFalse(none.workersTimeUp(), "no time ceiling: never up");
    }

    @Test
    void aWorkerCutOffWithNothingNotedGetsOneClosingTurnWithNoteBesideDone() {
        // measured (J-0011, time ceiling): seven of eight workers closed with zero notes — the deadline turn offered only done
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                List<String> n = names(tools);
                offered.add(String.join(",", n));
                if (n.equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "closed"));
                if (n.equals(List.of("note", "done"))) return call("note", J.createObjectNode().put("claim", "cut by hand").put("source", "https://example.org/gears").put("quote", "cut by hand with files"));
                if (n.contains("write_section")) return super.chat(history, tools, maxTokens, toolChoice);
                int turn = assistantTurns(history) + 1;
                return turn == 1 ? call("web_search", J.createObjectNode().put("query", "gears")) : call("web_fetch", J.createObjectNode().put("url", "https://example.org/gears?" + turn));
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, new FakeTools(), null, 1).run(new Researcher.Ask("How were the Antikythera gears cut?", "broad", 20, List.of("how?")), "");
        assertTrue(drive.offered.contains("note,done"), "the closing turn offered note beside done: " + drive.offered);
        assertTrue(r.evidence().contains("- cut by hand — source: https://example.org/gears"), r.evidence());
        assertEquals(1, drive.offered.stream().filter("note,done"::equals).count(), "one closing note turn, not a loop");
    }

    @Test
    void theReserveKeepsTheCiteCheckItsTurns() {
        Researcher.Budget b = new Researcher.Budget(40);
        assertEquals(Researcher.RESERVE, b.reserve());
        assertEquals(Researcher.CHECK_TURNS, b.checkReserve());
        int workerTurns = 0;
        while (b.takeWorker()) workerTurns++;
        assertEquals(40 - Researcher.RESERVE, workerTurns, "the workers stop at the reserve");
        int synthTurns = 0;
        while (b.takeSynthesis()) synthTurns++;
        assertEquals(Researcher.RESERVE - Researcher.CHECK_TURNS, synthTurns, "the synthesis stops at the cite-check's turns");
        int checks = 0;
        while (b.take()) checks++;
        assertEquals(Researcher.CHECK_TURNS, checks, "the cite-check gets exactly its turns");
        Researcher.Budget tiny = new Researcher.Budget(14);
        assertEquals(7, tiny.reserve(), "a tiny ask keeps half");
        assertEquals(2, tiny.checkReserve());
    }

    @Test
    void spinGuardAndNoToolCallsAreHandled() {
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                List<String> n = names(tools);
                offered.add(String.join(",", n));
                histories.add(history.deepCopy());
                if (n.equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "x"));
                if (n.contains("write_section")) return call("done", J.createObjectNode().put("summary", "nothing to add"));
                int turn = assistantTurns(history) + 1;
                if (turn == 1 || turn == 2) return call("web_search", J.createObjectNode().put("query", "same query"));
                if (turn == 3) { ObjectNode m = J.createObjectNode(); m.put("role", "assistant"); m.put("content", "thinking out loud"); return m; }
                return call("done", J.createObjectNode().put("summary", "gave up"));
            }
        };
        drive.criticWantsMore = false;
        new Researcher(drive, new FakeTools(), null, 1).run(new Researcher.Ask("Any question long enough to research", "broad", 20, List.of("only one")), "");
        // The history the drive saw on the LAST worker turn carries both guards' messages.
        String last = "";
        for (ArrayNode h : drive.histories) {
            String s = h.toString();
            if (s.contains("only one") && s.length() > last.length()) last = s;
        }
        // the brain asks once more inside the decision (the repeat, then the words), and the loop's own guards stand behind it
        String all = drive.histories.toString();
        assertTrue(all.contains("That result is already in hand: web_search") || all.contains("You already ran exactly this call"), all.substring(Math.max(0, all.length() - 1500)));
        assertTrue(all.contains(Brain.REASK_CALL) || all.contains("Act by calling a tool."), all.substring(Math.max(0, all.length() - 1500)));
    }

    @Test
    void anEmptyDoneOnAnEmptyNotebookIsBouncedOnce() {
        // Live defect: a truncated closing tool call left "SUMMARY:" blank and no notes — the worker vanished.
        AtomicInteger dones = new AtomicInteger();
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                if (names(tools).contains("write_section")) return super.chat(history, tools, maxTokens, toolChoice);
                offered.add(String.join(",", names(tools)));
                int turn = assistantTurns(history) + 1;
                if (turn == 1) return call("web_search", J.createObjectNode().put("query", "q"));
                dones.incrementAndGet();
                return call("done", J.createObjectNode().put("summary", dones.get() == 1 ? "" : "second time: the gears were hand-cut (https://example.org/gears)"));
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, new FakeTools(), null, 1).run(new Researcher.Ask("How were the Antikythera gears cut?", "broad", 40, List.of("how?")), "");
        assertEquals(3, dones.get(), "the empty done was bounced exactly once; then the sub-question that noted no source went round again (the critic's mechanical rule), once");
        assertTrue(r.evidence().contains("SUMMARY: second time"), r.evidence());
    }

    @Test
    void workerCitingUnfetchedUrlsInNotesGetsOneFollowupTurnToFetch() {
        AtomicInteger fetches = new AtomicInteger();
        AtomicInteger dones = new AtomicInteger();
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                if (names(tools).contains("write_section")) return super.chat(history, tools, maxTokens, toolChoice);
                int turn = assistantTurns(history) + 1;
                return switch (turn) {
                    case 1 -> call("web_search", J.createObjectNode().put("query", "antikythera gears"));
                    case 2 -> call("note", J.createObjectNode().put("claim", "Gears had triangular teeth").put("source", "https://example.org/antikythera-gears").put("quote", "triangular teeth"));
                    case 3 -> { dones.incrementAndGet(); yield call("done", J.createObjectNode().put("summary", "Answered from snippet")); }
                    case 4 -> call("web_fetch", J.createObjectNode().put("url", "https://example.org/antikythera-gears"));
                    default -> { dones.incrementAndGet(); yield call("done", J.createObjectNode().put("summary", "Verified against fetched page")); }
                };
            }
        };
        drive.criticWantsMore = false;
        FakeTools tools = new FakeTools();
        var r = new Researcher(drive, tools, null, 1).run(new Researcher.Ask("How were the Antikythera gears cut?", "broad", 40, List.of("how?")), "");
        assertEquals(1, tools.fetches.get(), "worker was prompted to fetch the URL it cited without reading");
        assertEquals(2, dones.get(), "first done bounced once, second done accepted");
        assertEquals(1, r.stats().path("worker_source_followups").asInt(0));
        assertTrue(r.evidence().contains("SUMMARY: Verified against fetched page"), r.evidence());
    }

    @Test
    void theReplyBudgetFollowsTheWindowAndOldObservationsAreTrimmed() {
        double scaleWas = Researcher.tokenScale;
        Researcher.tokenScale = 1.0;   // the estimate before any server has corrected it, whatever ran before this test
        try { replyBudget(); } finally { Researcher.tokenScale = scaleWas; }
    }

    private static void replyBudget() {
        ArrayNode h = J.createArrayNode();
        h.addObject().put("role", "system").put("content", "x".repeat(400));
        assertEquals(16_384, Researcher.outBudget(h, 32_768), "half the window when the input is small");
        for (int i = 0; i < 12; i++) h.addObject().put("role", "tool").put("tool_call_id", "c" + i).put("content", "o".repeat(12_000));
        assertEquals(512, Researcher.outBudget(h, 32_768), "the floor when the input fills the window");
        int trimmed = Researcher.trimHistory(h, 32_768);
        assertTrue(trimmed >= 3 && trimmed < 12, "oldest first, only as many as needed: " + trimmed);
        assertTrue(h.get(1).path("content").asText().startsWith("[older observation") && h.get(1).path("content").asText().contains("cleared"), h.get(1).path("content").asText());
        assertEquals(12_000, h.get(12).path("content").asText().length(), "the newest observation is kept");
        assertTrue(Researcher.outBudget(h, 32_768) > 512);
    }

    @Test
    void aDriveThatReportsNoUsageIsNotMeasuredByAnEarlierCallsUsage() throws Exception {
        // an earlier call on this thread, to a server that said how many tokens the request was
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", x -> {
            byte[] b = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}],\"usage\":{\"prompt_tokens\":900000,\"completion_tokens\":1}}".getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            try (var os = x.getResponseBody()) { os.write(b); }
        });
        server.start();
        double scaleWas = Researcher.tokenScale;
        try {
            ArrayNode hi = J.createArrayNode(); hi.addObject().put("role", "user").put("content", "hi");
            new DriveClient("http://127.0.0.1:" + server.getAddress().getPort(), "m").chat(hi, null, 8, "auto");
            assertNotNull(DriveClient.lastUsage(), "the earlier call left its usage on this thread");
            Researcher.tokenScale = 1.0;
            ScriptedDrive drive = new ScriptedDrive();
            drive.criticWantsMore = false;
            new Researcher(drive, new FakeTools(), null, 1).run(new Researcher.Ask("How were the Antikythera gears cut?", "broad", 40, List.of("how?")), "");
            assertEquals(1.0, Researcher.tokenScale, "a drive that says nothing of its usage leaves the estimate as it was");
        } finally { server.stop(0); Researcher.tokenScale = scaleWas; }
    }

    @Test
    void aTransportFailureIsRetriedOnce() {
        AtomicInteger calls = new AtomicInteger();
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                if (calls.incrementAndGet() == 2) throw new RuntimeException("chat() failed against http://x", new IOException("EOF"));
                return super.chat(history, tools, maxTokens, toolChoice);
            }
        };
        drive.criticWantsMore = false;
        long[] waits = Researcher.awayWaitsMs;
        Researcher.awayWaitsMs = new long[]{20, 20, 20};   // a wire failure is a server away, asked again after a wait: the real one is five seconds
        Researcher.Result r;
        try { r = new Researcher(drive, new FakeTools(), null, 1).run(new Researcher.Ask("How were the Antikythera gears cut?", "broad", 40, List.of("how?")), ""); }
        finally { Researcher.awayWaitsMs = waits; }
        assertTrue(r.done());
        assertTrue(r.evidence().contains("SUMMARY: hand-cut, one source"), "the worker survived the wire failure: " + r.evidence());
    }

    @Test
    void aDeadDriveStillLeavesTheEvidenceAndAFallbackAnswer() {
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                if (names(tools).contains("write_section")) throw new IllegalStateException("drive gone");
                return super.chat(history, tools, maxTokens, toolChoice);
            }
        };
        drive.criticWantsMore = false;
        var r = new Researcher(drive, new FakeTools(), null, 1).run(new Researcher.Ask("How were the Antikythera gears cut?", "broad", 40, List.of("how?")), "");
        assertFalse(r.done());
        assertTrue(r.answer().startsWith("FALLBACK PROSE"), r.answer());
        assertTrue(r.evidence().contains("cut by hand with files"));
    }

    @Test
    void fileAdmitsARunWithSourcesAndRefusesOneWithout(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp); store.init();
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        ScriptedDrive drive = new ScriptedDrive();
        drive.criticWantsMore = false;
        var filed = Researcher.file(store, new Researcher(drive, new FakeTools(), null, 2),
                new Researcher.Ask("How were the Antikythera gears cut?", "broad", 60, List.of("how?")), "patron:did:key:test");
        assertTrue(filed.admitted(), filed.reason());
        var inv = store.investigation(filed.investigationId());
        assertEquals("patron:did:key:test", inv.writer());
        assertTrue(inv.body().contains("## Worker findings"), "the evidence rides with the answer");
        assertTrue(inv.body().contains("https://example.org/gears"));

        // A run that fetched nothing and cited nothing is refused: frontier gap, no investigation.
        ScriptedDrive mute = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                return call("done", J.createObjectNode().put("summary", "I remember it was hand-cut"));
            }
            @Override public String classify(ArrayNode messages, int maxTokens) { return "From memory: hand-cut."; }
        };
        var refused = Researcher.file(store, new Researcher(mute, new FakeTools(), null, 1),
                new Researcher.Ask("Who cut the Antikythera gears?", "broad", 20, List.of("who?")), "patron:did:key:test");
        assertFalse(refused.admitted());
        assertTrue(refused.reason().contains("zero sources"), refused.reason());
        assertTrue(Frontier.read(store).stream().anyMatch(l -> l.text().contains("refused at intake")));
    }

    @Test
    void theDaemonRunsAnAskOnTheLibrarysOwnRunner(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp); store.init();
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        Patrons.setDefault(store, Patrons.Level.write);
        // A drive that answers the liveness probe; the run itself is scripted through the factory.
        HttpServer probe = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        probe.createContext("/", ex -> {
            byte[] b = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
        });
        probe.start();
        String driveUrl = "http://127.0.0.1:" + probe.getAddress().getPort();
        LibrarianDaemon daemon = LibrarianDaemon.start(store, "127.0.0.1", 0, driveUrl, "scripted", -1);
        List<String> drivesSeen = new CopyOnWriteArrayList<>();
        daemon.researcherFactory = d -> { drivesSeen.add(d); ScriptedDrive s = new ScriptedDrive(); s.criticWantsMore = false; return new Researcher(s, new FakeTools(), null, 2); };
        try {
            HttpClient http = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + daemon.port();
            ObjectNode ask = J.createObjectNode();
            ask.put("question", "How were the Antikythera gears cut?");
            ask.putArray("sub_questions").add("how were they cut?").add("by whom?");
            HttpResponse<String> filedResp = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/research"))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(ask.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, filedResp.statusCode(), filedResp.body());
            String jobId = J.readTree(filedResp.body()).get("job_id").asText();
            JsonNode job = null;
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                HttpResponse<String> jr = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/jobs/" + jobId)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                job = J.readTree(jr.body());
                if ("done".equals(job.path("state").asText()) || "failed".equals(job.path("state").asText())) break;
                Thread.sleep(100);
            }
            assertNotNull(job);
            assertEquals("done", job.path("state").asText(), job.toString());
            assertTrue(job.path("investigation").asText().startsWith("I-"), job.toString());
            assertEquals(List.of(driveUrl), drivesSeen);
            var inv = store.investigation(job.path("investigation").asText());
            assertEquals("patron:anonymous", inv.writer());
            assertTrue(inv.body().contains("SUB-QUESTION: by whom?"), "the brief's sub-questions reached the runner");
            String log = Files.readString(store.root().resolve("catalog").resolve("crews.log"));
            assertTrue(log.contains("research " + jobId), log);
        } finally {
            daemon.stop();
            probe.stop(0);
        }
    }

    @Test
    void theWriterSeesEveryLane_fairFitKeepsEachReportsHeadAndTheCoverageCheckNamesAClaimOfAbsence() {
        // five reports the size of the test box's run's, through a 32k slot: before, the whole evidence was one piece cut from the tail
        String big = "- a fact — source: https://x.example/p — quote: \"…\"\n".repeat(400);   // ~20k chars each
        List<String> pieces = new ArrayList<>();
        for (int i = 1; i <= 5; i++) pieces.add("SUB-QUESTION: lane " + i + " " + (i == 4 ? "cohesion and asynchronous or delegated participation" : "topic " + i) + "\nSUMMARY: what lane " + i + " established\n" + big);
        String fitted = Researcher.fitNotes(pieces, 32768);
        for (int i = 1; i <= 5; i++) {
            assertTrue(fitted.contains("SUB-QUESTION: lane " + i), "lane " + i + " reaches the writer");
            assertTrue(fitted.contains("SUMMARY: what lane " + i + " established"), "lane " + i + "'s summary survives");
        }
        assertTrue(Researcher.estTokens(fitted) <= 32768 * 0.28 + 600, "within the cap: " + Researcher.estTokens(fitted));
        // a short piece keeps everything and gives its surplus to the long ones
        List<String> mixed = List.of("SUB-QUESTION: small\nSUMMARY: s\n- one — source: https://a", pieces.get(0), pieces.get(1));
        String f2 = Researcher.fitNotes(mixed, 32768);
        assertTrue(f2.contains("- one — source: https://a"), "the small report is whole");
        assertTrue(Researcher.sourcesNoted(f2) > Researcher.sourcesNoted(fitted) / 5 * 2, "the long ones got the surplus");
        // the coverage block names every lane with its source count
        String cov = Researcher.coverage(pieces);
        assertTrue(cov.contains("#4 lane 4 cohesion") && cov.contains("400 source(s) noted"), cov);
        // the check: the sentence the test box's answer wrote, against the lane that had the evidence
        List<String> flags = Researcher.coverageCheck("On the specific design concerns: … No evidence was found that async or delegated participation erodes team cohesion, nor that labels reduce trust. Other text.", pieces);
        assertEquals(1, flags.size(), flags.toString());
        assertTrue(flags.get(0).contains("#4") && flags.get(0).contains("400 sources"), flags.get(0));
        assertTrue(Researcher.coverageCheck("Everything was found.", pieces).isEmpty());
        assertTrue(Researcher.coverageCheck("No evidence was found on the price of tea.", pieces).isEmpty(), "an absence about something no lane covered is not flagged");
    }

    @Test
    void roundTwoStartsFromThePagesRoundOneNamedAndIsRefusedWhenOnlyMinutesAreLeft() throws Exception {
        // the first round's summaries, as the test box's run wrote them: the sources it could not read, named
        String evidence = String.join("\n",
                "SUB-QUESTION: Australia, New Zealand, Canada: How do the Australian Defence Force and others run lessons processes",
                "SUMMARY: The ANAO 2011-12 audit report on Defence exercises (https://www.anao.gov.au/sites/default/files/201112%20Audit%20Report%20No%201.pdf) could not be fetched; it tracks lessons to closure.",
                "- The Canadian DRDC paper 'A Canadian After-Action Review Process Improvement' at https://cradpdf.drdc-rddc.gc.ca/PDFS/unc141/p536564_A1b.pdf timed out — source: https://cradpdf.drdc-rddc.gc.ca/PDFS/unc141/p536564_A1b.pdf",
                "- Israel's tahkir is led by the commander — source: https://example.org/idf-tahkir",
                "- unrelated line with a url https://example.org/other");
        List<String> anao = Researcher.seedsFor("The specific findings and numbers on lessons tracked to closure from the Australian National Audit Office 2011-12 report, which could not be extracted due to fetch errors.", evidence);
        assertEquals(List.of("https://www.anao.gov.au/sites/default/files/201112%20Audit%20Report%20No%201.pdf"), anao, "the ANAO PDF the first round named");
        List<String> drdc = Researcher.seedsFor("The content of the Canadian DRDC/CRAD paper 'A Canadian After-Action Review Process Improvement', which could not be fetched due to timeout errors.", evidence);
        assertTrue(drdc.contains("https://cradpdf.drdc-rddc.gc.ca/PDFS/unc141/p536564_A1b.pdf"), drdc.toString());
        assertTrue(Researcher.seedsFor("The price of tea in China", evidence).isEmpty(), "no shared words, no seeds");
        // the time check: a run with a deadline whose write-up reserve leaves the workers a minute has no second round
        var b = new Researcher.Budget(200, 10);
        assertTrue(b.minutesLeftForWorkers() > 9 && b.minutesLeftForWorkers() <= 10);
        b.wrapUp(9 * 60_000L);
        assertTrue(b.minutesLeftForWorkers() < Researcher.MIN_ROUND_TWO_MINUTES, "one minute for the workers: the critic records open questions instead");
        // a round deadline refuses a worker's turn without touching the run's own deadline
        var r = new Researcher.Budget(200, 60);
        r.roundDeadline(System.currentTimeMillis() - 1);
        assertFalse(r.takeWorker(), "the round is over");
        r.roundDeadline(0);
        assertTrue(r.takeWorker(), "the next round takes turns again");
        assertFalse(r.workersTimeUp());
    }

    @Test
    void progressIsPublishedAtEveryPhaseForTheJobRecord() {
        ScriptedDrive drive = new ScriptedDrive();
        List<ObjectNode> seen = new ArrayList<>();
        var researcher = new Researcher(drive, new FakeTools(), null, 2);
        researcher.onProgress(seen::add);
        researcher.run(new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 60, List.of("how were the gears cut?", "who cut them?")), "");
        List<String> phases = new ArrayList<>(); for (ObjectNode p : seen) if (phases.isEmpty() || !phases.get(phases.size() - 1).equals(p.get("phase").asText())) phases.add(p.get("phase").asText());
        assertEquals(List.of("planning", "workers", "critic", "workers", "synthesis", "cite-check", "filing"), phases, phases.toString());
        ObjectNode lastWorkers = null; for (ObjectNode p : seen) if (p.get("phase").asText().equals("workers")) lastWorkers = p;
        assertEquals(2, lastWorkers.get("round").asInt());
        assertEquals(lastWorkers.get("workers_total").asInt(), lastWorkers.get("workers_done").asInt(), "the round's workers all finished");
        assertEquals(60, seen.get(seen.size() - 1).get("turns_ceiling").asInt());
        assertTrue(seen.get(seen.size() - 1).get("turns_used").asInt() > 10);
    }

    @Test
    void aRequestOverASmallWindowIsTrimmedAndTriedOnceMoreAndTheToolDescriptionsCount() {
        ArrayNode history = J.createArrayNode();
        history.addObject().put("role", "system").put("content", "s".repeat(2_000));
        history.addObject().put("role", "user").put("content", "u".repeat(30_000));
        ArrayNode tools = J.createArrayNode(); tools.addObject().put("description", "d".repeat(12_000));
        int with = Researcher.fitReply(history, tools, 8000, 16_384), without = Researcher.fitReply(history, J.createArrayNode(), 8000, 16_384);
        assertTrue(with < without, "the tool descriptions take room from the reply: " + with + " vs " + without);
        assertTrue(Researcher.tooLong("drive HTTP 400: {\"error\":{\"message\":\"request (16403 tokens) exceeds the available context size (16384 tokens)\",\"type\":\"exceed_context_size_error\"}}"));
        assertTrue(Researcher.tooLong("This model's maximum context length is 128000 tokens"));
        assertFalse(Researcher.tooLong("chat() failed: connection reset"));

        // a write-up has no old observations to clear: the longest message loses its middle instead, and the estimate learns from the server's count
        double scaleWas = Researcher.tokenScale;
        try {
            Researcher.tokenScale = 1.0;
            ArrayNode writeUp = J.createArrayNode();
            writeUp.addObject().put("role", "user").put("content", "EVIDENCE:\n" + "https://example.org/a/very/long/address?id=12345 [17] 0.0002 ".repeat(1_400));
            assertEquals(0, Researcher.trimHistory(writeUp.deepCopy(), 16_384, 0.40), "nothing to clear in a write-up");
            Researcher.calibrate(16_000, 24_000);   // the server counted half as many again as the estimate
            assertTrue(Researcher.tokenScale > 1.5, "the estimate now runs long, not short: " + Researcher.tokenScale);
            assertTrue(Researcher.cutLongest(writeUp, J.createArrayNode(), 16_384) >= 1);
            assertTrue(writeUp.get(0).path("content").asText().contains("characters cut from the middle") && writeUp.get(0).path("content").asText().startsWith("EVIDENCE:"));
            assertTrue(Researcher.estTokens(writeUp.get(0).path("content").asText()) <= 16_384 * 0.6 + 8);
        } finally { Researcher.tokenScale = scaleWas; }

        int[] calls = {0};
        ScriptedDrive drive = new ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode h, ArrayNode t, int maxTokens, String toolChoice) {
                if (names(t).contains("write_section") && calls[0]++ == 0) throw new RuntimeException("drive HTTP 400: request (16403 tokens) exceeds the available context size (16384 tokens) exceed_context_size_error");
                return super.chat(h, t, maxTokens, toolChoice);
            }
            @Override public int contextWindow() { return 16_384; }
        };
        // the refusal corrects the estimate from the server's count (16,403 tokens), and the correction is the process's: put back, or every
        // test after this one in its fork estimates about two and a half times long (LibrarianChatFitTest's prompt of 14,438 characters read 9,005 tokens, 2026-11-26)
        double scaleBefore = Researcher.tokenScale;
        try {
            List<String> log = new CopyOnWriteArrayList<>();
            var r = new Researcher(drive, new FakeTools(), log::add, 2).run(new Researcher.Ask("How were the Antikythera gears cut?", "depth", 60, List.of("how?")), "");
            assertTrue(log.stream().anyMatch(l -> l.contains("over the model's window of 16384 tokens") && l.contains("trying once more")), log.toString());
            assertTrue(r.answer().contains("The gears were cut by hand"), "the write-up was finished, not cut off: " + r.answer().substring(0, Math.min(200, r.answer().length())));
        } finally { Researcher.tokenScale = scaleBefore; }
    }

    @Test
    void theTurnsCountMovesWhileTheWorkersRead() {
        long real = Researcher.PROGRESS_EVERY_MS;
        Researcher.PROGRESS_EVERY_MS = 0;
        try {
            List<ObjectNode> seen = new CopyOnWriteArrayList<>();
            var researcher = new Researcher(new ScriptedDrive(), new FakeTools(), null, 2);
            researcher.onProgress(seen::add);
            researcher.run(new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 60, List.of("how were the gears cut?", "who cut them?")), "");
            // before any worker of the first round has finished, the published turns have already gone up
            Set<Integer> turnsWhileNobodyIsDone = new TreeSet<>();
            for (ObjectNode p : seen) if (p.get("phase").asText().equals("workers") && p.get("round").asInt() == 1 && p.get("workers_done").asInt() == 0) turnsWhileNobodyIsDone.add(p.get("turns_used").asInt());
            assertTrue(turnsWhileNobodyIsDone.size() >= 3, "the job record showed one number for the whole round: " + turnsWhileNobodyIsDone);
        } finally { Researcher.PROGRESS_EVERY_MS = real; }
    }

    @Test
    void aNoteTheAnswerAlreadySaysInOtherWordsIsNotListedAsLeftOut() {
        String answer = "He was appointed Minister of the Household in June 1920 and resigned on 19 February 1921 after the engagement crisis. 森田勇は1920年に宮内大臣となった。";
        assertTrue(Researcher.sameSaid(answer, "Appointed Minister of the Household in 1920, resigned February 1921 over the engagement crisis"));
        assertTrue(Researcher.sameSaid(answer, "森田勇は1920年、宮内大臣に任命された"));
        assertFalse(Researcher.sameSaid(answer, "He was formally reprimanded in 1910 while director of the steel works"), "a finding the answer does not have");
        assertFalse(Researcher.sameSaid(answer, "born 1852"), "too little in the note to tell");
    }
}
