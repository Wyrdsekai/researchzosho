package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.mcp.McpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The free try, then sign-in (2026-12-05, the owner's point 4): an app with no sign-in keeps using the free calls at the MCP addresses;
 * when one is refused because it needs an account (a tool that is not free, the free calls used up, free calls off) the answer is 401 with
 * the challenge that makes an app open the sign-in, its body today's. The library marks such an answer for the service ({@link
 * AppSignIn#MARK}), which reads the mark for a caller with no account alone and passes it to nobody; a stand-in library that marks every
 * answer shows nothing else can set it. Where apps do not sign in, every answer is as before (AppSignInPinTest pins them).
 */
class AppFreeTryTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String QUICK = "{\"question\":\"When was the Brooklyn Bridge opened?\"}";

    AccountStore store; AccountService svc;
    final Map<String, String> settings = new LinkedHashMap<>();
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();

    void start(Path tmp, String address, Function<String, LibraryRunner> runner) throws Exception {
        settings.put(AccountService.ROOT, tmp.resolve("accounts").toString());
        settings.put("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:1");
        settings.put(AccountService.ADDRESS, address);
        settings.put(FreeCalls.SETTING, "on");
        Config.provide(settings);
        Proxy.OVERRIDE = FreeCallsTest.PROXY;
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
        AtomicLong clock = new AtomicLong(1_000);
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), () -> clock.addAndGet(5), new Semaphore(2), q2 -> ContentOffer.Harm.NONE);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, runner);
    }

    void start(Path tmp, String address) throws Exception { start(tmp, address, self -> new AccountServiceTest.Here(self)); }

    void set(String key, String value) { if (value == null) settings.remove(key); else settings.put(key, value); Config.provide(settings); }

    @AfterEach void stop() {
        if (svc != null) svc.stop();
        if (store != null) store.close();
        Config.provide(Map.of());
        Proxy.OVERRIDE = null;
        LibraryProtocol.QUICK_PARTS = null;
    }

    HttpResponse<String> ask(String from, String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + path)).header("X-Forwarded-For", from).header("X-Forwarded-Proto", "https");
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        if (method.equals("GET")) b.GET(); else b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).localAddress(InetAddress.getByName(FreeCallsTest.PROXY)).build().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String rpc(int id, String method, String params) { return AppSignInTest.rpc(id, method, params); }
    static String call(int id, String tool, String args) { return rpc(id, "tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + args + "}"); }

    static String challenge(String path) { return "Bearer resource_metadata=\"https://service.example/.well-known/oauth-protected-resource" + path + "\", scope=\"read write\""; }

    /** A body with the address it names written as one, and a wait as one: what two runs at two addresses share. */
    static String same(String body) { return body.replace("http://service.example", "https://service.example").replaceAll("in \\d+ (hours|minutes|seconds|hour|minute|second)", "in a while"); }

    @Test
    void whenTheFreeCallsRunOutTheMcpAnswerIs401WithTodaysBody(@TempDir Path tmp) throws Exception {
        start(tmp, "http://service.example");   // apps do not sign in here: today's answers
        set(RateLimits.Limit.FREE.setting(), "1 per day");
        assertEquals(200, ask("198.51.100.1", "POST", "/mcp", call(1, "library_quick", QUICK)).statusCode());
        HttpResponse<String> before = ask("198.51.100.1", "POST", "/mcp", call(2, "library_quick", QUICK));
        assertEquals(200, before.statusCode(), before.body());
        assertTrue(M.readTree(before.body()).path("result").path("structuredContent").path("said").asText().startsWith("This address has used its free calls."), before.body());
        set(AccountService.ADDRESS, "https://service.example");   // apps sign in here now
        HttpResponse<String> first = ask("198.51.100.2", "POST", "/mcp", call(1, "library_quick", QUICK));
        assertEquals(200, first.statusCode(), "a free call that remains is answered as before: " + first.body());
        assertFalse(first.headers().firstValue("WWW-Authenticate").isPresent());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", M.readTree(first.body()).path("result").path("structuredContent").path("answer").asText());
        HttpResponse<String> used = ask("198.51.100.2", "POST", "/mcp", call(2, "library_quick", QUICK));
        assertEquals(401, used.statusCode(), used.body());
        assertEquals(challenge("/mcp"), used.headers().firstValue("WWW-Authenticate").orElse(""));
        assertEquals(same(before.body()).replaceAll("\"usd\":[0-9.]+,?", ""), same(used.body()).replaceAll("\"usd\":[0-9.]+,?", ""), "the body is today's, word for word");
        assertFalse(used.headers().firstValue(AppSignIn.MARK).isPresent(), "the mark never leaves the service");
        // the pool used up: the same, at /rpc too
        set(RateLimits.Limit.FREE.setting(), null);
        set(RateLimits.Limit.FREE_TOTAL.setting(), "2 per day");   // the two calls answered above are the pool's two
        HttpResponse<String> pool = ask("198.51.100.3", "POST", "/rpc", call(3, "library_quick", QUICK));
        assertEquals(401, pool.statusCode(), pool.body());
        assertEquals(challenge("/rpc"), pool.headers().firstValue("WWW-Authenticate").orElse(""));
        assertTrue(M.readTree(pool.body()).path("result").path("structuredContent").path("said").asText().startsWith("This service has given all its free calls for now."), pool.body());
        // the REST route: as before
        HttpResponse<String> rest = ask("198.51.100.3", "POST", "/v1/quick", QUICK);
        assertEquals(200, rest.statusCode(), rest.body());
        assertFalse(rest.headers().firstValue("WWW-Authenticate").isPresent());
    }

    @Test
    void aCallThatNeedsAnAccountIs401AtBothAddressesAndTheListingAndTheGreetingAreAsBefore(@TempDir Path tmp) throws Exception {
        start(tmp, "https://service.example");
        HttpResponse<String> research = ask("198.51.100.10", "POST", "/mcp", call(1, "library_research", "{\"question\":\"x\"}"));
        assertEquals(401, research.statusCode(), research.body());
        assertEquals(challenge("/mcp"), research.headers().firstValue("WWW-Authenticate").orElse(""));
        JsonNode e = M.readTree(research.body()).path("error");
        assertEquals(-32003, e.path("code").asInt());
        assertEquals("That needs an account. Sign in at https://service.example/login, or send a key a signed-in person made: Authorization: Bearer rz_… Without an account this service answers: library_quick.", e.path("message").asText());
        assertEquals("https://service.example/login", e.path("data").path("sign_in").asText());
        HttpResponse<String> status = ask("198.51.100.10", "POST", "/rpc", call(2, "library_status", "{}"));
        assertEquals(401, status.statusCode(), status.body());
        assertEquals(401, ask("198.51.100.10", "POST", "/rpc", rpc(3, "resources/list", "{}")).statusCode(), "anything but the free methods needs an account");
        for (String m : List.of("tools/list", "initialize", "ping")) {
            HttpResponse<String> r = ask("198.51.100.10", "POST", "/mcp", rpc(4, m, "{}"));
            assertEquals(200, r.statusCode(), m + ": " + r.body());
            assertFalse(r.headers().firstValue("WWW-Authenticate").isPresent(), m);
        }
        // a model named by a caller with no account is refused as before: it does not need an account, it needs the model left out
        HttpResponse<String> named = ask("198.51.100.10", "POST", "/mcp", call(5, "library_quick", "{\"question\":\"When was the Brooklyn Bridge opened?\",\"model\":\"a-dear-one\"}"));
        assertEquals(200, named.statusCode(), named.body());
        // a notification: 202, as before
        assertEquals(202, ask("198.51.100.10", "POST", "/mcp", "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").statusCode());
    }

    @Test
    void withFreeCallsOffACallWithNoTokenAtTheMcpAddressesIs401AndEverythingElseIsAsBefore(@TempDir Path tmp) throws Exception {
        start(tmp, "https://service.example");
        set(FreeCalls.SETTING, null);
        String nobody = "{\"error\":{\"code\":\"forbidden\",\"message\":\"Sign in at https://service.example/login, or send a key a signed-in person made: Authorization: Bearer rz_…\"}}";
        for (String path : List.of("/mcp", "/rpc")) {
            HttpResponse<String> r = ask("198.51.100.20", "POST", path, rpc(1, "tools/list", null));
            assertEquals(401, r.statusCode(), path);
            assertEquals(challenge(path), r.headers().firstValue("WWW-Authenticate").orElse(""));
            assertEquals(nobody, r.body(), "today's body");
            assertEquals(401, ask("198.51.100.20", "GET", path, "").statusCode(), "a program's GET too");
        }
        HttpResponse<String> page = ask("198.51.100.20", "GET", "/mcp", "", "Accept", "text/html");
        assertEquals(303, page.statusCode(), "a browser is sent to the sign-in page, as before");
        HttpResponse<String> rest = ask("198.51.100.20", "POST", "/v1/status", "{}");
        assertEquals(403, rest.statusCode());
        assertEquals(nobody, rest.body());
        assertFalse(rest.headers().firstValue("WWW-Authenticate").isPresent(), "the REST routes are unchanged");
        // a credential that is no bearer at all: no account, 401 at the MCP address
        assertEquals(401, ask("198.51.100.20", "POST", "/mcp", rpc(1, "tools/list", null), "Authorization", "Basic YTpi").statusCode());
    }

    static List<String> names(JsonNode envelope) { List<String> out = new ArrayList<>(); for (JsonNode t : envelope.path("result").path("tools")) out.add(t.path("name").asText()); return out; }

    @Test
    void whereAppsSignInACallerWithNoAccountIsListedEveryToolAndEachThatNeedsAnAccountIs401(@TempDir Path tmp) throws Exception {
        start(tmp, "https://service.example");
        // at /mcp: the seven, in their order, each as the agents' address shows it
        JsonNode mcp = M.readTree(ask("198.51.100.70", "POST", "/mcp", rpc(1, "tools/list", null)).body());
        assertEquals(AgentTools.UNSET, names(mcp), mcp.toString());
        for (JsonNode t : mcp.path("result").path("tools")) {
            JsonNode whole = null;
            for (JsonNode w : McpServer.allTools()) if (w.path("name").asText().equals(t.path("name").asText())) whole = w;
            assertEquals(McpServer.agentsForm((ObjectNode) whole), t, t.path("name").asText());
        }
        // at /rpc: what a signed-in reader of this service is listed there
        AccountService.Made m = svc.newAccount("Ada", "", false, "test");
        String key = store.mintKey(m.account().id(), m.library().id(), "read", "a program").secret();
        JsonNode nobody = M.readTree(ask("198.51.100.70", "POST", "/rpc", rpc(2, "tools/list", null)).body());
        JsonNode reader = M.readTree(ask("198.51.100.71", "POST", "/rpc", rpc(2, "tools/list", null), "Authorization", "Bearer " + key).body());
        assertEquals(reader.path("result").path("tools"), nobody.path("result").path("tools"));
        assertTrue(names(nobody).size() > AgentTools.UNSET.size(), names(nobody).toString());
        // a call of each of the six that are not free: the 401 that starts an app's sign-in; the free one served
        for (String tool : AgentTools.UNSET) {
            HttpResponse<String> r = ask("198.51.100.72", "POST", "/mcp", call(3, tool, tool.equals("library_quick") ? QUICK : "{}"));
            if (tool.equals("library_quick")) {
                assertEquals(200, r.statusCode(), r.body());
                assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", M.readTree(r.body()).path("result").path("structuredContent").path("answer").asText());
                continue;
            }
            assertEquals(401, r.statusCode(), tool + ": " + r.body());
            assertEquals(challenge("/mcp"), r.headers().firstValue("WWW-Authenticate").orElse(""), tool);
            assertTrue(M.readTree(r.body()).path("error").path("message").asText().startsWith("That needs an account."), r.body());
        }
        // with app sign-in off, the listing is the free tool alone again, at once (AppSignInPinTest pins it in full)
        set(AppSignIn.SETTING, "off");
        assertEquals(List.of("library_quick"), names(M.readTree(ask("198.51.100.73", "POST", "/mcp", rpc(4, "tools/list", null)).body())));
    }

    @Test
    void theHeadOfAWatchedAnswerIsKnownOnceItHasGoneOut() throws Exception {
        Hangup.Ticks was = Hangup.TICKS;
        AtomicReference<BooleanSupplier> tick = new AtomicReference<>();
        Hangup.TICKS = (ms, t) -> { tick.set(t); return () -> { }; };
        try {
            Map<String, Object> shared = new HashMap<>();
            HangupOwnExchangeTest.Shared first = new HangupOwnExchangeTest.Shared(shared), second = new HangupOwnExchangeTest.Shared(shared);
            assertFalse(Hangup.headSent(first), "a call that is not watched");
            Hangup.watch(first, "A quick answer", () -> {
                assertFalse(Hangup.headSent(first), "watched, nothing sent yet: a mark may still be set");
                Hangup.begun();
                assertTrue(tick.get().getAsBoolean(), "a blank went out");
                assertTrue(Hangup.headSent(first), "the head went out with it: no mark is set from now on");
                assertFalse(Hangup.headSent(second), "and of another request, nothing");
                return null;
            });
        } finally { Hangup.TICKS = was; }
    }

    // ---- the mark: read for the callers it concerns, and passed to nobody ----

    /** A library that marks every answer, and keeps what it was sent. */
    static final class Marking implements LibraryRunner {
        final HttpServer server; volatile String mark = AppSignIn.SIGN_IN; final List<String> heard = new CopyOnWriteArrayList<>();
        Marking() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", x -> {
                x.getRequestHeaders().forEach((k, v) -> heard.add(k.toLowerCase() + ": " + String.join(",", v)));
                x.getRequestBody().readAllBytes();
                byte[] b = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}".getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.getResponseHeaders().set(AppSignIn.MARK, mark);
                x.sendResponseHeaders(200, b.length);
                try (OutputStream os = x.getResponseBody()) { os.write(b); }
            });
            server.start();
        }
        @Override public String ensure(AccountStore.Library library) { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        @Override public void lost(String libraryId) { }
        @Override public void stopAll() { server.stop(0); }
    }

    @Test
    void theMarkIsReadForACallerWithNoAccountAloneAndNeverPassedOn(@TempDir Path tmp) throws Exception {
        Marking lib = new Marking();
        start(tmp, "https://service.example", self -> lib);
        AccountService.Made m = svc.newAccount("Ada", "", false, "test");
        String key = store.mintKey(m.account().id(), m.library().id(), "read", "a program").secret();
        String session = store.newSession(m.account().id(), "", "a browser", 1);
        for (String mark : List.of(AppSignIn.SIGN_IN, AppSignIn.WRITE)) {
            lib.mark = mark;
            // a key, a session: the answer as the library gave it, without the mark
            HttpResponse<String> k = ask("198.51.100.30", "POST", "/mcp", rpc(1, "tools/list", null), "Authorization", "Bearer " + key, AppSignIn.MARK, "sign-in");
            assertEquals(200, k.statusCode(), mark);
            assertFalse(k.headers().firstValue(AppSignIn.MARK).isPresent());
            assertFalse(k.headers().firstValue("WWW-Authenticate").isPresent());
            HttpResponse<String> s = ask("198.51.100.30", "GET", "/v1/status", "", "Cookie", AccountService.COOKIE + "=" + session);
            assertEquals(200, s.statusCode(), mark);
            assertFalse(s.headers().firstValue(AppSignIn.MARK).isPresent());
            // a caller with no account: at an MCP address, the sign-in mark alone makes a 401; at a REST route nothing
            HttpResponse<String> free = ask("198.51.100.31", "POST", "/mcp", rpc(1, "tools/list", null));
            assertEquals(mark.equals(AppSignIn.SIGN_IN) ? 401 : 200, free.statusCode(), mark);
            assertFalse(free.headers().firstValue(AppSignIn.MARK).isPresent());
            HttpResponse<String> route = ask("198.51.100.31", "POST", "/v1/quick", QUICK);
            assertEquals(200, route.statusCode(), mark);
            assertFalse(route.headers().firstValue("WWW-Authenticate").isPresent());
        }
        // an app's connection: a sign-in mark is no 401 for it (it has signed in); a write mark is its insufficient scope
        store.appCodePut("h-app", "{}", System.currentTimeMillis());
        String access = AppSignIn.ACCESS + "an-access-token-of-this-test-0123456789abcdef";
        assertTrue(store.appCodeRedeem("h-app", new AccountStore.AppConnection("C-app", m.account().id(), m.library().id(), "read", "rzc_x", "An app", "assistant.example", "https://service.example/mcp", System.currentTimeMillis(), System.currentTimeMillis()),
                AppSignIn.hash(access), System.currentTimeMillis() + 3_600_000L, AppSignIn.hash("rzr_x"), System.currentTimeMillis()));
        lib.mark = AppSignIn.SIGN_IN;
        HttpResponse<String> app = ask("198.51.100.33", "POST", "/mcp", rpc(1, "tools/list", null), "Authorization", "Bearer " + access);
        assertEquals(200, app.statusCode(), app.body());
        assertFalse(app.headers().firstValue("WWW-Authenticate").isPresent());
        lib.mark = AppSignIn.WRITE;
        assertEquals(403, ask("198.51.100.33", "POST", "/mcp", rpc(1, "tools/list", null), "Authorization", "Bearer " + access).statusCode());
        // a caller's own mark is never sent to a library
        for (String h : lib.heard) assertFalse(h.startsWith(AppSignIn.MARK.toLowerCase() + ":"), h);
        // where apps do not sign in, the mark changes nothing for anyone
        lib.mark = AppSignIn.SIGN_IN;
        set(AppSignIn.SETTING, "off");
        assertEquals(200, ask("198.51.100.32", "POST", "/mcp", rpc(1, "tools/list", null)).statusCode());
    }

    @Test
    void theLibraryMarksOnlyARefusalForWantOfAnAccountOrOfWriting(@TempDir Path tmp) throws Exception {
        Vouching.Free free = new Vouching.Free(List.of("library_quick"), "https://service.example/login");
        Patrons.Patron reads = new Patrons.Patron("did:rz:a1", "Ann", Patrons.KEY_READ), writes = new Patrons.Patron("did:rz:a1", "Ann", Patrons.KEY);
        ObjectNode needs = (ObjectNode) M.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32003,\"message\":" + M.writeValueAsString(FreeCalls.needsAccount(free.signIn(), free.tools())) + ",\"data\":{\"code\":\"forbidden\",\"sign_in\":\"https://service.example/login\"}}}");
        assertEquals(AppSignIn.SIGN_IN, AppSignIn.mark(needs, free, null));
        assertEquals(AppSignIn.SIGN_IN, AppSignIn.mark((ObjectNode) M.readTree("{\"result\":{\"structuredContent\":{\"answer\":\"\",\"said\":\"x\",\"sign_in\":\"s\"}}}"), free, null), "the count used up");
        assertNull(AppSignIn.mark((ObjectNode) M.readTree("{\"result\":{\"structuredContent\":{\"answer\":\"y\",\"deeper\":{\"sign_in\":\"s\"}}}}"), free, null), "an answer with its offer of a research run is no refusal");
        assertNull(AppSignIn.mark((ObjectNode) M.readTree("{\"error\":{\"code\":-32003,\"message\":\"A caller with no account is answered by this service's own model.\",\"data\":{\"sign_in\":\"s\"}}}"), free, null));
        assertNull(AppSignIn.mark((ObjectNode) M.readTree("{\"error\":{\"code\":-32003,\"message\":\"This key reads only. A key that writes is made on the Keep page.\"}}"), free, reads), "a free caller is never marked for writing");
        ObjectNode readsOnly = (ObjectNode) M.readTree("{\"error\":{\"code\":-32003,\"message\":\"This key reads only. A key that writes is made on the Keep page, or with researchzosho keys new --write.\",\"data\":{\"code\":\"forbidden\"}}}");
        assertEquals(AppSignIn.WRITE, AppSignIn.mark(readsOnly, null, reads));
        assertNull(AppSignIn.mark(readsOnly, null, writes));
        assertNull(AppSignIn.mark((ObjectNode) M.readTree("{\"error\":{\"code\":-32003,\"message\":\"This address is for assistants and offers library_quick. library_status is at /rpc on the same address, with every other tool.\"}}"), null, reads), "the agents' address's own refusal is no want of writing");
        assertNull(AppSignIn.mark(null, free, reads));
        // the daemon under a service marks its answer; a library of one's own never
        FreeReaderDoorTest.Daemon l = FreeReaderDoorTest.daemon(tmp);
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        try {
            HttpResponse<String> r = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", call(1, "library_research", "{\"question\":\"x\"}")), l.free(List.of("library_quick")));
            assertEquals(AppSignIn.SIGN_IN, r.headers().firstValue(AppSignIn.MARK).orElse(""), r.body());
            String readKey = Statement.sign(l.key().getPrivate(), "k1", Statement.Claims.now(FreeReaderDoorTest.SERVICE, l.here(), "a1", "Ann", Statement.WRITE, Statement.KEY_READ));
            HttpResponse<String> w = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", call(2, "library_research", "{\"question\":\"x\"}")), readKey);
            assertEquals(AppSignIn.WRITE, w.headers().firstValue(AppSignIn.MARK).orElse(""), w.body());
            HttpResponse<String> list = VouchedEveryRouteTest.send(c, l.base(), new VouchedEveryRouteTest.Ask("POST", "/mcp", rpc(3, "tools/list", null)), readKey);
            assertFalse(list.headers().firstValue(AppSignIn.MARK).isPresent(), "an answer that refuses nothing carries none");
        } finally { l.d().stop(); }
        LibraryStore own = new LibraryStore(tmp.resolve("own")); own.init();
        LibrarianDaemon d = LibrarianDaemon.start(own, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1, -1);
        try {
            Patrons.set(own, "did:key:zReader", "A reader", Patrons.Level.write);
            String readKey = ApiKeys.mint(own, "did:key:zReader", "a script", Patrons.Level.read).secret();   // the very refusal the service would read as "write"
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + d.port() + "/mcp")).header("Content-Type", "application/json").header("Authorization", "Bearer " + readKey)
                    .POST(HttpRequest.BodyPublishers.ofString(call(1, "library_research", "{\"question\":\"x\"}"))).build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(M.readTree(r.body()).path("error").path("message").asText().startsWith(AppSignIn.READS_ONLY), r.body());
            assertFalse(r.headers().firstValue(AppSignIn.MARK).isPresent(), "a library of one's own marks nothing");
        } finally { d.stop(); }
    }

}
