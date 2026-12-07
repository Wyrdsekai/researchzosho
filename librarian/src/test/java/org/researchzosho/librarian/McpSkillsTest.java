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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The skill handed over by the MCP server (the extension io.modelcontextprotocol/skills, 2026-12-05): the plugin's skill, kept byte for
 * byte among the program's files; declared by server/discover with the resources it needs; listed and given by skills/list and
 * skills/get, whether or not the client declared the extension, with a digest and a size true of the bytes resources/read serves; the
 * resources of the revision of 2026-07-28 are its file and nothing else, a legacy client's resources the library's as before; a caller
 * with no account is given it and nothing more of the resources; an address whose list leaves out a tool it names serves none and status
 * says so; the setting mcp_skill turns it off.
 */
class McpSkillsTest {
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
        Config.provide(Map.of());
        store = new LibraryStore(tmp.resolve("researchzosho-library")); store.init();
        d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        base = "http://127.0.0.1:" + d.port();
    }

    @AfterEach void stop() { if (d != null) d.stop(); Config.provide(Map.of()); System.setProperty("user.home", homeWas); Config.invalidate(); }

    static String request(Object id, String method, String params) throws Exception {
        ObjectNode p = params == null ? M.createObjectNode() : (ObjectNode) M.readTree(params);
        ObjectNode meta = p.putObject("_meta");
        meta.put(Modern.PROTOCOL, Modern.VERSION);
        meta.putObject(Modern.CLIENT_CAPABILITIES);
        ObjectNode r = M.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", M.valueToTree(id));
        r.put("method", method);
        r.set("params", p);
        return M.writeValueAsString(r);
    }

    /** With the revision's headers: the version, the method, and for resources/read the address read; {@code more} after them as pairs, a null value leaving one out. */
    HttpResponse<String> postAt(String at, String path, String body, String... more) throws Exception {
        JsonNode j = M.readTree(body);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(at + path)).header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream");
        Map<String, String> h = new LinkedHashMap<>();
        h.put(Modern.HEADER_VERSION, Modern.VERSION);
        h.put(Modern.HEADER_METHOD, j.path("method").asText());
        if (j.path("method").asText().equals("resources/read")) h.put(Modern.HEADER_NAME, j.path("params").path("uri").asText());
        for (int i = 0; i + 1 < more.length; i += 2) h.put(more[i], more[i + 1]);
        h.forEach((k, v) -> { if (v != null) b.header(k, v); });
        return c.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(String path, String body, String... more) throws Exception { return postAt(base, path, body, more); }

    JsonNode result(String path, String body, String... more) throws Exception {
        HttpResponse<String> r = post(path, body, more);
        assertEquals(200, r.statusCode(), r.body());
        return M.readTree(r.body()).path("result");
    }

    static String sha256(byte[] b) throws Exception { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }

    static final String URI_ = ServedSkill.URI;

    // ---- the file ----

    @Test
    void theSkillServedIsThePluginsByteForByteAndItsFrontmatterIsRenderedAsTheFileSaysIt() throws Exception {
        byte[] plugin = Files.readAllBytes(SkillFilesTest.root().resolve("plugins/researchzosho/skills/researchzosho/SKILL.md"));
        assertTrue(Arrays.equals(plugin, ServedSkill.bytes()), "the copy among the program's files is the plugin's skill: change both together");
        // the frontmatter: plain key: value lines, which YAML reads as the same strings, each field rendered as it is written
        String text = new String(plugin, StandardCharsets.UTF_8);
        String front = text.substring(4, text.indexOf("\n---\n", 3));
        ObjectNode expected = M.createObjectNode();
        for (String line : front.split("\n")) {
            Matcher m = Pattern.compile("([a-z][a-z0-9-]*): (.*)").matcher(line);
            assertTrue(m.matches(), "a plain key: value line: " + line);
            String v = m.group(2);
            assertEquals(v.strip(), v, "no space around a value: " + line);
            assertFalse(v.isEmpty() || "-?:,[]{}#&*!|>'\"%@`".indexOf(v.charAt(0)) >= 0, "a plain YAML scalar does not start with an indicator: " + line);
            assertFalse(v.contains(": ") || v.contains(" #"), "a plain YAML scalar holds no ': ' and no ' #': " + line);
            expected.put(m.group(1), v);
        }
        assertEquals(expected, ServedSkill.frontmatter());
        assertEquals(List.of("name", "description", "license", "compatibility"), List.copyOf(fieldNames(expected)));
        assertTrue(URI_.endsWith("/" + expected.path("name").asText() + "/SKILL.md"), "the address's last folder is the skill's name");
        assertTrue(plugin.length < 100 * 1024, "within what Claude scans of one file");
        assertEquals(AgentTools.UNSET, ServedSkill.names().stream().sorted((a, b) -> AgentTools.UNSET.indexOf(a) - AgentTools.UNSET.indexOf(b)).toList(), "it names the seven tools of the assistants' address");
    }

    static List<String> fieldNames(JsonNode n) { List<String> out = new ArrayList<>(); n.fieldNames().forEachRemaining(out::add); return out; }

    // ---- the methods ----

    @Test
    void discoverDeclaresTheSkillsExtensionAndTheResourcesItNeedsAtEitherAddress() throws Exception {
        for (String path : List.of("/mcp", "/rpc")) {
            JsonNode caps = result(path, request(1, "server/discover", null)).path("capabilities");
            assertEquals(M.createObjectNode(), caps.path("resources"), "resources, with no subscription and no list changes");
            assertEquals(M.createObjectNode(), caps.path("extensions").path(ServedSkill.EXTENSION), "no directory reads");
            assertTrue(caps.path("extensions").has(RunTasks.EXTENSION));
        }
    }

    @Test
    void theSkillIsListedAndGivenWithADigestAndASizeTrueOfTheBytesItsFileIsReadAs() throws Exception {
        for (String path : List.of("/mcp", "/rpc")) {
            JsonNode list = result(path, request(1, "skills/list", null));
            assertEquals("complete", list.path("resultType").asText());
            assertEquals(3_600_000, list.path("ttlMs").asLong());
            assertEquals("public", list.path("cacheScope").asText());
            assertFalse(list.has("nextCursor"), "one page");
            assertEquals(McpServer.SERVER_NAME, list.path("_meta").path(Modern.SERVER_INFO).path("name").asText());
            assertEquals(1, list.path("skills").size(), list.toString());
            JsonNode skill = list.path("skills").get(0);
            assertEquals(URI_, skill.path("uri").asText());
            assertEquals(ServedSkill.frontmatter(), skill.path("frontmatter"));
            assertEquals(1, skill.path("resources").size(), "one file, the skill's own");
            JsonNode file = skill.path("resources").get(0);
            assertEquals(URI_, file.path("uri").asText());
            // the file as it is read, and the manifest held to its bytes
            JsonNode read = result(path, request(2, "resources/read", "{\"uri\":\"" + URI_ + "\"}"));
            assertEquals(3_600_000, read.path("ttlMs").asLong());
            assertEquals("public", read.path("cacheScope").asText());
            assertEquals(1, read.path("contents").size());
            JsonNode content = read.path("contents").get(0);
            assertEquals(URI_, content.path("uri").asText());
            assertEquals("text/markdown", content.path("mimeType").asText());
            byte[] served = content.path("text").asText().getBytes(StandardCharsets.UTF_8);
            assertEquals(sha256(served), file.path("digest").asText());
            assertEquals(served.length, file.path("size").asInt());
            assertTrue(file.path("digest").asText().matches("sha256:[0-9a-f]{64}"));
            // skills/get: the same entry, by its address; the header that names it taken when sent, and held to the body
            JsonNode got = result(path, request(3, "skills/get", "{\"uri\":\"" + URI_ + "\"}"));
            assertEquals(skill, got.path("skill"));
            assertEquals(3_600_000, got.path("ttlMs").asLong());
            assertEquals("public", got.path("cacheScope").asText());
            assertEquals(skill, result(path, request(4, "skills/get", "{\"uri\":\"" + URI_ + "\"}"), Modern.HEADER_NAME, URI_).path("skill"));
            HttpResponse<String> other = post(path, request(5, "skills/get", "{\"uri\":\"" + URI_ + "\"}"), Modern.HEADER_NAME, "skill://other/SKILL.md");
            assertEquals(400, other.statusCode());
            assertEquals(Modern.HEADER_MISMATCH, M.readTree(other.body()).path("error").path("code").asInt());
            // the resources of this revision: the skill's file, no templates
            JsonNode resources = result(path, request(6, "resources/list", null));
            assertEquals(M.readTree("[{\"uri\":\"" + URI_ + "\",\"name\":\"researchzosho\",\"description\":" + M.writeValueAsString(ServedSkill.frontmatter().path("description").asText())
                    + ",\"mimeType\":\"text/markdown\",\"size\":" + served.length + "}]"), resources.path("resources"));
            assertEquals("public", resources.path("cacheScope").asText());
            JsonNode templates = result(path, request(7, "resources/templates/list", null));
            assertEquals(M.createArrayNode(), templates.path("resourceTemplates"));
            assertEquals(3_600_000, templates.path("ttlMs").asLong());
        }
        // what is not served: invalid params, in the revision's words
        for (String[] q : new String[][]{{"skills/get", "skill://other/SKILL.md", "No skill is served at skill://other/SKILL.md."},
                {"resources/read", "skill://researchzosho/other.md", "No resource is served at skill://researchzosho/other.md."},
                {"resources/read", "file:///etc/passwd", "No resource is served at file:///etc/passwd."}}) {
            HttpResponse<String> r = post("/mcp", request(8, q[0], "{\"uri\":\"" + q[1] + "\"}"));
            assertEquals(200, r.statusCode(), r.body());
            JsonNode e = M.readTree(r.body()).path("error");
            assertEquals(-32602, e.path("code").asInt());
            assertEquals(q[2], e.path("message").asText());
        }
        HttpResponse<String> cursor = post("/mcp", request(9, "skills/list", "{\"cursor\":\"next\"}"));
        assertEquals(-32602, M.readTree(cursor.body()).path("error").path("code").asInt(), "a cursor this server never gave");
        HttpResponse<String> noName = post("/mcp", request(10, "resources/read", "{\"uri\":\"" + URI_ + "\"}"), Modern.HEADER_NAME, null);
        assertEquals(400, noName.statusCode(), "a read names what it reads in its header, as the revision asks");
        for (String m : List.of("resources/directory/read", "resources/subscribe")) {
            HttpResponse<String> r = post("/mcp", request(11, m, "{\"uri\":\"skill://researchzosho\"}"));
            assertEquals(404, r.statusCode(), m);
        }
    }

    @Test
    void aLegacyClientsResourcesAreTheLibrarysAsBefore() throws Exception {
        JsonNode legacy = M.readTree(post("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"resources/list\"}", Modern.HEADER_VERSION, null, Modern.HEADER_METHOD, null).body()).path("result");
        assertTrue(legacy.has("resources"), legacy.toString());
        assertFalse(legacy.toString().contains("skill://"), "an earlier revision's resources are the library's entries");
        JsonNode templates = M.readTree(post("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"resources/templates/list\"}", Modern.HEADER_VERSION, null, Modern.HEADER_METHOD, null).body()).path("result");
        assertTrue(templates.path("resourceTemplates").size() > 0, "and its templates, as before: " + templates);
        JsonNode read = M.readTree(post("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"resources/read\",\"params\":{\"uri\":\"" + URI_ + "\"}}", Modern.HEADER_VERSION, null, Modern.HEADER_METHOD, null).body());
        assertTrue(read.has("error"), "the skill is not a resource of an earlier revision: " + read);
    }

    @Test
    void aCallerWithNoAccountIsGivenTheSkillAndNothingElseOfTheResources(@TempDir Path other) throws Exception {
        FreeReaderDoorTest.Daemon l = FreeReaderDoorTest.daemon(other);
        try {
            String free = l.free(List.of("library_quick", "library_verify"));
            for (String path : List.of("/mcp", "/rpc")) {
                JsonNode list = M.readTree(postAt(l.base(), path, request(1, "skills/list", null), Statement.HEADER, free).body()).path("result");
                assertEquals(URI_, list.path("skills").path(0).path("uri").asText(), path + ": " + list);
                JsonNode read = M.readTree(postAt(l.base(), path, request(2, "resources/read", "{\"uri\":\"" + URI_ + "\"}"), Statement.HEADER, free).body()).path("result");
                assertEquals(ServedSkill.text(), read.path("contents").path(0).path("text").asText());
                // nothing else: the library's resources stay shut to such a caller, as before
                JsonNode legacy = M.readTree(postAt(l.base(), path, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"resources/list\"}", Statement.HEADER, free, Modern.HEADER_VERSION, null, Modern.HEADER_METHOD, null).body());
                assertTrue(legacy.path("error").path("message").asText().startsWith("That needs an account."), legacy.toString());
                JsonNode entry = M.readTree(postAt(l.base(), path, request(4, "resources/read", "{\"uri\":\"researchzosho://entry/I-0001-x\"}"), Statement.HEADER, free).body());
                assertEquals(-32602, entry.path("error").path("code").asInt(), entry.toString());
            }
        } finally { l.d().stop(); }
    }

    @Test
    void anAddressWhoseListLeavesOutAToolTheSkillNamesServesNoneAndStatusSaysSo() throws Exception {
        assertEquals("An assistant that connects is handed the skill that says when to use each tool; mcp_skill off stops that.", ServedSkill.statusLine());
        Config.provide(Map.of(AgentTools.SETTING, "library_quick, library_research"));
        for (String m : List.of("skills/list", "resources/list")) {
            JsonNode atMcp = result("/mcp", request(1, m, null));
            assertEquals(0, atMcp.path(m.startsWith("skills") ? "skills" : "resources").size(), m + ": " + atMcp);
        }
        for (String m : List.of("skills/get", "resources/read")) {
            JsonNode e = M.readTree(post("/mcp", request(2, m, "{\"uri\":\"" + URI_ + "\"}")).body()).path("error");
            assertEquals(-32602, e.path("code").asInt(), m);
        }
        assertEquals(1, result("/rpc", request(3, "skills/list", null)).path("skills").size(), "/rpc offers every tool: there it is handed over");
        assertEquals("An assistant that connects at /mcp is not handed the skill that says when to use each tool: it names library_verify, library_job, library_job_stop, library_get, library_ask, which /mcp does not offer (mcp_agent_tools). At /rpc it is handed over.",
                ServedSkill.statusLine());
    }

    @Test
    void theSettingTurnsItOffAndTheServerIsAsItWasWithoutIt() throws Exception {
        Config.provide(Map.of(ServedSkill.SETTING, "off"));
        JsonNode caps = result("/mcp", request(1, "server/discover", null)).path("capabilities");
        assertFalse(caps.has("resources"), caps.toString());
        assertFalse(caps.path("extensions").has(ServedSkill.EXTENSION), caps.toString());
        assertTrue(caps.path("extensions").has(RunTasks.EXTENSION), "tasks are not the skill's");
        for (String m : List.of("skills/list", "skills/get", "resources/list", "resources/read", "resources/templates/list")) {
            HttpResponse<String> r = post("/mcp", request(2, m, "{\"uri\":\"" + URI_ + "\"}"));
            assertEquals(404, r.statusCode(), m);
            assertEquals(-32601, M.readTree(r.body()).path("error").path("code").asInt(), m);
        }
        assertEquals("An assistant that connects is not handed the skill that says when to use each tool: mcp_skill is off.", ServedSkill.statusLine());
        // the setting takes on and off and nothing else
        LibraryProtocol p = new LibraryProtocol(store);
        Config.provide(Map.of());
        ProtocolError e = assertThrows(ProtocolError.class, () -> p.settings((ObjectNode) M.readTree("{\"op\":\"set\",\"name\":\"mcp_skill\",\"value\":\"sometimes\"," + AgentDoorTest.PERSON + "}")));
        assertEquals("invalid_args", e.code);
        p.settings((ObjectNode) M.readTree("{\"op\":\"set\",\"name\":\"mcp_skill\",\"value\":\"off\"," + AgentDoorTest.PERSON + "}"));
        assertFalse(ServedSkill.on());
        assertEquals(404, post("/mcp", request(3, "skills/list", null)).statusCode(), "read live: no restart");
        p.settings((ObjectNode) M.readTree("{\"op\":\"unset\",\"name\":\"mcp_skill\"," + AgentDoorTest.PERSON + "}"));
        assertTrue(ServedSkill.on());
    }

    @Test
    void overStdioTheSkillIsListedAndRead() throws Exception {
        List<JsonNode> out = McpTasksTest.stdio(request(1, "skills/list", null), request(2, "resources/read", "{\"uri\":\"" + URI_ + "\"}"));
        assertEquals(URI_, out.get(0).path("result").path("skills").path(0).path("uri").asText(), out.toString());
        assertEquals(ServedSkill.text(), out.get(1).path("result").path("contents").path(0).path("text").asText());
    }
}
