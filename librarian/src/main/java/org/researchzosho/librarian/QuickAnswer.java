package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.drive.ContentJudge;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.Declined;
import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.Gated;
import org.researchzosho.drive.Judge;
import org.researchzosho.drive.PageGuard;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.DocText;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.ImageText;
import org.researchzosho.tools.PageCheck;
import org.researchzosho.tools.Pieces;
import org.researchzosho.tools.PlaceRows;
import org.researchzosho.tools.WebSearchTool;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The quick answer ({@code library_quick}, {@code researchzosho quick}): a question in, one checked answer out in seconds, nothing kept on
 * the shelves. For an agent that needs an answer it can act on now, where a research run takes many minutes and writes a report for a
 * person (docs/DESIGN_AGENTS_FIRST.md).
 *
 * <ol>
 *   <li><b>Search.</b> The question as typed is searched at once; beside it one small model call proposes up to two more short keyword
 *       queries, each searched as it arrives. At most three searches; a proposal that comes after {@link Limits#proposeMs} is left out.
 *       The library's own web search ({@link WebSearchTool}): the person's places, limits and tallies, and the content rules' lists.</li>
 *   <li><b>Pick.</b> The results are taken in turn by rank, one address once ({@link Fetch#canonical}), leaving out what is no text.</li>
 *   <li><b>Read.</b> With no model, three more pages than are wanted are fetched and converted side by side, within a short window
 *       ({@link Limits#fetchMs}), longer only while fewer than are wanted are back: one slow or walled page holds nothing up. The library's
 *       own fetcher, address guard, wall detection and readers.</li>
 *   <li><b>Page check.</b> The pages back go to the page check in the order of their rank ({@link PageCheck}, on what the answer reads of
 *       each page), and the answer reads the first {@code sources} by rank that pass: a page left out is replaced by the next by rank.</li>
 *   <li><b>Write.</b> One model call: the question and each page's kept passages whole, the text its statements are checked against,
 *       fenced, within a share of the model's window ({@link #PROMPT_SHARE}) and what it can read in time to write and check the answer
 *       ({@link #readTokens}). At most eight lines, one fact about the subject a line with its
 *       source numbers; what the pages leave unsettled on one line that starts "Open:", the writer's own note, which is not checked.</li>
 *   <li><b>Check.</b> Each statement against the text of each source it cites, by the report check's discipline ({@link ClaimCheck}),
 *       side by side as the model's slots allow.</li>
 *   <li><b>Answer.</b> The statements that stood and carry a passage of their page found there word for word, in order, each with its
 *       source numbers; every statement listed with its verdict.</li>
 * </ol>
 *
 * <p>The whole call has a ceiling ({@link #SECONDS}): at the ceiling the result goes out with what is done, the statements not yet checked
 * {@code not_checked} and out of the answer. The program ends the stage; nothing tells the model its time is short. Every model call goes
 * through the library's drive client, held to the caps as every billable send is, and the call puts one line on the spending ledger.
 */
public final class QuickAnswer {
    private QuickAnswer() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The result's shape: a field renamed or a verdict word changed is a new shape. */
    public static final int SHAPE = 1;
    /** Pages read by default, and the most a call may ask for. */
    public static final int DEFAULT_SOURCES = 5, MOST_SOURCES = 8;
    /** The most statements an answer has, the most queries the proposal adds, and how many more pages are asked for than are wanted. */
    static final int MOST_STATEMENTS = 8, MOST_PROPOSED = 2, MORE_ASKED = 3;
    /** The longest question a quick answer takes, in characters. */
    static final int LONGEST_QUESTION = 2000;
    /** The setting of the whole call's ceiling, in seconds; unset, {@value #HOSTED_SECONDS} on a hosted model and {@value #LOCAL_SECONDS} on any other. */
    public static final String SECONDS = "RESEARCHZOSHO_QUICK_SECONDS";
    /**
     * The ceiling of a quick answer or a draft check unless it is set, in seconds: on a hosted model ({@link CiteCheck#hosted}), and on any
     * other. A model on the person's own card reads and writes slower: on the 27B a Japanese answer was written in time and the 50 seconds
     * ran out before any statement was checked; given 110 it was done in 67 (2026-12-03).
     */
    public static final int HOSTED_SECONDS = 50, LOCAL_SECONDS = 90;
    /** The ceiling one call may ask for ({@code seconds}), in seconds: at least, at most. Past five minutes a research run is the call to make. */
    public static final int LEAST_SECONDS = 5, MOST_SECONDS = 300;
    /** The setting of how many model calls a quick answer makes at once; unset, as many as a research run's readers ({@link ModelSlots}). */
    public static final String SLOTS = "RESEARCHZOSHO_QUICK_SLOTS";

    // ---- the parts a call works with (a test stands in for each) ----

    /** A search result: its address and its title as the engine gave it. */
    public record Hit(String url, String title) { }

    /** A web search: the results of a query, best first. */
    public interface Search { List<Hit> search(String query) throws Exception; }

    /** A page as the answer reads it: its address after redirects, its title, the text read of it; or why it was not read. */
    public record Page(String url, String title, String text, String notRead) {
        public static Page read(String url, String title, String text) { return new Page(url, title == null ? "" : title, text, null); }
        public static Page not(String url, String why) { return new Page(url, "", "", why == null ? "not read" : why); }
        public boolean readable() { return notRead == null && text != null && !text.isBlank(); }
    }

    /** Fetches one page and converts it to text, within its own short limit, with no model: the text is what the answer reads of it. */
    public interface Reader { Page read(String url) throws Exception; }

    /** The page check on what the answer reads of a page ({@link PageCheck}): null when the page is kept, else what it was left out as. */
    public interface Checker { String leftOut(Page page) throws Exception; }

    /** A limit of a stage: a future that completes when {@code ms} have passed since it was asked for. {@code what} names the stage. */
    public interface Timer { CompletableFuture<Void> after(String what, long ms); }

    /** The clock's own timer. */
    public static final Timer REAL_TIME = (what, ms) -> CompletableFuture.runAsync(() -> { }, CompletableFuture.delayedExecutor(Math.max(0, ms), TimeUnit.MILLISECONDS));

    /**
     * The limits of a call: pages to read; the whole call's ceiling; how long the query proposal is waited for, and the searches; the
     * fetch window ({@code fetchMs}: the pages fetched side by side are waited for this long, longer only while fewer than {@code sources} are
     * back); the reading's own limit ({@code readMs}); the page check's ({@code pageCheckMs}); how much of a page is read and checked
     * ({@code keepChars}), which the writer reads whole within its share of the model's window ({@link #PROMPT_SHARE}); how long the call waits, after its result is
     * made, for the calls it ended to give back what they spent ({@code graceMs}).
     */
    public record Limits(int sources, long ceilingMs, long proposeMs, long searchMs, long fetchMs, long readMs, long pageCheckMs, int keepChars, long graceMs) {
        public Limits { sources = Math.max(1, Math.min(MOST_SOURCES, sources)); }
        Limits withSources(int n) { return new Limits(n, ceilingMs, proposeMs, searchMs, fetchMs, readMs, pageCheckMs, keepChars, graceMs); }
        Limits withCeiling(long ms) { return new Limits(sources, ms, proposeMs, searchMs, fetchMs, readMs, pageCheckMs, keepChars, graceMs); }
        /** These limits, the ceiling held to {@code mostMs} when that is shorter (0: no such limit). */
        Limits within(long mostMs) { return mostMs > 0 && mostMs < ceilingMs ? withCeiling(mostMs) : this; }

        /** The library's own: the ceiling from the setting, else by the model's kind ({@code hosted}), the rest fixed. */
        static Limits configured(int sources, boolean hosted) {
            return new Limits(sources, configuredSeconds(SECONDS, hosted) * 1000L, 4_000, 10_000, 3_000, 20_000, 20_000, 8_000, 2_000);
        }
    }

    /**
     * The ceiling the setting {@code key} gives a call, in seconds: its value when set (at least {@value #LEAST_SECONDS} and at most
     * {@value #MOST_SECONDS}, the same range a call may ask for: a program that waits for an answer waits by that range, and until
     * 2026-12-05 a setting above it gave calls that outlasted every such wait), else {@value #HOSTED_SECONDS} on a hosted model and
     * {@value #LOCAL_SECONDS} on any other.
     */
    static int configuredSeconds(String key, boolean hosted) { return Math.min(MOST_SECONDS, Math.max(LEAST_SECONDS, Config.getInt(key, hosted ? HOSTED_SECONDS : LOCAL_SECONDS))); }

    /**
     * The ceiling a call asks for in its argument {@code seconds}; 0 when it asks for none. A number from {@value #LEAST_SECONDS} to
     * {@value #MOST_SECONDS}, else the call is refused with a sentence that says so, what the seconds are for ({@code what}) and the
     * setting that stands without them ({@code setting}).
     */
    static int askedSeconds(JsonNode args, String what, String setting) {
        JsonNode s = args.path("seconds");
        if (s.isMissingNode() || s.isNull()) return 0;
        int n = s.asInt(-1);
        if (n < LEAST_SECONDS || n > MOST_SECONDS) throw ProtocolError.invalidArgs("seconds is a number from " + LEAST_SECONDS + " to " + MOST_SECONDS + ": the most seconds "
                + what + " may take. Without it, the setting " + setting + " stands, else " + HOSTED_SECONDS + " seconds on a hosted model and " + LOCAL_SECONDS + " on any other.");
        return n;
    }

    /** How long one page may take to come, its own limit. */
    static final Duration PAGE_LIMIT = Duration.ofSeconds(8);
    /** How long one question of a page's check may take. */
    static final Duration PAGE_CHECK_LIMIT = Duration.ofSeconds(15);

    /**
     * What a call works with: the model, the search, the page reader, the page check, the clock and its timer, how many model calls go at
     * once ({@code slots}, shared with the page checks), and the question's harm check (whether it is a person asking about harming
     * themselves).
     */
    public record Parts(Researcher.Drive drive, Search search, Reader reader, Checker check, Timer timer, LongSupplier clock, Semaphore slots, Function<String, ContentOffer.Harm> harm,
                        Supplier<Pace> pace, DoubleSupplier tokenScale) {
        /** The parts, the model's paces to be measured by the call's own calls ({@link DriveClient.Reads}), its tokens estimated uncorrected. */
        public Parts(Researcher.Drive drive, Search search, Reader reader, Checker check, Timer timer, LongSupplier clock, Semaphore slots, Function<String, ContentOffer.Harm> harm) {
            this(drive, search, reader, check, timer, clock, slots, harm, null, null);
        }
        /** The same, the model's paces said ({@code pace}). */
        public Parts(Researcher.Drive drive, Search search, Reader reader, Checker check, Timer timer, LongSupplier clock, Semaphore slots, Function<String, ContentOffer.Harm> harm, Supplier<Pace> pace) {
            this(drive, search, reader, check, timer, clock, slots, harm, pace, null);
        }
    }

    /** The parts for a call on the model entry {@code e}, for {@code question}, within {@code limits}. */
    public interface PartsFor { Parts of(ModelEntries.Entry e, String question, Limits limits); }

    /** What one answer came to: the result, what it used, the refusal that stopped it (null for none), and how long it took. */
    record Answered(ObjectNode result, int searches, int fetches, int modelCalls, Gated.Refused refused, long tookMs) { }

    // ---- what a person or a program reads, in plain words ----

    static final String SAID_NO_RESULTS = "The web search found no page for this question.";
    static final String SAID_NO_PAGE = "None of the pages the search found could be read in time.";
    static final String SAID_NOT_WRITTEN = "The time ran out before the answer was written.";
    static final String SAID_SILENT = "The model gave no answer, so there was nothing to check.";
    static final String DEEPER_SAID = "A research run reads many more sources and checks every figure.";

    // ---- one call, as the protocol gives it ----

    /**
     * One quick answer for {@code args} ({@code question}, {@code sources}, {@code seconds}, {@code model}, {@code allow}) asked by {@code patron}: who may
     * spend what is checked first, as for a research run; then the answer; then its one line on the spending ledger, which {@code spent.usd}
     * is. {@code partsFor} makes the parts for the model entry the call runs on, {@code limitsFor} its limits, whose ceiling the call's own
     * {@code seconds} replace. The caller has checked that the patron may write.
     */
    static ObjectNode call(LibraryStore store, JsonNode args, Patrons.Patron patron, PartsFor partsFor, Function<ModelEntries.Entry, Limits> limitsFor) throws IOException {
        String question = LibraryProtocol.reqStr(args, "question").strip();
        if (question.isEmpty()) throw ProtocolError.invalidArgs("question is empty.");
        if (question.length() > LONGEST_QUESTION) throw ProtocolError.invalidArgs("A quick answer takes a question of up to " + LONGEST_QUESTION + " characters. A longer one is for library_research.");
        int sources = args.path("sources").isMissingNode() || args.path("sources").isNull() ? DEFAULT_SOURCES : args.path("sources").asInt(-1);
        if (sources < 1 || sources > MOST_SOURCES) throw ProtocolError.invalidArgs("sources is a number from 1 to " + MOST_SOURCES + " (the pages read; 5 when not given).");
        int asked = askedSeconds(args, "the answer", "quick.seconds");
        Vouching.Free free = Vouching.free();
        String named = free != null ? "" : args.path("model").asText("").strip();
        ModelEntries.Entry entry = free != null ? freeEntry(args, free) : entryFor(store, named);
        if (free != null) sources = Math.min(sources, DEFAULT_SOURCES);   // a caller with no account: at most the service's own, a larger number brought down
        Limits configured = limitsFor.apply(entry).withSources(sources);
        Limits own = asked > 0 && (free == null || asked * 1000L <= configured.ceilingMs()) ? configured.withCeiling(asked * 1000L) : configured;   // the call's own seconds, else the library's
        ObjectNode deeper = deeper(store, question, entry, named, PhoneRules.phoneId(patron));
        if (free != null) { deeper.put("needs_account", true); deeper.put("sign_in", free.signIn()); deeper.put("said", FreeCalls.deeperSaid(free.signIn())); }   // a research run needs an account (0.8.7)

        // who may spend what, the account's use, the counted calls and the call's line on the ledger, as every call an agent makes on the model
        return Metered.run(store, patron, entry, SpendPurse.ANSWER, "answered", said -> refusedResult(question, deeper, said), mostMs -> {
            Limits limits = own.within(mostMs);   // under an account service, never longer than the minutes the service gave its use (a plug-in's; the built-in caps give none)
            Parts parts = partsFor.of(entry, question, limits);
            // the call's ceiling and its time start here, before the question's own check
            long startedAt = parts.clock().getAsLong();
            CompletableFuture<Void> ceiling = parts.timer().after("ceiling", limits.ceilingMs());
            List<String> allow = LibraryProtocol.allowOf(args);
            ContentOffer.Harm harm = allow.contains(ContentPolicy.SELF_HARM) ? ContentOffer.Harm.NONE : parts.harm().apply(question);
            // a question that reads as a person asking about harming themselves starts nothing until the person says yes, as a research run
            if (harm == ContentOffer.Harm.SURE) throw ProtocolError.confirm(ContentOffer.confirmMessage(LibraryProtocol.localeOf(args)), LibraryProtocol.helpData(args));
            // nothing from here refuses the call with a status of its own: a program that waits over HTTP is written a blank every couple
            // of seconds while it works, and closing the connection stops it (2026-12-05)
            Hangup.begun();
            Answered a = answer(question, parts, limits, deeper, ceiling, startedAt);
            if (harm == ContentOffer.Harm.UNSURE) {   // the judge could not tell: the help is shown anyway, it costs nothing
                Locale l = LibraryProtocol.localeOf(args);
                a.result().putObject("help").put("text", l == null ? CrisisHelp.text() : CrisisHelp.text(l)).setAll(LibraryProtocol.helpData(args));
            }
            return new Metered.Done(a.result(), a.refused(), a.tookMs(), a.modelCalls());
        });
    }

    /**
     * The model entry a caller with no account is answered on (0.8.7): the service's own default, never best judgement's choice nor another
     * entry. A model named that is not the default's own name is refused before anything starts, which costs the caller nothing.
     */
    static ModelEntries.Entry freeEntry(JsonNode args, Vouching.Free free) {
        ModelEntries.Entry own = ModelEntries.defaultEntry();
        String named = args.path("model").asText("").strip();
        if (!named.isEmpty() && !named.equalsIgnoreCase(own.name())) {
            ObjectNode extra = M.createObjectNode().put("sign_in", free.signIn());
            throw ProtocolError.forbidden(FreeCalls.ownModelSaid(free.signIn()), extra);
        }
        return own;
    }

    /** The model entry a call runs on: the one named, best judgement when that is named or is the default, else the library's own. */
    static ModelEntries.Entry entryFor(LibraryStore store, String named) {
        String n = named == null ? "" : named.strip().toLowerCase(Locale.ROOT);
        if (n.isEmpty() && Auto.isDefault()) n = Auto.NAME;
        if (n.equals(Auto.NAME)) return Auto.choose(store, new Auto.Job("answer", "B", true, Config.getInt("RESEARCHZOSHO_AUTO_WAIT_MINUTES", 5))).entry();
        if (n.isEmpty() || n.equals(ModelEntries.DEFAULT)) return ModelEntries.defaultEntry();
        ModelEntries.Entry e = ModelEntries.get(n);
        if (e == null) throw ProtocolError.invalidArgs(ModelEntries.noMatch(n));
        return e;
    }

    /**
     * The offer of a research run: the call exactly as it would be sent, and what the library expects such a run to take and cost, from its
     * own figures: its average for research on this model ({@link Spend#average}), else the figure a person is told before a run
     * ({@link Holds#beforeRun}); nothing for a model that costs nothing. A figure the library does not have is left out.
     */
    static ObjectNode deeper(LibraryStore store, String question, ModelEntries.Entry e, String named, String phoneId) {
        ObjectNode d = M.createObjectNode();
        d.put("tool", "library_research");
        ObjectNode a = d.putObject("arguments");
        a.put("question", question);
        if (named != null && !named.isBlank()) a.put("model", named.strip());
        double[] avg = e == null ? null : Spend.average(store, e.model(), "research");
        if (avg != null) d.put("about_minutes", Math.max(1, Math.round(avg[0])));
        Double usd = avg != null ? Double.valueOf(avg[1]) : null;
        if (usd == null) {
            ObjectNode before = null;
            try { before = Holds.beforeRun(store, named == null ? "" : named.strip(), false, phoneId, false); } catch (RuntimeException ignored) { }
            if (before != null && before.has("expected_dollars")) usd = before.path("expected_dollars").asDouble();
            else if (e != null && !Hosted.on(store) && Auto.candidate(store, e, Auto.Job.research(false)).free()) usd = 0.0;
        }
        if (usd != null) d.put("about_usd", Math.round(usd * 100) / 100.0);
        d.put("said", DEEPER_SAID);
        return d;
    }

    /** A call that started nothing: the library's sentence, every count nothing. */
    static ObjectNode refusedResult(String question, ObjectNode deeper, String said) {
        ObjectNode r = shell(question);
        r.set("deeper", deeper);
        ObjectNode spent = r.putObject("spent"); spent.put("usd", 0.0); spent.put("searches", 0); spent.put("pages", 0); spent.put("model_calls", 0); spent.put("tokens_in", 0); spent.put("tokens_out", 0);
        ObjectNode took = r.putObject("took_ms"); for (String k : List.of("total", "search", "read", "page_check", "write", "check")) took.put(k, 0);
        r.put("said", said);
        return r;
    }

    private static ObjectNode shell(String question) {
        ObjectNode r = M.createObjectNode();
        r.put("shape", SHAPE);
        r.put("question", question);
        r.put("answer", "");
        r.putArray("claims");
        r.putArray("sources");
        r.putArray("open");
        ObjectNode c = r.putObject("checked");
        c.put("claims", 0); for (String k : ClaimCheck.CHECKS) c.put(k, 0);
        return r;
    }

    // ---- the answer ----

    /**
     * The answer to {@code question} with {@code parts} within {@code limits}: {@code ceiling} completes when the call's time is up, and
     * {@code startedAt} is when the call began, on the parts' clock; {@code deeper} is the offer the result carries.
     */
    static Answered answer(String question, Parts parts, Limits limits, ObjectNode deeper, CompletableFuture<Void> ceiling, long startedAt) {
        Run run = new Run(question, parts, limits);
        try { return run.go(deeper, ceiling, startedAt); }
        finally { run.end(); }
    }

    /** One page the answer read, with the place of its address among the candidates. */
    record Got(int rank, Hit hit, Page page) { }

    /** What the model wrote: its statements and its open lines, or why there are none ({@code said}). */
    record Written(List<Statement> statements, List<String> open, String said) { }

    /** One statement as written (with its source numbers), the claim it makes (without them), and the numbers of the pages read that it cites. */
    record Statement(String text, String claim, List<Integer> sources) { }

    private static final class Run extends CallWork {
        final String question;
        final Parts parts;
        final Limits lim;
        final AtomicInteger searches = new AtomicInteger(), fetches = new AtomicInteger();
        long t0;

        Run(String question, Parts parts, Limits lim) {
            super("quick-answer", parts.drive(), parts.slots(), parts.clock(), lim.graceMs());
            this.question = question; this.parts = parts; this.lim = lim;
        }

        Answered go(ObjectNode deeper, CompletableFuture<Void> ceiling, long startedAt) {
            t0 = startedAt;
            this.ceiling = ceiling;
            // a stop of whoever waits on the call ends it after the stage it is in, with nothing more started (2026-12-04)
            long s0 = now();
            CallProgress.stage(0, 5, CallProgress.QUICK[0]);   // a caller that asked to be told hears each stage as it begins (2026-12-05)
            List<List<Hit>> found = search();
            stopHere();
            long searchMs = now() - s0;
            long r0 = now();
            CallProgress.stage(1, 5, CallProgress.QUICK[1]);
            List<Hit> candidates = pick(found);
            List<Got> back = candidates.isEmpty() || ceiling.isDone() || refused.get() != null ? List.of() : fetch(candidates);
            stopHere();
            long readMs = now() - r0;
            long p0 = now();
            CallProgress.stage(2, 5, CallProgress.QUICK[2]);
            List<Got> pages = back.isEmpty() || ceiling.isDone() || refused.get() != null ? List.of() : pageCheck(back);
            stopHere();
            long pageCheckMs = now() - p0;
            long w0 = now();
            CallProgress.stage(3, 5, CallProgress.QUICK[3]);
            Written w;
            if (refused.get() != null) w = new Written(List.of(), List.of(), refused.get().getMessage());
            else if (candidates.isEmpty()) w = new Written(List.of(), List.of(), SAID_NO_RESULTS);
            else if (pages.isEmpty()) w = new Written(List.of(), List.of(), ceiling.isDone() ? SAID_NOT_WRITTEN : SAID_NO_PAGE);
            else w = write(pages);
            stopHere();
            long writeMs = now() - w0;
            long c0 = now();
            CallProgress.stage(4, 5, CallProgress.QUICK[4]);
            List<ClaimCheck.Verdict> verdicts = w.statements().isEmpty() ? List.of() : check(w.statements(), pages);
            stopHere();
            long checkMs = now() - c0;
            String said = refused.get() != null ? refused.get().getMessage() : w.said();
            ObjectNode r = assemble(w, verdicts, pages, deeper, said);
            ObjectNode took = r.putObject("took_ms");
            took.put("total", now() - t0); took.put("search", searchMs); took.put("read", readMs); took.put("page_check", pageCheckMs); took.put("write", writeMs); took.put("check", checkMs);
            if (said != null && !said.isEmpty()) r.put("said", said);
            return new Answered(r, searches.get(), fetches.get(), calls.get(), refused.get(), now() - t0);
        }

        // ---- 1. search ----

        List<List<Hit>> search() {
            CompletableFuture<List<Hit>> own = async(() -> { searches.incrementAndGet(); return parts.search().search(question); });
            CompletableFuture<List<String>> proposed = async(this::propose).exceptionally(e -> { note(e); return List.of(); });
            CompletableFuture<List<String>> late = parts.timer().after("propose", lim.proposeMs()).thenApply(v -> null);
            // the proposal is taken when it comes before its limit, and each of its queries searched as it comes; a late one is left out
            CompletableFuture<List<String>> inTime = proposed.applyToEither(late, x -> x);
            CompletableFuture<List<CompletableFuture<List<Hit>>>> more = inTime.thenApply(qs -> {
                List<CompletableFuture<List<Hit>>> fs = new ArrayList<>();
                if (qs != null && !over.get()) for (String q : qs) fs.add(async(() -> { searches.incrementAndGet(); return parts.search().search(q); }));
                return fs;
            });
            CompletableFuture<Void> all = CompletableFuture.allOf(quiet(own), more.thenCompose(fs -> CompletableFuture.allOf(fs.stream().map(QuickAnswer::quiet).toArray(CompletableFuture[]::new))));
            waitFor(all, parts.timer().after("search", lim.searchMs()));
            List<List<Hit>> out = new ArrayList<>();
            out.add(done(own));
            if (more.isDone() && !more.isCompletedExceptionally()) for (CompletableFuture<List<Hit>> f : more.join()) out.add(done(f));
            return out;
        }

        List<Hit> done(CompletableFuture<List<Hit>> f) {
            if (!f.isDone()) return List.of();
            try { List<Hit> h = f.join(); return h == null ? List.of() : h; }
            catch (CompletionException | CancellationException e) { note(e); return List.of(); }
        }

        /** Up to two short keyword queries from the model, each on its own line. */
        List<String> propose() {
            ArrayNode msgs = M.createArrayNode();
            msgs.addObject().put("role", "user").put("content", proposePrompt(question));
            String raw;
            try (var step = Declines.step("propose two short web search queries for a question")) { raw = drive.classify(msgs, 80); }
            return proposals(raw, question);
        }

        // ---- 2. pick ----

        /** The results of the searches taken in turn by rank, one address once, leaving out what is no text. */
        List<Hit> pick(List<List<Hit>> found) {
            List<Hit> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            int longest = 0;
            for (List<Hit> l : found) longest = Math.max(longest, l.size());
            for (int rank = 0; rank < longest; rank++) {
                for (List<Hit> l : found) {
                    if (rank >= l.size()) continue;
                    Hit h = l.get(rank);
                    if (h == null || h.url() == null || !h.url().matches("(?i)https?://.+")) continue;
                    if (!seen.add(Fetch.canonical(h.url().strip()))) continue;
                    if (!text(h.url())) continue;
                    out.add(h);
                }
            }
            return out;
        }

        // ---- 3. read: fetch, then the page check ----

        /**
         * The reading's first step, with no model: the first {@code sources + 3} candidates fetched and converted side by side, one that cannot
         * be read as text replaced by the next candidate. It waits until every page asked for is back or the fetch window has passed, and past
         * the window only while fewer than {@code sources} readable pages are back, up to the reading's own limit. A page that comes back after
         * that is not waited for. The pages back, in the order of their rank.
         */
        List<Got> fetch(List<Hit> candidates) {
            Object lock = new Object();
            List<Got> back = new ArrayList<>();
            int[] next = {0}, inFlight = {0};
            boolean[] windowOver = {false};
            CompletableFuture<Void> done = new CompletableFuture<>();
            int most = lim.sources() + MORE_ASKED;
            Runnable[] launch = new Runnable[1];
            launch[0] = () -> {
                synchronized (lock) {
                    while (!done.isDone() && !over.get() && next[0] < candidates.size() && back.size() + inFlight[0] < most) {
                        int i = next[0]++;
                        inFlight[0]++;
                        Hit h = candidates.get(i);
                        fetches.incrementAndGet();   // a page asked for, whatever comes of it
                        async(() -> parts.reader().read(h.url())).whenComplete((p, e) -> {
                            synchronized (lock) {
                                inFlight[0]--;
                                if (e != null) note(e);
                                else if (p != null && p.readable() && !done.isDone()) back.add(new Got(i, h, p));
                                if (refused.get() != null || (windowOver[0] && back.size() >= lim.sources())) done.complete(null);
                            }
                            launch[0].run();
                        });
                    }
                    if (inFlight[0] == 0) done.complete(null);   // every page asked for is back, and there is none left to ask for
                }
            };
            launch[0].run();
            parts.timer().after("fetch", lim.fetchMs()).thenRun(() -> { synchronized (lock) { windowOver[0] = true; if (back.size() >= lim.sources()) done.complete(null); } });
            waitFor(done, parts.timer().after("read", lim.readMs()));
            List<Got> out;
            synchronized (lock) { out = new ArrayList<>(back); done.complete(null); }
            out.sort(Comparator.comparingInt(Got::rank));
            return out;
        }

        /**
         * The reading's second step: the pages back go to the page check in the order of their rank, no more at once than are still wanted,
         * and a page the check leaves out is replaced by the next one by rank. The first {@code sources} pages by rank that pass, in that order.
         */
        List<Got> pageCheck(List<Got> back) {
            Object lock = new Object();
            List<Got> passed = new ArrayList<>();
            int[] next = {0}, inFlight = {0};
            CompletableFuture<Void> done = new CompletableFuture<>();
            Runnable[] launch = new Runnable[1];
            launch[0] = () -> {
                synchronized (lock) {
                    while (!done.isDone() && !over.get() && refused.get() == null && next[0] < back.size() && passed.size() + inFlight[0] < lim.sources()) {
                        Got g = back.get(next[0]++);
                        inFlight[0]++;
                        async(() -> parts.check().leftOut(g.page())).whenComplete((why, e) -> {
                            synchronized (lock) {
                                inFlight[0]--;
                                if (e != null) note(e);   // a check that failed leaves the page out, as one that said so
                                else if (why == null && !done.isDone()) passed.add(g);
                                if (refused.get() != null) done.complete(null);
                            }
                            launch[0].run();
                        });
                    }
                    if (inFlight[0] == 0) done.complete(null);   // enough passed, or none is left to check
                }
            };
            launch[0].run();
            waitFor(done, parts.timer().after("page_check", lim.pageCheckMs()));
            List<Got> out;
            synchronized (lock) { out = new ArrayList<>(passed); done.complete(null); }
            out.sort(Comparator.comparingInt(Got::rank));
            return out.size() > lim.sources() ? new ArrayList<>(out.subList(0, lim.sources())) : out;
        }

        // ---- 4. write ----

        Written write(List<Got> pages) {
            ArrayNode msgs = M.createArrayNode();
            int window;
            try { window = drive.contextWindow(); } catch (RuntimeException e) { window = 0; }
            // the pages fit the time as well as the window (readTokens); with no reading pace measured, the window alone
            Pace pace = parts.pace() != null ? parts.pace().get() : measured();
            // the tokens estimated as the call's own model counts them, never as another model's answers corrected the process's estimate
            double scale = parts.tokenScale() != null ? parts.tokenScale().getAsDouble() : 1.0;
            long byTime = readTokens(question, Math.max(0, lim.ceilingMs() - (now() - t0)), pace, scale);
            msgs.addObject().put("role", "user").put("content", writePrompt(question, pages, window > 0 ? window : FALLBACK_WINDOW, byTime, scale));
            CompletableFuture<String> f = async(() -> {
                try (var step = Declines.step("write a short answer to a question from the pages given, one statement a line with its source numbers")) { return drive.prose(msgs, 700); }
            });
            waitFor(f, null);
            if (!f.isDone()) return new Written(List.of(), List.of(), SAID_NOT_WRITTEN);
            String raw;
            try { raw = f.join(); }
            catch (CompletionException | CancellationException e) {
                note(e);
                Throwable c = e.getCause() == null ? e : e.getCause();
                if (c instanceof Gated.Refused r) return new Written(List.of(), List.of(), r.getMessage());
                if (c instanceof Declined d) return new Written(List.of(), List.of(), d.statement("to write the answer"));
                return new Written(List.of(), List.of(), SAID_SILENT);
            }
            if (raw == null || raw.isBlank()) return new Written(List.of(), List.of(), SAID_SILENT);
            return parse(raw, pages.size());
        }

        /** The paces the call's own calls were read and written at ({@link DriveClient.Reads}); 0 for what they do not tell. */
        Pace measured() { double r = reads.perSecond(); return new Pace(r, reads.writesPerSecond(r)); }

        // ---- 5. check ----

        List<ClaimCheck.Verdict> check(List<Statement> statements, List<Got> pages) {
            List<CompletableFuture<ClaimCheck.Verdict>> fs = new ArrayList<>();
            for (Statement s : statements) {
                List<ClaimCheck.Source> cited = new ArrayList<>();
                for (int n : s.sources()) { Got g = pages.get(n - 1); cited.add(new ClaimCheck.Source(n, g.page().url(), titleOf(g), g.page().text())); }
                if (cited.isEmpty()) fs.add(CompletableFuture.completedFuture(ClaimCheck.check(s.claim(), cited, drive, this::mayGoOn)));
                else fs.add(async(() -> ClaimCheck.check(s.claim(), cited, drive, this::mayGoOn)));
            }
            waitFor(CompletableFuture.allOf(fs.stream().map(QuickAnswer::quiet).toArray(CompletableFuture[]::new)), null);
            // what is done at this moment is the answer: a check that ends after it is not waited for
            List<ClaimCheck.Verdict> out = new ArrayList<>();
            for (CompletableFuture<ClaimCheck.Verdict> f : fs) {
                if (!f.isDone()) { out.add(ClaimCheck.Verdict.of(ClaimCheck.NOT_CHECKED, ClaimCheck.TIME_RAN_OUT)); continue; }
                try { out.add(f.join()); }
                catch (CompletionException | CancellationException e) {
                    note(e);
                    Throwable c = e.getCause() == null ? e : e.getCause();
                    out.add(ClaimCheck.Verdict.of(ClaimCheck.NOT_CHECKED, c instanceof Gated.Refused ? "a spending limit stopped its check" : "its check did not finish"));
                }
            }
            return out;
        }

        // ---- 6. the result ----

        ObjectNode assemble(Written w, List<ClaimCheck.Verdict> verdicts, List<Got> pages, ObjectNode deeper, String said) {
            ObjectNode r = shell(question);
            ArrayNode claims = (ArrayNode) r.get("claims");
            ObjectNode counts = (ObjectNode) r.get("checked");
            List<String> stood = new ArrayList<>();
            for (int i = 0; i < w.statements().size(); i++) {
                Statement s = w.statements().get(i);
                ClaimCheck.Verdict v = i < verdicts.size() ? verdicts.get(i) : ClaimCheck.Verdict.of(ClaimCheck.NOT_CHECKED, ClaimCheck.TIME_RAN_OUT);
                ObjectNode c = claims.addObject();
                c.put("text", s.text());
                ArrayNode src = c.putArray("sources"); s.sources().forEach(src::add);
                c.put("check", v.check());
                if (!v.quote().isEmpty()) { c.put("quote", v.quote()); c.put("quote_source", v.quoteSource()); }
                if (!v.why().isEmpty()) c.put("why", v.why());
                counts.put(v.check(), counts.path(v.check()).asInt() + 1);
                if (v.check().equals(ClaimCheck.SUPPORTED) && !v.quote().isEmpty()) stood.add(s.text());   // stood, and its page's words show it
            }
            counts.put("claims", w.statements().size());
            r.put("answer", String.join(" ", stood));
            ArrayNode sources = (ArrayNode) r.get("sources");
            for (int i = 0; i < pages.size(); i++) sources.addObject().put("n", i + 1).put("url", pages.get(i).page().url()).put("title", Untrusted.line(titleOf(pages.get(i)), 160));
            ArrayNode open = (ArrayNode) r.get("open");
            w.open().forEach(open::add);
            r.set("deeper", deeper);
            ObjectNode spent = r.putObject("spent");
            spent.put("usd", 0.0); spent.put("searches", searches.get()); spent.put("pages", fetches.get()); spent.put("model_calls", calls.get()); spent.put("tokens_in", 0); spent.put("tokens_out", 0);
            return r;
        }
    }

    static <T> CompletableFuture<Void> quiet(CompletableFuture<T> f) { return f.handle((x, e) -> null); }

    /** A page's title: its own, else the one the search gave. */
    static String titleOf(Got g) {
        String t = g.page().title();
        return t == null || t.isBlank() ? (g.hit().title() == null ? "" : g.hit().title()) : t;
    }

    /** An address whose page can be read as text quickly: not a picture, a sound, a video or an archive by its name, nor a video site's page. */
    static boolean text(String url) {
        String path;
        String host;
        try { URI u = URI.create(url.strip()); path = u.getPath() == null ? "" : u.getPath().toLowerCase(Locale.ROOT); host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT); }
        catch (IllegalArgumentException e) { return false; }
        if (path.matches(".*\\.(jpe?g|png|gif|webp|svg|bmp|ico|tiff?|mp3|mp4|m4a|wav|ogg|webm|mov|avi|mkv|flac|zip|gz|tgz|7z|rar|exe|dmg|iso|apk)$")) return false;
        return !host.matches("(?:.*\\.)?(?:youtube\\.com|youtu\\.be|vimeo\\.com|tiktok\\.com|twitch\\.tv)");
    }

    // ---- what the model is asked ----

    static String proposePrompt(String question) {
        return "Write two short web search queries that find pages answering the QUESTION below, each from another side than the question's own words. "
                + "Each query is two to six keywords. Write one query on each line, and nothing else.\n\n"
                + "A complete example, for the question \"When was the Brooklyn Bridge opened?\":\n\n"
                + "Brooklyn Bridge opening day 1883\n"
                + "Brooklyn Bridge history construction\n\n"
                + "QUESTION:\n" + question;
    }

    /** The queries in what the proposal wrote: one a line, two to twelve words, none the question itself, at most {@link #MOST_PROPOSED}. */
    static List<String> proposals(String raw, String question) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        String q = question == null ? "" : question.strip().toLowerCase(Locale.ROOT);
        for (String line : raw.split("\n")) {
            String l = line.strip().replaceFirst("^(?:[-*•]|\\d{1,2}[.)])\\s*", "").replaceAll("^[\"'`“”]+|[\"'`“”]+$", "").strip();
            if (l.isEmpty() || l.endsWith(":") || l.length() > 120) continue;
            int words = Pieces.anyUnspaced(l) ? CiteCheck.worth(l)[0] : l.split("\\s+").length;   // a query of unspaced writing, in words' worth
            if (words < 2 || words > 12) continue;
            if (l.toLowerCase(Locale.ROOT).equals(q) || out.stream().anyMatch(o -> o.equalsIgnoreCase(l))) continue;
            out.add(l);
            if (out.size() >= MOST_PROPOSED) break;
        }
        return out;
    }

    /**
     * The share of the model's window the pages' text may take in the writer's prompt, its tokens counted as a research run counts them
     * ({@link Researcher#estTokens}): six tenths, as a research run fits a turn's history, which leaves the rest for the instructions, the
     * question, the answer of up to 700 tokens and what the count misses. At 32,768 tokens that is some 19,000 tokens, five whole pages of
     * 8,000 characters of English and more; a smaller window cuts each page in proportion to what it holds.
     */
    static final double PROMPT_SHARE = 0.6;
    /** The window taken when the model does not say its own. */
    static final int FALLBACK_WINDOW = 8192;

    /**
     * How fast the model reads a prompt and writes an answer, in tokens a second, as the call's own calls showed it ({@link DriveClient.Reads});
     * 0 for a pace not known.
     */
    public record Pace(double reads, double writes) { }

    /**
     * The share of what is left of the call, when the writer starts, that the writer may take, reading its prompt and writing its answer:
     * three fifths. The rest is for the check, which reads each statement's page again. A local 27B wrote and checked an English answer in
     * 8.2 and 8.2 seconds of the 30.7 left after its page check (2026-12-03), a quarter of it each; a page in Japanese or Chinese is some
     * three and a half times the tokens of an English one of as many characters, for the check as for the writer.
     */
    static final double WRITE_SHARE = 0.6;
    /** The answer the writer's share keeps time for: 400 characters (eight short lines), in tokens as the question's own writing counts them. */
    static final int ANSWER_CHARS = 400;
    /** The writing pace taken when the call's own calls did not show it: twenty tokens a second, a local model's that is not fast. */
    static final double WRITES_UNSAID = 20;

    /**
     * How many tokens the writer's whole prompt may hold to be read in time ({@link Long#MAX_VALUE} when the reading pace is not known, which
     * leaves the window's share alone): the writer's share of {@code leftMs} ({@link #WRITE_SHARE}), less the time the answer takes to write
     * ({@link #ANSWER_CHARS} at the writing pace, else {@link #WRITES_UNSAID}), read at the reading pace. A question in Japanese or Chinese
     * is answered in its own writing, some four times the tokens of an English answer as long, so it keeps more of the share for writing.
     */
    static long readTokens(String question, long leftMs, Pace pace) { return readTokens(question, leftMs, pace, 1.0); }

    /** The same, the question's tokens estimated at {@code scale}, its model's own correction ({@link Researcher#scaleOf}). */
    static long readTokens(String question, long leftMs, Pace pace, double scale) {
        if (pace == null || pace.reads() <= 0) return Long.MAX_VALUE;
        double perChar = question == null || question.isEmpty() ? 0.25 : (double) Researcher.estTokens(question, scale) / question.length();
        double answerMs = ANSWER_CHARS * perChar / (pace.writes() > 0 ? pace.writes() : WRITES_UNSAID) * 1000;
        return (long) (pace.reads() * Math.max(0, WRITE_SHARE * leftMs - answerMs) / 1000.0);
    }

    /**
     * The writer's prompt: positive instructions, one complete example, the question, then each page's kept passages whole, which are what
     * its statements are checked against, each page inside its own fence with its title and address. When they would take more than their
     * share of {@code windowTokens} ({@link #PROMPT_SHARE}), each page is cut in proportion, to the passages that bear on the question
     * ({@link CiteCheck#excerpt}).
     */
    static String writePrompt(String question, List<Got> pages, int windowTokens) { return writePrompt(question, pages, windowTokens, Long.MAX_VALUE, 1.0); }

    /**
     * The same, the whole prompt within {@code readTokens} as well (the tokens the model can read in its time, {@link #readTokens};
     * {@link Long#MAX_VALUE} when its pace is not known): the pages are cut in proportion to fit the smaller of that and the window's share,
     * to the passages that bear on the question.
     */
    static String writePrompt(String question, List<Got> pages, int windowTokens, long readTokens) { return writePrompt(question, pages, windowTokens, readTokens, 1.0); }

    /** The same, its tokens estimated at {@code scale}, its model's own correction ({@link Researcher#scaleOf}). */
    static String writePrompt(String question, List<Got> pages, int windowTokens, long readTokens, double scale) {
        StringBuilder b = new StringBuilder();
        b.append("Answer the QUESTION from the SOURCES below, in at most eight lines.\n\n")
         .append("Write one statement on each line: a fact about the subject of the question, written as its source states it, with the source's number after it ")
         .append("in square brackets: [2]. When two sources state it, give both: [1][3]. Write the fact itself and its number, as in \"The tower is 330 metres tall [1].\" ")
         .append("Keep every figure, date and name as the source writes it. Put the statements that answer the question most directly first, and cite only the sources ")
         .append("that say something about the subject.\n\n")
         .append("When the sources disagree on part of the answer, or leave part of the question unanswered, add one last line that starts with \"Open:\" ")
         .append("and says what, with the numbers of the sources in square brackets; that line is the one place for what the sources do not say. ")
         .append("An answer the sources settle ends with its last statement.\n\n")
         .append("Write the lines and nothing else.\n\n")
         .append("A complete example, for the question \"How tall is the Eiffel Tower?\" with three sources:\n\n")
         .append("The Eiffel Tower is 330 metres tall to its tip [1].\n")
         .append("It was 300 metres tall when it opened in 1889 [2].\n")
         .append("Antennas added to its top have raised its height over the years [1][3].\n")
         .append("Open: the sources give different years for the latest antenna, 2000 [1] and 2022 [3].\n\n")
         .append("QUESTION:\n").append(question).append("\n\nSOURCES:\n");
        // the pages whole, as the check reads them; cut in proportion only when they would not fit the model's window, or what it can read in its time
        long room = (long) (windowTokens * PROMPT_SHARE) - Researcher.estTokens(b.toString(), scale) - 60L * pages.size();
        if (readTokens < Long.MAX_VALUE) room = Math.min(room, readTokens - Researcher.estTokens(b.toString(), scale) - 60L * pages.size());
        long held = 0;
        for (Got g : pages) held += Researcher.estTokens(g.page().text(), scale);
        for (int i = 0; i < pages.size(); i++) {
            Got g = pages.get(i);
            String title = titleOf(g), text = g.page().text();
            String passages = held <= room ? text : CiteCheck.excerpt(text, question, (int) Math.max(600, text.length() * Math.max(0, room) / Math.max(1, held)));
            b.append("\n[").append(i + 1).append("]\n")
             .append(Fence.wrap("SOURCE TEXT", (title.isBlank() ? "" : "Title: " + title + "\n") + "Address: " + g.page().url() + "\n\n" + passages)).append('\n');
        }
        b.append('\n').append(Fence.rule("SOURCE TEXT"));
        return b.toString();
    }

    private static final Pattern OPEN = Pattern.compile("(?i)^open\\s*:\\s*");
    /** An Open line that says there is nothing open: no note at all. */
    private static final Pattern NOTHING_OPEN = Pattern.compile("(?i)(?:none|nothing|n/a)\\.?");

    /**
     * How many words a line of the writer's is: its words, or for a line of writing that does not space its words, their worth
     * ({@link CiteCheck#worth}), its source numbers and a full-width colon at its end aside. A Japanese statement is one "word" to a split
     * on spaces, and every one was dropped as a heading (2026-12-03: the answer to a Japanese question was empty).
     */
    static int words(String l) {
        if (!Pieces.anyUnspaced(l)) return l.split("\\s+").length;
        if (l.endsWith("：")) return 0;   // a heading
        return CiteCheck.worth(CiteCheck.BRACKET.matcher(l).replaceAll(" "))[0];
    }

    /** The statements and the open lines of what the writer wrote, a statement's source numbers kept when they name a page that was read. */
    static Written parse(String raw, int pages) {
        List<Statement> statements = new ArrayList<>();
        List<String> open = new ArrayList<>();
        for (String line : raw.split("\n")) {
            String l = line.strip().replaceFirst("^(?:[-*•]|\\d{1,2}[.)])\\s+", "").replaceAll("^\\*\\*|\\*\\*$", "").strip();
            if (l.isEmpty()) continue;
            Matcher o = OPEN.matcher(l);
            if (o.find()) { String rest = l.substring(o.end()).strip(); if (!rest.isEmpty() && !NOTHING_OPEN.matcher(rest).matches() && open.size() < MOST_STATEMENTS) open.add(rest); continue; }
            if (l.endsWith(":") || words(l) < 3) continue;   // a heading or a word of the model's own, no statement
            if (!CiteCheck.saysSomething(l, List.of())) continue;   // its numbers or a link alone: no statement ("[1] [2] [3]", "[1] — [page](https://…)")
            if (statements.size() >= MOST_STATEMENTS) continue;
            List<Integer> cited = new ArrayList<>();
            Matcher b = CiteCheck.BRACKET.matcher(l);
            while (b.find()) for (String n : CiteCheck.plainMarks(b.group(1)).split("\\s*[,;]\\s*")) {
                int k = Integer.parseInt(n.strip());
                if (k >= 1 && k <= pages && !cited.contains(k)) cited.add(k);
            }
            String claim = CiteCheck.BRACKET.matcher(l).replaceAll("").replaceAll("\\s+([.,;:!?])", "$1").replaceAll("\\s{2,}", " ").strip();
            statements.add(new Statement(l, claim, cited));
        }
        return new Written(statements, open, null);
    }

    // ---- the answer for a person ----

    /**
     * The result as a person reads it at the terminal: the answer (or why there is none), what the sources leave open, the numbered
     * sources, what was left out and why in a sentence, and the offer of a research run in one sentence.
     */
    static String text(JsonNode r) {
        StringBuilder b = new StringBuilder();
        if (r.has("help")) b.append(r.path("help").path("text").asText("")).append("\n\n");
        String answer = r.path("answer").asText("");
        int statements = r.path("checked").path("claims").asInt(0);
        if (!answer.isEmpty()) b.append(answer).append('\n');
        else if (r.hasNonNull("said")) b.append(r.path("said").asText()).append('\n');
        else if (statements > 0) b.append(statements == 1 ? "The one statement the model wrote could not be shown in the words of its page, so there is no answer.\n"
                : "None of the " + statements + " statements the model wrote could be shown in the words of its pages, so there is no answer.\n");
        else b.append(SAID_SILENT).append('\n');
        if (!answer.isEmpty() && r.hasNonNull("said")) b.append(r.path("said").asText()).append('\n');
        List<String> open = new ArrayList<>();
        for (JsonNode o : r.path("open")) open.add(o.asText());
        if (!open.isEmpty()) b.append("\nThe model's own note on what the pages leave open, which was not checked: ").append(String.join(" ", open.stream().map(o -> o.matches("(?s).*[.!?]$") ? o : o + ".").toList())).append('\n');
        if (r.path("sources").size() > 0) {
            b.append("\nSources:\n");
            for (JsonNode s : r.path("sources")) {
                String t = s.path("title").asText("");
                b.append("  ").append(s.path("n").asInt()).append(". ").append(t.isEmpty() ? "" : t + " — ").append(s.path("url").asText()).append('\n');
            }
        }
        String left = leftOut(r.path("claims"));
        if (!left.isEmpty()) b.append('\n').append(left).append('\n');
        JsonNode d = r.path("deeper");
        if (d.isObject()) {
            List<String> about = new ArrayList<>();
            if (d.has("about_minutes")) about.add("about " + d.path("about_minutes").asLong() + (d.path("about_minutes").asLong() == 1 ? " minute" : " minutes"));
            if (d.has("about_usd")) about.add(d.path("about_usd").asDouble() == 0 ? "at no cost" : "about " + Spend.dollars(d.path("about_usd").asDouble()));
            String said = d.path("said").asText(DEEPER_SAID).replaceAll("\\.$", "");
            b.append('\n').append("For more, ").append(Character.toLowerCase(said.charAt(0))).append(said.substring(1)).append(": researchzosho research ask ")
             .append(Fields.quoted(d.path("arguments").path("question").asText(""))).append(d.path("arguments").has("model") ? " --model " + d.path("arguments").path("model").asText() : "")
             .append(about.isEmpty() ? "" : " (" + String.join(", ", about) + ")").append(".\n");
        }
        return b.toString();
    }

    /** What was left out of the answer and why, in one sentence, from its statements; "" when nothing was. */
    static String leftOut(JsonNode claims) {
        Map<String, Integer> checked = new LinkedHashMap<>();
        int all = 0, stood = 0, unshown = 0;
        for (JsonNode c : claims) {
            all++;
            String v = c.path("check").asText();
            if (v.equals(ClaimCheck.SUPPORTED) && c.has("quote")) stood++;
            else if (v.equals(ClaimCheck.SUPPORTED)) unshown++;
            else checked.merge(v, 1, Integer::sum);
        }
        if (all == 0 || stood == all) return "";
        List<String> why = new ArrayList<>();
        int n;
        if (unshown > 0) why.add(unshown + (unshown == 1 ? " holds by its page's check, but no passage of the page could be shown for it" : " hold by their pages' check, but no passage of the pages could be shown for them"));
        if ((n = checked.getOrDefault(ClaimCheck.UNSUPPORTED, 0)) > 0) why.add(n + (n == 1 ? " says what its page does not say" : " say what their pages do not say"));
        if ((n = checked.getOrDefault(ClaimCheck.CANNOT_TELL, 0)) > 0) why.add(n + (n == 1 ? " could not be told from what was read of its page" : " could not be told from what was read of their pages"));
        if ((n = checked.getOrDefault(ClaimCheck.UNCITED, 0)) > 0) why.add(n + (n == 1 ? " names no page" : " name no page"));
        if ((n = checked.getOrDefault(ClaimCheck.NOT_CHECKED, 0)) > 0) why.add(n + " could not be checked in time");
        String list = why.size() == 1 ? why.get(0) : String.join(", ", why.subList(0, why.size() - 1)) + " and " + why.get(why.size() - 1);
        return "Left out: " + (all - stood) + " of the " + all + " statements, because " + list + ".";
    }

    // ---- the live parts ----

    /**
     * The library's own parts for a call on the model entry {@code e}: its web search and its page reader under the default content rules,
     * the entry's model (watched for a decline, a refusal of the caps or the provider's credit said as the library says it), the page check
     * on that model, the clock and its timer, and as many model calls at once as the setting {@link #SLOTS} says, else as many as a
     * research run's readers on that server.
     */
    static Parts live(LibraryStore store, String question, ModelEntries.Entry e, Limits lim) {
        Model m = liveModel(store, e, lim.ceilingMs());
        ContentPolicy policy = ContentPolicy.run(List.of(), m.judge(), store);
        return new Parts(m.drive(), liveSearch(question, policy), liveReader(question, policy, lim.keepChars()), liveChecker(question, policy, m.slots(), m.refused()), REAL_TIME,
                System::currentTimeMillis, m.slots(), q -> ContentOffer.harm(q, m.harm()), null, () -> Researcher.scaleOf(e.drive(), e.model()));
    }

    /**
     * The model of a call an agent makes on the entry {@code e}: its drive (watched for a decline, a refusal of the caps or the provider's
     * credit said as the library says it, no call longer than {@code ceilingMs}); the judge of its page checks, on the same model unless the
     * page check has a server of its own ({@link ContentJudge#pageSeat}), and screened first by the guard model when one is set
     * ({@link PageGuard}); the judge of whether the question is a person asking about harming
     * themselves, on the entry's model always; the refusal any of them met; and as many model calls at once as the setting {@link #SLOTS}
     * says, else as many as a research run's readers on that server.
     */
    record Model(Researcher.Drive drive, ContentJudge judge, ContentJudge harm, AtomicReference<Gated.Refused> refused, Semaphore slots) { }

    static Model liveModel(LibraryStore store, ModelEntries.Entry e, long ceilingMs) {
        AtomicReference<Gated.Refused> refused = new AtomicReference<>();
        DriveClient c = new DriveClient(e.drive(), e.model()).decisionTimeout(Duration.ofMillis(ceilingMs));
        Researcher.Drive said = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode messages, ArrayNode tools, int maxTokens, String toolChoice) { return c.chat(messages, tools, maxTokens, toolChoice); }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                DriveClient.forgetClassify();
                String s = c.classify(messages, maxTokens);
                Gated.Refused r = DriveClient.lastClassifyRefused();   // classify answers "" for a refusal: said here, as the library says it
                if (r != null) { refused.compareAndSet(null, r); throw r; }
                return s;
            }
            @Override public int contextWindow() { return c.contextWindow(); }
            @Override public String model() { return c.model(); }
        };
        Researcher.Drive drive = Declines.watch(said, "quick", e.model(), DeclineJudge.of(c), Declines.toCrewsLog(store, "declines"));
        ContentJudge.PageSeat seat = ContentJudge.pageSeat(e.drive(), e.model());
        ContentJudge onSeat = judgeOn(seat.client().decisionTimeout(PAGE_CHECK_LIMIT), seat.server(), refused);
        ContentJudge judge = onSeat.guarded(() -> PageGuard.configured(e.drive()));   // the guard model first for the two default page questions, when one is set
        ContentJudge harm = seat.server().isEmpty() ? onSeat : judgeOn(new DriveClient(e.drive(), e.model()).decisionTimeout(PAGE_CHECK_LIMIT), "", refused);
        int n = Config.getInt(SLOTS, 0);
        return new Model(drive, judge, harm, refused, new Semaphore(n > 0 ? n : Math.max(1, ModelSlots.readers(e.drive()))));
    }

    /** A judge on {@code checks}, the refusal of the caps or the provider's credit it meets kept in {@code refused}, as the call's model's are. */
    private static ContentJudge judgeOn(DriveClient checks, String server, AtomicReference<Gated.Refused> refused) {
        return new ContentJudge(checks.givesTokenProbabilities() ? new Judge(checks) : null, m -> {
            DriveClient.forgetClassify();
            String s = checks.classify(m, 4);
            Gated.Refused r = DriveClient.lastClassifyRefused();
            if (r != null) refused.compareAndSet(null, r);
            return s;
        }, server);
    }

    /** The library's own web search, as a research worker's: the search tool's ladder under the run's lists, its results read back as hits. */
    static Search liveSearch(String question, ContentPolicy policy) {
        return query -> {
            String out = new WebSearchTool().focus(question).policy(policy.fetchPolicy()).execute(M.createObjectNode().put("query", query).put("limit", 10));
            return hits(out);
        };
    }

    /**
     * The hits in what the search tool wrote ({@link PlaceRows#render} and the tool's own rows): a row is its number and its title on one
     * line and its address on the next, with what the tool says of the address after it in square brackets. The further lines of a row
     * (its other addresses, its words) are not hits.
     */
    static List<Hit> hits(String out) {
        List<Hit> hits = new ArrayList<>();
        String title = null;
        for (String line : (out == null ? "" : out).split("\n")) {
            if (line.matches("\\d+\\. .*")) title = line.replaceFirst("^\\d+\\. ", "").strip();
            else if (title != null && line.matches(" {3}https?://\\S.*")) { hits.add(new Hit(line.strip().replaceFirst("\\s+\\[[^\\]]*\\]$", ""), title)); title = null; }
        }
        return hits;
    }

    /**
     * The library's own page reader, with no model: the fetch under the content rules' lists and the address guard ({@link PageCheck#get}),
     * within {@link #PAGE_LIMIT}; a picture, a sound, a page of no text, a wall, a page built by scripts left out; a PDF read from its text,
     * never by eye; then the passages of it that bear on the question, at most {@code keep} characters, which are what the answer reads.
     */
    static Reader liveReader(String question, ContentPolicy policy, int keep) {
        return url -> {
            Fetch.Result r;
            try { r = PageCheck.get(url, PAGE_LIMIT, policy); }
            catch (Fetch.LeftOut lo) { return Page.not(url, "left out: " + lo.why()); }
            if (r.status() >= 400) return Page.not(r.url(), "HTTP " + r.status());
            byte[] b = r.body() == null ? new byte[0] : r.body();
            if (ImageText.isImage(b)) return Page.not(r.url(), "a picture");
            String text, title;
            if (DocText.isPdf(b)) {
                PdfReading.Read pr = PdfReading.read(b, PdfReading.Options.preflightOnly());   // the text a PDF holds; a page that needs the eye is not read here
                if (!pr.any()) return Page.not(r.url(), "a PDF with no text to read");
                text = pr.text(); title = pr.title();
            } else {
                DocText.Doc d = DocText.convert(b, r.url());
                text = d.text(); title = d.title();
            }
            if (text == null || text.isBlank()) return Page.not(r.url(), "no text");
            String wall = Fetch.wall(title, text);
            if (wall != null || r.status() == 401 || r.status() == 402 || r.status() == 403 || r.status() == 451) return Page.not(r.url(), wall != null ? wall : "HTTP " + r.status());
            if (text.strip().length() < 400 && b.length > 15_000 && new String(b, 0, Math.min(b.length, 6000), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT).contains("<script")) return Page.not(r.url(), "a page built by scripts");
            return Page.read(r.url(), title, CiteCheck.excerpt(text, question, keep));
        };
    }

    /**
     * The library's own page check on what the answer reads of a page ({@link PageCheck#check} on that text), on a slot of the model's. A
     * refusal of the caps or the provider's credit in it ends the reading.
     */
    static Checker liveChecker(String question, ContentPolicy policy, Semaphore slots, AtomicReference<Gated.Refused> refused) {
        return page -> {
            PageCheck.Page checked;
            try { slots.acquire(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new Stopping.Requested(); }
            try { checked = PageCheck.check(new Fetch.Result(page.url(), 200, page.text().getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8"), policy, question, page.url()); }
            finally { slots.release(); }
            if (refused.get() != null) throw refused.get();
            return checked.kept() ? null : checked.leftOut();
        };
    }
}
