package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The account service's acts for a program, with an operator key (2026-12-09): each route does what the command line does, through the same
 * act, and writes the audit log with the key's label; a ref asked for twice makes one account; the refusals in the protocol's form; an
 * operator key at a library's routes; its own limit, by the key; and many accounts' keys from one address, each counted by its account.
 * The libraries run in the test's own process, as AccountServiceTest's do.
 */
class OperatorApiTest {

    /** The test's libraries in this process, as AccountServiceTest's, and an archive packed from the library's folder, as a node does it asleep. */
    static final class Here implements LibraryRunner {
        final AccountServiceTest.Here inner;
        Here(String service) { inner = new AccountServiceTest.Here(service); }
        @Override public String ensure(AccountStore.Library library) throws IOException { return inner.ensure(library); }
        @Override public void lost(String libraryId) { inner.lost(libraryId); }
        @Override public void stopAll() { inner.stopAll(); }
        @Override public void archive(AccountStore.Library lib, OutputStream out, String from) throws IOException { LibraryArchive.write(out, LibraryPlaces.folder(lib), lib, from); }
    }

    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    AccountStore store; AccountService svc;
    final List<String> set = new ArrayList<>();

    void start(Path tmp) throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new Here(self));
    }

    void setting(String key, String value) throws IOException { Config.set(key, value); set.add(key); }

    @AfterEach void stop() throws Exception {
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

    JsonNode ok(int status, HttpResponse<String> r) throws Exception { assertEquals(status, r.statusCode(), r.body()); return Statement.M.readTree(r.body()); }

    static JsonNode error(HttpResponse<String> r) throws Exception { return Statement.M.readTree(r.body()).path("error"); }

    /** An operator key made at the command line, as whoever runs the service makes one: the secret on the second line. */
    static String operatorKey(String label) {
        AccountsCliTest.Ran made = AccountsCliTest.run("operator-key", "new", label);
        assertEquals(0, made.code(), made.err());
        List<String> lines = made.out().lines().toList();
        assertEquals("An operator key \"" + label + "\" is made. It is shown this once; the service keeps only its hash:", lines.get(0));
        assertTrue(lines.get(1).startsWith(OperatorApi.PREFIX) && lines.get(1).length() > 40, lines.get(1));
        assertEquals("A program sends it as Authorization: Bearer <key> to http://127.0.0.1:4649/v1/operator/accounts. It makes and runs the accounts that do not run the service, and opens no library itself.", lines.get(2));
        return lines.get(1);
    }

    /** The audit entries of an act, the latest first. */
    List<AccountStore.Audit> audited(String act) throws IOException { return store.audits(null, act, 0, Long.MAX_VALUE, 100); }

    static final String ADD = "{\"op\":\"add\",\"question\":\"What did the first reader ask for at the desk on the day the library opened?\"}";

    @Test
    void eachRouteDoesTheCommandLinesActAndWritesTheAuditLogByTheKeysLabel(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = operatorKey("the sign-up program");
        assertEquals(1, AccountsCliTest.run("operator-key", "new", "the sign-up program").code(), "a label is one of a kind: the audit log names the program by it");
        assertTrue(AccountsCliTest.run("operator-key", "new", "the command line").err().contains("choose another label"), "nor is a key named as the log names something else");
        String listed = AccountsCliTest.run("operator-key", "list").out().replace(System.lineSeparator(), "\n");   // compared without the system's own line ends
        assertTrue(listed.matches("O-\\w+  rzop_[\\w-]{8}…  made \\d{4}-\\d\\d-\\d\\d  never used  the sign-up program\n"), listed);
        assertFalse(listed.contains(op), "never the key itself");

        // ---- an account made, and asked for twice ----
        JsonNode made = ok(201, call(op, "POST", "/v1/operator/accounts", "{\"ref\":\"user-1\"}"));
        assertFalse(made.path("existed").asBoolean());
        JsonNode one = made.path("account");
        String oneId = one.path("id").asText();
        assertEquals("user-1", one.path("name").asText(), "no name: the ref is its name");
        assertEquals("user-1", one.path("ref").asText()); assertEquals("active", one.path("state").asText());
        assertEquals(1, one.path("libraries").size()); assertEquals("keeper", one.path("libraries").get(0).path("level").asText());
        JsonNode again = ok(200, call(op, "POST", "/v1/operator/accounts", "{\"ref\":\"user-1\",\"name\":\"Someone Else\",\"mail\":\"else@mail.example\"}"));
        assertTrue(again.path("existed").asBoolean());
        assertEquals(one, again.path("account"), "the same account, unchanged, whatever the second request said");
        assertTrue(listed.contains("never used") && AccountsCliTest.run("operator-key", "list").out().contains("last used "), "the day it was last used is kept");
        JsonNode ann = ok(201, call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Ann Example\",\"mail\":\"ann@mail.example\",\"ref\":\"user-2\"}")).path("account");
        String annId = ann.path("id").asText(), annLib = ann.path("libraries").get(0).path("id").asText();
        // the act is accounts add's: compared with one the command line makes
        assertEquals(0, AccountsCliTest.run("add", "Ben Example").code());
        AccountStore.Account ben = store.accountByLogin("Ben Example");
        for (AccountStore.Account a : List.of(store.account(annId), ben)) {
            assertFalse(a.admin());
            List<AccountStore.Library> kept = store.librariesKeptBy(a.id());
            assertEquals(1, kept.size()); assertEquals(a.name(), kept.get(0).title(), "a library of its own, titled with its name");
            assertTrue(LibraryPlaces.folder(kept.get(0)).toFile().isDirectory());
        }
        assertEquals("ann@mail.example", store.account(annId).mail());
        List<AccountStore.Audit> accountsMade = audited("account_made");
        assertEquals(Set.of("the command line|cli||" + ben.id(), "the sign-up program|operator key|127.0.0.1|" + annId, "the sign-up program|operator key|127.0.0.1|" + oneId),
                new HashSet<>(accountsMade.stream().map(e -> e.actor() + "|" + e.via() + "|" + e.address() + "|" + e.subject()).toList()), "who made each, how, and from where");
        assertTrue(accountsMade.stream().anyMatch(e -> e.subject().equals(annId) && e.library().equals(annLib)));
        // refusals of a new account
        JsonNode taken = error(call(op, "POST", "/v1/operator/accounts", "{\"name\":\"ann example\",\"ref\":\"user-3\"}"));
        assertEquals("invalid_args", taken.path("code").asText()); assertEquals("Someone signs in here as \"ann example\" already; choose another name.", taken.path("message").asText());
        HttpResponse<String> tooLong = call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Cat Example\",\"ref\":\"" + "r".repeat(201) + "\"}");
        assertEquals(400, tooLong.statusCode()); assertEquals("A ref is at most 200 characters; this one has 201.", error(tooLong).path("message").asText());
        assertEquals("With no name the ref is the account's name, and a name is at most 120 characters. Send a name, or a shorter ref.", error(call(op, "POST", "/v1/operator/accounts", "{\"ref\":\"" + "r".repeat(121) + "\"}")).path("message").asText());
        assertEquals("Send the account's name, or a ref to stand for it.", error(call(op, "POST", "/v1/operator/accounts", "{}")).path("message").asText());
        assertEquals(201, call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Cat Example\",\"ref\":\"" + "r".repeat(200) + "\"}").statusCode(), "200 characters is a ref");

        // ---- read and listed: the accounts that do not run the service ----
        assertEquals(0, AccountsCliTest.run("add", "Dee Operator", "--admin").code());
        String admin = store.accountByLogin("Dee Operator").id();
        assertEquals("not_found", error(call(op, "GET", "/v1/operator/accounts/" + admin, null)).path("code").asText(), "an account that runs the service is not the key's to see");
        assertEquals(404, call(op, "POST", "/v1/operator/accounts/" + admin + "/suspend", null).statusCode(), "nor to act on");
        assertTrue(store.account(admin).active());
        assertEquals(ann, ok(200, call(op, "GET", "/v1/operator/accounts/" + annId, null)).path("account"));
        assertEquals(annId, ok(200, call(op, "GET", "/v1/operator/accounts?ref=user-2", null)).path("account").path("id").asText());
        assertEquals("No account has the ref user-9.", error(call(op, "GET", "/v1/operator/accounts?ref=user-9", null)).path("message").asText());
        List<String> seen = new ArrayList<>();
        String cursor = null;
        for (int pages = 0; pages < 10; pages++) {
            JsonNode page = ok(200, call(op, "GET", "/v1/operator/accounts?limit=2" + (cursor == null ? "" : "&cursor=" + cursor), null));
            page.path("accounts").forEach(a -> seen.add(a.path("name").asText()));
            if (page.path("next_cursor").isNull()) break;
            cursor = page.path("next_cursor").asText();
        }
        assertEquals(4, seen.size(), "each once: " + seen);
        assertEquals(Set.of("user-1", "Ann Example", "Ben Example", "Cat Example"), new HashSet<>(seen), "every account but the one that runs the service, page after page");
        assertEquals("That cursor is not one this service gave.", error(call(op, "GET", "/v1/operator/accounts?cursor=nonsense", null)).path("message").asText());

        // ---- keys: an ordinary key, as accounts key makes one ----
        JsonNode key = ok(201, call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{\"level\":\"write\",\"label\":\"the app\"}"));
        String annKey = key.path("secret").asText();
        assertTrue(annKey.startsWith(ApiKeys.PREFIX), annKey);
        assertEquals("write", key.path("key").path("level").asText()); assertEquals(annLib, key.path("key").path("library").asText());
        AccountsCliTest.Ran cliKey = AccountsCliTest.run("key", "Ann Example", "--write", "her own agent");
        String cliSecret = cliKey.out().lines().toList().get(1);
        for (String k : List.of(annKey, cliSecret)) {
            AccountServiceTest.Caller program = new AccountServiceTest.Caller(svc.url()); program.key = k;
            assertEquals(annLib, program.status().path("library_id").asText(), "a key made either way opens her library");
            assertEquals(200, program.json("/v1/frontier", ADD).statusCode(), "and writes to it");
        }
        String readKey = ok(201, call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{\"label\":\"reads\"}")).path("secret").asText();
        AccountServiceTest.Caller reader = new AccountServiceTest.Caller(svc.url()); reader.key = readKey;
        assertTrue(reader.json("/v1/frontier", ADD).body().contains("This key reads only"), "read unless asked");
        JsonNode keys = ok(200, call(op, "GET", "/v1/operator/accounts/" + annId + "/keys", null));
        assertEquals(3, keys.path("keys").size());
        String keysText = keys.toString();
        assertFalse(keysText.contains(annKey) || keysText.contains(readKey) || keysText.contains(cliSecret), "never a key itself");
        assertEquals("An operator key makes keys only for a library the account keeps, and Ann Example does not keep a library named " + oneLibrary(oneId) + ".", error(call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{\"library\":\"" + oneLibrary(oneId) + "\"}")).path("message").asText());
        assertEquals("level is read or write.", error(call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{\"level\":\"admin\"}")).path("message").asText());
        String readId = store.keys(annId).stream().filter(k -> k.label().equals("reads")).findFirst().orElseThrow().id();
        assertTrue(keysText.contains("\"id\":\"" + readId + "\""), keysText);
        assertEquals(readId, ok(200, call(op, "DELETE", "/v1/operator/accounts/" + annId + "/keys/" + readId, null)).path("revoked").asText());
        assertEquals(403, reader.json("/v1/frontier", ADD).statusCode(), "revoked: refused from the next request");
        assertEquals("not_found", error(call(op, "DELETE", "/v1/operator/accounts/" + annId + "/keys/" + readId, null)).path("code").asText());
        assertEquals(List.of("key_revoked|the sign-up program|operator key"), audited("key_revoked").stream().map(e -> e.act() + "|" + e.actor() + "|" + e.via()).toList());
        assertEquals(Set.of("the command line|cli", "the sign-up program|operator key"), new HashSet<>(audited("key_made").stream().map(e -> e.actor() + "|" + e.via()).toList()));

        // ---- suspended, let back; the archive taken out meanwhile ----
        JsonNode suspended = ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/suspend", null)).path("account");
        assertEquals("suspended", suspended.path("state").asText());
        AccountServiceTest.Caller annProgram = new AccountServiceTest.Caller(svc.url()); annProgram.key = annKey;
        HttpResponse<String> refused = annProgram.json("/v1/frontier", ADD);
        assertEquals(403, refused.statusCode()); assertTrue(refused.body().contains("has suspended this account"), refused.body());
        assertEquals("The account of Ann Example is not active, so it is not suspended now.", error(call(op, "POST", "/v1/operator/accounts/" + annId + "/suspend", null)).path("message").asText());
        HttpResponse<byte[]> zip = http.send(HttpRequest.newBuilder(URI.create(svc.url() + "/v1/operator/accounts/" + annId + "/archive")).header("Authorization", "Bearer " + op).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, zip.statusCode(), new String(zip.body(), StandardCharsets.UTF_8));
        assertEquals("application/zip", zip.headers().firstValue("Content-Type").orElse(""));
        assertTrue(zip.headers().firstValue("Content-Disposition").orElse("").contains(LibraryArchive.fileName(store.library(annLib))));
        assertArrayEquals(new byte[]{'P', 'K'}, new byte[]{zip.body()[0], zip.body()[1]}, "a zip, while the account is suspended");
        Path packed = tmp.resolve("taken" + LibraryArchive.SUFFIX);
        Files.write(packed, zip.body());
        assertEquals(annLib, LibraryArchive.manifest(packed).path("library_id").asText(), "her library's archive, as its keeper takes it home");
        assertEquals(List.of("library_archived|the sign-up program|operator key|" + annId + "|" + annLib), audited("library_archived").stream().map(e -> e.act() + "|" + e.actor() + "|" + e.via() + "|" + e.subject() + "|" + e.library()).toList());
        assertEquals("not_found", error(call(op, "GET", "/v1/operator/accounts/" + annId + "/archive?library=" + oneLibrary(oneId), null)).path("code").asText(), "only a library the account keeps");
        assertEquals("active", ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/unsuspend", null)).path("account").path("state").asText());
        assertEquals(200, annProgram.json("/v1/frontier", ADD).statusCode(), "let back: its key works again");
        // compared with the command line's suspend
        assertEquals(0, AccountsCliTest.run("suspend", "Ben Example").code());
        assertEquals(Set.of("the command line|cli", "the sign-up program|operator key"), new HashSet<>(audited("account_suspended").stream().map(e -> e.actor() + "|" + e.via()).toList()));
        assertEquals("suspended", store.account(ben.id()).state());

        // ---- caps and the month ----
        JsonNode caps = ok(200, call(op, "GET", "/v1/operator/accounts/" + annId + "/caps", null));
        assertEquals(Caps.DEFAULTS.keySet(), toSet(caps.path("caps").fieldNames()));
        assertEquals(0, caps.path("own").size());
        JsonNode capsNow = ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/caps", "{\"month_dollars\":\"5.00\",\"searches\":\"off\"}"));
        assertEquals("5.00", capsNow.path("caps").path("month_dollars").asText()); assertEquals("off", capsNow.path("caps").path("searches").asText());
        assertEquals(Set.of("month_dollars", "searches"), toSet(capsNow.path("own").elements()));
        assertEquals(5_000_000L, store.cap(annId, Caps.MONTH_DOLLARS)); assertEquals(-1L, store.cap(annId, Caps.SEARCHES));
        assertEquals(0, AccountsCliTest.run("caps", "Ben Example", "month_dollars", "5.00").code());
        assertEquals(store.cap(ben.id(), Caps.MONTH_DOLLARS), store.cap(annId, Caps.MONTH_DOLLARS), "the value the command line sets for the same words");
        assertEquals("bogus is not a cap. The caps are " + String.join(", ", Caps.DEFAULTS.keySet()) + ".", error(call(op, "POST", "/v1/operator/accounts/" + annId + "/caps", "{\"fetches\":\"9\",\"bogus\":\"1\"}")).path("message").asText());
        assertNull(store.cap(annId, Caps.FETCHES), "a request with one cap that is no cap sets none");
        assertEquals("invalid_args", error(call(op, "POST", "/v1/operator/accounts/" + annId + "/caps", "{\"day_dollars\":\"1\"}")).path("code").asText());
        assertEquals("lots is not a value for fetches: a number, dollars as 5.00, off for no cap, or default.", error(call(op, "POST", "/v1/operator/accounts/" + annId + "/caps", "{\"fetches\":\"lots\"}")).path("message").asText());
        ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/caps", "{\"searches\":\"default\"}"));
        assertNull(store.cap(annId, Caps.SEARCHES), "default: the service's again");
        List<String> capsWritten = new ArrayList<>();
        for (AccountStore.Audit e : audited("cap_changed")) if (e.subject().equals(annId)) { JsonNode d = Statement.M.readTree(e.detail()); capsWritten.add(d.path("name").asText() + "=" + d.path("value").asText() + "|" + e.actor() + "|" + e.via()); }
        assertEquals(List.of("month_dollars=5000000|the sign-up program|operator key", "searches=-1|the sign-up program|operator key", "searches=default|the sign-up program|operator key"), capsWritten.stream().sorted().toList());
        JsonNode month = ok(200, call(op, "GET", "/v1/operator/accounts/" + annId + "/usage", null));
        JsonNode own = Statement.M.readTree(annProgram.c.send(annProgram.to(AccountService.USAGE).GET().build(), HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(own, month, "what her own program is told of her month");

        // ---- removed after its grace, kept, removed at once ----
        JsonNode graced = ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/remove", "{\"grace\":true}"));
        assertFalse(graced.path("removed").asBoolean()); assertEquals("deleting", graced.path("account").path("state").asText());
        assertEquals(graced.path("remove_at").asText(), graced.path("account").path("remove_at").asText());
        assertEquals(200, http.send(HttpRequest.newBuilder(URI.create(svc.url() + "/v1/operator/accounts/" + annId + "/archive")).header("Authorization", "Bearer " + op).GET().build(), HttpResponse.BodyHandlers.ofByteArray()).statusCode(), "taken out before it goes");
        assertEquals("active", ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/keep", null)).path("account").path("state").asText());
        assertEquals("The account of Ann Example is not being deleted.", error(call(op, "POST", "/v1/operator/accounts/" + annId + "/keep", null)).path("message").asText());
        JsonNode gone = ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/remove", null));
        assertTrue(gone.path("removed").asBoolean());
        assertEquals("removed", store.account(annId).state()); assertEquals(AccountStore.DELETED_NAME, store.account(annId).name());
        assertFalse(store.library(annLib).active(), "with the library it kept");
        assertEquals(404, call(op, "GET", "/v1/operator/accounts/" + annId, null).statusCode());
        assertEquals(List.of("deletion_asked", "deletion_asked"), audited("deletion_asked").stream().filter(e -> e.subject().equals(annId)).map(AccountStore.Audit::act).toList());
        assertTrue(audited("account_removed").stream().anyMatch(e -> e.subject().equals(annId) && e.actor().equals("the sign-up program") && e.via().equals("operator key")));
        JsonNode reborn = ok(201, call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Ann Example\",\"ref\":\"user-2\"}")).path("account");
        assertNotEquals(annId, reborn.path("id").asText(), "a removed account's ref is free again");

        // ---- the log, as the command line prints it ----
        String log = AccountsCliTest.run("audit").out();
        assertTrue(log.contains("account_made  user-1  in user-1  by the sign-up program (operator key, 127.0.0.1)"), log);
        assertTrue(log.contains("operator_key_made  the sign-up program  by the command line (cli)"), log);
    }

    /** The name of the library an account keeps. */
    String oneLibrary(String account) throws IOException { return store.librariesKeptBy(account).get(0).name(); }

    static Set<String> toSet(Iterator<?> it) { Set<String> s = new HashSet<>(); it.forEachRemaining(o -> s.add(o instanceof JsonNode j ? j.asText() : o.toString())); return s; }

    @Test
    void refusalsAnOperatorKeyAtALibrarysRoutesAndTheLimits(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = operatorKey("the billing program");
        AccountService.Made ann = svc.newAccount("Ann Example", "", false, "the test");
        String annKey = store.mintKey(ann.account().id(), ann.library().id(), "write", "her app").secret();
        // what opens the routes: a live operator key, nothing else
        HttpResponse<String> nothing = call(null, "GET", "/v1/operator/accounts", null);
        assertEquals(403, nothing.statusCode());
        assertEquals("Send an operator key: Authorization: Bearer rzop_…. Whoever runs the service makes one with: researchzosho accounts operator-key new \"<what it is for>\"", error(nothing).path("message").asText());
        assertEquals("That operator key does not match any this service made, or it was revoked.", error(call(OperatorApi.PREFIX + "x".repeat(43), "GET", "/v1/operator/accounts", null)).path("message").asText());
        assertEquals(403, call(annKey, "GET", "/v1/operator/accounts", null).statusCode(), "an account's key is no operator key");
        assertEquals(200, call(op, "GET", "/v1/operator/accounts", null).statusCode());
        // an operator key opens no library: not the account's, not the service's routes for an account, not the MCP address
        for (String path : List.of("/v1/status", AccountService.USAGE, AccountService.ARCHIVE, "/mcp")) {
            HttpResponse<String> r = path.equals("/mcp") ? call(op, "POST", path, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}") : call(op, "GET", path, null);
            assertEquals(403, r.statusCode(), path + ": " + r.body());
            assertEquals(OperatorApi.OPENS_NO_LIBRARY, error(r).path("message").asText(), path);
        }
        assertEquals("not_found", error(call(op, "GET", "/v1/operator/nothing", null)).path("code").asText());
        assertEquals("/v1/operator/accounts/" + ann.account().id() + "/suspend takes POST, not GET.", error(call(op, "GET", "/v1/operator/accounts/" + ann.account().id() + "/suspend", null)).path("message").asText());
        assertEquals("invalid_args", error(call(op, "POST", "/v1/operator/accounts", "{not json")).path("code").asText());
        // revoked at the command line: refused from the next request
        String id = store.operatorKeys().get(0).id();
        assertEquals("The operator key \"the billing program\" is revoked: a program that sends it is refused from now on.\n", AccountsCliTest.run("operator-key", "revoke", id).out().replace(System.lineSeparator(), "\n"));
        assertEquals("That operator key does not match any this service made, or it was revoked.", error(call(op, "GET", "/v1/operator/accounts", null)).path("message").asText());
        assertEquals(1, AccountsCliTest.run("operator-key", "revoke", id).code());
        assertEquals(List.of("operator_key_revoked|the billing program|the command line"), audited("operator_key_revoked").stream().map(e -> e.act() + "|" + e.subject() + "|" + e.actor()).toList());

        // ---- the limits ----
        String op2 = operatorKey("the second program");
        setting(RateLimits.Limit.OPERATOR.setting(), "3 per hour");
        setting(RateLimits.Limit.ADDRESS.setting(), "2 per hour");
        for (int i = 0; i < 3; i++) assertEquals(200, call(op2, "GET", "/v1/operator/accounts", null).statusCode(), "by the key's own limit, not the address's 2: " + i);
        HttpResponse<String> over = call(op2, "GET", "/v1/operator/accounts", null);
        assertEquals(429, over.statusCode());
        assertEquals("rate_limited", error(over).path("code").asText());
        assertTrue(error(over).path("message").asText().startsWith("Too many requests with this operator key. Try again in "), over.body());
        assertTrue(Long.parseLong(over.headers().firstValue("Retry-After").orElse("0")) > 0);
        // many accounts' keys from this one address: each counted by its account, never together by the address
        List<String> keys = new ArrayList<>();
        for (String name : List.of("Ben Example", "Cat Example", "Dan Example")) { AccountService.Made m = svc.newAccount(name, "", false, "the test"); keys.add(store.mintKey(m.account().id(), m.library().id(), "read", "an app").secret()); }
        for (String k : keys) for (int i = 0; i < 2; i++) assertEquals(200, call(k, "GET", AccountService.USAGE, null).statusCode(), "an account's key over the address's 2 an hour");
        // an operator key that is no good counts against its address, as a key that is no good does
        String wrong = OperatorApi.PREFIX + "y".repeat(43);
        assertEquals(403, call(wrong, "GET", "/v1/operator/accounts", null).statusCode());
        assertEquals(403, call(wrong, "GET", "/v1/operator/accounts", null).statusCode());
        assertEquals(429, call(wrong, "GET", "/v1/operator/accounts", null).statusCode(), "the address's 2 an hour");
    }

    /**
     * Accounts made two at a time whose names give one library name (u.N and u_N; Ann Example and ann.example; names with no letter a-z or
     * digit, which all give "library"): each has a library of its own, whose folder carries its own id and name, and one account_made;
     * every answer is 201, none existed (the reader's R8 and R9, 2026-12-09).
     */
    @Test
    void accountsMadeAtOnceEachHaveALibraryOfTheirOwn(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = operatorKey("the sign-up program");
        List<String[]> pairs = new ArrayList<>();
        for (int n = 0; n < 12; n++) pairs.add(new String[]{"{\"ref\":\"u." + n + "\"}", "{\"ref\":\"u_" + n + "\"}"});
        pairs.add(new String[]{"{\"name\":\"Ann Example\",\"ref\":\"a1\"}", "{\"name\":\"ann.example\",\"ref\":\"a2\"}"});
        String[][] names = {{"書庫の一", "書庫の二"}, {"目録の一", "目録の二"}, {"索引の一", "索引の二"}, {"閲覧の一", "閲覧の二"}, {"資料の一", "資料の二"}, {"Ζωή Παππά", "Νίκος Ρήγας"}};
        for (int n = 0; n < names.length; n++) pairs.add(new String[]{"{\"name\":\"" + names[n][0] + "\",\"ref\":\"jp-" + n + "-a\"}", "{\"name\":\"" + names[n][1] + "\",\"ref\":\"jp-" + n + "-b\"}"});
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (String[] p : pairs) {
                CountDownLatch go = new CountDownLatch(1);
                List<Future<HttpResponse<String>>> both = new ArrayList<>();
                for (String body : p) both.add(pool.submit(() -> { go.await(); return call(op, "POST", "/v1/operator/accounts", body); }));
                go.countDown();
                for (Future<HttpResponse<String>> f : both) {
                    HttpResponse<String> r = f.get();
                    assertEquals(201, r.statusCode(), r.body());
                    assertFalse(Statement.M.readTree(r.body()).path("existed").asBoolean(), r.body());
                }
            }
        } finally { pool.shutdown(); }
        List<AccountStore.Account> all = store.accounts();
        assertEquals(pairs.size() * 2, all.size());
        Set<String> folders = new HashSet<>();
        for (AccountStore.Account a : all) {
            List<AccountStore.Library> kept = store.librariesKeptBy(a.id());
            assertEquals(1, kept.size(), a.name() + " has a library of its own");
            AccountStore.Library l = kept.get(0);
            LibraryStore.Identity id = new LibraryStore(LibraryPlaces.library(LibraryPlaces.folder(l))).identity();
            assertEquals(l.id(), id.id(), "its folder carries its own id: " + a.name() + " in " + l.folder());
            assertEquals(a.name(), id.name(), "and its own name: " + l.folder());
            assertTrue(folders.add(LibraryPlaces.folder(l).toString()), "a folder of its own: " + l.folder());
            assertEquals(1, audited("account_made").stream().filter(e -> e.subject().equals(a.id())).count(), a.name());
        }
    }

    /**
     * The account's library cannot be made (here a file stands where the libraries' folder goes, whoever runs the test): the request is
     * answered 503, no account is left behind, from the route or the command line, and the ref and the name are free for the next ask, which
     * makes the account whole (the reader's R2).
     */
    @Test
    void anAccountWhoseLibraryCannotBeMadeIsNotLeftHalfMade(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = operatorKey("the sign-up program");
        Path libraries = AccountService.root().resolve("libraries");
        Files.writeString(libraries, "a file where the libraries' folder goes");
        HttpResponse<String> r = call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Ann Example\",\"ref\":\"user-7\"}");
        assertEquals(503, r.statusCode(), r.body());
        assertEquals("unavailable", error(r).path("code").asText());
        assertEquals(OperatorApi.NOT_MADE, error(r).path("message").asText(), "a plain sentence, no path of the machine");
        assertNull(store.accountByRef("user-7")); assertNull(store.accountByLogin("Ann Example"), "no account left behind");
        assertTrue(audited("account_made").isEmpty());
        AccountsCliTest.Ran cli = AccountsCliTest.run("add", "Ben Example");
        assertEquals(1, cli.code(), cli.out()); assertNull(store.accountByLogin("Ben Example"), "nor from the command line");
        Files.delete(libraries);
        JsonNode again = ok(201, call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Ann Example\",\"ref\":\"user-7\"}"));
        assertFalse(again.path("existed").asBoolean());
        assertEquals(1, again.path("account").path("libraries").size(), "asked again, it is made whole");
        assertEquals(1, audited("account_made").size());
    }

    /**
     * An operator key makes keys only for a library the account keeps, never for one it is let into (the owner's ruling, 2026-12-09); the
     * command line's accounts key is as it was. The person's own page names the key's acts as the service's. A ref that is not text, and a
     * cursor too big for a number, are refused.
     */
    @Test
    void keysOnlyForKeptLibrariesThePersonsPageAndRequestsOfTheWrongShape(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = operatorKey("the sign-up program");
        assertEquals(0, AccountsCliTest.run("add", "Dee Operator", "--admin").code());
        AccountStore.Library dees = store.librariesKeptBy(store.accountByLogin("Dee Operator").id()).get(0);
        JsonNode ann = ok(201, call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Ann Example\",\"ref\":\"u1\"}")).path("account");
        String annId = ann.path("id").asText(), annLib = ann.path("libraries").get(0).path("id").asText(), annLibName = ann.path("libraries").get(0).path("name").asText();
        assertEquals(0, AccountsCliTest.run("member", dees.name(), "Ann Example", "read").code());
        HttpResponse<String> into = call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{\"library\":\"" + dees.name() + "\"}");
        assertEquals(403, into.statusCode());
        assertEquals("An operator key makes keys only for a library the account keeps, and Ann Example does not keep a library named " + dees.name() + ".", error(into).path("message").asText());
        assertEquals(403, call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{\"library\":\"" + dees.id() + "\"}").statusCode(), "by its id too");
        assertTrue(store.keys(annId).isEmpty(), "no key made");
        assertEquals(annLib, ok(201, call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{}")).path("key").path("library").asText(), "with none named: the one she keeps");
        assertEquals(0, AccountsCliTest.run("key", "Ann Example", "--library", dees.name(), "her reader").code(), "accounts key at the command line is as it was");
        // the person's own page: the key's acts are the service's
        ok(200, call(op, "POST", "/v1/operator/accounts/" + annId + "/caps", "{\"month_dollars\":\"5.00\"}"));
        StringBuilder page = new StringBuilder();
        AccountPages.recentActivity(page, store, store.account(annId));
        assertTrue(page.toString().contains("account made · Ann Example · by whoever runs this service"), page.toString());
        assertTrue(page.toString().contains("a cap changed, dollars a month set to $5.00 · by whoever runs this service"), page.toString());
        assertFalse(page.toString().contains("by another account"), page.toString());
        // an account that keeps no library: no key
        assertEquals(0, AccountsCliTest.run("delete", annLibName, "--now").code());
        HttpResponse<String> none = call(op, "POST", "/v1/operator/accounts/" + annId + "/keys", "{}");
        assertEquals(403, none.statusCode()); assertEquals("Ann Example keeps no library, so an operator key makes no key for them.", error(none).path("message").asText());
        // requests of the wrong shape: refused, and nothing made, so asking again never makes a second account
        for (String body : List.of("{\"name\":\"Odd One\",\"ref\":{\"x\":1}}", "{\"name\":\"Odd One\",\"ref\":[\"x\"]}", "{\"name\":\"Odd One\",\"ref\":7}", "{\"name\":{\"first\":\"Odd\"}}", "[\"a list\"]")) {
            HttpResponse<String> odd = call(op, "POST", "/v1/operator/accounts", body);
            assertEquals(400, odd.statusCode(), body + ": " + odd.body());
            assertEquals("invalid_args", error(odd).path("code").asText());
        }
        assertEquals("ref is text, in quotes.", error(call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Odd One\",\"ref\":7}")).path("message").asText());
        assertNull(store.accountByLogin("Odd One"));
        HttpResponse<String> cursor = call(op, "GET", "/v1/operator/accounts?cursor=99999999999999999999999.a1", null);
        assertEquals(400, cursor.statusCode()); assertEquals("That cursor is not one this service gave.", error(cursor).path("message").asText());
    }

    /** The store keeps an operator key's hash and first letters; its prefix is told apart from every other token's. */
    @Test
    void theStoreKeepsOnlyTheKeysHash(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = operatorKey("a program");
        AccountStore.OperatorKey k = store.resolveOperatorKey(op);
        assertNotNull(k);
        assertEquals(op.substring(0, OperatorApi.PREFIX.length() + 8), k.prefix());
        assertNull(store.resolveOperatorKey(op + "x")); assertNull(store.resolveOperatorKey(op.replace(OperatorApi.PREFIX, ApiKeys.PREFIX)));
        assertNull(store.resolveKey(op), "an operator key is no account's key");
        for (String other : List.of(ApiKeys.PREFIX, AppSignIn.ACCESS, AppSignIn.REFRESH, AppClients.PREFIX)) assertFalse(op.startsWith(other) || other.startsWith(OperatorApi.PREFIX), "told apart from " + other);
    }

    /**
     * {@code POST /v1/operator/accounts/<id>/take}: over the web only a library this service set aside for that account is taken back, with
     * no key file; anything else is refused in one sentence, whether the place exists or not (B-M4).
     */
    @Test
    void takeOverTheWebNamesOnlyWhatTheServiceSetAsideAndNoKeyFile(@TempDir Path tmp) throws Exception {
        start(tmp);
        String op = operatorKey("the take program");
        JsonNode ann = ok(201, call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Ann Example\",\"ref\":\"user-take\"}")).path("account");
        String id = ann.path("id").asText();
        AccountStore.Library lib = store.librariesOf(id).get(0);
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        assertEquals(0, AccountsCli.places(store, lib, "delete", null, false, new PrintStream(said, true, StandardCharsets.UTF_8)), said.toString(StandardCharsets.UTF_8));
        String aside = LibraryPlaces.library(Path.of(store.asides(lib.id()).get(0).path())).toString();
        for (String folder : List.of("/etc", tmp.resolve("nowhere").toString(), tmp.toString(), "not/whole", aside + "/..")) {
            JsonNode e = error(call(op, "POST", "/v1/operator/accounts/" + id + "/take", "{\"folder\":" + Statement.M.writeValueAsString(folder) + "}"));
            assertEquals(AccountsCli.NOT_SET_ASIDE, e.path("message").asText(), folder);
        }
        // a real library at a place the service did not set aside (a person's own, say): refused the same way, and left where it is
        Path own = tmp.resolve("someone's own").resolve("library");
        LibraryStore ownStore = new LibraryStore(own);
        ownStore.init();
        ownStore.identity();
        JsonNode notAside = error(call(op, "POST", "/v1/operator/accounts/" + id + "/take", "{\"folder\":" + Statement.M.writeValueAsString(own.toString()) + "}"));
        assertEquals(AccountsCli.NOT_SET_ASIDE, notAside.path("message").asText());
        assertTrue(Files.isRegularFile(own.resolve("catalog").resolve("library.md")), "left where it is");
        // a library set aside for ANOTHER account: refused for this one
        JsonNode bo = ok(201, call(op, "POST", "/v1/operator/accounts", "{\"name\":\"Bo Example\",\"ref\":\"user-take-2\"}")).path("account");
        AccountStore.Library bos = store.librariesOf(bo.path("id").asText()).get(0);
        assertEquals(0, AccountsCli.places(store, bos, "delete", null, false, new PrintStream(said, true, StandardCharsets.UTF_8)), said.toString(StandardCharsets.UTF_8));
        String bosAside = LibraryPlaces.library(Path.of(store.asides(bos.id()).get(0).path())).toString();
        assertEquals(AccountsCli.NOT_SET_ASIDE, error(call(op, "POST", "/v1/operator/accounts/" + id + "/take", "{\"folder\":" + Statement.M.writeValueAsString(bosAside) + "}")).path("message").asText(), "another account's set-aside library");
        assertEquals("removed", store.library(bos.id()).state(), "and it stays set aside");
        JsonNode keyed = error(call(op, "POST", "/v1/operator/accounts/" + id + "/take", "{\"folder\":" + Statement.M.writeValueAsString(aside) + ",\"key_file\":\"/home/user/.researchzosho/keys/lib_x.key\"}"));
        assertEquals(AccountsCli.NO_KEY_FILE, keyed.path("message").asText());
        JsonNode taken = ok(200, call(op, "POST", "/v1/operator/accounts/" + id + "/take", "{\"folder\":" + Statement.M.writeValueAsString(aside) + "}"));
        assertEquals(lib.id(), taken.path("id").asText());
        assertTrue(store.library(lib.id()).active(), "taken back");
    }

}
