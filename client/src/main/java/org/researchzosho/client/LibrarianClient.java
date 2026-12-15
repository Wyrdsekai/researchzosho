package org.researchzosho.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import java.util.concurrent.atomic.AtomicBoolean;
/**
 * A client for The Librarian over HTTP — the library protocol, contract 1.0
 * ({@code docs/LIBRARY_PROTOCOL.md}). Transport and types only; every call returns the daemon's
 * JSON, every protocol error is a {@link LibraryException} with the stable code.
 *
 * <pre>
 *   var lib = new LibrarianClient(URI.create("http://127.0.0.1:4649"), token);
 *   JsonNode pkg = lib.ask("How do subtitlers handle keigo?", 6);
 *   if (pkg.get("holds_nothing").asBoolean()) …
 *
 *   // a checked answer from the web in seconds, and a draft checked against the pages it cites
 *   JsonNode q = lib.quick("When was the Brooklyn Bridge opened?");
 *   System.out.println(q.get("answer").asText());
 *   JsonNode v = lib.verify("The bridge opened in 1883 [1].", List.of("https://encyclopedia.example/brooklyn-bridge"));
 *   for (JsonNode c : v.get("claims")) System.out.println(c.get("check").asText() + ": " + c.get("text").asText());
 * </pre>
 */
public final class LibrarianClient {

    public static final String CONTRACT = "1.0";   // the wire protocol; it moves only when something on the wire changes shape
    private static final ObjectMapper M = new ObjectMapper();

    private final URI base;
    private final String token;
    private final String runtime;
    private final HttpClient http;
    private final Duration timeout;

    /** {@code token} null = anonymous. */
    public LibrarianClient(URI base, String token) { this(base, token, "java", Duration.ofSeconds(60)); }

    public LibrarianClient(URI base, String token, String runtime, Duration timeout) {
        String b = base.toString();
        this.base = URI.create(b.endsWith("/") ? b.substring(0, b.length() - 1) : b);
        this.token = token;
        this.runtime = runtime;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        // A bearer token over plain http to another machine travels in the clear. The daemon's default
        // bind is loopback, where that is fine; anywhere else, say so once rather than silently.
        String host = this.base.getHost() == null ? "" : this.base.getHost();
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1") || host.equals("[::1]");
        if (token != null && !token.isBlank() && "http".equalsIgnoreCase(this.base.getScheme()) && !loopback && WARNED.compareAndSet(false, true)) {
            System.err.println("researchzosho client: sending the bearer token over plain http to " + host + " — use https or an ssh tunnel for a remote librarian");
        }
    }

    private static final AtomicBoolean WARNED = new AtomicBoolean();

    // ---- the nine calls ----

    public JsonNode ask(String question, int k) { return post("ask", obj().put("question", question).put("k", k)); }

    public JsonNode search(String query, int k, String subject, String cursor) { return search(query, k, subject, cursor, null); }

    /**
     * A search kept to one kind (0.8.5): {@code kind} is report, claim, page or article, or null for every kind (each kind's best in turn).
     * A hit of a kind carries {@code match}: words, meaning or partly.
     */
    public JsonNode search(String query, int k, String subject, String cursor, String kind) {
        ObjectNode a = obj().put("query", query).put("k", k);
        if (subject != null) a.put("subject", subject);
        if (cursor != null) a.put("cursor", cursor);
        if (kind != null) a.put("kind", kind);
        return post("search", a);
    }

    /**
     * The library's reports (0.8.5), newest first; with {@code words} the ones that hold every one of them, and apart under
     * {@code partly} those that hold only some. {@code since} and {@code before} are days (2026-11-20, 2026-11) or a time ago (7 days);
     * any of the three may be null. {reports[], total, next_cursor, partly[]?, partly_total?}.
     */
    public JsonNode reports(String words, String since, String before, int k, String cursor) {
        ObjectNode a = obj().put("k", k);
        if (words != null) a.put("words", words);
        if (since != null) a.put("since", since);
        if (before != null) a.put("before", before);
        if (cursor != null) a.put("cursor", cursor);
        return post("reports", a);
    }

    /** Follow {@code next_cursor} to the end. */
    public List<JsonNode> searchAll(String query, String subject) {
        List<JsonNode> hits = new ArrayList<>();
        String cursor = null;
        while (true) {
            JsonNode r = search(query, 50, subject, cursor);
            r.get("hits").forEach(hits::add);
            JsonNode next = r.get("next_cursor");
            if (next == null || next.isNull()) return hits;
            cursor = next.asText();
        }
    }

