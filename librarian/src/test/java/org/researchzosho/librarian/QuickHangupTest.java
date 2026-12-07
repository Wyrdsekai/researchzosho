package org.researchzosho.librarian;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.tools.PageCheck;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A quick answer and a draft check that a program asks for over HTTP, and over MCP over HTTP, stop when that program closes the connection
 * (2026-12-05): while the call works, the library writes a blank to the answer every couple of seconds, and a write that fails is the
 * call's stop. The ticks that write the blanks are the test's own (no clock writes one), so each test says when a blank is due; the
 * caller is the JDK's HTTP client, which hangs up by closing the answer it reads. The pins first were written and green before the
 * change: a call that answers before its first blank, one that is refused, and the routes beside them answer with their status, their
 * Content-Length and their bytes as they did.
 */
class QuickHangupTest {
    static final ObjectMapper M = new ObjectMapper();
    private String homeWas;
    @TempDir Path tmp;
    LibraryStore store;
    LibrarianDaemon daemon;
    String base, token;
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final QuickAnswerTest.Timers timers = new QuickAnswerTest.Timers();
    final QuickAnswerTest.Searches search = new QuickAnswerTest.Searches();
    /** Released when a search of the call has run: the question's own search starts beside the proposal, on a thread of its own. */
    final Semaphore searched = new Semaphore(0);
    final QuickAnswer.Search searching = q -> { try { return search.search(q); } finally { searched.release(); } };
    final AtomicLong clock = new AtomicLong(1_000);
    final List<String> fetched = new CopyOnWriteArrayList<>();
    final QuickAnswer.Reader reader = url -> { fetched.add(url); return QuickAnswerTest.pages().read(url); };
    /** The question's own check: none by default; a test makes it a question about harming oneself, or holds it. */
    volatile Function<String, ContentOffer.Harm> harm = q -> ContentOffer.Harm.NONE;
    /** Set by a test: the call's clock fails at its next reading, a fault in the middle of the work. */
    final AtomicBoolean clockFails = new AtomicBoolean();

    /** The blanks' ticks, the test's own. */
    final Ticks ticks = new Ticks();
    final Logged logged = new Logged();
    private Hangup.Ticks ticksWas;

    /** Calls under way at the step a test holds (the proposal, or the judge), and let go on when the test says. */
    final Semaphore arrived = new Semaphore(0);
    final CountDownLatch go = new CountDownLatch(1);
    final Runnable held = () -> { arrived.release(); try { go.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } };

