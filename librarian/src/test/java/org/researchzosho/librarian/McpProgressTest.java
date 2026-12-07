package org.researchzosho.librarian;

import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.mcp.McpServer;
import org.researchzosho.mcp.Modern;
import org.researchzosho.tools.PageCheck;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Progress and cancel over MCP for the two calls an agent waits on (2026-12-05). A call that carries a progress token, from a client that
 * accepts an event stream, is answered as one: a progress event as each stage begins (rising, with the number of stages and a few plain
 * words), a comment where a JSON answer has its blank, then the response, which ends the stream. Nothing goes out before the work has
 * begun: a refusal keeps its status and its JSON body, and a call without a token, or from a client that does not accept a stream, is
 * answered as before. A caller that hangs up stops the call; a fault after the stream began closes it with no response. A client of a
 * revision before 2026-07-28 cancels with a message of its own: from the same caller it stops the call, which is answered with nothing,
 * and from anyone else, or for an id not under way, it does nothing. Over stdio the stages are lines before the answer, and a cancel
 * message stops a call that works on a worker while the reader goes on. The ticks are the test's own and nothing sleeps.
 */
class McpProgressTest {
    static final ObjectMapper M = new ObjectMapper();
    private String homeWas;
    @TempDir Path tmp;
    LibraryStore store;
    LibrarianDaemon daemon;
    String base, token, otherToken;
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final QuickAnswerTest.Model model = new QuickAnswerTest.Model();
    final AtomicLong clock = new AtomicLong(1_000);
    final AtomicBoolean clockFails = new AtomicBoolean();
    final QuickHangupTest.Ticks ticks = new QuickHangupTest.Ticks();
    final QuickHangupTest.Logged logged = new QuickHangupTest.Logged();
    private Hangup.Ticks ticksWas;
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
        store = new LibraryStore(tmp.resolve("home").resolve("researchzosho-library"));   // the library stdio opens, too: the one in this home
        store.init();
        Patrons.setDefault(store, Patrons.Level.read);
        Patrons.set(store, "did:key:me", "Me", Patrons.Level.write);
        Patrons.set(store, "did:key:other", "Another", Patrons.Level.write);
        token = Patrons.issueToken(store, "did:key:me");
        otherToken = Patrons.issueToken(store, "did:key:other");
        ModelEntries.put("priced", "http://127.0.0.1:1", "stand-in", "3/15", null, null, null);
        model.answer = QuickHangupTest.ANSWER;
        model.verdict = (s, src) -> "supported";
        LibraryProtocol.QUICK_PARTS = (e, q, l) -> new QuickAnswer.Parts(model, new QuickAnswerTest.Searches(), QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), clock(), new Semaphore(2), q2 -> ContentOffer.Harm.NONE);
        LibraryProtocol.VERIFY_PARTS = (e, l) -> new Verify.Parts(model, QuickAnswerTest.pages(), page -> null, new QuickAnswerTest.Timers(), clock(), new Semaphore(2));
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

    LongSupplier clock() { return () -> { if (clockFails.get()) throw new IllegalStateException("the test's clock failed"); return clock.addAndGet(5); }; }

    /** A call of a tool: of the revision of 2026-07-28 ({@code modern}) or of an earlier one, with a progress token or none. */
    static String call(Object id, String tool, String args, Object progress, boolean modern) throws Exception {
        ObjectNode r = M.createObjectNode();
        r.put("jsonrpc", "2.0"); r.set("id", M.valueToTree(id)); r.put("method", "tools/call");
        ObjectNode p = r.putObject("params");
        p.put("name", tool); p.set("arguments", M.readTree(args));
        if (progress != null || modern) {
            ObjectNode meta = p.putObject("_meta");
            if (progress != null) meta.set("progressToken", M.valueToTree(progress));
            if (modern) { meta.put(Modern.PROTOCOL, Modern.VERSION); meta.putObject(Modern.CLIENT_CAPABILITIES); }
        }
        return M.writeValueAsString(r);
    }

    HttpRequest request(String path, String body, String bearer, String accept) throws Exception {
        JsonNode j = M.readTree(body);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json");
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if (accept != null) b.header("Accept", accept);
        if (j.path("params").path("_meta").has(Modern.PROTOCOL)) {
            b.header(Modern.HEADER_VERSION, Modern.VERSION).header(Modern.HEADER_METHOD, j.path("method").asText());
            if (j.path("method").asText().equals("tools/call")) b.header(Modern.HEADER_NAME, j.path("params").path("name").asText());
        }
        return b.POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    static final String BOTH = "application/json, text/event-stream";
    /** The two calls over stdio, where the caller names itself: the writer this library lists. */
    static final String AS_ME_QUICK = QuickHangupTest.QUICK.replace("}", ",\"patron\":{\"did\":\"did:key:me\",\"name\":\"Me\"}}"),
            AS_ME_CHECK = QuickHangupTest.CHECK.substring(0, QuickHangupTest.CHECK.length() - 1) + ",\"patron\":{\"did\":\"did:key:me\",\"name\":\"Me\"}}";

    CompletableFuture<HttpResponse<InputStream>> send(String path, String body, String bearer, String accept) throws Exception {
        return client.sendAsync(request(path, body, bearer, accept), HttpResponse.BodyHandlers.ofInputStream());
    }

    /** One block of the stream (an event, or a comment), up to the blank line that ends it; null when the stream has ended. */
    static String block(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c, last = -1;
        while ((c = in.read()) != -1) {
            if (c == '\n' && last == '\n') return b.toString(StandardCharsets.UTF_8).stripTrailing();
            b.write(c); last = c;
        }
        return b.size() == 0 ? null : b.toString(StandardCharsets.UTF_8);
    }

    /** The message an event carries. */
    static JsonNode data(String block) throws Exception {
        assertTrue(block.startsWith("event: message\ndata: "), "an event of the stream: [" + block + "]");
        return M.readTree(block.substring("event: message\ndata: ".length()));
    }

    static void streamHead(HttpResponse<InputStream> r) {
        assertEquals(200, r.statusCode());
        assertEquals("text/event-stream", r.headers().firstValue("content-type").orElse(""), r.headers().map().toString());
        assertEquals("no", r.headers().firstValue("x-accel-buffering").orElse(""), "the header against buffering");
        assertFalse(r.headers().firstValue("content-length").isPresent());
    }

    // ---- P3: the stream ----

    @Test
    void aCallWithAProgressTokenIsAnsweredAsAStreamOfItsStagesThenItsResponse() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/mcp", call(7, "library_quick", QuickHangupTest.QUICK, "p-1", true), token, BOTH);
        QuickHangupTest.Ticks.One t = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the call works, held at its proposal");
        HttpResponse<InputStream> r = QuickHangupTest.head(f);
        streamHead(r);
        InputStream in = r.body();
        JsonNode first = data(block(in));   // the first stage reached the caller while the call is still held: written as it came
        assertEquals("notifications/progress", first.path("method").asText());
        assertEquals("p-1", first.path("params").path("progressToken").asText());
        assertEquals(0, first.path("params").path("progress").asInt());
        assertEquals(5, first.path("params").path("total").asInt());
        assertEquals("Searching the web", first.path("params").path("message").asText());
        assertTrue(t.tick());
        assertEquals(":", block(in), "a comment where a JSON answer has its blank");
        go.countDown();
        List<JsonNode> events = new ArrayList<>();
        for (String b; (b = block(in)) != null; ) if (!b.equals(":")) events.add(data(b));
        JsonNode response = events.remove(events.size() - 1);
        assertEquals(7, response.path("id").asInt(), response.toString());
        assertEquals(QuickHangupTest.ANSWER, response.path("result").path("structuredContent").path("answer").asText());
        assertEquals("complete", response.path("result").path("resultType").asText());
        List<String> messages = new ArrayList<>(List.of("Searching the web"));
        int last = 0;
        for (JsonNode e : events) {
            assertEquals("notifications/progress", e.path("method").asText());
            assertTrue(e.path("params").path("progress").asInt() > last, "rising: " + events);
            last = e.path("params").path("progress").asInt();
            assertEquals(5, e.path("params").path("total").asInt());
            messages.add(e.path("params").path("message").asText());
        }
        assertEquals(List.of("Searching the web", "Reading the pages", "Checking the pages", "Writing the answer", "Checking each statement against its page"), messages);
        ticks.ended();
        assertEquals(List.of(), logged.own());
    }

    @Test
    void aDraftCheckOfAnEarlierRevisionsClientStreamsItsThreeStagesToo() throws Exception {
        HttpResponse<InputStream> r = QuickHangupTest.head(send("/rpc", call("v", "library_verify", QuickHangupTest.CHECK, 42, false), token, BOTH));
        streamHead(r);
        List<JsonNode> events = new ArrayList<>();
        for (String b; (b = block(r.body())) != null; ) if (!b.equals(":")) events.add(data(b));
        JsonNode response = events.remove(events.size() - 1);
        assertEquals("v", response.path("id").asText());
        assertEquals("supported", response.path("result").path("structuredContent").path("claims").get(0).path("check").asText());
        assertFalse(response.path("result").has("resultType"), "an earlier revision's result, in its shape");
        assertEquals(3, events.size(), events.toString());
        for (int i = 0; i < 3; i++) { assertEquals(i, events.get(i).path("params").path("progress").asInt()); assertEquals(3, events.get(i).path("params").path("total").asInt()); assertEquals(42, events.get(i).path("params").path("progressToken").asInt()); }
        assertEquals("Reading the pages the draft cites", events.get(0).path("params").path("message").asText());
        ticks.ended();
    }

    @Test
    void withoutATokenOrWithoutAcceptingAStreamOrRefusedTheCallIsAnsweredAsBefore() throws Exception {
        // a token, but a client that takes JSON alone; a stream accepted, but no token: as 42336799 answers, the answer whole with its length
        JsonNode a = QuickHangupTest.asBefore(client.send(request("/mcp", call(1, "library_quick", QuickHangupTest.QUICK, "p", true), token, "application/json"), HttpResponse.BodyHandlers.ofByteArray()), 200);
        assertEquals(QuickHangupTest.ANSWER, a.path("result").path("structuredContent").path("answer").asText());
        JsonNode b = QuickHangupTest.asBefore(client.send(request("/rpc", call(2, "library_quick", QuickHangupTest.QUICK, null, false), token, BOTH), HttpResponse.BodyHandlers.ofByteArray()), 200);
        assertEquals(QuickHangupTest.ANSWER, b.path("result").path("structuredContent").path("answer").asText());
        // refused before its work began: its status and its JSON body, though it asked for a stream
        JsonNode bad = QuickHangupTest.asBefore(client.send(request("/mcp", call(3, "library_quick", "{\"question\":\"\"}", "p", true), token, BOTH), HttpResponse.BodyHandlers.ofByteArray()), 200);
        assertEquals("invalid_args", bad.path("error").path("data").path("code").asText(), bad.toString());
        JsonNode malformed = QuickHangupTest.asBefore(client.send(request("/mcp", call(4, "library_quick", QuickHangupTest.QUICK, "p", true).replace(Modern.CLIENT_CAPABILITIES, "x-not-it"), token, BOTH), HttpResponse.BodyHandlers.ofByteArray()), 400);
        assertEquals(-32602, malformed.path("error").path("code").asInt());
    }

    @Test
    void aCallerThatHangsUpOnTheStreamStopsTheCall() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/mcp", call(8, "library_quick", QuickHangupTest.QUICK, "p-2", true), token, BOTH);
        QuickHangupTest.Ticks.One t = ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        HttpResponse<InputStream> r = QuickHangupTest.head(f);
        data(block(r.body()));
        r.body().close();   // the client hangs up: under the revision of 2026-07-28 that is the cancel
        QuickHangupTest.tickUntilGone(t);
        go.countDown();
        ticks.ended();
        assertTrue(logged.hungUp.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of("INFO A quick answer was stopped because the program that asked for it closed the connection."), logged.own());
    }

    /** Over MCP a fault in the work is its JSON-RPC error under 200, as every reply is: on a stream that envelope is the last event, as it came after blanks. */
    @Test
    void aFaultAfterTheStreamBeganIsTheErrorEnvelopeAsItsLastEvent() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/mcp", call(9, "library_quick", QuickHangupTest.QUICK, "p-3", true), token, BOTH);
        ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        HttpResponse<InputStream> r = QuickHangupTest.head(f);
        data(block(r.body()));
        clockFails.set(true);
        go.countDown();
        List<JsonNode> rest = new ArrayList<>();
        for (String b; (b = block(r.body())) != null; ) if (!b.equals(":")) rest.add(data(b));
        JsonNode last = rest.get(rest.size() - 1);
        assertEquals(9, last.path("id").asInt(), rest.toString());
        assertEquals("unavailable", last.path("error").path("data").path("code").asText(), last.toString());
        assertEquals("The library could not answer: the test's clock failed", last.path("error").path("message").asText());
        for (JsonNode e : rest.subList(0, rest.size() - 1)) assertEquals("notifications/progress", e.path("method").asText(), "only stages before it: " + rest);
        ticks.ended();
    }

    // ---- P4: a cancel message of an earlier revision ----

    @Test
    void aCancelFromTheSameCallerStopsItsCallAndOneFromAnyoneElseDoesNothing() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/rpc", call(11, "library_quick", QuickHangupTest.QUICK, null, false), token, "application/json");
        ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, Hangup.underWay());
        String cancel11 = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":11,\"reason\":\"the person moved on\"}}";
        for (String[] other : new String[][]{{"/rpc", otherToken, cancel11}, {"/rpc", null, cancel11}, {"/rpc", token, cancel11.replace("11,", "12,")}, {"/rpc", token, cancel11.replace("11,", "\"11\",")}}) {
            HttpResponse<String> no = client.send(request(other[0], other[2], other[1], "application/json"), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, no.statusCode());
            assertEquals("", no.body(), "nothing says whether such a call is under way");
        }
        assertEquals(1, Hangup.underWay(), "another caller's cancel, or another id's, left the call as it is");
        HttpResponse<String> yes = client.send(request("/mcp", cancel11, token, "application/json"), HttpResponse.BodyHandlers.ofString());   // either address: the same caller
        assertEquals(202, yes.statusCode());
        go.countDown();
        ticks.ended();
        ExecutionException none = assertThrows(ExecutionException.class, () -> f.get(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS), "the cancelled call is answered with nothing");
        assertTrue(none.getCause() instanceof IOException, String.valueOf(none.getCause()));
        assertTrue(logged.hungUp.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        assertEquals(List.of("INFO A quick answer was stopped because the program that asked for it cancelled it."), logged.own());
        assertEquals(0, Hangup.underWay(), "the entry went when the call ended");
    }

    @Test
    void aCallNobodyCancelsIsAnsweredAndLeavesNothingBehindAndACancelUnderTheNewRevisionDoesNothing() throws Exception {
        model.beforeProposal = held;
        CompletableFuture<HttpResponse<InputStream>> f = send("/mcp", call(13, "library_quick", QuickHangupTest.QUICK, null, true), token, "application/json");
        ticks.begun();
        assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
        String cancel = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":13,\"_meta\":{\"" + Modern.PROTOCOL + "\":\"" + Modern.VERSION + "\",\"" + Modern.CLIENT_CAPABILITIES + "\":{}}}}";
        assertEquals(202, client.send(request("/mcp", cancel, token, BOTH), HttpResponse.BodyHandlers.ofString()).statusCode());
        go.countDown();
        JsonNode r = M.readTree(new String(QuickHangupTest.head(f).body().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(QuickHangupTest.ANSWER, r.path("result").path("structuredContent").path("answer").asText(), "under that revision the hang-up is the cancel, not a message");
        ticks.ended();
        assertEquals(0, Hangup.underWay());
    }

    /** Who may cancel whose call: a patron by its id, a caller with no account by the address the service vouched for, an anonymous one by its own address. */
    @Test
    void aCallerIsToldApartAsTheDaemonProvedIt() throws Exception {
        Path lib = tmp.resolve("lib");
        InetAddress a = InetAddress.getByName("198.51.100.1"), b = InetAddress.getByName("198.51.100.2");
        Vouching.Free one = new Vouching.Free(List.of("library_quick"), "https://zosho.example/login", "198.51.100.1"), two = new Vouching.Free(List.of("library_quick"), "https://zosho.example/login", "198.51.100.2");
        assertEquals(LibrarianDaemon.mcpCaller(lib, Patrons.Patron.ANONYMOUS, one, a), LibrarianDaemon.mcpCaller(lib, Patrons.Patron.ANONYMOUS, one, b), "the free door's address is the service's word, not the connection's");
        assertFalse(LibrarianDaemon.mcpCaller(lib, Patrons.Patron.ANONYMOUS, one, a).equals(LibrarianDaemon.mcpCaller(lib, Patrons.Patron.ANONYMOUS, two, a)), "two callers with no account, two addresses");
        Patrons.Patron me = new Patrons.Patron("did:key:me", "Me", "http"), other = new Patrons.Patron("did:key:other", "Another", "http");
        assertEquals(LibrarianDaemon.mcpCaller(lib, me, null, a), LibrarianDaemon.mcpCaller(lib, me, null, b), "a patron is its id, wherever it calls from");
        assertFalse(LibrarianDaemon.mcpCaller(lib, me, null, a).equals(LibrarianDaemon.mcpCaller(lib, other, null, a)));
        assertFalse(LibrarianDaemon.mcpCaller(lib, Patrons.Patron.ANONYMOUS, null, a).equals(LibrarianDaemon.mcpCaller(lib, Patrons.Patron.ANONYMOUS, null, b)), "an anonymous caller is its address");
        assertFalse(LibrarianDaemon.mcpCaller(lib, me, null, a).equals(LibrarianDaemon.mcpCaller(tmp.resolve("another-lib"), me, null, a)), "and each library its own");
    }

    // ---- stdio: progress as lines, a cancel message, the order of every other call ----

    @Test
    void overStdioTheStagesAreLinesBeforeTheAnswerAndACancelStopsACallWhileTheReaderGoesOn() throws Exception {
        model.beforeProposal = held;
        PipedOutputStream feed = new PipedOutputStream();
        PipedInputStream stdin = new PipedInputStream(feed, 1 << 16);
        PipedInputStream said = new PipedInputStream(1 << 20);
        PrintStream stdout = new PrintStream(new PipedOutputStream(said), true, StandardCharsets.UTF_8);
        InputStream wasIn = System.in;
        PrintStream wasOut = System.out;
        System.setIn(stdin);
        System.setOut(stdout);
        Thread server = new Thread(() -> { try { McpServer.serveStdio(n -> n.startsWith("library_")); } catch (Exception e) { throw new IllegalStateException(e); } }, "the test's stdio server");
        BufferedReader out = new BufferedReader(new InputStreamReader(said, StandardCharsets.UTF_8));
        try {
            server.start();
            PrintStream in = new PrintStream(feed, true, StandardCharsets.UTF_8);
            in.println(call(1, "library_quick", AS_ME_QUICK, "s-1", false));
            JsonNode stage = M.readTree(out.readLine());   // the first stage, a line before any answer, while the call is held on its worker
            assertEquals("notifications/progress", stage.path("method").asText());
            assertEquals("s-1", stage.path("params").path("progressToken").asText());
            assertTrue(arrived.tryAcquire(QuickAnswerTest.BOUND_SECONDS, TimeUnit.SECONDS));
            // the reader goes on while the call works: the cancel, then three requests, answered in their order
            in.println("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}");
            in.println("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{}}}");
            in.println("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}");
            in.println("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}");
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < 3; i++) order.add(M.readTree(out.readLine()).path("id").asInt());
            assertEquals(List.of(2, 3, 4), order, "every other request on the reading thread, in its order");
            go.countDown();   // the cancelled call goes on to its next stage, where its stop holds
            in.println(call(5, "library_verify", AS_ME_CHECK, null, false));   // a call nobody cancels: answered
            JsonNode five = null;
            for (String l; (l = out.readLine()) != null; ) { JsonNode j = M.readTree(l); if (j.path("id").asInt() == 5) { five = j; break; } assertFalse(j.has("id"), "no answer for the cancelled call: " + l); }
            assertEquals("supported", five.path("result").path("structuredContent").path("claims").get(0).path("check").asText(), String.valueOf(five));
            in.close();
            server.join(TimeUnit.SECONDS.toMillis(QuickAnswerTest.BOUND_SECONDS));
            assertFalse(server.isAlive(), "the server ends with its input, its calls answered or stopped");
            stdout.close();
            for (String l; (l = out.readLine()) != null; ) assertFalse(M.readTree(l).has("id") && M.readTree(l).path("id").asInt() == 1, "the cancelled call is never answered: " + l);
        } finally { System.setIn(wasIn); System.setOut(wasOut); go.countDown(); }
    }
}
