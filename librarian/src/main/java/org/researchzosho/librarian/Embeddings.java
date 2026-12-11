package org.researchzosho.librarian;

import org.researchzosho.tools.Outbound;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.researchzosho.Config;
import org.researchzosho.Stopping;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.researchzosho.drive.aws.Bedrock;
import org.slf4j.LoggerFactory;
/**
 * The dense half of retrieval. An {@link Embedder} turns text into a vector for Lucene's HNSW
 * index; the live one speaks the OpenAI-compatible {@code /v1/embeddings} that llama.cpp's
 * {@code --embedding} server exposes (the household rule: a 0.6B multilingual embedder runs
 * on any card, beside the drive). {@code RESEARCHZOSHO_EMBED} names the endpoint; unset means
 * {@link #none()} and the index is BM25-only — the library never depends on a service to be
 * readable.
 *
 * <p>the operator, 2026-09-02: the library is consumed by The Librarian and other agents, not
 * browsed by people — so it is organized for MACHINE retrieval, and dense retrieval is part of
 * that from the start (Lucene already carries the HNSW machinery; the ocean index used it).
 */
public final class Embeddings {

    /** Text → unit vector, or null when unavailable. Same text must give the same vector. */
    public interface Embedder {
        float[] embed(String text);
        /** Batched: one call for many texts (llama.cpp accepts an array input). Default loops. */
        default List<float[]> embedAll(List<String> texts) {
            List<float[]> out = new ArrayList<>();
            for (String t : texts) out.add(embed(t));
            return out;
        }
        /** A short id that changes when the model changes — vectors from different models must
         *  never share an index; the store records it to know when a rebuild is due. */
        String modelId();
        /** Whether its server, a container of this machine stopped while unused, is being started now: a call that got nothing went by words. */
        default boolean starting() { return false; }
        /**
         * A search's words as a vector: as {@link #embed}, with what the model wants written before a query ({@link #QUERY_FORMS}) when it
         * wants something (0.8.5). The texts an index holds are embedded as they are, with {@link #embed}.
         */
        default float[] embedQuery(String query) { return embed(query); }
        /** Whether {@link #embedQuery} writes the model's instruction before a query: the floors a query's vector is held to are then the instructed ones. */
        default boolean instructsQueries() { return false; }
        /**
         * What the server said when it refused the last call (its status and its message, cut), "" when that call was answered or got no
         * answer at all: a refused call gives no vector as a silent server does, and the vectors' pass says which it was (0.8.5).
         */
        default String refused() { return ""; }
        /**
         * The call's use written down for the idle rule of a container of this machine that serves it, as a search's call does: the vectors'
         * pass keeps a fast model awake by this while it works, within its bound ({@link IndexUpkeep#KEEP_AWAKE_MS}). Nothing for others.
         */
        default void keepAwake() { }
    }

    /**
     * What an answer says when the server refused the call: a status of 400 to 499 (the call is wrong for it: too many texts, one too long,
     * an empty one), never 408 or 429 (a wait, which the next call may pass); "" otherwise. A 503 while a model loads is no refusal.
     */
    static String refusal(HttpResponse<String> resp) {
        int c = resp.statusCode();
        return c >= 400 && c < 500 && c != 408 && c != 429 ? refusal(c, resp.body()) : "";
    }

    /** A refusal as the pass says it: the status and the server's message, its control characters out, cut to 200 characters. */
    static String refusal(int status, String body) {
        String m = body == null ? "" : body.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").strip();
        try { JsonNode j = M.readTree(m); if (j.path("message").isTextual()) m = j.path("message").asText(); else if (j.path("error").path("message").isTextual()) m = j.path("error").path("message").asText(); else if (j.path("error").isTextual()) m = j.path("error").asText(); }
        catch (Exception notJson) { /* the body as it is */ }
        if (m.length() > 200) m = m.substring(0, 200) + "…";
        return "it answered " + status + (m.isEmpty() ? "" : ": " + m);
    }

