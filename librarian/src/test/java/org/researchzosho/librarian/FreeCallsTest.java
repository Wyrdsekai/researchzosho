package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.DatagramChannel;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.function.Function;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Callers with no account (0.8.7), through the account service's own port, with the guest's library running in this process under a
 * statement-checking daemon as a real one does (AccountServiceTest's runner). The quick answer's search, pages and model are the
 * QuickAnswerTest's stand-ins, so nothing leaves the machine; its use is asked for at the service as a real one is, and counted there.
 * The caller's address is told the way a trusted proxy tells it: the test's client speaks from {@link #PROXY}, the one proxy trusted, and
 * says the address in X-Forwarded-For; a library calls the service from 127.0.0.1, which is not a proxy where the machine has a second
 * loopback address.
 */
class FreeCallsTest {
    /**
     * Whether this machine answers at a second loopback address, 127.0.0.2: every Linux does (all of 127.0.0.0/8 is its loopback); a
     * Mac does not, its loopback being 127.0.0.1 alone (2026-12-07: every call from 127.0.0.2 there was refused before it was sent).
     */
    static final boolean TWO_LOOPBACKS = bindsAt("127.0.0.2");

    /**
     * Where the test's callers speak from, as the one proxy the service trusts. The service knows a proxy by the connection's own address
     * alone, matched against the setting ({@link Proxy#OVERRIDE} here); a test sets the setting but not the address a connection comes
     * from. Where the machine has 127.0.0.2 the proxy speaks from it, and a library's own calls from 127.0.0.1 are not the proxy's;
     * on a Mac both are 127.0.0.1, as a router on the same computer as its libraries is, and these tests hold the same there.
     */
    static final String PROXY = TWO_LOOPBACKS ? "127.0.0.2" : "127.0.0.1";

    /** Whether a socket of this process can take an address as its own: bound, nothing sent, closed at once. */
    static boolean bindsAt(String address) {
        try (DatagramChannel c = DatagramChannel.open()) { c.bind(new InetSocketAddress(InetAddress.getByName(address), 0)); return true; }
        catch (IOException e) { return false; }
    }

    static final ObjectMapper M = new ObjectMapper();
    static final String QUICK = "{\"question\":\"When was the Brooklyn Bridge opened?\"}";

    AccountStore store; AccountService svc; AccountServiceTest.Here runner;
    final Map<String, String> settings = new LinkedHashMap<>();
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final List<Long> ceilings = new ArrayList<>();
    final List<Integer> sources = new ArrayList<>();

    void start(Path tmp) throws Exception {
        settings.put(AccountService.ROOT, tmp.resolve("accounts").toString());
        settings.put("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:1");   // no model of the machine's is ever asked
        Config.provide(settings);
        Proxy.OVERRIDE = PROXY;
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
        AtomicLong clock = new AtomicLong(1_000);
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> {
            synchronized (ceilings) { ceilings.add(l.ceilingMs()); sources.add(l.sources()); }
            return new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), () -> clock.addAndGet(5), new Semaphore(2), q2 -> ContentOffer.Harm.NONE);
        };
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

    /** A caller: from {@link #PROXY}, the trusted proxy, saying the address it forwards for; no redirect followed. */
    static HttpClient client() throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).localAddress(InetAddress.getByName(PROXY)).build();
    }

    HttpResponse<String> ask(String from, String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + path)).header("X-Forwarded-For", from);
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        if (method.equals("GET")) b.GET(); else b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        return client().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> quick(String from) throws Exception { return ask(from, "POST", "/v1/quick", QUICK); }

    static String rpc(int id, String method, String params) { return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\"" + (params == null ? "" : ",\"params\":" + params) + "}"; }

    String signIn() { return svc.address() + "/login"; }

    List<AccountStore.Use> guestUses() throws Exception { AccountStore.Guest g = store.guestNow(); return g == null ? List.of() : store.uses(g.account(), 0); }

    /** Every answer a request with nothing that says who it is gets, as bytes: what "off" must leave exactly as it was. */
    List<String> answersOfNobody() throws Exception {
        List<String> out = new ArrayList<>();
        for (String[] r : new String[][]{{"POST", "/v1/quick", QUICK}, {"POST", "/rpc", rpc(1, "tools/list", null)}, {"POST", AgentTools.PATH, rpc(1, "tools/list", null)}, {"POST", "/v1/status", "{}"}, {"GET", "/v1/account/usage", ""}, {"GET", "/v1/library/archive", ""}, {"GET", "/", ""}}) {
            HttpResponse<String> a = ask("198.51.100.1", r[0], r[1], r[2]);
            out.add(r[0] + " " + r[1] + " -> " + a.statusCode() + " " + a.headers().firstValue("Location").orElse("") + " " + a.body());
        }
        HttpResponse<String> page = ask("198.51.100.1", "GET", "/", "", "Accept", "text/html");
        out.add("page -> " + page.statusCode() + " " + page.headers().firstValue("Location").orElse(""));
        return out;
    }

    @Test
    void offIsEveryAnswerAsBeforeAndOnChangesThem(@TempDir Path tmp) throws Exception {
        start(tmp);
        List<String> unset = answersOfNobody();
        set(FreeCalls.SETTING, "off");
        assertEquals(unset, answersOfNobody(), "off answers byte for byte as unset");
        assertNull(store.guestNow(), "no guest is made while free calls are off");
        assertTrue(unset.get(0).contains("403") && unset.get(0).contains("Sign in at " + svc.address() + "/login, or send a key"), unset.get(0));
        set(FreeCalls.SETTING, "on");
        List<String> on = answersOfNobody();
        assertNotEquals(unset.get(0), on.get(0), "the instrument sees a difference: a free call is answered");
        assertTrue(on.get(0).startsWith("POST /v1/quick -> 200"), on.get(0));
        assertEquals(unset.get(unset.size() - 1), on.get(on.size() - 1), "a browser's page goes to the sign-in page, on or off");
    }

    @Test
    void anyKeyOrSessionIsNeverFreeGoodOrNot(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        for (String key : List.of("Bearer rz_not-a-key", "Bearer something")) {   // a key that is no good is refused as today
            HttpResponse<String> bad = ask("198.51.100.2", "POST", "/v1/quick", QUICK, "Authorization", key);
            assertEquals(403, bad.statusCode()); assertTrue(bad.body().contains("does not match any this service made"), bad.body());
        }
        for (String[] h : new String[][]{{"Authorization", "Basic YWJjOmRlZg=="}, {"Authorization", "Token x"}, {"Cookie", AccountService.COOKIE + "=a-session-that-is-gone"}, {"Cookie", AccountService.COOKIE + "="}}) {
            HttpResponse<String> r = ask("198.51.100.2", "POST", "/v1/quick", QUICK, h[0], h[1]);
            assertEquals(403, r.statusCode(), h[0] + ": " + h[1] + " " + r.body());
            assertTrue(r.body().contains("Sign in at " + svc.address() + "/login, or send a key"), "today's sentence for " + h[1] + ": " + r.body());
            assertFalse(r.body().contains("Without an account"), r.body());
        }
        assertTrue(guestUses().isEmpty(), "nothing was started for them");
    }

    @Test
    void theServiceOpensOnlyTheFreeToolsAndWakesNoLibraryForAnythingElse(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        for (String[] r : new String[][]{{"POST", "/v1/status", "{}"}, {"GET", "/v1/status", ""}, {"POST", "/v1/verify", "{}"}, {"POST", "/v1/search", "{}"}, {"GET", "/v1/jobs", ""}, {"POST", "/v1/research", "{}"}, {"GET", "/v1/account/usage", ""}, {"GET", "/v1/library/archive", ""}, {"POST", "/chat", "{}"}, {"GET", "/no/such/thing", ""}, {"GET", "/v1/quick", ""}}) {
            HttpResponse<String> a = ask("198.51.100.3", r[0], r[1], r[2]);
            assertEquals(403, a.statusCode(), r[0] + " " + r[1] + ": " + a.body());
            JsonNode e = M.readTree(a.body()).path("error");
            assertEquals("forbidden", e.path("code").asText());
            assertEquals("That needs an account. Sign in at " + signIn() + ", or send a key a signed-in person made: Authorization: Bearer rz_… Without an account this service answers: library_quick.", e.path("message").asText());
            assertEquals(signIn(), e.path("sign_in").asText());
        }
        assertTrue(runner.up.isEmpty(), "no library was woken for them: " + runner.up.keySet());
        HttpResponse<String> page = ask("198.51.100.3", "GET", "/v1/status", "", "Accept", "text/html");
        assertEquals(303, page.statusCode()); assertEquals("/login", page.headers().firstValue("Location").orElse(""));
        // the MCP address goes on, and its own door holds it to the free tools
        JsonNode init = M.readTree(ask("198.51.100.3", "POST", "/rpc", rpc(1, "initialize", "{}")).body());
        assertEquals("researchzosho", init.path("result").path("serverInfo").path("name").asText(), init.toString());
        JsonNode list = M.readTree(ask("198.51.100.3", "POST", "/rpc", rpc(2, "tools/list", null)).body());
        List<String> names = new ArrayList<>(); for (JsonNode t : list.path("result").path("tools")) names.add(t.path("name").asText());
        assertEquals(List.of("library_quick"), names);
        for (String[] r : new String[][]{{"tools/call", "{\"name\":\"library_search\",\"arguments\":{\"query\":\"bridges\"}}"}, {"tools/call", "{\"name\":\"library_verify\",\"arguments\":{}}"}, {"resources/list", "{}"}, {"resources/read", "{\"uri\":\"library://status\"}"}, {"prompts/list", "{}"}, {"no/such/method", "{}"}}) {
            JsonNode e = M.readTree(ask("198.51.100.3", "POST", "/rpc", rpc(3, r[0], r[1])).body()).path("error");
            assertEquals(-32003, e.path("code").asInt(), r[0] + " " + r[1] + ": " + e);
            assertTrue(e.path("message").asText().startsWith("That needs an account."), e.toString());
            assertEquals("forbidden", e.path("data").path("code").asText());
            assertEquals(signIn(), e.path("data").path("sign_in").asText());
        }
        assertTrue(guestUses().isEmpty(), "a list, a greeting and the refusals cost nothing");
        JsonNode called = M.readTree(ask("198.51.100.3", "POST", "/rpc", rpc(4, "tools/call", "{\"name\":\"library_quick\",\"arguments\":" + QUICK + "}")).body());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", called.path("result").path("structuredContent").path("answer").asText(), called.toString());
        assertEquals(1, guestUses().size(), "the call is counted where its use starts");
    }

    @Test
    void theAgentsAddressGoesOnAsRpcDoesWithTheFreeToolsThatAreTheAgentsToo(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        set(FreeCalls.TOOLS, "library_quick, library_verify");
        set(AgentTools.SETTING, "library_quick, library_research");
        JsonNode list = M.readTree(ask("198.51.100.4", "POST", AgentTools.PATH, rpc(1, "tools/list", null)).body());
        List<String> names = new ArrayList<>(); for (JsonNode t : list.path("result").path("tools")) names.add(t.path("name").asText());
        assertEquals(List.of("library_quick"), names, "free and the agents' both: " + list);
        // free but not the agents': it is at /rpc; the agents' but not free: it needs an account
        JsonNode verify = M.readTree(ask("198.51.100.4", "POST", AgentTools.PATH, rpc(2, "tools/call", "{\"name\":\"library_verify\",\"arguments\":{}}")).body()).path("error");
        assertEquals(-32003, verify.path("code").asInt(), verify.toString());
        assertTrue(verify.path("message").asText().contains("library_verify is at /rpc"), verify.toString());
        JsonNode research = M.readTree(ask("198.51.100.4", "POST", AgentTools.PATH, rpc(3, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"x\"}}")).body()).path("error");
        assertTrue(research.path("message").asText().startsWith("That needs an account."), research.toString());
        assertEquals(signIn(), research.path("data").path("sign_in").asText());
        assertTrue(guestUses().isEmpty(), "a list and the refusals cost nothing");
        // a page or a route at another address stays refused at the service's door
        HttpResponse<String> other = ask("198.51.100.4", "POST", "/mcpx", rpc(4, "tools/list", null));
        assertEquals(403, other.statusCode(), other.body());
        // the quick answer there is answered and counted as at /rpc
        JsonNode called = M.readTree(ask("198.51.100.4", "POST", AgentTools.PATH, rpc(5, "tools/call", "{\"name\":\"library_quick\",\"arguments\":" + QUICK + "}")).body());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", called.path("result").path("structuredContent").path("answer").asText(), called.toString());
        assertEquals(1, guestUses().size(), "the call is counted where its use starts");
    }

    @Test
    void anAddressHasFiveCallsInADayAndTheSixthIsToldSo(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        for (int i = 1; i <= 5; i++) {
            HttpResponse<String> r = quick("203.0.113.7");
            assertEquals(200, r.statusCode(), r.body());
            JsonNode j = M.readTree(r.body());
            assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", j.path("answer").asText(), "call " + i + ": " + r.body());
            assertFalse(j.has("sign_in"), "an answer is no refusal: " + r.body());
        }
        JsonNode sixth = M.readTree(quick("203.0.113.7").body());
        assertEquals("", sixth.path("answer").asText());
        String said = sixth.path("said").asText();
        assertTrue(said.startsWith("This address has used its free calls. Sign in at " + signIn() + " to go on, or ask again in "), said);
        assertTrue(said.matches(".* in (23 hours|24 hours)\\."), "the wait until the oldest call ages out: " + said);
        assertEquals(signIn(), sixth.path("sign_in").asText());
        assertEquals(0, sixth.path("spent").path("model_calls").asInt());
        assertEquals(5, guestUses().size(), "the sixth started nothing");
        // another address has its own count; an IPv6 address counts by its first 64 bits
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", M.readTree(quick("203.0.113.8").body()).path("answer").asText());
        for (int i = 0; i < 5; i++) assertEquals(200, quick("2001:db8:1:2::" + (i + 5)).statusCode());
        assertTrue(M.readTree(quick("2001:db8:1:2::ff").body()).path("said").asText().startsWith("This address has used its free calls."), "one /64 is one address");
        // the store holds no caller's address: the counts are kept under a mark of it
        AccountStore.Guest g = store.guestNow();
        assertEquals(5, store.marks(FreeCalls.ADDRESS_KEY + svc.addressMark("203.0.113.7"), 0).size());
        assertTrue(store.marks(FreeCalls.ADDRESS_KEY + "203.0.113.7", 0).isEmpty());
        for (AccountStore.Use u : store.uses(g.account(), 0)) assertFalse((u.said() + u.entry() + u.job()).contains("203.0.113"), u.toString());
    }

    @Test
    void thePoolsCountAndItsDollarsRefuseWithoutTakingFromAnAddress(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        set(RateLimits.Limit.FREE_TOTAL.setting(), "2 per day");
        assertEquals(200, quick("192.0.2.1").statusCode());
        assertEquals(200, quick("192.0.2.2").statusCode());
        JsonNode third = M.readTree(quick("192.0.2.3").body());
        assertTrue(third.path("said").asText().startsWith("This service has given all its free calls for now. Sign in at " + signIn() + " to go on, or ask again in "), third.toString());
        assertEquals(signIn(), third.path("sign_in").asText());
        assertTrue(store.marks(FreeCalls.ADDRESS_KEY + svc.addressMark("192.0.2.3"), 0).isEmpty(), "the pool's no took none of the address's calls");
        // the pool's dollars: a dollar a day unless set, by the UTC day
        set(RateLimits.Limit.FREE_TOTAL.setting(), null);
        AccountStore.Guest g = store.guestNow();
        long now = System.currentTimeMillis();
        store.addUsage(List.of(new AccountStore.Usage(now, g.account(), g.library(), "", "model", "operator", "default", 0, 0, 0, 1, 0, 1_000_000, false)));
        JsonNode broke = M.readTree(quick("192.0.2.4").body());
        String said = broke.path("said").asText();
        assertTrue(said.startsWith("This service has given all its free calls for now."), broke.toString());
        assertTrue(said.endsWith("ask again in " + RateLimits.in(FreeCalls.toNextDay(System.currentTimeMillis())) + ".") || said.endsWith("ask again in " + RateLimits.in(FreeCalls.toNextDay(now)) + "."), "the wait is to the next UTC day: " + said);
        assertTrue(store.marks(FreeCalls.ADDRESS_KEY + svc.addressMark("192.0.2.4"), 0).isEmpty(), "the dollars' no took none of the address's calls");
        assertTrue(store.marks(FreeCalls.POOL_KEY, 0).size() == 2, "nor the pool's");
        // a day's dollars raised for the free calls (researchzosho accounts caps --free day_dollars 2) lets it start again
        store.setCap(g.account(), Caps.DAY_DOLLARS, 2_000_000);
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", M.readTree(quick("192.0.2.4").body()).path("answer").asText());
    }

    @Test
    void aFreeStatementStartsOneUseAndOpensNoAccountCall(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        AccountStore.Guest g = FreeCalls.guest(store, AccountService.root());
        AccountStore.Signing s = store.signing();
        String statement = Statement.sign(s.key(), s.kid(), Statement.Claims.now(svc.issuer, g.library(), g.account(), FreeCalls.NAME, Statement.READ, Statement.FREE).free(List.of("library_quick"), "198.51.100.9", signIn()));
        HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();   // from 127.0.0.1, as a library calls
        Function<String, HttpResponse<String>> internal = path -> {
            try { return c.send(HttpRequest.newBuilder(URI.create(svc.url() + path)).header(Statement.HEADER, statement).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"kind\":\"research\",\"entry\":\"default\",\"op\":\"list\"}")).build(), HttpResponse.BodyHandlers.ofString()); }
            catch (Exception e) { throw new IllegalStateException(e); }
        };
        HttpResponse<String> first = internal.apply(Uses.START);
        assertEquals(200, first.statusCode(), first.body());
        assertEquals("open", M.readTree(first.body()).path("state").asText(), first.body());
        HttpResponse<String> second = internal.apply(Uses.START);
        assertEquals(403, second.statusCode(), second.body());
        assertTrue(second.body().contains("as many uses as one request can"), second.body());
        assertEquals(1, guestUses().size());
        HttpResponse<String> usage = internal.apply(AccountService.USAGE_INTERNAL), access = internal.apply(ServiceAccess.PATH);
        assertEquals(403, usage.statusCode(), usage.body()); assertTrue(usage.body().contains("no month"), usage.body());
        assertEquals(403, access.statusCode(), access.body()); assertTrue(access.body().contains("no people and no keys"), access.body());
    }

    @Test
    void aSuspendedGuestIsFreeCallsOffAndItsUsesAreRefused(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        assertEquals(200, quick("198.51.100.20").statusCode());
        AccountStore.Guest g = store.guestNow();
        assertTrue(store.setState(g.account(), "active", "suspended"));
        HttpResponse<String> r = quick("198.51.100.20");
        assertEquals(403, r.statusCode(), r.body());
        assertTrue(r.body().contains("Sign in at " + svc.address() + "/login, or send a key"), r.body());
        assertFalse(r.body().contains("Without an account"), "today's sentence: " + r.body());
        assertTrue(store.setState(g.account(), "suspended", "active"));
        set(FreeCalls.SETTING, "off");
        assertEquals(403, quick("198.51.100.20").statusCode(), "off: refused at the door as today");
    }

    @Test
    void aFreeCallRunsOnTheServicesOwnModelWithinItsOwnLimits(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        HttpResponse<String> named = ask("198.51.100.30", "POST", "/v1/quick", "{\"question\":\"When was the Brooklyn Bridge opened?\",\"model\":\"a-dear-one\"}");
        assertEquals(403, named.statusCode(), named.body());
        JsonNode e = M.readTree(named.body()).path("error");
        assertEquals("A caller with no account is answered by this service's own model. Leave out model, or sign in at " + signIn() + ".", e.path("message").asText());
        assertEquals(signIn(), e.path("sign_in").asText());
        assertTrue(guestUses().isEmpty(), "refused before its use started: it cost nothing");
        assertEquals(200, ask("198.51.100.30", "POST", "/v1/quick", "{\"question\":\"When was the Brooklyn Bridge opened?\",\"model\":\"default\",\"seconds\":300,\"sources\":8}").statusCode());
        assertEquals(200, ask("198.51.100.30", "POST", "/v1/quick", "{\"question\":\"When was the Brooklyn Bridge opened?\",\"seconds\":20,\"sources\":2}").statusCode());
        long own = QuickAnswer.Limits.configured(QuickAnswer.DEFAULT_SOURCES, CiteCheck.hosted(ModelEntries.defaultEntry().drive())).ceilingMs();
        assertEquals(List.of(own, 20_000L), ceilings, "a larger number brought down to the service's own, a smaller one taken");
        assertEquals(List.of(QuickAnswer.DEFAULT_SOURCES, 2), sources);
    }

    @Test
    void theOfferOfARunSaysItNeedsAnAccountAndTheQuestionIsNotKept(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        JsonNode r = M.readTree(quick("198.51.100.40").body());
        JsonNode d = r.path("deeper");
        assertTrue(d.path("needs_account").asBoolean(false), d.toString());
        assertEquals(signIn(), d.path("sign_in").asText());
        assertEquals("A research run reads many more sources and checks every figure. It needs an account: sign in at " + signIn() + ".", d.path("said").asText());
        assertEquals("library_research", d.path("tool").asText(), "the call as it would be sent is kept");
        AccountStore.Guest g = store.guestNow();
        LibraryStore guest = new LibraryStore(Path.of(store.library(g.library()).folder()).resolve("library"));
        String log = Files.readString(guest.circulationFile());
        assertTrue(log.contains("quick-answer\t" + FreeCalls.DID), log);
        assertFalse(log.contains("Brooklyn"), "nothing of the question is in the shared library's log: " + log);
    }

    @Test
    void theGuestIsNoPersonAndNobodySignsInAsIt(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        assertEquals(200, quick("198.51.100.50").statusCode());
        AccountStore.Guest g = store.guestNow();
        AccountStore.Account guest = store.account(g.account());
        assertEquals(FreeCalls.GUEST_NAME, guest.name());
        assertFalse(guest.admin()); assertFalse(guest.hasPassword()); assertEquals("", guest.mail());
        assertTrue(store.people().stream().noneMatch(a -> a.id().equals(g.account())));
        // the scheduler gives its library no night
        Map<String, String> nights = new HashMap<>(settings); nights.put(Scheduler.NIGHTS, "on"); Config.provide(nights);
        assertEquals(0, Scheduler.nextNight(store, g.library(), ZonedDateTime.now(ZoneOffset.UTC)));
        Config.provide(settings);
        // a key made for a person and then named as the guest's opens nothing
        AccountService.Made ann = AccountService.newAccount(store, AccountService.root(), "Ann Example", "", false, "the test");
        String key = store.mintKey(ann.account().id(), ann.library().id(), "read", "a script").secret();
        assertEquals(200, ask("198.51.100.50", "GET", "/v1/account/usage", "", "Authorization", "Bearer " + key).statusCode());
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + AccountService.root().resolve("accounts.db")); var st = c.createStatement()) { st.execute("UPDATE guest SET account_id = '" + ann.account().id() + "' WHERE one = 1"); }
        store.guestNow();
        HttpResponse<String> asGuest = ask("198.51.100.50", "GET", "/v1/account/usage", "", "Authorization", "Bearer " + key);
        assertEquals(403, asGuest.statusCode(), "a key that is the guest's is refused: " + asGuest.body());
    }

    @Test
    void theDraftCheckIsFreeOnlyWhenNamedAndItsNamesAreReadOnlyFromTheSetting(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        set(FreeCalls.TOOLS, "library_quick, library_verify");
        JsonNode list = M.readTree(ask("198.51.100.60", "POST", "/rpc", rpc(1, "tools/list", null)).body());
        List<String> names = new ArrayList<>(); for (JsonNode t : list.path("result").path("tools")) names.add(t.path("name").asText());
        assertEquals(List.of("library_quick", "library_verify"), names.stream().sorted().toList());
        assertNotNull(Settings.named("accounts_free_tools"));
        assertEquals("", Settings.refuse(Settings.named("accounts_free_tools"), "library_quick, library_verify"));
        assertTrue(Settings.refuse(Settings.named("accounts_free_tools"), "library_quick, library_search").contains("no other tool can be given"));
        // the draft check, free: on the service's own model too, refused before it starts when another is named
        HttpResponse<String> named = ask("198.51.100.60", "POST", "/v1/verify", "{\"text\":\"The bridge opened in 1883 [1].\",\"sources\":[\"https://encyclopedia.example/brooklyn-bridge\"],\"model\":\"a-dear-one\"}");
        assertEquals(403, named.statusCode(), named.body());
        assertTrue(named.body().contains("answered by this service's own model"), named.body());
        assertTrue(guestUses().isEmpty());
        set(FreeCalls.TOOLS, "library_search");   // a value no setting check let through: the quick answer alone, said in the log
        assertEquals(List.of("library_quick"), FreeCalls.tools());
    }
}
