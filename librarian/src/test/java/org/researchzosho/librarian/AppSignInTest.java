package org.researchzosho.librarian;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sign-in from an assistant's own app (2026-12-05), through the account service's own port as an app and a person's browser meet it: the
 * discovery documents, the authorization in the browser and its approval page, the one-time code, the tokens, the token as a credential
 * at the MCP address it was issued for and nowhere else, renewal, removal, and every refusal the brief lists. The libraries run in this
 * process under a statement-checking daemon (AccountServiceTest's runner). The service is reached through a router it trusts ({@link FreeCallsTest#PROXY}),
 * which says the caller came over https; the app here is registered by the store's own step, so these tests stand without registration.
 */
class AppSignInTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String SITE = "https://service.example", CALLBACK = "https://assistant.example/callback";
    static final String VERIFIER = "a-verifier-of-this-test-long-enough-0123456789-abcdefghij";

    AccountStore store; AccountService svc; AccountServiceTest.Here runner;
    final Map<String, String> settings = new LinkedHashMap<>();
    final AtomicLong clock = new AtomicLong();

    void start(Path tmp) throws Exception {
        settings.put(AccountService.ROOT, tmp.resolve("accounts").toString());
        settings.put("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:1");   // no model of the machine's is ever asked
        settings.put(AccountService.ADDRESS, SITE);
        Config.provide(settings);
        Proxy.OVERRIDE = FreeCallsTest.PROXY;
        clock.set(System.currentTimeMillis());
        AppSignIn.clock(clock::get);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> runner = new AccountServiceTest.Here(self));
    }

    void set(String key, String value) { if (value == null) settings.remove(key); else settings.put(key, value); Config.provide(settings); }

    @AfterEach void stop() {
        if (svc != null) svc.stop();
        if (store != null) store.close();
        Config.provide(Map.of());
        Proxy.OVERRIDE = null;
        AppSignIn.clock(null);
        AccountPages.PROVEN_MS = 5 * 60_000L;
    }

    // ---- an app and a browser, through the trusted router ----

    static HttpClient http() throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).localAddress(InetAddress.getByName(FreeCallsTest.PROXY)).build();
    }

    /** A request as the router passes it on: the caller's address, and that it came over https; then the headers given. */
    HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + path)).header("X-Forwarded-For", "203.0.113.9").header("X-Forwarded-Proto", "https");
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        if (method.equals("GET")) b.GET(); else b.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        return http().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> form(String path, String body, String... headers) throws Exception {
        String[] all = new String[headers.length + 2]; all[0] = "Content-Type"; all[1] = "application/x-www-form-urlencoded"; System.arraycopy(headers, 0, all, 2, headers.length);
        return send("POST", path, body, all);
    }

    HttpResponse<String> mcp(String path, String token, String body) throws Exception {
        return token == null ? send("POST", path, body, "Content-Type", "application/json") : send("POST", path, body, "Content-Type", "application/json", "Authorization", "Bearer " + token);
    }

    static String rpc(int id, String method, String params) { return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\"" + (params == null ? "" : ",\"params\":" + params) + "}"; }
    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    /** A browser: the cookies the service set it, sent back with each request. */
    final class Browser {
        final Map<String, String> cookies = new LinkedHashMap<>();
        String jar() { List<String> c = new ArrayList<>(); cookies.forEach((k, v) -> c.add(k + "=" + v)); return String.join("; ", c); }
        HttpResponse<String> keep(HttpResponse<String> r) {
            for (String sc : r.headers().allValues("Set-Cookie")) {
                String nv = sc.split(";", 2)[0]; int eq = nv.indexOf('=');
                String name = nv.substring(0, eq), value = nv.substring(eq + 1);
                if (value.isEmpty() || sc.contains("Max-Age=0")) cookies.remove(name); else cookies.put(name, value);
            }
            return r;
        }
        HttpResponse<String> get(String path, String... headers) throws Exception {
            List<String> h = new ArrayList<>(List.of("Accept", "text/html")); if (!cookies.isEmpty()) { h.add("Cookie"); h.add(jar()); } h.addAll(List.of(headers));
            return keep(send("GET", path, null, h.toArray(new String[0])));
        }
        HttpResponse<String> post(String path, String body, String... headers) throws Exception {
            List<String> h = new ArrayList<>(); if (!cookies.isEmpty()) { h.add("Cookie"); h.add(jar()); } h.addAll(List.of(headers));
            return keep(form(path, body, h.toArray(new String[0])));
        }
    }

    /**
     * A library let go: the app connected to it and the key made for it open nothing, and the person's account page no longer shows
     * them as if they did (until 0.8.12 both stayed listed, and the app counted against the most a person may connect). Whoever runs the
     * service sees them marked; brought back, the library has them again.
     */
    @Test
    void anAppAndAKeyOfALibraryLetGoOpenNothingAndAreNotShownAsStanding(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        AccountStore.Library other = AccountService.newLibrary(store, AccountService.root(), ada.account(), "Tide tables");
        String client = app("Harbour app", CALLBACK);
        String token = connect(ada, client, SITE + "/mcp", other.id() + ":write").path("access_token").asText();
        String stays = connect(ada, client, SITE + "/mcp", ada.library().id() + ":read").path("access_token").asText();
        String key = store.mintKey(ada.account().id(), other.id(), "write", "the tide program").secret();
        assertEquals(200, mcp("/mcp", token, rpc(1, "tools/list", null)).statusCode());
        assertEquals(200, send("POST", "/v1/status", "{}", "Content-Type", "application/json", "Authorization", "Bearer " + key).statusCode());
        String before = ada.browser().get("/account").body();
        assertTrue(before.contains("the tide program") && before.split("<q>Harbour app</q>", -1).length == 3, "the key and both connections are on her page: " + before);
        assertEquals(2, AppSignIn.standing(store, ada.account().id()).size());
        // she lets the library go, on her account page
        HttpResponse<String> gone = ada.browser().post("/account", "op=library-let-go&library=" + enc(other.id()) + "&confirm=yes");
        assertEquals(303, gone.statusCode(), gone.body());
        assertTrue(store.library(other.id()).gone(), store.library(other.id()).state());
        assertTrue(List.of(401, 403).contains(mcp("/mcp", token, rpc(1, "tools/list", null)).statusCode()), "the app opens nothing");
        assertEquals(403, send("POST", "/v1/status", "{}", "Content-Type", "application/json", "Authorization", "Bearer " + key).statusCode(), "nor does the key");
        assertEquals(200, mcp("/mcp", stays, rpc(1, "tools/list", null)).statusCode(), "her other library's connection stands");
        String after = ada.browser().get("/account").body();
        assertFalse(after.contains("the tide program"), "the key of the library let go is not shown as a key she has: " + after);
        assertEquals(2, after.split("<q>Harbour app</q>", -1).length, "one connection is shown, the one that stands: " + after);
        assertEquals(1, AppSignIn.standing(store, ada.account().id()).size(), "and one is counted");
        assertEquals(2, store.appConnections(ada.account().id()).size(), "the other is kept, not ended");
        // whoever runs the service sees which is which
        List<String> lines = AppSignIn.lines(store, ada.account().id());
        assertEquals(1, lines.stream().filter(l -> l.contains(other.name() + " (out of service)")).count(), lines.toString());
        assertEquals(1, lines.stream().filter(l -> !l.contains("(out of service)")).count(), lines.toString());
        // brought back: hers again, as they were
        store.libraryState(other.id(), "active");
        String back = ada.browser().get("/account").body();
        assertTrue(back.contains("the tide program") && back.split("<q>Harbour app</q>", -1).length == 3, back);
    }

    /**
     * A service's own terms and privacy policy (0.8.12): whoever runs it sets their addresses, and every page the service answers itself
     * links to them, the sign-in page among them; an app reads them in the sign-in's description. Unset, nothing is linked or said, and
     * nothing but a web address is ever written into a page.
     */
    @Test
    void theServicesTermsAndPrivacyPolicyAreLinkedOnItsOwnPagesAndToldToAnApp(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String bare = new Browser().get("/login").body();
        assertFalse(bare.contains(">Terms</a>") || bare.contains(">Privacy policy</a>"), "unset: no link: " + bare);
        JsonNode none = M.readTree(send("GET", AppSignIn.SERVER_DOC, null).body());
        assertTrue(none.path("op_tos_uri").isMissingNode() && none.path("op_policy_uri").isMissingNode(), none.toString());
        set(AccountPages.TERMS, "https://service.example/terms?v=2&lang=en");
        set(AccountPages.PRIVACY, "https://service.example/privacy");
        String terms = "<a href=\"https://service.example/terms?v=2&amp;lang=en\">Terms</a>", privacy = "<a href=\"https://service.example/privacy\">Privacy policy</a>";
        Map<String, String> pages = new LinkedHashMap<>();
        pages.put("the sign-in page", new Browser().get("/login").body());
        pages.put("a join link that does not open", new Browser().get("/join?code=nothing").body());
        pages.put("the account page", ada.browser().get("/account").body());
        pages.put("the page that asks to connect an app", ada.browser().get(query(app("An app", CALLBACK), CALLBACK, SITE + "/mcp", null, "s-1")).body());
        for (var p : pages.entrySet()) {
            assertTrue(p.getValue().contains(terms) && p.getValue().contains(privacy), p.getKey() + " links to both: " + p.getValue());
            assertTrue(p.getValue().indexOf(terms) > p.getValue().indexOf("<footer>"), p.getKey() + ": in the page's foot");
        }
        JsonNode told = M.readTree(send("GET", AppSignIn.SERVER_DOC, null).body());
        assertEquals("https://service.example/terms?v=2&lang=en", told.path("op_tos_uri").asText());
        assertEquals("https://service.example/privacy", told.path("op_policy_uri").asText());
        // one of the two alone
        set(AccountPages.TERMS, null);
        String one = new Browser().get("/login").body();
        assertTrue(one.contains(privacy) && !one.contains(">Terms</a>"), one);
        // a setting takes a web address alone, and a value that is none (written into the store by another road) is never a link
        assertFalse(Settings.refuse(Settings.named("accounts_terms"), "javascript:alert(1)").isEmpty());
        assertFalse(Settings.refuse(Settings.named("accounts_privacy"), "a page of ours").isEmpty());
        assertEquals("", Settings.refuse(Settings.named("accounts_privacy"), "https://service.example/privacy"));
        set(AccountPages.TERMS, "javascript:alert(1)");
        String odd = new Browser().get("/login").body();
        assertFalse(odd.contains("javascript:") || odd.contains(">Terms</a>"), odd);
        assertTrue(M.readTree(send("GET", AppSignIn.SERVER_DOC, null).body()).path("op_tos_uri").isMissingNode());
    }

    record Person(AccountStore.Account account, AccountStore.Library library, Browser browser) { }

    /** A person with an account and a library of their own, signed in in a browser of their own (a sign-in is a proof that it is them, now). */
    Person person(String name) throws Exception {
        AccountService.Made m = svc.newAccount(name, "", false, "test");
        store.setPassword(m.account().id(), Passwords.hash("a password of " + name));
        Browser b = new Browser();
        b.cookies.put(AccountService.COOKIE, store.newSession(m.account().id(), "", "a browser", 1, "password", ""));
        return new Person(store.account(m.account().id()), m.library(), b);
    }

    /** An app registered by the store's own step: its id. */
    String app(String name, String... redirects) throws Exception {
        String id = AppClients.PREFIX + AccountStore.secret(24);
        ArrayNode r = M.createArrayNode(); for (String u : redirects) r.add(u);
        store.appClientAdd(id, name, M.writeValueAsString(r), "web", "test-mark", clock.get(), 500, 20, 86_400_000L);
        return id;
    }

    static String challenge(String verifier) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
    }

    static String query(String client, String redirect, String resource, String scope, String state) throws Exception {
        return AppSignIn.AUTHORIZE + "?response_type=code&client_id=" + enc(client) + "&redirect_uri=" + enc(redirect) + "&code_challenge=" + challenge(VERIFIER) + "&code_challenge_method=S256"
                + (resource == null ? "" : "&resource=" + enc(resource)) + (scope == null ? "" : "&scope=" + enc(scope)) + (state == null ? "" : "&state=" + enc(state));
    }

    static String found(String text, String regex) { Matcher m = Pattern.compile(regex).matcher(text); assertTrue(m.find(), regex + " in " + text.substring(0, Math.min(2000, text.length()))); return m.group(1); }

    /** The parameters of the address a browser is sent back to: from the page that goes on by itself, or a redirect. */
    static Map<String, String> sentBack(HttpResponse<String> r) {
        String to = r.statusCode() == 303 || r.statusCode() == 302 ? r.headers().firstValue("Location").orElse("") : found(r.body(), "http-equiv=\"refresh\" content=\"0;url=([^\"]+)\"").replace("&amp;", "&");
        Map<String, String> m = new LinkedHashMap<>();
        m.put("", to.contains("?") ? to.substring(0, to.indexOf('?')) : to);
        if (to.contains("?")) for (String kv : to.substring(to.indexOf('?') + 1).split("&")) { int eq = kv.indexOf('='); m.put(URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8), URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8)); }
        return m;
    }

    /** The approval page opened and approved for a grant ("<library>:<level>"): what the browser is sent back with. */
    Map<String, String> approve(Browser b, String query, String grant) throws Exception {
        HttpResponse<String> page = b.get(query);
        assertEquals(200, page.statusCode(), page.body());
        String request = found(page.body(), "name=\"request\" value=\"([^\"]+)\"");
        HttpResponse<String> done = b.post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + enc(grant) + "&op=approve");
        assertEquals(200, done.statusCode(), done.body());
        return sentBack(done);
    }

    HttpResponse<String> redeem(String code, String client, String redirect, String verifier, String resource) throws Exception {
        return form(AppSignIn.TOKEN, "grant_type=authorization_code&code=" + enc(code) + "&client_id=" + enc(client) + "&redirect_uri=" + enc(redirect) + (verifier == null ? "" : "&code_verifier=" + enc(verifier)) + (resource == null ? "" : "&resource=" + enc(resource)));
    }

    HttpResponse<String> refresh(String token, String client) throws Exception { return form(AppSignIn.TOKEN, "grant_type=refresh_token&refresh_token=" + enc(token) + "&client_id=" + enc(client)); }

    /** An app connected end to end for a person: its tokens. */
    JsonNode connect(Person p, String client, String resource, String grant) throws Exception {
        Map<String, String> back = approve(p.browser(), query(client, CALLBACK, resource, null, "s-1"), grant);
        HttpResponse<String> t = redeem(back.get("code"), client, CALLBACK, VERIFIER, resource);
        assertEquals(200, t.statusCode(), t.body());
        return M.readTree(t.body());
    }

    String libraryOf(String token, String path) throws Exception {
        HttpResponse<String> r = mcp(path, token, rpc(9, "tools/call", "{\"name\":\"library_job\",\"arguments\":{}}"));
        assertEquals(200, r.statusCode(), r.body());
        return r.body();
    }

    // ---- the tests ----

    @Test
    void theDiscoveryDocumentsNameTheServiceByItsOwnAddressWhateverTheHostSays(@TempDir Path tmp) throws Exception {
        start(tmp);
        for (String host : List.of("service.example", "evil.example")) {
            JsonNode as = M.readTree(send("GET", AppSignIn.SERVER_DOC, null, "X-Forwarded-Host", host).body());
            assertEquals(SITE, as.path("issuer").asText(), "the issuer is the address the documents are served under, never the Host: " + as);
            assertEquals(SITE + "/oauth/authorize", as.path("authorization_endpoint").asText());
            assertEquals(SITE + "/oauth/token", as.path("token_endpoint").asText());
            assertEquals(SITE + "/oauth/register", as.path("registration_endpoint").asText());
            assertEquals(SITE + "/oauth/revoke", as.path("revocation_endpoint").asText());
            assertEquals("[\"code\"]", as.path("response_types_supported").toString());
            assertEquals("[\"authorization_code\",\"refresh_token\"]", as.path("grant_types_supported").toString());
            assertEquals("[\"S256\"]", as.path("code_challenge_methods_supported").toString());
            assertEquals("[\"none\"]", as.path("token_endpoint_auth_methods_supported").toString(), "Claude uses a metadata document only with none here and the flag below");
            assertTrue(as.path("client_id_metadata_document_supported").asBoolean());
            assertTrue(as.path("authorization_response_iss_parameter_supported").asBoolean());
            for (String path : List.of("/mcp", "/rpc")) {
                JsonNode pr = M.readTree(send("GET", AppSignIn.RESOURCE_DOC + path, null, "X-Forwarded-Host", host).body());
                assertEquals(SITE + path, pr.path("resource").asText(), "the resource is the address as the person types it, its path with it");
                assertEquals("[\"" + SITE + "\"]", pr.path("authorization_servers").toString(), "this service alone, first");
                assertEquals("[\"read\",\"write\"]", pr.path("scopes_supported").toString(), "offline_access is not named here (the MCP specification's SHOULD NOT)");
                assertEquals("[\"header\"]", pr.path("bearer_methods_supported").toString());
            }
            assertEquals(SITE + "/mcp", M.readTree(send("GET", AppSignIn.RESOURCE_DOC, null, "X-Forwarded-Host", host).body()).path("resource").asText(), "the root names the agents' address");
        }
        // a connection made with localhost as the Host: the same
        HttpResponse<String> local = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + svc.port() + AppSignIn.SERVER_DOC)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(SITE, M.readTree(local.body()).path("issuer").asText());
        // registration off: no registration endpoint is named
        set(AppSignIn.REGISTER, "off");
        assertFalse(M.readTree(send("GET", AppSignIn.SERVER_DOC, null).body()).has("registration_endpoint"));
    }

    @Test
    void anAppConnectsEndToEndAndItsTokenIsAKeyOfItsLibraryAtTheAddressItWasIssuedFor(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("Claude & Co <b>", CALLBACK);
        // the approval page: the app's name as its own words, escaped; the site; what it may open, their own library first, read and write
        HttpResponse<String> page = ada.browser().get(query(client, CALLBACK, SITE + "/mcp", "read write offline_access", "the-state"));
        assertEquals(200, page.statusCode(), page.body());
        String html = page.body();
        assertTrue(html.contains("An app that calls itself <q>Claude &amp; Co &lt;b&gt;</q> asks to connect to a library of yours."), html);
        assertTrue(html.contains("When you approve, you are sent back to <b>assistant.example</b>."), html);
        assertTrue(html.contains("<option value=\"" + ada.library().id() + ":write\">" + ada.library().title() + ": read and write</option><option value=\"" + ada.library().id() + ":read\">" + ada.library().title() + ": read only</option>"), html);
        assertTrue(html.contains("It can read that library, or read and write it, as you choose here. It cannot let anyone in, take anyone out, or make or revoke keys. It stays connected until you remove it under Connected apps on your account page, or after 14 days without use."), html);
        assertTrue(html.contains(">Approve</button>") && html.contains(">Cancel</button>"), html);
        assertEquals("DENY", page.headers().firstValue("X-Frame-Options").orElse(""), "never framed");
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"));
        // approved: the code, the state, and this service's iss, at the redirect address
        String request = found(html, "name=\"request\" value=\"([^\"]+)\"");
        HttpResponse<String> done = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + enc(ada.library().id() + ":write") + "&op=approve");
        assertTrue(done.body().contains("You are taken back to assistant.example."), done.body());
        Map<String, String> back = sentBack(done);
        assertEquals(CALLBACK, back.get(""));
        assertEquals("the-state", back.get("state"));
        assertEquals(SITE, back.get("iss"));
        // the code, with the verifier, for the tokens
        HttpResponse<String> t = redeem(back.get("code"), client, CALLBACK, VERIFIER, SITE + "/mcp");
        assertEquals(200, t.statusCode(), t.body());
        assertEquals("no-store", t.headers().firstValue("Cache-Control").orElse(""));
        JsonNode tokens = M.readTree(t.body());
        assertTrue(tokens.path("access_token").asText().startsWith(AppSignIn.ACCESS) && tokens.path("refresh_token").asText().startsWith(AppSignIn.REFRESH), t.body());
        assertEquals("Bearer", tokens.path("token_type").asText());
        assertEquals(3600, tokens.path("expires_in").asInt());
        assertEquals("read write", tokens.path("scope").asText());
        String access = tokens.path("access_token").asText();
        // at /mcp: the six tools, and a tool call answered by Ada's library
        JsonNode list = M.readTree(mcp("/mcp", access, rpc(1, "tools/list", null)).body());
        assertEquals(AgentTools.UNSET.size(), list.path("result").path("tools").size(), list.toString());
        HttpResponse<String> status = mcp("/mcp", access, rpc(2, "tools/call", "{\"name\":\"library_get\",\"arguments\":{\"id\":\"F-none\"}}"));
        assertEquals(200, status.statusCode(), status.body());
        assertEquals(1, runner.up.size(), "Ada's library was started for it");
        assertTrue(runner.up.containsKey(ada.library().id()));
        // renewed: a new pair, and the old refresh token is spent
        HttpResponse<String> renewed = refresh(tokens.path("refresh_token").asText(), client);
        assertEquals(200, renewed.statusCode(), renewed.body());
        JsonNode pair = M.readTree(renewed.body());
        assertNotEquals(access, pair.path("access_token").asText());
        assertEquals(200, mcp("/mcp", pair.path("access_token").asText(), rpc(3, "tools/list", null)).statusCode());
        // the account page lists it, with Remove; the operator's list too
        HttpResponse<String> account = ada.browser().get("/account");
        String ap = account.body();
        assertTrue(ap.contains("<h2>Connected apps</h2>"), ap);
        assertTrue(ap.contains("An assistant's own app (Claude, ChatGPT or another) can connect to one of your libraries by itself: add <code>" + SITE + "/mcp</code> to it with no key, and approve it on the page it opens here."), ap);
        assertTrue(ap.contains("Each one reads its library, or reads and writes it, as you chose; none can let anyone in or make keys. A connection ends when you remove it, or after 14 days without use. Changing your password disconnects them all."), ap);
        assertTrue(ap.contains("<q>Claude &amp; Co &lt;b&gt;</q> reads and writes") && ap.contains("assistant.example") && ap.contains("value=\"app-remove\""), ap);
        assertEquals(1, AppSignIn.lines(store, ada.account().id()).size());
        assertTrue(AppSignIn.lines(store, ada.account().id()).get(0).startsWith("app \"Claude & Co <b>\" (assistant.example), " + ada.library().name() + ", reads and writes, connected "), AppSignIn.lines(store, ada.account().id()).toString());
        // removed: refused at once, 401, and the audit log says so
        String id = found(ap, "name=\"op\" value=\"app-remove\"><input type=\"hidden\" name=\"id\" value=\"([^\"]+)\"");
        HttpResponse<String> removed = ada.browser().post("/account", "op=app-remove&id=" + enc(id));
        assertEquals(303, removed.statusCode(), removed.body());
        assertTrue(URLDecoder.decode(removed.headers().firstValue("Location").orElse(""), StandardCharsets.UTF_8).contains("Claude & Co <b> is disconnected; its next request is refused."));
        HttpResponse<String> after = mcp("/mcp", pair.path("access_token").asText(), rpc(4, "tools/list", null));
        assertEquals(401, after.statusCode(), after.body());
        assertTrue(after.headers().firstValue("WWW-Authenticate").orElse("").startsWith("Bearer error=\"invalid_token\", resource_metadata=\"" + SITE + "/.well-known/oauth-protected-resource/mcp\""), after.headers().toString());
        List<String> acts = new ArrayList<>(); for (AccountStore.Audit a : store.audits(ada.account().id(), 0, 50)) acts.add(a.act() + " " + a.via());
        assertTrue(acts.contains("app_connected app") && acts.contains("app_removed session"), acts.toString());
        assertTrue(AccountPages.detailSaid(store, store.audits(ada.account().id(), 0, 50).stream().filter(a -> a.act().equals("app_connected")).findFirst().orElseThrow().detail()).contains("the app Claude & Co <b>"));
    }

    @Test
    void theRequestIsCheckedBeforeAnythingIsShownAndAnAddressTheAppDidNotGiveIsNeverSentTo(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK, "http://127.0.0.1/cb", "http://localhost/cb");
        // a redirect address the app did not give: a page, never a redirect, and never the address in it
        for (String other : List.of("https://attacker.example/callback", CALLBACK + "/x", CALLBACK + "?x=1", "https://assistant.example:8443/callback", "http://127.0.0.1:9/other", "http://localhost/cb#frag")) {
            HttpResponse<String> r = ada.browser().get(query(client, other, SITE + "/mcp", null, "s"));
            assertEquals(400, r.statusCode(), other + ": " + r.body());
            assertTrue(r.headers().firstValue("Location").isEmpty(), other);
            assertTrue(r.body().contains("The app asked to send you back to an address it did not give as its own, so nothing was sent there."), r.body());
            assertFalse(r.body().contains("attacker.example") || r.body().contains("8443") || r.body().contains("127.0.0.1:9"), "the address it named is not even shown");
        }
        // no client_id, an unknown one, one given twice: a page
        for (String q : List.of(AppSignIn.AUTHORIZE + "?response_type=code&redirect_uri=" + enc(CALLBACK), query("rzc_nobody", CALLBACK, SITE + "/mcp", null, "s"), query(client, CALLBACK, SITE + "/mcp", null, "s") + "&client_id=" + enc(client))) {
            HttpResponse<String> r = ada.browser().get(q);
            assertEquals(400, r.statusCode(), q + ": " + r.body());
            assertTrue(r.headers().firstValue("Location").isEmpty());
        }
        // a program on this computer: its loopback address matches at whatever port, and nothing else is loose
        HttpResponse<String> loop = ada.browser().get(query(client, "http://127.0.0.1:53211/cb", SITE + "/mcp", null, "s"));
        assertEquals(200, loop.statusCode(), loop.body());
        assertTrue(loop.body().contains("When you approve, you are sent back to a program on this computer. Approve only if you started it yourself, on this computer, just now."), loop.body());
        assertEquals(200, ada.browser().get(query(client, "http://localhost:6000/cb", SITE + "/mcp", null, "s")).statusCode());
        assertEquals(400, ada.browser().get(query(client, "http://127.0.0.1:6000/cb2", SITE + "/mcp", null, "s")).statusCode(), "another path is another address");
        // after the app and its address are checked: errors go back to it, with the state and iss
        String good = CALLBACK;
        Map<String, String[]> wrong = new LinkedHashMap<>();
        wrong.put("plain challenge", new String[]{query(client, good, SITE + "/mcp", null, "s").replace("code_challenge_method=S256", "code_challenge_method=plain"), "invalid_request"});
        wrong.put("no challenge", new String[]{query(client, good, SITE + "/mcp", null, "s").replaceAll("&code_challenge=[^&]+", ""), "invalid_request"});
        wrong.put("no method", new String[]{query(client, good, SITE + "/mcp", null, "s").replace("&code_challenge_method=S256", ""), "invalid_request"});
        wrong.put("token response", new String[]{query(client, good, SITE + "/mcp", null, "s").replace("response_type=code", "response_type=token"), "unsupported_response_type"});
        wrong.put("another site's resource", new String[]{query(client, good, "https://other.example/mcp", null, "s"), "invalid_target"});
        wrong.put("another address of this site", new String[]{query(client, good, SITE + "/v1/status", null, "s"), "invalid_target"});
        wrong.put("no resource", new String[]{query(client, good, null, null, "s"), "invalid_target"});
        wrong.put("a scope this service has not", new String[]{query(client, good, SITE + "/mcp", "read admin", "s"), "invalid_scope"});
        for (var e : wrong.entrySet()) {
            HttpResponse<String> r = ada.browser().get(e.getValue()[0]);
            assertEquals(303, r.statusCode(), e.getKey() + ": " + r.body());
            Map<String, String> back = sentBack(r);
            assertEquals(good, back.get(""), e.getKey());
            assertEquals(e.getValue()[1], back.get("error"), e.getKey());
            assertEquals("s", back.get("state"), e.getKey());
            assertEquals(SITE, back.get("iss"), e.getKey());
            assertNull(back.get("code"), e.getKey());
        }
        // a resource asked with its host in capitals is the same address; scope read alone offers read alone
        HttpResponse<String> read = ada.browser().get(query(client, good, "https://SERVICE.example/rpc", "read", "s"));
        assertEquals(200, read.statusCode(), read.body());
        assertFalse(read.body().contains(":write\""), "an app that asked to read is offered reading alone");
        // Cancel: access_denied, with the state
        String request = found(read.body(), "name=\"request\" value=\"([^\"]+)\"");
        Map<String, String> cancelled = sentBack(ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&op=cancel"));
        assertEquals("access_denied", cancelled.get("error")); assertEquals("s", cancelled.get("state")); assertEquals(SITE, cancelled.get("iss"));
    }

    @Test
    void aCodeIsGoodOnceForItsAppItsAddressItsVerifierAndAMinute(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK), other = app("Another app", CALLBACK, "https://assistant.example/other");
        String grant = ada.library().id() + ":write";
        // each wrong redemption is refused, and the code still stands for the right one within its minute
        String code = approve(ada.browser(), query(client, CALLBACK, SITE + "/mcp", null, "s"), grant).get("code");
        assertEquals("invalid_grant", M.readTree(redeem(code, other, CALLBACK, VERIFIER, null).body()).path("error").asText(), "another app");
        assertEquals("invalid_grant", M.readTree(redeem(code, client, "https://assistant.example/other", VERIFIER, null).body()).path("error").asText(), "another redirect address");
        assertEquals("invalid_request", M.readTree(redeem(code, client, CALLBACK, null, null).body()).path("error").asText(), "no verifier");
        assertEquals("invalid_grant", M.readTree(redeem(code, client, CALLBACK, VERIFIER.replace('a', 'b'), null).body()).path("error").asText(), "a wrong verifier");
        assertEquals("invalid_grant", M.readTree(redeem(code, client, CALLBACK, challenge(VERIFIER), null).body()).path("error").asText(), "the challenge itself is no verifier");
        assertEquals("invalid_target", M.readTree(redeem(code, client, CALLBACK, VERIFIER, SITE + "/rpc").body()).path("error").asText(), "another resource");
        HttpResponse<String> first = redeem(code, client, CALLBACK, VERIFIER, SITE + "/mcp");
        assertEquals(200, first.statusCode(), first.body());
        String access = M.readTree(first.body()).path("access_token").asText();
        assertEquals(200, mcp("/mcp", access, rpc(1, "tools/list", null)).statusCode());
        // used twice: refused, and what the first made is ended
        HttpResponse<String> second = redeem(code, client, CALLBACK, VERIFIER, SITE + "/mcp");
        assertEquals(400, second.statusCode());
        assertEquals("invalid_grant", M.readTree(second.body()).path("error").asText());
        assertEquals(401, mcp("/mcp", access, rpc(1, "tools/list", null)).statusCode(), "the first redemption's token ended with it");
        assertTrue(store.appConnections(ada.account().id()).isEmpty());
        assertTrue(store.audits(ada.account().id(), 0, 50).stream().anyMatch(a -> a.act().equals("app_reuse_ended")));
        // after a minute: refused
        String late = approve(ada.browser(), query(client, CALLBACK, SITE + "/mcp", null, "s"), grant).get("code");
        clock.addAndGet(AppSignIn.CODE_MS);
        assertEquals("invalid_grant", M.readTree(redeem(late, client, CALLBACK, VERIFIER, null).body()).path("error").asText());
        // a code that is no code
        assertEquals("invalid_grant", M.readTree(redeem("not-a-code", client, CALLBACK, VERIFIER, null).body()).path("error").asText());
        // a body given twice a parameter, or not form-encoded
        assertEquals("invalid_request", M.readTree(form(AppSignIn.TOKEN, "grant_type=authorization_code&grant_type=refresh_token").body()).path("error").asText());
        assertEquals("invalid_request", M.readTree(send("POST", AppSignIn.TOKEN, "{\"grant_type\":\"authorization_code\"}", "Content-Type", "application/json").body()).path("error").asText());
        assertEquals("unsupported_grant_type", M.readTree(form(AppSignIn.TOKEN, "grant_type=password&username=a&password=b").body()).path("error").asText());
    }

    @Test
    void aTokenIsACredentialAtTheMcpAddressItWasIssuedForAndNowhereElse(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        String access = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write").path("access_token").asText();
        assertEquals(200, mcp("/mcp", access, rpc(1, "tools/list", null)).statusCode());
        // a /v1 route: as a key that matches nothing
        HttpResponse<String> v1 = send("POST", "/v1/status", "{}", "Content-Type", "application/json", "Authorization", "Bearer " + access);
        assertEquals(403, v1.statusCode(), v1.body());
        assertTrue(v1.body().contains("That key does not match any this service made"), v1.body());
        for (String path : List.of(AccountService.USAGE, AccountService.ARCHIVE)) assertEquals(403, send("GET", path, null, "Authorization", "Bearer " + access).statusCode(), path);
        // the pages: nobody
        assertEquals(403, send("GET", "/account", null, "Authorization", "Bearer " + access).statusCode());
        // the other MCP address: 401, its own document named
        HttpResponse<String> rpc = mcp("/rpc", access, rpc(1, "tools/list", null));
        assertEquals(401, rpc.statusCode(), rpc.body());
        assertEquals("Bearer error=\"invalid_token\", resource_metadata=\"" + SITE + "/.well-known/oauth-protected-resource/rpc\", scope=\"read write\"", rpc.headers().firstValue("WWW-Authenticate").orElse(""));
        // a token for /rpc opens /rpc and not /mcp
        String forRpc = connect(ada, client, SITE + "/rpc", ada.library().id() + ":write").path("access_token").asText();
        assertEquals(200, mcp("/rpc", forRpc, rpc(1, "tools/list", null)).statusCode());
        assertEquals(401, mcp("/mcp", forRpc, rpc(1, "tools/list", null)).statusCode());
        // after its hour: 401
        clock.addAndGet(AppSignIn.ACCESS_MS);
        assertEquals(401, mcp("/mcp", access, rpc(1, "tools/list", null)).statusCode());
    }

    @Test
    void aTokenOpensItsOwnLibraryAloneAndNeverAnotherServicesNorIsItEverTheFreeDoor(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(FreeCalls.SETTING, "on");
        Person ada = person("Ada"), bo = person("Bo");
        store.setMember(bo.library().id(), ada.account().id(), "read", "test");   // Ada reads Bo's library too
        String client = app("An app", CALLBACK);
        String own = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write").path("access_token").asText();
        String bos = connect(ada, client, SITE + "/mcp", bo.library().id() + ":read").path("access_token").asText();
        assertTrue(libraryOf(own, "/mcp").contains("\"result\""));
        assertTrue(runner.up.containsKey(ada.library().id()) && !runner.up.containsKey(bo.library().id()), "Ada's own token started her library alone");
        libraryOf(bos, "/mcp");
        assertTrue(runner.up.containsKey(bo.library().id()));
        // a write is beyond the reading connection: offered read alone, given read alone
        assertEquals("read", store.appConnections(ada.account().id()).stream().filter(c -> c.library().equals(bo.library().id())).findFirst().orElseThrow().level());
        // forged, truncated and foreign tokens: 401 with invalid_token, never the free door that is on
        for (String t : List.of(own.substring(0, own.length() - 3), own + "x", AppSignIn.ACCESS + "A".repeat(43), "eyJhbGciOiJIUzI1NiJ9.e30.x", AppSignIn.REFRESH + "A".repeat(43), "nothing")) {
            HttpResponse<String> r = mcp("/mcp", t, rpc(1, "tools/list", null));
            assertEquals(401, r.statusCode(), t + ": " + r.body());
            assertTrue(r.headers().firstValue("WWW-Authenticate").orElse("").contains("invalid_token"));
            assertFalse(r.body().contains("library_quick"), "no free listing");
        }
        assertNull(store.guestNow(), "the free door was never opened by a token");
        // another service: its own store and its own tokens; this one's token is nothing there
        Path other = tmp.resolve("other");
        try (AccountStore s2 = AccountStore.open(other.resolve("accounts.db").toString())) {
            AccountService svc2 = AccountService.start(s2, "127.0.0.1", 0, self -> new AccountServiceTest.Here(self));
            try {
                HttpResponse<String> r = http().send(HttpRequest.newBuilder(URI.create(svc2.url() + "/mcp")).header("X-Forwarded-For", "203.0.113.9").header("X-Forwarded-Proto", "https")
                        .header("Content-Type", "application/json").header("Authorization", "Bearer " + own).POST(HttpRequest.BodyPublishers.ofString(rpc(1, "tools/list", null))).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(401, r.statusCode(), r.body());
            } finally { svc2.stop(); }
        }
    }

    @Test
    void aTokenStopsWhenItsPersonLosesTheLibraryItsKeeperOrThePersonIsSuspendedTheAccountIsDeletedOrTheyRemoveIt(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada"), bo = person("Bo");
        store.setMember(bo.library().id(), ada.account().id(), "write", "test");
        String client = app("An app", CALLBACK);
        String inBos = connect(ada, client, SITE + "/mcp", bo.library().id() + ":write").path("access_token").asText();
        String own = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write").path("access_token").asText();
        assertEquals(200, mcp("/mcp", inBos, rpc(1, "tools/list", null)).statusCode());
        // Bo takes Ada out of his library: her connection to it ends, as her keys for it do
        assertTrue(store.removeMember(bo.library().id(), ada.account().id()));
        assertEquals(401, mcp("/mcp", inBos, rpc(1, "tools/list", null)).statusCode());
        assertEquals(200, mcp("/mcp", own, rpc(1, "tools/list", null)).statusCode(), "her own library's stands");
        // suspended: refused as her keys are, kept for when she is let back
        assertTrue(store.setState(ada.account().id(), "active", "suspended"));
        HttpResponse<String> suspended = mcp("/mcp", own, rpc(1, "tools/list", null));
        assertEquals(403, suspended.statusCode(), suspended.body());
        assertTrue(suspended.body().contains("suspended"), suspended.body());
        assertTrue(store.setState(ada.account().id(), "suspended", "active"));
        assertEquals(200, mcp("/mcp", own, rpc(1, "tools/list", null)).statusCode());
        // the library's keeper suspended: the library is closed to everyone, her connection to it refused at the next request
        store.setMember(bo.library().id(), ada.account().id(), "write", "test");
        String inBosAgain = connect(ada, client, SITE + "/mcp", bo.library().id() + ":write").path("access_token").asText();
        assertTrue(store.setState(bo.account().id(), "active", "suspended"));
        HttpResponse<String> closed = mcp("/mcp", inBosAgain, rpc(1, "tools/list", null));
        assertEquals(403, closed.statusCode(), closed.body());
        assertTrue(closed.body().contains("is closed for now: the account that keeps it is not open"), closed.body());
        assertTrue(store.setState(bo.account().id(), "suspended", "active"));
        // she removes it on her account page: refused at once
        String id = store.appConnections(ada.account().id()).stream().filter(c -> c.library().equals(bo.library().id())).findFirst().orElseThrow().id();
        assertEquals(303, ada.browser().post("/account", "op=app-remove&id=" + enc(id)).statusCode());
        assertEquals(401, mcp("/mcp", inBosAgain, rpc(1, "tools/list", null)).statusCode());
        // a connection that writes, its person lowered to read: no more than she may now
        Person cy = person("Cy");
        store.setMember(cy.library().id(), ada.account().id(), "write", "test");
        String inCys = connect(ada, client, SITE + "/mcp", cy.library().id() + ":write").path("access_token").asText();
        assertTrue(store.changeMemberLevel(cy.library().id(), ada.account().id(), "read"));
        HttpResponse<String> write = mcp("/mcp", inCys, rpc(2, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"Which bridges opened in 1883?\"}}"));
        assertEquals(200, write.statusCode(), write.body());
        assertTrue(M.readTree(write.body()).path("error").path("message").asText().startsWith("Your account may read this library and not write to it."), "a connection that writes does no more than its person may now, and that is no scope of the app's: " + write.body());
        assertFalse(write.headers().firstValue("WWW-Authenticate").isPresent());
        // her account deleted: every connection ends with it
        AccountActs.delete(store, store.account(ada.account().id()), 0, AccountActs.By.cli());
        assertEquals(401, mcp("/mcp", own, rpc(1, "tools/list", null)).statusCode());
        assertEquals(401, mcp("/mcp", inCys, rpc(1, "tools/list", null)).statusCode());
        assertTrue(store.appConnections(ada.account().id()).isEmpty());
    }

    @Test
    void aReadConnectionAskingToWriteIsRefused403WithInsufficientScope(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        String read = connect(ada, client, SITE + "/mcp", ada.library().id() + ":read").path("access_token").asText();
        HttpResponse<String> r = mcp("/mcp", read, rpc(2, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"Which bridges opened in 1883?\"}}"));
        assertEquals(403, r.statusCode(), r.body());
        assertEquals("Bearer error=\"insufficient_scope\", scope=\"write\", resource_metadata=\"" + SITE + "/.well-known/oauth-protected-resource/mcp\", error_description=\"This connection reads only; writing needs it approved to read and write.\"",
                r.headers().firstValue("WWW-Authenticate").orElse(""));
        assertTrue(M.readTree(r.body()).path("error").path("message").asText().startsWith("This key reads only."), r.body());
        assertFalse(r.headers().firstValue(AppSignIn.MARK).isPresent(), "the mark never leaves the service");
        // reading is served
        assertEquals(200, mcp("/mcp", read, rpc(3, "tools/call", "{\"name\":\"library_job\",\"arguments\":{}}")).statusCode());
        // a key that reads only: answered as before, 200 with the error, no challenge
        String key = store.mintKey(ada.account().id(), ada.library().id(), "read", "a program").secret();
        HttpResponse<String> k = mcp("/mcp", key, rpc(2, "tools/call", "{\"name\":\"library_research\",\"arguments\":{\"question\":\"Which bridges opened in 1883?\"}}"));
        assertEquals(200, k.statusCode(), k.body());
        assertFalse(k.headers().firstValue("WWW-Authenticate").isPresent());
        assertFalse(k.headers().firstValue(AppSignIn.MARK).isPresent());
    }

    @Test
    void aRefreshTokenIsGoodOnceAndShownAgainEndsTheConnection(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK), other = app("Another app", CALLBACK);
        JsonNode t = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write");
        String r1 = t.path("refresh_token").asText();
        assertEquals("invalid_grant", M.readTree(refresh(r1, other).body()).path("error").asText(), "another app's");
        JsonNode t2 = M.readTree(refresh(r1, client).body());
        String r2 = t2.path("refresh_token").asText();
        assertEquals(200, mcp("/mcp", t2.path("access_token").asText(), rpc(1, "tools/list", null)).statusCode());
        assertEquals("invalid_scope", M.readTree(form(AppSignIn.TOKEN, "grant_type=refresh_token&refresh_token=" + enc(r2) + "&client_id=" + enc(client) + "&scope=admin").body()).path("error").asText());
        // the spent one again: copied, so the whole connection ends, the new pair with it
        HttpResponse<String> again = refresh(r1, client);
        assertEquals(400, again.statusCode());
        assertEquals("invalid_grant", M.readTree(again.body()).path("error").asText());
        assertEquals(401, mcp("/mcp", t2.path("access_token").asText(), rpc(1, "tools/list", null)).statusCode());
        assertEquals("invalid_grant", M.readTree(refresh(r2, client).body()).path("error").asText());
        assertTrue(store.audits(ada.account().id(), 0, 50).stream().anyMatch(a -> a.act().equals("app_reuse_ended")));
        // an access token is no refresh token
        JsonNode t3 = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write");
        assertEquals("invalid_grant", M.readTree(refresh(t3.path("access_token").asText(), client).body()).path("error").asText());
        // revocation by either token ends the connection; another app's revocation ends nothing
        assertEquals(200, form(AppSignIn.REVOKE, "token=" + enc(t3.path("access_token").asText()) + "&client_id=" + enc(other)).statusCode());
        assertEquals(200, mcp("/mcp", t3.path("access_token").asText(), rpc(1, "tools/list", null)).statusCode());
        assertEquals(200, form(AppSignIn.REVOKE, "token=" + enc(t3.path("refresh_token").asText()) + "&client_id=" + enc(client)).statusCode());
        assertEquals(401, mcp("/mcp", t3.path("access_token").asText(), rpc(1, "tools/list", null)).statusCode());
        assertEquals(200, form(AppSignIn.REVOKE, "token=nothing&client_id=" + enc(client)).statusCode(), "a token that is none: 200 (RFC 7009)");
    }

    @Test
    void aConnectionUnusedForItsDaysEndsAndZeroKeepsIt(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        JsonNode t = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write");
        clock.addAndGet(13 * 86_400_000L);
        JsonNode t2 = M.readTree(refresh(t.path("refresh_token").asText(), client).body());
        assertTrue(t2.has("access_token"), "used within its 14 days: renewed, " + t2);
        clock.addAndGet(14 * 86_400_000L + 1);
        assertEquals("invalid_grant", M.readTree(refresh(t2.path("refresh_token").asText(), client).body()).path("error").asText(), "14 days without use: ended");
        assertTrue(store.appConnections(ada.account().id()).isEmpty());
        assertTrue(store.audits(ada.account().id(), 0, 50).stream().anyMatch(a -> a.act().equals("app_idle_ended")));
        // 0: kept for ever
        set(AppSignIn.IDLE_DAYS, "0");
        JsonNode kept = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write");
        clock.addAndGet(400 * 86_400_000L);
        assertEquals(200, refresh(kept.path("refresh_token").asText(), client).statusCode());
    }

    @Test
    void theApprovalIsRefusedFromAnotherSiteReplayedOrSignedOutAndAsksForThePasswordAfterFiveMinutes(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        String grant = enc(ada.library().id() + ":write");
        HttpResponse<String> page = ada.browser().get(query(client, CALLBACK, SITE + "/mcp", null, "s"));
        String request = found(page.body(), "name=\"request\" value=\"([^\"]+)\"");
        // from another site: refused before anything is read, and the request still stands
        HttpResponse<String> cross = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + grant + "&op=approve", "Sec-Fetch-Site", "cross-site");
        assertEquals(403, cross.statusCode()); assertEquals(OwnPage.REFUSED + "\n", cross.body());
        HttpResponse<String> origin = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + grant + "&op=approve", "Origin", "https://attacker.example");
        assertEquals(403, origin.statusCode());
        // a signed-out browser, and another person's browser: refused
        Browser nobody = new Browser();
        HttpResponse<String> out = nobody.post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + grant + "&op=approve");
        assertEquals(403, out.statusCode()); assertTrue(out.body().contains("Sign in, and start again from the app."), out.body());
        Person bo = person("Bo");
        HttpResponse<String> notHers = bo.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + enc(bo.library().id() + ":write") + "&op=approve");
        assertEquals(403, notHers.statusCode()); assertTrue(notHers.body().contains("This request was used already, or it ran out."), notHers.body());
        // a library she may not open: refused
        assertEquals(403, ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + enc(bo.library().id() + ":write") + "&op=approve").statusCode());
        // approved once; the same again: refused
        assertEquals(200, ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + grant + "&op=approve").statusCode());
        HttpResponse<String> replayed = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + grant + "&op=approve");
        assertEquals(403, replayed.statusCode()); assertTrue(replayed.body().contains("This request was used already, or it ran out."));
        // the last proof older than five minutes: the password first, as for a key
        AccountPages.PROVEN_MS = 0;
        String again = found(ada.browser().get(query(client, CALLBACK, SITE + "/mcp", null, "s")).body(), "name=\"request\" value=\"([^\"]+)\"");
        HttpResponse<String> prove = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(again) + "&grant=" + grant + "&op=approve");
        assertEquals(200, prove.statusCode());
        assertTrue(prove.body().contains("Before this, show it is you.") && prove.body().contains("action=\"/oauth/authorize\"") && prove.body().contains("name=\"request\""), prove.body());
        assertEquals("DENY", prove.headers().firstValue("X-Frame-Options").orElse(""));
        HttpResponse<String> wrong = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(again) + "&grant=" + grant + "&op=approve&prove_password=nope");
        assertTrue(wrong.body().contains("That is not your password."));
        AccountPages.PROVEN_MS = 5 * 60_000L;
        store.sessionProvenAt(ada.browser().cookies.get(AccountService.COOKIE), 0);
        HttpResponse<String> proved = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(again) + "&grant=" + grant + "&op=approve&prove_password=" + enc("a password of Ada"));
        assertNotNull(sentBack(proved).get("code"), proved.body());
    }

    /** A sign-in begun, as the store keeps it (pending_signins), read straight from the store's file; null when there is none. */
    String pending(String key) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + AccountService.root().resolve("accounts.db"))) {
            var p = c.prepareStatement("SELECT value FROM pending_signins WHERE state = ?"); p.setString(1, key);
            var r = p.executeQuery();
            return r.next() ? r.getString(1) : null;
        }
    }

    long pendingRows() throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + AccountService.root().resolve("accounts.db")); var r = c.createStatement().executeQuery("SELECT COUNT(*) FROM pending_signins")) { r.next(); return r.getLong(1); }
    }

    @Test
    void aPersonNotSignedInSignsInAndComesBackToTheRequestKeptAsItWasChecked(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        Browser fresh = new Browser();
        String q = query(client, CALLBACK, SITE + "/mcp", null, "s-kept") + "&unknown=" + "y".repeat(200);
        HttpResponse<String> first = fresh.get(q);
        String handle = fresh.cookies.get(AppSignIn.COOKIE);
        assertEquals(303, first.statusCode());
        assertEquals("/login", first.headers().firstValue("Location").orElse(""));
        assertTrue(first.headers().allValues("Set-Cookie").stream().anyMatch(c -> c.startsWith(AppSignIn.COOKIE + "=") && c.contains("HttpOnly") && c.contains("Secure") && c.contains("SameSite=Lax")));
        // what is kept is the request as it was checked, never the query as it came
        JsonNode kept = M.readTree(pending("app:" + AppSignIn.hash(handle)));
        assertEquals(client, kept.path("client").asText()); assertEquals(CALLBACK, kept.path("redirect").asText()); assertEquals("s-kept", kept.path("state").asText());
        assertFalse(kept.toString().contains("unknown") || kept.toString().contains("yyyy"), kept.toString());
        // a request the app could not make is refused before the sign-in is asked
        assertEquals(400, new Browser().get(query(client, "https://attacker.example/cb", SITE + "/mcp", null, "s")).statusCode());
        HttpResponse<String> signedIn = fresh.post("/login", "name=Ada&password=" + enc("a password of Ada"));
        assertEquals(303, signedIn.statusCode(), signedIn.body());
        String back = signedIn.headers().firstValue("Location").orElse("");
        assertEquals(AppSignIn.AUTHORIZE + "?" + AppSignIn.RESUME, back, "back to the request this browser's cookie names; nothing of it rides in the address");
        HttpResponse<String> approval = fresh.get(back);
        assertEquals(200, approval.statusCode(), approval.body());
        assertTrue(approval.body().contains("An app that calls itself <q>An app</q>"), approval.body());
        assertFalse(fresh.cookies.containsKey(AppSignIn.COOKIE), "the cookie is spent");
        assertNull(pending("app:" + AppSignIn.hash(handle)), "the kept request was taken once");
        Map<String, String> sent = sentBack(fresh.post(AppSignIn.AUTHORIZE, "request=" + enc(found(approval.body(), "name=\"request\" value=\"([^\"]+)\"")) + "&grant=" + enc(ada.library().id() + ":write") + "&op=approve"));
        assertEquals("s-kept", sent.get("state"), "the state it was asked with goes back");
        assertEquals(200, redeem(sent.get("code"), client, CALLBACK, VERIFIER, SITE + "/mcp").statusCode());
        // the same way back again, the cookie gone: nothing to come back to
        HttpResponse<String> again = fresh.get(back);
        assertEquals(403, again.statusCode());
        assertTrue(again.body().contains("This request was used already, or it ran out."), again.body());
    }

    @Test
    void aRequestWithAMegabyteOfJunkStoresNothingAndOneTheServerTakesIsAnsweredWithThePage(@TempDir Path tmp) throws Exception {
        start(tmp);
        String client = app("An app", CALLBACK);
        long before = pendingRows();
        // a megabyte: the JDK's own server takes no request line that long (its header limit) and closes the connection unread
        try { HttpResponse<String> mb = new Browser().get(query(client, CALLBACK, SITE + "/mcp", null, "s") + "&x=" + "a".repeat(1_000_000)); assertTrue(mb.statusCode() >= 400, "refused: " + mb.statusCode()); }
        catch (IOException closed) { /* the server closed the connection: nothing was read */ }
        assertEquals(before, pendingRows(), "nothing was kept");
        // what the server takes but is longer than an authorization request may be: this service's page, and nothing kept
        HttpResponse<String> r = new Browser().get(query(client, CALLBACK, SITE + "/mcp", null, "s") + "&x=" + "a".repeat(200_000));
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("This request is not one this service takes. Start again from the app."), r.body().substring(0, Math.min(500, r.body().length())));
        assertTrue(r.headers().allValues("Set-Cookie").stream().noneMatch(c -> c.startsWith(AppSignIn.COOKIE + "=")));
        assertEquals(before, pendingRows(), "nothing was kept");
        assertEquals(303, new Browser().get(query(client, CALLBACK, SITE + "/mcp", null, "s")).statusCode(), "the control: the same request without the junk is taken");
        assertEquals(before + 1, pendingRows());
    }

    @Test
    void theEndpointsAnswerOverHttpsAloneAndOffMeansNotThere(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        HttpResponse<String> plain = http().send(HttpRequest.newBuilder(URI.create(svc.url() + query(client, CALLBACK, SITE + "/mcp", null, "s"))).header("X-Forwarded-For", "203.0.113.9")
                .header("Cookie", AccountService.COOKIE + "=" + ada.browser().cookies.get(AccountService.COOKIE)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, plain.statusCode());
        assertTrue(plain.body().contains("Apps connect here only over https."), plain.body());
        HttpResponse<String> token = http().send(HttpRequest.newBuilder(URI.create(svc.url() + AppSignIn.TOKEN)).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("grant_type=refresh_token&refresh_token=x&client_id=y")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, token.statusCode()); assertEquals("invalid_request", M.readTree(token.body()).path("error").asText());
        // off: the addresses answer as any other address of the service does, and a token is no key
        String access = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write").path("access_token").asText();
        set(AppSignIn.SETTING, "off");
        assertEquals(403, send("GET", AppSignIn.SERVER_DOC, null).statusCode());
        HttpResponse<String> off = mcp("/mcp", access, rpc(1, "tools/list", null));
        assertEquals(403, off.statusCode());
        assertTrue(off.body().contains("That key does not match any this service made"), off.body());
        HttpResponse<String> none = mcp("/mcp", null, rpc(1, "tools/list", null));
        assertEquals(403, none.statusCode(), "no 401 while apps do not sign in");
        assertFalse(none.headers().firstValue("WWW-Authenticate").isPresent());
        // an address with a path is no issuer: off too
        set(AppSignIn.SETTING, null);
        set(AccountService.ADDRESS, SITE + "/zosho");
        assertFalse(AppSignIn.on());
        set(AccountService.ADDRESS, "http://service.example");
        assertFalse(AppSignIn.on());
        set(AccountService.ADDRESS, SITE + "/");
        assertTrue(AppSignIn.on());
    }

    /** Whether a page carries the two headers that keep it out of another site's frame. */
    static boolean neverFramed(HttpResponse<String> r) {
        return "DENY".equals(r.headers().firstValue("X-Frame-Options").orElse("")) && r.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'");
    }

    @Test
    void everyPageTheServiceServesItselfIsShownInsideNoOtherSitesPage(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        AccountService.Made op = svc.newAccount("Olga Operator", "", true, "test");
        Browser operator = new Browser();
        operator.cookies.put(AccountService.COOKIE, store.newSession(op.account().id(), "", "a browser", 1, "password", ""));
        Map<String, HttpResponse<String>> pages = new LinkedHashMap<>();
        pages.put("the sign-in page", new Browser().get("/login"));
        pages.put("a join link that does not open", new Browser().get("/join?code=nothing"));
        pages.put("the account page", ada.browser().get("/account"));
        pages.put("the sign-out page", ada.browser().get("/logout"));
        pages.put("the operator's page", operator.get("/operator"));
        AccountPages.PROVEN_MS = 0;
        pages.put("the page that asks to show it is you", ada.browser().post("/account", "op=key-new&library=" + enc(ada.library().id()) + "&level=read&label=x"));
        AccountPages.PROVEN_MS = 5 * 60_000L;
        // a library's own page, passed on: as the library sends it
        HttpResponse<String> library = ada.browser().get("/");
        assertEquals(200, library.statusCode(), library.body().substring(0, Math.min(300, library.body().length())));
        // it forbids being shown inside another site's page itself, as every page does since 0.8.12
        assertEquals("DENY", library.headers().firstValue("X-Frame-Options").orElse(""), "a library's own page says it too");
        assertTrue(library.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"), library.headers().map().toString());
        set(RateLimits.Limit.PAGES.setting(), "1 per minute");
        Browser busy = new Browser(); busy.cookies.putAll(ada.browser().cookies);
        busy.get("/account");
        pages.put("a page a limit stopped", busy.get("/account"));
        set(RateLimits.Limit.PAGES.setting(), null);
        for (var e : pages.entrySet()) {
            assertTrue(e.getValue().headers().firstValue("Content-Type").orElse("").startsWith("text/html"), e.getKey() + " is a page: " + e.getValue().statusCode());
            assertTrue(neverFramed(e.getValue()), e.getKey() + ": " + e.getValue().headers().map());
        }
        assertEquals(429, pages.get("a page a limit stopped").statusCode());
    }

    @Test
    void anAppsConnectionNeverChangesWhoOpensTheLibraryNorAnyKeyAndReadsAsAKeyDoes(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        String token = connect(ada, client, SITE + "/rpc", ada.library().id() + ":write").path("access_token").asText();
        String key = store.mintKey(ada.account().id(), ada.library().id(), "write", "a program").secret();
        String sentence = "An app connected to a library cannot let anyone in, take anyone out, or make or revoke keys. Do that on your account page.";
        for (String args : List.of("{\"op\":\"invite\",\"name\":\"Ben\",\"level\":\"read\"}", "{\"op\":\"allow\",\"name\":\"Ben\",\"level\":\"write\"}", "{\"op\":\"remove\",\"name\":\"Bo\"}",
                "{\"op\":\"key_revoke\",\"id\":\"K-1\"}", "{\"op\":\"key_new\",\"label\":\"x\"}")) {
            HttpResponse<String> r = mcp("/rpc", token, rpc(1, "tools/call", "{\"name\":\"library_access\",\"arguments\":" + args + "}"));
            assertEquals(200, r.statusCode(), r.body());
            assertEquals(sentence, M.readTree(r.body()).path("error").path("message").asText(), args + ": " + r.body());
        }
        assertTrue(store.audits(ada.account().id(), 0, 100).stream().noneMatch(a -> a.act().equals("member_invited") || a.act().equals("key_revoked")), "nothing was done");
        assertTrue(store.invitations(ada.library().id()).isEmpty());
        // reading who opens it and her keys: as a key reads them
        JsonNode list = M.readTree(mcp("/rpc", token, rpc(2, "tools/call", "{\"name\":\"library_access\",\"arguments\":{\"op\":\"list\"}}")).body());
        assertEquals("Ada", list.path("result").path("structuredContent").path("keeper").asText(), list.toString());
        JsonNode keys = M.readTree(mcp("/rpc", token, rpc(3, "tools/call", "{\"name\":\"library_access\",\"arguments\":{\"op\":\"keys\"}}")).body());
        assertEquals(1, keys.path("result").path("structuredContent").path("keys").size(), keys.toString());
        // the control: her write key lets someone in, as it always has
        HttpResponse<String> byKey = send("POST", "/rpc", rpc(4, "tools/call", "{\"name\":\"library_access\",\"arguments\":{\"op\":\"invite\",\"name\":\"Ben\",\"level\":\"read\"}}"), "Content-Type", "application/json", "Authorization", "Bearer " + key);
        assertTrue(M.readTree(byKey.body()).path("result").path("structuredContent").path("link").asText().contains("/join?code="), byKey.body());
    }

    @Test
    void aConnectionWhoseSiteTheOperatorNoLongerAllowsEndsAtItsNextRenewal(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK, "http://127.0.0.1/cb");
        JsonNode site = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write");
        Map<String, String> back = approve(ada.browser(), query(client, "http://127.0.0.1:5123/cb", SITE + "/mcp", null, "s"), ada.library().id() + ":read");
        JsonNode loop = M.readTree(redeem(back.get("code"), client, "http://127.0.0.1:5123/cb", VERIFIER, SITE + "/mcp").body());
        set(AppSignIn.SITES, "assistant.example");
        JsonNode stays = M.readTree(refresh(site.path("refresh_token").asText(), client).body());
        assertTrue(stays.has("access_token"), "its site is on the list: renewed, " + stays);
        HttpResponse<String> ended = refresh(loop.path("refresh_token").asText(), client);
        assertEquals("invalid_grant", M.readTree(ended.body()).path("error").asText(), "a program on the person's computer, and the list has no localhost");
        set(AppSignIn.SITES, "other.example");
        assertEquals("invalid_grant", M.readTree(refresh(stays.path("refresh_token").asText(), client).body()).path("error").asText());
        assertTrue(store.appConnections(ada.account().id()).isEmpty());
        assertEquals(2, store.audits(ada.account().id(), 0, 100).stream().filter(a -> a.act().equals("app_site_ended")).count());
        assertEquals("an app's connection ended, because its site is no longer allowed here", AccountPages.actSaid("app_site_ended"));
    }

    @Test
    void aPasswordChangedEndsTheAppsConnectionsAndSigningOutEverywhereDoesNot(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        String one = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write").path("access_token").asText();
        // signing out everywhere: the browsers, not the apps
        Browser other = new Browser(); other.cookies.put(AccountService.COOKIE, store.newSession(ada.account().id(), "", "another browser", 1, "password", ""));
        assertEquals(303, other.post("/account", "op=signout-all").statusCode());
        assertEquals(200, mcp("/mcp", one, rpc(1, "tools/list", null)).statusCode(), "signing out everywhere is browsers alone");
        Browser again = new Browser(); again.cookies.put(AccountService.COOKIE, store.newSession(ada.account().id(), "", "a browser", 1, "password", ""));
        // a new password on the account page
        HttpResponse<String> changed = again.post("/account", "op=password&current=" + enc("a password of Ada") + "&password=" + enc("a new long password of Ada") + "&again=" + enc("a new long password of Ada"));
        assertEquals(303, changed.statusCode(), changed.body());
        assertEquals(401, mcp("/mcp", one, rpc(1, "tools/list", null)).statusCode());
        assertTrue(store.audits(ada.account().id(), 0, 100).stream().anyMatch(a -> a.act().equals("app_password_ended")));
        // a new password from a join link
        String two = connect(new Person(ada.account(), ada.library(), again), client, SITE + "/mcp", ada.library().id() + ":read").path("access_token").asText();
        String code = store.newInvite(ada.account().id(), "test", AccountService.JOIN_DAYS);
        Browser join = new Browser();
        assertEquals(200, join.get("/join?code=" + code).statusCode());
        assertEquals(303, join.post("/join", "code=" + enc(code) + "&password=" + enc("a third long password") + "&again=" + enc("a third long password")).statusCode());
        assertEquals(401, mcp("/mcp", two, rpc(1, "tools/list", null)).statusCode());
        assertEquals(2, store.audits(ada.account().id(), 0, 100).stream().filter(a -> a.act().equals("app_password_ended")).count());
    }

    @Test
    void aRefreshTokenTurnedInIsKeptAsLongAsItsReuseMustBeSeenAndThenForgotten(@TempDir Path tmp) throws Exception {
        start(tmp);
        set(AppSignIn.IDLE_DAYS, "0");   // for ever: a turned-in token is kept 14 days
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        JsonNode t1 = connect(ada, client, SITE + "/mcp", ada.library().id() + ":write");
        String id = store.appConnections(ada.account().id()).get(0).id();
        JsonNode t2 = M.readTree(refresh(t1.path("refresh_token").asText(), client).body());
        assertEquals(1L, store.appTokenCounts(id).get("refresh:used"));
        clock.addAndGet(15 * 86_400_000L);
        JsonNode t3 = M.readTree(refresh(t2.path("refresh_token").asText(), client).body());
        assertEquals(1L, store.appTokenCounts(id).get("refresh:used"), "the one turned in 15 days ago is forgotten, the newer kept: " + store.appTokenCounts(id));
        assertEquals(1L, store.appTokenCounts(id).get("refresh:live"));
        assertEquals("invalid_grant", M.readTree(refresh(t1.path("refresh_token").asText(), client).body()).path("error").asText(), "forgotten: not known");
        assertTrue(M.readTree(refresh(t3.path("refresh_token").asText(), client).body()).has("access_token"), "and so it no longer ends the connection");
        // within its days, a turned-in token shown again still ends the connection
        assertEquals("invalid_grant", M.readTree(refresh(t2.path("refresh_token").asText(), client).body()).path("error").asText());
        assertTrue(store.appConnections(ada.account().id()).isEmpty());
        assertEquals(14L * 86_400_000L, AppSignIn.keepUsedMs());
        set(AppSignIn.IDLE_DAYS, "30");
        assertEquals(30L * 86_400_000L, AppSignIn.keepUsedMs());
    }

    @Test
    void theCapOfFiftyHoldsAtRedemptionTooAndTheRevocationTakesItsTokenFromTheForm(@TempDir Path tmp) throws Exception {
        start(tmp);
        Person ada = person("Ada");
        String client = app("An app", CALLBACK);
        for (int i = 0; i < AppSignIn.MOST - 1; i++) {
            store.appCodePut("h" + i, "{}", clock.get());
            store.appCodeRedeem("h" + i, new AccountStore.AppConnection("C-x" + i, ada.account().id(), ada.library().id(), "read", client, "An app", "assistant.example", SITE + "/mcp", clock.get(), clock.get()), "a" + i, clock.get() + 1000, "r" + i, clock.get());
        }
        String c1 = approve(ada.browser(), query(client, CALLBACK, SITE + "/mcp", null, "s"), ada.library().id() + ":write").get("code");
        String c2 = approve(ada.browser(), query(client, CALLBACK, SITE + "/mcp", null, "s"), ada.library().id() + ":write").get("code");
        JsonNode first = M.readTree(redeem(c1, client, CALLBACK, VERIFIER, SITE + "/mcp").body());
        assertTrue(first.has("access_token"), first.toString());
        HttpResponse<String> second = redeem(c2, client, CALLBACK, VERIFIER, SITE + "/mcp");
        assertEquals("invalid_grant", M.readTree(second.body()).path("error").asText(), "approved before the fiftieth was made, turned in after: " + second.body());
        assertEquals(AppSignIn.MOST, store.appConnections(ada.account().id()).size());
        // a revocation with a bearer header beside its form: the token is the form's (RFC 7009), and the header is no key there
        HttpResponse<String> revoked = form(AppSignIn.REVOKE, "token=" + enc(first.path("refresh_token").asText()) + "&client_id=" + enc(client), "Authorization", "Bearer " + first.path("access_token").asText());
        assertEquals(200, revoked.statusCode(), revoked.body());
        assertEquals(AppSignIn.MOST - 1, store.appConnections(ada.account().id()).size());
        assertEquals(401, mcp("/mcp", first.path("access_token").asText(), rpc(1, "tools/list", null)).statusCode());
    }

    @Test
    void someoneWhoSignsInAtTheProviderAloneProvesItThereAndComesBackToTheApproval(@TempDir Path tmp) throws Exception {
        start(tmp);
        OidcTest.Stub stub = new OidcTest.Stub();
        Oidc.OVERRIDE = OidcTest.settings(stub, "example.org");
        AccountService.SIGNUP_OVERRIDE = "anyone";
        try {
            Browser b = new Browser();
            HttpResponse<String> go = b.get("/login/oidc");
            Map<String, String> q = OidcTest.query(go.headers().firstValue("Location").orElse(""));
            stub.nonce = q.get("nonce");
            assertEquals(303, b.get("/login/oidc/callback?code=code-1&state=" + q.get("state")).statusCode());
            AccountStore.Account ann = store.accountByVerifiedMail("ann@example.org");
            assertFalse(ann.hasPassword());
            String lib = store.librariesKeptBy(ann.id()).get(0).id(), client = app("An app", CALLBACK);
            String request = found(b.get(query(client, CALLBACK, SITE + "/mcp", null, "s-p")).body(), "name=\"request\" value=\"([^\"]+)\"");
            store.sessionProvenAt(b.cookies.get(AccountService.COOKIE), 0);
            HttpResponse<String> asked = b.post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + enc(lib + ":write") + "&op=approve");
            assertTrue(asked.body().contains("/login/oidc?again=1"), asked.body());
            go = b.get("/login/oidc?again=1");
            q = OidcTest.query(go.headers().firstValue("Location").orElse(""));
            stub.nonce = q.get("nonce"); stub.authTime = System.currentTimeMillis() / 1000;
            HttpResponse<String> proved = b.get("/login/oidc/callback?code=code-1&state=" + q.get("state"));
            assertEquals(AppSignIn.AUTHORIZE + "?" + AppSignIn.PROVED, proved.headers().firstValue("Location").orElse(""), "back to the approval it was asked from");
            HttpResponse<String> page = b.get(AppSignIn.AUTHORIZE + "?" + AppSignIn.PROVED);
            assertEquals(200, page.statusCode(), page.body());
            assertEquals(request, found(page.body(), "name=\"request\" value=\"([^\"]+)\""), "the same request, as it was kept for this browser");
            Map<String, String> sent = sentBack(b.post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + enc(lib + ":write") + "&op=approve"));
            assertEquals("s-p", sent.get("state"));
            assertEquals(200, redeem(sent.get("code"), client, CALLBACK, VERIFIER, SITE + "/mcp").statusCode());
            assertEquals(403, b.get(AppSignIn.AUTHORIZE + "?" + AppSignIn.PROVED).statusCode(), "taken once");
        } finally { stub.stop(); Oidc.OVERRIDE = null; Oidc.forget(); AccountService.SIGNUP_OVERRIDE = null; }
    }

    @Test
    void nothingOfATokenACodeAVerifierAHandleOrTheStateIsInAnyLogLineOrTheAuditLog(@TempDir Path tmp) throws Exception {
        // every line the program logs, at every level, and the JDK's own HTTP server's lines at every level too
        Logger root = (Logger) LoggerFactory.getLogger("ROOT");
        Level was = root.getLevel();
        root.setLevel(Level.ALL);
        ListAppender<ILoggingEvent> logged = new ListAppender<>(); logged.start(); root.addAppender(logged);
        var jdk = LogManager.getLogManager().getLogger("");   // the JDK's own logging, where its HTTP server writes
        var jdkWas = jdk.getLevel();
        List<String> jdkLines = new CopyOnWriteArrayList<>(), jdkDebug = new CopyOnWriteArrayList<>();
        Handler h = new Handler() {   // a handler takes every level unless told otherwise
            @Override public void publish(LogRecord r) { (r.getLevel().intValue() >= 800 ? jdkLines : jdkDebug).add(new SimpleFormatter().formatMessage(r)); }   // 800: INFO, the level the JDK's logging runs at unless set
            @Override public void flush() { }
            @Override public void close() { }
        };
        jdk.setLevel(h.getLevel()); jdk.addHandler(h);
        try {
            start(tmp);
            Person ada = person("Ada");
            String client = app("An app", CALLBACK), state = "the-apps-own-state-7f3a9c";
            // the approval: its request handle in the page
            HttpResponse<String> page = ada.browser().get(query(client, CALLBACK, SITE + "/mcp", null, state));
            String request = found(page.body(), "name=\"request\" value=\"([^\"]+)\"");
            Map<String, String> back = sentBack(ada.browser().post(AppSignIn.AUTHORIZE, "request=" + enc(request) + "&grant=" + enc(ada.library().id() + ":write") + "&op=approve"));
            // a browser not signed in: the handle its cookie carries
            Browser fresh = new Browser();
            fresh.get(query(client, CALLBACK, SITE + "/mcp", null, state));
            String cookie = fresh.cookies.get(AppSignIn.COOKIE);
            // the tokens, a refresh, a refresh shown again, a code shown again, a call, a revocation
            JsonNode t = M.readTree(redeem(back.get("code"), client, CALLBACK, VERIFIER, SITE + "/mcp").body());
            JsonNode t2 = M.readTree(refresh(t.path("refresh_token").asText(), client).body());
            refresh(t.path("refresh_token").asText(), client);
            redeem(back.get("code"), client, CALLBACK, VERIFIER, SITE + "/mcp");
            mcp("/mcp", t2.path("access_token").asText(), rpc(1, "tools/list", null));
            form(AppSignIn.REVOKE, "token=" + enc(t2.path("access_token").asText()) + "&client_id=" + enc(client));
            // and the paths that log: an app refused, a document that is refused, a registration
            ada.browser().get(query("rzc_nobody", CALLBACK, SITE + "/mcp", null, state));
            ada.browser().get(query("https://10.0.0.1/app.json", CALLBACK, SITE + "/mcp", null, state));
            send("POST", AppSignIn.REGISTRATION, "{\"client_name\":\"A registered app\",\"redirect_uris\":[\"" + CALLBACK + "\"]}", "Content-Type", "application/json");
            List<String> secrets = List.of(back.get("code"), VERIFIER, t.path("access_token").asText(), t.path("refresh_token").asText(), t2.path("access_token").asText(), t2.path("refresh_token").asText(), request, cookie, state);
            StringBuilder all = new StringBuilder();
            for (ILoggingEvent e : logged.list) all.append(e.getFormattedMessage()).append('\n');
            for (String l : jdkLines) all.append(l).append('\n');
            for (AccountStore.Audit a : store.audits(null, 0, 1000)) all.append(a).append('\n');
            String text = all.toString();
            assertTrue(text.contains("An app was refused") && text.contains("An app registered"), "the instrument: the paths that log were taken: " + text);
            assertTrue(store.audits(null, 0, 1000).stream().map(AccountStore.Audit::act).toList().containsAll(List.of("app_connected", "app_reuse_ended")), "and audited");
            for (String s : secrets) assertFalse(text.contains(s), "a secret in a log line or the audit log: " + s.substring(0, 6) + "…\n" + text.lines().filter(l -> l.contains(s)).limit(3).toList());
            for (String s : secrets) assertFalse(text.contains(AppSignIn.hash(s)), "nor its hash");
            // the JDK's own server, its debug level turned on (this program never does): its request lines hold an authorization request's
            // query, the app's state among it, and nothing that opens anything (a code, a token, a verifier, a handle never rides in one)
            String debug = String.join("\n", jdkDebug);
            assertTrue(debug.contains("Exchange request line: GET /oauth/authorize?"), "the instrument: the debug lines were caught");
            for (String s : secrets.subList(0, secrets.size() - 1)) assertFalse(debug.contains(s), "at the JDK's debug level: " + s.substring(0, 6) + "…");
            assertTrue(debug.lines().filter(l -> l.contains(state)).allMatch(l -> l.startsWith("Exchange request line: GET /oauth/authorize?")), "the state only in the request lines of the authorization requests");
        } finally { root.detachAppender(logged); root.setLevel(was); jdk.removeHandler(h); jdk.setLevel(jdkWas); }
    }
}