    /**
     * What a search model wants written before a query and not before the texts it indexes, by the model's name (0.8.5). Qwen3-Embedding,
     * the model the program installs, was trained with an instruction before each query and none before a document: its card gives the
     * form "Instruct: {task}\nQuery:{query}", with this task as its example, and says a query without it retrieves 1 % to 5 % worse; it
     * advises the instruction in English whatever the query's language. Measured on 2026-11-27 (the scratch library of the reports'
     * acceptance): see {@link LibrarianIndex#MIN_COSINE_STRICT}. A model no entry names is sent the query as it is.
     */
    static final List<Map.Entry<Pattern, String>> QUERY_FORMS = List.of(
            Map.entry(Pattern.compile("(?i)qwen3[-_ ]?embedding"), "Instruct: Given a web search query, retrieve relevant passages that answer the query\nQuery:"));

    /** What goes before a query for the model of this name: its instruction, or "" for a model that wants none or a name not known. */
    static String queryForm(String modelName) {
        if (modelName == null || modelName.isBlank()) return "";
        for (Map.Entry<Pattern, String> f : QUERY_FORMS) if (f.getKey().matcher(modelName).find()) return f.getValue();
        return "";
    }

    /** The model's own name each embeddings server gave, by its address and the name it is asked by, with when it was asked. */
    private static final Map<String, Served> SERVED = new ConcurrentHashMap<>();
    private record Served(String name, long at) { }

    /** How long an address that named no model is left before it is asked again. */
    static final long ASK_AGAIN_MS = 60_000;

    /**
     * The model an embeddings server serves under {@code model}, by its own name, or "" when it does not say. The name asked by is often a
     * name of the person's ("embed", llama-swap's), so the server is asked once: Text Embeddings Inference at /info, llama.cpp at /v1/models
     * and /props, each also through llama-swap's way to one of its models (/upstream/{model}/…). A name found is kept for the process; an
     * address that named none is asked again after a minute.
     */
    static String servedModel(String endpoint, String model) {
        if (!queryForm(model).isEmpty()) return model;   // the setting names the model itself
        String key = endpoint + "|" + model;
        Served s = SERVED.get(key);
        long now = System.currentTimeMillis();
        if (s != null && (!s.name().isEmpty() || now - s.at() < ASK_AGAIN_MS)) return s.name();
        String name = Helpers.away(endpoint) ? "" : askName(endpoint, model);
        SERVED.put(key, new Served(name, now));
        return name;
    }

    /** The places a server says its model's name, in the order they are asked. */
    static List<String> namePaths(String model) {
        String m = URLEncoder.encode(model == null ? "" : model, StandardCharsets.UTF_8);
        return List.of("/info", "/upstream/" + m + "/info", "/upstream/" + m + "/v1/models", "/v1/models", "/props");
    }

    private static String askName(String endpoint, String model) {
        String first = "";
        for (String path : namePaths(model)) {
            for (String n : namesIn(get(endpoint + path))) {
                if (!queryForm(n).isEmpty()) return n;
                if (first.isEmpty()) first = n;
            }
        }
        return first;
    }

    /** The model names an answer of /info, /v1/models or /props holds. */
    static List<String> namesIn(JsonNode j) {
        List<String> out = new ArrayList<>();
        if (j == null) return out;
        for (String f : List.of("model_id", "model_path", "model_alias")) if (!j.path(f).asText("").isBlank()) out.add(j.path(f).asText().strip());
        for (JsonNode d : j.path("data")) if (!d.path("id").asText("").isBlank()) out.add(d.path("id").asText().strip());
        return out;
    }

