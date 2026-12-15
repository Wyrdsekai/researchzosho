package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.tools.ContentPolicy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A question asked again in the same library: its report written from the earlier run's workers' reports and this run's own, where they are
 * read whole. Every run here is scripted end to end with the stand-in drive of {@link WriteUpPartsTest}, filed into a library of the test's
 * own, no model and no network.
 */
class WriteUpEarlierRunsTest {

    private static final ObjectMapper J = new ObjectMapper();

    @TempDir Path home;
    private String realHome;
    private double scaleWas;
    @BeforeEach void before() {
        scaleWas = Researcher.tokenScale; Researcher.tokenScale = 1.0;
        realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate();
    }
    @AfterEach void after() {
        Researcher.tokenScale = scaleWas; Researcher.Budget.NOW = System::currentTimeMillis; Researcher.TURN_MS = null;
        System.setProperty("user.home", realHome); Config.invalidate();
    }

    static final String Q = "How were the Antikythera gears cut, and by whom?";
    static final String OTHER = "Which ships carried amphorae out of an old harbour town in winter?";
    static final List<String> TWO = List.of("how were the gears cut?", "who cut them?");

    /**
     * The stand-in of {@link WriteUpPartsTest.Parted}, its workers' notes marked with the run they come from ({@code mark}) and read from a
     * page of the run's own: each worker searches, reads the page, notes {@code count} facts of about {@code chars} characters (the last
     * one marked DEEP-MARK) and closes. The writer writes as {@link WriteUpPartsTest.Parted} does.
     */
    static class Again extends WriteUpPartsTest.Parted {
        final String mark, page;
        final int count, chars;
        Again(String mark, int count, int chars) { this(mark, count, chars, "https://example.org/gears"); }
        Again(String mark, int count, int chars, String page) {
            this.mark = mark; this.count = count; this.chars = chars; this.page = page;
            GivenAddresses.received("1. A page — " + page);
        }

        boolean worker(ArrayNode history, ArrayNode tools) {
            List<String> n = names(tools);
            return !writing(history, tools) && !n.equals(List.of("revise")) && !n.equals(List.of("done")) && history.get(1).path("content").asText().contains("YOUR SUB-QUESTION");
        }

        @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
            if (worker(history, tools)) {
                int turn = assistantTurns(history) + 1;
                String sub = sub(history);
                if (turn == 2) return call("web_fetch", J.createObjectNode().put("url", page));
                if (turn == 3) {
                    List<ObjectNode> list = new ArrayList<>();
                    for (int k = 1; k <= count; k++) {
                        String head = (k == count ? "DEEP-MARK " + sub + ": " : "") + mark + " for " + sub + ", fact " + k + " is that the gears were cut by hand ";
                        String claim = head + "with files and a dividing plate, ".repeat(Math.max(1, (chars - head.length()) / 33));
                        list.add(J.createObjectNode().put("claim", claim.strip()).put("source", page).put("quote", "cut by hand with files"));
                    }
                    return many(list);
                }
                if (turn >= 4) return call("done", J.createObjectNode().put("summary", mark + ": what " + sub + " established, hand-cut"));
            }
            return super.chat(history, tools, maxTokens, toolChoice);
        }

