package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.tools.PageCheck;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A quick answer and a draft check stopped part-way (2026-12-04: one ran to its ceiling, up to 90 seconds on a model of one's own, whoever
 * had stopped waiting). Stopped means: no further search, fetch or model call is started; what was spent is counted and its line written;
 * under an account service the use is ended; and no half answer is shown as checked. Each surface stops it the way it stops other work:
 * the chat's stop control on the web and on the phone, Ctrl-C at the terminal.
 */
class QuickStopTest {
    private static final ObjectMapper M = new ObjectMapper();
    private String homeWas;
    @TempDir Path tmp;
    LibraryStore store;
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final QuickAnswerTest.Timers timers = new QuickAnswerTest.Timers();
    final QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
    /** A search that has run says so: the question's own search starts beside the proposal, on a thread of its own. */
    final Semaphore searched = new Semaphore(0);
    final QuickAnswer.Search searching = q -> { try { return search.search(q); } finally { searched.release(); } };
    final AtomicLong clock = new AtomicLong(1_000);
    final List<String> fetched = new CopyOnWriteArrayList<>();
    final QuickAnswer.Reader reader = url -> { fetched.add(url); return QuickAnswerTest.pages().read(url); };
    final ExecutorService other = Executors.newSingleThreadExecutor();
    /** The call is under way at the step a test blocks, and goes on when the test lets it. */
    final CountDownLatch inFlight = new CountDownLatch(1), go = new CountDownLatch(1);
    final Runnable held = () -> { inFlight.countDown(); try { go.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };

    @BeforeEach void home() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        ModelEntries.put("priced", "http://127.0.0.1:1", "stand-in", "3/15", null, null, null);
    }

    @AfterEach void restore() {
        go.countDown();
        other.shutdownNow();
        QuickTurn.PARTS = null; QuickTurn.CHECK_PARTS = null;
        System.setProperty("user.home", homeWas); PageCheck.useGetter(null); Config.invalidate(); Chrome.clear();
    }

