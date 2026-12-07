package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.mcp.McpServer;
import org.researchzosho.tools.PageCheck;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two results an agent waits on carry their published shape in the listing (2026-12-05): library_quick and library_verify have the
 * outputSchema ResultShapes publishes, at /rpc, at /mcp and over stdio (the same list), and no other tool has one. What each sends as
 * structuredContent is the full result with the library's provenance, and a real result of each, made with the stand-ins of the quick
 * answer's tests over MCP at /mcp, keeps to that schema and carries no field it does not describe.
 */
class McpOutputSchemaTest {
    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path tmp;
    String homeWas;
    LibraryStore store;
    LibrarianDaemon d;
    String base;
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final AtomicLong clock = new AtomicLong(1_000);

    @BeforeEach void start() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        store = new LibraryStore(tmp.resolve("lib")); store.init();
        ModelEntries.put("priced", "http://127.0.0.1:1", "stand-in", "3/15", null, null, null);
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, new QuickAnswerTest.Searches(), QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), clock::incrementAndGet, new Semaphore(2), q2 -> ContentOffer.Harm.NONE);
        LibraryProtocol.VERIFY_PARTS = (e, l) -> new Verify.Parts(model, QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), clock::incrementAndGet, new Semaphore(2));
        d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        base = "http://127.0.0.1:" + d.port();
    }

    @AfterEach void stop() {
        if (d != null) d.stop();
        LibraryProtocol.QUICK_PARTS = null; LibraryProtocol.VERIFY_PARTS = null;
        System.setProperty("user.home", homeWas); PageCheck.useGetter(null); Config.invalidate();
    }

    JsonNode post(String path, String body) throws Exception {
        return M.readTree(c.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString()).body());
    }

    @Test
    void theTwoToolsListTheirPublishedShapeAtEveryAddressAndNoOtherToolHasOne() throws Exception {
        for (String path : new String[]{"/rpc", "/mcp"}) {
            int shaped = 0;
            for (JsonNode t : post(path, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").path("result").path("tools")) {
                String name = t.path("name").asText();
                if (ResultShapes.TOOLS.contains(name)) { assertEquals(ResultShapes.of(name), t.path("outputSchema"), path + " " + name); shaped++; }
                else assertFalse(t.has("outputSchema"), path + " " + name + " publishes no shape");
            }
            assertEquals(2, shaped, path);
        }
        for (JsonNode t : McpServer.allTools()) assertEquals(ResultShapes.TOOLS.contains(t.path("name").asText()), t.has("outputSchema"), "the server's own list, which stdio lists: " + t.path("name").asText());
    }

    @Test
    void aRealResultOfEachKeepsToItsShape() throws Exception {
        JsonNode quick = post("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"library_quick\",\"arguments\":" + QuickHangupTest.QUICK + "}}").path("result");
        assertEquals(QuickHangupTest.ANSWER, quick.path("structuredContent").path("answer").asText(), quick.toString());
        ResultShapesTest.conforms("library_quick", quick.path("structuredContent"));
        assertEquals(quick.path("structuredContent"), M.readTree(quick.path("content").get(0).path("text").asText()), "the text block is the same JSON");
        assertTrue(quick.path("structuredContent").has("library_id"), "with the library's provenance");
        JsonNode verify = post("/mcp", "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"library_verify\",\"arguments\":" + QuickHangupTest.CHECK + "}}").path("result");
        assertEquals("supported", verify.path("structuredContent").path("claims").get(0).path("check").asText(), verify.toString());
        ResultShapesTest.conforms("library_verify", verify.path("structuredContent"));
    }
}
