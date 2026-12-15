package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.mcp.Modern;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What a client that declares neither MCP extension is sent (pinned 2026-12-05, before tasks and skills were served): under the revision of
 * 2026-07-28 at /mcp and /rpc, server/discover, the list of the tools and library_research's answer; under an earlier revision the list
 * and library_research's answer. Allowed to differ afterwards, each said here: server/discover names the two extensions it serves and the
 * resources capability they need (capabilities.extensions and capabilities.resources). The library's id reads as {@code <id>} and the program's own version as {@code <release>}; the
 * lists are pinned by their hash. The two /rpc lists' hashes were recorded again on 2026-12-06: {@code library_remove}'s description and
 * its {@code id}'s say it takes a kept picture too. The four lists' hashes were recorded again on 2026-12-14: {@code library_get} and
 * {@code library_read} take {@code allow} (what a run that let something in filed is held back from a call without it).
 */
class McpExtensionsPinTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String META = "\"_meta\":{\"" + Modern.PROTOCOL + "\":\"" + Modern.VERSION + "\",\"" + Modern.CLIENT_CAPABILITIES + "\":{}}";

    @TempDir Path tmp;
    String homeWas;
    LibraryStore store;
    LibrarianDaemon d;
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach void start() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.toString());
        Config.invalidate();
        Config.provide(Map.of(ResearchSettings.PAUSE, "on"));   // the runner holds: a run filed here waits, and nothing is asked of a model
        ContentJudge.use(new ContentJudge(null, m -> "no"));
        store = new LibraryStore(tmp.resolve("researchzosho-library")); store.init();
        d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
    }
    @AfterEach void stop() { if (d != null) d.stop(); ContentJudge.use(null); Config.provide(Map.of()); System.setProperty("user.home", homeWas); Config.invalidate(); }

    HttpResponse<String> modern(String path, int id, String method, String params, String name) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":{" + (params.isEmpty() ? "" : params + ",") + META + "}}";
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + d.port() + path)).header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .header(Modern.HEADER_VERSION, Modern.VERSION).header(Modern.HEADER_METHOD, method);
        if (name != null) b.header(Modern.HEADER_NAME, name);
        return c.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> legacy(String path, String body) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + d.port() + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    String line(HttpResponse<String> r, boolean hash) throws Exception {
        // the program's own version reads as <release>: a release changes it, and no pin of an answer or of a list's hash may move for that
        String body = r.body().replace(store.identity().id(), "<id>").replace(Version.string(), "<release>");
        if (hash) body = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
        return r.statusCode() + " " + body;
    }

    /** server/discover with what the extensions add taken out: the two extensions, and resources, which the skills need. */
    String discover(HttpResponse<String> r) throws Exception {
        JsonNode j = M.readTree(r.body());
        ObjectNode caps = (ObjectNode) j.path("result").path("capabilities");
        caps.remove("extensions"); caps.remove("resources");
        return r.statusCode() + " " + M.writeValueAsString(j).replace(Version.string(), "<release>");
    }

    static Map<String, String> expected() throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (InputStream in = McpExtensionsPinTest.class.getResourceAsStream("mcp-extensions-pinned.txt")) {
            assertNotNull(in, "mcp-extensions-pinned.txt is beside this test");
            for (String l : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (l.isBlank() || l.startsWith("#")) continue;
                String[] f = l.split("\t", 2);
                out.put(f[0], f[1]);
            }
        }
        return out;
    }

    @Test
    void aClientThatDeclaresNoExtensionIsAnsweredAsBefore() throws Exception {
        Map<String, String> now = new LinkedHashMap<>();
        for (String path : new String[]{"/mcp", "/rpc"}) {
            now.put(path + " discover", discover(modern(path, 1, "server/discover", "", null)));
            now.put(path + " tools/list", line(modern(path, 2, "tools/list", "", null), true));
            now.put(path + " legacy tools/list", line(legacy(path, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}"), true));
        }
        // a research run filed by a client that declares no extension: its answer, and the same ask again
        now.put("/mcp research", line(modern("/mcp", 4, "tools/call", "\"name\":\"library_research\",\"arguments\":{\"question\":\"How are harpsichords tuned?\"}", "library_research"), false));
        now.put("/mcp research again", line(modern("/mcp", 5, "tools/call", "\"name\":\"library_research\",\"arguments\":{\"question\":\"How are harpsichords tuned?\"}", "library_research"), false));
        now.put("/rpc legacy research", line(legacy("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"library_research\",\"arguments\":{\"question\":\"Who tunes the organ at the third basin?\"}}}"), false));
        StringBuilder rec = new StringBuilder();
        now.forEach((k, v) -> rec.append(k).append('\t').append(v).append('\n'));
        assertEquals(expected(), now, "as recorded:\n" + rec);
    }
}
