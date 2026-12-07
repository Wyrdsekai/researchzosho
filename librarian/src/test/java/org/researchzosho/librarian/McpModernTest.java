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
import org.researchzosho.mcp.Modern;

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
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MCP revision of 2026-07-28 beside the earlier ones (2026-12-05), at both MCP addresses and over stdio. A request that names the
 * revision in its {@code _meta} is served by that revision's rules: no greeting, its {@code _meta} whole or 400 with -32602, its headers
 * saying what its body says or 400 with HeaderMismatch, a revision not served refused with the ones that are, server/discover, every
 * result complete and naming the server, the lists with how long they may be kept, a method the server does not have (ping among them)
 * 404. A greeting of an earlier revision is answered with that revision when it is one served. A request a page of another site sends
 * (its Origin not the library's own address) is refused with 403 at either address, in any revision; one with no Origin is served.
 */
class McpModernTest {
    static final ObjectMapper M = new ObjectMapper();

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
    @AfterEach void stop() { if (d != null) d.stop(); Proxy.OVERRIDE = null; System.setProperty("user.home", homeWas); Config.invalidate(); }

    /** A request of the revision: its params with the _meta every request carries. */
    static String request(Object id, String method, String params) throws Exception {
        ObjectNode p = params == null ? M.createObjectNode() : (ObjectNode) M.readTree(params);
        ObjectNode meta = p.putObject("_meta");
        meta.put(Modern.PROTOCOL, Modern.VERSION);
        meta.putObject(Modern.CLIENT_CAPABILITIES);
        meta.putObject("io.modelcontextprotocol/clientInfo").put("name", "a-client").put("version", "1.0");
        ObjectNode r = M.createObjectNode();
        r.put("jsonrpc", "2.0");
        if (id != null) r.set("id", M.valueToTree(id));
        r.put("method", method);
        r.set("params", p);
        return M.writeValueAsString(r);
    }

    /** The headers such a client sends with it: the version, the method, the name of a tool called; {@code more} as name, value pairs after them (a null value leaves one out). */
    HttpResponse<String> post(String path, String body, String... more) throws Exception {
        JsonNode j = M.readTree(body);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream");
        Map<String, String> h = new LinkedHashMap<>();
        h.put(Modern.HEADER_VERSION, j.path("params").path("_meta").path(Modern.PROTOCOL).asText(Modern.VERSION));
        h.put(Modern.HEADER_METHOD, j.path("method").asText());
        if (j.path("method").asText().equals("tools/call")) h.put(Modern.HEADER_NAME, j.path("params").path("name").asText());
        for (int i = 0; i + 1 < more.length; i += 2) h.put(more[i], more[i + 1]);
        h.forEach((k, v) -> { if (v != null) b.header(k, v); });
        return c.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static List<String> fields(JsonNode n) { List<String> out = new ArrayList<>(); n.fieldNames().forEachRemaining(out::add); return out; }

    static List<String> names(JsonNode env) { List<String> out = new ArrayList<>(); for (JsonNode t : env.path("result").path("tools")) out.add(t.path("name").asText()); return out; }

    @Test
    void discoverListAndCallAreServedCompleteNamedAndWithTheirCachingHints() throws Exception {
        for (String path : List.of("/mcp", "/rpc")) {
            HttpResponse<String> r = post(path, request(1, "server/discover", null));
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
            JsonNode res = M.readTree(r.body()).path("result");
            assertEquals(Modern.SUPPORTED, M.convertValue(res.path("supportedVersions"), List.class));
            assertEquals(Modern.VERSION, res.path("supportedVersions").get(0).asText(), "the revision of 2026-07-28 first");
            assertTrue(res.path("capabilities").path("tools").isObject(), res.toString());
            assertEquals(List.of("tools", "resources", "extensions"), List.copyOf(fields(res.path("capabilities"))), "tools, and since 2026-12-05 the skill's file as a resource and the two extensions (McpTasksTest, McpSkillsTest)");
            assertEquals("complete", res.path("resultType").asText());
            assertEquals("public", res.path("cacheScope").asText(), "the same for every caller");
            assertTrue(res.path("ttlMs").asLong() > 0);
            assertEquals(McpServer.SERVER_NAME, res.path("_meta").path(Modern.SERVER_INFO).path("name").asText());
            assertFalse(r.headers().firstValue("Mcp-Session-Id").isPresent(), "no session is minted");

            JsonNode list = M.readTree(post(path, request(2, "tools/list", null)).body());
            assertEquals("complete", list.path("result").path("resultType").asText());
            assertEquals("private", list.path("result").path("cacheScope").asText(), "the list differs by who asks: kept for this caller alone");
            assertEquals(Modern.LIST_TTL_MS, list.path("result").path("ttlMs").asLong());
            assertEquals(McpServer.SERVER_VERSION, list.path("result").path("_meta").path(Modern.SERVER_INFO).path("version").asText());
            JsonNode legacy = M.readTree(c.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}")).build(), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals(legacy.path("result").path("tools"), list.path("result").path("tools"), path + ": the same tools as an earlier revision's client is listed");

            JsonNode called = M.readTree(post(path, request("three", "tools/call", "{\"name\":\"library_job\",\"arguments\":{}}")).body());
            assertEquals("three", called.path("id").asText());
            assertEquals("complete", called.path("result").path("resultType").asText(), called.toString());
            assertTrue(called.path("result").path("structuredContent").has("active"), called.toString());
            assertEquals("text", called.path("result").path("content").get(0).path("type").asText());
            assertEquals(McpServer.SERVER_NAME, called.path("result").path("_meta").path(Modern.SERVER_INFO).path("name").asText());
        }
    }

    @Test
    void aRequestWithoutItsMetaOrWithHeadersThatDisagreeIsRefusedWith400() throws Exception {
        // the version in the header names the revision, the body names none: malformed
        HttpResponse<String> none = post("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}", Modern.HEADER_VERSION, Modern.VERSION);
        assertEquals(400, none.statusCode(), none.body());
        assertEquals(-32602, M.readTree(none.body()).path("error").path("code").asInt());
        String noCaps = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"" + Modern.PROTOCOL + "\":\"" + Modern.VERSION + "\"}}}";
        HttpResponse<String> caps = post("/mcp", noCaps);
        assertEquals(400, caps.statusCode()); assertEquals(-32602, M.readTree(caps.body()).path("error").path("code").asInt());
        assertTrue(M.readTree(caps.body()).path("error").path("message").asText().contains(Modern.CLIENT_CAPABILITIES));
        // headers that do not say what the body says, or are missing
        String call = request(3, "tools/call", "{\"name\":\"library_job\",\"arguments\":{}}");
        for (String[] h : new String[][]{{Modern.HEADER_VERSION, null}, {Modern.HEADER_METHOD, null}, {Modern.HEADER_METHOD, "tools/list"}, {Modern.HEADER_NAME, null}, {Modern.HEADER_NAME, "library_get"}}) {
            HttpResponse<String> r = post("/mcp", call, h[0], h[1]);
            JsonNode e = M.readTree(r.body()).path("error");
            assertEquals(400, r.statusCode(), h[0] + "=" + h[1] + ": " + r.body());
            assertEquals(Modern.HEADER_MISMATCH, e.path("code").asInt(), r.body());
            assertEquals(3, M.readTree(r.body()).path("id").asInt());
        }
        // a header's value sent as base64 is read as its text
        HttpResponse<String> encoded = post("/mcp", call, Modern.HEADER_NAME, "=?base64?" + Base64.getEncoder().encodeToString("library_job".getBytes(StandardCharsets.UTF_8)) + "?=");
        assertEquals(200, encoded.statusCode(), encoded.body());
        // the version header disagreeing with the body's
        HttpResponse<String> two = post("/mcp", request(4, "tools/list", null), Modern.HEADER_VERSION, "2025-06-18");
        assertEquals(400, two.statusCode()); assertEquals(Modern.HEADER_MISMATCH, M.readTree(two.body()).path("error").path("code").asInt());
    }

    @Test
    void theLibrarysUnavailableGoesOutAsTheRevisionsInternalErrorAndAsItAlwaysWasToAnOlderClient() throws Exception {
        String call = "{\"name\":\"library_sharpen\",\"arguments\":{\"question\":\"What tunes a harpsichord?\"}}";   // no model answers here: the library's "unavailable"
        HttpResponse<String> old = c.send(HttpRequest.newBuilder(URI.create(base + "/rpc")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":" + call + "}")).build(), HttpResponse.BodyHandlers.ofString());
        JsonNode was = M.readTree(old.body()).path("error");
        assertEquals(-32002, was.path("code").asInt(), old.body());
        assertEquals("unavailable", was.path("data").path("code").asText());
        // the revision retired -32002 ("resource not found" before it) and lets no server send it: the same refusal as its internal error,
        // the library's own word for it still in data.code
        JsonNode now = M.readTree(post("/rpc", request(2, "tools/call", call)).body()).path("error");
        assertEquals(-32603, now.path("code").asInt(), now.toString());
        assertEquals("unavailable", now.path("data").path("code").asText());
        assertEquals(was.path("message"), now.path("message"));
    }

    @Test
    void aRevisionNotServedIsRefusedWithTheOnesThatAre() throws Exception {
        String later = request(1, "tools/list", null).replace(Modern.VERSION, "2027-03-30");
        HttpResponse<String> r = post("/mcp", later);
        assertEquals(400, r.statusCode(), r.body());
        JsonNode e = M.readTree(r.body()).path("error");
        assertEquals(Modern.UNSUPPORTED_VERSION, e.path("code").asInt());
        assertEquals(Modern.SUPPORTED, M.convertValue(e.path("data").path("supported"), List.class));
        assertEquals("2027-03-30", e.path("data").path("requested").asText());
    }

    @Test
    void aMethodTheServerDoesNotHaveIs404AndANotificationIs202AndGetAndDeleteAre405() throws Exception {
        // resources/list is served since 2026-12-05, as the skill's file (McpSkillsTest); a resource subscription still is not
        for (String m : List.of("ping", "logging/setLevel", "resources/subscribe", "prompts/list", "subscriptions/listen", "completion/complete", "no/such")) {
            HttpResponse<String> r = post("/mcp", request(1, m, null));
            assertEquals(404, r.statusCode(), m + ": " + r.body());
            assertEquals(-32601, M.readTree(r.body()).path("error").path("code").asInt(), m);
        }
        HttpResponse<String> note = post("/mcp", request(null, "notifications/cancelled", "{\"requestId\":1}"));
        assertEquals(202, note.statusCode());
        assertEquals("", note.body());
        for (String method : List.of("GET", "DELETE")) for (String path : List.of("/mcp", "/rpc")) {
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(base + path)).method(method, HttpRequest.BodyPublishers.noBody()).header(Modern.HEADER_VERSION, Modern.VERSION).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, r.statusCode(), method + " " + path);
            assertEquals("POST", r.headers().firstValue("Allow").orElse(""));
        }
        // a session id a client sends is ignored, and none is sent back
        HttpResponse<String> s = post("/mcp", request(2, "tools/list", null), "Mcp-Session-Id", "a-session");
        assertEquals(200, s.statusCode()); assertFalse(s.headers().firstValue("Mcp-Session-Id").isPresent());
        // a call of a name that is no tool: invalid params, as the revision's own example has it
        HttpResponse<String> noTool = post("/rpc", request(3, "tools/call", "{\"name\":\"library_nothing\",\"arguments\":{}}"));
        assertEquals(200, noTool.statusCode()); assertEquals(-32602, M.readTree(noTool.body()).path("error").path("code").asInt());
    }

    @Test
    void aGreetingOfAnEarlierRevisionIsAnsweredWithThatRevisionWhenItIsServed() throws Exception {
        for (String[] v : new String[][]{{"2024-11-05", "2024-11-05"}, {"2025-03-26", "2025-03-26"}, {"2025-06-18", "2025-06-18"}, {"2025-11-25", "2025-11-25"}, {"1999-01-01", "2025-11-25"}, {Modern.VERSION, "2025-11-25"}}) {
            String hello = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"" + v[0] + "\",\"capabilities\":{}}}";
            JsonNode r = M.readTree(c.send(HttpRequest.newBuilder(URI.create(base + "/rpc")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(hello)).build(), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals(v[1], r.path("result").path("protocolVersion").asText(), v[0]);
            assertFalse(r.path("result").has("resultType"), "a greeting is of an earlier revision, answered in its shape");
        }
    }

    @Test
    void aPageOfAnotherSiteIsRefusedWith403AtEitherAddressAndNoOriginIsServed() throws Exception {
        String legacy = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        for (String path : List.of("/rpc", "/mcp")) {
            for (String origin : List.of("https://elsewhere.example", "null", "http://localhost:" + d.port())) {   // another site; a sandboxed page; this machine by another name than the Host
                HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "text/plain").header("Origin", origin).POST(HttpRequest.BodyPublishers.ofString(legacy)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(403, r.statusCode(), path + " " + origin + ": " + r.body());
                assertEquals(LibrarianDaemon.ORIGIN_REFUSED, M.readTree(r.body()).path("error").path("message").asText());
                HttpResponse<String> m = post(path, request(2, "tools/list", null), "Origin", origin);
                assertEquals(403, m.statusCode(), "the revision of 2026-07-28 too");
            }
            HttpResponse<String> own = c.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").header("Origin", "http://127.0.0.1:" + d.port()).POST(HttpRequest.BodyPublishers.ofString(legacy)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, own.statusCode(), "the library's own address: " + own.body());
            HttpResponse<String> none = c.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(legacy)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, none.statusCode(), "a program's request, with no Origin, as before");
        }
        // nothing of a refused request was done: a research run asked for from another site files nothing
        String run = "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"library_frontier\",\"arguments\":{\"op\":\"add\",\"question\":\"Who kept the lock at the third basin in 1840?\"}}}";
        HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create(base + "/rpc")).header("Content-Type", "text/plain").header("Origin", "https://elsewhere.example").POST(HttpRequest.BodyPublishers.ofString(run)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, r.statusCode());
        assertFalse(Files.exists(store.frontierFile()) && Files.readString(store.frontierFile()).contains("third basin"), "nothing was filed");
    }

    @Test
    void behindTheServiceTheServicesOwnAddressIsTheOriginThatIsServed(@TempDir Path other) throws Exception {
        FreeReaderDoorTest.Daemon l = FreeReaderDoorTest.daemon(other);
        Proxy.OVERRIDE = "127.0.0.1";   // the service is the library's trusted proxy: the host it forwards is the library's address as a browser sees it
        try {
            String keeper = l.as(Statement.KEEPER);
            String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
            HttpResponse<String> own = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", body), keeper, "Origin", "https://zosho.example", "X-Forwarded-Host", "zosho.example", "X-Forwarded-Proto", "https");
            assertEquals(200, own.statusCode(), own.body());
            HttpResponse<String> foreign = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", body), keeper, "Origin", "https://elsewhere.example", "X-Forwarded-Host", "zosho.example", "X-Forwarded-Proto", "https");
            assertEquals(403, foreign.statusCode(), foreign.body());
        } finally { l.d().stop(); }
    }

    @Test
    void overStdioTheBodyAloneNamesTheRevision() throws Exception {
        String in = request(1, "server/discover", null) + "\n" + request(2, "tools/list", null) + "\n" + request(3, "ping", null) + "\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"" + Modern.PROTOCOL + "\":\"" + Modern.VERSION + "\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"ping\"}\n";
        InputStream wasIn = System.in;
        PrintStream wasOut = System.out;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream(in.getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(said, true, StandardCharsets.UTF_8));
            McpServer.serveStdio(n -> n.startsWith("library_"));
        } finally { System.setIn(wasIn); System.setOut(wasOut); }
        String[] lines = said.toString(StandardCharsets.UTF_8).strip().split("\n");
        assertEquals(5, lines.length, said.toString(StandardCharsets.UTF_8));
        assertEquals("complete", M.readTree(lines[0]).path("result").path("resultType").asText());
        assertEquals("private", M.readTree(lines[1]).path("result").path("cacheScope").asText());
        assertEquals(-32601, M.readTree(lines[2]).path("error").path("code").asInt(), "no ping under the revision");
        assertEquals(-32602, M.readTree(lines[3]).path("error").path("code").asInt(), "the client's capabilities are required");
        assertEquals("{\"jsonrpc\":\"2.0\",\"id\":5,\"result\":{}}", lines[4], "an earlier revision's ping, as before");
    }

    static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    @Test
    void everyToolsNameIsAtMost64CharactersOfTheOnesAllowed() {
        List<String> bad = new ArrayList<>();
        for (String n : McpServer.toolNames()) if (!NAME.matcher(n).matches()) bad.add(n);
        assertEquals(List.of(), bad, "a tool's name: 1 to 64 of A-Z, a-z, 0-9, _, - and . (the specification's characters, the directory's length)");
    }
}
