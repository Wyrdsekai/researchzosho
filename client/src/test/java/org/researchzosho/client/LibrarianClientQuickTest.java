package org.researchzosho.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The quick answer and the draft check in the Java client, against a stand-in on this machine's loopback that answers as the library does
 * (docs LIBRARY_PROTOCOL.md §6): at once with its length; after spaces, in pieces, with no length; cut off after it began; spaces alone; a
 * refusal with its status and its data. The client's own deadline and an interrupt each close the connection, which the stand-in sees as the
 * library does: its next write fails. Nothing here waits on the clock but the one deadline, a second long; each wait on another thread is on
 * that thread's own signal, bounded so that a broken client fails the test instead of hanging it.
 */
class LibrarianClientQuickTest {

    static final ObjectMapper M = new ObjectMapper();
    static final long BOUND_SECONDS = 20;

    interface Scene { void answer(HttpExchange x) throws IOException; }

    /** One request as the stand-in saw it: its route, its body, its bearer. */
    record Seen(String path, JsonNode body, String authorization) { }

    static HttpServer server;
    static ExecutorService threads;
    static final List<Seen> seen = new CopyOnWriteArrayList<>();
    static volatile Scene scene;

    @BeforeAll static void up() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        threads = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "stand-in"); t.setDaemon(true); return t; });
        server.setExecutor(threads);
        server.createContext("/", x -> {
            byte[] in = x.getRequestBody().readAllBytes();
            seen.add(new Seen(x.getRequestURI().getPath(), in.length == 0 ? M.createObjectNode() : M.readTree(in), x.getRequestHeaders().getFirst("Authorization")));
            scene.answer(x);
        });
        server.start();
    }

    @AfterAll static void down() { server.stop(0); threads.shutdownNow(); }

    @BeforeEach void clear() { seen.clear(); }

    static LibrarianClient client(String token) { return new LibrarianClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), token); }

    static final String QUICK = "{\"library_id\":\"lib_0\",\"library_name\":\"lib\",\"contract\":\"1.0\",\"shape\":1,\"question\":\"When was the Brooklyn Bridge opened?\","
            + "\"answer\":\"The Brooklyn Bridge opened on May 24, 1883 [1].\",\"claims\":[{\"text\":\"The Brooklyn Bridge opened on May 24, 1883 [1].\",\"sources\":[1],"
            + "\"check\":\"supported\",\"quote\":\"The Brooklyn Bridge opened on May 24, 1883\",\"quote_source\":1}],\"sources\":[{\"n\":1,\"url\":\"https://encyclopedia.example/brooklyn-bridge\",\"title\":\"Brooklyn Bridge\"}],"
            + "\"open\":[],\"checked\":{\"claims\":1,\"supported\":1,\"unsupported\":0,\"cannot_tell\":0,\"uncited\":0,\"not_checked\":0},"
            + "\"deeper\":{\"tool\":\"library_research\",\"arguments\":{\"question\":\"When was the Brooklyn Bridge opened?\"},\"said\":\"A research run reads many more sources and checks every figure.\"},"
            + "\"spent\":{\"usd\":0.0,\"searches\":1,\"pages\":8,\"model_calls\":4,\"tokens_in\":9000,\"tokens_out\":400},\"took_ms\":{\"total\":7000,\"search\":900,\"read\":2500,\"page_check\":800,\"write\":2000,\"check\":800}}";

    // ---- the ways the library answers ----

    /** The answer at once: its status, its length, its body. */
    static void whole(HttpExchange x, int status, String json, String... headers) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        for (int i = 0; i + 1 < headers.length; i += 2) x.getResponseHeaders().set(headers[i], headers[i + 1]);
        x.sendResponseHeaders(status, b.length);
        try (OutputStream o = x.getResponseBody()) { o.write(b); }
    }

    /** The head with the status 200 and no length, then {@code n} spaces, each sent by itself, as the library writes one every two seconds. */
    static OutputStream spaces(HttpExchange x, int n) throws IOException {
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.sendResponseHeaders(200, 0);
        OutputStream o = x.getResponseBody();
        for (int i = 0; i < n; i++) { o.write(' '); o.flush(); }
        return o;
    }

    /** Spaces until one cannot be written: the library's own way of learning that its caller has closed the connection. */
    static void untilGone(OutputStream o, CountDownLatch gone) {
        try { for (int i = 0; i < 1_000_000; i++) { o.write(' '); o.flush(); } }
        catch (IOException e) { gone.countDown(); }
    }

    static void await(CountDownLatch l, String what) throws InterruptedException { assertTrue(l.await(BOUND_SECONDS, TimeUnit.SECONDS), what); }

    // ---- what reaches the wire, and the answer ----

    @Test
    void theArgumentsReachTheWireAsGivenAndTheAnswerIsTheLibrarysJson() throws Exception {
        scene = x -> whole(x, 200, QUICK);
        LibrarianClient lib = client("a-token");
        JsonNode r = lib.quick("When was the Brooklyn Bridge opened?", 3, 30, " homebox ", List.of("self-harm"), "es-MX");
        assertEquals(M.readTree(QUICK), r);
        Seen s = seen.get(0);
        assertEquals("/v1/quick", s.path());
        assertEquals("Bearer a-token", s.authorization());
        assertEquals(M.readTree("{\"question\":\"When was the Brooklyn Bridge opened?\",\"sources\":3,\"seconds\":30,\"model\":\"homebox\",\"allow\":[\"self-harm\"],"
                + "\"locale\":\"es-MX\",\"patron\":{\"runtime\":\"java\"}}"), s.body());
        // left out: the library's own; 0 is "not given", as for research's ceilings
        lib.quick("When was the Brooklyn Bridge opened?");
        assertEquals(M.readTree("{\"question\":\"When was the Brooklyn Bridge opened?\",\"patron\":{\"runtime\":\"java\"}}"), seen.get(1).body());
        lib.quick("When was the Brooklyn Bridge opened?", 0, 0, "", List.of(), " ");
        assertEquals(seen.get(1).body(), seen.get(2).body());
        // a number out of range goes on as it was given: the library refuses it (LibrarianClientTest, against the real one)
        lib.quick("When was the Brooklyn Bridge opened?", 9, 4);
        assertEquals(9, seen.get(3).body().path("sources").asInt()); assertEquals(4, seen.get(3).body().path("seconds").asInt());
        lib.quick("When was the Brooklyn Bridge opened?", -1, -5);
        assertEquals(-1, seen.get(4).body().path("sources").asInt()); assertEquals(-5, seen.get(4).body().path("seconds").asInt());

        scene = x -> whole(x, 200, "{\"shape\":1,\"claims\":[],\"sources\":[],\"checked\":{\"claims\":0}}");
        JsonNode v = lib.verify("The bridge opened in 1883 [1]. It was painted green [2].", List.of("https://encyclopedia.example/brooklyn-bridge", Map.of("n", 2, "url", "https://paint.example/green")), 20, "homebox");
        assertEquals(1, v.path("shape").asInt());
        assertEquals("/v1/verify", seen.get(5).path());
        assertEquals(M.readTree("{\"text\":\"The bridge opened in 1883 [1]. It was painted green [2].\",\"sources\":[\"https://encyclopedia.example/brooklyn-bridge\",{\"n\":2,\"url\":\"https://paint.example/green\"}],"
                + "\"seconds\":20,\"model\":\"homebox\",\"patron\":{\"runtime\":\"java\"}}"), seen.get(5).body());
        lib.verify("The bridge opened in 1883 [1].\n\n[1] https://encyclopedia.example/brooklyn-bridge");
        assertEquals(M.readTree("{\"text\":\"The bridge opened in 1883 [1].\\n\\n[1] https://encyclopedia.example/brooklyn-bridge\",\"patron\":{\"runtime\":\"java\"}}"), seen.get(6).body());
        lib.verify("The bridge opened in 1883 [1].", List.of("https://encyclopedia.example/brooklyn-bridge"));
        assertEquals(1, seen.get(7).body().path("sources").size());
        assertFalse(seen.get(7).body().has("seconds"));
        client(null).quick("When was the Brooklyn Bridge opened?");
        assertNull(seen.get(8).authorization(), "no token, no bearer");
    }

    @Test
    void anAnswerThatComesAfterSpacesInPiecesWithNoLengthIsTheSameJson() throws Exception {
        String half = QUICK.substring(0, QUICK.length() / 2), rest = QUICK.substring(QUICK.length() / 2);
        scene = x -> {
            OutputStream o = spaces(x, 5);
            o.write(half.getBytes(StandardCharsets.UTF_8)); o.flush();
            o.write(rest.getBytes(StandardCharsets.UTF_8));
            o.close();
        };
        assertEquals(M.readTree(QUICK), client(null).quick("When was the Brooklyn Bridge opened?"));
        scene = x -> { OutputStream o = spaces(x, 3); o.write("{\"shape\":1,\"claims\":[]}".getBytes(StandardCharsets.UTF_8)); o.close(); };
        assertEquals(M.readTree("{\"shape\":1,\"claims\":[]}"), client(null).verify("A draft [1].", List.of("https://a.example/")));
    }

    // ---- a call that failed: the client's own error, never the JDK's words ----

    @Test
    void anAnswerCutOffAfterItBeganIsTheClientsOwnErrorWithTheStatusThatCame() throws Exception {
        // a fault in the library after its first space: the connection is closed with the answer half sent (§6)
        scene = x -> { OutputStream o = spaces(x, 2); o.write(QUICK.substring(0, 40).getBytes(StandardCharsets.UTF_8)); o.flush(); throw new IOException("the stand-in cuts the answer"); };
        LibraryException cut = assertThrows(LibraryException.class, () -> client(null).quick("When was the Brooklyn Bridge opened?"));
        assertEquals("unavailable", cut.code); assertEquals(200, cut.status);
        assertEquals("The library's answer broke off before it was complete: the call failed after it had begun. Ask again.", cut.getMessage());
        assertTrue(cut.getCause() instanceof IOException && cut.getCause().getMessage().contains("chunked"), "the JDK's words are kept as the cause, out of the sentence: " + cut.getCause());
        assertNull(cut.error, "the library sent no error");
        // with its length said and fewer bytes sent
        scene = x -> { x.sendResponseHeaders(200, QUICK.length()); OutputStream o = x.getResponseBody(); o.write(QUICK.substring(0, 40).getBytes(StandardCharsets.UTF_8)); o.flush(); throw new IOException("cut"); };
        LibraryException short1 = assertThrows(LibraryException.class, () -> client(null).verify("A draft [1].", List.of("https://a.example/")));
        assertEquals("unavailable", short1.code); assertEquals(200, short1.status); assertEquals(LibrarianClient.BROKE_OFF, short1.getMessage());
        // and closed before any answer came: no status
        scene = x -> { throw new IOException("closed before the head"); };
        LibraryException none = assertThrows(LibraryException.class, () -> client(null).quick("When was the Brooklyn Bridge opened?"));
        assertEquals("unavailable", none.code); assertEquals(0, none.status);
        assertTrue(none.getMessage().endsWith(" did not answer: nothing answers there, or the connection closed before an answer came."), none.getMessage());
    }

    @Test
    void spacesAloneAreAFailedCallAndSoIsAnEmptyAnswerToAnyCall() throws Exception {
        scene = x -> spaces(x, 4).close();   // through an account service, a fault can end the answer after its spaces with nothing more (§6)
        LibraryException blank = assertThrows(LibraryException.class, () -> client(null).quick("When was the Brooklyn Bridge opened?"));
        assertEquals("unavailable", blank.code); assertEquals(200, blank.status);
        assertEquals("The library sent no answer, only blanks: the call failed after it had begun. Ask again.", blank.getMessage());
        assertEquals("unavailable", assertThrows(LibraryException.class, () -> client(null).verify("A draft [1].", List.of("https://a.example/"))).code);
        // the same line reads every call's answer: an empty one was handed back as a missing node before
        scene = x -> whole(x, 200, "  ");
        assertEquals(LibrarianClient.BLANK, assertThrows(LibraryException.class, () -> client(null).status()).getMessage());
        scene = x -> whole(x, 200, "{\"library_id\":\"lib_0\",\"contract\":\"1.0\"}");
        assertEquals("lib_0", client(null).status().path("library_id").asText(), "an answer is read as before");
        scene = x -> whole(x, 502, "");
        LibraryException bad = assertThrows(LibraryException.class, () -> client(null).status());
        assertEquals("unavailable", bad.code); assertEquals(502, bad.status); assertEquals("HTTP 502", bad.getMessage(), "a refusal with no body, as before");
    }

    @Test
    void aRefusalComesWithItsCodeItsStatusAndItsData() throws Exception {
        scene = x -> whole(x, 429, "{\"error\":{\"code\":\"rate_limited\",\"message\":\"This account asked more often than the service allows. Ask again in 30 seconds.\",\"retry_after\":30}}", "Retry-After", "30");
        LibraryException limited = assertThrows(LibraryException.class, () -> client(null).quick("When was the Brooklyn Bridge opened?"));
        assertEquals("rate_limited", limited.code); assertEquals(429, limited.status);
        assertEquals(30, limited.error.path("retry_after").asInt()); assertTrue(limited.getMessage().endsWith("Ask again in 30 seconds."));
        // the free try's refusal: a model other than the service's own, with where to sign in
        scene = x -> whole(x, 403, "{\"error\":{\"code\":\"forbidden\",\"message\":\"Without an account the service's own model answers. Sign in at https://accounts.example/login to choose another.\",\"sign_in\":\"https://accounts.example/login\"}}");
        LibraryException free = assertThrows(LibraryException.class, () -> client(null).quick("When was the Brooklyn Bridge opened?", 0, 0, "another", null, null));
        assertEquals("forbidden", free.code); assertEquals(403, free.status); assertEquals("https://accounts.example/login", free.error.path("sign_in").asText());
        // the person's yes is asked for first, with the help to show them
        scene = x -> whole(x, 422, "{\"error\":{\"code\":\"confirm\",\"message\":\"If you are thinking about harming yourself, help is there.\",\"language\":\"en\",\"helplines\":[{\"countries\":[\"*\"],\"name\":\"A directory\",\"contact\":\"directory.example\",\"hours\":\"\",\"free\":true,\"url\":\"https://directory.example\",\"text\":\"Helplines in every country.\"}]}}");
        LibraryException yes = assertThrows(LibraryException.class, () -> client(null).quick("a question"));
        assertEquals("confirm", yes.code); assertEquals(422, yes.status); assertEquals(1, yes.error.path("helplines").size()); assertEquals("en", yes.error.path("language").asText());
        scene = x -> whole(x, 400, "{\"error\":{\"code\":\"invalid_args\",\"message\":\"text is empty: give the draft to check.\"}}");
        LibraryException empty = assertThrows(LibraryException.class, () -> client(null).verify(""));
        assertEquals("invalid_args", empty.code); assertEquals(400, empty.status); assertEquals("text is empty: give the draft to check.", empty.getMessage());
    }

    // ---- how long the client waits, and the stop ----

    @Test
    void atItsDeadlineTheClientClosesTheConnectionWhichTheLibrarySeesAndSaysSo() throws Exception {
        CountDownLatch begun = new CountDownLatch(1), raised = new CountDownLatch(1), gone = new CountDownLatch(1);
        scene = x -> {
            OutputStream o = spaces(x, 1);
            begun.countDown();
            try { raised.await(BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { return; }
            untilGone(o, gone);
        };
        LibrarianClient lib = client(null);
        lib.beyond = Duration.ZERO;   // the call's own second and nothing more: the one wait on the clock here
        LibraryException late = assertThrows(LibraryException.class, () -> lib.quick("When was the Brooklyn Bridge opened?", 0, 1));
        raised.countDown();
        assertEquals("unavailable", late.code); assertEquals(0, late.status);
        assertEquals("No answer came within 1 seconds (the call's 1 seconds and 0 more), so the connection was closed, which stops the call at the library.", late.getMessage());
        await(begun, "the instrument: the answer had begun with its first space");
        await(gone, "the library's next space found the connection closed");
        assertEquals("No answer came within 360 seconds (the 300 seconds a call may take at most and 60 more), so the connection was closed, which stops the call at the library.",
                LibrarianClient.waitedSaid(0, LibrarianClient.BEYOND), "with no seconds given, the most a call may ask for");
        assertEquals("No answer came within 90 seconds (the call's 30 seconds and 60 more), so the connection was closed, which stops the call at the library.",
                LibrarianClient.waitedSaid(30, LibrarianClient.BEYOND));
    }

    @Test
    void theClientsOwnTimeoutDoesNotCutTheseTwoCalls() throws Exception {
        LibrarianClient hasty = new LibrarianClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), null, "java", Duration.ofNanos(1));
        scene = x -> whole(x, 200, "{\"library_id\":\"lib_0\"}");
        LibraryException cutShort = assertThrows(LibraryException.class, hasty::status);
        assertEquals("unavailable", cutShort.code, "the instrument: an ordinary call is held to the client's timeout");
        scene = x -> { OutputStream o = spaces(x, 3); o.write(QUICK.getBytes(StandardCharsets.UTF_8)); o.close(); };
        assertEquals(M.readTree(QUICK), hasty.quick("When was the Brooklyn Bridge opened?"), "a quick answer is held to its own seconds instead");
        scene = x -> { OutputStream o = spaces(x, 3); o.write("{\"shape\":1}".getBytes(StandardCharsets.UTF_8)); o.close(); };
        assertEquals(1, hasty.verify("A draft [1].", List.of("https://a.example/")).path("shape").asInt());
    }

    @Test
    void interruptingTheWaitingThreadStopsTheCallAndClosesTheConnection() throws Exception {
        CountDownLatch begun = new CountDownLatch(1), raised = new CountDownLatch(1), gone = new CountDownLatch(1);
        scene = x -> {
            OutputStream o = spaces(x, 1);
            begun.countDown();
            try { raised.await(BOUND_SECONDS, TimeUnit.SECONDS); } catch (InterruptedException e) { return; }
            untilGone(o, gone);
        };
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread caller = new Thread(() -> {
            try { client(null).verify("The bridge opened in 1883 [1].", List.of("https://encyclopedia.example/brooklyn-bridge")); }
            catch (Throwable t) { thrown.set(t); stillInterrupted.set(Thread.currentThread().isInterrupted()); }
        }, "caller");
        caller.start();
        await(begun, "the answer had begun");
        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(BOUND_SECONDS));
        assertFalse(caller.isAlive(), "the call ended on the interrupt");
        raised.countDown();
        assertTrue(thrown.get() instanceof LibraryException, "the client's own error: " + thrown.get());
        LibraryException stopped = (LibraryException) thrown.get();
        assertEquals("stopped", stopped.code); assertEquals(0, stopped.status);
        assertEquals("Stopped: the connection was closed, which stops the call at the library.", stopped.getMessage());
        assertTrue(stillInterrupted.get(), "the thread's interrupt stays set");
        await(gone, "the library's next space found the connection closed");
    }

    // ---- nothing published changes shape ----

    /** The public members of the client as 0.8.6 published them (org.researchzosho:client), taken from that release's classes. */
    static final List<String> PUBLISHED = List.of(
            "public LibrarianClient(java.net.URI,java.lang.String)",
            "public LibrarianClient(java.net.URI,java.lang.String,java.lang.String,java.time.Duration)",
            "public com.fasterxml.jackson.databind.JsonNode ask(java.lang.String,int)",
            "public com.fasterxml.jackson.databind.JsonNode await(java.lang.String,java.time.Duration,java.time.Duration) throws java.lang.InterruptedException",
            "public com.fasterxml.jackson.databind.JsonNode changes(java.lang.String,int)",
            "public com.fasterxml.jackson.databind.JsonNode established(java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode frontier()",
            "public com.fasterxml.jackson.databind.JsonNode frontierAdd(java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode get(java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode get(java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode job(java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode jobs()",
            "public com.fasterxml.jackson.databind.JsonNode jobs(int,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode jobs(int,java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode map(java.lang.String,int,int)",
            "public com.fasterxml.jackson.databind.JsonNode perspectives(java.lang.String,int)",
            "public com.fasterxml.jackson.databind.JsonNode read(java.lang.String,int)",
            "public com.fasterxml.jackson.databind.JsonNode reports(java.lang.String,java.lang.String,java.lang.String,int,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode research(java.lang.String,java.lang.String,int)",
            "public com.fasterxml.jackson.databind.JsonNode research(java.lang.String,java.lang.String,int,int,java.util.List<java.lang.String>,java.lang.String,java.util.List<java.lang.String>)",
            "public com.fasterxml.jackson.databind.JsonNode research(java.lang.String,java.lang.String,int,int,java.util.List<java.lang.String>,java.lang.String,java.util.List<java.lang.String>,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode research(java.lang.String,java.lang.String,int,java.util.List<java.lang.String>)",
            "public com.fasterxml.jackson.databind.JsonNode research(java.lang.String,java.lang.String,int,java.util.List<java.lang.String>,java.lang.String,java.util.List<java.lang.String>)",
            "public com.fasterxml.jackson.databind.JsonNode resources(java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode runCrews()",
            "public com.fasterxml.jackson.databind.JsonNode search(java.lang.String,int,java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode search(java.lang.String,int,java.lang.String,java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode status()",
            "public com.fasterxml.jackson.databind.JsonNode subjects()",
            "public com.fasterxml.jackson.databind.JsonNode submit(java.lang.String,java.util.List<?>,java.lang.String,java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode submit(java.lang.String,java.util.List<?>,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode translate(java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode translate(java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode translate(java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode translate(java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,boolean)",
            "public com.fasterxml.jackson.databind.JsonNode translate(java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,boolean,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode translate(java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,java.lang.String,boolean,java.lang.String,java.lang.String)",
            "public java.lang.String resource(java.lang.String)",
            "public java.util.List<com.fasterxml.jackson.databind.JsonNode> searchAll(java.lang.String,java.lang.String)",
            "public static final java.lang.String CONTRACT",
            "public LibraryException(java.lang.String,int,java.lang.String)",
            "public LibraryException(java.lang.String,int,java.lang.String,com.fasterxml.jackson.databind.JsonNode)",
            "public final com.fasterxml.jackson.databind.JsonNode error",
            "public final int status",
            "public final java.lang.String code");

    /**
     * The calls added since, and nothing else: the quick answer and the draft check (0.8.7), the research call that takes the caller's own key
     * (0.8.8), and after it the reading calls and the research call that take allow.
     */
    static final List<String> ADDED = List.of(
            "public com.fasterxml.jackson.databind.JsonNode quick(java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode quick(java.lang.String,int,int)",
            "public com.fasterxml.jackson.databind.JsonNode quick(java.lang.String,int,int,java.lang.String,java.util.List<java.lang.String>,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode verify(java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode verify(java.lang.String,java.util.List<?>)",
            "public com.fasterxml.jackson.databind.JsonNode verify(java.lang.String,java.util.List<?>,int,java.lang.String)",
            "public com.fasterxml.jackson.databind.JsonNode research(java.lang.String,java.lang.String,int,int,java.util.List<java.lang.String>,java.lang.String,java.util.List<java.lang.String>,java.lang.String,java.lang.String)",
            // 2026-12-15: allow on the reading calls and on research, for what a run that let something in filed (held back from a call without it)
            "public com.fasterxml.jackson.databind.JsonNode get(java.lang.String,java.lang.String,java.util.List<java.lang.String>)",
            "public com.fasterxml.jackson.databind.JsonNode read(java.lang.String,int,java.util.List<java.lang.String>)",
            "public com.fasterxml.jackson.databind.JsonNode research(java.lang.String,java.lang.String,int,int,java.util.List<java.lang.String>,java.lang.String,java.util.List<java.lang.String>,java.lang.String,java.lang.String,java.util.List<java.lang.String>)");

    static List<String> members(Class<?> c) {
        List<String> out = new ArrayList<>();
        for (Constructor<?> k : c.getConstructors()) out.add(k.toGenericString().replace(c.getName(), c.getSimpleName()));
        for (Method m : c.getDeclaredMethods()) if (Modifier.isPublic(m.getModifiers())) out.add(m.toGenericString().replace(c.getName() + ".", ""));
        for (Field f : c.getDeclaredFields()) if (Modifier.isPublic(f.getModifiers())) out.add(f.toGenericString().replace(c.getName() + ".", ""));
        return out;
    }

    @Test
    void everythingTheClientPublishedIsThereAsItWasAndOnlyTheTwoCallsAreAdded() {
        List<String> now = new ArrayList<>(members(LibrarianClient.class));
        now.addAll(members(LibraryException.class));
        List<String> missing = new ArrayList<>(PUBLISHED);
        missing.removeAll(now);
        assertEquals(List.of(), missing, "published members that changed or went");
        List<String> added = new ArrayList<>(now);
        added.removeAll(PUBLISHED);
        assertEquals(new TreeSet<>(ADDED), new TreeSet<>(added));
        assertTrue(Modifier.isFinal(LibrarianClient.class.getModifiers()) && Modifier.isFinal(LibraryException.class.getModifiers()));
        assertEquals("1.0", LibrarianClient.CONTRACT);
    }
}
