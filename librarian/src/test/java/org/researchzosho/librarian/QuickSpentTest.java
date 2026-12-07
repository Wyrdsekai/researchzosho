package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.tools.PageCheck;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under an account service a quick answer and a draft check say what they cost as the service counted it (2026-12-04, seen for real: a quick
 * answer that read 20,038 tokens on an entry priced $1/$3 a million said {@code spent.usd} 0.0, and the service counted $0.02 for its use).
 * A library under a service is given no prices, so its own sum is no figure there; the service's, given with the use's end, is. When the
 * service does not give it, nothing is said of what the call cost, never a 0.
 */
class QuickSpentTest {
    private static final ObjectMapper M = new ObjectMapper();
    private String homeWas, serviceWas;
    @TempDir Path tmp;
    LibraryStore store;
    AccountStore accounts;
    AccountService svc;
    AccountService.Made ann;

    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final QuickAnswerTest.Timers timers = new QuickAnswerTest.Timers();
    final QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
    final AtomicLong clock = new AtomicLong(1_000);
    final QuickAnswer.Checker kept = page -> null;

    /** What one model call comes to at the service: 20,000 tokens read and 100 written, at $1 and $3 a million. */
    static final long IN = 20_000, OUT = 100, MICROS = IN + 3 * OUT;

    /** The model, each call counted at the service under the use it is part of, as the node's gate counts it before it ends the reply. */
    final Researcher.Drive counted = new Researcher.Drive() {
        @Override public String classify(ArrayNode messages, int maxTokens) {
            String said = model.classify(messages, maxTokens);
            DriveClient.Purse p = DriveClient.purse();
            try { accounts.addUsage(List.of(new AccountStore.Usage(System.currentTimeMillis(), ann.account().id(), ann.library().id(), p.use(), "model", "operator", "default", IN, 0, OUT, 1, 0, MICROS, false))); }
            catch (IOException e) { throw new IllegalStateException(e); }
            return said;
        }
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { return model.chat(m, t, x, c); }
        @Override public int contextWindow() { return model.contextWindow(); }
    };

    @BeforeEach void start() throws Exception {
        homeWas = System.getProperty("user.home");
        serviceWas = ServiceAccess.service;
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        Config.set(AccountService.ROOT, tmp.resolve("accounts").toString());
        accounts = AccountStore.open(tmp.resolve("accounts/accounts.db").toString());
        svc = AccountService.start(accounts, "127.0.0.1", 0, self -> new ChildLibraries(accounts, self));
        ann = svc.newAccount("Ann Example", "", false, "the test");
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
    }

    @AfterEach void stop() throws Exception {
        Vouching.CURRENT.remove();
        ServiceAccess.service = serviceWas;
        Hosted.end(store);
        if (svc != null) svc.stop();
        if (accounts != null) accounts.close();
        Config.set(AccountService.ROOT, "");
        System.setProperty("user.home", homeWas);
        PageCheck.useGetter(null);
        Config.invalidate();
    }

    void underTheService(String at) throws Exception {
        Hosted.begin(store);
        ServiceAccess.service = at;
        AccountStore.Signing k = accounts.signing();
        Vouching.CURRENT.set(Statement.sign(k.key(), k.kid(), Statement.Claims.now(svc.issuer, ann.library().id(), ann.account().id(), ann.account().name(), Statement.KEEPER, Statement.KEY)));
    }

