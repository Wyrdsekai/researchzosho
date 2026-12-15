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
import org.researchzosho.Version;
import org.researchzosho.mcp.McpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What a client of an earlier MCP revision is sent (pinned 2026-12-05, before the server spoke the revision of 2026-07-28): the greeting,
 * the ping, the list of the tools, two calls, a notification and a method the server does not have, at {@code /rpc} and over stdio, the
 * status, the content type, whether a length was sent, and the body, byte for byte. Allowed to differ afterwards, each said here: the
 * version the greeting answers with (it echoes the client's when it is one served, so the pin reads it as {@code <version>}); the tool
 * {@code library_job_stop}, added; and the result shape ({@code outputSchema}) of the two tools that publish one, added. The library's
 * id and name, which are made afresh for each test library, read as {@code <id>} and {@code <name>}; the list of the tools is pinned by
 * its hash, which {@code McpToolListPinTest} pins tool by tool. Recorded again on 2026-12-06, the list's hash alone: {@code
 * library_remove}'s description and its {@code id}'s say it takes a kept picture too. Recorded again on 2026-12-14, the list's hash alone:
 * {@code library_get} and {@code library_read} take {@code allow} ({@link HeldBack}).
 */
class McpLegacyPinTest {
    static final ObjectMapper M = new ObjectMapper();

    /** The requests, by a name, as today's clients send them: the four eras' greetings, then the calls. */
    static final Map<String, String> ASKED = new LinkedHashMap<>();
    static {
        ASKED.put("initialize-2025-06-18", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"a-client\",\"version\":\"1.0\"}}}");
        ASKED.put("initialize-2024-11-05", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"clientInfo\":{\"name\":\"a-client\",\"version\":\"1.0\"}}}");
        ASKED.put("initialize-unknown", "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"1999-01-01\",\"capabilities\":{}}}");
        ASKED.put("initialized", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        ASKED.put("ping", "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}");
        ASKED.put("tools/list", "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\"}");
        ASKED.put("tools/call-subjects", "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"library_subjects\",\"arguments\":{}}}");
        ASKED.put("tools/call-not-found", "{\"jsonrpc\":\"2.0\",\"id\":\"seven\",\"method\":\"tools/call\",\"params\":{\"name\":\"library_get\",\"arguments\":{\"id\":\"F-0000-nothing-here\"}}}");
        ASKED.put("tools/call-no-such-tool", "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\",\"params\":{\"name\":\"library_nothing\",\"arguments\":{}}}");
        ASKED.put("no-such-method", "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"no/such\",\"params\":{}}");
        ASKED.put("server/discover", "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"server/discover\",\"params\":{}}");
        ASKED.put("cancelled", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":6}}");
        ASKED.put("resources/templates/list", "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"resources/templates/list\"}");
    }

    @TempDir Path tmp;
    String homeWas;
    LibraryStore store;

    @BeforeEach void home() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.toString());
        Config.invalidate();
        store = new LibraryStore(tmp.resolve("researchzosho-library")); store.init();   // the library stdio opens: the one in this home
    }
    @AfterEach void back() { System.setProperty("user.home", homeWas); Config.invalidate(); }

    /** A body as pinned: the library's own id and name taken out, the greeting's version, and the list as its hash with the additions taken out. */
    String pinned(String name, String body) throws Exception {
        if (body.isEmpty()) return "";
        String text = body.replace(store.identity().id(), "<id>").replace(M.writeValueAsString(store.identity().name()), "\"<name>\"")
                .replace(Version.string(), "<release>");   // the program's own version: a release changes it, and no pin may move for that
        JsonNode j = M.readTree(text);
        if (name.startsWith("initialize") && j.path("result").has("protocolVersion")) ((ObjectNode) j.get("result")).put("protocolVersion", "<version>");
        if (name.equals("tools/list") && j.path("result").path("tools").isArray()) {
            ArrayNode tools = (ArrayNode) j.get("result").get("tools");
            for (int i = tools.size() - 1; i >= 0; i--) if (tools.get(i).path("name").asText().equals("library_job_stop")) tools.remove(i);
            for (JsonNode t : tools) ((ObjectNode) t).remove("outputSchema");
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(M.writeValueAsBytes(j)));
        }
        return M.writeValueAsString(j);
    }

    static Map<String, String> expected(String door) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (InputStream in = McpLegacyPinTest.class.getResourceAsStream("mcp-legacy-pinned.txt")) {
            assertNotNull(in, "mcp-legacy-pinned.txt is beside this test");
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] f = line.split("\t", 3);
                if (f[0].equals(door)) out.put(f[1], f[2]);
            }
        }
        return out;
    }

    @Test
    void anEarlierRevisionsClientAtTheRpcAddressIsAnsweredAsBefore() throws Exception {
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        Map<String, String> now = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, String> a : ASKED.entrySet()) {
                for (String header : new String[]{null, "2025-06-18"}) {   // a client of 2025-06-18 or later sends the version it agreed on with every request after the greeting
                    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + d.port() + "/rpc")).header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream");
                    if (header != null) b.header("MCP-Protocol-Version", header);
                    HttpResponse<String> r = c.send(b.POST(HttpRequest.BodyPublishers.ofString(a.getValue())).build(), HttpResponse.BodyHandlers.ofString());
                    String line = r.statusCode() + " " + r.headers().firstValue("Content-Type").orElse("-") + " length:" + r.headers().firstValue("Content-Length").isPresent() + " " + pinned(a.getKey(), r.body());
                    now.put(a.getKey() + (header == null ? "" : " with-header"), line);
                }
            }
        } finally { d.stop(); }
        assertEquals(expected("rpc"), now, "as recorded:\n" + recorded("rpc", now));
    }

    @Test
    void anEarlierRevisionsClientOverStdioIsAnsweredAsBefore() throws Exception {
        StringBuilder in = new StringBuilder();
        for (String a : ASKED.values()) in.append(a).append('\n');
        InputStream wasIn = System.in;
        PrintStream wasOut = System.out;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream(in.toString().getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(said, true, StandardCharsets.UTF_8));
            McpServer.serveStdio(n -> n.startsWith("library_"));
        } finally { System.setIn(wasIn); System.setOut(wasOut); }
        List<String> lines = new ArrayList<>(List.of(said.toString(StandardCharsets.UTF_8).split("\n")));
        Map<String, String> now = new LinkedHashMap<>();
        for (Map.Entry<String, String> a : ASKED.entrySet()) {
            JsonNode id = M.readTree(a.getValue()).get("id");
            String line = "";
            if (id != null) for (String l : lines) if (!l.isBlank() && M.readTree(l).get("id").equals(id)) { line = l; break; }
            now.put(a.getKey(), pinned(a.getKey(), line));
        }
        assertEquals(expected("stdio"), now, "as recorded:\n" + recorded("stdio", now));
    }

    static String recorded(String door, Map<String, String> now) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : now.entrySet()) b.append(door).append('\t').append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        return b.toString();
    }
}