    QuickAnswer.Parts parts() { return new QuickAnswer.Parts(model, searching, reader, page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2), q -> ContentOffer.Harm.NONE); }

    Verify.Parts checkParts() { return new Verify.Parts(model, reader, page -> null, timers, () -> clock.addAndGet(5), new Semaphore(2)); }

    JsonNode ask() throws Exception {
        ObjectNode a = M.createObjectNode().put("question", QuickTurnTest.Q).put("model", "priced");
        return new LibraryProtocol(store).quick(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, q, l) -> parts());
    }

    JsonNode check() throws Exception {
        ObjectNode a = M.createObjectNode().put("text", DRAFT).put("model", "priced");
        return new LibraryProtocol(store).verify(a, new Patrons.Patron("did:key:zTester", "A tester", "test"), (e, l) -> checkParts());
    }

    /** A draft whose statement only the judge settles: no figure, and words its page does not hold as they stand. */
    static final String DRAFT = "The bridge links two boroughs over the water [1].\n\n[1] " + QuickAnswerTest.RIVER;

    interface Call { JsonNode call() throws Exception; }

    /** {@code call} on another thread under {@code stop}, as a stopped surface runs it. */
    Future<JsonNode> under(AtomicBoolean stop, Call call) {
        return other.submit(() -> Stopping.within(stop::get, () -> { try { return call.call(); } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new IllegalStateException(e); } }));
    }

    JsonNode lastLine() throws Exception { List<JsonNode> l = Spend.lines(store); return l.get(l.size() - 1); }

    // ---- the call itself ----

    @Test
    void aStoppedQuickAnswerStartsNothingMoreWritesItsLineAndIsNoAnswer() throws Exception {
        model.beforeProposal = held;
        AtomicBoolean stop = new AtomicBoolean();
        Future<JsonNode> f = under(stop, this::ask);
        assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the answer is under way, its proposal asked");
        // counted only once the question's own search has run: it starts beside the proposal, and counted a moment early it looked like a search after the stop
        assertTrue(searched.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "and its own search, started beside the proposal, has run");
        int searches = search.asked.size(), prompts = model.prompts.size();
        stop.set(true);
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the call ends when it is stopped, its proposal still held");
        assertInstanceOf(Stopping.Requested.class, e.getCause(), "what comes back is the stop, never a half answer: " + e.getCause());
        go.countDown();
        assertEquals(searches, search.asked.size(), "no search after the stop: " + search.asked);
        assertEquals(prompts, model.prompts.size(), "no model call after the stop");
        assertEquals(List.of(), fetched, "no page fetched after the stop");
        JsonNode line = lastLine();
        assertEquals("answer", line.path("kind").asText(), line.toString());
        assertEquals("stopped", line.path("status").asText(), "its line says it was stopped: " + line);
        assertEquals(1000L * prompts, line.path("prompt").asLong(), "with what its calls spent");
        assertTrue(line.path("cost").asDouble() > 0, line.toString());
    }

    @Test
    void aStoppedDraftCheckStartsNothingMoreAndWritesItsLine() throws Exception {
        model.beforeJudge = held;
        AtomicBoolean stop = new AtomicBoolean();
        Future<JsonNode> f = under(stop, this::check);
        assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the check is under way, its judge asked");
        int prompts = model.prompts.size();
        stop.set(true);
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertInstanceOf(Stopping.Requested.class, e.getCause(), String.valueOf(e.getCause()));
        go.countDown();
        assertEquals(prompts, model.prompts.size(), "no model call after the stop");
        JsonNode line = lastLine();
        assertEquals("verify", line.path("kind").asText(), line.toString());
        assertEquals("stopped", line.path("status").asText(), line.toString());
    }

    /** Under an account service the stopped call's use is ended, as stopped. */
    @Test
    void underAServiceAStoppedCallsUseIsEnded() throws Exception {
        AtomicReference<String> ended = new AtomicReference<>();
        CountDownLatch told = new CountDownLatch(1);
        HttpServer service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext(Uses.START, x -> QuickAnswerTest.answer(x, "{\"state\":\"open\",\"use\":\"u_stopped\",\"key\":\"k\",\"ceiling_dollars\":-1,\"ceiling_minutes\":-1}"));
        service.createContext(Uses.END, x -> {
            byte[] body;
            try (x) { body = x.getRequestBody().readAllBytes(); byte[] b = "{\"closed\":true,\"actual_dollars\":0.01}".getBytes(); x.sendResponseHeaders(200, b.length); x.getResponseBody().write(b); }
            ended.set(M.readTree(body).path("state").asText()); told.countDown();
        });
        service.start();
        String was = ServiceAccess.service;
        Hosted.begin(store);
        ServiceAccess.service = "http://127.0.0.1:" + service.getAddress().getPort();
        try {
            model.beforeProposal = held;
            AtomicBoolean stop = new AtomicBoolean();
            Future<JsonNode> f = other.submit(() -> {
                Vouching.CURRENT.set("a statement of the test's own");
                try { return Stopping.within(stop::get, () -> { try { return ask(); } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new IllegalStateException(e); } }); }
                finally { Vouching.CURRENT.remove(); }
            });
            assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
            stop.set(true);
            assertThrows(ExecutionException.class, () -> f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
            assertTrue(told.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the use's end was told");
            assertEquals("stopped", ended.get());
        } finally { ServiceAccess.service = was; Hosted.end(store); service.stop(0); }
    }

    /** Once whoever waits on a call stops it, its threads start nothing: a search, a fetch or a model call asked for then is never run. */
    @Test
    void aStoppedCallsThreadsStartNothing() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        List<String> ran = new CopyOnWriteArrayList<>();
        CallWork[] w = new CallWork[1];
        Stopping.within(stop::get, () -> { w[0] = new CallWork("test", model, new Semaphore(1), clock::get, 0); w[0].ceiling = new CompletableFuture<>(); });
        try {
            assertEquals("ran", Stopping.within(stop::get, () -> w[0].async(() -> { ran.add("before"); return "ran"; }).join()), "before the stop, work runs");
            assertTrue(w[0].mayGoOn());
            stop.set(true);
            assertFalse(w[0].mayGoOn(), "no model call may start");
            ExecutionException e = assertThrows(ExecutionException.class, () -> Stopping.within(stop::get, () -> w[0].async(() -> { ran.add("after"); return "ran"; })).get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
            assertInstanceOf(Stopping.Requested.class, e.getCause());
            assertEquals(List.of("before"), ran, "nothing asked for after the stop ran");
            assertThrows(Stopping.Requested.class, () -> w[0].stopHere());
        } finally { w[0].end(); }
    }

    // ---- the surfaces ----

    static HttpResponse<String> post(HttpClient c, String url, String form) throws Exception {
        return c.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The web chat: its stop, sent as the page sends it, ends a quick answer under way, and the conversation says it was stopped. */
    @Test
    void onTheWebTheChatsStopEndsAQuickAnswerAndTheConversationSaysSo() throws Exception {
        QuickTurn.PARTS = (e, q, l) -> parts();
        model.beforeProposal = held;
        LibrarianDaemon d = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        HttpClient c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        String base = "http://127.0.0.1:" + d.port();
        try {
            Librarian.Session s = Librarian.Session.open(store);
            Future<HttpResponse<String>> turn = other.submit(() -> post(c, base + "/chat", PhoneStandIns.form("page", "1", "session", s.id, "say", QuickTurnTest.Q, "quick", "1")));
            assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the quick answer is under way");
            HttpResponse<String> stopped = post(c, base + "/chat", PhoneStandIns.form("op", "stop", "session", s.id));
            assertTrue(stopped.body().contains("\"stopping\":true"), stopped.body());
            assertEquals(200, turn.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS).statusCode());
            go.countDown();
            List<ObjectNode> ms = Librarian.Session.resume(store, s.id).messages();
            assertEquals(QuickTurnTest.Q, ms.get(ms.size() - 2).path("content").asText(), "the question is kept: " + ms);
            ObjectNode reply = ms.get(ms.size() - 1);
            assertEquals(Pages.t("(Stopped by you before an answer came.)"), reply.path("content").asText(), reply.toString());
            assertFalse(reply.has(QuickTurn.RECORD), "no result is shown for it, nor its buttons");
            assertEquals("stopped", lastLine().path("status").asText());
        } finally { go.countDown(); d.stop(); }
    }

    /** A draft check on the phone: the phone's stop ends it the same way. */
    @Test
    void onThePhoneItsStopEndsADraftCheckAndTheConversationSaysSo(@TempDir Path phoneTmp) throws Exception {
        try (PhoneStandIns s = new PhoneStandIns(phoneTmp)) {
            QuickTurn.CHECK_PARTS = (e, l) -> checkParts();
            model.beforeJudge = held;
            String cookie = s.pair("pixel");
            String session = s.ask(cookie, null, "hello").path("session").asText();
            Future<HttpResponse<String>> turn = other.submit(() -> s.post(s.door(), "/m/ask", cookie, PhoneStandIns.form("session", session, "say", "/check " + DRAFT)));
            assertTrue(inFlight.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the check is under way");
            HttpResponse<String> stopped = s.post(s.door(), "/m/stop", cookie, PhoneStandIns.form("session", session));
            assertTrue(stopped.body().contains("\"stopping\":true"), stopped.body());
            assertEquals(200, turn.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS).statusCode());
            go.countDown();
            assertEquals(Pages.t("(Stopped by you before an answer came.)"), s.lastReply(cookie, session));
        }
    }

    /** The two pages show their stop beside the waiting line of a quick answer and a draft check, where nothing is written as it comes. */
    @Test
    void theWebPageAndThePhonePageShowTheirStopWhileAQuickAnswerWaits() {
        String web = Pages.chatPageJs();
        assertTrue(web.contains("if(asQuick||asCheck||f.getAttribute('data-wait')){var qs=document.createElement('button');qs.type='button';qs.className='stop';qs.textContent='stop';"), web);
        assertTrue(web.contains("body:'op=stop&session='+encodeURIComponent(sid)"), web);
        assertTrue(PhonePage.JS.contains("if(asQuick||asCheck||wait){var qs=document.createElement('button');qs.type='button';qs.textContent=W.stop;") && PhonePage.JS.contains("post('/m/stop',{session:session}).then(function(){qs.remove()})"), PhonePage.JS);
    }
}
