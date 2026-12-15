package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the MCP server lists at the doors it had before the agents' address (2026-12-05): the daemon's {@code /rpc} and the stdio server
 * list every tool, in the order of {@code mcp-tools-pinned.txt}, each tool's input schema byte for byte as pinned, and its description byte
 * for byte too, but for the six tools the agents' address offers, whose descriptions were rewritten for when to use them. A caller with no
 * account at {@code /rpc} is listed its free tools, in the same order. The pinned file holds each tool's name and the SHA-256 of its
 * description and of its input schema as the server writes them, taken from the code before the titles and labels were added.
 * {@code library_remove}'s line was recorded again on 2026-12-06: its description and its {@code id}'s say it takes a kept picture too.
 * {@code library_get}'s and {@code library_read}'s input schemas were recorded again on 2026-12-14: each takes {@code allow}, as
 * {@code library_research} does, to read what a run that let something in filed ({@link HeldBack}).
 */
class McpToolListPinTest {
    static final ObjectMapper M = new ObjectMapper();
    /** The tools whose descriptions were rewritten (M3): their names and schemas stay pinned, their descriptions do not. */
    static final Set<String> REWRITTEN = Set.of("library_quick", "library_verify", "library_research", "library_job", "library_get", "library_ask");

    record Pinned(String name, String description, String schema) { }

    static List<Pinned> pinned() throws Exception {
        List<Pinned> out = new ArrayList<>();
        try (InputStream in = McpToolListPinTest.class.getResourceAsStream("mcp-tools-pinned.txt")) {
            assertNotNull(in, "mcp-tools-pinned.txt is beside this test");
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] f = line.split("\t");
                out.add(new Pinned(f[0], f[1], f[2]));
            }
        }
        return out;
    }

    static String sha(String s) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }

    /** A list as the pinned file writes it: name, the description's hash, the schema's hash. */
    static List<String> lines(JsonNode tools) throws Exception {
        List<String> out = new ArrayList<>();
        for (JsonNode t : tools) out.add(t.path("name").asText() + "\t" + sha(t.path("description").asText()) + "\t" + sha(M.writeValueAsString(t.path("inputSchema"))));
        return out;
    }

    /** The tools added since the pin (2026-12-05: library_job_stop, the stop of a run as a tool of its own): listed besides, never in place of one pinned. */
    static final Set<String> ADDED = Set.of("library_job_stop");

    /** The list against the pinned file: every name in its order, every schema, and the description of every tool but the six; the tools added since aside. */
    static void asPinned(String door, JsonNode listed) throws Exception {
        List<Pinned> pin = pinned();
        ArrayNode tools = M.createArrayNode();
        for (JsonNode t : listed) if (!ADDED.contains(t.path("name").asText())) tools.add(t);
        assertEquals(ADDED.size(), listed.size() - tools.size(), door + " lists each tool added since the pin");
        List<String> now = lines(tools);
        String all = String.join("\n", now);
        assertEquals(pin.size(), tools.size(), door + " lists every tool:\n" + all);
        List<String> faults = new ArrayList<>();
        for (int i = 0; i < pin.size(); i++) {
            Pinned p = pin.get(i);
            JsonNode t = tools.get(i);
            if (!p.name().equals(t.path("name").asText())) { faults.add(i + ": " + p.name() + " expected, " + t.path("name").asText() + " listed"); continue; }
            if (!p.schema().equals(sha(M.writeValueAsString(t.path("inputSchema"))))) faults.add(p.name() + ": its input schema changed");
            if (!REWRITTEN.contains(p.name()) && !p.description().equals(sha(t.path("description").asText()))) faults.add(p.name() + ": its description changed");
        }
        assertTrue(faults.isEmpty(), door + ": " + String.join("; ", faults) + "\nas listed now:\n" + all);
    }

    @Test
    void theStdioServerListsEveryToolAsPinned() throws Exception {
        String in = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}\n{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n";
        InputStream wasIn = System.in;
        PrintStream wasOut = System.out;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream(in.getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(said, true, StandardCharsets.UTF_8));
            McpServer.serveStdio(n -> n.startsWith("library_"));   // as `researchzosho mcp` starts it; it returns when its input ends
        } finally { System.setIn(wasIn); System.setOut(wasOut); }
        String[] replies = said.toString(StandardCharsets.UTF_8).strip().split("\n");
        assertEquals(2, replies.length, said.toString(StandardCharsets.UTF_8));
        asPinned("stdio", M.readTree(replies[1]).path("result").path("tools"));
    }

    @Test
    void theRpcAddressListsEveryToolAsPinnedAndTheSameAsStdio(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try {
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + d.port() + "/rpc")).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            JsonNode tools = M.readTree(r.body()).path("result").path("tools");
            asPinned("/rpc", tools);
            assertEquals(McpServer.allTools(), tools, "/rpc lists the tools as the server describes them, whole");
        } finally { d.stop(); }
    }

    @Test
    void aCallerWithNoAccountAtTheRpcAddressIsListedItsFreeToolsInTheirOrder(@TempDir Path tmp) throws Exception {
        FreeReaderDoorTest.Daemon l = FreeReaderDoorTest.daemon(tmp);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try {
            String free = l.free(List.of("library_verify", "library_quick"));
            JsonNode list = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"), free).body());
            JsonNode tools = list.path("result").path("tools");
            assertEquals(2, tools.size(), list.toString());
            assertEquals("library_quick", tools.get(0).path("name").asText(), "in the server's order, whatever order the statement names them in");
            assertEquals("library_verify", tools.get(1).path("name").asText());
            for (JsonNode t : tools) for (JsonNode a : McpServer.allTools()) if (a.path("name").equals(t.path("name"))) assertEquals(a, t, "each as the server describes it, whole");
            // a tool that is not free is refused with the sentence that says what is
            JsonNode refused = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"library_research\",\"arguments\":{\"question\":\"x\"}}}"), free).body()).path("error");
            assertEquals(-32003, refused.path("code").asInt(), refused.toString());
            assertTrue(refused.path("message").asText().endsWith("Without an account this service answers: library_verify, library_quick."), refused.toString());
            assertEquals(FreeReaderDoorTest.SIGN_IN, refused.path("data").path("sign_in").asText());
            assertEquals("forbidden", refused.path("data").path("code").asText());
        } finally { l.d().stop(); }
    }
}