    private static JsonNode get(String url) {
        try {
            HttpResponse<String> r = LOOK_HTTP.send(Helpers.request(url).timeout(SearchByMeaning.LOOK_CONNECT.multipliedBy(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 ? M.readTree(r.body()) : null;
        } catch (Exception e) { return null; }
    }

    private static final ObjectMapper M = new ObjectMapper();
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build());
    /** The look's own client (whether the server answers, {@link SearchByMeaning}): a server that gives no connection within its bound is down. */
    private static final HttpClient LOOK_HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(SearchByMeaning.LOOK_CONNECT).build());

    private Embeddings() { }

    /** The configured embedder: RESEARCHZOSHO_EMBED (e.g. http://localhost:8213), else none. */
    public static Embedder configured() { return configured(true); }

    /**
     * The same; {@code work} false for a look at whether it answers (the status's), which is no use of a container of this machine and
     * does not start it ({@link #http(String, String, boolean)}).
     */
    static Embedder configured(boolean work) {
        String e = Config.get("RESEARCHZOSHO_EMBED");
        if ((e == null || e.isBlank()) && !Helpers.off(Helpers.Helper.EMBED)) e = Helpers.address(Helpers.Helper.EMBED);   // a machine that serves the helpers, when it serves this one
        // "off" is an explicit switch (an EMPTY env var falls through to the config file — a
        // BM25-only A/B arm run that way silently had the embedder on, 2026-09-02).
        if (e == null || e.isBlank() || e.equalsIgnoreCase("off") || e.equalsIgnoreCase("none")) return none();
        // embed = bedrock: an embedding model in the person's own AWS account (Titan Text Embeddings V2 unless embed.model names another)
        if (Bedrock.is(e)) return bedrock(e, Config.get("RESEARCHZOSHO_EMBED_MODEL", "amazon.titan-embed-text-v2:0"));
        return http(e.replaceAll("/+$", ""), Config.get("RESEARCHZOSHO_EMBED_MODEL", "embed"), work);
    }

    /** The Bedrock embedding model the setting {@code embed.model} names: Titan Text Embeddings V2 when it names none. */
    static String bedrockModel(String model) { return model == null || model.isBlank() || model.strip().equals("embed") ? "amazon.titan-embed-text-v2:0" : model.strip(); }

    /** Vectors from Amazon Bedrock. A text that AWS refuses gives no vector, like any embedder that is out of reach: the index then works by words. */
    static Embedder bedrock(String setting, String model) {
        String id = bedrockModel(model);
        Bedrock[] client = {null};
        return new Embedder() {
            @Override public float[] embed(String text) {
                if (text == null || text.isBlank()) return null;
                try {
                    if (client[0] == null) client[0] = new Bedrock(Bedrock.settings(setting, Config::get, System.getenv()));
                    // Titan takes about 8,000 tokens: a longer text is cut rather than refused
                    float[] v = client[0].embed(id, text.length() > 20_000 ? text.substring(0, 20_000) : text, Config.getInt("RESEARCHZOSHO_EMBED_DIMENSIONS", 1024));
                    double norm = 0; for (float x : v) norm += x * x;
                    norm = Math.sqrt(norm);
                    if (norm > 0) for (int i = 0; i < v.length; i++) v[i] /= (float) norm;
                    return v;
                } catch (RuntimeException ex) { LoggerFactory.getLogger(Embeddings.class).warn("bedrock embedding failed: {}", ex.getMessage()); return null; }
            }
            @Override public String modelId() { return "bedrock:" + id; }
        };
    }

    public static Embedder none() {
        return new Embedder() {
            @Override public float[] embed(String text) { return null; }
            @Override public String modelId() { return "none"; }
        };
    }

    /** Text is capped before embedding: an embedder has a window too, and the head of an entry
     *  (title + opening) is what carries its identity. */
    static final int MAX_CHARS = 6000;
    static final int BATCH = 32;

    public static Embedder http(String endpoint, String model) { return http(endpoint, model, true); }

    /**
     * A search's call to an address that gave no connection a moment ago: its use written down, and the container of this machine's that
     * serves there started when it is not running (0.8.4). A search always asks for it, whatever a look last found and whatever was or
     * was not written down: on the live library an upgrade's first status look found the sleeping container's address silent, marked it
     * away, and the search that came within half a minute went by words with no start asked for.
     */
    private static void askForTheContainer(String endpoint) { ModelsAwake.used(endpoint); ModelsAwake.startForCall(endpoint); }

    /**
     * Vectors from an embeddings server at {@code endpoint}. For the library's own work ({@code work}), when the server is a container of
     * this machine under the idle rule, each call writes its use down, so a server somebody keeps searching with is not stopped, and a
     * call that finds it stopped has it started in the background and goes on by words that once ({@link ModelsAwake#startForCall}).
     */
    static Embedder http(String endpoint, String model, boolean work) { return http(endpoint, model, work, false); }

    /**
     * The same; {@code look}: the call is a look at whether the server answers (the library's once-a-minute look), and goes with the mark of
     * one ({@link Helpers#LOOK_MARK}), so that the helpers machine's front, when it serves the embeddings server, takes it as no use and starts
     * nothing for it.
     */
    static Embedder http(String endpoint, String model, boolean work, boolean look) {
        return new Embedder() {
            /** What the server said when it refused the last call; "" after an answer or no answer. */
            private volatile String refused = "";
            @Override public String refused() { return refused; }
            @Override public void keepAwake() { ModelsAwake.used(endpoint); }
            @Override public boolean starting() { return work && (ModelsAwake.starting(endpoint) || ProxyWake.waking(endpoint, model)); }

            /**
             * Whether the call asks nothing of the server because the model proxy that serves it has it asleep, or is starting it
             * ({@link ProxyWake}, 2026-12-04): a call that wakes the server through the proxy and gives up before it is up has it stopped
             * the moment it comes up. A look's call then goes without a vector. A call of the library's own work has the server woken by
             * one request that waits for it: in a process that keeps running it goes by words meanwhile; in a command run once it waits
             * for that request, as its own request waited before, and then asks.
             */
            private boolean restingBehindProxy() { return work ? ProxyWake.byWords(endpoint, model) : ProxyWake.resting(endpoint, model); }

            @Override public List<float[]> embedAll(List<String> texts) {
                // Batched, BATCH at a time: a chunked rebuild embeds thousands of chunks — one
                // request each ran past ten minutes (2026-09-03); batched it is a minute.
                List<float[]> out = new ArrayList<>();
                if (!texts.isEmpty() && restingBehindProxy()) { refused = ""; for (int i = 0; i < texts.size(); i++) out.add(null); return out; }
                for (int from = 0; from < texts.size(); from += BATCH) {
                    var slice = texts.subList(from, Math.min(texts.size(), from + BATCH));
                    List<float[]> got = null;
                    long t0 = System.currentTimeMillis();
                    if (Helpers.away(endpoint)) { refused = ""; if (work) askForTheContainer(endpoint); }   // gave no connection a moment ago: not waited for, and a container of this machine's is asked for all the same
                    else try {   // a machine that gave no connection a moment ago is not waited for again
                        var body = M.createObjectNode();
                        body.put("model", model);
                        var arr = body.putArray("input");
                        for (String t : slice) arr.add(t == null ? "" : (t.length() > MAX_CHARS ? t.substring(0, MAX_CHARS) : t));
                        if (work) ModelsAwake.used(endpoint);   // a container of this machine's: its use written down for its idle rule (round C2)
                        HttpResponse<String> resp = HTTP.send(Helpers.request(endpoint + "/v1/embeddings")
                                .timeout(Duration.ofSeconds(300))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(body), StandardCharsets.UTF_8))
                                .build(), HttpResponse.BodyHandlers.ofString());
                        refused = refusal(resp);
                        if (resp.statusCode() == 200) {
                            JsonNode data = M.readTree(resp.body()).path("data");
                            float[][] vs = new float[slice.size()][];
                            for (JsonNode d : data) {
                                int i = d.path("index").asInt(-1);
                                if (i < 0 || i >= vs.length) continue;
                                JsonNode e = d.path("embedding");
                                float[] v = new float[e.size()];
                                double norm = 0;
                                for (int j = 0; j < v.length; j++) { v[j] = (float) e.get(j).asDouble(); norm += v[j] * v[j]; }
                                norm = Math.sqrt(norm);
                                if (norm > 0) for (int j = 0; j < v.length; j++) v[j] /= (float) norm;
                                vs[i] = v;
                            }
                            got = Arrays.asList(vs);
                        }
                    } catch (Exception e) {
                        refused = "";
                        Helpers.failed(endpoint, e, t0);
                        if (work) ModelsAwake.startForCall(endpoint);   // a container of this machine's stopped while unused: started in the background
                        got = null;
                    }
                    if (got == null) { for (int i = 0; i < slice.size(); i++) out.add(null); }
                    else out.addAll(got);
                }
                return out;
            }

            @Override public float[] embed(String text) {
                if (text == null || text.isBlank()) return null;
                if (Helpers.away(endpoint)) { refused = ""; if (work) askForTheContainer(endpoint); return null; }   // no connection a moment ago: by words with no wait, and a stopped container of this machine's is started all the same
                if (restingBehindProxy()) { refused = ""; return null; }   // asleep behind its model server: by words, the wake its own request
                String t = text.length() > MAX_CHARS ? text.substring(0, MAX_CHARS) : text;
                long t0 = System.currentTimeMillis();
                if (work) ModelsAwake.used(endpoint);   // a search's question is a use too: a server somebody keeps searching with is not stopped
                try {
                    var body = M.createObjectNode();
                    body.put("model", model);
                    body.put("input", t);
                    // a search of the shelves inside a research run: the wait ends at the run's stop; a look waits within its own bounds
                    Duration answer = work ? Duration.ofSeconds(60) : SearchByMeaning.LOOK_ANSWER;
                    HttpResponse<String> resp = Stopping.send(work ? HTTP : LOOK_HTTP, (look ? Helpers.look(endpoint + "/v1/embeddings") : Helpers.request(endpoint + "/v1/embeddings"))   // with the helpers' secret when a helpers machine serves it
                            .timeout(answer)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(body), StandardCharsets.UTF_8))
                            .build(), HttpResponse.BodyHandlers.ofString(), answer, "the embeddings server at " + endpoint);
                    refused = refusal(resp);
                    if (resp.statusCode() != 200) return null;
                    JsonNode arr = M.readTree(resp.body()).path("data").path(0).path("embedding");
                    if (!arr.isArray() || arr.isEmpty()) return null;
                    float[] v = new float[arr.size()];
                    double norm = 0;
                    for (int i = 0; i < v.length; i++) { v[i] = (float) arr.get(i).asDouble(); norm += v[i] * v[i]; }
                    norm = Math.sqrt(norm);
                    if (norm > 0) for (int i = 0; i < v.length; i++) v[i] /= (float) norm;
                    return v;
                } catch (Exception e) {
                    refused = "";
                    Helpers.failed(endpoint, e, t0);
                    if (work) ModelsAwake.startForCall(endpoint);   // stopped while unused: this search goes by words, and the server starts in the background
                    return null;   // an embedder that is down degrades to BM25, never to a crash
                }
            }
            @Override public float[] embedQuery(String query) {
                if (query == null || query.isBlank()) return null;
                if (restingBehindProxy()) { refused = ""; return null; }   // before the model's name is asked: asking it through the proxy's way to the model starts the server too
                return embed(queryForm(servedModel(endpoint, model)) + query);
            }
            @Override public boolean instructsQueries() { return !queryForm(servedModel(endpoint, model)).isEmpty(); }
            @Override public String modelId() { return model + "@" + endpoint; }
        };
    }
}
