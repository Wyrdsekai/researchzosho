package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.mcp.McpServer;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Written before sign-in from an assistant's own app was built (2026-12-05), and passing before it: what must not change. A request that
 * carries no token of an app is answered as it was: the free door at both MCP addresses and its REST route, a key, a key that matches
 * nothing, a browser's session, and the refusal of a caller with no account when free calls are off and apps cannot sign in (the address
 * is plain http). A library of one's own (accounts off) answers the addresses sign-in adds exactly as before, not one byte changed: they
 * do not exist there. Each expected answer is written out here, or made from the MCP server's own description of its tools, never read
 * from the service under test.
 */
class AppSignInPinTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String QUICK = "{\"question\":\"When was the Brooklyn Bridge opened?\"}";
    static final String SITE = "https://service.example";

    AccountStore store; AccountService svc; AccountServiceTest.Here runner;
    final Map<String, String> settings = new LinkedHashMap<>();
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();

    void start(Path tmp, String address) throws Exception {
        settings.put(AccountService.ROOT, tmp.resolve("accounts").toString());
        settings.put("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:1");   // no model of the machine's is ever asked
        if (address != null) settings.put(AccountService.ADDRESS, address);
        Config.provide(settings);
        Proxy.OVERRIDE = FreeCallsTest.PROXY;
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
        AtomicLong clock = new AtomicLong(1_000);
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), () -> clock.addAndGet(5), new Semaphore(2), q2 -> ContentOffer.Harm.NONE);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> runner = new AccountServiceTest.Here(self));
    }

    void set(String key, String value) { if (value == null) settings.remove(key); else settings.put(key, value); Config.provide(settings); }

    @AfterEach void stop() {
        if (svc != null) svc.stop();
        if (store != null) store.close();
        Config.provide(Map.of());
        Proxy.OVERRIDE = null;
        LibraryProtocol.QUICK_PARTS = null;
    }

    static HttpClient client() throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).localAddress(InetAddress.getByName(FreeCallsTest.PROXY)).build();
    }

    HttpResponse<String> ask(String base, String from, String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("X-Forwarded-For", from);
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        if (method.equals("GET")) b.GET(); else b.header("Content-Type", headers.length > 0 && headers[0].equals("Content-Type") ? headers[1] : "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        return client().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String rpc(int id, String method, String params) { return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\"" + (params == null ? "" : ",\"params\":" + params) + "}"; }

    /** An answer as it is pinned: its status, its type, whether it asks for a sign-in, and its body. */
    static String seen(HttpResponse<String> r) {
        return r.statusCode() + " " + r.headers().firstValue("Content-Type").orElse("-") + " auth=" + r.headers().firstValue("WWW-Authenticate").orElse("-") + " " + r.body();
    }

    /** The listing of the tools named, in that order, as the MCP server describes each at the agents' address ({@code agents}) or at /rpc. */
    static String listing(int id, List<String> names, boolean agents) throws Exception {
        ArrayNode tools = M.createArrayNode();
        for (String n : names) for (JsonNode t : McpServer.allTools()) if (t.path("name").asText().equals(n)) tools.add(agents ? McpServer.agentsForm((ObjectNode) t) : t);
        ObjectNode env = M.createObjectNode(); env.put("jsonrpc", "2.0"); env.put("id", id); env.putObject("result").set("tools", tools);
        return M.writeValueAsString(env);
    }

    static final String JSON = "application/json; charset=utf-8";

    @Test
    void aRequestWithNoTokenOfAnAppIsAnsweredAsBeforeWhereAppsCouldSignIn(@TempDir Path tmp) throws Exception {
        start(tmp, SITE);
        String base = svc.url();
        // free calls on: the listing at both MCP addresses, the free tool called there and at its route, and the refusal of another route
        set(FreeCalls.SETTING, "on");   // (the listing with no token is not pinned here: where apps sign in it lists every tool, round 2, A)
        HttpResponse<String> called = ask(base, "198.51.100.1", "POST", "/mcp", rpc(2, "tools/call", "{\"name\":\"library_quick\",\"arguments\":" + QUICK + "}"));
        assertEquals(200, called.statusCode(), called.body());
        assertFalse(called.headers().firstValue("WWW-Authenticate").isPresent());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", M.readTree(called.body()).path("result").path("structuredContent").path("answer").asText(), called.body());
        HttpResponse<String> route = ask(base, "198.51.100.1", "POST", "/v1/quick", QUICK);
        assertEquals(200, route.statusCode(), route.body());
        assertFalse(route.headers().firstValue("WWW-Authenticate").isPresent());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", M.readTree(route.body()).path("answer").asText());
        assertEquals("403 " + JSON + " auth=- {\"error\":{\"code\":\"forbidden\",\"message\":\"That needs an account. Sign in at " + SITE + "/login, or send a key a signed-in person made: Authorization: Bearer rz_… Without an account this service answers: library_quick.\",\"sign_in\":\"" + SITE + "/login\"}}",
                seen(ask(base, "198.51.100.1", "POST", "/v1/status", "{}")));
        // free calls off: the REST route's refusal, a key that matches nothing at the MCP address
        set(FreeCalls.SETTING, null);
        String nobody = "{\"error\":{\"code\":\"forbidden\",\"message\":\"Sign in at " + SITE + "/login, or send a key a signed-in person made: Authorization: Bearer rz_…\"}}";
        assertEquals("403 " + JSON + " auth=- " + nobody, seen(ask(base, "198.51.100.2", "POST", "/v1/status", "{}")));
        assertEquals("403 " + JSON + " auth=- {\"error\":{\"code\":\"forbidden\",\"message\":\"That key does not match any this service made, or it was revoked. The person it belonged to makes a new one on their account page.\"}}",
                seen(ask(base, "198.51.100.2", "POST", "/mcp", rpc(1, "tools/list", null), "Authorization", "Bearer " + ApiKeys.PREFIX + "nothing")));
        // a key and a browser's session: their library, as before
        AccountService.Made made = svc.newAccount("Ada", "", false, "test");
        String key = store.mintKey(made.account().id(), made.library().id(), "write", "a program").secret();
        assertEquals("200 " + JSON + " auth=- " + listing(1, AgentTools.UNSET, true), seen(ask(base, "198.51.100.3", "POST", "/mcp", rpc(1, "tools/list", null), "Authorization", "Bearer " + key)));
        HttpResponse<String> status = ask(base, "198.51.100.3", "POST", "/v1/status", "{}", "Authorization", "Bearer " + key);
        assertEquals(200, status.statusCode(), status.body());
        assertEquals(made.library().id(), M.readTree(status.body()).path("library_id").asText(), status.body());
        String session = store.newSession(made.account().id(), "", "a browser", 1);
        HttpResponse<String> browser = ask(base, "198.51.100.3", "GET", "/v1/status", "", "Cookie", AccountService.COOKIE + "=" + session);
        assertEquals(200, browser.statusCode(), browser.body());
        assertEquals(made.library().id(), M.readTree(browser.body()).path("library_id").asText(), browser.body());
    }

    @Test
    void whereAppsCannotSignInACallerWithNoAccountIsRefusedAtTheMcpAddressAsBefore(@TempDir Path tmp) throws Exception {
        start(tmp, "http://service.example");   // plain http: apps do not sign in here
        String nobody = "{\"error\":{\"code\":\"forbidden\",\"message\":\"Sign in at http://service.example/login, or send a key a signed-in person made: Authorization: Bearer rz_…\"}}";
        for (String path : List.of("/mcp", "/rpc", "/.well-known/oauth-protected-resource", "/.well-known/oauth-authorization-server", "/oauth/token", "/oauth/register"))
            assertEquals("403 " + JSON + " auth=- " + nobody, seen(ask(svc.url(), "198.51.100.4", "POST", path, rpc(1, "tools/list", null))), path);
        assertEquals("403 " + JSON + " auth=- {\"error\":{\"code\":\"forbidden\",\"message\":\"That key does not match any this service made, or it was revoked. The person it belonged to makes a new one on their account page.\"}}",
                seen(ask(svc.url(), "198.51.100.4", "POST", "/mcp", rpc(1, "tools/list", null), "Authorization", "Bearer rzo_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")), "a token of an app is no key here");
        HttpResponse<String> page = ask(svc.url(), "198.51.100.4", "GET", "/oauth/authorize?response_type=code&client_id=x", "", "Accept", "text/html");
        assertEquals(303, page.statusCode());
        assertEquals("/login", page.headers().firstValue("Location").orElse(""));
        // free calls on, apps not signing in: the free door lists the free tool alone at both addresses, and a tool that needs an account is
        // the JSON-RPC refusal with 200, as today (pinned before round 2's A, which lists every tool where apps sign in)
        set(FreeCalls.SETTING, "on");
        assertEquals("200 " + JSON + " auth=- " + listing(1, List.of("library_quick"), true), seen(ask(svc.url(), "198.51.100.5", "POST", "/mcp", rpc(1, "tools/list", null))));
        assertEquals("200 " + JSON + " auth=- " + listing(1, List.of("library_quick"), false), seen(ask(svc.url(), "198.51.100.5", "POST", "/rpc", rpc(1, "tools/list", null))));
        assertEquals("200 " + JSON + " auth=- {\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-32003,\"message\":\"That needs an account. Sign in at http://service.example/login, or send a key a signed-in person made: Authorization: Bearer rz_… Without an account this service answers: library_quick.\",\"data\":{\"code\":\"forbidden\",\"sign_in\":\"http://service.example/login\"}}}",
                seen(ask(svc.url(), "198.51.100.5", "POST", "/mcp", rpc(2, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"x\"}}"))));
    }

    @Test
    void aLibraryOfOnesOwnAnswersTheAddressesSignInAddsAsBefore(@TempDir Path tmp) throws Exception {
        LibraryStore lib = new LibraryStore(tmp.resolve("lib")); lib.init();
        LibrarianDaemon d = LibrarianDaemon.start(lib, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
        String base = "http://127.0.0.1:" + d.port();
        try {
            List<String> seen = new ArrayList<>();
            for (String[] r : new String[][]{{"GET", "/.well-known/oauth-protected-resource"}, {"GET", "/.well-known/oauth-protected-resource/mcp"}, {"GET", "/.well-known/oauth-authorization-server"},
                    {"GET", "/oauth/authorize?response_type=code&client_id=x"}, {"POST", "/oauth/token"}, {"POST", "/oauth/register"}, {"POST", "/oauth/revoke"}}) {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + r[1]));
                if (r[0].equals("GET")) b.GET(); else b.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("grant_type=authorization_code&code=x"));
                seen.add(r[0] + " " + r[1] + " -> " + seen(c.send(b.build(), HttpResponse.BodyHandlers.ofString())));
            }
            HttpResponse<String> token = c.send(HttpRequest.newBuilder(URI.create(base + "/mcp")).header("Content-Type", "application/json").header("Authorization", "Bearer rzo_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                    .POST(HttpRequest.BodyPublishers.ofString(rpc(1, "tools/list", null))).build(), HttpResponse.BodyHandlers.ofString());
            seen.add("POST /mcp with a token of an app -> " + seen(token));
            assertEquals(PINNED_OWN, seen);
        } finally { d.stop(); }
    }

    /** What a library of one's own answered on 2026-12-05, before sign-in from an app was built. */
    static final List<String> PINNED_OWN = List.of(
            "GET /.well-known/oauth-protected-resource -> 404 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"not_found\",\"message\":\"Nothing is served at GET /.well-known/oauth-protected-resource.\"}}",
            "GET /.well-known/oauth-protected-resource/mcp -> 404 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"not_found\",\"message\":\"Nothing is served at GET /.well-known/oauth-protected-resource/mcp.\"}}",
            "GET /.well-known/oauth-authorization-server -> 404 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"not_found\",\"message\":\"Nothing is served at GET /.well-known/oauth-authorization-server.\"}}",
            "GET /oauth/authorize?response_type=code&client_id=x -> 404 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"not_found\",\"message\":\"Nothing is served at GET /oauth/authorize.\"}}",
            "POST /oauth/token -> 400 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"invalid_args\",\"message\":\"The request body is not JSON.\"}}",
            "POST /oauth/register -> 400 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"invalid_args\",\"message\":\"The request body is not JSON.\"}}",
            "POST /oauth/revoke -> 400 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"invalid_args\",\"message\":\"The request body is not JSON.\"}}",
            "POST /mcp with a token of an app -> 403 application/json; charset=utf-8 auth=- {\"error\":{\"code\":\"forbidden\",\"message\":\"That token does not match any user. The library owner makes tokens with `researchzosho reader token <did>`.\"}}");
}
