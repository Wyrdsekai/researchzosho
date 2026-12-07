package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * At the agents' address a tool reads or changes, never both (2026-12-05): library_ask there files nothing and asks no other library,
 * library_job there only reads, and library_job_stop stops a run. At /rpc, over stdio and in the chat (the protocol's own call), library_ask
 * files a question the shelves hold nothing on as an open question, as it always has: that is pinned first, before the change.
 */
class AgentFormsTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String QUESTION = "Which mills along the canal were driven by water before 1850?";

    @TempDir Path tmp;
    String homeWas;
    LibraryStore store;
    LibrarianDaemon d;
    String base;
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach void start() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.toString());
        Config.invalidate();
        store = new LibraryStore(tmp.resolve("researchzosho-library")); store.init();
        d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        base = "http://127.0.0.1:" + d.port();
    }
    @AfterEach void stop() { if (d != null) d.stop(); System.setProperty("user.home", homeWas); Config.invalidate(); }

    String frontier() throws Exception { return Files.exists(store.frontierFile()) ? Files.readString(store.frontierFile(), StandardCharsets.UTF_8) : ""; }

    JsonNode call(String path, String tool, String args) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}";
        return M.readTree(c.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body());
    }

    @Test
    void atTheRpcAddressAQuestionTheShelvesHoldNothingOnIsFiledAsItAlwaysWas() throws Exception {
        JsonNode r = call("/rpc", "library_ask", "{\"question\":\"" + QUESTION + "\",\"peers\":\"none\"}").path("result").path("structuredContent");
        assertTrue(r.path("holds_nothing").asBoolean(), r.toString());
        assertTrue(r.path("filed_as_demand").asBoolean(), r.toString());
        assertTrue(frontier().contains(QUESTION), frontier());
    }

    @Test
    void theProtocolsOwnCallTheChatsFilesItAsItAlwaysWas() throws Exception {
        ObjectNode args = M.createObjectNode().put("question", QUESTION).put("peers", "none");
        args.putObject("patron").put("did", "person").put("name", "").put("runtime", "chat");
        JsonNode r = new LibraryProtocol(store).ask(args);
        assertTrue(r.path("filed_as_demand").asBoolean(), r.toString());
        assertTrue(frontier().contains(QUESTION));
    }

    JsonNode list(String path) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        return M.readTree(c.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body()).path("result").path("tools");
    }

    static JsonNode named(JsonNode tools, String name) { for (JsonNode t : tools) if (t.path("name").asText().equals(name)) return t; throw new AssertionError(name + " is not listed"); }

    static String labels(JsonNode t) {
        JsonNode a = t.path("annotations");
        return (a.path("readOnlyHint").asBoolean() ? "R" : "w") + (a.path("destructiveHint").asBoolean() ? "D" : "-") + (a.path("idempotentHint").asBoolean() ? "I" : "-") + (a.path("openWorldHint").asBoolean() ? "O" : "-");
    }

    @Test
    void atTheAgentsAddressLibraryJobOnlyReadsAndLibraryAskFilesNothingAndBothAreLabelledSo() throws Exception {
        JsonNode agents = list("/mcp"), all = list("/rpc");
        JsonNode job = named(agents, "library_job"), ask = named(agents, "library_ask"), stop = named(agents, "library_job_stop");
        assertFalse(job.path("inputSchema").path("properties").has("op"), "no op at the agents' address");
        for (String gone : new String[]{"choice", "minutes"}) assertFalse(job.path("inputSchema").path("properties").has(gone), gone + " is only other ops'");
        assertTrue(job.path("inputSchema").path("properties").has("job_id"));
        assertEquals("R-I-", labels(job), "it reads, and reaches nothing beyond the library");
        assertEquals("Check on a run", job.path("title").asText());
        assertTrue(job.path("description").asText().contains("library_job_stop stops a run"), job.toString());
        assertFalse(ask.path("inputSchema").path("properties").has("peers"), "no other library is asked from the agents' address");
        assertEquals("R-I-", labels(ask));
        assertFalse(ask.path("description").asText().contains("filed"), ask.toString());
        assertEquals("wDI-", labels(stop));
        // at /rpc both keep their whole form
        assertTrue(named(all, "library_job").path("inputSchema").path("properties").has("op"));
        assertEquals("wDIO", labels(named(all, "library_job")));
        assertTrue(named(all, "library_ask").path("inputSchema").path("properties").has("peers"));
        assertEquals("w--O", labels(named(all, "library_ask")));
        assertEquals("wDI-", labels(named(all, "library_job_stop")), "the seventh tool is at every address");
    }

    @Test
    void atTheAgentsAddressAQuestionTheShelvesHoldNothingOnIsAnsweredAndNotFiled() throws Exception {
        JsonNode r = call("/mcp", "library_ask", "{\"question\":\"" + QUESTION + "\",\"peers\":\"all\"}").path("result").path("structuredContent");
        assertTrue(r.path("holds_nothing").asBoolean(), r.toString());
        assertFalse(r.has("filed_as_demand"), r.toString());
        assertFalse(r.has("peers"), "no other library was asked, whatever the call said");
        assertFalse(frontier().contains(QUESTION), "nothing was filed: " + frontier());
        // asked again there: still nothing
        call("/mcp", "library_ask", "{\"question\":\"" + QUESTION + "\"}");
        assertFalse(frontier().contains(QUESTION));
        assertTrue(frontier().lines().noneMatch(l -> l.startsWith("- ")), "the file holds no open question at all (its heading alone): " + frontier());
        // and the same question at /rpc is filed, as before
        assertTrue(call("/rpc", "library_ask", "{\"question\":\"" + QUESTION + "\",\"peers\":\"none\"}").path("result").path("structuredContent").path("filed_as_demand").asBoolean());
    }

    @Test
    void atTheAgentsAddressAnOpOtherThanReadIsRefusedNamingTheToolForIt() throws Exception {
        JsonNode stop = call("/mcp", "library_job", "{\"op\":\"stop\",\"job_id\":\"J-0001\"}").path("error");
        assertEquals(-32003, stop.path("code").asInt(), stop.toString());
        assertEquals("At this address library_job only reads a run. To stop one, call library_job_stop with its job_id.", stop.path("message").asText());
        assertEquals("library_job_stop", stop.path("data").path("use").asText());
        JsonNode pause = call("/mcp", "library_job", "{\"op\":\"pause\"}").path("error");
        assertEquals("At this address library_job only reads a run; op=pause is library_job's at /rpc on the same address, with every other tool.", pause.path("message").asText());
        assertEquals("/rpc", pause.path("data").path("every_tool_at").asText());
        assertFalse(call("/mcp", "library_job", "{\"op\":\"read\"}").has("error"), "read is the form it has");
        assertFalse(call("/mcp", "library_job", "{}").has("error"));
        assertFalse(Files.exists(Config.userConfigPath()) && Files.readString(Config.userConfigPath()).contains("PAUSE"), "the refused pause changed nothing");
    }

    @Test
    void libraryJobStopStopsAQueuedRunAtEitherAddressAndAStoppedRunIsLeftAsItIs() throws Exception {
        assertFalse(call("/rpc", "library_job", "{\"op\":\"pause\"}").has("error"));   // the runner holds: a run filed now waits, queued
        Jobs jobs = new Jobs(store, j -> { throw new IllegalStateException("the test's runner runs nothing"); });
        for (String path : new String[]{"/mcp", "/rpc"}) {
            String id = jobs.submit("research", "did:key:zSomeone", M.createObjectNode().put("question", "When was the lock at the third basin built?"));
            JsonNode stopped = call(path, "library_job_stop", "{\"job_id\":\"" + id + "\"}").path("result").path("structuredContent");
            assertEquals(id, stopped.path("job_id").asText(), stopped.toString());
            assertEquals("stopped", stopped.path("state").asText(), path + ": " + stopped);
            JsonNode again = call(path, "library_job_stop", "{\"job_id\":\"" + id + "\"}").path("error");
            assertEquals("invalid_args", again.path("data").path("code").asText(), again.toString());
            assertTrue(again.path("message").asText().contains("is not queued or running"), again.toString());
            assertEquals("stopped", call(path.equals("/mcp") ? "/mcp" : "/rpc", "library_job", "{\"job_id\":\"" + id + "\"}").path("result").path("structuredContent").path("job").path("state").asText(), "stopped, and left so");
        }
    }
}