    public JsonNode get(String id) { return post("get", obj().put("id", id)).get("entry"); }

    /** One entry with only the passages that hold {@code find}, each with its section (0.8.5): the entry's passages[], found, and its body as those passages. */
    public JsonNode get(String id, String find) { return post("get", obj().put("id", id).put("find", find)).get("entry"); }

    public JsonNode read(String locator, int maxChars) { return post("read", obj().put("locator", locator).put("max_chars", maxChars)); }

    /**
     * One entry, with {@code allow}: what a research run let in that the library leaves out by default ({@code "explicit"}, {@code "howto"}).
     * What such a run filed is given only to a call whose {@code allow} names every category it let in; without it the library answers
     * not_found, its message saying what the run let in. {@code allow} stands for the person's yes, as it does for a run: send it only if
     * the person said yes. {@code find} may be null.
     */
    public JsonNode get(String id, String find, List<String> allow) {
        ObjectNode body = obj().put("id", id);
        if (find != null && !find.isBlank()) body.put("find", find);
        allow(body, allow);
        return post("get", body).get("entry");
    }

    /** A saved page's text, with {@code allow} as {@link #get(String, String, List)} takes it. */
    public JsonNode read(String locator, int maxChars, List<String> allow) {
        ObjectNode body = obj().put("locator", locator).put("max_chars", maxChars);
        allow(body, allow);
        return post("read", body);
    }

    /** {@code allow} on a call's body, as the library takes it: an array of names; nothing when there are none. */
    private static void allow(ObjectNode body, List<String> allow) {
        if (allow == null || allow.isEmpty()) return;
        ArrayNode a = body.putArray("allow");
        for (String s : allow) if (s != null && !s.isBlank()) a.add(s.strip());
    }

    public JsonNode established(String claim) { return post("established", obj().put("claim", claim)); }

    /** {@code sources}: locators (strings) or {@code {locator, edition, why}} objects. */
    public JsonNode submit(String claim, List<?> sources, String claimType, String confidence, String title) {
        return submit(claim, sources, claimType, confidence, title, null, null, null);
    }
    /** With a triple, the finding is an edge of the graph ({@link #map}). */
    public JsonNode submit(String claim, List<?> sources, String claimType, String confidence, String title, String subject, String predicate, String object) {
        ObjectNode a = obj().put("claim", claim).put("claim_type", claimType).put("confidence", confidence);
        ArrayNode s = a.putArray("sources");
        for (Object src : sources) s.add(M.valueToTree(src));
        if (title != null) a.put("title", title);
        if (subject != null && predicate != null && object != null) a.putObject("triple").put("subject", subject).put("predicate", predicate).put("object", object);
        return post("submit", a);
    }

    public JsonNode frontier() { return post("frontier", obj().put("op", "list")).get("questions"); }
    public JsonNode frontierAdd(String question) { return post("frontier", obj().put("op", "add").put("question", question)); }
    public JsonNode subjects() { return post("subjects", obj()).get("subjects"); }
    public JsonNode status() { return post("status", obj()); }
    /** Recall notices after a cursor: {changes[], next_cursor, latest, more}. Keep next_cursor between runs. */
    public JsonNode changes(String since, int limit) { return post("changes", obj().put("since", since == null ? "0" : since).put("limit", limit)); }

    // ---- resources ----

    public JsonNode resources(String cursor) { return httpGet("resources" + (cursor == null ? "" : "?cursor=" + enc(cursor))); }
    public String resource(String uri) { return httpGet("resource?uri=" + enc(uri)).get("contents").get(0).get("text").asText(); }

    // ---- research and job are contract 1.2; the jobs page and crews/run are the daemon's own ----

    /** Who studies this and what each would ask (contract 1.4): {perspectives[], sub_questions[]} for {@link #research}. */
    public JsonNode perspectives(String question, int max) { return post("perspectives", obj().put("question", question).put("max", max)); }

    /** The graph around a node name or an entry id (contract 1.4): nodes, edges (= findings), open questions. */
    public JsonNode map(String focus, int depth, int k) { return post("map", obj().put("focus", focus).put("depth", depth).put("k", k)); }

