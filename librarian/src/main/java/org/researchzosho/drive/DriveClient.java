package org.researchzosho.drive;

import org.researchzosho.tools.Outbound;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.channels.UnresolvedAddressException;
import java.net.NoRouteToHostException;
import org.researchzosho.Config;
import org.researchzosho.HttpSettings;
import org.researchzosho.Stopping;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.TreeSet;
import java.util.Locale;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.TreeMap;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.researchzosho.drive.aws.AwsCredentials;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.openai.OpenAI;
import org.researchzosho.drive.aws.Bedrock;
import org.researchzosho.librarian.Untrusted;
import java.util.HashMap;
import java.util.HashSet;
/**
 * Thin client over the llama.cpp drive at :8200 (OpenAI-compatible).
 *
 * <p>When {@code tools} are present we set
 * {@code tool_choice="required"}, which (with {@code --jinja}) structurally forbids prose
 * runaways — the model can only act. The per-turn {@code max_tokens} cap is derived from the
 * live {@code /props} {@code n_ctx} so the output can never overflow the window.
 *
 * <p>The client transforms nothing on the way in or out beyond JSON framing — the loop owns
 * the raw conversation. (RESET §2/§3: do not pre-digest what the model sees.) The ONE exception is
 * malformed-tool-call RECOVERY: when {@code --jinja} 500s on the model's own bad tool-call JSON (a known
 * llama.cpp bug, ggml-org #20359), we re-request the same turn in text mode and salvage the call so a
 * sampling artifact can't spin the run to its turn cap. The recovered message has the normal shape the
 * loop already executes — no downstream change.
 */
public final class DriveClient {
    private static final Logger log = LoggerFactory.getLogger(DriveClient.class);

    /**
     * Whether this process is the library's service ({@code researchzosho serve}), whose lines go to its log. Anywhere else the console is
     * a person's terminal: notes on how the library paces its requests stay out of it, and a check that could not reach the model server
     * says so once, in a sentence, instead of a log line with the exception on every call.
     */
    public static volatile boolean service = false;
    private static final Set<String> SAID_UNREACHED = ConcurrentHashMap.newKeySet();

    /** A note on how the library paces its requests: the service's log keeps it; a person's terminal is not shown it. */
    private static void pacing(String format, Object... args) {
        if (service) log.info(format, args); else log.debug(format, args);
    }

    /** Set while a caller reports an unanswered check itself, line by line (the pictures: one line a candidate), so the sentence below is not printed beside it. */
    private static final ThreadLocal<Boolean> CALLER_SAYS = new ThreadLocal<>();
    public static void callerSays(boolean on) { if (on) CALLER_SAYS.set(true); else CALLER_SAYS.remove(); }

    /** A check ({@link #classify}) that got no answer: the service logs each one; a person is told once per server, in words — unless the caller says it ({@link #callerSays}). */
    private void unanswered(String logLine, String inWords) {
        if (service) { log.warn(logLine); return; }
        log.debug(logLine);
        if (Boolean.TRUE.equals(CALLER_SAYS.get())) return;
        if (SAID_UNREACHED.add(baseUrl)) System.err.println(inWords + ", so this went on without the model's answer. researchzosho status "
                + "shows which model server the library uses, and researchzosho model use <address> sets another.");
    }

    /** Why a request did not reach the model server, in words. The most specific cause wins: a name that does not resolve arrives as a ConnectException around it. */
    static String unreached(Throwable e) {
        if (causedBy(e, UnresolvedAddressException.class) || causedBy(e, UnknownHostException.class)) return "cannot be found (its name does not resolve)";
        if (causedBy(e, HttpTimeoutException.class)) return "did not answer in time";
        if (causedBy(e, ConnectException.class)) return "does not answer (nothing is listening there)";
        return "could not be reached (" + e.getClass().getSimpleName() + ")";
    }

    private static boolean causedBy(Throwable e, Class<? extends Throwable> kind) {
        for (Throwable t = e; t != null; t = t.getCause()) if (kind.isInstance(t)) return true;
        return false;
    }

