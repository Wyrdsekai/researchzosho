package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.mcp.McpServer;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A library's door for a caller with no account (0.8.7): with a statement of that kind, every route, page, file and agent address the
 * program has (VouchedEveryRouteTest's walk, which reads the program's own lists, so a route or tool added later is walked too) is refused
 * with the one sentence, but the free tool's route and the two MCP addresses; at an MCP address, the methods an MCP client begins with and
 * the free tool, and nothing else (at the agents' /mcp, the free tools that are the agents' too). What it may use is read from its statement alone, held to the tools that keep nothing, and goes with the
 * request: the next request on the same thread has none of it, and a patron named in a request's arguments opens nothing.
 */
class FreeReaderDoorTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String SERVICE = "http://127.0.0.1:9", SIGN_IN = "https://zosho.example/login";
    static final String SENTENCE = "That needs an account. Sign in at " + SIGN_IN + ", or send a key a signed-in person made: Authorization: Bearer rz_… Without an account this service answers: library_quick.";

    @AfterEach void reset() { Proxy.OVERRIDE = null; Vouching.FREE.remove(); }

    record Daemon(LibrarianDaemon d, String base, KeyPair key, String here) {
        String free(List<String> tools) { return Statement.sign(key.getPrivate(), "k1", Statement.Claims.now(SERVICE, here, "a-guest", FreeCalls.NAME, Statement.READ, Statement.FREE).free(tools, "198.51.100.1", SIGN_IN)); }
        String as(String level) { return Statement.sign(key.getPrivate(), "k1", Statement.Claims.now(SERVICE, here, "a1", "Ann", level, Statement.SESSION)); }
    }

    static Daemon daemon(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        KeyPair service = Statement.newKey();
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1, new Vouching(SERVICE, kid -> kid.equals("k1") ? service.getPublic() : null));
        return new Daemon(d, "http://127.0.0.1:" + d.port(), service, store.identity().id());
    }

    static boolean refused(HttpResponse<String> r) throws Exception {
        if (r.statusCode() == 403 && r.body().contains(SENTENCE)) { JsonNode e = M.readTree(r.body()).path("error"); return SENTENCE.equals(e.path("message").asText()) && SIGN_IN.equals(e.path("sign_in").asText()); }
        if (r.statusCode() == 200 && r.body().startsWith("{\"jsonrpc\"")) { JsonNode e = M.readTree(r.body()).path("error"); return e.path("code").asInt() == -32003 && SENTENCE.equals(e.path("message").asText()) && SIGN_IN.equals(e.path("data").path("sign_in").asText()); }
        return false;
    }

    @Test
    void everythingButTheFreeToolIsRefusedWithOneSentence(@TempDir Path tmp) throws Exception {
        Daemon l = daemon(tmp);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        String free = l.free(List.of("library_quick"));
        try {
            List<VouchedEveryRouteTest.Ask> all = VouchedEveryRouteTest.everything();
            List<String> faults = new ArrayList<>();
            int refusedN = 0, through = 0;
            for (VouchedEveryRouteTest.Ask a : all) {
                boolean open = a.method().equals("POST") && a.path().equals("/v1/quick")
                        || (a.path().equals("/rpc") || a.path().equals(AgentTools.PATH)) && (a.body().contains("\"tools/list\"") || a.body().contains("\"name\":\"library_quick\""));   // both MCP addresses; library_quick is the agents' too
                HttpResponse<String> r = VouchedEveryRouteTest.send(c, l.base(), a, free);
                if (open == refused(r)) faults.add(a.method() + " " + a.path() + " " + VouchedEveryRouteTest.clip(a.body()) + " -> " + r.statusCode() + " " + VouchedEveryRouteTest.clip(r.body()));
                if (open) through++; else refusedN++;
            }
            assertTrue(faults.isEmpty(), faults.size() + " fault(s):\n" + String.join("\n", faults.subList(0, Math.min(20, faults.size()))));
            assertTrue(refusedN > 450 && through == 5, "walked " + refusedN + " refused and " + through + " let through");
            // at the MCP address: the greeting, the ping, the list (the free tool alone); nothing else
            for (String m : List.of("initialize", "ping")) {
                JsonNode r = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + m + "\",\"params\":{}}"), free).body());
                assertTrue(r.has("result") && !r.has("error"), m + ": " + r);
            }
            JsonNode list = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"), free).body());
            assertEquals(1, list.path("result").path("tools").size(), list.toString());
            assertEquals("library_quick", list.path("result").path("tools").get(0).path("name").asText());
            for (String m : List.of("resources/list", "resources/templates/list", "resources/read", "prompts/list", "prompts/get", "completion/complete", "logging/setLevel", "no/such"))
                assertTrue(refused(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + m + "\",\"params\":{\"uri\":\"library://status\"}}"), free)), m);
            // a notification is taken and answered with nothing, as for anyone
            assertEquals(202, VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"library_search\"}}"), free).statusCode());
            // the health check stays open with no statement at all
            assertEquals(200, VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("GET", "/healthz", ""), null).statusCode());
        } finally { l.d().stop(); }
    }

    @Test
    void aStatementGivesOnlyToolsThatKeepNothing(@TempDir Path tmp) throws Exception {
        Daemon l = daemon(tmp);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try {
            HttpResponse<String> r = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/v1/search", "{\"query\":\"x\"}"), l.free(List.of("library_quick", "library_search")));
            assertEquals(403, r.statusCode()); assertTrue(r.body().contains("names a tool that keeps something"), r.body());
            // a free statement at another level is none of the service's
            String writes = Statement.sign(l.key().getPrivate(), "k1", new Statement.Claims(SERVICE, l.here(), "a-guest", "x", Statement.WRITE, Statement.FREE, System.currentTimeMillis() / 1000, System.currentTimeMillis() / 1000 + 60, 0, List.of("library_quick"), "198.51.100.1", SIGN_IN));
            HttpResponse<String> w = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/v1/quick", "{\"question\":\"x\"}"), writes);
            assertEquals(403, w.statusCode()); assertTrue(w.body().contains("not one the account service makes"), w.body());
            // the draft check is free only where the statement names it
            HttpResponse<String> verify = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/v1/verify", "{\"op\":\"no-such-op\"}"), l.free(List.of("library_quick", "library_verify")));
            assertFalse(refused(verify), verify.body());
            assertEquals("invalid_args", M.readTree(verify.body()).path("error").path("code").asText(), verify.body());
        } finally { l.d().stop(); }
    }

    @Test
    void whatIsFreeGoesWithItsRequestAndNoArgumentOpensIt(@TempDir Path tmp) throws Exception {
        Daemon l = daemon(tmp);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        String free = l.free(List.of("library_quick")), reader = l.as(Statement.READ);
        String freePatron = "{\"question\":\"When was the bridge opened?\",\"patron\":{\"did\":\"" + FreeCalls.DID + "\",\"name\":\"x\",\"runtime\":\"" + FreeCalls.RUNTIME + "\"}}";
        try {
            // the daemon's threads are taken again by the next request: a reader's call right after a free one finds nothing of it
            for (int i = 0; i < 10; i++) {
                HttpResponse<String> f = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/v1/quick", "{\"op\":\"no-such-op\"}"), free);
                assertEquals("invalid_args", M.readTree(f.body()).path("error").path("code").asText(), "the free call went through the door: " + f.body());
                HttpResponse<String> r = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/v1/quick", freePatron), reader);
                assertEquals(403, r.statusCode(), "round " + i + ": " + r.body());
                assertTrue(r.body().contains("may read this library and not write to it"), r.body());
                JsonNode rpc = M.readTree(VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/rpc", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"library_quick\",\"arguments\":" + freePatron + "}}"), reader).body());
                assertEquals("forbidden", rpc.path("error").path("data").path("code").asText(), rpc.toString());
            }
            // and nothing a free caller names as its patron makes it anyone else: the statement's is the one taken
            HttpResponse<String> keeper = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/v1/quick", "{\"op\":\"no-such-op\",\"patron\":{\"did\":\"did:rz:a1\",\"runtime\":\"key\"}}"), free);
            assertEquals("invalid_args", M.readTree(keeper.body()).path("error").path("code").asText(), keeper.body());
            assertTrue(Vouching.free() == null, "this thread never served one");
        } finally { l.d().stop(); }
    }

    @Test
    void aFreeCallSpendsOnlyInsideItsOwnUse(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Hosted.begin(store);
        String was = ServiceAccess.service;
        ServiceAccess.service = SERVICE;
        try {
            Vouching.FREE.set(new Vouching.Free(List.of("library_quick"), SIGN_IN));
            ServiceUses.RequestUse free = new ServiceUses.RequestUse(store);
            ProtocolError e = assertThrows(ProtocolError.class, free::id, "a call that would cost outside the answer's own use is refused, never a second use");
            assertEquals("budget_exceeded", e.code);
            assertEquals(ServiceUses.OUTSIDE_ITS_USE, e.getMessage());
            Vouching.FREE.remove();
            ServiceUses.RequestUse anyone = new ServiceUses.RequestUse(store);
            ProtocolError asked = assertThrows(ProtocolError.class, anyone::id);
            assertEquals("unavailable", asked.code, "anyone else's is asked for at the service, which is not there here: " + asked.getMessage());
        } finally { Vouching.FREE.remove(); ServiceAccess.service = was; Hosted.end(store); }
    }

    @Test
    void aFreeReaderHasNoLevelInTheLibraryWhateverTheDoor(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        KeyPair service = Statement.newKey();
        Hosted.begin(store);
        try {
            Vouching v = new Vouching(SERVICE, kid -> service.getPublic());
            Statement.Claims c = Statement.Claims.now(SERVICE, store.identity().id(), "a-guest", FreeCalls.NAME, Statement.READ, Statement.FREE).free(List.of("library_quick"), "198.51.100.1", SIGN_IN);
            Patrons.Patron p = v.patron(store, c);
            assertEquals(FreeCalls.DID, p.did());
            assertThrows(ProtocolError.class, () -> Patrons.check(store, p, Patrons.Level.read), "no route a door let through by mistake would read for it");
            assertTrue(Hosted.of(store, FreeCalls.DID) == null && Hosted.of(store, Hosted.DID + "a-guest") == null, "noted as nobody");
        } finally { Hosted.end(store); }
    }

    @Test
    void theMcpDoorListsAndCallsOnlyWhatItIsGiven() {
        assertTrue(McpServer.allTools().size() > 10);
        JsonNode req = M.valueToTree(Map.of("jsonrpc", "2.0", "id", 7, "method", "tools/list"));
        JsonNode env = McpServer.envelopeFor(req, null, "library_verify"::equals, "no", M.createObjectNode().put("sign_in", SIGN_IN));
        assertEquals(1, env.path("result").path("tools").size(), env.toString());
        assertEquals("library_verify", env.path("result").path("tools").get(0).path("name").asText());
    }
}