    JsonNode ask(Researcher.Drive drive) throws Exception {
        ObjectNode a = M.createObjectNode().put("question", "When was the Brooklyn Bridge opened?");
        QuickAnswer.Parts parts = new QuickAnswer.Parts(drive, search, QuickAnswerTest.pages(), kept, timers, () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE);
        JsonNode r = new LibraryProtocol(store).quick(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, q, l) -> parts);
        ResultShapesTest.conforms(ResultShapesTest.QUICK, r);   // under the service too, the result keeps to the published shape (2026-12-05)
        return r;
    }

    JsonNode check(Researcher.Drive drive) throws Exception {
        ObjectNode a = M.createObjectNode().put("text", "The Brooklyn Bridge opened on May 24, 1883 [1].\n\n[1] " + QuickAnswerTest.BRIDGE);
        Verify.Parts parts = new Verify.Parts(drive, QuickAnswerTest.pages(), kept, timers, () -> clock.addAndGet(5), new Semaphore(2));
        JsonNode r = new LibraryProtocol(store).verify(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, l) -> parts);
        ResultShapesTest.conforms(ResultShapesTest.VERIFY, r);
        return r;
    }

    AccountStore.Use only(String kind) throws Exception {
        List<AccountStore.Use> l = accounts.uses(ann.account().id(), 0).stream().filter(u -> u.kind().equals(kind)).toList();
        assertEquals(1, l.size(), l.toString());
        return l.get(0);
    }

    /** The fault: the service counted what the answer's calls came to, and the answer said 0.0. */
    @Test
    void underAServiceAQuickAnswerSaysWhatTheServiceCountedForIt() throws Exception {
        underTheService(svc.url());
        JsonNode r = ask(counted);
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText(), r.toString());
        int calls = model.prompts.size();
        assertTrue(calls >= 3, "the instrument: the answer asked the model (proposal, writer, judge, passage): " + calls);
        assertEquals(Math.round(calls * MICROS / 100.0) / 10_000.0, r.path("spent").path("usd").asDouble(-1), 1e-9, "spent.usd is the service's figure, to the hundredth of a cent: " + r.path("spent"));
        AccountStore.Use u = only(SpendPurse.ANSWER);
        assertEquals("done", u.state(), "the use was ended before the answer was given");
        assertEquals(calls * MICROS, u.actualMicros(), "what the service counted: every call");
        assertTrue(r.path("spent").path("usd").asDouble() > 0.05);
        assertEquals(calls, r.path("spent").path("model_calls").asInt());
        assertTrue(QuickTurn.closing(r).endsWith(" · " + Spend.dollars(r.path("spent").path("usd").asDouble())), QuickTurn.closing(r));
    }

    @Test
    void underAServiceADraftCheckSaysWhatTheServiceCountedForIt() throws Exception {
        underTheService(svc.url());
        JsonNode r = check(counted);
        assertEquals("supported", r.path("claims").get(0).path("check").asText(), r.toString());
        AccountStore.Use u = only(SpendPurse.VERIFY);
        assertEquals("done", u.state());
        assertTrue(u.actualMicros() >= MICROS, "the instrument: the service counted the check's calls");
        assertEquals(Math.round(u.actualMicros() / 100.0) / 10_000.0, r.path("spent").path("usd").asDouble(-1), 1e-9, r.path("spent").toString());
    }

    /** When the service takes no end now, nothing is said of what the call cost; the end is told again until it is taken. */
    @Test
    void whenTheServiceDoesNotSayWhatItCountedTheAnswerSaysNothingOfWhatItCost() throws Exception {
        AtomicInteger ends = new AtomicInteger();
        CountDownLatch taken = new CountDownLatch(1);
        HttpServer stand = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stand.createContext(Uses.START, x -> QuickAnswerTest.answer(x, "{\"state\":\"open\",\"use\":\"u_quick_spent\",\"key\":\"k\",\"ceiling_dollars\":-1,\"ceiling_minutes\":-1}"));
        stand.createContext(Uses.END, x -> {
            if (ends.incrementAndGet() == 1) { try (x) { x.getRequestBody().readAllBytes(); x.sendResponseHeaders(503, -1); } return; }   // not now
            QuickAnswerTest.answer(x, "{\"closed\":true,\"actual_dollars\":0.25}");
            taken.countDown();
        });
        stand.start();
        long retryWas = ServiceUses.RETRY_MS;
        ServiceUses.RETRY_MS = 1;
        try {
            underTheService("http://127.0.0.1:" + stand.getAddress().getPort());
            JsonNode r = ask(model);
            assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText(), r.toString());
            assertFalse(r.path("spent").has("usd"), "not known: left out, never 0.0: " + r.path("spent"));
            assertTrue(r.path("spent").path("model_calls").asInt() > 0, "the rest of what it spent is said");
            String closing = QuickTurn.closing(r);
            assertFalse(closing.contains("at no cost") || closing.contains("$"), "the chat says nothing of its cost: " + closing);
            assertTrue(taken.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the end was told again and taken");
        } finally { ServiceUses.RETRY_MS = retryWas; stand.stop(0); }
    }

    /** What must not change: in a library of one's own, the closing line says the cost the call's own line holds, and "at no cost" for none. */
    @Test
    void inALibraryOfOnesOwnTheClosingLineSaysTheCostAsBefore() throws Exception {
        JsonNode r = ask(model);
        assertEquals(0.0, r.path("spent").path("usd").asDouble(-1), "a model with no prices costs nothing: " + r.path("spent"));
        assertTrue(QuickTurn.closing(r).endsWith(" · at no cost"), QuickTurn.closing(r));
        ((ObjectNode) r.path("spent")).put("usd", 0.25);
        assertTrue(QuickTurn.closing(r).endsWith(" · $0.25"), QuickTurn.closing(r));
    }
}