    @BeforeEach void start() throws Exception {
        homeWas = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        Files.createDirectories(tmp.resolve("home"));
        QuietHome.quiet(tmp.resolve("home"));
        Config.invalidate();
        ticksWas = Hangup.TICKS;
        Hangup.TICKS = ticks;
        logged.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logged);
        store = new LibraryStore(tmp.resolve("lib"));
        store.init();
        Patrons.setDefault(store, Patrons.Level.read);
        Patrons.set(store, "did:key:me", "Me", Patrons.Level.write);
        token = Patrons.issueToken(store, "did:key:me");
        ModelEntries.put("priced", "http://127.0.0.1:1", "stand-in", "3/15", null, null, null);
        model.answer = "The Brooklyn Bridge opened on May 24, 1883 [1].";
        model.verdict = (s, src) -> "supported";
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, searching, reader, page -> null, timers, clock(), new Semaphore(2), q2 -> harm.apply(q2));
        LibraryProtocol.VERIFY_PARTS = (e, l) -> new Verify.Parts(model, reader, page -> null, timers, clock(), new Semaphore(2));
        daemon = LibrarianDaemon.start(store, "127.0.0.1", 0, "http://127.0.0.1:1", "none", -1);
        base = "http://127.0.0.1:" + daemon.port();
    }

    @AfterEach void stop() {
        go.countDown();
        if (daemon != null) daemon.stop();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logged);
        Hangup.TICKS = ticksWas;
        LibraryProtocol.QUICK_PARTS = null; LibraryProtocol.VERIFY_PARTS = null;
        System.setProperty("user.home", homeWas); PageCheck.useGetter(null); Config.invalidate();
    }

    /** The call's clock: the test's own, a step a reading; it fails when a test says so. */
    LongSupplier clock() { return () -> { if (clockFails.get()) throw new IllegalStateException("the test's clock failed"); return clock.addAndGet(5); }; }

    static final String QUICK = "{\"question\":\"When was the Brooklyn Bridge opened?\",\"model\":\"priced\"}";
    static final String CHECK = "{\"text\":" + jsonString(QuickStopTest.DRAFT) + ",\"model\":\"priced\"}";
    static final String ANSWER = "The Brooklyn Bridge opened on May 24, 1883 [1].";

    static String jsonString(String s) { try { return M.writeValueAsString(s); } catch (Exception e) { throw new IllegalStateException(e); } }

    static String rpc(int id, String tool, String arguments) { return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}"; }

    HttpRequest.Builder to(String path, boolean signed) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        if (signed) b.header("Authorization", "Bearer " + token);
        return b;
    }

    HttpRequest posted(String path, String body) { return to(path, true).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(); }

    HttpResponse<byte[]> post(String path, String body, boolean signed) throws Exception {
        return client.send(to(path, signed).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    /** An answer as it was before the change: its status, a Content-Length of its body's length and no chunks, and its body the compact JSON of itself with nothing before or after it. */
    static JsonNode asBefore(HttpResponse<byte[]> r, int status) throws Exception {
        String text = new String(r.body(), StandardCharsets.UTF_8);
        assertEquals(status, r.statusCode(), text);
        assertEquals(String.valueOf(r.body().length), r.headers().firstValue("content-length").orElse("none"), "a Content-Length of the body's length: " + r.headers().map());
        assertFalse(r.headers().firstValue("transfer-encoding").isPresent(), "not sent in chunks: " + r.headers().map());
        assertEquals("application/json; charset=utf-8", r.headers().firstValue("content-type").orElse(""));
        JsonNode j = M.readTree(text);
        assertArrayEquals(M.writeValueAsBytes(j), r.body(), "the body is the compact JSON of itself, nothing before it or after it: [" + text + "]");
        return j;
    }

    // ---- what must not change: written and green before the change ----

    @Test
    void aQuickAnswerThatIsReadyAtOnceIsAnsweredAsBefore() throws Exception {
        JsonNode r = asBefore(post("/v1/quick", QUICK, true), 200);
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("answer").asText(), r.toString());
    }

    @Test
    void aDraftCheckThatIsReadyAtOnceIsAnsweredAsBefore() throws Exception {
        JsonNode r = asBefore(post("/v1/verify", CHECK, true), 200);
        assertEquals(1, r.path("shape").asInt(), r.toString());
        assertEquals("supported", r.path("claims").get(0).path("check").asText(), r.toString());
    }

    @Test
    void aRefusedCallIsAnsweredAsBeforeByteForByte() throws Exception {
        assertEquals("{\"error\":{\"code\":\"invalid_args\",\"message\":\"The argument 'question' is required.\"}}",
                new String(post("/v1/quick", "{\"question\":\"   \",\"model\":\"priced\"}", true).body(), StandardCharsets.UTF_8));
        asBefore(post("/v1/quick", "{\"question\":\"   \",\"model\":\"priced\"}", true), 400);
        assertEquals("{\"error\":{\"code\":\"invalid_args\",\"message\":\"sources is a number from 1 to 8 (the pages read; 5 when not given).\"}}",
                new String(post("/v1/quick", "{\"question\":\"When was the Brooklyn Bridge opened?\",\"model\":\"priced\",\"sources\":9}", true).body(), StandardCharsets.UTF_8));
        assertEquals("{\"error\":{\"code\":\"invalid_args\",\"message\":\"The argument 'text' is required.\"}}",
                new String(post("/v1/verify", "{\"text\":\" \"}", true).body(), StandardCharsets.UTF_8));
        asBefore(post("/v1/verify", "{\"text\":\" \"}", true), 400);
        JsonNode reader = asBefore(post("/v1/quick", QUICK, false), 403);
        assertEquals("forbidden", reader.path("error").path("code").asText(), reader.toString());
        asBefore(post("/v1/verify", CHECK, false), 403);
        JsonNode seconds = asBefore(post("/v1/quick", "{\"question\":\"When was the Brooklyn Bridge opened?\",\"model\":\"priced\",\"seconds\":301}", true), 400);
        assertTrue(seconds.path("error").path("message").asText().startsWith("seconds is a number from 5 to 300"), seconds.toString());
    }

    @Test
    void aQuestionThatNeedsThePersonsYesIsAnsweredAsBefore() throws Exception {
        harm = q -> ContentOffer.Harm.SURE;
        JsonNode r = asBefore(post("/v1/quick", QUICK, true), 422);
        assertEquals("confirm", r.path("error").path("code").asText(), r.toString());
        assertEquals(List.of(), search.asked, "nothing was searched");
    }

    @Test
    void overMcpOverHttpTheTwoToolsAndTheirRefusalsAreAnsweredAsBefore() throws Exception {
        JsonNode r = asBefore(post("/rpc", rpc(1, "library_quick", QUICK), true), 200);
        assertEquals("The Brooklyn Bridge opened on May 24, 1883 [1].", r.path("result").path("structuredContent").path("answer").asText(), r.toString());
        JsonNode v = asBefore(post("/rpc", rpc(2, "library_verify", CHECK), true), 200);
        assertEquals("supported", v.path("result").path("structuredContent").path("claims").get(0).path("check").asText(), v.toString());
        JsonNode bad = asBefore(post("/rpc", rpc(3, "library_quick", "{\"question\":\"\"}"), true), 200);
        assertEquals("invalid_args", bad.path("error").path("data").path("code").asText(), bad.toString());
        asBefore(post("/rpc", rpc(4, "library_verify", CHECK), false), 200);
    }

    @Test
    void theRoutesBesideThemAreAnsweredAsBefore() throws Exception {
        JsonNode status = asBefore(post("/v1/status", "{}", true), 200);
        assertEquals(store.identity().id(), status.path("library_id").asText(), status.toString());
        asBefore(client.send(to("/v1/status", true).GET().build(), HttpResponse.BodyHandlers.ofByteArray()), 200);
        asBefore(post("/v1/search", "{\"query\":\"bridge\"}", true), 200);
        asBefore(post("/rpc", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", true), 200);
        asBefore(post("/rpc", rpc(5, "library_status", "{}"), true), 200);
        asBefore(post("/v1/no_such_route", "{}", true), 404);
    }

    // ---- the stand-ins ----

    /** The blanks' timing, the test's own: each call's ticks are run by the test, never by a clock. */
    static final class Ticks implements Hangup.Ticks {
        /** One call's ticks: how often it asked for them, the tick itself, and whether the call took them away. */
        record One(long ms, BooleanSupplier blank, AtomicBoolean taken) {
            /** One blank due now: false when the call wants no more (its work ended, or its caller is gone). */
            boolean tick() { return !taken.get() && blank.getAsBoolean(); }
        }
        final List<One> all = new CopyOnWriteArrayList<>();
        /** Released when a call's work begins (it asks for ticks), and when it ends (it takes them away): each the handler thread's own signal. */
        final Semaphore begun = new Semaphore(0), ended = new Semaphore(0);
        @Override public Runnable every(long ms, BooleanSupplier tick) {
            One o = new One(ms, tick, new AtomicBoolean());
            all.add(o);
            begun.release();
            return () -> { if (o.taken.compareAndSet(false, true)) ended.release(); };
        }
        One begun() throws InterruptedException { assertTrue(begun.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the call's work began and asked for its ticks"); return all.get(all.size() - 1); }
        void ended() throws InterruptedException { assertTrue(ended.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the call's work ended and took its ticks away"); }
    }

    /**
     * Ticks until the call says it wants none, because a blank could not be written: the caller closed the connection. A blank written
     * just after the caller closed it can still go into the connection's buffer, and the one after it then fails; the bound is the
     * test's, never a measure of the program.
     */
    static void tickUntilGone(Ticks.One one) {
        long bound = System.nanoTime() + TimeUnit.SECONDS.toNanos(QuickAnswerTest.BOUND_SECONDS);
        while (one.tick()) { assertTrue(System.nanoTime() < bound, "a blank to a closed connection failed"); Thread.onSpinWait(); }
    }

    /** What the library logs: every line of its own; a latch for the line that says a caller hung up. */
    static final class Logged extends AppenderBase<ILoggingEvent> {
        final List<ILoggingEvent> lines = new CopyOnWriteArrayList<>();
        final Semaphore hungUp = new Semaphore(0), cut = new Semaphore(0);
        @Override protected void append(ILoggingEvent e) {
            if (!e.getLoggerName().startsWith("org.researchzosho")) return;
            lines.add(e);
            if (e.getLoggerName().equals(Hangup.class.getName())) { if (e.getLevel() == Level.INFO) hungUp.release(); else cut.release(); }
        }
        /** The lines of the call's own: Hangup's, and every warning or error. */
        List<String> own() {
            List<String> out = new ArrayList<>();
            for (ILoggingEvent e : lines) if (e.getLoggerName().equals(Hangup.class.getName()) || e.getLevel().isGreaterOrEqual(Level.WARN)) out.add(e.getLevel() + " " + e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : " [with a stack trace]"));
            return out;
        }
    }

    JsonNode lastLine() throws Exception { List<JsonNode> l = Spend.lines(store); return l.get(l.size() - 1); }

    /** The call sent, the answer to be read as it comes: its head comes with the first blank. */
    CompletableFuture<HttpResponse<InputStream>> send(String path, String body) { return client.sendAsync(posted(path, body), HttpResponse.BodyHandlers.ofInputStream()); }

    static HttpResponse<InputStream> head(CompletableFuture<HttpResponse<InputStream>> f) throws Exception { return f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); }

    /** The head that comes with the first blank: 200, in pieces, no length. */
    static void blankHead(HttpResponse<InputStream> r) {
        assertEquals(200, r.statusCode());
        assertFalse(r.headers().firstValue("content-length").isPresent(), "no Content-Length once a blank went out: " + r.headers().map());
        assertEquals("chunked", r.headers().firstValue("transfer-encoding").orElse(""), r.headers().map().toString());
        assertEquals("application/json; charset=utf-8", r.headers().firstValue("content-type").orElse(""));
        assertEquals("nosniff", r.headers().firstValue("x-content-type-options").orElse(""), "the head the daemon gives every answer");
    }

    /** Today's answer after the blanks: the body is blanks, then the compact JSON of the answer, nothing after it. */
    static JsonNode afterBlanks(String body, int blanks) throws Exception {
        assertEquals(" ".repeat(blanks), body.substring(0, blanks), "the blanks first: [" + body + "]");
        String json = body.substring(blanks);
        JsonNode j = M.readTree(body);
        assertEquals(new String(M.writeValueAsBytes(j), StandardCharsets.UTF_8), json, "then the answer as today's bytes, nothing after it");
        return j;
    }

    // ---- a call that takes longer than the first blank ----

    @Test
    void aSlowQuickAnswerIsTodaysAnswerAfterBlanksWithNoLength() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/v1/quick", QUICK);
        Ticks.One one = ticks.begun();
        assertEquals(Hangup.INTERVAL_MS, one.ms(), "a blank every two seconds");
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the answer is under way");
        assertFalse(f.isDone(), "nothing is sent before the first blank is due");
        assertTrue(one.tick());
        HttpResponse<InputStream> r = head(f);
        blankHead(r);
        InputStream in = r.body();
        assertEquals(' ', in.read(), "the blank reaches the caller as it is written");
        assertTrue(one.tick());
        go.countDown();
        JsonNode j = afterBlanks(" " + new String(in.readAllBytes(), StandardCharsets.UTF_8), 2);
        assertEquals(ANSWER, j.path("answer").asText(), j.toString());
        ticks.ended();
        assertFalse(one.tick(), "no blank after the work ended");
        assertEquals("answered", lastLine().path("status").asText());
        assertEquals(List.of(), logged.own(), "nothing said in the log");
    }

    @Test
    void aSlowDraftCheckIsTodaysAnswerAfterBlanks() throws Exception {
        model.beforeJudge = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/v1/verify", CHECK);
        Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the check is under way");
        assertTrue(one.tick());
        HttpResponse<InputStream> r = head(f);
        blankHead(r);
        go.countDown();
        JsonNode j = afterBlanks(new String(r.body().readAllBytes(), StandardCharsets.UTF_8), 1);
        assertEquals("supported", j.path("claims").get(0).path("check").asText(), j.toString());
        ticks.ended();
        assertEquals("checked", lastLine().path("status").asText());
    }

    // ---- the caller hangs up ----

    @Test
    void aQuickAnswerWhoseCallerHangsUpStopsThereWritesItsLineAndSaysSoInOneLine() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/v1/quick", QUICK);
        Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the answer is under way, its proposal asked");
        assertTrue(searched.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "and its own search, started beside the proposal, has run");
        int searches = search.asked.size(), prompts = model.prompts.size();
        assertEquals(1, searches, search.asked.toString());
        assertTrue(one.tick());
        InputStream in = head(f).body();
        assertEquals(' ', in.read());
        in.close();   // the program hangs up
        tickUntilGone(one);
        ticks.ended();   // the work ended with its proposal still held: by the stop
        assertTrue(logged.hungUp.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the handler said so in the log");
        go.countDown();   // the proposal comes back now: nothing is started from it
        JsonNode line = lastLine();
        assertEquals("answer", line.path("kind").asText(), line.toString());
        assertEquals("stopped", line.path("status").asText(), "its line says it was stopped: " + line);
        assertEquals(1000L * prompts, line.path("prompt").asLong(), "with what its calls spent: " + line);
        assertEquals(searches, search.asked.size(), "no search after the caller hung up: " + search.asked);
        assertEquals(prompts, model.prompts.size(), "no model call after the caller hung up");
        assertEquals(List.of(), fetched, "no page fetched after the caller hung up");
        assertEquals(List.of("INFO A quick answer was stopped because the program that asked for it closed the connection."), logged.own(), "one line, no warning, no stack trace");
        assertFalse(one.tick());
    }

    @Test
    void aDraftCheckWhoseCallerHangsUpStopsTheSameWay() throws Exception {
        model.beforeJudge = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/v1/verify", CHECK);
        Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the check is under way, its judge asked");
        int prompts = model.prompts.size();
        assertTrue(one.tick());
        head(f).body().close();
        tickUntilGone(one);
        ticks.ended();
        assertTrue(logged.hungUp.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        go.countDown();
        assertEquals("verify", lastLine().path("kind").asText());
        assertEquals("stopped", lastLine().path("status").asText());
        assertEquals(prompts, model.prompts.size(), "no model call after the caller hung up");
        assertEquals(List.of("INFO A draft check was stopped because the program that asked for it closed the connection."), logged.own());
    }

    /** Two calls at once: the one whose caller hangs up stops, and the other is answered. */
    @Test
    void twoCallsAtOnceOneHungUpTheOtherAnswered() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> first = send("/v1/quick", QUICK);
        Ticks.One a = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        CompletableFuture<HttpResponse<InputStream>> second = send("/v1/quick", "{\"question\":\"How long is the main span of the Brooklyn Bridge?\",\"model\":\"priced\"}");
        Ticks.One b = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertTrue(a.tick()); assertTrue(b.tick());
        head(first).body().close();
        InputStream other = head(second).body();
        tickUntilGone(a);
        ticks.ended();   // the first ended, its proposal still held
        assertTrue(b.tick(), "the other call's blanks go on");
        go.countDown();
        JsonNode j = afterBlanks(new String(other.readAllBytes(), StandardCharsets.UTF_8), 2);
        assertEquals(ANSWER, j.path("answer").asText(), j.toString());
        ticks.ended();
        List<String> states = new ArrayList<>();
        for (JsonNode l : Spend.lines(store)) if (l.path("kind").asText().equals("answer")) states.add(l.path("status").asText());
        assertEquals(Set.of("stopped", "answered"), Set.copyOf(states), states.toString());
        assertEquals(2, states.size(), states.toString());
    }

    // ---- what a client sees of a fault, and what is never sent ----

    @Test
    void aFaultAfterTheFirstBlankClosesTheConnectionWithoutAnAnswerAndIsLogged() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/v1/quick", QUICK);
        Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertTrue(one.tick());
        InputStream in = head(f).body();
        assertEquals(' ', in.read());
        clockFails.set(true);   // a fault in the work's own code, past every refusal
        go.countDown();
        assertThrows(IOException.class, in::readAllBytes, "the client sees a failed call: the answer it began never ends");
        assertTrue(logged.cut.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of("WARN A quick answer could not be finished after it had begun answering, so its connection was closed without an answer: The library could not answer: the test's clock failed"),
                logged.own(), "the fault in the sentence the 503 would have carried, and no stack trace");
        ticks.ended();
    }

    /** Over HTTP an error carries its status, which went out with the first blank: so no error object is ever sent under it. */
    @Test
    void noErrorObjectFollowsABlankOverTheRoutes() throws Exception {
        model.beforeJudge = held;
        CompletableFuture<HttpResponse<byte[]>> f = client.sendAsync(posted("/v1/verify", CHECK), HttpResponse.BodyHandlers.ofByteArray());
        Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertTrue(one.tick());
        clockFails.set(true);
        go.countDown();
        Throwable failed = assertThrows(Exception.class, () -> f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS)).getCause();
        assertTrue(failed instanceof IOException, "a failed call, never a 200 with an error in it: " + failed);
        ticks.ended();
    }

    // ---- what can refuse a call still refuses it with its own status ----

    /** The question's own check can take seconds: a call it refuses is answered with its status, however long it took, since no blank is due before the work begins. */
    @Test
    void aRefusalAfterALongCheckIsAnsweredWithItsOwnStatus() throws Exception {
        CountDownLatch checking = new CountDownLatch(1), answer = new CountDownLatch(1);
        harm = q -> { checking.countDown(); try { answer.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } return ContentOffer.Harm.SURE; };
        CompletableFuture<HttpResponse<byte[]>> f = client.sendAsync(posted("/v1/quick", QUICK), HttpResponse.BodyHandlers.ofByteArray());
        assertTrue(checking.await(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the question's own check is under way");
        assertEquals(List.of(), ticks.all, "no blank is due while the call can still be refused");
        answer.countDown();
        JsonNode r = asBefore(f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), 422);
        assertEquals("confirm", r.path("error").path("code").asText(), r.toString());
        assertEquals(List.of(), ticks.all, "nor after it");
        assertEquals(List.of(), logged.own());
    }

    /** A call whose work began and ended before its first blank was due is answered as before, and takes its ticks away. */
    @Test
    void aCallThatEndsBeforeItsFirstBlankIsAnsweredAsBeforeAndLeavesNothingBehind() throws Exception {
        asBefore(post("/v1/quick", QUICK, true), 200);
        asBefore(post("/v1/verify", CHECK, true), 200);
        asBefore(post("/rpc", rpc(1, "library_quick", QUICK), true), 200);
        assertEquals(3, ticks.all.size(), "each asked for its ticks when its work began");
        for (Ticks.One o : ticks.all) { assertTrue(o.taken().get(), "and took them away when it ended"); assertFalse(o.tick()); }
    }

    // ---- MCP over HTTP ----

    @Test
    void overMcpOverHttpASlowCallIsItsEnvelopeAfterBlanksAndAHungUpOneStops() throws Exception {
        model.beforeProposal = held;
        model.beforeJudge = held;
        CompletableFuture<HttpResponse<InputStream>> answered = send("/rpc", rpc(7, "library_quick", QUICK));
        Ticks.One a = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the quick answer is under way, its proposal asked");
        CompletableFuture<HttpResponse<InputStream>> hungUp = send("/rpc", rpc(8, "library_verify", CHECK));
        Ticks.One b = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the draft check is under way, its judge asked");
        assertTrue(a.tick()); assertTrue(b.tick());
        HttpResponse<InputStream> r = head(answered);
        blankHead(r);
        assertEquals(' ', r.body().read());
        head(hungUp).body().close();
        tickUntilGone(b);
        ticks.ended();
        assertTrue(logged.hungUp.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        go.countDown();
        JsonNode env = afterBlanks(" " + new String(r.body().readAllBytes(), StandardCharsets.UTF_8), 1);
        assertEquals(7, env.path("id").asInt(), env.toString());
        assertEquals(ANSWER, env.path("result").path("structuredContent").path("answer").asText(), env.toString());
        ticks.ended();
        assertEquals(List.of("INFO A draft check was stopped because the program that asked for it closed the connection."), logged.own());
    }

    /** The agents' MCP address (2026-12-05) is the same handler: a slow quick answer there is its envelope after blanks, as at /rpc. */
    @Test
    void atTheAgentsAddressASlowCallIsItsEnvelopeAfterBlanksAsAtRpc() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> answered = send(AgentTools.PATH, rpc(10, "library_quick", QUICK));
        Ticks.One a = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the quick answer is under way, its proposal asked");
        assertTrue(a.tick());
        HttpResponse<InputStream> r = head(answered);
        blankHead(r);
        assertEquals(' ', r.body().read());
        go.countDown();
        JsonNode env = afterBlanks(" " + new String(r.body().readAllBytes(), StandardCharsets.UTF_8), 1);
        assertEquals(10, env.path("id").asInt(), env.toString());
        assertEquals(ANSWER, env.path("result").path("structuredContent").path("answer").asText(), env.toString());
        ticks.ended();
        // a tool it does not offer is refused there at once, as any other answer: its Content-Length, no blanks
        JsonNode refused = asBefore(post(AgentTools.PATH, rpc(11, "library_status", "{}"), true), 200);
        assertEquals(-32003, refused.path("error").path("code").asInt(), refused.toString());
        assertEquals(List.of(), logged.own());
    }

    /** Over MCP an error is the JSON-RPC error object under 200, as every reply is: one that comes after blanks is that envelope after them. */
    @Test
    void overMcpOverHttpAFaultAfterBlanksIsTheErrorEnvelopeItAlwaysWas() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/rpc", rpc(9, "library_quick", QUICK));
        Ticks.One one = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertTrue(one.tick());
        HttpResponse<InputStream> r = head(f);
        clockFails.set(true);
        go.countDown();
        JsonNode env = afterBlanks(new String(r.body().readAllBytes(), StandardCharsets.UTF_8), 1);
        assertEquals("unavailable", env.path("error").path("data").path("code").asText(), env.toString());
        assertEquals("The library could not answer: the test's clock failed", env.path("error").path("message").asText(), env.toString());
        ticks.ended();
        assertEquals(List.of(), logged.own());
    }

    // ---- the terminal connected to this library from another computer ----

    /** The command line connected to this library, as on another computer: its token, its address. */
    void connected() throws Exception {
        Config.set("RESEARCHZOSHO_LIBRARY", base);
        Config.set(Remote.TOKEN, token);
        assertTrue(Remote.connected());
    }

    /**
     * {@code quick} connected to a library elsewhere reads the answer after its blanks, and Ctrl-C says at once that it stopped: what
     * stops the call there is the connection this process's end closes, which a test in one process cannot close; the scene on loopback
     * shows it.
     */
    @Test
    void connectedFromElsewhereTheCommandReadsTheAnswerAfterBlanksAndCtrlCSaysSoAtOnce() throws Exception {
        List<Thread> hooks = new CopyOnWriteArrayList<>();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        PrintStream errWas = Remote.Interruptible.ERR;
        Remote.Interruptible.ADD = hooks::add; Remote.Interruptible.REMOVE = hooks::remove;
        Remote.Interruptible.ERR = new PrintStream(said, true, StandardCharsets.UTF_8);
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            connected();
            model.beforeProposal = held;
            Future<String[]> f = other.submit(() -> QuickAnswerTest.cli("quick", QuickTurnTest.Q, "--model", "priced"));
            Ticks.One one = ticks.begun();
            assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the answer is under way at the library connected to");
            assertEquals(1, hooks.size(), "a hook for the process's end while the call runs");
            assertTrue(one.tick()); assertTrue(one.tick());
            hooks.get(0).run();   // what Ctrl-C runs
            assertEquals(Remote.Interruptible.STOPPED_FAR, said.toString(StandardCharsets.UTF_8).strip(), "said at once: there is nothing on this computer to wait for");
            go.countDown();   // in one process the connection stays open, so the answer comes, and is read after its blanks
            String[] r = f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS);
            assertEquals("0", r[0], r[2]);
            assertTrue(r[1].contains(ANSWER), "the answer for a person, read after the blanks: " + r[1]);
            assertEquals(List.of(), hooks, "the hook is taken away when the call has ended");
            String[] json = other.submit(() -> QuickAnswerTest.cli("quick", QuickTurnTest.Q, "--model", "priced", "--json")).get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS);
            assertEquals(ANSWER, M.readTree(json[1]).path("answer").asText(), json[1]);
            assertEquals("", said.toString(StandardCharsets.UTF_8).replace(Remote.Interruptible.STOPPED_FAR, "").strip(), "a call that ends by itself says nothing of a stop");
        } finally {
            go.countDown();
            other.shutdownNow();
            Remote.Interruptible.ADD = Remote.Interruptible::addHook; Remote.Interruptible.REMOVE = Remote.Interruptible::removeHook;
            Remote.Interruptible.ERR = errWas;
        }
    }

    /** {@code mcp} connected to a library elsewhere relays each answer as one line: the blanks before it are not part of the line. */
    @Test
    void theRelayOfMcpOverStdioGivesTheEnvelopeWithoutTheBlanks() throws Exception {
        connected();
        model.beforeProposal = held;
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Future<String> f = other.submit(() -> Remote.rpc(rpc(11, "library_quick", QUICK)));
            Ticks.One one = ticks.begun();
            assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
            assertTrue(one.tick());
            go.countDown();
            String line = f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS);
            JsonNode env = M.readTree(line);
            assertEquals(new String(M.writeValueAsBytes(env), StandardCharsets.UTF_8), line, "the envelope's own bytes, as the line was before");
            assertEquals(ANSWER, env.path("result").path("structuredContent").path("answer").asText(), line);
        } finally { go.countDown(); other.shutdownNow(); }
    }

    // ---- which calls, and the library's own timing ----

    @Test
    void onlyTheTwoCallsAreWatchedOnTheirRoutesAndAsTools() throws Exception {
        for (String route : LibrarianDaemon.v1Routes()) assertEquals(route.equals("quick") || route.equals("verify"), Hangup.ofRoute(route) != null, route);
        assertEquals("A quick answer", Hangup.ofRoute("quick"));
        assertEquals("A draft check", Hangup.ofRoute("verify"));
        assertEquals("A quick answer", Hangup.ofRpc(M.readTree(rpc(1, "library_quick", "{}"))));
        assertEquals("A draft check", Hangup.ofRpc(M.readTree(rpc(1, "library_verify", "{}"))));
        for (String other : List.of("library_research", "library_status", "library_ask", "library_quickly", "quick")) assertNull(Hangup.ofRpc(M.readTree(rpc(1, other, "{}"))), other);
        assertNull(Hangup.ofRpc(M.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"resources/read\",\"params\":{\"name\":\"library_quick\"}}")));
        assertNull(Hangup.ofRpc(M.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")));
    }

    /** The library's own timing: one shared thread, a daemon, for every call; a call's ticks leave nothing behind once taken away. */
    @Test
    void theLibrarysOwnTicksAreOneSharedDaemonThreadAndLeaveNothingBehind() {
        int before = Hangup.waiting();
        Runnable first = Hangup.scheduled(TimeUnit.HOURS.toMillis(1), () -> true), second = Hangup.scheduled(TimeUnit.HOURS.toMillis(1), () -> true);
        try {
            List<Thread> threads = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("hangup-blanks")).toList();
            assertEquals(1, threads.size(), "one thread for every call: " + threads);
            assertTrue(threads.get(0).isDaemon(), "a daemon: it never holds the program open");
            assertEquals(before + 2, Hangup.waiting());
        } finally { first.run(); second.run(); }
        assertEquals(before, Hangup.waiting(), "taken away, nothing of either is left waiting");
    }
}