    /** File an overnight ask. {@code maxTurns} is the whole run's model-turn budget (its parallel workers, critic and synthesis share it). */
    public JsonNode research(String question, String mode, int maxTurns) {
        return research(question, mode, maxTurns, null);
    }
    /** As above, with the plan: {@code subQuestions} (at most 8) become the run's sub-investigations instead of a decompose step. */
    public JsonNode research(String question, String mode, int maxTurns, List<String> subQuestions) {
        return research(question, mode, maxTurns, subQuestions, "both", null);
    }
    /** {@code sources}: both (shelves first) | shelves (the person's corpus only) | web; {@code collections} scope the shelves. */
    public JsonNode research(String question, String mode, int maxTurns, List<String> subQuestions, String sources, List<String> collections) {
        return research(question, mode, maxTurns, 0, subQuestions, sources, collections);
    }
    /** {@code maxTurns} and {@code maxMinutes} are ceilings, 0 = none: the run goes until the work is done. */
    public JsonNode research(String question, String mode, int maxTurns, int maxMinutes, List<String> subQuestions, String sources, List<String> collections) {
        return research(question, mode, maxTurns, maxMinutes, subQuestions, sources, collections, null);
    }
    /**
     * {@code field}: the field the run is to be, one of the library's fields by name, or null. A field that acts only when asked for (family
     * history, say) joins the run only this way; without it, a question that looks like one of its questions comes back with
     * {@code suggestion} {field, why, how} in the result, and is researched as ordinary research.
     */
    public JsonNode research(String question, String mode, int maxTurns, int maxMinutes, List<String> subQuestions, String sources, List<String> collections, String field) {
        return research(question, mode, maxTurns, maxMinutes, subQuestions, sources, collections, field, null);
    }
    /**
     * {@code idempotencyKey}: a key of your own for this ask (1 to 255 characters on one line), or null. It is sent as the header
     * Idempotency-Key. For seven days a second ask from you with the key and the same question, mode, sources and field starts nothing
     * and returns the first run as it stands now, with {@code already_filed}, even when that run has ended; two asks with it at once start
     * one run. The key with another question (or another mode, sources or field) is refused: this throws {@link LibraryException} with
     * the code {@code invalid_args}, status 400, and nothing is filed (since 0.8.8; before, such an ask got the first run while that run
     * waited or ran). A queue that may deliver a job twice, or a retry after a time-out, sends the job's own key; a new run needs a new
     * key.
     */
    public JsonNode research(String question, String mode, int maxTurns, int maxMinutes, List<String> subQuestions, String sources, List<String> collections, String field, String idempotencyKey) {
        return research(question, mode, maxTurns, maxMinutes, subQuestions, sources, collections, field, idempotencyKey, null);
    }

    /**
     * The same, with {@code allow}: what this run lets in that the library leaves out by default, for this run only ({@code "explicit"},
     * {@code "howto"}; {@code "self-harm"} is the person's yes to a question that reads as them asking about harming themselves). Send it
     * only if the person said yes; null for none.
     */
    public JsonNode research(String question, String mode, int maxTurns, int maxMinutes, List<String> subQuestions, String sources, List<String> collections, String field, String idempotencyKey, List<String> allow) {
        ObjectNode body = obj().put("question", question).put("mode", mode).put("sources", sources == null ? "both" : sources);
        allow(body, allow);
        if (field != null && !field.isBlank()) body.put("field", field.strip());
        if (maxTurns > 0) body.put("max_turns", maxTurns);
        if (maxMinutes > 0) body.put("max_minutes", maxMinutes);
        if (collections != null && !collections.isEmpty()) { var cs = body.putArray("collections"); for (String c : collections) cs.add(c); }
        if (subQuestions != null && !subQuestions.isEmpty()) {
            var arr = body.putArray("sub_questions");
            for (String s : subQuestions) if (arr.size() < 8) arr.add(s);
        }
        return post("research", body, idempotencyKey);
    }
    public JsonNode job(String jobId) { return httpGet("jobs/" + enc(jobId)); }
    /** A page of this patron's jobs: {active[], finished[] newest first, next_cursor, finished_total, running, queued}. */
    public JsonNode jobs(int limit, String cursor) { return jobs(limit, cursor, null); }
    /** The same, kept to one kind of job (0.8.5): research, translation, image-collection…; null for every kind. */
    public JsonNode jobs(int limit, String cursor, String kind) { return httpGet("jobs?limit=" + limit + (cursor == null ? "" : "&cursor=" + enc(cursor)) + (kind == null ? "" : "&kind=" + enc(kind))); }
    public JsonNode jobs() { return jobs(20, null); }

