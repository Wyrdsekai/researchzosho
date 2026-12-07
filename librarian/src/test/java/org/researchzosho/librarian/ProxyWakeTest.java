package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An embeddings server that a model proxy starts on demand and stops after its idle time is said as asleep, is never started by a look,
 * and is woken by ONE request that waits until it is up, so that the proxy keeps it (2026-12-04). Found on a laptop whose library was set
 * up by `model install`: the proxy (llama-swap 255) counts the idle time from the last request it answered, the library's looks and
 * searches gave up before the server's cold start of 14 to 24 seconds ended, and the proxy stopped the server within a second or two of
 * each start: 87 starts in three days, 77 of them stopped within 3 seconds, and the status said "OFF … does not answer".
 *
 * <p>The proxy is a stand-in in this process that behaves as llama-swap 255 did there: /running and /v1/models answer at once and start
 * nothing; a request for the sleeping model (its embeddings call, or the proxy's way to it, /upstream/embed/…) starts it and is held until
 * the test says the start has ended; a model whose waking request was given up on is stopped at once, one whose request was answered
 * stays for its idle time on the stand-in's own clock. Nothing waits on real time.
 */
class ProxyWakeTest {

    static final ObjectMapper M = new ObjectMapper();
    static final String STARTING_NOTE = "Searched by words this time: search by meaning is starting.";
    static final Duration BOUND = Duration.ofSeconds(60);   // the most any wait here may take before the test fails

    final Function<String, String> realLoaded = ModelServer.loaded;
    final Supplier<String> realSetting = SearchByMeaning.setting;
    final LongSupplier realNow = ProxyWake.NOW;
    final boolean realLasting = ProxyWake.lasting;
    final Map<String, String> realContainers = ModelsAwake.CONTAINERS;
    final ExecutorService callers = Executors.newFixedThreadPool(2);
    String home;
    Swap swap;

    @BeforeEach void isolate(@TempDir Path tmp) {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        Helpers.forget(); ProxyWake.forget(); SearchByMeaning.settle(); SearchByMeaning.reprobe();
        ModelServer.loaded = ModelServer::runningAt;   // /running read over HTTP, from the stand-in
        ProxyWake.lasting = false;
    }

    @AfterEach void restore() {
        if (swap != null) { swap.finishStart(); ProxyWake.settle(BOUND); swap.close(); }
        callers.shutdownNow();
        SearchByMeaning.settle();
        ModelServer.loaded = realLoaded; SearchByMeaning.setting = realSetting; ProxyWake.NOW = realNow; ProxyWake.lasting = realLasting; ModelsAwake.CONTAINERS = realContainers;
        SearchByMeaning.reprobe(); ProxyWake.forget(); Helpers.forget();
        Config.provide(Map.of()); System.setProperty("user.home", home); Config.invalidate();
    }

    /** The library's embeddings address at the stand-in, as `model install` sets it at the model server. */
    void pointAt(Swap s) {
        swap = s;
        Config.provide(Map.of("RESEARCHZOSHO_EMBED", s.url()));
        SearchByMeaning.setting = s::url;
    }

    LibraryProtocol library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(new Finding("F-0001-a", "Harpsichords of Antwerp", List.of(), Finding.State.accepted, Finding.ClaimType.extraction, Finding.Confidence.high,
                "person", Instant.now().toString(), "2026-09-05", Finding.Volatility.stable, "", List.of(new Finding.Source("https://example.org/a", "n/a", "s")), List.of(), null,
                "The Ruckers family built harpsichords in Antwerp for two centuries.\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return new LibraryProtocol(store);
    }

    static ObjectNode search(LibraryProtocol p) throws Exception { return p.search(M.createObjectNode().put("query", "harpsichords Antwerp").put("k", 5)); }

    static SearchByMeaning.Standing lookNow() { SearchByMeaning.reprobe(); return SearchByMeaning.standingNow(BOUND); }

    @Test void aServerTheModelServerStoppedIsSaidAsleepAndNoLookStartsIt(@TempDir Path tmp) throws Exception {
        pointAt(new Swap(true));
        SearchByMeaning.Standing s = lookNow();
        assertEquals(SearchByMeaning.ASLEEP, s.state(), s.sentence());
        assertEquals("search by meaning: asleep — the model server at " + swap.url() + " is not running the embeddings server now, and the next search starts it (that search goes by words while it starts)", s.sentence());
        // a look's own call (the index's pass beside a person's use) asks nothing of it either
        assertNull(Embeddings.http(swap.url(), "embed", false).embed("ready"));
        assertNull(Embeddings.http(swap.url(), "embed", false).embedAll(List.of("a", "b")).get(0));
        assertEquals(0, swap.starts.get(), "no look started the server: " + swap.log);
        assertEquals(0, swap.asked.get(), "nothing but /running and /v1/models was asked: " + swap.log);

        // the status, the Help page and `helpers status` tell the same story; the wire says who stopped it, and no time it does not know
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ObjectNode st = new LibraryProtocol(store).status(M.createObjectNode());
        assertEquals("asleep", st.path("search_by_meaning").asText());
        assertEquals("model server", st.path("search_by_meaning_stopped_by").asText());
        assertFalse(st.has("search_by_meaning_idle_minutes") || st.has("search_by_meaning_since"), st.toString());
        String help = Help.state(store);
        assertTrue(help.contains("Search by meaning is asleep: the model server is not running the embeddings server now, and the next search starts it."), help);
        assertTrue(Help.state(store, Chrome.in("ja")).contains("モデルサーバーは今、埋め込みサーバーを動かしていません"));
        String helpers = HelpersCli.statusSaid();
        assertTrue(helpers.contains("\n  the embeddings server: at " + swap.url() + ", asleep: its model server is not running it now, and the next search starts it"), helpers);
        assertEquals(0, swap.starts.get(), swap.log.toString());
    }

    @Test void theIdleMinutesAreTheProxysOwnWhenItSaidThemOrTheInstallsWhenItWroteThem() throws Exception {
        long[] now = {1_800_000_000_000L};
        ProxyWake.NOW = () -> now[0];
        pointAt(new Swap(true));
        swap.saysTtl = true;
        swap.state = "ready";
        assertEquals("on", lookNow().state());
        assertEquals(0, swap.asked.get(), "a server the proxy runs is on by the proxy's word, and is not asked for a vector, which would count as a use: " + swap.log);
        swap.state = "asleep";
        assertEquals("on", lookNow().state(), "the proxy's word that it runs is taken for a few seconds");
        now[0] += ProxyWake.READY_MS;
        SearchByMeaning.Standing s = lookNow();
        assertTrue(s.sentence().contains("stopped the embeddings server after 5 idle minutes, and the next search starts it again"), s.sentence());
        assertEquals(5, s.rest().minutes());
        // this machine's own model server: the minutes its install wrote, read from its config, no proxy asked
        Path cfg = ModelServer.dir().resolve("config.yaml");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, "healthCheckTimeout: 600\nmodels:\n  \"chat\":\n    cmd: run.sh\n    ttl: 600\n  \"embed\":\n    cmd: run-embed.sh\n    checkEndpoint: /health\n    ttl: 300\n    aliases: [\"text-embedding\"]\n");
        assertEquals(5, ProxyWake.idleMinutes(ModelServer.URL, "embed"));
        assertEquals(0, ProxyWake.idleMinutes("http://127.0.0.1:1", "embed"), "another address: not known");
    }

    @Test void aSearchWakesItOnceGoesByWordsAndTheModelServerKeepsIt(@TempDir Path tmp) throws Exception {
        ProxyWake.lasting = true;   // the library's service
        pointAt(new Swap(true));
        LibraryProtocol p = library(tmp);
        assertEquals(SearchByMeaning.ASLEEP, lookNow().state());
        assertEquals(STARTING_NOTE, search(p).path("note").asText(), "the search that found it asleep went by words");
        assertTrue(swap.held.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS), "the wake's request is held by the proxy while the server starts");
        SearchByMeaning.settle();
        assertEquals(SearchByMeaning.STARTING, SearchByMeaning.standing().state(), "this process's status says starting at once, not asleep until its next look");
        for (int i = 0; i < 3; i++) assertEquals(STARTING_NOTE, search(p).path("note").asText());
        assertEquals(1, swap.starts.get(), swap.log.toString());
        assertEquals(1, swap.asked.get(), "one request woke it, and the searches meanwhile asked nothing, not even the model's name: " + swap.log);
        assertEquals(SearchByMeaning.STARTING, lookNow().state());
        assertEquals("starting", new LibraryProtocol(new LibraryStore(tmp.resolve("lib"))).status(M.createObjectNode()).path("search_by_meaning").asText());

        SearchByMeaning.settle();
        swap.finishStart();
        ProxyWake.settle(BOUND);
        assertEquals(List.of("start", "ready", "answered POST /v1/embeddings"), swap.log, "the wake's request was answered, none given up on");
        SearchByMeaning.Standing on = SearchByMeaning.standing();
        assertEquals("on", on.state(), "the look made when the wake ended says on: " + on.sentence());
        assertEquals("search by meaning: on (the model server at " + swap.url() + " runs the embeddings server)", on.sentence());

        assertEquals("", search(p).path("note").asText(), "the next search has its vector");
        assertEquals(1, swap.starts.get());
        assertTrue(swap.log.contains("answered POST /v1/embeddings") && swap.log.stream().filter(l -> l.equals("answered POST /v1/embeddings")).count() == 2, swap.log.toString());
        // kept for its idle time, counted from the last request answered
        swap.advance(299_000);
        assertEquals("ready", swap.state);
        swap.advance(1_000);
        assertEquals("asleep", swap.state);
        assertFalse(swap.log.contains("unloaded at once"), swap.log.toString());
    }

    @Test void aWakeThatFailsIsSaidWithItsReasonAndIsNotTriedAgainAtEachSearch(@TempDir Path tmp) throws Exception {
        ProxyWake.lasting = true;
        long[] now = {1_800_000_000_000L};
        ProxyWake.NOW = () -> now[0];
        pointAt(new Swap(true));
        swap.fails = true;
        LibraryProtocol p = library(tmp);
        assertEquals(STARTING_NOTE, search(p).path("note").asText());
        assertTrue(swap.held.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS));
        SearchByMeaning.settle();
        swap.finishStart();
        ProxyWake.settle(BOUND);
        SearchByMeaning.Standing s = lookNow();
        assertEquals("not answering", s.state(), s.sentence());
        assertTrue(s.sentence().startsWith("search by meaning: OFF — the embeddings server at " + swap.url() + " is configured but does not answer")
                && s.sentence().contains(" for a search and it did not come up: the model server answered 502: unable to start process: upstream command exited prematurely"), s.sentence());
        ObjectNode st = new LibraryProtocol(new LibraryStore(tmp.resolve("lib"))).status(M.createObjectNode());
        assertEquals("the model server answered 502: unable to start process: upstream command exited prematurely", st.path("search_by_meaning_why").asText(), st.toString());
        assertTrue(Help.state(new LibraryStore(tmp.resolve("lib"))).contains("and it did not come up (the model server answered 502"), Help.state(new LibraryStore(tmp.resolve("lib"))));
        assertTrue(HelpersCli.statusSaid().contains("did not come up: the model server answered 502"), HelpersCli.statusSaid());

        for (int i = 0; i < 3; i++) assertEquals("Searched by words this time: search by meaning did not answer.", search(p).path("note").asText());
        assertEquals(1, swap.starts.get(), "not tried again at each search: " + swap.log);
        assertEquals(1, swap.asked.get(), swap.log.toString());

        now[0] += ProxyWake.AGAIN_MS;   // a minute on: the next search tries again, and this time the server comes up
        swap.fails = false;
        assertEquals(STARTING_NOTE, search(p).path("note").asText());
        assertTrue(swap.held.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS));
        assertEquals(2, swap.starts.get(), swap.log.toString());
        SearchByMeaning.settle();
        swap.finishStart();
        ProxyWake.settle(BOUND);
        assertEquals("on", SearchByMeaning.standing().state());
        assertEquals("", ProxyWake.mark(ProxyWake.key(swap.url(), "embed")).outcome(), "the failure written down is over");
    }

    @Test void aCommandRunOnceWaitsForTheWakeAndThenAsks(@TempDir Path tmp) throws Exception {
        pointAt(new Swap(true));   // not lasting: a search from the command line, whose process ends after it
        LibraryProtocol p = library(tmp);
        Future<ObjectNode> r = callers.submit(() -> search(p));
        assertTrue(swap.held.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS), "the search waits on the one request that wakes the server");
        assertFalse(r.isDone());
        assertEquals(1, swap.asked.get(), "the model's name was not asked through the proxy's way to the model first: " + swap.log);
        swap.finishStart();
        assertEquals("", r.get(BOUND.toSeconds(), TimeUnit.SECONDS).path("note").asText(), "it got its vector once the server was up");
        assertEquals(1, swap.starts.get());
        assertFalse(swap.log.stream().anyMatch(l -> l.startsWith("given up")), swap.log.toString());
    }

    @Test void aServerThatIsNoModelProxyIsAskedAsBefore(@TempDir Path tmp) throws Exception {
        pointAt(new Swap(false));
        SearchByMeaning.Standing s = lookNow();
        assertEquals("on", s.state(), s.sentence());
        assertEquals("search by meaning: on (the embeddings server at " + swap.url() + " answers)", s.sentence());
        assertEquals(1, swap.runningAsked.get());
        assertEquals(1, swap.asked.get(), "the look asked it for a vector, as before");
        assertEquals("on", lookNow().state());
        ProxyWake.lasting = true;
        assertEquals("", search(library(tmp)).path("note").asText());
        assertEquals(1, swap.runningAsked.get(), "its /running answered as no proxy's: not asked again within the hour");
        assertTrue(swap.asked.get() >= 3, swap.log.toString());
    }

    @Test void aContainerOfThisMachineAndAHelpersMachinesAddressAreAskedNothing() throws Exception {
        pointAt(new Swap(true));
        ModelsAwake.CONTAINERS = Map.of(Embed.CONTAINER, swap.url());
        assertNull(ProxyWake.seen(swap.url(), "embed"), "a container the library puts to sleep itself keeps its own path");
        assertNull(ProxyWake.seen(swap.url() + "/embed", "embed"), "a helpers machine's front: a request there starts its container");
        assertEquals(0, swap.runningAsked.get() + swap.asked.get(), swap.log.toString());
    }

    /**
     * llama-swap 255 in this process, serving the model {@code embed} with an idle time of 300 seconds on its own clock; {@code proxy}
     * false: a server that is no proxy (its /running is 404, and it embeds at once).
     */
    static final class Swap implements AutoCloseable {
        final boolean proxy;
        final HttpServer server;
        final List<String> log = new CopyOnWriteArrayList<>();
        final AtomicInteger starts = new AtomicInteger(), asked = new AtomicInteger(), runningAsked = new AtomicInteger();
        /** Released once for each request held while the model starts. */
        final Semaphore held = new Semaphore(0);
        volatile String state = "asleep";   // asleep, starting, ready
        volatile boolean fails = false, saysTtl = false;
        volatile CountDownLatch start = new CountDownLatch(0);
        long clock = 0, lastAnswered = 0;
        static final long TTL_MS = 300_000;

        Swap(boolean proxy) throws IOException {
            this.proxy = proxy;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "stand-in-swap"); t.setDaemon(true); return t; }));
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        /** The model's start ends (as the proxy's health check passes, or fails). */
        void finishStart() { start.countDown(); }

        /** The stand-in's clock moves on: a model idle for its ttl since its last answered request is stopped. */
        synchronized void advance(long ms) {
            clock += ms;
            if (state.equals("ready") && clock - lastAnswered >= TTL_MS) { state = "asleep"; log.add("unloaded after its ttl"); }
        }

        private void handle(HttpExchange x) throws IOException {
            try (x) {
                String path = x.getRequestURI().getPath();
                x.getRequestBody().readAllBytes();
                if (path.equals("/running")) {
                    runningAsked.incrementAndGet();
                    if (!proxy) { x.sendResponseHeaders(404, -1); return; }
                    String s = state;
                    send(x, 200, s.equals("asleep") ? "{\"running\":[]}" : "{\"running\":[{\"model\":\"embed\",\"state\":\"" + s + "\"" + (saysTtl ? ",\"ttl\":300" : "") + "}]}");
                    return;
                }
                if (path.equals("/v1/models")) {
                    if (!proxy) { x.sendResponseHeaders(404, -1); return; }
                    send(x, 200, "{\"object\":\"list\",\"data\":[{\"id\":\"chat\",\"object\":\"model\",\"owned_by\":\"llama-swap\"},{\"id\":\"embed\",\"object\":\"model\",\"owned_by\":\"llama-swap\"}]}");
                    return;
                }
                boolean embeddings = path.equals("/v1/embeddings"), upstream = path.startsWith("/upstream/embed/");
                if (!embeddings && !upstream) { send(x, 404, "{\"error\":\"not found\"}"); return; }
                asked.incrementAndGet();
                String what = x.getRequestMethod() + " " + path;
                if (!proxy) { send(x, 200, VECTOR); return; }
                CountDownLatch waitFor = null;
                synchronized (this) {
                    if (state.equals("asleep")) { state = "starting"; start = new CountDownLatch(1); starts.incrementAndGet(); log.add("start"); }
                    if (state.equals("starting")) waitFor = start;
                }
                if (waitFor != null) {   // held until the start ends, as the proxy holds a request for a model it is starting
                    held.release();
                    try { if (!waitFor.await(60, TimeUnit.SECONDS)) { send(x, 504, "{\"error\":\"the test never ended the start\"}"); return; } }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    synchronized (this) {
                        if (fails && !state.equals("ready")) { state = "asleep"; log.add("start failed"); send(x, 502, "unable to start process: upstream command exited prematurely"); return; }
                        if (state.equals("starting")) { state = "ready"; log.add("ready"); }
                    }
                }
                // written down before the answer goes out: a client that has its answer finds it in the log, whatever thread runs first
                // (written after it, a test that read the log the moment its request returned found the line missing, once in two runs)
                long before;
                synchronized (this) { before = lastAnswered; lastAnswered = clock; log.add("answered " + what); }
                try { send(x, 200, upstream ? "{\"model_id\":\"stand-in-embedder\"}" : VECTOR); }
                catch (IOException gone) {   // the client had given up: not an answer after all
                    synchronized (this) {
                        lastAnswered = before; log.remove(log.lastIndexOf("answered " + what));
                        if (clock - lastAnswered >= TTL_MS) { state = "asleep"; log.add("given up on " + what); log.add("unloaded at once"); }
                    }
                }
            }
        }

        static final String VECTOR = "{\"object\":\"list\",\"model\":\"embed\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[0.6,0.8,0.0]},{\"object\":\"embedding\",\"index\":1,\"embedding\":[0.0,0.6,0.8]}]}";

        private static void send(HttpExchange x, int code, String body) throws IOException {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(code, b.length);
            try (OutputStream o = x.getResponseBody()) { o.write(b); }
        }

        @Override public void close() { start.countDown(); server.stop(0); }
    }
}