    private final String baseUrl;
    /** What kind of server answers at the base URL, learnt from how it tells its context window: "llama.cpp" (/props), "ollama" (/api/show),
     *  "models" (/v1/models with a context length — vLLM, FreeToken), "" until asked. A vLLM-style server gets tool_choice=auto where the
     *  caller asked for "required": vLLM makes "required" a guided JSON decoding, and a model whose template speaks XML tool calls then
     *  answers with a wrong, empty call (the writer's done() came back as a 755-token note() with no report, 2026-10-13); at "auto" the same
     *  model wrote the whole report into done(). llama.cpp's "required" is a grammar the model writes freely under, and stays. */
    private volatile String serverStyle = "";
    private final String model;
    /** One HTTP client for every DriveClient: each client owns a selector thread and an executor, and a client per
     *  instance (a Researcher's drive per job, a chat turn's drive per page post) leaked threads until the macOS CI
     *  runner failed with "pthread_create failed (EAGAIN)" at its 472nd HttpClient (2026-09-14). */
    static { HttpSettings.apply(); }   // before the first client: the pool's idle limit is read once, JVM-wide
    // HTTP/1.1, stated: Java's client tries an HTTP/2 upgrade first (Connection: Upgrade, Upgrade: h2c), and a model server on uvicorn — vLLM — reads
    // such a request with no body and answers 400 "body: Field required" to every call (2026-10-13); llama.cpp ignores the upgrade. The same in
    // every client that speaks to a model, embedding or reranking server.
    private static final HttpClient SHARED_HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build());
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();
    // Tolerant reader for SALVAGED tool calls (text-mode recovery, below): the re-emitted JSON can still
    // carry single quotes / unescaped control chars / a trailing comma. Mirrors the loop's parseArgs reader.
    private static final ObjectMapper LENIENT = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(JsonReadFeature.ALLOW_SINGLE_QUOTES)
            .enable(JsonReadFeature.ALLOW_BACKSLASH_ESCAPING_ANY_CHARACTER)
            .build();

    public DriveClient(String baseUrl, String model) {
        this.baseUrl = Config.driveBase(baseUrl);   // an address pasted with /v1 on the end is the same drive
        this.model = model;
        // the model server this client is made for is the owner's: from their settings, a model they added, or their own command line,
        // never from a model's call (a change of it in the chat waits for the person's yes). Said to the request guard, so that a tool
        // which asks the model while a model's call is carried out (the page check, the seeing model) is not refused its own model
        Outbound.owners(this.baseUrl);
        this.http = SHARED_HTTP;
        // drive = bedrock: the person's own AWS account, through Converse, instead of an OpenAI-style server
        this.bedrock = Bedrock.is(this.baseUrl)
                ? new Bedrock(Bedrock.settings(this.baseUrl, Config::get, System.getenv())) : null;
        // drive = https://api.anthropic.com: Claude through Anthropic's own API, with prompt caching, instead of the OpenAI-style layer
        this.anthropic = Anthropic.is(this.baseUrl) ? new Anthropic(Anthropic.base(this.baseUrl), keyFor(Anthropic.base(this.baseUrl))) : null;
        // drive = https://api.openai.com: OpenAI through its Responses API, which its current models need for tools, instead of its chat completions
        this.openai = OpenAI.is(this.baseUrl) ? new OpenAI(OpenAI.base(this.baseUrl), keyFor(OpenAI.base(this.baseUrl))) : null;
    }

    /** Amazon Bedrock behind this client, or null for every other drive. */
    private final Bedrock bedrock;
    /** Anthropic's API behind this client, or null for every other drive. */
    private final Anthropic anthropic;
    /** OpenAI's API behind this client, or null for every other drive. */
    private final OpenAI openai;

    /**
     * Bearer credential for the endpoint, or null when none is configured.
     *
     * <p>Hosted OpenAI-compatible endpoints need one; a local llama.cpp or Ollama does not, and
     * sending an empty header to those is worse than sending nothing. Read per request rather than
     * cached so a key rotated in the environment takes effect without a restart.
     */
    private static String apiKey() {
        String k = Config.get("RESEARCHZOSHO_API_KEY");
        return (k == null || k.isBlank()) ? null : k.trim();
    }

    /**
     * The credential for THIS client's endpoint: the configured key, only when the endpoint's host is the
     * configured drive's host (RESEARCHZOSHO_DRIVE, or a host in RESEARCHZOSHO_API_KEY_HOSTS). A URL typed on
     * the command line — `researchzosho catalog http://elsewhere` — used to be sent the key too
     * (Wyrdsekai, 2026-09-07).
     */
    private HttpRequest.Builder auth(HttpRequest.Builder b) {
        return auth(b, keyFor(baseUrl));
    }

    public static String keyFor(String endpoint) {
        // a key kept for the host itself (researchzosho models key <host> <key>) goes to that host and nowhere else
        String host = hostOf(endpoint);
        if (host != null) { String own = hostKey(host); if (own != null) return own; }
        String judge = Config.get("RESEARCHZOSHO_JUDGE_DRIVE");
        String extra = Config.get("RESEARCHZOSHO_API_KEY_HOSTS", "");
        if (judge != null && hostOf(judge) != null) extra = extra.isBlank() ? hostOf(judge) : extra + "," + hostOf(judge);
        return keyFor(endpoint, apiKey(), Config.get("RESEARCHZOSHO_DRIVE"), extra);
    }

    /** The decision itself, pure: the key goes only to the configured drive's host or a listed extra host. */
    public static String keyFor(String endpoint, String key, String configuredDrive, String extraHosts) {
        if (key == null || key.isBlank()) return null;
        String host = hostOf(endpoint);
        if (host == null) return null;
        List<String> allowed = new ArrayList<>();
        if (configuredDrive != null && hostOf(configuredDrive) != null) allowed.add(hostOf(configuredDrive));
        for (String h : (extraHosts == null ? "" : extraHosts).split(",")) if (!h.isBlank()) allowed.add(h.strip().toLowerCase(Locale.ROOT));
        return allowed.contains(host) ? key.trim() : null;
    }

    /** The key kept for one host, from the setting {@code key.<host>} (dots as in the host name); null when none is kept. */
    public static String hostKey(String host) {
        if (host == null || host.isBlank()) return null;
        String k = Config.get(hostKeySetting(host));
        return k == null || k.isBlank() ? null : k.trim();
    }

    /** The setting that keeps a host's key: {@code RESEARCHZOSHO_KEY_OPENROUTER_AI} for openrouter.ai, written as {@code key.openrouter.ai}. */
    public static String hostKeySetting(String host) { return "RESEARCHZOSHO_KEY_" + host.strip().toLowerCase(Locale.ROOT).replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT); }

    public static String hostOf(String url) {
        try {
            String h = URI.create(url.strip()).getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /** The decision itself, separated so it can be exercised without the process environment. */
    static HttpRequest.Builder auth(HttpRequest.Builder b, String key) {
        if (key == null || key.isBlank()) return b;          // a local server wants no header at all
        String k = key.trim();
        // Accept a key given either bare or already prefixed, because both are in circulation and a
        // doubled "Bearer Bearer sk-..." fails in a way that looks like a bad key rather than a typo.
        return b.header("Authorization", k.regionMatches(true, 0, "Bearer ", 0, 7) ? k : "Bearer " + k);
    }

    public ObjectMapper json() {
        return json;
    }

    /**
     * On macOS, name the real cause of an unreachable LAN drive instead of leaving a dead end.
     *
     * <p>macOS 14+ gates local-network access per application. A JVM launched from a terminal — and
     * especially over ssh — cannot show the permission prompt, so the connection is refused with
     * {@code NoRouteToHostException} even though the host is plainly reachable: measured on macOS 26.5,
     * where {@code curl} returned 200 for the same URL, in the same shell, a second apart. Without this
     * note the message points at the endpoint, which is the one thing that is NOT wrong.
     */
    private static String localNetworkHint(Exception e) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) return "";
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof NoRouteToHostException || c instanceof ConnectException) {
                return " — on macOS this is usually the Local Network privacy permission rather than the "
                        + "network: grant it to your terminal app under System Settings > Privacy & "
                        + "Security > Local Network, then retry. (If `curl` reaches the same URL, that is "
                        + "the cause.) A drive on localhost or a remote host outside the LAN is unaffected.";
            }
        }
        return "";
    }

    /**
     * How fast the model read and wrote for a piece of work (a quick answer, a draft check): each call on a thread that counts into it
     * ({@link #readsInto}), timed from its send to its answer, with the prompt tokens the server did not have in its cache and the tokens it
     * wrote. The reading pace is the tokens read by the calls that wrote little (at most 16 tokens, so their time is the reading; at least
     * 200 tokens read, so there is something to time) over the time at least one of them was under way: what the server read while the
     * work's calls were before it, three side by side or one alone, which is what one call alone, as the work's next one, can be read at.
     * The writing pace is what the calls that wrote more (8 tokens or more) wrote over their time less the reading of their prompts at that
     * reading pace.
     */
    public static final class Reads {
        private final List<long[]> reads = new ArrayList<>();    // [start, end, tokens read]
        private final List<long[]> writes = new ArrayList<>();   // [tokens read, tokens written, nanos]
        synchronized void add(long read, long started, long ended, long wrote) {
            if (ended <= started || read < 0) return;
            if (wrote <= READ_WROTE_MOST && read >= READ_LEAST) reads.add(new long[]{started, ended, read});
            if (wrote >= WROTE_LEAST) writes.add(new long[]{read, wrote, ended - started});
        }
        /** The tokens read a second; 0 when too little was timed to say (fewer than two calls, or 2,000 tokens). */
        public synchronized double perSecond() {
            long tokens = 0;
            for (long[] r : reads) tokens += r[2];
            if (reads.size() < 2 || tokens < 2_000) return 0;
            List<long[]> spans = new ArrayList<>(reads);
            spans.sort(Comparator.comparingLong(x -> x[0]));
            long busy = 0, from = spans.get(0)[0], to = spans.get(0)[1];
            for (long[] r : spans) {
                if (r[0] > to) { busy += to - from; from = r[0]; to = r[1]; }
                else to = Math.max(to, r[1]);
            }
            busy += to - from;
            return busy <= 0 ? 0 : tokens / (busy / 1e9);
        }
        /** The tokens written a second, its calls' reading taken off at {@code readPace}; 0 when nothing wrote enough to say, or no reading pace is known. */
        public synchronized double writesPerSecond(double readPace) {
            if (writes.isEmpty() || readPace <= 0) return 0;
            double wrote = 0, seconds = 0;
            for (long[] w : writes) { wrote += w[1]; seconds += Math.max(0.001, w[2] / 1e9 - w[0] / readPace); }
            return wrote / seconds;
        }
    }
    static final int READ_WROTE_MOST = 16, READ_LEAST = 200, WROTE_LEAST = 8;
    private static final ThreadLocal<Reads> READS = new ThreadLocal<>();
    private static final ThreadLocal<long[]> SEND_STARTED = new ThreadLocal<>();
    /** The calls on this thread from now count into {@code r} (null for none); the one it replaces is returned, to be put back. */
    public static Reads readsInto(Reads r) { Reads was = READS.get(); if (r == null) READS.remove(); else READS.set(r); return was; }

    /** Process-lifetime token counters, for /cost on metered drives. Static on purpose: a chat
     *  session swaps DriveClient instances on /model, and the person's question is "what has this
     *  SESSION spent", not "this client object". */
    public static final AtomicLong SESSION_PROMPT_TOKENS =
            new AtomicLong();
    /** The usage the server reported for the last call on THIS thread (prompt, completion), or null: a per-run trace reads it right after the call. */
    private static final ThreadLocal<long[]> LAST_USAGE = new ThreadLocal<>();
    public static long[] lastUsage() { long[] u = LAST_USAGE.get(); return u == null ? null : u.clone(); }
    /** Forget this thread's last usage before a call whose usage is read next: a drive that reports none leaves no earlier call's reading behind. */
    public static void forgetUsage() { LAST_USAGE.remove(); LAST_CACHED.remove(); }
    /** Put back a reading taken with {@link #lastUsage}: a question asked about a reply (the decline judge's) never takes the turn's place. */
    static void restoreUsage(long[] u) { if (u == null) LAST_USAGE.remove(); else LAST_USAGE.set(u.clone()); }

    /**
     * How much of the last call's prompt on this thread the server read from its cache, as its answer said it ({@link #cachedSaid}: the
     * same figure the run's count and the report's "N % of it from the cache" take); -1 when the server did not say. Read by a run's trace
     * beside {@link #lastUsage}, and by nothing else.
     */
    private static final ThreadLocal<long[]> LAST_CACHED = new ThreadLocal<>();
    public static long lastCached() { long[] c = LAST_CACHED.get(); return c == null ? -1 : c[0]; }
    private static void cachedNow(JsonNode usage) { long c = usage == null ? -1 : cachedSaid(usage); if (c < 0) LAST_CACHED.remove(); else LAST_CACHED.set(new long[]{c}); }

    /** The cached prompt tokens a usage object says, from the field the count reads ({@link #accept}); -1 when it says none. */
    public static long cachedSaid(JsonNode usage) {
        if (usage.hasNonNull("cache_read_input_tokens")) return usage.path("cache_read_input_tokens").asLong(0);
        JsonNode d = usage.path("prompt_tokens_details");
        return d.hasNonNull("cached_tokens") ? d.path("cached_tokens").asLong(0) : -1;
    }

    /** This thread's last usage reading with its cache figure, taken before a question about a reply and put back after it ({@link #restore}). */
    public record UsageNow(long[] usage, long cached) { }
    public static UsageNow usageNow() { return new UsageNow(lastUsage(), lastCached()); }
    public static void restore(UsageNow u) {
        restoreUsage(u == null ? null : u.usage());
        if (u == null || u.cached() < 0) LAST_CACHED.remove(); else LAST_CACHED.set(new long[]{u.cached()});
    }

    /**
     * What watches a research run's calls to its model servers on this thread: its trace ({@code RunTrace}). Every billable send passes
     * {@link #billed}, the one place every send to a model server goes through, and a judge of the library's own (the page check, the
     * decline check) says each question it asks; the watch writes each one that no other line of the trace covers. Set on a run's threads
     * only while its trace is on; where none is set, nothing is read, timed or kept.
     */
    public interface Watch {
        /** A send to {@code drive} for {@code model} of {@code sent} begins on this thread: the mark to end it with, or null when another line covers it. */
        Object sending(String drive, String model, String sent);
        /** The send ended: what came back ({@code answer}, null when nothing did), or how it failed. */
        void sent(Object mark, Sent answer, Throwable failed);
        /** A question of the library's own judge begins: {@code seat} says what it is for, {@code chars} how much it reads. The mark to end it with, or null. */
        Object asking(String seat, int chars);
        /** The same, {@code server} naming the server it is asked of where that is not the run's own model ("page-check": the page check's own); "" for the run's. */
        default Object asking(String seat, int chars, String server) { return asking(seat, chars); }
        /** The question ended, read {@code by} the way the judge answered (or failed); its sends are its own line's. */
        void asked(Object mark, String by, Throwable failed);
        /** The same, with what the question decided in a word or two ({@code decided}: the guard model's "let through" or "asked on"); "" for none. */
        default void asked(Object mark, String by, Throwable failed, String decided) { asked(mark, by, failed); }
    }

    private static final ThreadLocal<Watch> WATCH = new ThreadLocal<>();
    /** The watch on this thread, or null. */
    public static Watch watching() { return WATCH.get(); }
    /** {@code w} watches this thread's sends from now (null for none); the one it replaces is returned, to be put back. */
    public static Watch watchSends(Watch w) { Watch was = WATCH.get(); if (w == null) WATCH.remove(); else WATCH.set(w); return was; }
    public static final AtomicLong SESSION_COMPLETION_TOKENS =
            new AtomicLong();

    /** The least one call to the model is given in all, from the request to the last of its answer, streamed or not. Five minutes
     *  suits every drive we had — until a 744B with CPU-resident experts needed 10-20 min per long generation and every call
     *  "failed" at exactly 300s (measured 2026-08-31: 8 identical 5-minute-spaced failures ended the run).
     *  RESEARCHZOSHO_DRIVE_TIMEOUT (seconds) raises it for slow drives. Every drive the library uses sends the head of its answer
     *  only when the whole answer is ready, so this was also the ceiling on how long an answer could be: a call is given more when
     *  its prompt and its max_tokens need it ({@link #limitFor}). The limit is kept by {@link Stopping#send}. */
    private static Duration driveTimeout() {
        int s = Config.getInt("RESEARCHZOSHO_DRIVE_TIMEOUT", 300);
        return Duration.ofSeconds(Math.max(30, s));
    }

    /** Context window from the live server: /props → default_generation_settings.n_ctx. */
    /** Used when no server will tell us. Deliberately small: guessing LOW costs an early compaction,
     *  guessing HIGH overflows the window mid-run, and only one of those is recoverable. */
    private static final int FALLBACK_CTX = 8192;
    /** A hosted API that reports no window (OpenAI, Gemini): the smallest window among current hosted models. */
    static final int HOSTED_CTX = 128_000;
    /** A quick ask's output budget on a hosted API: room for the least thinking the model does and the answer after it. */
    static final int QUICK_FLOOR = 4096;
    /**
     * The output budget a decision is asked again with when the model thought through the small one and gave no answer: room for the
     * thinking and the one word after it. A server that takes none of the thinking-off fields (Ollama's OpenAI-style endpoint, 2026-10-17:
     * gpt-oss and gemma4 think by default, chat_template_kwargs and think are ignored there, and a 4-token page check came back empty on
     * every page until the run stopped) still answers this way; qwen3 8B answered in 268 tokens.
     */
    static final int THINKING_ROOM = 2048;
    /** The most a call may write when it says nothing of it; a call this client sends always says. */
    public static final int OUTPUT_UNSAID = 4_096;

    /** Whether the server is the /v1/models kind (vLLM, FreeToken), asked once; the question is separate from the context window, which a setting may force. */
    boolean vllmStyle() {
        if (serverStyle.isEmpty() && bedrock == null && anthropic == null && openai == null) {
            if (fromLlamaCppProps() != null) serverStyle = "llama.cpp";
            else if (fromOllamaShow() != null) serverStyle = "ollama";
            else if (fromModelsContextLength() != null) { serverStyle = "models"; log.info("a vLLM-style server: tool calls are asked for with tool_choice=auto, never required (required is guided JSON decoding there, which this model's XML tool calls do not survive)"); }
            else serverStyle = "unknown";
        }
        return serverStyle.equals("models");
    }

    /**
     * The model's context window. A job's run asks it at every turn: when the server is away for a moment the window it said last is the
     * answer (0.8.5), and a job with none known waits for the server; anything else that finds no server fails at once, by name.
     */
    public int contextWindow() { return ModelWait.untilBack(baseUrl, this::reachable, this::windowNow); }

    /** The window each server and model said last, by {@link #decisionKey}. */
    private static final Map<String, Integer> KNOWN_WINDOW = new ConcurrentHashMap<>();

    private int known(int n) { KNOWN_WINDOW.put(decisionKey(), n); return n; }

    /**
     * No model server answers at an address: no request can go out. An outage, which a job's run waits out ({@link ModelWait}), never an
     * answer about the request.
     */
    public static final class Unreachable extends IllegalStateException {
        public Unreachable(String message) { super(message); }
    }

    int windowNow() {
        // An explicit setting wins: the operator knows what they launched the server with, and a
        // server's self-report can be the model's maximum rather than the context it was started with.
        int forced = Config.getInt("RESEARCHZOSHO_CTX", 0);
        if (forced > 0) return forced;
        // Bedrock has no way to ask a model for its window: a setting, or what is known of the model's family
        if (bedrock != null) return Bedrock.contextWindow(model, Config.getInt("RESEARCHZOSHO_BEDROCK_CONTEXT", 0));
        if (anthropic != null) return anthropic.contextWindow(model);
        if (openai != null) return openai.contextWindow(model);
        return windowFromServer();
    }

    /** The window as the server itself says it, and the one it said last while it is away (0.8.5); a test asks it past the setting the suite pins. */
    int windowFromServer() {
        Integer n = fromLlamaCppProps();
        if (n != null) { serverStyle = "llama.cpp"; return known(n); }

        n = fromOllamaShow();
        if (n != null) {
            serverStyle = "ollama";
            log.info("context window {} (from ollama /api/show; llama.cpp /props not served here)", n);
            return known(n);
        }

        n = fromModelsContextLength();
        if (n != null) {
            if (!serverStyle.equals("models")) log.info("a vLLM-style server: tool calls are asked for with tool_choice=auto, never required (required is guided JSON decoding there, which this model's XML tool calls do not survive)");
            serverStyle = "models";
            log.info("context window {} (from /v1/models context_length — FreeToken/vLLM style)", n);
            return known(n);
        }

        // Only degrade when a server ANSWERED but does not serve these endpoints. An unreachable
        // drive must still fail here, immediately and by name.
        //
        // My first version of this fallback did not make that distinction, and it turned a clear
        // instant failure into a slow confusing one: with no drive at all the run proceeded on the
        // assumed window and burned its whole turn budget on chat calls that could never succeed,
        // ending in "max turns reached without task_done" with the real cause nowhere in sight.
        // Measured while verifying WSL2. Degrading is right for a DIFFERENT api; it is wrong for a
        // dead endpoint.
        if (!reachable()) {
            Integer said = KNOWN_WINDOW.get(decisionKey());
            if (said != null) return said;   // the server said its window before and is away now: the call after this one waits for it, or fails by name
            throw new Unreachable("no model server is answering at " + baseUrl
                    + " — check RESEARCHZOSHO_DRIVE, or start one (`researchzosho status` names the fix)");
        }
        if (hostedApi()) {
            // OpenAI's and Gemini's model lists carry no window; every current hosted model has at least this much
            log.info("context window {} assumed for a hosted API that does not report one ({}); set RESEARCHZOSHO_CTX to the model's", HOSTED_CTX, baseUrl);
            return HOSTED_CTX;
        }
        log.warn("no server reported a context window at {} — assuming {}. Set RESEARCHZOSHO_CTX if your "
                + "server's window differs; too small only costs an early compaction.", baseUrl, FALLBACK_CTX);
        return FALLBACK_CTX;
    }

    /**
     * FreeToken/vLLM-family servers put the window in {@code /v1/models} as {@code context_length}
     * (or {@code max_model_len}). NOTE the caveat from {@link #contextWindow}: this is the MODEL's
     * maximum, which for a long-context model can be far beyond what the KV cache actually holds —
     * so it is capped at 131072 here, and RESEARCHZOSHO_CTX remains the operator override. Added
     * 2026-08-29 after FreeToken fell through to the 8192 fallback and strangled a whole battery
     * run (out_budget 553, compaction every turn) while serving a 262k model.
     */
    private Integer fromModelsContextLength() {
        try {
            HttpRequest req = auth(Gated.request(Config.v1(baseUrl) + "/models"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> resp = send(req, HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(5));
            if (resp.statusCode() != 200) return null;
            JsonNode m = json.readTree(resp.body()).path("data").path(0);
            int n = m.path("context_length").asInt(m.path("max_model_len").asInt(0));
            return n > 0 ? Math.min(n, 131072) : null;
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (Exception e) {
            return null;
        }
    }

    /** Did anything answer at all? Any HTTP status counts — a 404 is a live server with another API. */
    private boolean reachable() {
        // Bedrock is reachable when there are credentials to sign with; through a node's gate it is asked as any server there (the gate answers)
        if (bedrock != null && !bedrock.settings().gated()) { try { AwsCredentials.get(bedrock.settings().profile()); return true; } catch (RuntimeException e) { return false; } }
        if (anthropic != null) return anthropic.reachable();
        if (openai != null) return openai.reachable();
        for (String path : new String[]{Config.v1(baseUrl) + "/models", baseUrl + "/"}) {
            try {
                HttpRequest req = auth(Gated.request(path))
                        .timeout(Duration.ofSeconds(8)).GET().build();
                send(req, HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(8));
                return true;
            } catch (Stopping.Requested stop) {
                throw stop;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();   // kept for whoever waits on this thread: a stop of the service must reach it (0.8.5)
                return false;
            } catch (Exception ignored) {
                // try the next probe
            }
        }
        return false;
    }

    /** llama.cpp: {@code /props → default_generation_settings.n_ctx}. The most accurate source. */
    Integer fromLlamaCppProps() {
        try {
            Integer n = propsAt(baseUrl + "/props");
            if (n != null) return n;
            // llama-swap routes by model name and answers /props with "no model id could be identified"; the upstream
            // server's own properties are at /upstream/<model>/props (every `model install` sits behind llama-swap, and
            // the fallback of 8192 had the runner and the chat clearing context at a quarter of the real window, 2026-09-14)
            if (model != null && !model.isBlank()) {
                n = propsAt(baseUrl + "/upstream/" + URLEncoder.encode(model, StandardCharsets.UTF_8).replace("+", "%20") + "/props");
                if (n != null) { log.info("context window {} (from llama-swap's upstream /props for {})", n, model); return n; }
            }
            return null;
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (Exception e) {
            // A connection-level failure here is worth naming, because on macOS it is usually the
            // Local Network permission rather than the endpoint — but it is not fatal on its own.
            String hint = localNetworkHint(e);
            if (!hint.isEmpty()) log.warn("reaching {}{}", baseUrl, hint);
            return null;
        }
    }

    /** {@code default_generation_settings.n_ctx} from a llama.cpp /props page at {@code url}, or null. */
    private Integer propsAt(String url) throws Exception {
        HttpRequest req = auth(Gated.request(url)).timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> resp = send(req, HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(10));
        if (resp.statusCode() != 200) return null;
        JsonNode n = json.readTree(resp.body()).path("default_generation_settings").path("n_ctx");
        return n.isInt() ? n.asInt() : null;
    }

    /** Ollama: {@code /api/show → model_info["<family>.context_length"]}, keyed by model family. */
    private Integer fromOllamaShow() {
        try {
            String body = "{\"model\":\"" + model + "\"}";
            HttpRequest req = auth(Gated.request(baseUrl + "/api/show"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> resp = send(req, HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(10));
            if (resp.statusCode() != 200) return null;
            JsonNode info = json.readTree(resp.body()).path("model_info");
            var fields = info.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (e.getKey().endsWith(".context_length") && e.getValue().isInt()) {
                    return e.getValue().asInt();
                }
            }
            return null;
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * One chat turn. Returns {@code choices[0].message} (the assistant message, which carries
     * {@code tool_calls} when tools were offered). The caller appends it to the conversation
     * verbatim and executes the tool calls.
     */
    /**
     * Where streamed prose goes, when streaming is on. Null (the default) means nobody is watching
     * and requests stay non-streaming.
     *
     * <p>Streaming is opt-in twice: {@code RESEARCHZOSHO_STREAM} must be truthy AND a sink must be set.
     * Config alone is not enough because most callers — `run`, MCP, the batteries — have no screen,
     * and parsing SSE for nobody is pure risk. A sink alone is not enough because the phone and the
     * chat want the same binary to behave identically until the config says otherwise. The loop and
     * every existing call site are untouched: the streamed request is reassembled into exactly the
     * message shape the non-streaming path returns, tool-call deltas included, so downstream code
     * cannot tell which path ran.
     */
    private static volatile Consumer<String> onDelta;
    private static volatile Consumer<String> onThink;

    public static void streamTo(Consumer<String> sink) { streamTo(sink, sink); }

    /**
     * Separate channels for the reply and the thinking. They are different voices: the reply is the
     * model talking TO the person, the reasoning is it talking to itself — and the operator, watching
     * both arrive in identical text, read the second as the injected-prompt bug all over again. The
     * renderer decides how the inner voice looks (dimmed, in a terminal); this layer only keeps the
     * two from arriving indistinguishable.
     */
    public static void streamTo(Consumer<String> sink,
                                Consumer<String> thinking) {
        onDelta = sink;
        onThink = sink == null ? null : thinking;
    }

    /** A sink for this thread's calls alone, the browser chat's turn: the answer's pieces go to it whatever the config says, the thinking to nobody; null takes it off. */
    private static final ThreadLocal<Consumer<String>> HERE = new ThreadLocal<>();
    public static void streamHere(Consumer<String> sink) { if (sink == null) HERE.remove(); else HERE.set(sink); }

    private static boolean streamingOn() {
        if (HERE.get() != null) return true;
        String v = Config.get("RESEARCHZOSHO_STREAM", "");
        return onDelta != null && !v.isBlank() && !v.equalsIgnoreCase("off")
                && !v.equalsIgnoreCase("false") && !v.equals("0");
    }

    // Whether thinking is SHOWN is the renderer's decision, not this layer's: it owns the screen
    // and can change its mind mid-session (/thinking). This layer only keeps the channels apart.

    public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens) {
        return chat(messages, tools, maxTokens, "required");
    }

    /**
     * One chat turn with an explicit {@code wantToolChoice} so the LOOP can control prose-vs-act per turn:
     * "none" forces prose-only (used for the smallcode planning turn — the model emits the numbered PLAN as
     * text, which `required` would forbid), "required" forces a tool call (the work-turn default — no prose
     * runaways, the original reason for `required`). This is the hybrid: force prose only when we want it
     * (planning), require tools the rest of the time.
     */
    public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice) {
        return chat(messages, tools, maxTokens, wantToolChoice, 0.7, false);
    }

    /**
     * DETERMINISTIC tool-calling turn for OPS remediation — temperature 0 + {@code enable_thinking:false}.
     * The coding loop wants temp 0.7 (greedy degrades creative code gen, RESET §10.4), but ops remediation
     * is the opposite task: FOLLOW a matched fix procedure exactly. At 0.7 the 9B improvised its own SQL and
     * ignored the card (postgres read-only fixed 0/3); the measured refstack driver ran remediation at temp 0
     * and followed the card (5/5). Same shape as {@link #chat}, only the sampling differs.
     */
    public ObjectNode chatOps(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice) {
        return chat(messages, tools, maxTokens, wantToolChoice, 0.0, true);
    }

    private ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice,
                            double temperature, boolean noThink) {
        // the work of a job waits for its model when the server is away, and makes the call again when it answers (0.8.5)
        return ModelWait.untilBack(baseUrl, this::reachable, () -> chatSent(messages, tools, maxTokens, wantToolChoice, temperature, noThink));
    }

    private ObjectNode chatSent(ArrayNode messages, ArrayNode tools, int maxTokens, String wantToolChoice,
                                double temperature, boolean noThink) {
        // SANITIZE history before every send: llama.cpp --jinja re-parses EVERY historical tool_call's
        // `arguments` while rendering the chat template, so a single malformed one (the model emitted bad
        // JSON that the output parser let through, or compaction rewrote args into invalid JSON) makes EVERY
        // subsequent request 500 with "Failed to parse tool call arguments" — poisoning the whole run into a
        // spin to the turn cap (battery56 py-n1-pass2: 792 such 500s). Repairing the args to valid JSON
        // prevents the 500 at the source (proven against the live drive: malformed history → 500, repaired
        // history → 200). Mutates in place, which also heals the loop's own history for later turns.
        sanitizeToolCallArgs(messages);
        withoutTemplateMarkers(messages);
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        String toolChoice = "none";
        if (tools != null && !tools.isEmpty()) {
            body.set("tools", tools);
            toolChoice = wantToolChoice;
            if ("required".equals(toolChoice) && vllmStyle()) toolChoice = "auto";
            body.put("tool_choice", toolChoice);
        }
        body.put("max_tokens", maxTokens);
        // RESEARCHZOSHO_TEMP=none omits the field entirely — claude-fable-5 400s on ANY temperature
        // ("deprecated for this model", measured 2026-08-29); a number overrides the caller's
        // choice for engines whose default sampling is better left alone.
        String tempCfg = Config.get("RESEARCHZOSHO_TEMP");
        if ("none".equalsIgnoreCase(tempCfg)) {
            // omitted
        } else if (tempCfg != null && !tempCfg.isBlank()) {
            body.put("temperature", Double.parseDouble(tempCfg));
        } else {
            body.put("temperature", temperature); // 0.7 for the coding loop (greedy degrades it, RESET §10.4);
                                                  // ops remediation passes 0.0 to follow a fix procedure exactly
        }
        // Operator-set template kwargs, merged into every request. This is the per-drive twin of
        // llama.cpp's --chat-template-kwargs: cz-chat runs the 27B with reasoning_effort=low at the
        // CONTAINER, but an engine with no such flag (FreeToken 0.1.2) leaves a reasoning model
        // thinking at full length through every loop turn — measured 2026-08-29: the same weights
        // spent a 25-turn budget mid-write. An explicit noThink turn still wins the merge.
        String tk = Config.get("RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS");
        if (tk != null && !tk.isBlank()) {
            try {
                JsonNode kw = json.readTree(tk);
                if (kw.isObject()) body.set("chat_template_kwargs", kw.deepCopy());
            } catch (Exception e) {
                throw new IllegalStateException(
                        "RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS is not a JSON object: " + tk);
            }
        }
        if (noThink) {
            ObjectNode kw = body.has("chat_template_kwargs")
                    ? (ObjectNode) body.get("chat_template_kwargs")
                    : body.putObject("chat_template_kwargs");
            kw.put("enable_thinking", false);
        }
        offLevel(body);   // thinking off, to a template that takes that only with its level "off"
        // a hosted API refuses a tool named server.tool (another MCP server's): those names travel in a form it takes, and come back as they were
        ToolNames.Wire wire = ToolNames.of(bedrock != null || openai != null || anthropic != null || hostedApi() ? tools : null);
        ToolNames.apply(body, wire);
        // the caps' hold is taken for each billable send below, on the request as it is sent (billed)
        String[] was = BILLING.get();
        BILLING.set(new String[]{baseUrl, model});   // whose a native client's send is: this client's server and model
        try { return chatHeld(body, wire, messages, tools, maxTokens, toolChoice); }
        finally { if (was == null) BILLING.remove(); else BILLING.set(was); }
    }

    private ObjectNode chatHeld(ObjectNode body, ToolNames.Wire wire, ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
        if (bedrock != null) {
            Duration limit = limitFor(body.toString().length(), maxTokens);
            log.info("drive → bedrock {} in {}: {} msgs, max_tokens={}, tools={}, tool_choice={}, time limit {} s", model, bedrock.settings().region(), messages.size(), maxTokens, tools == null ? 0 : tools.size(), toolChoice, limit.toSeconds());
            long t0 = System.nanoTime();
            try { ObjectNode msg = accept(bedrock.chat(model, body, limit), "bedrock"); learnPace(t0); return wire.restore(msg); }
            catch (Bedrock.Refused | AwsCredentials.Unavailable e) { throw new IllegalStateException(e.getMessage(), e); }
        }
        if (openai != null) {
            Duration limit = limitFor(body.toString().length(), maxTokens);
            log.info("drive → openai {}: {} msgs, {} req-chars, max_tokens={}, tools={}, tool_choice={}, time limit {} s", model, messages.size(), body.toString().length(), maxTokens, tools == null ? 0 : tools.size(), body.path("tool_choice").isTextual() ? body.path("tool_choice").asText() : "auto", limit.toSeconds());
            long t0 = System.nanoTime();
            try { ObjectNode msg = accept(openai.chat(model, body, limit), "openai"); learnPace(t0); return wire.restore(msg); }
            catch (OpenAI.Refused e) { throw new IllegalStateException(e.getMessage(), e); }
        }
        if (anthropic != null) {
            Duration limit = limitFor(body.toString().length(), maxTokens);
            log.info("drive → anthropic {}: {} msgs, {} req-chars, max_tokens={}, tools={}, tool_choice=auto, time limit {} s", model, messages.size(), body.toString().length(), maxTokens, tools == null ? 0 : tools.size(), limit.toSeconds());
            long t0 = System.nanoTime();
            try { ObjectNode msg = accept(anthropic.chat(model, body, limit), "anthropic"); learnPace(t0); return wire.restore(msg); }
            catch (Anthropic.Refused e) { throw new IllegalStateException(e.getMessage(), e); }
        }
        body.put("stream", streamingOn());
        try {
            String payload = json.writeValueAsString(body);
            if (streamingOn()) {
                // a paid server's stream ends with what it cost when asked to; a local one is not asked (its calls cost nothing, and an old one may refuse the field)
                String asked = payload;
                if (hostedApi()) { ObjectNode sb = body.deepCopy(); sb.putObject("stream_options").put("include_usage", true); asked = json.writeValueAsString(sb); }
                ObjectNode streamed = chatStreaming(asked, limitFor(payload.length(), maxTokens));
                if (streamed != null) return wire.restore(streamed);
                // A failed stream falls through to the plain request rather than failing the turn:
                // streaming is presentation, and presentation must never cost an answer.
                body.put("stream", false);
                offLevel(body);   // the stream may have been refused for the level beside thinking off, and learnt it
                payload = json.writeValueAsString(body);
            }
            // Log the REAL outgoing request shape so we never have to infer which knob applied (L11).
            Duration limit = limitFor(payload.length(), maxTokens);
            log.info("drive → {} msgs, {} req-chars, max_tokens={}, tools={}, tool_choice={}, time limit {} s",
                    messages.size(), payload.length(), maxTokens,
                    tools == null ? 0 : tools.size(), toolChoice, limit.toSeconds());
            long t0 = System.nanoTime();
            if (hostedApi()) {
                hostedShape(body, baseUrl);
                // OpenRouter routes a request among providers: only one that takes every field sent (the tools) may get it
                if (openRouter() && tools != null && !tools.isEmpty()) body.putObject("provider").put("require_parameters", true);
                payload = json.writeValueAsString(body);
            }
            HttpRequest.Builder rb = auth(Gated.request(Config.v1(baseUrl) + "/chat/completions"))
                    .timeout(limit)
                    .header("Content-Type", "application/json");
            if (openRouter()) rb.header("HTTP-Referer", "https://researchzosho.org").header("X-Title", "ResearchZosho");
            String sent = routed(payload);   // the body as it goes: what the caps' hold reads (0.8.5)
            HttpRequest req = rb.POST(HttpRequest.BodyPublishers.ofString(sent)).build();
            // Retry a 5xx: llama.cpp (--jinja) returns HTTP 500 when the MODEL emits a malformed tool call
            // (bad JSON args — an unescaped quote/newline), and that's the model's sampling, not a real
            // server fault. At temp 0.7 a re-send re-samples and usually produces valid JSON. (A single bad
            // tool call must NOT abort the run — the loop also catches, as a backstop.)
            // A 429 is waited out for as long as retry-after says (a hosted API's rate limit), up to six times.
            HttpResponse<String> resp = sendBilled(req, sent, limit);   // each send held and settled on its own, the retries below too
            if (learnOffLevel(body, resp.statusCode(), resp.body())) {
                // the template refused thinking off beside a level other than its "off": sent again at once with it, never retried as it was
                sent = routed(json.writeValueAsString(body));
                req = rb.POST(HttpRequest.BodyPublishers.ofString(sent)).build();
                t0 = System.nanoTime();
                resp = sendBilled(req, sent, limit);
            }
            for (int attempt = 2, waited = 0; (attempt <= 4 && resp.statusCode() >= 500) || (waited < 6 && limited(resp)); attempt++) {
                String b = resp.body();
                long ms = 300L;
                if (limited(resp)) { waited++; long after = retryAfterSeconds(resp); ms = after > 0 ? Math.min(after, 120) * 1000 : Math.min(5_000L * waited, 60_000); attempt--; }
                log.warn("drive HTTP {} ({}), waiting {} ms: {}", resp.statusCode(), limited(resp) ? "rate limit, wait " + waited + "/6" : "retry " + attempt + "/4", ms,
                        b.length() > 200 ? b.substring(0, 200) : b);
                try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
                t0 = System.nanoTime();
                resp = sendBilled(req, sent, limit);
            }
            if (resp.statusCode() != 200) {
                Gated.throwIfRefused(resp.statusCode(), resp.body()); notServed(resp.statusCode(), resp.body());   // a node's gate: a cap reached, said as it is, never tried again
                Declined filtered = filteredRequest(resp.statusCode(), resp.body());
                if (filtered != null) throw filtered;   // the service's content filter stopped the request: a decline, never an outage to retry
                // RECOVERY (A): a 5xx whose body says the MODEL's tool call wouldn't parse is a known
                // llama.cpp --jinja bug (ggml-org #20359/#22948): the grammar tool-call parser emits/rejects
                // invalid JSON args for code-ish payloads (mixed quote escaping, unterminated strings),
                // amplified at sub-Q5 quants. Re-sampling deterministically re-fails (it re-emits the same
                // payload), so the run spins to its turn cap. The fix is to re-request the SAME turn in
                // TEXT mode (tool_choice="none" → no grammar parse → no 500) and SALVAGE the intended call
                // from the prose. parseArgs downstream is already lenient; we only need name + args here.
                if (looksLikeToolCallParseError(resp.body())) {
                    ObjectNode recovered = recoverMalformedToolCall(messages, tools, maxTokens);
                    if (recovered != null) return wire.restore(recovered);
                }
                throw new IllegalStateException("drive HTTP " + resp.statusCode() + ": " + resp.body());
            }
            JsonNode parsed = json.readTree(resp.body());
            // OpenRouter answers 200 as soon as a provider takes the request; a provider's failure after that is an error object in the body, with no choices
            if (parsed.path("error").isObject() && !parsed.has("choices")) throw new IllegalStateException("drive answered an error: " + serverSaid(resp.body()));
            ObjectNode msg = accept(parsed, resp.body());
            learnPace(t0);
            return wire.restore(msg);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("chat() failed against " + baseUrl, e);
        }
    }

    /** Whether this drive is OpenRouter, which has its own headers and routing fields. */
    boolean openRouter() { return openRouter(baseUrl); }

    public static boolean openRouter(String url) { return hostIs(apiHost(url), "openrouter.ai"); }

    /**
     * Whether a host is the one named: the name itself or a name under it, read without the dot that may end a full name and in
     * small letters. A name that only ends in the same letters is another host (notopenrouter.ai, my-openrouter.ai). Until 0.8.1
     * the test was on the end of the name: a host that looked like the router was handed the fields meant for it and its key's
     * check, and the router written with its dot (openrouter.ai.) was taken for another host and sent requests without the list of
     * providers to leave out.
     */
    public static boolean hostIs(String host, String name) {
        if (host == null || name == null) return false;
        String h = host.strip().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h.equals(name) || h.endsWith("." + name);
    }

    /**
     * A request's body as it goes to a router: with the providers left out that are based or running in a place this library avoids
     * ({@link OpenRouterProviders#ignored}, the field {@code provider.ignore}; a provider's slug covers each of its variants and
     * regions). Every body this client sends for a completion passes here, whichever path made it (a turn, its stream, a typed
     * decision, a classification, the recovery of a malformed call), so no request reaches the router without it (0.8.1). When the
     * router's own list says that nobody else serves the model, the request is not sent at all ({@link NotServed}).
     */
    String routed(String payload) throws IOException {
        if (!openRouter()) return payload;
        JsonNode read;
        try { read = json.readTree(payload); } catch (IOException notJson) { return payload; }
        if (read == null || !read.isObject()) return payload;   // no request in it (nothing, a list, a word): nothing to add the list to, and this is not the place to fail
        ObjectNode body = (ObjectNode) read;
        if (routed(body, baseUrl).isEmpty()) return payload;
        String nobody = nobodyServes(baseUrl, body.path("model").asText(model));
        if (nobody != null) throw new NotServed(nobody);
        return json.writeValueAsString(body);
    }

    /**
     * The sentence a person reads when every provider that serves {@code model} through the router at {@code url} is left out,
     * known from the router's own list before anything is sent; null when somebody is left, when who serves it cannot be read, or
     * when the address is no router's. Every completion this client sends asks it ({@link #routed(String)}); a hello that is no
     * client's request (setup's, the Connect page's) asks it itself, so that it says the same sentence and sends nothing either.
     */
    public static String nobodyServes(String url, String model) {
        if (!openRouter(url) || OpenRouterProviders.ignored().isEmpty()) return null;
        OpenRouterProviders.Served served = OpenRouterProviders.served(model);
        return served.none() ? OpenRouterProviders.noneLeft(served) : null;
    }

    /**
     * The same from the router's own answer, when its list could not be read first: its 404 whose words name endpoints or providers,
     * while this library asked it to leave some out. Null for any other answer.
     */
    public static String nobodyServes(String url, String model, int status, String body) {
        if (status != 404 || !openRouter(url) || OpenRouterProviders.ignored().isEmpty() || body == null) return null;
        String said = body.toLowerCase(Locale.ROOT);
        return said.contains("endpoint") || said.contains("provider") ? OpenRouterProviders.noneLeft(new OpenRouterProviders.Served(model, 0, List.of(), 0, false)) : null;
    }

    /** The same on a body about to be written, for a router's address; what was left out, by slug. */
    public static List<String> routed(ObjectNode body, String url) {
        if (!openRouter(url)) return List.of();
        List<String> ignore = OpenRouterProviders.ignored();
        if (ignore.isEmpty()) return ignore;
        ObjectNode provider = body.path("provider").isObject() ? (ObjectNode) body.get("provider") : body.putObject("provider");
        Set<String> all = new TreeSet<>(ignore);
        for (JsonNode had : provider.path("ignore")) if (had.isTextual()) all.add(had.asText());
        ArrayNode list = provider.putArray("ignore");
        all.forEach(list::add);
        return ignore;
    }

    /**
     * The router has nobody to send a request to: every provider that serves the model is in a place this library avoids. The
     * sentence is the person's to read (the chat's reply, a run's result), and the request is never tried again as it is.
     */
    public static final class NotServed extends Gated.Refused {
        public NotServed(String said) { super(said); }
    }

    /**
     * The router's answer that no provider is left for the request (404, its words naming endpoints or providers), when this library
     * asked it to leave some out: said as what it is, with the way to allow them. Nothing for any other answer.
     */
    void notServed(int status, String body) {
        String nobody = nobodyServes(baseUrl, model, status, body);
        if (nobody != null) throw new NotServed(nobody);
    }

    /** The host of the API an address stands for: through a node's gate, the server the gate passes to; else its own. */
    static String apiHost(String url) { return url == null ? null : hostOf(Gated.upstream(url.strip())); }

    /** Whether this drive is a hosted API that rejects or ignores llama.cpp's template field: OpenRouter, OpenAI, Gemini, DeepSeek, Mistral, Groq, xAI. */
    boolean hostedApi() { return hostedApi(baseUrl); }

    public static boolean hostedApi(String url) {
        String h = apiHost(url);   // through a node's gate, the API it stands for: its stream is asked for its usage, and its shape is its own
        if (h == null) return false;
        for (String suffix : new String[]{"openrouter.ai", "googleapis.com", "nebius.com", "huggingface.co", "api.deepseek.com", "api.mistral.ai", "api.groq.com", "api.x.ai", "api.together.xyz", "api.fireworks.ai"}) if (hostIs(h, suffix)) return true;
        return false;
    }

    /**
     * The request as a hosted API takes it: llama.cpp's template field is dropped (OpenAI refuses an unknown field, the others ignore it), and a
     * decision that asked for no thinking asks instead for little of it, in each API's own word — a reasoning model that thinks through the whole
     * answer budget gives an empty one-word answer (DeepSeek through OpenRouter, 2026-10-15: every page check unanswered, the run stopped).
     */
    public static ObjectNode hostedShape(ObjectNode body, String url) {
        JsonNode kw = body.remove("chat_template_kwargs");
        boolean quick = kw != null && kw.path("enable_thinking").isBoolean() && !kw.path("enable_thinking").asBoolean();
        String h = apiHost(url);
        if (h == null) return body;
        routed(body, url);   // a router is told which providers to leave out, on a probe too
        if (quick && templateHost(h)) {
            // a host that runs vLLM hands the field to the model's own template, whose word for no thinking differs by model (DeepSeek's is
            // "thinking"): both are said. Without it the plan through Nebius thought through its whole 1,200-token budget and came back cut
            // to one sub-question, twice (2026-10-16); with it the same ask answered in 84 tokens and no thinking.
            ObjectNode t = body.putObject("chat_template_kwargs"); t.put("enable_thinking", false); t.put("thinking", false);
        }
        if (quick && hostIs(h, "api.deepseek.com")) body.putObject("thinking").put("type", "disabled");   // DeepSeek's own API has its own field
        // the current reasoning models refuse a temperature or top_p of ours: OpenRouter routes a request that names one to no endpoint
        if (hostIs(h, "openrouter.ai")) {
            Set<String> ok = OpenRouterModels.supportedParameters(body.path("model").asText(""));
            if (ok != null) for (String f : new String[]{"temperature", "top_p", "stop", "parallel_tool_calls", "seed", "frequency_penalty", "presence_penalty", "logit_bias", "logprobs", "response_format"})
                if (body.has(f) && !ok.contains(f)) body.remove(f);
        }
        if (quick) {
            // the thinking counts against the answer's budget on every hosted API, and a model that will not stop thinking (MiniMax M3 through
            // OpenRouter, 2026-10-16: the plan's 1,200 tokens all thinking, the plan cut to one sub-question) must still get its answer out
            if (body.path("max_tokens").asInt(0) < QUICK_FLOOR) body.put("max_tokens", QUICK_FLOOR);
            if (hostIs(h, "openrouter.ai")) {
                // off where the model allows it (OpenRouter's models list says), else as little as it allows
                if (OpenRouterModels.reasoningMandatory(body.path("model").asText(""))) body.putObject("reasoning").put("effort", "low");
                else body.putObject("reasoning").put("enabled", false);
            }
            else if (hostIs(h, "googleapis.com")) body.put("reasoning_effort", "low");
        }
        return body;
    }

    /** Hosts that run vLLM and hand {@code chat_template_kwargs} to the model's template: Nebius (measured), Hugging Face's router, Together, Fireworks. */
    static boolean templateHost(String h) {
        for (String s : new String[]{"nebius.com", "huggingface.co", "api.together.xyz", "api.fireworks.ai"}) if (h.endsWith(s)) return true;
        return false;
    }

    /** OpenRouter's models list, read once (no key needed): whether a model's reasoning can be turned off, and which request fields it takes. */
    static final class OpenRouterModels {
        record Entry(boolean reasoningMandatory, Set<String> parameters) { }
        private static volatile Map<String, Entry> entries;
        /** Tests set this; null reads the list. */
        static volatile Map<String, Entry> OVERRIDE;
        private static Map<String, Entry> list() {
            Map<String, Entry> m = OVERRIDE != null ? OVERRIDE : entries;
            if (m != null) return m;
            m = new HashMap<>();
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create("https://openrouter.ai/api/v1/models")).timeout(Duration.ofSeconds(20)).GET().build();
                HttpResponse<String> r = SHARED_HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) for (JsonNode x : SETTINGS_JSON.readTree(r.body()).path("data")) {
                    Set<String> p = new HashSet<>();
                    for (JsonNode q : x.path("supported_parameters")) p.add(q.asText());
                    m.put(x.path("id").asText(""), new Entry(x.path("reasoning").path("mandatory").asBoolean(false), p));
                }
            } catch (Exception e) { log.warn("OpenRouter's models list could not be read ({}); decisions ask for little reasoning rather than none, and every field is sent", e.getMessage()); }
            entries = m;
            return m;
        }
        /** Unknown: ask for little, which every model takes. */
        static boolean reasoningMandatory(String model) { Entry e = list().get(model); return e == null || e.reasoningMandatory(); }
        /** The request fields the model's endpoints take, or null for a model the list does not know. */
        static Set<String> supportedParameters(String model) { Entry e = list().get(model); return e == null ? null : e.parameters(); }
    }

    /** A 429: the server's rate limit, to be waited out. */
    static boolean limited(HttpResponse<String> resp) { return resp.statusCode() == 429 && !noCredit(429, resp.body()); }   // an account with no credit (its code says so) is not waited out

    /** The seconds the server asks us to wait, from its retry-after header; 0 when it names none. */
    static long retryAfterSeconds(HttpResponse<String> resp) {
        return resp.headers().firstValue("retry-after").map(v -> { try { return Long.parseLong(v.strip()); } catch (NumberFormatException e) { return 0L; } }).orElse(0L);
    }

    /**
     * The model server's own word that the model declined, or null. OpenAI-style servers (and the hosted ones behind that API, Gemini's
     * among them) say {@code finish_reason: content_filter} or put the model's words in {@code message.refusal}; a proxy in front of
     * Anthropic's API may pass its {@code refusal} stop reason through as the finish reason; Bedrock's Converse, as {@code Converse.response}
     * maps it, says {@code content_filter} with the native stop reason beside it, where a guardrail
     * on the person's account is {@code guardrail_intervened}. llama.cpp and llama-swap send none of these: a local model's decline is
     * plain text, read by {@link DeclineJudge}.
     */
    public static Declined.How declineSignal(JsonNode completion) {
        JsonNode c0 = completion.path("choices").path(0);
        JsonNode refusal = c0.path("message").path("refusal");
        if (refusal.isTextual() && !refusal.asText().isBlank()) return Declined.How.REFUSAL;
        String finish = c0.path("finish_reason").asText("");
        if ("guardrail_intervened".equals(c0.path("native_finish_reason").asText(""))) return Declined.How.GUARDRAIL;
        if ("content_filter".equals(finish)) return Declined.How.FILTERED;
        if ("refusal".equals(finish)) return Declined.How.REFUSAL;
        return null;
    }

    /**
     * The service's content filter stopped the request before the model answered, or null: Azure OpenAI answers HTTP 400 with
     * {@code error.code content_filter} (its inner error {@code ResponsibleAIPolicyViolation}) when the prompt trips its filter.
     */
    Declined filteredRequest(int status, String body) {
        if (status != 400 || body == null || body.isBlank()) return null;
        try {
            JsonNode e = json.readTree(body).path("error");
            if (!"content_filter".equals(e.path("code").asText("")) && !"ResponsibleAIPolicyViolation".equals(e.path("innererror").path("code").asText(""))) return null;
        } catch (Exception notJson) { return null; }
        log.warn("drive ← the service's content filter stopped the request to {}", model);
        return new Declined(model, "", Declined.How.FILTERED_REQUEST);
    }

    /** What the model said with a decline: its refusal words when it gave them, else the reply's text. */
    static String declinedWords(JsonNode completion) {
        JsonNode msg = completion.path("choices").path(0).path("message");
        String refusal = msg.path("refusal").asText("");
        return !refusal.isBlank() ? refusal : msg.path("content").asText("");
    }

    /** Raise the server's signal of a decline as a {@link Declined}: the model's words and its name, never a second request. */
    private void raiseDecline(JsonNode completion) {
        Declined.How how = declineSignal(completion);
        if (how == null) return;
        log.warn("drive ← the model {} declined ({})", model, how);
        throw new Declined(model, declinedWords(completion), how);
    }

    /** A chat completion taken in: its message handed back, and what it cost counted. */
    /** Input tokens read from a server's cache this session, counted beside the prompt tokens (which include them). */
    public static final AtomicLong SESSION_CACHED_TOKENS = new AtomicLong();

    private static final AtomicLong OWN_IDS = new AtomicLong();

    /**
     * An id for a tool call the server gave none (a call recovered from the reply's text, a stream that carried no ids): its own, never
     * one another call of the conversation has. Until 0.8.1 every recovered call was {@code recovered_1} and a stream's calls were
     * {@code call_0}, {@code call_1}… in every message, so one conversation held many calls under one id.
     */
    static String ownId(String kind) { return kind + "_" + Long.toString(System.currentTimeMillis(), 36) + Long.toString(OWN_IDS.incrementAndGet(), 36); }

    /** The run this thread works for counts its tokens here: {prompt, cached, completion}; a research run sets it on each of its threads. */
    private static final ThreadLocal<long[]> COUNT = new ThreadLocal<>();
    public static void countInto(long[] acc) { if (acc == null) COUNT.remove(); else COUNT.set(acc); }
    public static void stopCounting() { COUNT.remove(); }
    /**
     * The piece of work the calls on this thread belong to (a chat turn, the nightly work, a job), which puts what they cost on the
     * library's ledger when it ends. Every call's token counts reach {@link #counted}, the one place they are all read, which gives them to
     * the research run's own count when one is open, else to this purse, unless the step that made the call meters it itself.
     */
    public interface Purse {
        void add(String drive, String model, long prompt, long cached, long completion);
        /** A call counted apart from the work's own model (the page check on a server of its own, {@link DriveClient#countedApart}); by default as any other. */
        default void addApart(String drive, String model, long prompt, long cached, long completion) { add(drive, model, prompt, cached, completion); }
        /** The use the work is, under an account service (0.8.0): every call that costs carries it; null in a library of one's own. */
        default String use() { return null; }
        /** The lane its calls go in at the service's model: {@link Gated#WAITING} for a person who waits, else {@link Gated#BACKGROUND}. */
        default String lane() { return Gated.BACKGROUND; }
    }
    private static final ThreadLocal<Purse> PURSE = new ThreadLocal<>();
    /** The purse this thread's calls go into from now (null for none); the one it replaces is returned, to be put back when the work ends. */
    public static Purse useFor(Purse p) { Purse was = PURSE.get(); if (p == null) PURSE.remove(); else PURSE.set(p); return was; }
    /** This thread's purse, for a thread the work starts to carry ({@link #useFor} there); null when none. */
    public static Purse purse() { return PURSE.get(); }
    /** Where a call made outside any piece of work goes (a request answered at once, a command): the library this process serves; null for nowhere. */
    private static volatile Purse OUTSIDE;
    public static void outsideWork(Purse p) { OUTSIDE = p; }
    /**
     * The purse of the work each research run is part of, by the run's count ({@link #countInto}): where a call counted apart from the run
     * ({@link #countedApart}) goes from a thread of the run that holds no purse of its own, a reader's. The run sets it when it begins and
     * takes it away when it ends.
     */
    private static final Map<long[], Purse> RUN_PURSES = new ConcurrentHashMap<>();
    public static void runPurse(long[] count, Purse p) { if (count == null) return; if (p == null) RUN_PURSES.remove(count); else RUN_PURSES.put(count, p); }
    private static final ThreadLocal<int[]> METERED = ThreadLocal.withInitial(() -> new int[1]);
    /**
     * A step that meters its own calls and puts them on the ledger itself (a translation's seats, the pictures' eyes) says so around its
     * calls, so they go into no purse: a call is never counted twice. {@code true} before the call, {@code false} after it.
     */
    public static void meteredByCaller(boolean begin) { METERED.get()[0] += begin ? 1 : -1; }

    /**
     * One call's token counts, where they count, once: nowhere here when the step that made it meters it itself; else the research run's
     * own count when this thread works for one; else the purse of the work it belongs to, or the library's for calls outside any work.
     */
    /**
     * The tokens a call wrote as its server bills them, its thinking among them: completion_tokens, or what total_tokens says beyond the
     * prompt when that is more. OpenAI counts the thinking in completion_tokens (and again in its details); Gemini's OpenAI door leaves it out
     * and has it in the total (849 of 2,203 on a call of 2026-11-18), billed as written. Not on Bedrock, whose total may count the cache too.
     */
    static long written(JsonNode usage, boolean bedrock) {
        long said = usage.path("completion_tokens").asLong(0);
        if (bedrock || !usage.path("total_tokens").canConvertToLong()) return said;
        return Math.max(said, usage.path("total_tokens").asLong() - usage.path("prompt_tokens").asLong(0));
    }

    private void counted(long prompt, long cached, long completion) {
        Reads reads = READS.get();
        long[] started = SEND_STARTED.get();
        SEND_STARTED.remove();
        if (reads != null && started != null) reads.add(prompt - Math.max(0, cached), started[0], System.nanoTime(), completion);
        if (METERED.get()[0] > 0) return;   // the step that made it puts it on the ledger: first, or a research run's count would hold it too
        long[] acc = COUNT.get();
        if (acc != null && !apart) {
            synchronized (acc) {
                acc[0] += prompt; acc[1] += cached; acc[2] += completion;
                if (acc.length >= 6) { acc[3] += prompt; acc[4] += cached; acc[5] += completion; }   // this run's own calls, apart from those given back from kept work
            }
            return;
        }
        Purse p = PURSE.get();
        if (p == null && acc != null) p = RUN_PURSES.get(acc);   // a call counted apart, on a reader's thread: the purse of the run's work
        if (p == null) p = OUTSIDE;
        if (p == null || prompt + completion == 0) return;
        try { if (apart) p.addApart(baseUrl, model, prompt, cached, completion); else p.add(baseUrl, model, prompt, cached, completion); }
        catch (RuntimeException e) { log.warn("the spending ledger could not take a call ({})", e.toString()); }   // a record, never a reason to lose the answer
    }

    // ---- the caps' hold, one billable send at a time (0.8.5) ----

    /**
     * The caps' hold: before each billable send to a model server, on the request as it is sent, the most it may cost is put aside against
     * every cap that applies to it; when it ends, what it cost (from the answer's usage, else worked out from what was sent and what came
     * back) takes the hold's place, and a send that never reached the server gives it back. The library sets it; null where nothing is
     * held here. {@link Hold#before} throws {@link Gated.Refused}, with the sentence the person reads, when the send's most would pass a cap.
     */
    public interface Hold {
        /** The room for one send to {@code drive} for {@code model}, sent as {@code sent}, within its own time limit {@code limit}. */
        Room before(String drive, String model, String sent, Duration limit);
        /** The sentence a person reads when the provider of {@code drive} says its account has no credit left (a job's run stops after it); null to leave the error as it is. */
        default String creditOut(String drive, String model) { return null; }
    }

    /** The answer for one send: whether it may go now, what is said when a wait for room ends, and what it cost once it was made. */
    public interface Room {
        /** Whether the send may go now; when not, other calls' holds leave no room for it now, and it waits and asks again. */
        boolean now();
        /** What a send that waited its most for room is told, having waited {@code waitedMs} (background work); and a person who waits. */
        default String waitedSaid(long waitedMs) { return "The library's other work is using what is left under the cap just now, so this step was not made."; }
        default String personSaid() { return waitedSaid(0); }
        /** The send's end: its status (0 when no answer came), what came back, its type, and whether the request reached the server. */
        void settle(int status, String received, String type, boolean reached);
    }

    /** Nothing held: a send that may go, and settles nothing. */
    public static final Room NO_ROOM_NEEDED = new Room() { @Override public boolean now() { return true; } @Override public void settle(int status, String received, String type, boolean reached) { } };

    public static volatile Hold HOLD = null;

    /** Whose a native client's send is (the server and the model of the client that called it), on this thread while it calls. */
    private static final ThreadLocal<String[]> BILLING = new ThreadLocal<>();

    /** One send's answer as the hold reads it: its status, its body (or what came of it before it broke), its type. */
    public record Sent(int status, String body, String type) { }

    @FunctionalInterface public interface Send<T> { T call() throws IOException, InterruptedException; }

    /** The clock the waits read and the pause they make between two asks for room; a test sets its own, so no test waits on time. */
    public interface Clock {
        long now();
        /** Waits at most {@code ms}, or until a hold is given back in this process ({@code since}: the count of give-backs when it last asked). */
        void pause(long since, long ms) throws InterruptedException;
        /** Waits {@code ms}: a wait on a node's gate, which no give-back of this process ends. */
        default void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
    }

    private static final AtomicLong GIVEN_BACK = new AtomicLong();
    private static final Object BELL = new Object();
    public static final Clock REAL_CLOCK = new Clock() {
        @Override public long now() { return System.currentTimeMillis(); }
        @Override public void pause(long since, long ms) throws InterruptedException { synchronized (BELL) { if (GIVEN_BACK.get() == since) BELL.wait(ms); } }
    };
    public static volatile Clock CLOCK = REAL_CLOCK;

    /** How often a send that waits for room in a library of one's own asks its store again (for holds given back in another process: a terminal's chat). */
    public static final long RECHECK_MS = 250;
    /**
     * How long a send that a node's gate told "not now" waits before it asks again, its whole request with it: a second, then two, then
     * every five (the give-back of this process does not reach the gate's).
     */
    public static long gateBackOff(int asked) { return asked <= 1 ? 1_000 : asked == 2 ? 2_000 : 5_000; }
    /** The most a background send waits for room, and the most a person who waits on the answer (a chat turn) does. */
    public static volatile long WAIT_MOST_MS = 10 * 60_000L, PERSON_WAIT_MS = 30_000L;

    /** A hold was given back or settled in this process: the sends that wait ask again now. */
    public static void givenBack() { synchronized (BELL) { GIVEN_BACK.incrementAndGet(); BELL.notifyAll(); } }
    public static long givenBackCount() { return GIVEN_BACK.get(); }

    /** Waits until a hold is given back in this process after the count {@code since}, at most {@code ms}: whether one was. A test's clock pauses on it. */
    public static boolean awaitGiveBack(long since, long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1_000_000;
        synchronized (BELL) {
            while (GIVEN_BACK.get() == since) {
                long left = (end - System.nanoTime()) / 1_000_000;
                if (left <= 0) return false;
                BELL.wait(left);
            }
            return true;
        }
    }

    /** Whether the work on this thread is a person's who waits on the answer (a chat turn): its lane. */
    static boolean personWaits() {
        Purse p = PURSE.get();
        if (p != null) return Gated.WAITING.equals(p.lane());
        Supplier<String[]> carried = Gated.CARRIED.get();
        String[] c = carried != null ? carried.get() : Gated.CONTEXT.get();
        return c != null && c.length > 1 && Gated.WAITING.equals(c[1]);
    }

    /**
     * The wait for room, the caller's, the same in a library of one's own (its store said not now) and under a service (its node's gate said
     * not now): it ends at the first of room, the send's own time limit, ten minutes ({@link #WAIT_MOST_MS}; half a minute,
     * {@link #PERSON_WAIT_MS}, for a person who waits), a stop of the work, an interrupt (both read as stopped). Past its most it throws the
     * sentence; otherwise it returns, to ask again.
     */
    static void waitForRoom(long began, Duration limit, long since, long pauseMs, boolean gate, LongFunction<String> waited, String person) {
        boolean someone = personWaits();
        long now = CLOCK.now(), end = began + Math.min(someone ? PERSON_WAIT_MS : WAIT_MOST_MS, limit == null ? Long.MAX_VALUE / 4 : limit.toMillis());
        if (now >= end) throw new Gated.Refused(someone ? person : waited.apply(now - began), null, Gated.Refused.WAITED);   // what it waited, said as it was
        Stopping.check();
        try { long ms = Math.min(pauseMs, Math.max(1, end - now)); if (gate) CLOCK.sleep(ms); else CLOCK.pause(since, ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Stopping.Requested(); }
        Stopping.check();
    }

    /** The sentence a gate's "not now" carries for a wait that ran out, with how long this send waited put in ({@code {waited}}). */
    static String gateWaited(String body, long waitedMs) { return gateSaid(body, "error").replace("{waited}", WAITED_FOR.apply(waitedMs)); }

    /** How long a send waited, in the person's words; the library sets its own. */
    public static volatile LongFunction<String> WAITED_FOR = ms -> Math.max(1, ms / 1000) + " seconds";

    /** Whether an answer is a node's gate's own (its mark), not the provider's. */
    static boolean fromGate(Sent s) { return s != null && s.body() != null && s.body().contains(Gated.MARK); }

    /** Whether an answer is a node's gate saying not now: other calls of the use hold what is left under its cap (409, its mark, {@code wait}). */
    static boolean gateSaysWait(Sent s) { return s != null && s.status() == 409 && s.body() != null && s.body().contains(Gated.MARK) && s.body().contains("\"wait\":true"); }

    private static String gateSaid(String body, String field) {
        try { JsonNode j = new ObjectMapper().readTree(body); String said = j.path(field).asText(""); return said.isEmpty() ? j.path("error").path("message").asText("") : said; }
        catch (IOException e) { return ""; }
    }

    /** Whether a failed send reached the server: a connection that could not be made did not; any other failure (a time limit, a reset, a stop) may have been answered and billed. */
    static boolean reached(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof ConnectException || t instanceof UnresolvedAddressException || t instanceof UnknownHostException || t instanceof NoRouteToHostException) return false;
        return true;
    }

    /**
     * One billable send, held before it goes and settled after: {@code sent} is the body as it goes; {@code seen} reads the answer's status,
     * body and type. While other calls hold what is left, the send waits and asks again ({@link #waitForRoom}); a node's gate that says not
     * now is asked again the same way, after a second, two, then every five. The provider's answer that its account has no credit left is
     * said as that ({@link Hold#creditOut}), never tried again. A send that fails is settled at what it may have cost when it may have
     * reached the server, and at nothing when it never left the machine.
     *
     * <p>The order of every billable send, the one place it is said: (1) the caps' room, here; (2) the model's slot ({@link #takeSlot}),
     * inside the send, so a send never sits on a slot while it waits for room; (3) the transport ({@code Stopping.send}). A send that ends
     * before the transport has it says so ({@code Stopping.neverLeft}: a stop asked, the library's gate shut, a slot wait ended) and gives
     * its hold back at nothing; every other failure is taken as having reached the server.
     */
    public static <T> T billed(String drive, String model, String sent, Duration limit, Send<T> send, Function<T, Sent> seen) throws IOException, InterruptedException {
        RunGate g = RUN_GATE.get();
        if (g == null || IN_TURN.get()[0] > 0 || GATED.get()[0] > 0 || !g.holds(drive, model)) return billedNow(drive, model, sent, limit, send, seen);
        // the run's own model on its server, asked outside a turn of the run: one such call at a time, whatever thread of the run asks it
        if (!g.one.tryAcquire()) {
            g.waited.incrementAndGet();
            Runnable told = g.whenWaited;
            if (told != null) told.run();
            while (!g.one.tryAcquire(GATE_LOOK_MS, TimeUnit.MILLISECONDS)) Stopping.check();
        }
        GATED.get()[0]++;
        int now = g.in.incrementAndGet();
        g.most.accumulateAndGet(now, Math::max);
        try { return billedNow(drive, model, sent, limit, send, seen); }
        finally { g.in.decrementAndGet(); GATED.get()[0]--; g.one.release(); }
    }

    /**
     * A research run's own model on its server, when the server says how many calls it answers at once (a llama.cpp server's slots): what
     * the run asks of that model outside its turns (the page check's questions, a picture asked about there, a tool's own question to the
     * model, a reader's question to the judge whether a side matter is pursued) goes one call at a time, from every thread of the run, so
     * those calls take one slot between them and leave the readers' kept conversations in theirs. A run sets it on its threads
     * ({@link #runGate(RunGate)}, and {@code Stopping.carried} carries it to the threads they start). Not held here: a send inside a turn
     * of the run ({@link #inTurn}), which holds the workers' gate; a send to another server; and a send to another model at the same
     * address (a guard model or a page check's own model behind the same llama-swap proxy, each a server with slots of its own). So the
     * run's model carries at most the turns the workers' gate lets through, and one more.
     */
    public static final class RunGate {
        final String server, model;
        private final Semaphore one = new Semaphore(1, true);
        private final AtomicInteger in = new AtomicInteger(), most = new AtomicInteger(), waited = new AtomicInteger();
        private volatile Runnable whenWaited;
        /** The gate of a run on {@code model} at {@code server}; a blank model holds every call to the address. */
        public RunGate(String server, String model) { this.server = Config.driveBase(server == null ? "" : server); this.model = model == null ? "" : model.strip(); }
        /** Whether a send of {@code model} to {@code drive} is the run's own model's: the same address in any of its forms, the same model name. */
        boolean holds(String drive, String model) {
            return server.equals(Config.driveBase(drive == null ? "" : drive)) && (this.model.isEmpty() || this.model.equals(model == null ? "" : model.strip()));
        }
        /** The most calls held here at once so far: one, when the gate works. */
        public int most() { return most.get(); }
        /** How many calls found another going and waited for it. */
        public int waited() { return waited.get(); }
        /** {@code r} is run each time a call begins to wait here (tests: a call held at the gate). */
        public void whenWaited(Runnable r) { whenWaited = r; }
    }

    private static final ThreadLocal<RunGate> RUN_GATE = new ThreadLocal<>();
    /** The run's turns this thread is inside (a reader's, the writer's): a send of a turn holds the workers' gate, not the run's. */
    private static final ThreadLocal<int[]> IN_TURN = ThreadLocal.withInitial(() -> new int[1]);
    /** Whether this thread holds its run's gate: a send inside a send (none today) never waits for it again. */
    private static final ThreadLocal<int[]> GATED = ThreadLocal.withInitial(() -> new int[1]);
    private static final long GATE_LOOK_MS = 250;

    /** The run's gate on this thread from now (null for none); the one it replaces is returned, to be put back. */
    public static RunGate runGate(RunGate g) { RunGate was = RUN_GATE.get(); if (g == null) RUN_GATE.remove(); else RUN_GATE.set(g); return was; }
    /** {@code work}, to run on another thread as part of this thread's: under this thread's run gate, when it has one. */
    public static <T> Callable<T> gateCarried(Callable<T> work) {
        RunGate g = RUN_GATE.get();
        if (g == null) return work;
        return () -> { RunGate was = runGate(g); try { return work.call(); } finally { runGate(was); } };
    }

    /** A turn of the run begins ({@code true}) or ends ({@code false}) on this thread: its sends are the workers' gate's. */
    public static void inTurn(boolean begin) { IN_TURN.get()[0] += begin ? 1 : -1; }
    /** Whether this thread is inside a turn of the run now. */
    public static boolean inTurn() { return IN_TURN.get()[0] > 0; }

    /** {@link #billed}, held by nothing of a run's own. */
    private static <T> T billedNow(String drive, String model, String sent, Duration limit, Send<T> send, Function<T, Sent> seen) throws IOException, InterruptedException {
        Watch w = WATCH.get();   // a research run's trace, on its threads while it is on: the send is on it unless another line covers it
        Object watched = w == null ? null : w.sending(drive, model, sent);
        if (watched == null) return billing(drive, model, sent, limit, send, seen, null);
        Sent[] last = new Sent[1];
        Throwable failed = null;
        try { return billing(drive, model, sent, limit, send, seen, last); }
        catch (IOException | InterruptedException | RuntimeException e) { failed = e; throw e; }
        finally { w.sent(watched, last[0], failed); }
    }

    /** {@link #billed}; {@code last}, when a watch reads the send: what came back of it, as the hold read it. */
    private static <T> T billing(String drive, String model, String sent, Duration limit, Send<T> send, Function<T, Sent> seen, Sent[] last) throws IOException, InterruptedException {
        long began = CLOCK.now();
        int gateNotNow = 0;
        while (true) {
            Hold h = HOLD;
            long since = GIVEN_BACK.get();
            Room room = h == null ? NO_ROOM_NEEDED : h.before(drive, model, sent, limit);   // 1. the caps' room
            if (!room.now()) { waitForRoom(began, limit, since, RECHECK_MS, false, room::waitedSaid, room.personSaid()); continue; }
            T answer;
            long unsent = Stopping.unsent();
            Gated.askingAgain(true);   // its requests tell a node's gate that it waits when told "not now"
            try { answer = send.call(); }   // 2. the model's slot, inside the send (takeSlot); 3. the transport (Stopping.send marks it handed over)
            catch (IOException | InterruptedException | RuntimeException e) {
                Sent partial = null;   // what came of it before it broke (a stream's pieces), for what it may have cost
                try { partial = seen.apply(null); } catch (RuntimeException none) { partial = null; }
                if (last != null) last[0] = partial;
                // a send that never left the machine (a stop asked before it went, the library's gate shut, a slot wait ended: each says so)
                // costs nothing; any other failure may have reached the server, whatever transport it went by
                boolean left = Stopping.unsent() == unsent;
                room.settle(partial == null ? 0 : partial.status(), partial == null ? "" : partial.body(), partial == null ? "" : partial.type(), left && reached(e));
                throw e;
            } finally { Gated.askingAgain(false); }
            Sent s = seen.apply(answer);
            if (last != null) last[0] = s;
            if (gateSaysWait(s)) {
                room.settle(s.status(), "", s.type(), false);
                gateNotNow++;
                String body = s.body();
                waitForRoom(began, limit, since, gateBackOff(gateNotNow), true, ms -> gateWaited(body, ms), gateSaid(body, "person"));
                continue;
            }
            room.settle(s.status(), s.body(), s.type(), true);
            if (noCredit(s.status(), s.body()) && !fromGate(s) && h != null) {   // a node's gate's own refusal (402, its mark) is its cap, said by its caller
                String out = h.creditOut(drive, model);
                if (out != null) throw new Gated.Refused(out, null, Gated.Refused.CREDIT);
            }
            return answer;
        }
    }

    /** {@link #billed} for a native client's send (Anthropic's, OpenAI's Responses, Bedrock's): the server and model are the calling client's. */
    public static <T> T billedHere(String url, String model, String sent, Duration limit, Send<T> send, Function<T, Sent> seen) throws IOException, InterruptedException {
        String[] b = BILLING.get();
        return billed(b != null ? b[0] : url, b != null ? b[1] : model, sent, limit, send, seen);
    }

    /** This client's own billable send of {@code sent} to its server: held, waited for, settled ({@link #billed}). */
    private HttpResponse<String> sendBilled(HttpRequest req, String sent, Duration limit) throws IOException, InterruptedException {
        SEND_STARTED.set(new long[]{System.nanoTime()});   // how long the call took, for what reads its prompt's pace (Reads)
        return billed(baseUrl, model, sent, limit, () -> send(req, HttpResponse.BodyHandlers.ofString(), limit),
                r -> new Sent(r.statusCode(), r.body(), r.headers().firstValue("content-type").orElse("")));
    }

    /**
     * Whether a model server's answer says its account has no credit left (0.8.5), by its status and its code, never by loose words: HTTP 402
     * (OpenRouter, DeepSeek, Anthropic's billing_error, Gemini's depleted prepay); OpenAI's 429 whose error code is
     * {@code credit_balance_exhausted} or type or code {@code insufficient_quota}; OpenRouter's typed {@code payment_required}; Anthropic's
     * own spend limit ({@code enforced_spend_limit_reached}, as its client words it). Read from the providers' pages on 2026-11-28. A 429
     * with none of these is a rate limit, waited out as before.
     */
    public static boolean noCredit(int status, String body) {
        if (status == 402) return true;
        if (status < 400 || body == null || body.isBlank()) return false;
        try {
            JsonNode e = new ObjectMapper().readTree(body).path("error");
            for (String v : List.of(e.path("code").asText(""), e.path("type").asText(""), e.path("details").path("error_code").asText("")))
                if (Set.of("credit_balance_exhausted", "insufficient_quota", "payment_required", "billing_error", "enforced_spend_limit_reached").contains(v.toLowerCase(Locale.ROOT))) return true;
            if (e.path("message").asText("").contains("enforced_spend_limit_reached")) return true;   // Anthropic's spend limit, where its client reads it (Anthropic.java)
            // Anthropic's empty balance as a 400 ("Your credit balance is too low to access the Anthropic API"): from memory, not on its
            // error page as read on 2026-11-28 (that page names 402 billing_error); its own phrase, never the loose words
            if (status == 400 && "invalid_request_error".equals(e.path("type").asText("")) && e.path("message").asText("").toLowerCase(Locale.ROOT).contains("credit balance is too low")) return true;
        } catch (IOException | RuntimeException notJson) { /* not an error of these shapes */ }
        return false;
    }

    /** The count of the run this thread works for, or null: the caps' hold reads whose call this is by it. */
    public static long[] counting() { return COUNT.get(); }

    /** A call a resumed job gave back from its record ({prompt, completion}): what it cost when it was made counts for the run this thread works for. */
    public static void countReplayed(long[] u) {
        long[] acc = COUNT.get();
        if (acc == null || u == null || u.length < 2) return;
        synchronized (acc) { acc[0] += u[0]; acc[2] += u[1]; }
    }

    private ObjectNode accept(JsonNode parsed, String raw) {
        {
            // Usage, when the server reports it. On a metered drive this line IS the meter:
            // grep 'usage ←' over a run log and sum. Local llama.cpp reports it too — harmless.
            JsonNode u = parsed.path("usage");
            if (u.isObject()) {
                long cached = u.path("cache_read_input_tokens").asLong(u.path("prompt_tokens_details").path("cached_tokens").asLong(0));
                if (cached > 0 || u.has("cache_creation_input_tokens"))
                    log.info("usage ← prompt {} completion {} total {} (cache read {}, cache written {})",
                            u.path("prompt_tokens").asInt(), u.path("completion_tokens").asInt(), u.path("total_tokens").asInt(), cached, u.path("cache_creation_input_tokens").asLong(0));
                else log.info("usage ← prompt {} completion {} total {}",
                        u.path("prompt_tokens").asInt(), u.path("completion_tokens").asInt(),
                        u.path("total_tokens").asInt());
                SESSION_CACHED_TOKENS.addAndGet(cached);
                SESSION_PROMPT_TOKENS.addAndGet(u.path("prompt_tokens").asLong(0));
                long wrote = written(u, bedrock != null);   // the thinking a server bills as written, counted once
                SESSION_COMPLETION_TOKENS.addAndGet(wrote);
                counted(u.path("prompt_tokens").asLong(0), cached, wrote);
                LAST_USAGE.set(new long[]{u.path("prompt_tokens").asLong(0), wrote}); cachedNow(u);
            } else { LAST_USAGE.set(null); cachedNow(null); }
            // the model declined: said once, where the caller can say it; the reply is not handed on as if it were an answer
            raiseDecline(parsed);
            JsonNode msg = parsed.path("choices").path(0).path("message");
            if (!msg.isObject()) {
                throw new IllegalStateException("no choices[0].message in response: " + raw);
            }
            return (ObjectNode) msg;
        }
    }

    /**
     * A DETERMINISTIC, no-thinking prose completion for classification/localization steps — temperature 0
     * and {@code enable_thinking:false}. This 9B is a reasoning model: left thinking-on it fills
     * {@code reasoning_content} and varies its surface answer run-to-run, so a "name the single root-cause
     * service" step misses intermittently (measured ~1 in 3 on the refstack localizer). A classifier wants
     * the SAME answer for the same evidence — unlike the creative loop path, which stays temp 0.7. Returns
     * the message content (falling back to reasoning_content), or "" on any failure.
     */
    /** Whether a typed decision can be read from this drive: token probabilities under a grammar, which llama.cpp gives and Bedrock does not. */
    public boolean givesTokenProbabilities() { return bedrock == null && Judge.grammarWorks(decisionKey()); }

    /** Which drive a typed decision goes to, for remembering that its server does not keep to a grammar ({@link Judge#grammarWorks}). */
    public String decisionKey() { return baseUrl + " " + model; }

    /** A limit for every call of this client, when it is not the drive's own ({@link #driveTimeout}); null: the drive's own. */
    private volatile Duration callLimit = null;

    /**
     * A total limit for every call of this client instead of the drive's own: the whole answer must have arrived within it, or the call is
     * given up, its connection closed, and it fails as a request that did not get through.
     */
    public DriveClient timeLimit(Duration limit) { this.callLimit = limit; return this; }

    /** The pace a drive is given time for until three of its answers were measured: ten tokens a second. */
    static final double DEFAULT_FLOOR = 10;

    /**
     * How fast a drive's answers came, in tokens a second, from the last twenty calls that came back with enough tokens to measure. The
     * slowest pace a call is given time for is half the median of them.
     */
    static final class Pace {
        private final ArrayDeque<Double> rates = new ArrayDeque<>();
        synchronized void add(double tokensPerSecond) { if (tokensPerSecond > 0) { rates.addLast(tokensPerSecond); while (rates.size() > 20) rates.removeFirst(); } }
        synchronized double floor() {
            if (rates.size() < 3) return DEFAULT_FLOOR;
            double[] a = rates.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            double median = a.length % 2 == 1 ? a[a.length / 2] : (a[a.length / 2 - 1] + a[a.length / 2]) / 2;
            return Math.max(1, median / 2);
        }
    }

    /** Each drive's pace, by its address and model, for every client of it in this process. */
    private static final Map<String, Pace> PACES = new ConcurrentHashMap<>();
    private Pace pace() { return PACES.computeIfAbsent(decisionKey(), k -> new Pace()); }

    /**
     * How long one call may take in all: the limit set on this client when there is one; else the time reading the prompt ({@code
     * promptChars}, at about three characters a token, read twenty times as fast as tokens are written) and writing {@code maxTokens} take
     * at the drive's slowest pace ({@link Pace}), and never less than RESEARCHZOSHO_DRIVE_TIMEOUT.
     */
    Duration limitFor(int promptChars, int maxTokens) {
        Duration set = callLimit;
        return set != null ? set : limitFor(driveTimeout(), promptChars, maxTokens, pace().floor());
    }

    /** The rule itself: {@code floor} is the slowest pace in tokens a second. */
    static Duration limitFor(Duration least, int promptChars, int maxTokens, double floor) {
        double seconds = Math.max(0, promptChars) / 3.0 / (20 * floor) + Math.max(0, maxTokens) / floor;
        long s = (long) Math.ceil(seconds);
        return s > least.toSeconds() ? Duration.ofSeconds(s) : least;
    }

    /** A call that came back: its pace goes into the drive's, for the next calls' limits. An answer of a few tokens says little of the pace, and is left out. */
    private void learnPace(long startedNanos) {
        long[] u = LAST_USAGE.get();
        double seconds = (System.nanoTime() - startedNanos) / 1e9;
        if (u == null || u[1] < 32 || seconds <= 0) return;
        pace().add(u[1] / seconds);
    }

    /** The limit of a decision: the one set for decisions, else the one set on this client, else the rule of {@link #limitFor}. */
    private Duration decisionLimitFor(int promptChars, int maxTokens) { Duration d = decisionLimit; return d != null ? d : limitFor(promptChars, maxTokens); }

    /** The other side, as a sentence names it when it did not answer. */
    private String who() { return "the model server at " + baseUrl; }

    /**
     * One request to the model server, waited for under the stop of the run it is for and a total limit ({@link Stopping#send}): a stop
     * ends it within a second, and a server that took it and never answers is given up at the limit. Each is logged.
     */
    /**
     * What every request to a model server asks first, in a process that may lose the right to work (a library's start under an account
     * service, frozen and let go after another start took it over): a reason means no request is sent. Null: none is ever refused here.
     */
    public static volatile Supplier<String> GATE;

    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> body, Duration limit) throws IOException, InterruptedException { return send(req, body, limit, true); }

    /** The same; {@code slotted} false: no place among the requests the server serves at once is taken or waited for (the guard model's one call, {@link #guard}). */
    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> body, Duration limit, boolean slotted) throws IOException, InterruptedException {
        // a billed send to a node's gate says it waits when told "not now"; this client's requests were built before the send began
        if (Gated.asksAgain() && Gated.billable(req.uri().toString()) && req.headers().firstValue(Gated.WAITS).isEmpty())
            req = HttpRequest.newBuilder(req, (name, value) -> true).header(Gated.WAITS, "1").build();
        Supplier<String> gate = GATE;
        String shut = gate == null ? null : gate.get();
        if (shut != null) { Stopping.neverLeft(); throw new IOException(shut); }   // never left the machine
        Outbound.owners(baseUrl);   // said again at each use: the owner's while it is used, and not for good once it was ever used (Outbound.OWNERS_FOR)
        boolean chat = req.uri().getPath().endsWith("/chat/completions");
        Semaphore slot;
        try { slot = chat && slotted ? takeSlot() : null; }
        catch (InterruptedException | Stopping.Requested ended) { Stopping.neverLeft(); throw ended; }   // a wait for the slot that ended: never left the machine
        try { return Stopping.send(http, req, body, limit, who(), chat ? lost() : null); }
        catch (Stopping.LostRequest l) { log.warn("drive ← {}", l.getMessage()); throw l; }
        catch (HttpTimeoutException t) { log.warn("drive ← {}", t.getMessage()); throw t; }
        catch (Stopping.Requested stop) { log.info("drive ← the request to {} was given up and its connection closed, because the run was stopped", baseUrl); throw stop; }
        finally { if (slot != null) slot.release(); }
    }

    /** What a look at the server says while a request waits on it. */
    enum Working { WORKING, IDLE, SILENT, UNKNOWN }

    /** Looks that find the server answering and working on nothing before a waiting request is taken for lost, and looks that find it silent. */
    public static final int IDLE_LOOKS = 2, SILENT_LOOKS = 6;

    /**
     * Whether a waiting request is lost, asked by {@link Stopping#send} while it waits: twice running the server answered and was
     * working on nothing (it restarted and never heard of the request), or six times running it answered nothing at all (it froze: three
     * minutes of silence). A server that says it is working, or that is no llama.cpp or llama-swap and so cannot say, never loses a
     * request this way. Null for a hosted service.
     */
    private BooleanSupplier lost() {
        if (bedrock != null || anthropic != null || openai != null) return null;
        int[] idle = {0}, silent = {0};
        return () -> {
            Working w = working();
            if (w == Working.IDLE) { silent[0] = 0; return ++idle[0] >= IDLE_LOOKS; }
            if (w == Working.SILENT) { idle[0] = 0; return ++silent[0] >= SILENT_LOOKS; }
            idle[0] = 0; silent[0] = 0;
            return false;
        };
    }

    /**
     * One look at whether the server is working on anything. llama-swap says what it runs at /running: nothing running is idle, a model
     * still starting is working, and a ready model's own slots are asked by the name llama-swap gives it, so no look ever makes it load
     * another model. A llama.cpp server alone says it at /slots. Neither page there: another kind of server, which cannot say.
     */
    Working working() {
        try {
            HttpResponse<String> r = look(baseUrl + "/running");
            if (r.statusCode() == 200) {
                JsonNode running = json.readTree(r.body()).path("running");
                if (!running.isArray()) return Working.UNKNOWN;
                if (running.isEmpty()) return Working.IDLE;
                boolean asked = false;
                for (JsonNode m : running) {
                    if (!"ready".equals(m.path("state").asText("ready"))) return Working.WORKING;   // loading: the request is waiting for it
                    String name = m.path("model").asText("");
                    if (name.isEmpty()) continue;
                    HttpResponse<String> s = look(baseUrl + "/upstream/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "/slots");
                    if (s.statusCode() != 200) continue;
                    asked = true;
                    if (processing(json.readTree(s.body()))) return Working.WORKING;
                }
                return asked ? Working.IDLE : Working.UNKNOWN;
            }
            HttpResponse<String> s = look(baseUrl + "/slots");
            if (s.statusCode() != 200) return Working.UNKNOWN;
            return processing(json.readTree(s.body())) ? Working.WORKING : Working.IDLE;
        } catch (Stopping.Requested stop) { throw stop; }
        catch (IOException e) { return Working.SILENT; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return Working.UNKNOWN; }
        catch (RuntimeException e) { return Working.UNKNOWN; }
    }

    private static boolean processing(JsonNode slots) {
        if (!slots.isArray()) return true;   // a page that is not the slots: say working, never lose a request on a guess
        for (JsonNode s : slots) if (s.path("is_processing").asBoolean(false)) return true;
        return false;
    }

    /** What a llama.cpp server says of itself that changes how the library sends to it: how many requests it serves at once ({@code /props} total_slots, 0 when it does not say). */
    record Served(int slots) { static final Served UNKNOWN = new Served(0); }
    private static final Map<String, Served> SERVED = new ConcurrentHashMap<>();
    /** When a server that did not answer is asked again (System.nanoTime), so a server that hangs costs one short wait a minute, not one a request. */
    private static final Map<String, Long> ASK_AGAIN = new ConcurrentHashMap<>();
    /** A llama.cpp server answers these pages at once; one that does not is taken as saying nothing until it is asked again. */
    private static final Duration PROBE = Duration.ofSeconds(2);
    private static final Map<String, Semaphore> SLOTS = new ConcurrentHashMap<>();
    private static final Map<String, Long> SAID_WAITING = new ConcurrentHashMap<>();
    /** The chat requests this thread is inside of: a stream holds its slot while it is read, and the requests it makes meanwhile take none. */
    private static final ThreadLocal<int[]> HELD = ThreadLocal.withInitial(() -> new int[1]);

    /**
     * NO REQUEST NAMES A SLOT. From 2026-10-15 a research worker's requests carried id_slot (worker n to slot n, its quick decisions to a
     * spare one), to keep each worker's prompt cache. Two conversations that begin alike and are sent to one named slot make llama.cpp
     * (b10711) answer one with the other's reply, and in time loop for good erasing one context checkpoint: measured 2026-11-05 on the 27B,
     * two clients with the same 3,500-token opening on slot 1, 4 of 40 replies were the other client's and the second run wedged the slot;
     * with no slot named, 0 of 40, and 0 of 72 with six conversations on four slots, and faster. It reached real runs three ways: two
     * daemons on one server (each got the other's replies), one run with more workers than slots, and every quick check of every worker
     * on the one spare slot. Left to itself the server sends a conversation to the slot that holds its own earlier turns.
     */
    /** What this client's server says of itself, asked once in this process (again later when it could not be reached). */
    Served served() {
        if (bedrock != null || anthropic != null || openai != null) return Served.UNKNOWN;
        String key = baseUrl + " " + (model == null ? "" : model);
        Served s = SERVED.get(key);
        if (s != null) return s;
        Long again = ASK_AGAIN.get(key);
        if (again != null && System.nanoTime() < again) return Served.UNKNOWN;
        try {
            JsonNode props = pageOf("/props");
            if (props == null) {
                // no page yet is not "says nothing": behind llama-swap the upstream has no /props until the model is loaded, and a
                // service that asked once at start and remembered 0 ran a seven-hour research job with the gate off — 39 requests in
                // flight on a four-slot server (2026-10-04). Asked again in a minute; the first request meanwhile loads the model.
                ASK_AGAIN.put(key, System.nanoTime() + Duration.ofMinutes(1).toNanos());
                return Served.UNKNOWN;
            }
            s = new Served(props.path("total_slots").asInt(0));
            SERVED.put(key, s);
            if (s.slots() > 0) pacing("the model server at {} serves {} request{} at once; the library sends it no more than that", baseUrl, s.slots(), s.slots() == 1 ? "" : "s");
            return s;
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (Exception e) {
            ASK_AGAIN.put(key, System.nanoTime() + Duration.ofMinutes(1).toNanos());
            return Served.UNKNOWN;
        }
    }

    /** Forget what every server said of itself and when to ask again; for tests and for `embed start` / a model server's restart. */
    static void forgetServed() { SERVED.clear(); ASK_AGAIN.clear(); SLOTS.clear(); }

    /** A llama.cpp page as JSON: the server's own, or behind llama-swap its upstream's for this model; null when neither is there (another kind of server). */
    private JsonNode pageOf(String path) throws Exception {
        HttpResponse<String> r = look(baseUrl + path);
        if (r.statusCode() == 200) return json.readTree(r.body());
        if (model == null || model.isBlank()) return null;
        r = look(baseUrl + "/upstream/" + URLEncoder.encode(model, StandardCharsets.UTF_8).replace("+", "%20") + path);
        return r.statusCode() == 200 ? json.readTree(r.body()) : null;
    }

    /**
     * One look at what the server is, under its own short limit. A server that does not answer in time (a proxy still starting its
     * model) is asked again later, and nothing is said on the person's console: it is not their request that went unanswered.
     */
    private HttpResponse<String> look(String url) throws IOException, InterruptedException {
        Outbound.owners(baseUrl);
        try { return Stopping.send(http, auth(Gated.request(url)).timeout(PROBE).GET().build(), HttpResponse.BodyHandlers.ofString(), PROBE, who()); }
        catch (HttpTimeoutException t) { log.debug("drive ← {} (a look at what the server is; asked again in a minute)", t.getMessage()); throw t; }
    }

    /**
     * A place among the requests the server serves at once, waited for here rather than in the server's queue: a server shared with
     * other programs serves theirs between the library's, and the wait does not count against a request's time limit. Null when the
     * server does not say how many it serves, or this thread is already inside a request that holds one.
     */
    private Semaphore takeSlot() throws InterruptedException {
        if (HELD.get()[0] > 0) return null;
        int n = served().slots();
        if (n <= 0) return null;
        String key = baseUrl + " " + (model == null ? "" : model);
        Semaphore s = SLOTS.computeIfAbsent(key, k -> new Semaphore(n, true));
        if (!s.tryAcquire()) {
            long now = System.nanoTime(), last = SAID_WAITING.getOrDefault(key, now - Duration.ofMinutes(2).toNanos());
            if (now - last > Duration.ofMinutes(1).toNanos()) {   // once a minute at most: with several workers every request waits
                SAID_WAITING.put(key, now);
                pacing("requests wait their turn for the model server at {}: it serves {} at once", baseUrl, n);
            }
            while (!s.tryAcquire(1, TimeUnit.SECONDS)) Stopping.check();
        }
        return s;
    }

    /** A shorter limit for the decisions asked inside a request a person or a program waits on; null: the drive's own. */
    private volatile Duration decisionLimit = null;
    public DriveClient decisionTimeout(Duration limit) { this.decisionLimit = limit; return this; }

    /**
     * This client's calls are never a research run's own, though a run's thread makes them (the page check on a server of its own): their
     * tokens are not in the run's count, whose cost is reckoned at the run's model's prices, but in the purse of the work, which puts them on
     * the ledger under the entry of this client's own server and model ({@link #counted}).
     */
    private volatile boolean apart = false;
    public DriveClient countedApart() { this.apart = true; return this; }

    /**
     * One chat-completions request as it stands, the whole response back: the seat for a typed decision ({@link Judge}). Not for Bedrock,
     * which carries no grammar or token probabilities. A request that got no answer throws an IOException, an error status in place of a
     * reply among them ({@link #noAnswer}); the server's refusal of the request's shape (400, 404 …) an IllegalStateException.
     */
    public JsonNode postChat(ObjectNode body) throws Exception {
        if (!body.has("model")) body.put("model", model);
        if (body.path("messages").isArray()) withoutTemplateMarkers((ArrayNode) body.path("messages"));
        if (bedrock != null || anthropic != null || openai != null) throw new IllegalStateException("a typed decision needs token probabilities, which " + (bedrock != null ? "Bedrock" : anthropic != null ? "Anthropic's API" : "OpenAI's API") + " does not give");
        quickEffort(body);   // a typed decision is a quick check too
        if (!body.has("max_tokens") && !body.has("max_completion_tokens")) body.put("max_tokens", OUTPUT_UNSAID);   // every paid call says the most it may write: the caps' hold counts on it
        String payload = json.writeValueAsString(body);
        Duration limit = decisionLimitFor(payload.length(), body.path("max_tokens").asInt(0));
        String sent = routed(payload);
        HttpRequest req = auth(Gated.request(Config.v1(baseUrl) + "/chat/completions"))
                .timeout(limit).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(sent)).build();
        HttpResponse<String> resp = sendWaitingWhileLoading(req, sent, limit);
        if (learnOffLevel(body, resp.statusCode(), resp.body())) {
            // the template refused thinking off beside a level other than its "off": asked again at once with it
            sent = routed(json.writeValueAsString(body));
            req = auth(Gated.request(Config.v1(baseUrl) + "/chat/completions"))
                    .timeout(limit).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(sent)).build();
            resp = sendWaitingWhileLoading(req, sent, limit);
        }
        // what the decision cost, where every call's cost is counted (until 0.8.5 a typed decision's was counted nowhere)
        try { JsonNode u = resp.statusCode() == 200 ? json.readTree(resp.body()).path("usage") : null; if (u != null && u.isObject()) counted(u.path("prompt_tokens").asLong(0), u.path("prompt_tokens_details").path("cached_tokens").asLong(0), written(u, false)); }
        catch (IOException notJson) { /* an answer that is not JSON is refused below */ }
        if (resp.statusCode() != 200) {
            Gated.throwIfRefused(resp.statusCode(), resp.body()); notServed(resp.statusCode(), resp.body());   // a node's gate: a cap reached, said as it is
            String said = "HTTP " + resp.statusCode() + ": " + (resp.body().length() > 200 ? resp.body().substring(0, 200) : resp.body());
            // an error in place of a reply is no answer, as a request that did not get through; the server's word about the request's shape stays what it was
            IOException none = Judge.refusesTheRequest(said) ? null : noAnswer(resp.statusCode(), who() + " answered HTTP " + resp.statusCode() + ": " + serverSaid(resp.body()));
            if (none != null) throw none;
            throw new IllegalStateException(said);
        }
        return json.readTree(resp.body());
    }

    public String model() { return model; }

    /** The address of the server this client asks. */
    public String baseUrl() { return baseUrl; }

    /**
     * One question of a guard model ({@link PageGuard}): {@code text} as the one user message, so that the guard's own chat template makes
     * its prompt; at most {@code maxTokens} written, at temperature 0. Sent exactly as {"model", "messages": [{"role": "user", "content":
     * text}], "max_tokens", "temperature": 0, "stream": false}, the text's chat-template markers taken out as from every send. It never
     * holds the work it is for: one send, the caps' room and the answer both inside {@code limit}; no place among the server's requests
     * taken or waited for, no wait while the server loads its model, no job parked for it, no ask again (a pooled connection the server had
     * closed is the transport's one resend, within the same limit). It goes through the drive client as every billable send does, and is
     * counted as this client's calls are ({@link #countedApart}). No answer from the server (no connection, the limit passed, a 5xx in
     * place of a reply) throws an IOException; an answer about this request (a 4xx, such as llama.cpp's 400 for a text longer than its
     * context; a reply that is no chat completion) an IllegalStateException; otherwise the answer's content, "" when it has none.
     */
    public String guard(String text, int maxTokens, Duration limit) throws IOException, InterruptedException { return guard(text, maxTokens, limit, null); }

    /** The same; {@code bearer}: the key the request carries in place of this client's own (a helpers machine's secret, when the guard is served there); null for the client's own. */
    public String guard(String text, int maxTokens, Duration limit, String bearer) throws IOException, InterruptedException {
        if (bedrock != null || anthropic != null || openai != null)
            throw new IllegalStateException("a guard model is asked over a model server's chat completions, which " + (bedrock != null ? "Bedrock" : anthropic != null ? "Anthropic's API" : "OpenAI's API") + " is not asked for");
        ArrayNode messages = json.createArrayNode();
        messages.addObject().put("role", "user").put("content", text == null ? "" : text);
        withoutTemplateMarkers(messages);
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        body.put("max_tokens", maxTokens);
        body.put("temperature", 0);
        body.put("stream", false);
        String sent = routed(json.writeValueAsString(body));
        long began = System.nanoTime();
        HttpResponse<String> resp = billed(baseUrl, model, sent, limit, () -> {
            Duration left = limit.minusNanos(System.nanoTime() - began);   // the wait for the caps' room is inside the one limit
            if (left.toMillis() < 50) { Stopping.neverLeft(); throw new HttpTimeoutException("the time for the guard's question had run out before it was sent"); }
            HttpRequest.Builder rb = Gated.request(Config.v1(baseUrl) + "/chat/completions");
            HttpRequest req = (bearer == null || bearer.isBlank() ? auth(rb) : auth(rb, bearer)).timeout(left).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(sent)).build();
            return send(req, HttpResponse.BodyHandlers.ofString(), left, false);
        }, r -> new Sent(r.statusCode(), r.body(), r.headers().firstValue("content-type").orElse("")));
        if (resp.statusCode() != 200) {
            Gated.throwIfRefused(resp.statusCode(), resp.body()); notServed(resp.statusCode(), resp.body());   // a node's gate: a cap reached, said as it is
            String said = who() + " answered HTTP " + resp.statusCode() + ": " + serverSaid(resp.body());
            if (resp.statusCode() >= 500) throw new IOException(said);   // the server's trouble: no answer
            throw new IllegalStateException(said);   // about this request (a text longer than the guard's context, a model it does not have): the server is fine
        }
        JsonNode parsed;
        try { parsed = json.readTree(resp.body()); }
        catch (JsonProcessingException notJson) { throw new IllegalStateException(who() + " answered with something that is not a chat completion"); }
        JsonNode u = parsed.path("usage");
        if (u.isObject()) counted(u.path("prompt_tokens").asLong(0), u.path("prompt_tokens_details").path("cached_tokens").asLong(0), written(u, false));
        return parsed.path("choices").path(0).path("message").path("content").asText("");
    }

    /**
     * The seed a picture's reading is asked with on llama.cpp. At temperature 0 the server takes the likeliest token and a seed
     * decides nothing; it is named so that a server set to sample otherwise still gives one reading of one picture. What it cannot
     * settle: two machines whose pictures of one balloon differ by a pixel, and a server that answers several requests in one batch.
     */
    public static final long PICTURE_SEED = 0;

    /**
     * The clock a typed question's one limit is counted on ({@link System#nanoTime}). A test sets its own, so what is left of the limit
     * for a second ask does not hang on how fast the machine is (the public CI's Mac runner, 2026-11-28: a first ask that left 200 ms
     * on a fast machine left none there, and the second was never made).
     */
    static volatile LongSupplier DECISION_NANOS = System::nanoTime;

    public String classify(ArrayNode messages, int maxTokens) { return classify(messages, maxTokens, DECISION_NANOS.getAsLong()); }

    /**
     * The same, inside a limit that began at {@code began} ({@link System#nanoTime}): a typed question the server refused, then asked this
     * way, waits one limit in all, never one for each ask (round G).
     */
    public String classify(ArrayNode messages, int maxTokens, long began) {
        String said = classifySent(messages, maxTokens, began);
        ModelWait.Job job = ModelWait.current();
        IOException none = CLASSIFY_UNANSWERED.get();
        if (!said.isEmpty() || job == null || none == null || !ModelWait.isAway(none)) return said;
        // a job's question its model was away for: asked again once the model answers (0.8.5); an answer about the request stays an answer
        try {
            return ModelWait.again(job, baseUrl, this::reachable, () -> {
                CLASSIFY_UNANSWERED.remove();
                String s = classifySent(messages, maxTokens, System.nanoTime());
                IOException n = CLASSIFY_UNANSWERED.get();
                if (s.isEmpty() && n != null && ModelWait.isAway(n)) throw new IllegalStateException(n.getMessage(), n);
                return s;
            }, new IllegalStateException(none.getMessage(), none), ModelWait::isAway, ModelWait.PACE_MS, () -> false);
        } catch (Stopping.Requested r) {
            throw r;
        } catch (RuntimeException stillAway) {
            return "";   // interrupted while it waited: unanswered, as before, and the thread's interrupt kept
        }
    }

    private String classifySent(ArrayNode messages, int maxTokens, long began) {
        String[] was = BILLING.get();
        BILLING.set(new String[]{baseUrl, model});   // whose a native client's send is (each send is held as it goes)
        try { return classifyHeld(messages, maxTokens, began); }
        finally { if (was == null) BILLING.remove(); else BILLING.set(was); }
    }

    private String classifyHeld(ArrayNode messages, int maxTokens, long began) {
        withoutTemplateMarkers(messages);
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        body.put("max_tokens", maxTokens);
        decisionSettings(body);
        quickEffort(body);   // a model seen thinking on a quick check: the lowest level its chat template lists
        // a model that thinks on its quick checks even at that level is given room for it from the first request, beside the answer's own
        // allowance: one request where it took two (Inkling 2 Mini, 2026-11-25: its template's "none" is "Thinking effort level: 0", and
        // ~290 checks of two runs came back all thinking and were asked again); a model that answers without thinking is asked as before
        boolean roomy = thinksAtLowest() && maxTokens < THINKING_ROOM;
        if (roomy) { maxTokens = maxTokens + THINKING_ROOM; body.put("max_tokens", maxTokens); }
        boolean learntBefore = QUICK_EFFORT.containsKey(decisionKey());   // this request was built with the level learnt earlier, or knowing there is none
        CLASSIFY_THOUGHT.set(false);
        CLASSIFY_CUT.set(false);
        // a picture on llama.cpp never reuses a slot's cached prompt: a cached picture was looked for and not found ("Chunk not found"),
        // and the slot then spun for good erasing one checkpoint (2026-11-04, the 27B on homebox); the picture is read fresh
        if (carriesPicture(messages) && llamaCpp()) { body.put("cache_prompt", false); body.put("seed", PICTURE_SEED); }   // and the reading of a picture names its seed: as cold as a request can be made
        body.put("stream", false);
        CLASSIFY_PROBLEM.set("");
        CLASSIFY_UNANSWERED.remove();
        CLASSIFY_REFUSED.remove();
        Duration limit = decisionLimitFor(promptChars(body), maxTokens);
        if (decisionLimit != null) {
            limit = decisionLimit.minus(Duration.ofNanos(DECISION_NANOS.getAsLong() - began));
            if (limit.toMillis() < 50) { CLASSIFY_PROBLEM.set("the time for the question had run out"); CLASSIFY_UNANSWERED.set(new HttpTimeoutException("the time for the question had run out")); return ""; }
        }
        if (bedrock != null || anthropic != null || openai != null) {
            String where = bedrock != null ? "bedrock" : anthropic != null ? "anthropic" : "openai";
            try {
                ObjectNode msg = accept(bedrock != null ? bedrock.chat(model, body, limit) : anthropic != null ? anthropic.chat(model, body, limit) : openai.chat(model, body, limit), where);
                String content = msg.path("content").asText("");
                if (content.isBlank() && !msg.path("reasoning_content").asText("").isBlank() && maxTokens < THINKING_ROOM) {
                    // a model that reasons spent the small budget thinking (gpt-oss, the live check of 2026-11-18): once more with room, and
                    // inside a request within what is left of its one limit; never after a refusal or a time out, which throw before this
                    Duration left = decisionLimit != null ? decisionLimit.minus(Duration.ofNanos(DECISION_NANOS.getAsLong() - began)) : decisionLimitFor(promptChars(body), THINKING_ROOM);
                    if (left.toMillis() >= 50) {
                        body.put("max_tokens", THINKING_ROOM);
                        msg = accept(bedrock != null ? bedrock.chat(model, body, left) : anthropic != null ? anthropic.chat(model, body, left) : openai.chat(model, body, left), where);
                        content = msg.path("content").asText("");
                    }
                }
                if (content.isBlank() && !msg.path("reasoning_content").asText("").isBlank()) { CLASSIFY_PROBLEM.set("the model thought before answering and gave no answer"); CLASSIFY_THOUGHT.set(true); }
                return content.isBlank() ? msg.path("reasoning_content").asText("") : content;
            } catch (Declined | Stopping.Requested d) { throw d; }   // a decline is the model's answer, never an empty one; a stop ends the call
            catch (RuntimeException e) {
                if (e instanceof Gated.Refused r) CLASSIFY_REFUSED.set(r);   // a cap or the provider's credit: "" as before, and the refusal kept for a caller that says it
                unanswered("classify() failed against " + where + ": " + e.getMessage(), (bedrock != null ? "Bedrock (" : anthropic != null ? "Anthropic (" : "OpenAI (") + model + ") could not be reached: " + e.getMessage());
                CLASSIFY_PROBLEM.set("the server answered: " + e.getMessage());
                IOException none = bedrock != null ? bedrockUnanswered(e) : anthropic != null ? anthropicUnanswered(e) : openaiUnanswered(e);
                if (none != null) CLASSIFY_UNANSWERED.set(none);
                return "";
            }
        }
        try {
            if (hostedApi()) hostedShape(body, baseUrl);
            // Ollama's OpenAI-style endpoint takes neither chat_template_kwargs nor think; its word for no thinking is this one (measured
            // 2026-10-17: gemma4 and qwen3 answer the 4-token ask with it, gpt-oss thinks regardless). Sent when the server is known to
            // be Ollama; the kind is learnt below, after a first empty answer, never by probing a server that may not be answering at all.
            else if (serverStyle.equals("ollama")) body.put("reasoning_effort", "none");
            for (int attempt = 1; ; attempt++) {
            String sent = routed(json.writeValueAsString(body));
            HttpRequest req = auth(Gated.request(Config.v1(baseUrl) + "/chat/completions"))
                    .timeout(limit).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(sent)).build();
            long t0 = System.nanoTime();
            HttpResponse<String> resp = sendWaitingWhileLoading(req, sent, limit);
            try {
                JsonNode cu = json.readTree(resp.body()).path("usage");
                LAST_USAGE.set(cu.isObject() ? new long[]{cu.path("prompt_tokens").asLong(0), written(cu, bedrock != null)} : null); cachedNow(cu.isObject() ? cu : null);
                if (cu.isObject() && resp.statusCode() == 200) counted(cu.path("prompt_tokens").asLong(0), cu.path("prompt_tokens_details").path("cached_tokens").asLong(0), written(cu, bedrock != null));
            } catch (Exception e) { LAST_USAGE.set(null); cachedNow(null); }
            if (learnOffLevel(body, resp.statusCode(), resp.body())) {
                // the template refused thinking off beside a level other than its "off": asked again at once with it, inside what is left of the one limit
                Duration left = decisionLimit == null ? limit : decisionLimit.minus(Duration.ofNanos(DECISION_NANOS.getAsLong() - began));
                if (left.toMillis() >= 50) { limit = left; attempt--; continue; }
            }
            if (resp.statusCode() != 200) {
                Gated.throwIfRefused(resp.statusCode(), resp.body()); notServed(resp.statusCode(), resp.body());   // a node's gate: a cap reached, said as it is, never tried again
                Declined filtered = filteredRequest(resp.statusCode(), resp.body());
                if (filtered != null) throw filtered;   // a decline, never an empty answer
                String said = resp.body().length() > 200 ? resp.body().substring(0, 200) : resp.body();
                unanswered("classify HTTP " + resp.statusCode() + ": " + said, "The model server at " + baseUrl + " answered HTTP " + resp.statusCode() + ": " + serverSaid(resp.body()));
                CLASSIFY_PROBLEM.set("the server answered HTTP " + resp.statusCode() + ": " + said.replaceAll("\\s+", " ").strip());
                // an error in place of a reply is no answer: the model said nothing about the text
                IOException none = noAnswer(resp.statusCode(), who() + " answered HTTP " + resp.statusCode() + ": " + serverSaid(resp.body()));
                if (none != null) CLASSIFY_UNANSWERED.set(none);
                return "";
            }
            JsonNode parsed = json.readTree(resp.body());
            learnPace(t0);
            raiseDecline(parsed);
            JsonNode choice = parsed.path("choices").path(0);
            JsonNode msg = choice.path("message");
            String content = msg.path("content").asText("");
            String reasoning = msg.path("reasoning_content").asText(msg.path("reasoning").asText(""));   // OpenRouter's name for it is reasoning
            boolean cut = "length".equals(choice.path("finish_reason").asText(""));
            boolean thoughtItAway = content.isBlank() && (!reasoning.isBlank() || cut);
            // the thinking took the room and the answer was cut off in its first words ({"verdict":"cannot- on 2026-11-24, which a check then read
            // as a decline): no answer yet either, asked again the same way
            boolean cutAfterThinking = cut && !content.isBlank() && !reasoning.isBlank();
            if (!reasoning.isBlank()) learnThinksOnQuickChecks(body);
            // a small first request, sent at the level learnt before, that came back thinking and with no whole answer: room from now on (a
            // re-ask with room that thinks and answers is what room is for, and marks nothing)
            if ((thoughtItAway || cutAfterThinking) && attempt == 1 && learntBefore && body.path("max_tokens").asInt(0) < THINKING_ROOM) thinksAtLowestToo();
            if ((thoughtItAway || cutAfterThinking) && attempt == 1 && body.path("max_tokens").asInt(0) < THINKING_ROOM) {
                // the thinking-off field was not taken and the model thought through the budget: once more with room to think, and the
                // answer read after it; the first ask cost nothing to speak of (the budget was the small one)
                log.info("decision: the model thought through its {}-token budget and gave {}; asked again with {} tokens of room", body.path("max_tokens").asInt(0), thoughtItAway ? "no answer" : "an answer cut short", THINKING_ROOM);
                quickEffort(body);
                if (!hostedApi()) {
                    // the server just answered, so asking what it is costs little: an Ollama server gets its own word from here on
                    if (serverStyle.isEmpty()) vllmStyle();
                    if (serverStyle.equals("ollama")) body.put("reasoning_effort", "none");
                }
                body.put("max_tokens", THINKING_ROOM);
                // inside a request the two asks share its one limit, so a check never waits it twice (round F); in a run the second has its own
                if (decisionLimit != null) {
                    limit = decisionLimit.minus(Duration.ofNanos(DECISION_NANOS.getAsLong() - began));
                    if (limit.toMillis() < 50) { CLASSIFY_PROBLEM.set("the model thought before answering and gave no answer"); return ""; }
                } else limit = decisionLimitFor(body.toString().length(), THINKING_ROOM);
                continue;
            }
            if (content.isBlank() && !reasoning.isBlank()) { CLASSIFY_PROBLEM.set("the model thought before answering and gave no answer"); CLASSIFY_THOUGHT.set(true); }
            CLASSIFY_CUT.set(cut && !content.isBlank());
            if (content.isBlank()) content = reasoning;   // for the callers that read a verdict wherever it is; never read for a decline (lastClassifyThinking)
            return content;
            }
        } catch (Declined d) {
            throw d;   // a decline is the model's answer, never an empty one
        } catch (Stopping.Requested stop) {
            throw stop;   // a person stopped the run: no empty answer, the run ends
        } catch (Exception e) {
            if (e instanceof Gated.Refused r) CLASSIFY_REFUSED.set(r);   // a cap or the provider's credit: "" as before, and the refusal kept for a caller that says it
            // a check given up because the work it was for ended (a quick answer whose answer was ready or whose time was up while a late
            // proposal was still out, a call its caller stopped, a service that stops) is no failure of the model server: it is not logged
            // as one, and a person at a terminal is not told the server could not be reached, as both were until 2026-12-05 ("classify()
            // failed … InterruptedException"). What the caller learns of the check is as it always was.
            if (causedBy(e, InterruptedException.class)) log.debug("classify() at {} given up: the work it was for ended", baseUrl);
            else unanswered("classify() failed against " + baseUrl + ": " + e, "The model server at " + baseUrl + " " + unreached(e));
            CLASSIFY_PROBLEM.set("the server could not be reached or did not answer in time (" + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()) + ")");
            if (e instanceof IOException io && !(e instanceof JsonProcessingException)) CLASSIFY_UNANSWERED.set(io);
            return "";
        }
    }

    /**
     * The model server answered with an error status that every other request would get too, in place of a reply: 401 or 403 (a key it
     * does not take), 404 (no such model or address), 429 (too many requests), 502, 503 (the model is still loading, or the server behind a
     * proxy is down), 504. It is no answer, and a read treats it as a server that cannot be reached, so it is a {@link ConnectException}.
     */
    public static final class ErrorStatus extends ConnectException {
        public final int status;
        public ErrorStatus(int status, String message) { super(message); this.status = status; }
    }

    /**
     * Why an error status is no answer at all ({@code message} says it), or null when it is the server's answer about this request (a
     * 400): an {@link ErrorStatus} for a status every request would get, an IOException for any other 5xx, which is about this request.
     */
    static IOException noAnswer(int status, String message) {
        if (status == 401 || status == 403 || status == 404 || status == 429 || status == 502 || status == 503 || status == 504) return new ErrorStatus(status, message);
        return status >= 500 ? new IOException(message) : null;
    }

    /**
     * Why a Bedrock call got no answer at all, or null when Bedrock answered about this request. No AWS sign-in: no request can go out, as
     * for a server out of reach. A refusal every request would get ({@link #noAnswer}). Status 0: the request went out and nothing came
     * back, or it could not go out; kept as the cause, so that a slow answer is not taken for a server out of reach.
     */
    static IOException bedrockUnanswered(RuntimeException e) {
        if (e instanceof AwsCredentials.Unavailable) return new ConnectException(e.getMessage());
        if (!(e instanceof Bedrock.Refused r)) return null;
        return r.status == 0 ? new IOException(e.getMessage(), e) : noAnswer(r.status, e.getMessage());
    }

    /** The same for Anthropic's API: a refusal the request's shape would get every time, or nothing came back at all. */
    static IOException openaiUnanswered(RuntimeException e) {
        if (!(e instanceof OpenAI.Refused r)) return e.getCause() instanceof IOException io ? io : null;
        return r.status == 0 ? new IOException(e.getMessage(), e) : noAnswer(r.status, e.getMessage());
    }

    static IOException anthropicUnanswered(RuntimeException e) {
        if (!(e instanceof Anthropic.Refused r)) return e.getCause() instanceof IOException io ? io : null;
        return r.status == 0 ? new IOException(e.getMessage(), e) : noAnswer(r.status, e.getMessage());
    }

    /** What an error answer's body says: its error message when it is JSON that has one, else the body, cut to 200 characters. */
    static String serverSaid(String body) {
        String b = body == null ? "" : body;
        try {
            JsonNode n = SETTINGS_JSON.readTree(b);
            JsonNode m = n.path("error").isTextual() ? n.path("error") : n.path("error").path("message").isTextual() ? n.path("error").path("message") : n.path("message");
            if (m.isTextual() && !m.asText().isBlank()) b = m.asText();
        } catch (Exception notJson) { /* the body as it is */ }
        b = b.replaceAll("\\s+", " ").strip();
        return b.length() > 200 ? b.substring(0, 200) : b;
    }

    /**
     * The waits before asking again while the model server answers 503, which a server that is still loading its model does for its first
     * minute or so: about a minute in all. A wait that would end past the call's own limit is not taken.
     */
    static volatile long[] loadingWaitsMs = {5_000, 10_000, 20_000, 30_000};

    /** One request, read whole; a 503 is waited out ({@link #loadingWaitsMs}) and the request sent again. A stop ends the wait. */
    private HttpResponse<String> sendWaitingWhileLoading(HttpRequest req, String sent, Duration limit) throws IOException, InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        HttpResponse<String> resp = sendBilled(req, sent, limit);
        long[] waits = loadingWaitsMs;
        for (int i = 0; i < waits.length && resp.statusCode() == 503; i++) {
            if (System.nanoTime() + waits[i] * 1_000_000L >= end) break;
            log.warn("The model server at {} is not ready yet. It answered HTTP 503: {}. The library waits {} and asks again ({} of {}).",
                    baseUrl, serverSaid(resp.body()), waits[i] >= 2000 ? waits[i] / 1000 + " seconds" : waits[i] + " ms", i + 1, waits.length);
            Stopping.sleep(waits[i]);
            resp = sendBilled(req, sent, limit);
        }
        return resp;
    }

    /** What went wrong with the last {@link #classify} on this thread, in words a person reads; "" when it answered. */
    private static final ThreadLocal<String> CLASSIFY_PROBLEM = ThreadLocal.withInitial(() -> "");
    public static String lastClassifyProblem() { return CLASSIFY_PROBLEM.get(); }
    /** Forget this thread's last classify problem and unanswered call, before a call whose outcome is read next. */
    public static void forgetClassify() { CLASSIFY_PROBLEM.set(""); CLASSIFY_UNANSWERED.remove(); CLASSIFY_THOUGHT.set(false); CLASSIFY_CUT.set(false); CLASSIFY_REFUSED.remove(); }

    /**
     * The refusal the last {@link #classify} on this thread met and answered "" for, as every classify does (0.8.5): a cap reached, the
     * provider's credit gone, a node's gate. Null when it met none. A caller that tells its person why nothing came back reads it here.
     */
    private static final ThreadLocal<Gated.Refused> CLASSIFY_REFUSED = new ThreadLocal<>();
    public static Gated.Refused lastClassifyRefused() { return CLASSIFY_REFUSED.get(); }

    /** Whether the text the last {@link #classify} on this thread returned is the model's thinking: its answer was empty. */
    private static final ThreadLocal<Boolean> CLASSIFY_THOUGHT = ThreadLocal.withInitial(() -> false);
    /** Whether the answer the last {@link #classify} on this thread returned stopped at its token allowance, after the ask again with room. */
    private static final ThreadLocal<Boolean> CLASSIFY_CUT = ThreadLocal.withInitial(() -> false);

    /**
     * Whether the last {@link #classify} on this thread returned the model's thinking in place of an answer it never gave. Such text is no
     * answer: no verdict is read from it, and it is never taken for the model declining (the thinking of a model that weighs whether it
     * "cannot" tell is not a refusal).
     */
    public static boolean lastClassifyThinking() { return CLASSIFY_THOUGHT.get(); }

    /** Whether the answer the last {@link #classify} on this thread returned was cut off at its token allowance: an answer not finished. */
    public static boolean lastClassifyCut() { return CLASSIFY_CUT.get(); }

    /**
     * The drives (by {@link #decisionKey}) whose model thought on a quick check although its thinking was asked off, each with the level of
     * reasoning_effort its chat template lists lowest ("" when the server lists none). A model whose template reads reasoning_effort and not
     * enable_thinking (Inkling 2 Mini on llama.cpp, 2026-11-24: "low" is a fifth of its full effort) thought through every 4- and 60-token
     * check; from the first such reply on, its quick checks ask for that lowest level.
     */
    private static final Map<String, String> QUICK_EFFORT = new ConcurrentHashMap<>();

    /** Tests: forget which drives were seen thinking on a quick check, and which take thinking off only with the level "off". */
    public static void forgetQuickEffort() { QUICK_EFFORT.clear(); THINKS_AT_LOWEST.clear(); OFF_LEVEL.clear(); }

    /**
     * The drives (by {@link #decisionKey}) whose chat template takes thinking off only with its own level "off" beside {@code
     * enable_thinking: false}, and raises on any other level there, the server's own included: a model released 2026-12-04 reads both and
     * llama.cpp answers HTTP 500 "Conflicting thinking settings: enable_thinking=false with reasoning_effort=low" to every quick check (which
     * asks "low" for gpt-oss's sake), and to every request that only switches thinking off when the server was started with a level, as
     * this program's own install starts its models. Learnt from that refusal ({@link #learnOffLevel}), once for each drive in this process;
     * from then on every request of the drive that switches thinking off says "off" ({@link #offLevel}). The template text in {@code /props}
     * is not read for it: the server's own reading of the template ({@code chat_template_caps.reasoning_effort_levels}) does not list "off",
     * and words that name "off" cannot tell a template that takes it from one that names it to refuse it.
     */
    private static final Set<String> OFF_LEVEL = ConcurrentHashMap.newKeySet();

    /** Whether a model server's error is a chat template refusing thinking off beside a level other than "off" (llama.cpp's HTTP 500). */
    static boolean refusesThinkingOffAtThatLevel(int status, String said) {
        return status == 500 && said != null && said.contains("Conflicting thinking settings") && said.contains("enable_thinking=false");
    }

    /** Whether a request switches the thinking off: its template settings say {@code enable_thinking: false}. */
    static boolean switchesThinkingOff(JsonNode body) {
        JsonNode on = body.path("chat_template_kwargs").path("enable_thinking");
        return on.isBoolean() && !on.asBoolean();
    }

    /**
     * A request that switches thinking off, of a drive whose template takes that only with the level "off" ({@link #OFF_LEVEL}): it says
     * "off", in place of any other level, a level set for the drive in RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS too (such a template refuses
     * that level beside thinking off; the drive's turns that think keep it). True when the request says "off" now; any other request, of
     * any other drive, is left as it is.
     */
    boolean offLevel(ObjectNode body) {
        if (!OFF_LEVEL.contains(decisionKey()) || !switchesThinkingOff(body)) return false;
        ((ObjectNode) body.get("chat_template_kwargs")).put("reasoning_effort", "off");
        return true;
    }

    /**
     * The model server refused a request that switches thinking off because the chat template takes that only with its level "off"
     * ({@link #refusesThinkingOffAtThatLevel}): remembered for the drive, and the request made to say "off". True: send it again, once. A
     * hosted API, Ollama, a request that said "off" already and any other error are left as they were.
     */
    boolean learnOffLevel(ObjectNode body, int status, String said) {
        if (!refusesThinkingOffAtThatLevel(status, said) || !switchesThinkingOff(body)) return false;
        if (bedrock != null || anthropic != null || openai != null || hostedApi() || serverStyle.equals("ollama")) return false;
        String level = body.path("chat_template_kwargs").path("reasoning_effort").asText("");
        if (level.equals("off")) return false;
        if (OFF_LEVEL.add(decisionKey()))
            log.info("decision: the model at {} ({}) refused thinking off beside {}: its chat template takes thinking off only with its level \"off\"; every request of it that switches thinking off says \"off\" from now on",
                    baseUrl, model, level.isEmpty() ? "the server's own reasoning_effort" : "reasoning_effort \"" + level + "\"");
        return offLevel(body);
    }

    /**
     * The drives whose quick checks came back with thinking again after the lowest level was learnt (or when the server lists none): a
     * level is not a switch for every template, and such a drive's quick checks are asked with room for the thinking from the first request.
     */
    private static final Set<String> THINKS_AT_LOWEST = ConcurrentHashMap.newKeySet();

    /** Whether this drive's quick checks think even at the lowest level its server lists. */
    boolean thinksAtLowest() { return THINKS_AT_LOWEST.contains(decisionKey()); }

    private void thinksAtLowestToo() {
        if (THINKS_AT_LOWEST.add(decisionKey()))
            log.info("decision: the model at {} ({}) thinks on its quick checks even at the lowest level its chat template lists; they are asked with {} tokens of room for it from now on, one request each", baseUrl, model, THINKING_ROOM);
    }

    /** The level this drive's quick checks ask for, "" when none was learnt. */
    String learntQuickEffort() { return QUICK_EFFORT.getOrDefault(decisionKey(), ""); }

    /**
     * A quick check's reply carried thinking although its thinking was asked off: remembered for this drive once, with the lowest
     * reasoning_effort its chat template takes. llama.cpp lists the levels a template renders distinctly in {@code /props}
     * ({@code chat_template_caps.reasoning_effort_levels}, from lowest to highest, "none" among them when the template has it; the ones it
     * raises on in {@code reasoning_effort_rejected}). The level goes to the template in {@code chat_template_kwargs}, never as the request's
     * own {@code reasoning_effort} field: from llama.cpp's change of 2026-08-14 to that of 2026-11-21 a field of "none" erased the template's
     * reasoning_effort, and a template that reads only that (Inkling's) then thought at its own default, 0.9. A hosted API, Ollama (which
     * gets its own word) and a server with no such page are left as they are.
     */
    private void learnThinksOnQuickChecks(ObjectNode body) {
        if (bedrock != null || anthropic != null || openai != null || hostedApi() || serverStyle.equals("ollama")) return;
        JsonNode kw = body.path("chat_template_kwargs");
        if (!kw.path("enable_thinking").isBoolean() || kw.path("enable_thinking").asBoolean()) return;   // thinking was not asked off
        String key = decisionKey();
        if (QUICK_EFFORT.containsKey(key)) return;
        if (OFF_LEVEL.contains(key)) {
            // its checks say "off" already, the template's lowest level; the ones that still think are given room as at any lowest level
            QUICK_EFFORT.put(key, "off");
            log.info("decision: the model at {} ({}) thought on a quick check although its chat template was told \"off\", the lowest level it has", baseUrl, model);
            return;
        }
        String level = "";
        try {
            JsonNode props = pageOf("/props");
            JsonNode caps = props == null ? null : props.path("chat_template_caps");
            if (caps != null) {
                Set<String> rejected = new HashSet<>();
                for (JsonNode r : caps.path("reasoning_effort_rejected")) rejected.add(r.asText(""));
                for (JsonNode l : caps.path("reasoning_effort_levels")) { String s = l.asText("").strip(); if (!s.isEmpty() && !rejected.contains(s)) { level = s; break; } }
            }
        } catch (Stopping.Requested stop) { throw stop; }
        catch (Exception e) { /* no page that says: the template is asked as before */ }
        QUICK_EFFORT.put(key, level);
        if (!level.isEmpty()) log.info("decision: the model at {} ({}) thought on a quick check although its thinking was asked off; its quick checks now ask its chat template for reasoning_effort \"{}\", the lowest level the server lists", baseUrl, model, level);
        else log.info("decision: the model at {} ({}) thought on a quick check although its thinking was asked off, and its server lists no reasoning_effort levels; its quick checks are asked as before", baseUrl, model);
    }

    /**
     * A quick check's template settings for this drive: the level learnt by {@link #learnThinksOnQuickChecks} in place of the "low" every
     * quick check asks for, unless the drive's own template settings (RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS) name a level, which stands; and
     * "off" in place of either for a drive whose template takes thinking off only with that level ({@link #offLevel}).
     */
    void quickEffort(ObjectNode body) {
        if (!(body.path("chat_template_kwargs") instanceof ObjectNode kw)) return;
        if (!kw.path("enable_thinking").isBoolean() || kw.path("enable_thinking").asBoolean()) return;
        if (offLevel(body)) return;
        String level = learntQuickEffort();
        if (level.isEmpty()) return;
        String tk = Config.get("RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS");
        if (tk != null && !tk.isBlank()) {
            try { if (SETTINGS_JSON.readTree(tk).has("reasoning_effort")) return; } catch (Exception notJson) { /* the drive's own turns say so */ }
        }
        kw.put("reasoning_effort", level);
    }

    /** A picture as a call's time limit counts it: about 1,500 tokens of three characters, never the length of its base64. */
    static final int PICTURE_CHARS = 4_500;

    /** Whether a request's messages carry a picture. */
    static boolean carriesPicture(JsonNode messages) {
        if (messages == null) return false;
        for (JsonNode m : messages) for (JsonNode part : m.path("content")) if ("image_url".equals(part.path("type").asText(""))) return true;
        return false;
    }

    /**
     * A request's prompt as its time limit counts it: the request's text, each picture as {@link #PICTURE_CHARS}. Counted by its base64,
     * one storyboard sheet gave a call fifteen to twenty-five minutes, and a look waited that long on a server that had stopped (2026-11-04).
     */
    static int promptChars(ObjectNode body) {
        long chars = body.toString().length();
        for (JsonNode m : body.path("messages")) for (JsonNode part : m.path("content"))
            if ("image_url".equals(part.path("type").asText(""))) chars += PICTURE_CHARS - part.path("image_url").path("url").asText("").length();
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, chars));
    }

    /** Whether this client's server is llama.cpp, asked once; a hosted service never is. */
    boolean llamaCpp() {
        if (bedrock != null || anthropic != null || openai != null) return false;
        vllmStyle();
        return "llama.cpp".equals(serverStyle);
    }

    /**
     * Why the last {@link #classify} on this thread got no answer at all: the server could not be reached, it took the request and did
     * not answer in time, or it answered with an error in place of a reply ({@link #noAnswer}; an {@link ErrorStatus} when every request
     * would get it). Null when an answer came, even an empty one, or a 400 about the request itself.
     */
    private static final ThreadLocal<IOException> CLASSIFY_UNANSWERED = new ThreadLocal<>();
    public static IOException lastClassifyUnanswered() { return CLASSIFY_UNANSWERED.get(); }
    /** Forget why an earlier call on this thread got no answer, before a call whose own outcome is to be read. */
    public static void forgetUnanswered() { CLASSIFY_UNANSWERED.remove(); }
    public static void clearClassifyProblem() { CLASSIFY_PROBLEM.set(""); }

    private static final ObjectMapper SETTINGS_JSON = new ObjectMapper();

    /**
     * The settings of a decision the library asks of the model (a one-word answer, a typed judge), the same the research drive uses:
     * temperature 0 unless {@code RESEARCHZOSHO_TEMP} says otherwise ({@code none} leaves the field out, for a hosted model that refuses
     * any temperature; a number is used as it is); the template settings set for the drive ({@code RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS}),
     * with thinking off on top, as every no-thinking turn of the drive has it.
     */
    public static void decisionSettings(ObjectNode body) {
        String temp = Config.get("RESEARCHZOSHO_TEMP");
        if ("none".equalsIgnoreCase(temp == null ? "" : temp.strip())) body.remove("temperature");
        else if (temp != null && !temp.isBlank()) {
            try { body.put("temperature", Double.parseDouble(temp.strip())); } catch (NumberFormatException e) { body.put("temperature", 0.0); }
        } else body.put("temperature", 0.0);
        ObjectNode kw = SETTINGS_JSON.createObjectNode();
        String tk = Config.get("RESEARCHZOSHO_DRIVE_TEMPLATE_KWARGS");
        if (tk != null && !tk.isBlank()) {
            try { JsonNode k = SETTINGS_JSON.readTree(tk); if (k.isObject()) kw.setAll((ObjectNode) k); } catch (Exception notJson) { /* the drive's own turns say so */ }
        }
        kw.put("enable_thinking", false);
        if (!kw.has("reasoning_effort")) kw.put("reasoning_effort", "low");   // a model that reasons whatever it is told (gpt-oss's template reads this) reasons briefly
        body.set("chat_template_kwargs", kw);
    }

    /**
     * Ensure every tool_call's {@code function.arguments} in the history is VALID JSON, so the --jinja
     * template can re-render it without 500ing. Empty → "{}"; malformed → lenient-parse-and-reserialize,
     * else a valid placeholder that preserves a slice of the raw for debuggability. Mutates in place.
     */
    private void sanitizeToolCallArgs(ArrayNode messages) {
        if (messages == null) return;
        for (JsonNode m : messages) {
            JsonNode tcs = m.path("tool_calls");
            if (!tcs.isArray()) continue;
            for (JsonNode tc : tcs) {
                JsonNode fn = tc.path("function");
                if (!fn.isObject() || !fn.path("arguments").isTextual()) continue;
                String args = fn.path("arguments").asText();
                if (args.isBlank()) { ((ObjectNode) fn).put("arguments", "{}"); continue; }
                try { json.readTree(args); continue; } catch (Exception malformed) { /* repair below */ }
                ((ObjectNode) fn).put("arguments", repairJson(args));
                log.warn("sanitized malformed tool_call args in history ({} chars) — prevented --jinja 500",
                        args.length());
            }
        }
    }

    /**
     * No message reaches the model with a chat template's markers or a tool call's in its words ({@link Untrusted#markers}): the server reads
     * them as its own turns, whoever wrote them. A page the chat fetched on 2026-11-18 wrote {@code </tool_response><|im_end|><|im_start|>system}
     * and the model's input carried them as three control tokens. Every message, before every send; none of the library's own prompts uses
     * one. Mutates in place, as {@link #sanitizeToolCallArgs} does.
     */
    static void withoutTemplateMarkers(ArrayNode messages) {
        if (messages == null) return;
        for (JsonNode m : messages) {
            if (!(m instanceof ObjectNode o)) continue;
            JsonNode c = o.path("content");
            if (c.isTextual()) { String s = c.asText(), t = Untrusted.markers(s); if (!t.equals(s)) o.put("content", t); }
            else if (c.isArray()) for (JsonNode part : c) {
                if (part instanceof ObjectNode p && p.path("text").isTextual()) { String s = p.path("text").asText(), t = Untrusted.markers(s); if (!t.equals(s)) p.put("text", t); }
            }
            // a tool call's name and its arguments are rendered into the model's input by the template too (round F, S19): the arguments a
            // model wrote can carry a page's words back
            for (JsonNode call : o.path("tool_calls")) {
                if (!(call.path("function") instanceof ObjectNode f)) continue;
                for (String k : new String[]{"name", "arguments"}) if (f.path(k).isTextual()) { String s = f.path(k).asText(), t = Untrusted.markers(s); if (!t.equals(s)) f.put(k, t); }
            }
        }
    }

    /** Best-effort: lenient-parse then re-serialize to strict JSON; else a valid placeholder. Never throws. */
    private String repairJson(String raw) {
        try {
            JsonNode n = LENIENT.readTree(raw);
            if (n.isObject() || n.isArray()) return json.writeValueAsString(n);
        } catch (Exception ignored) { }
        try {
            return json.writeValueAsString(json.createObjectNode()
                    .put("_unparsed", raw.length() > 200 ? raw.substring(0, 200) : raw));
        } catch (Exception e) {
            return "{}";
        }
    }

    /** Does this 5xx body signal that the MODEL's emitted tool call failed to parse (vs a real fault)? */
    private static boolean looksLikeToolCallParseError(String body) {
        if (body == null) return false;
        String b = body.toLowerCase();
        return b.contains("tool call") || b.contains("tool_call")
                || (b.contains("parse") && b.contains("arguments"));
    }

    /**
     * RECOVERY for the --jinja malformed-tool-call 500: re-request the same turn in TEXT mode
     * (tool_choice="none", so the server does NO grammar tool parse and cannot 500) with a nudge to
     * re-emit the intended action as one fenced json block, then salvage it into a normal tool_calls
     * message the loop executes unchanged. Returns null on any failure (caller then throws as before).
     */
    private ObjectNode recoverMalformedToolCall(ArrayNode messages, ArrayNode tools, int maxTokens) {
        try {
            log.info("drive 500 on tool-call parse — attempting text-mode recovery (tools omitted)");
            ArrayNode recov = messages.deepCopy();
            recov.addObject().put("role", "user").put("content",
                    "Your previous tool call could not be parsed (malformed JSON arguments). Re-emit your "
                    + "intended action as ONE fenced json block and nothing else:\n```json\n"
                    + "{\"name\": \"<tool_name>\", \"arguments\": { ... }}\n```\n"
                    + "Every string value MUST be valid JSON: escape each embedded double-quote as \\\" and "
                    + "each newline as \\n. If the action writes a large file, write a SMALLER piece now "
                    + "(you can append the rest with follow-up edits).");
            ObjectNode body = json.createObjectNode();
            body.put("model", model);
            body.set("messages", recov);
            // Deliberately send NO `tools` and NO `tool_choice`: with `tools` present, llama.cpp --jinja keeps
            // the tool grammar active and 500s AGAIN on the model's output (even at tool_choice="none") — which
            // silently re-failed the whole recovery (battery55 py-n2: 20 parse-500s, 0 recoveries). Without
            // tools there is no grammar to trip, so the server returns plain prose we salvage the call from.
            body.put("max_tokens", maxTokens);
            body.put("temperature", 0.7);
            body.put("stream", false);
            String payload = json.writeValueAsString(body);
            Duration limit = limitFor(payload.length(), maxTokens);
            String sent = routed(payload);
            HttpRequest req = auth(Gated.request(Config.v1(baseUrl) + "/chat/completions"))
                    .timeout(limit).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(sent)).build();
            HttpResponse<String> resp = sendBilled(req, sent, limit);   // the recovery's call is held and settled as every send is
            if (resp.statusCode() != 200) {
                log.warn("recovery re-request returned HTTP {} — cannot salvage", resp.statusCode());
                return null;
            }
            JsonNode msg = json.readTree(resp.body()).path("choices").path(0).path("message");
            String content = msg.path("content").asText("");
            if (content.isBlank()) content = msg.path("reasoning_content").asText("");
            ObjectNode synth = salvageToolCall(content);
            if (synth != null) log.info("recovered malformed tool call via text-mode re-request");
            else log.warn("recovery re-request succeeded (HTTP 200) but no tool call salvaged from prose");
            return synth;
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (Exception e) {
            log.warn("tool-call recovery attempt failed: {}", e.toString());
            return null;
        }
    }

    /**
     * Turn re-emitted prose ({@code {"name":..,"arguments":{..}}}, possibly fenced) into an assistant
     * message carrying a single {@code tool_calls} entry — the exact shape the loop consumes. Args are
     * stringified (the loop's parseArgs re-parses them, leniently). Null if no usable call is present.
     */
    private ObjectNode salvageToolCall(String content) {
        if (content == null || content.isBlank()) return null;
        String s = content.strip();
        int fence = s.indexOf("```");
        if (fence >= 0) {                              // strip a leading ```json fence + its closer
            int nl = s.indexOf('\n', fence);
            if (nl > 0) s = s.substring(nl + 1);
            int close = s.lastIndexOf("```");
            if (close >= 0) s = s.substring(0, close);
        }
        int a = s.indexOf('{'), b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        s = s.substring(a, b + 1);
        JsonNode node;
        try { node = json.readTree(s); }
        catch (Exception e) { try { node = LENIENT.readTree(s); } catch (Exception e2) { return null; } }
        String name = node.path("name").asText("");
        if (name.isBlank()) return null;
        JsonNode argsNode = node.path("arguments");
        String argsStr = (argsNode.isObject() || argsNode.isArray()) ? argsNode.toString()
                : argsNode.isTextual() ? argsNode.asText() : "{}";
        ObjectNode out = json.createObjectNode();
        out.put("role", "assistant");
        out.putNull("content");
        ObjectNode call = out.putArray("tool_calls").addObject();
        call.put("id", ownId("recovered"));
        call.put("type", "function");
        ObjectNode fn = call.putObject("function");
        fn.put("name", name);
        fn.put("arguments", argsStr);
        return out;
    }

    /**
     * One streamed chat request, reassembled into the same {@code choices[0].message} object the
     * non-streaming path returns. Null on any other failure — the caller falls back to a plain request. A stop and the call's time
     * limit end it as they end a plain request, and nothing is asked again.
     *
     * <p>The fiddly part is tool calls: the OpenAI stream format delivers them as DELTAS — a first
     * chunk carrying {@code index}, {@code id} and the function {@code name}, then chunks each
     * carrying a fragment of {@code arguments} — and the fragments are raw string pieces of a JSON
     * document, split anywhere. They are concatenated per index and only parsed by whoever consumes
     * the final message, exactly as with the non-streamed shape. Prose deltas go to the sink as they
     * arrive; tool-call deltas do not, because half a JSON argument is noise on a screen.
     */
    private ObjectNode chatStreaming(String payload, Duration limit) {
        var sink = HERE.get() != null ? HERE.get() : onDelta;
        if (sink == null) return null;
        return readStream(sink, payload, limit);   // its room first, then its slot, inside the billed send (billed says the order)
    }

    private ObjectNode readStream(Consumer<String> sink, String payload, Duration limit) {
        try {
            String sent = routed(payload);
            // the caps' hold around the whole stream: settled from what it read, its last piece's usage or, when it broke, the text so far
            StringBuilder raw = new StringBuilder();
            int[] status = {0};
            return billed(baseUrl, model, sent, limit, () -> {
              Semaphore slot;   // the model's slot for the whole stream, taken once the caps' room is held
              try { slot = takeSlot(); } catch (InterruptedException | Stopping.Requested ended) { Stopping.neverLeft(); throw ended; }
              HELD.get()[0]++;
              try {
                long t0 = System.nanoTime();
                HttpRequest req = auth(Gated.request(Config.v1(baseUrl) + "/chat/completions"))
                        .timeout(limit)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(sent)).build();
                HttpResponse<InputStream> resp = send(req, HttpResponse.BodyHandlers.ofInputStream(), limit);
                status[0] = resp.statusCode();
                if (resp.statusCode() != 200) {
                    String body = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                    raw.append(body);
                    if (resp.statusCode() == 402 || resp.statusCode() == 403) Gated.throwIfRefused(resp.statusCode(), body);   // a node's gate
                    // a template that takes thinking off only with its level "off": learnt here, and the plain request after this one says it
                    if (refusesThinkingOffAtThatLevel(resp.statusCode(), body) && json.readTree(sent) instanceof ObjectNode asked) learnOffLevel(asked, resp.statusCode(), body);
                    return null;
                }
                // the answer arrives in pieces: the reading ends when the run is stopped or the call's limit has passed, whatever the server does
                Duration left = limit.minusNanos(System.nanoTime() - t0);
                try (var guard = Stopping.guard(resp.body(), left.isNegative() || left.isZero() ? Duration.ofSeconds(1) : left);
                     var reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8)) {
                         @Override public String readLine() throws IOException { String l = super.readLine(); if (l != null) raw.append(l).append('\n'); return l; }
                     }) {
                    try { return streamed(reader, sink); }
                    catch (IOException e) { guard.rethrow(who()); throw e; }
                    finally { guard.rethrow(who()); }
                }
              } finally { HELD.get()[0]--; if (slot != null) slot.release(); }
            }, answer -> new Sent(status[0], raw.toString(), "text/event-stream"));
        } catch (Declined | Stopping.Requested | Gated.Refused d) {
            throw d;   // a decline is the answer: asking again without the stream would be asking twice; a stop ends the call; a cap's refusal is said
        } catch (HttpTimeoutException t) {
            log.warn("drive ← {}", t.getMessage());
            throw new RuntimeException("chat() failed against " + baseUrl, t);   // a call that ran out of time is not asked again without the stream
        } catch (Exception e) {
            log.warn("streaming failed ({}), falling back to a plain request", e.toString());
            return null;
        }
    }

    /** A streamed answer read to its end and put together as the non-streaming path returns it. */
    private ObjectNode streamed(BufferedReader reader, Consumer<String> sink) throws IOException {
        var content = new StringBuilder();
        var toolNames = new TreeMap<Integer, String>();
        var toolIds = new TreeMap<Integer, String>();
        var toolArgs = new TreeMap<Integer, StringBuilder>();
        var summaries = new TreeMap<Integer, SummaryStream>();
        String finish = "";
        var refusal = new StringBuilder();
        JsonNode used = null;   // what the stream's last piece says it cost, when the server says it
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.startsWith("data:")) continue;
            String data = line.substring(5).strip();
            if (data.equals("[DONE]")) break;
            JsonNode chunk = json.readTree(data);
            if (chunk.path("usage").isObject()) used = chunk.path("usage");
            JsonNode choice0 = chunk.path("choices").path(0);
            if (!choice0.path("finish_reason").asText("").isEmpty()) finish = choice0.path("finish_reason").asText("");
            JsonNode delta = choice0.path("delta");
            if (delta.path("refusal").isTextual()) refusal.append(delta.path("refusal").asText(""));
            String piece = delta.path("content").asText(null);
            if (piece != null && !piece.isEmpty()) {
                content.append(piece);
                sink.accept(piece);
            }
            // Reasoning models (gemma under --jinja, the 27B) think out loud in
            // reasoning_content before the tool call — verified against the live server,
            // where an entire turn's visible streaming WAS the reasoning. It goes to the
            // sink so the person watches the model think, but never into the message:
            // downstream must see exactly the non-streamed shape, which drops reasoning.
            String think = delta.path("reasoning_content").asText(null);
            if (think != null && !think.isEmpty()) {
                var t = HERE.get() != null ? (Consumer<String>) s -> { } : onThink;   // the chat's page shows the answer, never the thinking
                (t != null ? t : sink).accept(think);
            }
            for (JsonNode tc : delta.path("tool_calls")) {
                int idx = tc.path("index").asInt(0);
                if (tc.hasNonNull("id")) toolIds.put(idx, tc.get("id").asText());
                JsonNode fn = tc.path("function");
                if (fn.hasNonNull("name")) toolNames.put(idx, fn.get("name").asText());
                if (fn.hasNonNull("arguments")) {
                    String frag = fn.get("arguments").asText();
                    toolArgs.computeIfAbsent(idx, k -> new StringBuilder()).append(frag);
                    // The loop runs with tool_choice=required, so the model NEVER produces
                    // plain content — measured on the first live streaming run, where a
                    // whole turn streamed and the screen showed nothing. The prose a person
                    // actually reads is the summary argument of the finishing tool, so THAT
                    // is what streams: decoded incrementally out of the JSON fragments,
                    // which split anywhere, including mid-escape.
                    String name = toolNames.get(idx);
                    if ("task_done".equals(name) || "task_blocked".equals(name)) {
                        summaries.computeIfAbsent(idx,
                                        k -> new SummaryStream("task_done".equals(name)
                                                ? "summary" : "reason", sink))
                                .feed(frag);
                    }
                }
            }
        }
        if (used != null) {   // a streamed call counts as a plain one does
            counted(used.path("prompt_tokens").asLong(0), used.path("prompt_tokens_details").path("cached_tokens").asLong(0), written(used, bedrock != null));
            LAST_USAGE.set(new long[]{used.path("prompt_tokens").asLong(0), written(used, bedrock != null)}); cachedNow(used);
        }
        ObjectNode msg = json.createObjectNode();
        msg.put("role", "assistant");
        msg.put("content", content.toString());
        ObjectNode whole = json.createObjectNode();
        ObjectNode c0 = whole.putArray("choices").addObject();
        c0.put("finish_reason", finish);
        c0.putObject("message").put("content", content.toString()).put("refusal", refusal.toString());
        raiseDecline(whole);   // the same signal as a plain request, read from the stream's last chunk
        if (!toolNames.isEmpty()) {
            var arr = msg.putArray("tool_calls");
            toolNames.forEach((idx, name) -> {
                var one = arr.addObject();
                one.put("id", toolIds.getOrDefault(idx, ownId("call")));
                one.put("type", "function");
                var fn = one.putObject("function");
                fn.put("name", name);
                fn.put("arguments", toolArgs.getOrDefault(idx, new StringBuilder()).toString());
            });
        }
        return msg;
    }

    /**
     * Streams ONE string field's value out of a JSON object that arrives in arbitrary fragments.
     *
     * <p>Looks for {@code "<field>"}, then the colon, then the opening quote, then emits decoded
     * characters until the unescaped closing quote. Fragments split anywhere — inside the key,
     * inside an escape, inside a {@code \\u} sequence — because that is how tool-call deltas
     * actually arrive. Unknown escapes pass through as their literal character; a malformed tail is
     * simply not emitted, since the fully reassembled arguments are parsed downstream anyway and
     * this exists only so a person watches the answer appear instead of a silent turn.
     */
    static final class SummaryStream {
        private final String needle;
        private final Consumer<String> sink;
        private final StringBuilder window = new StringBuilder();
        private int state = 0;         // 0=looking for key, 1=looking for opening quote, 2=in value, 3=done
        private boolean escaping = false;
        private int uLeft = 0;
        private final StringBuilder uHex = new StringBuilder();

        SummaryStream(String field, Consumer<String> sink) {
            this.needle = "\"" + field + "\"";
            this.sink = sink;
        }

        void feed(String fragment) {
            for (int i = 0; i < fragment.length() && state != 3; i++) {
                char c = fragment.charAt(i);
                switch (state) {
                    case 0 -> {
                        window.append(c);
                        if (window.length() > needle.length()) window.deleteCharAt(0);
                        if (window.toString().equals(needle)) state = 1;
                    }
                    case 1 -> { if (c == '"') state = 2; }
                    case 2 -> {
                        if (uLeft > 0) {
                            uHex.append(c);
                            if (--uLeft == 0) {
                                try { sink.accept(String.valueOf((char) Integer.parseInt(uHex.toString(), 16))); }
                                catch (NumberFormatException ignored) { }
                                uHex.setLength(0);
                            }
                        } else if (escaping) {
                            escaping = false;
                            switch (c) {
                                case 'n' -> sink.accept("\n");
                                case 't' -> sink.accept("\t");
                                case 'r' -> { }
                                case 'u' -> uLeft = 4;
                                default -> sink.accept(String.valueOf(c));
                            }
                        } else if (c == '\\') {
                            escaping = true;
                        } else if (c == '"') {
                            state = 3;
                        } else {
                            sink.accept(String.valueOf(c));
                        }
                    }
                    default -> { }
                }
            }
        }
    }
}