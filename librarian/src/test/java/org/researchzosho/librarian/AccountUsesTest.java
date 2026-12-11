package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The uses of a library, readable (2026-12-09): who made each (a key by its label, an app by its name, the person in a browser, the
 * service, a caller with no account, one of the library's people by their name, or not recorded for a use from before), written down at
 * the use's start from the service's own statement; read by the account's key or browser, by an operator key for an ordinary account and
 * never an admin's, and on the account page; a keeper sees every use of a library they keep, and nobody sees a use of a library they
 * neither keep nor were charged for; paged by a cursor, with since; kept as long as the audit log; no word of a question anywhere.
 *
 * <p>The libraries here are one stand-in: a request the service sends on is answered by starting a use at the service under the statement
 * it carries, as a library does before a job or a call that costs, so nothing runs and nothing leaves the machine.
 */
class AccountUsesTest {
    AccountStore store; AccountService svc; HttpServer library;
    /** The statements the stand-in library was sent, in order. */
    final List<String> statements = new CopyOnWriteArrayList<>();
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void start(@TempDir Path tmp) throws Exception {
        Config.set(AccountService.ROOT, tmp.resolve("accounts").toString());
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        library = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        library.createContext("/", x -> {   // a library: a research run is a job with its number, anything else a page's own call
            String statement = x.getRequestHeaders().getFirst(Statement.HEADER);
            x.getRequestBody().readAllBytes();
            statements.add(statement);
            boolean research = x.getRequestURI().getPath().equals("/v1/research");
            String body = "{\"kind\":\"" + (research ? "research" : "page") + "\",\"job\":\"" + (research ? "J-0042" : "") + "\"}";
            byte[] answer;
            try { answer = internal(Uses.START, statement, body).body().getBytes(StandardCharsets.UTF_8); }
            catch (Exception e) { answer = ("{\"error\":\"" + e + "\"}").getBytes(StandardCharsets.UTF_8); }
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, answer.length); x.getResponseBody().write(answer); x.close();
        });
        library.start();
        String at = "http://127.0.0.1:" + library.getAddress().getPort();
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new LibraryRunner() {
            @Override public String ensure(AccountStore.Library l) { return at; }
            @Override public void lost(String libraryId) { }
            @Override public void stopAll() { }
        });
    }

    @AfterEach void stop() throws Exception {
        if (svc != null) svc.stop();
        if (library != null) library.stop(0);
        if (store != null) store.close();
        Config.set(AccountService.ROOT, ""); Config.set(AccountActs.AUDIT_DAYS, "");
    }

    HttpResponse<String> internal(String path, String statement, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (statement != null) b.header(Statement.HEADER, statement);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> get(String path, String bearer) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Authorization", "Bearer " + bearer).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> browser(String path, String session) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Cookie", AccountService.COOKIE + "=" + session).header("Accept", "text/html").GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> post(String path, String bearer, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Authorization", "Bearer " + bearer).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A statement as the service signs one for a request, saying how the caller came and with which key or app. */
    String statement(AccountStore.Library lib, AccountStore.Account who, String via, String by) throws IOException {
        AccountStore.Signing k = store.signing();
        return Statement.sign(k.key(), k.kid(), Statement.Claims.now(svc.issuer, lib.id(), who.id(), who.name(), Statement.WRITE, via).by(by));
    }

    /** A use started at the service under a statement, as a library starts one: its id. */
    String use(String statement, String kind) throws Exception {
        JsonNode j = Statement.M.readTree(internal(Uses.START, statement, "{\"kind\":\"" + kind + "\"}").body());
        assertEquals("open", j.path("state").asText(), j.toString());
        return j.path("use").asText();
    }

    static JsonNode json(HttpResponse<String> r) throws IOException {
        assertEquals(200, r.statusCode(), r.body());
        return Statement.M.readTree(r.body());
    }

    /** The uses of a page answer, by id. */
    static Map<String, JsonNode> byId(JsonNode page) {
        Map<String, JsonNode> m = new HashMap<>();
        for (JsonNode u : page.path("uses")) m.put(u.path("id").asText(), u);
        return m;
    }

    /**
     * A use by a key, by an app, by the person in a browser, by the service and from before who was written down each reads back with who
     * made it, on the account's key, its browser and an operator key alike; one of its people's use of the library it keeps reads as theirs,
     * by their name, and as their own on their list; an account that neither keeps the library nor was charged never sees any of them.
     */
    @Test
    void eachUseReadsBackWithWhoMadeItAndOnlyToItsPeople() throws Exception {
        AccountService.Made keeper = AccountService.newAccount(store, AccountService.root(), "keeper", "", false, "the test");
        AccountService.Made member = AccountService.newAccount(store, AccountService.root(), "member", "", false, "the test");
        AccountService.Made stranger = AccountService.newAccount(store, AccountService.root(), "stranger", "", false, "the test");
        AccountStore.Library lib = keeper.library();
        store.setMember(lib.id(), member.account().id(), "write", keeper.account().id());
        AccountStore.Minted key = store.mintKey(keeper.account().id(), lib.id(), "write", "the nightly script");
        store.appCodePut("code", "{}", System.currentTimeMillis());
        assertTrue(store.appCodeRedeem("code", new AccountStore.AppConnection("C-1", keeper.account().id(), lib.id(), "write", "rzc_x", "A writing assistant", "assistant.example", "https://service.example/mcp",
                System.currentTimeMillis(), System.currentTimeMillis()), "access", System.currentTimeMillis() + 60_000, "refresh", System.currentTimeMillis()));

        String byKey = use(statement(lib, keeper.account(), Statement.KEY, key.key().id()), "page");
        String byApp = use(statement(lib, keeper.account(), Statement.APP, "C-1"), "answer");
        String byBrowser = use(statement(lib, keeper.account(), Statement.SESSION, ""), "chat");
        AccountStore.Signing k = store.signing();
        String byService = use(Statement.sign(k.key(), k.kid(), Statement.Claims.now(svc.issuer, lib.id(), "service", "the account service", Statement.READ, Statement.SERVICE)), "nightly");
        String byMember = use(statement(lib, member.account(), Statement.SESSION, ""), "research");
        String inOwn = use(statement(stranger.library(), stranger.account(), Statement.SESSION, ""), "chat");
        store.addUse(new AccountStore.Use("use_before", keeper.account().id(), lib.id(), "research", "", "operator", "J-0001", 0, 0, -1, -1, "open", "", System.currentTimeMillis() - 60_000, 0, 0));

        JsonNode own = json(get(AccountUses.ROUTE, key.secret()));
        Map<String, JsonNode> seen = byId(own);
        assertEquals(Set.of(byKey, byApp, byBrowser, byService, byMember, "use_before"), seen.keySet(), "every use of the library it keeps, and no other");
        assertEquals("key", seen.get(byKey).path("by").path("how").asText()); assertEquals("the nightly script", seen.get(byKey).path("by").path("label").asText());
        assertEquals(key.key().id(), seen.get(byKey).path("by").path("id").asText());
        assertEquals("the key the nightly script", seen.get(byKey).path("by_said").asText());
        assertEquals("app", seen.get(byApp).path("by").path("how").asText()); assertEquals("A writing assistant", seen.get(byApp).path("by").path("label").asText());
        assertEquals("browser", seen.get(byBrowser).path("by").path("how").asText());
        assertEquals("service", seen.get(byService).path("by").path("how").asText());
        assertEquals("member", seen.get(byMember).path("by").path("how").asText()); assertEquals("member", seen.get(byMember).path("by").path("label").asText());
        assertEquals("not_recorded", seen.get("use_before").path("by").path("how").asText());
        JsonNode one = seen.get(byKey);
        assertEquals(new TreeSet<>(List.of("id", "library", "kind", "what", "began_at", "ended_at", "ended", "by", "by_said", "job", "payer", "actual")), names(one), "what a use says, and nothing more");
        assertEquals("going", one.path("ended").asText()); assertTrue(one.path("ended_at").isNull());
        assertEquals(lib.id(), one.path("library").path("id").asText()); assertEquals("a page's own call", one.path("what").asText());

        String session = store.newSession(keeper.account().id(), lib.id(), "a browser", 1);
        assertEquals(seen.keySet(), byId(json(browser(AccountUses.ROUTE, session))).keySet(), "the signed-in browser reads the same");
        String operator = store.mintOperatorKey("a program").secret();
        assertEquals(own.path("uses"), json(get("/v1/operator/accounts/" + keeper.account().id() + "/uses", operator)).path("uses"), "an operator key reads what the account's person sees");

        String memberKey = store.mintKey(member.account().id(), member.library().id(), "write", "the member's script").secret();
        Map<String, JsonNode> theirs = byId(json(get(AccountUses.ROUTE, memberKey)));
        assertEquals(Set.of(byMember), theirs.keySet(), "the member sees their own use of the library it is let into, and nothing else of it");
        assertEquals("browser", theirs.get(byMember).path("by").path("how").asText(), "their own, as they made it");

        String strangerKey = store.mintKey(stranger.account().id(), stranger.library().id(), "write", "the stranger's script").secret();
        assertEquals(Set.of(inOwn), byId(json(get(AccountUses.ROUTE, strangerKey))).keySet(), "another account's uses are never visible");
        assertEquals(Set.of(inOwn), byId(json(get("/v1/operator/accounts/" + stranger.account().id() + "/uses", operator))).keySet());

        AccountService.Made admin = AccountService.newAccount(store, AccountService.root(), "the admin", "", true, "the test");
        use(statement(admin.library(), admin.account(), Statement.SESSION, ""), "chat");
        assertEquals(404, get("/v1/operator/accounts/" + admin.account().id() + "/uses", operator).statusCode(), "an operator key sees no account that runs the service");
        assertEquals(403, http.send(HttpRequest.newBuilder(URI.create(svc.url() + AccountUses.ROUTE)).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "nobody, nothing");
    }

    static Set<String> names(JsonNode o) { Set<String> s = new TreeSet<>(); o.fieldNames().forEachRemaining(s::add); return s; }

    /**
     * A request with a key, and one from a signed-in browser, sent on to a library: the statement says the key, and the use the library
     * starts under it is written down as made with that key, by its label. A marked word of the question is nowhere in what the routes or
     * the page give back; the job's number is.
     */
    @Test
    void aRequestsKeyIsCarriedToTheUseItStartsAndNoWordOfTheQuestionComesBack() throws Exception {
        AccountService.Made keeper = AccountService.newAccount(store, AccountService.root(), "keeper", "", false, "the test");
        AccountStore.Minted key = store.mintKey(keeper.account().id(), keeper.library().id(), "write", "the nightly script");
        HttpResponse<String> asked = post("/v1/research", key.secret(), "{\"question\":\"Which harbour lights burn marigoldtrellis oil?\"}");
        assertEquals(200, asked.statusCode(), asked.body());
        JsonNode claims = Statement.M.readTree(Base64.getUrlDecoder().decode(statements.get(0).split("\\.")[1]));
        assertEquals(key.key().id(), claims.path("by").asText(), "the statement says the key the request came with");
        String session = store.newSession(keeper.account().id(), keeper.library().id(), "a browser", 1);
        assertEquals(200, browser("/some/page", session).statusCode());
        assertTrue(Statement.M.readTree(Base64.getUrlDecoder().decode(statements.get(1).split("\\.")[1])).path("by").isMissingNode(), "a browser's says none");

        JsonNode page = json(get(AccountUses.ROUTE, key.secret()));
        assertEquals(2, page.path("uses").size(), page.toString());
        JsonNode run = null, call = null;
        for (JsonNode u : page.path("uses")) if (u.path("kind").asText().equals("research")) run = u; else call = u;
        assertNotNull(run); assertNotNull(call);
        assertEquals("J-0042", run.path("job").asText()); assertEquals("research", run.path("kind").asText());
        assertEquals("key", run.path("by").path("how").asText()); assertEquals("the nightly script", run.path("by").path("label").asText());
        assertEquals("browser", call.path("by").path("how").asText());
        String operator = store.mintOperatorKey("a program").secret();
        String html = browser("/account", session).body();
        assertTrue(html.contains("J-0042") && html.contains("the key the nightly script") && html.contains("signed in, in a browser"), html);
        for (String said : List.of(page.toString(), json(get("/v1/operator/accounts/" + keeper.account().id() + "/uses", operator)).toString(), html))
            assertFalse(said.toLowerCase().contains("marigoldtrellis") || said.contains("harbour lights"), "no word of the question: " + said);
    }

    /** Paged by a cursor, newest first, with since; a limit, a cursor or a since that is not one is refused in a sentence. */
    @Test
    void theUsesArePagedByACursorWithSince() throws Exception {
        AccountService.Made keeper = AccountService.newAccount(store, AccountService.root(), "keeper", "", false, "the test");
        String acct = keeper.account().id(), lib = keeper.library().id();
        long day = 86_400_000L, base = Instant.parse("2026-11-10T12:00:00Z").toEpochMilli();
        for (int i = 0; i < 5; i++) store.addUse(new AccountStore.Use("use_" + i, acct, lib, "chat", "", "operator", "", 0, 0, -1, -1, "open", "", base + i * day, 0, 0));
        String key = store.mintKey(acct, lib, "read", "the reader").secret();
        List<String> ids = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            JsonNode p = json(get(AccountUses.ROUTE + "?limit=2" + (cursor == null ? "" : "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8)), key));
            p.path("uses").forEach(u -> ids.add(u.path("id").asText()));
            cursor = p.path("next_cursor").isTextual() ? p.path("next_cursor").asText() : null;
            pages++;
        } while (cursor != null && pages < 10);
        assertEquals(List.of("use_4", "use_3", "use_2", "use_1", "use_0"), ids, "newest first, each once");
        assertEquals(3, pages);
        assertEquals(List.of("use_4", "use_3"), idsOf(json(get(AccountUses.ROUTE + "?since=2026-11-13", key))), "since a day");
        assertEquals(List.of("use_4"), idsOf(json(get(AccountUses.ROUTE + "?since=2026-11-14T12:00:00Z", key))), "since a moment");
        for (String bad : List.of("?limit=0", "?limit=201", "?cursor=nothing", "?since=yesterday"))
            assertEquals(400, get(AccountUses.ROUTE + bad, key).statusCode(), bad);
        assertTrue(get(AccountUses.ROUTE + "?since=yesterday", key).body().contains("since is a moment"));
    }

    static List<String> idsOf(JsonNode page) { List<String> l = new ArrayList<>(); page.path("uses").forEach(u -> l.add(u.path("id").asText())); return l; }

    /** The account page shows the uses under the recent activity, thirty at a time, with a link to the older ones. */
    @Test
    void theAccountPageShowsTheUsesAndTheOlderOnes() throws Exception {
        AccountService.Made keeper = AccountService.newAccount(store, AccountService.root(), "keeper", "", false, "the test");
        String acct = keeper.account().id(), lib = keeper.library().id();
        long base = System.currentTimeMillis() - 3_600_000L;
        for (int i = 0; i < AccountUses.ON_PAGE + 1; i++)
            store.addUse(new AccountStore.Use("use_" + (100 + i), acct, lib, "research", "", "operator", "J-" + (100 + i), 0, 0, -1, -1, "open", "", base + i * 1000, 0, 0), new AccountStore.UseBy(Statement.KEY, "key_x", "the nightly script"));
        store.closeUse("use_130", "capped");
        String session = store.newSession(acct, lib, "a browser", 1);
        String html = browser("/account", session).body();
        int activity = html.indexOf("Recent activity"), uses = html.indexOf("Uses of your libraries");
        assertTrue(activity > 0 && uses > activity, "under the recent activity");
        assertTrue(html.contains("J-130") && html.contains("stopped at a cap") && !html.contains("J-100"), "the newest thirty");
        int link = html.indexOf("/account?uses_before=");
        assertTrue(link > 0, "a link to the older ones");
        String href = html.substring(link, html.indexOf('"', link)).replace("&amp;", "&");
        String older = browser(href.replace("#uses", ""), session).body();
        assertTrue(older.contains("J-100") && !older.contains("J-130"), "the older one, on its own");
    }

    /** A stop at a cap is written down as capped from the library's why beside the state; any other stop, and a cap's stop of an account suspended, as stopped. */
    @Test
    void aStopAtACapIsWrittenDownAsCapped() throws Exception {
        AccountService.Made keeper = AccountService.newAccount(store, AccountService.root(), "keeper", "", false, "the test");
        String session = statement(keeper.library(), keeper.account(), Statement.SESSION, "");
        Map<String, String> ended = new HashMap<>();
        for (String[] how : List.of(new String[]{"stopped", "cap"}, new String[]{"stopped", ""}, new String[]{"done", "cap"}, new String[]{"failed", ""})) {
            JsonNode j = Statement.M.readTree(internal(Uses.START, session, "{\"kind\":\"chat\"}").body());
            String body = "{\"use\":\"" + j.path("use").asText() + "\",\"state\":\"" + how[0] + "\",\"key\":\"" + j.path("key").asText() + "\"" + (how[1].isEmpty() ? "" : ",\"why\":\"" + how[1] + "\"") + "}";
            assertTrue(Statement.M.readTree(internal(Uses.END, null, body).body()).path("closed").asBoolean());
            ended.put(how[0] + "/" + how[1], store.use(j.path("use").asText()).state());
        }
        assertEquals(Map.of("stopped/cap", "capped", "stopped/", "stopped", "done/cap", "done", "failed/", "failed"), ended);
        JsonNode j = Statement.M.readTree(internal(Uses.START, session, "{\"kind\":\"chat\"}").body());
        AccountActs.suspend(store, keeper.account(), AccountActs.By.cli());
        internal(Uses.END, null, "{\"use\":\"" + j.path("use").asText() + "\",\"state\":\"stopped\",\"why\":\"cap\",\"key\":\"" + j.path("key").asText() + "\"}");
        assertEquals("stopped", store.use(j.path("use").asText()).state(), "a suspension stops work through the same watch: not a cap");
        assertEquals("{\"use\":\"use_x\",\"state\":\"stopped\",\"key\":\"k\",\"why\":\"cap\"}", ServiceUses.endBody("use_x", "stopped", "k", ServiceUses.CAP),
                "a library says a cap's stop as stopped, which a service of 0.8.7 takes, with why beside it");
    }

    /** A caller with no account's use reads as such; kept as long as the audit log; a removed account's labels are forgotten. */
    @Test
    void aCallerWithNoAccountTheKeepingAndTheRemoval() throws Exception {
        AccountStore.Guest guest = FreeCalls.guest(store, AccountService.root());
        AccountStore.Account g = store.account(guest.account());
        AccountStore.Use free = Uses.start(store, new CapsSpending(store), g.id(), guest.library(), SpendPurse.ANSWER, "", "operator", 0, 0, "", 0, null, new AccountStore.UseBy(Statement.FREE, "", ""));
        JsonNode read = AccountUses.page(store, g, Map.of());
        assertEquals("no_account", read.path("uses").get(0).path("by").path("how").asText(), "the callers with no account's library reads its uses as theirs");
        String operator = store.mintOperatorKey("a program").secret();
        assertEquals(404, get("/v1/operator/accounts/" + g.id() + "/uses", operator).statusCode(), "the operator's routes stay closed to the callers with no account");
        assertNotNull(free);

        AccountService.Made keeper = AccountService.newAccount(store, AccountService.root(), "keeper", "", false, "the test");
        String acct = keeper.account().id(), lib = keeper.library().id();
        long now = System.currentTimeMillis(), day = 86_400_000L, hour = 3_600_000L;
        // at a retention of one day: a job begun 30 hours ago that ended a moment ago, one refused three days ago, one still open, one new
        store.addUse(new AccountStore.Use("use_long", acct, lib, "research", "", "operator", "J-2", 0, 0, -1, -1, "open", "", now - 30 * hour, 0, 0));
        store.addUsage(List.of(new AccountStore.Usage(now - hour, acct, lib, "use_long", "model", "operator", "default", 100, 0, 50, 1, 0, 70_000, false)));
        store.closeUse("use_long", "done");
        store.addUse(new AccountStore.Use("use_refused", acct, lib, "chat", "", "operator", "", 0, 0, 0, 0, "refused", "No.", now - 3 * day, 0, 0));
        store.addUse(new AccountStore.Use("use_old_open", acct, lib, "research", "", "operator", "J-1", 0, 0, -1, -1, "open", "", now - 3 * day, 0, 0));
        store.addUsage(List.of(new AccountStore.Usage(now, acct, lib, "use_old_open", "model", "operator", "default", 10, 0, 5, 1, 0, 1_000, false)));   // a job still at work: the sweep leaves it open
        store.addUse(new AccountStore.Use("use_new", acct, lib, "chat", "", "operator", "", 0, 0, -1, -1, "open", "", now - hour, 0, 0), new AccountStore.UseBy(Statement.KEY, "key_x", "the nightly script"));
        Config.set(AccountActs.AUDIT_DAYS, "1");
        AccountActs.pruneNow(store, now);
        assertEquals(List.of("use_new", "use_long", "use_old_open"), store.usesSeen(acct, 0, Long.MAX_VALUE, "", 10).stream().map(s -> s.use().id()).toList(),
                "the refused one past the days goes; one that ended a moment ago stays, though it began before them; one still open stays");
        store.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), acct, lib, "use_long", "model", "operator", "default", 10, 0, 5, 1, 0, 5_000, false)));
        Uses.sweep(store, new CapsSpending(store), System.currentTimeMillis());
        assertEquals(75_000, store.use("use_long").actualMicros(), "so a call counted late under it is still told");
        AccountActs.pruneNow(store, now + 5 * day);
        assertEquals(List.of("use_new", "use_old_open"), store.usesSeen(acct, 0, Long.MAX_VALUE, "", 10).stream().map(s -> s.use().id()).toList(), "once it ended long enough ago, it goes");
        assertEquals(75_000, store.useSpent("use_long"), "what was counted under it stays");

        AccountActs.remove(store, store.account(acct), AccountActs.By.cli());
        assertEquals("", store.useBy("use_new").label(), "the label of the key it was made with is forgotten with the account");
        assertEquals(Statement.KEY, store.useBy("use_new").via());
    }

    /**
     * One who runs the service, let into an ordinary account's library, uses it: the keeper reads them as one of its people by name, and an
     * operator key, which sees no account that runs the service, reads one of its people with no id and no name.
     */
    @Test
    void anOperatorKeyDoesNotSeeWhichAccountThatRunsTheServiceMadeAUse() throws Exception {
        AccountService.Made keeper = AccountService.newAccount(store, AccountService.root(), "keeper", "", false, "the test");
        AccountService.Made admin = AccountService.newAccount(store, AccountService.root(), "the admin", "", true, "the test");
        store.setMember(keeper.library().id(), admin.account().id(), "write", keeper.account().id());
        use(statement(keeper.library(), admin.account(), Statement.SESSION, ""), "chat");
        JsonNode own = json(get(AccountUses.ROUTE, store.mintKey(keeper.account().id(), keeper.library().id(), "read", "the reader").secret())).path("uses").get(0);
        assertEquals("member", own.path("by").path("how").asText()); assertEquals(admin.account().id(), own.path("by").path("id").asText());
        assertEquals("the admin", own.path("by").path("label").asText(), "the keeper's own read names them, as their page does");
        JsonNode op = json(get("/v1/operator/accounts/" + keeper.account().id() + "/uses", store.mintOperatorKey("a program").secret())).path("uses").get(0);
        assertEquals("member", op.path("by").path("how").asText());
        assertEquals("", op.path("by").path("id").asText()); assertEquals("", op.path("by").path("label").asText());
        assertEquals("one of its people", op.path("by_said").asText());
        assertFalse(op.toString().contains(admin.account().id()) || op.toString().contains("the admin"), op.toString());
    }
}
