package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.mcp.McpServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The agents' address (2026-12-05): {@code POST /mcp} is the library's MCP server as {@code /rpc} is, listing and taking only the tools
 * made for assistants, the seven of {@link AgentTools#UNSET} in their order unless {@code mcp_agent_tools} names others. A call there of
 * another tool is refused as the free door refuses one, saying it is at /rpc; a name that is no tool is answered as at /rpc; everything
 * else (the greeting, the resources, a notification, GET) is as at /rpc, and a caller /rpc refuses is refused at /mcp the same way, a
 * library of one's own and one under an account service, a caller with no account included. /rpc keeps every tool.
 */
class AgentDoorTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String PERSON = "\"patron\":{\"did\":\"person\",\"name\":\"\",\"runtime\":\"cli\"}";

    @TempDir Path home;
    String realHome;

    // settings are written to the config file under user.home: a scratch one here, never the developer's
    @BeforeEach void scratchHome() { realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate(); }
    @AfterEach void restore() { Config.provide(Map.of()); System.setProperty("user.home", realHome); Config.invalidate(); }

    static String rpc(int id, String method, String params) { return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\"" + (params == null ? "" : ",\"params\":" + params) + "}"; }

    static HttpResponse<String> post(HttpClient c, String base, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return c.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static List<String> names(JsonNode envelope) {
        List<String> out = new ArrayList<>();
        for (JsonNode t : envelope.path("result").path("tools")) out.add(t.path("name").asText());
        return out;
    }

    static JsonNode whole(String name) { for (JsonNode t : McpServer.allTools()) if (t.path("name").asText().equals(name)) return t; throw new AssertionError(name); }

    record Library(LibrarianDaemon d, String base, LibraryStore store) { }

    Library library() throws Exception {
        LibraryStore store = new LibraryStore(home.resolve("lib")); store.init();
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        return new Library(d, "http://127.0.0.1:" + d.port(), store);
    }

    static HttpClient client() { return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(); }

    @Test
    void theAgentsAddressListsTheSixInTheirOrderAndTheRpcAddressListsEveryTool() throws Exception {
        Library l = library();
        HttpClient c = client();
        try {
            JsonNode mcp = M.readTree(post(c, l.base(), "/mcp", rpc(1, "tools/list", null)).body());
            assertEquals(List.of("library_quick", "library_verify", "library_research", "library_job", "library_job_stop", "library_get", "library_ask"), names(mcp), mcp.toString());
            for (JsonNode t : mcp.path("result").path("tools")) assertEquals(McpServer.agentsForm((ObjectNode) whole(t.path("name").asText())), t, "each as the agents' address describes it, its title and labels with it");
            JsonNode all = M.readTree(post(c, l.base(), "/rpc", rpc(1, "tools/list", null)).body());
            assertEquals(new ArrayList<>(McpServer.toolNames()), names(all), "/rpc lists every tool, in the server's order");
            assertEquals(73, names(all).size());
        } finally { l.d().stop(); }
    }

    @Test
    void aToolOfTheServerOutsideTheListIsRefusedAndSaidToBeAtRpcAndANameThatIsNoToolIsAnsweredAsThere() throws Exception {
        Library l = library();
        HttpClient c = client();
        try {
            JsonNode refused = M.readTree(post(c, l.base(), "/mcp", rpc(2, "tools/call", "{\"name\":\"library_status\",\"arguments\":{}}")).body());
            JsonNode e = refused.path("error");
            assertEquals(-32003, e.path("code").asInt(), refused.toString());
            assertEquals("This address is for assistants and offers library_quick, library_verify, library_research, library_job, library_job_stop, library_get, library_ask. library_status is at /rpc on the same address, with every other tool.", e.path("message").asText());
            assertEquals("forbidden", e.path("data").path("code").asText());
            assertEquals("/rpc", e.path("data").path("every_tool_at").asText());
            assertEquals(2, refused.path("id").asInt());
            // the same call at /rpc is served
            JsonNode served = M.readTree(post(c, l.base(), "/rpc", rpc(2, "tools/call", "{\"name\":\"library_status\",\"arguments\":{}}")).body());
            assertFalse(served.has("error"), served.toString());
            assertEquals(l.store().identity().id(), served.path("result").path("structuredContent").path("library_id").asText());
            // a name that is no tool: as /rpc answers it, word for word
            String none = rpc(3, "tools/call", "{\"name\":\"library_nothing\",\"arguments\":{}}");
            JsonNode atMcp = M.readTree(post(c, l.base(), "/mcp", none).body()), atRpc = M.readTree(post(c, l.base(), "/rpc", none).body());
            assertEquals(atRpc, atMcp);
            assertEquals(-32601, atMcp.path("error").path("code").asInt(), atMcp.toString());
            // a tool of the list is taken: the jobs, read as at /rpc
            JsonNode jobs = M.readTree(post(c, l.base(), "/mcp", rpc(4, "tools/call", "{\"name\":\"library_job\",\"arguments\":{}}")).body());
            assertFalse(jobs.has("error"), jobs.toString());
            assertTrue(jobs.path("result").path("structuredContent").has("active"), jobs.toString());
            assertEquals(M.readTree(post(c, l.base(), "/rpc", rpc(4, "tools/call", "{\"name\":\"library_job\",\"arguments\":{}}")).body()).path("result").path("structuredContent").path("active"),
                    jobs.path("result").path("structuredContent").path("active"));
        } finally { l.d().stop(); }
    }

    @Test
    void everythingButTheListIsAsAtRpc() throws Exception {
        Library l = library();
        HttpClient c = client();
        try {
            for (String m : List.of("initialize", "ping", "resources/templates/list", "resources/list", "no/such")) {
                JsonNode a = M.readTree(post(c, l.base(), "/mcp", rpc(5, m, "{}")).body()), b = M.readTree(post(c, l.base(), "/rpc", rpc(5, m, "{}")).body());
                assertEquals(b, a, m);
            }
            HttpResponse<String> note = post(c, l.base(), "/mcp", "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"library_status\"}}");
            assertEquals(202, note.statusCode(), "a notification is taken and answered with nothing, as at /rpc");
            HttpResponse<String> get = c.send(HttpRequest.newBuilder(URI.create(l.base() + "/mcp")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, get.statusCode());
            assertEquals("POST", get.headers().firstValue("Allow").orElse(""));
        } finally { l.d().stop(); }
    }

    @Test
    void aCallerRpcRefusesIsRefusedAtMcpTheSameWay() throws Exception {
        Library l = library();
        HttpClient c = client();
        try {
            String list = rpc(1, "tools/list", null), call = rpc(2, "tools/call", "{\"name\":\"library_job\",\"arguments\":{}}");
            for (String body : List.of(list, call)) {
                // a token that matches nobody
                HttpResponse<String> a = post(c, l.base(), "/rpc", body, "Authorization", "Bearer not-a-token"), b = post(c, l.base(), "/mcp", body, "Authorization", "Bearer not-a-token");
                assertEquals(403, a.statusCode(), a.body());
                assertEquals(a.statusCode(), b.statusCode());
                assertEquals(a.body(), b.body());
                // a key of the library's own that matches none it made
                a = post(c, l.base(), "/rpc", body, "Authorization", "Bearer " + ApiKeys.PREFIX + "nothing"); b = post(c, l.base(), "/mcp", body, "Authorization", "Bearer " + ApiKeys.PREFIX + "nothing");
                assertEquals(403, a.statusCode(), a.body());
                assertEquals(a.body(), b.body());
            }
            // a did asserted with no token, in the call's arguments
            String asserted = rpc(3, "tools/call", "{\"name\":\"library_job\",\"arguments\":{\"patron\":{\"did\":\"did:key:zSomeone\"}}}");
            HttpResponse<String> a = post(c, l.base(), "/rpc", asserted), b = post(c, l.base(), "/mcp", asserted);
            assertEquals(403, a.statusCode(), a.body());
            assertEquals(a.body(), b.body());
            // a library whose readers are listed: an anonymous caller is refused the call at both, in the same words
            Patrons.setDefault(l.store(), Patrons.Level.deny);
            a = post(c, l.base(), "/rpc", call); b = post(c, l.base(), "/mcp", call);
            JsonNode ea = M.readTree(a.body()).path("error"), eb = M.readTree(b.body()).path("error");
            assertEquals("forbidden", ea.path("data").path("code").asText(), a.body());
            assertEquals(ea, eb);
            // and a reader with a token is let in at both
            Patrons.set(l.store(), "did:key:zReader", "A reader", Patrons.Level.read);
            String token = Patrons.issueToken(l.store(), "did:key:zReader");
            JsonNode okRpc = M.readTree(post(c, l.base(), "/rpc", call, "Authorization", "Bearer " + token).body()), okMcp = M.readTree(post(c, l.base(), "/mcp", call, "Authorization", "Bearer " + token).body());
            assertFalse(okRpc.has("error"), okRpc.toString());
            assertFalse(okMcp.has("error"), okMcp.toString());
        } finally { l.d().stop(); }
    }

    @Test
    void theSettingNamesTheToolsInTheirOrderAndANameThatIsNoToolIsSaid() throws Exception {
        Library l = library();
        HttpClient c = client();
        try {
            Config.provide(Map.of(AgentTools.SETTING, "library_status, library_quick"));
            assertEquals(List.of("library_status", "library_quick"), names(M.readTree(post(c, l.base(), "/mcp", rpc(1, "tools/list", null)).body())), "read live, in the setting's order");
            assertEquals("", AgentTools.saidNow());
            Config.provide(Map.of(AgentTools.SETTING, "library_status library_nothing,library_status"));
            assertEquals(List.of("library_status"), names(M.readTree(post(c, l.base(), "/mcp", rpc(1, "tools/list", null)).body())), "a name that is no tool is left out, a name twice listed once");
            assertEquals("mcp_agent_tools names library_nothing, which is no tool: /mcp leaves it out.", AgentTools.saidNow());
            Config.provide(Map.of(AgentTools.SETTING, "nothing, nowhere"));
            assertEquals(AgentTools.UNSET, names(M.readTree(post(c, l.base(), "/mcp", rpc(1, "tools/list", null)).body())), "a value that names no tool holds the default list");
            assertEquals("mcp_agent_tools names no tool (nothing, nowhere): /mcp shows the tools it shows when it is unset.", AgentTools.saidNow());
            Config.provide(Map.of());
            assertEquals(AgentTools.UNSET, names(M.readTree(post(c, l.base(), "/mcp", rpc(1, "tools/list", null)).body())));
            assertEquals("for an assistant: http://127.0.0.1:4649/mcp, with 7 tools (library_quick, library_verify, library_research, library_job, library_job_stop, library_get, library_ask); every tool is at http://127.0.0.1:4649/rpc",
                    AgentTools.statusLine("http://127.0.0.1:4649/"));
        } finally { l.d().stop(); }
    }

    @Test
    void settingsSetRefusesAnEmptyListAndSaysANameThatIsNoTool() throws Exception {
        LibraryStore store = new LibraryStore(home.resolve("lib")); store.init();
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode set = p.settings((ObjectNode) M.readTree("{\"op\":\"set\",\"name\":\"mcp_agent_tools\",\"value\":\"library_quick, library_nope\"," + PERSON + "}"));
        assertEquals("mcp_agent_tools is set. mcp_agent_tools names library_nope, which is no tool: /mcp leaves it out.", set.path("note").asText());
        assertEquals("library_quick, library_nope", Config.get(AgentTools.SETTING));
        assertEquals(List.of("library_quick"), AgentTools.tools());
        ObjectNode fine = p.settings((ObjectNode) M.readTree("{\"op\":\"set\",\"name\":\"mcp_agent_tools\",\"value\":\"library_quick,library_research\"," + PERSON + "}"));
        assertEquals("mcp_agent_tools is set.", fine.path("note").asText(), "nothing more to say when every name is a tool");
        for (String empty : List.of(",", " , ;", "nothing")) {
            ProtocolError e = assertThrows(ProtocolError.class, () -> p.settings((ObjectNode) M.readTree("{\"op\":\"set\",\"name\":\"mcp_agent_tools\",\"value\":" + M.writeValueAsString(empty) + "," + PERSON + "}")), empty);
            assertEquals("invalid_args", e.code);
            assertTrue(e.getMessage().startsWith("mcp_agent_tools names"), e.getMessage());
        }
        assertEquals(List.of("library_quick", "library_research"), AgentTools.tools(), "a refused value changes nothing");
        p.settings((ObjectNode) M.readTree("{\"op\":\"unset\",\"name\":\"mcp_agent_tools\"," + PERSON + "}"));
        assertEquals(AgentTools.UNSET, AgentTools.tools());
    }

    @Test
    void aCallerWithNoAccountAtMcpHasTheToolsThatAreBothFreeAndTheAgents(@TempDir Path tmp) throws Exception {
        FreeReaderDoorTest.Daemon l = FreeReaderDoorTest.daemon(tmp);
        HttpClient c = client();
        Config.provide(Map.of(AgentTools.SETTING, "library_quick, library_research"));
        try {
            String free = l.free(List.of("library_quick", "library_verify"));
            JsonNode list = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", rpc(1, "tools/list", null)), free).body());
            assertEquals(List.of("library_quick"), names(list), list.toString());
            JsonNode atRpc = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", rpc(1, "tools/list", null)), free).body());
            assertEquals(List.of("library_quick", "library_verify"), names(atRpc), "/rpc as before");
            // free, but not the agents': said to be at /rpc
            JsonNode verify = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", rpc(2, "tools/call", "{\"name\":\"library_verify\",\"arguments\":{}}")), free).body()).path("error");
            assertEquals(-32003, verify.path("code").asInt(), verify.toString());
            assertTrue(verify.path("message").asText().contains("library_verify is at /rpc"), verify.toString());
            // the agents', but not free: the free door's own sentence, as at /rpc
            String research = rpc(3, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"x\"}}");
            JsonNode atMcp = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", research), free).body());
            JsonNode atRpcToo = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", research), free).body());
            assertEquals(atRpcToo, atMcp);
            assertTrue(atMcp.path("error").path("message").asText().startsWith("That needs an account."), atMcp.toString());
            // anything but the four methods is refused with that sentence too
            JsonNode resources = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", rpc(4, "resources/list", "{}")), free).body());
            assertTrue(resources.path("error").path("message").asText().startsWith("That needs an account."), resources.toString());
        } finally { l.d().stop(); }
    }

    @Test
    void underAnAccountServiceAMachineToolNamedInTheSettingIsStillLeftOut(@TempDir Path tmp) throws Exception {
        FreeReaderDoorTest.Daemon l = FreeReaderDoorTest.daemon(tmp);
        HttpClient c = client();
        Config.provide(Map.of(AgentTools.SETTING, "library_models, library_quick"));
        try {
            String keeper = l.as(Statement.KEEPER);
            JsonNode list = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", rpc(1, "tools/list", null)), keeper).body());
            assertEquals(List.of("library_quick"), names(list), "the machine's tools stay out of a hosted library's list, whatever the setting names");
            JsonNode models = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", rpc(2, "tools/call", "{\"name\":\"library_models\",\"arguments\":{}}")), keeper).body());
            JsonNode modelsAtRpc = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", rpc(2, "tools/call", "{\"name\":\"library_models\",\"arguments\":{}}")), keeper).body());
            assertEquals(modelsAtRpc, models, "refused as /rpc refuses it");
            assertEquals(-32601, models.path("error").path("code").asInt(), models.toString());
            // and with no statement, /mcp is refused before anything is read, as /rpc is
            HttpResponse<String> none = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", rpc(3, "tools/list", null)), null);
            assertEquals(403, none.statusCode());
            assertTrue(none.body().contains(VouchedEveryRouteTest.NONE), none.body());
        } finally { l.d().stop(); }
    }
}
