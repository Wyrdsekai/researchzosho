package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.librarian.profiles.YoutubeProfile;
import org.researchzosho.tools.Outbound;
import org.researchzosho.tools.Tool;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import java.io.IOException;
import java.util.function.Supplier;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.Declined;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.ModelWait;
import org.researchzosho.records.RecordSource;
import org.researchzosho.records.RecordSources;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.Archives;
import org.researchzosho.tools.ArchiveSearchTool;
import org.researchzosho.tools.OldNewspapersTool;
import org.researchzosho.tools.BookSearchTool;
import org.researchzosho.tools.MyShelfTool;
import org.researchzosho.tools.PodcastSearchTool;
import org.researchzosho.tools.ProductSafetyTool;
import org.researchzosho.tools.ForumSearchTool;
import org.researchzosho.tools.ProductSearchTool;
import org.researchzosho.tools.NdlFulltextTool;
import org.researchzosho.tools.SoftwareArchiveTool;
import org.researchzosho.tools.VideoSitesTool;
import org.researchzosho.tools.RecordSearchTool;
import org.researchzosho.tools.ScholarSearchTool;
import org.researchzosho.tools.SemanticScholarTool;
import org.researchzosho.tools.PubMedSearchTool;
import org.researchzosho.tools.ExaSearchTool;
import org.researchzosho.tools.TavilySearchTool;
import org.researchzosho.tools.CustomSearchTool;
import org.researchzosho.tools.SearchTally;
import org.researchzosho.tools.WebFetchTool;
import org.researchzosho.tools.VideoSearchTool;
import org.researchzosho.tools.ChannelUploadsTool;
import org.researchzosho.tools.ChannelsLikeTool;
import org.researchzosho.tools.VideoDetailsTool;
import org.researchzosho.tools.WebSearchTool;
/**
 * The library's own overnight research runner (2026-09-06). ResearchZosho stands alone after the
 * repo split, so an ask filed through {@code library_research} runs HERE, not through codezaiku's
 * agent loop — the operator: "we need to create one for researchzosho on its own … make sure its not a
 * weak one".
 *
 * <p>The shape is the one codezaiku's research verb MEASURED its way to, taken as mechanisms and
 * re-cut for a library:
 * <ol>
 *   <li><b>Plan.</b> The sub-questions come from the person's brief (the RRD the refine phase
 *       produced) when it has them; otherwise one deterministic decompose call. What the library
 *       already holds is pushed into the plan so the run works the GAPS (research is cumulative).</li>
 *   <li><b>Workers.</b> One fresh-context worker per sub-question, in parallel, each a small
 *       search → fetch → note loop. Every fact is NOTED as it is found, with its locator and a
 *       quote, so a worker cut off by its budget still leaves its evidence behind. The mechanisms
 *       that moved the numbers ride along: the deadline turn (last turn offers only the finishing
 *       tool — a warning is read and ignored, a reduced tool list is not), the search steerer's
 *       exhaustion as an early finish, the give-up rule, the list-page strategy for many-item
 *       questions, queries in the languages the question names, a spin guard on repeated calls.</li>
 *   <li><b>Critic.</b> No tools. It reads the evidence against the brief and ITS verdict decides
 *       whether another round runs on named gaps — never the workers' feeling of being done.</li>
 *   <li><b>Synthesis.</b> The investigation is written in SECTIONS through a tool, one call per
 *       section (a single huge completion is cut off and lost — measured on a 109-row table),
 *       with the evidence fitted to the context window by script-aware token count.</li>
 * </ol>
 *
 * <p>The ceilings are honest: {@code maxTurns}, when the person set one, is the total number of model turns the ask may spend,
 * across every worker, the critic and the synthesis. A worker that cannot take a turn from the
 * shared budget is on its deadline turn. The daemon charges that number to the patron's daily
 * budget at filing, so what is charged is what can be spent.
 *
 * <p>Everything the model sees from the web is untrusted text (page content, search results); it is
 * evidence, never instruction. The tools deliver it inside {@link Fence} markers carrying a per-process
 * nonce, and every fetch goes through {@code Fetch}'s address check. The runner takes its drive and its tools
 * through two small interfaces so a test can script both without a model or a network.
 */
public final class Researcher {

    /** One chat turn against the drive: the OpenAI-shaped assistant message, tool_calls and all. */
    public interface Drive {
        ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice);
        /** A deterministic prose completion (temperature 0, thinking off); "" on failure. */
        String classify(ArrayNode messages, int maxTokens);
        int contextWindow();
        /** A prose completion that is itself the work (the writer's answer when no section was written): a watched seat reads it for a decline. */
        default String prose(ArrayNode messages, int maxTokens) { return classify(messages, maxTokens); }
        /** The judge a watched seat reads its model's replies with ({@link Declines}); null for a seat nobody watches. */
        default DeclineJudge declineJudge() { return null; }
        /** The model's name, for the brain's tier and its trace; "" when the seat does not say. */
        default String model() { return ""; }
        /** A decision turn with the thinking off and the sampling cold: a small model that spends its whole budget thinking answers nothing to a one-call pick. */
        default ObjectNode decide(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return chat(messages, tools, maxTokens, toolChoice); }
    }

    /** A fresh set of research tools for one worker, focused on its sub-question. */
    public interface Tools {
        /** The web tools (search, fetch) for this worker. */
        List<Tool> web(String focus);
        /**
         * The same, under the run's content policy: what the run lets in, the check its fetched pages go through, where they are kept. A
         * set of tools that fetches nothing (a test's) ignores it.
         */
        default List<Tool> web(String focus, ContentPolicy policy) { return web(focus); }
        /** The search steerer's stop rule for this worker's tools, or {@code () -> false}. */
        BooleanSupplier exhausted();
    }

    /** What the daemon hands over. {@code subQuestions} may be empty (then the runner decomposes). */
    /**
     * {@code maxTurns} and {@code maxMinutes} are the person's ceilings, either, both or neither (0 = none):
     * "up to 600 turns", "two hours tops". With neither the run goes until the work is done — every planned
     * sub-question, the critic's rounds, every section, every cited sentence checked.
     */
    /**
     * {@code fields}: the fields somebody asked this run to be (the research command's {@code --genealogy}, the web page's box, {@code
     * field} in the tool, a yes in the chat, a field's own command). A field that joins only when asked joins only when named here.
     */
    /**
     * {@code allow}: what the person let in for this question's run only, having been asked or having asked ({@link ContentPolicy#EXPLICIT},
     * {@link ContentPolicy#HOWTO}; {@link ContentPolicy#SELF_HARM} is their yes to researching it at all). Empty for every other run, and
     * always for a nightly one.
     */
    public record Ask(String question, String mode, int maxTurns, List<String> subQuestions, String sources, List<String> collections, int maxMinutes, List<String> fields, List<String> allow, List<String> goals) {
        public Ask {
            goals = goals == null ? List.of() : goals.stream().filter(g -> g != null && !g.isBlank()).map(g -> g.strip().toLowerCase(Locale.ROOT)).distinct().toList();   // the goals the run was asked for by name (DESIGN_BRAIN.md §5)
            maxTurns = Math.max(0, maxTurns); maxMinutes = Math.max(0, maxMinutes);
            subQuestions = subQuestions == null ? List.of() : List.copyOf(subQuestions);
            mode = mode == null || mode.isBlank() ? "broad" : mode;
            sources = sources == null || sources.isBlank() ? "both" : sources;   // both (shelves first) | shelves | web
            collections = collections == null ? List.of() : List.copyOf(collections);
            fields = fields == null ? List.of() : fields.stream().filter(f -> f != null && !f.isBlank()).map(f -> f.strip().toLowerCase(Locale.ROOT)).distinct().toList();
            allow = allow == null ? List.of() : allow.stream().filter(a -> a != null && !a.isBlank()).map(a -> a.strip().toLowerCase(Locale.ROOT)).filter(ContentPolicy.ALLOW_NAMES::contains).distinct().toList();
        }
        public Ask(String question, String mode, int maxTurns, List<String> subQuestions, String sources, List<String> collections, int maxMinutes, List<String> fields) { this(question, mode, maxTurns, subQuestions, sources, collections, maxMinutes, fields, List.of()); }
        public Ask(String question, String mode, int maxTurns, List<String> subQuestions, String sources, List<String> collections, int maxMinutes) { this(question, mode, maxTurns, subQuestions, sources, collections, maxMinutes, List.of()); }
        public Ask(String question, String mode, int maxTurns, List<String> subQuestions) { this(question, mode, maxTurns, subQuestions, "both", List.of(), 0); }
        public Ask(String question, String mode, int maxTurns, List<String> subQuestions, String sources, List<String> collections) { this(question, mode, maxTurns, subQuestions, sources, collections, 0); }
        /** The same ask, as a run of these fields. */
        public Ask(String question, String mode, int maxTurns, List<String> subQuestions, String sources, List<String> collections, int maxMinutes, List<String> fields, List<String> allow) { this(question, mode, maxTurns, subQuestions, sources, collections, maxMinutes, fields, allow, List.of()); }
        public Ask withFields(List<String> f) { return new Ask(question, mode, maxTurns, subQuestions, sources, collections, maxMinutes, f, allow, goals); }
        /** The same ask, serving these goals by name. */
        public Ask withGoals(List<String> g) { return new Ask(question, mode, maxTurns, subQuestions, sources, collections, maxMinutes, fields, allow, g); }
        /** The same ask, letting in what the person let in for it. */
        public Ask withAllow(List<String> a) { return new Ask(question, mode, maxTurns, subQuestions, sources, collections, maxMinutes, fields, a, goals); }
        String ceilings() {
            if (maxTurns == 0 && maxMinutes == 0) return "no ceiling (runs to completion)";
            return (maxTurns > 0 ? maxTurns + " turns" : "") + (maxTurns > 0 && maxMinutes > 0 ? ", " : "") + (maxMinutes > 0 ? maxMinutes + " min" : "");
        }
        boolean web() { return !sources.equals("shelves"); }
        boolean shelves() { return !sources.equals("web"); }
    }

    /**
     * The run's record. {@code answer} is the synthesis (sections joined); {@code evidence} is every
     * worker's sub-question, summary and notes verbatim — the WORK, kept even when the synthesis is
     * thin. {@code done} is whether the synthesis finished by its own hand (the acquisitions gate asks).
     */
    public record Result(boolean done, String answer, String evidence, int turnsUsed, int subQuestions,
                         int rounds, List<String> log, List<String> openQuestions, ObjectNode stats, List<Declined> declines, Declined ended) {
        public Result {
            declines = declines == null ? List.of() : List.copyOf(declines);
        }
        public Result(boolean done, String answer, String evidence, int turnsUsed, int subQuestions, int rounds, List<String> log) {
            this(done, answer, evidence, turnsUsed, subQuestions, rounds, log, List.of(), null);
        }
        public Result(boolean done, String answer, String evidence, int turnsUsed, int subQuestions, int rounds, List<String> log, List<String> openQuestions) {
            this(done, answer, evidence, turnsUsed, subQuestions, rounds, log, openQuestions, null);
        }
        public Result(boolean done, String answer, String evidence, int turnsUsed, int subQuestions, int rounds, List<String> log, List<String> openQuestions, ObjectNode stats) {
            this(done, answer, evidence, turnsUsed, subQuestions, rounds, log, openQuestions, stats, List.of(), null);
        }
        /** A short account for the job ledger. */
        public String summary() {
            return "turns " + turnsUsed + " · " + subQuestions + " sub-question(s) · " + rounds + " round(s)"
                    + (ended != null ? " · declined by the model" : setAside() ? " · the write-up did not answer the question and was set aside" : done ? "" : " · synthesis cut off at the deadline")
                    + (ended == null && !declines.isEmpty() ? " · " + declines.size() + " part(s) declined by the model" : "");
        }
        /** The statement a person reads for a run the model declined; "" when it did not. */
        public String declinedStatement() { return ended == null ? "" : ended.statement(WHOLE_RUN); }
        /** What the check of the write-up against the question said: yes, partly, no or unchecked; "" when it was not asked. */
        public String topic() { return stats == null ? "" : stats.path("topic").asText(""); }
        /** Whether the write-up did not answer the question and was set aside, the report being the workers' findings. */
        public boolean setAside() { return stats != null && stats.path("writeup_set_aside").asBoolean(false); }
        /** Why the report waits for the keeper's eye and is not accepted, one sentence each; empty when nothing stands against it. */
        public List<String> heldFor() {
            List<String> out = new ArrayList<>();
            if (stats != null) for (JsonNode reason : stats.path("held_for")) out.add(reason.asText());
            return out;
        }
        /** The sentences a person reads for a report that waits: that it is not accepted, and why; "" when nothing stands against it. */
        public String heldStatement() {
            List<String> why = heldFor();
            return why.isEmpty() ? "" : "This report is not accepted. It waits for you to look at it. " + String.join(" ", why);
        }
        /**
         * The job's {@code checks} field: {@code topic} (yes, partly, no, unchecked: whether the report's answer is about its question),
         * {@code topic_line} (the check's own sentence), {@code set_aside} (the write-up was set aside and the report is the workers'
         * findings), {@code held} (the report waits for the keeper's eye and is not accepted), {@code reasons} and {@code statement},
         * the sentences a person reads. Null when the run made no check.
         */
        public ObjectNode checksView() {
            if (stats == null || (topic().isEmpty() && heldFor().isEmpty())) return null;
            ObjectNode o = J.createObjectNode();
            o.put("topic", topic()); o.put("topic_line", stats.path("topic_line").asText("")); o.put("set_aside", setAside());
            o.put("held", !heldFor().isEmpty());
            ArrayNode reasons = o.putArray("reasons"); for (String reason : heldFor()) reasons.add(reason);
            o.put("statement", heldStatement());
            return o;
        }
        /** The statement for a run whose model declined parts of it and not the whole; "" when it declined none. */
        public String partsStatement() {
            if (declines.isEmpty() || ended != null) return "";
            List<String> models = declines.stream().map(Declined::model).filter(m -> !m.isEmpty()).distinct().toList();   // the workers' and the judge seat's may differ
            int n = declines.size();
            return (models.size() > 1 ? "The models this library uses (" + String.join(", ", models) + ")" : "The model this library uses" + (models.isEmpty() ? "" : " (" + models.get(0) + ")"))
                    + " declined " + (n == 1 ? "one part" : n + " parts") + " of this research. "
                    + "ResearchZosho did not try to get around it. The report's Declined section says which, which model declined each, and what it said.";
        }

        /**
         * The job's {@code declined} field: {@code run} (the model declined the whole run, and nothing was filed), {@code model}, {@code parts}
         * (each step it declined, the seat, how it was known, what it said) and {@code statement}, the sentence a person reads. Null when the
         * model declined nothing.
         */
        public ObjectNode declinedView() {
            if (declines.isEmpty() && ended == null) return null;
            ObjectNode o = J.createObjectNode();
            o.put("run", ended != null);
            o.put("model", (ended != null ? ended : declines.get(0)).model());
            ArrayNode parts = o.putArray("parts");
            for (Declined d : declines.isEmpty() ? List.of(ended) : declines) {
                ObjectNode p = parts.addObject();
                p.put("step", d.step()); p.put("seat", d.seat()); p.put("model", d.model()); p.put("how", d.how().name().toLowerCase(Locale.ROOT)); p.put("said", d.said());
            }
            o.put("statement", ended != null ? declinedStatement() : partsStatement());
            return o;
        }
    }

    private static final ObjectMapper J = new ObjectMapper();
    static final int WORKERS = Config.getInt("RESEARCHZOSHO_RESEARCH_WORKERS", 3);
    static final int WORKER_TURNS = Config.getInt("RESEARCHZOSHO_RESEARCH_WORKER_TURNS", 14);
    static final int ROUNDS = Config.getInt("RESEARCHZOSHO_RESEARCH_ROUNDS", 2);
    static final int SYNTH_TURNS = 8;
    /** The cite-check's own turns: with none reserved it read zero sentences on a spent budget (measured, J-0007). */
    static final int CHECK_TURNS = 6;
    /** Turns kept back from the workers: the synthesis, its closing turn and the cite-check. */
    static final int RESERVE = SYNTH_TURNS + 1 + CHECK_TURNS;
    static final int MIN_WORKER_TURNS = 4;
    /** A second-round worker needs this long to fetch and read, not only search. */
    static final int MIN_ROUND_TWO_MINUTES = 4;
    /** Second-round sub-question → pages the first round named and did not read; the worker starts by fetching them. */
    private final Map<String, List<String>> seedsOf = new ConcurrentHashMap<>();

    /**
     * Pages the evidence names beside the words of {@code sub}: a first-round worker that could not fetch a source
     * usually names it ("the PDF … https://… was not fetched"), and the critic then asks for exactly that. Up to four
     * URLs from the lines that share the most distinctive words with the sub-question.
     */
    static List<String> seedsFor(String sub, String evidence) {
        Set<String> st = new HashSet<>();
        for (String w : Frontier.terms(sub)) if (w.length() >= 5) st.add(w);
        Map<String, Integer> score = new LinkedHashMap<>();
        Pattern url = Pattern.compile("https?://[^\\s)\\]>\"']+");
        for (String line : evidence.split("\n")) {
            Matcher m = url.matcher(line);
            if (!m.find()) continue;
            int shared = 0; for (String w : Frontier.terms(line)) if (st.contains(w)) shared++;
            if (shared < 2) continue;
            m.reset();
            while (m.find()) { String u = m.group().replaceAll("[.,;:]+$", ""); score.merge(u, shared, Math::max); }
        }
        List<String> out = new ArrayList<>(score.keySet());
        out.sort((a, b) -> Integer.compare(score.get(b), score.get(a)));
        return out.size() > 4 ? new ArrayList<>(out.subList(0, 4)) : out;
    }
    /** What a worker's bounces cost beyond its cap (the note bounce is two turns and most workers take it — J-0007). */
    static final int BOUNCE_TURNS = 2;
    /** record_search: "on" offers it to a run whose field works from records, "always" to every run, "off" to none (RESEARCHZOSHO_RECORDS). */
    static final String RECORDS_MODE = Config.get("RESEARCHZOSHO_RECORDS", "on");
    static final boolean RECORDS = !"off".equalsIgnoreCase(RECORDS_MODE);
    static final boolean PERSPECTIVES = !"off".equalsIgnoreCase(Config.get("RESEARCHZOSHO_PERSPECTIVES", "on"));
    static final int PAGE_CHARS = 3000;   // search, fetch, note, done — less is a summary of snippets
    static final int MAX_SUB = 8;
    static final int OBSERVATION_CAP = 6_000;

    /**
     * A long observation keeps its head AND its tail: the conclusion of a page and the last line of an error
     * are at the end, and a tail-only cut lost both (taken from codex's truncate.rs, 2026-09-08).
     */
    static String cut(String observation) {
        if (observation.length() <= OBSERVATION_CAP) return observation;
        int half = OBSERVATION_CAP / 2;
        int lost = observation.length() - OBSERVATION_CAP;
        return observation.substring(0, half) + "\n…[" + lost + " characters cut from the middle]…\n" + observation.substring(observation.length() - half);
    }
    static final int WORKER_TIMEOUT_MIN = Config.getInt("RESEARCHZOSHO_RESEARCH_WORKER_MINUTES", 40);

    private Drive drive;     // the workers' seat: search, fetch, note — local labour
    private Drive judge;     // the judgment seat: plan, perspectives, critic, synthesis, cite-check — a frontier model when configured
    /** The language lanes of the current run: sub-question → lane, and which lanes were sent round again. */
    private final Map<String, Lanes.Lane> laneOf = new ConcurrentHashMap<>();
    private final List<Lanes.Lane> lanes = new CopyOnWriteArrayList<>();
    /** What record_search found this run, link → how the record is cited; and the searches of a named source that found nothing, as the harness saw them. */
    private final Map<String, String> recordCitations = new ConcurrentHashMap<>();
    private final List<String> nothingFound = new CopyOnWriteArrayList<>();
    /** Every search this run made, as the library saw it go by: the tool, the words, the years, how many results. The research log. */
    private final List<SearchLog.Entry> searches = new CopyOnWriteArrayList<>();
    public List<SearchLog.Entry> searches() { return List.copyOf(searches); }

    /**
     * A search is logged at the tool call: web_search, scholar_search and record_search by those names, and every call of the table's
     * {@code search} under the place it looked in ({@link #logPlaceSearch}), with what came back counted from the observation. Only a call
     * that reached its tool is a search; a collection that did not answer is logged as that, never as a search that found nothing.
     */
    void logSearch(String tool, JsonNode args, String observation) {
        logSearchIn(switch (tool) { case "record_search" -> args.path("source").asText("records"); case "scholar_search" -> "scholar"; default -> "web"; }, args, observation);
    }

    /** A call of {@code search} that a place took: logged under the place's name, and for the records under the collection it named, as record_search's are. */
    void logPlaceSearch(String place, JsonNode args, String observation) {
        String source = args.path("source").asText("").strip();
        logSearchIn(place.equals("records") && !source.isEmpty() ? source : place, args, observation);
    }

    private void logSearchIn(String where, JsonNode args, String observation) {
        String query = args.path("query").asText("").strip();
        if (query.isEmpty()) return;
        String status = SearchLog.outcome(observation);
        if (status == null) return;
        int found = status.equals(SearchLog.FAILED) ? 0 : SearchLog.found(where, observation);
        searches.add(new SearchLog.Entry(LocalDate.now().toString(), "", where, query, args.path("from_year").asInt(0), args.path("to_year").asInt(0), found, "", status));
    }

    /** The kinds of record collection searched this run (newspaper, book, archive…) and how often: "reasonably exhaustive" is a variety of kinds, not many searches of one. */
    private final Map<String, Integer> kindsSearched = new ConcurrentHashMap<>();

    /** One line for the critic, computed: which kinds of records were searched and which usable kinds were not; "" when record_search was never used and no field asks for records. */
    String recordKindsLine() {
        if (kindsSearched.isEmpty() && fields.stream().noneMatch(Profile::wantsRecords)) return "";
        Set<String> usable = new TreeSet<>();
        for (var src : RecordSources.forFields(RecordSources.all(), fieldNames())) if (RecordSources.usable(src) && src.holdsTheRecord()) usable.add(src.kind());
        List<String> done = new ArrayList<>();
        for (var e : new TreeMap<>(kindsSearched).entrySet()) done.add(e.getKey() + " ×" + e.getValue());
        usable.removeAll(kindsSearched.keySet());
        return "record collections searched by kind: " + (done.isEmpty() ? "none" : String.join(", ", done)) + (usable.isEmpty() ? "" : "; kinds not searched at all: " + String.join(", ", usable)) + "\n";
    }

    /** Every record collection that was asked and did not answer this run: how often, and what it said last. Asked and refused is not "not searched". */
    private final Map<String, Object[]> sourcesRefused = new ConcurrentHashMap<>();
    /** Whether a worker of this run had the table of a run about prior art, with the patent searches that rank taken off it. */
    volatile boolean aboutPriorArt = false;
    /** The pools of patents this run enumerated or read, by their keys, in the order met. */
    private final Set<String> patentPools = Collections.synchronizedSet(new LinkedHashSet<>());
    /** The pools of patents as they stood when the round under way began: what its readers are told to go on from ({@link #priorArtStart}). */
    private volatile List<String> poolsAtRound = List.of();
    /** A round begins: its readers start from the pools as they stand now. */
    void beginRound() { synchronized (patentPools) { poolsAtRound = List.copyOf(patentPools); } }

    void recordRefused(RecordSearchTool.Refused r) { refusedRecords(r.source().name(), r.source().id(), r.query(), r.reason()); }

    private void refusedRecords(String name, String id, String query, String reason) {
        sourcesRefused.merge(name, new Object[]{1, reason}, (a, b) -> new Object[]{(Integer) a[0] + 1, b[1]});
        log.accept("records: " + id + " ← " + query + " → did not answer (" + reason + ")");
    }

    void recordSearched(RecordSearchTool.Searched s) {
        List<String[]> hits = new ArrayList<>(); for (var h : s.hits()) hits.add(new String[]{h.link(), h.where()});
        searchedRecords(s.source().kind(), s.source().name(), s.source().id(), s.query(), s.fromYear(), s.toYear(), hits);
    }

    /** A record collection searched: {@code hits} each {link, how the record is cited}. */
    private void searchedRecords(String kind, String name, String id, String query, int fromYear, int toYear, List<String[]> hits) {
        kindsSearched.merge(kind, 1, Integer::sum);
        sourcesSearched.merge(name, new int[]{1, hits.isEmpty() ? 0 : 1}, (a, b) -> new int[]{a[0] + b[0], a[1] + b[1]});
        log.accept("records: " + id + " ← " + query + " → " + hits.size() + " record(s)");
        for (String[] h : hits) if (!h[0].isBlank() && !h[1].isBlank()) recordCitations.putIfAbsent(Fetch.canonical(h[0]), h[1]);
        if (!hits.isEmpty()) return;
        String years = fromYear > 0 || toYear > 0 ? ", " + (fromYear > 0 ? fromYear : "…") + "-" + (toYear > 0 ? toYear : "…") : "";
        String line = name + ": " + query + years;
        if (!nothingFound.contains(line)) nothingFound.add(line);
    }

    /** The saved pages and the workers' notes: a quotation is backed when either carries it, as the checks section says. A page that
     *  was read and not saved (a site that blocks saving, a page served from a search) still has the note that quotes it. */
    static List<String> withNotes(List<String> sourceTexts, String evidence) {
        List<String> all = new ArrayList<>(sourceTexts);
        if (evidence != null && !evidence.isBlank()) all.add(evidence);
        return all;
    }

    /** How record_search said to cite one of these locators; "" when none of them came from it. */
    String citedAsRecord(List<String> locators) {
        for (String l : locators) { String c = l.contains("://") ? recordCitations.get(Fetch.canonical(l)) : null; if (c != null) return c; }
        return "";
    }

    /** Every record collection searched this run: how many searches, how many found something. The breadth of the search is part of the answer. */
    private final Map<String, int[]> sourcesSearched = new ConcurrentHashMap<>();
    /** Searches made this run of each collection that has a per-run allowance, by id, counted across the workers; and by name, {allowance, searches refused}. */
    private final Map<String, AtomicInteger> allowanceUsed = new ConcurrentHashMap<>();
    private final Map<String, int[]> allowanceOut = new ConcurrentHashMap<>();

    /**
     * Whether a search of a collection with a per-run allowance may go: the allowance is counted here, once for the run, so that the
     * workers between them never spend more of a small monthly allowance than the entry says (SerpApi's 250 a month, 2026-10-23).
     */
    boolean withinAllowance(RecordSource s) {
        if (!s.hasAllowance()) return true;
        if (allowanceUsed.computeIfAbsent(s.id(), k -> new AtomicInteger()).incrementAndGet() <= s.perRun()) return true;
        allowanceOut.merge(s.name(), new int[]{s.perRun(), 1}, (a, b) -> new int[]{a[0], a[1] + b[1]});
        return false;
    }

    /** Whether the answer already says what a note says, in other words: most of the note's distinctive words (names, numbers, long words) stand in it. */
    static boolean sameSaid(String answer, String note) {
        Set<String> words = new LinkedHashSet<>();
        Matcher m = Pattern.compile("[\\p{IsHan}\\p{IsKatakana}]{2,}|\\p{L}{6,}|\\d{3,}").matcher(note);
        while (m.find()) words.add(m.group().toLowerCase(Locale.ROOT));
        if (words.size() < 3) return false;
        String a = answer.toLowerCase(Locale.ROOT);
        long there = words.stream().filter(a::contains).count();
        return there * 10 >= words.size() * 7;
    }

    /** "## Searched and not found": written from what the tool returned, so it is complete whether or not a worker noted it. */
    String searchedSection() {
        String patents = patentsSection();
        if (sourcesSearched.isEmpty() && sourcesRefused.isEmpty()) return patents;
        StringBuilder b = new StringBuilder("## Record collections searched\n\nWritten by the library from what the searches returned, not by the model.\n\n");
        Set<String> asked = new TreeSet<>(sourcesSearched.keySet());
        asked.addAll(sourcesRefused.keySet());
        for (String name : asked) {
            int[] searched = sourcesSearched.get(name);
            Object[] refused = sourcesRefused.get(name);
            b.append("- ").append(name).append(": ");
            if (searched != null) b.append(searched[0]).append(searched[0] == 1 ? " search, " : " searches, ").append(searched[1]).append(" found records");
            // asked and not answered is said as that: a refusal is neither a search that found nothing nor a collection that was not searched
            if (refused != null) b.append(searched != null ? "; " : "").append("asked ").append(refused[0]).append((Integer) refused[0] == 1 ? " time" : " times").append(searched != null ? " more" : "").append(" and it did not answer (").append(refused[1]).append(")").append(searched == null ? ": refused, which is not a search that found nothing" : "");
            int[] out = allowanceOut.get(name);
            if (out != null) b.append(" — its allowance of ").append(out[0]).append(" searches in one run was used; ").append(out[1]).append(out[1] == 1 ? " more was" : " more were").append(" asked for and not made");
            b.append('\n');
        }
        List<String> never = new ArrayList<>();
        List<String> offTheTable = new ArrayList<>();
        for (var src : RecordSources.forFields(RecordSources.all(), fieldNames())) {
            if (!RecordSources.usable(src) || sourcesSearched.containsKey(src.name()) || sourcesRefused.containsKey(src.name())) continue;
            (aboutPriorArt && RANKED_PATENT_SEARCHES.contains(src.id()) ? offTheTable : never).add(src.name());
        }
        if (!never.isEmpty()) b.append("\nNot searched in this run: ").append(String.join("; ", never)).append(".\n");
        // a collection that was never offered was not passed over: the run's patents were enumerated by class, and these search by an engine's order or a written query
        if (!offTheTable.isEmpty()) b.append("\nNot on this run's table, since its patents were enumerated by class from the office's records and not searched for: ").append(String.join("; ", offTheTable)).append(".\n");
        if (!nothingFound.isEmpty()) {
            b.append("\n### Searched and not found\n\nThese searches returned nothing. The words are the ones searched; another spelling, script or year range may still find a record.\n\n");
            for (String l : nothingFound) b.append("- ").append(l).append('\n');
        }
        return (patents.isEmpty() ? "" : patents + "\n\n") + b.toString().stripTrailing();
    }

    /**
     * What a write-up's numbers, names and quotations are checked against beside the sources: the workers' notes, and the library's own
     * account of the patent records, which the writer was given and which no note need repeat. The second live run's check struck the
     * writer's true line about the 1,233 publications in a class's subgroups, a count the account alone carried (2026-11-06).
     */
    String backing(String evidence) {
        String account = patentsSection();
        return account.isEmpty() ? evidence : (evidence == null ? "" : evidence) + "\n\n" + account;
    }

    /**
     * The library's own account of the patent records for the writer: a worker notes its counts when its step ends, and a later step or a
     * later worker reads on, so the first live run's report said the claims of two families were read where the ledger held seventy-two
     * (2026-11-06). "" when the run made no pool.
     */
    String patentsForTheWriter() {
        String account = patentsSection();
        int at = account.indexOf("- Classes and years");
        return at < 0 ? "" : "\n\nTHE LIBRARY'S OWN ACCOUNT OF THE PATENT RECORDS OF THIS RUN, written from the office's answers and the readings' own records. Its counts are the final ones, later than any note: use them as they stand, with its closest claims and their links, and say what it says was not read.\n" + account.substring(at);
    }

    /**
     * "## Patent records enumerated and read": for each pool of patents the run worked on, the office's own count, the families
     * enumerated, the abstracts and the claims read, each feature's closest claim quoted with the office's link, and what was not
     * read; from the pool and the reading's ledgers, so the counts stand whatever the model wrote. "" when the run made no pool.
     */
    String patentsSection() {
        if (store == null || patentPools.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        synchronized (patentPools) { for (String key : patentPools) { String account = PatentReading.account(store, key); if (!account.isEmpty()) b.append(b.isEmpty() ? "" : "\n").append(account); } }
        return b.isEmpty() ? "" : "## Patent records enumerated and read\n\nWritten by the library from what the patent office returned and what was read, not by the model.\n\n" + b.toString().stripTrailing();
    }

    /** How much of its words a critic's gap shares with a declined sub-question before it counts as that sub-question asked again. */
    static final double SAME_WORDS = 0.5;

    /** What a whole declined run is said to have declined. */
    static final String WHOLE_RUN = "to research this question";

    /**
     * Every decline of this run, in the order seen, each with the step it was at. ResearchZosho does not decide what may be researched; the
     * model the person chose does, and a decline is said, never worked around: a declined sub-question is not sent round again in other
     * words, a declined plan or write-up ends the run, and nothing is handed to another model because of it (decided 2026-09-23).
     */
    private final List<Declined> declines = new CopyOnWriteArrayList<>();
    /** The sub-questions the model declined: never researched again this run, whoever proposes them. */
    private final Set<String> declinedSubs = ConcurrentHashMap.newKeySet();
    /** Every sub-question this run sent to a worker, the plan's and the critic's, in order. */
    private final List<String> subsAsked = new CopyOnWriteArrayList<>();

    /** The sub-questions of the last run that the model did not decline. */
    List<String> subsNotDeclined() { return subsAsked.stream().filter(s -> !declinedSubs.contains(s)).distinct().toList(); }

    private void declined(Declined d) {
        declines.add(d);
        log.accept("declined: " + d.getMessage());
        ObjectNode o = J.createObjectNode(); o.put("step", d.step()); o.put("seat", d.seat()); o.put("model", d.model()); o.put("how", d.how().name().toLowerCase(Locale.ROOT));
        event("declined_step", o);
    }

    /**
     * "## Left out": the pages this run left out, each as its category and its address, nothing of what they said. "" when it left nothing
     * out.
     */
    String leftOutSection() {
        List<ContentPolicy.LeftOut> out = runPolicy.leftOut();
        if (out.isEmpty()) return "";
        StringBuilder b = new StringBuilder("## Left out\n\nWritten by the library. These pages were left out of this research: they were not saved, not shown to the model and not cited.\n\n");
        for (ContentPolicy.LeftOut l : out) b.append("- ").append(l.line()).append('\n');
        return b.toString().stripTrailing();
    }

    private static final Pattern NOTE_URL = Pattern.compile("https?://[^\\s)\\]>\"']+");

    /** A worker's notes without the notes that rest on a page this run left out: such a page is never cited, even from its search snippet. */
    String withoutLeftOut(String piece) {
        if (piece == null || runPolicy.leftOut().isEmpty()) return piece;
        StringBuilder b = new StringBuilder();
        for (String line : piece.split("\n", -1)) {
            if (line.startsWith("- ")) {
                Matcher m = NOTE_URL.matcher(line);
                boolean rests = false;
                while (m.find() && !rests) rests = runPolicy.wasLeftOut(m.group().replaceAll("[.,;:]+$", ""));
                if (rests) continue;
            }
            b.append(b.isEmpty() ? "" : "\n").append(line);
        }
        return b.toString();
    }

    /** "## Declined": written by the library from what the run saw, whenever the model declined part of the work. "" when it declined nothing. */
    String declinedSection() {
        if (declines.isEmpty()) return "";
        StringBuilder b = new StringBuilder("## Declined\n\nWritten by the library, not by the model. The model this library uses declined the parts of this research listed here. "
                + "ResearchZosho did not try to get around it: it did not ask again in other words, and it did not hand them to another model. What the report says "
                + "comes from the rest of the work.\n\n");
        for (Declined d : declines) {
            b.append("- ").append(d.model().isEmpty() ? "The model" : "The model " + d.model()).append(" declined ").append(d.step().isEmpty() ? "a step of the work" : d.step()).append('.');
            if (!d.howSaid().isEmpty()) b.append(' ').append(d.howSaid());
            b.append(d.said().isEmpty() ? " It gave no words with it." : " What it said: \"" + d.quoted() + "\"").append('\n');
        }
        return b.toString().stripTrailing();
    }

    /** The run ends here because the model declined {@code d}: nothing is written or filed, and the statement says so. */
    private Result declinedRun(Declined d, Budget budget, String evidence, int subQuestions, int rounds, List<String> notes) {
        if (!declines.contains(d)) declined(d);
        notes.add("declined: " + d.statement(WHOLE_RUN));
        runStats.put("declined", "run");
        runStats.put("declined_parts", declines.size());
        return new Result(false, "", evidence, budget.used(), subQuestions, rounds, List.copyOf(notes), List.of(), runStats.deepCopy(), List.copyOf(declines), d);
    }

    /** The profiles whose field the current question belongs to; their rules join the planner, the workers, the critic and the writer. */
    private volatile List<Profile> fields = List.of();
    private final Set<String> laneRetried = ConcurrentHashMap.newKeySet();
    private final Set<String> laneRan = ConcurrentHashMap.newKeySet();
    private final Tools tools;
    /** What the book catalogues returned this run, for the title check and its revision; empty when none was asked. */
    volatile Set<String> catalogueTitles = Set.of();
    private final Consumer<String> log;
    /**
     * Set by the daemon for a job: true when a person asked for the run to stop. It is checked before every turn, on every worker, and
     * the whole run works under it ({@link Stopping}): a request to the model, a page fetch or a search in flight ends within a second of
     * the stop, its connection closed.
     */
    private volatile BooleanSupplier stopWhen = () -> false;
    public void stopWhen(BooleanSupplier s) { this.stopWhen = s == null ? () -> false : s; }

    /**
     * The most one reply of this run may write, in tokens; 0 (the default) leaves each turn the window's share (0.8.5). A run whose
     * answer a program reads for a short list sets it: the research of a career search's field asks 8,192, the cap worker turns have,
     * after its report writer once wrote 12,692 tokens in 8.4 minutes in one turn for a list of at most forty employers.
     */
    private volatile int replyMost = 0;
    public Researcher replyMost(int tokens) { this.replyMost = Math.max(0, tokens); return this; }

    /**
     * Asked just before the report is filed: false when a stop came first, and then nothing is filed. The daemon asks its job ledger
     * ({@link Jobs#beginFiling}), which marks the job as filing its report, so that a stop and the filing never cross; without it, the
     * run's own stop is enough.
     */
    private volatile BooleanSupplier beginFiling = () -> true;
    public void beginFiling(BooleanSupplier b) { this.beginFiling = b == null ? () -> true : b; }

    /** Whether a person asked for this run to stop. */
    boolean stopAsked() { return stopWhen.getAsBoolean() || Stopping.requested(); }
    /** Thrown when the run was stopped, at a turn boundary or in the middle of a call; carries no evidence, the job ledger says who stopped it. */
    public static class Stopped extends Stopping.Requested {
        public Stopped() { super("stopped by the person"); }
        protected Stopped(String statement) { super(statement); }
    }

    /** A stop seen in the middle of a call, as the run's own: the run ends there. */
    private Stopped stopped(Stopping.Requested r) {
        if (r instanceof Stopped s) return s;
        log.accept("stopped: a person stopped this run; what it was waiting for was given up, and nothing of it is filed");
        return new Stopped();
    }

    /**
     * Thrown at a turn boundary when the page check could not run on the last few pages in a row while the run's model answers
     * ({@link ContentPolicy#cannotCheck}): every page would be left out and nothing read, so the run stops, and its message is the plain
     * statement of what happened, why, and what to set.
     */
    public static final class CannotCheck extends Stopped {
        public CannotCheck(String statement) { super(statement); }
    }
    private final int workers;
    private final LibraryStore store;   // for the cite-check's raw captures and independence clusters; null in a bare unit test
    /** Where the run stands, for the job record: set by the daemon; a client reads it to know when to poll again. */
    private volatile Consumer<ObjectNode> onProgress = null;
    /** Whether this run may use the paid search places and the paid page reader (Exa, Tavily, the keeper's own search service, Serper, SerpApi, Brave, Firecrawl): false when the person asked for none for this run. */
    private volatile boolean paid = true;
    public void paid(boolean yes) { this.paid = yes; }
    /** Whether the run was filed from a paired phone: a paid search place with no monthly limit set is left off for it ({@link SearchTally#phoneRun}). */
    private volatile boolean phoneRun;
    public void phoneRun(boolean yes) { this.phoneRun = yes; }
    /** Whether this run may read the owner's databases: only a run the library owner filed. */
    private volatile boolean databases = false;
    public void allowDatabases(boolean yes) { this.databases = yes; }
    /** Who filed this run, for the keeper's MCP servers its tables may carry: the keeper unless the service says another (a reader's run gets the servers marked for readers). */
    private volatile Patrons.Patron mcpFor = Patrons.Patron.PERSON;
    /** Whether this run may query the owner's databases, and whose MCP servers it may use (a test of a phone's run reads them). */
    boolean databases() { return databases; }
    Patrons.Patron mcpFor() { return mcpFor; }
    public void mcpFor(Patrons.Patron who) { this.mcpFor = who == null ? Patrons.Patron.ANONYMOUS : who; }
    public void onProgress(Consumer<ObjectNode> sink) { this.onProgress = sink; }

    /** The job's kept work ({@link Checkpoint}); nothing kept without one. */
    private volatile Checkpoint cp = Checkpoint.NONE;

    /**
     * The run keeps its work in {@code c} as it goes, and a run that resumes takes back what was kept: both seats' calls in the order each
     * thread made them (the plan, each worker's turns under its sub-question, the critic, the write-up, the checks), and every tool call's
     * answer with what it did beside it (the pages it read, the record collections it searched), so a resumed run reads again from the
     * record what it read before and asks the model and the web only from where the last process stopped. Set before {@link #run}.
     */
    public Researcher checkpoint(Checkpoint c) {
        cp = c == null ? Checkpoint.NONE : c;
        if (!cp.keeps()) return this;
        boolean same = judge == drive;
        drive = cp.seat(drive);
        judge = same ? drive : cp.seat(judge);
        brain = Brain.of(drive, judge, drive == null ? "" : drive.model(), judge == null ? "" : judge.model(), o -> event("decision", o));
        cp.positionBy(this::positionNow, this::saidNow);
        return this;
    }

    /** Where the run stands, for its checkpoint: the phase, the round, the workers, the turns, the sub-questions asked. */
    ObjectNode positionNow() {
        Budget b = currentBudgetForProgress;
        ObjectNode o = J.createObjectNode();
        o.put("phase", phase); o.put("round", round); o.put("workers_done", workersDone.get()); o.put("workers_total", workersTotal);
        o.put("turns_used", b == null ? 0 : b.used()); o.put("turns_ceiling", b == null ? 0 : b.ceiling());
        ArrayNode subs = o.putArray("sub_questions"); for (String q : subsAsked) subs.add(q);
        return o;
    }

    /** Where the run stands, in the words its job's line says after a restart: "turn 14". */
    String saidNow() { Budget b = currentBudgetForProgress; return b == null ? "the plan" : "turn " + b.used(); }

    /** Called with the report's id the moment it is on the shelves, so a job the restart caught after that does not file it twice. */
    private volatile Consumer<String> onFiled = id -> { };
    public void onFiled(Consumer<String> c) { onFiled = c == null ? id -> { } : c; }

    /** The tools whose answers are kept and given back: every tool but the run's own (the notebook, done, the writer's sections) and the picture tools, which keep state of their own and run again. */
    static boolean keepsTool(String name) {
        return !Set.of("note", "done", "write_section", RunPictures.SEARCH, RunPictures.JUDGE, RunPictures.FOR).contains(name) && !Brain.BRAIN_TOOLS.contains(name);
    }

    /** What a tool did beside its answer while it ran, for its kept answer: the record collections searched, refused and counted. */
    private static final ThreadLocal<ArrayNode> EFFECTS = new ThreadLocal<>();
    private static void effect(ObjectNode e) { ArrayNode fx = EFFECTS.get(); if (fx != null) fx.add(e); }

    void searchedKept(RecordSearchTool.Searched s) {
        ObjectNode e = J.createObjectNode(); e.put("e", "searched"); e.put("kind", s.source().kind()); e.put("name", s.source().name()); e.put("id", s.source().id());
        e.put("q", s.query()); e.put("from", s.fromYear()); e.put("to", s.toYear());
        ArrayNode h = e.putArray("hits"); for (var x : s.hits()) h.addArray().add(x.link()).add(x.where());
        effect(e);
        recordSearched(s);
    }

    void refusedKept(RecordSearchTool.Refused r) {
        ObjectNode e = J.createObjectNode(); e.put("e", "refused"); e.put("name", r.source().name()); e.put("id", r.source().id()); e.put("q", r.query()); e.put("why", r.reason());
        effect(e);
        recordRefused(r);
    }

    boolean allowanceKept(RecordSource s) {
        ObjectNode e = J.createObjectNode(); e.put("e", "allow"); e.put("id", s.id());
        effect(e);
        return withinAllowance(s);
    }

    /** A kept tool answer's doings, done again on the run's counts: what the record collections were asked, as when the call was made. */
    void againFrom(JsonNode events) {
        for (JsonNode e : events) switch (e.path("e").asText("")) {
            case "searched" -> {
                List<String[]> hits = new ArrayList<>(); for (JsonNode h : e.path("hits")) hits.add(new String[]{h.path(0).asText(""), h.path(1).asText("")});
                searchedRecords(e.path("kind").asText(""), e.path("name").asText(""), e.path("id").asText(""), e.path("q").asText(""), e.path("from").asInt(0), e.path("to").asInt(0), hits);
            }
            case "refused" -> refusedRecords(e.path("name").asText(""), e.path("id").asText(""), e.path("q").asText(""), e.path("why").asText(""));
            case "allow" -> { RecordSource src = RecordSources.named(e.path("id").asText("")); if (src != null) withinAllowance(src); }
            default -> { }
        }
    }
    /** The run's trace, when the daemon opened one: the runner writes its own events (a compaction) to it. */
    private RunTrace trace = null;
    public void trace(RunTrace t) { this.trace = t; }
    private void event(String type, ObjectNode data) { if (trace != null) trace.event(type, data); }
    /** What the run's first step waits for on its trace: the pages the service checked for the job before the run ({@link LibrarianDaemon}). */
    private volatile long[] tracedAfter = new long[0];
    public void traceAfter(RunTrace.Lane l) { tracedAfter = l == null ? new long[0] : l.end(); }
    /** A stage of the run on its own thread, on the trace: a lane after the stages before it, which the stage after it waits for. Nothing when the trace is off. */
    private RunTrace.Scope then(String lane) { return trace == null ? RunTrace.NOTHING : trace.then(lane); }
    /** The same, for a stage whose parts run beside one another inside it (the clauses of the cite-check, the second checks of the revision). */
    private RunTrace.Scope thenBeside(String lane) { return trace == null ? RunTrace.NOTHING : trace.then(lane, true); }
    /** What the run counted, for the ledger: the cite-check, references, coverage flags, walls, sources noted, fetches, critic gaps. */
    private final ObjectNode runStats = J.createObjectNode();
    /**
     * Why the report of the current run is not to be accepted before the keeper has looked, one sentence each: its write-up did not
     * answer the question or turned from it to another subject, its checks flagged more than they could send for revision, most of the sources it
     * cites were not read. Empty when nothing stands against it. Written by {@link #assemble}, read at the filing.
     */
    private final List<String> heldFor = new CopyOnWriteArrayList<>();
    /**
     * The write-ups of the current run that were set aside, whole, in the order written: kept apart at the filing
     * ({@link ReportStanding#setAsideFile}) so that the keeper can read what the check judged, and judge the check.
     */
    private final List<String> asideTexts = new CopyOnWriteArrayList<>();
    /** The evidence fitted to the window for a judgment step, with the cut recorded on the trace when there was one. */
    private String fitted(String step, List<String> pieces) {
        long before = 0; for (String p : pieces) before += p.length();
        String out = fitNotes(pieces, drive.contextWindow());
        if (out.length() < before) { ObjectNode o = J.createObjectNode(); o.put("step", step); o.put("pieces", pieces.size()); o.put("chars_before", before); o.put("chars_after", out.length()); o.put("context_tokens", drive.contextWindow()); event("compaction", o); }
        return out;
    }
    /** The same, piece by piece ({@link #fitEach}), for evidence laid out around the pieces. */
    private List<String> fittedEach(String step, List<String> pieces) {
        List<String> out = fitEach(pieces, drive.contextWindow());
        long before = 0, after = 0; for (String p : pieces) before += p.length(); for (String p : out) after += p.length();
        if (after < before) { ObjectNode o = J.createObjectNode(); o.put("step", step); o.put("pieces", pieces.size()); o.put("chars_before", before); o.put("chars_after", after); o.put("context_tokens", drive.contextWindow()); event("compaction", o); }
        return out;
    }
    private volatile String phase = "";
    private volatile int round = 0, workersTotal = 0;
    private final AtomicInteger workersDone = new AtomicInteger();
    private volatile Budget currentBudgetForProgress = null;
    /** Publish the run's state: the phase, the round, workers finished of this round, turns used of the ceiling. */
    private void progress(String phase) {
        this.phase = phase;
        Consumer<ObjectNode> sink = onProgress;
        if (sink == null) return;
        Budget b = currentBudgetForProgress;
        ObjectNode o = J.createObjectNode();
        o.put("phase", phase);
        o.put("round", round); o.put("rounds", ROUNDS);
        o.put("workers_done", workersDone.get()); o.put("workers_total", workersTotal);
        o.put("turns_used", b == null ? 0 : b.used()); o.put("turns_ceiling", b == null ? 0 : b.ceiling());   // 0 = no turn ceiling
        if (b != null && b.deadlineMs() > 0) o.put("deadline_at", Instant.ofEpochMilli(b.deadlineMs()).toString());
        o.put("at", Instant.now().toString());
        try { sink.accept(o); } catch (Exception ignored) { }
    }
    /** The turns count moves while the workers read, not only when one of them finishes: a first round of eight workers showed "turns 2" for half an hour. */
    static volatile long PROGRESS_EVERY_MS = 20_000;
    private volatile long lastProgressAt = 0;
    private void progressTick() {
        long now = System.currentTimeMillis();
        if (now - lastProgressAt < PROGRESS_EVERY_MS) return;
        lastProgressAt = now;
        progress(phase);
    }
    private final List<String> unaffordableFromPlan = Collections.synchronizedList(new ArrayList<>());
    private Set<String> wallsSeenAtStart = null;
    private final AtomicInteger readsInRun = new AtomicInteger();   // shelf pages read this run — sources too
    private final Set<String> fetchedInRun = Collections.synchronizedSet(new LinkedHashSet<>());   // every source a worker read this run
    private final AtomicInteger sourceFollowups = new AtomicInteger();   // workers bounced once to fetch sources they cited from search snippets alone
    private final AtomicInteger loopBreaks = new AtomicInteger();   // ping-pong or stagnation loop interventions
    private final Map<String, List<String>> capturedSeedsOf = new ConcurrentHashMap<>();   // long already-captured pages matching a round-2 gap

    /**
     * HTTP(S) URLs a worker cited in its notes (or summary when notes hold none) that were neither fetched in this run
     * nor already failed. Returns empty if any cited web source was actually fetched.
     */
    List<String> unfetchedCitedUrls(List<String> noteSources, String summary, Set<String> fetchedCanonHere, Set<String> failedUrls) {
        Set<String> cited = new LinkedHashSet<>();
        if (noteSources != null) {
            for (String s : noteSources) cited.addAll(Acquisitions.urls(s));
        }
        if (cited.isEmpty() && summary != null && !summary.isBlank()) {
            cited.addAll(Acquisitions.urls(summary));
        }
        if (cited.isEmpty()) return List.of();
        Set<String> fetchedCanon = new HashSet<>(fetchedCanonHere);
        synchronized (fetchedInRun) {
            for (String u : fetchedInRun) fetchedCanon.add(Fetch.canonical(u));
        }
        List<String> unfetched = new ArrayList<>();
        for (String u : cited) {
            String canon = Fetch.canonical(u);
            if (fetchedCanon.contains(canon)) return List.of(); // at least one cited web source was actually read
            if (store != null) {
                try { if (RawCapture.find(store, u) != null) return List.of(); } catch (IOException ignored) { }
            }
            if (failedUrls != null && failedUrls.contains(canon)) continue;
            unfetched.add(u);
        }
        return unfetched;
    }
    private final AtomicInteger servedFromRun = new AtomicInteger();   // fetches answered from a page another reader read this run

    /**
     * A page another reader read this run, served from its capture instead of fetched again: the same text, centred on
     * {@code find} when given. Null when the page was not read this run or has no capture. (A third of all fetches were
     * repeats, measured over five runs on 2026-09-12; jmlon counted 2 of 5 citations as one URL fetched twice.)
     */
    String servedFromRun(JsonNode args) {
        if (store == null) return null;
        String url = args.path("url").asText("").strip();
        if (url.isEmpty()) return null;
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        String canon = Fetch.canonical(url);
        String hit = null;
        synchronized (fetchedInRun) { for (String f : fetchedInRun) if (Fetch.canonical(f).equals(canon)) { hit = f; break; } }
        if (hit == null) return null;
        try {
            Path rp = RawCapture.find(store, hit);
            if (rp == null) return null;
            String[] r = RawCapture.read(rp);
            String text = r[2] == null ? "" : r[2];
            String find = args.path("find").asText("").strip();
            int offset = Math.max(0, args.path("offset").asInt(0));
            String body;
            if (offset > 0) {
                body = WebFetchTool.sliceOrExcerpt(text, find, offset);
            } else {
                int at = find.isEmpty() ? -1 : text.toLowerCase(Locale.ROOT).indexOf(find.toLowerCase(Locale.ROOT));
                int from = at < 0 ? 0 : Math.max(0, at - PAGE_CHARS / 3);
                body = text.substring(from, Math.min(text.length(), from + PAGE_CHARS));
            }
            String rangeNote = WebFetchTool.sliceHint(text.length(), offset, body.length());
            return "source: " + hit + (r[1] == null || r[1].isEmpty() ? "" : " — " + r[1])
                    + "\n(read earlier this run by another reader; served from the library's cached copy)\n" + body + rangeNote;
        } catch (Exception e) { return null; }
    }

    public Researcher(Drive drive, Tools tools, Consumer<String> log) {
        this(drive, drive, tools, log, 0, null);
    }

    public Researcher(Drive drive, Drive judge, Tools tools, Consumer<String> log, LibraryStore store) {
        this(drive, judge, tools, log, 0, store);
    }

    Researcher(Drive drive, Tools tools, Consumer<String> log, int workers) {
        this(drive, drive, tools, log, workers, null);
    }

    Researcher(Drive drive, Drive judge, Tools tools, Consumer<String> log, int workers, LibraryStore store) {
        this.drive = drive; this.judge = judge == null ? drive : judge; this.tools = tools; this.log = log == null ? s -> { } : log;
        this.workers = Math.max(0, workers); this.store = store;
        this.throttle = new ResearchSettings.Throttle(this.log);
        this.brain = Brain.of(this.drive, this.judge, this.drive == null ? "" : this.drive.model(), this.judge == null ? "" : this.judge.model(), o -> event("decision", o));   // a test's runner may have no drive
    }

    /** The brain this run decides through: light decisions on the workers' seat, heavy ones on the judge's. */
    private Brain brain;
    /** The run's pictures (0.7.0): the workers' two tools, the chain after them, the kept pictures and the seeing entry's tally; made anew at each run's start. */
    volatile RunPictures pictures = new RunPictures(null, null, null);
    public Brain brain() { return brain; }
    /** The sub-goals the workers chose to pursue, each a sub-question tagged with its goal, for the next round. */
    private final List<String> pursued = new CopyOnWriteArrayList<>();
    /** The questions the workers filed for later, and the ones they wanted to ask the person: the report's open questions. */
    private final List<String> filed = new CopyOnWriteArrayList<>();
    static final Pattern GOAL_TAG = Pattern.compile("^\\[goal:([a-z0-9-]+)\\]\\s*");
    /** The goal a sub-question carries, by its tag: one of the goals by name, else a profile by name; null for none or an unknown name. */
    static Goal goalOf(String sub) {
        Matcher m = GOAL_TAG.matcher(sub == null ? "" : sub);
        if (!m.find()) return null;
        return goalNamed(m.group(1));
    }
    /** A goal by name, else a profile's rules as a goal of that name; null when neither knows it. */
    static Goal goalNamed(String name) {
        if (name == null || name.isBlank()) return null;
        Goal g = Goals.named(name);
        if (g != null) return g;
        for (Profile p : Profiles.known()) if (p.name().equalsIgnoreCase(name)) return ofProfile(p);
        return null;
    }
    /** A profile's rules carried as a goal, for a field with no goal of its own. */
    static Goal ofProfile(Profile p) {
        return new Goal() {
            @Override public String name() { return p.name(); }
            @Override public String words() { return p.description(); }
            @Override public Applies appliesTo(String question) { return Applies.yes("named"); }
            @Override public List<String> instruments() { return List.of(); }
            @Override public String planRules() { return p.planRules(); }
            @Override public String criticRules() { return p.criticRules(); }
            @Override public String writerRules() { return p.writerRules(); }
            @Override public String shape() { return ""; }
            @Override public String decisionRules() { return p.register(); }
            @Override public List<Profile> profiles() { return List.of(p); }
        };
    }
    static String untagged(String sub) { return sub == null ? "" : GOAL_TAG.matcher(sub).replaceFirst(""); }
    /** What a worker's decision to ask, pursue or file does: the question goes where it can go, and the worker is told. */
    String decided(String name, JsonNode args, String sub) { return decided(name, args, sub, null); }

    /** The same, with the run's ask, which the judge reads when it weighs a side matter a step wants to pursue. */
    String decided(String name, JsonNode args, String sub, Ask ask) {
        switch (name) {
            case Brain.ASK -> {
                List<String> choices = new ArrayList<>(); for (JsonNode c : args.path("choices")) choices.add(c.asText());
                filed.add("for you to answer: " + args.path("question").asText("") + (choices.isEmpty() ? "" : " (" + String.join(" | ", choices) + ")"));
                return "The library cannot ask the person while this run goes; the question is filed with the report for them to answer. Go on with the likeliest answer, and say in your notes that it is unconfirmed.";
            }
            case Brain.PURSUE -> {
                String goal = args.path("goal").asText("").toLowerCase(Locale.ROOT).strip(), q = args.path("question").asText(args.path("sub_question").asText("")).strip();
                if (q.isEmpty()) return "Say the sub-question to pursue.";
                Goal g = goalNamed(goal);
                String filedWhy = heavySeatApart() ? judgeFiles(ask, g, q, sub) : null;   // whether to pursue is a heavy decision: the judge's, when it has a seat of its own
                if (filedWhy != null) {
                    filed.add("filed for later: " + q + " — " + filedWhy);
                    return "The run's judge filed this for later instead of pursuing it now: " + filedWhy + " Go on with your own sub-question.";
                }
                pursued.add((g == null ? "" : "[goal:" + g.name() + "] ") + q);
                return "Noted: it will be pursued as a sub-question of the next round" + (g == null ? ", with no goal of that name (" + goal + "), so under the run's own rules." : " under the goal " + g.name() + ".");
            }
            case Brain.FILE -> {
                filed.add("filed for later: " + args.path("question").asText("") + " — " + args.path("why").asText(""));
                return "Filed as an open question for later; the report says so.";
            }
            default -> { return "ERROR: no decision named " + name; }
        }
    }
    /**
     * Whether the heavy decisions have a seat of their own: a judge whose model is not the workers', or, when a seat does not name its
     * model, a judge server set apart from theirs. With one seat for both, a step's own choice is the decision: the same model asked again
     * is no second judgment.
     */
    boolean heavySeatApart() {
        if (judge == null || judge == drive) return false;
        String jm = judge.model(), wm = drive.model();
        if (!jm.isBlank() && !wm.isBlank()) return !jm.equals(wm);
        String jd = Config.get("RESEARCHZOSHO_JUDGE_DRIVE");
        return jd != null && !jd.isBlank() && (driveAddress == null || !jd.strip().equalsIgnoreCase(driveAddress.strip()));
    }

    /**
     * The judge's decision on a side matter a step proposes to pursue now: null to pursue it, else why it is filed for later. The step's
     * words are untrusted (they may carry a page's), so they reach the judge set apart. A judge that gives no answer leaves the step's
     * choice standing, said in the log; one that declines files it, said as a decline.
     */
    String judgeFiles(Ask ask, Goal g, String q, String sub) {
        String goals = ask == null || ask.goals() == null || ask.goals().isEmpty() ? "none named" : String.join(", ", ask.goals());
        ArrayNode msgs = J.createArrayNode();
        msgs.addObject().put("role", "user").put("content",
                "A step of a research run proposes to pursue a side matter now: it would become a sub-question of the next round"
                + (g == null ? "" : ", under the goal " + g.name()) + ". You decide whether it is pursued now or filed as an open question for later.\n\n"
                + "THE ASK: " + (ask == null ? "" : ask.question()) + "\n"
                + "THE RUN'S GOAL: " + goals + "\n"
                + "THE STEP'S OWN SUB-QUESTION, as the step wrote it: " + Untrusted.line(sub, 400) + "\n"
                + "THE SIDE MATTER, as the step wrote it: " + Untrusted.line(q, 400) + "\n\n"
                + "Pursue it now when the answer to the ask depends on it. File it when the answer stands without it and it is still worth knowing. "
                + "Answer with JSON only: {\"pursue\": true, \"why\": \"<one sentence>\"} or {\"pursue\": false, \"why\": \"<one sentence>\"}.");
        String raw;
        try {
            try (var step = Declines.step("decide whether a side matter a step met is pursued now or filed for later, as JSON: " + Acquisitions.compress(q, 300))) { raw = decide(judge, msgs, 300, "side-matter"); }
        } catch (Declined d) {
            declined(d.at("to weigh whether a side matter is pursued now"));
            brain.note("file", Brain.Weight.HEAVY, List.of(q), "the judge model declined to weigh it");
            return "the judge model declined to weigh it.";
        }
        int a = raw.indexOf('{'), b = raw.lastIndexOf('}');
        JsonNode v = null;
        if (a >= 0 && b > a) { try { v = J.readTree(raw.substring(a, b + 1)); } catch (IOException e) { v = null; } }
        if (v == null || !v.has("pursue")) {
            log.accept("sub-goal: the judge gave no answer on \"" + Acquisitions.compress(q, 60) + "\"; the step's choice to pursue it stands");
            return null;
        }
        String why = v.path("why").asText("").strip();
        if (v.path("pursue").asBoolean(true)) {
            brain.note("pursue", Brain.Weight.HEAVY, List.of(q), why);
            log.accept("sub-goal: the judge pursues \"" + Acquisitions.compress(q, 60) + "\" now" + (why.isEmpty() ? "" : ": " + why));
            return null;
        }
        if (why.isEmpty()) why = "the answer stands without it.";
        brain.note("file", Brain.Weight.HEAVY, List.of(q), why);
        log.accept("sub-goal: the judge files \"" + Acquisitions.compress(q, 60) + "\" for later: " + why);
        return why;
    }

    /** The sub-goals that went round as sub-questions, for the report's section: "pursued now as home: …". */
    private final List<String> pursuedNow = new CopyOnWriteArrayList<>();
    /** The sub-goals pursued this round, taken once, their goals' rules joining the run from here. */
    List<String> drainPursued() {
        List<String> out = new ArrayList<>(pursued); pursued.clear();
        for (String q : out) {
            Goal g = goalOf(q);
            pursuedNow.add(g == null ? "pursued now: " + untagged(q) : "pursued now as " + g.name() + ": " + untagged(q));
            if (g == null) continue;
            List<Profile> more = new ArrayList<>(fields); boolean joined = false;
            for (Profile p : g.profiles()) if (more.stream().noneMatch(f -> f.name().equals(p.name()))) { more.add(p); joined = true; }
            if (joined) fields = more;
            log.accept("goal " + g.name() + ": its rules join this run for a sub-question a worker chose to pursue");
        }
        return out;
    }

    /** Parallel workers now: the constructor's number (tests), else the live setting {@code research.workers}, read for the server this run is on when it is known. */
    int workersNow() { return workers > 0 ? workers : driveAddress == null ? ResearchSettings.workers() : ResearchSettings.workers(driveAddress); }
    private volatile String driveAddress;
    /** The address of the model server this run is on, so its readers follow that server's own slots ({@link ModelSlots}). */
    public Researcher onDrive(String address) { this.driveAddress = address == null || address.isBlank() ? null : address; return this; }
    private final ResearchSettings.Throttle throttle;

    /**
     * The judgment seat for a library: RESEARCHZOSHO_JUDGE_DRIVE (+ RESEARCHZOSHO_JUDGE_MODEL) when set — a
     * frontier endpoint for the steps where judgment is the work — else the workers' drive. The operator,
     * 2026-09-07: "remember we can use frontier".
     */
    public static Drive judgeDrive(String workersDrive, String workersModel) {
        String[] seat = judgeSeat(workersDrive, workersModel);
        return drive(seat[0], seat[1]);
    }

    /** The judgment seat's drive and model: RESEARCHZOSHO_JUDGE_DRIVE and RESEARCHZOSHO_JUDGE_MODEL when set, else the workers'. */
    static String[] judgeSeat(String workersDrive, String workersModel) {
        String jd = Config.get("RESEARCHZOSHO_JUDGE_DRIVE");
        if (jd == null || jd.isBlank()) return new String[]{workersDrive, workersModel};
        return new String[]{jd, Config.get("RESEARCHZOSHO_JUDGE_MODEL", workersModel)};
    }

    /**
     * A seat's drive, watched for a model that declines ({@link Declines}): the seat's own model reads its suspect replies, and a decline
     * is said, never worked around. {@code notes} takes the replies the judge was unsure of: a run's trace, or the crews log.
     */
    public static Drive watched(String baseUrl, String model, String seat, Declines.Notes notes) {
        DriveClient c = new DriveClient(baseUrl, model);
        return Declines.watch(drive(c), seat, model, DeclineJudge.of(c), notes);
    }

    /** The judgment seat, watched. */
    public static Drive watchedJudge(String workersDrive, String workersModel, Declines.Notes notes) {
        String[] seat = judgeSeat(workersDrive, workersModel);
        return watched(seat[0], seat[1], "judge", notes);
    }

    /** A named entry's drive, watched for declines and wrapped with its opt-in availability fallback chain when configured. */
    public static Drive watchedEntry(ModelEntries.Entry entry, LibraryStore store, String seat, Declines.Notes notes, Consumer<FallbackDrive.Switch> onSwitch) {
        if (entry == null) return watched(Config.get("RESEARCHZOSHO_DRIVE", "http://localhost:8080"), Config.get("RESEARCHZOSHO_MODEL", "local-model"), seat, notes);
        return FallbackDrive.wrap(entry, store, e -> watched(e.drive(), e.model(), seat, notes), onSwitch);
    }

    /** A named entry's calm chat drive, watched for declines and wrapped with its opt-in availability fallback chain when configured. */
    public static Drive watchedChatEntry(ModelEntries.Entry entry, LibraryStore store, Consumer<FallbackDrive.Switch> onSwitch) {
        if (entry == null) return watchedChat(Config.get("RESEARCHZOSHO_DRIVE", "http://localhost:8080"), Config.get("RESEARCHZOSHO_MODEL", "local-model"));
        return FallbackDrive.wrap(entry, store, e -> watchedChat(e.drive(), e.model()), onSwitch);
    }

    /** The conversation's seat (calm, the judgment seat when one is set), watched. */
    public static Drive watchedChat(String workersDrive, String workersModel) {
        String[] seat = judgeSeat(workersDrive, workersModel);
        DriveClient c = new DriveClient(seat[0], seat[1]);
        return Declines.watch(calmDrive(c), "chat", seat[1], DeclineJudge.of(c), null);
    }

    // ---- the run ----

    /** The model that checks the pages this runner's runs fetch; null: the page check's own server when one is set, else the library's configured model ({@link ContentJudge#pages()}). The daemon names the run's own, or the page check's own server ({@link ContentJudge#pages(String, String)}). */
    private volatile ContentJudge contentJudge = null;
    public void contentJudge(ContentJudge j) { this.contentJudge = j; }

    /** The current run's content policy: what it lets in, the check its pages go through, and what it left out. */
    private volatile ContentPolicy runPolicy = ContentPolicy.run(List.of(), null, null);

    /** What the last run left out, by address and category. */
    List<ContentPolicy.LeftOut> leftOut() { return runPolicy.leftOut(); }

    /**
     * Who this run is as a reader of the library ({@link HeldBack}): what it lets in, so that it is given what runs that let in no more
     * filed, and what it was not given, said once in its log and its trace and counted for its report.
     */
    private volatile HeldBack.Reader heldBack;
    HeldBack.Reader held() { HeldBack.Reader r = heldBack; return r != null ? r : HeldBack.ordinary(store); }
    /** This run's reader for {@code ask}, made once: it says in the log and on the trace what it is not given. */
    HeldBack.Reader held(Ask ask) {
        HeldBack.Reader r = heldBack;
        if (r == null || !r.allow().equals(HeldBack.categories(ask.allow()))) { r = HeldBack.letting(store, ask.allow()).saying(log, o -> event("held_back", o)); heldBack = r; }
        return r;
    }

    /**
     * Run one ask. {@code known} is the library's context block for the question ("" when none). The run works under its stop: when a
     * person asks for it, whatever the run is waiting for ends, and the run ends as {@link Stopped} and returns nothing to file.
     */
    /**
     * The tokens this run's calls used, counted on every thread of the run: {prompt, cached, completion} of every call, those a resumed run
     * gave back from its kept work among them; then the same of the calls this run made itself (0.8.5), which its line on the ledger gives,
     * so a stop and its resume write each call once.
     */
    final long[] usage = new long[6];
    final long startedMs = System.currentTimeMillis();
    /** The named model this run runs on, when the service said; its prices make the run's cost. */
    ModelEntries.Entry entry;
    public void entry(ModelEntries.Entry e) { this.entry = e; }
    public long[] usage() { synchronized (usage) { return usage.clone(); } }
    /** The calls this run made itself, {prompt, cached, completion}: what its line on the ledger gives (0.8.5). */
    public long[] fresh() { long[] u = usage(); return new long[]{u[3], u[4], u[5]}; }
    /** What the run cost at the entry's prices, in dollars; 0 without prices. */
    public double cost() { long[] u = usage(); return entry == null ? 0 : entry.cost(u[0], u[1], u[2]); }
    /** What the calls this run made itself cost at the entry's prices. */
    public double freshCost() { long[] u = fresh(); return entry == null ? 0 : entry.cost(u[0], u[1], u[2]); }
    /**
     * What the job's earlier runs wrote on the ledger, when this run takes up kept work (0.8.5): with {@link #freshCost} the whole a report
     * says it cost. Its calls given back cost what they cost when they were made, on those lines, cache and all.
     */
    private volatile double spentBefore = -1;
    public void spentBefore(double dollars) { spentBefore = Math.max(0, dollars); }
    /** What the run cost in all: a run taken up again, its earlier runs' lines (on whatever model) with this one's own calls; else its count. */
    public double wholeCost() { return spentBefore >= 0 ? spentBefore + freshCost() : cost(); }
    /** The sentence under the question: who researched it and what it cost. "" when no entry is known. */
    /** Why best judgement chose this run's model, when it did; "" otherwise. */
    String why = "";
    public void why(String w) { this.why = w == null ? "" : w; }

    /** How long the job waited for its model before this process worked on it, ms: its earlier processes' waits and its time in line (0.8.5). */
    private volatile long waitedBeforeMs;
    public void waitedBefore(long ms) { waitedBeforeMs = Math.max(0, ms); }
    /** What the person did to take the run up again, said in the report ("Taken up again after it failed, at turn 14."); "" for a run never taken up. */
    private volatile String takenUp = "";
    public void takenUp(String said) { takenUp = said == null ? "" : said.strip(); }

    /** The report's sentence on how the run came through its model being away and being taken up again; "" when neither happened. */
    String recoverySaid() {
        ModelWait.Job w = ModelWait.current();
        long ms = waitedBeforeMs + (w == null ? 0 : w.pausedMs());
        String waited = ms >= 60_000 ? "It waited " + Jobs.durationSaid(ms) + " for its model, which did not count against its limits." : "";
        return (takenUp + " " + waited).strip();
    }

    public String researchedBy() {
        if (entry == null) return "";
        long[] u = usage();
        String tokens = u[0] >= 1_000_000 ? String.format(Locale.ROOT, "%.1f M", u[0] / 1e6) : String.format(Locale.ROOT, "%,d", u[0]);
        String cache = u[0] > 0 && u[1] > 0 ? ", " + Math.round(100.0 * u[1] / u[0]) + " % of it from the cache" : "";
        String cost = entry.prices() == null ? "" : String.format(Locale.ROOT, ", about $%.2f at the entry's prices", wholeCost());
        return "Researched by " + entry.name() + " (" + entry.model() + " via " + entry.host() + "): " + tokens + " prompt tokens" + cache + ", " + String.format(Locale.ROOT, "%,d", u[2]) + " written" + cost + "." + (why.isEmpty() ? "" : " Chosen by best judgement: " + why + ".");
    }

    public Result run(Ask ask, String known) {
        seedAddresses(ask);
        DriveClient.countInto(usage);
        DriveClient.runPurse(usage, DriveClient.purse());   // a call counted apart from the run (the page check on a server of its own), on a reader's thread: the run's work's purse
        SearchTally.paidOff(!paid);   // on this thread and the threads the run starts: the paid places are left off at the tally's gate
        SearchTally.phoneRun(phoneRun);
        if (!paid) log.accept("no paid search service this run, as the person asked: Exa, Tavily, the keeper's own search service, Serper, SerpApi, Brave and Firecrawl are left off for it");
        runGate = sideGate();
        DriveClient.RunGate gateWas = DriveClient.runGate(runGate);
        try (var lane = Checkpoint.lane("run"); var traced = trace == null ? RunTrace.NOTHING : trace.enter(trace.lane("run", tracedAfter))) { return runCounted(ask, known); }
        finally { DriveClient.stopCounting(); DriveClient.runPurse(usage, null); DriveClient.runGate(gateWas); SearchTally.paidOff(false); SearchTally.phoneRun(false); }
    }

    private Result runCounted(Ask ask, String known) {
        BooleanSupplier stop = () -> stopWhen.getAsBoolean();
        Result r;
        try { r = Stopping.within(stop, () -> running(ask, known)); }
        catch (Stopping.Requested req) { throw stopped(req); }
        finally { RunPictures p = pictures; if (p != null) p.release(); }   // the run ended: the pictures it held are its report's now, or nobody's
        if (stop.getAsBoolean()) throw stopped(new Stopping.Requested());   // stopped while a step swallowed the stop: nothing of it is filed
        return r;
    }

    private Result running(Ask ask, String known) {
        Budget budget = new Budget(ask.maxTurns(), ask.maxMinutes(), cp.elapsedBeforeMs());   // a resumed run's time ceiling counts the time it worked before
        budget.keptIn(cp);   // its decisions against the clock are kept, and given back on a resumed run
        currentBudget = budget;
        writeUpFactor = WriteUpTimes.correction(store);   // what this library's earlier runs say of the estimate (0.7.0)
        partsFactor = WriteUpTimes.partsCorrection(store);   // and of a write-up in parts, from its own runs
        reportsIn.clear(); reportsAwaited.set(0); generalIn = 0; partsSaid = 0; planned = new long[6]; partsRun = 0; partReportsRun = 0;
        synchronized (roundCalls) { roundCalls.clear(); } synchronized (closingCalls) { closingCalls.clear(); } windDownSaid = false;
        budget.windDownBy(this::windDownNow);   // the workers' wind-down joins the time the run keeps, live: none when no worker runs
        // the earlier research of this library on the run's own question, known from the start: the write-up's plan counts its reports
        earlierGiven = List.of(); earlierJoined = List.of(); earlierRead = List.of(); earlierShown = false;
        { EarlierRuns.Found found = writeUpEarlier() ? EarlierRuns.find(store, ask) : EarlierRuns.Found.NONE;
          earlier = found.runs(); earlierLeft = found.left();
          List<List<Integer>> sizes = new ArrayList<>(); List<Long> chars = new ArrayList<>();
          for (EarlierRuns.Run e : earlier) { List<Integer> t = new ArrayList<>(); long c = 0; for (String p : e.marked()) { t.add(estTokens(p)); c += p.length(); } sizes.add(List.copyOf(t)); chars.add(c); }
          earlierTokens = List.copyOf(sizes); earlierChars = List.copyOf(chars); }
        pictures = new RunPictures(store, log, this::event);
        if (trace == null && store != null) pictures.holdIn(PictureStamps.hold(store));   // a run that is no job names its pictures in a hold, which a removal reads
        // what an initialism the picture steps search stands for in this question: one classify call of the judgment seat a run and an
        // initialism, made only when one is searched (2026-12-06: "in connection with Which MCP" kept a finger joint's diagram). A decline
        // of it is no declined part of the run: the picture steps take it as "unknown" and say so (RunPictures.meaningOf)
        pictures.meaningsBy(ask.question(), msgs -> {
            if (judge == null) return "";
            try (var step = Declines.step("say what a short name in a research question stands for: " + Acquisitions.compress(ask.question(), 300))) { return decide(judge, msgs, RunPictures.MEANING_TOKENS, "picture-meaning"); }
        });
        // which of the names the picture steps found are things a picture can show: one classify call of the judgment seat a step, when the
        // step has names to search, and one more when its answer cannot be read (2026-12-06: "Consider", "ONE", "Clients SHOULD" were searched
        // and judged); a decline is no declined part
        pictures.namesBy(msgs -> {
            if (judge == null) return "";
            try (var step = Declines.step("choose which names found for a research question a picture can show: " + Acquisitions.compress(ask.question(), 300))) { return decide(judge, msgs, RunPictures.NAMES_TOKENS, "picture-names"); }
        });
        // what picture, if any, each planned part of the report needs: one classify call of the judgment seat a run, at the plan, and one more
        // when its answer cannot be read (2026-12-06: word lists made "a photograph of SSE"); a decline is no declined part, and no part gets a picture
        pictures.sectionsBy(msgs -> {
            if (judge == null) return "";
            try (var step = Declines.step("say what picture, if any, each part of a research report needs: " + Acquisitions.compress(ask.question(), 300))) { return decide(judge, msgs, RunPictures.SECTIONS_TOKENS, "picture-sections"); }
        });
        runPolicy = ContentPolicy.run(ask.allow(), contentJudge, store).log(line -> { log.accept(line); ObjectNode o = J.createObjectNode(); o.put("line", line); event("left_out", o); });
        held(ask);
        // a run that lets something in: its pages and pictures are recorded as it saves them, so what it filed is held back whole (HeldBack)
        HeldBack.started(store, cp == null ? "" : cp.jobId(), ask.allow());
        pictures.letIn(ask.allow(), startedMs);
        if (runPolicy.lets(ContentPolicy.EXPLICIT) || runPolicy.lets(ContentPolicy.HOWTO))
            log.accept("this run lets in what the library leaves out by default, because the person asked for it: " + String.join(", ", runPolicy.allow().stream().filter(a -> !a.equals(ContentPolicy.SELF_HARM)).toList()));
        synchronized (WebFetchTool.WALLS) { wallsSeenAtStart = new HashSet<>(WebFetchTool.WALLS); }
        List<String> notes = new ArrayList<>();
        String knownBlock = known == null ? "" : known;
        // the fields' machine-made evidence (0.6.0): what a deterministic step computes before any worker — read by the planner and the
        // writer with what the library holds, and counted as evidence by the checks
        List<String> fieldEvidence = new ArrayList<>();
        try (var lane = then("fields")) {   // the trace's lanes: each stage after the ones before it (RunTrace)
        for (Profile p : Fields.forRun(store, ask)) {
            try {
                String ev = p.runEvidence(store, ask, runPolicy);
                if (ev != null && !ev.isBlank()) { fieldEvidence.add(ev); knownBlock = knownBlock + (knownBlock.isBlank() ? "" : "\n\n") + ev; log.accept("field " + p.name() + ": " + ev.lines().count() + " line(s) of evidence made before the workers"); }
            } catch (Exception e) { log.accept("field " + p.name() + ": its evidence could not be made (" + e.getMessage() + ")"); }
        }
        }

        // 1. Plan
        currentBudgetForProgress = budget;
        round = 0; workersTotal = 0; workersDone.set(0);
        progress("planning");
        declines.clear(); declinedSubs.clear(); subsAsked.clear();
        heldFor.clear(); asideTexts.clear();
        for (String k : List.of("topic", "topic_line", "writeup_set_aside", "writeup_retried", "held", "held_for", "writer_fetches", "writer_fetches_refused", "earlier_reports")) runStats.remove(k);
        List<String> open;
        try (var lane = then("plan"); var seat = RunTrace.stage(RunTrace.PLAN); var planning = Declines.step("plan research on a question: " + Acquisitions.compress(ask.question(), 300), true)) {   // a decline here ends the run: the higher bar
            // on the trace a lane of its own beside the plan's: only the writer reads the format, and the plan needs nothing of it
            try (var format = RunTrace.beside("format")) { askedFormat = formatAsked(ask, budget); }
            if (!askedFormat.isEmpty()) log.accept("format asked for: " + askedFormat);
            open = plan(ask, knownBlock, budget);
        } catch (Declined d) {
            return declinedRun(d.at("to plan this research"), budget, "", 0, 0, notes);   // the plan is not tried another way
        }
        int subCount = open.size();
        subsAsked.addAll(open);
        log.accept("plan: " + open.size() + " sub-question(s), " + workersNow() + " worker(s), " + ask.ceilings());
        if (writeUpFactor != 1.0) log.accept(String.format(Locale.ROOT, "write-up: the estimate is scaled by %.2f× from the last %d run(s) on this library, whose write-ups took that share of their estimates", writeUpFactor, WriteUpTimes.recorded(store)));

        // the picture step's turns, kept back before the workers draw (0.7.0): a live run's eight workers spent the whole share and the step
        // after them had none, so a question about a person and an event got no picture
        // and the sections' pictures, decided by the library at the plan (0.7.0): each sub-question whose words name a thing a picture can show gets
        // one ask after the workers, on a held turn, and the writer is handed the kept lines with their sections — the 27B never called
        // picture_for on its own (J-0011, J-0012)
        // the question's names a picture is looked for are chosen first, so the sections' ask after it, the turns held and the line about them
        // go by the names chosen: asked the other way round, a portrait the sections wanted was left to a name the choice then dropped (2026-12-06)
        { pictures.labels(perspectiveNames, planGiven); pictures.questionNames(open, ask, budget, Fields.forRun(store, ask).stream().map(Profile::name).toList());
          int forEntities = pictures.turnsToReserve(ask, budget, Fields.forRun(store, ask)); pictures.planSections(open, ask, budget); int forSections = pictures.sectionTurnsToReserve(budget);
          budget.hold(forEntities + forSections); if (forEntities + forSections > 0) log.accept(pictures.reservedLine(ask, forEntities, forSections)); }

        // 2/3. Rounds of workers, the critic between them
        List<String> evidence = new ArrayList<>(fieldEvidence);
        // the question's own subjects' pictures FIRST, on the held turns, before any worker draws (0.7.0): a step after the workers lost the race to
        // their turns and their time on two live runs; the findings' names follow the workers (below)
        try (var lane = then("pictures")) {
        { String before = pictures.first(ask, budget, Fields.forRun(store, ask).stream().map(Profile::name).toList()); if (!before.isEmpty()) evidence.add(before); }
        // and the sections' pictures, before any worker draws too (0.7.0): the sub-questions are known at the plan, and a step placed after the
        // workers on a time-ceilinged run finds the clock consumed (J-0005, and J-0013: every section ask refused for time, then a 5-minute write-up)
        { String forSections = pictures.sections(ask, budget); if (!forSections.isEmpty()) evidence.add(forSections); }
        }
        List<String> unaffordable = new ArrayList<>();
        unaffordableFromPlan.clear();
        int rounds = 0;
        seedsOf.clear();
        capturedSeedsOf.clear();
        for (int round = 1; round <= ROUNDS && !open.isEmpty(); round++) {
            rounds = round;
            // With a deadline and a second round possible, the first round stops at three fifths of the time, so the
            // critic's questions can be READ, not just searched: on a 60-minute run the first round's six workers took
            // 27 minutes and the write-up's reserve then covered the rest, and the four second-round workers got one
            // search each (a test box, I-0002, 2026-09-11).
            if (round == 1 && ROUNDS > 1 && budget.timed()) budget.roundDeadlineAtThreeFifths();
            else budget.noRoundDeadline();
            this.round = round; workersTotal = open.size(); workersDone.set(0);
            progress("workers");
            { long g = 0; for (String piece : evidence) if (!piece.startsWith("SUB-QUESTION: ")) g += estTokens(piece); generalIn = (int) Math.min(Integer.MAX_VALUE, g); }   // the run's own blocks, for the write-up's plan
            for (String piece : investigateAll(ask, open, budget)) evidence.add(withoutLeftOut(piece));   // a page left out is never cited
            planParts(budget);   // the round's reports all in: the parts' plan as it stands now, before the round's end and the critic reckon with it
            open.clear();
            // the model declined every part that ran: nothing to review or write from, and no critic is asked to find other words for it
            if (evidence.isEmpty() && !declinedSubs.isEmpty()) return declinedRun(declines.get(0), budget, "", subCount, rounds, notes);
            if (round == ROUNDS) break;
            if (budget.workersTimeUp() || (!budget.unbounded() && budget.left() <= budget.kept())) { runStats.put("rounds_cut", true); log.accept("rounds: no room for the critic and a second round within the ceiling"); break; }   // kept(): the write-up's reserve and the picture step's held turns, which the critic may not draw on either
            progress("critic");
            List<String> missing = new ArrayList<>(drainPursued());   // the sub-goals the workers chose come first; the critic's gaps after
            try (var lane = then("critic")) {
                try (var seat = RunTrace.stage(RunTrace.CRITIC)) { missing.addAll(critic(ask, evidence, budget)); }
                brain.note("critic", Brain.Weight.HEAVY, missing, "");
            }
            runStats.put("critic_gaps", runStats.path("critic_gaps").asInt(0) + missing.size());
            if (missing.isEmpty()) { log.accept("critic: coverage sufficient after round " + round); break; }
            // A second round needs room to search AND read: measured (J-0011) three round-2 workers got two
            // turns each — one search, one summary from snippets — which is worse than an honest gap.
            int share = budget.unbounded() ? Integer.MAX_VALUE : (budget.left() - budget.kept()) / Math.max(1, missing.size());
            if (share < MIN_WORKER_TURNS + BOUNCE_TURNS) {
                unaffordable.addAll(missing);
                log.accept("critic: " + missing.size() + " gap(s) but " + budget.left() + " turns left — recorded as open questions, not researched thinly");
                break;
            }
            int opens = openReaders(missing.size(), serverSlots()), flight = inFlight(opens);   // the gate's number, or fewer when fewer readers are open at once
            // the round's own wind-down, its readers' last turns through the lanes, at this run's turns: a round that would end inside it is not started
            long windDown = budget.windDownKept(windDownOf(closingTurns(throttle.slow() ? 1 : workersNow(), opens < missing.size() ? opens : 0, missing.size(), missing.size())));
            double minutesEach = budget.minutesLeftForWorkers(windDown) / Math.max(1, (missing.size() + flight - 1) / flight);
            if (minutesEach < MIN_ROUND_TWO_MINUTES) {
                if (budget.partsMs() > 0) sayKept(budget, windDown);   // the round gives way to the parts: said before the critic says it
                unaffordable.addAll(missing);
                log.accept("critic: " + missing.size() + " gap(s) but " + String.format("%.0f", budget.minutesLeftForWorkers(windDown)) + " minute(s) left for workers"
                        + (windDown > 0 ? " once " + RunPictures.minutes(windDown) + " min are kept for them to finish their last turns and write their reports" : "") + " — recorded as open questions, not researched thinly");
                break;
            }
            for (String q : missing) {
                List<String> seeds = seedsFor(q, String.join("\n", evidence));
                if (!seeds.isEmpty()) { seedsOf.put(q, seeds); log.accept("round " + (round + 1) + ": \"" + Acquisitions.compress(q, 50) + "\" starts from " + seeds.size() + " page(s) named in round " + round); }
                List<String> captured = capturedSeedsFor(q);
                if (!captured.isEmpty()) { capturedSeedsOf.put(q, captured); log.accept("round " + (round + 1) + ": \"" + Acquisitions.compress(q, 50) + "\" matches " + captured.size() + " already-captured page(s) in raw/"); }
            }
            open.addAll(missing);
            subsAsked.addAll(missing);
            subCount += missing.size();
            log.accept("critic: " + missing.size() + " gap(s) → round " + (round + 1));
        }

        // 3b. Pictures, the second part (0.7.0): the full names the findings raise, each looked for once and judged by the model that sees, the
        //     yeses kept as evidence, on the turns and the time left; and every picture a worker kept and did not note, so the references carry it.
        //     Bounded, said in the log and the trace with the numbers when it cannot run, and a step of the workers' phase, not a phase of its own.
        budget.noRoundDeadline();   // the round's own deadline bound the workers, not the step after them
        try (var lane = then("pictures:later")) {
        { String chained = pictures.later(ask, String.join("\n\n", evidence), budget, fields.stream().map(Profile::name).toList()); if (!chained.isEmpty()) evidence.add(chained);   // the findings' names: the one step that stays after the workers
          budget.hold(0);   // whatever the step did not take goes back to the run
          String unnoted = pictures.unnoted(String.join("\n\n", evidence)); if (!unnoted.isEmpty()) evidence.add(unnoted);
          if (!pictures.kept.isEmpty()) { notes.add("pictures: " + pictures.kept.size() + " kept as evidence, " + pictures.judged() + " judged by " + pictures.eyes().model() + " over " + pictures.searches() + " search(es)"); log.accept(notes.get(notes.size() - 1)); } }
        }

        // 4. Synthesis
        progress("synthesis");
        long writeUpStarted = budget.runNow(), writeUpEstimated = budget.wrapUpMs(), writeUpEstimatedRaw = rawWrapUpMs, turnAtWriteUp = turnMs();
        budget.writing();   // what was kept for the parts is theirs from here: no later check keeps it again
        String evidenceText = String.join("\n\n", evidence);
        // what the library can say about the sources' editions — a date read from a document's own text, two sources that look like
        // editions of one document — goes to the writer as computed fact; the writer decides (the local 27B wrote three times from
        // an October 2023 handbook with the June 2026 one captured beside it, 2026-10-15)
        List<String> pieces = new ArrayList<>(evidence);
        String editions = store == null ? "" : Editions.block(store, notedSources(evidenceText));
        if (!editions.isEmpty()) { pieces.add(editions); if (editions.contains("EDITIONS OF ONE DOCUMENT")) { notes.add("editions: two sources look like editions of one document; the writer was told which is newer"); log.accept(notes.get(notes.size() - 1)); } }
        Synthesis syn;
        try { syn = synthesize(ask, knownBlock, pieces, budget, notes); }
        catch (Declined d) { return declinedRun(d.at("to write the report"), budget, evidenceText, subCount, rounds, notes); }
        notes.add(syn.setAside() ? "synthesis: the write-up did not answer the question and was set aside; the report is the workers' findings" + (syn.retried() ? ", after a second write-up that did not answer it either" : "")
                : "synthesis: " + (syn.done ? "finished" : "cut off") + ", " + syn.sections.size() + " section(s)" + (syn.retried() ? ", the second write-up (the first did not answer the question)" : ""));
        log.accept(notes.get(notes.size() - 1));
        // 5. The harness's own sections: references numbered and clustered for independence, the evidence table,
        //    and the cite-check of the model's sentences against the captured sources.
        progress("cite-check");
        // from everything the writer was given, the earlier runs' reports among it: the SOURCES list numbered their sources, and a sentence cited
        // to one is checked against the library's copy of its page like any other (the report's own "Worker findings" stays this run's alone)
        List<String> given = earlierGiven;
        String writtenFrom = given.isEmpty() ? evidenceText : evidenceText + "\n\n" + String.join("\n\n", given);
        if (!earlierRead.isEmpty()) { ArrayNode ids = runStats.putArray("earlier_reports"); for (EarlierRuns.Run e : earlierRead) ids.add(e.id()); }
        String answer = assemble(ask, syn, writtenFrom, budget, notes);
        String declinedPart = declinedSection();
        if (!declinedPart.isEmpty()) { answer = answer + "\n\n" + declinedPart; notes.add("declined: " + declines.size() + " part(s) of the work"); log.accept(notes.get(notes.size() - 1)); }
        String leftOutPart = leftOutSection();
        if (!leftOutPart.isEmpty()) answer = answer + "\n\n" + leftOutPart;
        runStats.put("left_out", runPolicy.leftOut().size());
        String guardSaid = runPolicy.guardStatement();   // a guard model whose answers could not be read: said once, where the run's left-out pages are said
        if (!guardSaid.isEmpty()) { notes.add(guardSaid); log.accept(guardSaid); }
        runStats.put("declined", declines.isEmpty() ? "" : "part");
        runStats.put("declined_parts", declines.size());
        progress("filing");
        List<String> openAll = new ArrayList<>(unaffordableFromPlan); openAll.addAll(unaffordable);
        openAll.addAll(filed);   // what the workers filed for later and wanted to ask
        for (String q : new ArrayList<>(pursued)) { Goal g = goalOf(q); openAll.add("pursued late, left for later" + (g == null ? "" : " as " + g.name()) + ": " + untagged(q)); }   // a sub-goal chosen too late for a round
        pursued.clear();
        if (!openAll.isEmpty() || !pursuedNow.isEmpty()) answer = answer + "\n\n" + ReportBasis.openSection(openAll, List.copyOf(pursuedNow), answer.contains("## " + ReportBasis.OPEN_HEADING));   // what was followed and what was left, said in the report
        runStats.put("ceiling_cut", !syn.done || runStats.path("rounds_cut").asBoolean(false) || runStats.path("citecheck_cut").asBoolean(false));
        runStats.put("critic_ran", runStats.has("critic_gaps"));
        runStats.put("unaffordable_gaps", openAll.size());
        runStats.put("sources_noted", notedSources(evidenceText).size());
        { long[] u = usage(); runStats.put("tokens_prompt", u[0]); runStats.put("tokens_cached", u[1]); runStats.put("tokens_completion", u[2]); }
        if (entry != null) { runStats.put("model_entry", entry.name()); runStats.put("model", entry.model()); runStats.put("host", entry.host()); if (entry.prices() != null) runStats.put("cost", Math.round(wholeCost() * 100) / 100.0); }
        runStats.put("fetches_distinct", fetchedInRun.size());
        runStats.put("fetches_served_from_run", servedFromRun.get());
        if (sourceFollowups.get() > 0) runStats.put("worker_source_followups", sourceFollowups.get());
        if (loopBreaks.get() > 0) runStats.put("loop_breaks", loopBreaks.get());
        List<FallbackDrive.Switch> fbSwitches = new ArrayList<>();
        if (drive instanceof FallbackDrive fd) fbSwitches.addAll(fd.switches());
        if (judge instanceof FallbackDrive fd && judge != drive) fbSwitches.addAll(fd.switches());
        if (!fbSwitches.isEmpty()) {
            ArrayNode arr = runStats.putArray("model_fallbacks");
            StringBuilder fbNote = new StringBuilder("## Model failover\n\n");
            for (FallbackDrive.Switch sw : fbSwitches) {
                arr.add(sw.summary());
                String line = "Model failover: " + sw.summary() + ".";
                notes.add(line);
                log.accept(line);
                fbNote.append("- ").append(sw.summary()).append('\n');
            }
            answer = answer + "\n\n" + fbNote.toString().strip();
        }
        runStats.put("shelf_reads", readsInRun.get());
        // what the checks made of the report, for the filing: whether its write-up answered the question, and whether it waits for the keeper's eye
        runStats.put("topic", syn.topic() == null ? "" : syn.topic().word());
        runStats.put("topic_line", syn.topic() == null ? "" : syn.topic().line());
        runStats.put("writeup_set_aside", syn.setAside());
        runStats.put("writeup_retried", syn.retried());
        runStats.put("held", !heldFor.isEmpty());
        ArrayNode why = runStats.putArray("held_for"); for (String reason : heldFor) why.add(reason);
        // what the write-up took against what it was reckoned at, for the log and for the next run's estimate (0.7.0)
        // a write-up in parts is reckoned and recorded as one: its parts' turns at the turn of the write-up's start, beside the closing and the
        // checks, scaled by what this library's write-ups in parts took; so neither kind's record moves the other's estimate
        { long took = budget.runNow() - writeUpStarted;
          if (partsRun > 0) {
              long raw = writeUpEstimatedRaw + partsTurns(partReportsRun, partsRun) * turnAtWriteUp;
              log.accept("write-up: took " + RunPictures.minutes(took) + " min against an estimate of " + RunPictures.minutes(Math.round(raw * partsFactor)) + " min for a write-up in " + partsRun + " parts" + (partsFactor == 1.0 ? "" : " (" + RunPictures.minutes(raw) + " min before the scaling by " + String.format(Locale.ROOT, "%.2f", partsFactor) + "× from earlier write-ups in parts)"));
              WriteUpTimes.record(store, "", raw, took, partsRun);
          } else {
              log.accept("write-up: took " + RunPictures.minutes(took) + " min against an estimate of " + RunPictures.minutes(writeUpEstimated) + " min" + (writeUpFactor == 1.0 ? "" : " (" + RunPictures.minutes(writeUpEstimatedRaw) + " min before the scaling by " + String.format(Locale.ROOT, "%.2f", writeUpFactor) + "× from earlier runs)"));
              WriteUpTimes.record(store, "", writeUpEstimatedRaw, took);
          } }
        return new Result(syn.done, answer, evidenceText, budget.used(), subCount, rounds, List.copyOf(notes), List.copyOf(openAll), runStats.deepCopy(), List.copyOf(declines), null);
    }

    // ---- the shelf ----

    /** What filing an ask produced: the investigation id when admitted, else the gate's reason. */
    /** The lines under the question: what the run let in, and who researched it and at what cost. */
    static String questionNote(String letIn, String by) { return questionNote(letIn, by, ""); }

    /** The lines under the question: what the run let in, who researched it, and the limits it ran under, each left out when it is nothing. */
    static String questionNote(String letIn, String by, String limits) { return questionNote(letIn, by, limits, ""); }

    /** The same, and last the earlier research on the question the report was written from ({@link EarlierRuns#sentence}). */
    static String questionNote(String letIn, String by, String limits, String earlier) { return questionNote(letIn, by, limits, earlier, ""); }

    /** The same, and last what was held back from the run ({@link HeldBack.Reader#said}). */
    static String questionNote(String letIn, String by, String limits, String earlier, String heldBack) {
        List<String> parts = new ArrayList<>();
        for (String p : new String[]{letIn, by, limits, earlier, heldBack}) if (p != null && !p.isBlank()) parts.add(p.strip());
        return String.join("\n\n", parts);
    }

    /** The sentence that names the earlier research this run's report was written from; "" when none was read. */
    String earlierSaid() { return EarlierRuns.sentence(earlierRead); }

    public record Filed(String investigationId, String reason, Result result) {
        public boolean admitted() { return investigationId != null; }
        /** The model declined the run: nothing was filed, and {@code reason} is the statement that says so. */
        public boolean declined() { return result != null && result.ended() != null; }
    }

    /**
     * Run an ask and put it on the shelf through the acquisitions gate. The evidence goes into the
     * investigation with the answer, so a cut-off synthesis still leaves the work on record; a
     * refused run leaves a frontier gap. {@code writer} is who asked ("patron:…", "crew:explorer").
     */
    /** What the library already holds for a question, as a run is shown it: the claims, the searches that found nothing, the search log. */
    static String known(LibraryStore store, String question) throws IOException { return known(store, question, List.of()); }

    /** The same for a run of these fields: the search log leaves out other fields' runs, and each field adds what it works out. */
    static String known(LibraryStore store, String question, List<String> fields) throws IOException { return known(store, question, fields, HeldBack.ordinary(store)); }

    /** The same for {@code reader}: what runs that let in what it does not filed is left out of all three, and counted ({@link HeldBack}). */
    static String known(LibraryStore store, String question, List<String> fields, HeldBack.Reader reader) throws IOException {
        return LibraryPush.block(store, question, 6, reader) + Looked.block(store, question, 12, fields, reader) + SearchLog.block(store, question, 40, fields, reader);
    }

    public static Filed file(LibraryStore store, Researcher researcher, Ask ask, String writer) throws IOException { return file(store, researcher, ask, writer, "", "asked"); }

    /**
     * The nightly research of one open question, or a bundle of them, on the drive: a run of {@code field} when the question is that
     * field's ("" for an ordinary one). Returns the report's id, or null when the gate refused it.
     */
    static String forExplorer(LibraryStore store, String driveUrl, String model, String question, List<String> subQuestions, int maxTurns, int maxMinutes, String field, String writer, Consumer<String> log) throws IOException {
        Declines.Notes notes = Declines.toCrewsLog(store, "explorer");   // the nightly run has no trace: what the judge was unsure of goes on the crews log
        Researcher runner = new Researcher(watched(driveUrl, model, "workers", notes), watchedJudge(driveUrl, model, notes), webTools(), log, store);
        return forExplorer(store, runner, ContentJudge.of(new DriveClient(driveUrl, model)), ContentJudge.pages(driveUrl, model), question, subQuestions, maxTurns, maxMinutes, field, writer);
    }

    /**
     * The same, on a runner already made: its model, its tools. The question is one the library stored (an open question a report left,
     * a person's from days ago, a survey's direction), so it is nobody's words of now and gives the run no address ({@link #seedAddresses}).
     */
    static String forExplorer(LibraryStore store, Researcher runner, ContentJudge contentJudge, String question, List<String> subQuestions, int maxTurns, int maxMinutes, String field, String writer) throws IOException {
        return forExplorer(store, runner, contentJudge, contentJudge, question, subQuestions, maxTurns, maxMinutes, field, writer);
    }

    /** The same, the question asked about on the run's model ({@code onTheRunsModel}) and the run's pages checked by {@code pages} (a server of the page check's own, when set). */
    static String forExplorer(LibraryStore store, Researcher runner, ContentJudge onTheRunsModel, ContentJudge pages, String question, List<String> subQuestions, int maxTurns, int maxMinutes, String field, String writer) throws IOException {
        runner.contentJudge(pages);
        runner.personWords("");
        // nobody is there at night to be shown where to find help, or to say yes: a question that reads as a person asking about harming
        // themselves is not researched at night
        if (ContentOffer.harm(question, onTheRunsModel) == ContentOffer.Harm.SURE) throw new ContentOffer.NotStarted(ContentOffer.NOT_STARTED);
        Ask ask = nightlyAsk(question, subQuestions, maxTurns, maxMinutes, field);
        Filed filed = file(store, runner, ask, writer, "", "explorer-line");
        if (filed.declined()) throw filed.result().ended().at(WHOLE_RUN);   // the explorer marks the question as declined, not as refused
        return filed.investigationId();
    }

    /**
     * The ask of a nightly run. It never lets in what the library leaves out by default: nobody was asked, so nobody said yes, and there
     * is no argument here to say it with.
     */
    static Ask nightlyAsk(String question, List<String> subQuestions, int maxTurns, int maxMinutes, String field) {
        return new Ask(question, "broad", maxTurns, subQuestions, "both", List.of(), maxMinutes, field == null || field.isEmpty() ? List.of() : List.of(field), List.of());
    }

    /**
     * As above, for job {@code jobId}. A run of a field somebody asked for is written into the fields ledger ({@link Fields}) before its
     * report exists, with {@code how} the field was chosen, so the claims the review files from it are the field's work.
     */
    public static Filed file(LibraryStore store, Researcher researcher, Ask ask, String writer, String jobId, String how) throws IOException { return file(store, researcher, ask, writer, jobId, how, "asked"); }

    /**
     * As above; {@code allowHow}: how the person asked to let in what the run lets in ({@link Ask#allow}), for the ledger
     * {@code catalog/run-content.tsv}, written before the report, and for the sentence under the report's question.
     */
    /** The report's title, when the ask named one; blank: the question, compressed. */
    private volatile String title = "";
    public void title(String t) { title = t == null ? "" : t.strip(); }

    /** The options the report is to be written with (0.7.0): the ask's, set by the service; the library's defaults when nothing set them. */
    private volatile ReportOptions options = null;
    public void options(ReportOptions o) { options = o; }
    ReportOptions options() { ReportOptions o = options; return o == null ? ReportOptions.defaults() : o; }
    /** The options the writer was given: the run's, less any of a kind the question's own format words asked for. The report records them. */
    private volatile ReportOptions written = ReportOptions.NONE;

    public static Filed file(LibraryStore store, Researcher researcher, Ask ask, String writer, String jobId, String how, String allowHow) throws IOException {
        var snap = Acquisitions.Snapshot.take();
        Result r = researcher.run(ask, known(store, ask.question(), ask.fields(), researcher.held(ask)));
        // a stop that came after the research and before anything of it is written down: nothing is filed, as the stop says
        if (researcher.stopAsked()) { researcher.log.accept("stopped: a person stopped this run after its research, before its report was filed; nothing of it is filed"); throw new Stopped(); }
        // the model declined the run: said as that, never as a refusal at the gate, and never put back on the open questions to run again
        if (r.ended() != null) { store.circulate("declined", Acquisitions.compress(ask.question(), 120)); return new Filed(null, r.declinedStatement(), r); }
        boolean answered = r.done() || !r.answer().isBlank();
        // sources READ = web fetches this run + shelf documents read page by page (a shelves-only ask fetches nothing)
        var gate = Acquisitions.gate(answered, r.answer(), r.evidence(), snap.fetchesSince() + researcher.readsInRun.get(), snap.degradedSince());
        if (!gate.admitted()) {
            if (r.declines().isEmpty()) Acquisitions.refuse(store, ask.question(), gate.reason());
            // the model declined part of it: what goes back on the open questions is the parts it did not decline, never the question
            // whole, which would send the declined parts to the model again another night
            else for (String sub : researcher.subsNotDeclined())
                Acquisitions.refuse(store, sub, gate.reason() + "; a part of \"" + Acquisitions.compress(ask.question(), 100) + "\", whose other part(s) the model declined and which are not put back");
            return new Filed(null, gate.reason(), r);
        }
        String answer = r.done() ? r.answer()
                : "(the synthesis was cut off at its deadline — the sections it wrote, then the evidence)\n\n" + r.answer();
        List<String> asked = new ArrayList<>();
        for (String f : ask.fields()) if (Profiles.named(f) != null) asked.add(Profiles.named(f).name());
        List<String> letIn = ask.allow().stream().filter(a -> a.equals(ContentPolicy.EXPLICIT) || a.equals(ContentPolicy.HOWTO)).toList();
        // the report is filed now: a stop that came first files nothing; one that comes after leaves the report, and the stop says so
        if (researcher.stopAsked() || !researcher.beginFiling.getAsBoolean()) { researcher.log.accept("stopped: a person stopped this run before its report was filed; nothing of it is filed"); throw new Stopped(); }
        var inv = Acquisitions.admit(store, new LibrarianIndex(store), ask.question(), answer, writer, r.evidence(),
                id -> {
                    for (String f : asked) Fields.record(store, id, jobId, f, how);
                    if (!letIn.isEmpty()) ContentOffer.record(store, id, jobId, letIn, allowHow);   // before the report, as the fields ledger is
                }, questionNote(ContentOffer.reportSentence(letIn), (researcher.researchedBy() + " " + researcher.recoverySaid()).strip(), RunLimits.reportSentence(ask, researcher.paid, r.stats() != null && r.stats().path("ceiling_cut").asBoolean(false)), researcher.earlierSaid(), researcher.held().said()), researcher.title, languageDecided(researcher.askedFormat), researcher.written);
        // a field's own reading of its report: the dossier fields file the Timeline's dated events as claims, so the shelves hold what the report found
        for (Profile p : Fields.forRun(store, ask)) { try { List<String> more = p.onReport(store, inv); if (!more.isEmpty()) researcher.log.accept(p.name() + ": " + more.size() + " claims filed from the report's timeline"); } catch (IOException | RuntimeException e) { researcher.log.accept(p.name() + ": the report's timeline was not read into claims (" + e.getMessage() + ")"); } }
        researcher.onFiled.accept(inv.id());   // on the shelves: a restart from here on does not file it again
        long worked = (System.currentTimeMillis() - researcher.startedMs + researcher.cp.elapsedBeforeMs()) / 1000;   // a resumed run's time is every process's
        // the calls this run made itself: a resumed run's earlier calls are on its earlier lines (0.8.5)
        if (researcher.entry != null) { try { Spend.record(store, jobId, inv.id(), researcher.entry, researcher.fresh(), researcher.freshCost(), worked, "filed", ask.maxTurns() > 0 && ask.maxTurns() <= 12 ? "quick" : "research"); } catch (IOException e) { researcher.log.accept("spend: not recorded (" + e.getMessage() + ")"); } }
        researcher.pictures.tally(store, jobId, inv.id(), worked);   // a hosted seeing entry's calls, as the translator's
        // the research log: every search this run made, under the question's subject, with the report it belongs to
        List<SearchLog.Entry> made = new ArrayList<>();
        for (SearchLog.Entry e : researcher.searches()) made.add(new SearchLog.Entry(e.date(), ask.question(), e.where(), e.query(), e.fromYear(), e.toYear(), e.found(), inv.id(), e.status()));
        SearchLog.add(store, made);
        if (!r.openQuestions().isEmpty()) {
            store.write(inv.withOpen(r.openQuestions()));
            Frontier.fromReport(store, inv.id(), r.openQuestions());   // once; parked unless RESEARCHZOSHO_REPORT_QUESTIONS=queued
        }
        // what the run's own checks made of the report, for the review: a report that waits for the keeper's eye is not accepted by it,
        // and one the run could not check against its question is checked by the review before any claim is read out of it
        // a write-up that was set aside is kept apart, whole, for the keeper to read: nothing else reads it
        if (r.setAside() && !researcher.asideTexts.isEmpty()) {
            try { ReportStanding.keepSetAside(store, inv.id(), ask.question(), List.copyOf(researcher.asideTexts)); }
            catch (IOException e) { researcher.log.accept("the set-aside write-up was not kept (" + e.getMessage() + "); the run's trace holds it"); }
        }
        try {
            Investigation onShelf = store.investigation(inv.id());
            List<String> why = r.heldFor();
            if (onShelf != null && (!why.isEmpty() || !r.topic().isEmpty())) ReportStanding.record(store, inv.id(), ReportStanding.hashOf(onShelf), ReportStanding.RUN, why.isEmpty() ? ReportStanding.CLEAR : ReportStanding.HELD, r.topic(), why);
            if (!why.isEmpty()) { store.circulate("report-held", inv.id() + " :: " + Acquisitions.compress(String.join(" ", why), 200)); researcher.log.accept("filed " + inv.id() + " as a draft that waits for the keeper: " + String.join(" ", why)); }
        } catch (IOException | RuntimeException e) { researcher.log.accept("the report's standing was not recorded (" + e.getMessage() + "); the review checks the report itself"); }
        return new Filed(inv.id(), "", r);
    }

    // ---- 5. the harness's sections ----

    /** locator → the rest of a note line; every source the workers noted, in first-seen order. */
    static List<String> notedSources(String evidence) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("— source: (\\S+?)(?: \\(|\\s—|\\n|$)").matcher(evidence);
        while (m.find()) { String loc = m.group(1).replaceAll("[),.;]+$", ""); if (!out.contains(loc)) out.add(loc); }
        for (String u : Acquisitions.urls(evidence)) if (!out.contains(u)) out.add(u);
        return out;
    }

    /** ", 6 days ago" for a page published within a month, so the reader sees how new it is; no verdict — for news, new is the point. */
    static String ageNote(String published) {
        try {
            long days = ChronoUnit.DAYS.between(LocalDate.parse(published), LocalDate.now());
            return days >= 0 && days <= 30 ? ", " + days + " day" + (days == 1 ? "" : "s") + " ago" : "";
        } catch (Exception e) { return ""; }
    }

    /** "## Languages of the sources": which languages the notes came from, and a lane that found nothing says so. */
    String languagesSection(String evidence) {
        Map<String, Integer> read = Lanes.languagesRead(evidence);
        if (read.isEmpty() && lanes.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("## Languages of the sources\n\n").append(Lanes.describe(read)).append(" (notes per language).");
        for (Lanes.Lane lane : lanes) {
            if (declinedSubs.stream().anyMatch(s -> laneOf.get(s) == lane)) { sb.append(" The model declined the ").append(lane.name()).append("-language lane (see Declined)."); continue; }
            if (read.getOrDefault(lane.code(), 0) > 0) sb.append(" ").append(lane.name()).append("-language sources were searched on their own lane.");
            else if (!laneRan.contains(lane.code())) sb.append(" The ").append(lane.name()).append("-language lane did not run within this ask's limits; what ").append(lane.name()).append(" sources say is an open question.");
            else sb.append(" No ").append(lane.name()).append("-language source was found").append(laneRetried.contains(lane.code()) ? " in two tries" : "").append("; what ").append(lane.name()).append(" sources say is an open question.");
        }
        return sb.toString();
    }

    /** The search counters when the run started; the differences are this run's. */
    final int unreachableAtStart = WebSearchTool.UNREACHABLE.get(),
            fallbackAtStart = WebSearchTool.FALLBACK_USED.get(),
            braveAtStart = WebSearchTool.BRAVE_USED.get(),
            googleAtStart = WebSearchTool.SERPER_USED.get() + WebSearchTool.SERPAPI_USED.get() + WebSearchTool.FIRST_USED.get(),
            searxAtStart = WebSearchTool.SEARXNG_USED.get(),
            copiesAtStart = Archives.COPIES_FOUND.get();

    /** "## Archived copies": how many pages that were gone, silent or walled were read from an archive's copy in this run (0.5.5). */
    String archivedCopiesSection() {
        int n = Archives.COPIES_FOUND.get() - copiesAtStart;
        if (n <= 0) return "";
        runStats.put("archived_copies", n);
        return "## Archived copies\n\n" + n + (n == 1 ? " page that was" : " pages that were") + " gone, did not answer or answered with a wall "
                + (n == 1 ? "was" : "were") + " read from an archived copy (the Wayback Machine or archive.today). Each is cited as a copy, with the date it was saved.";
    }

    /** "## Web search": which backend the run searched through, when that is worth knowing: the fallback, or none at all. */
    String webSearchSection(Ask ask) {
        if (!ask.web()) return "";
        int none = WebSearchTool.UNREACHABLE.get() - unreachableAtStart;
        int fb = WebSearchTool.FALLBACK_USED.get() - fallbackAtStart;
        int brave = WebSearchTool.BRAVE_USED.get() - braveAtStart + WebSearchTool.SERPER_USED.get() + WebSearchTool.SERPAPI_USED.get() + WebSearchTool.FIRST_USED.get() - googleAtStart;
        int searx = WebSearchTool.SEARXNG_USED.get() - searxAtStart;
        if (fb > 0) return "## Web search\n\n" + fb + (fb == 1 ? " search" : " searches") + " went through the built-in fallback (Wikipedia, Crossref and OpenAlex: reference pages and papers, no web engine)"
                + (brave + searx > 0 ? ", " + (brave + searx) + " through " + (brave > 0 ? (!WebSearchTool.firstPlace().isEmpty() ? (WebSearchTool.firstPlace().equals("exa") ? "Exa" : "Tavily") : WebSearchTool.googleConfigured() ? "Google" : "Brave") : "SearXNG") : "")
                // a library set to a SearXNG that did not answer searched the fallback for weeks without a word (an address on another machine, 2026-10-07)
                + (WebSearchTool.searxConfigured() && WebSearchTool.searxDownLately() ? ". The SearXNG this library is set to, " + WebSearchTool.endpoint()
                        + ", did not answer; `researchzosho search status` says what answers and how to point the library at it" : "")
                + ". A Brave Search API key or a SearXNG (`researchzosho search start`) searches the whole web.";
        if (none > 0 && brave + searx == 0) return "## Web search\n\nNo search backend answered at " + WebSearchTool.endpoint() + " (" + none
                + (none == 1 ? " search" : " searches") + " failed). This run read only the documents on the shelves. "
                + "`researchzosho setup` adds a Brave Search API key or starts SearXNG.";
        return "";
    }

    /** The retraction look-up the write-up's DOIs are checked against at assembly; Crossref by default, a fake in tests. Null = skip. */
    static volatile Retractions.Lookup retractionLookup = null;
    static Retractions.Lookup retractionLookup() { return retractionLookup != null ? retractionLookup : Retractions.live(); }
    static final int RETRACTION_LOOKUPS = 25;

    /** "[n] <doi>: retracted on <date> (notice <doi>)" for every cited DOI Crossref lists a retraction for, up to {@link #RETRACTION_LOOKUPS}. */
    static List<String> retractedAmong(List<CiteCheck.Ref> refs) {
        List<String> out = new ArrayList<>();
        int looked = 0;
        for (CiteCheck.Ref r : refs) {
            String id = Citations.identify(r.locator());
            if (id == null || !id.startsWith("doi:") || looked >= RETRACTION_LOOKUPS) continue;
            looked++;
            try {
                Retractions.Notice n = retractionLookup().notice(id.substring(4));
                if (n != null && Retractions.retracts(n.type())) out.add("[" + r.n() + "] " + r.locator() + ": " + n.type().replace('_', ' ') + " on " + n.date() + (n.noticeDoi().isEmpty() ? "" : " (notice " + n.noticeDoi() + ")"));
            } catch (Exception ignored) { }   // an unreachable Crossref is not a retraction
        }
        return out;
    }

    /**
     * The works a write-up rests on, in first-seen order: every source the workers noted, every page a worker read, then
     * every URL the text names; locators sharing a DOI / arXiv / PubMed id or a captured file fold into one work; a
     * capture that turned out to be a wall is not a reference. The order is stable across a call before the write-up
     * ({@code text} = "") and after it: the writer cites by the numbers it was shown, and the cite-check maps by them.
     */
    Map<String, List<String>> works(String evidence, String text) {
        List<String> locators = new ArrayList<>();
        List<String> raw = notedSources(evidence);
        synchronized (fetchedInRun) { raw.addAll(fetchedInRun); }
        raw.addAll(Acquisitions.urls(text));
        for (String u : raw) {
            // "(file:///…/glossary.md):**" in the model's prose is the file, not a new locator; a file:// with no capture is nothing
            String loc = u.replaceAll("[)\\]*.,;:'\"]+$", "");
            if (loc.isEmpty() || locators.contains(loc)) continue;
            if (loc.startsWith("file://")) { try { if (RawCapture.find(store, loc) == null) continue; } catch (Exception e) { continue; } }
            locators.add(loc);
        }
        Map<String, List<String>> byWork = new LinkedHashMap<>();
        if (locators.isEmpty()) return byWork;
        // one reference per WORK: locators sharing a DOI / arXiv / PubMed id fold into one entry (an article page,
        // its PDF and its citation line are one source — measured live as three)
        // a shelved file noted by its bare name ("source: guardrails.md") is the file:// capture of that name, not a
        // second reference (measured, J-0009: eleven references for five files, and the cite-check mapped the bare one)
        Map<String, String> bareToFile = new HashMap<>();
        for (String loc : locators) if (loc.startsWith("file://")) bareToFile.put(loc.substring(loc.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT), loc);
        for (String loc : locators) {
            boolean bare = !loc.contains("://") && !loc.startsWith("cite:") && !loc.startsWith("raw/") && loc.matches("[^/\\s]+\\.[A-Za-z0-9]{1,5}");
            String file = bare ? bareToFile.get(loc.toLowerCase(Locale.ROOT)) : null;
            // a kept picture noted by its served address is its entry: the entry's own address leads the group, so the reference is the entry's (0.7.0)
            String picture = loc.startsWith("/images/") ? Images.locatorOf(store, loc) : null;
            String canon = picture != null ? (picture.startsWith("http") ? Fetch.canonical(picture) : picture) : loc.startsWith("http") ? Fetch.canonical(loc) : file != null ? file : loc;
            String ident = Citations.identifyCaptured(store, picture != null ? picture : loc);
            List<String> group = byWork.computeIfAbsent(ident == null ? canon : ident, k -> new ArrayList<>());
            if (file != null && !group.contains(file)) group.add(0, file);   // the capture leads the group; the bare name follows
            if (picture != null && !group.contains(picture)) group.add(0, picture);
            if (!group.contains(loc)) group.add(loc);
        }
        // a capture that turned out to be a wall is not a reference
        byWork.values().removeIf(group -> {
            try {
                Path rp = RawCapture.find(store, group.get(0));
                if (rp == null) return false;
                String[] r = RawCapture.read(rp);
                return Fetch.wall(r[1], r[2]) != null;
            } catch (Exception e) { return false; }
        });
        return byWork;
    }

    /** The primary locator of each work: a URL when the group has one, else the first that is not a citation line. */
    static String primaryOf(List<String> group) {
        return group.stream().filter(l -> l.contains("://")).findFirst().orElse(group.stream().filter(l -> !l.startsWith("cite:")).findFirst().orElse(group.get(0)));
    }

    /**
     * "[n] title — locator" for every work the workers noted or read, numbered as the references will be: the writer
     * cites by number and the cite-check maps by number (surf-sense's harness-assigned source ids; measured on
     * 2026-09-12: four in five parentheticals named no mappable source, so the check read a fifth of the citations).
     */
    String sourcesForWriter(String evidence) {
        if (store == null) return "";
        Map<String, List<String>> byWork = works(evidence, "");
        if (byWork.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (List<String> group : byWork.values()) {
            n++;
            String loc = primaryOf(group);
            String title = ""; Path rp = null;
            try { rp = RawCapture.find(store, loc); if (rp != null) title = Pages.unentity(RawCapture.read(rp)[1]); } catch (Exception ignored) { }
            String edition = "";
            for (String l : group) if (l.startsWith("cite:")) { edition = l.substring(5); break; }
            b.append('[').append(n).append("] ").append(!edition.isEmpty() ? edition + " — " : !title.isEmpty() ? Acquisitions.compress(title, 90) + " — " : "").append(loc).append(RunPictures.writerNote(store, rp, pictures.kept)).append('\n');
        }
        return b.toString();
    }

    String assemble(Ask ask, Synthesis syn, String evidence, Budget budget, List<String> notes) {
        heldFor.clear();
        // a write-up that was set aside left the workers' findings under the library's own heading: there is no writer's text to check or revise
        boolean aside = syn.setAside();
        String written = RunPictures.shown(store, syn.text(), log, pictures.forSections);   // a picture line stays only for a kept picture, the first few, the sections' own first
        String languages = languagesSection(evidence);
        String web = webSearchSection(ask);
        if (!web.isEmpty()) { languages = languages.isEmpty() ? web : web + "\n\n" + languages; notes.add("web search: no backend answered"); log.accept(notes.get(notes.size() - 1)); }
        String copies = archivedCopiesSection();
        if (!copies.isEmpty()) { languages = languages.isEmpty() ? copies : copies + "\n\n" + languages; notes.add("archived copies: " + runStats.get("archived_copies")); log.accept(notes.get(notes.size() - 1)); }
        if (!languages.isEmpty()) { notes.add("languages: " + Lanes.describe(Lanes.languagesRead(evidence))); log.accept(notes.get(notes.size() - 1)); }
        String searched = searchedSection();
        if (!searched.isEmpty()) { languages = languages.isEmpty() ? searched : searched + "\n\n" + languages; notes.add("record searches with no result: " + nothingFound.size()); log.accept(notes.get(notes.size() - 1)); }
        if (store == null) return withStanding(languages.isEmpty() ? written : written + "\n\n" + languages, standing(syn, null, 0, 0));
        Map<String, List<String>> byWork = works(evidence, written);
        if (byWork.isEmpty()) return withStanding(searched.isEmpty() ? written : written + "\n\n" + searched, standing(syn, null, 0, 0));   // nothing read at all: what was searched is then the whole record of the work
        List<String> primary = new ArrayList<>();
        for (List<String> group : byWork.values()) primary.add(primaryOf(group));
        Set<String> noted = new HashSet<>(notedSources(evidence));
        Map<String, Integer> clusters = Independence.clusters(store, primary);
        Map<String, String> derivatives = Independence.derivatives(store, primary);
        List<CiteCheck.Ref> refs = new ArrayList<>();
        StringBuilder references = new StringBuilder("## References\n\n");
        Map<Integer, Integer> firstOfCluster = new HashMap<>();
        Map<String, Integer> numberOfLocator = new HashMap<>();
        List<String> dated = new ArrayList<>();
        SourceRules rules = SourceRules.load(store);
        Map<String, Editions.Doc> editionDocs = Editions.describe(store, primary);
        Map<String, Integer> numberOfPrimary = new HashMap<>();
        for (int i = 0; i < primary.size(); i++) numberOfPrimary.put(primary.get(i), i + 1);
        Map<String, String> olderEditions = Editions.olderEditions(editionDocs, numberOfPrimary);
        int n = 0;
        // a dossier's reader needs to know where each reference's evidence comes from: the class is computed from the locator, never asked of the model
        boolean dossier = fieldNames().contains("person") || fieldNames().contains("organization");
        SourceClass.Own own = fieldNames().contains("organization") && !fieldNames().contains("person") ? SourceClass.Own.inText(ask.question()) : SourceClass.Own.NONE;   // an organisation's own site, named in the question
        Map<String, Integer> byClass = new TreeMap<>();
        Set<Integer> citedByTheText = new HashSet<>();
        // what was read: every source a worker noted, every page fetched this run, and every page the library holds a copy of from an
        // earlier run (the check reads that copy). A work none of these cover is one the writer named by itself: it is numbered, so a
        // sentence that cites it is still marked, but it is listed apart from the references and is not a source of the report.
        Set<String> readCanon = new HashSet<>();
        for (String l : notedSources(evidence)) readCanon.add(l.startsWith("http") ? Fetch.canonical(l) : l);
        synchronized (fetchedInRun) { for (String l : fetchedInRun) readCanon.add(l.startsWith("http") ? Fetch.canonical(l) : l); }
        Set<Integer> unread = new HashSet<>(), heldByTheLibrary = new HashSet<>();
        { int k = 0; for (List<String> group : byWork.values()) { k++; boolean read = false, held = false; for (String l : group) { if (readCanon.contains(l.startsWith("http") ? Fetch.canonical(l) : l) || l.startsWith("cite:") || l.startsWith("file://")) { read = true; break; } try { if (RawCapture.find(store, l) != null) held = true; } catch (Exception ignored) { } } if (!read && held) heldByTheLibrary.add(k); else if (!read) unread.add(k); } }
        StringBuilder named = new StringBuilder();
        List<String> readPrimary = new ArrayList<>();
        for (int i = 0; i < primary.size(); i++) if (!unread.contains(i + 1)) readPrimary.add(primary.get(i));
        int independent = Independence.independent(store, readPrimary);
        // the writer's own list of sources, read against the references before anything reads the citations — the references' notes, the
        // cite-check, the links the basis puts on the lines: a list that called [3] the page that is reference [6] had a picture's address
        // put on three lines that cited [3] (2026-12-06). The list's addresses are in the references already (works() reads every address
        // of the write-up), each under the number of the work it is; a reference that is the same text as another counts as that one.
        Map<String, Integer> numberOfAddress = new HashMap<>(); Map<Integer, Integer> sameAs = new HashMap<>();
        { int k = 0; Map<Integer, Integer> headOf = new HashMap<>();
          for (List<String> group : byWork.values()) { k++; for (String l : group) numberOfAddress.putIfAbsent(l, k);
            Integer head = headOf.putIfAbsent(clusters.getOrDefault(primary.get(k - 1), k), k); if (head != null) sameAs.put(k, head); } }
        ReportBasis.Renumbered ownList = aside ? ReportBasis.Renumbered.none(written) : ReportBasis.ownList(written, numberOfAddress, sameAs, unread);
        String text = ownList.text();
        for (String l : ownList.lines()) { notes.add(l); log.accept(l); }
        runStats.put("citations_renumbered", ownList.moved().size());
        for (List<String> group : byWork.values()) {
            n++;
            String loc = primary.get(n - 1);
            Citations.Meta meta = Citations.resolve(store, loc, Citations.LIVE);
            String edition = meta == null ? "" : meta.edition();
            String title = ""; Path capture = null;
            try { capture = RawCapture.find(store, loc); if (capture != null) title = Pages.unentity(RawCapture.read(capture)[1]); } catch (Exception ignored) { }
            for (String l : group) { numberOfLocator.put(l, n); if (edition.isEmpty() && l.startsWith("cite:")) edition = l.substring(5); }
            // a page record_search found is cited as the record it is: the paper, the date, the page, the holder
            if (edition.isEmpty()) edition = citedAsRecord(group);
            refs.add(new CiteCheck.Ref(n, loc, edition, title));
            int c = clusters.getOrDefault(loc, n);
            // two places in one file of a cloned repository are one source too, and are said to be the same file
            String first = firstOfCluster.containsKey(c) ? primary.get(firstOfCluster.get(c) - 1) : null, file = CodeTool.fileOf(loc);
            String same = first == null ? "" : "  (" + (file != null && file.equals(CodeTool.fileOf(first)) ? "the same file as [" : "same text as [") + firstOfCluster.get(c) + "])";
            firstOfCluster.putIfAbsent(c, n);
            if (same.isEmpty() && derivatives.containsKey(loc)) { int to = primary.indexOf(derivatives.get(loc)) + 1; if (to > 0 && to != n) same = "  (cites [" + to + "]; not an independent voice for what it says)"; }
            String published = "";
            try { if (capture != null) published = RawCapture.published(capture); } catch (Exception ignored) { }
            if (published.isEmpty()) published = Citations.arxivPosted(loc);   // the id says when it was posted; no page date needed
            if (!published.isEmpty()) { dated.add(published); }
            SourceRules.Rule rule = rules.ruleFor(loc);
            boolean citedInText = text.contains("[" + n + "]") || group.stream().anyMatch(l -> l.contains("://") && text.contains(l));
            if (citedInText) citedByTheText.add(n);
            boolean notedByWorker = group.stream().anyMatch(noted::contains);
            if (unread.contains(n)) { named.append('[').append(n).append("] ").append(loc).append('\n'); continue; }
            references.append('[').append(n).append("] ").append(edition.isEmpty() ? (title.isEmpty() ? "" : title + " — ") : edition + " — ").append(loc)
                      .append(!citedInText && !notedByWorker ? "  (read by a worker, not noted, not cited)" : "")
                      .append(heldByTheLibrary.contains(n) ? "  (the library's copy, read in an earlier run)" : "")
                      .append(published.isEmpty() ? (editionDocs.containsKey(loc) ? "  (dated " + editionDocs.get(loc).dated().text() + ", from its own text)" : "") : "  (published " + published + ageNote(published) + ")")
                      .append(olderEditions.containsKey(loc) ? "  (looks like an earlier edition of " + olderEditions.get(loc) + ")" : "")
                      .append(rule == null ? "" : rule.kind().equals("trust") ? "  (a source you trust)" : "  (ON YOUR REFUSED LIST)")
                      .append(RunPictures.referenceNote(store, capture, pictures.kept));
            if (dossier) { String cls = SourceClass.of(loc, own).label(); references.append("  [").append(cls).append(']'); byClass.merge(cls, 1, Integer::sum); }
            for (String l : group) if (!l.equals(loc) && !l.startsWith("cite:") && l.contains("://")) references.append("  also ").append(l);
            references.append(same).append('\n');
        }
        references.append("\n").append(byWork.size() - unread.size()).append(" source(s), ").append(independent).append(" independent (copies of one text count once, a source that cites another adds nothing to it, and the pages of one publisher count once).");
        if (dossier && !byClass.isEmpty()) references.append(" By source class: ").append(String.join(", ", byClass.entrySet().stream().map(e -> e.getValue() + " " + e.getKey()).toList())).append('.');
        if (!dated.isEmpty()) {
            Collections.sort(dated);
            references.append(" Dated sources run from ").append(dated.get(0)).append(" to ").append(dated.get(dated.size() - 1)).append(dated.size() < byWork.size() ? "; " + (byWork.size() - dated.size()) + " give no date" : "").append('.');
        }
        references.append('\n');
        if (named.length() > 0) references.append("\n").append(NAMED_NOT_READ).append("\n\n").append(NAMED_NOT_READ_SENTENCE).append("\n\n").append(named);
        // the evidence table: every note, mechanically, claim | source | quote
        StringBuilder table = new StringBuilder("## Evidence\n\n| claim | source | quote |\n|---|---|---|\n");
        int rows = 0;
        // what a worker noted, with its source, and the answer never brought in: the writer chooses what to say, and a choice it made
        // without saying so is a finding the person never sees. These are listed after the answer, by the library.
        List<String> leftOut = new ArrayList<>();
        Matcher nm = Pattern.compile("^- (.+?) — source: (.+?)(?: — quote: \"(.*)\")?$", Pattern.MULTILINE).matcher(evidence);
        while (nm.find() && rows < 120) {
            String loc = nm.group(2).replaceAll("[),.;]+$", "");
            int ref = 0;
            Matcher um = Pattern.compile("(?:https?|file)://\\S+").matcher(loc);
            String url = um.find() ? um.group().replaceAll("[),.;]+$", "") : null;
            if (url != null && numberOfLocator.containsKey(url)) ref = numberOfLocator.get(url);
            if (ref == 0 && numberOfLocator.containsKey(loc)) ref = numberOfLocator.get(loc);   // a bare file name, folded into its capture's group
            String noteId = Citations.identifyCaptured(store, url != null ? url : loc);
            if (ref == 0 && url != null && numberOfLocator.containsKey(Fetch.canonical(url))) ref = numberOfLocator.get(Fetch.canonical(url));
            if (ref == 0 && noteId != null) for (String l : numberOfLocator.keySet()) if (noteId.equals(Citations.identify(l))) { ref = numberOfLocator.get(l); break; }
            if (ref == 0) for (CiteCheck.Ref r : refs) if (loc.startsWith(r.locator())) { ref = r.n(); break; }
            table.append("| ").append(cell(nm.group(1))).append(" | ").append(ref > 0 ? "[" + ref + "]" : cell(loc)).append(" | ").append(nm.group(3) == null ? "" : cell(nm.group(3))).append(" |\n");
            if (!aside && ref > 0 && !text.contains("[" + ref + "]") && !sameSaid(text, nm.group(1))) leftOut.add(nm.group(1).strip() + " [" + ref + "]");
            rows++;
        }
        // the cite-check: the model's cited sentences against the captured sources, on the judge
        List<String> pieces = new ArrayList<>(Arrays.asList(evidence.split("(?m)^(?=SUB-QUESTION: )")));
        pieces.removeIf(String::isBlank);
        List<String> coverageFlags = aside ? List.of() : coverageCheck(text, pieces);
        for (String f : coverageFlags) { notes.add("coverage: " + f); log.accept(notes.get(notes.size() - 1)); }
        // the check reads a finished write-up: whatever goes wrong inside it, the write-up is kept and the report says the check did not run
        CiteCheck.Outcome cc;
        try (var lanes = thenBeside("cite-check"); var seat = RunTrace.stage(RunTrace.CITE_CHECK)) {   // on the trace, each clause a lane of its own beside the others
            cc = aside ? new CiteCheck.Outcome(text, 0, 0, 0, 0, List.of()) : CiteCheck.run(store, text, refs, judge, budget, unread, checksAtOnce());
            if (cc.declined() != null) declined(cc.declined().at("to check the citation of a sentence of the report"));   // the marks placed before it stand
        } catch (Declined d) {
            declined(d.at("to check the report's citations"));
            cc = new CiteCheck.Outcome(text, 0, 0, 0, 0, List.of("the model declined to check the citations (see Declined); they are unchecked"), 0, 0, 0);
        }
        catch (Stopping.Requested stop) { throw stopped(stop); }
        catch (RuntimeException e) { cc = new CiteCheck.Outcome(text, 0, 0, 0, 0, List.of("the citation check could not run on this report (" + e + "); its citations are unchecked"), 0, 0, 0); }
        runStats.put("cite_checked", cc.checked()); runStats.put("cite_supported", cc.supported()); runStats.put("cite_unsupported", cc.unsupported());
        runStats.put("cite_unmapped", cc.unmapped()); runStats.put("references", byWork.size()); runStats.put("coverage_flags", coverageFlags.size());
        runStats.put("cite_mechanical", cc.mechanical()); runStats.put("cite_overruled", cc.overruled()); runStats.put("cite_unretrieved", cc.unretrieved());
        // the write-up against its own evidence, mechanically: numbers with a unit, licence names and CVE ids that no note or source states;
        // quotations that appear in no source; and a cited paper Crossref lists as retracted
        List<String> sourceTexts = new ArrayList<>();
        Map<Integer, String> textByRef = new HashMap<>();
        for (CiteCheck.Ref r : refs) { try { Path rp = RawCapture.find(store, r.locator()); if (rp != null) { String t = RawCapture.read(rp)[2]; sourceTexts.add(t); textByRef.put(r.n(), t); } } catch (Exception ignored) { } }
        List<String> checks = new ArrayList<>();
        // the figures: against the notes and the sources a sentence cites, then every other source read this run (a page read that is not a
        // reference among them), so that "not in any note or source read this run" says what it means
        WriteupChecks.Checked figures = aside ? new WriteupChecks.Checked(List.of(), List.of(), List.of()) : WriteupChecks.numbersChecked(text, backing(evidence), refs, textByRef, keptElsewhere(textByRef, refs));
        List<WriteupChecks.Unbacked> numbersAt = new ArrayList<>(figures.unbacked());
        numbersAt.removeIf(u -> Analysis.inLayer(text, u.sentence()));   // a likelihood or a base rate in the analysis layer is the writer's own number
        List<String> numbersOff = new ArrayList<>();
        for (WriteupChecks.Unbacked u : numbersAt) numbersOff.add(u.what() + " — not in any note or source read this run: \"" + Acquisitions.compress(u.sentence().strip(), 140) + "\"");
        // a figure the check cannot settle either way is not marked and not sent for revision: its sentence stands as written, and is named
        List<WriteupChecks.Unbacked> unsettledAt = new ArrayList<>(figures.unsettled());
        unsettledAt.removeIf(u -> Analysis.inLayer(text, u.sentence()));
        List<String> numbersUnsettled = new ArrayList<>();
        for (WriteupChecks.Unbacked u : unsettledAt) numbersUnsettled.add(u.what() + " — " + UNSETTLED + ": \"" + Acquisitions.compress(u.sentence().strip(), 140) + "\"");
        // a figure another source read this run states is not marked and never revised: where it is, and what the sentence cites, are said
        for (WriteupChecks.Elsewhere e : figures.elsewhere()) if (!Analysis.inLayer(text, e.sentence())) numbersUnsettled.add(e.what() + " — " + e.said() + ": \"" + Acquisitions.compress(e.sentence().strip(), 140) + "\"");
        List<String> namesOff = aside ? List.of() : WriteupChecks.namesUnbacked(text, backing(evidence), refs, textByRef), quotesOff = aside ? List.of() : WriteupChecks.quotesUnbacked(text, withNotes(sourceTexts, backing(evidence)));
        // a books run: every row of a table against what the catalogues returned this run; a book none returned is marked (0.6.0)
        catalogueTitles = runPolicy == null ? Set.of() : runPolicy.catalogue();
        List<WriteupChecks.Unbacked> titlesAt = aside || catalogueTitles.isEmpty() ? List.of() : WriteupChecks.titlesUnbackedAt(text, catalogueTitles);
        List<String> titlesOff = new ArrayList<>();
        for (WriteupChecks.Unbacked u : titlesAt) titlesOff.add(u.what() + " — in no catalogue result this run: \"" + Acquisitions.compress(u.sentence().strip(), 140) + "\"");
        for (String l : numbersOff) checks.add("number " + l);
        for (String l : numbersUnsettled) checks.add("number " + l);
        for (String l : namesOff) checks.add("name " + l);
        for (String l : quotesOff) checks.add("quotation " + l);
        for (String l : titlesOff) checks.add("title " + l);
        List<String> retracted = retractedAmong(refs);
        for (String l : retracted) checks.add("retracted " + l);
        checks.addAll(ownList.lines());   // the writer's own list that disagreed with the references, and what was renumbered
        runStats.put("numbers_unbacked", numbersOff.size()); runStats.put("numbers_unsettled", numbersUnsettled.size()); runStats.put("names_unbacked", namesOff.size()); runStats.put("quotes_unbacked", quotesOff.size()); runStats.put("retracted_cited", retracted.size());
        runStats.put("titles_unbacked", titlesOff.size());
        if (!checks.isEmpty()) { notes.add("checks: " + checks.size() + " line(s) — " + numbersOff.size() + " number(s), " + namesOff.size() + " name(s), " + quotesOff.size() + " quotation(s) unbacked, " + retracted.size() + " retracted source(s) cited" + (ownList.lines().isEmpty() ? "" : ", " + ownList.lines().size() + " citation number(s) renumbered by the writer's own list")); log.accept(notes.get(notes.size() - 1)); }
        String checked = aside ? "cite-check: not run, since the write-up was set aside and this report is the workers' findings; " + byWork.size() + " reference(s)"
                : "cite-check: " + cc.checked() + " cited sentence(s) read against their source — " + cc.supported() + " supported, "
                + cc.unsupported() + " not supported (marked), " + (cc.checked() - cc.supported() - cc.unsupported()) + " undecidable from the excerpt; "
                + cc.unmapped() + " parenthetical(s) named no source (an aside, not a citation, counts here); " + byWork.size() + " reference(s)";
        notes.add(checked);
        log.accept(checked);
        // a number no note or source states is marked where it stands, as a cited sentence the source does not support is (0.5.4)
        String marked = WriteupChecks.markInline(cc.text(), numbersAt, "number not in any note or source read this run: ");
        marked = WriteupChecks.markInline(marked, titlesAt, "no catalogue record this run: ");
        // the writer revises what the checks flagged, against the evidence; each revision goes through the check again, and only one that
        // passes replaces its sentence — the rest stand as marked, and the section after the text says what changed (0.5.4)
        Revision rev = aside ? new Revision(marked, List.of(), 0, 0, "") : revise(marked, evidence, refs, textByRef, unread, budget, notes, syn.conversations());
        runStats.put("revised", rev.changed()); runStats.put("revision_kept", rev.kept()); runStats.put("revision_unsent", rev.unsent());
        // the report's basis, mechanically: a cited line of the answer that names a thing and carries no link gets its source's address as
        // the link on the line; a line with no source is named; a checked-by line that does not say how is marked (the brain's design, 2026-11-04)
        Map<Integer, String> locators = new HashMap<>();
        for (CiteCheck.Ref ref : refs) locators.putIfAbsent(ref.n(), ref.locator());
        ReportBasis.Check basis = aside ? new ReportBasis.Check(rev.text(), List.of(), 0, 0, 0, true, 0) : ReportBasis.check(rev.text(), locators);
        for (String l : basis.lines()) checks.add("basis " + l);
        runStats.put("basis_linked", basis.linked()); runStats.put("basis_links_added", basis.added()); runStats.put("basis_unlinked", basis.unlinked()); runStats.put("basis_checked_section", basis.checkedSection());
        StringBuilder out = new StringBuilder(basis.text());
        if (!rev.changes().isEmpty() || !rev.note().isEmpty()) {
            out.append("\n\n## Revision after the checks\n\n").append(rev.summary()).append("\n\n");
            for (String c : rev.changes()) out.append("- ").append(c).append('\n');
        }
        // whether the report may be accepted, and why not when it may not: said first, each reason in a sentence
        int citedUnread = 0;
        if (!aside) for (int cited : citedByTheText) if (unread.contains(cited)) citedUnread++;
        List<String> stateLines = standing(syn, rev, aside ? 0 : citedByTheText.size(), citedUnread);
        if (!checks.isEmpty() || !stateLines.isEmpty()) {
            out.append("\n\n## Checks\n\n");
            for (String c : stateLines) out.append("- ").append(c).append('\n');
            if (!checks.isEmpty()) {
                out.append(stateLines.isEmpty() ? "" : "\n").append("The write-up against the evidence it was written from, mechanically. A number with a unit, a licence, a CVE id or a "
                        + "quotation that no note or source read this run states is listed here, a figure the check could not settle is named and left as written, and a figure only a source the sentence does not cite states is named with that source and left as written; a book in a table that no catalogue returned this run is named; a cited paper Crossref lists as retracted is named. Read these before the prose.\n\n");
                for (String c : checks) out.append("- ").append(c).append('\n');
            }
        }
        for (String pr : cc.problems()) if (pr.startsWith("cite-check stopped")) runStats.put("citecheck_cut", true);
        if (!cc.problems().isEmpty()) {
            out.append("\n\n## Cite-check\n\n").append(checked).append(".\n");
            for (String p : cc.problems()) out.append("- ").append(p).append('\n');
        }
        if (!coverageFlags.isEmpty()) {
            out.append("\n\n## Coverage check\n\nThe answer claims an absence that the sub-investigations do not support:\n\n");
            for (String f : coverageFlags) out.append("- ").append(f).append('\n');
        }
        if (!leftOut.isEmpty()) {
            out.append("\n\n## Found and not in the answer above\n\nWritten by the library, not by the model. Each of these was noted during the research, with its source, "
                    + "and the answer neither cites that source nor says the same thing. Read them with the answer: what was left out may matter to you.\n\n");
            // a rule among them first: a requirement the notes found and the answer does not carry is what a reader acts on (a kingdom's covering
            // rule for plastic armour sat here under the SCA answer, 2026-10-13)
            List<String> ruleLines = new ArrayList<>(), otherLines = new ArrayList<>();
            for (String l : leftOut.stream().distinct().limit(40).toList()) (RULE_WORDS.matcher(l).find() ? ruleLines : otherLines).add(l);
            if (!ruleLines.isEmpty()) { out.append("Rules among them, which the answer does not carry:\n\n"); for (String l : ruleLines) out.append("- ").append(l).append('\n'); if (!otherLines.isEmpty()) out.append("\nThe rest:\n\n"); }
            for (String l : otherLines) out.append("- ").append(l).append('\n');
        }
        runStats.put("noted_left_out", leftOut.size());
        if (rows > 0) out.append("\n\n").append(table);
        references.append(checked).append(".\n");
        out.append("\n\n").append(references);
        if (!languages.isEmpty()) out.append("\n\n").append(languages);
        List<String> walls = new ArrayList<>();
        synchronized (WebFetchTool.WALLS) { for (String w : WebFetchTool.WALLS) if (wallsSeenAtStart == null || !wallsSeenAtStart.contains(w)) walls.add(w); }
        runStats.put("walls", walls.size());
        if (!walls.isEmpty()) {
            out.append("\n\n## Source requests\n\nThese answered with a wall instead of the page. If you hold the document or the access, "
                    + "`researchzosho add <file> --for <url>` supplies it and the shelves re-check against it.\n\n");
            for (String w : walls) out.append("- ").append(w).append('\n');
        }
        return out.toString();
    }

    private static String cell(String s) { return Acquisitions.compress(s == null ? "" : s.replace("|", "\\|").replace("\n", " "), 220); }

    /**
     * The lines a report's Checks section opens with, and the reasons the filing reads ({@link #heldFor}): what the check of the answer
     * against the question said when it did not say yes, and each reason the report is not accepted before the keeper has looked, one
     * sentence each. A report waits when its write-up did not answer the question or turned from it to another subject, or when its checks flagged
     * sentences that were never sent for revision; a page the write-up names that nobody read is listed apart and marked, not a reason to wait: a run once
     * filed as accepted had nineteen sentences flagged, seven of them never sent for revision, and most of its sources unread (2026-11-05).
     */
    private List<String> standing(Synthesis syn, Revision rev, int cited, int citedUnread) {
        List<String> lines = new ArrayList<>();
        TopicCheck.Verdict t = syn.topic();
        String said = t == null || t.line().isEmpty() ? "" : " The check said: \"" + t.line() + "\"";
        if (syn.setAside()) heldFor.add("The write-up did not answer the question, so it was set aside and this report is the workers' findings as they stand." + said);
        else if (t != null && t.partly()) heldFor.add("The write-up starts on the question and turns to another subject." + said);
        else if (t != null && !t.checked()) lines.add("topic: the write-up was not checked against the question (" + t.line() + "). The review checks it before it reads any claim out of this report.");
        if (rev != null && rev.unsent() > 0) heldFor.add("The checks flagged " + (rev.changed() + rev.kept()) + " sentence(s), and " + rev.unsent() + " of them " + (rev.unsent() == 1 ? "was" : "were") + " never sent for revision and " + (rev.unsent() == 1 ? "stands" : "stand") + " as marked.");
        if (citedUnread > 0) lines.add("sources: " + citedUnread + " page" + (citedUnread == 1 ? "" : "s") + " the write-up cites " + (citedUnread == 1 ? "was" : "were") + " read by no worker this run, and the library holds no copy; " + (citedUnread == 1 ? "it is" : "they are") + " listed apart from the references and " + (citedUnread == 1 ? "is" : "are") + " not a source of this report. A sentence that rests on one is marked in the text.");
        for (String reason : heldFor) lines.add("state: not accepted, it waits for your eye. " + reason);
        return lines;
    }

    /** A report that carries no Checks section of its own, with the lines of {@link #standing} under one; unchanged when there are none. */
    private static String withStanding(String text, List<String> lines) {
        if (lines.isEmpty()) return text;
        StringBuilder b = new StringBuilder(text).append("\n\n## Checks\n\n");
        for (String l : lines) b.append("- ").append(l).append('\n');
        return b.toString().stripTrailing();
    }

    // ---- the revision after the checks ----

    /** What the revision did: the text with the accepted revisions in place, each change in words, how many changed and how many stand as marked. */
    record Revision(String text, List<String> changes, int changed, int kept, String note, int unsent) {
        /** A revision in which every flagged sentence went to the writer. */
        Revision(String text, List<String> changes, int changed, int kept, String note) { this(text, changes, changed, kept, note, 0); }
        String summary() {
            if (changed + kept == 0) return note;
            return "The checks flagged " + (changed + kept) + " sentence(s). The writer revised them against the evidence, and every revision went through the "
                    + "check again: " + changed + " changed, " + kept + " stand as marked." + (note.isEmpty() ? "" : " " + note);
        }
    }

    /** A mark the checks left in the text, with its reason. */
    /** The words of a requirement: a note with one of these, left out of the answer, is listed before the rest. */
    static final Pattern RULE_WORDS = Pattern.compile("(?i)\\b(must|required|requires?|may not|must not|not acceptable|not permitted|prohibited|forbidden|minimum|at least|no less than|no more than|only if|shall|is mandatory|are mandatory)\\b");
    /** The pages read this run that are not among the references, by their address, with their kept text. */
    Map<String, String> keptElsewhere(Map<Integer, String> textByRef, List<CiteCheck.Ref> refs) {
        Map<String, String> out = new LinkedHashMap<>();
        if (store == null) return out;
        Set<Path> asRefs = new HashSet<>();
        for (CiteCheck.Ref r : refs) { try { Path rp = RawCapture.find(store, r.locator()); if (rp != null) asRefs.add(rp); } catch (Exception ignored) { } }
        List<String> read; synchronized (fetchedInRun) { read = new ArrayList<>(fetchedInRun); }
        for (String l : read) {
            try {
                Path rp = RawCapture.find(store, l);
                if (rp == null || !asRefs.add(rp)) continue;   // not kept, or a reference's (or another address of one page read already)
                out.put(l, RawCapture.read(rp)[2]);
            } catch (Exception ignored) { }
        }
        return out;
    }

    /** What the Checks section says of a figure the check could not settle ({@link WriteupChecks#numbersUnsettledAt}). */
    static final String UNSETTLED = "the check could not settle it against the notes and sources read this run, so the sentence is left as written";

    static final Pattern CHECK_MARK = Pattern.compile(" ?\\[(not supported by the cited source on check|cites a source that was not read this run|no catalogue record this run: [^\\]]*|number not in any note or source read this run: [^\\]]*)\\]");
    /**
     * How many flagged sentences one revision turn is given. A report has one revision turn for each conversation that wrote it ({@link
     * Synthesis#conversations}), so a report written in parts, with as many cited sentences as its conversations wrote, is not held for its
     * length alone (2026-12-13: reports in parts carried over 200 cited sentences against about 70, and two of three were held with 14
     * flagged); what no turn is given stands as marked.
     */
    static final int REVISE_MOST = 12;

    /** A flagged sentence: its span in the marked text (marks included), what it says without them, why it was flagged. */
    record Flag(int start, int end, String sentence, String why) { }

    /** The sentences the checks marked, in order, each once however many marks it carries. */
    static List<Flag> flagged(String marked) {
        List<Flag> out = new ArrayList<>();
        // the sentences as the check cut them: the citation numbers written after a full stop are its sentence's (CiteCheck.withItsMarks), read
        // in the text with the checks' marks blanked out, so a mark after them is no word of what follows and the positions stay the same
        StringBuilder blank = new StringBuilder(marked);
        Matcher b = CHECK_MARK.matcher(marked);
        while (b.find()) for (int k = b.start(); k < b.end(); k++) blank.setCharAt(k, ' ');
        String plain = blank.toString();
        boolean after = CiteCheck.marksAfterStops(plain);
        Matcher m = CHECK_MARK.matcher(marked);
        int from = 0;
        while (from < marked.length() && m.find(from)) {
            int floor = out.isEmpty() ? 0 : out.get(out.size() - 1).end();
            int end, stop = ownStop(plain, m.start(), after);
            if (m.start() > 0 && ".!?".indexOf(marked.charAt(m.start() - 1)) >= 0 || stop >= 0) {   // the mark follows the full stop, or the numbers after it: the marks there end the sentence
                end = m.end();
                Matcher next = CHECK_MARK.matcher(marked);
                while (end < marked.length() && next.find(end) && next.start() == end) end = next.end();
            } else end = sentenceEnd(marked, plain, m.end(), after);   // the mark follows a citation inside the sentence
            int start = sentenceStart(marked, plain, stop >= 0 ? stop + 1 : m.start(), floor, after);
            // a table row is one sentence whatever its cells hold ("D. Weber" is not a full stop): the whole line, marks and all
            int lineStart = marked.lastIndexOf('\n', m.start() - 1) + 1;
            if (lineStart < marked.length() && marked.charAt(lineStart) == '|' && lineStart >= floor) {
                start = lineStart;
                int lineEnd = marked.indexOf('\n', m.end()); end = lineEnd < 0 ? marked.length() : lineEnd;
            }
            String span = marked.substring(start, end);
            List<String> whys = new ArrayList<>();
            Matcher inner = CHECK_MARK.matcher(span);
            while (inner.find()) whys.add(inner.group(1));
            String sentence = CHECK_MARK.matcher(span).replaceAll("").strip();
            if (!sentence.isEmpty()) out.add(new Flag(start, end, sentence, String.join("; ", whys)));
            from = end;
        }
        return out;
    }

    /** The full stop whose own citation numbers end right before {@code at} ("… 1968. [3]" then a mark), or -1. */
    private static int ownStop(String plain, int at, boolean after) {
        Matcher n = NUMBERS_BEFORE.matcher(plain).region(Math.max(0, at - 200), at);
        if (!n.find()) return -1;
        int stop = n.start();
        return CiteCheck.withItsMarks(plain, stop, after) == at ? stop : -1;
    }
    private static final Pattern NUMBERS_BEFORE = Pattern.compile("\\.(?:[ \\t]+\\[[0-9]{1,3}(?:[ \\t]*[,;][ \\t]*[0-9]{1,3})*\\])(?:[ \\t]*\\[[0-9]{1,3}(?:[ \\t]*[,;][ \\t]*[0-9]{1,3})*\\])*$");

    /**
     * Where the sentence that holds {@code at} starts: after the full stop before it, and the citation numbers that stop's sentence wrote after
     * it; after the line break the flagged sentence before it ends at, which is the line's and not the sentence's (2026-12-03: a sentence that
     * began the line after another flagged one took the break with it, and its revision joined the two lines).
     */
    private static int sentenceStart(String s, String plain, int at, int floor, boolean after) {
        for (int i = at - 2; i >= floor; i--) {
            char c = s.charAt(i);
            if (c == '\n') return i + 1;
            if (".!?".indexOf(c) >= 0 && Character.isWhitespace(s.charAt(i + 1))) return c == '.' ? Math.min(at, CiteCheck.withItsMarks(plain, i, after)) : i + 1;
        }
        return floor;
    }

    private static int sentenceEnd(String s, String plain, int from, boolean after) {
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n') return i;
            if (".!?".indexOf(c) >= 0 && (i + 1 >= s.length() || Character.isWhitespace(s.charAt(i + 1)))) {
                int end = c == '.' ? CiteCheck.withItsMarks(plain, i, after) : i + 1;
                Matcher next = CHECK_MARK.matcher(s);
                while (end < s.length() && next.find(end) && next.start() == end) end = next.end();
                return end;
            }
        }
        return s.length();
    }

    /** Whether a sentence says, in its own words, that the claim could not be verified. */
    static boolean saysUnverified(String s) {
        String f = s.toLowerCase(Locale.ROOT);
        for (String w : List.of("could not be verified", "not verified", "unverified", "could not verify", "cannot be verified", "no source read this run", "not confirmed", "unconfirmed", "確認できな", "未確認", "検証できな"))
            if (f.contains(w)) return true;
        return false;
    }

    /** The writer's tool for the revision: one call per flagged sentence. */
    static final class ReviseTool implements Tool {
        final List<JsonNode> calls = new ArrayList<>();
        @Override public String name() { return "revise"; }
        @Override public String description() {
            return "Revise one flagged sentence of the report. n: its number in the list. revised: the sentence as it should read, or \"\" to leave it out. "
                    + "why: what the evidence supports, in a few words.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode();
            p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            props.putObject("n").put("type", "integer").put("description", "the sentence's number in the list");
            props.putObject("original").put("type", "string").put("description", "the sentence as flagged");
            props.putObject("revised").put("type", "string").put("description", "the sentence as it should read; empty to leave it out");
            props.putObject("why").put("type", "string").put("description", "what the evidence supports");
            p.putArray("required").add("n").add("revised");
            return p;
        }
        @Override public String execute(JsonNode args) { calls.add(args); return "noted"; }
    }

    /**
     * One turn of the writer on the sentences the checks flagged, each with its reason, the research notes and the sources those sentences
     * cite as read this run. A revision replaces its sentence only when it passes the check that flagged the original: a number it states
     * is in the evidence; a sentence that still cites a source is read against it (mechanically, then by the judge); one that drops the
     * citation says in its own words that the claim could not be verified. What does not pass stands as marked.
     */
    Revision revise(String marked, String evidence, List<CiteCheck.Ref> refs, Map<Integer, String> textByRef, Set<Integer> unread, Budget budget, List<String> notes) {
        return revise(marked, evidence, refs, textByRef, unread, budget, notes, 1);
    }

    /**
     * The same, for a report {@code turns} conversations wrote: the flagged sentences go to the writer {@link #REVISE_MOST} a turn, in up to
     * {@code turns} turns, each with the sources its own sentences cite. A turn after the first is taken only while the ask's turns allow and
     * its time ceiling has not passed ({@link Budget#pastCeiling}); a turn the model declines or that fails ends the turns, and its sentences
     * stand as marked with no revision offered.
     */
    Revision revise(String marked, String evidence, List<CiteCheck.Ref> refs, Map<Integer, String> textByRef, Set<Integer> unread, Budget budget, List<String> notes, int turns) {
        List<Flag> flags = flagged(marked);
        if (flags.isEmpty()) return new Revision(marked, List.of(), 0, 0, "");
        if (!budget.take()) {
            String n = "No turn was left for the revision: the " + flags.size() + " flagged sentence(s) stand as marked.";
            notes.add("revision: " + n); log.accept(notes.get(notes.size() - 1));
            return new Revision(marked, List.of(), 0, flags.size(), n, flags.size());   // none of them reached the writer
        }
        int most = REVISE_MOST * Math.max(1, turns);
        List<Flag> sent = flags.size() > most ? flags.subList(0, most) : flags;
        String[] revised = new String[sent.size()], why = new String[sent.size()];
        for (int from = 0; from < sent.size(); from += REVISE_MOST) {
            if (from > 0 && (budget.pastCeiling() || !budget.take())) { sent = sent.subList(0, from); break; }   // no turn or no time for the next: the rest stand as marked, not sent
            TurnEnd end = reviseTurn(sent.subList(from, Math.min(sent.size(), from + REVISE_MOST)), from, evidence, refs, textByRef, revised, why);
            if (end == null) continue;
            if (from == 0) {   // as before: nothing revised, and a failed call is said in the run's notes (a decline is said by the Declined section)
                if (!end.declined()) { notes.add("revision: " + end.said()); log.accept(notes.get(notes.size() - 1)); }
                return new Revision(marked, List.of(), 0, flags.size(), end.said());
            }
            log.accept("revision: turn " + (from / REVISE_MOST + 1) + ": " + end.said()); break;   // a later turn: what earlier turns revised stands, the rest are kept with no revision offered
        }
        return revised(marked, flags, sent, revised, why, evidence, refs, textByRef, unread, budget, notes);
    }

    /**
     * One revision turn over {@code batch}, the sentences numbered from {@code from} + 1 in the report's list of flags: their revisions go into
     * {@code revised} and {@code why} at their places. Null when the turn was made; else what stopped it.
     */
    private TurnEnd reviseTurn(List<Flag> batch, int from, String evidence, List<CiteCheck.Ref> refs, Map<Integer, String> textByRef, String[] revised, String[] why) {
        List<Flag> sent = batch;
        StringBuilder u = new StringBuilder();
        u.append("You wrote a research report; its checks flagged the sentences below, each with the reason. Revise each with revise(n, revised, why): "
                + "a sentence that says only what the evidence below supports. Cite a source [n] only where that source says it. A claim that nothing read "
                + "this run supports: say that it could not be verified in this run, or leave it out (revised = \"\"). A sentence flagged on one of several "
                + "citations keeps what its other sources say, with their citations: leave out only what no source read this run supports. Keep every number "
                + "exactly as the evidence states it. Write in the report's language. One revise call per sentence, all in this turn.\n\nTHE FLAGGED SENTENCES:\n");
        int k = 0;
        for (Flag f : sent) u.append(++k).append(". ").append(f.sentence()).append("\n   flagged: ").append(f.why()).append('\n');
        u.append("\nEVIDENCE (the research notes):\n").append(Acquisitions.compress(evidence, 12_000));
        Set<Integer> cited = new LinkedHashSet<>();
        for (Flag f : sent) for (CiteCheck.Ref r : CiteCheck.citedRefs(f.sentence(), refs)) cited.add(r.n());
        int room = 16_000;
        for (int n : cited) {
            String t = textByRef.get(n);
            if (t == null || room <= 0) continue;
            String cut = Acquisitions.compress(t, Math.min(3_000, room));
            room -= cut.length();
            u.append("\n\nSOURCE [").append(n).append("] as read this run:\n").append(cut);
        }
        ArrayNode history = J.createArrayNode();
        history.addObject().put("role", "user").put("content", u.toString());
        ReviseTool tool = new ReviseTool();
        ObjectNode assistant;
        try (var lane = then(from == 0 ? "revise" : "revise:" + (from / REVISE_MOST + 1)); var seat = RunTrace.stage(RunTrace.REVISE); var step = Declines.writeUp("revise the sentences of a research report that its checks flagged, against the evidence")) {
            assistant = chat(history, toolsArray(List.of(tool)), outBudget(history, drive.contextWindow()));
        } catch (Stopped e) {
            throw e;
        } catch (Declined d) {
            declined(d.at("to revise the sentences the checks flagged"));
            return new TurnEnd("The model declined to revise them (see Declined); they stand as marked.", true);
        } catch (Exception e) {
            return new TurnEnd("The revision call failed (" + e.getMessage() + "); the flagged sentences stand as marked.", false);
        }
        if (assistant != null) for (JsonNode call : assistant.path("tool_calls")) {
            if (!tool.name().equals(call.path("function").path("name").asText())) continue;
            tool.execute(parseArgs(call.path("function").path("arguments")));
        }
        // each proposal to its sentence: by number, else by its words; if a model emitted unindexed calls
        // in 1-to-1 correspondence with the remaining slots, align them positionally (each still goes through the check)
        boolean[] assigned = new boolean[sent.size()];
        List<JsonNode> unindexed = new ArrayList<>();
        for (JsonNode c : tool.calls) {
            int i = c.path("n").asInt(0) - 1;
            if (i < 0 || i >= sent.size()) {
                String orig = foldWords(c.path("original").asText(""));
                for (int j = 0; j < sent.size() && i < 0; j++) { String f = foldWords(sent.get(j).sentence()); if (!orig.isEmpty() && (f.equals(orig) || (orig.length() >= 20 && (f.contains(orig) || orig.contains(f))))) i = j; }
                if (i < 0 && !c.has("n") && orig.isEmpty() && c.has("revised") && c.get("revised").isTextual()) { unindexed.add(c); continue; }
            }
            if (i < 0 || i >= sent.size()) continue;
            assigned[i] = true;
            revised[from + i] = c.path("revised").asText("").strip(); why[from + i] = c.path("why").asText("").strip();
        }
        if (!unindexed.isEmpty()) {
            List<Integer> open = new ArrayList<>();
            for (int j = 0; j < sent.size(); j++) if (!assigned[j]) open.add(j);
            if (open.size() == unindexed.size()) {
                for (int uIdx = 0; uIdx < open.size(); uIdx++) {
                    int slot = open.get(uIdx);
                    JsonNode c = unindexed.get(uIdx);
                    revised[from + slot] = c.path("revised").asText("").strip();
                    why[from + slot] = c.path("why").asText("").strip();
                }
            }
        }
        return null;
    }

    /** What stopped a revision turn: the words that say it, and whether the model declined it. */
    private record TurnEnd(String said, boolean declined) { }

    /** The revisions offered, each checked again and put in place when it passes; what was not sent or not revised stands as marked. */
    private Revision revised(String marked, List<Flag> flags, List<Flag> sent, String[] revised, String[] why, String evidence, List<CiteCheck.Ref> refs, Map<Integer, String> textByRef,
                             Set<Integer> unread, Budget budget, List<String> notes) {
        List<String> changes = new ArrayList<>();
        int changed = 0, kept = 0;
        String text = marked;
        try (var rechecks = thenBeside("rechecks"); var ahead = rechecksAhead(flags, sent, revised, evidence, refs, textByRef, unread, budget)) {   // on the trace, each revision's check a lane of its own beside the others: none reads another's
        for (int i = flags.size() - 1; i >= 0; i--) {   // from the end, so the earlier spans keep their places
            Flag f = flags.get(i);
            String was = Acquisitions.compress(f.sentence(), 200);
            if (i >= sent.size()) { kept++; changes.add(0, "kept as marked (more than " + sent.size() + " were flagged; not sent for revision): \"" + was + "\""); continue; }
            if (revised[i] == null) { kept++; changes.add(0, "kept as marked (no revision was offered): \"" + was + "\""); continue; }
            String fails;
            try (var lane = RunTrace.beside("recheck:" + (i + 1))) { fails = revisionFails(f, revised[i], evidence, refs, textByRef, unread, budget, ahead); }
            if (!fails.isEmpty()) { kept++; changes.add(0, "kept as marked: \"" + was + "\" — the revision \"" + Acquisitions.compress(revised[i], 200) + "\" did not pass: " + fails); continue; }
            changed++;
            // the writer's reason is the writer's, said so; when it claims a source was not read and the library did read it, the library says that too
            // (the SCA report of 2026-10-13 printed "Sources [11] and [15] were not read this run" over three true sentences; both had been read)
            String reason = why[i] == null || why[i].isEmpty() ? "" : " (the writer's reason: " + Acquisitions.compress(why[i], 160) + ")";
            if (!reason.isEmpty() && why[i].toLowerCase(Locale.ROOT).contains("not read")) {
                List<String> read = new ArrayList<>();
                for (CiteCheck.Ref r : CiteCheck.citedRefs(f.sentence(), refs)) if (!unread.contains(r.n())) read.add("[" + r.n() + "]");
                if (!read.isEmpty()) reason = reason.substring(0, reason.length() - 1) + " — the library did read " + String.join(", ", read) + " this run)";
            }
            if (revised[i].isEmpty()) {
                int end = f.end();
                while (end < text.length() && text.charAt(end) == ' ') end++;
                text = text.substring(0, f.start()) + text.substring(end);
                changes.add(0, "left out: \"" + was + "\"" + reason);
            } else {
                text = text.substring(0, f.start()) + revised[i] + text.substring(f.end());
                changes.add(0, "was: \"" + was + "\" — now: \"" + Acquisitions.compress(revised[i], 200) + "\"" + reason);
            }
        }
        }
        String said = "revision: " + flags.size() + " flagged — " + changed + " changed, " + kept + " kept as marked";
        notes.add(said); log.accept(said);
        return new Revision(text, changes, changed, kept, "", Math.max(0, flags.size() - sent.size()));
    }

    private static String foldWords(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip(); }

    /**
     * How many cited clauses the cite-check reads at once: the setting, else 8 when the judge is a hosted model and 1 on any other
     * ({@link CiteCheck#atOnce}). The judge's server is the judge seat's ({@link #judgeSeat}) for the drive this run is on.
     */
    int checksAtOnce() { return CiteCheck.atOnce(judgeSeat(driveAddress == null ? "" : driveAddress, "")[0]); }

    /**
     * The second checks of the revisions read side by side ({@link CiteCheck.Ahead}), added in the order the loop applies them; null when
     * the cite-check reads one clause at a time.
     */
    private CiteCheck.Ahead rechecksAhead(List<Flag> flags, List<Flag> sent, String[] revised, String evidence, List<CiteCheck.Ref> refs, Map<Integer, String> textByRef, Set<Integer> unread, Budget budget) {
        int most = checksAtOnce();
        if (most <= 1) return null;
        CiteCheck.Ahead ahead = new CiteCheck.Ahead(store, refs, judge, budget, unread, most);
        for (int i = flags.size() - 1; i >= 0; i--)
            if (i < sent.size() && revised[i] != null && failsBeforeTheCheck(flags.get(i), revised[i], evidence, refs, textByRef, unread) == null) ahead.add(revised[i], "recheck:" + (i + 1) + "/");
        return ahead;
    }

    /** Why a revised sentence does not pass the check that flagged its original; "" when it passes. {@code ahead}: the second checks read side by side, or null. */
    String revisionFails(Flag f, String revised, String evidence, List<CiteCheck.Ref> refs, Map<Integer, String> textByRef, Set<Integer> unread, Budget budget, CiteCheck.Ahead ahead) {
        String before = failsBeforeTheCheck(f, revised, evidence, refs, textByRef, unread);
        if (before != null) return before;
        CiteCheck.Outcome again;
        try (var seat = RunTrace.stage(RunTrace.CITE_CHECK)) { again = ahead == null ? CiteCheck.run(store, revised, refs, judge, budget, unread) : ahead.run(revised); }
        catch (Stopping.Requested stop) { throw stopped(stop); }
        catch (RuntimeException e) { return "the citation check could not run on it (" + e.getMessage() + ")"; }
        if (again.declined() != null) return "the model declined to check it";
        if (CHECK_MARK.matcher(again.text()).find()) return "its cited source does not support it either, on check";
        if (again.supported() < 1) return "whether its cited source supports it could not be decided from the excerpt";
        return "";
    }

    /** What decides a revised sentence before its citation is checked again: why it does not pass, "" when it passes, or null when the cite-check decides. */
    private String failsBeforeTheCheck(Flag f, String revised, String evidence, List<CiteCheck.Ref> refs, Map<Integer, String> textByRef, Set<Integer> unread) {
        if (revised.isBlank()) return "";   // left out: nothing is claimed
        List<WriteupChecks.Unbacked> nums = WriteupChecks.numbersUnbackedAt(revised, evidence, refs, textByRef);
        if (!nums.isEmpty()) return "it states " + nums.get(0).what() + ", which no note or source read this run states";
        // a figure the check cannot settle never replaces a sentence
        List<WriteupChecks.Unbacked> unsure = WriteupChecks.numbersUnsettledAt(revised, evidence, refs, textByRef);
        if (!unsure.isEmpty()) return "it states " + unsure.get(0).what() + ", which the check could not settle against the notes and sources read this run";
        if (f.why().contains("no catalogue record this run") && !WriteupChecks.titlesUnbackedAt(revised, catalogueTitles).isEmpty()) return "it still names a book no catalogue returned this run";
        boolean citeFlag = f.why().contains("not supported by the cited source") || f.why().contains("not read this run");
        if (!citeFlag) return "";
        List<CiteCheck.Ref> cited = CiteCheck.citedRefs(revised, refs);
        if (cited.isEmpty()) return saysUnverified(revised) ? "" : "it drops the citation and still states the claim";
        for (CiteCheck.Ref r : cited) if (unread.contains(r.n())) return "it cites [" + r.n() + "], which was not read this run";
        return null;
    }

    // ---- 1. plan ----

    List<String> plan(Ask ask, String known, Budget budget) {
        fields = Fields.forRun(store, ask);
        if (!fields.isEmpty()) log.accept("field: " + String.join(", ", fields.stream().map(Profile::name).toList()) + " — its rules join this run");
        if (fields.stream().anyMatch(p -> p.name().equals("youtube")) && !Video.installed()) log.accept("youtube field without the video helper: YouTube is read through web search; researchzosho video install adds the video tools");
        pursued.clear(); filed.clear(); pursuedNow.clear();
        List<String> open = planCore(ask, known, budget);
        brain.note("plan", Brain.Weight.HEAVY, open, "");
        laneOf.clear(); lanes.clear(); laneRetried.clear(); laneRan.clear();
        recordCitations.clear(); nothingFound.clear(); kindsSearched.clear(); sourcesSearched.clear(); allowanceUsed.clear(); allowanceOut.clear();
        if (!ask.web()) return open;   // a shelves-only ask has no web to search in another language
        List<Lanes.Lane> found = Lanes.detect(ask.question(), null);   // the table decides; the judge only writes seeds, one turn, when there is a lane
        if (!found.isEmpty() && budget.take()) found = Lanes.detect(ask.question(), judge);
        for (Lanes.Lane lane : found) {
            String sub = lane.subQuestion(ask.question());
            if (open.stream().anyMatch(o -> o.equalsIgnoreCase(sub))) continue;
            if (open.size() >= MAX_SUB) open.remove(open.size() - 1);   // the lane outranks the last decomposition item
            open.add(0, sub);   // FIRST: a budget cut drops from the tail, and the lane is the one sub-question that must run (J-0015 dropped it)
            laneOf.put(sub, lane); lanes.add(lane);
            log.accept("lane: " + lane.name() + "-language sources" + (lane.seeds().isEmpty() ? " (no seed queries)" : " — seeds: " + String.join(" · ", lane.seeds())));
        }
        return open;
    }

    /** The names of the perspectives this run's plan was made from, as they stand in brackets at the ends of its sub-questions; empty for a plan made otherwise. */
    private volatile List<String> perspectiveNames = List.of();
    /** Whether this run's plan is the sub-questions given with the ask, from outside: they may carry labels whose names the run does not know. */
    private volatile boolean planGiven = false;

    List<String> planCore(Ask ask, String known, Budget budget) {
        perspectiveNames = List.of(); planGiven = false;
        List<String> open = new ArrayList<>();
        for (String s : ask.subQuestions()) if (s != null && !s.isBlank() && open.size() < MAX_SUB) open.add(s.strip());
        if (!open.isEmpty()) { planGiven = true; return open; }   // library_perspectives hands its sub-questions over with their labels on
        // STORM's move first: who studies this, and what would each of them insist on asking
        String planRules = fieldRules(Profile::planRules);
        // a field with its own way of splitting the work is split that way; "who studies this" is for a question with no such field
        if (PERSPECTIVES && planRules.isEmpty() && budget.take()) {
            List<Perspectives.Perspective> ps = Perspectives.discover(ask.question(), judge, tools, 5);
            if (!ps.isEmpty()) {
                open.addAll(Perspectives.questions(ps, MAX_SUB));
                perspectiveNames = Perspectives.names(ps);   // the picture steps read the sub-questions without these labels
                log.accept("plan: " + ps.size() + " perspective(s): " + String.join(" · ", ps.stream().map(Perspectives.Perspective::name).toList()));
                return open;
            }
        }
        if (budget.take()) {
            try {
                ArrayNode msgs = J.createArrayNode();
                msgs.addObject().put("role", "user").put("content",
                        known
                        + "Decompose this research question into 3-8 SELF-CONTAINED sub-questions that could each "
                        + "be researched independently by someone who sees nothing else. Cover every facet; where "
                        + "the question asks the same facts about many items, group items into a few sub-questions "
                        + "rather than one each. When the question names languages, regions or a non-English "
                        + "literature, include sub-questions whose searches should be written in that language, and "
                        + "say so in the sub-question. Skip anything the library block above already settles. " + planRules + runGoals(ask, null) + recordsForThePlan(ask) + codeForThePlan(ask)
                        + "Answer with a JSON array of strings and nothing else.\n\nQUESTION:\n" + ask.question());
                String raw;
                try (var step = Declines.step("break a research question into sub-questions, as a JSON list: " + Acquisitions.compress(ask.question(), 300))) { raw = decide(judge, msgs, 1200, "plan"); }
                int a = raw.indexOf('['), b = raw.lastIndexOf(']');
                if (a >= 0 && b > a) {
                    for (JsonNode q : J.readTree(raw.substring(a, b + 1)))
                        if (q.isTextual() && !q.asText().isBlank() && open.size() < MAX_SUB) open.add(q.asText().strip());
                }
            } catch (Declined d) {
                throw d;   // the model declined to plan: the question is not sent on as its own sub-question
            } catch (Stopping.Requested stop) {
                throw stopped(stop);
            } catch (Exception e) {
                log.accept("plan: decompose unparseable (" + e.getMessage() + ") — the question is its own sub-question");
            }
        }
        if (open.isEmpty()) open.add(ask.question());
        return oneChain(ask, open);
    }

    /**
     * A run about prior art is one chain, the class, the pool, the abstracts, the claims, each step taking the key of the one before:
     * split among workers, each enumerated a pool of its own in its own words for the features and the abstracts were read once a
     * worker (the third live run, 2026-11-06: four sub-questions, three pools of one class, though the plan's words asked for one; the
     * two runs before it planned one). So the parts the planner made go to one worker, as the parts of its one sub-question, in the
     * planner's order; nothing of the plan is dropped. Any other run's plan is as the planner made it.
     */
    List<String> oneChain(Ask ask, List<String> open) {
        if (open.size() < 2 || !priorArt(ask, null)) return open;
        StringBuilder one = new StringBuilder(ask.question().strip()).append(" The parts of this, for one worker and in this order:");
        for (int i = 0; i < open.size(); i++) one.append(" (").append(i + 1).append(") ").append(untagged(open.get(i)).strip().replaceAll("\\s+", " "));
        log.accept("plan: prior art is one chain, so the " + open.size() + " parts planned go to one worker as one sub-question");
        return new ArrayList<>(List.of(one.toString()));
    }

    // ---- 2. workers ----

    private List<String> investigateAll(Ask ask, List<String> open, Budget budget) {
        // The round's cap is fixed HERE, once: a cap read at each worker's start shrank as parallel workers
        // spent the shared budget, and the last-scheduled workers got two turns (measured, J-0004). What the
        // budget cannot afford at MIN_WORKER_TURNS each is not researched thinly — it goes to the open questions.
        int affordable = budget.unbounded() ? open.size() : Math.max(1, (budget.left() - budget.kept()) / (MIN_WORKER_TURNS + BOUNCE_TURNS));
        if (open.size() > affordable) {
            List<String> dropped = new ArrayList<>(open.subList(affordable, open.size()));
            log.accept("plan: " + dropped.size() + " sub-question(s) beyond the budget — recorded as open questions");
            unaffordableFromPlan.addAll(dropped);
            open = new ArrayList<>(open.subList(0, affordable));
        }
        budget.roundCap(budget.unbounded() ? WORKER_TURNS : Math.min(WORKER_TURNS, Math.max(MIN_WORKER_TURNS, (budget.left() - budget.kept()) / Math.max(1, open.size()) - BOUNCE_TURNS)));
        beginRound();   // the pools of patents its readers start from: as they stand now, whenever a reader opens
        synchronized (roundCalls) { roundCalls.clear(); }   // the turn in flight is reckoned from this round's calls (turnInFlightMs)
        // every sub-question gets a reader; the THROTTLE decides how many turns run at once, live (research.workers, the drive's speed). How many
        // readers are OPEN at once is the run's own server's: on a llama.cpp server that says its slots, one fewer than its slots and never
        // fewer than the gate, so each open reader keeps its conversation in a slot of its own; else every reader at once, as before
        Integer slots = serverSlots();
        int k = openReaders(open.size(), slots);
        boolean staggered = k < open.size();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(MAX_SUB, k)));
        int flight = inFlight(k);
        long roundMinutes = (long) WORKER_TIMEOUT_MIN * Math.max(1, (open.size() + flight - 1) / flight);   // the waves the readers' turns go in
        List<Future<String>> futures = new ArrayList<>();
        List<String> out = new ArrayList<>();
        List<RunTrace.Lane> readers = Collections.synchronizedList(new ArrayList<>());   // a reader that opens in another's place sets its own
        budget.expectWorkers(open.size());
        reportsAwaited.set(open.size());   // the write-up's plan counts this round's reports as to come until each is in
        Map<Thread, RunTrace.Lane> ranLast = new ConcurrentHashMap<>();   // on each of the round's threads, the reader that ran there last: the one whose place the next took
        long shareMs = 0;
        if (staggered) {
            readersLeft.set(open.size());
            openAtOnce = k;
            reckonWrapUp(budget);   // the write-up's estimate with this round's closing turns in it, before the readers' time is shared out
            int shareTurns = budget.unbounded() ? 0 : Math.max(0, budget.left() - budget.kept()) / open.size();
            if (shareTurns > 0) budget.readersShare(open.size(), shareTurns);   // each reader's fair share, kept for it until it takes it
            shareMs = budget.readerShareMs(k, open.size());   // each reader's share of the round's time, from its opening
            log.accept("readers: " + k + " of " + open.size() + " open at once, each keeping its place on the model server, which answers " + slots
                    + " call(s) at once; the next opens when one ends" + (shareTurns > 0 ? "; each has " + shareTurns + " of the run's turns kept for it" : "")
                    + (shareMs > 0 ? "; each has " + Math.max(1, Math.round(shareMs / 60_000.0)) + " minute(s) from its opening" : ""));
        }
        long share = shareMs;
        try {
            // each worker's thread works under the run's stop, as the run's own thread does
            // each worker's calls are kept under its own lane: the round and its sub-question, the same in every process of the run
            Map<String, Integer> named = new HashMap<>();
            for (int i = 0; i < open.size(); i++) {
                String sub = open.get(i);
                String base = Checkpoint.laneFor("r" + round + "/", sub);
                int n = named.merge(base, 1, Integer::sum);
                String lane = n == 1 ? base : base + "#" + n;
                // on the trace each reader is a lane of its own, after what the run did before the round, beside the other readers; one that
                // opens in the place of a reader that ended is after that reader's last step too
                String name = "worker:" + round + "." + (i + 1);
                RunTrace.Lane planned = trace == null ? RunTrace.NONE : trace.from(name);
                readers.add(planned);
                int at = i;
                futures.add(pool.submit(Stopping.carried(() -> {
                    workersActive.incrementAndGet();
                    readersOpenMost.accumulateAndGet(readersOpen.incrementAndGet(), Math::max);
                    Thread me = Thread.currentThread();
                    RunTrace.Lane took = ranLast.get(me);
                    RunTrace.Lane reader = took == null || trace == null ? planned : trace.lane(name, RunTrace.union(planned.end(), took.end()));
                    if (reader != planned) readers.set(at, reader);
                    try (var l = Checkpoint.lane(lane); var t = trace == null ? RunTrace.NOTHING : trace.enter(reader)) {
                        budget.readerOpens();
                        budget.readerFor(share);
                        String found = investigate(ask, sub, budget);
                        if (found != null) reportsIn.add(new int[]{found.length(), estTokens(found)});
                        return found;
                    } finally {
                        reportsAwaited.decrementAndGet();
                        budget.readerEnds();
                        budget.readerFor(0);
                        ranLast.put(me, reader);
                        readersOpen.decrementAndGet();
                        if (staggered) readersLeft.decrementAndGet();
                        workersActive.decrementAndGet();
                    }
                })));
            }
            pool.shutdown();
            for (int i = 0; i < futures.size(); i++) {
                try {
                    String found = futures.get(i).get(roundMinutes, TimeUnit.MINUTES);
                    if (found == null) {
                        // the budget was gone before its first turn: an open question, never a summary from memory
                        unaffordableFromPlan.add(open.get(i));
                        log.accept("worker \"" + Acquisitions.compress(open.get(i), 50) + "\": no turns left — recorded as an open question");
                    } else {
                        out.add(found);
                    }
                    workersDone.incrementAndGet(); progress("workers");
                } catch (Exception e) {
                    if (e.getCause() instanceof Stopping.Requested s) throw stopped(s);
                    if (e.getCause() instanceof DriveClient.NotServed n) throw n;   // nobody serves the run's model: no other worker will be answered either
                    if (e.getCause() instanceof Declined d) {
                        // this sub-question only: the others go on, and it is never sent round again in other words
                        declinedSubs.add(open.get(i));
                        declined(d.at("to research the sub-question \"" + Acquisitions.compress(open.get(i), 160) + "\""));
                        workersDone.incrementAndGet(); progress("workers");
                        continue;
                    }
                    workersDone.incrementAndGet(); progress("workers");
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    out.add("SUB-QUESTION: " + open.get(i) + "\nSUMMARY: unavailable (worker "
                            + (e instanceof TimeoutException ? "timed out" : "failed: " + e.getMessage()) + ")");
                    log.accept("worker: " + Acquisitions.compress(open.get(i), 60) + " — " + cause.getClass().getSimpleName() + where(cause));   // the first frames of ours: a StackOverflowError with no frames named nothing, three runs running (2026-10-26)
                }
            }
        } finally {
            pool.shutdownNow();
            // a worker in the middle of its step ends it before the run goes on or ends: what it got is kept, and nothing of the run works on
            // after it (a reply that came back after the stop was lost, because the run had ended and its record was closed under it)
            try { if (!pool.awaitTermination(WORKERS_END_SECONDS, TimeUnit.SECONDS)) log.accept("workers: " + WORKERS_END_SECONDS + " s after the round ended, a worker was still in its step"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            readersLeft.set(0);
            openAtOnce = 0;
            budget.readersShare(0, 0);
        }
        if (trace != null) trace.joined(readers);   // what comes after the round waits for every reader's last step
        return out;
    }

    /** The setting that says how many of a round's readers are open at once; unset or 0: by the run's own server's slots ({@link #openReaders}). */
    public static final String OPEN_READERS = "RESEARCHZOSHO_OPEN_READERS";

    /**
     * How many calls at once the server this run's readers ask says it answers: a llama.cpp server's {@code total_slots}, as the service's
     * own reading of its model servers has it ({@link ModelSlots#current}, asked at most every ten minutes, the reading the workers' gate
     * follows). Null for a hosted model's API, a server that does not say (Ollama, vLLM: their numbers are guesses), a server the service
     * does not run on, or a run with no server address.
     */
    Integer serverSlots() {
        if (driveAddress == null || CiteCheck.hosted(driveAddress)) return null;
        ModelSlots.Plan p = ModelSlots.current().plan(driveAddress);
        return p == null || !p.said() ? null : p.slots();
    }

    /**
     * How many of a round's {@code n} readers are open at once. On a server that says its {@code slots}: the number set
     * ({@link #OPEN_READERS}); else one fewer than the slots (one left for what the run asks outside the readers' turns) and never fewer
     * than the gate ({@link #workersNow}), so as many turns are in flight as before. On any other server, or a hosted model's API: all of
     * them, as before. A reader open runs to its end, and the next opens when one ends.
     */
    int openReaders(int n, Integer slots) {
        if (slots == null) return n;
        int set = Config.getInt(OPEN_READERS, 0);
        if (set > 0) return Math.max(1, Math.min(n, set));
        return Math.max(1, Math.min(n, Math.max(slots - 1, workersNow())));
    }

    /**
     * The run's gate on its own model ({@link DriveClient.RunGate}): what the run asks of that model on its server outside its turns, one
     * call at a time. Only on a server that says its slots; none when the order before is asked for ({@link #OPEN_READERS} at {@link #MAX_SUB},
     * the most readers a round has, or more).
     */
    DriveClient.RunGate sideGate() {
        if (Config.getInt(OPEN_READERS, 0) >= MAX_SUB) return null;
        return serverSlots() == null ? null : new DriveClient.RunGate(driveAddress, drive == null ? "" : drive.model());   // the run's own model there, not another behind the same proxy
    }

    /**
     * A reader's own mark (2026-12-03), at the very start of its system message and of the first tool's description in every request it
     * makes: "[reader r1/3fa2b9c1d0 of J-0042]", the reader's lane and the job's id. A llama.cpp server gives a request the idle slot whose
     * kept prompt shares the longest front with it, and a run's readers all begin with the same ~11,000 tokens: a reader with no slot yet
     * took another reader's, which then took the next one's. Two readers' prompts now differ within their first few dozen tokens (the tool
     * list is rendered before the system text on some templates, after it on others), so a reader goes to a free slot and its next turn
     * finds its own conversation. The mark is the same on every turn of the reader and when a parked job resumes: the lane is the
     * checkpoint's own name for the reader, the same in every process, and the job's id is the job's; a run outside a job is named by its
     * question. Only on a server that says its slots and is not hosted, and not when the order before is asked for ({@link #OPEN_READERS}
     * at {@link #MAX_SUB} or more): null there, and every request is as it was. A hosted provider reuses the shared front across readers
     * and bills it cheaper, which a mark would only cost. The plan, the critic, the writer, the analysis pass and the revision carry none:
     * each runs when the round's readers have ended, and its tools differ from a reader's from the first one, which already sets it apart.
     */
    String readerMark(Ask ask) {
        if (Config.getInt(OPEN_READERS, 0) >= MAX_SUB || serverSlots() == null) return null;
        String lane = Checkpoint.laneNow();
        if (lane == null || lane.isBlank()) return null;
        String job = cp.jobId();
        return "[reader " + lane + " of " + (job == null || job.isBlank() ? "run " + Checkpoint.basisOf(ask == null ? "" : ask.question()).substring(0, 8) : job) + "]";
    }

    /** {@code tools} with {@code mark} at the very start of the first tool's description; as it is when the mark is null. */
    static ArrayNode marked(ArrayNode tools, String mark) {
        if (mark == null || tools == null || tools.isEmpty()) return tools;
        ObjectNode fn = (ObjectNode) tools.get(0).path("function");
        fn.put("description", mark + " " + fn.path("description").asText(""));
        return tools;
    }

    /**
     * The readers' closing turns the write-up waits for, in turns one after another: two for each reader closing, the turn it is in and the
     * one that writes its summary, through {@code lanes} (the workers' wind-down, {@link #windDownNow}).
     * With every reader open ({@code openAtOnce} 0), the readers running now ({@code active}); with {@code openAtOnce} open at a time, as many
     * as are open at once, or the readers left ({@code left}) when fewer, through no more lanes than they are.
     */
    static long closingTurns(int lanes, int openAtOnce, int left, int active) {
        int readers = active;
        if (openAtOnce > 0) { readers = Math.min(openAtOnce, left); lanes = Math.min(lanes, openAtOnce); }
        lanes = Math.max(1, lanes);
        return (2L * readers + lanes - 1) / lanes;
    }

    /** How many readers' turns go at once with {@code k} readers open: the workers' gate's number, or k when fewer are open. */
    int inFlight(int k) { return Math.max(1, Math.min(workersNow(), k)); }

    /** How long a round waits for its workers to end the step they are on, once it is over or stopped; a stopped request ends within a second. */
    static final int WORKERS_END_SECONDS = 15;

    /**
     * One worker: a fresh context, its own tools, notes as it goes. Never throws — the evidence survives.
     * Returns null when the budget was spent before its first turn: a worker with no turn to read anything
     * answered from memory (measured, J-0007: one turn, {@code done} only, a 444-character summary of nothing).
     */
    String investigate(Ask ask, String sub, Budget budget) {
        DriveClient.countInto(usage);   // a worker's thread counts for the run
        // an instrument that takes minutes by itself (the pool of patents, its abstracts, its claims) ends before the round gives the worker up
        Instruments.workerUntil(System.currentTimeMillis() + Math.max(5, WORKER_TIMEOUT_MIN - WORKER_CLOSE_MIN) * 60_000L);
        try (var seat = RunTrace.stage(RunTrace.WORKERS)) { return investigateOnSlot(ask, sub, budget); }
        finally { Instruments.workerUntil(0); DriveClient.stopCounting(); }
    }

    /** The minutes of a worker's time kept back from an instrument that reads by itself, for the worker's own notes and summary. */
    static final int WORKER_CLOSE_MIN = 4;

    // ---- what a turn's tool actions need of one another, for the run's trace ----

    /** One tool action of a turn as the trace wrote it: its line's id, its tool, whether the tool ran, and the page it opened (canonical), if any. */
    record Acted(long id, String name, boolean ran, String page) { }

    /** Tools that save no page and change nothing another tool of the turn reads, beyond their own state: a search's words, a note, a section, a decision. */
    static final Set<String> SAVES_NOTHING = Set.of("web_search", "note", "write_section", "done", Brain.ASK, Brain.PURSUE, Brain.FILE);
    /** Tools that read the shelves, where a page fetched earlier in the same turn is saved and indexed. */
    static final Set<String> SHELF_READERS = Set.of("shelf_search", "read_pages");

    /**
     * What a tool action of a turn needs of the actions before it in the same turn, beside the turn's model call, which every one needs (the
     * model wrote every action's arguments in that one reply, before any of them ran). Decided by reading what each tool does:
     * <ul>
     *   <li>an action that did not run (the deadline's answer, no such tool) and a decision of the brain's own (ask, pursue, file, which only
     *       add to the run's lists): nothing; a call the spin guard bounced read the earlier identical call;</li>
     *   <li>a reader's {@code done}: every action before it (it reads whether the notebook is empty and how many sources were read);
     *       the writer's {@code done} keeps its caveats and reads nothing;</li>
     *   <li>{@code note}: the notes before it (the notebook's count, its limit and its order); {@code write_section}: the sections before it
     *       (their count, and the report's order); {@code web_search}: the searches before it (the steerer's record of what was searched and
     *       which sites came back, and the repeated-query check, which its answer reads);</li>
     *   <li>{@code web_fetch}: a fetch before it of the same page (the tool's own record of pages read); and, when it was served from a
     *       page the run had read, every action before it that may have read a page;</li>
     *   <li>{@code shelf_search} and {@code read_pages}: every action before it that may have saved a page, since a page is saved and
     *       indexed as it is read;</li>
     *   <li>any other tool: every action before it, since what it reads was not traced here.</li>
     * </ul>
     * Not needs, and not marked: the run's own counts and allowances read in turn order (the paid searches' monthly limits, the writer's
     * fetch allowance, a reader's allowance of Firecrawl and archive lookups, the turns), and the addresses given so far, which an
     * address the model wrote can only have come from before this turn.
     */
    static List<Long> actionNeeds(String name, String how, boolean writer, boolean served, String page, List<Acted> before) {
        List<Long> out = new ArrayList<>();
        if ("spin".equals(how)) { for (Acted a : before) if (a.name().equals(name)) out.add(a.id()); return out; }
        if (how != null) return out;
        switch (name) {
            case "done" -> { if (!writer) for (Acted a : before) out.add(a.id()); }
            case "note", "web_search", "write_section" -> { for (Acted a : before) if (a.ran() && a.name().equals(name)) out.add(a.id()); }
            case "web_fetch" -> {
                for (Acted a : before) if (a.ran() && a.name().equals(name) && page != null && page.equals(a.page())) out.add(a.id());
                if (served) for (Acted a : before) if (a.ran() && !SAVES_NOTHING.contains(a.name()) && !out.contains(a.id())) out.add(a.id());
            }
            case "shelf_search", "read_pages" -> { for (Acted a : before) if (a.ran() && !SAVES_NOTHING.contains(a.name()) && !SHELF_READERS.contains(a.name())) out.add(a.id()); }
            default -> { for (Acted a : before) out.add(a.id()); }
        }
        return out;
    }

    /** The ids of a turn's actions but its last, which the next step follows anyway. */
    static long[] idsBefore(List<Acted> acted) {
        long[] out = new long[Math.max(0, acted.size() - 1)];
        for (int i = 0; i < out.length; i++) out[i] = acted.get(i).id();
        return out;
    }

    /** The searches whose results a tool line counts. */
    static final Set<String> COUNTED_SEARCHES = Set.of("web_search", "scholar_search", "record_search", "search");

    /**
     * One tool action on the trace: its line, what it needs of the actions before it in its turn ({@link #actionNeeds}) and whether it ran
     * after the one before it only because the loop is written so ({@code free}), and what it did in numbers: never its text.
     */
    private Acted actionTraced(RunTrace.Step step, List<Acted> before, long call, String name, JsonNode args, String how, boolean ran, boolean served, boolean kept,
                               String place, String observation, boolean writer) {
        try { return actionWritten(step, before, call, name, args, how, ran, served, kept, place, observation, writer); }
        catch (RuntimeException e) { return new Acted(trace.tool(step, null, false), name, false, null); }   // the trace never breaks a run: the line without its marks
    }

    private Acted actionWritten(RunTrace.Step step, List<Acted> before, long call, String name, JsonNode args, String how, boolean ran, boolean served, boolean kept,
                                String place, String observation, boolean writer) {
        String page = null;
        if ("web_fetch".equals(name) || "read_pages".equals(name)) {
            String url = args.path("url").asText("").strip();
            if (!url.isEmpty()) page = Fetch.canonical(url.startsWith("http://") || url.startsWith("https://") ? url : "https://" + url);
        }
        boolean decision = "brain".equals(how);
        List<Long> needs = actionNeeds(name, decision ? "decision" : how, writer, served, page, before);
        ObjectNode did = J.createObjectNode();
        if (how != null && !decision) did.put("not_run", how);
        if (decision) did.put("decision", true);
        did.put("chars", observation == null ? 0 : observation.length());
        if (observation != null && observation.startsWith("ERROR")) did.put("error", true);
        if (served) did.put("served", true);
        if (kept) did.put("kept", true);
        if (ran && COUNTED_SEARCHES.contains(name) && observation != null) {
            String where = switch (name) { case "record_search" -> args.path("source").asText("records"); case "scholar_search" -> "scholar"; case "search" -> place == null ? "web" : place; default -> "web"; };
            try { did.put("results", SearchLog.found(where, observation)); } catch (RuntimeException ignored) { }
        }
        long prev = before.isEmpty() ? call : before.get(before.size() - 1).id();
        boolean free = !before.isEmpty() && !needs.contains(prev);
        List<Long> after = new ArrayList<>();
        if (free && call > 0) after.add(call);
        for (long n : needs) if (n != prev && !after.contains(n)) after.add(n);
        long[] a = new long[after.size()]; for (int i = 0; i < a.length; i++) a[i] = after.get(i);
        long id = trace.tool(step, did, free, a);
        return new Acted(id, name, ran && how == null, page);
    }

    private String investigateOnSlot(Ask ask, String sub, Budget budget) {
        Notebook notebook = new Notebook();
        DoneTool done = new DoneTool("done",
                "Finish this sub-investigation. Pass a short SUMMARY of what the sources established and what "
                + "stayed unknown. Everything you noted is already kept — do not repeat it.");
        Map<String, Tool> byName = new LinkedHashMap<>();
        if (store != null && ask.shelves()) { byName.put("shelf_search", new ShelfSearchTool(store, ask.collections(), held())); if (Holdings.size(store) > 0) byName.put("holdings", new HoldingsTool(store)); }
        // record_search joins a run whose field works from records (or every run, RESEARCHZOSHO_RECORDS=always): its description of a
        // dozen collections is a cost and a distraction on a question about a compiler or a protein
        boolean records = "always".equalsIgnoreCase(RECORDS_MODE) || fields.stream().anyMatch(Profile::wantsRecords);
        Map<String, Tool> places = new LinkedHashMap<>();   // the places of 0.7.0, reached through search alone: the worker's list does not grow by one each
        // a run about prior art: the pool comes from patents, which enumerates a class from the office's own records, so the patent searches that
        // rank (Google Patents, and through SerpApi) and the office's query a model writes leave the table, since a worker with one in reach read
        // its first twenty records and never the class (2026-11-05); the collections by a person's or a firm's name stay
        boolean priorArt = priorArt(ask, sub);
        if (priorArt) aboutPriorArt = true;
        if (ask.web()) for (Tool t : tools.web(sub, runPolicy)) {
            if (Instruments.PLACE_ONLY.contains(t.name())) { places.put(t.name(), t); continue; }
            if (t instanceof RecordSearchTool r) {
                if (!records) continue;
                r = "always".equalsIgnoreCase(RECORDS_MODE) && fields.stream().noneMatch(Profile::wantsRecords) ? r : r.forFields(fieldNames());
                r = r.forYears(RecordSources.lived(sub, fields));   // the years are read by the run's own fields, and only when it is given the tool
                if (priorArt) r = r.without(RANKED_PATENT_SEARCHES);
                if (!r.any()) continue;
                t = r.listen(this::searchedKept).refusals(this::refusedKept).allowance(this::allowanceKept);
            }
            byName.put(t.name(), t);
        }
        if (databases && Databases.any()) { byName.put("db_schema", new DbSchemaTool()); byName.put("db_query", new DbQueryTool(store)); }
        if (store != null) { byName.put("read_pages", new PagesTool(store, held())); byName.put("product_safety", new ProductSafetyTool(store)); byName.put("my_shelf", new MyShelfTool(store)); }
        List<String> repos = store == null ? List.of() : codeSettles(ask, CodeTool.reposIn(store, ask.question()));
        if (!repos.isEmpty()) {
            byName.put("read_code", new CodeTool(store, repos));
            if (CodeZaiku.available() && !Hosted.on(store)) {
                byName.put("repo_map", new CodeZaikuTools.MapTool(store, repos));
                byName.put("repo_impact", new CodeZaikuTools.ImpactTool(store, repos));
            }
        }
        boolean picturesOffered = pictures.offered(ask);
        if (picturesOffered) for (Tool t : pictures.toolsFor(sub)) byName.put(t.name(), t);   // image_search and image_judge (0.7.0): a picture judged yes is kept and is evidence
        byName.put(notebook.name(), notebook);
        byName.put(done.name(), done);
        // a video the person is choosing or remembering: the pool comes from candidates, which enumerates, and the ranked searches, YouTube's own,
        // the web's, the paid engines', leave the table, since a worker with one in reach runs it however the words read (2026-11-05); what opens
        // an address, lists a channel or reads a video stays
        boolean findOne = Fields.goalsForRun(store, ask).stream().anyMatch(g -> g.name().equals("choose")) && YoutubeProfile.findOne(ask.question());
        if (findOne) { for (String n : RANKED_SEARCHES) byName.remove(n); places = Map.of(); }
        List<Instrument> table = Instruments.forRun(store, byName, places, ask, priorArt);   // the grouped names join the old ones in one table
        // the keeper's MCP servers' tools that research may call, with read-only overflow discovery on large frontier models when more tools exist than fit directly
        Set<String> mcp = new HashSet<>();
        if (store != null && ask.web()) for (Instrument i : McpSources.pickWithOverflow(McpSources.instruments(store, mcpFor), ask.question() + " " + untagged(sub), brain.tier(), drive == null ? "" : drive.model())) { table.add(i); mcp.add(i.name()); }
        for (Instrument i : table) byName.putIfAbsent(i.name(), i.asTool());
        Goal goal = goalOf(sub);   // a sub-question a worker chose to pursue carries its goal's rules
        BooleanSupplier exhausted = ask.web() ? tools.exhausted() : () -> false;

        Lanes.Lane lane = laneOf.get(sub);
        if (lane != null) laneRan.add(lane.code());
        String mark = readerMark(ask);   // this reader's own, on a server that keeps each conversation in a slot; null elsewhere
        ArrayNode history = J.createArrayNode();
        history.addObject().put("role", "system").put("content", (mark == null ? "" : mark + " ") + today() + (lane == null ? "" : lane.register()) + workerRegister(ask, byName.containsKey("record_search"), picturesOffered) + codeRule(repos) + fieldRules(Profile::register)
                + "\n\n" + brain.preamble(table) + runGoals(ask, goal) + conventionRules(ask) + (goal == null ? "" : "\n\nTHIS SUB-QUESTION CARRIES THE GOAL " + goal.name() + ": " + goal.words() + (goal.decisionRules().isBlank() ? "" : " " + goal.decisionRules())));
        List<String> seeds = seedsOf.getOrDefault(sub, List.of());
        String seedBlock = seeds.isEmpty() ? "" : "\n\nPAGES NAMED IN THE FIRST ROUND AND NOT YET READ — start with web_fetch on these, and search only for what they do not settle:\n- " + String.join("\n- ", seeds);
        List<String> capturedSeeds = capturedSeedsOf.getOrDefault(sub, List.of());
        String capturedBlock = capturedSeeds.isEmpty() ? "" : "\n\nALREADY CAPTURED IN THIS RUN — these long pages in the library's cache mention terms from this gap; check them with web_fetch (using a specific `find` or `offset`) before running new web searches:\n- " + String.join("\n- ", capturedSeeds);
        history.addObject().put("role", "user").put("content",
                "RESEARCH QUESTION (the whole ask, for context):\n" + ask.question()
                + "\n\nYOUR SUB-QUESTION — research THIS, and only this:\n" + untagged(sub) + seedBlock + capturedBlock
                + "\n\n" + (priorArt && byName.containsKey("patents") ? priorArtStart() : startWith(ask, sub, seeds.isEmpty(), byName.containsKey("record_search"))) + " Note every fact the moment a fetched source shows it.");
        ArrayNode all = marked(toolsArray(byName.values()), mark);
        ArrayNode onlyDone = marked(toolsArray(List.of(done)), mark);
        ArrayNode noteAndDone = marked(toolsArray(List.of(notebook, done)), mark);
        boolean closingNoteOffered = false;
        int cap = budget.roundCap() > 0 ? budget.roundCap() : Math.min(WORKER_TURNS, Math.max(2, budget.perWorkerCap()));
        Map<String, Integer> spins = new HashMap<>();
        LoopGuard loopGuard = new LoopGuard();
        Map<String, Integer> calls = new LinkedHashMap<>();
        boolean finished = false, bounced = false, noteBounced = false, sourcesBounced = false;
        int fetchedHere = 0;
        Set<String> failedUrls = new HashSet<>();
        Set<String> fetchedCanonHere = new HashSet<>();
        int turnsRun = 0;
        int nctx = drive.contextWindow();
        boolean traced = trace != null && trace.on();
        for (int turn = 1; turn <= cap && !finished; turn++) {
            boolean lastByCap = turn == cap;
            boolean lastByBudget = !budget.takeWorker();
            progressTick();
            boolean early = turn >= 3 && exhausted.getAsBoolean();
            boolean deadline = lastByCap || lastByBudget || early;
            if (lastByBudget) {
                if (turn == 1) return null;
                // The shared budget is spent: this turn is a gift so the worker can close honestly.
                if (!budget.grace()) break;
            }
            // A worker cut off with sources read and nothing noted gets ONE closing turn with note beside done — the
            // notes are the evidence table, the references and the cite-check (measured, J-0011: seven of eight
            // workers under a time ceiling closed with zero notes, because the deadline turn offered only done).
            boolean closingNote = deadline && fetchedHere > 0 && notebook.isEmpty() && !closingNoteOffered;
            if (closingNote) { closingNoteOffered = true; if (turn == cap) cap++; }
            if (deadline) {
                history.addObject().put("role", "user").put("content", closingNote
                        ? "Your turns are ending. First call note for each fact you will rely on (claim, source, quote) — several notes in one turn are fine — then call done with your summary."
                        : early
                        ? "The searches stopped surfacing new sources. Call done now with your summary."
                        : "This is your last turn. Call done now with your summary of what the sources established.");
            }
            ArrayNode offeredTools = deadline ? (closingNote ? noteAndDone : onlyDone) : all;
            double activeScale = driveAddress != null ? scaleOf(driveAddress, drive.model()) : tokenScale;
            trimHistory(history, offeredTools, nctx, CLEAR_AT, clearTo(), KEPT_TURNS, activeScale);
            ObjectNode assistant;
            long[] called = CALLED.get();
            called[0] = 0; called[1] = 0;   // this turn's model calls, measured on the run's clock (turnMeasured)
            try {
                turnsRun++;
                try (var step = Declines.step("research this sub-question with the tools, note what the sources show, and finish with a summary: " + Acquisitions.compress(sub, 300), true)) {
                    // a light decision through the brain: the loop's own call around the model, the brain's tools beside the table's except on the deadline turn
                    Brain.Context ctx = new Brain.Context(ask, goal == null ? "" : goal.name(), List.of(), table, budget, List.of(), history);
                    assistant = brain.decide(ctx, Brain.Weight.LIGHT, this::chat, offeredTools, workerOutBudget(history, nctx), deadline ? Set.of() : Brain.BRAIN_TOOLS).assistant();
                }
            } catch (Stopped e) {
                throw e;   // a person stopped the run: out of the worker, out of the round, out of the run
            } catch (Declined e) {
                throw e;   // the model declined this sub-question: said, not nudged and not asked again
            } catch (DriveClient.NotServed e) {
                throw e;   // the router has nobody left to serve the model: the run ends with that sentence, and no turn asks again
            } catch (Exception e) {
                log.accept("worker: drive failed on turn " + turn + " (" + e.getMessage() + ")");
                break;
            }
            if (assistant == null) break;
            long[] measured = called.clone();
            history.add(assistant);
            JsonNode toolCalls = assistant.path("tool_calls");
            if (!toolCalls.isArray() || toolCalls.isEmpty()) {
                history.addObject().put("role", "user").put("content", "Act by calling a tool.");
                turnMeasured(measured, deadline);
                continue;
            }
            // the trace (when on): a line per action, and what each needs of the actions before it in this turn (actionNeeds)
            List<Acted> acted = traced ? new ArrayList<>() : null;
            long turnCall = traced ? trace.lastHere() : 0;
            for (JsonNode call : toolCalls) {
                String name = call.path("function").path("name").asText();
                String id = call.path("id").asText("call_" + turn);
                JsonNode args = parseArgs(call.path("function").path("arguments"));
                RunTrace.Step step = traced ? trace.tool(name) : null;
                String how = null;   // for the trace: why the tool did not run (deadline, unknown, spin), or brain for a decision of the brain's own
                boolean wasServed = false, wasKept = false;
                String observation;
                String place = null;   // the place the table's search looked in
                boolean ran = false;   // the tool itself was called: a bounced call is no search
                Tool t = byName.get(name);
                String loopNudge = null;
                if (deadline && !done.name().equals(name) && !(closingNote && notebook.name().equals(name))) {
                    observation = "Only `done` is available on this turn."; how = "deadline";
                } else if (Brain.BRAIN_TOOLS.contains(name)) {
                    observation = decided(name, args, sub, ask);   // ask, pursue, file: the brain's own
                    how = "brain";
                } else if (t == null) {
                    observation = "ERROR: no tool named " + name + ". Available: " + String.join(", ", byName.keySet()); how = "unknown";
                } else if (!done.name().equals(name) && spins.merge(name + " " + args, 1, Integer::sum) > 1) {
                    observation = "You already ran exactly this call; the result has not changed. Do something different: "
                            + "another query, another source, or note what you have and move on.";
                    how = "spin";
                } else if ((loopNudge = loopGuard.beforeCall(name, args)) != null) {
                    observation = loopNudge;
                    how = "loop";
                } else {
                    calls.merge(name, 1, Integer::sum);
                    ran = true;
                    String served = "web_fetch".equals(name) ? servedFromRun(args) : null;
                    String key = served == null && keepsTool(name) ? cp.toolKey(name, args) : null;
                    Checkpoint.Kept kept = cp.kept(key);   // a resumed run: what this call brought back before, with what it did
                    wasServed = served != null; wasKept = served == null && kept != null;
                    if (served != null) { observation = served; servedFromRun.incrementAndGet(); }
                    else if (kept != null) {
                        observation = kept.observation();
                        if (name.equals("shelf_search") || name.equals("search")) ShelfSearchTool.listedAgain(observation);   // a resumed run reads its shelved files by the locators its kept search listed
                        JsonNode fx = kept.effects() == null ? J.createObjectNode() : kept.effects();
                        for (JsonNode address : fx.path("read")) { fetchedInRun.add(address.asText()); fetchedHere++; readsInRun.incrementAndGet(); }
                        for (JsonNode pool : fx.path("pools")) patentPools.add(pool.asText());
                        if (fx.hasNonNull("need")) filed.add(fx.get("need").asText());
                        if (fx.hasNonNull("place")) place = fx.get("place").asText();
                        againFrom(fx.path("events"));
                    }
                    else try (var off = Checkpoint.lane(null)) {   // what the tool asks a model by itself is the tool's answer, kept with it, not a call of the worker's
                        ArrayNode events = J.createArrayNode(); EFFECTS.set(events);
                        Instruments.step(budget, stopWhen, drive);
                        String unopened = GivenAddresses.unopened(name, args, t.addressArguments(args));   // an address no search, page or tool gave, and not the person's: never opened (2026-11-18)
                        observation = unopened != null ? unopened : carriedOut(t, args);   // an address goes out exactly as it was given
                        // what an instrument read by itself and kept (a patent's claims from the office's full text) is a source read this run, and the pools of patents it worked on are the run's
                        List<String> readByIt = Instruments.readNow();
                        for (String address : readByIt) { fetchedInRun.add(address); fetchedHere++; readsInRun.incrementAndGet(); }
                        List<String> pools = Instruments.poolsNow();
                        patentPools.addAll(pools);
                        if (!readByIt.isEmpty()) observation += "\n\n(Before your next step: note each feature's closest claim — note(claim, source, quote), the quote being the claim's words and the source the link on its line; and note the counts: the office's total, the families enumerated, the abstracts read, the claims read, and what was not read.)";
                        Brain.Needed need = Instruments.needed();   // an instrument stopped on a question for the person: filed with the report
                        String needLine = need == null ? null : "for you to answer: " + need.question() + (need.choices().isEmpty() ? "" : " (" + String.join(" | ", need.choices()) + ")");
                        if (needLine != null) filed.add(needLine);
                        if (name.equals("search")) place = Instruments.searched();
                        if (key != null) {
                            ObjectNode fx = J.createObjectNode();
                            if (!readByIt.isEmpty()) { ArrayNode a = fx.putArray("read"); readByIt.forEach(a::add); }
                            if (!pools.isEmpty()) { ArrayNode a = fx.putArray("pools"); pools.forEach(a::add); }
                            if (needLine != null) fx.put("need", needLine);
                            if (place != null) fx.put("place", place);
                            if (!events.isEmpty()) fx.set("events", events);
                            cp.keep(key, observation, fx);
                        }
                    } catch (Stopping.Requested e) {
                        throw stopped(e);   // a person stopped the run while the tool waited: the run ends here
                    } catch (DriveClient.NotServed e) {
                        throw e;   // a tool asked the model by itself and the router has nobody left to serve it: the run ends with that sentence, as where the reader's own turn meets it
                    } catch (Exception e) {
                        observation = "ERROR: " + name + " failed — " + e.getMessage();
                    } finally { EFFECTS.remove(); }
                    if (stopWhen.getAsBoolean()) throw stopped(new Stopping.Requested());   // a tool that caught the stop itself
                }
                if (observation == null) observation = "";
                if (ran && (name.equals("web_search") || name.equals("scholar_search") || name.equals("record_search"))) logSearch(name, args, observation);
                else if (ran && name.equals("search")) { if (place != null) logPlaceSearch(place, args, observation); }   // the table's search, under the place it looked in
                else if (ran && name.equals(RunPictures.SEARCH)) logPlaceSearch("images", args, observation);   // a picture search is a search of the run, under its own place
                observation = cut(observation);
                if (ran) {
                    String stag = loopGuard.afterCall(name, args, observation);
                    if (!stag.isEmpty()) observation += stag;
                }
                if (lane != null && "web_search".equals(name) && !observation.startsWith("ERROR") && !lane.inLanguage(args.path("query").asText(""))) {
                    observation += lane.wrongLanguageNote();   // evidence, not a gate: the results stand, and the worker is told what they are
                }
                if (done.name().equals(name)) {
                    // An empty summary on top of an empty notebook is a worker that leaves NOTHING (measured
                    // live: two of five workers, their tool call truncated). One bounce, one extra turn.
                    if (done.summary().isBlank() && notebook.isEmpty() && !bounced) {
                        bounced = true; cap++;
                        observation = "done needs the summary: write what the sources established, each fact with its "
                                + "source, and what stayed unknown. Call done again with it.";
                    } else if (notebook.isEmpty() && fetchedHere > 0 && !noteBounced && !deadline) {
                        // Read sources and noted nothing (measured live: five of eight workers) — the notes are what
                        // the evidence table, the references and the cite-check are built from. One bounce, two turns.
                        noteBounced = true; cap += 2;
                        observation = "You read " + fetchedHere + " source(s) and noted nothing. Call note for each fact you will rely on "
                                + "(claim, source URL, quote), then done again.";
                    } else if (!sourcesBounced && !bounced && !deadline && !notebook.isEmpty() && ask.web() && byName.containsKey("web_fetch")
                            && fetchedHere == 0
                            && (calls.getOrDefault("web_search", 0) + calls.getOrDefault("search", 0) + calls.getOrDefault("scholar_search", 0)) > 0) {
                        // Worker answered from search snippets without actually fetching its cited URLs:
                        // give it one cheap follow-up in the same conversation rather than dropping or retrying the lane.
                        List<String> unfetched = unfetchedCitedUrls(notebook.sources(), done.summary(), fetchedCanonHere, failedUrls);
                        if (!unfetched.isEmpty()) {
                            sourcesBounced = true; cap += 2;
                            sourceFollowups.incrementAndGet();
                            List<String> shown = unfetched.size() > 5 ? unfetched.subList(0, 5) : unfetched;
                            observation = "None of the web source URL(s) you cited were actually fetched in this run: "
                                    + String.join(", ", shown)
                                    + ". Call web_fetch on at least one of them to verify your claims against the actual page, "
                                    + "update your notes if needed, then call done again.";
                        } else {
                            finished = true;
                        }
                    } else {
                        finished = true;
                    }
                } else if (("read_pages".equals(name) || "read_code".equals(name) && "read".equals(args.path("op").asText(""))) && !observation.startsWith("ERROR")) {
                    fetchedHere++;   // a shelf document read is a source read: the note discipline and the gate count it
                    readsInRun.incrementAndGet();
                } else if ((mcp.contains(name) || McpSources.MCP_CALL.equals(name)) && observation.startsWith("source: ")) {
                    fetchedHere++;   // what an MCP server answered is a source read: the note discipline counts it, and a claim cited to its locator was read this run
                    String src = observation.substring(8).split(" — |\\n", 2)[0].strip();
                    if (!src.isEmpty()) fetchedInRun.add(src);
                    observation += "\n\n(Before your next step: note each fact this result showed — note(claim, source, quote), with its mcp:// locator or an address it names as the source.)";
                } else if ("web_fetch".equals(name) && observation.startsWith("ERROR")) {
                    String reqUrl = args.path("url").asText("").strip();
                    if (!reqUrl.isEmpty()) failedUrls.add(Fetch.canonical(reqUrl));
                } else if ("web_fetch".equals(name) && !observation.startsWith("ERROR")) {
                    fetchedHere++;
                    String reqUrl = args.path("url").asText("").strip();
                    if (!reqUrl.isEmpty()) fetchedCanonHere.add(Fetch.canonical(reqUrl));
                    String src = observation.startsWith("source: ") ? observation.substring(8).split(" — |\\n", 2)[0].strip() : "";
                    if (!src.isEmpty()) { fetchedInRun.add(src); fetchedCanonHere.add(Fetch.canonical(src)); }
                    observation += "\n\n(Before your next search: note each fact this source showed — note(claim, source, quote). "
                            + "A fact you do not note is lost when your turns run out. To read more of this page, fetch it again "
                            + "with a different `find`.)";
                }
                gave(t, args, observation);
                ObjectNode toolMsg = history.addObject();
                toolMsg.put("role", "tool"); toolMsg.put("tool_call_id", id); toolMsg.put("content", observation);
                if (step != null) acted.add(actionTraced(step, acted, turnCall, name, args, how, ran, wasServed, wasKept, place, observation, false));
            }
            if (acted != null && acted.size() > 1) trace.next(idsBefore(acted));   // the next turn reads every answer of this one, not only the last
            turnMeasured(measured, deadline || finished);   // the turn that wrote the summary is a closing turn: offered only done, or done taken
        }
        loopBreaks.addAndGet(loopGuard.breaks());
        log.accept("worker \"" + Acquisitions.compress(sub, 50) + "\": " + turnsRun + " turn(s), calls " + calls
                + ", " + notebook.size() + " note(s), summary " + done.summary().length() + " chars, "
                + (finished ? "finished" : "cut off"));
        StringBuilder sb = new StringBuilder();
        sb.append("SUB-QUESTION: ").append(sub).append('\n');
        sb.append("SUMMARY: ").append(finished ? done.summary() : "(the worker reached its turn budget before finishing; the evidence below is what it established)").append('\n');
        sb.append("EVIDENCE:\n").append(notebook.isEmpty() ? "(nothing noted)" : notebook.render());
        return sb.toString();
    }

    /**
     * A prior-art worker's first moves, in the goal's order, each a call it can copy: told to start with a web search, a worker searched
     * and never enumerated. A patent named by its number is read with patent_claims straight away.
     */
    static final String PRIOR_ART_START = "Start by finding the classification the invention sits in, a CPC group with its slash: search with {\"where\": \"records\", \"source\": \"epo-classification\", \"query\": \"drinking cup lid\"}, the thing itself in plain words in query, "
            + "or web_search for its CPC classification. Then call patents with the classes, the years and the invention's features; then patent_abstracts and then patent_claims, each with the key the answer before it names. "
            + "A patent the question names by its number is read with patent_claims and its number in publications.";

    /**
     * A prior-art worker's first moves: the chain from the class when the run has no pool yet; else the literal calls that go on from the
     * pool the run already made, since a later worker that enumerated again in its own words for the features would read every abstract twice.
     */
    String priorArtStart() {
        String key = "";
        for (String k : poolsAtRound) key = k;   // the pools as they stood when the round began: a reader opened later in it is told what one opened with it is
        return key.isEmpty() ? PRIOR_ART_START : priorArtGoOn(key);
    }

    static String priorArtGoOn(String key) {
        return "A pool of patents was already enumerated in this run and is kept under the key " + key + ": go on from it, and do not enumerate again. Call patent_abstracts {\"from\": \"" + key + "\", \"page\": 2}, which reads the abstracts not yet read, "
                + "then patent_claims {\"from\": \"" + key + "\", \"page\": 2}, which reads the claims not yet read; then note each feature's closest claim with the link on its line.";
    }

    /** The worker's first move. A sub-question that names record collections starts there, the name alone first: told only "web_search", five workers of eight never opened the records. */
    String startWith(Ask ask, String sub, boolean noSeeds, boolean records) {
        String usual = (store != null && ask.shelves() ? "shelf_search" + (ask.web() ? ", then web_search" : "") : "web_search");
        List<RecordSource> named = records ? RecordSources.named(sub, RecordSources.all()) : List.of();
        if (named.isEmpty()) return (noSeeds ? "Start with " : "Then, if needed, ") + usual + ".";
        return (noSeeds ? "Start with " : "Then ") + "record_search in " + String.join(", ", named.stream().map(RecordSource::id).toList())
                + ": the person's name alone first, as those records would write it. Then " + usual + " for what the records do not settle.";
    }

    /** For a run that works from records: the collections, so the plan can give each sub-question the ones to search. "" for any other run. */
    private String recordsForThePlan(Ask ask) {
        if (!RECORDS || fields.stream().noneMatch(Profile::wantsRecords)) return "";
        // a run about prior art is one chain from the class to the claims: a list of collections to give out, one to a sub-question, split the
        // run that read twenty records of a class into six (2026-11-05), and named the collections that are no longer on its table
        if (priorArt(ask, null)) return "";
        String brief = RecordSources.brief(fieldNames());
        if (brief.isBlank()) return "";
        return "THE COLLECTIONS a worker can search by name (record_search), each by its id:\n" + brief
                + "End each sub-question with the collections to search for it, by id, like: (search: loc-newspapers, internet-archive). A collection goes "
                + "with a sub-question only when its country, its kind of record and its years fit the people in it: French newspapers have nothing on a "
                + "family in Japan and New York, a Rust package index nothing on a Python question. Every collection that does fit is given to at least one sub-question.\n\n";
    }

    /** For a run about a repository the library holds: what the worker is told about read_code; "" for any other run. */
    static String codeRule(List<String> repos) {
        if (repos.isEmpty()) return "";
        String cz = CodeZaiku.available() && !Hosted.any()
                ? " repo_map (module overview, component details, dependency paths, search) and repo_impact (blast radius, co-change couplings, hotspots) query CodeZaiku's $0 architectural map; use them to orient quickly, then verify exact behavior at file and line level with read_code."
                : "";
        return "\n\nTHE CODE: read_code reads the files of " + String.join(", ", repos) + " as they are on disk." + cz + " A README, a design document or an issue says what "
                + "is planned as often as what is built, so settle what the software does from the code: grep for the feature, read the file, and note the claim with "
                + "the file and line numbers read_code showed as its source, written raw/repos/<repository>/<path>:<line>. A claim you found only in a document is "
                + "noted as what that document says.\n\n";
    }

    /**
     * The repositories this run reads the code of (read_code) and settles its answers from: the one a survey's run is about ("About the
     * repository NAME ("), the ones the ask's collections name, or every repository the question names when a field of the run reads code.
     * A question that only uses a repository's name as a word ("how do plants react to light" beside a clone of react) is not offered it.
     */
    List<String> codeSettles(Ask ask, List<String> repos) {
        if (repos.isEmpty() || fields.stream().anyMatch(Profile::readsCode)) return repos;
        String q = ask.question().toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String n : repos) if (q.startsWith("about the repository " + n.toLowerCase(Locale.ROOT) + " (") || ask.collections().stream().anyMatch(c -> c.equalsIgnoreCase(n))) out.add(n);
        return out;
    }

    /** The planner's side of the same rule. */
    private String codeForThePlan(Ask ask) {
        if (store == null || codeSettles(ask, CodeTool.reposIn(store, ask.question())).isEmpty()) return "";
        String cz = CodeZaiku.available() && !Hosted.on(store)
                ? " CodeZaiku's architectural map (repo_map, repo_impact) is also available at $0 for module topology, dependency paths, and coupling checks."
                : "";
        return "The repository's own files can be read (read_code)." + cz + " Write each sub-question about what the software does so that its answer is settled from the code "
                + "and cites the file and line.\n\n";
    }

    private List<String> fieldNames() { return fields.stream().filter(Profile::wantsRecords).map(Profile::name).toList(); }

    /** One kind of rule from every profile this question belongs to, as a block the prompt can take as it is; "" when there is none. */
    /** The date, first in every prompt a run sends: a model dates "current" from its training otherwise (a dossier said "as of mid-2025" on 2026-10-23). */
    static String today() { return "Today is " + LocalDate.now() + ". "; }

    /**
     * The goals the whole run serves, named by its asker or carried by its question's words, with what to check by which instrument, for
     * every worker: the rule that a feature one sees is checked by looking reached only a sub-question the brain chose to pursue, so a run
     * asked to find a remembered video planned and searched without it (2026-11-04). The generic goal adds nothing; a sub-question's own
     * goal is said by its own block.
     */
    private String runGoals(Ask ask, Goal sub) {
        StringBuilder b = new StringBuilder();
        for (Goal g : Fields.goalsForRun(store, ask)) {
            if (g.name().equals("generic") || (sub != null && sub.name().equals(g.name()))) continue;
            if (g.words().isBlank() && g.decisionRules().isBlank()) continue;
            b.append("\n\nTHIS RUN SERVES THE GOAL ").append(g.name()).append(": ").append(g.words()).append(g.decisionRules().isBlank() ? "" : " " + g.decisionRules());
        }
        return b.toString();
    }

    /**
     * The conventions this run's claims carry: those of the fields in the run now, a pursued sub-goal's among them once it joins, and those
     * the question's own words carry. A convention goes with a subject under any goal: a home's report that cites a zoning ordinance writes
     * that claim as law is written.
     */
    List<Convention> runConventions(Ask ask) {
        List<Convention> out = new ArrayList<>();
        for (Profile p : fields) for (Convention c : Conventions.known()) if (c.profiles().contains(p) && !out.contains(c)) out.add(c);
        if (ask != null) for (Convention c : Conventions.forQuestion(ask.question())) if (!out.contains(c)) out.add(c);
        return out;
    }

    /** The shape of the report each of the run's goals asks for, for the writer: the goal defines the report beyond the basis every report has. */
    String goalShapes(Ask ask) {
        StringBuilder b = new StringBuilder();
        for (Goal g : Fields.goalsForRun(store, ask)) if (!g.name().equals("generic") && !g.shape().isBlank()) b.append("\n\nTHE REPORT SERVES THE GOAL ").append(g.name()).append(": ").append(g.shape());
        return b.toString();
    }

    /** The conventions' words for a worker's and the writer's prompt: when each is carried, and how its claims are written. */
    String conventionRules(Ask ask) {
        StringBuilder b = new StringBuilder();
        for (Convention c : runConventions(ask)) b.append("\n\nTHE ").append(c.name().toUpperCase(Locale.ROOT)).append(" CONVENTION. ").append(c.words()).append(" ").append(c.claimRules());
        return b.toString();
    }

    private String fieldRules(Function<Profile, String> kind) {
        StringBuilder b = new StringBuilder();
        for (Profile p : fields) { String r = kind.apply(p); if (r != null && !r.isBlank()) b.append("\n\n").append(p.name().toUpperCase(Locale.ROOT)).append(": ").append(r.strip()); }
        return b.isEmpty() ? "" : b.append("\n\n").toString();
    }

    private String workerRegister(Ask ask, boolean records, boolean pictures) {
        boolean broad = !"depth".equalsIgnoreCase(ask.mode());
        boolean web = ask.web();
        boolean shelves = ask.shelves() && store != null;
        // every section names only the tools this ask offers: a worker told to web_search with the web closed
        // spends turns on a tool it does not have (chat-ui #2531 made this a rule; measured here on shelves-only asks)
        String search = web ? "web_search" : shelves ? "shelf_search" : "read_pages";
        String fetch = web ? "web_fetch" : "read_pages";
        String shelvesText = !shelves ? "" : "THE SHELVES: the library holds the person's own documents"
                + (ask.collections().isEmpty() ? "" : " — the collection(s) " + String.join(", ", ask.collections())) + " — and what earlier research established. "
                + "shelf_search finds them; read_pages reads one in full. " + (web ? "Search the shelves BEFORE the web: what the person shelved outranks what a search engine ranks. " : "The web is closed for this ask: the shelves are the whole corpus. ")
                + "Cite a shelved document by its title and its file:// or raw/ locator.\n\n";
        StringBuilder sb = new StringBuilder();
        sb.append("You are a researcher working for a library. Read-only: you have ").append(shelves ? "shelf_search, " : "").append(web ? "web_search, scholar_search, " + (records ? "record_search, " : "") + "web_fetch, " : "").append(pictures ? "image_search, image_judge, " : "").append("read_pages, note and done.\n\n").append(shelvesText);
        if (pictures) sb.append(RunPictures.register());
        if (web) sb.append("scholar_search finds papers, books and chapters by DOI in Crossref and OpenAlex: the primary literature a web engine ranks low. Use it as well as web_search whenever the question touches a literature (medicine, science, history, law, the humanities), then web_fetch the DOI or landing page to read.\n\n");
        if (web && records) sb.append("record_search searches collections of records one at a time — newspapers, patents, scanned directories and local histories, archive catalogues — by the ids its description lists. What a person, a family or a firm did is in these, and a web engine cannot see inside them. A search there that finds nothing is a result: note it.\n\n");
        sb.append(broad
                ? "SURVEY: run several DIFFERENT " + search + " queries covering the facets and phrasings of your sub-question, then " + fetch
                  + " the most promising sources. Map the landscape — the positions, where sources agree and where they disagree."
                : "DEPTH: one or two precise " + search + " queries, then " + fetch + " and read the BEST sources thoroughly"
                  + (web ? ", following the sources they cite when it matters" : "") + ". Concrete, verified detail.");
        if (web) {
            sb.append("\n\nWhen the sub-question asks the SAME facts about MANY items, first look for ONE page that lists them "
                    + "all (search \"list of …\" or \"comparison of …\"); only if none exists, work through the items one "
                    + "query each — a query naming several items at once matches nothing useful. ");
        } else {
            sb.append("\n\n");
        }
        sb.append("After TWO failed tries on one fact, note it as not found and move on.\n\n");
        sb.append("When the question names a language, region or literature, write SOME of your queries IN that language — "
                + "English queries surface the English literature only.\n\n");
        sb.append("NOTE AS YOU GO: the moment a fetched source shows a fact, call note with the claim, the source's URL "
                + "or citation, and a short quote — BEFORE the next search. Your notes are the record; a fact you do not "
                + "note is lost when your turns run out. For texts, translations and editions, record WHICH edition or "
                + "translation the source is (translator, publisher, year) — a claim about a text without its edition "
                + "is half a claim. For a paper, a preprint, a dataset or software, record the VERSION the same way (arXiv vN, "
                + "the dataset release, the software version, the DOI) — a result without its version is half a result. "
                + "When sources conflict, note both sides as separate notes and say they conflict. "
                + "Base every claim on a source you actually fetched; nothing from memory.\n\n");
        if (web) {
            sb.append("READING: a search result carries its source tier in brackets — [scholarly] [primary] [reference] before [blog] "
                    + "[forum] [web]. web_fetch shows an excerpt; read_pages reads a fetched source page by page when the answer is "
                    + "inside a long document.\n\n");
            sb.append("SOURCES: prefer the primary and scholarly ones — the paper, the edition, the archive, the institution — "
                    + "over encyclopedias, forums and aggregators; when only a weak source supports a claim, say so in the "
                    + "note. A paywalled paper often has an open version (arXiv, a repository, the author's page): look once. ");
        } else {
            sb.append("READING: read_pages reads a shelved document page by page; read the pages that bear on your sub-question "
                    + "rather than the first page only.\n\n");
            sb.append("SOURCES: when only one shelved document supports a claim, say so in the note. ");
        }
        if (web) sb.append("web_fetch returns an EXCERPT centred on `find`; to read a long source properly, fetch it again with a "
                + "different `find` for each thing you need from it.\n\n");
        else sb.append("\n\n");
        sb.append("Finish with done and a summary of what the sources established and what remained unknown.");
        return sb.toString();
    }

    /** What the person asked for beyond the question — a table, a language, a length, an order — carried to the writer; "" when nothing. */
    private volatile String askedFormat = "";

    /** The person's own words for a run the chat's model filed, which give the run its addresses; null when the question is the person's. */
    private volatile String personWords = null;
    public Researcher personWords(String words) { this.personWords = words; return this; }

    /**
     * The person's own words give their addresses to the run: the question, when they wrote it; for a run the chat's model filed, the words
     * of the person's turn it was filed in, never the model's question (round F: a bare address in it was opened). Whatever else the
     * question holds is text the library stored, which a model may have written: an earlier report's answer handed to a run that asks
     * what is new since, an open question a run left and a later run researches. That text gives only the addresses the library holds a
     * saved copy of ({@link GivenAddresses#recorded}; 0.8.1: a run asked what is new since a report opened the address that report's
     * model had written into its answer, and so did a run of a question a run had left open).
     */
    void seedAddresses(Ask ask) {
        GivenAddresses.personSaid(personWords != null ? personWords : ask.question());
        GivenAddresses.recorded(store, ask.question(), Set.of());
    }

    /**
     * What a tool's answer gives the run to open next, said where the answer is known (a kept answer of a resumed run among them): an
     * answer from outside the library gives the addresses in it, an answer from the shelves only the ones the library holds a saved copy
     * of, and neither the addresses of its own call ({@link GivenAddresses#gave}).
     */
    private void gave(Tool t, JsonNode args, String observation) {
        if (t == null || observation == null || observation.isEmpty()) return;
        GivenAddresses.gave(t.fromOutside(args), store, observation, GivenAddresses.Own.of(args));
    }

    /**
     * A model's call carried out: each address argument as it was given, and every request the tool makes for it checked as it leaves
     * ({@link Outbound}): a host the call's own words name is asked only for an address that was given.
     */
    private String carriedOut(Tool t, JsonNode args) throws Exception {
        Outbound.Call call = Outbound.call(t.name(), args);
        try { return t.execute(GivenAddresses.asGiven(args, t.addressArguments(args))); }
        finally {
            call.close();
            // a request the guard did not send is written into the run's trace, so that a wrong refusal can be found from a person's report
            for (Outbound.Refusal r : call.refusals()) { ObjectNode d = J.createObjectNode(); d.put("tool", r.tool()); d.put("host", r.host()); d.put("rule", r.rule()); event(REQUEST_REFUSED, d); }
        }
    }
    /** The trace event of a request the guard refused during a tool call: {tool, host, rule}. */
    public static final String REQUEST_REFUSED = "request_refused";
    static final Pattern LANGUAGE_ASKED = Pattern.compile("(?i)(japanese|english|german|french|spanish|chinese|korean|italian|portuguese|russian|日本語|英語|中文|한국어|deutsch|français|español|português|italiano|русский)");

    /** The line of the writer's brief that names the language the report is written in: the library's setting, unless the question asked for a language itself; "" when neither. */
    static String languageLine(String askedFormat) {
        String lang = Translate.libraryLanguage();
        if (lang.isEmpty() || LANGUAGE_ASKED.matcher(askedFormat == null ? "" : askedFormat).find()) return "";
        return "THE LANGUAGE OF THE REPORT: write every section, heading and sentence in " + lang + ", whatever language the question and the evidence are in; a source's own words, quoted, stay as they stand.\n\n";
    }

    /** The language the writer was told to write in, as a code: the question's own ask first, else the library's setting; "" when neither decided it, and the report is read off its letters. */
    static String languageDecided(String askedFormat) {
        Matcher m = LANGUAGE_ASKED.matcher(askedFormat == null ? "" : askedFormat);
        if (m.find()) return Translate.code(m.group(1));
        String lang = Translate.libraryLanguage();
        return lang.isEmpty() ? "" : Translate.code(lang);
    }
    static final Pattern FORMAT_HINT = Pattern.compile("(?i)\\b(table|tabular|bullet|list|timeline|by year|per year|chronolog|in (japanese|english|german|french|spanish|chinese|korean|italian|portuguese)|under \\d+ words|at most \\d+ words|one page|two pages|short|brief|summary|compare|comparison|side by side|ranked|rank)\\b");
    String formatAsked(Ask ask, Budget budget) {
        if (!FORMAT_HINT.matcher(ask.question()).find() || !budget.take()) return "";
        try {
            ArrayNode msgs = J.createArrayNode();
            msgs.addObject().put("role", "user").put("content",
                    "Split this research request into the TASK (what to find out) and the FORMAT the person asked the answer to take "
                    + "(a table, a list, a language, a length, an order, a comparison). Copy the format words as written; say none when the request names none.\n\nREQUEST:\n"
                    + ask.question() + "\n\nAnswer with JSON only: {\"task\": \"…\", \"format\": \"…|none\"}");
            String raw;
            try (var step = Declines.step("say what format a research request asks its answer to take, as JSON: " + Acquisitions.compress(ask.question(), 300))) { raw = decide(judge, msgs, 300, "format"); }
            int a = raw.indexOf('{'), b = raw.lastIndexOf('}');
            if (a < 0 || b <= a) return "";
            String f = J.readTree(raw.substring(a, b + 1)).path("format").asText("").strip();
            return f.equalsIgnoreCase("none") || f.length() > 300 ? "" : f;
        } catch (Declined d) { throw d; }   // part of the plan: a decline here ends the run as declined
        catch (Exception e) { return ""; }
    }

    // ---- 3. critic ----

    List<String> critic(Ask ask, List<String> evidence, Budget budget) {
        List<String> missing = new ArrayList<>();
        // the lanes first, mechanically: a lane whose language no note came from goes round again, once
        Map<String, Integer> read = Lanes.languagesRead(String.join("\n", evidence));
        for (Lanes.Lane lane : lanes) {
            if (declinedSubs.stream().anyMatch(s -> laneOf.get(s) == lane)) continue;   // the model declined the lane: it is not sent round again
            if (read.getOrDefault(lane.code(), 0) > 0 || !laneRetried.add(lane.code())) continue;
            String again = lane.subQuestion(ask.question()) + " The first round read no " + lane.name() + "-language source at all; use the seed queries as they are, and read the " + lane.name() + " pages.";
            missing.add(again); laneOf.put(again, lane);
            log.accept("critic: no " + lane.name() + "-language source read (" + Lanes.describe(read) + ") → the lane goes round again");
        }
        // the numbers first, computed from the notes — not the model's impression of them (SearchClaw's stop hooks, deer-flow's
        // acceptance checks): a sub-question that noted no source at all goes round again without asking
        CoverageNumbers cn = coverageNumbers(evidence);
        for (String empty : cn.emptySubQuestions()) {
            if (laneRetried.add("empty:" + empty) && missing.size() < 4) {
                missing.add(empty + " The first round noted no source for this; search differently (other words, another language, a primary source) and read the pages.");
                log.accept("critic: no source noted for \"" + Acquisitions.compress(empty, 60) + "\" → goes round again");
            }
        }
        if (!budget.take()) return missing;
        try {
            ArrayNode msgs = J.createArrayNode();
            msgs.addObject().put("role", "user").put("content",
                    "You are reviewing research COVERAGE for a library, not writing the answer.\n\nTHE ASK:\n"
                    + ask.question() + "\n\nCOVERAGE NUMBERS (computed from the notes, not an impression):\n" + cn.lines() + recordKindsLine()
                    + declinedForThePrompt("SUB-QUESTIONS THE MODEL DECLINED (they stay as they are; name gaps only among the others)")
                    + "\nEVIDENCE SO FAR:\n" + fitted("critic", evidence)
                    + "\n\nIs this enough to answer the ask COMPLETELY, with sources, within its stated scope, from every "
                    + "perspective the sub-questions name? The default is sufficient: name a gap only when it is specific, critical to "
                    + "the ask, and easy to state as one further search; never a gap that leads away from the ask, never a sub-question "
                    + "already on the list above. " + fieldRules(Profile::criticRules) + "Answer with JSON only: {\"sufficient\": true} or {\"sufficient\": false, "
                    + "\"missing\": [{\"question\": \"<self-contained sub-question>\", \"type\": \"critical|contextual|detail|extension\", "
                    + "\"central\": true|false}, ...]} (at most 4; only gaps a further search could fill).");
            String raw;
            try (var step = Declines.step("check whether the research so far covers the question, and name the gaps, as JSON: " + Acquisitions.compress(ask.question(), 300))) { raw = decide(judge, msgs, 900, "critic"); }
            int a = raw.indexOf('{'), b = raw.lastIndexOf('}');
            if (a < 0 || b <= a) return missing;
            JsonNode v = J.readTree(raw.substring(a, b + 1));
            if (!v.path("sufficient").asBoolean(true)) {
                // ranked: genuinely new gaps ahead of rewordings of already-supported questions, then critical & central first
                List<String> supported = supportedQuestions(evidence);
                List<JsonNode> gaps = new ArrayList<>();
                for (JsonNode q : v.path("missing")) if (q.isObject() ? !q.path("question").asText("").isBlank() : q.isTextual() && !q.asText().isBlank()) gaps.add(q);
                gaps.sort(Comparator.comparingInt((JsonNode q) -> isRewording(q.isObject() ? q.path("question").asText() : q.asText(), supported) ? 1 : 0)
                        .thenComparingInt(Researcher::gapPriority));
                for (JsonNode q : gaps) {
                    String text = (q.isObject() ? q.path("question").asText() : q.asText()).strip();
                    if (isExactDuplicateGap(text, supported)) {
                        log.accept("critic: \"" + Acquisitions.compress(text, 60) + "\" repeats an already-supported sub-question — skipped");
                        continue;
                    }
                    if (declinedSubs.stream().anyMatch(d -> d.equalsIgnoreCase(text) || Frontier.jaccard(Frontier.terms(d), Frontier.terms(text)) >= SAME_WORDS)) {
                        log.accept("critic: \"" + Acquisitions.compress(text, 60) + "\" asks what the model declined — not sent round");
                        continue;   // a declined sub-question is not proposed back, in its own words or mostly the same ones
                    }
                    String same = sameAsDeclined(text);
                    if (same != null) {
                        log.accept("critic: \"" + Acquisitions.compress(text, 60) + "\" asks for the same thing as the declined \"" + Acquisitions.compress(same, 60) + "\" — not sent round");
                        continue;   // in other words altogether: the typed judge was sure it asks the same thing
                    }
                    if (missing.size() < 5 && missing.stream().noneMatch(m -> m.equalsIgnoreCase(text))) missing.add(text);
                }
            }
        } catch (Declined d) {
            declined(d.at("to check whether the research covers the question"));
            log.accept("critic: declined by the model — stopping rounds");
        } catch (Stopping.Requested stop) {
            throw stopped(stop);
        } catch (Exception e) {
            log.accept("critic: unparseable — stopping rounds");
        }
        return missing;
    }

    /**
     * The declined sub-question that {@code gap} asks for the same thing as, in other words, by the typed judge of the judge seat (or the
     * workers'); null when none, or when no typed judge can run. Asked only when the run has declined sub-questions.
     */
    private String sameAsDeclined(String gap) {
        if (declinedSubs.isEmpty()) return null;
        DeclineJudge dj = judge.declineJudge() != null ? judge.declineJudge() : drive.declineJudge();
        if (dj == null) return null;
        for (String d : declinedSubs) if (dj.sameAsk(d, gap)) return d;
        return null;
    }

    /** The declined sub-questions as a block for a prompt, under {@code heading}; "" when none was declined. */
    private String declinedForThePrompt(String heading) {
        if (declinedSubs.isEmpty()) return "";
        StringBuilder b = new StringBuilder(heading).append(":\n");
        for (String s : declinedSubs) b.append("- ").append(Acquisitions.compress(s, 200)).append('\n');
        return b.append('\n').toString();
    }

    /** Sub-questions in {@code evidence} that recorded at least one sourced note (rewordings of these rank behind genuinely new gaps). */
    static List<String> supportedQuestions(List<String> evidence) {
        List<String> out = new ArrayList<>();
        if (evidence == null) return out;
        for (String piece : evidence) {
            if (piece == null || !piece.startsWith("SUB-QUESTION: ")) continue;
            if (!piece.contains("— source: ")) continue;
            int nl = piece.indexOf('\n');
            String q = (nl > 0 ? piece.substring("SUB-QUESTION: ".length(), nl) : piece.substring("SUB-QUESTION: ".length())).strip();
            if (!q.isEmpty()) out.add(untagged(q));
        }
        return out;
    }

    /**
     * Whether {@code question} appears to reword one of {@code others}: compares shared content terms
     * against the shorter question (threshold 60% when the shorter has at least 5 content terms).
     * Used to order genuinely new gaps ahead of rewordings without blindly discarding questions that
     * change only a country or date.
     */
    static boolean isRewording(String question, Iterable<String> others) {
        if (question == null || others == null) return false;
        Set<String> words = Frontier.terms(question);
        if (words.size() < 5) return false;
        for (String other : others) {
            Set<String> ow = Frontier.terms(other);
            int shorter = Math.min(words.size(), ow.size());
            if (shorter < 5) continue;
            int shared = 0;
            for (String w : words) if (ow.contains(w)) shared++;
            if (shared >= 0.6 * shorter) return true;
        }
        return false;
    }

    /** Whether {@code question} is virtually identical (>= 85% overlap and same numbers) to an already-supported sub-question. */
    static boolean isExactDuplicateGap(String question, Iterable<String> supported) {
        if (question == null || supported == null) return false;
        Set<String> words = Frontier.terms(question);
        if (words.size() < 4) return false;
        List<String> qNums = CiteCheck.numbers(question);
        for (String other : supported) {
            if (question.equalsIgnoreCase(other)) return true;
            Set<String> ow = Frontier.terms(other);
            if (Frontier.jaccard(words, ow) >= 0.85 && qNums.equals(CiteCheck.numbers(other))) return true;
        }
        return false;
    }

    /**
     * Already-captured long pages from this run whose stored full text matches a round-2 gap's content words:
     * lets the round-2 worker check unseen/displaced slices in {@code raw/} before hitting web search again.
     */
    List<String> capturedSeedsFor(String sub) {
        if (store == null || sub == null || sub.isBlank()) return List.of();
        Set<String> terms = new HashSet<>();
        for (String w : Frontier.terms(sub)) if (w.length() >= 4) terms.add(w);
        if (terms.size() < 2) return List.of();
        List<String> urls;
        synchronized (fetchedInRun) { urls = new ArrayList<>(fetchedInRun); }
        Map<String, Integer> scored = new LinkedHashMap<>();
        int checked = 0;
        for (String u : urls) {
            if (!u.startsWith("http://") && !u.startsWith("https://")) continue;
            if (++checked > 40) break;
            try {
                Path rp = RawCapture.find(store, u);
                if (rp == null) continue;
                String[] r = RawCapture.read(rp);
                String body = r[2] == null ? "" : r[2];
                if (body.length() <= PAGE_CHARS) continue; // short pages were already shown in full
                String lower = body.toLowerCase(Locale.ROOT);
                int hits = 0;
                for (String t : terms) if (lower.contains(t)) hits++;
                if (hits >= 2) scored.put(u, hits);
            } catch (Exception ignored) { }
        }
        List<String> out = new ArrayList<>(scored.keySet());
        out.sort((a, b) -> Integer.compare(scored.get(b), scored.get(a)));
        return out.size() > 3 ? new ArrayList<>(out.subList(0, 3)) : out;
    }

    /** 1 = critical and central … 4 = an extension off to the side; a bare string is 2. */
    static int gapPriority(JsonNode q) {
        if (!q.isObject()) return 2;
        String type = q.path("type").asText("contextual").toLowerCase(Locale.ROOT);
        boolean central = q.path("central").asBoolean(true);
        int base = switch (type) { case "critical" -> 1; case "contextual" -> 2; case "detail" -> 3; default -> 4; };
        return central ? base : Math.min(4, base + 1);
    }

    /** What the notes hold, counted: per sub-question its notes and distinct sources; overall distinct sources and hosts; the sub-questions with none. */
    record CoverageNumbers(int subQuestions, int notes, int sources, int hosts, List<String> emptySubQuestions, String lines) { }

    static CoverageNumbers coverageNumbers(List<String> evidence) {
        StringBuilder b = new StringBuilder();
        Set<String> allSources = new LinkedHashSet<>(), hosts = new LinkedHashSet<>();
        List<String> empty = new ArrayList<>();
        int notes = 0, i = 0;
        for (String piece : evidence) {
            i++;
            String head = piece.startsWith("SUB-QUESTION: ") ? piece.substring(14, piece.indexOf('\n') < 0 ? piece.length() : piece.indexOf('\n')).strip() : "(unnamed)";
            Set<String> srcs = new LinkedHashSet<>();
            Matcher m = Pattern.compile("— source: (\\S+)").matcher(piece);
            int n = 0;
            while (m.find()) { n++; String src = m.group(1).replaceAll("[)\\].,;]+$", ""); srcs.add(src); String h = CiteCheck.hostOf(src); if (h != null) hosts.add(h); }
            notes += n; allSources.addAll(srcs);
            if (n == 0) empty.add(head);
            b.append("- #").append(i).append(" ").append(Acquisitions.compress(head, 100)).append(": ").append(n).append(" note(s), ").append(srcs.size()).append(" source(s)\n");
        }
        b.append("- overall: ").append(notes).append(" notes, ").append(allSources.size()).append(" distinct sources on ").append(hosts.size()).append(" host(s)")
         .append(empty.isEmpty() ? "" : "; " + empty.size() + " sub-question(s) noted NO source").append('\n');
        return new CoverageNumbers(evidence.size(), notes, allSources.size(), hosts.size(), empty, b.toString());
    }

    // ---- 4. synthesis ----

    /**
     * What the synthesis left. {@code topic}: what the check of the answer against the question said; null when nobody asked (a write-up
     * assembled by hand). {@code setAside}: the write-up did not answer the question, so none of it is in {@code sections}, which hold
     * the workers' findings under the library's own heading instead. {@code retried}: a second write-up was written. {@code conversations}:
     * how many conversations of the writer wrote the report, 1 for a write-up in one conversation; a write-up in parts counts each part
     * that wrote a section and its closing ({@link #inParts}), and its revision has a turn for each ({@link #revise}).
     */
    record Synthesis(boolean done, List<String> sections, TopicCheck.Verdict topic, boolean setAside, boolean retried, int conversations) {
        Synthesis(boolean done, List<String> sections) { this(done, sections, null, false, false, 1); }
        String text() { return String.join("\n\n", sections); }
    }

    /**
     * One writing of the report: its sections, whether the writer finished by its own hand, its closing caveats, whether it is the one
     * prose answer written when no section was, and the pages the writer fetched that no reader of this run had read.
     */
    private record Draft(List<String> sections, boolean finished, String caveats, boolean fallback, List<String> fetched, int conversations) {
        Draft(List<String> sections, boolean finished, String caveats, boolean fallback, List<String> fetched) { this(sections, finished, caveats, fallback, fetched, 1); }
    }

    /**
     * How many pages the write-up of a run may fetch that no reader of the run has read (RESEARCHZOSHO_WRITEUP_FETCHES, 6 unless set, 0 for
     * none): the writer is told to fetch only to verify something doubtful, and a write-up once fetched nineteen pages on another subject
     * before it wrote a word (2026-11-05). A page a reader already read is served from the run's own copy and is not counted.
     */
    static int writerFetches() { return Math.max(0, Config.getInt("RESEARCHZOSHO_WRITEUP_FETCHES", 6)); }

    /** What web_fetch answers the writer once its allowance is used. */
    static String allowanceUsed(int allowance) {
        return "The write-up's allowance of " + allowance + (allowance == 1 ? " page fetch" : " page fetches") + " is used. The evidence in hand is what the report is written from: "
                + "go on with write_section, and say in the report what stayed unverified.";
    }

    /** The heading and the first sentence of a report whose write-up did not answer the question. */
    /** The heading under which the pages a write-up named but nobody read are listed, apart from the references, and its first sentence. */
    static final String NAMED_NOT_READ = "### Named by the write-up, not read";
    static final String NAMED_NOT_READ_SENTENCE = "The write-up names these pages. No worker read them this run and the library holds no copy of them, so they are not sources of this report; a sentence that rests on one is marked in the text.";
    static final String SET_ASIDE_HEADING = "What the workers found";
    static final String SET_ASIDE_SENTENCE = "The write-up did not answer the question, so this report is the workers' findings as they stand.";

    /**
     * The write-up of the run, checked against the question, and written once more when it did not answer it and the ceilings have room.
     * The workers' reports that fit the writer's room whole are written from in one conversation; reports that do not fit are written
     * from in parts ({@link Parts}), each part from a group of them read whole, and closed in one conversation ({@link #inParts}). Beside this
     * run's reports ({@code ownPieces}) stand those of the earlier runs on its question, where they are read whole ({@link #withEarlier}). The
     * run's notes ({@code runNotes}) say how a write-up in parts went, and what of the earlier research was read.
     */
    private Synthesis synthesize(Ask ask, String known, List<String> ownPieces, Budget budget, List<String> runNotes) {
        ReportOptions asked = options().under(askedFormat);   // the question's own format words win over an option of their kind
        written = asked;
        if (!asked.isEmpty()) log.accept("report options: " + asked.described());
        List<String> pieces = withEarlier(ownPieces, asked, budget, runNotes);   // the earlier runs' reports on this question beside this run's, where they are read whole
        Parts parts = writeUpInParts() ? Parts.of(pieces, drive.contextWindow()) : null;
        if (parts != null && !parts.needed()) parts = null;   // the reports fit the room whole, or make one group: the one conversation, as before
        if (parts != null && shapedWhole(asked, askedFormat)) {
            // a length or a shape asked of the whole report (a short report, a reading list, an outline) is the shape of its body, which the parts
            // would write at the evidence's own length: the report is written in the one conversation, as asked
            log.accept("write-up: the workers' reports do not fit the writer's room whole, but the report was asked for a length or a shape of its own, so it is written in one conversation from the reports cut to fit, as before");
            parts = null;
        }
        String notes = parts != null ? "" : coverage(pieces) + "\n" + fitted("synthesis", pieces);
        String joined = String.join("\n\n", pieces);
        String sourceList = sourcesForWriter(joined);
        long t0 = System.currentTimeMillis();
        Draft draft = parts != null ? inParts(ask, known, pieces, parts, sourceList, asked, budget, joined, "writer", runNotes)
                : writeUp(ask, known, notes, sourceList, asked, budget, joined, "writer");
        // the write-up against the question, before anything is built on it: the analysis layer, the checks, the filing and the claims read
        // out of it all take the question and carry on with what the write-up says
        TopicCheck.Verdict topic = onTopic(ask, draft, budget, 1);
        boolean retried = false;
        if (topic.no()) {
            setAside(draft, topic, 1);
            if (budget.roomForAnotherWriteUp(System.currentTimeMillis() - t0)) {
                log.accept("write-up: it did not answer the question; the run's time has room for one more, so the report is written once more from the evidence, and nothing of the first write-up is shown to the second");
                retried = true;
                draft = parts != null ? inParts(ask, known, pieces, parts, sourceList, asked, budget, joined, "writer:2", runNotes)
                        : writeUp(ask, known, notes, sourceList, asked, budget, joined, "writer:2");
                topic = onTopic(ask, draft, budget, 2);
                if (topic.no()) { setAside(draft, topic, 2); draft = null; }
            } else {
                log.accept("write-up: it did not answer the question, and the run's time has no room for a second write-up");
                draft = null;
            }
        }
        if (draft == null) {
            log.accept("write-up: set aside; the report is the workers' findings as they stand, and no analysis is written on the write-up");
            earlierGiven = List.of(); earlierRead = List.of();   // the report is this run's workers' findings: nothing of the earlier runs' stands in it
            return new Synthesis(true, List.of(workersReport(ownPieces, topic, retried)), topic, true, retried, 1);
        }
        List<String> sections = new ArrayList<>(draft.sections());
        // the analysis layer, when the writer stopped before it: one more pass with the facts in hand (a writer gave up on a tool error at "Judgments" and wrote the facts alone, 2026-10-25)
        List<String> missing = new ArrayList<>();
        if (!draft.fallback() && wantsAnalysisLayer() && !sections.isEmpty()) for (String name : Analysis.SECTIONS) if (sections.stream().noneMatch(s -> s.startsWith("## " + name + "\n") || s.equals("## " + name))) missing.add(name);
        if (!missing.isEmpty() && missing.size() < Analysis.SECTIONS.length + 1) {
            try (var lane = then("analysis"); var seat = RunTrace.stage(RunTrace.ANALYSIS)) { sections.addAll(analysisPass(ask, sections, sourceList, budget, missing)); }
            catch (Stopped | Declined | DriveClient.NotServed e) { throw e; }
            catch (Exception e) { log.accept("analysis pass: drive failed (" + e.getMessage() + ")"); }
        }
        if (draft.finished() && !draft.caveats().isBlank()) sections.add("## Caveats\n\n" + draft.caveats());
        return new Synthesis(draft.finished(), sections, topic, false, retried, draft.conversations());
    }

    /**
     * The check of a write-up against the question, on the judge's seat: one turn of the ask's, given the question, the sub-questions the
     * run researched and the first section of the answer. With no turn left, or no answer from the judge, the write-up is unchecked and
     * said so; the review asks again before it reads any claim out of the report.
     */
    private TopicCheck.Verdict onTopic(Ask ask, Draft draft, Budget budget, int attempt) {
        String first = draft.sections().isEmpty() ? draft.caveats() : TopicCheck.firstSection(draft.sections());
        TopicCheck.Verdict v;
        if (first.isBlank()) v = TopicCheck.Verdict.unchecked("the write-up wrote nothing to compare with the question");
        else if (!budget.take()) v = TopicCheck.Verdict.unchecked("no turn was left for it within the ask's ceiling");
        else {
            List<String> subs = subsAsked.stream().filter(q -> !declinedSubs.contains(q)).map(Researcher::untagged).distinct().toList();
            try (var lane = then(attempt == 1 ? "topic-check" : "topic-check:" + attempt)) { v = TopicCheck.ask((m, n) -> decide(judge, m, n, "topic-check"), ask.question(), subs, first); }
            catch (Declined d) { declined(d.at("to check the report against its question")); v = TopicCheck.Verdict.unchecked("the model declined to check it (see Declined)"); }
            catch (Stopping.Requested stop) { throw stopped(stop); }
        }
        log.accept("topic check: " + (v.checked() ? "is the answer about the question? " + v.word() : "not made") + (v.line().isEmpty() ? "" : " — " + v.line()));
        ObjectNode o = J.createObjectNode(); o.put("attempt", attempt); o.put("verdict", v.word()); o.put("line", v.line()); o.put("answer_chars", first.length());
        event("topic_check", o);
        return v;
    }

    /**
     * A write-up that did not answer the question is set aside: nothing of it reaches the report, the analysis, the checks or the claims.
     * Its text is kept apart for the keeper and goes on the run's trace, so the case can be read back and the check itself checked,
     * and the pages it fetched stop counting as sources of the run.
     */
    private void setAside(Draft draft, TopicCheck.Verdict topic, int attempt) {
        String text = String.join("\n\n", draft.sections());
        asideTexts.add("The check said: " + topic.word() + (topic.line().isEmpty() ? "" : ". " + topic.line()) + "\n\n" + text);
        synchronized (fetchedInRun) { fetchedInRun.removeAll(draft.fetched()); }
        ObjectNode o = J.createObjectNode();
        o.put("attempt", attempt); o.put("verdict", topic.word()); o.put("line", topic.line()); o.put("sections", draft.sections().size()); o.put("chars", text.length());
        o.put("text", text.length() > SET_ASIDE_KEPT ? text.substring(0, SET_ASIDE_KEPT) : text);
        ArrayNode f = o.putArray("fetched"); for (String u : draft.fetched()) f.add(u);
        event("writeup_set_aside", o);
        log.accept("write-up " + attempt + ": set aside, " + draft.sections().size() + " section(s), " + text.length() + " chars" + (draft.fetched().isEmpty() ? "" : "; the " + draft.fetched().size() + " page(s) it fetched are not sources of this run"));
    }

    /** How much of a set-aside write-up the trace keeps. */
    static final int SET_ASIDE_KEPT = 20_000;

    /**
     * The report of a run whose write-up was set aside, written by the library: the plain sentence, what the check said, and each
     * worker's own summary under its sub-question. The notes behind the summaries are the report's Evidence table.
     */
    static String workersReport(List<String> pieces, TopicCheck.Verdict topic, boolean retried) {
        StringBuilder b = new StringBuilder("## ").append(SET_ASIDE_HEADING).append("\n\n").append(SET_ASIDE_SENTENCE)
                .append(" The library checked the write-up's answer against the question before filing it.")
                .append(topic == null || topic.line().isEmpty() ? "" : " The check said: \"" + topic.line() + "\"")
                .append(retried ? " The report was written a second time, and that one did not answer the question either." : "")
                .append(" The write-up is not in this report, and no claim was taken from it. It is kept apart for you to read, in the library's folder catalog/set-aside, under this report's id.")
                .append(" Below is each worker's own summary. The notes behind them, with sources and quotes, are in the Evidence table.");
        int shown = 0;
        for (String piece : pieces) {
            if (!piece.startsWith("SUB-QUESTION: ")) continue;
            int sum = piece.indexOf("\nSUMMARY: "), ev = piece.indexOf("\nEVIDENCE:");
            String sub = untagged(piece.substring(14, sum >= 0 ? sum : piece.indexOf('\n') >= 0 ? piece.indexOf('\n') : piece.length()).strip());
            String summary = sum < 0 ? "" : piece.substring(sum + 10, ev > sum ? ev : piece.length()).strip();
            long noted = ev < 0 ? 0 : piece.substring(ev).lines().filter(l -> l.startsWith("- ")).count();
            b.append("\n\n### ").append(Acquisitions.compress(sub.replaceAll("\\s+", " "), 240)).append("\n\n").append(summary.isEmpty() ? "(This worker left no summary.)" : summary)
             .append(noted == 0 ? "\n\nThis worker noted no source." : "");
            shown++;
        }
        if (shown == 0) b.append("\n\nNo worker left findings.");
        return b.toString();
    }

    /**
     * One writing of the report from the evidence, in sections through a tool, in one conversation. Each call starts a history of its own,
     * so a second writing sees nothing of the first. {@code sourcesText} is the evidence the SOURCES list was numbered from, so a picture
     * the writer asks for ({@link RunPictures#FOR}) is numbered after them, as a page it fetches is.
     */
    private Draft writeUp(Ask ask, String known, String notes, String sourceList, ReportOptions asked, Budget budget, String sourcesText, String laneName) {
        Desk desk = desk(ask, budget, sourcesText);
        return converse(desk, writerSystem(ask, asked, desk), writerUser(ask, known, sourceList) + "EVIDENCE:\n" + notes + ANSWER_FIRST, asked, budget,
                laneName, null, Integer.MAX_VALUE, notes, true, "write the sections of a research report from the research notes, answering: " + Acquisitions.compress(ask.question(), 300), ask);
    }

    /** The last words of a writer's first message, where the report is written whole or closed. */
    static final String ANSWER_FIRST = "\n\nWrite the 'Answer' section first.";

    /**
     * What one write-up shares among its conversations (the parts of a write-up in parts and its closing): the writer's tools but its
     * sections and its close, in the order they are offered; the picture tool, with its bounds for the report; the allowance of pages it
     * may fetch, and what is spent of it.
     */
    private static final class Desk {
        final Map<String, Tool> tools;
        final RunPictures.PictureForTool pictureFor;
        final int allowance;
        int fetches = 0, refused = 0;
        Desk(Map<String, Tool> tools, RunPictures.PictureForTool pictureFor, int allowance) { this.tools = tools; this.pictureFor = pictureFor; this.allowance = allowance; }
    }

    private Desk desk(Ask ask, Budget budget, String sourcesText) {
        Map<String, Tool> byName = new LinkedHashMap<>();
        if (ask.web()) for (Tool t : tools.web(ask.question(), runPolicy)) if ("web_fetch".equals(t.name())) byName.put(t.name(), t);
        if (store != null) { byName.put("read_pages", new PagesTool(store, held())); byName.put("product_safety", new ProductSafetyTool(store)); byName.put("my_shelf", new MyShelfTool(store)); if (ask.shelves()) { byName.put("shelf_search", new ShelfSearchTool(store, ask.collections(), held())); if (Holdings.size(store) > 0) byName.put("holdings", new HoldingsTool(store)); } }
        // the writer may ask for a picture a section needs (0.7.0): one a section, a few a report, each on a turn of the write-up's reserve
        RunPictures.PictureForTool pictureFor = pictures.offered(ask) && pictures.eyes() != null ? pictures.pictureFor(pictures.subject(ask), budget, p -> writerPictureCited(p, sourcesText)) : null;
        if (pictureFor != null) byName.put(pictureFor.name(), pictureFor);
        return new Desk(byName, pictureFor, writerFetches());
    }

    /** The opening of every writer's brief: the format and the language asked for, how an arXiv paper is dated, the question alone, today. */
    private String writerOpening() {
        return (askedFormat.isEmpty() ? "" : "THE FORMAT THE PERSON ASKED FOR — the answer takes this shape: " + askedFormat + "\n\n")
                + languageLine(askedFormat)
                + "Date an arXiv paper by its id: YYMM.NNNNN was posted in 20YY, month MM (2606.09498 is June 2026). "
                + "Write to the question and nothing beside it: no section on hosting, cost, or advice the question did not ask for. "
                + today();
    }

    /** The rules every writer's brief ends with: the report's basis, the report options, the fields', the goals', the patent records', the conventions'. */
    private String writerRules(Ask ask, ReportOptions asked) {
        return ReportBasis.RULES + asked.rules() + fieldRules(Profile::writerRules) + goalShapes(ask) + patentsForTheWriter() + conventionRules(ask);
    }

    /** The brief of a write-up written whole, and of the closing of one written in parts. */
    private String writerSystem(Ask ask, ReportOptions asked, Desk desk) {
        return writerOpening() + "You are writing an investigation for a library's shelves, from evidence gathered by parallel "
                + "sub-investigations. Treat the evidence as your own notes; web_fetch only to verify something "
                + "doubtful. Write with write_section, ONE section per call, in this order: 'Answer' (the direct "
                + "answer to the ask, first), then one section per sub-question or theme with the supporting "
                + "detail and every claim followed by its source NUMBER in square brackets from the SOURCES list, like [3], right after "
                + "the clause it supports (several as [3][7]; a source not on the list: its URL in parentheses), then 'Conflicts and uncertainty' "
                + "when sources disagree, then 'Sources' — every URL or citation you relied on, one per line, with "
                + "edition or translation where it was noted. Keep each section under " + asked.sectionChars() + " characters; use more "
                + "sections rather than longer ones. Then call done." + (desk.pictureFor == null ? "" : RunPictures.writerRegister()) + writerRules(ask, asked) + earlierRule();
    }

    /** The rule for reports of more than one run ({@link EarlierRuns#RULE}), where the conversation is shown an earlier run's reports; "" otherwise. */
    private String earlierRule() { return earlierShown ? EarlierRuns.RULE : ""; }

    /** A writer's first message up to its evidence: the ask, what the library already holds, the numbered sources, the sub-questions not researched. */
    private String writerUser(Ask ask, String known, String sourceList) {
        return "THE ASK:\n" + ask.question() + "\n\n" + known + (sourceList.isEmpty() ? "" : "SOURCES (cite by number, [n]):\n" + sourceList + "Every source you cite is one of these, by its number. A page you know of that is not among them is not a source of this report: name it in words as one you did not read, and write no source list of your own; the library writes the references. " + OneSource.WRITE
                + (sourceList.contains("— a picture") ? " A source marked as a picture may be shown: copy its ![…](/images/…) line, as given, onto a line of its own under the paragraph that cites it, at most " + RunPictures.SHOW_AT_MOST + " pictures in the report." + (sourceList.contains("it belongs to the section on") ? " A picture marked as belonging to a section goes under that section's paragraph, cited there by its number." : "") : "") + "\n")
                + declinedForThePrompt("SUB-QUESTIONS NOT RESEARCHED (the model declined them, and the library says so in its own section of the report; write from the rest)");
    }

    /**
     * One conversation of the writer: its turns over the desk's tools, its sections and its close, from {@code system} and {@code user}.
     * {@code ownLane}: the lane its calls are kept under on the run's record, null for the run's own; {@code turnsAtMost}: its turns, below
     * what a write-up takes; {@code fallbackNotes}: the evidence of the one prose answer written when no section was, null for none;
     * {@code closes}: the conversation that ends the write-up, which says what the desk's fetches and pictures came to.
     */
    private Draft converse(Desk desk, String system, String user, ReportOptions asked, Budget budget, String laneName, String ownLane, int turnsAtMost,
                           String fallbackNotes, boolean closes, String doing, Ask ask) {
        boolean part = !closes;
        SectionTool sections = new SectionTool(asked.sectionChars());
        DoneTool done = new DoneTool("done", part
                ? "Finish this part of the report. The sections you wrote stand in the report as written; do not repeat them here."
                : "Finish the investigation. Pass CAVEATS: what stayed uncertain or conflicting, in a sentence or two. "
                + "The sections you wrote are the answer; do not repeat them here.");
        Map<String, Tool> byName = new LinkedHashMap<>(desk.tools);
        byName.put(sections.name(), sections);
        byName.put(done.name(), done);
        RunPictures.PictureForTool pictureFor = desk.pictureFor;

        ArrayNode history = J.createArrayNode();
        history.addObject().put("role", "system").put("content", system);
        history.addObject().put("role", "user").put("content", user);
        ArrayNode all = toolsArray(byName.values());
        ArrayNode onlyDone = toolsArray(List.of(done));
        int cap = Math.min(turnsAtMost, budget.unbounded() ? SYNTH_TURNS * 3 : Math.min(SYNTH_TURNS + 4, Math.max(2, budget.left())));
        boolean finished = false, fallback = false;
        int allowance = desk.allowance;
        List<String> fetched = new ArrayList<>();
        boolean traced = trace != null && trace.on();
        try (Checkpoint.Scope own = ownLane == null ? () -> { } : Checkpoint.lane(ownLane); var lane = then(laneName); var seat = RunTrace.stage(RunTrace.WRITE_UP)) {
            for (int turn = 1; turn <= cap && !finished; turn++) {
                boolean took = budget.takeSynthesis();
                boolean deadline = turn == cap || !took;
                if (deadline && turn > 1 && !sections.sections.isEmpty()) {
                    history.addObject().put("role", "user").put("content", part ? "Last turn: call done." : "Last turn: call done with the caveats.");
                } else if (deadline) {
                    // Nothing written and no budget: one prose completion is better than an empty shelf.
                    break;
                }
                ObjectNode assistant;
                int nctx = drive.contextWindow();
                trimHistory(history, nctx, CLEAR_AT);   // as before: its answers are short, the evidence is in its first message, and nothing of it is cleared in practice
                try {
                    try (var step = Declines.writeUp(doing)) {
                        assistant = chat(history, deadline ? onlyDone : all, outBudget(history, nctx));
                    }
                } catch (Stopped e) {
                    throw e;
                } catch (Declined e) {
                    throw e;   // the model declined to write: the run ends as declined, and nobody writes in its place
                } catch (DriveClient.NotServed e) {
                    throw e;
                } catch (Exception e) {
                    log.accept("synthesis: drive failed on turn " + turn + " (" + e.getMessage() + ")");
                    break;
                }
                if (assistant == null) break;
                history.add(assistant);
                JsonNode calls = assistant.path("tool_calls");
                if (!calls.isArray() || calls.isEmpty()) {
                    String content = assistant.path("content").asText("");
                    if (content.strip().length() > 200 && sections.sections.isEmpty()) {
                        sections.sections.add(content.strip());   // the model wrote prose instead — keep it
                    }
                    history.addObject().put("role", "user").put("content", "Continue with write_section, or call done.");
                    continue;
                }
                List<Acted> acted = traced ? new ArrayList<>() : null;   // the trace (when on): a line per action, and what each needs
                long turnCall = traced ? trace.lastHere() : 0;
                for (JsonNode call : calls) {
                    String name = call.path("function").path("name").asText();
                    String id = call.path("id").asText("call_" + turn);
                    JsonNode args = parseArgs(call.path("function").path("arguments"));
                    Tool t = byName.get(name);
                    RunTrace.Step step = traced ? trace.tool(name) : null;
                    String how = null;   // for the trace: why the tool did not run
                    boolean wasServed = false, wasKept = false;
                    String observation;
                    // an address nobody gave: looked at once for this call (the check was written out twice in a row, and between the two
                    // another thread of the run could have been given the address: the call then got neither the refusal nor an answer).
                    // A tool that asks the model by itself may be answered that nobody serves it (DriveClient.NotServed): the run ends with
                    // that sentence there, as where the writer's own turn meets it, and the model is not asked again (the last reading of
                    // 0.8.1: it was told ERROR, and the next turn asked the same model)
                    String unopened = t == null ? null : GivenAddresses.unopened(name, args, t.addressArguments(args));
                    if (deadline && !done.name().equals(name)) { observation = "Only `done` is available on this turn."; how = "deadline"; }
                    else if (t == null) { observation = "ERROR: no tool named " + name; how = "unknown"; }
                    else if ("web_fetch".equals(name)) {
                        // a page a reader of this run read is served from the run's own copy, as a reader's repeat is; a page nobody read counts
                        // against the write-up's allowance, and once read it is a source read this run, as a reader's fetch is
                        String served = servedFromRun(args);
                        if (served != null) { observation = served; servedFromRun.incrementAndGet(); wasServed = true; }
                        else if (unopened != null) { observation = unopened; how = "not-given"; }   // the writer opens only what was given, as the readers do: no allowance spent on it
                        else if (desk.fetches >= allowance) { desk.refused++; observation = allowanceUsed(allowance); how = "allowance"; }   // the allowance is the write-up's, shared by its parts and its closing
                        else {
                            desk.fetches++;
                            String key = cp.toolKey(name, args);
                            Checkpoint.Kept kept = cp.kept(key);
                            wasKept = kept != null;
                            if (kept != null) observation = kept.observation();
                            else try (var off = Checkpoint.lane(null)) { observation = carriedOut(t, args); cp.keep(key, observation, null); } catch (Stopping.Requested e) { throw stopped(e); } catch (DriveClient.NotServed e) { throw e; } catch (Exception e) { observation = "ERROR: " + e.getMessage(); }
                            if (observation == null) observation = "";
                            String src = observation.startsWith("source: ") ? observation.substring(8).split(" — |\\n", 2)[0].strip() : "";
                            if (!src.isEmpty() && fetchedInRun.add(src)) {
                                fetched.add(src);
                                observation += "\n\n(This page now counts as read in this run. It is not on the SOURCES list: where the report rests on it, cite it by its address in parentheses.)";
                            }
                        }
                    } else {
                        String key = keepsTool(name) ? cp.toolKey(name, args) : null;
                        Checkpoint.Kept kept = cp.kept(key);
                        wasKept = kept != null;
                        if (kept != null) observation = kept.observation();
                        else if (unopened != null) { observation = unopened; how = "not-given"; }
                        else if (key == null) { try { observation = carriedOut(t, args); } catch (Stopping.Requested e) { throw stopped(e); } catch (DriveClient.NotServed e) { throw e; } catch (Exception e) { observation = "ERROR: " + e.getMessage(); } }
                        else try (var off = Checkpoint.lane(null)) { observation = carriedOut(t, args); cp.keep(key, observation, null); } catch (Stopping.Requested e) { throw stopped(e); } catch (DriveClient.NotServed e) { throw e; } catch (Exception e) { observation = "ERROR: " + e.getMessage(); }
                    }
                    observation = cut(observation == null ? "" : observation);
                    gave(t, args, observation);
                    ObjectNode toolMsg = history.addObject();
                    toolMsg.put("role", "tool"); toolMsg.put("tool_call_id", id); toolMsg.put("content", observation);
                    if (done.name().equals(name)) finished = true;
                    if (step != null) acted.add(actionTraced(step, acted, turnCall, name, args, how, how == null, wasServed, wasKept, null, observation, true));
                }
                if (acted != null && acted.size() > 1) trace.next(idsBefore(acted));   // the next turn reads every answer of this one
            }
            if (closes) {   // what the write-up's fetches and pictures came to, said once by the conversation that ends it
                int fetches = desk.fetches, refused = desk.refused;
                if (fetches > 0 || refused > 0) log.accept("write-up: " + fetches + " page(s) fetched to verify, of an allowance of " + allowance + (refused == 0 ? "" : "; " + refused + " more asked for after it was used, and not fetched"));
                if (pictureFor != null && pictureFor.calls + pictureFor.refused > 0) {
                    log.accept("write-up: " + pictureFor.calls + " picture(s) asked for by the writer, " + pictureFor.found + " found and kept" + (pictureFor.refused == 0 ? "" : "; " + pictureFor.refused + " more asked for past the bounds or the time, and not looked for"));
                    runStats.put("writer_pictures", runStats.path("writer_pictures").asInt(0) + pictureFor.calls); runStats.put("writer_pictures_kept", runStats.path("writer_pictures_kept").asInt(0) + pictureFor.found);
                }
                runStats.put("writer_fetches", runStats.path("writer_fetches").asInt(0) + fetches);
                runStats.put("writer_fetches_refused", runStats.path("writer_fetches_refused").asInt(0) + refused);
            }
            // a writer that closed with its caveats and no section leaves those; one that wrote nothing at all gets one prose answer (a part gets none: its reports go to the closing)
            boolean caveatsOnly = finished && !done.summary().isBlank();
            if (fallbackNotes != null && sections.sections.isEmpty() && !caveatsOnly) {
                // Fallback: a single prose answer, no tools. Cut-off synthesis must never mean no answer.
                try {
                    ArrayNode msgs = J.createArrayNode();
                    msgs.addObject().put("role", "user").put("content",
                            "Answer the ask from the evidence, directly, then the supporting detail with sources in "
                            + "parentheses, then a SOURCES list.\n\nTHE ASK:\n" + ask.question() + "\n\nEVIDENCE:\n" + fallbackNotes);
                    String prose;
                    try (var step = Declines.step("write the answer to a research question from the research notes: " + Acquisitions.compress(ask.question(), 300), true)) { prose = judge.prose(msgs, 2500); }
                    if (!prose.isBlank()) { sections.sections.add(prose.strip()); fallback = true; }
                } catch (Declined d) {
                    throw d;   // the judge seat's model declined to write it: said, not replaced
                } catch (Exception ignored) {
                    // the evidence is still on the record
                }
            }
        }
        return new Draft(new ArrayList<>(sections.sections), finished, finished ? done.summary() : "", fallback, fetched);
    }

    // ---- the write-up in parts ----

    /**
     * Whether a write-up whose reports do not fit the writer's room whole is written in parts (RESEARCHZOSHO_WRITEUP_PARTS): on unless set to
     * off. Off, the write-up is one conversation, the reports cut to the room as before, which is what a measurement of one against the other
     * sets. Measured on five real runs (2026-12-12/13): one conversation showed the writer 95 %, 49 %, 47 %, 35 % and 21 % of the notes, and
     * a writer given a deeper run's reports stated fewer of a fact key's facts than one given an ordinary run's.
     */
    static final String PARTS_SETTING = "RESEARCHZOSHO_WRITEUP_PARTS";
    static boolean writeUpInParts() { return !"off".equalsIgnoreCase(Config.get(PARTS_SETTING, "on").strip()); }

    /**
     * Whether a run whose question this library researched before writes its report from the earlier runs' workers' reports beside its own
     * (RESEARCHZOSHO_WRITEUP_EARLIER, {@link EarlierRuns}): on unless set to off. Off, the report is written from this run's reports alone,
     * as before. Measured on one question with a 50-fact key (2026-12-14): a run states 20 to 29 of the facts, a different set each time, and
     * two runs' reports written up together, in parts, stated 29 (two runs of one model) and 36 (two models).
     */
    static final String EARLIER_SETTING = "RESEARCHZOSHO_WRITEUP_EARLIER";
    static boolean writeUpEarlier() { return !"off".equalsIgnoreCase(Config.get(EARLIER_SETTING, "on").strip()); }

    /**
     * The evidence of a write-up in parts. {@code general}: the pieces that are no worker's report (the run's own blocks: the kinds of
     * doing, a gauge table, the pictures, the editions), short and for every part and the closing. {@code groups}: the workers' reports,
     * those of one sub-question together in the order the sub-questions first appear, packed in turn into groups that each fit the writer's
     * room whole beside the general pieces ({@link #noteRoom}); a report larger than that alone is a group of its own, cut as the one
     * conversation cuts it ({@link #fitPiece}). {@code whole}: every piece fits the room as it is, and the write-up is one conversation.
     */
    record Parts(List<String> general, List<List<String>> groups, boolean whole) {
        static Parts of(List<String> pieces, int ctxTokens) {
            List<String> general = new ArrayList<>();
            Map<String, List<String>> bySub = new LinkedHashMap<>();
            for (String p : pieces) {
                if (!p.startsWith("SUB-QUESTION: ")) { general.add(p); continue; }
                int nl = p.indexOf('\n');
                bySub.computeIfAbsent(nl < 0 ? p : p.substring(0, nl), k -> new ArrayList<>()).add(p);
            }
            int room = noteRoom(ctxTokens);
            for (String g : general) room -= estTokens(g);   // the general pieces' size comes off every part's room
            List<List<String>> groups = new ArrayList<>();
            List<String> group = new ArrayList<>();
            int used = 0;
            for (List<String> same : bySub.values()) for (String report : same) {
                int t = estTokens(report);
                if (!group.isEmpty() && used + t > room) { groups.add(group); group = new ArrayList<>(); used = 0; }
                group.add(report); used += t;
                if (used > room) { groups.add(group); group = new ArrayList<>(); used = 0; }   // larger than the room alone: a group of its own
            }
            if (!group.isEmpty()) groups.add(group);
            boolean whole = pieces.isEmpty() || fitEach(pieces, ctxTokens).equals(pieces);
            return new Parts(List.copyOf(general), List.copyOf(groups), whole);
        }
        /** Written in parts: the reports do not fit the room whole, and they make more than one group. */
        boolean needed() { return !whole && groups.size() > 1; }
        int reports() { int n = 0; for (List<String> g : groups) n += g.size(); return n; }
    }

    /**
     * What a part of a write-up in parts is told it writes, with the most characters a section takes: the detail of the report, cited, a
     * link on its own line for each thing named. Nothing of the report's other sections is in a part's prompt: a small model writes what it
     * is shown (measured 2026-12-13: parts shown the whole report's rules wrote "How each point was checked", "Open questions and sub-goals"
     * and "What could not be verified" among the detail).
     */
    static String partBrief(int sectionChars) {
        return "You are writing one part of the detail of an investigation for a library's shelves. The reports of its parallel sub-investigations "
                + "are more than one reading holds, so the detail is written in parts, each from a few reports read whole. Treat the evidence as your own "
                + "notes; web_fetch only to verify something doubtful. Write with write_section, ONE section per call: one section per sub-question or "
                + "theme these reports support, with the supporting detail and every claim followed by its source NUMBER in square brackets from the "
                + "SOURCES list, like [3], right after the clause it supports (several as [3][7]; a source not on the list: its URL in parentheses). "
                + "Each thing a section names that has a page of its own (a home, a video, a product, a filing, an opening, a person's public page) "
                + "carries that page's link on its own line, written as [name](url) with the address from the SOURCES list, for example: "
                + "- [108 Example St, Cambridge](https://example.org/listing/108) — 4 bedrooms, $1,670,000 [50]. Your sections stand in the report as "
                + "you write them. Keep each section under " + sectionChars + " characters; use more sections rather than longer ones. Beside the "
                + "sections the earlier parts wrote, write what these reports add; when they add nothing, call done at once. Then call done.";
    }

    /**
     * What the closing of a write-up in parts is told it writes, in order, with the most characters a section takes: the Answer from the
     * sections written, the sections of the report as a whole, the sources, then done with the caveats. The detail is in its evidence and in
     * the report's contents; nothing in what it is shown asks for a section per sub-question (measured 2026-12-13: a closing given the one
     * conversation's brief and a sentence asking it to leave the detail wrote the detail again, six sections of it, or a whole second body).
     */
    static String closingBrief(int sectionChars) {
        return "You are writing the opening and the closing of an investigation for a library's shelves. Its detail is written: the sections listed "
                + "under THE REPORT'S CONTENTS stand in the report as they are, after your first section, and they are your evidence, with the sources "
                + "they cite. Treat them as your own notes; web_fetch only to verify something doubtful. Write with write_section, ONE section per call, "
                + "in this order: 'Answer' first, the direct answer to the ask drawn from the sections written, every claim followed by the source "
                + "NUMBER in square brackets the sections give it, like [3]; then the sections that weigh the report as a whole: '" + ReportBasis.CHECKED_HEADING
                + "', 'Conflicts and uncertainty' where sources disagree, '" + ReportBasis.OPEN_HEADING + "', and each section the rules below ask across "
                + "the whole answer, such as one table over everything; then 'Sources' — every URL or citation the report relies on, one per line, with "
                + "edition or translation where it was noted. Keep each section under " + sectionChars + " characters. Then call done with the caveats: "
                + "what stayed uncertain or conflicting, in a sentence or two.";
    }

    /** The line before the whole report's rules in the closing's brief. */
    static final String CLOSING_RULES = " THE RULES OF THE REPORT AS A WHOLE follow; from them you write what they ask across the whole answer.";

    /** The heading of the closing's evidence that holds the sections written, as they stand in the report. */
    static final String SECTIONS_WRITTEN = "THE SECTIONS WRITTEN, as they stand in the report:";

    /** The heading of the reports no part was written from, when the run's turns or time ended among the parts. */
    static final String UNWRITTEN_SENTENCE = "THE WORKERS' REPORTS NO PART WAS WRITTEN FROM, the run's turns or time having ended first, cut to fit: "
            + "your 'Answer' and the sections after it draw on them too.";

    /**
     * The brief of a part: the language of the report, how an arXiv paper is dated, the question alone, today; what a part writes; the
     * pictures when offered; the conventions, which say how a claim of their kind is written; where the part is shown an earlier run's
     * reports, the rule for reports that differ ({@link EarlierRuns#RULE}). Not the format the question asked of the whole answer, the
     * report's basis, the report options, the fields' writer rules, the goals' shapes or the patent records' account: each of those describes
     * the report as a whole, and the closing has them.
     */
    private String partSystem(Ask ask, ReportOptions asked, Desk desk) {
        return partLanguageLine() + "Date an arXiv paper by its id: YYMM.NNNNN was posted in 20YY, month MM (2606.09498 is June 2026). "
                + "Write to the question and nothing beside it: no section on hosting, cost, or advice the question did not ask for. " + today()
                + partBrief(asked.sectionChars()) + (desk.pictureFor == null ? "" : RunPictures.writerRegister()) + conventionRules(ask) + earlierRule();
    }

    /** The language a part writes in: the one the question asked for in its format words, else the library's; "" when neither says one. */
    private String partLanguageLine() {
        Matcher m = LANGUAGE_ASKED.matcher(askedFormat == null ? "" : askedFormat);
        if (!m.find()) return languageLine(askedFormat);
        return "THE LANGUAGE OF THE REPORT: write every section, heading and sentence in " + m.group(1) + ", whatever language the question and the evidence are in; a source's own words, quoted, stay as they stand.\n\n";
    }

    /**
     * The brief of the closing: the writer's opening, what the closing writes, the pictures when offered, and the rules of the report as a
     * whole: the report's basis, the citations asked for, the fields' writer rules, the goals' shapes, the patent records' account, the
     * conventions, and where an earlier run's reports were read, the rule for reports that differ ({@link EarlierRuns#RULE}). Of the report
     * options only the citations: a length or a shape keeps the write-up in one conversation ({@link #shapedWhole}), and a long report's length
     * is in the parts' sections already.
     */
    private String closingSystem(Ask ask, ReportOptions asked, Desk desk) {
        return writerOpening() + closingBrief(asked.sectionChars()) + (desk.pictureFor == null ? "" : RunPictures.writerRegister()) + CLOSING_RULES
                + ReportBasis.RULES + new ReportOptions("", asked.citations(), "").rules() + fieldRules(Profile::writerRules) + goalShapes(ask) + patentsForTheWriter() + conventionRules(ask) + earlierRule();
    }

    /**
     * Whether the report was asked for a length or a shape of the whole of it, by the report options or by the question's own format words:
     * a short or medium report, a number of words up to 2,000, a reading list, an outline. Such a report is written in one conversation, its
     * length or shape as asked; written in parts, its body would be the evidence's length and in sections per sub-question whatever was
     * asked. A long report, a table or a list over everything are written in parts: the closing writes the one table or list.
     */
    static boolean shapedWhole(ReportOptions asked, String format) {
        String f = format == null ? "" : format.toLowerCase(Locale.ROOT), fl = ReportOptions.lengthIn(f), fs = ReportOptions.shapeIn(f);
        int words = asked.words() > 0 ? asked.words() : fl.matches("short|medium|\\d+") ? new ReportOptions(fl, "", "").words() : 0;
        return (words > 0 && words <= 2000) || !asked.shape().isEmpty() || fs.equals("reading-list") || fs.equals("outline");   // a long report, a table or a list: in parts
    }

    /**
     * The pieces the write-up is written from: this run's ({@code own}: its blocks, its workers' reports, the editions block last), and beside
     * its reports those of the earlier runs on its question ({@link #earlier}), each marked with its report and its date ({@link
     * EarlierRuns.Run#marked}), where they are read whole: everything fits the writer's room in one conversation, or the report is written in
     * parts. A report written in one conversation from reports cut to fit (the parts switched off, or a length or a shape asked of the report)
     * is written from this run's reports alone; so is one whose time left does not hold the parts with them: an earlier run is left out
     * before any report of this run, the oldest run first and whole. With them, the editions block is the library's reading of every source
     * the writer is given. Said in the log, in the run's notes and on the trace ({@code write_up_earlier}), and so is each earlier run on the
     * question that is not read, with why. The planner, the workers and the critic are not changed: a run sees what the library holds on its
     * question already.
     */
    private List<String> withEarlier(List<String> own, ReportOptions asked, Budget budget, List<String> runNotes) {
        earlierGiven = List.of(); earlierJoined = List.of(); earlierRead = List.of(); earlierShown = false;
        List<EarlierRuns.Run> runs = new ArrayList<>(earlier);
        List<EarlierRuns.Left> left = new ArrayList<>(earlierLeft);
        if (runs.isEmpty() && left.isEmpty()) return own;
        int ctx = drive.contextWindow();
        boolean inParts = writeUpInParts() && !shapedWhole(asked, askedFormat);
        int holds = -1;   // the parts the time left holds: reckoned once, and only where the time decides
        List<String> pieces = own;
        String how = "";
        while (!runs.isEmpty()) {
            pieces = withEditions(joined(own, runs));
            Parts p = Parts.of(pieces, ctx);
            if (p.whole()) { how = "in one conversation"; break; }
            if (!inParts || !p.needed()) {
                left.add(new EarlierRuns.Left(runs.remove(runs.size() - 1), "this run's reports and theirs together do not fit the writer's room in one conversation"
                        + (!writeUpInParts() ? ", and the write-up in parts is off (writeup_parts)" : inParts ? "" : ", and the report was asked for a length or a shape of its own, which is written in one conversation")));
                continue;
            }
            if (holds < 0) { boolean plan = budget.partMs() > 0; holds = budget.partsTimeHolds(plan ? budget.partMs() : budget.wrapUpMs(), plan ? closingMs() : budget.wrapUpMs()); }
            if (p.groups().size() <= holds) { how = "in parts"; break; }
            left.add(new EarlierRuns.Left(runs.remove(runs.size() - 1), "the run's time left holds " + (holds == 0 ? "no part" : holds + (holds == 1 ? " part" : " parts")) + " of the write-up, and with them it would take "
                    + p.groups().size() + "; an earlier run's reports are left out before any of this run's own"));
        }
        if (runs.isEmpty()) pieces = own;
        List<String> given = new ArrayList<>(); List<Integer> counts = new ArrayList<>();
        for (EarlierRuns.Run r : runs) { List<String> m = r.marked(); given.addAll(m); counts.add(m.size()); }
        earlierGiven = List.copyOf(given); earlierJoined = List.copyOf(runs); earlierRead = List.copyOf(runs); earlierShown = !given.isEmpty();
        int mine = 0; for (String x : own) if (x.startsWith("SUB-QUESTION: ")) mine++;
        ObjectNode o = J.createObjectNode(); o.put("reports_this_run", mine); o.put("how", how);
        ArrayNode read = o.putArray("read"), out = o.putArray("left_out");
        for (int i = 0; i < runs.size(); i++) read.addObject().put("report", runs.get(i).id()).put("filed", runs.get(i).date()).put("reports", counts.get(i));
        List<String> said = new ArrayList<>();
        if (!runs.isEmpty()) said.add("write-up: this question was researched before in this library: " + EarlierRuns.counted(runs, counts) + (counts.size() == 1 && counts.get(0) == 1 ? " is" : " are")
                + " read with this run's " + mine + ", each whole, " + how);
        for (EarlierRuns.Left l : left) {
            out.addObject().put("report", l.run().id()).put("filed", l.run().date()).put("reports", l.run().reports().size()).put("why", l.why());
            said.add("write-up: " + l.run().named() + " researched this question before; its " + l.run().reports().size() + " workers' report" + (l.run().reports().size() == 1 ? " is" : "s are")
                    + " not read with this run's: " + l.why());
        }
        for (String line : said) { runNotes.add(line); log.accept(line); }
        event("write_up_earlier", o);
        if (!runs.isEmpty() && store != null) {
            String before = own.isEmpty() ? "" : own.get(own.size() - 1), after = pieces.get(pieces.size() - 1);
            if (after.contains("EDITIONS OF ONE DOCUMENT") && !(before.startsWith(Editions.BLOCK_HEAD) && before.contains("EDITIONS OF ONE DOCUMENT"))) {
                runNotes.add("editions: two sources look like editions of one document, one of them read by earlier research on this question; the writer was told which is newer");
                log.accept(runNotes.get(runNotes.size() - 1));
            }
        }
        return pieces;
    }

    /** This run's pieces with the earlier runs' reports after its own, before the editions block when there is one. */
    static List<String> joined(List<String> own, List<EarlierRuns.Run> runs) {
        List<String> out = new ArrayList<>(own);
        int at = out.size();
        if (at > 0 && out.get(at - 1).startsWith(Editions.BLOCK_HEAD)) at--;
        List<String> add = new ArrayList<>();
        for (EarlierRuns.Run r : runs) add.addAll(r.marked());
        out.addAll(at, add);
        return out;
    }

    /** The pieces with the editions block made again over every source they note ({@link Editions#block}), last; as they are with no library. */
    private List<String> withEditions(List<String> pieces) {
        if (store == null) return pieces;
        List<String> body = new ArrayList<>(pieces);
        if (!body.isEmpty() && body.get(body.size() - 1).startsWith(Editions.BLOCK_HEAD)) body.remove(body.size() - 1);
        String editions = Editions.block(store, notedSources(String.join("\n\n", body)));
        if (!editions.isEmpty()) body.add(editions);
        return body;
    }

    /** The sections the earlier parts wrote, for the next part: each heading with its first sentence; "" before the first part. */
    static String earlierParts(List<String> sections) {
        if (sections.isEmpty()) return "";
        StringBuilder b = new StringBuilder("SECTIONS THE EARLIER PARTS WROTE (each heading with its first sentence):\n");
        for (String s : sections) {
            String text = s.strip(), head = "";
            if (text.startsWith("## ")) { int nl = text.indexOf('\n'); head = (nl < 0 ? text.substring(3) : text.substring(3, nl)).strip(); text = nl < 0 ? "" : text.substring(nl).strip(); }
            b.append("- ").append(head.isEmpty() ? "(no heading)" : head).append(": ").append(firstSentence(text)).append('\n');
        }
        return b.append('\n').toString();
    }

    private static final Pattern FIRST_SENTENCE = Pattern.compile("^(.+?[.!?。！？])(?:\\s|$)");

    /** The first sentence of a text, on one line and at most 240 characters. */
    static String firstSentence(String text) {
        String t = text == null ? "" : text.strip().replaceAll("\\s+", " ");
        Matcher m = FIRST_SENTENCE.matcher(t);
        return Acquisitions.compress(m.find() ? m.group(1) : t, 240);
    }

    /**
     * The write-up in parts: each group of reports written into the report's detail in a part of its own, the parts in order, each told the
     * headings the earlier ones wrote; then the closing, on a brief of its own ({@link #closingBrief}), shown the parts' headings as the
     * report's contents and their sections as its evidence, which writes the answer and the sections that weigh the whole. A part is a conversation of the writer's, on the write-up's turns and its one allowance of
     * fetches, kept on the run's record under a lane of its own. The parts stop where the turns or the time would no longer leave the
     * closing its own ({@link Budget#turnsForPart}, {@link Budget#timeForPart}): the reports no part was written from then go to the closing,
     * cut to fit as the one conversation cuts them. When no part wrote a section, the closing is the one conversation, as before. The draft:
     * the closing's first section, every part's sections in order, the closing's others; finished, its caveats and the fallback as the
     * closing left them; the pages every conversation fetched.
     */
    private Draft inParts(Ask ask, String known, List<String> pieces, Parts parts, String sourceList, ReportOptions asked, Budget budget, String sourcesText, String laneName, List<String> runNotes) {
        int ctx = drive.contextWindow(), n = parts.groups().size(), reports = parts.reports();
        long before = 0; for (String p : pieces) before += p.length();
        int oneConversation = fitNotes(pieces, ctx).length();
        ObjectNode o = J.createObjectNode(); o.put("step", "synthesis"); o.put("writer", laneName); o.put("parts", n); o.put("reports", reports); o.put("chars_before", before); o.put("chars_one_conversation", oneConversation); o.put("context_tokens", ctx);
        event("write_up_parts", o);
        log.accept("write-up: the workers' " + reports + " reports, " + Checkpoint.count(before) + " characters, do not fit the writer's room whole, and one conversation would have shown it "
                + Checkpoint.count(oneConversation) + " characters of them; the report is written in " + n + " parts instead, each from reports read whole, and closed in one more");
        Desk desk = desk(ask, budget, sourcesText);
        // the earlier runs' reports among the pieces ({@link #withEarlier}): read whole in a part or not at all
        Set<String> early = new HashSet<>(earlierGiven), readEarly = new HashSet<>();
        earlierShown = !early.isEmpty();
        String opening = writerUser(ask, known, sourceList), system = partSystem(ask, asked, desk);
        String doing = "write a part of the sections of a research report from some of the research notes, answering: " + Acquisitions.compress(ask.question(), 300);
        List<String> written = new ArrayList<>(), unwritten = new ArrayList<>(), fetched = new ArrayList<>();
        int partsWritten = 0, failed = 0, wrote = 0;
        String stopped = "";   // what ended the parts before the last: "turns" or "time"
        long longest = 0;
        for (int k = 0; k < n; k++) {
            List<String> group = parts.groups().get(k);
            // a part is reckoned as the plan reckoned it, when the run made one: the first at the part's time, beside the closing scaled as the
            // write-ups in parts were (the closing writes the answer and the report's own sections, not the one conversation's whole report)
            boolean plan = budget.partMs() > 0;
            if (stopped.isEmpty()) stopped = !budget.turnsForPart() ? "turns" : !budget.timeForPart(longest > 0 ? longest : plan ? budget.partMs() : budget.wrapUpMs(), plan ? closingMs() : budget.wrapUpMs()) ? "time" : "";
            if (!stopped.isEmpty()) { unwritten.addAll(group); continue; }
            List<String> own = new ArrayList<>(parts.general()); own.addAll(group);
            String evidence = coverage(own) + "\n" + fitted("write-up part " + (k + 1), own);
            String user = opening + earlierParts(written) + "EVIDENCE (part " + (k + 1) + " of " + n + "):\n" + evidence + "\n\nWrite this part's first section.";
            long t0 = budget.runNow();
            Draft part = converse(desk, system, user, asked, budget, laneName + ":part:" + (k + 1), Checkpoint.laneFor("w/" + laneName + "/" + (k + 1) + "/", String.join("\n\n", group)),
                    budget.partTurns(), null, false, doing, ask);
            longest = Math.max(longest, budget.runNow() - t0);
            partsRun++; partReportsRun += group.size();
            fetched.addAll(part.fetched());
            if (part.sections().isEmpty() && !part.finished()) { failed++; unwritten.addAll(group); continue; }   // it neither wrote nor closed: its reports go to the closing
            partsWritten++;
            if (!part.sections().isEmpty()) wrote++;
            written.addAll(part.sections());
            for (String r : group) if (early.contains(r)) readEarly.add(r);
        }
        // a report no part was written from goes to the closing cut to fit, as before; an earlier run's is left out: it is read whole or not at all
        List<String> unwrittenOwn = early.isEmpty() ? unwritten : unwritten.stream().filter(r -> !early.contains(r)).toList();
        int leftEarly = unwritten.size() - unwrittenOwn.size();
        Draft closing;
        if (written.isEmpty()) {   // no part wrote a section: the one conversation, this run's reports cut to the room as before
            List<String> mine = early.isEmpty() ? pieces : pieces.stream().filter(r -> !early.contains(r)).toList();
            earlierShown = false; readEarly.clear();
            String notes = coverage(mine) + "\n" + fitted("synthesis", mine);
            closing = converse(desk, writerSystem(ask, asked, desk), opening + "EVIDENCE:\n" + notes + ANSWER_FIRST, asked, budget, laneName, null, Integer.MAX_VALUE, notes, true,
                    "write the sections of a research report from the research notes, answering: " + Acquisitions.compress(ask.question(), 300), ask);
        } else {
            List<String> all = new ArrayList<>(parts.general()); all.addAll(written); all.addAll(unwrittenOwn);
            List<String> fit = fittedEach("closing", all);   // whole, unless even the sections and the reports left over exceed the room
            int g = parts.general().size(), w = written.size();
            List<String> blocks = new ArrayList<>(fit.subList(0, g));
            blocks.add(SECTIONS_WRITTEN);
            blocks.addAll(fit.subList(g, g + w));
            if (!unwrittenOwn.isEmpty()) { blocks.add(UNWRITTEN_SENTENCE); blocks.addAll(fit.subList(g + w, fit.size())); }
            List<String> covered = leftEarly == 0 ? pieces : pieces.stream().filter(r -> !early.contains(r) || readEarly.contains(r)).toList();
            String notes = coverage(covered) + "\n" + String.join("\n\n", blocks);
            closing = converse(desk, closingSystem(ask, asked, desk), opening + contents(written) + "EVIDENCE:\n" + notes + ANSWER_FIRST, asked, budget, laneName, null, Integer.MAX_VALUE, notes, true,
                    "write the answer and the closing sections of a research report from its sections written in parts, answering: " + Acquisitions.compress(ask.question(), 300), ask);
        }
        List<String> sections = new ArrayList<>(), own = closing.sections();
        if (!own.isEmpty()) sections.add(own.get(0));
        sections.addAll(written);
        if (own.size() > 1) sections.addAll(own.subList(1, own.size()));
        fetched.addAll(closing.fetched());
        List<String> whys = new ArrayList<>();
        if (!stopped.isEmpty()) whys.add("the run's " + stopped + " ran out" + (partsWritten + failed == 0 ? " before the first part" : ""));
        if (failed > 0) whys.add(failed + (failed == 1 ? " part" : " parts") + " ended without writing a section or closing");
        String why = String.join(", and ", whys);
        String said = written.isEmpty() ? "write-up: no part wrote a section" + (why.isEmpty() ? "" : " (" + why + ")") + ", so the report was written in one conversation from " + (early.isEmpty() ? "the" : "this run's") + " reports cut to fit, as before"
                + (early.isEmpty() ? "" : "; the earlier research's reports are not read with it: an earlier run's report is read whole or not at all")
                : unwritten.isEmpty() ? "write-up: written in " + n + " parts from the workers' " + reports + " reports, each read whole, and closed in one more"
                : "write-up: " + partsWritten + " of " + n + " parts written (" + why + ")" + (unwrittenOwn.isEmpty() ? "" : "; " + unwrittenOwn.size() + " of the " + reports + " reports were not written from in a part, and went to the closing cut to fit, as before")
                + (leftEarly == 0 ? "" : "; " + leftEarly + " of the earlier research's reports " + (leftEarly == 1 ? "was" : "were") + " not written from in a part, and " + (leftEarly == 1 ? "is" : "are") + " left out: an earlier run's report is read whole or not at all");
        runNotes.add(said);
        log.accept(said);
        if (!early.isEmpty()) earlierRead = earlierJoined.stream().filter(e -> e.marked().stream().anyMatch(readEarly::contains)).toList();   // the report names the runs a writer read
        return new Draft(sections, closing.finished(), closing.caveats(), closing.fallback(), fetched, written.isEmpty() ? 1 : wrote + 1);
    }

    /** The headings of the sections the parts wrote, in order, as the closing is shown them: the report's contents after its Answer. */
    static String contents(List<String> sections) {
        StringBuilder b = new StringBuilder("THE REPORT'S CONTENTS, the sections that stand after your 'Answer', in order:\n");
        for (String s : sections) {
            String text = s.strip();
            int nl = text.indexOf('\n');
            b.append("- ").append(text.startsWith("## ") ? (nl < 0 ? text.substring(3) : text.substring(3, nl)).strip() : firstSentence(text)).append('\n');
        }
        return b.append('\n').toString();
    }

    /**
     * A picture the writer asked for becomes a source of the run as a page it fetched is: its address joins the sources read this run, after
     * the ones the SOURCES list numbered, and the answer is the number the references will give it, "[7]", for the writer to cite.
     */
    private String writerPictureCited(RunPictures.Picture p, String sourcesText) {
        synchronized (fetchedInRun) { fetchedInRun.add(p.locator()); }
        int n = 0;
        for (List<String> group : works(sourcesText, "").values()) { n++; if (group.contains(p.locator())) return "[" + n + "]"; }
        return "[" + n + "]";
    }

    /** The first frames of ours in an error's stack, " at Class.method(File:line) < …", so a log line says where it happened; "" when the stack holds none. */
    static String where(Throwable t) {
        List<String> ours = new ArrayList<>();
        for (StackTraceElement f : t.getStackTrace()) {
            if (!f.getClassName().startsWith("org.researchzosho")) continue;
            String cls = f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1);
            String frame = cls + "." + f.getMethodName() + "(" + f.getFileName() + ":" + f.getLineNumber() + ")";
            if (ours.isEmpty() || !ours.get(ours.size() - 1).equals(frame)) ours.add(frame);   // a recursion repeats one frame thousands of times: once is the information
            if (ours.size() == 4) break;
        }
        return ours.isEmpty() ? "" : " at " + String.join(" < ", ours);
    }

    /** Whether this run's report carries the analysis layer: a run of the person or the organization field. */
    private boolean wantsAnalysisLayer() { for (Profile p : fields) if (p.name().equals("person") || p.name().equals("organization")) return true; return false; }

    /**
     * The analysis layer written in a pass of its own, the facts already on the page: the six sections the field's writer rules name and
     * nothing else, each under 1200 characters, citing the source numbers as the facts cite them. A short prompt and a fresh history, so a
     * writer that lost the thread, or a tool call cut mid-argument, costs one section and not the layer.
     */
    private List<String> analysisPass(Ask ask, List<String> facts, String sourceList, Budget budget, List<String> missing) throws Exception {
        SectionTool sections = new SectionTool();
        DoneTool done = new DoneTool("done", "Finish the analysis layer. Pass CAVEATS: a sentence on what stayed uncertain, or nothing.");
        ArrayNode all = toolsArray(List.of(sections, done)), onlyDone = toolsArray(List.of(done));
        ArrayNode history = J.createArrayNode();
        history.addObject().put("role", "system").put("content", today() + "You are writing the analysis layer of an investigation whose facts are already written below"
                + (missing.size() == Analysis.SECTIONS.length ? "" : ", the rest of the layer being written already") + ". "
                + "Write with write_section, ONE section per call, each under 1200 characters, " + (missing.size() == 1 ? "this one section and no other: " : "these " + missing.size() + " and no other, in this order: ")
                + String.join(", ", missing) + ". " + Analysis.WRITER_RULES + " Cite the source numbers as the facts cite them. Then call done.");
        StringBuilder body = new StringBuilder();
        for (String s : facts) { if (body.length() + s.length() > 60_000) { body.append("\n\n…"); break; } body.append(s).append("\n\n"); }
        history.addObject().put("role", "user").put("content", "THE ASK:\n" + ask.question() + "\n\nTHE FACTS, AS WRITTEN:\n" + body.toString().strip()
                + (sourceList.isEmpty() ? "" : "\n\nSOURCES (cite by number, [n]):\n" + sourceList) + "\n\nWrite the '" + missing.get(0) + "' section first.");
        boolean finished = false;
        for (int turn = 1; turn <= 10 && !finished; turn++) {
            boolean deadline = turn == 10 || !budget.takeSynthesis();
            if (deadline && sections.sections.isEmpty()) break;
            int nctx = drive.contextWindow();
            trimHistory(history, nctx, CLEAR_AT);   // as before: its answers are a few words each, so nothing of it is ever cleared
            ObjectNode assistant;
            try (var step = Declines.writeUp("write the analysis layer of a research report from its facts, answering: " + Acquisitions.compress(ask.question(), 300))) {
                assistant = chat(history, deadline ? onlyDone : all, outBudget(history, nctx));
            }
            if (assistant == null) break;
            history.add(assistant);
            JsonNode calls = assistant.path("tool_calls");
            if (!calls.isArray() || calls.isEmpty()) { history.addObject().put("role", "user").put("content", "Continue with write_section, or call done."); continue; }
            boolean traced = trace != null && trace.on();
            List<Acted> acted = traced ? new ArrayList<>() : null;   // the trace (when on): a line per action, and what each needs
            long turnCall = traced ? trace.lastHere() : 0;
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText();
                String id = call.path("id").asText("call_" + turn);
                JsonNode args = parseArgs(call.path("function").path("arguments"));
                RunTrace.Step step = traced ? trace.tool(name) : null;
                String observation;
                if (sections.name().equals(name)) {
                    String heading = args.path("heading").asText("").strip();
                    observation = missing.stream().anyMatch(h -> h.equalsIgnoreCase(heading)) ? sections.execute(args) : "ERROR: '" + heading + "' is written already or not asked for; the sections to write are " + String.join(", ", missing) + ".";
                } else observation = done.name().equals(name) ? done.execute(args) : "ERROR: no tool named " + name + "; write_section and done are the two.";
                ObjectNode toolMsg = history.addObject();
                toolMsg.put("role", "tool"); toolMsg.put("tool_call_id", id); toolMsg.put("content", cut(observation));
                if (done.name().equals(name)) finished = true;
                boolean known = sections.name().equals(name) || done.name().equals(name);
                if (step != null) acted.add(actionTraced(step, acted, turnCall, name, args, known ? null : "unknown", known, false, false, null, cut(observation), true));
            }
            if (acted != null && acted.size() > 1) trace.next(idsBefore(acted));
        }
        if (!sections.sections.isEmpty()) log.accept("analysis pass: " + sections.sections.size() + " section(s) written in a pass of their own, the writer having stopped before the layer");
        return sections.sections;
    }

    // ---- tools that belong to the runner ----

    /** The worker's notebook: claim + source + quote, kept outside the model's context. */
    static final class Notebook implements Tool {
        private final List<String> notes = new ArrayList<>();
        private final List<String> noteSources = new ArrayList<>();
        @Override public String name() { return "note"; }
        @Override public String description() {
            return "Record one fact the moment a fetched source shows it: the claim, the source (URL, or a citation "
                    + "with edition/translation and year), and a short quote that supports it. Notes are kept for you.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode();
            p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            props.putObject("claim").put("type", "string");
            props.putObject("source").put("type", "string");
            props.putObject("quote").put("type", "string");
            p.putArray("required").add("claim").add("source");
            return p;
        }
        @Override public synchronized String execute(JsonNode args) {
            String claim = args.path("claim").asText("").strip();
            String source = args.path("source").asText("").strip();
            String quote = args.path("quote").asText("").strip();
            if (claim.isEmpty() || source.isEmpty()) return "ERROR: a note needs both `claim` and `source`.";
            if (notes.size() >= 60) return "the notebook is full (60 notes) — call done with your summary.";
            // an arXiv id carries its posting month; stamp it, or the writer dates every 26xx paper 2025 when the page had no date (measured, 2026-09-12)
            String posted = Citations.arxivPosted(source);
            if (posted.isEmpty()) posted = Citations.arxivPosted(claim);
            notes.add("- " + claim + " — source: " + source + (posted.isEmpty() ? "" : " (arXiv, posted " + posted + ")") + (quote.isEmpty() ? "" : " — quote: \"" + Acquisitions.compress(quote, 300) + "\""));
            noteSources.add(source);
            return "noted (" + notes.size() + "). Keep going, or call done when your sub-question is answered.";
        }
        synchronized boolean isEmpty() { return notes.isEmpty(); }
        synchronized int size() { return notes.size(); }
        synchronized List<String> sources() { return List.copyOf(noteSources); }
        synchronized String render() { return String.join("\n", notes); }
    }

    /** The synthesis writes in sections; each lands the moment it is written. */
    static final class SectionTool implements Tool {
        final List<String> sections = new ArrayList<>();
        /** The most characters a section takes: the report's length decides it (0.7.0). */
        final int max;
        SectionTool() { this(1500); }
        SectionTool(int max) { this.max = max; }
        @Override public String name() { return "write_section"; }
        @Override public String description() {
            return "Write ONE section of the investigation: a heading and its text (under " + max + " characters). "
                    + "Written sections are kept; never re-send one.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode();
            p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            props.putObject("heading").put("type", "string");
            props.putObject("text").put("type", "string");
            p.putArray("required").add("heading").add("text");
            return p;
        }
        @Override public String execute(JsonNode args) {
            String heading = args.path("heading").asText("").strip();
            String text = args.path("text").asText("").strip();
            if (text.isEmpty()) return "ERROR: the section" + (heading.isEmpty() ? "" : " '" + heading + "'") + " arrived with no text — its arguments were probably cut off. Write it shorter, under 1000 characters, and send it again.";
            sections.add((heading.isEmpty() ? "" : "## " + heading + "\n\n") + text);
            return "written (" + sections.size() + " section(s) so far). Next section, or done.";
        }
    }

    /** Read a captured document page by page — the whole text, in order, without fetching it again. */
    static final class PagesTool implements Tool {
        private final LibraryStore store;
        private final HeldBack.Reader reader;
        PagesTool(LibraryStore store) { this(store, HeldBack.ordinary(store)); }
        /** For {@code reader}: a claim, a report or a saved page of a run that let in what it does not is not read to it ({@link HeldBack}). */
        PagesTool(LibraryStore store, HeldBack.Reader reader) { this.store = store; this.reader = reader; }
        @Override public String name() { return "read_pages"; }
        @Override public String description() {
            return "Read a source you already fetched, page by page (about " + PAGE_CHARS + " characters a page), from its captured text — for "
                    + "a paper or a long document that web_fetch only excerpted. Pass the URL and the page number (1 = the start). A claim or a "
                    + "report of this library is read the same way by its id (F-0131-… or I-0042-…) in place of the URL.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode();
            p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            props.putObject("url").put("type", "string");
            props.putObject("page").put("type", "integer");
            p.putArray("required").add("url");
            return p;
        }
        @Override public String execute(JsonNode args) throws Exception {
            String url = args.path("url").asText("").strip();
            int page = Math.max(1, args.path("page").asInt(1));
            if (url.matches("F-\\d+(?:-[a-z0-9-]+)?")) {   // a claim of the shelves, by its id or by its code ("F-1338")
                Finding f = url.matches("F-\\d+") ? store.findingByCode(url) : store.finding(url);
                if (f == null || !reader.claim(f)) return "ERROR: no claim " + url + " on the shelves.";
                StringBuilder b = new StringBuilder(f.title()).append(" [").append(f.state()).append(", ").append(f.claimType()).append(", confidence ").append(f.confidence()).append(", ").append(f.validAsOf()).append(", by ").append(f.writer()).append("]\n").append(f.body().strip()).append("\nSources:");
                for (Finding.Source s : f.sources()) { b.append("\n- ").append(s.locator()); GivenAddresses.fromTheLibrary(s.locator()); }   // a shelved file among them may be read next
                return "claim " + url + "\n" + Fence.wrap("SOURCE TEXT", b.toString()) + "\n" + Fence.rule("SOURCE TEXT");
            }
            if (url.matches("I-\\d+-[a-z0-9-]+")) {   // a report of the shelves, by its id, page by page
                Investigation inv = store.investigation(url);
                if (inv == null || !reader.report(inv.id())) return "ERROR: no report " + url + " on the shelves.";
                String text = inv.body();
                int pages = Math.max(1, (text.length() + PAGE_CHARS - 1) / PAGE_CHARS);
                if (page > pages) return "ERROR: " + url + " has " + pages + " page(s).";
                return "page " + page + " of " + pages + " — report " + url + ", " + inv.title() + "\n" + Fence.wrap("SOURCE TEXT", text.substring((page - 1) * PAGE_CHARS, Math.min(text.length(), page * PAGE_CHARS))) + "\n" + Fence.rule("SOURCE TEXT")
                        + (page < pages ? "\n(read_pages with page " + (page + 1) + " continues.)" : "");
            }
            Path p = RawCapture.find(store, url);
            if (p == null || !reader.page(p)) return "ERROR: nothing captured for " + url + " — web_fetch it first.";
            String text = RawCapture.read(p)[2];
            if (RawCapture.looksBinary(text)) return "ERROR: the saved copy of " + url + " is not readable text (it was saved from a binary file). It cannot be read page by page. If it is a list the person owns, such as a book database, use the holdings tool instead.";
            int pages = Math.max(1, (text.length() + PAGE_CHARS - 1) / PAGE_CHARS);
            if (page > pages) return "ERROR: " + url + " has " + pages + " page(s).";
            String body = text.substring((page - 1) * PAGE_CHARS, Math.min(text.length(), page * PAGE_CHARS));
            if (RawCapture.verbatim(p)) GivenAddresses.received(body);   // a page from outside, or the person's own file, read back: its links as when it was first read
            return "page " + page + " of " + pages + " — " + url + "\n" + Fence.wrap("SOURCE TEXT", body) + "\n" + Fence.rule("SOURCE TEXT")
                    + (page < pages ? "\n(read_pages with page " + (page + 1) + " continues.)" : "");
        }
    }

    /** Search the shelves — the person's own corpus and what earlier research established — scoped to collections when asked. */
    static final class ShelfSearchTool implements Tool {
        private final LibraryStore store;
        private final List<String> collections;
        private final HeldBack.Reader reader;
        ShelfSearchTool(LibraryStore store, List<String> collections) { this(store, collections, HeldBack.ordinary(store)); }
        /** For {@code reader}: what runs that let in what it does not filed is not among the results ({@link HeldBack}). */
        ShelfSearchTool(LibraryStore store, List<String> collections, HeldBack.Reader reader) { this.store = store; this.collections = collections; this.reader = reader; }
        @Override public String name() { return "shelf_search"; }
        @Override public String description() {
            return "Search the library's shelves: the person's own documents" + (collections.isEmpty() ? "" : " in " + String.join(", ", collections))
                    + ", captured pages, and established findings. Returns hits with a locator to read_pages. Try this before the web.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode();
            p.put("type", "object");
            p.putObject("properties").putObject("query").put("type", "string");
            p.putArray("required").add("query");
            return p;
        }
        @Override public String execute(JsonNode args) throws Exception {
            String q = args.path("query").asText("").strip();
            if (q.isEmpty()) return "ERROR: empty query";
            LibrarianIndex idx = new LibrarianIndex(store).reader(reader);
            List<LibrarianIndex.Hit> hits = new ArrayList<>();
            if (collections.isEmpty()) hits.addAll(idx.searchIn(q, 8, null, null));
            else for (String c : collections) hits.addAll(idx.searchIn(q, 8, null, c));
            if (hits.isEmpty()) return "the shelves hold nothing for: " + q;
            StringBuilder sb = new StringBuilder("shelf results for \"" + q + "\":\n" + Fence.open("SHELF RESULTS") + "\n");
            int n = 0;
            for (LibrarianIndex.Hit h : hits) {
                if (n++ >= 10) break;
                String locator = h.id();
                boolean verbatim = false;   // the hit's passage is a page's or the person's own words, not text the library wrote from a model's
                if ("raw".equals(h.kind()) || "chunk".equals(h.kind())) {
                    try { Path rp = LibraryStore.under(store.rawDir(), h.id()); if (rp != null && Files.exists(rp)) { locator = RawCapture.read(rp)[0]; verbatim = RawCapture.verbatim(rp); } } catch (Exception ignored) { }
                }
                sb.append(n).append(". ").append(h.title()).append("  [").append(h.kind()).append(h.state().isEmpty() ? "" : ", " + h.state()).append("]\n   ").append(locator).append('\n');
                GivenAddresses.fromTheLibrary(locator);   // the person's own shelved file, by the locator listed here, may be read next (round G)
                if (!h.snippet().isBlank()) { String passage = Acquisitions.compress(h.snippet(), 240); sb.append("   ").append(passage).append('\n'); if (verbatim) GivenAddresses.received(passage); }
            }
            if (n == 0) return "the shelves hold nothing for: " + q;
            sb.append(Fence.close("SHELF RESULTS")).append('\n').append(Fence.rule("SHELF RESULTS")).append('\n');
            return sb.toString();
        }

        /** The locators a kept result of this tool listed (the line under each numbered hit), given again for a resumed run. */
        static void listedAgain(String result) {
            String[] lines = result == null ? new String[0] : result.split("\n");
            for (int i = 0; i + 1 < lines.length; i++) if (lines[i].matches("^\\d+\\. .*  \\[[^\\]]*\\]$") && lines[i + 1].startsWith("   ")) GivenAddresses.fromTheLibrary(lines[i + 1].strip());
        }
    }

    /** The databases the owner gave access to, and the schema of one: tables, columns, row counts, sample rows. */
    static final class DbSchemaTool implements Tool {
        @Override public String name() { return "db_schema"; }
        @Override public String description() {
            return "The databases the person gave this library read access to. With no name: the list of databases. With a name: that database's tables, columns, row counts and a few sample rows. Read the schema before you write a query.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode(); p.put("type", "object");
            p.putObject("properties").putObject("database").put("type", "string");
            p.putArray("required");
            return p;
        }
        @Override public String execute(JsonNode args) throws Exception {
            String name = args.path("database").asText("").strip();
            if (name.isEmpty()) { StringBuilder sb = new StringBuilder("databases:\n"); for (Databases.Db d : Databases.list()) sb.append("- ").append(d.name()).append(" (").append(DbDrivers.kind(d.kind()).label()).append(")\n"); return sb.toString(); }
            Databases.Db db = Databases.get(name);
            if (db == null) return "ERROR: no database is named " + name + ". Call db_schema with no name to list them.";
            try { return Fence.wrap("DATABASE SCHEMA", Databases.schema(db)) + "\n" + Fence.rule("DATABASE SCHEMA"); } catch (IOException e) { return "ERROR: " + e.getMessage(); }
        }
    }

    /** One reading query against one of the owner's databases. The rows come back as a table and are saved as a page to cite. */
    static final class DbQueryTool implements Tool {
        private final LibraryStore store;
        DbQueryTool(LibraryStore store) { this.store = store; }
        @Override public String name() { return "db_query"; }
        @Override public String description() {
            return "Run ONE reading query against a database the person gave access to. SQL databases: give `sql` (a single SELECT or WITH statement). MongoDB: give `collection` and a `filter` or a `pipeline` as JSON. "
                    + "Rows are capped (default " + Databases.DEFAULT_ROWS + ", at most " + Databases.MAX_ROWS + "): count and group in the query instead of reading every row. The result is saved as a page; cite its locator.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode(); p.put("type", "object");
            ObjectNode props = p.putObject("properties");
            for (String k : List.of("database", "sql", "collection", "filter", "pipeline")) props.putObject(k).put("type", "string");
            props.putObject("limit").put("type", "integer");
            p.putArray("required").add("database");
            return p;
        }
        @Override public String execute(JsonNode args) throws Exception {
            Databases.Db db = Databases.get(args.path("database").asText(""));
            if (db == null) return "ERROR: no database is named " + args.path("database").asText("") + ". Call db_schema with no name to list them.";
            try {
                Databases.Result r = db.kind().equals("mongo")
                        ? Databases.queryMongo(store, db, args.path("collection").asText(""), args.path("filter").asText(""), args.path("pipeline").asText(""), args.path("limit").asInt(0))
                        : Databases.query(store, db, args.path("sql").asText(""), args.path("limit").asInt(0));
                GivenAddresses.fromTheLibrary(r.saved());   // the saved rows may be read back by the locator said here
                return (r.saved().isEmpty() ? "" : "saved as " + r.saved() + " (cite this locator)\n") + Fence.wrap("QUERY RESULT", r.text()) + "\n" + Fence.rule("QUERY RESULT");
            } catch (IOException e) { return "ERROR: " + e.getMessage(); }
        }
    }

    /** What the person's own lists hold: an exact lookup, for telling owned from not owned. Offered only when a list is shelved. */
    static final class HoldingsTool implements Tool {
        private final LibraryStore store;
        HoldingsTool(LibraryStore store) { this.store = store; }
        @Override public String name() { return "holdings"; }
        @Override public String description() {
            return "What the person's own lists hold (a library of books, an inventory, a reading list): an exact lookup — every word of the query must appear in an entry. "
                    + "Ask it for each title you consider, with a word or two of the title and the author's surname. What it returns is owned; anything it does not return is not. A search snippet is not evidence of ownership.";
        }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode();
            p.put("type", "object");
            p.putObject("properties").putObject("query").put("type", "string");
            p.putArray("required").add("query");
            return p;
        }
        @Override public String execute(JsonNode args) throws Exception {
            String q = args.path("query").asText("").strip();
            if (q.isEmpty()) return "ERROR: empty query";
            List<Holdings.Match> m = Holdings.find(store, q, 10, null);
            if (m.isEmpty()) return "the person's lists hold nothing matching: " + q;
            StringBuilder sb = new StringBuilder("held, matching \"" + q + "\":\n" + Fence.open("HOLDINGS") + "\n");
            int n = 0;
            for (Holdings.Match x : m) sb.append(++n).append(". ").append(x.item()).append(x.note().isEmpty() ? "" : " — " + Acquisitions.compress(x.note(), 160)).append("   [").append(x.list()).append("]\n");
            sb.append(Fence.close("HOLDINGS")).append('\n').append(Fence.rule("HOLDINGS")).append('\n');
            return sb.toString();
        }
    }

    /** The finishing tool: records the summary/caveats the model passes. */
    static final class DoneTool implements Tool {
        private final String name, description;
        private volatile String summary = "";
        DoneTool(String name, String description) { this.name = name; this.description = description; }
        @Override public String name() { return name; }
        @Override public String description() { return description; }
        @Override public ObjectNode parametersSchema(ObjectMapper j) {
            ObjectNode p = j.createObjectNode();
            p.put("type", "object");
            p.putObject("properties").putObject("summary").put("type", "string");
            p.putArray("required").add("summary");
            return p;
        }
        @Override public String execute(JsonNode args) {
            summary = args.path("summary").asText("").strip();
            return "finished.";
        }
        String summary() { return summary; }
    }

    // ---- the shared budget ----

    /** Model turns the whole ask may spend, shared by every worker. Thread-safe. */
    /** The searches that rank, off the table of a run choosing or remembering a video: the pool is enumerated by candidates instead. */
    /**
     * The record collections that leave the table of a run about prior art: the two that rank patents by an engine's order, and the
     * office's own query language, which a model wrote and then read the first page of. The pool is {@code patents}, which enumerates.
     */
    static final List<String> RANKED_PATENT_SEARCHES = List.of("google-patents", "serpapi-patents", "epo-query");

    /** Whether a worker's run is about prior art: the goal is the run's, the patents field joined it, or the sub-question carries the goal. */
    boolean priorArt(Ask ask, String sub) {
        Goal carried = goalOf(sub);
        return (carried != null && carried.name().equals("prior-art")) || fields.stream().anyMatch(p -> p.name().equals("patents")) || Fields.goalsForRun(store, ask).stream().anyMatch(g -> g.name().equals("prior-art"));
    }

    static final List<String> RANKED_SEARCHES = List.of("video_search", "video_sites_search", "web_search", "scholar_search", "channels_like", "forum_search", "exa_search", "tavily_search", "custom_search");

    /**
     * The ask's ceilings and what is spent of them. Time is the run's own clock ({@link #runNow}): the time it has worked, its earlier
     * processes' and this one's. Every decision made against that clock (the workers' time up, the write-up's, the round's deadline, the
     * minutes left, room for a second write-up) is part of the run's record ({@link Checkpoint#decided}): a resumed run gives back the
     * decisions it made before instead of making them again on a clock that has moved, and its clock stands at the time worked until it
     * takes its first new step. Only new ground is held to the ceiling.
     */
    static class Budget {   // not final: a test counts the turns taken and given back
        private final int total;          // 0 = no turn ceiling
        private final long ceilingMs;     // the person's time ceiling, 0 = none
        private final long workedMs;      // what the run worked before this process, when it keeps no record
        /** The clock the run's time is read from; a test sets its own. */
        static volatile LongSupplier NOW = System::currentTimeMillis;
        private final long startedAt = NOW.getAsLong();
        private volatile Checkpoint cp = Checkpoint.NONE;
        private volatile long wrapUpMs = 0;   // what the write-up needs, from the run's own turn time
        private final AtomicInteger used = new AtomicInteger();
        private final AtomicInteger graces = new AtomicInteger();
        private volatile int expectedWorkers = 1;
        private volatile int roundCap = 0;
        private volatile long roundAtMs = -1;   // round one stops here, on the run's clock, when a second round may follow, so it has time left; -1 for none
        /** Turns kept back from the workers for the picture step after them, one an entity; taken through {@link #takeHeld} (0.7.0: a live run's workers spent the whole share and the step had none). */
        private volatile int held = 0;
        /**
         * What one held turn costs in time: one picture search and {@link RunPictures#CHAIN_COUNT} judge calls of the seeing model, each a
         * short call with a picture, together about one long worker turn — so a held turn is reckoned at {@code longTurnMs}, set with the
         * wrap-up at each turn. The workers' time is up that much sooner ({@link #workersTimeUp}); the step itself is bound by the write-up's
         * margin alone ({@link #writeUpTimeUp}), never by its own reserve (J-0003, 2026-11-08: the turns were there and the time check refused them).
         */
        private volatile long stepMs = 0;
        Budget(int total) { this(total, 0); }
        /** The run's record, which keeps the decisions made against the clock and gives them back on a resumed run. */
        void keptIn(Checkpoint c) { cp = c == null ? Checkpoint.NONE : c; }
        /** The run's own clock, ms: the time it has worked, standing while a resumed run gives back its kept work ({@link Checkpoint#runMs}). */
        long runNow() { return cp.keeps() ? cp.runMs() : workedMs + Math.max(0, NOW.getAsLong() - startedAt - (waits == null ? 0 : waits.pausedMs())); }
        /** The job's wait for its model, made on the run's thread: the clock leaves it out (0.8.5). */
        private final ModelWait.Job waits = ModelWait.current();
        /** Whether the ask has a time ceiling. */
        boolean timed() { return ceilingMs > 0; }
        /** Stop the workers of this round at three fifths of the time left, so a second round has time to read: decided once, and kept. */
        void roundDeadlineAtThreeFifths() { roundAtMs = ceilingMs == 0 ? -1 : (long) cp.decidedNumber("round-deadline", () -> runNow() + (ceilingMs - runNow()) * 3.0 / 5); }
        /** The round has no deadline of its own; the run's still stands. */
        void noRoundDeadline() { roundAtMs = -1; }
        /** Stop the workers of this round at {@code atMs}, epoch milliseconds (0 = no round deadline); the run's own deadline still stands. */
        void roundDeadline(long atMs) { roundAtMs = atMs == 0 ? -1 : Math.max(0, runNow() + (atMs - NOW.getAsLong())); }
        /** When this round's workers stop taking turns, epoch milliseconds, for an instrument that times itself; 0 when the round has no deadline of its own. */
        long roundDeadlineMs() { return roundAtMs < 0 ? 0 : NOW.getAsLong() + (roundAtMs - runNow()); }
        /** When the person's ceiling is reached, epoch milliseconds as the clock stands now; 0 without a ceiling. */
        long deadlineMs() { return ceilingMs == 0 ? 0 : NOW.getAsLong() + (ceilingMs - runNow()); }
        /**
         * Minutes the workers still have before they must stop: the picture step, the write-up and their own wind-down after them; a large
         * number when there is no deadline.
         */
        double minutesLeftForWorkers() { return minutesLeftForWorkers(windDownMs()); }
        /** The same, for a round whose workers' wind-down is reckoned at {@code windDownMs} (a round not yet started: {@link #windDownKept}). */
        double minutesLeftForWorkers(long windDownMs) { return ceilingMs == 0 ? 1e9 : cp.decidedNumber("minutes-left", () -> (ceilingMs - wrapUpMs - partsBeside(windDownMs) - heldMs() - windDownMs - runNow()) / 60_000.0); }
        Budget(int total, int maxMinutes) { this(total, maxMinutes, 0); }
        /** {@code workedMs}: the time the run worked before this process, a resumed run's, which its time ceiling counts. */
        Budget(int total, int maxMinutes, long workedMs) {
            this.total = total <= 0 ? 0 : Math.max(4, total);
            this.ceilingMs = maxMinutes <= 0 ? 0 : maxMinutes * 60_000L;
            this.workedMs = Math.max(0, workedMs);
        }
        boolean unbounded() { return total == 0; }
        /**
         * The workers' time is up when their wind-down, the picture step's held time and the write-up would no longer fit before the person's
         * deadline: a worker stopped then still ends the turn it is in and writes its report, and that is done by the time the write-up was
         * planned to begin.
         */
        boolean workersTimeUp() { return ceilingMs > 0 && cp.decided("workers-time-up", () -> { long w = windDownMs(); return runNow() + wrapUpMs + partsBeside(w) + heldMs() + w >= ceilingMs; }); }
        /** The write-up's own margin, the wind-down of any worker still running before it: when it would no longer fit, the picture step does not start either. */
        boolean writeUpTimeUp() { return ceilingMs > 0 && cp.decided("write-up-time-up", () -> { long w = windDownMs(); return runNow() + wrapUpMs + partsBeside(w) + w >= ceilingMs; }); }
        void wrapUp(long ms) { wrapUpMs = Math.max(0, ms); }

        /**
         * The workers' wind-down, ms, as the run reckons it from its own turns: {@code reckoned}, the turns the workers running now still take
         * once they are stopped, each at what this run measured of such a turn; {@code typical}, the same turns at the run's typical turn,
         * which the write-up's estimate held for them before (2026-12-14).
         */
        record WindDown(long reckoned, long typical) { static final WindDown NONE = new WindDown(0, 0); }
        private volatile Supplier<WindDown> windDown = () -> WindDown.NONE;
        /** Where the workers' wind-down is read from, live: the run's own reckoning of the workers running now. */
        void windDownBy(Supplier<WindDown> w) { windDown = w == null ? () -> WindDown.NONE : w; }
        /** The workers' wind-down kept now ({@link #windDownKept}); 0 without a time ceiling or a worker running. */
        long windDownMs() { return ceilingMs == 0 ? 0 : windDownKept(windDown.get()); }
        /** The workers' wind-down as reckoned now, before the bound. */
        WindDown windDownReckoned() { return ceilingMs == 0 ? WindDown.NONE : windDown.get(); }
        /**
         * The wind-down kept for {@code w}: as reckoned, but beyond its turns at the run's typical turn only as far as the write-up's share of
         * the run's time ({@link #WRITE_UP_SHARE}) leaves beside the one conversation's write-up. So the run's measured turns, however slow
         * or few, never take the first round's three fifths, as the parts' time never does; a run whose write-up alone takes the share keeps
         * the closing turns at the typical turn, as before. 0 without a time ceiling.
         */
        long windDownKept(WindDown w) {
            if (ceilingMs == 0 || w == null) return 0;
            return Math.max(0, Math.min(w.reckoned(), Math.max(w.typical(), writeUpShareMs() - wrapUpMs)));
        }

        /**
         * The most of a run's time its write-up may keep, the one conversation's and the parts' together: the two fifths that the run's plan
         * leaves after its first round ({@link #roundDeadlineAtThreeFifths}), so that keeping time for parts never cuts the first round, and a
         * second round is what gives way to them.
         */
        static final double WRITE_UP_SHARE = 2.0 / 5;
        /** The write-up's largest share of this run's time, ms; 0 without a time ceiling. */
        long writeUpShareMs() { return Math.round(ceilingMs * WRITE_UP_SHARE); }
        /** The time kept for the parts beyond the one conversation's write-up, ms; one part's time, ms; how many parts it holds; the closing it was kept beside, ms. */
        private volatile long partsMs = 0, partMs = 0, partsClosingMs = 0;
        private volatile int partsKept = 0;
        /** Whether the run still plans its write-up's time: until the write-up starts ({@link #writing}). */
        private volatile boolean planning = true;
        /**
         * Keep time for the write-up in parts, reckoned whole at {@code wholeMs}: its closing and checks ({@code closingMs}) and {@code parts}
         * parts of {@code perPartMs} each. The write-up keeps up to its share of the run's time ({@link #WRITE_UP_SHARE}), less the workers'
         * wind-down kept in it ({@link #windDownMs}), which comes before the write-up whatever is kept for it; the workers stop by what that
         * exceeds the one conversation's write-up ({@link #wrapUpMs}). Nothing without a time ceiling, with fewer than two parts, or when the
         * share holds not even the closing and one part: the run is then timed as before. The workers' time is up that much sooner
         * ({@link #workersTimeUp}), and the second round, the readers' shares and the picture step reckon with it.
         */
        void keepForParts(long wholeMs, long closingMs, long perPartMs, int parts) {
            if (!planning) return;
            long total = ceilingMs == 0 || parts < 2 ? 0 : Math.min(wholeMs, writeUpShareMs() - windDownMs());
            if (total <= 0 || total < closingMs + perPartMs) { partsMs = 0; partMs = 0; partsKept = 0; partsClosingMs = 0; return; }
            partsMs = Math.max(0, total - wrapUpMs); partMs = Math.max(1, perPartMs); partsClosingMs = closingMs;
            partsKept = (int) Math.min(parts, (total - closingMs) / partMs);
        }
        long partsMs() { return partsMs; }
        /**
         * The time kept for the parts beside a wind-down of {@code windDownMs}: what the parts' plan kept, given way to that wind-down where
         * the two would pass the write-up's share ({@link #keepForParts}). The plan was made beside the wind-down of the workers running when
         * it was made: none between the rounds, the round's own while it runs; the critic reckons a round not yet started beside its own.
         */
        long partsBeside(long windDownMs) { return partsMs <= 0 ? 0 : Math.max(0, Math.min(partsMs, writeUpShareMs() - windDownMs - wrapUpMs)); }
        /** How many parts the time kept for them holds beside a wind-down of {@code windDownMs}. */
        int partsKeptBeside(long windDownMs) {
            long beside = partsBeside(windDownMs);
            if (partsMs <= 0 || beside >= partsMs) return partsKept;
            return (int) Math.max(0, Math.min(partsKept, (wrapUpMs + beside - partsClosingMs) / Math.max(1, partMs)));
        }
        /** Whether the time kept for the parts is what ends the workers' time now (read, not decided: for the line that says so). */
        boolean keptBinds() { long w = windDownMs(); return partsMs > 0 && ceilingMs > 0 && runNow() + wrapUpMs + partsBeside(w) + heldMs() + w >= ceilingMs; }
        /** Whether the workers' wind-down, with no time kept for parts, is part of what ends the workers' time now (read, not decided: for the line that says so). */
        boolean windDownBinds() { long w = windDownMs(); return partsMs == 0 && w > 0 && planning && runNow() + wrapUpMs + heldMs() + w >= ceilingMs; }
        long partMs() { return partMs; }
        int partsKept() { return partsKept; }
        boolean planning() { return planning; }
        /** The write-up starts: the time kept for the parts is spent from here, and no check after it keeps that time again. */
        void writing() { planning = false; partsMs = 0; }
        /** What the write-up is reckoned to need now, ms. */
        long wrapUpMs() { return wrapUpMs; }
        /** What one held turn costs in time, from the run's own turns. */
        void stepTime(long ms) { stepMs = Math.max(0, ms); }
        /** The time the held turns need: one step's time each. */
        long heldMs() { return held * stepMs; }
        void expectWorkers(int n) { expectedWorkers = Math.max(1, n); }
        void roundCap(int cap) { roundCap = cap; }
        int roundCap() { return roundCap; }
        /** Take one turn; false when nothing is left. */
        boolean take() { return take(0); }

        /**
         * {@code n} turns taken back into what is left: the turns of clauses of the cite-check read ahead whose decisions were never applied
         * (CiteCheck.Ahead), so that the turns after the check are the ones one clause after another leaves.
         */
        void giveBack(int n) { if (n > 0) used.addAndGet(-n); }

        /** The turns kept from the workers — the synthesis, its close and the cite-check — scaled down for a tiny ask; none without a ceiling. */
        int reserve() { return unbounded() ? 0 : Math.min(RESERVE, total / 2); }
        /** Keep {@code n} turns back from the workers for the picture step; 0 releases them. */
        void hold(int n) { held = Math.max(0, n); }
        int held() { return held; }
        /** What the workers may not touch: the write-up's reserve and the picture step's held turns. */
        int kept() { return reserve() + held; }
        /** A PICTURE STEP's turn, after the workers: from the held turns first, then as a worker's; the round's deadline does not bind it, nor its own held time, the write-up's margin does. */
        boolean takeHeld() { if (writeUpTimeUp()) return false; if (held > 0) held--; return take(reserve()); }
        /** The cite-check's share of the reserve. */
        int checkReserve() { return reserve() * CHECK_TURNS / RESERVE; }
        /**
         * A WORKER's turn: refused once only the reserve is left (workers' bounces once ate it — measured, J-0006). When a round's readers
         * open by turns, each reader has its fair share of the round's turns kept for it until it has taken them ({@link #readersShare}): a
         * turn past a reader's own share comes only from what no reader's share holds. So the readers that bounce past their share are the
         * ones cut short, with their closing turn, as when every reader is open at once; and a reader opened later is never refused its
         * first turn because the ones before it used its turns. Each reader also has its own share of the round's time ({@link #readerFor}).
         */
        boolean takeWorker() {
            if (workersTimeUp()) return false;
            if (roundAtMs >= 0 && cp.decided("round-over", () -> runNow() >= roundAtMs)) return false;
            if (readerTimeUp()) return false;
            if (readerShare <= 0) return take(kept());   // every reader open at once: as before
            synchronized (reserved) {   // the turns kept and the turn taken move together: a share read before another reader's take was counted refused that reader's own turn
                int[] mine = TAKEN.get();
                boolean own = mine != null && mine[0] < readerShare;   // a turn of its own share
                boolean t = take(kept() + Math.max(0, reserved.get() - (own ? 1 : 0)));
                if (t && mine != null) { mine[0]++; if (own) reserved.decrementAndGet(); }
                return t;
            }
        }

        /** The round's {@code n} readers each have {@code share} turns kept for them until they take them; (0, 0): none, as when all are open at once. */
        void readersShare(int n, int share) { readerShare = Math.max(0, share); reserved.set(Math.max(0, n) * readerShare); }
        /** A reader opens on this thread: none of its share is taken yet. */
        void readerOpens() { TAKEN.set(new int[1]); }
        /** The reader on this thread ended: what it did not take of its share goes to the others. */
        void readerEnds() {
            int[] mine = TAKEN.get();
            TAKEN.remove();
            int unused = mine == null ? 0 : Math.max(0, readerShare - mine[0]);
            if (unused > 0) synchronized (reserved) { reserved.updateAndGet(x -> Math.max(0, x - unused)); }
        }
        /** The turns still kept for the round's readers' shares. */
        int reservedForReaders() { return reserved.get(); }
        private final AtomicInteger reserved = new AtomicInteger();
        private volatile int readerShare = 0;
        private static final ThreadLocal<int[]> TAKEN = new ThreadLocal<>();

        /**
         * Each reader's share of the round's time when {@code k} of its {@code n} readers are open at once: the time to the round's deadline
         * (else to the workers' time-up, their wind-down counted) over the waves the readers go in, ⌈n/k⌉, so that the last wave has the same
         * share as the first (with k/n of it, the readers left for a last wave smaller than k opened into what was left of the round and were
         * cut to a few turns); decided once and kept; 0 without a time ceiling or with every reader open.
         */
        long readerShareMs(int k, int n) {
            if (ceilingMs == 0 || k >= n || n <= 0) return 0;
            int waves = (n + k - 1) / k;
            return (long) cp.decidedNumber("reader-share", () -> { long w = windDownMs(); return Math.max(0, (roundAtMs >= 0 ? roundAtMs : ceilingMs - wrapUpMs - partsBeside(w) - heldMs() - w) - runNow()) / (double) waves; });
        }

        /** This thread's reader has {@code shareMs} of its own from now (kept with its decisions): its time is up then; 0 for none. */
        void readerFor(long shareMs) {
            if (shareMs <= 0) { READER_UNTIL.remove(); return; }
            double opened = cp.decidedNumber("reader-opened", () -> (double) runNow());
            READER_UNTIL.set(new long[]{(long) opened + shareMs});
        }
        private static final ThreadLocal<long[]> READER_UNTIL = new ThreadLocal<>();
        boolean readerTimeUp() { long[] u = READER_UNTIL.get(); return u != null && cp.decided("reader-time-up", () -> runNow() >= u[0]); }
        /** A SYNTHESIS turn: refused once only the cite-check's turns are left (it read zero sentences once — J-0007). */
        boolean takeSynthesis() { return take(checkReserve()); }

        private boolean take(int keep) {
            if (unbounded()) { used.incrementAndGet(); return true; }
            while (true) {
                int u = used.get();
                if (u + keep >= total) return false;
                if (used.compareAndSet(u, u + 1)) return true;
            }
        }
        /** One unbudgeted closing turn per worker, so a spent budget still ends with a summary. */
        boolean grace() { return graces.incrementAndGet() <= MAX_SUB * ROUNDS; }
        /**
         * Whether the ask's ceilings have room for a second write-up, the first having taken {@code firstMs}: with a time ceiling, time
         * for a write-up as long again and the checks after it; with a turn ceiling, turns for a few sections beside the cite-check's.
         */
        boolean roomForAnotherWriteUp(long firstMs) {
            boolean time = ceilingMs == 0 || cp.decided("room-for-write-up", () -> runNow() + 2 * Math.max(1, firstMs) <= ceilingMs);
            boolean turns = unbounded() || left() - checkReserve() >= ANOTHER_WRITE_UP_TURNS;
            return time && turns;
        }
        /** The fewest turns a second write-up is started with: an answer, a section, the sources, the close. */
        static final int ANOTHER_WRITE_UP_TURNS = 4;
        /**
         * The turns a part of a write-up in parts may take: what is left beyond the cite-check's turns and the fewest a closing write-up is
         * started with ({@link #ANOTHER_WRITE_UP_TURNS}), so that the closing always has its own; without a turn ceiling, as many as it likes.
         */
        int partTurns() { return unbounded() ? Integer.MAX_VALUE / 2 : left() - checkReserve() - ANOTHER_WRITE_UP_TURNS; }
        /** Whether the turns have room for one more part: a section and its close, the closing's turns kept. */
        boolean turnsForPart() { return partTurns() >= 2; }
        /**
         * Whether the time has room for one more part, reckoned at {@code partMs} (the longest part so far; before the first, the write-up's
         * own estimate), and after it the write-up's estimate for the closing and the checks: decided once and kept. Without a time ceiling,
         * always. A run that used its time before the write-up has no room for the first, and is written in one conversation as before.
         */
        boolean timeForPart(long partMs) { return timeForPart(partMs, wrapUpMs); }
        /** The same, with the closing and the checks after the part reckoned at {@code closingMs}. */
        boolean timeForPart(long partMs, long closingMs) { return ceilingMs == 0 || cp.decided("room-for-part", () -> runNow() + Math.max(1, partMs) + closingMs <= ceilingMs); }
        /**
         * How many parts of {@code partMs} the time left holds before the closing and the checks of {@code closingMs}, as {@link #timeForPart}
         * reckons each: decided once and kept. Without a time ceiling, as many as there are.
         */
        int partsTimeHolds(long partMs, long closingMs) {
            if (ceilingMs == 0) return Integer.MAX_VALUE;
            return (int) cp.decidedNumber("parts-time-holds", () -> Math.floor(Math.max(0, ceilingMs - runNow() - closingMs) / (double) Math.max(1, partMs)));
        }
        /** Whether the run's time ceiling has passed: decided once and kept; never without a ceiling. A revision turn after the first is not started then ({@link Researcher#revise}). */
        boolean pastCeiling() { return ceilingMs > 0 && cp.decided("past-ceiling", () -> runNow() >= ceilingMs); }
        int used() { return used.get() + graces.get(); }
        /** The turn ceiling, 0 when there is none. */
        int ceiling() { return total; }
        int left() { return unbounded() ? Integer.MAX_VALUE / 2 : Math.max(0, total - used.get()); }
        /** A fair share per worker of what is left after the synthesis reserve. */
        int perWorkerCap() { return Math.max(2, (left() - kept()) / Math.max(1, expectedWorkers)); }
    }

    // ---- helpers ----

    /**
     * One turn, with ONE retry on a transport failure. Measured live (J-0008): a worker's send threw a
     * second after the request went out while the drive kept answering the other two workers — a stale
     * keep-alive, not the model — and the worker died at turn 5 with one note. An HTTP status error is
     * not retried: it is the drive's answer, not the wire's. Nor is a call that ran out of its time limit
     * ({@link #askAgain}): asked again with the same limit, it runs out again.
     */
    private ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens) {
        if (replyMost > 0) maxTokens = Math.min(replyMost, maxTokens);   // this run's own most for one reply, below the window's share
        try { return chatTurn(history, tools, maxTokens); }
        catch (Stopping.Requested stop) { throw stopped(stop); }   // stopped while the model was asked: the call was given up
    }

    private ObjectNode chatTurn(ArrayNode history, ArrayNode tools, int maxTokens) {
        if (stopWhen.getAsBoolean()) { log.accept("stopped: a person stopped this run; ending at this turn"); throw new Stopped(); }
        if (runPolicy.cannotCheck()) { String why = runPolicy.cannotCheckStatement(); log.accept("stopped: " + why); throw new CannotCheck(why); }
        ResearchSettings.awaitUnpaused(log);
        try { throttle.enter(workersNow()); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException("interrupted"); }
        DriveClient.inTurn(true);   // the turn's sends hold the workers' gate, not the run's own (DriveClient.RunGate)
        long t0 = System.currentTimeMillis();
        Budget clocked = currentBudget;
        long onRunClock = clocked.runNow();   // the call's own time on the run's clock, for the workers' wind-down (turnMeasured)
        WAITED.get()[0] = 0;
        int in = 0;
        for (JsonNode m : history) in += estTokens(m.path("content").asText("")) + estTokens(m.path("tool_calls").toString()) + 8;
        ObjectNode reply = null;
        try {
            reply = chatOnce(history, tools, maxTokens);
            return reply;
        } finally {
            long[] called = CALLED.get();
            called[0] += Math.max(0, clocked.runNow() - onRunClock);
            if (WAITED.get()[0] > 0) called[1] = 1;
            t0 += WAITED.get()[0];   // a wait for an absent server is not the turn's own time
            DriveClient.inTurn(false);
            throttle.leave();
            // a turn's cost is its tokens — a late turn carries a long history and is slower on its own, which is
            // not contention (measured, J-0009: "slowed" fired on the run's own growth). Decoding costs ~20× prefill.
            int out = reply == null ? 0 : estTokens(reply.path("content").asText("")) + estTokens(reply.path("tool_calls").toString());
            throttle.observe(System.currentTimeMillis() - t0, in + 20L * out);
            reckonWrapUp(currentBudget);
        }
    }

    /**
     * The write-up's estimate, from the turns so far: the synthesis and the cite-check, each at what its calls cost. The running workers'
     * closing turns are not in it (they were until 2026-12-14): they come before the write-up, and are the workers' wind-down, reckoned on
     * its own from the workers' measured turns ({@link #windDownNow}) and never scaled by what this library's write-ups took.
     */
    private void reckonWrapUp(Budget b) {
        long longMs = throttle.longTurnMs();
        rawWrapUpMs = wrapUpEstimate(turnMs(), TURN_MS != null ? 0 : shortCallMs(throttle), 0);   // a test's short calls take none of its clock's time
        b.wrapUp(Math.round(rawWrapUpMs * writeUpFactor));
        b.stepTime(longMs);   // a held picture turn is reckoned at one long turn
        planParts(b);
        if (b.windDownBinds()) sayWindDown(b);   // no time kept for parts: the line that says when the workers stop, and how much of it is for their wind-down
    }

    /**
     * The workers' wind-down now ({@link Budget#windDownBy}): what a worker still does once it is stopped (no new turn is started, {@link
     * Budget#takeWorker}) is end the turn it is in, its model call and the tools it called, and then take one more turn that writes its
     * summary, offered only done ({@link #investigateOnSlot}); its report is then put together with no call. Two turns for each reader
     * running, through the lanes ({@link #closingTurns}): half of them at the turn in flight ({@link #turnInFlightMs}), half at the closing
     * turn ({@link #closingCallMs}); and the same turns at the run's typical turn, the floor its bound keeps ({@link Budget#windDownKept}).
     */
    Budget.WindDown windDownNow() {
        return windDownOf(closingTurns(throttle.slow() ? 1 : workersNow(), openAtOnce, readersLeft.get(), workersActive.get()));
    }

    /** The wind-down of {@code turns} closing turns one after another, reckoned from this run's turns and at its typical turn. */
    Budget.WindDown windDownOf(long turns) {
        if (turns <= 0) return Budget.WindDown.NONE;
        return new Budget.WindDown(Math.round(turns * (turnInFlightMs() + closingCallMs()) / 2.0), turns * turnMs());
    }

    /**
     * The turn a worker's turn in flight is reckoned at: the median of the model calls of the round's workers so far, on the run's clock,
     * once there are {@link #CALLS_MEASURED}; before, the run's typical turn ({@link #turnMs}). The round's own: a second round's readers
     * may take turns of another length than the first's (a script's four-minute turns in its second round overshot the stop, 2026-12-14).
     */
    long turnInFlightMs() {
        synchronized (roundCalls) { if (roundCalls.size() >= CALLS_MEASURED) return median(roundCalls); }
        return turnMs();
    }

    /**
     * The turn a worker writes its summary in: the 80th percentile of this run's workers' closing calls on the run's clock (closing summaries
     * run several times the median, J-0011; on a 27B with 25 s turns the summaries took 34 s to 134 s, 2026-12-14); before the first, the turn
     * in flight.
     */
    long closingCallMs() {
        synchronized (closingCalls) {
            if (!closingCalls.isEmpty()) { List<Long> c = new ArrayList<>(closingCalls); Collections.sort(c); return c.get(Math.min(c.size() - 1, (int) Math.floor(c.size() * 0.8))); }
        }
        return turnInFlightMs();
    }

    private static long median(Deque<Long> xs) { List<Long> c = new ArrayList<>(xs); Collections.sort(c); return c.get(c.size() / 2); }

    /**
     * One worker's turn measured: the time of its model calls on the run's clock (inside the workers' gate: the lanes are counted apart,
     * {@link #closingTurns}), kept among the closing calls when it was the turn that wrote the summary, else among the round's calls. Not
     * kept when the run waited for an absent model server during it, nor when it took none of the run's clock (given back from the run's
     * record, or a stand-in's that moves no clock): neither says how long a turn takes.
     */
    void turnMeasured(long[] called, boolean closing) {
        if (called[1] > 0 || called[0] <= 0) return;
        Deque<Long> into = closing ? closingCalls : roundCalls;
        synchronized (into) { into.addLast(called[0]); if (into.size() > 40) into.removeFirst(); }
    }

    /** The model calls of the round under way and this run's closing calls, their times on the run's clock, the last forty of each. */
    private final Deque<Long> roundCalls = new ArrayDeque<>(), closingCalls = new ArrayDeque<>();
    /** The fewest calls of a round whose median is taken for its turn: with fewer, one slow call would decide it. */
    static final int CALLS_MEASURED = 3;
    /** This thread's turn: its model calls' time on the run's clock, and whether the run waited for an absent server during them. */
    private static final ThreadLocal<long[]> CALLED = ThreadLocal.withInitial(() -> new long[2]);

    /**
     * The time a time-limited run keeps for writing its report in parts, beside the one conversation's write-up ({@link Budget#keepForParts}):
     * when the reports are forecast not to fit the writer's room ({@link #partsForecast}), the write-up in parts reckoned whole: the one
     * conversation's estimate for the closing and the checks, and the parts' turns ({@link #partsTurns}) at the run's turn, scaled by what
     * this library's write-ups in parts took ({@link WriteUpTimes#partsCorrection}). The reports of the earlier runs on the run's question
     * ({@link EarlierRuns}) are counted beside its own, the newest run first, while the write-up's share of the time holds them. Nothing for a
     * run with no time limit, the parts switched off, a report asked for a length or a shape of its own, reports that fit, or none in yet.
     * Said once, when it first costs the research: while workers run, or after a round that another may follow; never after the last
     * round, when the workers have stopped already and the plan's time is the write-up's (with no worker left, no wind-down is kept beside
     * it, and a plan first made then said "the workers stop" of workers that had).
     */
    private void planParts(Budget b) {
        if (!b.timed()) return;
        int awaited = Math.max(0, reportsAwaited.get());
        List<int[]> in = List.copyOf(reportsIn);
        // the earlier runs' reports, known from the start, counted from the first report of this run on: the newest first, and the oldest left
        // out of the plan, a whole run at a time, while the write-up's share of the time does not hold them, as the write-up leaves them out
        // ({@link #withEarlier}): no minute of this run's research is kept for an earlier run's parts that the time would not hold
        List<List<Integer>> runs = earlierTokens;
        int counted = runs.size(), parts, reports;
        long turn = turnMs(), whole;
        boolean inParts = writeUpInParts() && !shapedWhole(options().under(askedFormat), askedFormat);
        List<Integer> sizes = in.stream().map(x -> x[1]).toList();
        while (true) {
            List<Integer> early = new ArrayList<>(); for (int i = 0; i < counted; i++) early.addAll(runs.get(i));
            parts = inParts ? partsForecast(sizes, awaited, generalIn, drive.contextWindow(), early) : 0;
            reports = in.size() + awaited + early.size();
            whole = parts == 0 ? 0 : Math.round((rawWrapUpMs + partsTurns(reports, parts) * turn) * partsFactor);
            if (counted == 0 || whole <= b.writeUpShareMs() - b.windDownMs()) break;   // the share holds the workers' wind-down first (Budget#keepForParts)
            counted--;
        }
        long perPart = parts == 0 ? 0 : Math.round(((double) reports / parts + 1) * turn * partsFactor);
        b.keepForParts(whole, closingMs(), perPart, parts);
        if (b.partsKept() == 0) return;
        long chars = 0; for (int[] x : in) chars += x[0];
        long earlyChars = 0; int earlyReports = 0; for (int i = 0; i < counted; i++) { earlyChars += earlierChars.get(i); earlyReports += runs.get(i).size(); }
        planned = new long[]{parts, reports, awaited, chars + (in.isEmpty() ? 0 : awaited * (chars / in.size())) + earlyChars, earlyReports, counted};
        if (b.keptBinds() && (workersActive.get() > 0 || round < ROUNDS)) sayKept(b, b.windDownMs());   // the workers stop for it now
    }

    /** The plan last made for the parts: how many, of how many reports, how many still to come, the characters forecast, how many of the reports are earlier runs', of how many runs. */
    private volatile long[] planned = new long[6];

    /**
     * The line, once a run, the first time the time kept for the parts costs the research anything: the workers stop for it, or the critic's
     * round has no room for it ({@link #planParts}); with how much of it is for the workers' wind-down ({@code windDown}: theirs now, or the
     * round's the critic reckoned). On the trace as well.
     */
    private void sayKept(Budget b, long windDown) {
        long[] p = planned;
        int kept = b.partsKeptBeside(windDown);
        long parts = b.partsBeside(windDown);
        synchronized (reportsIn) {   // workers' threads reckon at once: one line
            if (partsSaid > 0 || kept == 0 || !b.planning()) return;
            partsSaid = kept;
        }
        log.accept("write-up: time is kept for writing the report in parts: the " + p[1] + " reports" + (p[2] == 0 ? "" : ", " + p[2] + " of them still to come,")
                + (p[4] == 0 ? "" : (p[2] == 0 ? "," : "") + " " + p[4] + " of them from earlier research on this question (" + String.join(" and ", earlier.subList(0, (int) Math.min(p[5], earlier.size())).stream().map(EarlierRuns.Run::named).toList()) + "),")
                + " come to about " + Checkpoint.count(p[3]) + " characters, more than the writer reads at once, so the report is forecast in " + p[0] + " parts; "
                + "the workers stop " + RunPictures.minutes(b.wrapUpMs() + parts + windDown) + " min before the limit instead of " + RunPictures.minutes(b.wrapUpMs() + windDown) + ", keeping "
                + RunPictures.minutes(parts) + " min for " + (kept < p[0] ? kept + " of the parts (the write-up " + (windDown > 0 ? "and the workers' last turns keep" : "keeps") + " at most two fifths of the run's time; "
                + (p[4] == 0 ? "" : "the earlier research's reports are the first left out, the oldest run first, and then ") + "the parts it does not fit go to the closing)" : "the parts")
                + (windDown > 0 ? "; both times hold " + RunPictures.minutes(windDown) + " min for the workers to finish the turn they are in and write their reports" : "")
                + (p[5] >= earlier.size() ? "" : "; the earlier research on this question in " + String.join(" and ", earlier.subList((int) p[5], earlier.size()).stream().map(EarlierRuns.Run::named).toList())
                + " is left out of the plan, as the write-up's share of the run's time does not hold its parts as well"));
        ObjectNode o = J.createObjectNode(); o.put("parts", p[0]); o.put("parts_kept", kept); o.put("reports", p[1]); o.put("reports_to_come", p[2]);
        if (!earlier.isEmpty()) { o.put("reports_earlier", p[4]); o.put("runs_earlier", p[5]); o.put("runs_earlier_found", earlier.size()); }
        o.put("chars_forecast", p[3]); o.put("kept_ms", parts); o.put("write_up_ms", b.wrapUpMs()); o.put("part_ms", b.partMs()); o.put("share_ms", b.writeUpShareMs());
        o.put("wind_down_ms", windDown);
        event("write_up_time_kept", o);
    }

    /**
     * The line, once a run, when the workers' time is up with no time kept for parts and their wind-down is part of what ends it: when they
     * stop, and how much of it is for them to finish the turn they are in and write their reports ({@link Budget#windDownBinds}). On the
     * trace as well, with the two turns it was reckoned at.
     */
    private void sayWindDown(Budget b) {
        long w = b.windDownMs(), up = b.wrapUpMs(), held = b.heldMs();
        Budget.WindDown r = b.windDownReckoned();
        synchronized (reportsIn) {   // workers' threads reckon at once: one line
            if (windDownSaid || partsSaid > 0) return;
            windDownSaid = true;
        }
        log.accept("workers: they stop " + RunPictures.minutes(w + up + held) + " min before the limit: " + RunPictures.minutes(w) + " min for them to finish the turn they are in and write their reports"
                + (w < r.reckoned() ? " (reckoned at " + RunPictures.minutes(r.reckoned()) + " min from this run's turns, but the write-up and the workers' last turns keep at most two fifths of the run's time)" : "")
                + ", " + RunPictures.minutes(up) + " min for the write-up" + (held > 0 ? " and " + RunPictures.minutes(held) + " min for the pictures" : ""));
        ObjectNode o = J.createObjectNode(); o.put("wind_down_ms", w); o.put("wind_down_reckoned_ms", r.reckoned()); o.put("write_up_ms", up); o.put("held_ms", held);
        o.put("turn_ms", turnInFlightMs()); o.put("closing_turn_ms", closingCallMs());
        event("workers_wind_down", o);
    }

    /** The closing and the checks of a write-up in parts: the one conversation's estimate, scaled as the write-ups in parts were. */
    long closingMs() { return Math.round(rawWrapUpMs * partsFactor); }

    /** The turns the parts of a write-up in parts take: a section a report and the close of each part. */
    static long partsTurns(int reports, int parts) { return (long) reports + parts; }

    /**
     * How many parts the write-up will be written in, forecast while the workers run: the reports in so far at their sizes, in tokens, the
     * reports still to come at the mean of those, and the run's own blocks, packed as {@link Parts#of} packs them into the writer's room.
     * 0 when nothing is in yet (no size to go by), when they fit the room whole, or make one group.
     */
    static int partsForecast(List<Integer> inTokens, int awaited, int generalTokens, int ctxTokens) { return partsForecast(inTokens, awaited, generalTokens, ctxTokens, List.of()); }

    /** The same, with the reports of the earlier runs on the question ({@link EarlierRuns}) at their sizes, after this run's. */
    static int partsForecast(List<Integer> inTokens, int awaited, int generalTokens, int ctxTokens, List<Integer> earlierTokens) {
        if (inTokens.isEmpty()) return 0;
        long sum = 0; for (int t : inTokens) sum += t;
        int mean = (int) Math.ceil(sum / (double) inTokens.size());
        long early = 0; for (int t : earlierTokens) early += t;
        int room = noteRoom(ctxTokens);
        if (generalTokens + sum + (long) awaited * mean + early <= room) return 0;
        List<Integer> sizes = new ArrayList<>(inTokens);
        for (int i = 0; i < awaited; i++) sizes.add(mean);
        sizes.addAll(earlierTokens);
        int left = room - generalTokens, groups = 0, used = 0;
        boolean open = false;
        for (int t : sizes) {
            if (open && used + t > left) { groups++; used = 0; open = false; }
            used += t; open = true;
        }
        if (open) groups++;
        return groups >= 2 ? groups : 0;
    }

    /** What this library's write-ups in parts took against their estimates ({@link WriteUpTimes#partsCorrection}). */
    private volatile double partsFactor = 1.0;
    /** The run's workers' reports in so far, each its characters and its tokens; this round's still to come; the run's own blocks, in tokens. */
    private final List<int[]> reportsIn = new CopyOnWriteArrayList<>();
    private final AtomicInteger reportsAwaited = new AtomicInteger();
    private volatile int generalIn = 0;
    /** The parts the line on the kept time named (0 before it is said); the parts the write-up ran this run, and the reports they were written from. */
    private int partsSaid = 0;
    /** Whether the line on the workers' wind-down was said this run ({@link #sayWindDown}). */
    private boolean windDownSaid = false;
    private volatile int partsRun = 0, partReportsRun = 0;
    /**
     * The earlier runs on this run's question ({@link EarlierRuns#find}), found at its start, the newest first, and their reports' sizes in
     * tokens as the writer is shown them, for the write-up's plan; the runs on its question it may not read, with why.
     */
    private volatile List<EarlierRuns.Run> earlier = List.of();
    private volatile List<List<Integer>> earlierTokens = List.of();
    private volatile List<Long> earlierChars = List.of();
    private volatile List<EarlierRuns.Left> earlierLeft = List.of();
    /**
     * At the write-up ({@link #withEarlier}): the earlier runs' reports put beside this run's, whose sources the SOURCES list numbers and the
     * report's references, checks and evidence table work from; the runs whose reports a writer read whole, which the report names; and
     * whether the conversation under way is shown them, and so the rule for reports that differ ({@link EarlierRuns#RULE}).
     */
    private volatile List<String> earlierGiven = List.of();
    private volatile List<EarlierRuns.Run> earlierJoined = List.of(), earlierRead = List.of();
    private volatile boolean earlierShown = false;

    /** The turn the write-up is reckoned at: the run's typical turn ({@link ResearchSettings.Throttle#typicalTurnMs}), or the test's ({@link #TURN_MS}). */
    long turnMs() { LongSupplier t = TURN_MS; return t != null ? t.getAsLong() : throttle.typicalTurnMs(); }
    /**
     * A test's own typical turn, ms, for a run on the test's clock ({@link Budget#NOW}), whose turns take no real time; null: the run's. With
     * it set, the write-up's short calls are reckoned at nothing, as they take none of the test's clock: their real milliseconds on a cold
     * machine moved the estimate by seconds.
     */
    static volatile LongSupplier TURN_MS = null;

    private volatile Budget currentBudget = new Budget(0);
    /** The write-up's estimate before this library's scaling, and the scaling: the median actual-over-estimate of the last runs ({@link WriteUpTimes}). */
    private volatile long rawWrapUpMs = 0;
    private volatile double writeUpFactor = 1.0;
    private final AtomicInteger workersActive = new AtomicInteger();
    /** The readers of the round under way that have not ended, while some wait for a place ({@link #openReaders}); 0 when all are open at once. */
    private final AtomicInteger readersLeft = new AtomicInteger();
    /** How many of the round's readers are open at once, while some wait for a place; 0 when all are open at once. */
    private volatile int openAtOnce = 0;
    /** Readers open now, and the most open at once this run: what the tests read. */
    final AtomicInteger readersOpen = new AtomicInteger(), readersOpenMost = new AtomicInteger();
    /** The run's gate on its own server ({@link #sideGate}); null when the server says no slots, or the order before this is asked for. */
    volatile DriveClient.RunGate runGate;

    /**
     * What the write-up needs, in time, from what its calls cost: the synthesis turns and {@code closing} more at the run's typical turn,
     * the write-up's own closing call and the cite-check's turns at a short call (each one classify call: a passage copied or a yes/no,
     * with the thinking off). The run reckons its write-up with no {@code closing} turns since 2026-12-14: the workers' closing turns come
     * before the write-up and are their wind-down, reckoned apart ({@link #windDownNow}). Every one of the fifteen turns at the long turn said 22 minutes of a 25-minute ceiling on a 27B whose worker
     * turns ran 55 s on average and 131 s at most, and stopped the workers at minute 6; the write-up then took 4 minutes (J-0003). At the
     * 80th-percentile turn the estimate stood at four to six times the write-up on eight live runs (22.5 min against 4, 31.8 against 5) and
     * refused every section picture on J-0013; so the typical turn, and the library's own scaling on top ({@link WriteUpTimes}).
     */
    static long wrapUpEstimate(long turnMs, long shortCallMs, long closing) {
        return (SYNTH_TURNS + closing) * turnMs + (1 + CHECK_TURNS) * shortCallMs;
    }

    /**
     * A short call's time this run: the median of the short calls observed (the plan's, the critic's, the topic check's decisions), else a
     * fifth of a long turn — a classify call answers in a few dozen tokens with the thinking off, against a worker turn that reads a long
     * history and writes a tool call: on the measured run 9 s against 55 s, about a sixth; a fifth errs towards the write-up having its time.
     */
    static long shortCallMs(ResearchSettings.Throttle throttle) {
        long observed = throttle.shortCallMs();
        return observed > 0 ? observed : throttle.longTurnMs() / 5;
    }

    private ObjectNode chatOnce(ArrayNode history, ArrayNode tools, int maxTokens) {
        // the tool descriptions travel with every request and count against the window like the conversation does: on a 131k window
        // that is nothing, on a 16k one it put a write-up 19 tokens over and the server refused it, every time
        int nctx = Math.max(drive.contextWindow(), 8000);
        maxTokens = fitReply(history, tools, maxTokens, nctx);
        try {
            int raw = rawEstimate(history, tools);
            DriveClient.forgetUsage();   // what the server says of THIS request, or nothing: never an earlier call's on this thread
            ObjectNode reply = drive.chat(history, tools, maxTokens, "required");
            long[] used = DriveClient.lastUsage();
            if (used != null) calibrate(raw, used[0], driveAddress == null ? null : scaleKey(driveAddress, drive.model()));
            return reply;
        } catch (Declined d) {
            throw d;   // the model's answer: never retried, whatever words it quoted
        } catch (RuntimeException e) {
            String m = String.valueOf(e.getMessage());
            if (tooLong(m)) {
                Matcher real = Pattern.compile("(?:n_prompt_tokens\\D{1,4}|request \\()(\\d{3,})").matcher(m);
                if (real.find()) calibrate(rawEstimate(history, tools), Long.parseLong(real.group(1)), driveAddress == null ? null : scaleKey(driveAddress, drive.model()));
                // the estimate was short (a script that packs fewer characters into a token, a server that counts its template): clear
                // older observations down to two fifths of the window, leave the reply what is left, and try once more
                int cleared = trimHistory(history, nctx, 0.40);
                int cuts = cutLongest(history, tools, nctx);
                int reply = Math.max(256, fitReply(history, tools, maxTokens, nctx) * 3 / 4);
                log.accept("drive: the request was over the model's window of " + nctx + " tokens; " + cleared + " older observation(s) cleared, " + cuts + " long message(s) cut in the middle, reply " + reply + " tokens — trying once more");
                return drive.chat(history, tools, reply, "required");
            }
            final int asked = maxTokens;
            if (serverAway(e)) return whenBack(e, () -> drive.chat(history, tools, asked, "required"));
            boolean transport = m.startsWith("chat() failed") || e.getCause() instanceof IOException;
            if (transport && !askAgain(e))
                log.accept("drive: " + (e.getCause() == null ? m : e.getCause().getMessage()) + "; a call that ran out of its time limit is not asked again with the same limit");
            throw e;
        }
    }

    /**
     * Whether a failed call is the model server being away — not reachable, its connection cut, restarting, loading its model (502, 503,
     * 504) — rather than an answer about the request, or a request the server held until its time limit ran out, which would only run
     * out again. A server another program owns goes away for a minute or two when that program restarts it (Wyrdsekai moves its brain
     * between the card and RAM that way), and for longer at night.
     */
    static boolean serverAway(Throwable e) { return ModelWait.isAway(e); }

    /** The waits between asking an absent model server again: 5 seconds, 10, then every 15. */
    static volatile long[] awayWaitsMs = {5_000, 10_000, 15_000};
    /** How long this thread waited for an absent server during its current turn, so the wait is not taken for the turn's own time. */
    private static final ThreadLocal<long[]> WAITED = ThreadLocal.withInitial(() -> new long[1]);

    /**
     * The call asked again once the model server answers again: for as long as the run's time allows, and with no time limit until it
     * answers or a person stops the run, as a run that has not started waits for its model. Said on the run's log when the wait starts and
     * when it ends.
     */
    private <T> T whenBack(RuntimeException first, Supplier<T> call) {
        long start = System.currentTimeMillis();
        String why = first.getCause() == null ? first.getMessage() : first.getCause().getMessage();
        log.accept("drive: the model server is not answering (" + why + "); the run waits for it and goes on when it answers");
        try {
            // a job's wait (0.8.5): its clock stands still while it waits, its record says so, and a long wait parks it; outside a job, the run's time bounds it
            T back = ModelWait.again(ModelWait.current(), driveAddress == null ? "" : driveAddress, null, call, first, Researcher::serverAway, awayWaitsMs, () -> {
                long deadline = currentBudget.deadlineMs();
                if (deadline <= 0 || System.currentTimeMillis() < deadline) return false;
                log.accept("drive: the run's time ran out while it waited " + (System.currentTimeMillis() - start) / 1000 + " s for the model server");
                return true;
            });
            log.accept("drive: the model server answers again after " + (System.currentTimeMillis() - start) / 1000 + " s; the run goes on");
            return back;
        } catch (ModelWait.Parked parked) {
            log.accept("drive: the model server has not answered for " + (System.currentTimeMillis() - start) / 1000 + " s; the run keeps its work and waits in line for it");
            throw parked;
        } catch (Stopping.Requested stop) {
            if (stopWhen.getAsBoolean()) { log.accept("stopped: a person stopped this run while it waited for the model server"); throw new Stopped(); }
            throw stop;
        } finally {
            WAITED.get()[0] += System.currentTimeMillis() - start;
        }
    }

    /**
     * A decision asked of {@code d}, the ask named {@code ask} (a short fixed name for the place that asks it, part of what its kept answer
     * is found by on a resumed run: {@link Checkpoint#asking}); when the server was away for it, asked again once it answers. "" when it
     * never did in the run's time.
     */
    private String decide(Drive d, ArrayNode msgs, int maxTokens, String ask) {
        try (var named = Checkpoint.asking(ask)) { return decided(d, msgs, maxTokens); }
    }

    private String decided(Drive d, ArrayNode msgs, int maxTokens) {
        DriveClient.forgetUnanswered();
        long t0 = System.currentTimeMillis();
        String raw = d.classify(msgs, maxTokens);
        throttle.observeShort(System.currentTimeMillis() - t0);   // a short call's time, for the write-up's checks in the wrap-up estimate
        IOException none = DriveClient.lastClassifyUnanswered();
        if (!raw.isEmpty() || none == null || !serverAway(none)) return raw;
        try {
            return whenBack(new IllegalStateException(none.getMessage(), none), () -> {
                DriveClient.forgetUnanswered();
                String r = d.classify(msgs, maxTokens);
                IOException n = DriveClient.lastClassifyUnanswered();
                if (r.isEmpty() && n != null && serverAway(n)) throw new IllegalStateException(n.getMessage(), n);
                return r;
            });
        } catch (Stopping.Requested stop) {
            throw stop;
        } catch (RuntimeException gaveUp) {
            return "";
        }
    }

    /**
     * Whether a call that failed on the way is asked once more: yes for a request that never got through (a connection refused, reset or
     * not made in time), no for one that ran out of its time limit while the server held it, which would only run out again.
     */
    static boolean askAgain(RuntimeException e) {
        for (Throwable c = e.getCause(); c != null; c = c.getCause()) {
            if (c instanceof HttpConnectTimeoutException) return true;
            if (c instanceof HttpTimeoutException) return false;
        }
        return true;
    }

    /**
     * The reply budget for one turn, the loop's rule: half the window at most, what the input leaves at least
     * 512. A FIXED budget was the first live defect — a thinking model spends its reasoning inside max_tokens,
     * and at 1500 two workers' closing tool call was cut off, leaving an empty summary.
     */
    /** The most a worker's turn may write: a tool call or a summary, never a report. The local 27B once ran a note's text on to 49,152 tokens —
     *  the whole half-window budget — in one 42-minute call (run E, 2026-10-15); at this cap the same fault costs seven minutes. */
    static final int WORKER_OUT_MAX = 8_192;

    /** A worker turn's output budget: the window's share, capped at {@link #WORKER_OUT_MAX}. */
    static int workerOutBudget(ArrayNode history, int nctx) { return Math.min(WORKER_OUT_MAX, outBudget(history, nctx)); }

    static int outBudget(ArrayNode history, int nctx) {
        int ctx = Math.max(nctx, 8000);
        int in = 0;
        for (JsonNode m : history) in += estTokens(m.path("content").asText("")) + estTokens(m.path("tool_calls").toString()) + 8;
        return Math.max(512, Math.min(ctx / 2, ctx - in - 256));
    }

    /** Whether a drive's refusal says the request was longer than its window (llama.cpp's exceed_context_size_error, and the hosted APIs' wording). */
    static boolean tooLong(String message) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        return m.contains("exceed_context") || m.contains("exceeds the available context") || m.contains("context_length_exceeded") || m.contains("maximum context length") || m.contains("prompt is too long");
    }

    /** The reply budget that really fits: the window less the conversation, the tool descriptions and a margin. Never below 256. */
    static int fitReply(ArrayNode history, ArrayNode tools, int wanted, int nctx) {
        int in = estTokens(tools == null ? "" : tools.toString());
        for (JsonNode m : history) in += estTokens(m.path("content").asText("")) + estTokens(m.path("tool_calls").toString()) + 8;
        return Math.max(256, Math.min(wanted, nctx - in - 256));
    }

    /** The share of the window a reader's history may fill before its oldest tool answers are cleared. */
    static final double CLEAR_AT = 0.55;
    /**
     * The share of the window a reader's history is cleared down to once it passes {@link #CLEAR_AT}, in percent: a setting, read at each
     * turn. The turns after a clearing then only add to the end of the history, which a model server's prompt cache keeps; cleared just
     * under the mark, as until 2026-12-02, the history changed near its front on every turn once it was full, and a local model read the
     * whole conversation again on almost every step. 55 is that rule exactly; a value outside 10 to 55 is taken as the nearer of the two.
     */
    static final String CLEAR_TO = "RESEARCHZOSHO_READER_CLEAR_TO";
    static final int CLEAR_TO_PERCENT = 40, CLEAR_TO_LEAST = 10;
    static double clearTo() {
        int p = Config.getInt(CLEAR_TO, CLEAR_TO_PERCENT);
        return Math.max(CLEAR_TO_LEAST, Math.min((int) Math.round(CLEAR_AT * 100), p)) / 100.0;
    }
    /**
     * The model turns whose tool answers are not cleared for the lower mark: the latest, which the model reads next, and the one before,
     * whose pages a reader reads on one turn and notes on the next ("note each fact this source showed" comes with every page).
     */
    static final int KEPT_TURNS = 2;

    /** A reader's history: over {@link #CLEAR_AT} of the window, its oldest tool answers are cleared down to {@link #clearTo}. */
    static int trimHistory(ArrayNode history, int nctx) { return trimHistory(history, null, nctx, CLEAR_AT, clearTo(), KEPT_TURNS, tokenScale); }

    /** The history kept just under {@code share} of the window, its OLDEST tool answers cleared first: as every caller had it before 2026-12-02. */
    static int trimHistory(ArrayNode history, int nctx, double share) { return trimHistory(history, null, nctx, share, share, 0, tokenScale); }

    /**
     * Once the history passes {@code at} of the window, its OLDEST tool answers are cleared, down to {@code to}. The answers to the last
     * {@code keptTurns} model turns are cleared only while the history is still over {@code at} with everything older cleared: what the
     * model has not read yet is never cleared for the lower mark. With {@code to} equal to {@code at} this is the rule as it was.
     */
    static int trimHistory(ArrayNode history, int nctx, double at, double to, int keptTurns) {
        return trimHistory(history, null, nctx, at, to, keptTurns, tokenScale);
    }

    /**
     * Same as above, counting {@code tools} schemas alongside {@code history} using the server-calibrated
     * {@code scale} and recounting the whole surviving list after each clear so CJK/JSON/schema estimates
     * never drift out of sync with the provider window.
     */
    static int trimHistory(ArrayNode history, ArrayNode tools, int nctx, double at, double to, int keptTurns, double scale) {
        int ctx = Math.max(nctx, 8000);
        int limit = (int) (ctx * at), floor = Math.min(limit, (int) (ctx * to));
        int toolTokens = tools == null ? 0 : estTokens(tools.toString(), scale);
        if (toolTokens + historyTokens(history, scale) <= limit) return 0;
        int kept = history.size();   // from here on, the answers to the last keptTurns model turns
        for (int i = history.size() - 1, seen = 0; i >= 0 && seen < keptTurns; i--) if ("assistant".equals(history.get(i).path("role").asText())) { kept = i + 1; seen++; }
        if (keptTurns > 0 && kept == history.size()) kept = 0;   // no model turn yet: nothing has been read
        int trimmed = 0;
        for (int i = 0; i < history.size(); i++) {
            int total = toolTokens + historyTokens(history, scale);
            if (total <= floor) break;
            JsonNode m = history.get(i);
            if ("tool".equals(m.path("role").asText()) && m.path("content").asText("").length() > 200) {
                if (i >= kept && total <= limit) continue;   // not read yet, or read on the turn before: cleared only to get under the mark
                // cleared whole, never cut short (partial data reads as the whole — the 0.1.6 lesson); the call it answered stays named
                String call = "";
                if (i > 0) { JsonNode prev = history.get(i - 1); for (JsonNode c : prev.path("tool_calls")) if (c.path("id").asText("").equals(m.path("tool_call_id").asText("-"))) call = c.path("function").path("name").asText("") + " " + Acquisitions.compress(c.path("function").path("arguments").asText(""), 80); }
                ((ObjectNode) m).put("content", "[older observation" + (call.isEmpty() ? "" : " of " + call) + " cleared to fit the context — its facts are in your notes]");
                trimmed++;
            }
        }
        return trimmed;
    }

    /** The history's size as the trimming reckons it. */
    static int historyTokens(ArrayNode history) { return historyTokens(history, tokenScale); }

    /** The history's size reckoned with server-calibrated scale {@code scale}. */
    static int historyTokens(ArrayNode history, double scale) {
        int total = 0;
        for (JsonNode m : history) total += estTokens(m.path("content").asText(""), scale) + estTokens(m.path("tool_calls").toString(), scale) + 8;
        return total;
    }

    static ArrayNode toolsArray(Iterable<Tool> ts) {
        ArrayNode arr = J.createArrayNode();
        for (Tool t : ts) {
            ObjectNode entry = arr.addObject();
            entry.put("type", "function");
            ObjectNode fn = entry.putObject("function");
            fn.put("name", t.name());
            fn.put("description", t.description());
            fn.set("parameters", t.parametersSchema(J));
        }
        return arr;
    }

    static JsonNode parseArgs(JsonNode raw) {
        try {
            if (raw.isObject()) return raw;
            String s = raw.asText("{}");
            JsonNode n = J.readTree(s.isBlank() ? "{}" : s);
            return n.isObject() ? n : J.createObjectNode();
        } catch (Exception e) {
            return J.createObjectNode();
        }
    }

    /** Rough token count by script: CJK ≈ 1 token per char, everything else ≈ 4 chars per token. */
    /**
     * How far the character count underestimates this model's tokens, measured from what the server says a request really was. A text of
     * addresses, numbers and citations packs far fewer characters into a token than prose does: the estimate put a write-up inside a 16k
     * window that the server counted 40 tokens over, twice. It only ever corrects upward within a run of requests, and eases back slowly.
     */
    static volatile double tokenScale = 1.0;

    static void calibrate(int estimatedAtScaleOne, long realPromptTokens) { calibrate(estimatedAtScaleOne, realPromptTokens, null); }

    /**
     * The same, and the correction of the server that counted it ({@code server}, {@link #scaleKey}; null when not known) by the same rule:
     * a step that knows its server reads that server's own ({@link #scaleOf}), never one another model's answers taught the process. A
     * library's chat on one model left the process's correction at its floor (0.8), and a quick answer on another then cut its pages by it
     * (2026-12-03, two test classes in one process).
     */
    static void calibrate(int estimatedAtScaleOne, long realPromptTokens, String server) {
        if (estimatedAtScaleOne < 500 || realPromptTokens <= 0) return;
        double measured = Math.min(2.5, Math.max(0.8, realPromptTokens * 1.03 / estimatedAtScaleOne));
        tokenScale = Math.max(measured, tokenScale * 0.97);
        if (server != null) SCALES.compute(server, (k, was) -> Math.max(measured, (was == null ? 1.0 : was) * 0.97));
    }

    /** Each server's own correction of the estimate, by its address and model, beside the process's ({@link #tokenScale}). */
    private static final Map<String, Double> SCALES = new ConcurrentHashMap<>();

    /** The key of the model {@code model} at {@code drive} for its correction: its address in any of its forms, and its model's name. */
    static String scaleKey(String drive, String model) { return Config.driveBase(drive == null ? "" : drive.strip()) + "|" + (model == null ? "" : model.strip()); }

    /** The estimate's correction for the model {@code model} at {@code drive}: what its own answers taught; 1.0 before they taught anything. */
    public static double scaleOf(String drive, String model) { return SCALES.getOrDefault(scaleKey(drive, model), 1.0); }

    /** The estimate before any correction: what the correction is measured against. Pure, because workers run side by side. */
    private static int rawEstimate(ArrayNode history, ArrayNode tools) {
        double n = rawTokens(tools == null ? "" : tools.toString());
        for (JsonNode m : history) n += rawTokens(m.path("content").asText("")) + rawTokens(m.path("tool_calls").toString()) + 8;
        return (int) n;
    }

    private static double rawTokens(String s) {
        if (s == null) return 0;
        int cjk = 0, other = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x3040 && c <= 0x30ff) || (c >= 0x4e00 && c <= 0x9fff) || (c >= 0xac00 && c <= 0xd7af)) cjk++;
            else other++;
        }
        return cjk + other / 4.0;
    }

    /** When clearing old observations is not enough (a write-up has none): the longest message loses its middle until the request fits three fifths of the window. */
    static int cutLongest(ArrayNode history, ArrayNode tools, int nctx) {
        int cuts = 0;
        for (int guard = 0; guard < 6; guard++) {
            int total = estTokens(tools == null ? "" : tools.toString());
            for (JsonNode m : history) total += estTokens(m.path("content").asText("")) + estTokens(m.path("tool_calls").toString()) + 8;
            if (total <= nctx * 0.6) break;
            ObjectNode longest = null;
            for (JsonNode m : history) if (m.isObject() && m.path("content").isTextual() && (longest == null || m.path("content").asText().length() > longest.path("content").asText().length())) longest = (ObjectNode) m;
            if (longest == null || longest.path("content").asText().length() < 2_000) break;
            String c = longest.path("content").asText();
            int keep = (int) (c.length() * 0.75), head = keep * 3 / 5, tail = keep - head;
            longest.put("content", c.substring(0, head) + "\n\n[… " + (c.length() - keep) + " characters cut from the middle to fit the model's window …]\n\n" + c.substring(c.length() - tail));
            cuts++;
        }
        return cuts;
    }

    static int estTokens(String s) { return (int) Math.ceil(rawTokens(s) * tokenScale); }

    /** The estimate at {@code scale}, a server's own correction ({@link #scaleOf}). */
    static int estTokens(String s, double scale) { return (int) Math.ceil(rawTokens(s) * scale); }

    static String trimTokens(String s, int maxTokens) {
        if (estTokens(s) <= maxTokens) return s;
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (estTokens(s.substring(0, mid)) <= maxTokens) lo = mid; else hi = mid - 1;
        }
        int nl = s.lastIndexOf('\n', lo);
        return s.substring(0, nl > lo / 2 ? nl : lo) + " …[trimmed to fit the context]";
    }

    /**
     * Fit the evidence into ~28% of the context window, FAIRLY: every piece (one worker's report) keeps its head —
     * the sub-question and the summary — and the pieces share the room, a short one giving its surplus to the long
     * ones. Before this the whole evidence was one piece cut from the tail, so on a five-lane run through a 32k slot the
     * fourth and fifth reports never reached the writer, and the answer called those lanes untested while their
     * reports held 17 sources (a test box, I-0002, 2026-09-11).
     */
    static String fitNotes(List<String> pieces, int ctxTokens) {
        StringBuilder sb = new StringBuilder();
        for (String t : fitEach(pieces, ctxTokens)) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(t);
        }
        return sb.toString();
    }

    /** The writer's room for the evidence, in tokens: 28 % of the window, at least 2,000. */
    static int noteRoom(int ctxTokens) { return Math.max(2000, (int) (Math.max(ctxTokens, 8000) * 0.28)); }

    /** Each piece as {@link #fitNotes} fits it, in the order given: the pieces share the room fairly. */
    static List<String> fitEach(List<String> pieces, int ctxTokens) {
        int total = noteRoom(ctxTokens);
        int n = Math.max(1, pieces.size());
        int[] size = new int[n], give = new int[n];
        for (int i = 0; i < n; i++) size[i] = estTokens(pieces.get(i));
        // water-filling: the smallest first, each taking what it needs up to an even share of what is left
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Integer.compare(size[a], size[b]));
        int left = total, remaining = n;
        for (int k : order) { int share = left / remaining; give[k] = Math.min(size[k], share); left -= give[k]; remaining--; }
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(fitPiece(pieces.get(i), Math.max(150, give[i])));
        return out;
    }

    /**
     * One report, trimmed to {@code maxTokens}. A report is the SUB-QUESTION line, a SUMMARY (a paragraph, often a
     * numbered list over several lines), then the NOTES — the lines with "— source:" that carry the evidence. The notes
     * come first in the room (up to three quarters), the summary takes what is left (a quarter at most), the
     * sub-question always. Measured on the test box's record: a summary-first cut kept 2 of 57 sources.
     */
    static String fitPiece(String piece, int maxTokens) {
        if (estTokens(piece) <= maxTokens) return piece;
        String[] lines = piece.split("\n");
        List<String> summary = new ArrayList<>(), notes = new ArrayList<>();
        String head = lines.length > 0 ? lines[0] : "";
        for (int i = 1; i < lines.length; i++) { String l = lines[i]; if (l.startsWith("- ") && l.contains("— source: ")) notes.add(l); else if (!l.isBlank()) summary.add(l); }
        int room = Math.max(60, maxTokens - estTokens(head) - 2);
        StringBuilder out = new StringBuilder(head);
        int notesRoom = notes.isEmpty() ? 0 : room * 3 / 4, usedNotes = 0, keptNotes = 0;
        List<String> keptNoteLines = new ArrayList<>();
        for (String l : notes) { int t = estTokens(l) + 1; if (usedNotes + t > notesRoom) break; keptNoteLines.add(l); usedNotes += t; keptNotes++; }
        int summaryRoom = Math.max(40, room - usedNotes);
        StringBuilder sum = new StringBuilder();
        for (String l : summary) { if (sum.length() > 0) sum.append('\n'); sum.append(l); }
        String summaryText = trimTokens(sum.toString(), summaryRoom);
        if (!summaryText.isBlank()) out.append('\n').append(summaryText);
        for (String l : keptNoteLines) out.append('\n').append(l);
        int dropped = notes.size() - keptNotes;
        if (dropped > 0) out.append("\n…[").append(dropped).append(" more note(s) of this report trimmed to fit; all of it is on the record]");
        return out.toString();
    }

    /** The coverage block the writer sees first: every sub-investigation with how many sources it noted — so no lane can be called empty unread. */
    static String coverage(List<String> pieces) {
        StringBuilder b = new StringBuilder("COVERAGE — what each sub-investigation found (its notes follow; a lane listed with sources here has evidence, whatever is trimmed below):\n");
        int i = 0;
        for (String p : pieces) {
            i++;
            String head = p.startsWith("SUB-QUESTION: ") ? p.substring(14, Math.min(p.length(), p.indexOf('\n') < 0 ? p.length() : p.indexOf('\n'))) : "(unnamed)";
            b.append("- #").append(i).append(" ").append(Acquisitions.compress(head, 140)).append(": ").append(sourcesNoted(p)).append(" source(s) noted\n");
        }
        return b.toString();
    }

    static int sourcesNoted(String piece) {
        int c = 0; Matcher m = Pattern.compile("— source: ").matcher(piece);
        while (m.find()) c++;
        return c;
    }

    static final Pattern SAYS_EMPTY = Pattern.compile("(?i)[^.\\n]*\\b(no (direct |published |empirical )?evidence|found nothing|nothing (was )?found|no sources?|did not (find|surface|locate)|could not (find|locate)|remains? untested|not (been )?(tested|studied|examined))\\b[^.\\n]*");

    /**
     * After synthesis: every sentence in which the answer says a thing was not found, matched by its words against the
     * sub-questions; when the matched sub-investigation noted three or more sources, that is a claim of absence over
     * evidence the writer did not read. Returns one line per such case.
     */
    static List<String> coverageCheck(String answer, List<String> pieces) {
        List<String> out = new ArrayList<>();
        if (answer == null || pieces.isEmpty()) return out;
        // the words that tell one sub-question from another: not the ones most heads share, and not the words of absence
        List<Set<String>> heads = new ArrayList<>();
        Map<String, Integer> df = new HashMap<>();
        for (String p : pieces) {
            String head = p.startsWith("SUB-QUESTION: ") ? p.substring(0, p.indexOf('\n') < 0 ? p.length() : p.indexOf('\n')) : p;
            Set<String> ht = Frontier.terms(head); heads.add(ht);
            for (String w : ht) df.merge(w, 1, Integer::sum);
        }
        Set<String> generic = Set.of("evidence", "found", "find", "sources", "source", "direct", "specific", "specifically", "question", "questions", "research",
                "gathered", "whether", "remains", "remain", "untested", "surveyed", "literature", "studies", "study", "exact", "exactly", "any", "the", "and",
                "how", "what", "which", "does", "did", "not", "nor", "was", "were", "been", "that", "this", "these", "those", "from", "with", "about", "into", "there");
        Matcher m = SAYS_EMPTY.matcher(answer);
        while (m.find()) {
            String sentence = m.group().strip();
            Set<String> st = new HashSet<>(Frontier.terms(sentence));
            st.removeIf(w -> generic.contains(w) || df.getOrDefault(w, 0) > Math.max(1, pieces.size() / 2));
            List<String> hits = new ArrayList<>();
            for (int i = 0; i < pieces.size(); i++) {
                String p = pieces.get(i);
                int shared = 0; for (String w : st) if (heads.get(i).contains(w)) shared++;
                String in = EarlierRuns.reportOf(p);   // an earlier run's report: its notes are in that report, not under this one's Worker findings
                if (shared >= 3 && sourcesNoted(p) >= 3) hits.add("#" + (i + 1) + " (" + sourcesNoted(p) + " sources" + (in.isEmpty() ? "" : ", in " + in) + ")");
            }
            if (!hits.isEmpty()) out.add("the answer says \"" + Acquisitions.compress(sentence, 160) + "\" while sub-investigation " + String.join(" and ", hits) + " noted sources on it (see Worker findings)");
        }
        return out;
    }

    // ---- the live adapters ----

    /** The daemon's drive: the OpenAI-compatible chat client. */
    /** The conversation's seat: thinking off and temperature 0, so the words come out instead of the thinking (the Librarian, 2026-09-13). */
    public static Drive calmDrive(String baseUrl, String model) { return calmDrive(new DriveClient(baseUrl, model)); }

    static Drive calmDrive(DriveClient c) {
        return new Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return c.chatOps(messages, tools, maxTokens, toolChoice); }
            @Override public String classify(ArrayNode messages, int maxTokens) { return c.classify(messages, maxTokens); }
            @Override public int contextWindow() { return c.contextWindow(); }
            @Override public String model() { return c.model(); }   // the conversation's brain reads its tier off the name; a seat that did not say it was taken for a large model
        };
    }

    /** The judge seat when one is set, else the workers' drive — calm, for a conversation. */
    public static Drive calmJudgeDrive(String workersDrive, String workersModel) {
        String[] seat = judgeSeat(workersDrive, workersModel);
        return calmDrive(seat[0], seat[1]);
    }

    public static Drive drive(String baseUrl, String model) { return drive(new DriveClient(baseUrl, model)); }

    static Drive drive(DriveClient c) {
        return new Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) {
                return c.chat(messages, tools, maxTokens, toolChoice);
            }
            @Override public String classify(ArrayNode messages, int maxTokens) { return c.classify(messages, maxTokens); }
            @Override public int contextWindow() { return c.contextWindow(); }
            @Override public String model() { return c.model(); }
            @Override public ObjectNode decide(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return c.chatOps(messages, tools, maxTokens, toolChoice); }
        };
    }

    /**
     * The live web tools: search (with its steerer) and fetch (which checks each page and captures its raw text to the library). Under a
     * run's content policy, every one of them applies the run's lists and the fetch checks each page for what the run leaves out.
     */
    public static Tools webTools() {
        return new Tools() {
            private final ThreadLocal<WebSearchTool> last = new ThreadLocal<>();
            @Override public List<Tool> web(String focus) { return web(focus, ContentPolicy.defaults()); }
            @Override public List<Tool> web(String focus, ContentPolicy policy) {
                ContentPolicy p = policy == null ? ContentPolicy.defaults() : policy;
                var search = new WebSearchTool().focus(focus).policy(p.fetchPolicy());
                var fetch = new WebFetchTool().focus(focus).policy(p);
                last.set(search);
                List<Tool> out = new ArrayList<>(List.of(search, new ScholarSearchTool().policy(p.fetchPolicy()), fetch));
                // the record sources, the ones in the languages this sub-question is about first
                List<String> languages = new ArrayList<>(List.of(Lanes.ownLanguage(focus == null ? "" : focus)));
                for (Lanes.Lane lane : Lanes.detect(focus, null)) languages.add(lane.code());
                var records = new RecordSearchTool(languages, focus).policy(p.fetchPolicy());
                if (RECORDS && records.any()) out.add(records);
                // YouTube, where the video helper is installed: videos and channels are sources like pages are
                if (Video.installed()) { out.add(new VideoSearchTool()); out.add(new ChannelUploadsTool()); out.add(new VideoDetailsTool().policy(p)); out.add(new ChannelsLikeTool()); }
                // the archives and the old sources (0.5.5): in every run, the model picks which to use; a field adds rules, never tools
                out.add(new ArchiveSearchTool().policy(p.fetchPolicy())); out.add(new OldNewspapersTool().policy(p.fetchPolicy()));
                out.add(new NdlFulltextTool()); out.add(new SoftwareArchiveTool()); out.add(new VideoSitesTool()); out.add(new PodcastSearchTool().policy(p));
                out.add(new ProductSearchTool());   // the shops and the catalogues (0.6.0): what is for sale now, behind the person's keys
                // the places of 0.7.0, which search reaches by name: PubMed with PubMed Central's full text and Semantic Scholar, free; Exa and
                // Tavily with the keeper's key, while the month's limit allows; and the keeper's own search service
                out.add(new PubMedSearchTool().policy(p.fetchPolicy())); out.add(new SemanticScholarTool().policy(p.fetchPolicy()));
                if (ExaSearchTool.open()) out.add(new ExaSearchTool().policy(p.fetchPolicy()));
                if (TavilySearchTool.open()) out.add(new TavilySearchTool().policy(p.fetchPolicy()));
                if (CustomSearchTool.open()) out.add(new CustomSearchTool(Places.customName()).policy(p.fetchPolicy()));
                out.add(new ForumSearchTool());   // the discussion threads (0.6.6): Reddit through the archive, the Stack Exchange sites through their API
                out.add(new BookSearchTool().policy(p));   // the book catalogues (0.6.0): only a book they return may be named — recorded on the run's policy for the write-up's title check
                return out;
            }
            @Override public BooleanSupplier exhausted() {
                var s = last.get();
                return s == null ? () -> false : () -> s.steer().exhausted();
            }
        };
    }
}
