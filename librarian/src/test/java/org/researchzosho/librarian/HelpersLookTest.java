package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.librarian.Helpers.Helper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A look at a helper the helpers machine serves (a status, a plan, the library's once-a-minute look at its embeddings server) is no use
 * of it and starts nothing (2026-12-04): until then the front wrote a use for every request and started a stopped container for any of
 * them, so a library whose status was asked every minute kept the container from ever sleeping, and a look at a sleeping one started it,
 * gave up after ten seconds and said "OFF" meanwhile. Real work (a search's vector, a score) starts it and waits, as before; a request of
 * a library from before is served as before. Docker is the suite's stand-in ({@link Searx#runner}) and each container a stand-in
 * embeddings server, as in {@link HelpersWakeTest}; nothing of the machine the suite runs on is asked, started or stopped.
 */
class HelpersLookTest {
    static final ObjectMapper M = new ObjectMapper();
    static final String SECRET = "words only we know";
    final Searx.Runner realDocker = Searx.runner;
    final List<HttpServer> servers = new ArrayList<>();
    final List<AutoCloseable> closing = new ArrayList<>();
    final HttpClient client = HttpClient.newHttpClient();
    final Map<String, Container> docker = new ConcurrentHashMap<>();
    final List<String> ran = new CopyOnWriteArrayList<>();
    String home;

    @BeforeEach void isolate(@TempDir Path tmp) {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        Helpers.forget(); SearchByMeaning.reprobe();
        Searx.runner = cmd -> {
            ran.add(String.join(" ", cmd));
            if (cmd.size() > 1 && cmd.get(1).equals("version")) return new Searx.Result(0, "27.0\n");
            Container c = docker.get(cmd.get(cmd.size() - 1));
            if (c == null) return new Searx.Result(1, "Error: No such object: " + cmd.get(cmd.size() - 1));
            return switch (cmd.get(1)) {
                case "inspect" -> new Searx.Result(0, c.running ? "true\n" : "false\n");
                case "start" -> { c.starts.incrementAndGet(); c.running = true; yield new Searx.Result(0, c.name + "\n"); }
                case "stop" -> { c.running = false; yield new Searx.Result(0, c.name + "\n"); }
                default -> new Searx.Result(1, "not stood in: " + cmd);
            };
        };
    }

    @AfterEach void restore() throws Exception {
        for (AutoCloseable c : closing) c.close();
        for (HttpServer s : servers) s.stop(0);
        Searx.runner = realDocker;
        Config.provide(Map.of());
        System.setProperty("user.home", home); Config.invalidate(); Helpers.forget(); SearchByMeaning.reprobe();
    }

    /** A stand-in container: answers while it runs (TEI's empty health, its /info, vectors); closed with no reply while it is stopped. Its requests are counted by path. */
    final class Container {
        final String name;
        final HttpServer server;
        final AtomicInteger starts = new AtomicInteger();
        final List<String> asked = new CopyOnWriteArrayList<>();
        volatile boolean running;

        Container(String name, boolean running) throws IOException {
            this.name = name; this.running = running;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", x -> {
                try (x) {
                    String path = x.getRequestURI().getPath(), body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    if (!this.running) return;   // nothing answers at a stopped container's port
                    asked.add(path);
                    if (path.equals("/health")) { x.sendResponseHeaders(200, -1); return; }
                    if (path.equals("/info")) { reply(x, 200, "{\"model_id\":\"stand-in/" + name + "\"}"); return; }
                    if (path.equals("/v1/embeddings")) {
                        JsonNode in = M.readTree(body).path("input");
                        ObjectNode o = M.createObjectNode(); ArrayNode data = o.putArray("data");
                        for (int i = 0; i < (in.isArray() ? in.size() : 1); i++) { ObjectNode d = data.addObject(); d.put("index", i); d.putArray("embedding").add(0.6).add(0.8); }
                        reply(x, 200, o.toString()); return;
                    }
                    reply(x, 404, "{}");
                }
            });
            server.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }));
            server.start();
            servers.add(server);
            docker.put(name, this);
        }

        String at() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    }

    static void reply(HttpExchange x, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(code, b.length);
        try (OutputStream os = x.getResponseBody()) { os.write(b); }
    }

    /** The helpers' front on loopback serving {@code helper} from the stand-in container, and this library set to use it. */
    String front(String helper, Container c) throws IOException {
        HelperServer h = HelperServer.serve("127.0.0.1", 0, SECRET, new HelperServer.Backends(Map.of(helper, c.at()), Map.of(), Map.of(), null, Map.of(helper, c.name)), List.of());
        closing.add(h);
        String base = "http://127.0.0.1:" + h.port();
        Config.set(Helpers.HELPERS, base); Config.set(Helpers.SECRET_NAME, SECRET); Config.set(Helper.LABSE.setting, "");
        // the suite sets the embeddings server off in its environment: named here as the helpers machine serves it, a setting that outranks that
        if (helper.equals(Helper.EMBED.path)) Config.provide(Map.of(Helper.EMBED.setting, base + "/" + Helper.EMBED.path));
        return base;
    }

    /** Its last use {@code minutesAgo} minutes ago, as the front wrote it down; the stamp's time. */
    static long usedAgo(String container, int minutesAgo) throws IOException {
        Path stamp = ModelsAwake.stamp(container);
        Files.createDirectories(stamp.getParent());
        if (!Files.exists(stamp)) Files.writeString(stamp, "");
        long at = System.currentTimeMillis() - minutesAgo * 60_000L;
        Files.setLastModifiedTime(stamp, FileTime.fromMillis(at));
        return Files.getLastModifiedTime(stamp).toMillis();
    }

    static long used(String container) throws IOException { return Files.getLastModifiedTime(ModelsAwake.stamp(container)).toMillis(); }

    HttpResponse<String> plain(String method, String url, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(3)).header("Authorization", "Bearer " + SECRET);
        if (body != null) b.header("Content-Type", "application/json");
        return client.send(b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static final String RESTING = "not loaded now: stopped after 5 minutes without use; the next request starts it again";

    // ---- a look ----

    @Test void aLookAtALoadedHelperIsNoUseAndTheIdleRuleStopsItAtItsTime() throws Exception {
        Container c = new Container(TranslationScores.LABSE_CONTAINER, true);
        String base = front("labse", c), at = base + "/labse";
        long before = usedAgo(c.name, 4);
        assertEquals("", Helpers.health(Helper.LABSE, at), "it answers (TEI's health says nothing more)");
        assertTrue(HelpersCli.statusSaid().contains("\n  LaBSE: at " + at + " ("), "the status says it serves");
        assertTrue(TranslationScores.whereSaid(Helper.LABSE).startsWith("scores at " + at), TranslationScores.whereSaid(Helper.LABSE));
        assertEquals(before, used(c.name), "a look is no use: its last use is still four minutes ago");
        assertFalse(c.asked.isEmpty(), "the helper was asked: " + c.asked);
        ModelsAwake.tick(before + 5 * 60_000L + 1_000);
        assertFalse(c.running, "five minutes after its last use the idle rule stops it, however often the library looked");
        assertEquals(0, c.starts.get(), ran.toString());
    }

    @Test void theOnceAMinuteLookAtASleepingEmbeddingsServerStartsNothingAndSaysItSleeps() throws Exception {
        Container c = new Container(Embed.CONTAINER, false);   // stopped by the idle rule six minutes after its last use
        usedAgo(c.name, 6);
        String base = front("embed", c), at = base + "/embed";
        assertEquals(at, Helpers.address(Helper.EMBED), "the helpers machine serves this library's embeddings server");
        SearchByMeaning.Standing s = SearchByMeaning.look();
        assertEquals(SearchByMeaning.ASLEEP, s.state(), s.sentence());
        assertEquals("search by meaning: asleep — the helpers machine at " + base + " has the embeddings server " + RESTING, s.sentence());
        assertNull(Helpers.health(Helper.EMBED, at), "a status's look finds it not answering");
        assertEquals(RESTING, Helpers.unavailable(at), "and says why, in the front's words");
        assertTrue(HelpersCli.statusSaid().contains("\n  the embeddings server: at " + at + ", which has it " + RESTING), HelpersCli.statusSaid());
        assertEquals(0, c.starts.get(), "no look started it: " + ran);
        assertTrue(c.asked.isEmpty(), "nothing was asked of it: " + c.asked);
    }

    @Test void aHelperStoppedSinceTheFrontsListWasReadIsToldAsTheFrontSaysItNowAndStartsNothing(@TempDir Path tmp) throws Exception {
        Container labse = new Container(TranslationScores.LABSE_CONTAINER, true);
        String base = front("labse", labse), at = base + "/labse";
        assertTrue(HelpersCli.statusSaid().contains("\n  LaBSE: at " + at + " (stand-in/" + labse.name + ")"), "loaded, as the front's list says, and that list kept");
        labse.running = false; usedAgo(labse.name, 6);   // the idle rule stopped it since: the front's list, and the one this library kept, still say it serves
        assertNull(Helpers.health(Helper.LABSE, at), "a look finds it silent");
        assertEquals(RESTING, Helpers.unavailable(at), "and the front says why, in its words, at once");
        assertTrue(HelpersCli.statusSaid().contains("\n  LaBSE: at " + at + ", which has it " + RESTING), HelpersCli.statusSaid());
        assertEquals("scores at " + at + ", which has it " + RESTING, TranslationScores.whereSaid(Helper.LABSE));
        List<Translation.Placed> placed = Translation.placed(Translation.CHECKED);
        assertEquals(new Translation.Placed("LaBSE", at, Translation.Placed.NOT_LOADED, "stopped after 5 minutes without use; the next request starts it again"), placed.get(0));
        assertEquals("LaBSE at " + at + " is not loaded there now (stopped after 5 minutes without use; the next request starts it again): the run waits a while for it, then goes on without it and says so in its note",
                HelpersTest.placedOf(placed.subList(0, 1)), "the plan says it as the front does, once");
        assertEquals(0, labse.starts.get(), "no look started it: " + ran);
        // the embeddings server, the same: the once-a-minute look reads the front's list, finds it serving, asks a vector, finds it silent,
        // and says what the front says now
        Container embed = new Container(Embed.CONTAINER, true);
        String eBase = front("embed", embed), eAt = eBase + "/embed";
        long before = usedAgo(embed.name, 4);
        embed.asked.clear();   // the front's own health of it at its start
        assertEquals("on", SearchByMeaning.look().state());
        assertEquals(1, embed.asked.stream().filter("/v1/embeddings"::equals).count(), "the look asked it for a vector (beside it at most the front's own health of it): " + embed.asked);
        assertEquals(before, used(embed.name), "and that was no use of it");
        embed.running = false; usedAgo(embed.name, 6);
        SearchByMeaning.Standing s = SearchByMeaning.look();
        assertEquals(SearchByMeaning.ASLEEP, s.state(), s.sentence());
        assertEquals("search by meaning: asleep — the helpers machine at " + eBase + " has the embeddings server " + RESTING, s.sentence());
        assertEquals(0, embed.starts.get(), ran.toString());
        assertEquals(eAt, Helpers.address(Helper.EMBED));
    }

    @Test void theStatusAndHelpSayTheHelpersMachineStoppedIt(@TempDir Path tmp) throws Exception {
        Container c = new Container(Embed.CONTAINER, false);
        usedAgo(c.name, 6);
        front("embed", c);
        assertEquals(SearchByMeaning.ASLEEP, SearchByMeaning.standingNow(Duration.ofSeconds(30)).state());
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        ObjectNode st = new LibraryProtocol(store).status(M.createObjectNode());
        assertEquals("asleep", st.path("search_by_meaning").asText());
        assertEquals("helpers machine", st.path("search_by_meaning_stopped_by").asText());
        assertEquals(5, st.path("search_by_meaning_idle_minutes").asInt(), "the front's idle minutes");
        assertFalse(st.has("search_by_meaning_since"), "the front does not say when it stopped it");
        String help = Help.state(store);
        assertTrue(help.contains("Search by meaning is asleep: the helpers machine stopped the embeddings server after 5 minutes without use, and the next search starts it again."), help);
        assertTrue(Help.state(store, Chrome.in("ja")).contains("ヘルパーのマシンが埋め込みサーバーを止めました"), Help.state(store, Chrome.in("ja")));
        // stopped with no idle minutes to tell (by hand, or a restart of that machine): said without them, by a front that starts now
        Files.setLastModifiedTime(ModelsAwake.stamp(c.name), FileTime.fromMillis(System.currentTimeMillis()));
        String base = front("embed", c);
        SearchByMeaning.reprobe();
        SearchByMeaning.Standing s = SearchByMeaning.standingNow(Duration.ofSeconds(30));
        assertEquals("search by meaning: asleep — the helpers machine at " + base + " has the embeddings server not loaded now: its container is stopped; the next request starts it again", s.sentence());
        st = new LibraryProtocol(store).status(M.createObjectNode());
        assertFalse(st.has("search_by_meaning_idle_minutes"), st.toString());
        assertTrue(Help.state(store).contains("Search by meaning is asleep: the helpers machine is not running the embeddings server now, and the next search starts it."), Help.state(store));
        assertEquals(0, c.starts.get(), ran.toString());
    }

    @Test void aLibraryOfThisVersionWithAFrontFromBefore() throws Exception {
        // a front from before: it lists its helpers and their lines, and takes every request for a helper as work, the mark of a look unread
        List<String> reached = new CopyOnWriteArrayList<>();
        String[] line = {RESTING};
        HttpServer old = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        old.createContext("/", x -> {
            try (x) {
                String path = x.getRequestURI().getPath();
                x.getRequestBody().readAllBytes();
                if (path.equals("/health")) { reply(x, 200, M.createObjectNode().put("version", "0.8.6").set("helpers", M.createObjectNode().put("embed", line[0])).toString()); return; }
                reached.add(path);
                reply(x, 200, "{\"data\":[{\"index\":0,\"embedding\":[0.6,0.8]}]}");
            }
        });
        old.start(); servers.add(old);
        String base = "http://127.0.0.1:" + old.getAddress().getPort();
        Config.set(Helpers.HELPERS, base); Config.set(Helpers.SECRET_NAME, SECRET);
        Config.provide(Map.of(Helper.EMBED.setting, base + "/embed"));
        SearchByMeaning.Standing s = SearchByMeaning.look();
        assertEquals(SearchByMeaning.ASLEEP, s.state(), "asleep, as its list says: " + s.sentence());
        assertTrue(reached.isEmpty(), "nothing asked of the server: " + reached);
        line[0] = "stand-in/embed";
        assertEquals("on", SearchByMeaning.look().state());
        assertEquals(List.of("/embed/v1/embeddings"), reached, "a loaded one is asked for a vector, as before");
    }

    // ---- real work, and a library from before ----

    @Test void aSearchStartsASleepingServerAndWaitsForItAsBefore() throws Exception {
        Container c = new Container(Embed.CONTAINER, false);
        String base = front("embed", c), at = base + "/embed";
        long before = usedAgo(c.name, 6);
        float[] v = Embeddings.http(at, "embed", true).embed("a sentence");
        assertNotNull(v, "the search got its vector: the request started the server and waited for it");
        assertEquals(1, c.starts.get(), ran.toString());
        assertTrue(used(c.name) > before, "and its use is written down");
    }

    @Test void aRequestOfALibraryFromBeforeIsServedAsBefore() throws Exception {
        Container c = new Container(TranslationScores.LABSE_CONTAINER, false);
        String base = front("labse", c);
        long before = usedAgo(c.name, 6);
        HttpResponse<String> r = plain("GET", base + "/labse/health", null);
        assertEquals(200, r.statusCode(), "a library from before marks no look: its request is served as every request was, and starts the container: " + r.body());
        assertEquals(1, c.starts.get(), ran.toString());
        assertTrue(used(c.name) > before, "and is a use, as before");
    }
}
