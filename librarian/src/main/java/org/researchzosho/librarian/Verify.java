package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.tools.ContentPolicy;
import org.researchzosho.tools.Fetch;
import org.researchzosho.tools.Pieces;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A draft checked against the pages it cites ({@code library_verify}, {@code researchzosho verify}): an agent that wrote its own answer, from
 * its own searches, hands it over before it tells its person, and learns, statement by statement, whether each page says what the draft says
 * it says. Nothing is searched and nothing is kept on the shelves: the pages read are the ones the draft cites, and only those.
 *
 * <ol>
 *   <li><b>Statements.</b> The draft is split as a research report is checked ({@link CiteCheck#statements}, {@link CiteCheck#split}): the
 *       clause a citation closes, its citations a source number in square brackets, an address in round brackets or a markdown link. The
 *       numbers name the sources the caller gives, else those of a source list at the draft's end; an address is its own source. A
 *       statement that cites nothing is listed as {@code uncited}, and no source is looked for.</li>
 *   <li><b>Read.</b> The pages cited, web addresses only, fetched and converted side by side, as the library fetches an address a person
 *       gives (its fetcher and address guard, the always-dropped check); a page that cannot be read is said so, and so are its statements.</li>
 *   <li><b>Page check.</b> Of each page, the passages that bear on the statements citing it ({@link CiteCheck#excerpt}), within the quick
 *       answer's size; that text goes through the page check and is what the statements are read against.</li>
 *   <li><b>Check.</b> Each statement with {@link ClaimCheck#check}, side by side as the model's slots allow, under one ceiling
 *       ({@link #SECONDS}): at the ceiling the result goes out and the rest is {@code not_checked}.</li>
 * </ol>
 */
public final class Verify {
    private Verify() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** The result's shape: a field renamed or a verdict word changed is a new shape. */
    public static final int SHAPE = 1;
    /** The longest draft, in characters; the most statements that cite a page; the most pages read. Each is said when it is passed. */
    static final int LONGEST_DRAFT = 60_000, MOST_STATEMENTS = 40, MOST_PAGES = 12;
    /** The setting of the whole call's ceiling, in seconds; unset, as the quick answer's ({@link QuickAnswer#HOSTED_SECONDS}, {@link QuickAnswer#LOCAL_SECONDS}). */
    public static final String SECONDS = "RESEARCHZOSHO_VERIFY_SECONDS";

    /** The limits of a call: its ceiling; the reading's own limit; the page check's; how much of a page is read; the wait after its result for the calls it stopped. */
    public record Limits(long ceilingMs, long readMs, long pageCheckMs, int keepChars, long graceMs) {
        /** The library's own: the ceiling from the setting, else by the model's kind ({@code hosted}) as the quick answer's, the rest as the quick answer's. */
        static Limits configured(boolean hosted) { return new Limits(QuickAnswer.configuredSeconds(SECONDS, hosted) * 1000L, 20_000, 20_000, 8_000, 2_000); }
        Limits withCeiling(long ms) { return new Limits(ms, readMs, pageCheckMs, keepChars, graceMs); }
        /** These limits, the ceiling held to {@code mostMs} when that is shorter (0: no such limit). */
        Limits within(long mostMs) { return mostMs > 0 && mostMs < ceilingMs ? withCeiling(mostMs) : this; }
    }

    /** What a call works with: the model, the page reader, the page check, the clock and its timer, how many model calls go at once. No search. */
    public record Parts(Researcher.Drive drive, QuickAnswer.Reader reader, QuickAnswer.Checker check, QuickAnswer.Timer timer, LongSupplier clock, Semaphore slots) { }

    /** The parts for a call on the model entry {@code e}, within {@code limits}. */
    public interface PartsFor { Parts of(ModelEntries.Entry e, Limits limits); }

    /** A source the draft gives: its number and its address. */
    record Source(int n, String url) { }

    /** A statement of the draft: its words as written, the claim it makes (its citations taken off), the sources it cites, and why it cites none. */
    record Statement(String text, String claim, List<Integer> sources, String uncited) { }

    /** The draft as read: its statements and its sources, in the order of their numbers. */
    record Draft(List<Statement> statements, List<Source> sources) { }

    /** What is said of a statement that cites nothing, or whose citations name no source the draft gives. */
    static final String NO_SOURCE = "it names no source that was read", NOT_A_SOURCE = "its citation names no source the draft gives";
    /** What is said when the model gave nothing to any check. */
    static final String SAID_SILENT = "The model gave no answer, so no statement could be checked.";

    // ---- the draft read: its sources and its statements ----

    /** A line of a source list: "[1] https://…", "[1]: https://…", "1. Title — https://…". */
    private static final Pattern SOURCE_LINE = Pattern.compile("^\\s*(?:[-*]\\s+)?(?:\\[(\\d{1,3})\\]:?|(\\d{1,3})[.)])\\s+(.*)$");
    private static final Pattern WEB = Pattern.compile("https?://[^\\s<>()\\]]+(?:\\([^\\s()]*\\)[^\\s<>()\\]]*)*");
    private static final Pattern LIST_HEADING = Pattern.compile("(?i)^\\s*(?:#{1,6}\\s*)?\\**\\s*(?:sources|references|bibliography|links|works cited)\\s*\\**\\s*:?\\s*$");

    /** The address in a source line, or null when the line is none. */
    static String listed(String line, int[] n) {
        Matcher m = SOURCE_LINE.matcher(line);
        if (!m.matches()) return null;
        Matcher w = WEB.matcher(m.group(3));
        if (!w.find()) return null;
        String rest = m.group(3).replace(w.group(), " ").strip();
        if ((Pieces.anyUnspaced(rest) ? CiteCheck.worth(rest)[0] : rest.split("\\s+").length) > 25) return null;   // a numbered statement that holds an address, not a source
        // a numbered line whose address is a citation in round brackets is a statement that cites it; a markdown link is a source's own line
        if (m.group(2) != null && w.start() > 0 && m.group(3).charAt(w.start() - 1) == '(' && (w.start() < 2 || m.group(3).charAt(w.start() - 2) != ']')) return null;
        n[0] = Integer.parseInt(m.group(1) != null ? m.group(1) : m.group(2));
        return trimmed(w.group());
    }

    /** An address as written in prose: the punctuation after it is not part of it. */
    static String trimmed(String url) { return url.replaceAll("[.,;:!?'\"]+$", ""); }

    /**
     * The draft read: the sources the caller gives (addresses, numbered from 1 in their order, or {@code {n, url}}), else the source list at
     * the draft's end (and any "[n] https://…" line); every address a citation holds, as a source of its own; then the statements. The lines
     * of a source list are no statements.
     */
    static Draft read(String text, JsonNode given) {
        List<String> lines = new ArrayList<>(List.of(text.split("\n", -1)));
        Map<Integer, String> numbered = new LinkedHashMap<>();
        Set<Integer> listLines = new LinkedHashSet<>();
        // the source list at the end: source lines, blank lines and a heading, read from the last line up
        for (int i = lines.size() - 1; i >= 0; i--) {
            String l = lines.get(i);
            if (l.isBlank()) continue;
            int[] n = {0};
            String url = listed(l, n);
            if (url != null) { listLines.add(i); numbered.putIfAbsent(n[0], url); continue; }
            if (LIST_HEADING.matcher(l).matches()) { listLines.add(i); continue; }
            break;
        }
        // and a "[n] https://…" line anywhere, which no statement starts with
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            if (!l.strip().matches("^\\[\\d{1,3}\\]:?\\s+.*")) continue;
            int[] n = {0};
            String url = listed(l, n);
            if (url != null) { listLines.add(i); numbered.putIfAbsent(n[0], url); }
        }
        List<Source> sources = new ArrayList<>();
        if (given != null && given.isArray() && given.size() > 0) {
            int i = 0;
            for (JsonNode g : given) {
                i++;
                String url = g.isTextual() ? g.asText() : g.path("url").asText("");
                int n = g.isObject() && g.has("n") ? g.path("n").asInt(-1) : i;
                if (url.isBlank() || n < 1 || n > 999) throw ProtocolError.invalidArgs("sources is a list of addresses, numbered from 1 in their order, or of {n, url}: the numbers the draft's [n] refer to.");
                if (sources.stream().noneMatch(s -> s.n() == n)) sources.add(new Source(n, url.strip()));
            }
        } else {
            for (Map.Entry<Integer, String> e : numbered.entrySet()) sources.add(new Source(e.getKey(), e.getValue()));
        }
        sources.sort((a, b) -> Integer.compare(a.n(), b.n()));
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) if (!listLines.contains(i)) body.append(lines.get(i)).append('\n');
        List<String> sentences = new ArrayList<>();
        for (String s : CiteCheck.statements(body.toString())) {
            String t = s.replaceFirst("^(?:[-*•]|\\d{1,2}[.)])\\s+", "").strip();
            if ((Pieces.anyUnspaced(t) ? CiteCheck.worth(t)[0] : t.replaceAll("[^\\p{L}\\p{N}]+", " ").strip().split("\\s+").length) < 3) continue;   // a word or two, a label: no statement
            sentences.add(t);
        }
        // every address a citation holds is a source of its own, numbered after the others
        int next = sources.stream().mapToInt(Source::n).max().orElse(0);
        for (String s : sentences) {
            for (CiteCheck.Marker mk : CiteCheck.markers(s, true)) {
                Matcher w = WEB.matcher(mk.inner());
                if (!w.find()) continue;
                String url = trimmed(w.group());
                if (sources.stream().noneMatch(x -> x.url().equals(url))) sources.add(new Source(++next, url));
            }
        }
        List<CiteCheck.Ref> refs = refs(sources);
        List<Statement> out = new ArrayList<>();
        for (String s : sentences) {
            if (CiteCheck.markers(s, true).isEmpty()) { out.add(new Statement(s, s, List.of(), NO_SOURCE)); continue; }
            CiteCheck.Split sp = CiteCheck.split(s, refs, true);   // a draft's links read as links (the report check reads its own as it always has)
            if (!sp.mapped()) { out.add(new Statement(s, CiteCheck.withoutCitations(s, refs), List.of(), NOT_A_SOURCE)); continue; }
            for (CiteCheck.Clause c : sp.clauses()) {
                String words = s.substring(c.start(), c.markAt()).replaceFirst("^[\\s;:,—–-]+", "").strip();
                List<Integer> ns = new ArrayList<>();
                for (CiteCheck.Ref r : c.refs()) if (!ns.contains(r.n())) ns.add(r.n());
                out.add(new Statement(words, CiteCheck.withoutCitations(c.claim(), refs), ns, ""));
            }
        }
        return new Draft(out, sources);
    }

    static List<CiteCheck.Ref> refs(List<Source> sources) {
        List<CiteCheck.Ref> refs = new ArrayList<>();
        for (Source s : sources) refs.add(new CiteCheck.Ref(s.n(), s.url(), ""));
        return refs;
    }

    /** Whether an address is one this tool reads: a web address, http or https, and nothing else (never a file). */
    static boolean web(String url) {
        try { URI u = URI.create(url.strip()); String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT); return (s.equals("http") || s.equals("https")) && u.getHost() != null; }
        catch (IllegalArgumentException e) { return false; }
    }

    // ---- one call, as the protocol gives it ----

    /**
     * One check of the draft {@code args.text} ({@code sources}, {@code seconds}, {@code model} beside it) asked by {@code patron}: the draft read and held to
     * the limits first, each said when it is passed; then who may spend what, the check and its line on the ledger, as the quick answer's.
     */
    static ObjectNode call(LibraryStore store, JsonNode args, Patrons.Patron patron, PartsFor partsFor, Function<ModelEntries.Entry, Limits> limitsFor) throws IOException {
        String text = LibraryProtocol.reqStr(args, "text");
        if (text.isBlank()) throw ProtocolError.invalidArgs("text is empty: give the draft to check.");
        if (text.length() > LONGEST_DRAFT) throw ProtocolError.invalidArgs("A draft is checked up to " + String.format(Locale.ROOT, "%,d", LONGEST_DRAFT) + " characters at a time; this one has " + String.format(Locale.ROOT, "%,d", text.length()) + ". Send it in parts.");
        JsonNode given = args.path("sources");
        if (!given.isMissingNode() && !given.isNull() && !given.isArray()) throw ProtocolError.invalidArgs("sources is a list of addresses, numbered from 1 in their order, or of {n, url}: the numbers the draft's [n] refer to.");
        Draft d = read(text, given);
        long citing = d.statements().stream().filter(s -> !s.sources().isEmpty()).count();
        if (citing > MOST_STATEMENTS) throw ProtocolError.invalidArgs("A draft is checked up to " + MOST_STATEMENTS + " statements that cite a page at a time; this one has " + citing + ". Send it in parts.");
        Set<String> pages = new LinkedHashSet<>();
        for (Statement s : d.statements()) for (int n : s.sources()) for (Source src : d.sources()) if (src.n() == n && web(src.url())) pages.add(src.url());
        if (pages.size() > MOST_PAGES) throw ProtocolError.invalidArgs("A draft is checked against up to " + MOST_PAGES + " pages at a time; this one cites " + pages.size() + ". Send it in parts.");
        int asked = QuickAnswer.askedSeconds(args, "the check", "verify.seconds");
        Vouching.Free free = Vouching.free();   // a caller with no account: the service's own model, and at most its own seconds (0.8.7)
        ModelEntries.Entry entry = free != null ? QuickAnswer.freeEntry(args, free) : QuickAnswer.entryFor(store, args.path("model").asText("").strip());
        Limits configured = limitsFor.apply(entry);
        Limits own = asked > 0 && (free == null || asked * 1000L <= configured.ceilingMs()) ? configured.withCeiling(asked * 1000L) : configured;   // the call's own seconds, else the library's
        return Metered.run(store, patron, entry, SpendPurse.VERIFY, "checked", said -> refusedResult(d, said), mostMs -> {
            Limits limits = own.within(mostMs);   // under an account service, never longer than the minutes the service gave its use (a plug-in's; the built-in caps give none)
            Parts parts = partsFor.of(entry, limits);
            long startedAt = parts.clock().getAsLong();
            CompletableFuture<Void> ceiling = parts.timer().after("ceiling", limits.ceilingMs());
            Run run = new Run(parts, limits);
            Hangup.begun();   // nothing from here refuses the check with a status of its own: a program waiting over HTTP is written blanks, and its hanging up stops it (2026-12-05)
            try { return run.go(d, ceiling, startedAt); }
            finally { run.end(); }
        });
    }

    /** A call that started nothing: every statement as it was read, unchecked, with the library's sentence. */
    static ObjectNode refusedResult(Draft d, String said) {
        List<ClaimCheck.Verdict> verdicts = new ArrayList<>();
        for (Statement s : d.statements()) verdicts.add(s.sources().isEmpty() ? ClaimCheck.Verdict.of(ClaimCheck.UNCITED, s.uncited()) : ClaimCheck.Verdict.of(ClaimCheck.NOT_CHECKED, "nothing was started"));
        // no page was fetched because nothing was started: said of every source, where "no statement cites it" was said of them all until 2026-12-05
        Map<Integer, String> notRead = new LinkedHashMap<>();
        for (Source src : d.sources()) notRead.put(src.n(), "nothing was started");
        ObjectNode r = assemble(d, verdicts, Map.of(), notRead);
        ObjectNode spent = r.putObject("spent"); spent.put("usd", 0.0); spent.put("pages", 0); spent.put("model_calls", 0); spent.put("tokens_in", 0); spent.put("tokens_out", 0);
        ObjectNode took = r.putObject("took_ms"); for (String k : List.of("total", "read", "page_check", "check")) took.put(k, 0);
        r.put("said", said);
        return r;
    }

    /** The result's statements, sources and counts; {@code read}: the pages read, by number; {@code notRead}: why the others were not. */
    static ObjectNode assemble(Draft d, List<ClaimCheck.Verdict> verdicts, Map<Integer, QuickAnswer.Page> read, Map<Integer, String> notRead) {
        ObjectNode r = M.createObjectNode();
        r.put("shape", SHAPE);
        ArrayNode claims = r.putArray("claims");
        ObjectNode counts = M.createObjectNode();
        counts.put("claims", d.statements().size()); for (String k : ClaimCheck.CHECKS) counts.put(k, 0);
        for (int i = 0; i < d.statements().size(); i++) {
            Statement s = d.statements().get(i);
            ClaimCheck.Verdict v = verdicts.get(i);
            ObjectNode c = claims.addObject();
            c.put("text", s.text());
            ArrayNode src = c.putArray("sources"); s.sources().forEach(src::add);
            c.put("check", v.check());
            if (!v.quote().isEmpty()) { c.put("quote", v.quote()); c.put("quote_source", v.quoteSource()); }
            if (!v.why().isEmpty()) c.put("why", v.why());
            counts.put(v.check(), counts.path(v.check()).asInt() + 1);
        }
        ArrayNode sources = r.putArray("sources");
        for (Source s : d.sources()) {
            ObjectNode o = sources.addObject();
            o.put("n", s.n()); o.put("url", s.url());
            QuickAnswer.Page p = read.get(s.n());
            if (p != null) { if (!p.title().isBlank()) o.put("title", Untrusted.line(p.title(), 160)); o.put("read", true); }
            else { o.put("read", false); o.put("why", notRead.getOrDefault(s.n(), "no statement cites it")); }
        }
        r.set("checked", counts);
        return r;
    }

    // ---- the check ----

    private static final class Run extends CallWork {
        final Parts parts;
        final Limits lim;
        final AtomicInteger fetches = new AtomicInteger();

        Run(Parts parts, Limits lim) {
            super("verify", parts.drive(), parts.slots(), parts.clock(), lim.graceMs());
            this.parts = parts; this.lim = lim;
        }

        Metered.Done go(Draft d, CompletableFuture<Void> ceiling, long startedAt) {
            this.ceiling = ceiling;
            Map<Integer, String> url = new LinkedHashMap<>();
            for (Source s : d.sources()) url.put(s.n(), s.url());
            Set<Integer> cited = new LinkedHashSet<>();
            for (Statement s : d.statements()) cited.addAll(s.sources());
            Map<Integer, String> notRead = new LinkedHashMap<>();
            Map<Integer, QuickAnswer.Page> read = new LinkedHashMap<>();

            // read: the pages cited, web addresses only, side by side; one address once, whatever numbers it has
            long r0 = now();
            CallProgress.stage(0, 3, CallProgress.VERIFY[0]);   // a caller that asked to be told hears each stage as it begins (2026-12-05)
            Map<String, CompletableFuture<QuickAnswer.Page>> fetching = new LinkedHashMap<>();
            for (int n : cited) {
                String u = url.get(n);
                if (!web(u)) { notRead.put(n, "only web addresses (http or https) are read"); continue; }
                fetching.computeIfAbsent(u, k -> { fetches.incrementAndGet(); return async(() -> parts.reader().read(k)); });
            }
            waitFor(CompletableFuture.allOf(fetching.values().stream().map(QuickAnswer::quiet).toArray(CompletableFuture[]::new)), parts.timer().after("read", lim.readMs()));
            stopHere();   // a stop of whoever waits on the check ends it after the stage it is in, with nothing more started (2026-12-04)
            Map<String, QuickAnswer.Page> pages = new LinkedHashMap<>();
            Map<String, String> why = new LinkedHashMap<>();
            for (Map.Entry<String, CompletableFuture<QuickAnswer.Page>> e : fetching.entrySet()) {
                CompletableFuture<QuickAnswer.Page> f = e.getValue();
                if (!f.isDone()) { why.put(e.getKey(), "it did not answer in time"); continue; }
                try {
                    QuickAnswer.Page p = f.join();
                    if (p != null && p.readable()) pages.put(e.getKey(), p);
                    else why.put(e.getKey(), p == null || p.notRead() == null ? "it holds no text" : p.notRead());
                } catch (CompletionException | CancellationException x) { note(x); why.put(e.getKey(), "it could not be fetched"); }
            }
            long readMs = now() - r0;

            // the page check: of each page, the passages that bear on the statements citing it, which are what those statements are read against
            long p0 = now();
            CallProgress.stage(1, 3, CallProgress.VERIFY[1]);
            Map<String, CompletableFuture<String>> checking = new LinkedHashMap<>();
            Map<String, QuickAnswer.Page> kept = new LinkedHashMap<>();
            for (Map.Entry<String, QuickAnswer.Page> e : pages.entrySet()) {
                StringBuilder focus = new StringBuilder();
                for (Statement s : d.statements()) for (int n : s.sources()) if (e.getKey().equals(url.get(n))) { focus.append(s.claim()).append(' '); break; }
                QuickAnswer.Page p = e.getValue();
                QuickAnswer.Page k = QuickAnswer.Page.read(p.url(), p.title(), CiteCheck.excerpt(p.text(), focus.toString(), lim.keepChars()));
                kept.put(e.getKey(), k);
                if (!mayGoOn()) continue;
                checking.put(e.getKey(), async(() -> parts.check().leftOut(k)));
            }
            waitFor(CompletableFuture.allOf(checking.values().stream().map(QuickAnswer::quiet).toArray(CompletableFuture[]::new)), parts.timer().after("page_check", lim.pageCheckMs()));
            stopHere();
            Map<String, QuickAnswer.Page> passed = new LinkedHashMap<>();
            for (Map.Entry<String, QuickAnswer.Page> e : kept.entrySet()) {
                CompletableFuture<String> f = checking.get(e.getKey());
                if (f == null || !f.isDone()) { why.put(e.getKey(), "its page check did not finish in time"); continue; }
                try {
                    String left = f.join();
                    if (left == null) passed.put(e.getKey(), e.getValue());
                    else why.put(e.getKey(), "left out: " + left);
                } catch (CompletionException | CancellationException x) { note(x); why.put(e.getKey(), refused.get() != null ? "a spending limit stopped its page check" : "its page check did not finish"); }
            }
            for (int n : cited) {
                String u = url.get(n);
                if (passed.containsKey(u)) read.put(n, passed.get(u));
                else if (!notRead.containsKey(n)) notRead.put(n, why.getOrDefault(u, "it could not be read"));
            }
            long pageCheckMs = now() - p0;

            // the check: each statement against the pages it cites that were read, side by side
            long c0 = now();
            CallProgress.stage(2, 3, CallProgress.VERIFY[2]);
            List<CompletableFuture<ClaimCheck.Verdict>> fs = new ArrayList<>();
            for (Statement s : d.statements()) {
                if (s.sources().isEmpty()) { fs.add(CompletableFuture.completedFuture(ClaimCheck.Verdict.of(ClaimCheck.UNCITED, s.uncited()))); continue; }
                List<ClaimCheck.Source> sources = new ArrayList<>();
                for (int n : s.sources()) { QuickAnswer.Page p = read.get(n); if (p != null) sources.add(new ClaimCheck.Source(n, p.url(), p.title(), p.text())); }
                if (sources.isEmpty()) {
                    String reason = notRead.getOrDefault(s.sources().get(0), "it could not be read");
                    fs.add(CompletableFuture.completedFuture(ClaimCheck.Verdict.of(ClaimCheck.NOT_CHECKED, (s.sources().size() == 1 ? "its page was not read: " : "none of its pages was read: ") + reason)));
                    continue;
                }
                fs.add(async(() -> ClaimCheck.check(s.claim(), sources, drive, this::mayGoOn)));
            }
            waitFor(CompletableFuture.allOf(fs.stream().map(QuickAnswer::quiet).toArray(CompletableFuture[]::new)), null);
            stopHere();
            // what is done at this moment is the result: a check that ends after it is not waited for
            List<ClaimCheck.Verdict> verdicts = new ArrayList<>();
            for (CompletableFuture<ClaimCheck.Verdict> f : fs) {
                if (!f.isDone()) { verdicts.add(ClaimCheck.Verdict.of(ClaimCheck.NOT_CHECKED, ClaimCheck.TIME_RAN_OUT)); continue; }
                try { verdicts.add(f.join()); }
                catch (CompletionException | CancellationException e) {
                    note(e);
                    verdicts.add(ClaimCheck.Verdict.of(ClaimCheck.NOT_CHECKED, refused.get() != null ? "a spending limit stopped its check" : "its check did not finish"));
                }
            }
            long checkMs = now() - c0;

            ObjectNode r = assemble(d, verdicts, read, notRead);
            ObjectNode spent = r.putObject("spent");
            spent.put("usd", 0.0); spent.put("pages", fetches.get()); spent.put("model_calls", calls.get()); spent.put("tokens_in", 0); spent.put("tokens_out", 0);
            ObjectNode took = r.putObject("took_ms");
            took.put("total", now() - startedAt); took.put("read", readMs); took.put("page_check", pageCheckMs); took.put("check", checkMs);
            if (refused.get() != null) r.put("said", refused.get().getMessage());
            else if (calls.get() > 0 && silent.get() == calls.get()) r.put("said", SAID_SILENT);
            return new Metered.Done(r, refused.get(), now() - startedAt, calls.get());
        }
    }

    // ---- the result for a person ----

    /** The result as a person reads it: each statement with its verdict in plain words and the passage that shows it, the pages, and the counts. */
    static String text(JsonNode r) {
        StringBuilder b = new StringBuilder();
        if (r.hasNonNull("said")) b.append(r.path("said").asText()).append("\n\n");
        int i = 0;
        for (JsonNode c : r.path("claims")) {
            b.append(++i).append(". ").append(c.path("text").asText()).append('\n');
            String why = c.path("why").asText("");
            switch (c.path("check").asText()) {
                case ClaimCheck.SUPPORTED -> {
                    b.append("   Holds");
                    if (c.has("quote")) b.append(": page ").append(c.path("quote_source").asInt()).append(" says \"").append(c.path("quote").asText()).append('"');
                    else b.append(" by its page's check, but ").append(why.isEmpty() ? ClaimCheck.NO_COPY : why).append('.');
                    b.append('\n');
                }
                case ClaimCheck.UNSUPPORTED -> b.append("   Does not hold: ").append(why).append(".\n");
                case ClaimCheck.CANNOT_TELL -> b.append("   Cannot tell: ").append(why).append(".\n");
                case ClaimCheck.UNCITED -> b.append("   No source: ").append(why).append(".\n");
                default -> b.append("   Not checked: ").append(why).append(".\n");
            }
        }
        if (r.path("sources").size() > 0) {
            b.append("\nPages:\n");
            for (JsonNode s : r.path("sources")) {
                b.append("  ").append(s.path("n").asInt()).append(". ");
                if (s.path("read").asBoolean()) b.append(s.path("title").asText("").isEmpty() ? "" : s.path("title").asText() + " — ").append(s.path("url").asText());
                else b.append(s.path("url").asText()).append(" — not read: ").append(s.path("why").asText(""));
                b.append('\n');
            }
        }
        b.append('\n').append(counts(r.path("checked"))).append('\n');
        return b.toString();
    }

    /** The counts in one sentence: "Of 3 statements, 1 holds, 1 does not hold and 1 cites no page." */
    static String counts(JsonNode c) {
        int all = c.path("claims").asInt(0);
        if (all == 0) return "The draft holds no statement to check.";
        List<String> parts = new ArrayList<>();
        int n;
        if ((n = c.path(ClaimCheck.SUPPORTED).asInt(0)) > 0) parts.add(n + (n == 1 ? " holds" : " hold"));
        if ((n = c.path(ClaimCheck.UNSUPPORTED).asInt(0)) > 0) parts.add(n + (n == 1 ? " does not hold" : " do not hold"));
        if ((n = c.path(ClaimCheck.CANNOT_TELL).asInt(0)) > 0) parts.add(n + " cannot be told from " + (n == 1 ? "its page" : "their pages"));
        if ((n = c.path(ClaimCheck.UNCITED).asInt(0)) > 0) parts.add(n + (n == 1 ? " cites no page" : " cite no page"));
        if ((n = c.path(ClaimCheck.NOT_CHECKED).asInt(0)) > 0) parts.add(n + (n == 1 ? " was not checked" : " were not checked"));
        String list = parts.size() == 1 ? parts.get(0) : String.join(", ", parts.subList(0, parts.size() - 1)) + " and " + parts.get(parts.size() - 1);
        return "Of " + all + (all == 1 ? " statement, " : " statements, ") + list + ".";
    }

    // ---- the live parts ----

    /**
     * The library's own parts for a call on the model entry {@code e}: the entry's model, as the quick answer has it; the page reader, which
     * fetches an address as the library fetches one a person gives (the always-dropped check, the address guard before any request); the
     * page check on that model; the clock and its timer.
     */
    static Parts live(LibraryStore store, ModelEntries.Entry e, Limits lim) {
        QuickAnswer.Model m = QuickAnswer.liveModel(store, e, lim.ceilingMs());
        ContentPolicy policy = ContentPolicy.person(m.judge());
        return new Parts(m.drive(), guarded(QuickAnswer.liveReader("", policy, Integer.MAX_VALUE)), QuickAnswer.liveChecker("", policy, m.slots(), m.refused()),
                QuickAnswer.REAL_TIME, System::currentTimeMillis, m.slots());
    }

    /** {@code reader} behind the library's address guard ({@link Fetch#refusal}), asked before any request: an address it refuses is not fetched. */
    static QuickAnswer.Reader guarded(QuickAnswer.Reader reader) {
        return url -> {
            String why;
            try { why = Fetch.refusal(URI.create(url.strip())); } catch (IllegalArgumentException e) { why = "not a web address"; }
            return why != null ? QuickAnswer.Page.not(url, "the library does not fetch it: " + why) : reader.read(url);
        };
    }
}
