package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.drive.Gated;
import org.researchzosho.drive.aws.Bedrock;
import org.researchzosho.tools.Outbound;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * An embeddings server that a model proxy (llama-swap) starts on demand and stops after its own idle time: `model install` puts one
 * beside the model, at the model server's address, as the model {@code embed}, stopped after five idle minutes. The proxy counts that
 * time from the last request it ANSWERED, so a request that wakes the server and gives up before the server is up leaves it to be
 * stopped the moment it is ready. On a laptop whose server took 14 to 24 seconds to start, the library's looks gave up after 10 seconds
 * and other requests after about 4, and the proxy's log of three days held 87 starts, 77 of them stopped again within 3 seconds, while
 * the status said "OFF … does not answer" (2026-12-04).
 *
 * <p>So the library asks the proxy what it runs without waking anything ({@code /running}, then {@code /v1/models}, which start
 * nothing), says a server the proxy stopped as asleep, and wakes one by ONE request of its own that stays until the server answers
 * ({@link #wake}, within {@link #BOUND}), so that the proxy sees it answered and keeps the server for its idle time. The search that found
 * it asleep goes by words, as for a container the library stops itself ({@link ModelsAwake}). A wake that failed is written down with
 * the reason, beside the containers' records, for the status of any process, and is not tried again before {@link #AGAIN_MS}.
 */
final class ProxyWake {
    private ProxyWake() { }

    private static final Logger LOG = LoggerFactory.getLogger(ProxyWake.class);
    private static final ObjectMapper M = new ObjectMapper();

    /** The proxy runs the model and says it is ready. The other kinds are {@link ModelsAwake.Rest}'s: asleep, starting, failed. */
    static final String READY = "ready";

    /**
     * What a model proxy says of a model: {@code kind} is {@link #READY} or one of {@link ModelsAwake.Rest}'s; {@code at} when a wake
     * began or failed (0: not known); {@code minutes} the proxy's idle time for it when known (0: not known); {@code why} what a wake that
     * failed found.
     */
    record Seen(String kind, long at, int minutes, String why) {
        boolean ready() { return READY.equals(kind); }
        boolean failed() { return ModelsAwake.Rest.FAILED.equals(kind); }
        /** What the status says of the server's rest; null while it runs. */
        ModelsAwake.Rest rest() { return ready() ? null : new ModelsAwake.Rest(kind, at, minutes, why, ModelsAwake.Rest.MODEL_SERVER); }
    }

    /** The clock of the wakes' records and paces; a test moves it. */
    static volatile LongSupplier NOW = System::currentTimeMillis;

    /**
     * How long a wake's request waits for the server: eleven minutes. The proxy `model install` writes gives a server 600 seconds to
     * become healthy and then answers the request with why it did not, so the proxy, which knows why, ends a start that fails; a shorter
     * bound would give up on a slow start, and the proxy would stop the server the moment it came up, as before. A test shortens it.
     */
    static volatile Duration BOUND = Duration.ofSeconds(660);

    /** How long after a wake that failed a search may start the next one: a minute, as {@link ModelsAwake#intent} warms a model at most once in {@link ModelsAwake#PING_MS}. */
    static volatile long AGAIN_MS = 60_000;

    /** How long an address whose /running answered and is no model proxy is not asked again: an hour, as {@link ModelsAwake#ping} leaves a server that is not llama-swap. */
    static final long NOT_PROXY_MS = 3_600_000L;

    /** How long the proxy's word that the model is ready is taken without asking again, so a pass of many calls does not ask before each. */
    static final long READY_MS = 5_000;

    /**
     * Whether this process keeps running after the request that wakes a server (the library's service, its MCP server): only there does a
     * search hand the wake to a thread of its own and go by words. A command run once would end the wake with it, which is the fault
     * itself, so there a search waits for the wake, as its own request waited for the start before ({@link #byWords}).
     */
    static volatile boolean lasting = false;

    private static final Map<String, Long> NOT_PROXY = new ConcurrentHashMap<>(), READY_AT = new ConcurrentHashMap<>();
    private static final Map<String, Integer> IDLE = new ConcurrentHashMap<>();
    /** The wakes under way in this process, by server: one at a time for a server, whatever number of searches find it asleep. */
    private static final Map<String, CompletableFuture<String>> WAKING = new ConcurrentHashMap<>();
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(SearchByMeaning.LOOK_CONNECT).build());

    static String key(String base, String model) { return ModelsAwake.base(base) + " " + model; }

    /**
     * Whether the address can be a model proxy's to ask: a server's own address with no path (a helpers machine's front serves the
     * embeddings server under {@code /embed}, and a request there starts its container), not a container of this machine the library
     * puts to sleep itself, not an API on the internet, a node's gate or Amazon Bedrock. The others are asked nothing here.
     */
    static boolean mayBe(String base) {
        try {
            String b = ModelsAwake.base(base);
            String path = URI.create(b).getPath();
            if (path != null && !path.isEmpty() && !path.equals("/")) return false;
            return ModelsAwake.containerAt(b) == null && !ModelsAwake.hosted(b) && !Gated.gated(b) && !Bedrock.is(b);
        } catch (RuntimeException e) { return false; }
    }

    /**
     * What the model proxy at {@code base} says of {@code model} now, asked without starting anything; null when no model proxy serves
     * that model there (another kind of server, a proxy that lists no such model, an address that gave no answer), which the caller then
     * treats as any server. A wake under way in this process, or written down as under way by another of this machine, is starting.
     */
    static Seen seen(String base, String model) {
        if (base == null || base.isBlank() || model == null || model.isBlank() || !mayBe(base)) return null;
        String b = ModelsAwake.base(base), k = key(b, model);
        long now = NOW.getAsLong();
        Long no = NOT_PROXY.get(b);
        if (no != null && now - no < NOT_PROXY_MS) return null;
        Long ready = READY_AT.get(k);
        if (ready != null && now - ready < READY_MS) return new Seen(READY, 0, 0, "");
        if (Helpers.away(b)) return null;   // gave no connection a moment ago: not waited for again
        String said = ModelServer.loaded.apply(b);
        if (said == null) said = "";
        JsonNode running = json(said);
        if (running == null || !running.path("running").isArray()) {
            if (!said.isBlank()) NOT_PROXY.put(b, now);   // it answered, and not as a model proxy: another kind of server
            return null;
        }
        NOT_PROXY.remove(b);
        boolean startingThere = false;
        for (JsonNode r : running.path("running")) {
            if (!model.equals(r.path("model").asText())) continue;
            int ttl = r.path("ttl").asInt(0);
            if (ttl >= 60) IDLE.put(k, ttl / 60);   // the proxy's own idle time, when its answer says it
            String state = r.path("state").asText(READY);
            if (state.equals(READY)) { READY_AT.put(k, now); answered(k); return new Seen(READY, 0, 0, ""); }
            if (state.equals(ModelsAwake.Rest.STARTING)) startingThere = true;   // loading for a request; stopping or stopped is not running
        }
        READY_AT.remove(k);
        Mark m = mark(k);
        if (WAKING.containsKey(k)) return new Seen(ModelsAwake.Rest.STARTING, m != null && m.starting() ? m.at() : now, 0, "");
        if (m != null && m.starting() && now - m.at() < BOUND.toMillis() + 60_000) return new Seen(ModelsAwake.Rest.STARTING, m.at(), 0, "");   // another process of this machine wakes it
        if (startingThere) return new Seen(ModelsAwake.Rest.STARTING, now, 0, "");
        if (!lists(b, model)) return null;   // the proxy does not serve this model: asked as any server is
        if (m != null && m.failed()) return new Seen(ModelsAwake.Rest.FAILED, m.at(), 0, m.outcome());
        return new Seen(ModelsAwake.Rest.ASLEEP, 0, idleMinutes(b, model), "");
    }

    /**
     * What the commands say after the server's address when the proxy does not run it (`embed status`, `helpers status`), in the words the
     * status uses: asleep and why, starting, or the wake that failed with its reason; null while it runs.
     */
    static String said(Seen s) {
        if (s == null || s.ready()) return null;
        ModelsAwake.Rest r = s.rest();
        if (r.starting()) return "starting: the library is starting it for a search";
        if (r.asleep()) return r.minutes() > 0 ? "asleep: its model server stopped it after " + r.minutes() + (r.minutes() == 1 ? " idle minute" : " idle minutes") + ", and the next search starts it again"
                : "asleep: its model server is not running it now, and the next search starts it";
        return "does not answer; the library had its model server start it at " + ModelsAwake.HH_MM.format(Instant.ofEpochMilli(r.at())) + " for a search and it did not come up: " + r.why()
                + "; " + AGAIN_SAID;
    }

    /** What is said of the next try after a wake that failed ({@link #AGAIN_MS}). */
    static final String AGAIN_SAID = "a search a minute or more after that starts it again";

    /** Whether the proxy at {@code base} has {@code model} not running (asleep, starting, or a wake that failed): a look's call asks it nothing then. */
    static boolean resting(String base, String model) { Seen s = seen(base, model); return s != null && !s.ready(); }

    /**
     * For a call of the library's own work (a search's question, an entry's vectors): whether it goes by words because the proxy has the
     * server asleep, and the wake started for it. A server asleep or starting gets one wake (none while one is under way, and none within
     * {@link #AGAIN_MS} of one that failed). In a process that keeps running the call then goes by words at once. A command run once
     * would end the wake with it, so it waits for the wake up to {@link #WAIT_ONCE}, as its own request waited before, and asks the server
     * when it is up; the model's name is not asked first through the proxy's way to the model, which starts the server and gives up.
     */
    static boolean byWords(String base, String model) {
        Seen s = seen(base, model);
        if (s == null || s.ready()) return false;
        if (s.failed() && NOW.getAsLong() - s.at() < AGAIN_MS) return true;   // failed a moment ago: by words, and nothing asked
        CompletableFuture<String> w = wake(base, model);
        if (lasting) return true;
        try { return !"".equals(w.get(WAIT_ONCE.toMillis(), TimeUnit.MILLISECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return true; }
        catch (Exception e) { return true; }   // not up within the wait: by words
    }

    /** How long a call of a command run once waits for a wake: the minute a search's own request waited for the server before. */
    static volatile Duration WAIT_ONCE = Duration.ofSeconds(60);

    /** Whether a wake of this server is under way in this process. */
    static boolean waking(String base, String model) { return base != null && model != null && WAKING.containsKey(key(base, model)); }

    /**
     * One request on a thread of its own that asks the proxy for the model's vector of one word and waits up to {@link #BOUND} for it: the
     * proxy starts the server, holds the request until it is up, and counts the answer as its last use. Nothing when a wake of this server
     * is under way here. How it ended is written down ({@link #markFile}); "" when the server answered. The wake under way: it completes
     * with "" when the server answered, else with why not.
     */
    static CompletableFuture<String> wake(String base, String model) {
        String b = ModelsAwake.base(base), k = key(b, model);
        CompletableFuture<String> mine = new CompletableFuture<>(), under = WAKING.putIfAbsent(k, mine);
        if (under != null) return under;
        last = mine;
        write(k, ModelsAwake.Rest.STARTING);   // under way, for another process that asks (the command line's status)
        SearchByMeaning.lookAfresh();   // this process's status says starting at once, not asleep until its next look a minute on
        LOG.info("The embeddings server behind the model server at {} was asleep and a search asked for it, so it is woken.", b);
        Thread.ofVirtual().name("embeddings-wake").start(() -> {
            String said = null;
            try { said = ask(b, model); }
            catch (RuntimeException e) { said = "the request that starts it failed: " + e.getMessage(); }
            finally {
                if (said == null) forgetMark(k);
                else write(k, said);
                if ("".equals(said)) READY_AT.put(k, NOW.getAsLong());
                else if (said != null) LOG.info("The embeddings server behind the model server at {} did not come up: {}", b, said);
                WAKING.remove(k, mine);
                SearchByMeaning.lookAfresh();   // what a look finds has changed: the status says it within the look's own time
                mine.complete(said);
            }
        });
        return mine;
    }

    /** The wake begun last in this process, for a test that waits for it to end. */
    private static volatile CompletableFuture<String> last;

    /** The wake's request: "" when the server answered with a vector; else what happened, said as words that follow "it did not come up:"; null when interrupted. */
    private static String ask(String b, String model) {
        long t0 = System.currentTimeMillis();
        try {
            ObjectNode body = M.createObjectNode();
            body.put("model", model);
            body.putArray("input").add("ready");
            HttpResponse<String> r = HTTP.send(Helpers.request(b + "/v1/embeddings").timeout(BOUND).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(body), StandardCharsets.UTF_8)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200 && r.body().contains("\"embedding\"")) return "";
            return "the model server " + Embeddings.refusal(r.statusCode(), r.body()).replaceFirst("^it ", "");
        } catch (HttpTimeoutException e) {
            return "the model server gave no answer within " + TranslationScores.Metricx.said(BOUND);
        } catch (IOException e) {
            Helpers.failed(b, e, t0);
            return "the model server could not be reached (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")";
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
    }

    /** Whether the proxy lists the model among those it can start ({@code /v1/models}, which starts nothing). */
    private static boolean lists(String b, String model) {
        try {
            HttpResponse<String> r = HTTP.send(Helpers.request(b + "/v1/models").timeout(SearchByMeaning.LOOK_CONNECT.multipliedBy(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return false;
            return Embeddings.namesIn(M.readTree(r.body())).contains(model);
        } catch (IOException | RuntimeException e) { return false; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    /** The proxy's idle minutes for the model: as its /running said it while it ran, else as this machine's own install wrote it; 0 when neither says. */
    static int idleMinutes(String b, String model) {
        Integer seen = IDLE.get(key(b, model));
        if (seen != null) return seen;
        if (model.equals(ModelServer.EMBED_NAME) && local(b).equals(local(ModelServer.URL))) return Math.max(0, ModelServer.embedIdleOfInstall());
        return 0;
    }

    private static String local(String url) { return ModelsAwake.base(url).replace("://localhost:", "://127.0.0.1:"); }

    private static JsonNode json(String s) {
        if (s == null || s.isBlank()) return null;
        try { return M.readTree(s); } catch (IOException e) { return null; }
    }

    // ---- what a wake came to, written down for every process of this machine: its time, then "starting", "" (it answered), or why not ----

    record Mark(long at, String outcome) {
        boolean starting() { return outcome.equals(ModelsAwake.Rest.STARTING); }
        boolean failed() { return !outcome.isEmpty() && !starting(); }
    }

    /** Where a wake of the server at {@code key} writes how it went: beside the containers' records ({@link ModelsAwake#wokeMark}). */
    static Path markFile(String key) { return Config.home().resolve("idle").resolve("model-server-" + key.replaceFirst("^[a-z]+://", "").replaceAll("[^A-Za-z0-9.]+", "-") + ".woke"); }

    static Mark mark(String key) {
        try {
            List<String> lines = Files.readAllLines(markFile(key), StandardCharsets.UTF_8);
            if (lines.isEmpty()) return null;
            return new Mark(Long.parseLong(lines.get(0).strip()), String.join(" ", lines.subList(1, lines.size())).strip());
        } catch (IOException | RuntimeException e) { return null; }
    }

    private static void write(String key, String outcome) {
        try { Path f = markFile(key); Files.createDirectories(f.getParent()); Files.writeString(f, NOW.getAsLong() + "\n" + outcome + "\n", StandardCharsets.UTF_8); }
        catch (IOException | RuntimeException e) { /* said as not known */ }
    }

    private static void forgetMark(String key) { try { Files.deleteIfExists(markFile(key)); } catch (IOException e) { /* the bound ends it */ } }

    /** The proxy runs the model: a failure written down before is over (a person mended it, or another request woke it). */
    private static void answered(String key) { Mark m = mark(key); if (m != null && m.failed()) write(key, ""); }

    // ---- for tests ----

    /** Forgets what this process learned of the proxies (the records written down stay); for a test. */
    static void forget() { NOT_PROXY.clear(); READY_AT.clear(); IDLE.clear(); }

    /** Waits up to {@code wait} for the wake begun last to end, and for the look it started; for a test. */
    static void settle(Duration wait) {
        CompletableFuture<String> f = last;
        if (f != null) try { f.get(wait.toMillis(), TimeUnit.MILLISECONDS); } catch (Exception ignored) { }
        SearchByMeaning.settle();
    }
}