    /** Block until the job leaves {@code running}; {@code timeout} null = wait as long as it takes. */
    public JsonNode await(String jobId, Duration poll, Duration timeout) throws InterruptedException {
        long t0 = System.currentTimeMillis();
        while (true) {
            JsonNode j = job(jobId);
            String st = j.get("state").asText();
            if (!"running".equals(st) && !"queued".equals(st) && !"offered".equals(st)) return j;   // offered: it waits for the person's answer to the chat's question
            if (timeout != null && System.currentTimeMillis() - t0 > timeout.toMillis()) {
                throw new LibraryException("unavailable", 0, "Job " + jobId + " is still running after " + timeout);
            }
            Thread.sleep(poll.toMillis());
        }
    }
    public JsonNode runCrews() { return post("crews/run", obj()); }

    // ---- a document translated (library_translate) ----

    /**
     * A document on the shelves ({@code raw}, its entry) translated into {@code to} (a language name or a code) and written out, as a job, at
     * the default tier, with the library's setting for the notes: the plan at once ({@code job_id}, the time, {@code notes}); {@link #await}
     * follows the run, whose result names the file.
     */
    public JsonNode translate(String raw, String to) { return translate(raw, to, null, null, null); }

    /**
     * The same, with {@code as} the format written (md, txt, pdf, docx, epub; null for the input's), {@code quality} the tier (checked, the
     * default, quick, reviewed, thorough; null for checked) and {@code notes} where what the checks still doubt goes: "end" numbers each such
     * passage in the document and lists them in a last section, "off" leaves the document to the translation alone; the note beside it lists
     * them either way; null for the library's setting translate_notes. The result's {@code notes} says which the run was filed with; a word
     * that is neither is refused with {@code invalid_args}.
     */
    public JsonNode translate(String raw, String to, String as, String quality, String notes) { return translate(raw, to, as, quality, notes, null); }

    /**
     * The same, with {@code direction} the person's own words for the translation's voice, tone or wording ("as if you were Shakespeare",
     * "this is a comedy, keep it whimsical"), at most 400 characters; null for none. The translator, the reviser and the reader are told it;
     * numbers, dates, addresses, citations, names and glossary terms are kept and checked as in any run. The answer's {@code direction} and
     * the job's {@code translation.direction} say what was filed; a longer one is refused with {@code invalid_args}.
     */
    public JsonNode translate(String raw, String to, String as, String quality, String notes, String direction) { return translate(raw, to, as, quality, notes, direction, null, false); }

    /**
     * The same, for a comic (manga, manhwa, manhua, a web comic's strips, a comic book, a graphic novel): a CBZ, a CBR or a ZIP of page
     * pictures is one by itself, and {@code comic} says so for a file that is not ("on": a PDF of page pictures is a comic; "off": the
     * file is a document; null: what the library finds). Its pages are read by the comic helper on the library's machine, in the language
     * the helper finds on them, and the translation is set into the speech balloons; the answer's {@code comic} says how many pages it
     * has, whether the helper is set up, and the language of its lettering ({@code from}, and {@code from_how}: named, sampled, or
     * at-start when it is found as the run starts). Where the helper is not set up, the call is refused with {@code confirm}: the
     * exception's message says what a set-up fetches (about a gigabyte), {@link LibraryException#error} holds each piece with its size
     * and licence under {@code comic_helper}, and the same call with {@code setup} true is the person's yes: the run sets the helper up
     * first. {@code as} is cbz or pdf for a comic.
     */
    public JsonNode translate(String raw, String to, String as, String quality, String notes, String direction, String comic, boolean setup) {
        return translate(raw, to, as, quality, notes, direction, comic, setup, null);
    }

    /**
     * The same, with {@code from} the language the document is written in, or the comic is lettered in (a name or a code: "Korean",
     * "ko"); null for what the library finds, from a document's text or on a sample of a comic's pages. A comic is read from Japanese,
     * Chinese, Korean and the languages of the Latin, Cyrillic and Greek alphabets, and lettered in the same; a language outside those,
     * and a file already in the language asked for, are refused with {@code invalid_args} and the reason.
     */
    public JsonNode translate(String raw, String to, String as, String quality, String notes, String direction, String comic, boolean setup, String from) {
        return translate(raw, to, as, quality, notes, direction, comic, setup, from, null);
    }

