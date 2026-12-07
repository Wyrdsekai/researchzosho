package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A router named in {@code trusted_proxy} on the machine the libraries run on (2026-12-04, seen for real: {@code trusted_proxy 127.0.0.1}
 * refused every use of every account, because the libraries' own calls to the service came from the router's address). A library's own
 * call is told from a request the router passed on by what a router adds and by what only a library holds; what came through the router,
 * and what came from elsewhere, is answered as if nothing were served there, as before.
 */
class AccountServiceRouterTest {
    AccountStore store; AccountService svc; AccountService.Made ann;

    @AfterEach void stop() throws Exception { Proxy.OVERRIDE = null; if (svc != null) svc.stop(); if (store != null) store.close(); Config.set(AccountService.ROOT, ""); }

    void start(Path tmp, String trusted) throws Exception {
        Config.set(AccountService.ROOT, tmp.resolve("accounts").toString());
        store = AccountStore.open(tmp.resolve("accounts/accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new ChildLibraries(store, self));
        ann = svc.newAccount("Ann Example", "", false, "the test");
        Proxy.OVERRIDE = trusted;
    }

    /** A statement the service signs for a request of Ann's to her library, as it does for each request it sends on. */
    String statement() throws Exception {
        AccountStore.Signing k = store.signing();
        return Statement.sign(k.key(), k.kid(), Statement.Claims.now(svc.issuer, ann.library().id(), ann.account().id(), ann.account().name(), Statement.KEEPER, Statement.SESSION));
    }

    HttpResponse<String> post(String path, String statement, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (statement != null) b.header(Statement.HEADER, statement);
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A library's calls, one to each of the routes the libraries alone call, as a library makes them: each answered. */
    void aLibrarysCallsAreAnswered() throws Exception {
        HttpResponse<String> started = post(Uses.START, statement(), "{\"kind\":\"chat\",\"entry\":\"\"}");
        assertEquals(200, started.statusCode(), started.body());
        JsonNode use = Statement.M.readTree(started.body());
        assertEquals("open", use.path("state").asText(), started.body());
        String id = use.path("use").asText(), key = use.path("key").asText();
        HttpResponse<String> state = post(Uses.STATE, null, "{\"use\":\"" + id + "\",\"key\":\"" + key + "\"}");
        assertEquals(200, state.statusCode(), state.body());
        assertTrue(state.body().contains("\"over\":false"), state.body());
        HttpResponse<String> month = post(AccountService.USAGE_INTERNAL, statement(), "{\"lang\":\"en\"}");
        assertEquals(200, month.statusCode(), month.body());
        HttpResponse<String> people = post(ServiceAccess.PATH, statement(), "{\"op\":\"list\"}");
        assertEquals(200, people.statusCode(), people.body());
        HttpResponse<String> ended = post(Uses.END, null, "{\"use\":\"" + id + "\",\"state\":\"done\",\"key\":\"" + key + "\"}");
        assertEquals(200, ended.statusCode(), ended.body());
        assertTrue(Statement.M.readTree(ended.body()).path("closed").asBoolean(), ended.body());
        assertEquals("done", store.use(id).state());
    }

    /** The fault: the router named on the libraries' own address, and every use of every account refused. */
    @Test
    void aLibrarysOwnCallIsAnsweredWhenTheRouterIsOnTheSameMachine(@TempDir Path tmp) throws Exception {
        start(tmp, "127.0.0.1");
        aLibrarysCallsAreAnswered();
        Proxy.OVERRIDE = "127.0.0.0/8, 10.0.0.0/8";   // a network that holds it, as a setting may name one
        aLibrarysCallsAreAnswered();
    }

    /** The routes the libraries alone call, each with what a library's call carries. */
    String[][] everyRoute(String id, String key) throws Exception {
        return new String[][]{
                {Uses.START, statement(), "{\"kind\":\"chat\",\"entry\":\"\"}"},
                {Uses.STATE, null, "{\"use\":\"" + id + "\",\"key\":\"" + key + "\"}"},
                {AccountService.USAGE_INTERNAL, statement(), "{\"lang\":\"en\"}"},
                {ServiceAccess.PATH, statement(), "{\"op\":\"list\"}"},
                {Uses.END, null, "{\"use\":\"" + id + "\",\"state\":\"done\",\"key\":\"" + key + "\"}"}};
    }

    static void nothingServed(HttpResponse<String> r, String path, String why) throws Exception {
        assertEquals(404, r.statusCode(), why + " " + path + ": " + r.body());
        assertEquals("Nothing is served at " + path + ".", Statement.M.readTree(r.body()).path("error").path("message").asText(), r.body());
    }

    /** The negatives: through the router on the same machine, and on its address with nothing a library holds, every route is nothing. */
    @Test
    void throughTheRouterOrWithNothingALibraryHoldsEveryRouteIsNothing(@TempDir Path tmp) throws Exception {
        start(tmp, "127.0.0.1");
        JsonNode open = Statement.M.readTree(post(Uses.START, statement(), "{\"kind\":\"chat\",\"entry\":\"\"}").body());
        String id = open.path("use").asText(), key = open.path("key").asText();
        assertEquals("open", open.path("state").asText(), "the instrument: a library's call opens a use");
        int uses = store.uses(ann.account().id(), 0).size();
        // what a router adds, each alone, on a call that carries what a library holds: a router passed it on, so nothing is served
        String[][] added = {{"X-Forwarded-For", "203.0.113.9"}, {"Forwarded", "for=203.0.113.9"}, {"X-Real-IP", "203.0.113.9"},
                {"X-Forwarded-Proto", "https"}, {"X-Forwarded-Host", "research.example"}, {"Via", "1.1 router"}};
        for (String[] h : added) for (String[] r : everyRoute(id, key)) nothingServed(post(r[0], r[1], r[2], h[0], h[1]), r[0], "through the router (" + h[0] + ")");
        assertEquals(uses, store.uses(ann.account().id(), 0).size(), "no use was started through the router");
        assertEquals("open", store.use(id).state(), "nor was one ended");
        // on the router's address, saying nothing of a router, and carrying nothing a library holds: nothing, never a sentence that the route is there
        String foreign;
        try (AccountStore elsewhere = AccountStore.open(tmp.resolve("elsewhere.db").toString())) {
            AccountStore.Signing other = elsewhere.signing();
            foreign = Statement.sign(other.key(), other.kid(), Statement.Claims.now(svc.issuer, ann.library().id(), ann.account().id(), ann.account().name(), Statement.KEEPER, Statement.SESSION));
        }
        for (String path : new String[]{Uses.START, AccountService.USAGE_INTERNAL, ServiceAccess.PATH}) {
            nothingServed(post(path, null, "{\"op\":\"list\",\"kind\":\"chat\"}"), path, "no statement");
            nothingServed(post(path, "not a statement", "{\"op\":\"list\",\"kind\":\"chat\"}"), path, "a statement that is no statement");
            nothingServed(post(path, foreign, "{\"op\":\"list\",\"kind\":\"chat\"}"), path, "a statement of another key");
        }
        for (String path : new String[]{Uses.STATE, Uses.END}) {
            nothingServed(post(path, null, "{\"use\":\"" + id + "\",\"state\":\"done\"}"), path, "no key");
            nothingServed(post(path, null, "{\"use\":\"" + id + "\",\"state\":\"done\",\"key\":\"" + key.substring(1) + "x\"}"), path, "a key the service did not give");
            nothingServed(post(path, statement(), "{\"use\":\"" + id + "\",\"state\":\"done\"}"), path, "a statement is not a use's key");
            nothingServed(post(path, null, "not json"), path, "a body that is not JSON");
        }
        nothingServed(post(Uses.START, null, "not json"), Uses.START, "a body that is not JSON");
        assertEquals(uses, store.uses(ann.account().id(), 0).size());
        assertEquals("open", store.use(id).state(), "the use stands open until its library ends it");
        HttpResponse<String> ended = post(Uses.END, null, "{\"use\":\"" + id + "\",\"state\":\"done\",\"key\":\"" + key + "\"}");
        assertEquals(200, ended.statusCode(), "its library's own end is taken: " + ended.body());
    }

    /** A request that carries what a router adds is never a library's, though no router is named: nothing is served to it. */
    @Test
    void aRequestARouterPassedOnIsNeverALibrarysCall(@TempDir Path tmp) throws Exception {
        start(tmp, "");
        for (String[] r : everyRoute("use_x", "nope")) nothingServed(post(r[0], r[1], r[2], "X-Forwarded-For", "203.0.113.9"), r[0], "a router not named in the setting");
        assertEquals(0, store.uses(ann.account().id(), 0).size());
    }

    /** The door for the addresses a test on loopback cannot send from: elsewhere, the generated set-up's Caddy, a node's host. */
    @Test
    void fromElsewhereOrFromARouterWithAnAddressOfItsOwnNothingIsServed() throws Exception {
        InetAddress here = InetAddress.getByName("127.0.0.1"), outside = InetAddress.getByName("203.0.113.9"), caddy = InetAddress.getByName(Deployment.CADDY_AT),
                node = InetAddress.getByName("10.20.0.5");
        Predicate<InetAddress> noNodes = a -> false, aNode = node::equals;
        assertEquals(AccountService.Door.CLOSED, AccountService.door(null, false, false, noNodes));
        assertEquals(AccountService.Door.CLOSED, AccountService.door(outside, false, false, noNodes), "from elsewhere");
        assertEquals(AccountService.Door.CLOSED, AccountService.door(outside, Proxy.trusted(outside, "203.0.113.0/24"), false, noNodes), "from elsewhere, a router named there");
        // the generated set-up: Caddy at an address of its own, the one trusted_proxy names; the libraries on this machine (or a node)
        assertTrue(Proxy.trusted(caddy, Deployment.CADDY_AT));
        assertEquals(AccountService.Door.CLOSED, AccountService.door(caddy, true, true, noNodes), "through Caddy");
        Predicate<InetAddress> notAsked = a -> { throw new AssertionError("the nodes were looked up for a request a router passed on"); };
        assertEquals(AccountService.Door.CLOSED, AccountService.door(caddy, true, true, notAsked), "through Caddy: refused at its header, no store read and no name looked up, as before");
        assertEquals(AccountService.Door.CLOSED, AccountService.door(outside, false, true, notAsked));
        assertEquals(AccountService.Door.CLOSED, AccountService.door(caddy, true, false, noNodes), "from Caddy, saying nothing of a router");
        assertEquals(AccountService.Door.OPEN, AccountService.door(here, Proxy.trusted(here, Deployment.CADDY_AT), false, noNodes), "a library on this machine");
        assertEquals(AccountService.Door.OPEN, AccountService.door(node, Proxy.trusted(node, Deployment.CADDY_AT), false, aNode), "a library on a node");
        assertEquals(AccountService.Door.CLOSED, AccountService.door(node, false, false, noNodes), "a machine that is no node of this service");
        // a router on the libraries' own address
        assertEquals(AccountService.Door.PROVE, AccountService.door(here, true, false, noNodes));
        assertEquals(AccountService.Door.CLOSED, AccountService.door(here, true, true, noNodes));
        assertEquals(AccountService.Door.PROVE, AccountService.door(node, true, false, aNode));
        assertEquals(AccountService.Door.CLOSED, AccountService.door(node, true, true, aNode));
        assertEquals(AccountService.Door.CLOSED, AccountService.door(here, false, true, noNodes), "a router's header, the router not named");
        // what a router adds, in any case of letter
        Headers h = new Headers();
        assertFalse(Proxy.forwarded(h));
        h.add("Content-Type", "application/json"); h.add(Statement.HEADER, "a statement");
        assertFalse(Proxy.forwarded(h), "what a library's call carries");
        for (String name : new String[]{"x-forwarded-for", "FORWARDED", "X-Real-Ip", "via", "X-Forwarded-Proto", "x-forwarded-host"}) {
            Headers one = new Headers(); one.add(name, "");
            assertTrue(Proxy.forwarded(one), name);
        }
    }

    /** What must not change: with no router on the libraries' address (none named, or the generated set-up's Caddy at an address of its own). */
    @Test
    void withNoRouterOnTheLibrariesAddressTheirCallsAreAnsweredAsBefore(@TempDir Path tmp) throws Exception {
        start(tmp, "");
        aLibrarysCallsAreAnswered();
        assertEquals(403, post(Uses.START, null, "{\"kind\":\"chat\"}").statusCode(), "no statement: refused, as before");
        assertEquals(403, post(Uses.END, null, "{\"use\":\"use_x\",\"state\":\"done\",\"key\":\"nope\"}").statusCode(), "a key the service did not give: refused, as before");
        Proxy.OVERRIDE = Deployment.CADDY_AT;
        aLibrarysCallsAreAnswered();
        assertEquals(403, post(ServiceAccess.PATH, null, "{\"op\":\"list\"}").statusCode(), "no statement: refused, as before");
        assertEquals(403, post(Uses.STATE, null, "{\"use\":\"use_x\",\"key\":\"nope\"}").statusCode());
    }
}
