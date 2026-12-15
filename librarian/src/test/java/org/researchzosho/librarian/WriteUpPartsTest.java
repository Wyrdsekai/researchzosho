package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Stopping;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The write-up of a research run, as the writer is asked for it: the requests it is sent, the evidence in them, and the order of the
 * report it leaves. Reports that fit the writer's room are written from in one conversation, as before; reports that do not are written
 * from in parts, each part from a group of them read whole, and closed in one more conversation. Every run here is scripted end to end
 * with the stand-in drive of {@link ResearcherTest}, no model and no network.
 */
class WriteUpPartsTest {

    private static final ObjectMapper J = new ObjectMapper();

    /** The window the stand-in says it has: the writer's room for the reports is 28 % of it, 8,960 tokens, about 35,800 characters. */
    static final int WINDOW = 32_000;

    @TempDir Path home;
    private String realHome;
    private double scaleWas;
    @BeforeEach void before() {
        scaleWas = Researcher.tokenScale; Researcher.tokenScale = 1.0;   // the estimate before any server corrected it, whatever ran before
        realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate();   // a setting this test sets is set in a home of its own
    }
    @AfterEach void after() {
        Researcher.tokenScale = scaleWas; Researcher.Budget.NOW = System::currentTimeMillis;
        System.setProperty("user.home", realHome); Config.invalidate();
    }

    /** The write-up in parts set off, in this test's home. */
    static void partsOff() throws IOException { Config.set(Researcher.PARTS_SETTING, "off"); Config.invalidate(); }

    /** One request the writer was sent: its system prompt, its first user message, the tools offered, how many messages it carried. */
    record Asked(String system, String user, String tools, int messages) {
        boolean part() { return system.contains("You are writing one part of the detail of an investigation"); }
        boolean closing() { return system.contains("You are writing the opening and the closing of an investigation"); }
        /** The part's number, from its evidence's heading; 0 for the closing or a write-up in one conversation. */
        int number() { Matcher m = Pattern.compile("EVIDENCE \\(part (\\d+) of \\d+\\)").matcher(user); return m.find() ? Integer.parseInt(m.group(1)) : 0; }
    }

    /**
     * The stand-in: each worker searches, reads the one page, notes {@code notes} facts in one turn (each about {@code claimChars}
     * characters, the last one marked DEEP-MARK with its sub-question) and closes; the writer writes as {@link ResearcherTest.ScriptedDrive}
     * does. Every writer's request is kept.
     */
    static class Reports extends ResearcherTest.ScriptedDrive {
        final int notes, claimChars;
        final List<Asked> writer = new CopyOnWriteArrayList<>();
        Reports(int notes, int claimChars) { this.notes = notes; this.claimChars = claimChars; criticWantsMore = false; }

        static String sub(ArrayNode history) {
            String u = history.get(1).path("content").asText();
            int at = u.indexOf("YOUR SUB-QUESTION — research THIS, and only this:\n");
            if (at < 0) return "?";
            String rest = u.substring(at + "YOUR SUB-QUESTION — research THIS, and only this:\n".length());
            return rest.substring(0, rest.indexOf('\n') < 0 ? rest.length() : rest.indexOf('\n')).strip();
        }

        static ObjectNode many(List<ObjectNode> notes) {
            ObjectNode m = J.createObjectNode(); m.put("role", "assistant"); m.putNull("content");
            ArrayNode calls = m.putArray("tool_calls");
            int i = 0;
            for (ObjectNode args : notes) {
                ObjectNode c = calls.addObject(); c.put("id", "n" + (i++) + "-" + System.nanoTime()); c.put("type", "function");
                ObjectNode f = c.putObject("function"); f.put("name", "note"); f.put("arguments", args.toString());
            }
            return m;
        }

        boolean writing(ArrayNode history, ArrayNode tools) {
            List<String> n = names(tools);
            return n.contains("write_section") || (n.equals(List.of("done")) && history.get(0).path("content").asText().contains("write_section"));
        }

        /** The writer's turn: as the scripted drive writes (Answer, Sources, done). */
        ObjectNode write(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) { return super.chat(history, tools, maxTokens, toolChoice); }

