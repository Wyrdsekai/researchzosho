package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The whole of one run in the shape of the one whose report cited a picture of a finger joint for three claims about software (2026-12-06),
 * told in made-up pages: a question that opens "Which MCP …", a plan whose sub-questions end with their perspectives' labels, pictures on
 * the web of a protocol's architecture and of a hand's MCP joint, a seeing model that reads "MCP" as the joint unless told what it stands
 * for, and a writer whose own list of sources called [k] a page the references number otherwise. The drives, the engines, the fetcher and
 * the seeing model are stood in; the pages are kept on the shelves before the run.
 */
class PictureCiteRunTest {
    static final ObjectMapper J = new ObjectMapper();
    static final String QUESTION = PictureNamesTest.QUESTION;
    /** The perspectives the run's model names for the question, as the run's own plan asks for them: their sub-questions get their names as labels. */
    static final String PERSPECTIVES = "[{\"perspective\": \"MCP Protocol Standards Committee\", \"why\": \"conformance\", \"questions\": [\"" + unlabelled(PictureNamesTest.HANDSHAKE) + "\"]},"
            + " {\"perspective\": \"MCP Server Developer\", \"why\": \"what a server must do\", \"questions\": [\"" + unlabelled(PictureNamesTest.FIELDS) + "\", \"" + unlabelled(PictureNamesTest.CANCEL) + "\"]},"
            + " {\"perspective\": \"End-User Application Developer\", \"why\": \"the user's side\", \"questions\": [\"" + unlabelled(PictureNamesTest.PROGRESS) + "\"]}]";
    static String unlabelled(String sub) { return Perspectives.unlabelled(sub, PictureNamesTest.LABELS); }
    /** The extension's page on its own site, the same text on the protocol's site, the clients' table, a client's request for it. */
    static final String SEP_A = "https://tasks.spec.example/seps/4100-tasks-extension", SEP_B = "https://spec.example/seps/4100-tasks-extension",
            MATRIX = "https://spec.example/extensions/client-matrix", ISSUE = "https://forge.example/quill-editor/issues/48";
    static final String SEP_TEXT = "SEP-4100 moves tasks into the extension io.modelcontextprotocol/tasks. A client that supports it declares the extension in its "
            + "clientCapabilities.extensions on each request. A server that returns a task answers with a CreateTaskResult holding the taskId, its status, its time to "
            + "live and pollIntervalMs, and implements tasks/get, tasks/update and tasks/cancel. Cancelling is cooperative: the server need only acknowledge it. "
            + "The task id is the only defence when no authorization binds the task to its requester, so a server checks authorization on every task request.";
    /** The two pictures the engines answer with, for any words: a hand's tendons with its MCP joint labelled, and a protocol's architecture. */
    static final Images.Found FINGER = new Images.Found("https://journal.example/images/finger-tendons-g001.png", "https://journal.example/articles/finger-tendons", "Tendon mechanism for finger flexion and extension: the MCP joint", "Brave", 800, 600, "");
    static final Images.Found ARCH = new Images.Found("https://blog.example/images/mcp-architecture.png", "https://blog.example/what-is-mcp", "An MCP architecture diagram", "Brave", 800, 600, "");

    String home;
    Supplier<List<Images.Engine>> engines; Images.Fetcher fetcher; BiFunction<String, String, Researcher.Drive> drives; BiFunction<ModelEntries.Entry, Images.Fetched, ContentJudge.Reading> check;

    @BeforeEach void isolate(@TempDir Path tmp) {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        engines = Images.ENGINES; fetcher = Images.FETCHER; drives = Vision.DRIVES; check = Images.CHECK;
        Images.ENGINES = () -> List.of(new Images.Engine("Brave", (w, n) -> List.of(FINGER, ARCH)));
        Images.FETCHER = url -> new Images.Fetched(ImagesTest.square(url), "image/png");
        Images.CHECK = (e, got) -> new ContentJudge.Reading(ContentJudge.Verdict.NO, 0.0, "test");
    }
    @AfterEach void restore() { System.setProperty("user.home", home); Config.invalidate(); Images.ENGINES = engines; Images.FETCHER = fetcher; Vision.DRIVES = drives; Images.CHECK = check; }