    /**
     * The same, with {@code reads} the way a comic's pages are read when the person says it: "right-to-left" (an English, French or
     * Korean edition of a manga keeps its pages running from the right) or "left-to-right" ("rtl" and "ltr" are taken too); null for
     * what the library finds: a Japanese comic from the right, a Chinese one from the right when its lettering runs in columns, any
     * other from the left. The answer's {@code comic.reads} says the way (rtl, ltr, or "" while it is to be found) and
     * {@code comic.reads_how} how it is known (said, found, at-start); a word that is neither is refused with {@code invalid_args}.
     * {@code comic.second_reading} says whether the translator reads each balloon's lettering a second time (twice; at-start while
     * that is to be found; or quick, blind, japanese: the comic helper alone reads it, and why).
     */
    public JsonNode translate(String raw, String to, String as, String quality, String notes, String direction, String comic, boolean setup, String from, String reads) {
        ObjectNode a = obj().put("raw", raw).put("to", to);
        if (from != null && !from.isBlank()) a.put("from", from.strip());
        if (reads != null && !reads.isBlank()) a.put("reads", reads.strip());
        if (as != null && !as.isBlank()) a.put("as", as.strip());
        if (quality != null && !quality.isBlank()) a.put("quality", quality.strip());
        if (notes != null && !notes.isBlank()) a.put("notes", notes.strip());
        if (direction != null && !direction.isBlank()) a.put("direction", direction);
        if (comic != null && !comic.isBlank()) a.put("comic", comic.strip());
        if (setup) a.put("setup", true);
        return post("translate", a);
    }

    // ---- the two calls an agent waits on: a quick answer and a draft check (0.8.7) ----

    /** The most seconds a quick answer or a draft check may ask for: the protocol takes 5 to 300. */
    static final int MOST_SECONDS = 300;
    /** How much longer than a quick answer's or a draft check's own seconds the client waits for its answer: a minute. */
    static final Duration BEYOND = Duration.ofMinutes(1);
    /** The same for this client; a test shortens it. */
    volatile Duration beyond = BEYOND;

    static final String STOPPED = "Stopped: the connection was closed, which stops the call at the library.";
    static final String BROKE_OFF = "The library's answer broke off before it was complete: the call failed after it had begun. Ask again.";
    static final String BLANK = "The library sent no answer, only blanks: the call failed after it had begun. Ask again.";

    /** A quick answer with the library's own number of pages, ceiling and model: {@link #quick(String, int, int, String, List, String)}. */
    public JsonNode quick(String question) { return quick(question, 0, 0, null, null, null); }

    /** A quick answer reading {@code sources} pages (1 to 8; 0 for the library's own, 5) within {@code seconds} (5 to 300; 0 for the library's own). */
    public JsonNode quick(String question, int sources, int seconds) { return quick(question, sources, seconds, null, null, null); }

