package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.mcp.Modern;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A caller's own key over the library's own routes: the standard header Idempotency-Key on POST /v1/research, read there alone; the
 * argument idempotency_key over MCP, in a plain answer and in a task. A second ask with a key and the first ask's words is answered
 * before the model is asked anything, so a retry is answered while the model's address is closed; one with other words is refused on
 * every road (since 0.8.8, decided 2026-12-10).
 */
class RunKeysHttpTest {
    static final ObjectMapper M = new ObjectMapper();

    @TempDir Path tmp;
    String homeWas;
    LibraryStore store;
    LibrarianDaemon d;
    HttpServer model;
    String base;
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach void start() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Config.invalidate();
        Config.provide(Map.of(ResearchSettings.PAUSE, "on"));   // the runner holds: a run filed here waits, and nothing more is asked of the model
        ContentJudge.use(new ContentJudge(null, m -> "no"));
        // a model server that answers the library's look at it; closed later, as a model that went away
        model = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        model.createContext("/", x -> { x.getRequestBody().readAllBytes(); byte[] out = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"no\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8); x.getResponseHeaders().set("Content-Type", "application/json"); x.sendResponseHeaders(200, out.length); x.getResponseBody().write(out); x.close(); });
        model.start();
        String drive = "http://127.0.0.1:" + model.getAddress().getPort();
        Config.set("RESEARCHZOSHO_DRIVE", drive); Config.set("RESEARCHZOSHO_MODEL", "stand-in");
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        Patrons.setDefault(store, Patrons.Level.write);
        d = LibrarianDaemon.start(store, "127.0.0.1", 0, drive, "stand-in", -1);
        base = "http://127.0.0.1:" + d.port();
    }

    @AfterEach void stop() throws Exception {
        if (d != null) d.stop();
        if (model != null) model.stop(0);
        ContentJudge.use(null);
        Config.provide(Map.of());
        Config.set("RESEARCHZOSHO_DRIVE", ""); Config.set("RESEARCHZOSHO_MODEL", "");
        System.setProperty("user.home", homeWas);
        Config.invalidate();
    }

    HttpResponse<String> post(String path, String body, String key) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) b.header(RunKeys.HEADER, key);
        return c.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
    static String ask(String question) throws Exception { return M.writeValueAsString(M.createObjectNode().put("question", question)); }

    @Test
    void theHeaderOnTheResearchRouteIsTheKeyAndARetryIsAnsweredWhileTheModelIsAway() throws Exception {
        HttpResponse<String> first = post("/v1/research", ask("When was the swing bridge over the dock last turned?"), "\"order-5521\"");
        assertEquals(200, first.statusCode(), first.body());
        String id = M.readTree(first.body()).path("job_id").asText();
        assertTrue(id.startsWith("J-"), first.body());
        HttpResponse<String> again = post("/v1/research", ask("When was the swing bridge over the dock last turned?"), "order-5521");
        assertEquals(200, again.statusCode(), again.body());
        JsonNode a = M.readTree(again.body());
        assertEquals(id, a.path("job_id").asText());
        assertTrue(a.path("already_filed").asBoolean(false), again.body());
        assertEquals("queued", a.path("state").asText());
        assertTrue(a.has("queued_ahead") && a.has("workers"), "the same shape as the first answer's line: " + again.body());
        assertEquals("order-5521", new Jobs(store, j -> "read only").get(id).path("args").path(RunKeys.ARG).asText(), "the key, kept with the run");
        // the header and the argument are one key: the argument alone finds the run too
        JsonNode byArg = M.readTree(post("/v1/research", "{\"question\":\"When was the swing bridge over the dock last turned?\",\"idempotency_key\":\"order-5521\"}", null).body());
        assertEquals(id, byArg.path("job_id").asText());

        // the model goes away: a retry with the key is answered all the same; a new ask is refused, as before
        model.stop(0); model = null;
        HttpResponse<String> retry = post("/v1/research", ask("When was the swing bridge over the dock last turned?"), "order-5521");
        assertEquals(200, retry.statusCode(), retry.body());
        assertEquals(id, M.readTree(retry.body()).path("job_id").asText());
        assertTrue(M.readTree(retry.body()).path("already_filed").asBoolean(false));
        HttpResponse<String> fresh = post("/v1/research", ask("When was the swing bridge over the dock last turned?"), "order-5522");
        assertEquals(503, fresh.statusCode(), "a new key is a new ask, which needs the model: " + fresh.body());
    }

    @Test
    void aUsedKeyWithOtherWordsIsRefusedByTheHeaderByTheArgumentAndByBothAndNothingIsFiled() throws Exception {
        String id = M.readTree(post("/v1/research", ask("When was the swing bridge over the dock last turned?"), "order-6100").body()).path("job_id").asText();
        assertTrue(id.startsWith("J-"), id);
        String other = "{\"question\":\"Who built the swing bridge over the dock?\",\"idempotency_key\":\"order-6100\"}";
        Map<String, HttpResponse<String>> roads = Map.of("the header", post("/v1/research", ask("Who built the swing bridge over the dock?"), "order-6100"),
                "the argument", post("/v1/research", other, null), "both", post("/v1/research", other, "\"order-6100\""));
        roads.forEach((road, r) -> {
            assertEquals(400, r.statusCode(), road + ": " + r.body());
            JsonNode e = assertDoesNotThrow(() -> M.readTree(r.body())).path("error");
            assertEquals("invalid_args", e.path("code").asText(), road);
            assertEquals("This key was used for another ask. Send a new key for a new ask.", e.path("message").asText(), road);
        });
        assertEquals(1, new Jobs(store, j -> "read only").active().size(), "nothing was filed for a refused ask");
        JsonNode same = M.readTree(post("/v1/research", ask("When was the swing bridge over the dock last turned?"), "order-6100").body());
        assertEquals(id, same.path("job_id").asText(), "the first ask's words are still the first run");
        assertTrue(same.path("already_filed").asBoolean(false));
    }

