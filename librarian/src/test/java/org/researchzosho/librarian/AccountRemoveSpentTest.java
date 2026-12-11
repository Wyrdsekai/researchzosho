package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An account removed at the command line under a service with the spending plug-in (2026-12-10). The command closes the account's open
 * uses in a process of its own, which may not carry the setting the service has: it takes the plug-in's address as the service shares it
 * through the store, so each use it closes is written to the plug-in's line as the service itself would write it ({@code spent}, ended
 * {@code failed}), with the account's removal after it, and the service's sender delivers both, in order, once. A process whose own
 * setting is off writes neither; with no plug-in named anywhere the built-in caps close the uses. Each wait is for the stand-in's signal.
 */
class AccountRemoveSpentTest {
    AccountStore store; HttpServer plugin; String url; PluginSpending.Sender sender;
    /** What the stand-in plug-in was sent, in the order it came: "spent <jti>" or "deleted <account>". */
    final BlockingQueue<String> calls = new LinkedBlockingQueue<>();
    /** The claims of each spent it took, by the use's id. */
    final Map<String, JsonNode> spent = new ConcurrentHashMap<>();

    @BeforeEach void start(@TempDir Path tmp) throws Exception {
        Config.set(AccountService.ROOT, tmp.resolve("accounts").toString());   // the command line opens the store the service keeps here
        store = AccountStore.open(tmp.resolve("accounts").resolve("accounts.db").toString());
        plugin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        plugin.createContext("/billing/spent", x -> {
            JsonNode c = claims(x);
            spent.put(c.path("use").path("id").asText(), c);
            x.sendResponseHeaders(200, -1); x.close();
            calls.add("spent " + c.path("jti").asText());
        });
        plugin.createContext("/billing/account-deleted", x -> {
            JsonNode c = claims(x);
            x.sendResponseHeaders(200, -1); x.close();
            calls.add("deleted " + c.path("account").asText());
        });
        plugin.start();
        url = "http://127.0.0.1:" + plugin.getAddress().getPort() + "/billing";
    }

    @AfterEach void stop() throws Exception {
        if (sender != null) sender.stop();
        plugin.stop(0); store.close();
        Config.set(PluginSpending.SETTING, ""); Config.set(AccountService.ROOT, "");
    }

    static JsonNode claims(HttpExchange x) throws IOException {
        String token = new String(x.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII);
        return Statement.M.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    }

    /** The next call the stand-in was sent, within ten seconds. */
    String next() throws InterruptedException {
        String s = calls.poll(10, TimeUnit.SECONDS);
        assertNotNull(s, "a call came");
        return s;
    }

    /** An account's research run, open, with a model call and a search counted under it. */
    void openUse(String account, String id) throws Exception {
        store.addUse(new AccountStore.Use(id, account, "lib_one", SpendPurse.RESEARCH, "default", "operator", "J-0010", 400_000, 6, -1, -1, "open", "", System.currentTimeMillis() - 60_000, 0, 0));
        store.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), account, "lib_one", id, "model", "operator", "default", 100, 0, 50, 1, 600, 120_000, false),
                new AccountStore.Usage(System.currentTimeMillis(), account, "lib_one", id, "search", "operator", "a search place", 0, 0, 0, 1, 900, 5_000, false)));
    }

    /** A spent's claims without what differs from one use and one call to the next: its ids, the account, the times. */
    static JsonNode alike(JsonNode spent) {
        ObjectNode c = spent.deepCopy();
        for (String k : List.of("jti", "iat", "exp", "began_at", "ended_at")) c.remove(k);
        for (String k : List.of("id", "account", "account_name")) ((ObjectNode) c.path("use")).remove(k);
        return c;
    }

    @Test
    void theUsesItClosesAreToldAsTheServiceTellsThemAndTheRemovalFollowsInOrderOnce() throws Exception {
        Config.set(PluginSpending.SETTING, url);
        assertEquals(url, ServiceSettings.shared().get(PluginSpending.SETTING), "the service shares it");
        store.serviceSettings(ServiceSettings.shared());   // what the service's process writes to the store
        Config.set(PluginSpending.SETTING, "");   // the command line's own process: no such setting of its own
        AccountStore.Account gone = store.createAccount("an account to remove", "", false);
        openUse(gone.id(), "use_open");
        AccountsCliTest.Ran ran = AccountsCliTest.run("remove", "an account to remove");
        assertEquals(0, ran.code(), ran.err());
        assertEquals("failed", store.use("use_open").state(), "the open use closed with the account");
        AccountStore.Outgoing head = store.outboxHead();
        assertNotNull(head, "the use's spent, written with its close");
        assertEquals("use_open", head.id());
        assertEquals(2, store.outboxSize(), "and the account's removal after it");

        // the same use of another account closed by the service's own process, which has the setting: what it writes is the control
        Config.set(PluginSpending.SETTING, url);
        AccountStore.Account twin = store.createAccount("another account to remove", "", false);
        openUse(twin.id(), "use_twin");
        AccountActs.remove(store, twin, AccountActs.By.service());
        Config.set(PluginSpending.SETTING, "");

        sender = new PluginSpending(store, url, "http://accounts.test").sender("test");   // the service's sender, as the service starts it
        assertEquals(List.of("spent use_open", "deleted " + gone.id(), "spent use_twin", "deleted " + twin.id()), List.of(next(), next(), next(), next()),
                "in the order written, each once: the line goes in order, so a spent sent twice would come before what follows it");
        JsonNode c = spent.get("use_open");
        assertEquals("spent", c.path("kind").asText()); assertEquals("http://accounts.test", c.path("iss").asText()); assertEquals(url, c.path("aud").asText());
        assertEquals(gone.id(), c.path("use").path("account").asText()); assertEquals("J-0010", c.path("use").path("job").asText());
        assertEquals("failed", c.path("ended").asText());
        assertEquals(0.125, c.path("actual").path("dollars").asDouble(), 1e-9); assertEquals(150, c.path("actual").path("model_tokens").asLong()); assertEquals(1, c.path("actual").path("searches").asLong());
        assertTrue(c.path("began_at").isTextual() && c.path("ended_at").isTextual(), c.toString());
        assertEquals(alike(spent.get("use_twin")), alike(c), "what the command line wrote is what the service writes");
    }

    @Test
    void aProcessWhoseOwnSettingIsOffWritesNeitherAndWithNoPlugInNamedTheBuiltInCapsCloseTheUses() throws Exception {
        // no plug-in named anywhere: the built-in caps close the use, and nothing waits for a plug-in
        AccountStore.Account first = store.createAccount("a first account to remove", "", false);
        openUse(first.id(), "use_first");
        assertEquals(0, AccountsCliTest.run("remove", "a first account to remove").code());
        assertEquals("failed", store.use("use_first").state());
        assertEquals(0, store.outboxSize());
        // the service names one, and this process's own setting is off: its own holds
        Config.set(PluginSpending.SETTING, url);
        store.serviceSettings(ServiceSettings.shared());
        Config.set(PluginSpending.SETTING, "off");
        AccountStore.Account second = store.createAccount("a second account to remove", "", false);
        openUse(second.id(), "use_second");
        assertEquals(0, AccountsCliTest.run("remove", "a second account to remove").code());
        assertEquals("failed", store.use("use_second").state());
        assertEquals(0, store.outboxSize(), "no spent and no removal written");
    }
}