    /**
     * A quick answer from the web, checked ({@code library_quick}): up to three searches, up to {@code sources} pages read, and a short answer
     * whose every statement was read against the page it cites. Nothing is kept on the shelves. Returns the library's JSON, whose shape is
     * published as a JSON Schema ({@code schemas/library_quick.json} beside {@code LIBRARY_PROTOCOL.md}): {@code answer} holds only the
     * statements that stood, {@code claims} every statement with its {@code check}, {@code sources} the pages read, {@code deeper} the
     * research run to file when the answer is thin, and {@code said}, when present, why nothing was answered.
     *
     * <p><b>Waiting.</b> The call answers within its own ceiling: {@code seconds} when given, else the library's (50 seconds on a hosted
     * model and 90 on any other, unless the library's keeper set another). While it works the library writes a space every two seconds, so
     * this client's own timeout (60 seconds unless given to the constructor) is not used for it. Instead the client waits at most the call's
     * {@code seconds} and one minute more, or 300 seconds (the most a call may ask for) and one minute more when {@code seconds} is 0,
     * counted from the moment it sends the call. When that time has passed it closes the connection, which stops the call at the library,
     * and throws {@link LibraryException} with the code {@code unavailable}, status 0 and a sentence that says so.
     *
     * <p><b>Stopping.</b> Interrupt the thread that waits on the call ({@code Future.cancel(true)} of an executor's task does): the client
     * closes the connection, which stops the call at the library within seconds (nothing more is searched, fetched or asked of the model, and
     * what it had spent goes on the library's ledger as stopped), and throws {@link LibraryException} with the code {@code stopped} and status
     * 0. The thread's interrupt stays set.
     *
     * <p><b>Errors.</b> A refusal is a {@link LibraryException} with the library's code, its HTTP status and its data in
     * {@link LibraryException#error}, as for every call: {@code invalid_args} for an argument out of range (the client sends what it is
     * given and the library refuses it); {@code forbidden}, with {@code sign_in} where a caller with no account signs in; {@code rate_limited}
     * (429), with {@code retry_after}, the seconds to wait; {@code confirm} (422), with the help to show the person. An answer that breaks off
     * after it has begun, or that holds nothing but blanks, is a call that failed in the library or on the way: {@code unavailable}, with the
     * status that came (200) and a sentence that says so.
     *
     * @param question the question, as one would ask a search engine or a librarian
     * @param sources  the pages to read, 1 to 8; 0 for the library's own (5)
     * @param seconds  the most seconds the answer may take, 5 to 300; 0 for the library's own
     * @param model    the name of one of the library's models, or "auto" for best judgement; null for the library's own
     * @param allow    "self-harm" only when the person said yes after being shown the help the error {@code confirm} gave; null for none
     * @param locale   a language tag such as "es-MX", for that help; null for none
     */
    public JsonNode quick(String question, int sources, int seconds, String model, List<String> allow, String locale) {
        ObjectNode a = obj().put("question", question);
        if (sources != 0) a.put("sources", sources);
        if (seconds != 0) a.put("seconds", seconds);
        if (model != null && !model.isBlank()) a.put("model", model.strip());
        if (allow != null && !allow.isEmpty()) { ArrayNode al = a.putArray("allow"); for (String s : allow) al.add(s); }
        if (locale != null && !locale.isBlank()) a.put("locale", locale.strip());
        return waited("quick", a, seconds);
    }

    /** A draft checked against the pages it cites, its sources in a source list at its end: {@link #verify(String, List, int, String)}. */
    public JsonNode verify(String text) { return verify(text, null, 0, null); }

    /** A draft checked against the pages its {@code [n]} refer to: {@code sources} numbered from 1 in their order. */
    public JsonNode verify(String text, List<?> sources) { return verify(text, sources, 0, null); }

    /**
     * A draft checked against the pages it cites ({@code library_verify}): each statement read against the text of the page it cites, by the
     * same check as a quick answer's. Nothing is searched and nothing is kept on the shelves. Returns the library's JSON, whose shape is
     * published as a JSON Schema ({@code schemas/library_verify.json} beside {@code LIBRARY_PROTOCOL.md}): {@code claims} every statement
     * with its {@code check} and, for a supported one, {@code quote}, the passage of its page that shows it; {@code sources} each page with
     * whether it was read and why not; {@code said}, when present, why nothing was checked.
     *
     * <p>Waiting, stopping and errors are as for {@link #quick(String, int, int, String, List, String)}: the client waits at most the call's
     * {@code seconds} and one minute more (300 seconds and one minute more when {@code seconds} is 0), then closes the connection; an
     * interrupt of the waiting thread closes it at once; either way the library stops the check.
     *
     * @param text    the draft, with its citations as written: [n] numbers, a source list at its end, an address in round brackets, a markdown link
     * @param sources the addresses its [n] refer to, numbered from 1 in their order (strings), or objects {n, url} (maps); null for the draft's own list
     * @param seconds the most seconds the check may take, 5 to 300; 0 for the library's own
     * @param model   the name of one of the library's models, or "auto"; null for the library's own
     */
    public JsonNode verify(String text, List<?> sources, int seconds, String model) {
        ObjectNode a = obj().put("text", text);
        if (sources != null && !sources.isEmpty()) { ArrayNode s = a.putArray("sources"); for (Object src : sources) s.add(M.valueToTree(src)); }
        if (seconds != 0) a.put("seconds", seconds);
        if (model != null && !model.isBlank()) a.put("model", model.strip());
        return waited("verify", a, seconds);
    }

