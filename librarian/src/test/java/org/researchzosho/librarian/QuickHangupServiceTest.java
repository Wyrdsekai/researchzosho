package org.researchzosho.librarian;

import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.mcp.Modern;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A quick answer through an account service (2026-12-05): the caller talks to the service, which passes the request on to the library and
 * the library's answer back as it comes. A blank the library writes reaches the caller through it; when the caller hangs up, the service's
 * next write fails, it lets go of its request to the library, and the library's next blank fails, which stops the call there; the service
 * counts the request as answered to its end, so the library may sleep. The same for a caller with no account. The libraries run in this
 * process as AccountServiceTest's do; the quick answer's parts are QuickAnswerTest's stand-ins, the blanks' ticks the test's own, and a
 * stand-in spending plug-in is told what each use came to once the service has closed it, which is how the test knows the end arrived.
 */
class QuickHangupServiceTest {
    static final String QUICK = "{\"question\":\"When was the Brooklyn Bridge opened?\"}";

    AccountStore store; AccountService svc; Counting runner; HttpServer plugin;
    final Map<String, String> settings = new LinkedHashMap<>();
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
    /** Released when a search of the call has run: the question's own search starts beside the proposal, on a thread of its own. */
    final Semaphore searched = new Semaphore(0);
    final QuickAnswer.Search searching = q -> { try { return search.search(q); } finally { searched.release(); } };
    final AtomicLong clock = new AtomicLong(1_000);
    final QuickHangupTest.Ticks ticks = new QuickHangupTest.Ticks();
    final QuickHangupTest.Logged logged = new QuickHangupTest.Logged();
    private Hangup.Ticks ticksWas;
    final Semaphore arrived = new Semaphore(0);
    final CountDownLatch go = new CountDownLatch(1);
    final Runnable held = () -> { arrived.release(); try { go.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };
    /** The uses the stand-in plug-in was told had ended: each told after the service closed it. */
    final List<String> spent = new CopyOnWriteArrayList<>();
    final Semaphore told = new Semaphore(0);

    /** The libraries of AccountServiceTest's runner, with the requests the service has open on each: one more at each start, one fewer at each end. */
    static final class Counting implements LibraryRunner {
        final AccountServiceTest.Here here;
        final AtomicInteger open = new AtomicInteger();
        final Semaphore done = new Semaphore(0);
        Counting(String service) { here = new AccountServiceTest.Here(service); }
        @Override public String ensure(AccountStore.Library library) throws IOException { String at = here.ensure(library); open.incrementAndGet(); return at; }
        @Override public void lost(String libraryId) { here.lost(libraryId); }
        @Override public void stopAll() { here.stopAll(); }
        @Override public void done(String libraryId) { open.decrementAndGet(); done.release(); }
    }

    void start(Path tmp) throws Exception {
        plugin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        plugin.createContext("/rz/may-start", x -> {
            x.getRequestBody().readAllBytes();
            byte[] b = "{\"yes\":true,\"ceiling_dollars\":-1}".getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length); x.getResponseBody().write(b); x.close();
        });
        plugin.createContext("/rz/spent", x -> {
            String token = new String(x.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII);
            spent.add(PluginSpendingTest.claims(token).path("jti").asText());
            x.sendResponseHeaders(200, -1); x.close();
            told.release();
        });
        plugin.start();
        settings.put(AccountService.ROOT, tmp.resolve("accounts").toString());
        settings.put("RESEARCHZOSHO_DRIVE", "http://127.0.0.1:1");   // no model of the machine's is ever asked
        settings.put(PluginSpending.SETTING, "http://127.0.0.1:" + plugin.getAddress().getPort() + "/rz");
        Config.provide(settings);
        Proxy.OVERRIDE = FreeCallsTest.PROXY;   // the free try's caller says its address as a trusted proxy would, as FreeCallsTest's do
        ticksWas = Hangup.TICKS;
        Hangup.TICKS = ticks;
        logged.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logged);
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        model.beforeProposal = held;
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, searching, QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), () -> clock.addAndGet(5), new Semaphore(2), q2 -> ContentOffer.Harm.NONE);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> runner = new Counting(self));
    }

    @AfterEach void stop() {
        go.countDown();
        if (svc != null) svc.stop();
        if (store != null) store.close();
        if (plugin != null) plugin.stop(0);
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logged);
        Hangup.TICKS = ticksWas;
        Config.provide(Map.of());
        Proxy.OVERRIDE = null;
        LibraryProtocol.QUICK_PARTS = null;
    }

    /** A program, through the trusted proxy ({@link FreeCallsTest#PROXY}), its answer read as it comes. */
    static HttpClient client() throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).localAddress(InetAddress.getByName(FreeCallsTest.PROXY)).build();
    }

    CompletableFuture<HttpResponse<InputStream>> quick(String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + "/v1/quick")).header("Content-Type", "application/json").header("X-Forwarded-For", "198.51.100.7");
        for (int i = 0; i + 1 < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
        return client().sendAsync(b.POST(HttpRequest.BodyPublishers.ofString(QUICK)).build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    /** Ann, with a library and a key for it that writes. */
    String annsKey(AccountService.Made ann) throws Exception { return store.mintKey(ann.account().id(), ann.library().id(), "write", "a program").secret(); }

    /** The library's own ledger: its line for the call. */
    static JsonNode lastLine(AccountStore.Library lib) throws Exception { List<JsonNode> l = Spend.lines(new LibraryStore(Path.of(lib.folder()).resolve("library"))); return l.get(l.size() - 1); }

    @Test
    void aBlankReachesTheCallerThroughTheServiceAndTheAnswerAfterIt(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountService.Made ann = svc.newAccount("Ann Example", "", false, "the test");
        CompletableFuture<HttpResponse<InputStream>> f = quick("Authorization", "Bearer " + annsKey(ann));
        QuickHangupTest.Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the library's answer is under way");
        assertTrue(one.tick());
        HttpResponse<InputStream> r = QuickHangupTest.head(f);
        QuickHangupTest.blankHead(r);
        assertEquals(' ', r.body().read(), "the library's blank, passed on as it came");
        assertTrue(one.tick());
        assertEquals(' ', r.body().read(), "and the next");
        go.countDown();
        JsonNode j = QuickHangupTest.afterBlanks("  " + new String(r.body().readAllBytes(), StandardCharsets.UTF_8), 2);
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", j.path("answer").asText(), j.toString());
        assertEquals(ann.library().id(), j.path("library_id").asText());
        assertTrue(runner.done.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the service counted the request answered to its end");
        assertEquals(0, runner.open.get(), "nothing it holds open on the library: it may sleep");
        assertEquals("answered", lastLine(ann.library()).path("status").asText());
    }

    /**
     * The same over MCP with a progress token (2026-12-05): the stream the library writes reaches the caller through the service as it comes,
     * its head with it (the event stream's type and the header against buffering), its first stage while the call is still held, then the
     * response as its last event. The request's MCP headers reach the library as the caller sent them.
     */
    @Test
    void aProgressStreamReachesTheCallerThroughTheServiceAsItComes(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountService.Made ann = svc.newAccount("Ann Example", "", false, "the test");
        String body = McpProgressTest.call(21, "library_quick", QUICK, "through", true);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(svc.url() + AgentTools.PATH)).header("Content-Type", "application/json").header("Accept", McpProgressTest.BOTH)
                .header("Authorization", "Bearer " + annsKey(ann)).header("X-Forwarded-For", "198.51.100.7")
                .header(Modern.HEADER_VERSION, Modern.VERSION).header(Modern.HEADER_METHOD, "tools/call").header(Modern.HEADER_NAME, "library_quick");
        CompletableFuture<HttpResponse<InputStream>> f = client().sendAsync(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofInputStream());
        ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the library's answer is under way, held at its proposal");
        HttpResponse<InputStream> r = QuickHangupTest.head(f);
        McpProgressTest.streamHead(r);
        JsonNode first = McpProgressTest.data(McpProgressTest.block(r.body()));
        assertEquals("Searching the web", first.path("params").path("message").asText(), "the first stage, passed on while the call is held");
        go.countDown();
        JsonNode last = null;
        for (String e; (e = McpProgressTest.block(r.body())) != null; ) if (!e.equals(":")) last = McpProgressTest.data(e);
        assertEquals(21, last.path("id").asInt(), String.valueOf(last));
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", last.path("result").path("structuredContent").path("answer").asText());
        assertEquals(ann.library().id(), last.path("result").path("structuredContent").path("library_id").asText());
        assertTrue(runner.done.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the service counted the request answered to its end");
    }

    @Test
    void whenTheCallerHangsUpTheServiceLetsGoAndTheLibraryStopsTheCall(@TempDir Path tmp) throws Exception {
        start(tmp);
        AccountService.Made ann = svc.newAccount("Ann Example", "", false, "the test");
        CompletableFuture<HttpResponse<InputStream>> f = quick("Authorization", "Bearer " + annsKey(ann));
        QuickHangupTest.Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the library's answer is under way, its proposal asked");
        assertTrue(searched.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "and its own search, started beside the proposal, has run");
        int searches = search.asked.size(), prompts = model.prompts.size();
        assertEquals(1, searches, search.asked.toString());
        assertTrue(one.tick());
        InputStream in = QuickHangupTest.head(f).body();
        assertEquals(' ', in.read());
        in.close();   // the program hangs up on the service
        QuickHangupTest.tickUntilGone(one);   // the library's blanks, passed on until the service's write fails and it lets go of the library's answer
        ticks.ended();   // the library's call ended with its proposal still held: by the stop
        assertTrue(runner.done.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the service ended its request to the library");
        assertEquals(0, runner.open.get(), "and counts nothing open on it: the library may sleep");
        assertTrue(logged.hungUp.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the library said so in its log");
        go.countDown();
        assertTrue(told.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the use's end reached the service, which closed it");
        AccountStore.Use use = store.uses(ann.account().id(), 0).stream().filter(u -> u.kind().equals(SpendPurse.ANSWER)).findFirst().orElseThrow();
        assertEquals(List.of(use.id()), spent);
        assertEquals("stopped", use.state(), "the use ended as stopped: " + use);
        JsonNode line = lastLine(ann.library());
        assertEquals("answer", line.path("kind").asText(), line.toString());
        assertEquals("stopped", line.path("status").asText(), "the library's line says it was stopped: " + line);
        assertEquals(searches, search.asked.size(), "no search after the caller hung up");
        assertEquals(prompts, model.prompts.size(), "no model call after the caller hung up");
        assertEquals(List.of("INFO A quick answer was stopped because the program that asked for it closed the connection."), logged.own());
    }

    @Test
    void aCallerWithNoAccountIsTheSamePath(@TempDir Path tmp) throws Exception {
        start(tmp);
        settings.put(FreeCalls.SETTING, "on");
        Config.provide(settings);
        CompletableFuture<HttpResponse<InputStream>> f = quick();
        QuickHangupTest.Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the free try's answer is under way");
        assertTrue(one.tick());
        HttpResponse<InputStream> r = QuickHangupTest.head(f);
        QuickHangupTest.blankHead(r);
        assertEquals(' ', r.body().read(), "the blank reaches a caller with no account too");
        r.body().close();
        QuickHangupTest.tickUntilGone(one);
        ticks.ended();
        assertTrue(runner.done.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertEquals(0, runner.open.get());
        assertTrue(logged.hungUp.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        go.countDown();
        assertTrue(told.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        AccountStore.Guest g = store.guestNow();
        AccountStore.Use use = store.uses(g.account(), 0).stream().filter(u -> u.kind().equals(SpendPurse.ANSWER)).findFirst().orElseThrow();
        assertEquals("stopped", use.state(), use.toString());
        assertEquals("stopped", lastLine(store.library(g.library())).path("status").asText());
    }
}