    @Test
    void aKeyThatIsNoKeyOrTwoKeysAreRefusedAndTheHeaderIsReadOnTheResearchRouteAlone() throws Exception {
        HttpResponse<String> two = post("/v1/research", "{\"question\":\"When was the swing bridge over the dock last turned?\",\"idempotency_key\":\"one\"}", "other");
        assertEquals(400, two.statusCode(), two.body());
        assertEquals("invalid_args", M.readTree(two.body()).path("error").path("code").asText());
        assertEquals(RunKeys.TWO_KEYS, M.readTree(two.body()).path("error").path("message").asText());
        HttpResponse<String> tooLong = post("/v1/research", ask("When was the swing bridge over the dock last turned?"), "k".repeat(RunKeys.MOST + 1));
        assertEquals(400, tooLong.statusCode(), tooLong.body());
        assertEquals(RunKeys.BAD_KEY, M.readTree(tooLong.body()).path("error").path("message").asText());
        // any other route leaves the header as it leaves any header it does not read
        HttpResponse<String> status = c.send(HttpRequest.newBuilder(URI.create(base + "/v1/status")).header(RunKeys.HEADER, "k".repeat(RunKeys.MOST + 1)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, status.statusCode(), status.body());
        HttpResponse<String> help = post("/v1/help", "{}", "k".repeat(RunKeys.MOST + 1));
        assertEquals(200, help.statusCode(), help.body());
        assertEquals(0, new Jobs(store, j -> "read only").active().size(), "nothing was filed");
    }

    @Test
    void overMcpTheArgumentIsTheKeyInAPlainAnswerAndInATask() throws Exception {
        String plain = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"library_research\",\"arguments\":{\"question\":\"%s\",\"idempotency_key\":\"mcp-77\"}}}";
        JsonNode first = M.readTree(post("/rpc", plain.formatted("Who drove the last horse tram on the quay?"), null).body()).path("result").path("structuredContent");
        String id = first.path("job_id").asText();
        assertTrue(id.startsWith("J-"), first.toString());
        JsonNode again = M.readTree(post("/rpc", plain.formatted("Who drove the last horse tram on the quay?"), null).body()).path("result").path("structuredContent");
        assertEquals(id, again.path("job_id").asText());
        assertTrue(again.path("already_filed").asBoolean(false), again.toString());
        // other words with the key: refused, as invalid_args
        JsonNode refused = M.readTree(post("/rpc", plain.formatted("the horse tram, asked again"), null).body());
        assertOtherAsk(refused);
        // the tool says what the key does
        JsonNode list = M.readTree(post("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}", null).body());
        boolean said = false;
        for (JsonNode t : list.path("result").path("tools")) if (t.path("name").asText().equals("library_research")) said = t.path("inputSchema").path("properties").has("idempotency_key");
        assertTrue(said, "library_research lists idempotency_key");

        // as a task: the same key is the same task, said as the same ask is said
        String task = McpTasksTest.request(3, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"Who kept the tide gauge on the pier?\",\"idempotency_key\":\"task-9\"}}", true, false);
        JsonNode t1 = M.readTree(tasked(task).body()).path("result");
        assertEquals("task", t1.path("resultType").asText(), t1.toString());
        String taskId = t1.path("taskId").asText();
        String task2 = McpTasksTest.request(4, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"Who kept the tide gauge on the pier?\",\"idempotency_key\":\"task-9\"}}", true, false);
        JsonNode t2 = M.readTree(tasked(task2).body()).path("result");
        assertEquals(taskId, t2.path("taskId").asText(), t2.toString());
        String job = taskId.substring(0, taskId.indexOf('.'));
        assertEquals("This ask is already a run: " + job + ". Waiting to start.", t2.path("statusMessage").asText());
        assertNotEquals(id, job);
        assertFalse(t1.path("statusMessage").asText().contains("already"));
        // as a task, other words with the key: refused as the plain call is, and no task is made
        String task3 = McpTasksTest.request(5, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"the tide gauge, again\",\"idempotency_key\":\"task-9\"}}", true, false);
        assertOtherAsk(M.readTree(tasked(task3).body()));
        assertEquals(2, new Jobs(store, j -> "read only").active().size(), "one run for each key, nothing for the refused asks");
    }

    /** A JSON-RPC answer that is the refusal of a used key with other words. */
    static void assertOtherAsk(JsonNode answer) {
        assertFalse(answer.has("result"), answer.toString());
        assertEquals(-32602, answer.path("error").path("code").asInt(), answer.toString());
        assertEquals("invalid_args", answer.path("error").path("data").path("code").asText(), answer.toString());
        assertEquals("This key was used for another ask. Send a new key for a new ask.", answer.path("error").path("message").asText());
    }

    /** A request of the revision of 2026-07-28 at /mcp, with the headers it asks for. */
    HttpResponse<String> tasked(String body) throws Exception {
        JsonNode j = M.readTree(body);
        return c.send(HttpRequest.newBuilder(URI.create(base + "/mcp")).header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .header(Modern.HEADER_VERSION, Modern.VERSION).header(Modern.HEADER_METHOD, j.path("method").asText()).header(Modern.HEADER_NAME, j.path("params").path("name").asText())
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
