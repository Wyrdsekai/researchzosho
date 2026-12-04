package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.PageCheck;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The page check can be asked of a model server of its own (two settings, off unless both are set): the questions about a page's text go
 * there, and nothing else does; a server that does not answer leaves the page out and is never replaced by the run's model; the trace
 * names the server, and the ledger puts its calls on the entry of its address. Two model servers of the test's own on 127.0.0.1 that
 * answer "no" to everything, and record what they were asked; no model, no network beyond them.
 */
class PageCheckOwnServerTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String HTML = "<html><head><title>Harbour works</title></head><body><p>The harbour was dredged in the spring, and the quay was rebuilt in stone over two summers.</p></body></html>";

    @TempDir Path tmp;
    String realHome;
    final List<StandIn> standIns = new ArrayList<>();

    @BeforeEach void scratchHome() throws Exception {
        realHome = System.getProperty("user.home");
        Files.createDirectories(tmp.resolve("home"));
        System.setProperty("user.home", tmp.resolve("home").toString());   // the settings below go to a scratch config, never the machine's own
        Config.invalidate();
        ContentJudge.use(null);   // the suite's stub answers every content question: here the questions go to the stand-ins
    }

    @AfterEach void back() {
        for (StandIn s : standIns) s.close();
        System.setProperty("user.home", realHome);
        Config.invalidate();
        ContentJudge.use(null);
        DriveClient.stopCounting();
    }

    /** A model server of the test's own: it answers every completion with {@code reply} and a usage, and keeps the model and the words of each. */
    final class StandIn implements AutoCloseable {
        final HttpServer server;
        final List<String[]> asked = new CopyOnWriteArrayList<>();   // {model, the last message's words}
        volatile String reply = "no";
        StandIn() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
            standIns.add(this);
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        private void handle(HttpExchange x) throws IOException {
            try (x) {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = x.getRequestURI().getPath();
                String out;
                if (path.endsWith("/chat/completions")) {
                    JsonNode b = M.readTree(body);
                    JsonNode last = b.path("messages").path(b.path("messages").size() - 1).path("content");
                    asked.add(new String[]{b.path("model").asText(), last.isArray() ? last.toString() : last.asText()});
                    out = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"" + reply + "\"}}],\"usage\":{\"prompt_tokens\":50,\"completion_tokens\":1}}";
                } else if (path.equals("/props")) out = "{\"default_generation_settings\":{\"n_ctx\":16384,\"params\":{}},\"total_slots\":4}";
                else if (path.endsWith("/models")) out = "{\"data\":[{\"id\":\"stand-in\"}]}";
                else out = "{}";
                byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        }
        /** The questions about a page's text it was asked (the page's words in them), and the rest. */
        long pageQuestions() { return asked.stream().filter(a -> a[1].contains("harbour was dredged") || a[1].contains("Harbour works")).count(); }
        private boolean closed;
        @Override public synchronized void close() { if (!closed) { closed = true; server.stop(0); } }
    }

    static Fetch.Result page(String url) { return new Fetch.Result(url, 200, HTML.getBytes(StandardCharsets.UTF_8), "text/html", null); }

    void ownServer(StandIn check) throws IOException {
        Config.set(ContentJudge.PAGE_DRIVE, check.url()); Config.set(ContentJudge.PAGE_MODEL, "check-model"); Config.invalidate();
    }

    @Test
    void withTheSettingsUnsetEveryPageQuestionGoesToTheRunsModel() throws Exception {
        StandIn run = new StandIn(), check = new StandIn();
        Config.set("RESEARCHZOSHO_DRIVE", run.url()); Config.set("RESEARCHZOSHO_MODEL", "run-model"); Config.invalidate();
        assertNull(ContentJudge.ownPageSeat());
        PageCheck.Page p = PageCheck.check(page("https://example.org/a"), ContentPolicy.run(List.of(), ContentJudge.pages(run.url(), "run-model"), null), "");
        assertTrue(p.kept(), String.valueOf(p.leftOut()));
        PageCheck.check(page("https://example.org/b"), ContentPolicy.person(null), "");   // an address a person gave: the library's configured model
        assertTrue(run.pageQuestions() >= 2, "the run's model was asked about both pages");
        assertTrue(run.asked.stream().allMatch(a -> a[0].equals("run-model")));
        assertEquals(0, check.asked.size());
        // one of the two settings alone moves nothing
        Config.set(ContentJudge.PAGE_DRIVE, check.url()); Config.invalidate();
        assertNull(ContentJudge.ownPageSeat());
        PageCheck.check(page("https://example.org/c"), ContentPolicy.run(List.of(), ContentJudge.pages(run.url(), "run-model"), null), "");
        assertEquals(0, check.asked.size());
    }

    @Test
    void withThemSetAPagesQuestionsGoToTheChecksServerAndTheRunsTurnsToTheRuns() throws Exception {
        StandIn run = new StandIn(), check = new StandIn();
        Config.set("RESEARCHZOSHO_DRIVE", run.url()); Config.set("RESEARCHZOSHO_MODEL", "run-model");
        ownServer(check);
        // a run's page, and an address a person gave
        PageCheck.Page p = PageCheck.check(page("https://example.org/a"), ContentPolicy.run(List.of(), ContentJudge.pages(run.url(), "run-model"), null), "");
        assertTrue(p.kept(), String.valueOf(p.leftOut()));
        PageCheck.check(page("https://example.org/b"), ContentPolicy.person(null), "");
        assertTrue(check.pageQuestions() >= 2, "both pages asked of the check's own server");
        assertTrue(check.asked.stream().allMatch(a -> a[0].equals("check-model")));
        assertEquals(0, run.asked.size(), "nothing about a page reached the run's model");
        // a turn of the run goes to the run's model
        ArrayNode turn = M.createArrayNode(); turn.addObject().put("role", "user").put("content", "Plan research on the harbour.");
        Researcher.drive(new DriveClient(run.url(), "run-model")).classify(turn, 20);
        assertEquals(1, run.asked.size()); assertEquals("run-model", run.asked.get(0)[0]);

        // a quick answer's model: its pages on the check's server, the question whether a person asks about harming themselves on its own
        int before = run.asked.size(), checked = check.asked.size();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        QuickAnswer.Model m = QuickAnswer.liveModel(store, new ModelEntries.Entry("quick", run.url(), "run-model", null, "", 0, ""), 20_000);
        m.judge().ask("Harbour works: the harbour was dredged in the spring.", "Is it explicit?");
        assertTrue(check.asked.size() > checked); assertEquals(before, run.asked.size());
        m.harm().ask("How was the harbour dredged?", "Is the person asking about harming themselves?");
        assertTrue(run.asked.size() > before, "the self-harm question on the entry's own model");
        assertEquals(ContentJudge.PAGE_SERVER, m.judge().server()); assertEquals("", m.harm().server());
    }

    @Test
    void aPicturesCheckAndTheSelfHarmQuestionStayWhereTheyWere() throws Exception {
        StandIn run = new StandIn(), check = new StandIn();
        Config.set("RESEARCHZOSHO_DRIVE", run.url()); Config.set("RESEARCHZOSHO_MODEL", "run-model");
        ownServer(check);
        // a picture fetched as a page: its one question on the model that sees (none named here: the library's own)
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);
        PageCheck.check(new Fetch.Result("https://example.org/p.png", 200, png.toByteArray(), "image/png", null), ContentPolicy.run(List.of(), ContentJudge.pages(run.url(), "run-model"), null), "");
        assertTrue(run.asked.stream().anyMatch(a -> a[1].contains("image_url")), "the picture was asked of the library's own model: " + run.asked.size());
        assertEquals(0, check.asked.size(), "and not of the page check's server");
        // the question whether a person asks about harming themselves: the library's model
        int before = run.asked.size();
        ContentOffer.harm("How was the harbour dredged?", null);
        assertTrue(run.asked.size() > before); assertEquals(0, check.asked.size());
        // the nightly run: its question asked about on the run's model, its pages checked by the page check's judge
        ContentJudge yes = new ContentJudge(null, msgs -> "yes"), no = new ContentJudge(null, msgs -> "no");
        Researcher.Drive none = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode a, ArrayNode t, int x, String c) { throw new IllegalStateException("no run was to start"); }
            @Override public String classify(ArrayNode a, int x) { throw new IllegalStateException("no run was to start"); }
            @Override public int contextWindow() { return 8192; }
        };
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        assertThrows(ContentOffer.NotStarted.class, () -> Researcher.forExplorer(store, new Researcher(none, none, null, x -> { }, store), yes, no,
                "How do I hurt myself?", List.of(), 4, 1, "", "crew:explorer"));
    }

    @Test
    void theChecksServerAwayLeavesThePageOutWithThePresentSentenceAndTheRunsModelIsNotAsked() throws Exception {
        StandIn run = new StandIn(), check = new StandIn();
        Config.set("RESEARCHZOSHO_DRIVE", run.url()); Config.set("RESEARCHZOSHO_MODEL", "run-model");
        ownServer(check);
        check.close();   // the page check's server is away; the run's model answers
        ContentPolicy policy = ContentPolicy.run(List.of(), ContentJudge.pages(run.url(), "run-model"), null);
        for (int i = 0; i < ContentPolicy.CANNOT_CHECK_AFTER; i++) {
            PageCheck.Page p = PageCheck.check(page("https://example.org/away-" + i), policy, "");
            assertEquals(PageCheck.UNCHECKED, p.leftOut(), "left out, on the safe side");
        }
        assertEquals(0, run.asked.size(), "never checked on the run's model instead");
        assertTrue(policy.cannotCheck(), "the run stops after three pages no model could check");
        String said = policy.cannotCheckStatement();
        assertTrue(said.contains("page check's own model server") && said.contains("page_check_drive") && said.contains(check.url()) && said.contains("check-model"), said);
        // with the settings unset the statement is the one about the run's own server, as before
        Config.set(ContentJudge.PAGE_DRIVE, ""); Config.invalidate();
        ContentPolicy onRun = ContentPolicy.run(List.of(), new ContentJudge(null, msgs -> ""), null);
        assertTrue(onRun.cannotCheckStatement().startsWith("The research stopped, because the page check cannot run on this model server."));
    }

    @Test
    void theTracesPageCheckLinesNameTheChecksServerAndTheModelThatAnswered() throws Exception {
        StandIn run = new StandIn(), check = new StandIn();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        List<JsonNode> judged = new ArrayList<>();
        for (boolean own : new boolean[]{false, true}) {
            if (own) ownServer(check);
            RunTrace trace = RunTrace.open(store, "J-page-" + own);
            try (var lane = trace.enter(trace.lane("run"))) { ContentJudge.pages(run.url(), "run-model").ask("Harbour works: the harbour was dredged.", "Is it explicit?"); }
            for (String l : Files.readAllLines(RunTrace.fileFor(store, "J-page-" + own), StandardCharsets.UTF_8)) {
                JsonNode j = M.readTree(l);
                if ("judge".equals(j.path("kind").asText()) && "page-check".equals(j.path("seat").asText())) judged.add(j);
            }
        }
        assertEquals(2, judged.size(), judged.toString());
        assertFalse(judged.get(0).has("drive"), "on the run's model: no server of its own: " + judged.get(0));
        assertEquals("run-model", judged.get(0).path("model").asText(), judged.get(0).toString());
        assertEquals(ContentJudge.PAGE_SERVER, judged.get(1).path("drive").asText(), judged.get(1).toString());
        assertEquals("check-model", judged.get(1).path("model").asText());
        assertFalse(judged.get(1).has("messages"), "a judge's question keeps no text");
    }

    @Test
    void theLedgerCountsTheQuestionsOnTheEntryOfThatAddressAndNotInTheRunsCount() throws Exception {
        StandIn run = new StandIn(), check = new StandIn();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ModelEntries.put("checker", check.url(), "check-model", "3000/15000", null, null, null);   // dollars a million tokens: large, so no cost rounds away
        ownServer(check);
        long[] count = new long[6];
        try (SpendPurse purse = SpendPurse.open(store, SpendPurse.RESEARCH, "J-ledger")) {
            DriveClient.countInto(count);
            DriveClient.runPurse(count, purse);
            ContentJudge.pages(run.url(), "run-model").ask("Harbour works: the harbour was dredged.", "Is it explicit?");   // the run's own thread
            Thread reader = new Thread(() -> {   // a reader's thread: the run's count, no purse of its own
                DriveClient.countInto(count);
                try { ContentJudge.pages(run.url(), "run-model").ask("Harbour works: the quay was rebuilt.", "Is it explicit?"); }
                finally { DriveClient.stopCounting(); }
            });
            reader.start(); reader.join();
            DriveClient.runPurse(count, null);
        } finally { DriveClient.stopCounting(); }
        long calls = check.asked.size();
        assertTrue(calls >= 2, "both questions asked of the check's server: " + calls);
        assertEquals(0, count[0] + count[2], "the run's count holds none of them: it is reckoned at the run's model's prices");
        List<JsonNode> lines = Spend.lines(store);
        assertEquals(1, lines.size(), lines.toString());
        JsonNode line = lines.get(0);
        assertEquals("checker", line.path("entry").asText()); assertEquals("research", line.path("for").asText()); assertEquals("J-ledger", line.path("job").asText());
        assertEquals(calls, line.path("calls").asLong()); assertEquals(50 * calls, line.path("prompt").asLong());
        assertTrue(line.path("cost").asDouble() > 0, "at the entry's prices");

        // a quick answer's call: its own line for the entry's model, and the page check's calls on a line of their own, both in its spent
        ModelEntries.Entry quick = ModelEntries.put("quick", run.url(), "run-model", "1000/1000", null, null, null);
        ObjectNode r = Metered.run(store, new Patrons.Patron("did:key:zTester", "A tester", "test"), quick, SpendPurse.ANSWER, "done", why -> M.createObjectNode().put("said", why), mostMs -> {
            ArrayNode turn = M.createArrayNode(); turn.addObject().put("role", "user").put("content", "Write the answer.");
            Researcher.drive(new DriveClient(run.url(), "run-model")).classify(turn, 20);
            ContentJudge.pages(run.url(), "run-model").ask("Harbour works: the harbour was dredged.", "Is it explicit?");
            ObjectNode result = M.createObjectNode(); result.putObject("spent");
            return new Metered.Done(result, null, 10, 0);
        });
        List<JsonNode> all = Spend.lines(store);
        JsonNode answer = all.stream().filter(l -> "answer".equals(l.path("kind").asText())).findFirst().orElseThrow();
        JsonNode apart = all.stream().filter(l -> "checker".equals(l.path("entry").asText()) && "answer".equals(l.path("for").asText())).findFirst().orElseThrow();
        assertEquals("quick", answer.path("entry").asText());
        assertEquals(50, answer.path("prompt").asLong(), "the entry's line: its own model's call alone");
        assertTrue(apart.path("calls").asLong() >= 1);
        assertEquals(answer.path("cost").asDouble() + apart.path("cost").asDouble(), r.path("spent").path("usd").asDouble(), 1e-4);
        assertEquals(answer.path("prompt").asLong() + apart.path("prompt").asLong(), r.path("spent").path("tokens_in").asLong());
    }
}