        /** The revision turns asked of this drive, each the number of flagged sentences it was given. */
        final List<Integer> revisions = new CopyOnWriteArrayList<>();
        /** The revision turn the drive refuses, counted from 1; 0 for none. */
        int refusesRevisionTurn = 0;

        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            if (names(tools).equals(List.of("revise"))) {   // the revision after the checks: each flagged sentence left out
                String u = history.get(0).path("content").asText();
                int n = (int) u.substring(u.indexOf("THE FLAGGED SENTENCES:"), u.indexOf("\nEVIDENCE (the research notes):")).lines().filter(l -> l.matches("\\d+\\. .*")).count();
                revisions.add(n);
                if (revisions.size() == refusesRevisionTurn) throw new IllegalStateException("drive HTTP 400: the stand-in refuses this turn");
                ObjectNode m = J.createObjectNode(); m.put("role", "assistant"); m.putNull("content");
                ArrayNode calls = m.putArray("tool_calls");
                for (int k = 1; k <= n; k++) { ObjectNode c = calls.addObject(); c.put("id", "r" + k); c.put("type", "function"); ObjectNode f = c.putObject("function"); f.put("name", "revise"); f.put("arguments", J.createObjectNode().put("n", k).put("revised", "").put("why", "nothing read supports it").toString()); }
                return m;
            }
            if (writing(history, tools)) {
                writer.add(new Asked(history.get(0).path("content").asText(), history.get(1).path("content").asText(), String.join(",", names(tools)), history.size()));
                return write(history, tools, maxTokens, toolChoice);
            }
            if (notes <= 1) return super.chat(history, tools, maxTokens, toolChoice);
            offered.add(String.join(",", names(tools)));
            histories.add(history.deepCopy());
            if (names(tools).equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "closed on the deadline"));
            int turn = assistantTurns(history) + 1;
            String sub = sub(history);
            return switch (turn) {
                case 1 -> call("web_search", J.createObjectNode().put("query", "antikythera gears"));
                case 2 -> call("web_fetch", J.createObjectNode().put("url", "https://example.org/gears"));
                case 3 -> {
                    List<ObjectNode> list = new ArrayList<>();
                    for (int k = 1; k <= notes; k++) {
                        String head = (k == notes ? "DEEP-MARK " + sub + ": " : "") + "for " + sub + ", fact " + k + " is that the gears were cut by hand ";
                        String claim = head + "with files and a dividing plate, ".repeat(Math.max(1, (claimChars - head.length()) / 33));
                        list.add(J.createObjectNode().put("claim", claim.strip()).put("source", "https://example.org/gears").put("quote", "cut by hand with files"));
                    }
                    yield many(list);
                }
                default -> call("done", J.createObjectNode().put("summary", "what " + sub + " established: hand-cut, one source"));
            };
        }

        @Override public int contextWindow() { return WINDOW; }
    }

    /**
     * The stand-in writing in parts, over reports of twenty notes of 600 characters (about 12,400 characters a report, two to a part). A part
     * writes one section for each sub-question its evidence holds, "Detail of …", and closes; the closing writes Answer, Conflicts and
     * uncertainty and Sources, and closes with its caveats.
     */
    static class Parted extends Reports {
        int fetchesEachPart = 0;          // pages a part asks to fetch before it writes: https://example.org/more-<part>-<n>
        boolean partsAddNothing = false;  // every part calls done at once
        int failsOnPart = 0;              // the drive refuses this part's every call
        boolean figures = false;          // each part's section states four figures no note or source states, which the checks flag
        IntConsumer partOpened = k -> { };
        Parted() {
            super(20, 600);
            for (int p = 1; p <= 4; p++) for (int k = 1; k <= 3; k++) GivenAddresses.received("1. More — https://example.org/more-" + p + "-" + k);   // given by a search, read by no worker
        }

        List<Asked> part(int k) { return writer.stream().filter(a -> a.part() && a.number() == k).toList(); }
        List<Asked> closing() { return writer.stream().filter(a -> !a.part()).toList(); }

        static List<String> subsIn(String user) {
            List<String> out = new ArrayList<>();
            for (String l : user.substring(user.indexOf("EVIDENCE (part")).split("\n")) if (l.startsWith("SUB-QUESTION: ") && !out.contains(l.substring(14).strip())) out.add(l.substring(14).strip());
            return out;
        }

        static String detail(String sub) { return "What " + sub + " found: the gears were cut by hand [1]. The notes say so again."; }

        /** A section's text with four figures nothing read states: {@code base} + 1 … + 4. */
        static String figures(String sub, int base) {
            StringBuilder b = new StringBuilder(detail(sub));
            for (int k = 1; k <= 4; k++) b.append(" The workshop of ").append(sub).append(" kept ").append(base + k).append(" files in its store [1].");
            return b.toString();
        }

        @Override ObjectNode write(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            Asked a = new Asked(history.get(0).path("content").asText(), history.get(1).path("content").asText(), "", history.size());
            int turn = assistantTurns(history) + 1;
            boolean onlyDone = names(tools).equals(List.of("done"));
            if (a.part()) {
                int k = a.number();
                if (turn == 1) partOpened.accept(k);
                if (k == failsOnPart) throw new IllegalStateException("drive HTTP 400: the stand-in refuses this part");
                if (onlyDone || partsAddNothing) return call("done", J.createObjectNode().put("summary", ""));
                if (turn <= fetchesEachPart) return call("web_fetch", J.createObjectNode().put("url", "https://example.org/more-" + k + "-" + turn));
                List<String> subs = subsIn(a.user());
                int s = turn - fetchesEachPart;
                return s <= subs.size() ? call("write_section", J.createObjectNode().put("heading", "Detail of " + subs.get(s - 1)).put("text", figures ? figures(subs.get(s - 1), 8100 + 10 * (FIVE.indexOf(subs.get(s - 1)) + 1)) : detail(subs.get(s - 1))))
                        : call("done", J.createObjectNode().put("summary", ""));
            }
            if (onlyDone) return call("done", J.createObjectNode().put("summary", "closed on the deadline"));
            return switch (turn) {
                case 1 -> call("write_section", J.createObjectNode().put("heading", "Answer").put("text", "The gears were cut by hand, as every lane found [1]."));
                case 2 -> call("write_section", J.createObjectNode().put("heading", "Conflicts and uncertainty").put("text", "The sections do not disagree."));
                case 3 -> call("write_section", J.createObjectNode().put("heading", "Sources").put("text", "https://example.org/gears"));
                default -> call("done", J.createObjectNode().put("summary", "one source only"));
            };
        }
    }

    /** The run's evidence as the pieces the write-up was handed: the blocks the run made itself, then each worker's report. */
    static List<String> pieces(String evidence) { return Arrays.asList(evidence.split("\n\n(?=SUB-QUESTION: )")); }

    static final String WRITE_FIRST = "\n\nWrite the 'Answer' section first.";
    static final List<String> FIVE = List.of("lane one", "lane two", "lane three", "lane four", "lane five");

    static Researcher.Ask ask(List<String> subs) { return new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 0, subs); }

    /** The headings of a report, in order. */
    static List<String> headings(String answer) { return answer.lines().filter(l -> l.startsWith("## ")).map(l -> l.substring(3)).toList(); }

    // ---- today's write-up, pinned before the write-up in parts was written ----

    /**
     * Reports that fit the writer's room: one conversation, the system prompt that asks for the Answer first, the evidence the coverage
     * block and every report whole, three requests (Answer, Sources, done) each carrying the conversation so far, and the report's
     * sections in the order written, the caveats after them.
     */
    @Test
    void reportsThatFitAreWrittenInOneConversationFromEveryReportWhole() {
        Reports drive = new Reports(1, 0);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = new Researcher(drive, new ResearcherTest.FakeTools(), log::add, 2).run(ask(List.of("how were the gears cut?", "who cut them?")), "");
        List<String> pieces = pieces(r.evidence());
        assertEquals(2, pieces.size(), r.evidence());
        assertTrue(Researcher.estTokens(r.evidence()) < WINDOW * 0.28, "the reports fit the room");
        assertEquals(3, drive.writer.size(), "Answer, Sources, done: " + drive.writer);
        for (int i = 0; i < 3; i++) {
            Asked a = drive.writer.get(i);
            assertEquals(drive.writer.get(0).system(), a.system(), "one conversation");
            assertEquals(drive.writer.get(0).user(), a.user(), "one conversation");
            assertEquals("web_fetch,write_section,done", a.tools());
            assertEquals(2 + 2 * i, a.messages(), "each request carries the conversation so far");
        }
        Asked first = drive.writer.get(0);
        assertTrue(first.system().contains("You are writing an investigation for a library's shelves, from evidence gathered by parallel sub-investigations. "), first.system());
        assertTrue(first.system().contains("Write with write_section, ONE section per call, in this order: 'Answer' (the direct answer to the ask, first), then one section per sub-question or theme"), first.system());
        assertTrue(first.user().startsWith("THE ASK:\nHow were the Antikythera gears cut, and by whom?\n\n"), first.user());
        assertTrue(first.user().endsWith("EVIDENCE:\n" + Researcher.coverage(pieces) + "\n" + String.join("\n\n", pieces) + WRITE_FIRST), "the coverage block, then every report whole: " + first.user());
        String answer = r.answer();
        assertTrue(answer.startsWith("## Answer\n\nThe gears were cut by hand"), answer);
        assertTrue(answer.indexOf("## Answer") < answer.indexOf("## Sources") && answer.indexOf("## Sources") < answer.indexOf("## Caveats"), answer);
        assertTrue(log.stream().noneMatch(l -> l.contains("in parts")), log.toString());
    }

    /**
     * Reports that do not fit, written as before the write-up in parts, which the switch set off gives back: one conversation, its evidence
     * the coverage block and the reports cut to the room by {@link Researcher#fitNotes}, each keeping its head and its first notes; the last
     * note of a long report does not reach the writer.
     */
    @Test
    void withTheSwitchOffReportsThatDoNotFitAreCutToTheRoomInOneConversationAsBefore() throws IOException {
        partsOff();
        assertFalse(Researcher.writeUpInParts());
        Reports drive = new Reports(20, 600);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = new Researcher(drive, new ResearcherTest.FakeTools(), log::add, 2).run(ask(FIVE), "");
        List<String> pieces = pieces(r.evidence());
        assertEquals(5, pieces.size());
        assertTrue(Researcher.estTokens(r.evidence()) > WINDOW * 0.28 * 1.5, "the reports are half as large again as the room: " + Researcher.estTokens(r.evidence()));
        assertTrue(r.evidence().contains("DEEP-MARK lane one:"), "the run has the marked note");
        assertEquals(3, drive.writer.size(), "Answer, Sources, done: " + drive.writer);
        Asked first = drive.writer.get(0);
        for (Asked a : drive.writer) { assertEquals(first.system(), a.system(), "one conversation"); assertEquals(first.user(), a.user(), "one conversation"); }
        assertTrue(first.user().endsWith("EVIDENCE:\n" + Researcher.coverage(pieces) + "\n" + Researcher.fitNotes(pieces, WINDOW) + WRITE_FIRST), first.user());
        assertFalse(first.user().contains("DEEP-MARK"), "the cut drops the last notes of every report");
        for (String lane : FIVE) assertTrue(first.user().contains("SUB-QUESTION: " + lane), "every report keeps its head");
        String answer = r.answer();
        assertTrue(answer.indexOf("## Answer") < answer.indexOf("## Sources") && answer.indexOf("## Sources") < answer.indexOf("## Caveats"), answer);
        assertTrue(log.stream().noneMatch(l -> l.contains("parts")), log.toString());
    }

    // ---- the write-up in parts ----

    /**
     * Five reports of about 12,400 characters through a room of about 35,800: three parts of two, two and one report, each part's request
     * holding its reports whole (the marked last note among them, which the one conversation drops), the later parts told the headings the
     * earlier ones wrote, each part's brief its own; the closing on a brief of its own, shown the parts' headings as the report's contents and
     * their sections as its evidence, none of the reports' notes; the report the closing's Answer, the parts' sections in order, the closing's
     * others, the caveats. The log, the run's notes and the trace say so.
     */
    @Test
    void reportsThatDoNotFitAreWrittenInPartsEachFromItsReportsWholeAndClosedInOne(@TempDir Path tmp) throws Exception {
        assertTrue(Researcher.writeUpInParts(), "on unless set");
        LibraryStore traces = new LibraryStore(tmp.resolve("traces")); traces.init();
        Parted drive = new Parted();
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher researcher = new Researcher(drive, new ResearcherTest.FakeTools(), log::add, 2);
        researcher.trace(RunTrace.open(traces, "J-0001"));
        Researcher.Result r = researcher.run(ask(FIVE), "");
        List<String> pieces = pieces(r.evidence());
        assertEquals(5, pieces.size());

        // three parts, of two, two and one report, each request holding its reports whole
        assertEquals(List.of(3, 3, 2), List.of(drive.part(1).size(), drive.part(2).size(), drive.part(3).size()), "two sections and the close, two and the close, one and the close: " + drive.writer.size());
        assertTrue(drive.part(4).isEmpty());
        int[][] groups = {{0, 1}, {2, 3}, {4}};
        for (int k = 1; k <= 3; k++) {
            for (Asked a : drive.part(k)) { assertEquals(drive.part(k).get(0).user(), a.user(), "one conversation a part"); assertEquals(drive.part(k).get(0).system(), a.system()); }
            String user = drive.part(k).get(0).user();
            assertTrue(user.contains("EVIDENCE (part " + k + " of 3):\n"), user);
            for (int i = 0; i < 5; i++) {
                final int at = i;
                boolean mine = Arrays.stream(groups[k - 1]).anyMatch(x -> x == at);
                assertEquals(mine, user.contains(pieces.get(i)), "part " + k + " holds report " + (i + 1) + " whole, and only its own reports");
                assertEquals(mine, user.contains("DEEP-MARK " + FIVE.get(i) + ":"), "the marked last note reaches the part");
            }
            assertTrue(user.endsWith("\n\nWrite this part's first section."), user);
            assertEquals("web_fetch,write_section,done", drive.part(k).get(0).tools(), "the write-up's tools");
        }
        assertFalse(drive.part(1).get(0).user().contains("SECTIONS THE EARLIER PARTS WROTE"), "the first part has no earlier part");
        assertTrue(drive.part(2).get(0).user().contains("SECTIONS THE EARLIER PARTS WROTE (each heading with its first sentence):\n- Detail of lane one: What lane one found: the gears were cut by hand [1].\n- Detail of lane two: What lane two found: the gears were cut by hand [1].\n\nEVIDENCE (part 2 of 3)"), drive.part(2).get(0).user());
        assertTrue(drive.part(3).get(0).user().contains("- Detail of lane four: What lane four found"), "every earlier part's headings");
        String partBrief = drive.part(1).get(0).system();
        assertTrue(partBrief.endsWith(Researcher.partBrief(ReportOptions.NONE.sectionChars())), "a part's brief is its own, and nothing follows it in this run: " + partBrief);
        String partAsked = partBrief + drive.part(1).get(0).user();
        for (String whole : List.of(ReportBasis.RULES.substring(0, 40), ReportBasis.CHECKED_HEADING, ReportBasis.OPEN_HEADING, "'Answer'", "'Sources'", "Sources section", "Conflicts and uncertainty", "THE REPORT'S BASIS"))
            assertFalse(partAsked.contains(whole), "a part's request holds none of the whole report's sections: " + whole);

        // the closing: its own brief, the report's contents, the parts' sections as its evidence, none of the reports' notes
        List<Asked> closing = drive.closing();
        assertEquals(4, closing.size(), "Answer, Conflicts and uncertainty, Sources, done");
        assertTrue(closing.stream().allMatch(Asked::closing), "the closing's brief");
        String user = closing.get(0).user(), system = closing.get(0).system();
        assertTrue(system.contains(Researcher.closingBrief(ReportOptions.NONE.sectionChars()) + Researcher.CLOSING_RULES + ReportBasis.RULES), system);
        for (String whole : List.of("'Answer' first", "'" + ReportBasis.CHECKED_HEADING + "'", "'Conflicts and uncertainty'", "'" + ReportBasis.OPEN_HEADING + "'", "'Sources'", "one table over everything", "call done with the caveats"))
            assertTrue(system.contains(whole), "the closing's brief names " + whole);
        for (String detail : List.of("per sub-question", "supporting detail", "per theme", "or theme"))
            assertFalse((system + user).contains(detail), "nothing the closing is shown asks for detail sections: " + detail);
        assertTrue(user.contains("THE REPORT'S CONTENTS, the sections that stand after your 'Answer', in order:\n- Detail of lane one\n- Detail of lane two\n- Detail of lane three\n- Detail of lane four\n- Detail of lane five\n\nEVIDENCE:\n"), user);
        assertTrue(user.contains("EVIDENCE:\n" + Researcher.coverage(pieces) + "\n" + Researcher.SECTIONS_WRITTEN + "\n\n## Detail of lane one\n\n" + Parted.detail("lane one")), user);
        for (String lane : FIVE) assertTrue(user.contains("## Detail of " + lane + "\n\n" + Parted.detail(lane)), "every part's section, whole: " + lane);
        assertFalse(user.contains("DEEP-MARK") || user.contains("fact 1 is that") || user.contains("SUB-QUESTION: "), "none of the reports themselves: " + user);
        assertFalse(user.contains(Researcher.UNWRITTEN_SENTENCE));
        assertTrue(user.endsWith(WRITE_FIRST));

        // the report: the closing's Answer, the parts' sections, the closing's others, the caveats
        assertEquals(List.of("Answer", "Detail of lane one", "Detail of lane two", "Detail of lane three", "Detail of lane four", "Detail of lane five", "Conflicts and uncertainty", "Sources", "Caveats"),
                headings(r.answer()).subList(0, 9), r.answer());
        assertTrue(r.done(), "finished as the closing finished");
        assertTrue(r.answer().contains("## Caveats\n\none source only"), "the closing's caveats");

        // said where it happens
        assertTrue(log.stream().anyMatch(l -> l.startsWith("write-up: the workers' 5 reports, ") && l.contains("do not fit the writer's room whole, and one conversation would have shown it ")
                && l.endsWith("the report is written in 3 parts instead, each from reports read whole, and closed in one more")), log.toString());
        String done = "write-up: written in 3 parts from the workers' 5 reports, each read whole, and closed in one more";
        assertTrue(log.contains(done), log.toString());
        assertTrue(r.log().contains(done), "the run's notes: " + r.log());
        String traced = Files.readString(RunTrace.fileFor(traces, "J-0001"));
        long before = 0; for (String p : pieces) before += p.length();
        assertTrue(traced.contains("\"capture\":\"write_up_parts\",\"step\":\"synthesis\",\"writer\":\"writer\",\"parts\":3,\"reports\":5,\"chars_before\":" + before + ",\"chars_one_conversation\":" + Researcher.fitNotes(pieces, WINDOW).length() + ",\"context_tokens\":" + WINDOW), traced);
        assertFalse(traced.contains("\"step\":\"synthesis\",\"pieces\""), "no cut of the reports for the write-up: nothing was cut");
    }

    /**
     * The groups: the reports of one sub-question together (a second round's report of the first sub-question joins the first's, ahead of the
     * second sub-question's), packed in turn into groups that fit the room whole; a report larger than the room alone a group of its own;
     * the pieces that are no worker's report in no group, their size off every part's room. Reports that fit whole, or make one group, are
     * written in one conversation.
     */
    @Test
    void theReportsOfOneSubQuestionStandTogetherAndALargeReportIsAPartOfItsOwn() {
        String a1 = report("alpha", 3000, 1), b1 = report("beta", 3000, 1), a2 = report("alpha", 3000, 2), big = report("delta", 12_000, 1), c1 = report("gamma", 3000, 1);
        String small = "THE KINDS OF DOING THIS ASK NAMES:\n" + "k".repeat(4 * 900);   // 900 tokens: the room for reports is 8,060
        Researcher.Parts p = Researcher.Parts.of(List.of(small, a1, b1, a2, big, c1), WINDOW);
        assertEquals(List.of(small), p.general());
        assertEquals(List.of(List.of(a1, a2), List.of(b1), List.of(big), List.of(c1)), p.groups(), "alpha's two reports together, the large one alone");
        assertTrue(p.needed());
        assertEquals(5, p.reports());
        // the general pieces' size comes off the room: at 3,000 tokens, two reports of 3,000 no longer fit beside them
        String large = "GAUGE TO MILLIMETRES:\n" + "g".repeat(4 * 3000);
        assertEquals(List.of(List.of(a1), List.of(a2), List.of(b1), List.of(big), List.of(c1)), Researcher.Parts.of(List.of(large, a1, b1, a2, big, c1), WINDOW).groups());
        // the large report's part sees it cut as the one conversation cuts it: its head and its first notes
        String cut = Researcher.fitNotes(List.of(small, big), WINDOW);
        assertTrue(cut.contains("SUB-QUESTION: delta") && cut.contains("note 1 of delta") && !cut.contains("DEEP-MARK delta"), "cut to the room");
        // what fits whole is one conversation; so is a single group
        assertFalse(Researcher.Parts.of(List.of(small, a1, b1), WINDOW).needed(), "fits whole");
        assertFalse(Researcher.Parts.of(List.of(small, big), WINDOW).needed(), "one large report is one group");
        assertTrue(Researcher.Parts.of(List.of(small, a1, b1), WINDOW).whole());
    }

    /** A worker's report of about {@code tokens} tokens: its sub-question, a summary, notes, the last marked. */
    static String report(String sub, int tokens, int round) {
        StringBuilder b = new StringBuilder("SUB-QUESTION: " + sub + "\nSUMMARY: what " + sub + " established in round " + round + "\nEVIDENCE:");
        for (int k = 1; b.length() < tokens * 4 - 80; k++) b.append("\n- note ").append(k).append(" of ").append(sub).append(", round ").append(round).append(": the gears were cut by hand with files — source: https://example.org/").append(sub);
        return b.append("\n- DEEP-MARK ").append(sub).append(" — source: https://example.org/").append(sub).toString();
    }

    /** The run's own blocks, the pieces that are no worker's report, reach every part and the closing whole. */
    @Test
    void theRunsOwnBlocksReachEveryPartAndTheClosing() {
        Parted drive = new Parted();
        Researcher.Ask ask = new Researcher.Ask("What gauge of sheet steel did armourers use for a helm?", "broad", 0, FIVE).withFields(List.of("crafts"));
        Researcher.Result r = new Researcher(drive, new ResearcherTest.FakeTools(), s -> { }, 2).run(ask, "");
        List<String> pieces = pieces(r.evidence());
        String general = pieces.get(0);
        assertFalse(general.startsWith("SUB-QUESTION: "), "the field's block comes first: " + general);
        assertTrue(general.contains("GAUGE TO MILLIMETRES"), general);
        assertTrue(pieces.size() >= 6, "the block and the five reports, and whatever the critic sent round again: " + pieces.size());
        Researcher.Parts parts = Researcher.Parts.of(pieces, WINDOW);
        assertEquals(List.of(general), parts.general());
        int n = parts.groups().size();
        assertTrue(n >= 3, "the field's block leaves room for two reports a part at most: " + n);
        for (int k = 1; k <= n; k++) {
            List<String> own = new ArrayList<>(List.of(general)); own.addAll(parts.groups().get(k - 1));
            assertTrue(drive.part(k).get(0).user().contains("EVIDENCE (part " + k + " of " + n + "):\n" + Researcher.coverage(own) + "\n" + general + "\n\n" + String.join("\n\n", parts.groups().get(k - 1)) + "\n\nWrite this part's first section."),
                    "part " + k + "'s evidence: the run's block whole, then its reports whole");
        }
        assertTrue(drive.part(n + 1).isEmpty());
        String closing = drive.closing().get(0).user();
        assertTrue(closing.contains("EVIDENCE:\n" + Researcher.coverage(pieces) + "\n" + general + "\n\n" + Researcher.SECTIONS_WRITTEN + "\n\n## Detail of lane one"), "the closing sees it, before the sections: " + closing);
    }

    /**
     * The run's time ends among the parts: a part takes 35 minutes of a 60-minute run on the test's clock, so after the first there is no
     * room for another and the closing. The closing still runs; the four reports of the two parts not written reach it under their sentence,
     * cut to fit as the one conversation cuts them; the log and the run's notes say how many parts were written and how many reports were not
     * written from.
     */
    @Test
    void whenTheTimeEndsAmongThePartsTheClosingRunsWithTheReportsNoPartWroteFromCutToFit() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        Researcher.Budget.NOW = clock::get;
        Parted drive = new Parted();
        drive.partOpened = k -> clock.addAndGet(35 * 60_000L);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Ask timed = new Researcher.Ask("How were the Antikythera gears cut, and by whom?", "broad", 0, FIVE, "both", List.of(), 60);
        Researcher.Result r = new Researcher(drive, new ResearcherTest.FakeTools(), log::add, 2).run(timed, "");
        List<String> pieces = pieces(r.evidence());
        assertEquals(3, drive.part(1).size(), "the first part: its two sections and its close");
        assertTrue(drive.part(2).isEmpty() && drive.part(3).isEmpty(), "no room for a second part");
        List<Asked> closing = drive.closing();
        assertEquals(4, closing.size(), "the closing ran: " + closing.size());
        String user = closing.get(0).user();
        assertTrue(user.contains(Researcher.SECTIONS_WRITTEN + "\n\n## Detail of lane one\n\n" + Parted.detail("lane one") + "\n\n## Detail of lane two\n\n" + Parted.detail("lane two") + "\n\n" + Researcher.UNWRITTEN_SENTENCE + "\n\n"), user);
        List<String> left = pieces.subList(2, 5);
        List<String> fitted = Researcher.fitEach(new ArrayList<>(List.of("## Detail of lane one\n\n" + Parted.detail("lane one"), "## Detail of lane two\n\n" + Parted.detail("lane two"), left.get(0), left.get(1), left.get(2))), WINDOW);
        assertTrue(user.contains(Researcher.UNWRITTEN_SENTENCE + "\n\n" + String.join("\n\n", fitted.subList(2, 5)) + WRITE_FIRST), "the reports left over, fitted together with the sections: " + user);
        for (String lane : FIVE.subList(2, 5)) { assertTrue(user.contains("SUB-QUESTION: " + lane), "its head reaches the closing"); assertFalse(user.contains("DEEP-MARK " + lane), "cut to fit, as before"); }
        assertFalse(user.contains("SUB-QUESTION: lane one"), "a report a part wrote from reaches the closing only as its sections");
        assertTrue(r.answer().startsWith("## Answer\n\n"), "a report never ends without its Answer: " + r.answer());
        assertEquals(List.of("Answer", "Detail of lane one", "Detail of lane two", "Conflicts and uncertainty", "Sources", "Caveats"), headings(r.answer()).subList(0, 6), r.answer());
        String said = "write-up: 1 of 3 parts written (the run's time ran out); 3 of the 5 reports were not written from in a part, and went to the closing cut to fit, as before";
        assertTrue(log.contains(said), log.toString());
        assertTrue(r.log().contains(said), "the run's notes: " + r.log());
    }

    /** The turns and the time a part may take: what leaves the closing its own, reckoned on the test's clock. */
    @Test
    void aPartStartsOnlyWhereTheClosingKeepsItsTurnsAndTheTimeHoldsItAndTheClosing() {
        Researcher.Budget b = new Researcher.Budget(40);   // a reserve of 15, of which the cite-check keeps 6
        while (b.left() > Researcher.CHECK_TURNS + Researcher.Budget.ANOTHER_WRITE_UP_TURNS + 2) assertTrue(b.take());
        assertEquals(2, b.partTurns(), "a section and the close");
        assertTrue(b.turnsForPart());
        assertTrue(b.take());
        assertFalse(b.turnsForPart(), "the next part would take the closing's turns");
        assertTrue(new Researcher.Budget(0).turnsForPart(), "no turn ceiling");
        assertTrue(new Researcher.Budget(0).partTurns() > Researcher.SYNTH_TURNS * 3);

        AtomicLong clock = new AtomicLong(5_000_000L);
        Researcher.Budget.NOW = clock::get;
        Researcher.Budget t = new Researcher.Budget(0, 60);
        t.wrapUp(5 * 60_000L);
        assertTrue(t.timeForPart(10 * 60_000L), "10 minutes for the part and 5 for the closing and the checks, of 60");
        clock.addAndGet(45 * 60_000L);
        assertTrue(t.timeForPart(10 * 60_000L), "60 of 60");
        clock.addAndGet(60_000L);
        assertFalse(t.timeForPart(10 * 60_000L), "61 of 60: the closing would not fit after the part");
        assertTrue(new Researcher.Budget(0, 0).timeForPart(Long.MAX_VALUE / 4), "no time ceiling");
    }

    /**
     * A part whose drive refuses it neither writes nor closes: its reports go to the closing as reports no part was written from, and the
     * parts after it are written. When every part closes without a section, the report is the one conversation, the reports cut as before.
     */
    @Test
    void aPartThatWritesNothingLeavesItsReportsToTheClosingAndNoSectionAtAllIsTheOneConversation() {
        Parted drive = new Parted();
        drive.failsOnPart = 2;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = new Researcher(drive, new ResearcherTest.FakeTools(), log::add, 2).run(ask(FIVE), "");
        List<String> pieces = pieces(r.evidence());
        assertEquals(1, drive.part(2).size(), "asked once, refused");
        assertEquals(2, drive.part(3).size(), "the part after it was written");
        String user = drive.closing().get(0).user();
        assertTrue(user.contains(Researcher.UNWRITTEN_SENTENCE + "\n\n" + pieces.get(2).substring(0, 40)) && user.contains("SUB-QUESTION: lane four"), user);
        assertTrue(user.contains("## Detail of lane five"));
        assertTrue(log.contains("write-up: 2 of 3 parts written (1 part ended without writing a section or closing); 2 of the 5 reports were not written from in a part, and went to the closing cut to fit, as before"), log.toString());
        assertTrue(drive.classifies.stream().noneMatch(c -> c.startsWith("Answer the ask from the evidence")), "no prose answer is asked for in a part's place: " + drive.classifies);

        Parted silent = new Parted();
        silent.partsAddNothing = true;
        List<String> log2 = new CopyOnWriteArrayList<>();
        Researcher.Result r2 = new Researcher(silent, new ResearcherTest.FakeTools(), log2::add, 2).run(ask(FIVE), "");
        List<String> pieces2 = pieces(r2.evidence());
        assertEquals(3, silent.writer.stream().filter(Asked::part).count(), "each part closed at once");
        assertTrue(silent.closing().get(0).user().endsWith("EVIDENCE:\n" + Researcher.coverage(pieces2) + "\n" + Researcher.fitNotes(pieces2, WINDOW) + WRITE_FIRST), "the one conversation's evidence");
        assertTrue(log2.contains("write-up: no part wrote a section, so the report was written in one conversation from the reports cut to fit, as before"), log2.toString());
        assertTrue(r2.answer().startsWith("## Answer"), r2.answer());
    }

    /** The write-up's allowance of fetches is the write-up's: shared by its parts and its closing, not renewed for each part. */
    @Test
    void thePartsShareTheWriteUpsOneAllowanceOfFetches() throws IOException {
        Config.set("RESEARCHZOSHO_WRITEUP_FETCHES", "2"); Config.invalidate();
        Parted drive = new Parted();
        drive.fetchesEachPart = 2;
        ResearcherTest.FakeTools tools = new ResearcherTest.FakeTools();
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = new Researcher(drive, tools, log::add, 2).run(ask(FIVE), "");
        assertEquals(5 + 2, tools.fetches.get(), "a page for each worker, and two for the whole write-up");
        assertEquals(2, r.stats().path("writer_fetches").asInt());
        assertEquals(4, r.stats().path("writer_fetches_refused").asInt());
        assertTrue(log.contains("write-up: 2 page(s) fetched to verify, of an allowance of 2; 4 more asked for after it was used, and not fetched"), log.toString());
        assertEquals(1, log.stream().filter(l -> l.contains("page(s) fetched to verify")).count(), "said once, for the whole write-up");
    }

    /**
     * A run stopped while it wrote its second part, and taken up again from its kept work: the first part, written before the stop, is not
     * asked for again, and no writer's request is made twice; the report is the one a run nobody stopped writes. Each part keeps its calls
     * under a lane of its own on the run's record.
     */
    @Test
    void aResumedRunDoesNotAskAgainForAPartAlreadyWritten(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Parted d0 = new Parted();
        Researcher.Result whole = new Researcher(d0, d0, new ResearcherTest.FakeTools(), s -> { }, 2, null).run(ask(FIVE), "");

        Parted d1 = new Parted();
        Checkpoint first = Checkpoint.open(store, "J-0001", "research", "q");
        Researcher r1 = new Researcher(d1, d1, new ResearcherTest.FakeTools(), s -> { }, 2, null).checkpoint(first);
        r1.stopWhen(() -> !d1.part(2).isEmpty());   // stopped at the turn after the second part's first
        assertThrows(Stopping.Requested.class, () -> r1.run(ask(FIVE), ""));
        first.close();
        assertEquals(3, d1.part(1).size(), "the first part was written before the stop");
        assertEquals(1, d1.part(2).size());
        assertTrue(Checkpoint.lines(store, "J-0001").stream().anyMatch(l -> l.startsWith("{\"k\":\"m|w/writer/1/")), "the first part's calls are kept under its own lane");

        Parted d2 = new Parted();
        Checkpoint second = Checkpoint.open(store, "J-0001", "research", "q");
        assertTrue(second.resumed());
        Researcher.Result resumed = new Researcher(d2, d2, new ResearcherTest.FakeTools(), s -> { }, 2, null).checkpoint(second).run(ask(FIVE), "");
        second.close();
        assertTrue(d2.part(1).isEmpty(), "the part written before the stop is not asked for again: " + d2.writer.size());
        assertEquals(d0.writer.size(), d1.writer.size() + d2.writer.size(), "no writer's request made twice");
        assertEquals(whole.answer(), resumed.answer(), "the same report");
    }

    // ---- what each conversation is shown ----

    /**
     * A part is shown what shapes the detail and nothing of the report as a whole: its own brief and the conventions, which say how a claim
     * of their kind is written; not the report's basis, the citations the options asked for, a field's writer rules or a goal's shape. The
     * closing is shown all of those, after the line that says it writes from them what they ask across the whole answer.
     */
    @Test
    void aPartIsShownTheRulesOfTheDetailAndTheClosingTheRulesOfTheWhole() {
        Parted drive = new Parted();
        Researcher.Ask ask = new Researcher.Ask("What gauge of sheet steel did armourers use for a helm?", "broad", 0, FIVE).withFields(List.of("crafts", "law"));
        Researcher researcher = new Researcher(drive, new ResearcherTest.FakeTools(), s -> { }, 2);
        researcher.options(new ReportOptions("", "apa", ""));
        researcher.run(ask, "");
        String crafts = Profiles.known().stream().filter(p -> p.name().equals("crafts")).findFirst().orElseThrow().writerRules().strip();
        String conventions = researcher.conventionRules(ask), goals = researcher.goalShapes(ask);
        assertTrue(conventions.contains("THE LAW CONVENTION."), conventions);
        assertFalse(drive.part(1).isEmpty() || drive.closing().isEmpty());
        String part = drive.part(1).get(0).system();
        assertTrue(part.endsWith(conventions), "the conventions close a part's brief: " + part);
        for (String whole : List.of(ReportBasis.RULES.substring(0, 40), ReportBasis.CHECKED_HEADING, ReportBasis.OPEN_HEADING, "THE CITATIONS THE PERSON ASKED FOR", "CRAFTS: ", crafts.substring(0, 60), "LAW: ", "THE REPORT SERVES THE GOAL", "THE FORMAT THE PERSON ASKED FOR"))
            assertFalse(part.contains(whole), "a part's brief holds none of the whole report's rules: " + whole);
        String closing = drive.closing().get(0).system();
        assertTrue(closing.contains(Researcher.CLOSING_RULES + ReportBasis.RULES + new ReportOptions("", "apa", "").rules()), closing);
        assertTrue(closing.contains("CRAFTS: " + crafts) && closing.contains("LAW: ") && closing.endsWith(conventions), closing);
        if (!goals.isEmpty()) assertTrue(closing.contains(goals), "the goals' shapes: " + goals);
    }

    /**
     * A length or a shape asked of the whole report keeps the one conversation: a short report is written as one, from the reports cut to fit,
     * and the log says why. A long report is written in parts, and the closing is given no length to fill.
     */
    @Test
    void aReportAskedForALengthOrAShapeOfItsOwnIsWrittenInOneConversation() {
        Parted shortOne = new Parted();
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher r = new Researcher(shortOne, new ResearcherTest.FakeTools(), log::add, 2);
        r.options(new ReportOptions("short", "", ""));
        r.run(ask(FIVE), "");
        assertTrue(shortOne.writer.stream().noneMatch(a -> a.part() || a.closing()), "the one conversation");
        assertTrue(shortOne.writer.get(0).system().contains("THE LENGTH THE PERSON ASKED FOR: a short report"), shortOne.writer.get(0).system());
        assertTrue(log.contains("write-up: the workers' reports do not fit the writer's room whole, but the report was asked for a length or a shape of its own, so it is written in one conversation from the reports cut to fit, as before"), log.toString());

        Parted longOne = new Parted();
        Researcher l = new Researcher(longOne, new ResearcherTest.FakeTools(), s -> { }, 2);
        l.options(new ReportOptions("long", "", ""));
        l.run(ask(FIVE), "");
        assertFalse(longOne.part(1).isEmpty(), "a long report is written in parts");
        assertTrue(longOne.part(1).get(0).system().contains(Researcher.partBrief(2500)), "its parts' sections as long as a long report's");
        assertFalse(longOne.closing().get(0).system().contains("THE LENGTH THE PERSON ASKED FOR"), "the closing has no length to fill");

        assertFalse(Researcher.shapedWhole(ReportOptions.NONE, ""));
        assertTrue(Researcher.shapedWhole(new ReportOptions("medium", "", ""), ""));
        assertTrue(Researcher.shapedWhole(new ReportOptions("", "", "reading-list"), ""));
        assertTrue(Researcher.shapedWhole(ReportOptions.NONE, "a short summary"));
        assertTrue(Researcher.shapedWhole(ReportOptions.NONE, "in under 500 words"));
        assertTrue(Researcher.shapedWhole(ReportOptions.NONE, "an outline"));
        assertFalse(Researcher.shapedWhole(ReportOptions.NONE, "a table"), "one table over everything is the closing's");
        assertFalse(Researcher.shapedWhole(ReportOptions.NONE, "a detailed report in Japanese"));
        assertFalse(Researcher.shapedWhole(new ReportOptions("", "apa", ""), ""), "citations shape no body");
    }

    // ---- the revision's turns ----

    /** A text of {@code n} sentences, each flagged for a figure nothing read states. */
    static String flaggedText(int n) {
        StringBuilder b = new StringBuilder("## Answer\n\n");
        for (int k = 1; k <= n; k++) b.append("Store ").append(k).append(" kept ").append(8100 + k).append(" files. [number not in any note or source read this run: ").append(8100 + k).append("]\n");
        return b.append("That is all.").toString();
    }

    /**
     * Twelve flagged sentences a revision turn, one turn for each conversation that wrote the report: 30 flagged in a report of one
     * conversation leave 18 never sent, as before; of three conversations all 30 go, in turns of 12, 12 and 6. A turn after the first is not
     * taken once the run's time is past its ceiling, or with no turn left: what it would have held stands as marked, never sent.
     */
    @Test
    void aReportHasARevisionTurnForEachConversationThatWroteIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String text = flaggedText(30);
        assertEquals(30, Researcher.flagged(text).size());
        Reports one = new Reports(1, 0);
        Researcher.Revision rev = new Researcher(one, one, new ResearcherTest.FakeTools(), s -> { }, 1, store).revise(text, RevisionAfterChecksTest.EVIDENCE, RevisionAfterChecksTest.REFS, Map.of(), Set.of(), new Researcher.Budget(0), new ArrayList<>());
        assertEquals(List.of(12), one.revisions);
        assertEquals(18, rev.unsent(), "as before: the rest never sent");
        assertTrue(rev.changes().get(29).startsWith("kept as marked (more than 12 were flagged; not sent for revision)"), rev.changes().get(29));

        Reports three = new Reports(1, 0);
        Researcher.Revision all = new Researcher(three, three, new ResearcherTest.FakeTools(), s -> { }, 1, store).revise(text, RevisionAfterChecksTest.EVIDENCE, RevisionAfterChecksTest.REFS, Map.of(), Set.of(), new Researcher.Budget(0), new ArrayList<>(), 3);
        assertEquals(List.of(12, 12, 6), three.revisions);
        assertEquals(0, all.unsent());
        assertEquals(30, all.changed(), all.changes().toString());
        assertFalse(all.text().contains("files."), "every flagged sentence was left out, the later turns' too: " + all.text());

        AtomicLong clock = new AtomicLong(1_000_000L);
        Researcher.Budget.NOW = clock::get;
        Researcher.Budget timed = new Researcher.Budget(0, 60);
        clock.addAndGet(61 * 60_000L);
        Reports late = new Reports(1, 0);
        Researcher.Revision past = new Researcher(late, late, new ResearcherTest.FakeTools(), s -> { }, 1, store).revise(text, RevisionAfterChecksTest.EVIDENCE, RevisionAfterChecksTest.REFS, Map.of(), Set.of(), timed, new ArrayList<>(), 3);
        assertEquals(List.of(12), late.revisions, "past the ceiling: the first turn only");
        assertEquals(18, past.unsent());

        Researcher.Budget few = new Researcher.Budget(10);
        while (few.left() > 2) assertTrue(few.take());
        Reports two = new Reports(1, 0);
        Researcher.Revision turns = new Researcher(two, two, new ResearcherTest.FakeTools(), s -> { }, 1, store).revise(text, RevisionAfterChecksTest.EVIDENCE, RevisionAfterChecksTest.REFS, Map.of(), Set.of(), few, new ArrayList<>(), 3);
        assertEquals(List.of(12, 12), two.revisions, "two turns left: two");
        assertEquals(6, turns.unsent());

        // a later turn that fails ends the turns: what the first revised stands, the rest are kept with no revision offered, and none is unsent
        Reports refusing = new Reports(1, 0);
        refusing.refusesRevisionTurn = 2;
        List<String> log = new ArrayList<>();
        Researcher.Revision partly = new Researcher(refusing, refusing, new ResearcherTest.FakeTools(), log::add, 1, store).revise(text, RevisionAfterChecksTest.EVIDENCE, RevisionAfterChecksTest.REFS, Map.of(), Set.of(), new Researcher.Budget(0), new ArrayList<>(), 3);
        assertEquals(List.of(12, 12), refusing.revisions, "asked twice, the third never");
        assertEquals(12, partly.changed(), partly.changes().toString());
        assertEquals(18, partly.kept());
        assertEquals(0, partly.unsent(), "sent, not answered: the report is not held for them");
        assertTrue(partly.changes().get(12).startsWith("kept as marked (no revision was offered)") && partly.changes().get(29).startsWith("kept as marked (no revision was offered)"), partly.changes().toString());
        assertTrue(log.stream().anyMatch(l -> l.startsWith("revision: turn 2: The revision call failed (")), log.toString());
    }

    /**
     * A report written in parts is revised with a turn for each conversation that wrote it: its parts state twenty figures nothing read
     * states, more than one turn holds, and every flagged sentence is sent; the report is not held for sentences never sent.
     */
    @Test
    void aReportWrittenInPartsIsNotHeldForItsLengthAlone(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Parted drive = new Parted();
        drive.figures = true;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Result r = new Researcher(drive, drive, new ResearcherTest.FakeTools(), log::add, 2, store).run(ask(FIVE), "");
        assertEquals(3, List.of(1, 2, 3).stream().filter(k -> !drive.part(k).isEmpty()).count(), "three parts and the closing wrote it");
        int flagged = drive.revisions.stream().mapToInt(Integer::intValue).sum();
        assertTrue(flagged > Researcher.REVISE_MOST, "more flagged than one turn holds: " + drive.revisions + " " + log);
        assertEquals((flagged + Researcher.REVISE_MOST - 1) / Researcher.REVISE_MOST, drive.revisions.size(), "every flagged sentence sent, twelve a turn: " + drive.revisions);
        assertFalse(r.answer().contains("never sent for revision"), r.answer());
        assertTrue(log.stream().anyMatch(l -> l.startsWith("revision: " + flagged + " flagged")), log.toString());
    }
}