    /**
     * A call that answers within its own {@code seconds} (0: the most a call may ask for), after spaces the library writes while it works:
     * waited for that long and {@link #beyond} more, from the moment it is sent, whatever this client's timeout. At that time, and when the
     * waiting thread is interrupted, the exchange is cancelled, which closes its connection: the library stops the call at its next space.
     */
    private JsonNode waited(String route, ObjectNode args, int seconds) {
        Duration within = Duration.ofSeconds(seconds > 0 ? seconds : MOST_SECONDS).plus(beyond);
        args.putObject("patron").put("runtime", runtime);   // the did comes from the token, never asserted here
        HttpRequest.Builder b;
        try {
            b = HttpRequest.newBuilder(URI.create(base + "/v1/" + route)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(args)));
        } catch (IOException e) {
            throw new LibraryException("unavailable", 0, "The request could not be encoded: " + e.getMessage());
        }
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
        AtomicInteger head = new AtomicInteger();   // the status, once the head of the answer has come
        CompletableFuture<HttpResponse<String>> f = http.sendAsync(b.build(), info -> { head.set(info.statusCode()); return HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8); });
        HttpResponse<String> res;
        try {
            res = f.get(within.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);   // closes the connection
            throw new LibraryException("unavailable", 0, waitedSaid(seconds, beyond));
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new LibraryException("stopped", 0, STOPPED);
        } catch (ExecutionException e) {
            // the JDK's own words ("chunked transfer encoding, state: …") stay in the cause, for whoever reads a stack trace
            Throwable c = e.getCause() == null ? e : e.getCause();
            LibraryException failed = head.get() > 0 ? new LibraryException("unavailable", head.get(), BROKE_OFF)   // the answer had begun and did not end
                    : new LibraryException("unavailable", 0, "The library at " + base + " did not answer: nothing answers there, or the connection closed before an answer came.");
            failed.initCause(c);
            throw failed;
        }
        return answer(res);
    }

    /** What is said when a call's time and {@code beyond} more have passed with no answer: how long that was, and what closing the connection does. */
    static String waitedSaid(int seconds, Duration beyond) {
        long within = (seconds > 0 ? seconds : MOST_SECONDS) + beyond.toSeconds();
        return "No answer came within " + within + " seconds (" + (seconds > 0 ? "the call's " + seconds + " seconds" : "the " + MOST_SECONDS + " seconds a call may take at most")
                + " and " + beyond.toSeconds() + " more), so the connection was closed, which stops the call at the library.";
    }

    // ---- plumbing ----

    private static ObjectNode obj() { return M.createObjectNode(); }
    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    private JsonNode post(String route, ObjectNode args) { return post(route, args, null); }

    /** The same, with the caller's own key for an ask that starts a run, as the header Idempotency-Key ({@code key} null or blank: none). */
    private JsonNode post(String route, ObjectNode args, String key) {
        args.putObject("patron").put("runtime", runtime);   // the did comes from the token, never asserted here
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/v1/" + route)).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(M.writeValueAsString(args)));
            if (key != null && !key.isBlank()) b.header("Idempotency-Key", key.strip());
            return send(b);
        } catch (IOException e) {
            throw new LibraryException("unavailable", 0, "The request could not be encoded: " + e.getMessage());
        }
    }

    private JsonNode httpGet(String routeAndQuery) {
        return send(HttpRequest.newBuilder(URI.create(base + "/v1/" + routeAndQuery)).timeout(timeout).GET());
    }

    private JsonNode send(HttpRequest.Builder b) {
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
        HttpResponse<String> res;
        try {
            res = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new LibraryException("unavailable", 0, "The Librarian did not answer at " + base + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LibraryException("unavailable", 0, "Interrupted while waiting for " + base);
        }
        return answer(res);
    }

    /** The library's answer: its JSON; a refusal as its code, status and data; anything else as a {@link LibraryException} that says what came. */
    private static JsonNode answer(HttpResponse<String> res) {
        JsonNode body;
        try { body = M.readTree(res.body()); }
        catch (IOException e) { throw new LibraryException("unavailable", res.statusCode(), "The Librarian answered with something that is not JSON."); }
        if (res.statusCode() >= 400) {
            JsonNode err = body.path("error");
            throw new LibraryException(err.path("code").asText("unavailable"), res.statusCode(),
                    err.path("message").asText("HTTP " + res.statusCode()), err);
        }
        if (body == null || body.isMissingNode()) throw new LibraryException("unavailable", res.statusCode(), BLANK);   // nothing, or blanks alone: a call that failed after its head went out
        return body;
    }
}
