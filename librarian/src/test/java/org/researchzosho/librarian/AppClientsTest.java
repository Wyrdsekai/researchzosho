package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.tools.Addresses;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which apps may sign in (2026-12-05): an app known by its client metadata document, fetched from a stand-in for its site on the loopback
 * (the one seam, {@link AppClients#standIn}, which names the stand-in's ids alone: every other id meets every rule, so the refusals of a
 * private, loopback or link-local host are shown unrelaxed); an app that registers by request; and the operator's list of sites. The
 * service and the browser are AppSignInTest's.
 */
class AppClientsTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String DOC = "https://client.example/app.json", CALLBACK = AppSignInTest.CALLBACK, SITE = AppSignInTest.SITE;

    final AppSignInTest h = new AppSignInTest();
    HttpServer site;
    final Map<String, AtomicInteger> asked = new ConcurrentHashMap<>();
    final CountDownLatch never = new CountDownLatch(1);

    /** The stand-in site: each document as its path says, and how often each was asked for. */
    void site() throws Exception {
        site = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        site.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        site.createContext("/", x -> {
            String p = x.getRequestURI().getPath();
            asked.computeIfAbsent(p, k -> new AtomicInteger()).incrementAndGet();
            String id = "https://client.example" + p, body = "{\"client_id\":\"" + id + "\",\"client_name\":\"Stand-in Assistant\",\"redirect_uris\":[\"" + CALLBACK + "\",\"http://127.0.0.1/callback\"]}";
            int status = 200;
            switch (p) {
                case "/app.json" -> x.getResponseHeaders().set("Cache-Control", "public, max-age=600");
                case "/moved.json" -> { status = 302; x.getResponseHeaders().set("Location", "https://elsewhere.example/app.json"); body = ""; }
                case "/big.json" -> body = "{\"client_id\":\"" + id + "\",\"client_name\":\"" + "x".repeat(6000) + "\",\"redirect_uris\":[\"" + CALLBACK + "\"]}";
                case "/slow.json" -> { try { never.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                case "/text.json" -> body = "<html>not a document</html>";
                case "/other.json" -> body = body.replace(id, DOC);
                case "/noname.json" -> body = body.replace("\"client_name\":\"Stand-in Assistant\",", "");
                case "/secret.json" -> body = body.replace("}", ",\"token_endpoint_auth_method\":\"private_key_jwt\"}");
                case "/both.json" -> body = body.replace("}", ",\"token_endpoint_auth_methods_supported\":[\"private_key_jwt\",\"none\"]}");
                case "/plainredirect.json" -> body = body.replace(CALLBACK, "http://assistant.example/callback");
                case "/nostore.json" -> x.getResponseHeaders().set("Cache-Control", "no-store");
                case "/gone.json" -> { status = 404; body = "{}"; }
                default -> { }
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            if (b.length > 0) try (OutputStream os = x.getResponseBody()) { os.write(b); }
            x.close();
        });
        site.start();
        String at = "http://127.0.0.1:" + site.getAddress().getPort();
        AppClients.standIn(id -> id.startsWith("https://client.example/") ? at + id.substring("https://client.example".length()) : null);
    }

    @AfterEach void stop() {
        never.countDown();
        if (site != null) site.stop(0);
        AppClients.standIn(null);
        AppClients.TIME = Duration.ofSeconds(5);
        AppClients.forget();
        h.stop();
    }

    int asked(String path) { AtomicInteger n = asked.get(path); return n == null ? 0 : n.get(); }

    /** A request through the trusted router from the address {@code from}, a JSON body or none. */
    HttpResponse<String> from(String from, String method, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(h.svc.url() + path)).header("X-Forwarded-For", from).header("X-Forwarded-Proto", "https");
        if (json == null) b.GET(); else b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
        return AppSignInTest.http().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String registration(String name) { return "{\"client_name\":\"" + name + "\",\"redirect_uris\":[\"" + CALLBACK + "\"]}"; }

    @Test
    void anAppWhosePersonIsSigningInIsStillKnownAfterAFloodOfRegistrations(@TempDir Path tmp) throws Exception {
        h.start(tmp);
        h.set(RateLimits.Limit.REGISTER.setting(), "off");
        h.person("Ada");
        // app X registers, and sends its person, not signed in yet, to approve it: the request is accepted, and X is asked with
        String x = M.readTree(from("203.0.113.40", "POST", AppSignIn.REGISTRATION, registration("App X")).body()).path("client_id").asText();
        AppSignInTest.Browser person = h.new Browser();
        HttpResponse<String> first = person.get(AppSignInTest.query(x, CALLBACK, SITE + "/mcp", null, "s-x"));
        assertEquals(303, first.statusCode(), first.body());
        // a flood from many other addresses: more than the cap of registrations nobody has asked with
        for (int i = 0; i < AppClients.UNUSED_MOST + 20; i++) { h.clock.incrementAndGet(); assertEquals(201, from("198.51.100." + (i % 200), "POST", AppSignIn.REGISTRATION, registration("Flood " + i)).statusCode(), "registration " + i); }
        assertEquals(AppClients.UNUSED_MOST, h.store.appClientsUnused(), "the cap held: the flood's oldest gave way");
        // the person comes back from signing in, and X is still known
        HttpResponse<String> in = person.post("/login", "name=Ada&password=" + AppSignInTest.enc("a password of Ada"));
        assertEquals(AppSignIn.AUTHORIZE + "?" + AppSignIn.RESUME, in.headers().firstValue("Location").orElse(""));
        HttpResponse<String> approval = person.get(AppSignIn.AUTHORIZE + "?" + AppSignIn.RESUME);
        assertEquals(200, approval.statusCode(), approval.body());
        assertTrue(approval.body().contains("An app that calls itself <q>App X</q>"), approval.body());
    }

    @Test
    void anAddressFloodingRegistrationsGivesUpItsOwnFirst(@TempDir Path tmp) throws Exception {
        h.start(tmp);
        h.set(RateLimits.Limit.REGISTER.setting(), "off");
        String y = M.readTree(from("203.0.113.50", "POST", AppSignIn.REGISTRATION, registration("App Y")).body()).path("client_id").asText();
        List<String> flood = new ArrayList<>();
        for (int i = 0; i < AppClients.PER_ADDRESS + 5; i++) { h.clock.incrementAndGet(); flood.add(M.readTree(from("198.51.100.9", "POST", AppSignIn.REGISTRATION, registration("Flood " + i)).body()).path("client_id").asText()); }
        assertNotNull(h.store.appClient(y), "another address's registration is not given up for this one's flood");
        for (int i = 0; i < 5; i++) assertEquals(null, h.store.appClient(flood.get(i)), "the flooding address's own oldest, " + i);
        for (int i = 5; i < flood.size(); i++) assertNotNull(h.store.appClient(flood.get(i)), "its newest twenty, " + i);
    }

    @Test
    void aDocumentFetchedIsCountedAgainstTheAskingAddressAndOnlyPort443IsTaken(@TempDir Path tmp) throws Exception {
        h.start(tmp); site();
        AppSignInTest.Person ada = h.person("Ada");
        h.set(RateLimits.Limit.REGISTER.setting(), "2 per hour");
        assertEquals(200, open(ada, DOC, CALLBACK).statusCode());
        assertEquals(200, open(ada, "https://client.example/both.json", CALLBACK).statusCode());
        HttpResponse<String> third = open(ada, "https://client.example/nostore.json", CALLBACK);
        assertEquals(429, third.statusCode(), third.body());
        assertTrue(third.body().contains("Too many new apps from this address. Try again in "), third.body());
        assertTrue(third.headers().firstValue("Retry-After").isPresent());
        assertEquals(0, asked("/nostore.json"), "nothing was fetched over the limit");
        assertEquals(200, open(ada, DOC, CALLBACK).statusCode(), "a document kept costs nothing");
        assertEquals(1, asked("/app.json"));
        assertEquals("at a port other than 443", AppClients.badAddress("https://client.example:8443/app.json"));
        assertEquals("at a port other than 443", AppClients.badAddress("https://client.example:22/app.json"));
        assertNull(AppClients.badAddress("https://client.example:443/app.json"));
        assertNull(AppClients.badAddress("https://client.example/app.json"));
    }

    @Test
    void aRedirectAddressOnTheServicesOwnHostIsRefusedEverywhere(@TempDir Path tmp) throws Exception {
        h.start(tmp); site();
        AppSignInTest.Person ada = h.person("Ada");
        String own = SITE + "/account", ownPort = "https://SERVICE.example:8443/cb";
        assertFalse(AppClients.allowed(own)); assertFalse(AppClients.allowed(ownPort)); assertTrue(AppClients.allowed(CALLBACK));
        HttpResponse<String> reg = h.send("POST", AppSignIn.REGISTRATION, "{\"redirect_uris\":[\"" + own + "\"]}", "Content-Type", "application/json");
        assertEquals("invalid_redirect_uri", M.readTree(reg.body()).path("error").asText(), reg.body());
        String client = h.app("An app", CALLBACK, own);
        HttpResponse<String> asked = open(ada, client, own);
        assertEquals(400, asked.statusCode());
        assertTrue(asked.body().contains("The app asked to send you back to an address it did not give as its own, so nothing was sent there."), asked.body());
        AppClients.Refused r = assertThrows(AppClients.Refused.class, () -> AppClients.read("https://client.example/x.json", ("{\"client_id\":\"https://client.example/x.json\",\"client_name\":\"X\",\"redirect_uris\":[\"" + own + "\"]}").getBytes(StandardCharsets.UTF_8)));
        assertTrue(r.getMessage().contains("this service's own host"), r.getMessage());
    }

    @Test
    void aBodyThatOpensAfterItsTimeRanOutIsClosedAndNoNameCarriesAnInvisibleMark() throws Exception {
        // the fetch's body and its time-out, in either order: whichever comes second closes the body (L6)
        AppClients.Opened late = new AppClients.Opened();
        late.timedOut();
        Closing body = new Closing();
        assertFalse(late.opened(body));
        assertTrue(body.closed, "opened after the time ran out: closed at once");
        AppClients.Opened early = new AppClients.Opened();
        Closing second = new Closing();
        assertTrue(early.opened(second));
        assertFalse(second.closed);
        early.timedOut();
        assertTrue(second.closed);
        // the marks that are invisible or turn the text's direction: none is left in a name
        for (String mark : List.of("\u061C", "\u200B", "\u200C", "\u200D", "\u200E", "\u200F", "\u2028", "\u2029", "\u202A", "\u202E", "\u2060", "\u2064", "\u2066", "\u2069", "\uFEFF", "\u0007"))
            assertEquals("Good Assistant", AppClients.cleanName("Good" + mark + " Assistant"), Integer.toHexString(mark.charAt(0)));
        // the ranges the address check refuses besides (L9): stricter only
        assertNotNull(AppClients.badHost("192.0.0.8")); assertNotNull(AppClients.badHost("64:ff9b:1::a00:1")); assertNotNull(AppClients.badHost("::ffff:0:7f00:1"));
        assertEquals(Addresses.Kind.PRIVATE, Addresses.kind(InetAddress.getByName("192.0.0.170")));
        assertEquals(Addresses.Kind.LOOPBACK, Addresses.kind(InetAddress.getByName("::ffff:0:7f00:1")), "the IPv4-translated form of 127.0.0.1");
        assertEquals(null, Addresses.kind(InetAddress.getByName("192.0.1.1")), "the next network is the open internet still");
        assertEquals(null, Addresses.kind(InetAddress.getByName("64:ff9b:2::1")));
    }

    /** A body that says whether it was closed. */
    static final class Closing extends InputStream {
        boolean closed;
        @Override public int read() { return -1; }
        @Override public void close() { closed = true; }
    }

    HttpResponse<String> open(AppSignInTest.Person p, String client, String redirect) throws Exception {
        return p.browser().get(AppSignInTest.query(client, redirect, SITE + "/mcp", null, "s"));
    }

    static final String UNREAD = "could not be read, or it does not describe the app as it should. Start again from the app, or ask whoever made it.";

    @Test
    void anAppKnownByItsDocumentConnectsAndTheDocumentIsKeptAsItsHeadersSay(@TempDir Path tmp) throws Exception {
        h.start(tmp); site();
        AppSignInTest.Person ada = h.person("Ada");
        HttpResponse<String> page = open(ada, DOC, CALLBACK);
        assertEquals(200, page.statusCode(), page.body());
        assertTrue(page.body().contains("An app that calls itself <q>Stand-in Assistant</q> asks to connect to a library of yours."), page.body());
        Map<String, String> back = h.approve(ada.browser(), AppSignInTest.query(DOC, CALLBACK, SITE + "/mcp", null, "s"), ada.library().id() + ":write");
        HttpResponse<String> t = h.redeem(back.get("code"), DOC, CALLBACK, AppSignInTest.VERIFIER, SITE + "/mcp");
        assertEquals(200, t.statusCode(), t.body());
        assertEquals(200, h.mcp("/mcp", M.readTree(t.body()).path("access_token").asText(), AppSignInTest.rpc(1, "tools/list", null)).statusCode());
        assertEquals(1, asked("/app.json"), "asked for once: kept for the ten minutes its max-age says");
        h.clock.addAndGet(600_000L);
        assertEquals(200, open(ada, DOC, CALLBACK).statusCode());
        assertEquals(2, asked("/app.json"), "and asked again after them");
        // its loopback address, at any port; an address it does not give, never
        assertEquals(200, open(ada, DOC, "http://127.0.0.1:41234/callback").statusCode());
        assertEquals(400, open(ada, DOC, "https://attacker.example/callback").statusCode());
        // no-store: kept the least, five minutes, so a flood of requests asks the site once in five minutes
        String nostore = "https://client.example/nostore.json";
        for (int i = 0; i < 3; i++) assertEquals(200, open(ada, nostore, CALLBACK).statusCode());
        assertEquals(1, asked("/nostore.json"));
        assertEquals(AppClients.KEEP_LEAST_MS, AppClients.keepFor("no-store"));
        assertEquals(AppClients.KEEP_MOST_MS, AppClients.keepFor("max-age=99999999"));
        assertEquals(AppClients.KEEP_UNSAID_MS, AppClients.keepFor(""));
        assertEquals(1_800_000L, AppClients.keepFor("public, max-age=1800"));
        // a document that lists none among the methods it signs in with is taken
        assertEquals(200, open(ada, "https://client.example/both.json", CALLBACK).statusCode());
    }

    @Test
    void aDocumentThatIsPrivateLoopbackPlainRedirectedLargeSlowNotJsonOrAnothersIsRefused(@TempDir Path tmp) throws Exception {
        h.start(tmp); site();
        AppClients.TIME = Duration.ofMillis(400);
        AppSignInTest.Person ada = h.person("Ada");
        // never asked at all: refused by its address, with the seam naming none of these
        for (String id : List.of("https://127.0.0.1/app.json", "https://[::1]/app.json", "https://localhost/app.json", "https://10.0.0.1/app.json", "https://192.168.1.10/app.json", "https://100.64.0.1/app.json",
                "https://169.254.169.254/latest/meta-data/app.json", "https://0.0.0.0/app.json", "http://client.example/app.json", "https://client.example", "https://client.example/",
                "https://client.example/app.json?x=1", "https://client.example/app.json#x", "https://user:pw@client.example/app.json", "https://client.example/a/../app.json")) {
            HttpResponse<String> r = open(ada, id, CALLBACK);
            assertEquals(400, r.statusCode(), id + ": " + r.body());
            assertTrue(r.body().contains(UNREAD), id + ": " + r.body());
            assertTrue(r.headers().firstValue("Location").isEmpty(), id);
        }
        assertTrue(asked.isEmpty(), "none of them reached anything: " + asked);
        // and each for its own reason, read where it is given
        Map<String, String> why = new LinkedHashMap<>();
        why.put("https://127.0.0.1/app.json", "resolves to loopback"); why.put("https://localhost/app.json", "resolves to loopback"); why.put("https://10.0.0.1/app.json", "resolves to private");
        why.put("https://169.254.169.254/latest/meta-data/app.json", "resolves to link-local"); why.put("http://client.example/app.json", "is not https"); why.put("https://client.example/", "is no path");
        for (var e : why.entrySet()) {
            AppClients.Refused r = assertThrows(AppClients.Refused.class, () -> AppClients.document(e.getKey()), e.getKey());
            assertTrue(r.getMessage().contains(e.getValue()), e.getKey() + ": " + r.getMessage());
        }
        assertNotNull(AppClients.badHost("127.0.0.1")); assertNotNull(AppClients.badHost("10.1.2.3")); assertNotNull(AppClients.badHost("169.254.169.254")); assertNotNull(AppClients.badHost("[fd00::1]"));
        assertNotNull(AppClients.badHost("::ffff:127.0.0.1"), "an IPv6 address that carries a loopback IPv4 one");
        // asked, and refused for what came back
        for (String p : List.of("/moved.json", "/big.json", "/slow.json", "/text.json", "/other.json", "/noname.json", "/secret.json", "/plainredirect.json", "/gone.json")) {
            HttpResponse<String> r = open(ada, "https://client.example" + p, CALLBACK);
            assertEquals(400, r.statusCode(), p + ": " + r.body());
            assertTrue(r.body().contains("The app's description at client.example " + UNREAD), p + ": " + r.body());
            assertEquals(1, asked(p), p);
        }
        assertEquals(0, asked("/elsewhere"), "the redirect was not followed");
        Map<String, String> reason = Map.of("/moved.json", "sends the request on", "/big.json", "larger than 5120 bytes", "/slow.json", "did not come within", "/text.json", "not JSON", "/other.json", "client_id is not its own address",
                "/noname.json", "no client_name", "/secret.json", "a secret of its own", "/plainredirect.json", "neither https nor", "/gone.json", "answered 404");
        for (var e : reason.entrySet()) {
            AppClients.Refused r = assertThrows(AppClients.Refused.class, () -> AppClients.document("https://client.example" + e.getKey()), e.getKey());
            assertTrue(r.getMessage().contains(e.getValue()), e.getKey() + ": " + r.getMessage());
        }
        // a document that failed is not asked for again for a minute: a flood of authorizations naming it asks its site once
        for (int i = 0; i < 3; i++) assertEquals(400, open(ada, "https://client.example/text.json", CALLBACK).statusCode());
        assertEquals(1, asked("/text.json"));
        h.clock.addAndGet(AppClients.FAILED_MS);
        assertEquals(400, open(ada, "https://client.example/text.json", CALLBACK).statusCode());
        assertEquals(2, asked("/text.json"), "and asked again after it");
    }

    @Test
    void anAppRegistersByRequestWithinItsAddressLimitAndTheUnusedOnesAreCapped(@TempDir Path tmp) throws Exception {
        h.start(tmp);
        AppSignInTest.Person ada = h.person("Ada");
        String asked = "{\"client_name\":\"A registered app\",\"redirect_uris\":[\"" + CALLBACK + "\"],\"token_endpoint_auth_method\":\"none\",\"grant_types\":[\"authorization_code\",\"refresh_token\"],\"response_types\":[\"code\"],\"application_type\":\"web\"}";
        HttpResponse<String> r = h.send("POST", AppSignIn.REGISTRATION, asked, "Content-Type", "application/json");
        assertEquals(201, r.statusCode(), r.body());
        JsonNode made = M.readTree(r.body());
        String id = made.path("client_id").asText();
        assertTrue(id.startsWith(AppClients.PREFIX), r.body());
        assertFalse(made.has("client_secret"), "a public client: no secret is made");
        assertEquals("none", made.path("token_endpoint_auth_method").asText());
        assertEquals("web", made.path("application_type").asText());
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        // it connects
        Map<String, String> back = h.approve(ada.browser(), AppSignInTest.query(id, CALLBACK, SITE + "/mcp", null, "s"), ada.library().id() + ":write");
        HttpResponse<String> connected = h.redeem(back.get("code"), id, CALLBACK, AppSignInTest.VERIFIER, SITE + "/mcp");
        assertEquals(200, connected.statusCode());
        // a name is the app's own words, without what could make it read as another or reach the operator's terminal as a command
        JsonNode odd = M.readTree(h.send("POST", AppSignIn.REGISTRATION, "{\"client_name\":\"Good\u202egnp.exe\\u001b[31m Assistant\",\"redirect_uris\":[\"" + CALLBACK + "\"]}", "Content-Type", "application/json").body());
        assertEquals("Goodgnp.exe[31m Assistant", odd.path("client_name").asText(), odd.toString());
        assertEquals("Stand-in", AppClients.cleanName("\u2066Stand-in\u2069\n"));
        assertEquals(100, AppClients.cleanName("x".repeat(300)).length());
        // refused: a secret, an address that is neither https nor this computer's loopback, a grant or response this service has not, no JSON
        Map<String, String> wrong = Map.of(
                "{\"redirect_uris\":[\"" + CALLBACK + "\"],\"token_endpoint_auth_method\":\"client_secret_basic\"}", "invalid_client_metadata",
                "{\"redirect_uris\":[\"http://assistant.example/callback\"]}", "invalid_redirect_uri",
                "{\"redirect_uris\":[\"com.example.app:/callback\"]}", "invalid_redirect_uri",
                "{\"redirect_uris\":[\"" + CALLBACK + "#x\"]}", "invalid_redirect_uri",
                "{\"redirect_uris\":[]}", "invalid_redirect_uri",
                "{\"redirect_uris\":[\"" + CALLBACK + "\"],\"grant_types\":[\"implicit\"]}", "invalid_client_metadata",
                "{\"redirect_uris\":[\"" + CALLBACK + "\"],\"response_types\":[\"token\"]}", "invalid_client_metadata",
                "{\"redirect_uris\":[\"" + CALLBACK + "\"],\"application_type\":\"service\"}", "invalid_client_metadata",
                "not json", "invalid_client_metadata");
        for (var e : wrong.entrySet()) {
            HttpResponse<String> w = h.send("POST", AppSignIn.REGISTRATION, e.getKey(), "Content-Type", "application/json");
            assertEquals(400, w.statusCode(), e.getKey());
            assertEquals(e.getValue(), M.readTree(w.body()).path("error").asText(), e.getKey());
        }
        assertEquals(400, h.send("POST", AppSignIn.REGISTRATION, "{\"redirect_uris\":[\"" + CALLBACK + "\"],\"client_name\":\"" + "x".repeat(17_000) + "\"}", "Content-Type", "application/json").statusCode(), "at most 16 KB");
        // flooded: the address's limit, with Retry-After; another address is not held back by it
        h.set(RateLimits.Limit.REGISTER.setting(), "3 per hour");   // two registered above
        assertEquals(201, h.send("POST", AppSignIn.REGISTRATION, asked, "Content-Type", "application/json").statusCode());
        HttpResponse<String> over = h.send("POST", AppSignIn.REGISTRATION, asked, "Content-Type", "application/json");
        assertEquals(429, over.statusCode(), over.body());
        assertTrue(over.headers().firstValue("Retry-After").isPresent());
        assertTrue(M.readTree(over.body()).path("error_description").asText().startsWith("Too many new apps from this address. Try again in "), over.body());
        assertEquals(201, from("198.51.100.77", "POST", AppSignIn.REGISTRATION, asked).statusCode(), "another address is not held back by it");
        // the store keeps at most so many unused registrations: the oldest go first
        long now = h.clock.get();
        for (int i = 0; i < 5; i++) h.store.appClientAdd("rzc_flood" + i, "", "[\"" + CALLBACK + "\"]", "web", "addr-mark", now + i, 3, 20, 86_400_000L);
        assertEquals(3, h.store.appClientsUnused());
        assertEquals(null, h.store.appClient("rzc_flood0")); assertNotNull(h.store.appClient("rzc_flood4"));
        assertNotNull(h.store.appClient(id), "a registration that was used is never pushed out");
        // and the ones never used are forgotten after a day
        h.store.appClientsPrune(now + 2 * 86_400_000L, AppClients.UNUSED_MS, AppClients.FORGOTTEN_MS);
        assertEquals(0, h.store.appClientsUnused());
        assertNotNull(h.store.appClient(id));
        // off: refused, and the metadata names no endpoint
        h.set(AppSignIn.REGISTER, "off");
        assertEquals(404, h.send("POST", AppSignIn.REGISTRATION, asked, "Content-Type", "application/json").statusCode());
        // an app that registered and is connected stays connected: turning registration off is about new apps
        HttpResponse<String> renewed = h.refresh(M.readTree(connected.body()).path("refresh_token").asText(), id);
        assertEquals(200, renewed.statusCode(), renewed.body());
    }

    @Test
    void theOperatorsListOfSitesHoldsWhereAnAppMaySendAPersonBack(@TempDir Path tmp) throws Exception {
        h.start(tmp);
        AppSignInTest.Person ada = h.person("Ada");
        String client = h.app("An app", CALLBACK, "https://other.example/cb", "http://127.0.0.1/cb");
        assertEquals(200, open(ada, client, "https://other.example/cb").statusCode(), "unset: any site");
        assertEquals(200, open(ada, client, "http://127.0.0.1:5000/cb").statusCode(), "unset: a program on this computer too");
        h.set(AppSignIn.SITES, "Assistant.example");
        assertEquals(200, open(ada, client, CALLBACK).statusCode());
        HttpResponse<String> other = open(ada, client, "https://other.example/cb");
        assertEquals(403, other.statusCode());
        assertTrue(other.body().contains("Whoever runs this service lets apps connect from some sites only, and other.example is not one of them."), other.body());
        HttpResponse<String> local = open(ada, client, "http://127.0.0.1:5000/cb");
        assertEquals(403, local.statusCode());
        assertTrue(local.body().contains("Whoever runs this service does not let programs on your own computer connect."), local.body());
        h.set(AppSignIn.SITES, "assistant.example, localhost");
        assertEquals(200, open(ada, client, "http://127.0.0.1:5000/cb").statusCode());
        // the list changed between the page and the approval: refused at the approval
        String request = AppSignInTest.found(open(ada, client, CALLBACK).body(), "name=\"request\" value=\"([^\"]+)\"");
        h.set(AppSignIn.SITES, "localhost");
        HttpResponse<String> late = ada.browser().post(AppSignIn.AUTHORIZE, "request=" + AppSignInTest.enc(request) + "&grant=" + AppSignInTest.enc(ada.library().id() + ":write") + "&op=approve");
        assertEquals(403, late.statusCode());
        assertTrue(late.body().contains("and assistant.example is not one of them."), late.body());
        // the setting's words
        assertEquals("", Settings.refuse(Settings.named("accounts_oauth_sites"), "assistant.example, localhost"));
        assertTrue(Settings.refuse(Settings.named("accounts_oauth_sites"), "https://assistant.example/").contains("is not a host"));
    }
}