        /** The writer's requests of one conversation in one conversation (no part, no closing). */
        List<WriteUpPartsTest.Asked> whole() { return writer.stream().filter(a -> !a.part() && !a.closing()).toList(); }
    }

    /**
     * Every request a run sends its model, as text: a chat's tools and its messages (the role, the words, the calls made, without the
     * calls' ids, which the stand-in makes from the clock), a classification's messages. A date is written DATE: the requests of two runs
     * are compared whatever day each ran on.
     */
    static final class Recorder implements Researcher.Drive {
        final Researcher.Drive inner;
        final List<String> requests = new CopyOnWriteArrayList<>();
        Recorder(Researcher.Drive inner) { this.inner = inner; }

        static String text(ArrayNode messages) {
            StringBuilder b = new StringBuilder();
            for (JsonNode m : messages) {
                b.append('[').append(m.path("role").asText()).append("] ").append(m.path("content").asText(""));
                for (JsonNode c : m.path("tool_calls")) b.append(" {").append(c.path("function").path("name").asText()).append(' ').append(c.path("function").path("arguments").asText()).append('}');
                b.append('\n');
            }
            return b.toString().replaceAll("\\d{4}-\\d{2}-\\d{2}", "DATE");
        }

        @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
            requests.add("chat " + String.join(",", ResearcherTest.ScriptedDrive.names(tools)) + "\n" + text(messages));
            return inner.chat(messages, tools, maxTokens, toolChoice);
        }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            requests.add("classify\n" + text(messages));
            return inner.classify(messages, maxTokens);
        }
        @Override public int contextWindow() { return inner.contextWindow(); }

        /** The requests in a stable order: a fence's random mark written out, the requests sorted (a worker's thread takes its turn when it does). */
        List<String> sorted() { return requests.stream().map(r -> r.replaceAll("[0-9a-f]{12}>>>", "NONCE>>>")).sorted().toList(); }
    }

    static LibraryStore library(Path dir) throws IOException { LibraryStore s = new LibraryStore(dir); s.init(); return s; }

    /** A run on {@code ask} filed into {@code store}, one worker at a time, on {@code drive} for every seat. */
    static Researcher.Filed file(LibraryStore store, Researcher.Drive drive, Researcher.Ask ask, List<String> log) throws IOException { return file(store, drive, ask, log, null); }

    static Researcher.Filed file(LibraryStore store, Researcher.Drive drive, Researcher.Ask ask, List<String> log, RunTrace trace) throws IOException {
        Researcher r = new Researcher(drive, drive, new ResearcherTest.FakeTools(), log::add, 1, store);
        if (trace != null) r.trace(trace);
        Researcher.Filed f = Researcher.file(store, r, ask, "patron:person");
        assertTrue(f.admitted(), f.reason());
        return f;
    }

    static Researcher.Ask ask(String question, List<String> subs) { return new Researcher.Ask(question, "broad", 0, subs); }

    /** A worker's report as a run keeps it: its sub-question, a summary, {@code count} notes of about {@code chars} characters on {@code page}, the last marked. */
    static String report(String sub, String mark, int count, int chars, String page) {
        StringBuilder b = new StringBuilder("SUB-QUESTION: " + sub + "\nSUMMARY: " + mark + ": what " + sub + " established\nEVIDENCE:");
        for (int k = 1; k <= count; k++) {
            String head = (k == count ? "DEEP-MARK " + sub + ": " : "") + mark + " for " + sub + ", fact " + k + " is that the gears were cut by hand ";
            b.append("\n- ").append((head + "with files and a dividing plate, ".repeat(Math.max(1, (chars - head.length()) / 33))).strip()).append(" — source: ").append(page).append(" — quote: \"cut by hand with files\"");
        }
        return b.toString();
    }

    /** An earlier report on {@code question} filed into {@code store}, its workers' reports {@code reports}, with what {@code first} writes before it. */
    static String earlier(LibraryStore store, String question, List<String> reports, Acquisitions.First first) throws IOException {
        return Acquisitions.admit(store, new LibrarianIndex(store), question, "## Answer\n\nAn earlier answer, written from its workers' reports, with its source https://example.org/gears.", "patron:person",
                String.join("\n\n", reports), first).id();
    }

    static String earlier(LibraryStore store, String question, List<String> reports) throws IOException { return earlier(store, question, reports, id -> { }); }

    /** The marked line of an earlier report, as a writer is shown it. */
    static String from(LibraryStore store, String id) throws IOException { return EarlierRuns.FROM + "report " + id + ", filed " + EarlierRuns.dateOf(store.investigation(id).recordedAt()) + "."; }

    static int count(String text, String what) { int n = 0; for (int at = text.indexOf(what); at >= 0; at = text.indexOf(what, at + 1)) n++; return n; }

    /** The writer's first request of each conversation: its system prompt and its first message together. */
    static List<String> asked(Again d) { List<String> out = new ArrayList<>(); for (WriteUpPartsTest.Asked a : d.writer) { String s = a.system() + "\n" + a.user(); if (!out.contains(s)) out.add(s); } return out; }

    // ---- today's requests, pinned before a run read an earlier run's reports ----

    /**
     * A first run on a question, and the same run in a library that holds a report on another question, send their model the same
     * requests, request for request, in one conversation from every report whole when the reports fit the writer's room.
     */
    @Test
    void aFirstRunAndARunBesideAnotherQuestionsReportSendTheSameRequests(@TempDir Path tmp) throws Exception {
        Recorder first = new Recorder(new Again("NOW", 1, 0));
        Researcher.Filed alone = file(library(tmp.resolve("alone")), first, ask(Q, TWO), new ArrayList<>());

        LibraryStore beside = library(tmp.resolve("beside"));
        file(beside, new Again("BEFORE", 1, 0, "https://example.org/harbour"), ask(OTHER, List.of("which ships sailed in winter?", "what did they carry?")), new ArrayList<>());
        Recorder second = new Recorder(new Again("NOW", 1, 0));
        Researcher.Filed again = file(beside, second, ask(Q, TWO), new ArrayList<>());

        assertTrue(first.requests.stream().anyMatch(r -> r.startsWith("chat ") && r.contains("write_section")) && first.requests.stream().anyMatch(r -> r.startsWith("classify")), "the writer's and the judge's requests are recorded");
        assertEquals(first.sorted(), second.sorted(), "request for request");
        List<String> pieces = WriteUpPartsTest.pieces(alone.result().evidence());
        assertEquals(2, pieces.size(), alone.result().evidence());
        WriteUpPartsTest.Asked w = ((Again) first.inner).writer.get(0);
        assertTrue(w.user().endsWith("EVIDENCE:\n" + Researcher.coverage(pieces) + "\n" + String.join("\n\n", pieces) + WriteUpPartsTest.WRITE_FIRST), "one conversation, every report whole: " + w.user());
        assertFalse(w.user().contains("BEFORE") || w.system().contains("BEFORE"), "nothing of the other question's run");
        assertEquals(alone.result().answer(), again.result().answer(), "the same report");
    }

    /**
     * The same when the reports do not fit the writer's room: both runs write in parts, and send the same requests, request for request.
     */
    @Test
    void reportsThatDoNotFitAreWrittenInPartsTheSameBesideAnotherQuestionsReport(@TempDir Path tmp) throws Exception {
        Recorder first = new Recorder(new Again("NOW", 20, 600));
        Researcher.Filed alone = file(library(tmp.resolve("alone")), first, ask(Q, WriteUpPartsTest.FIVE), new ArrayList<>());

        LibraryStore beside = library(tmp.resolve("beside"));
        file(beside, new Again("BEFORE", 20, 600, "https://example.org/harbour"), ask(OTHER, WriteUpPartsTest.FIVE), new ArrayList<>());
        Recorder second = new Recorder(new Again("NOW", 20, 600));
        Researcher.Filed again = file(beside, second, ask(Q, WriteUpPartsTest.FIVE), new ArrayList<>());

        assertEquals(first.sorted(), second.sorted(), "request for request");
        Again d = (Again) first.inner;
        assertEquals(3, d.writer.stream().filter(WriteUpPartsTest.Asked::part).map(WriteUpPartsTest.Asked::number).distinct().count(), "three parts");
        assertTrue(d.writer.stream().noneMatch(a -> (a.system() + a.user()).contains("BEFORE")), "nothing of the other question's run");
        assertEquals(alone.result().answer(), again.result().answer(), "the same report");
    }

    // ---- asked again ----

    /**
     * Asked again, the two runs' reports not fitting the writer's room: the report is written in parts, each sub-question's reports of the
     * two runs together, each part's request holding the earlier run's reports whole (the marked last note among them) under the line that
     * names the earlier report and its date, and the rule for reports that differ closing each part's brief and the closing's. The filed
     * report's Worker findings hold this run's reports alone, and the sentence under its question names the earlier report, read back by
     * id; its evidence table holds the earlier run's notes too. Said in the log, the run's notes, the trace and the run's numbers.
     */
    @Test
    void askedAgainTheReportIsWrittenInPartsFromBothRunsReportsWhole(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        Researcher.Filed before = file(store, new Again("BEFORE", 20, 600), ask(Q, WriteUpPartsTest.FIVE), new ArrayList<>());
        String id = before.investigationId(), date = EarlierRuns.dateOf(store.investigation(id).recordedAt());
        Again d = new Again("NOW", 20, 600);
        List<String> log = new CopyOnWriteArrayList<>();
        LibraryStore traces = library(tmp.resolve("traces"));
        Researcher.Filed now = file(store, d, ask(Q, WriteUpPartsTest.FIVE), log, RunTrace.open(traces, "J-0002"));

        // five parts, each the two runs' reports of one sub-question, read whole
        for (int k = 1; k <= 5; k++) {
            List<WriteUpPartsTest.Asked> part = d.part(k);
            assertFalse(part.isEmpty(), "part " + k + " of five");
            String user = part.get(0).user(), lane = WriteUpPartsTest.FIVE.get(k - 1);
            assertTrue(user.contains("EVIDENCE (part " + k + " of 5):\n"), user);
            assertTrue(user.contains("DEEP-MARK " + lane + ": NOW for " + lane) && user.contains("DEEP-MARK " + lane + ": BEFORE for " + lane), "both runs' reports of " + lane + " whole, their last notes in: " + user);
            assertTrue(user.contains("SUB-QUESTION: " + lane + "\n" + from(store, id) + "\nSUMMARY: BEFORE: what " + lane + " established, hand-cut\n"), "the earlier report under its line: " + user);
            assertEquals(1, count(user, EarlierRuns.FROM), "one earlier report a part");
            assertTrue(part.get(0).system().endsWith(EarlierRuns.RULE), "the rule for reports that differ, after the rules of the detail: " + part.get(0).system());
        }
        assertTrue(d.part(6).isEmpty());
        String closing = d.closing().get(0).system();
        assertTrue(closing.endsWith(EarlierRuns.RULE), "and in the closing's own rules: " + closing);
        assertFalse(d.closing().get(0).user().contains(EarlierRuns.FROM), "the closing is written from the parts' sections");
        for (String said : List.of("different figures or rules for one thing", "with its own source number", "the newer or the official one", "keeps the two apart"))
            assertTrue(EarlierRuns.RULE.contains(said), said);

        // the filed report: this run's workers' reports, and the sentence that names the earlier report
        String body = store.investigation(now.investigationId()).body();
        String workers = body.substring(body.indexOf(EarlierRuns.WORKERS_HEADING), body.indexOf("\n## Sources cited"));
        assertEquals(5, count(workers, "SUB-QUESTION: "), workers);
        assertFalse(workers.contains("BEFORE") || workers.contains(EarlierRuns.FROM), "this run's reports only: " + workers);
        assertTrue(body.contains("\n\n" + EarlierRuns.SENTENCE + "report " + id + " of " + date + ". Their own findings are kept in those reports.\n\n## Answer"), body.substring(0, 800));
        assertEquals(List.of(id), EarlierRuns.readBack(body), "a program reads it back");
        assertEquals(List.of(), EarlierRuns.readBack(store.investigation(id).body()), "the first run read nothing earlier");
        String table = body.substring(body.indexOf("## Evidence"), body.indexOf("## References"));
        assertTrue(table.contains("BEFORE for lane one") && table.contains("NOW for lane one"), "the evidence table holds what the writer was given: " + table);
        assertEquals(EarlierRuns.reportsIn(body), WriteUpPartsTest.pieces(now.result().evidence()), "a later run reads each report's own section: nothing twice");

        String said = "write-up: this question was researched before in this library: the 5 workers' reports of report " + id + " of " + date + " are read with this run's 5, each whole, in parts";
        assertTrue(log.contains(said), log.toString());
        assertTrue(now.result().log().contains(said), "the run's notes");
        assertTrue(log.contains("write-up: written in 5 parts from the workers' 10 reports, each read whole, and closed in one more"), log.toString());
        String traced = Files.readString(RunTrace.fileFor(traces, "J-0002"));
        assertTrue(traced.contains("\"capture\":\"write_up_earlier\",\"reports_this_run\":5,\"how\":\"in parts\",\"read\":[{\"report\":\"" + id + "\",\"filed\":\"" + date + "\",\"reports\":5}],\"left_out\":[]"), traced);
        assertEquals(id, now.result().stats().path("earlier_reports").path(0).asText(), now.result().stats().toString());
    }

    /** Asked again, everything fitting the writer's room: the one conversation holds both runs' reports whole, this run's first, and the rule. */
    @Test
    void askedAgainAndFittingTheOneConversationHoldsBothRunsReports(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        String id = file(store, new Again("BEFORE", 1, 0), ask(Q, TWO), new ArrayList<>()).investigationId();
        Again d = new Again("NOW", 1, 0);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Filed now = file(store, d, ask(Q, TWO), log);
        List<String> own = WriteUpPartsTest.pieces(now.result().evidence());
        List<String> theirs = new ArrayList<>();
        for (String r : EarlierRuns.reportsIn(store.investigation(id).body())) { int nl = r.indexOf('\n'); theirs.add(r.substring(0, nl) + "\n" + from(store, id) + r.substring(nl)); }
        List<String> all = new ArrayList<>(own); all.addAll(theirs);
        assertEquals(4, all.size());
        List<WriteUpPartsTest.Asked> w = d.whole();
        assertFalse(w.isEmpty());
        assertTrue(d.writer.stream().noneMatch(a -> a.part() || a.closing()), "one conversation");
        assertTrue(w.get(0).user().endsWith("EVIDENCE:\n" + Researcher.coverage(all) + "\n" + String.join("\n\n", all) + WriteUpPartsTest.WRITE_FIRST), w.get(0).user());
        assertTrue(w.get(0).system().endsWith(EarlierRuns.RULE), w.get(0).system());
        assertTrue(log.stream().anyMatch(l -> l.startsWith("write-up: this question was researched before in this library: the 2 workers' reports of report " + id) && l.endsWith(" are read with this run's 2, each whole, in one conversation")), log.toString());
        assertEquals(List.of(id), EarlierRuns.readBack(store.investigation(now.investigationId()).body()));
    }

    /**
     * Asked again, the two runs' reports not fitting, and the report written in one conversation from reports cut to fit (the parts switched
     * off, or a length asked of the report): this run's reports alone, whole as they fit, no earlier report, no rule, and the line that says
     * why; the report names no earlier report.
     */
    @Test
    void askedAgainWithThePartsOffOrALengthAndNotFittingOnlyThisRunsReportsAreRead(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        List<String> large = new ArrayList<>();
        for (String lane : WriteUpPartsTest.FIVE) large.add(report(lane, "BEFORE", 20, 600, "https://example.org/gears"));
        String id = earlier(store, Q, large), date = EarlierRuns.dateOf(store.investigation(id).recordedAt());

        Config.set(Researcher.PARTS_SETTING, "off"); Config.invalidate();
        Again off = new Again("NOW", 1, 0);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Filed r = file(store, off, ask(Q, TWO), log);
        List<String> own = WriteUpPartsTest.pieces(r.result().evidence());
        assertTrue(off.whole().get(0).user().endsWith("EVIDENCE:\n" + Researcher.coverage(own) + "\n" + String.join("\n\n", own) + WriteUpPartsTest.WRITE_FIRST), "this run's reports alone, whole: " + off.whole().get(0).user());
        assertFalse(off.whole().get(0).system().contains(EarlierRuns.RULE.strip()), "no rule for reports of two runs");
        assertTrue(log.contains("write-up: report " + id + " of " + date + " researched this question before; its 5 workers' reports are not read with this run's: this run's reports and theirs together do not fit the writer's room in one conversation, and the write-up in parts is off (writeup_parts)"), log.toString());
        assertEquals(List.of(), EarlierRuns.readBack(store.investigation(r.investigationId()).body()));
        assertFalse(store.investigation(r.investigationId()).body().contains("BEFORE"), "nothing of the earlier run in the report");

        Config.set(Researcher.PARTS_SETTING, "on"); Config.invalidate();
        LibraryStore second = library(tmp.resolve("second"));   // the first library holds the run just filed, which a run now would read
        String id2 = earlier(second, Q, large), date2 = EarlierRuns.dateOf(second.investigation(id2).recordedAt());
        Again shortOne = new Again("NOW", 1, 0);
        List<String> log2 = new CopyOnWriteArrayList<>();
        Researcher researcher = new Researcher(shortOne, shortOne, new ResearcherTest.FakeTools(), log2::add, 1, second);
        researcher.options(new ReportOptions("short", "", ""));
        Researcher.Filed s = Researcher.file(second, researcher, ask(Q, TWO), "patron:person");
        assertTrue(shortOne.writer.stream().noneMatch(a -> (a.system() + a.user()).contains(EarlierRuns.FROM)), "this run's reports alone");
        assertTrue(log2.stream().anyMatch(l -> l.equals("write-up: report " + id2 + " of " + date2 + " researched this question before; its 5 workers' reports are not read with this run's: this run's reports and theirs together do not fit the writer's room in one conversation, and the report was asked for a length or a shape of its own, which is written in one conversation")), log2.toString());
        assertEquals(List.of(), EarlierRuns.readBack(second.investigation(s.investigationId()).body()));
    }

    /**
     * Three runs on one question: the third reads the two before it, each report once (the second's report keeps only its own workers'
     * reports, so the first's are not read again through it); a fourth reads the two newest, the third's and the second's, not the first's.
     */
    @Test
    void theThirdRunReadsTheTwoBeforeItEachReportOnceAndAFourthTheTwoNewest(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        List<String> ids = new ArrayList<>();
        List<Again> drives = new ArrayList<>();
        for (int n = 1; n <= 4; n++) { Again d = new Again("RUN-" + n, 1, 0); drives.add(d); ids.add(file(store, d, ask(Q, TWO), new ArrayList<>()).investigationId()); }
        String third = drives.get(2).whole().get(0).user(), fourth = drives.get(3).whole().get(0).user();
        assertEquals(2, count(third, from(store, ids.get(1))), "the second run's two reports: " + third);
        assertEquals(2, count(third, from(store, ids.get(0))), "the first run's two reports, once each");
        assertEquals(6, count(third, "SUB-QUESTION: "), "two of its own and two of each earlier run");
        assertTrue(third.indexOf(from(store, ids.get(1))) < third.indexOf(from(store, ids.get(0))), "the newest first");
        assertEquals(2, count(fourth, from(store, ids.get(2))));
        assertEquals(2, count(fourth, from(store, ids.get(1))));
        assertEquals(0, count(fourth, from(store, ids.get(0))), "at most two earlier runs: " + fourth);
        assertEquals(0, count(fourth, "RUN-1"), "nothing of the first run");
        assertEquals(List.of(ids.get(2), ids.get(1)), EarlierRuns.readBack(store.investigation(ids.get(3)).body()));
        assertEquals(List.of(ids.get(0)), EarlierRuns.readBack(store.investigation(ids.get(1)).body()));
    }

    /**
     * The same question is the same words once case and runs of white space are set aside, and nothing looser: a question that differs by
     * a word is another question, and a run of another field is another kind of run; neither is read. The same words written otherwise are
     * read.
     */
    @Test
    void aQuestionThatDiffersByAWordOrARunOfAnotherFieldIsNotRead(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        earlier(store, "How were the Antikythera gears cut, and by when?", List.of(report("how were the gears cut?", "WORD", 1, 80, "https://example.org/gears")));
        earlier(store, Q, List.of(report("how were the gears cut?", "FIELD", 1, 80, "https://example.org/gears")), id -> Fields.record(store, id, "", "crafts", "asked"));
        Again d = new Again("NOW", 1, 0);
        List<String> log = new CopyOnWriteArrayList<>();
        file(store, d, ask(Q, TWO), log);
        String all = String.join("\n", asked(d));
        assertFalse(all.contains(EarlierRuns.FROM) || all.contains("WORD") || all.contains("FIELD"), all);
        assertTrue(log.stream().noneMatch(l -> l.contains("researched this question before")), "neither is an earlier run on this question: " + log);

        String same = earlier(store, "  how were the ANTIKYTHERA gears cut,\n and by   whom?  ", List.of(report("how were the gears cut?", "SAME", 1, 80, "https://example.org/gears")));
        Again again = new Again("NOW", 1, 0);
        file(store, again, ask(Q, TWO), new ArrayList<>());
        String read = String.join("\n", asked(again));
        assertTrue(read.contains(from(store, same)) && read.contains("SAME for how were the gears cut?"), read);
        assertFalse(read.contains("WORD") || read.contains("FIELD"));

        // the field's own run reads the field's earlier run, and only it
        Again crafts = new Again("NOW", 1, 0);
        file(store, crafts, ask(Q, TWO).withFields(List.of("crafts")), new ArrayList<>());
        String field = String.join("\n", asked(crafts));
        assertTrue(field.contains("FIELD for how were the gears cut?") && !field.contains("SAME") && !field.contains("WORD"), field);

        assertTrue(EarlierRuns.sameQuestion("How were the gears cut?\n\nThis run let in nothing.", "how were the gears  cut?"));
        assertTrue(EarlierRuns.sameQuestion("How were the gears cut?\n\nAnd by whom?\n\nResearched by a model.", "How were the gears cut? And by whom?"), "a question of two paragraphs, whole");
        assertFalse(EarlierRuns.sameQuestion("How were the gears cut?\n\nAnd by whom?", "How were the gears cut?\n\nAnd by when?"));
        assertFalse(EarlierRuns.sameQuestion("How were the gears cut", "How were the gears cut?"), "a question mark is a word's difference");
        assertFalse(EarlierRuns.sameQuestion("", Q));
    }

    /**
     * An earlier run that let in what the library leaves out by default, and this run does not: not read, and the line that says so. A run
     * that lets in the same reads it.
     */
    @Test
    void anEarlierRunThatLetInWhatThisRunDoesNotIsNotRead(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        String id = earlier(store, Q, List.of(report("how were the gears cut?", "LETIN", 1, 80, "https://example.org/gears")), x -> ContentOffer.record(store, x, "J-0001", List.of(ContentPolicy.EXPLICIT), "chat-yes"));
        Again plain = new Again("NOW", 1, 0);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Filed r = file(store, plain, ask(Q, TWO), log);
        assertFalse(String.join("\n", asked(plain)).contains("LETIN"), "not read");
        assertTrue(log.contains("write-up: report " + id + " of " + EarlierRuns.dateOf(store.investigation(id).recordedAt()) + " researched this question before; its 1 workers' report is not read with this run's: that run let in "
                + ContentOffer.described(List.of(ContentPolicy.EXPLICIT)) + ", which this run does not"), log.toString());
        assertEquals(List.of(), EarlierRuns.readBack(store.investigation(r.investigationId()).body()));

        Again letting = new Again("NOW", 1, 0);
        file(store, letting, ask(Q, TWO).withAllow(List.of(ContentPolicy.EXPLICIT)), new ArrayList<>());
        assertTrue(String.join("\n", asked(letting)).contains("LETIN for how were the gears cut?"), "a run that lets in the same reads it");
    }

    /**
     * A part that writes nothing leaves its reports: this run's go to the closing cut to fit, as before; an earlier run's is left out, read
     * whole or not at all, and the line says so. The report still names the earlier run, whose other reports the parts read.
     */
    @Test
    void anEarlierReportNoPartWroteFromIsLeftOutNotCut(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        List<String> theirs = new ArrayList<>();
        for (String lane : WriteUpPartsTest.FIVE) theirs.add(report(lane, "BEFORE", 20, 600, "https://example.org/gears"));
        String id = earlier(store, Q, theirs);
        Again d = new Again("NOW", 20, 600);
        d.failsOnPart = 2;
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Filed r = file(store, d, ask(Q, WriteUpPartsTest.FIVE), log);
        assertEquals(1, d.part(2).size(), "asked once, refused");
        String closing = d.closing().get(0).user();
        assertTrue(closing.contains(Researcher.UNWRITTEN_SENTENCE + "\n\nSUB-QUESTION: lane two\n"), "this run's report of the part not written, to the closing: " + closing);
        assertFalse(closing.contains("BEFORE for lane two") || closing.contains(EarlierRuns.FROM), "the earlier run's is not sent cut: " + closing);
        assertTrue(log.contains("write-up: 4 of 5 parts written (1 part ended without writing a section or closing); 1 of the 10 reports were not written from in a part, and went to the closing cut to fit, as before; "
                + "1 of the earlier research's reports was not written from in a part, and is left out: an earlier run's report is read whole or not at all"), log.toString());
        assertEquals(List.of(id), EarlierRuns.readBack(store.investigation(r.investigationId()).body()), "its other reports were read");
    }

    /**
     * The cite-check finds an earlier run's source: a sentence cited to the page only the earlier run read is read against the library's copy
     * of that page, and holds. Two runs that read two editions of one handbook: the writer is shown the two as editions, the newer named, and
     * the rule for reports that differ.
     */
    @Test
    void theCiteCheckFindsAnEarlierRunsSourceForASentenceCitedToIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        String older = "https://rules.example/marshals-handbook-2023", newer = "https://rules.example/marshals-handbook-2026";
        RawCapture.capture(store, older, "Armoured Combat Marshal's Handbook October 2023\n\nEvery fighter on the field wears a gorget that covers the throat, made of steel sheet.", "Armoured Combat Marshal's Handbook", "test", "");
        RawCapture.capture(store, newer, "Armoured Combat Marshal's Handbook June 2026\n\nEvery fighter on the field wears a gorget and a helm with a closed face.", "Armoured Combat Marshal's Handbook", "test", "");
        String id = earlier(store, Q, List.of(report("what does a fighter wear?", "BEFORE", 1, 80, older)));
        List<String> judged = new CopyOnWriteArrayList<>();
        Again d = new Again("NOW", 1, 0, newer) {
            @Override ObjectNode write(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                String user = history.get(1).path("content").asText();
                if (assistantTurns(history) == 0 && !names(tools).equals(List.of("done"))) {
                    Matcher m = Pattern.compile("(?m)^\\[(\\d+)\\] .*" + Pattern.quote(older)).matcher(user);
                    assertTrue(m.find(), "the SOURCES list numbers the earlier run's page: " + user);
                    return call("write_section", J.createObjectNode().put("heading", "Answer").put("text", "An older handbook asked each fighter for a throat guard of sheet steel [" + m.group(1) + "]."));
                }
                return super.write(history, tools, maxTokens, toolChoice);
            }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                String prompt = messages.get(messages.size() - 1).path("content").asText();
                if (prompt.startsWith("A report sentence cites the SOURCE below.")) { judged.add(prompt); return prompt.contains("covers the throat") ? "{\"verdict\": \"supported\"}" : "{\"verdict\": \"unsupported\"}"; }
                return super.classify(messages, maxTokens);
            }
        };
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Filed r = file(store, d, ask(Q, List.of("what does a fighter wear?")), log);
        assertTrue(judged.stream().anyMatch(p -> p.contains("An older handbook asked each fighter") && p.contains("covers the throat")), "read against the library's copy of the earlier run's page: " + judged);
        assertTrue(r.result().stats().path("cite_supported").asInt() >= 1, r.result().stats().toString());
        String body = store.investigation(r.investigationId()).body();
        assertTrue(body.contains("An older handbook asked each fighter for a throat guard of sheet steel ["), body);
        assertFalse(body.contains("not supported by"), "not marked: " + body);
        String refs = body.substring(body.indexOf("## References"));
        assertTrue(refs.contains(older) && refs.contains(newer), "both runs' pages are references: " + refs);

        String w = d.whole().get(0).user();
        assertTrue(w.contains("EDITIONS OF ONE DOCUMENT") && w.contains(older + " (October 2023) looks like an earlier edition of " + newer), "the two editions, the newer named: " + w);
        assertTrue(d.whole().get(0).system().endsWith(EarlierRuns.RULE));
        assertTrue(log.contains("editions: two sources look like editions of one document, one of them read by earlier research on this question; the writer was told which is newer"), log.toString());
        assertEquals(List.of(id), EarlierRuns.readBack(body));
    }

    /**
     * A write-up that did not answer the question is set aside, and the report is this run's workers' findings: nothing of the earlier run
     * stands in it, neither in the summaries, the evidence table nor the sentence under the question; the writer was shown its reports.
     */
    @Test
    void aWriteUpSetAsideLeavesTheReportThisRunsOwn(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"));
        earlier(store, Q, List.of(report("how were the gears cut?", "PRIOR-RUN", 1, 80, "https://example.org/gears")));
        Again d = new Again("NOW", 1, 0) {
            @Override public String classify(ArrayNode messages, int maxTokens) {
                String prompt = messages.get(messages.size() - 1).path("content").asText();
                if (prompt.startsWith("A research report was written to answer a question.")) return "{\"verdict\": \"no\", \"why\": \"The answer is about another subject.\"}";
                return super.classify(messages, maxTokens);
            }
        };
        Researcher.Filed r = file(store, d, ask(Q, TWO), new ArrayList<>());
        assertTrue(r.result().setAside(), "set aside");
        assertTrue(String.join("\n", asked(d)).contains("PRIOR-RUN for how were the gears cut?"), "the writer was shown the earlier run's report");
        String body = store.investigation(r.investigationId()).body();
        assertFalse(body.contains("PRIOR-RUN") || body.contains(EarlierRuns.SENTENCE), "nothing of the earlier run in the report: " + body);
        assertEquals(2, count(body.substring(0, body.indexOf("## Evidence")), "\n### "), "this run's two workers' summaries: " + body);
    }

    // ---- the time plan ----

    /**
     * A 60-minute run in a library with two earlier runs on its question, each of two large reports: the plan counts their reports from the
     * first report of this run on, the newer run first, while the write-up's share of the time beside the workers' wind-down holds their
     * parts: the newer run's (six reports, three parts) and not the older's, which the plan says it leaves out; so its workers stop earlier
     * than the same run's with no earlier research. At the write-up the time left holds three parts, and the older run is the one left out,
     * whole, before any report of this run: this run's four reports and the newer run's two are each read whole in a part. The lines say what
     * was kept and what was left out. (Before the wind-down was counted, 2026-12-14, the plan counted both runs, eight reports in four
     * parts, and the write-up, begun later than planned, left the older out.)
     */
    @Test
    void aTimedRunWhoseTimeDoesNotHoldEveryPartLeavesTheOldestEarlierRunOutFirst(@TempDir Path tmp) throws Exception {
        AtomicLong clock = new AtomicLong(0);
        Researcher.Budget.NOW = clock::get;
        Researcher.TURN_MS = () -> WriteUpTimePlanTest.MIN;
        Researcher.Ask timed = WriteUpTimePlanTest.timed(60, WriteUpTimePlanTest.THREE);

        WriteUpTimePlanTest.Clocked alone = new WriteUpTimePlanTest.Clocked(new Again("NOW", 20, 600), clock);
        file(library(tmp.resolve("alone")), alone, timed, new ArrayList<>());
        assertEquals(List.of(44L), alone.minutes("stop"), "with no earlier research: two parts kept for, as before");

        LibraryStore store = library(tmp.resolve("lib"));
        String oldest = earlier(store, timed.question(), List.of(report("earlier lane a", "OLDEST", 20, 600, "https://example.org/gears"), report("earlier lane b", "OLDEST", 20, 600, "https://example.org/gears")));
        String newest = earlier(store, timed.question(), List.of(report("earlier lane c", "NEWEST", 20, 600, "https://example.org/gears"), report("earlier lane d", "NEWEST", 20, 600, "https://example.org/gears")));
        clock.set(0);
        Again inner = new Again("NOW", 20, 600);
        WriteUpTimePlanTest.Clocked d = new WriteUpTimePlanTest.Clocked(inner, clock);
        List<String> log = new CopyOnWriteArrayList<>();
        Researcher.Filed r = file(store, d, timed, log);
        long stop = d.minutes("stop").get(0);
        assertTrue(stop < 44, "the plan counts the earlier reports: the workers stop sooner, at " + stop + ": " + d.calls.stream().map(c -> c.kind() + "@" + c.minute()).toList());
        String kept = log.stream().filter(l -> l.startsWith("write-up: time is kept for writing the report in parts: the 6 reports, 1 of them still to come, 2 of them from earlier research on this question (report " + newest + " of ")).findFirst().orElse("");
        assertTrue(kept.contains("so the report is forecast in 3 parts") && kept.endsWith("; the earlier research on this question in report " + oldest + " of " + EarlierRuns.dateOf(store.investigation(oldest).recordedAt())
                + " is left out of the plan, as the write-up's share of the run's time does not hold its parts as well"), log.toString());

        String left = log.stream().filter(l -> l.startsWith("write-up: report " + oldest)).findFirst().orElse("");
        assertTrue(left.endsWith("researched this question before; its 2 workers' reports are not read with this run's: the run's time left holds 3 parts of the write-up, and with them it would take 4; an earlier run's reports are left out before any of this run's own"), log.toString());
        assertTrue(log.stream().anyMatch(l -> l.startsWith("write-up: this question was researched before in this library: the 2 workers' reports of report " + newest) && l.endsWith(" are read with this run's 4, each whole, in parts")), log.toString());
        String parts = String.join("\n", asked(inner));
        for (String lane : WriteUpTimePlanTest.THREE) assertTrue(parts.contains("DEEP-MARK " + lane + ": NOW for " + lane), "this run's reports, whole: " + lane);
        assertTrue(parts.contains("DEEP-MARK earlier lane c: NEWEST") && parts.contains("DEEP-MARK earlier lane d: NEWEST"), "the newer run's, whole");
        assertFalse(parts.contains("OLDEST"), "the oldest run left out, whole");
        assertEquals(3, inner.writer.stream().filter(WriteUpPartsTest.Asked::part).map(WriteUpPartsTest.Asked::number).distinct().count());
        assertTrue(d.last("closing") + 1 <= 60, "within the hour");
        assertEquals(List.of(newest), EarlierRuns.readBack(store.investigation(r.investigationId()).body()));

        // a 45-minute run: the write-up's share of the time, two fifths, does not hold the earlier runs' parts beside this run's, so the plan
        // counts none of them and keeps what it keeps with no earlier research; at the write-up both are left out, the oldest first, and the run
        // sends what the same run sends in a library with no earlier research, request for request
        clock.set(0);
        WriteUpTimePlanTest.Clocked alone45 = new WriteUpTimePlanTest.Clocked(new Again("NOW", 20, 600), clock);
        Recorder plain45 = new Recorder(alone45);
        file(library(tmp.resolve("alone45")), plain45, WriteUpTimePlanTest.timed(45, WriteUpTimePlanTest.THREE), new ArrayList<>());
        clock.set(0);
        Again short45 = new Again("NOW", 20, 600);
        WriteUpTimePlanTest.Clocked d45 = new WriteUpTimePlanTest.Clocked(short45, clock);
        Recorder with45 = new Recorder(d45);
        List<String> log45 = new CopyOnWriteArrayList<>();
        LibraryStore store45 = library(tmp.resolve("lib45"));
        String old45 = earlier(store45, timed.question(), List.of(report("earlier lane a", "OLDEST", 20, 600, "https://example.org/gears"), report("earlier lane b", "OLDEST", 20, 600, "https://example.org/gears")));
        String new45 = earlier(store45, timed.question(), List.of(report("earlier lane c", "NEWEST", 20, 600, "https://example.org/gears"), report("earlier lane d", "NEWEST", 20, 600, "https://example.org/gears")));
        Researcher.Filed r45 = file(store45, with45, WriteUpTimePlanTest.timed(45, WriteUpTimePlanTest.THREE), log45);
        assertEquals(alone45.minutes("stop"), d45.minutes("stop"), "no minute of the research kept for parts the time would not hold");
        String planLeft = "keeping 5.0 min for 1 of the parts (the write-up and the workers' last turns keep at most two fifths of the run's time; the parts it does not fit go to the closing); both times hold 5.0 min for the workers "
                + "to finish the turn they are in and write their reports; the earlier research on this question in report " + new45 + " of " + EarlierRuns.dateOf(store45.investigation(new45).recordedAt()) + " and report " + old45 + " of "
                + EarlierRuns.dateOf(store45.investigation(old45).recordedAt()) + " is left out of the plan, as the write-up's share of the run's time does not hold its parts as well";
        assertTrue(log45.stream().anyMatch(l -> l.startsWith("write-up: time is kept for writing the report in parts: the 4 reports, 1 of them still to come, come to about ") && l.endsWith(planLeft)),
                "the plan counts this run's reports alone, and says so: " + log45);
        List<String> gone = log45.stream().filter(l -> l.contains("researched this question before; its 2 workers' reports are not read with this run's: the run's time left holds")).toList();
        assertEquals(2, gone.size(), log45.toString());
        assertTrue(gone.get(0).startsWith("write-up: report " + old45) && gone.get(1).startsWith("write-up: report " + new45), "the oldest first: " + gone);
        assertEquals(plain45.sorted(), with45.sorted(), "request for request");
        assertEquals(List.of(), EarlierRuns.readBack(store45.investigation(r45.investigationId()).body()));

        // the forecast: the earlier reports after this run's
        assertEquals(0, Researcher.partsForecast(List.of(2000, 2000), 0, 0, 32_000, List.of()), "this run's reports fit");
        assertEquals(2, Researcher.partsForecast(List.of(2000, 2000), 0, 0, 32_000, List.of(3000, 3000)), "with the earlier ones they do not");
        assertEquals(4, Researcher.partsForecast(List.of(3100, 3100, 3100), 1, 0, 32_000, List.of(3100, 3100, 3100, 3100)));
        assertEquals(0, Researcher.partsForecast(List.of(), 3, 0, 32_000, List.of(3100, 3100, 3100, 3100)), "from this run's first report on");
    }

    // ---- the switch ----

    /**
     * With the switch off, a run in a library that holds an earlier run on its question sends what a run sends whose library holds no
     * earlier run it may read (the same report with no workers' reports), request for request; with it on, the earlier run's reports are
     * read. The setting is listed.
     */
    @Test
    void withTheSwitchOffTheRequestsAreTodays(@TempDir Path tmp) throws Exception {
        LibraryStore held = library(tmp.resolve("held")), none = library(tmp.resolve("none"));
        earlier(held, Q, List.of(report("how were the gears cut?", "PRIOR-RUN", 1, 80, "https://example.org/gears")));
        String empty = earlier(none, Q, List.of());
        assertTrue(EarlierRuns.reportsIn(none.investigation(empty).body()).isEmpty(), "a report with no workers' reports is no earlier run");

        Config.set(Researcher.EARLIER_SETTING, "off"); Config.invalidate();
        assertFalse(Researcher.writeUpEarlier());
        Recorder off = new Recorder(new Again("NOW", 1, 0));
        file(held, off, ask(Q, TWO), new ArrayList<>());
        Config.set(Researcher.EARLIER_SETTING, "on"); Config.invalidate();
        Recorder nothing = new Recorder(new Again("NOW", 1, 0));
        file(none, nothing, ask(Q, TWO), new ArrayList<>());
        assertEquals(nothing.sorted(), off.sorted(), "request for request");
        assertTrue(off.requests.stream().noneMatch(q -> q.contains("PRIOR-RUN") || q.contains(EarlierRuns.FROM) || q.contains(EarlierRuns.RULE.strip())), "nothing of the earlier run");

        Recorder on = new Recorder(new Again("NOW", 1, 0));
        file(held, on, ask(Q, TWO), new ArrayList<>());
        assertTrue(on.requests.stream().anyMatch(q -> q.contains("PRIOR-RUN for how were the gears cut?")), "on: read");
        assertNotNull(Settings.named("writeup_earlier"), "the settings list knows it");
        assertEquals(List.of("on", "off"), Settings.named("writeup_earlier").choices());
    }

    // ---- the pieces ----

    /**
     * A report's workers' reports, as its Worker findings section keeps them: cut at the lines that start SUB-QUESTION, the run's own blocks
     * before the first and the picture steps' pieces left out, the section ending at the next heading. The sentence under the question is
     * read back by id; an earlier run's report as a writer is shown it names its report.
     */
    @Test
    void theWorkersReportsAreReadFromTheirSectionAndTheSentenceIsReadBack() {
        String a = report("how were the gears cut?", "A", 2, 80, "https://example.org/gears"), b = report("who cut them?", "A", 1, 80, "https://example.org/gears");
        String body = "## Question\n\n" + Q + "\n\n" + EarlierRuns.SENTENCE + "report I-0007-how-were of 2026-12-10 and report I-0003-how-were of 2026-12-08. Their own findings are kept in those reports.\n\n"
                + "## Answer (as submitted by the run — draft until reviewed)\n\n## Answer\n\nCut by hand [1].\n\n## Evidence\n\n| claim | source | quote |\n|---|---|---|\n\n"
                + EarlierRuns.WORKERS_HEADING + "\n\nGAUGE TO MILLIMETRES:\n- 16 gauge — 1.5 mm\n\n" + a + "\n\nSUB-QUESTION: pictures of the gears\nSUMMARY: The library looked for pictures of the gears\nEVIDENCE:\n- A picture judged to show the gears — source: /images/x.png\n\n" + b
                + "\n\n## Sources cited\n\n- https://example.org/gears\n";
        assertEquals(List.of(a, b), EarlierRuns.reportsIn(body));
        assertEquals(List.of(), EarlierRuns.reportsIn("## Question\n\n" + Q + "\n\n## Answer\n\nNo workers.\n"));
        assertEquals(List.of("I-0007-how-were", "I-0003-how-were"), EarlierRuns.readBack(body));
        assertTrue(EarlierRuns.sameQuestion(EarlierRuns.questionOf(body), Q), "the sentence under the question is no part of it");
        EarlierRuns.Run run = new EarlierRuns.Run("I-0012-how-were", "2026-12-10", List.of(a));
        String marked = run.marked().get(0);
        assertTrue(marked.startsWith("SUB-QUESTION: how were the gears cut?\n" + EarlierRuns.FROM + "report I-0012-how-were, filed 2026-12-10.\nSUMMARY: "), marked);
        assertEquals("report I-0012-how-were of 2026-12-10", EarlierRuns.reportOf(marked));
        assertEquals("", EarlierRuns.reportOf(a));
        assertEquals(EarlierRuns.SENTENCE + "report I-0012-how-were of 2026-12-10. Their own findings are kept in those reports.", EarlierRuns.sentence(List.of(run)));
        assertEquals(List.of("I-0012-how-were"), EarlierRuns.readBack("## Question\n\n" + Q + "\n\n" + EarlierRuns.sentence(List.of(run)) + "\n\n## Answer\n\nx"));
    }

    /** The coverage check names where an earlier run's notes are: in its own report, not under this report's Worker findings. */
    @Test
    void theCoverageCheckNamesTheReportAnEarlierRunsNotesAreIn() {
        String own = report("which files did the workshop use?", "NOW", 1, 80, "https://example.org/files");
        String theirs = new EarlierRuns.Run("I-0012-how-were", "2026-12-10", List.of(report("how the gears were cut by the bronze workshop", "BEFORE", 4, 80, "https://example.org/gears"))).marked().get(0);
        List<String> flags = Researcher.coverageCheck("No evidence was found on how the gears were cut by the bronze workshop.", List.of(own, theirs));
        assertEquals(1, flags.size(), flags.toString());
        assertTrue(flags.get(0).contains("sub-investigation #2 (4 sources, in report I-0012-how-were of 2026-12-10)"), flags.get(0));
        List<String> mine = Researcher.coverageCheck("No evidence was found on how the gears were cut by the bronze workshop.", List.of(own, report("how the gears were cut by the bronze workshop", "NOW", 4, 80, "https://example.org/gears")));
        assertTrue(mine.get(0).contains("sub-investigation #2 (4 sources) noted sources on it"), "as before for this run's: " + mine);
    }
}
