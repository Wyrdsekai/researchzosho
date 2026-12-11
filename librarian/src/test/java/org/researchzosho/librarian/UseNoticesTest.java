package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.PublicKey;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A notice when a use ends (2026-12-09), against a stand-in receiver: one notice for each use that ends, whichever way it ends, with the
 * account and its ref, the library, the kind, the job, how and when it ended and what it came to, and no name; signed by the service's
 * published key under a type of its own; a receiver that does not take it gets it later, once, under the same id; its own line, so a
 * receiver of notices that does not answer holds back no {@code spent} of the spending plug-in, nor the other way round. Each wait is
 * for the receiver's own signal.
 */
class UseNoticesTest {
    AccountStore store; HttpServer receiver;
    String url;
    /** What the receiver was sent at /use-ended and at the plug-in's /spent, as it came, and how many of each it is to refuse first. */
    final BlockingQueue<String> notices = new LinkedBlockingQueue<>(), spent = new LinkedBlockingQueue<>();
    final AtomicInteger noticesDown = new AtomicInteger(), spentDown = new AtomicInteger();
    final List<String> noticesTaken = new ArrayList<>();
    UseNotices.Sender sender; PluginSpending.Sender spentSender;
    long backoffWas = PluginSpending.BACKOFF_MS, mostWas = PluginSpending.BACKOFF_MOST_MS;

    @BeforeEach void start(@TempDir Path tmp) throws Exception {
        store = AccountStore.open(tmp.resolve("accounts.db").toString());
        receiver = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        receiver.createContext("/ours/use-ended", x -> {
            String token = new String(x.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII);
            int code = noticesDown.getAndDecrement() > 0 ? 503 : 200;
            if (code == 200) synchronized (noticesTaken) { noticesTaken.add(claims(token).path("jti").asText()); }
            x.sendResponseHeaders(code, -1); x.close();
            notices.add(code + " " + token);
        });
        receiver.createContext("/billing/spent", x -> {
            String token = new String(x.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII);
            int code = spentDown.getAndDecrement() > 0 ? 503 : 200;
            x.sendResponseHeaders(code, -1); x.close();
            spent.add(code + " " + token);
        });
        receiver.start();
        url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/ours";
        Config.set(UseNotices.SETTING, url);
        PluginSpending.BACKOFF_MS = 50; PluginSpending.BACKOFF_MOST_MS = 400;
    }

    @AfterEach void stop() throws Exception {
        UseNotices.stop(sender);
        if (spentSender != null) spentSender.stop();
        receiver.stop(0); store.close();
        Config.set(UseNotices.SETTING, "");
        PluginSpending.BACKOFF_MS = backoffWas; PluginSpending.BACKOFF_MOST_MS = mostWas;
    }

