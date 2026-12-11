package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Accounts and libraries made at the same moment, and makes that fail midway (the independent reader's cases R8-R14, 2026-12-09, taken
 * into the suite): whatever runs at once and whatever fails, every account keeps a library of its own whose folder carries its own id and
 * title, no folder is nobody's, nothing belongs to an account that is not there, and each account has one account_made entry.
 */
class OperatorApiRacesTest {

    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    AccountStore store; AccountService svc;
    final List<String> set = new ArrayList<>();
    ExecutorService pool;

    void start(Path tmp) throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        setting(RateLimits.Limit.OPERATOR.setting(), "off");   // what is counted here is the makes, not the key's limit
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new OperatorApiTest.Here(self));
    }

    void setting(String key, String value) throws IOException { Config.set(key, value); set.add(key); }

    @AfterEach void stop() throws Exception {
        if (pool != null) pool.shutdownNow();
        if (svc != null) svc.stop();
        if (store != null) store.close();
        for (String k : set) Config.set(k, "");
    }

    HttpResponse<String> call(String key, String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + path)).header("Accept", "application/json");
        if (key != null) b.header("Authorization", "Bearer " + key);
        if (body != null) b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        else b.method(method, HttpRequest.BodyPublishers.noBody());
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> make(String op, String name, String ref) throws Exception { return call(op, "POST", "/v1/operator/accounts", "{\"name\":\"" + name + "\",\"ref\":\"" + ref + "\"}"); }

    Connection raw() throws Exception { return DriverManager.getConnection("jdbc:sqlite:" + AccountService.root().resolve("accounts.db")); }

    void sql(String statement) throws Exception { try (Connection c = raw(); var st = c.createStatement()) { st.execute(statement); } }

    int count(String query) throws Exception { try (Connection c = raw(); var st = c.createStatement(); ResultSet r = st.executeQuery(query)) { r.next(); return r.getInt(1); } }

    /** The invariants, each broken one said: none is broken. */
    void whole() throws Exception {
        List<String> broken = new ArrayList<>();
        Set<String> folders = new HashSet<>();
        int accounts = 0;
        for (AccountStore.Account a : store.accounts()) {
            if (store.isGuest(a.id())) continue;
            accounts++;
            List<AccountStore.Library> kept = store.librariesKeptBy(a.id());
            if (kept.isEmpty()) broken.add(a.name() + " keeps no library");
            for (AccountStore.Library l : kept) {
                Path f = LibraryPlaces.folder(l);
                if (!folders.add(f.toString())) broken.add("a folder shared: " + f);
                if (!Files.isDirectory(f)) { broken.add("no folder for " + l.id() + " at " + f); continue; }
                LibraryStore.Identity id = new LibraryStore(LibraryPlaces.library(f)).identity();
                if (!id.id().equals(l.id()) || !id.name().equals(l.title())) broken.add(l.id() + " (" + l.title() + ") has a folder that says " + id.id() + " " + id.name());
            }
        }
        Path libs = AccountService.root().resolve("libraries");
        if (Files.isDirectory(libs)) try (Stream<Path> s = Files.list(libs)) { for (Path p : s.toList()) if (!folders.contains(p.toString())) broken.add("a folder of nobody's: " + p.getFileName()); }
        for (String table : List.of("invites", "libraries", "api_keys")) {
            int n = count("SELECT count(*) FROM " + table + " WHERE " + (table.equals("libraries") ? "owner_account_id" : "account_id") + " NOT IN (SELECT id FROM accounts)");
            if (n > 0) broken.add(n + " rows of " + table + " of no account");
        }
        int made = store.audits(null, "account_made", 0, Long.MAX_VALUE, 10_000).size();
        if (made != accounts) broken.add(made + " account_made entries for " + accounts + " accounts");
        assertEquals(List.of(), broken, accounts + " accounts");
    }

    /** R8: four accounts at once whose names give one library name (u.N, u_N, u-N, "U N"), forty rounds: all made, each whole. */
    @Test
    void fourAtOnceWhoseNamesGiveOneLibraryName(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = OperatorApiTest.operatorKey("the sign-up program");
        pool = Executors.newFixedThreadPool(4);
        Map<Integer, Integer> statuses = new HashMap<>();
        for (int n = 0; n < 40; n++) {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> all = new ArrayList<>();
            for (String name : List.of("u." + n, "u_" + n, "u-" + n, "U " + n)) all.add(pool.submit(() -> { go.await(); return make(op, name, "r-" + name); }));
            go.countDown();
            for (Future<HttpResponse<String>> f : all) statuses.merge(f.get().statusCode(), 1, Integer::sum);
        }
        assertEquals(Map.of(201, 160), statuses);
        whole();
    }

    /** R9: four names in Japanese at once, which all give the library name "library", fifteen rounds. */
    @Test
    void fourNamesWithNoLatinLetterAtOnce(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = OperatorApiTest.operatorKey("the sign-up program");
        pool = Executors.newFixedThreadPool(4);
        Map<Integer, Integer> statuses = new HashMap<>();
        for (int n = 0; n < 15; n++) {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> all = new ArrayList<>();
            for (String given : List.of("書庫", "目録", "索引", "閲覧")) { String name = "図書" + given + n; all.add(pool.submit(() -> { go.await(); return make(op, name, "jp-" + name); })); }
            go.countDown();
            for (Future<HttpResponse<String>> f : all) statuses.merge(f.get().statusCode(), 1, Integer::sum);
        }
        assertEquals(Map.of(201, 60), statuses);
        whole();
    }

    /** R10: the service's makes and the command line's accounts add, each with its own store connection, at once, names alike. */
    @Test
    void theServiceAndTheCommandLineAtOnce(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = OperatorApiTest.operatorKey("the sign-up program");
        pool = Executors.newFixedThreadPool(4);
        Map<String, Integer> outcomes = new HashMap<>();
        for (int n = 0; n < 30; n++) {
            CountDownLatch go = new CountDownLatch(1);
            int k = n;
            List<Future<HttpResponse<String>>> web = List.of(pool.submit(() -> { go.await(); return make(op, "v." + k, "v." + k); }), pool.submit(() -> { go.await(); return make(op, "v_" + k, "v_" + k); }));
            List<Future<AccountsCliTest.Ran>> cli = List.of(pool.submit(() -> { go.await(); return AccountsCliTest.run("add", "v-" + k); }), pool.submit(() -> { go.await(); return AccountsCliTest.run("add", "V " + k); }));
            go.countDown();
            for (Future<HttpResponse<String>> f : web) outcomes.merge("http " + f.get().statusCode(), 1, Integer::sum);
            for (Future<AccountsCliTest.Ran> f : cli) outcomes.merge("cli " + f.get().code(), 1, Integer::sum);
        }
        assertEquals(Map.of("http 201", 60, "cli 0", 60), outcomes);
        whole();
    }

    /**
     * R11: a make that fails after its folder is made (its library row refused), then one that fails after its row is written (its home
     * refused): each answered 503 in a plain sentence, its folder and row gone, another account's folder of the same base untouched; asked
     * again, it is made.
     */
    @Test
    void aMakeThatFailsMidwayLeavesNothingAndTouchesNoOtherLibrary(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = OperatorApiTest.operatorKey("the sign-up program");
        assertEquals(0, AccountsCliTest.run("add", "Boom").code());   // keeps libraries/boom
        AccountStore.Library boom = store.librariesKeptBy(store.accountByLogin("Boom").id()).get(0);
        Files.writeString(LibraryPlaces.folder(boom).resolve("marker.txt"), "Boom's own");
        sql("CREATE TRIGGER refuse_row BEFORE INSERT ON libraries WHEN NEW.name = 'boom-2' BEGIN SELECT RAISE(ABORT, 'refused by the test'); END");
        HttpResponse<String> r = make(op, "Boom!", "b1");
        assertEquals(503, r.statusCode(), r.body());
        assertEquals(OperatorApi.NOT_MADE, OperatorApiTest.error(r).path("message").asText(), "a plain sentence: no path of the machine");
        assertFalse(Files.exists(AccountService.root().resolve("libraries/boom-2")));
        assertNull(store.accountByRef("b1"));
        sql("DROP TRIGGER refuse_row");
        sql("CREATE TRIGGER refuse_home BEFORE UPDATE OF home_node ON libraries WHEN NEW.name = 'boom-2' BEGIN SELECT RAISE(ABORT, 'refused later'); END");
        HttpResponse<String> r2 = make(op, "Boom!", "b1");
        assertEquals(503, r2.statusCode(), r2.body());
        assertFalse(Files.exists(AccountService.root().resolve("libraries/boom-2")));
        assertNull(store.libraryByName("boom-2"), "its row taken away too");
        assertNull(store.accountByRef("b1"));
        sql("DROP TRIGGER refuse_home");
        assertEquals("Boom's own", Files.readString(LibraryPlaces.folder(boom).resolve("marker.txt")), "the other account's library untouched");
        HttpResponse<String> r3 = make(op, "Boom!", "b1");
        assertEquals(201, r3.statusCode(), r3.body());
        whole();
    }

    /**
     * R12: one ref asked by ten at once, 25 rounds: every answer names one account, a 200 or 201 always with its library, and a key can be
     * made for it at once; the others are told to ask again. With the first maker failing while others ask, nothing is ever answered as made.
     */
    @Test
    void oneRefAskedByManyAtOnce(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = OperatorApiTest.operatorKey("the sign-up program");
        pool = Executors.newFixedThreadPool(10);
        for (int n = 0; n < 25; n++) {
            CountDownLatch go = new CountDownLatch(1);
            int k = n;
            List<Future<HttpResponse<String>>> all = new ArrayList<>();
            for (int i = 0; i < 10; i++) { int j = i; all.add(pool.submit(() -> { go.await(); return make(op, "Same " + k + " " + j, "same-" + k); })); }
            go.countDown();
            Set<String> ids = new HashSet<>();
            for (Future<HttpResponse<String>> f : all) {
                HttpResponse<String> r = f.get();
                if (r.statusCode() == 503) { assertEquals("2", r.headers().firstValue("Retry-After").orElse(""), r.body()); continue; }
                assertTrue(r.statusCode() == 200 || r.statusCode() == 201, r.body());
                JsonNode a = Statement.M.readTree(r.body()).path("account");
                assertFalse(a.path("libraries").isEmpty(), "never an answer without its library: " + r.body());
                ids.add(a.path("id").asText());
                assertEquals(201, call(op, "POST", "/v1/operator/accounts/" + a.path("id").asText() + "/keys", "{}").statusCode(), "a key for it at once");
            }
            assertTrue(ids.size() <= 1, "round " + k + " named " + ids);
        }
        sql("CREATE TRIGGER refuse_doomed BEFORE INSERT ON libraries WHEN NEW.title LIKE 'Doomed%' BEGIN SELECT RAISE(ABORT, 'refused'); END");
        for (int n = 0; n < 10; n++) {
            CountDownLatch go = new CountDownLatch(1);
            int k = n;
            List<Future<HttpResponse<String>>> all = new ArrayList<>();
            for (int i = 0; i < 6; i++) { int j = i; all.add(pool.submit(() -> { go.await(); return make(op, "Doomed " + k + " " + j, "doom-" + k); })); }
            go.countDown();
            for (Future<HttpResponse<String>> f : all) assertEquals(503, f.get().statusCode(), "a make that fails is never answered as made");
        }
        sql("DROP TRIGGER refuse_doomed");
        whole();
    }

    /**
     * R13: the ref of an account whose library was handed over, so that it keeps none: once ten minutes have passed since it was made, it is
     * answered as it is, every time, never "being made" for good.
     */
    @Test
    void theRefOfAnAccountThatKeepsNoLibraryIsAnsweredAsItIs(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = OperatorApiTest.operatorKey("the sign-up program");
        String id = Statement.M.readTree(make(op, "Hand Over", "h1").body()).path("account").path("id").asText();
        AccountStore.Library lib = store.librariesKeptBy(id).get(0);
        assertEquals(0, AccountsCliTest.run("add", "Taker").code());
        assertEquals(0, AccountsCliTest.run("member", lib.name(), "Taker", "write").code());
        assertEquals(0, AccountsCliTest.run("handover", lib.name(), "Taker").code());
        // within ten minutes of its making, an account with no library is taken for one still being made, as the rule says
        HttpResponse<String> young = call(op, "POST", "/v1/operator/accounts", "{\"ref\":\"h1\"}");
        assertEquals(503, young.statusCode(), young.body()); assertEquals("2", young.headers().firstValue("Retry-After").orElse(""));
        sql("UPDATE accounts SET made_at = made_at - " + (AccountService.MAKE_MS + 1_000) + " WHERE id = '" + id + "'");   // made more than ten minutes ago
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> r = call(op, "POST", "/v1/operator/accounts", "{\"ref\":\"h1\"}");
            assertEquals(200, r.statusCode(), r.body());
            JsonNode j = Statement.M.readTree(r.body());
            assertTrue(j.path("existed").asBoolean()); assertEquals(id, j.path("account").path("id").asText());
            assertTrue(j.path("account").path("libraries").isEmpty(), "as it is: no library it keeps");
        }
    }

    /** R14: another library for an account, failing after its row is written: no row is left, nor its folder; the account's own is as it was. */
    @Test
    void anotherLibraryThatFailsLateLeavesNoRow(@TempDir Path tmp) throws Exception {
        start(tmp);
        assertEquals(0, AccountsCliTest.run("add", "Boom").code());
        sql("CREATE TRIGGER refuse_home BEFORE UPDATE OF home_node ON libraries WHEN NEW.name = 'boom-2' BEGIN SELECT RAISE(ABORT, 'refused later'); END");
        assertEquals(1, AccountsCliTest.run("library", "Boom", "Second").code());
        assertNull(store.libraryByName("boom-2"), "no row left");
        assertFalse(Files.exists(AccountService.root().resolve("libraries/boom-2")), "nor its folder");
        assertEquals(List.of("boom"), store.librariesKeptBy(store.accountByLogin("Boom").id()).stream().map(AccountStore.Library::name).toList());
        sql("DROP TRIGGER refuse_home");
        assertEquals(0, AccountsCliTest.run("library", "Boom", "Second").code(), "and it can be made");
        assertEquals(0, count("SELECT count(*) FROM duties WHERE name LIKE '" + AccountService.NAME_CLAIM + "%'"), "no claim of a name is left held");
    }
}
