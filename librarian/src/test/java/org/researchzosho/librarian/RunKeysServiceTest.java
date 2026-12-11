package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A caller's own key through the account service in front of a library (a real library process): the header goes on to the library as
 * any header does, a second ask with the key and the same words is the first run and starts no use of the account's, one with other
 * words is refused and starts no run (since 0.8.8, decided 2026-12-10), two at once file one run, and a retry is answered while the
 * model is away.
 */
class RunKeysServiceTest {
    static final ObjectMapper M = new ObjectMapper();
    final HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    StandInModel model; AccountStore store; AccountService svc;

    @AfterEach void stop() throws Exception {
        try { if (svc != null) svc.stop(); if (store != null) store.close(); if (model != null) model.close(); }
        finally { for (String k : List.of("RESEARCHZOSHO_DRIVE", "RESEARCHZOSHO_MODEL", ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), Scheduler.NIGHTS)) Config.set(k, "");
            Config.set(RateLimits.Limit.API.setting(), ""); }
    }

    HttpResponse<String> research(String key, String question, String idempotencyKey) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(svc.url() + "/v1/research")).header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                .header(RunKeys.HEADER, idempotencyKey).POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(M.createObjectNode().put("question", question)))).build(), HttpResponse.BodyHandlers.ofString());
    }

    long researchUses(String account) throws Exception { return store.uses(account, 0).stream().filter(u -> u.kind().equals(SpendPurse.RESEARCH)).count(); }

    @Test
    void theKeyHoldsThroughTheServiceOnceAtOnceAndWhileTheModelIsAway(@TempDir Path tmp) throws Exception {
        model = new StandInModel();
        model.delayMs = 200;
        Config.set("RESEARCHZOSHO_DRIVE", model.url()); Config.set("RESEARCHZOSHO_MODEL", "stand-in"); Config.set(Scheduler.NIGHTS, "off");
        Config.set(ModelEntries.key(ModelEntries.DEFAULT, "PRICES"), "1/2/0.5");
        Config.set(RateLimits.Limit.API.setting(), "off");   // several asks a second, as a queue's retries come; the limits are RateLimitsTest's
        store = AccountStore.open(tmp.resolve("accounts").resolve("accounts.db").toString());
        store.setCap("*", Caps.JOBS_AT_ONCE, -1);
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new ChildLibraries(store, self));
        AccountService.Made ann = AccountService.newAccount(store, tmp.resolve("accounts"), "Ann Example", "", false, "the test");
        String key = store.mintKey(ann.account().id(), ann.library().id(), "write", "the test").secret(), acct = ann.account().id();

        HttpResponse<String> first = research(key, "When was the swing bridge over the dock last turned?", "ann-order-1");
        assertEquals(200, first.statusCode(), first.body());
        String id = M.readTree(first.body()).path("job_id").asText();
        assertTrue(id.startsWith("J-"), first.body());
        assertEquals(1, researchUses(acct), "the first ask started one use");
        HttpResponse<String> again = research(key, "When was the swing bridge over the dock last turned?", "ann-order-1");
        assertEquals(200, again.statusCode(), again.body());
        assertEquals(id, M.readTree(again.body()).path("job_id").asText());
        assertTrue(M.readTree(again.body()).path("already_filed").asBoolean(false), again.body());
        assertEquals(1, researchUses(acct), "the second started none");
        // the key with other words: refused through the service. It starts no run: the one use it makes is the model's reading of its
        // question, which every ask with words of its own gets first, a request's own use with no job (as before 0.8.8)
        Set<String> before = new HashSet<>();
        for (AccountStore.Use u : store.uses(acct, 0)) before.add(u.id());
        HttpResponse<String> other = research(key, "Who built the swing bridge over the dock?", "ann-order-1");
        assertEquals(400, other.statusCode(), other.body());
        assertEquals("invalid_args", M.readTree(other.body()).path("error").path("code").asText(), other.body());
        assertEquals(RunKeys.OTHER_ASK, M.readTree(other.body()).path("error").path("message").asText());
        assertEquals(1, researchUses(acct), "a refused ask starts no run");
        List<AccountStore.Use> made = new ArrayList<>();
        for (AccountStore.Use u : store.uses(acct, 0)) if (!before.contains(u.id())) made.add(u);
        assertEquals(1, made.size(), made.toString());
        assertEquals(ServiceUses.REQUEST_KIND, made.get(0).kind(), "the reading of the question: " + made);
        assertEquals("", made.get(0).job(), "no job: " + made);

        // four at once with one key: one run, one use
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<JsonNode>> asks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String q = "Who kept the tide gauge on the pier in its first year?";   // one job, delivered by the queue four times at once
                asks.add(pool.submit(() -> { go.await(); HttpResponse<String> r = research(key, q, "ann-order-2"); assertEquals(200, r.statusCode(), r.body()); return M.readTree(r.body()); }));
            }
            go.countDown();
            Set<String> ids = new HashSet<>();
            for (Future<JsonNode> f : asks) ids.add(f.get().path("job_id").asText());
            assertEquals(1, ids.size(), "one run for one key: " + ids);
            assertNotEquals(id, ids.iterator().next());
        } finally { pool.shutdownNow(); }
        assertEquals(2, researchUses(acct), "one use for each key");

        // the model goes away: the retry is answered from the library's record
        model.close(); model = null;
        HttpResponse<String> retry = research(key, "When was the swing bridge over the dock last turned?", "ann-order-1");
        assertEquals(200, retry.statusCode(), retry.body());
        assertEquals(id, M.readTree(retry.body()).path("job_id").asText());
        assertTrue(M.readTree(retry.body()).path("already_filed").asBoolean(false));
        assertEquals(2, researchUses(acct));
    }
}
