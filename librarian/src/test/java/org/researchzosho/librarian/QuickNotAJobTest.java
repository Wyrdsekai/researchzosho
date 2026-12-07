package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.tools.PageCheck;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under an account service a quick answer and a draft check are not jobs (2026-12-04): a quick answer was asked for as a research run, so an
 * account with a research run going was refused a quick answer under the default {@code jobs_at_once} of 1, and a quick answer under way
 * held a research run back. Each is a use of its own kind, which counts against no jobs at once and no job's minutes or dollars, while what
 * it spends and fetches is counted and capped as before. What a research run, a translation and a chat turn are held to does not change.
 */
class QuickNotAJobTest {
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

    /** This library under the service, this thread's request Ann's: what a library is given for a request the service sent on. */
    void underTheService() throws Exception {
        Hosted.begin(store);
        ServiceAccess.service = svc.url();
        AccountStore.Signing k = accounts.signing();
        Vouching.CURRENT.set(Statement.sign(k.key(), k.kid(), Statement.Claims.now(svc.issuer, ann.library().id(), ann.account().id(), ann.account().name(), Statement.KEEPER, Statement.KEY)));
    }

    JsonNode ask(String question) throws Exception {
        ObjectNode a = M.createObjectNode().put("question", question);
        QuickAnswer.Parts parts = new QuickAnswer.Parts(model, search, QuickAnswerTest.pages(), kept, timers, () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE);
        return new LibraryProtocol(store).quick(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, q, l) -> parts);
    }

    JsonNode check(String text) throws Exception {
        ObjectNode a = M.createObjectNode().put("text", text);
        Verify.Parts parts = new Verify.Parts(model, QuickAnswerTest.pages(), kept, timers, () -> clock.addAndGet(5), new Semaphore(2));
        return new LibraryProtocol(store).verify(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, l) -> parts);
    }

    /** A research run's use, as a job's is asked for. */
    AccountStore.Use research(String job) throws Exception {
        return Uses.start(accounts, svc.spending(), ann.account().id(), ann.library().id(), SpendPurse.RESEARCH, "", "operator", 0, 0, job);
    }

    List<AccountStore.Use> usesOf(String kind) throws Exception { return accounts.uses(ann.account().id(), 0).stream().filter(u -> u.kind().equals(kind)).toList(); }

    static final String JOBS_SAID = "This account already has as many jobs going as it may have at once (1). Ask again when one has ended.";

    /** The fault, one way: a research run going, and a quick answer refused as a second job. */
    @Test
    void aQuickAnswerIsAnsweredWhileAResearchRunGoes() throws Exception {
        underTheService();
        AccountStore.Use run = research("job_1");
        assertEquals("open", run.state(), "the instrument: a research run goes, the one job the account may have at once");
        JsonNode r = ask("When was the Brooklyn Bridge opened?");
        assertFalse(r.path("said").asText("").contains("jobs going"), r.toString());
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText(), r.toString());
        List<AccountStore.Use> quick = usesOf(SpendPurse.ANSWER);
        assertEquals(1, quick.size(), "the quick answer's use, of its own kind: " + accounts.uses(ann.account().id(), 0));
        assertFalse(quick.get(0).state().equals("refused"), quick.get(0).said());
        assertEquals(-1, quick.get(0).ceilingMinutes(), "no job's minutes: its own seconds stand");
        assertEquals(5_000_000, quick.get(0).ceilingMicros(), "what is left of the month, never one job's dollars");
        assertEquals(List.of(run.id()), usesOf(SpendPurse.RESEARCH).stream().map(AccountStore.Use::id).toList(), "no use of the research kind was asked for it");
    }

    /** The fault, the other way: a quick answer under way, and a research run asked for meanwhile. */
    @Test
    void aResearchRunStartsWhileAQuickAnswerIsUnderWay() throws Exception {
        CountDownLatch inFlight = new CountDownLatch(1), go = new CountDownLatch(1);
        model.beforeProposal = () -> { inFlight.countDown(); try { go.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            underTheService();
            String statement = Vouching.CURRENT.get();
            CompletableFuture<JsonNode> quick = CompletableFuture.supplyAsync(() -> {
                Vouching.CURRENT.set(statement);   // the request's statement, on the thread that answers it
                try { return ask("When was the Brooklyn Bridge opened?"); } catch (Exception e) { throw new IllegalStateException(e); } finally { Vouching.CURRENT.remove(); }
            }, one);
            assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the quick answer is under way");
            AccountStore.Use run = research("job_2");
            assertEquals("open", run.state(), "a research run starts beside a quick answer: " + run.said());
            assertEquals(1, usesOf(SpendPurse.ANSWER).stream().filter(AccountStore.Use::open).count(), "the quick answer's use is open at the service: " + accounts.uses(ann.account().id(), 0));
            go.countDown();
            JsonNode r = quick.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS);
            assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText(), r.toString());
        } finally { go.countDown(); one.shutdownNow(); }
    }

    /** A draft check is asked for under its own kind too, and is answered while a research run goes. */
    @Test
    void aDraftCheckIsAnsweredWhileAResearchRunGoes() throws Exception {
        underTheService();
        assertEquals("open", research("job_3").state());
        JsonNode r = check("The Brooklyn Bridge opened on May 24, 1883 [1].\n\n[1] " + QuickAnswerTest.BRIDGE);
        assertFalse(r.path("said").asText("").contains("jobs going"), r.toString());
        assertEquals("supported", r.path("claims").get(0).path("check").asText(), r.toString());
        List<AccountStore.Use> checks = usesOf(SpendPurse.VERIFY);
        assertEquals(1, checks.size(), accounts.uses(ann.account().id(), 0).toString());
        assertFalse(checks.get(0).state().equals("refused"), checks.get(0).said());
    }

    Spending.Answer may(String kind) throws Exception {
        return new CapsSpending(accounts).mayStart(new Spending.Use("use_x", ann.account().id(), ann.library().id(), kind, "", "operator", 0, 0, ""));
    }

    /** What must not change: research and translation are jobs, a chat turn is not, research reads pages and adds to the library. */
    @Test
    void whatAResearchRunATranslationAndAChatTurnAreHeldToDoesNotChange() throws Exception {
        String acct = ann.account().id();
        for (String job : List.of(SpendPurse.RESEARCH, SpendPurse.TRANSLATION)) {
            Spending.Answer a = may(job);
            assertTrue(a.yes(), job);
            assertEquals(30, a.ceilingMinutes(), job + ": one job's minutes");
            assertEquals(1_500_000, a.ceilingMicros(), job + ": one job's dollars");
        }
        Spending.Answer chat = may(SpendPurse.CHAT);
        assertTrue(chat.yes());
        assertEquals(-1, chat.ceilingMinutes(), "a chat turn is not a job");
        assertEquals(5_000_000, chat.ceilingMicros(), "what is left of the month");
        assertEquals("open", research("job_4").state());
        for (String job : List.of(SpendPurse.RESEARCH, SpendPurse.TRANSLATION)) {
            Spending.Answer a = may(job);
            assertFalse(a.yes(), job);
            assertEquals(JOBS_SAID, a.said(), job);
        }
        assertTrue(may(SpendPurse.CHAT).yes(), "a chat turn beside a job");
        accounts.setCap(acct, Caps.FETCHES, 0);
        accounts.setCap(acct, Caps.JOBS_AT_ONCE, -1);
        assertEquals(CapsSpending.fetchesUsed(0), may(SpendPurse.RESEARCH).said(), "a research run reads pages");
        assertTrue(may(SpendPurse.CHAT).yes(), "a chat turn is not held to the fetches before it starts");
        accounts.unsetCap(acct, Caps.FETCHES);
        accounts.setCap(acct, Caps.STORAGE_MB, 0);
        assertEquals(CapsSpending.storageFull(0), may(SpendPurse.RESEARCH).said(), "a research run adds to the library");
        assertTrue(may(SpendPurse.CHAT).yes());
        accounts.unsetCap(acct, Caps.STORAGE_MB);
        accounts.setCap(acct, Caps.MONTH_DOLLARS, 0);
        for (String kind : List.of(SpendPurse.RESEARCH, SpendPurse.TRANSLATION, SpendPurse.CHAT)) assertEquals(CapsSpending.monthUsed(0), may(kind).said(), kind);
    }

    /** The new kinds at the built-in caps: no job's limits, the month's dollars and the fetches as for research, and nothing of the storage. */
    @Test
    void aQuickAnswersAndADraftChecksUseIsHeldToTheMonthAndTheFetchesAndToNoJobsLimits() throws Exception {
        String acct = ann.account().id();
        assertEquals("open", research("job_5").state());
        for (String kind : List.of(SpendPurse.ANSWER, SpendPurse.VERIFY)) {
            Spending.Answer a = may(kind);
            assertTrue(a.yes(), kind + " beside a job: " + a.said());
            assertEquals(-1, a.ceilingMinutes(), kind);
            assertEquals(5_000_000, a.ceilingMicros(), kind);
        }
        accounts.setCap(acct, Caps.FETCHES, 0);
        for (String kind : List.of(SpendPurse.ANSWER, SpendPurse.VERIFY)) assertEquals(CapsSpending.fetchesUsed(0), may(kind).said(), kind + " reads pages");
        accounts.unsetCap(acct, Caps.FETCHES);
        accounts.setCap(acct, Caps.STORAGE_MB, 0);
        for (String kind : List.of(SpendPurse.ANSWER, SpendPurse.VERIFY)) assertTrue(may(kind).yes(), kind + " keeps nothing");
        accounts.unsetCap(acct, Caps.STORAGE_MB);
        accounts.setCap(acct, Caps.MONTH_DOLLARS, 0);
        for (String kind : List.of(SpendPurse.ANSWER, SpendPurse.VERIFY)) assertEquals(CapsSpending.monthUsed(0), may(kind).said(), kind);
        accounts.unsetCap(acct, Caps.MONTH_DOLLARS);
        // the jobs the command line says are going: the research run alone
        AccountStore.Use quick = Uses.start(accounts, svc.spending(), acct, ann.library().id(), SpendPurse.ANSWER, "default", "operator", 0, 0, "");
        assertEquals("open", quick.state());
        assertTrue(AccountsCli.monthSaid(accounts, acct, AccountStore.month(System.currentTimeMillis())).contains("1 job going of 1 at once; a job at most 30 minutes and $1.50"),
                AccountsCli.monthSaid(accounts, acct, AccountStore.month(System.currentTimeMillis())).toString());
        // and the uses as the command line names them to a person
        assertTrue(AccountsCli.useSaid(quick).endsWith("  quick answer on default  going"), AccountsCli.useSaid(quick));
        assertEquals("draft check", AccountsCli.kindSaid(SpendPurse.VERIFY));
        assertEquals("research", AccountsCli.kindSaid(SpendPurse.RESEARCH), "the other kinds as they were");
    }
}