    static JsonNode claims(String token) {
        try { return Statement.M.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1])); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static JsonNode header(String token) {
        try { return Statement.M.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[0])); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** The check a receiver makes: ES256 over the first two parts, by the key the service publishes under the token's kid. */
    boolean signedByTheService(String token) throws Exception {
        String[] p = token.split("\\.");
        PublicKey key = null;
        for (String jwk : store.publicJwks()) { JsonNode j = Statement.M.readTree(jwk); if (j.path("kid").asText().equals(header(token).path("kid").asText())) key = Statement.fromJwk(j); }
        if (key == null || !header(token).path("alg").asText().equals("ES256")) return false;
        Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
        s.initVerify(key);
        s.update((p[0] + "." + p[1]).getBytes(StandardCharsets.US_ASCII));
        return s.verify(Base64.getUrlDecoder().decode(p[2]));
    }

    /** The next call the receiver was sent, within ten seconds: its answer's code and its token. */
    static String next(BlockingQueue<String> q) throws InterruptedException {
        String s = q.poll(10, TimeUnit.SECONDS);
        assertNotNull(s, "a call came");
        return s;
    }

    /** A use written as started, with what it spent, and ended {@code state}. */
    void ended(Spending spending, String id, String account, String job, String state) throws Exception {
        store.addUse(new AccountStore.Use(id, account, "lib_one", SpendPurse.RESEARCH, "default", "operator", job, 400_000, 6, -1, -1, "open", "", System.currentTimeMillis() - 60_000, 0, 0));
        store.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), account, "lib_one", id, "model", "operator", "default", 100, 0, 50, 1, 600, 120_000, false),
                new AccountStore.Usage(System.currentTimeMillis(), account, "lib_one", id, "search", "operator", "a search place", 0, 0, 0, 1, 900, 5_000, false)));
        assertNotNull(Uses.end(store, spending, id, state));
    }

    @Test
    void aUseThatEndsEachWaySendsOneSignedNoticeWithWhatItCameTo() throws Exception {
        AccountStore.Account withRef = store.createAccount("first account", "", false, "ref-7"), without = store.createAccount("second account", "", false);
        CapsSpending caps = new CapsSpending(store);
        ended(caps, "use_done", withRef.id(), "J-0001", "done");
        ended(caps, "use_failed", without.id(), "", "failed");
        ended(caps, "use_stopped", without.id(), "J-0003", "stopped");
        ended(caps, "use_capped", without.id(), "J-0004", "capped");
        store.setCap(without.id(), Caps.JOBS_AT_ONCE, 0);
        assertEquals("refused", Uses.start(store, caps, without.id(), "lib_one", SpendPurse.RESEARCH, "", "operator", 0, 0, "J-0005").state());
        assertEquals(4, store.outboxSize(UseNotices.DEST), "one notice for each use that ended; none for one that never started");
        assertEquals(0, store.outboxSize(), "the spending plug-in's line has nothing: none is named");

        sender = UseNotices.start(store, "http://accounts.test", "test");
        Map<String, JsonNode> got = new HashMap<>();
        for (int i = 0; i < 4; i++) {
            String[] call = next(notices).split(" ", 2);
            assertEquals("200", call[0]);
            assertTrue(signedByTheService(call[1]), "a receiver checks it by the service's published key");
            assertEquals(UseNotices.TYP, header(call[1]).path("typ").asText(), "a type of its own: never read as a statement or a plug-in's call");
            JsonNode c = claims(call[1]);
            got.put(c.path("use").path("id").asText(), c);
            assertEquals("end_" + c.path("use").path("id").asText(), c.path("jti").asText(), "the notice's own id: never a spent's");
        }
        assertEquals(List.of("use_capped", "use_done", "use_failed", "use_stopped"), got.keySet().stream().sorted().toList());
        JsonNode done = got.get("use_done");
        assertEquals("use_ended", done.path("kind").asText()); assertEquals("http://accounts.test", done.path("iss").asText()); assertEquals(url, done.path("aud").asText());
        assertEquals(withRef.id(), done.path("use").path("account").asText()); assertEquals("ref-7", done.path("use").path("account_ref").asText());
        assertEquals("lib_one", done.path("use").path("library").asText()); assertEquals("research", done.path("use").path("kind").asText()); assertEquals("J-0001", done.path("use").path("job").asText());
        assertEquals("done", done.path("ended").asText());
        assertTrue(done.path("began_at").asText().endsWith("Z") && done.path("ended_at").asText().compareTo(done.path("began_at").asText()) > 0, done.toString());
        assertEquals(0.125, done.path("actual").path("dollars").asDouble(), 1e-9); assertEquals(1, done.path("actual").path("searches").asLong()); assertEquals(150, done.path("actual").path("model_tokens").asLong());
        assertTrue(done.path("use").path("account_name").isMissingNode() && !done.toString().contains("first account"), "no name");
        assertTrue(got.get("use_failed").path("use").path("account_ref").isMissingNode(), "a ref only where there is one");
        for (String[] e : new String[][]{{"use_failed", "failed"}, {"use_stopped", "stopped"}, {"use_capped", "capped"}}) assertEquals(e[1], got.get(e[0]).path("ended").asText());

        // more counted under one after it ended: told again, under an id of its own, with its whole; and as the line goes in order, the
        // next call being this one says none of the four was sent twice
        store.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), withRef.id(), "lib_one", "use_done", "model", "operator", "default", 10, 0, 5, 1, 60, 10_000, false)));
        Uses.sweep(store, caps, System.currentTimeMillis());
        JsonNode again = claims(next(notices).split(" ", 2)[1]);
        assertEquals("end_use_done~135000", again.path("jti").asText()); assertEquals("use_done", again.path("use").path("id").asText()); assertEquals(0.135, again.path("actual").path("dollars").asDouble(), 1e-9);
    }

    @Test
    void noAddressNamedWritesNoNotice() throws Exception {
        Config.set(UseNotices.SETTING, "off");
        ended(new CapsSpending(store), "use_quiet", store.createAccount("an account", "", false).id(), "", "done");
        assertEquals(0, store.outboxSize(UseNotices.DEST));
        assertNull(UseNotices.start(store, "http://accounts.test", "test"), "and no sender");
    }

    /**
     * Turned off, nothing is sent and what waits is kept (a process that starts without the setting removes nothing another sends); named
     * again, it is sent.
     */
    @Test
    void turnedOffWhatWaitsIsKeptAndSentWhenAnAddressIsNamedAgain() throws Exception {
        ended(new CapsSpending(store), "use_kept", store.createAccount("an account", "", false).id(), "", "done");
        Config.set(UseNotices.SETTING, "off");
        assertNull(UseNotices.start(store, "http://accounts.test", "test"));
        assertEquals(1, store.outboxSize(UseNotices.DEST), "kept");
        Config.set(UseNotices.SETTING, url);
        sender = UseNotices.start(store, "http://accounts.test", "test");
        String[] call = next(notices).split(" ", 2);
        assertEquals("200 end_use_kept", call[0] + " " + claims(call[1]).path("jti").asText());
    }

    /**
     * A use closed outside the service's own process, as the command line's accounts remove closes the open uses of the account it removes:
     * with the setting only in the service's settings, shared through the store as the service publishes them, its notice is written.
     */
    @Test
    void aUseClosedByAnotherProcessOfTheServiceIsToldWithTheServicesSetting() throws Exception {
        assertEquals(url, ServiceSettings.shared().get(UseNotices.SETTING), "the service shares it");
        store.serviceSettings(ServiceSettings.shared());   // what the service's process writes to the store
        Config.set(UseNotices.SETTING, "");   // the command line's own process: no such setting of its own
        AccountStore.Account removed = store.createAccount("an account to remove", "", false);
        store.addUse(new AccountStore.Use("use_open", removed.id(), "lib_one", SpendPurse.RESEARCH, "default", "operator", "J-0010", 0, 0, -1, -1, "open", "", System.currentTimeMillis() - 60_000, 0, 0));
        AccountActs.remove(store, removed, AccountActs.By.cli());
        assertEquals(1, store.outboxSize(UseNotices.DEST), "the open use closed with the account, and told");
        JsonNode body = Statement.M.readTree(store.outboxHead(UseNotices.DEST).body());
        assertEquals("failed", body.path("ended").asText()); assertEquals("use_open", body.path("use").path("id").asText());
        Config.set(UseNotices.SETTING, "off");   // a process whose own setting is off: it holds over the store's
        AccountStore.Account other = store.createAccount("another account to remove", "", false);
        store.addUse(new AccountStore.Use("use_other", other.id(), "lib_one", SpendPurse.CHAT, "default", "operator", "", 0, 0, -1, -1, "open", "", System.currentTimeMillis(), 0, 0));
        AccountActs.remove(store, other, AccountActs.By.cli());
        assertEquals(1, store.outboxSize(UseNotices.DEST), "none written");
    }

    /**
     * One program at both addresses, keeping ONE table of the ids it has taken and answering 2xx to a repeat, as the page tells it: the
     * notice comes first (the plug-in's line refuses for a while), and the spent that follows is still recorded, because a notice's id is
     * never a spent's; the same for a recount. use.id joins the two.
     */
    @Test
    void oneProgramAtBothAddressesWithOneTableOfTakenIdsRecordsEverySpent() throws Exception {
        Set<String> taken = ConcurrentHashMap.newKeySet();
        BlockingQueue<String> recorded = new LinkedBlockingQueue<>();
        AtomicInteger billingDown = new AtomicInteger(1_000_000);
        for (String path : List.of("/one/spent", "/one/use-ended")) receiver.createContext(path, x -> {
            JsonNode c = claims(new String(x.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII));
            boolean spentCall = path.endsWith("/spent");
            if (spentCall && billingDown.getAndDecrement() > 0) { x.sendResponseHeaders(503, -1); x.close(); return; }
            if (taken.add(c.path("jti").asText())) recorded.add((spentCall ? "spent " : "notice ") + c.path("jti").asText() + " " + c.path("use").path("id").asText());   // a repeat: 2xx, nothing recorded
            x.sendResponseHeaders(200, -1); x.close();
        });
        String one = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/one";
        Config.set(UseNotices.SETTING, one);
        PluginSpending plugin = new PluginSpending(store, one, "http://accounts.test");
        String account = store.createAccount("an account", "", false).id();
        ended(plugin, "use_one", account, "J-0001", "done");
        sender = UseNotices.start(store, "http://accounts.test", "test");
        spentSender = plugin.sender("test");
        assertEquals("notice end_use_one use_one", next(recorded), "the notice first, while the plug-in's line waits");
        billingDown.set(0);
        assertEquals("spent use_one use_one", next(recorded), "and the spent that follows is recorded, not taken for a repeat");
        store.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), account, "lib_one", "use_one", "model", "operator", "default", 10, 0, 5, 1, 60, 10_000, false)));
        Uses.sweep(store, plugin, System.currentTimeMillis());
        List<String> again = new ArrayList<>(List.of(next(recorded), next(recorded)));
        again.sort(null);
        assertEquals(List.of("notice end_use_one~135000 use_one", "spent use_one~135000 use_one"), again, "the recount too: two ids, one use");
    }

    @Test
    void aReceiverThatDoesNotTakeItGetsItLaterOnceUnderTheSameId() throws Exception {
        noticesDown.set(2);
        ended(new CapsSpending(store), "use_later", store.createAccount("an account", "", false).id(), "J-0009", "done");
        sender = UseNotices.start(store, "http://accounts.test", "test");
        List<String> tries = new ArrayList<>();
        for (int i = 0; i < 3; i++) { String[] call = next(notices).split(" ", 2); tries.add(call[0] + " " + claims(call[1]).path("jti").asText()); }
        assertEquals(List.of("503 end_use_later", "503 end_use_later", "200 end_use_later"), tries, "sent again until taken, the same id each time");
        // the line goes in order: the next use's notice coming next says the first, once taken, was not sent again
        ended(new CapsSpending(store), "use_after", store.createAccount("another account", "", false).id(), "", "done");
        String[] after = next(notices).split(" ", 2);
        assertEquals("200 end_use_after", after[0] + " " + claims(after[1]).path("jti").asText());
        synchronized (noticesTaken) { assertEquals(List.of("end_use_later", "end_use_after"), noticesTaken, "each taken once"); }
    }

    /** Two lines: a receiver of notices that does not take them delays no spent, and a plug-in that does not take spent delays no notice. */
    @Test
    void aNoticeReceiverDownDelaysNoSpentAndTheOtherWayRound() throws Exception {
        PluginSpending plugin = new PluginSpending(store, "http://127.0.0.1:" + receiver.getAddress().getPort() + "/billing", "http://accounts.test");
        String account = store.createAccount("an account", "", false).id();
        noticesDown.set(1_000_000);
        ended(plugin, "use_one", account, "J-0001", "done");
        sender = UseNotices.start(store, "http://accounts.test", "test");
        spentSender = plugin.sender("test");
        String[] s = next(spent).split(" ", 2);
        assertEquals("200", s[0], "spent is taken while the notices' receiver refuses");
        JsonNode sc = claims(s[1]);
        assertEquals("use_one", sc.path("jti").asText());
        assertEquals("done", sc.path("ended").asText(), "spent says how it ended too");
        assertTrue(sc.path("began_at").isTextual() && sc.path("ended_at").isTextual(), sc.toString());
        assertTrue(next(notices).startsWith("503"));
        assertEquals(1, store.outboxSize(UseNotices.DEST), "the notice still waits");

        noticesDown.set(0); spentDown.set(1_000_000);
        while (!notices.isEmpty()) notices.poll();
        ended(plugin, "use_two", account, "J-0002", "failed");
        List<String> taken = new ArrayList<>();
        while (taken.size() < 2) { String[] n = next(notices).split(" ", 2); if (n[0].equals("200")) taken.add(claims(n[1]).path("jti").asText()); }
        assertEquals(List.of("end_use_one", "end_use_two"), taken, "the notices go once their receiver takes them, in their order, while the plug-in refuses spent");
        assertTrue(next(spent).startsWith("503"));
        assertFalse(store.outboxSize() == 0, "the spent waits for the plug-in");
    }
}