    /**
     * The seeing model as the real one answered (2026-12-06, temperature 0): told the letters alone it says yes to both pictures, the joint's
     * "by its own words"; told "MCP (the Model Context Protocol)" it says yes to the architecture and no to the hand.
     */
    static Researcher.Drive eyes(List<String> asked) {
        return new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { throw new AssertionError("one picture, one question"); }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                String q = messages.get(0).path("content").get(0).path("text").asText();
                asked.add(q);
                String shows = q.substring(0, q.indexOf('?')), title = q.contains("titled \"") ? q.substring(q.indexOf("titled \"") + 8) : "";
                boolean joint = title.startsWith("Tendon mechanism");
                if (shows.contains("(the Model Context Protocol)")) return joint ? "No — the tendons of a finger and its joint, not a software protocol." : "Yes — the labels MCP Host and MCP Server show the protocol's architecture.";
                if (shows.contains("MCP")) return joint ? "Yes — the picture's own words label the \"MCP Joint\" and the mechanisms that act on it." : "Yes — the labels name MCP.";
                return "No — it shows something else.";
            }
            @Override public int contextWindow() { return 16384; }
        };
    }

    /** The sub-question a worker's history is for. */
    static String subOf(ArrayNode history) { return WritersOwnListTest.subOf(history); }

    /** "[n] … <address>" in the SOURCES list the writer is handed: the number of the line that carries {@code part}; 0 for none. */
    static int numberOf(String sources, String part) {
        Matcher m = Pattern.compile("(?m)^\\[(\\d+)\\] (.*)$").matcher(sources);
        while (m.find()) if (m.group(2).contains(part)) return Integer.parseInt(m.group(1));
        return 0;
    }

    @Test void theRunAsksForNoPortraitOfALabelJudgesMcpByItsMeaningAndCitesAndLinksThePageTheWritersListNamed(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        for (String[] p : new String[][]{{SEP_A, "SEP-4100: Tasks Extension | Tasks Extension", SEP_TEXT}, {SEP_B, "SEP-4100: Tasks Extension - the protocol's site", SEP_TEXT},
                {MATRIX, "Extension Support Matrix", "The clients and the extensions they support: Lantern Desk supports io.modelcontextprotocol/tasks; Quill Editor does not yet."},
                {ISSUE, "Support the tasks extension · Issue 48 · quill-editor", "Quill Editor: please support the tasks extension io.modelcontextprotocol/tasks. Open."}})
            RawCapture.capture(store, p[0], p[2], p[1], "test", "");
        GivenAddresses.received(String.join("\n", SEP_A, SEP_B, MATRIX, ISSUE));
        ImagesTest.seeingDefault();
        List<String> seen = new CopyOnWriteArrayList<>();
        Vision.DRIVES = (d, m) -> eyes(seen);
        List<String> meaningAsks = new CopyOnWriteArrayList<>(), handed = new CopyOnWriteArrayList<>(), namesAsks = new CopyOnWriteArrayList<>();
        int[] cited = {0, 0};   // the number the writer cites for the clients' lines, and the extension page's own number
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                List<String> n = names(tools);
                if (n.equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "closed on the deadline"));
                int turn = assistantTurns(history) + 1;
                if (n.contains("write_section")) {
                    if (handed.isEmpty()) {
                        String sources = history.get(1).path("content").asText();
                        sources = sources.substring(sources.indexOf("SOURCES (cite by number, [n]):"));
                        handed.add(sources);
                        // the writer takes the first source for the extension's page: the kept picture's number, as the run's writer took [3]
                        cited[0] = 1; cited[1] = numberOf(sources, SEP_A);
                    }
                    int k = cited[0], m = cited[1];
                    return switch (turn) {
                        case 1 -> call("write_section", J.createObjectNode().put("heading", "Answer").put("text", "Lantern Desk declares the extension, and Quill Editor does not yet [" + k + "]."));
                        case 2 -> call("write_section", J.createObjectNode().put("heading", "Clients that declare the extension").put("text",
                                "- **Lantern Desk**: declares io.modelcontextprotocol/tasks in its clientCapabilities.extensions on each request [" + k + "].\n"
                                + "- **Quill Editor**: an open request asks for the extension [" + k + "].\n"
                                + "- **Cancelling**: the server need only acknowledge it [" + m + "]."));
                        case 3 -> call("write_section", J.createObjectNode().put("heading", "Sources").put("text", "[" + k + "] " + SEP_A + "\n[" + m + "] " + SEP_B + "\n[" + (m + 1) + "] " + SEP_B));
                        default -> call("done", J.createObjectNode().put("summary", "the clients and the server's part"));
                    };
                }
                String sub = subOf(history);
                String page = sub.equals(PictureNamesTest.HANDSHAKE) ? SEP_A : sub.equals(PictureNamesTest.FIELDS) ? SEP_B : sub.equals(PictureNamesTest.CANCEL) ? MATRIX : ISSUE;
                return switch (turn) {
                    case 1 -> call("web_fetch", J.createObjectNode().put("url", page));
                    case 2 -> call("note", J.createObjectNode().put("claim", "what " + page + " says of the tasks extension").put("source", page).put("quote", "tasks extension"));
                    default -> call("done", J.createObjectNode().put("summary", "read " + page));
                };
            }
            @Override public synchronized String classify(ArrayNode messages, int maxTokens) {
                String p = messages.get(messages.size() - 1).path("content").asText();
                if (p.startsWith("A research question uses the letters")) { meaningAsks.add(p); return p.contains("io.modelcontextprotocol/tasks") ? "the Model Context Protocol" : "unknown"; }
                if (p.startsWith("A research question is about to be investigated. Name the PERSPECTIVES")) return PERSPECTIVES;
                // the choice among the names found, as the real model made it on these runs: a protocol by its meaning, not a proposal's code
                // the parts' pictures: the cancellation part wants its mechanisms shown, the others none
                if (p.startsWith("A research report is being written for the question below, in the parts listed")) { StringBuilder b = new StringBuilder(); for (String l : p.substring(p.indexOf("PARTS:\n") + 7, p.indexOf("\n\nAnswer with")).split("\n")) { String n = l.substring(0, l.indexOf('.')); if (l.contains("cancellation")) b.append(b.isEmpty() ? "" : ", ").append("{\"part\": ").append(n).append(", \"kind\": \"diagram\", \"thing\": \"the mechanisms\"}"); } return "{\"pictures\": [" + b + "]}"; }
                if (p.startsWith("A research report is being written")) { namesAsks.add(p); return PictureChoiceTest.lookFor(PictureChoiceTest.numberOf(p, "MCP (the Model Context Protocol)")); }
                return super.classify(messages, maxTokens);
            }
        };
        drive.criticWantsMore = false;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher researcher = new Researcher(drive, drive, new ResearcherTest.FakeTools(), log::add, 2, store);
        researcher.trace(RunTrace.open(store, "J-cite"));
        var r = researcher.run(new Researcher.Ask(QUESTION, "depth", 60, List.of()), "");   // the plan is the perspectives', labels and all
        assertTrue(r.done(), r.summary());
        String traced = Files.readString(RunTrace.fileFor(store, "J-cite"), StandardCharsets.UTF_8), all = String.join("\n", log);

        // no ask for a portrait or a photograph of a label: the sub-questions' own words name nothing to show but the mechanisms
        assertFalse(traced.contains("a portrait of") || traced.contains("a photograph of MCP"), traced);
        assertTrue(all.contains("pictures: the run's model asked for a picture for 1 of the 4 parts of the report: \"a diagram of the mechanisms\" for \""), all);
        // the subject without the question's opening word, and the entities the question names
        assertFalse(all.contains("Which MCP") || traced.contains("Which MCP"), "the opening word is in no name: " + all);
        // the turns held name the names chosen at the plan, and are as many (2026-12-06: was 3, for MCP and SEP-4100, before the choice was made at the plan)
        assertTrue(all.contains("pictures: 2 turns kept back from the workers for pictures of MCP and for the sections on 1 sub-question, so the step after them has its turns"), all);
        // the meaning: asked once, of the question with its address, and in every criteria the seeing model was given
        assertEquals(1, meaningAsks.size(), meaningAsks.toString());
        assertTrue(meaningAsks.get(0).contains("QUESTION:\n" + QUESTION));
        assertTrue(all.contains("plan: 3 perspective(s): MCP Protocol Standards Committee · MCP Server Developer · End-User Application Developer"), all);
        assertTrue(all.contains(PictureMeaningTest.TAKEN), all);
        assertFalse(meaningAsks.get(0).contains("[MCP"), "the plan beside the ask without its labels: " + meaningAsks.get(0));
        assertTrue(seen.stream().anyMatch(q -> q.startsWith("Does this picture show MCP (the Model Context Protocol)? ")), seen.toString());
        assertTrue(seen.stream().noneMatch(q -> q.startsWith("Does this picture show SEP-4100")), "the code was not taken for a thing a picture can show: " + seen);
        assertEquals(1, namesAsks.size(), "one choice, before the workers; none after them, where the findings raise no full name: " + namesAsks);
        assertTrue(namesAsks.get(0).contains(". MCP (the Model Context Protocol)\n") && namesAsks.get(0).contains(". SEP-4100\n"), namesAsks.get(0));
        assertTrue(all.contains("pictures: of the names found, SEP-4100 was not taken for things a picture can show; looked for: MCP"), all);
        assertTrue(seen.stream().anyMatch(q -> q.startsWith("Does this picture show a diagram of the mechanisms, in connection with MCP (the Model Context Protocol)? ")), seen.toString());
        assertTrue(seen.stream().allMatch(q -> q.substring(0, q.indexOf('?')).contains("MCP (the Model Context Protocol)")), "no picture judged for the letters alone: " + seen);
        // so the hand's joint was judged no and kept nowhere; the architecture was kept
        assertEquals(List.of(ARCH.image()), researcher.pictures.kept.stream().map(p -> p.kept().found().image()).distinct().toList());
        assertFalse(r.answer().contains("journal.example"), r.answer());
        // the writer's own list called [k] (the kept picture's number) the extension's page, which the references number m: its citations were renumbered
        int k = cited[0], m = cited[1];
        assertEquals(1, k, handed.get(0)); assertTrue(m > 1, handed.get(0));
        assertTrue(handed.get(0).contains("[1] An MCP architecture diagram — " + ARCH.image()), handed.get(0));
        String answer = r.answer();
        assertTrue(answer.contains("Lantern Desk declares the extension, and Quill Editor does not yet [" + m + "]."), answer);
        assertTrue(answer.contains("- **Lantern Desk**: declares io.modelcontextprotocol/tasks in its clientCapabilities.extensions on each request [" + m + "]. — [page](" + SEP_A + ")"), answer);
        assertTrue(answer.contains("- **Quill Editor**: an open request asks for the extension [" + m + "]. — [page](" + SEP_A + ")"), "the link on the line is the page the list named, not the picture's: " + answer);
        assertTrue(answer.contains("- **Cancelling**: the server need only acknowledge it [" + m + "]. — [page](" + SEP_A + ")"), "the list's [m] named the same text on the other site: it stands" + answer);
        assertFalse(answer.contains("[page](" + ARCH.image() + ")"), answer);
        assertTrue(answer.contains("- citations: the writer's own list called [1] the page that is reference [" + m + "]: its citations of [1] were renumbered [" + m + "]\n"), answer);
        assertFalse(answer.contains("its citations of [" + m + "]"), "the list's line for the same text agrees: " + answer);
        assertTrue(answer.contains("[" + m + "] SEP-4100: Tasks Extension | Tasks Extension — " + SEP_A) && answer.contains("[" + (m + 1) + "] SEP-4100: Tasks Extension - the protocol's site — " + SEP_B) && answer.contains("(same text as [" + m + "])"), answer);
        assertTrue(answer.contains("## Sources\n\n[" + m + "] " + SEP_A + "\n[" + m + "] " + SEP_B + "\n[" + (m + 1) + "] " + SEP_B + "\n"), "the writer's own list, renumbered with its citations: " + answer);
    }
}
