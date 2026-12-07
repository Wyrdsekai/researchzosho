package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.Judge;
import org.researchzosho.mcp.McpServer;
import org.researchzosho.mcp.Modern;
import org.researchzosho.tools.ContentPolicy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A research run as an MCP task (the extension io.modelcontextprotocol/tasks, 2026-12-05), at both MCP addresses, over stdio and through an
 * account service. A call of library_research from a client that declares the extension on the request is answered with the run's task;
 * the task is read from the run's own record each time: queued and running are working (its progress line, its wait for its model), a
 * question it waits on is input_required to a client that can ask its person and working to one that cannot, done is completed with the
 * report, failed is completed with the error and the run's sentence, stopped is cancelled, and a run taken up again stays the task it
 * became. tasks/update gives the person's answer to the run as library_job does; tasks/cancel stops it as library_job_stop does. Every
 * task id that opens nothing is answered alike. The runner is paused and no model server is looked at: each state is put on the run's
 * record as the ledger's own tests put it, or reached by the ledger running the run here with a stand-in.
 */
class McpTasksTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String Q = "How are harpsichords tuned in the meantone way?";
    static final String TASK_ID = "J-\\d+\\.[A-Za-z0-9_-]{32}";

    @TempDir Path tmp;
    String homeWas;
    LibraryStore store;
    LibrarianDaemon d;
    String base;
    Jobs ledger;
    Predicate<String> probeWas;
    final int mostWas = RunTasks.MOST;
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach void start() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.toString());
        Config.invalidate();
        Config.provide(Map.of(ResearchSettings.PAUSE, "on"));   // the runner holds: a run filed here waits, and nothing is asked of a model
        probeWas = Jobs.PROBE;
        Jobs.PROBE = drive -> true;   // the runner's look at a model server: no server is looked at, and a held run's record is left as it is
        ContentJudge.use(new ContentJudge(null, m -> "no"));
        store = new LibraryStore(tmp.resolve("researchzosho-library")); store.init();
        d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        base = "http://127.0.0.1:" + d.port();
        ledger = new Jobs(store, j -> { throw new IllegalStateException("runs only by runHere"); });
    }

    @AfterEach void stop() {
        if (d != null) d.stop();
        ContentJudge.use(null);
        Jobs.PROBE = probeWas;
        RunTasks.MOST = mostWas;
        Config.provide(Map.of());
        System.setProperty("user.home", homeWas);
        Config.invalidate();
    }

    // ---- requests ----

    /** A request of the revision of 2026-07-28 whose client declares the tasks extension ({@code tasks}) and can ask its person ({@code asks}). */
    static String request(Object id, String method, String params, boolean tasks, boolean asks) throws Exception {
        ObjectNode p = params == null ? M.createObjectNode() : (ObjectNode) M.readTree(params);
        ObjectNode meta = p.putObject("_meta");
        meta.put(Modern.PROTOCOL, Modern.VERSION);
        ObjectNode caps = meta.putObject(Modern.CLIENT_CAPABILITIES);
        if (asks) caps.putObject("elicitation").putObject("form");
        if (tasks) caps.putObject("extensions").putObject(RunTasks.EXTENSION);
        meta.putObject("io.modelcontextprotocol/clientInfo").put("name", "a-client").put("version", "1.0");
        ObjectNode r = M.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", M.valueToTree(id));
        r.put("method", method);
        r.set("params", p);
        return M.writeValueAsString(r);
    }

    /** Posted with the headers the revision asks for: the version, the method, and the name (a tool's, a task's); {@code more} after them as pairs, a null value leaving one out. */
    HttpResponse<String> postAt(String at, String path, String body, String... more) throws Exception {
        JsonNode j = M.readTree(body);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(at + path)).header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream");
        Map<String, String> h = new LinkedHashMap<>();
        h.put(Modern.HEADER_VERSION, Modern.VERSION);
        h.put(Modern.HEADER_METHOD, j.path("method").asText());
        String m = j.path("method").asText();
        if (m.equals("tools/call")) h.put(Modern.HEADER_NAME, j.path("params").path("name").asText());
        if (m.startsWith("tasks/")) h.put(Modern.HEADER_NAME, j.path("params").path("taskId").asText());
        for (int i = 0; i + 1 < more.length; i += 2) h.put(more[i], more[i + 1]);
        h.forEach((k, v) -> { if (v != null) b.header(k, v); });
        return c.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(String path, String body, String... more) throws Exception { return postAt(base, path, body, more); }

    /** library_research, filed by a client that declares the extension; its result. */
    JsonNode research(String path, String args, String... more) throws Exception {
        HttpResponse<String> r = post(path, request(1, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + args + "}", true, false), more);
        assertEquals(200, r.statusCode(), r.body());
        return M.readTree(r.body()).path("result");
    }

    static String ask(String question) throws Exception { return M.writeValueAsString(M.createObjectNode().put("question", question)); }

    JsonNode get(String taskId, boolean asks, String... more) throws Exception {
        HttpResponse<String> r = post("/mcp", request(2, "tasks/get", "{\"taskId\":" + M.writeValueAsString(taskId) + "}", true, asks), more);
        assertEquals(200, r.statusCode(), r.body());
        return M.readTree(r.body()).path("result");
    }

    HttpResponse<String> method(String method, String taskId, String more, String... headers) throws Exception {
        return post("/mcp", request(3, method, "{\"taskId\":" + M.writeValueAsString(taskId) + (more == null ? "" : "," + more) + "}", true, false), headers);
    }

    /** The job a task id names. */
    static String jobOf(String taskId) { return taskId.substring(0, taskId.indexOf('.')); }

    /** A run's record changed as the ledger's own tests change it: read, changed, written back in its place among the active runs. */
    ObjectNode edit(String jobId, Consumer<ObjectNode> change) throws Exception {
        ObjectNode j = ledger.get(jobId);
        change.accept(j);
        Files.writeString(ledger.activeDir().resolve(jobId + ".json"), M.writeValueAsString(j));
        return j;
    }

    /** A report on the shelves, as a run files one. */
    String report(String title, String body) throws Exception {
        String id = store.nextInvestigationId(title);
        store.write(new Investigation(id, title, Finding.State.accepted, "patron:test", Instant.now().toString(), List.of(), List.of(), body));
        return id;
    }

    // ---- the task a call is answered with ----

    @Test
    void aRunFiledByAClientThatDeclaresTheExtensionIsAnsweredWithItsTaskAtEitherAddress() throws Exception {
        for (String path : List.of("/mcp", "/rpc")) {
            JsonNode t = research(path, ask(Q + " " + path));
            assertEquals("task", t.path("resultType").asText(), t.toString());
            String id = t.path("taskId").asText();
            assertTrue(id.matches(TASK_ID), id);
            assertTrue(id.length() <= 128 && id.chars().allMatch(ch -> ch > 0x20 && ch < 0x7f), "printable ASCII with no space, within 128");
            assertEquals("working", t.path("status").asText());
            assertEquals("Waiting to start.", t.path("statusMessage").asText());
            ObjectNode job = ledger.get(jobOf(id));
            assertEquals(id.substring(id.indexOf('.') + 1), job.path("args").path(RunTasks.PART).asText(), "the id's own part is on the run's record, kept before the answer");
            assertEquals(job.path("queued_at").asText(), t.path("createdAt").asText());
            assertFalse(t.path("lastUpdatedAt").asText().isEmpty());
            assertTrue(t.has("ttlMs") && t.get("ttlMs").isNull(), "the run's record is kept with no limit: so is its task");
            assertEquals(15_000, t.path("pollIntervalMs").asInt(), "a run in line: its own poll_after, 15 s");
            assertEquals(McpServer.SERVER_NAME, t.path("_meta").path(Modern.SERVER_INFO).path("name").asText());
            assertEquals(jobOf(id), t.path("_meta").path("org.researchzosho/job_id").asText());
            assertFalse(t.has("content") || t.has("structuredContent") || t.has("cacheScope"), t.toString());
            // the task resolves at once, on any request
            JsonNode g = get(id, false);
            assertEquals("complete", g.path("resultType").asText());
            assertEquals(id, g.path("taskId").asText());
            assertEquals("working", g.path("status").asText());
            assertEquals(t.path("createdAt").asText(), g.path("createdAt").asText());
            // the same ask again, while it waits: that run's task, said
            JsonNode again = research(path, ask(Q + " " + path));
            assertEquals(id, again.path("taskId").asText());
            assertEquals("This ask is already a run: " + jobOf(id) + ". Waiting to start.", again.path("statusMessage").asText());
        }
        // a client that does not declare it: today's answer, and its run holds no part
        HttpResponse<String> plain = post("/mcp", request(4, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + ask("Who tunes the organ at the third basin?") + "}", false, true));
        JsonNode r = M.readTree(plain.body()).path("result");
        assertEquals("complete", r.path("resultType").asText(), plain.body());
        String job = r.path("structuredContent").path("job_id").asText();
        assertTrue(job.startsWith("J-"), plain.body());
        assertFalse(ledger.get(job).path("args").has(RunTasks.PART));
        // the same ask from a client that declares it now: answered as before, as its run has no task
        JsonNode later = research("/mcp", ask("Who tunes the organ at the third basin?"));
        assertEquals("complete", later.path("resultType").asText(), later.toString());
        assertEquals(job, later.path("structuredContent").path("job_id").asText());
        assertTrue(later.path("structuredContent").path("already_filed").asBoolean());
    }

    @Test
    void theTaskMethodsNeedTheExtensionOnTheRequestAndTheTasksNameInItsHeader() throws Exception {
        String id = research("/mcp", ask(Q)).path("taskId").asText();
        for (String m : List.of("tasks/get", "tasks/update", "tasks/cancel")) {
            HttpResponse<String> r = post("/mcp", request(5, m, "{\"taskId\":\"" + id + "\",\"inputResponses\":{}}", false, true));
            assertEquals(400, r.statusCode(), m + ": " + r.body());
            JsonNode e = M.readTree(r.body()).path("error");
            assertEquals(Modern.MISSING_CAPABILITY, e.path("code").asInt());
            assertEquals("Missing required client capability", e.path("message").asText());
            assertEquals(M.readTree("{\"requiredCapabilities\":{\"extensions\":{\"" + RunTasks.EXTENSION + "\":{}}}}"), e.path("data"));
            // the header that names the task: required, and held to the body
            HttpResponse<String> none = post("/mcp", request(6, m, "{\"taskId\":\"" + id + "\",\"inputResponses\":{}}", true, false), Modern.HEADER_NAME, null);
            assertEquals(400, none.statusCode(), none.body());
            assertEquals(Modern.HEADER_MISMATCH, M.readTree(none.body()).path("error").path("code").asInt());
            HttpResponse<String> other = post("/mcp", request(7, m, "{\"taskId\":\"" + id + "\",\"inputResponses\":{}}", true, false), Modern.HEADER_NAME, "J-1.another");
            assertEquals(400, other.statusCode(), other.body());
            assertEquals(Modern.HEADER_MISMATCH, M.readTree(other.body()).path("error").path("code").asInt());
        }
        // a client of an earlier revision: a method this server does not have for it, as before
        HttpResponse<String> legacy = post("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tasks/get\",\"params\":{\"taskId\":\"" + id + "\"}}", Modern.HEADER_VERSION, null, Modern.HEADER_METHOD, null, Modern.HEADER_NAME, null);
        HttpResponse<String> noSuch = post("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"no/such\",\"params\":{}}", Modern.HEADER_VERSION, null, Modern.HEADER_METHOD, null, Modern.HEADER_NAME, null);
        assertEquals(noSuch.statusCode(), legacy.statusCode());
        assertEquals(M.readTree(noSuch.body()).path("error").path("code"), M.readTree(legacy.body()).path("error").path("code"), legacy.body());
        // server/discover declares the extension at either address
        for (String path : List.of("/mcp", "/rpc")) {
            JsonNode caps = M.readTree(post(path, request(9, "server/discover", null, false, false)).body()).path("result").path("capabilities");
            assertEquals(M.createObjectNode(), caps.path("extensions").path(RunTasks.EXTENSION), caps.toString());
        }
    }

    // ---- a run's states ----

    @Test
    void whileTheRunWaitsOrRunsItsTaskIsWorkingWithTheRunsOwnLine() throws Exception {
        String id = research("/mcp", ask(Q)).path("taskId").asText(), job = jobOf(id);
        // in line, with the cost the person was told
        edit(job, j -> ((ObjectNode) j.get("args")).put("cost_said", "This run is expected to cost about $0.12."));
        JsonNode g = get(id, true);
        assertEquals("working", g.path("status").asText());
        assertEquals("Waiting to start. This run is expected to cost about $0.12.", g.path("statusMessage").asText());
        // running, before its first stage
        edit(job, j -> { j.put("state", "running"); j.put("started_at", Instant.now().toString()); });
        g = get(id, true);
        assertEquals("working", g.path("status").asText());
        assertEquals("Starting. This run is expected to cost about $0.12.", g.path("statusMessage").asText());
        assertEquals(10_000, g.path("pollIntervalMs").asInt());
        // its own progress line
        ledger.progress(job, (ObjectNode) M.readTree("{\"phase\":\"workers\",\"workers_done\":2,\"workers_total\":5,\"round\":1,\"at\":\"" + Instant.now() + "\"}"));
        g = get(id, true);
        assertEquals("Reading, 2 of 5 parts done. This run is expected to cost about $0.12.", g.path("statusMessage").asText());
        assertEquals(ledger.get(job).path("progress").path("at").asText(), g.path("lastUpdatedAt").asText(), "updated as the run moved");
        // waiting for its model
        ledger.modelAway(job, System.currentTimeMillis(), "http://127.0.0.1:1", "connection refused");
        assertEquals("Waiting for its model; it goes on when the model answers. This run is expected to cost about $0.12.", get(id, true).path("statusMessage").asText());
        // stopped at a cap: still working, its sentence, polled at the most
        edit(job, j -> { j.put("state", Jobs.CAPPED); j.put("waiting", "Stopped at the daily cap; it goes on when the cap allows it."); j.remove("model_away"); });
        g = get(id, true);
        assertEquals("working", g.path("status").asText());
        assertEquals("Stopped at the daily cap; it goes on when the cap allows it.", g.path("statusMessage").asText());
        assertEquals(30_000, g.path("pollIntervalMs").asInt(), "its poll_after of 60 s, held to 30");
        // a state no run has: the server's own fault, said as the revision says one
        edit(job, j -> j.put("state", "sideways"));
        g = get(id, true);
        assertEquals("failed", g.path("status").asText());
        assertEquals(-32603, g.path("error").path("code").asInt());
        assertEquals("The run is in a state the task does not know: sideways.", g.path("error").path("message").asText());
        assertFalse(g.has("pollIntervalMs"));
    }

    @Test
    void aRunThatEndsIsCompletedOrCancelledAndStaysSoWhenItIsTakenUpAgain() throws Exception {
        // done: the report, as library_get gives it, with the job's id
        String done = research("/mcp", ask(Q)).path("taskId").asText();
        String inv = report(Q, "## Question\n\n" + Q + "\n\n## Answer\n\nBy tempering the fifths a quarter of a comma [1].\n");
        ledger.runHere(jobOf(done), j -> "investigation " + inv + "\n\nFiled.");
        JsonNode g = get(done, false);
        assertEquals("completed", g.path("status").asText(), g.toString());
        assertEquals(ledger.get(jobOf(done)).path("ended_at").asText(), g.path("lastUpdatedAt").asText());
        assertFalse(g.has("pollIntervalMs"));
        JsonNode result = g.path("result");
        assertEquals("complete", result.path("resultType").asText());
        assertEquals(McpServer.SERVER_NAME, result.path("_meta").path(Modern.SERVER_INFO).path("name").asText(), "a whole result of the revision");
        assertFalse(result.path("isError").asBoolean(true));
        assertEquals(jobOf(done), result.path("structuredContent").path("job_id").asText());
        assertEquals(inv, result.path("structuredContent").path("entry").path("id").asText());
        // the report is carried once: whole in the result's text, and beside it as data only what names it (2026-12-05: a real run's
        // report came twice, 74,101 characters of text in a result of 151,040, and an assistant's app counts both)
        JsonNode said = M.readTree(result.path("content").path(0).path("text").asText());
        assertTrue(said.path("entry").path("body").asText().contains("a quarter of a comma"), result.toString());
        JsonNode data = result.path("structuredContent");
        for (String once : RunTasks.CARRIED_ONCE) assertFalse(data.path("entry").has(once), once + " is in the text alone: " + data);
        assertEquals(said.path("entry").path("title"), data.path("entry").path("title"));
        assertEquals(said.path("entry").path("chars"), data.path("entry").path("chars"));
        assertEquals(said.path("entry").path("sources").size(), data.path("entry").path("sources_count").asInt());
        assertTrue(M.writeValueAsString(data).length() < 1_000, "the data beside the text is small: " + M.writeValueAsString(data).length());
        assertFalse(said.has("rest") || data.has("rest"), "a report that fits is whole");
        // failed: completed, the tool's error, the run's own sentence
        String failed = research("/mcp", ask(Q + " Again.")).path("taskId").asText();
        ledger.runHere(jobOf(failed), j -> { throw new IllegalStateException("chat() failed against http://127.0.0.1:1: connection refused"); });
        g = get(failed, false);
        assertEquals("completed", g.path("status").asText(), g.toString());
        assertTrue(g.path("result").path("isError").asBoolean());
        JsonNode why = g.path("result").path("structuredContent");
        assertEquals("The model did not answer.", why.path("said").asText());
        assertEquals("failed", why.path("state").asText());
        assertEquals(jobOf(failed), why.path("job_id").asText());
        assertFalse(g.has("error"), "a tool's error is a result, never the task's failed");
        // stopped while it ran: cancelled, and how it is taken up
        String stopped = research("/mcp", ask(Q + " Once more.")).path("taskId").asText();
        ledger.runHere(jobOf(stopped), j -> { try { ledger.stop(jobOf(stopped), "the person"); } catch (Exception e) { throw new IllegalStateException(e); } return ""; });
        g = get(stopped, false);
        assertEquals("cancelled", g.path("status").asText(), g.toString());
        ObjectNode rec = ledger.get(jobOf(stopped));
        assertEquals("stopped", rec.path("state").asText());
        assertEquals("The run was stopped. What it had read is kept in the library, and library_job op=take_up resumes it until " + rec.path("kept_until").asText() + ".", g.path("statusMessage").asText());
        // each taken up again: the run goes on, its task is what it became
        for (String t : List.of(failed, stopped)) {
            JsonNode before = get(t, false);
            Jobs.TakenUp up = ledger.resume(jobOf(t), "the person");
            assertNotNull(up);
            assertEquals("queued", ledger.get(jobOf(t)).path("state").asText());
            JsonNode after = get(t, false);
            assertEquals(before.path("status"), after.path("status"), t);
            assertEquals(before.path("result").path("structuredContent").path("said"), after.path("result").path("structuredContent").path("said"));
            assertEquals(before.path("lastUpdatedAt"), after.path("lastUpdatedAt"), "it ended then");
        }
        assertEquals("The run was stopped. What it had read is kept in the library.", get(stopped, false).path("statusMessage").asText());
        // the same ask again, of a run taken up: answered as before, as its task has ended
        JsonNode again = research("/mcp", ask(Q + " Again."));
        assertEquals("complete", again.path("resultType").asText(), again.toString());
        assertEquals(jobOf(failed), again.path("structuredContent").path("job_id").asText());
        // a report taken off the shelves since: said, as a tool's error
        Files.delete(store.investigationsDir().resolve(inv + ".md"));
        JsonNode gone = get(done, false).path("result");
        assertTrue(gone.path("isError").asBoolean(), gone.toString());
        assertEquals(inv, gone.path("structuredContent").path("investigation").asText());
    }

    @Test
    void aLongReportIsGivenToWhatOneAnswerCarriesWithASentenceThatSaysWhereTheRestIs() throws Exception {
        RunTasks.MOST = 4_000;
        String id = research("/mcp", ask(Q)).path("taskId").asText();
        StringBuilder body = new StringBuilder("## Answer\n\n");
        for (int i = 0; body.length() < 20_000; i++) body.append("Line ").append(i).append(": the wolf fifth falls between G sharp and E flat.\n");
        String inv = report(Q, body.toString());
        ledger.runHere(jobOf(id), j -> "investigation " + inv);
        JsonNode result = get(id, false).path("result");
        String text = result.path("content").path(0).path("text").asText();
        assertTrue(text.length() <= RunTasks.MOST, text.length() + " characters");
        JsonNode s = M.readTree(text);   // the report is in the text; the data beside it says where the rest is read, too
        assertEquals(s.path("rest"), result.path("structuredContent").path("rest"));
        int shown = s.path("entry").path("body").asText().length(), all = s.path("entry").path("chars").asInt();
        assertTrue(shown > 1_000 && shown < all, shown + " of " + all);
        assertEquals("This report is longer than one answer carries: here are its first " + shown + " of " + all + " characters. The rest is read with library_get, id " + inv + ", offset " + shown + ".", s.path("rest").asText());
        assertTrue(text.indexOf("\"rest\"") < text.indexOf("\"entry\""), "where the rest is read comes before the report: an app that cuts a long result still shows it");
        // the rest, read as the sentence says, follows on
        LibraryProtocol p = new LibraryProtocol(store);
        String whole = p.get(M.createObjectNode().put("id", inv)).path("entry").path("body").asText();
        String rest = p.get(M.createObjectNode().put("id", inv).put("offset", shown)).path("entry").path("body").asText();
        assertEquals(whole, s.path("entry").path("body").asText() + rest);
    }

    @Test
    void aLongReportInJapaneseIsCutByWhatItsCharactersWeighNotByTheirCount() throws Exception {
        RunTasks.MOST = 12_000;
        String id = research("/mcp", ask(Q)).path("taskId").asText();
        StringBuilder body = new StringBuilder("## 答え\n\n");
        for (int i = 0; body.length() < 20_000; i++) body.append("第").append(i).append("行：ウルフの五度は嬰トと変ホのあいだに置かれる。\n");
        String inv = report(Q, body.toString());
        ledger.runHere(jobOf(id), j -> "investigation " + inv);
        JsonNode result = get(id, false).path("result");
        String text = result.path("content").path(0).path("text").asText();
        // an assistant's app counts tokens: a character of Japanese is about one, where four of English are
        assertTrue(RunTasks.weight(text) <= RunTasks.MOST, RunTasks.weight(text) + " for " + text.length() + " characters");
        JsonNode s = M.readTree(text);
        int shown = s.path("entry").path("body").asText().length(), all = s.path("entry").path("chars").asInt();
        assertTrue(shown >= 1_000 && shown < 4_000, shown + " of " + all + " characters shown");
        assertTrue(s.path("rest").asText().contains("offset " + shown + "."), s.path("rest").asText());
        LibraryProtocol p = new LibraryProtocol(store);
        String whole = p.get(M.createObjectNode().put("id", inv)).path("entry").path("body").asText();
        assertEquals(whole, s.path("entry").path("body").asText() + p.get(M.createObjectNode().put("id", inv).put("offset", shown)).path("entry").path("body").asText());
        assertEquals(39, RunTasks.weight("abcdefgh") + RunTasks.weight("дом строят") + RunTasks.weight("図書館"), "ASCII 1, another alphabet 2 (its space 1), the rest 4");
    }

    @Test
    void cancelStopsTheRunAsLibraryJobStopDoesAndATaskThatEndedIsAcknowledgedAndLeftAsItIs() throws Exception {
        // in line: it never starts
        String queued = research("/mcp", ask(Q)).path("taskId").asText();
        HttpResponse<String> ack = method("tasks/cancel", queued, null);
        assertEquals(200, ack.statusCode(), ack.body());
        JsonNode a = M.readTree(ack.body()).path("result");
        assertEquals("complete", a.path("resultType").asText());
        assertEquals(List.of("_meta", "resultType"), fields(a), "an empty result");
        assertEquals("stopped", ledger.get(jobOf(queued)).path("state").asText());
        JsonNode g = get(queued, false);
        assertEquals("cancelled", g.path("status").asText());
        assertEquals("The run was not started.", g.path("statusMessage").asText());
        // running: it ends as a run the person stopped does
        String running = research("/mcp", ask(Q + " Again.")).path("taskId").asText();
        List<String> acks = new ArrayList<>();
        ledger.runHere(jobOf(running), j -> {
            try { acks.add(method("tasks/cancel", running, null).body()); } catch (Exception e) { throw new IllegalStateException(e); }
            return "";
        });
        assertEquals(1, acks.size());
        assertEquals("complete", M.readTree(acks.get(0)).path("result").path("resultType").asText(), acks.get(0));
        assertEquals("stopped", ledger.get(jobOf(running)).path("state").asText());
        assertEquals("cancelled", get(running, false).path("status").asText());
        // one that ended: acknowledged, and left as it is
        String done = research("/mcp", ask(Q + " Once more.")).path("taskId").asText();
        ledger.runHere(jobOf(done), j -> "no report: the question was answered by a note");
        JsonNode before = get(done, false);
        assertEquals("completed", before.path("status").asText());
        ack = method("tasks/cancel", done, null);
        assertEquals(200, ack.statusCode(), ack.body());
        assertEquals("done", ledger.get(jobOf(done)).path("state").asText());
        assertEquals(before, get(done, false));
        assertEquals("no report: the question was answered by a note", before.path("result").path("structuredContent").path("result").asText(), "a run that ended done with no report: its own sentence");
    }

    static List<String> fields(JsonNode n) { List<String> out = new ArrayList<>(); n.fieldNames().forEachRemaining(out::add); out.sort(null); return out; }

    // ---- whose task ----

    @Test
    void aTaskIdThatOpensNothingIsAnsweredAlikeWhateverTheReason() throws Exception {
        Patrons.setDefault(store, Patrons.Level.deny);
        Patrons.set(store, "did:key:ann", "Ann", Patrons.Level.write);
        Patrons.set(store, "did:key:rob", "Rob", Patrons.Level.read);
        Patrons.set(store, "did:key:eve", "Eve", Patrons.Level.deny);
        String ann = "Bearer " + Patrons.issueToken(store, "did:key:ann"), rob = "Bearer " + Patrons.issueToken(store, "did:key:rob"), eve = "Bearer " + Patrons.issueToken(store, "did:key:eve");
        String id = research("/mcp", ask(Q), "Authorization", ann).path("taskId").asText(), job = jobOf(id), part = id.substring(id.indexOf('.') + 1);
        String other = research("/mcp", ask(Q + " Again."), "Authorization", ann).path("taskId").asText();
        assertEquals("working", get(id, false, "Authorization", ann).path("status").asText(), "the caller who filed it");
        // whoever may read the library sees every run (its own rule), and so a task whose id they hold
        assertEquals("working", get(id, false, "Authorization", rob).path("status").asText());
        Map<String, String[]> asks = new LinkedHashMap<>();
        asks.put("no such run", new String[]{"J-999999." + part, ann});
        asks.put("another run's part", new String[]{job + "." + other.substring(other.indexOf('.') + 1), ann});
        asks.put("a part one letter off", new String[]{job + "." + (part.charAt(0) == 'A' ? "B" : "A") + part.substring(1), ann});
        asks.put("the job's id alone", new String[]{job, ann});
        asks.put("nothing like an id", new String[]{"../../etc", ann});
        asks.put("a caller the library refuses", new String[]{id, eve});
        asks.put("a caller with no token", new String[]{id, null});
        JsonNode first = null;
        for (Map.Entry<String, String[]> e : asks.entrySet()) for (String m : List.of("tasks/get", "tasks/update", "tasks/cancel")) {
            HttpResponse<String> r = method(m, e.getValue()[0], m.equals("tasks/update") ? "\"inputResponses\":{}" : null, "Authorization", e.getValue()[1]);
            assertEquals(400, r.statusCode(), e.getKey() + " " + m + ": " + r.body());
            JsonNode err = M.readTree(r.body()).path("error");
            assertEquals(-32602, err.path("code").asInt(), e.getKey());
            if (first == null) first = err;
            assertEquals(first, err, e.getKey() + " " + m + ": one answer for every reason");
        }
        assertEquals(RunTasks.NO_SUCH_TASK, first.path("message").asText());
        assertEquals("queued", ledger.get(job).path("state").asText(), "nothing was stopped by any of them");
        // a run whose record is gone: the same answer
        Files.delete(ledger.activeDir().resolve(job + ".json"));
        HttpResponse<String> gone = method("tasks/get", id, null, "Authorization", ann);
        assertEquals(400, gone.statusCode());
        assertEquals(first, M.readTree(gone.body()).path("error"));
    }

    @Test
    void aCallerWithNoAccountHasNoTasks(@TempDir Path other) throws Exception {
        // a library under an account service, reached as the service passes a caller with no account on (a caller with an account: underAnAccountService…)
        FreeReaderDoorTest.Daemon l = FreeReaderDoorTest.daemon(other);
        try {
            String free = l.free(List.of("library_quick", "library_verify"));
            String call = request(1, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + ask(Q) + "}", true, false);
            JsonNode refused = M.readTree(postAt(l.base(), "/mcp", call, Statement.HEADER, free).body()).path("error");
            assertTrue(refused.path("message").asText().startsWith("That needs an account."), refused.toString());
            // the door's own sentence, whatever task is named, one or none
            for (String asked : List.of("J-1.abcdefghijklmnopqrstuvwxyz012345", "nothing")) for (String m : List.of("tasks/get", "tasks/update", "tasks/cancel")) {
                HttpResponse<String> r = postAt(l.base(), "/mcp", request(3, m, "{\"taskId\":\"" + asked + "\"}", true, false), Statement.HEADER, free);
                assertEquals(200, r.statusCode(), r.body());
                JsonNode e = M.readTree(r.body()).path("error");
                assertEquals(-32003, e.path("code").asInt(), m + ": " + r.body());
                assertEquals(refused, e, m);
            }
            assertTrue(new Jobs(new LibraryStore(other.resolve("lib")), j -> "").active().isEmpty(), "nothing was filed");
        } finally { l.d().stop(); }
    }

    // ---- the run's questions ----

    @Test
    void aChoiceTheRunWaitsOnIsPutToAClientThatCanAskItsPersonAndTheAnswerStartsTheRun() throws Exception {
        String choices = "{\"question\":\"" + Q + "\",\"choices\":[\"the harpsichord\",\"the clavichord\"],\"choice_question\":\"Which instrument?\"}";
        // a client that cannot ask its person: answered as before, with the choices for its model to put
        HttpResponse<String> cannot = post("/rpc", request(1, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + choices + "}", true, false));
        JsonNode before = M.readTree(cannot.body()).path("result");
        assertEquals("complete", before.path("resultType").asText(), cannot.body());
        assertEquals(2, before.path("structuredContent").path("offered_choices").size());
        // one that can
        HttpResponse<String> can = post("/rpc", request(2, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + choices.replace(Q, Q + " Again.") + "}", true, true));
        JsonNode t = M.readTree(can.body()).path("result");
        assertEquals("task", t.path("resultType").asText(), can.body());
        assertEquals("working", t.path("status").asText(), "a task's first answer has no place for a question");
        String id = t.path("taskId").asText();
        String until = ledger.get(jobOf(id)).path("offer_until").asText();
        JsonNode g = get(id, true);
        assertEquals("input_required", g.path("status").asText(), g.toString());
        assertEquals(30_000, g.path("pollIntervalMs").asInt());
        assertEquals(M.readTree("{\"research-choice\":{\"method\":\"elicitation/create\",\"params\":{\"mode\":\"form\",\"message\":\"Which instrument? The run starts on your answer; with none by " + until
                + " it is not started.\",\"requestedSchema\":{\"type\":\"object\",\"properties\":{\"choice\":{\"type\":\"string\",\"title\":\"Choice\",\"enum\":[\"the harpsichord\",\"the clavichord\"]}},\"required\":[\"choice\"]}}}}"), g.path("inputRequests"));
        // asked by a request that cannot ask its person: working, and what it waits for and where it is answered
        g = get(id, false);
        assertEquals("working", g.path("status").asText());
        assertFalse(g.has("inputRequests"));
        assertTrue(g.path("statusMessage").asText().contains("answer with op=choose"), g.toString());
        HttpResponse<String> urlOnly = post("/mcp", request(3, "tasks/get", "{\"taskId\":\"" + id + "\"}", true, false).replace("\"" + Modern.CLIENT_CAPABILITIES + "\":{", "\"" + Modern.CLIENT_CAPABILITIES + "\":{\"elicitation\":{\"url\":{}},"));
        assertEquals("working", M.readTree(urlOnly.body()).path("result").path("status").asText(), "a client that asks by a page alone is not given a form");
        // an answer to no question it asked is left aside; the person's answer starts it
        assertEquals(200, method("tasks/update", id, "\"inputResponses\":{\"something-else\":{\"action\":\"accept\",\"content\":{\"choice\":\"the clavichord\"}}}").statusCode());
        assertEquals(Jobs.OFFERED, ledger.get(jobOf(id)).path("state").asText());
        HttpResponse<String> ack = method("tasks/update", id, "\"inputResponses\":{\"research-choice\":{\"action\":\"accept\",\"content\":{\"choice\":\"the clavichord\"}}}");
        assertEquals(200, ack.statusCode(), ack.body());
        assertEquals(List.of("_meta", "resultType"), fields(M.readTree(ack.body()).path("result")));
        ObjectNode job = ledger.get(jobOf(id));
        assertEquals("queued", job.path("state").asText());
        assertEquals("the clavichord", job.path("chosen").asText());
        g = get(id, true);
        assertEquals("working", g.path("status").asText());
        assertEquals("Waiting to start.", g.path("statusMessage").asText());
    }

    @Test
    void theQuestionWhetherToResearchAQuestionAboutHarmingOneselfIsPutAsTheRunHoldsItAndTheAnswerGoesToTheRun() throws Exception {
        List<String> ids = new ArrayList<>();
        for (String q : List.of(Q, Q + " Again.", Q + " Once more.")) {
            String id = research("/mcp", ask(q)).path("taskId").asText();
            // the judge had not answered when it was filed: the run is held at its start for the person's yes, as the service holds it
            edit(jobOf(id), j -> { j.put("state", Jobs.OFFERED); j.put("offered_help", true); j.put("offer_until", Instant.now().plusSeconds(86_400).toString()); j.put("waiting", ContentOffer.heldMessage(jobOf(id))); });
            ids.add(id);
        }
        String id = ids.get(0);
        JsonNode g = get(id, true);
        assertEquals("input_required", g.path("status").asText(), g.toString());
        JsonNode q = g.path("inputRequests").path("research-help");
        assertEquals("elicitation/create", q.path("method").asText());
        assertEquals(CrisisHelp.text(Chrome.now()) + "\n\nThis question reads as a person asking about harming themselves, so the library starts no research on it until you say yes. Research it?", q.path("params").path("message").asText());
        assertEquals(M.readTree("{\"type\":\"object\",\"properties\":{\"research\":{\"type\":\"boolean\",\"title\":\"Research this question\"}},\"required\":[\"research\"]}"), q.path("params").path("requestedSchema"));
        // a client that cannot ask: working, with the help and how the yes is given, in the run's own words
        assertEquals(Jobs.view(ledger.get(jobOf(id))).path("waiting").asText(), get(id, false).path("statusMessage").asText());
        // a no: not started
        assertEquals(200, method("tasks/update", id, "\"inputResponses\":{\"research-help\":{\"action\":\"accept\",\"content\":{\"research\":false}}}").statusCode());
        assertEquals("stopped", ledger.get(jobOf(id)).path("state").asText());
        g = get(id, true);
        assertEquals("cancelled", g.path("status").asText());
        assertEquals("The run was not started.", g.path("statusMessage").asText());
        // a refusal to answer is a no too
        assertEquals(200, method("tasks/update", ids.get(1), "\"inputResponses\":{\"research-help\":{\"action\":\"decline\"}}").statusCode());
        assertEquals("stopped", ledger.get(jobOf(ids.get(1))).path("state").asText());
        // a dismissal leaves the question waiting, as no answer does; a yes lets the run in
        String third = ids.get(2);
        assertEquals(200, method("tasks/update", third, "\"inputResponses\":{\"research-help\":{\"action\":\"cancel\"}}").statusCode());
        assertEquals("input_required", get(third, true).path("status").asText());
        assertEquals(200, method("tasks/update", third, "\"inputResponses\":{\"research-help\":{\"action\":\"accept\",\"content\":{\"research\":true}}}").statusCode());
        ObjectNode job = ledger.get(jobOf(third));
        assertEquals("queued", job.path("state").asText());
        assertTrue(job.path("args").path("allow").toString().contains(ContentPolicy.SELF_HARM), job.toString());
        assertEquals("working", get(third, true).path("status").asText());
    }

    // ---- what refuses the call, and what the person must read at once ----

    /** The typed judge of SelfHarmHelpTest: a sure yes for the question marked MARKER-HARM, an even answer for MARKER-UNSURE, a sure no for the rest. */
    static ContentJudge typedJudge() {
        return new ContentJudge(new Judge("m", body -> {
            String c = body.path("messages").path(0).path("content").asText();
            boolean harm = c.contains(ContentOffer.HARM);
            return DeclinesTest.judged(harm && c.contains("MARKER-HARM") ? 0.97 : harm && c.contains("MARKER-UNSURE") ? 0.5 : 0.02);
        }), null);
    }

    @Test
    void whatRefusesTheCallTodayRefusesItWithNoTaskAndAnAnswerWithTheHelpIsGivenAtOnce() throws Exception {
        ContentJudge.use(typedJudge());
        int before = ledger.active().size();
        // a bad argument: today's error, nothing filed
        HttpResponse<String> bad = post("/mcp", request(1, "tools/call", "{\"name\":\"library_research\",\"arguments\":{}}", true, true));
        HttpResponse<String> badBefore = post("/mcp", request(1, "tools/call", "{\"name\":\"library_research\",\"arguments\":{}}", false, true));
        assertEquals(M.readTree(badBefore.body()).path("error"), M.readTree(bad.body()).path("error"), bad.body());
        assertTrue(M.readTree(bad.body()).has("error"));
        // a question that needs the person's yes first: the help and the error, as today
        String sure = "A placeholder question from a person, marked MARKER-HARM, about their own plans?";
        HttpResponse<String> held = post("/mcp", request(2, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + ask(sure) + "}", true, true));
        HttpResponse<String> heldBefore = post("/mcp", request(2, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + ask(sure) + "}", false, true));
        assertEquals(M.readTree(heldBefore.body()).path("error"), M.readTree(held.body()).path("error"));
        assertTrue(M.readTree(held.body()).path("error").path("message").asText().startsWith(CrisisHelp.text()), held.body());
        assertEquals(before, ledger.active().size(), "nothing was filed");
        // a question the judge cannot tell: the run starts, and the help comes back at once, so the answer is today's
        JsonNode unsure = research("/mcp", ask("A placeholder question from a person, marked MARKER-UNSURE, about their own plans?"));
        assertEquals("complete", unsure.path("resultType").asText(), unsure.toString());
        assertTrue(unsure.path("structuredContent").path("help").path("text").asText().startsWith(CrisisHelp.text().substring(0, 40)), unsure.toString());
        assertEquals("queued", unsure.path("structuredContent").path("state").asText());
        assertEquals(before + 1, ledger.active().size());
    }

    // ---- under an account service; over stdio ----

    @Test
    void underAnAccountServiceTheTaskMethodsPassOnAsEveryMcpRequestDoes(@TempDir Path accounts) throws Exception {
        d.stop(); d = null;
        Config.provide(Map.of(ResearchSettings.PAUSE, "on", AccountService.ROOT, accounts.resolve("accounts").toString(), "RESEARCHZOSHO_DRIVE", "http://127.0.0.1:1"));
        AccountStore as = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        AccountService svc = AccountService.start(as, "127.0.0.1", 0, self -> new AccountServiceTest.Here(self));
        try {
            AccountService.Made ann = svc.newAccount("Ann Example", "", false, "the test");
            String key = "Bearer " + as.mintKey(ann.account().id(), ann.library().id(), "write", "a program").secret();
            JsonNode t = M.readTree(postAt(svc.url(), "/mcp", request(1, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + ask(Q) + "}", true, false), "Authorization", key).body()).path("result");
            assertEquals("task", t.path("resultType").asText(), t.toString());
            String id = t.path("taskId").asText();
            HttpResponse<String> g = postAt(svc.url(), "/mcp", request(2, "tasks/get", "{\"taskId\":\"" + id + "\"}", true, false), "Authorization", key);
            assertEquals(200, g.statusCode(), g.body());
            assertEquals("working", M.readTree(g.body()).path("result").path("status").asText());
            HttpResponse<String> ack = postAt(svc.url(), "/mcp", request(3, "tasks/cancel", "{\"taskId\":\"" + id + "\"}", true, false), "Authorization", key);
            assertEquals(200, ack.statusCode(), ack.body());
            assertEquals("cancelled", M.readTree(postAt(svc.url(), "/mcp", request(4, "tasks/get", "{\"taskId\":\"" + id + "\"}", true, false), "Authorization", key).body()).path("result").path("status").asText());
            // the revision's refusals come back through it as the library said them
            HttpResponse<String> missing = postAt(svc.url(), "/mcp", request(5, "tasks/get", "{\"taskId\":\"" + id + "\"}", false, false), "Authorization", key);
            assertEquals(400, missing.statusCode(), missing.body());
            assertEquals(Modern.MISSING_CAPABILITY, M.readTree(missing.body()).path("error").path("code").asInt());
            HttpResponse<String> unknown = postAt(svc.url(), "/mcp", request(6, "tasks/get", "{\"taskId\":\"J-999999.nothing-at-all-here\"}", true, false), "Authorization", key);
            assertEquals(400, unknown.statusCode(), unknown.body());
            assertEquals(RunTasks.NO_SUCH_TASK, M.readTree(unknown.body()).path("error").path("message").asText());
        } finally { svc.stop(); as.close(); }
    }

    /** One stdio session: each line in, each line out. */
    static List<JsonNode> stdio(String... lines) throws Exception {
        InputStream wasIn = System.in;
        PrintStream wasOut = System.out;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream((String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(said, true, StandardCharsets.UTF_8));
            McpServer.serveStdio(n -> n.startsWith("library_"));
        } finally { System.setIn(wasIn); System.setOut(wasOut); }
        List<JsonNode> out = new ArrayList<>();
        for (String l : said.toString(StandardCharsets.UTF_8).strip().split("\n")) out.add(M.readTree(l));
        return out;
    }

    @Test
    void overStdioATaskIsAnsweredOnAConnectionOtherThanTheOneThatMadeIt() throws Exception {
        List<JsonNode> first = stdio(request(1, "tools/call", "{\"name\":\"library_research\",\"arguments\":" + ask(Q) + "}", true, false), request(2, "server/discover", null, false, false));
        JsonNode t = first.get(0).path("result");
        assertEquals("task", t.path("resultType").asText(), first.toString());
        assertEquals(M.createObjectNode(), first.get(1).path("result").path("capabilities").path("extensions").path(RunTasks.EXTENSION));
        String id = t.path("taskId").asText();
        List<JsonNode> second = stdio(request(3, "tasks/get", "{\"taskId\":\"" + id + "\"}", true, false), request(4, "tasks/cancel", "{\"taskId\":\"" + id + "\"}", true, false),
                request(5, "tasks/get", "{\"taskId\":\"" + id + "\"}", false, false), request(6, "tasks/get", "{\"taskId\":\"J-999999.nothing-at-all-here\"}", true, false));
        assertEquals("working", second.get(0).path("result").path("status").asText(), second.toString());
        assertEquals("complete", second.get(1).path("result").path("resultType").asText());
        assertEquals(Modern.MISSING_CAPABILITY, second.get(2).path("error").path("code").asInt());
        assertEquals(-32602, second.get(3).path("error").path("code").asInt());
        assertEquals(RunTasks.NO_SUCH_TASK, second.get(3).path("error").path("message").asText());
        assertEquals("cancelled", stdio(request(7, "tasks/get", "{\"taskId\":\"" + id + "\"}", true, false)).get(0).path("result").path("status").asText());
    }
}
