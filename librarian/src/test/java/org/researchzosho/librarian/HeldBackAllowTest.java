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
import org.researchzosho.mcp.McpServer;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * library_get and library_read take {@code allow} (decided 2026-12-14): a program that passes the categories a run let in, which stands for
 * the person's yes as it does for a run, is given what that run filed; one that passes only another category, or none, is not. Over each
 * wire the protocol is offered on: the call itself, the HTTP route, MCP. The chat's model never sets it. Stand-ins only: the library of
 * {@link HeldBackTest}, whose second report about garden tools has a ledger line that SAYS its run let in {@code explicit}.
 */
class HeldBackAllowTest {
    static final ObjectMapper J = new ObjectMapper();

    @TempDir Path home;
    private String realHome;
    @BeforeEach void before() { realHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString()); Config.invalidate(); HeldBack.forget(); }
    @AfterEach void after() { System.setProperty("user.home", realHome); Config.invalidate(); HeldBack.forget(); }

    /** One wire: a call's arguments in, its answer out as text, a refusal as its message. */
    interface Wire { String call(String tool, ObjectNode args) throws Exception; }

    static Wire direct(LibraryProtocol p) {
        return (tool, args) -> { try { return (tool.equals("get") ? p.get(args) : p.read(args)).toString(); } catch (ProtocolError e) { return "REFUSED " + e.getMessage(); } };
    }

    static Wire http(LibraryProtocol p) {
        return (tool, args) -> { try { return LibrarianDaemon.v1(p, tool, args).toString(); } catch (ProtocolError e) { return "REFUSED " + e.getMessage(); } };
    }

    static Wire mcp(LibraryStore store) {
        return (tool, args) -> {
            ObjectNode req = J.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call");
            req.putObject("params").put("name", "library_" + tool).set("arguments", args);
            JsonNode env = McpServer.envelopeFor(req, store);
            String text = env.path("result").path("content").path(0).path("text").asText(env.toString());
            if (env.has("error")) return "REFUSED " + env.path("error").path("message").asText();
            return env.path("result").path("isError").asBoolean(false) ? "REFUSED " + text : text;
        };
    }

    @Test
    void aProgramIsGivenWhatTheAllowItPassesCoversOverEveryWire(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        LibraryProtocol p = new LibraryProtocol(store);
        for (JsonNode t : McpServer.allTools()) if (t.path("name").asText().matches("library_(get|read)"))
            assertTrue(t.path("inputSchema").path("properties").has("allow"), "MCP offers allow on " + t.path("name").asText() + ", as on library_research");
        Map<String, Wire> wires = Map.of("the call", direct(p), "HTTP /v1", http(p), "MCP", mcp(store));
        for (var w : wires.entrySet()) {
            for (String tool : List.of("get", "read")) {
                ObjectNode none = tool.equals("get") ? J.createObjectNode().put("id", h.s().two()) : J.createObjectNode().put("locator", "https://tools.example/handles");
                String what = tool.equals("get") ? "ash handles crack in the rain" : "ash handles crack when garden tools";
                String refused = w.getValue().call(tool, none.deepCopy());
                assertTrue(refused.startsWith("REFUSED ") && refused.contains("is held back") && !refused.contains(what), w.getKey() + " " + tool + " without allow: " + refused);
                assertTrue(refused.contains("A program is given it by sending this call again with allow: [\"explicit\"], which stands for the person's yes"), w.getKey() + " " + tool + ": the message says how: " + refused);
                assertFalse(refused.contains("outdoors"), "nothing of the question's words: " + refused);
                ObjectNode given = none.deepCopy(); given.putArray("allow").add("explicit");
                String got = w.getValue().call(tool, given);
                assertTrue(!got.startsWith("REFUSED") && got.contains(what), w.getKey() + " " + tool + " with allow explicit is given it: " + got);
                ObjectNode other = none.deepCopy(); other.putArray("allow").add("howto");
                assertTrue(w.getValue().call(tool, other).startsWith("REFUSED "), w.getKey() + " " + tool + " with allow howto only is not");
                ObjectNode both = none.deepCopy(); both.put("allow", "howto, EXPLICIT");   // parsed as library_research parses it: a comma list, any case
                assertTrue(w.getValue().call(tool, both).contains(what), w.getKey() + " " + tool + " with both, written as one string");
            }
            ObjectNode ordinary = J.createObjectNode().put("id", h.s().one());
            assertTrue(w.getValue().call("get", ordinary).contains("steel spades"), w.getKey() + ": an ordinary entry as before");
        }
    }

    @Test
    void theChatsModelCannotLetAnythingInByItsOwnWord(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        List<ArrayNode> seen = new ArrayList<>(), tools = new ArrayList<>();
        Researcher.Drive drive = new Researcher.Drive() {
            int i = 0;
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode offered, int maxTokens, String toolChoice) {
                seen.add(messages.deepCopy()); if (offered != null) tools.add(offered.deepCopy());
                ObjectNode m = J.createObjectNode().put("role", "assistant");
                if (i++ == 0 && !"none".equals(toolChoice)) {
                    m.put("content", "");
                    ObjectNode tc = m.putArray("tool_calls").addObject(); tc.put("id", "c1"); tc.put("type", "function");
                    tc.putObject("function").put("name", "library_get").put("arguments", "{\"id\": \"" + h.s().two() + "\", \"allow\": [\"explicit\"]}");
                } else m.put("content", "Here is what I found.");
                return m;
            }
            @Override public String classify(ArrayNode messages, int maxTokens) { return ""; }
            @Override public int contextWindow() { return 16384; }
        };
        new Librarian(h.store(), drive, Librarian.person(), Librarian.Session.open(h.store())).say("Open the report about garden tools left outdoors.");
        String shown = seen.get(seen.size() - 1).toString();
        assertTrue(shown.contains("is held back"), "the model's library_get with its own allow is refused: " + shown);
        assertFalse(shown.contains("ash handles crack in the rain"), "and nothing of the report reaches the model");
        assertFalse(shown.contains("A program is given it"), "the chat's model is not told to send allow: it cannot");
        for (ArrayNode t : tools) for (JsonNode tool : t) if (tool.path("function").path("name").asText().matches("library_(get|read)"))
            assertFalse(tool.path("function").path("parameters").path("properties").has("allow"), "the chat's table offers no allow: " + tool);
        assertFalse(tools.isEmpty(), "the chat offered its tools");
    }

    @Test
    void theSearchTheInboxAndThePicturesPagesSayWhatTheyLeftOut(@TempDir Path tmp) throws Exception {
        HeldBackTest.Held h = HeldBackTest.held(tmp.resolve("lib"));
        LibraryStore store = h.store();
        LibraryProtocol p = new LibraryProtocol(store);
        String search = Pages.search(store, p, Patrons.Patron.OWNER_WEB, Map.of("q", "garden tools"));
        assertTrue(search.contains("1 report is held back: its run let in explicit material.") && search.contains("/reports?held=1"), search);
        Finding draft = new Finding("F-0004-oiled-handles-last-longer", "Oiled handles last longer", List.of(), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium,
                "model:test", "2026-12-14T00:00:00Z", "2026-12-14", Finding.Volatility.stable, "", List.of(new Finding.Source("https://tools.example/handles", "n/a", "cited by " + h.s().two())), List.of(), null, "Oiled handles last longer.\n");
        store.write(draft);
        HeldBack.forget();
        String inbox = Pages.inbox(store, p, Patrons.Patron.OWNER_WEB, Map.of());
        assertTrue(inbox.contains("1 item was left out: its run let in explicit material."), inbox);
        assertFalse(inbox.contains("Oiled handles last longer"), "the held draft is not in the queue");
        byte[] dot = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");
        Images.Kept k = Images.keepGiven(store, dot, "image/png", "A dot", "", "");
        HeldBack.kept(store, k.raw(), HeldBackTest.EXPLICIT, 0);
        String pictures = ImagesPage.body(store, Patrons.Patron.OWNER_WEB, Map.of());
        assertTrue(pictures.contains("1 item was left out: its run let in explicit material."), pictures);
    }

    @Test
    void theCommandLineTakesAllowForALibraryOnAnotherMachine() throws Exception {
        List<ObjectNode> posted = new ArrayList<>();
        Remote.Caller wire = new Remote.Caller() {
            @Override public JsonNode post(String route, ObjectNode body) { posted.add(body.deepCopy().put("route", route)); return route.equals("get") ? J.createObjectNode().set("entry", J.createObjectNode().put("id", "I-0002-x").put("title", "A report").put("body", "Garden tools.")) : J.createObjectNode().put("title", "A page").put("text", "Garden tools."); }
            @Override public JsonNode get(String routeAndQuery) { return J.createObjectNode(); }
        };
        PrintStream quiet = new PrintStream(new ByteArrayOutputStream());
        assertEquals(0, Remote.run(new String[]{"librarian", "get", "I-0002", "--allow", "explicit"}, quiet, quiet, wire));
        assertEquals("[\"explicit\"]", posted.get(0).path("allow").toString());
        assertEquals(0, Remote.run(new String[]{"librarian", "read", "https://tools.example/handles", "--allow", "explicit,HOWTO"}, quiet, quiet, wire));
        assertEquals("[\"explicit\",\"howto\"]", posted.get(1).path("allow").toString());
        assertEquals(0, Remote.run(new String[]{"librarian", "get", "I-0002"}, quiet, quiet, wire));
        assertFalse(posted.get(2).has("allow"), "without it, the call it was");
    }
}
