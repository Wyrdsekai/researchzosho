package org.researchzosho.librarian;

import org.researchzosho.drive.DriveClient;
import org.researchzosho.drive.aws.Bedrock;
import org.researchzosho.drive.anthropic.Anthropic;
import org.researchzosho.drive.openai.OpenAI;
import org.researchzosho.tools.Entities;
import org.researchzosho.tools.Pieces;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.TreeSet;
import java.util.Set;
import java.util.Iterator;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.drive.DeclineJudge;
import org.researchzosho.drive.Gated;
import java.util.function.Consumer;
import java.util.concurrent.CopyOnWriteArrayList;
import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.tools.VideoText;
import org.researchzosho.drive.Declined;
/**
 * The cite-check at synthesis time: every sentence the report supports with a citation is read
 * against the SOURCE it cites — the captured text, not the model's memory — before the report is
 * shelved. A sentence its source does not support is marked in place and listed in the caveats; the
 * inventory crew keeps doing the same check nightly on findings, this is the same discipline at the
 * moment it matters most. The judge answers supported | unsupported | cannot-tell inside a fence.
 *
 * <p>Mapping a citation to a source is mechanical: a URL in the parenthetical matches a reference's
 * locator; otherwise the parenthetical's tokens (a surname, a year, a host word) are matched against
 * the reference list. What cannot be mapped is counted, never guessed.
 */
public final class CiteCheck {

    private static final ObjectMapper M = new ObjectMapper();
    /** How many cited sentences to read at most; 0 (the default) = every one. A turn ceiling on the ask bounds it anyway. Read once; a test sets its own. */
    static volatile int MAX_CHECKS = Config.getInt("RESEARCHZOSHO_CITECHECK_MAX", 0);
    /** How much of a source the judge reads, in characters: the whole of a short page, else its head and the passages around the sentence's
     *  words. 6,000 fits a local model's window beside the sentence; a hosted judge with a large window can be given the whole page, and
     *  then "cannot tell from the excerpt" is rarer (a quarter of the cited sentences on 2026-10-15, with the excerpt the only reason). */
    static final int EXCERPT_CHARS = Math.max(2000, Config.getInt("RESEARCHZOSHO_CITECHECK_EXCERPT", 0) > 0 ? Config.getInt("RESEARCHZOSHO_CITECHECK_EXCERPT", 0) : excerptFor(Config.get("RESEARCHZOSHO_JUDGE_DRIVE", Config.get("RESEARCHZOSHO_DRIVE", ""))));

    /** How much of a source a judge on that drive reads when nothing is set: a hosted API has the window for four times what a local model gets. */
    static int excerptFor(String judgeDrive) { return hosted(judgeDrive) ? 24_000 : 6_000; }

    /** Whether a drive is a hosted model's API: OpenRouter and the other OpenAI-style hosts ({@link DriveClient#hostedApi}), Anthropic, OpenAI, Bedrock. */
    static boolean hosted(String drive) {
        String d = drive == null ? "" : drive;
        return DriveClient.hostedApi(d) || Anthropic.is(d) || OpenAI.is(d) || Bedrock.is(d);
    }

    /**
     * How many clauses the check reads at once (a setting): unless it is set, {@value #HOSTED_AT_ONCE} when the judge is a hosted model, and
     * 1 on any other, which is the loop one clause after another. On one local card two streams at once write and read the same total as
     * one (measured), so a local model gains nothing by it; a hosted one answers each beside the others (a 9.6-minute run's check read 116
     * clauses one after another in 2.4 minutes, its longest clause 7 seconds, 2026-12-02).
     */
    public static final String AT_ONCE = "RESEARCHZOSHO_CITECHECK_AT_ONCE";
    static final int HOSTED_AT_ONCE = 8, MOST_AT_ONCE = 32;

    /** How many clauses a check whose judge is on {@code judgeDrive} reads at once: the setting when it is set (at most {@value #MOST_AT_ONCE}), else 8 on a hosted model and 1 on any other. */
    public static int atOnce(String judgeDrive) {
        int set = Config.getInt(AT_ONCE, 0);
        return set > 0 ? Math.min(set, MOST_AT_ONCE) : hosted(judgeDrive) ? HOSTED_AT_ONCE : 1;
    }
    /** Abbreviations whose period ends no sentence. */
    private static final Set<String> ABBREV = Set.of("al", "e.g", "i.e", "cf", "vs", "etc", "no", "pp", "fig", "vol", "ca", "approx");

    /**
     * The sentences of a text, each with its citation parentheticals — split on . ! ? at paren depth zero followed by
     * space or the end, never inside a parenthetical (a cited URL carries dots) and never after "et al." or "e.g.". The full stops of
     * writing that does not space its words (。！？) end a sentence where they stand, with the citation marks right after them; never
     * inside full-width brackets or quotation marks (（）「」『』). A full stop's citation marks written after it on its line ("… 1 to 3 s. [13]")
     * are its sentence's too, as {@link #withItsMarks} reads them.
     */
    static List<String> sentences(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0, start = 0;
        boolean after = marksAfterStops(text);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(' || FULL_OPEN.indexOf(c) >= 0) depth++;
            else if (c == ')' || FULL_CLOSE.indexOf(c) >= 0) depth = Math.max(0, depth - 1);
            else if (FULL_STOPS.indexOf(c) >= 0 && depth == 0) {
                int end = i + 1;
                Matcher mk = MARKS_AFTER.matcher(text).region(end, text.length());
                if (mk.lookingAt()) end = mk.end();   // "開通した。[1]": the marks after the full stop are the sentence's
                out.add(text.substring(start, end)); start = end; i = end - 1;
            }
            else if (c == '\n') { if (i > start) out.add(text.substring(start, i)); start = i + 1; depth = 0; }
            else if ((c == '.' || c == '!' || c == '?') && depth == 0) {
                boolean end = i + 1 == text.length() || Character.isWhitespace(text.charAt(i + 1));
                if (!end) continue;
                if (c == '.') {   // an abbreviation's period
                    int w = i; while (w > start && Character.isLetter(text.charAt(w - 1))) w--;
                    String word = text.substring(w, i).toLowerCase(Locale.ROOT);
                    if (word.length() == 1 || ABBREV.contains(word) || (w > start + 1 && text.charAt(w - 1) == '.' && ABBREV.contains(text.substring(Math.max(start, w - 2), i).toLowerCase(Locale.ROOT)))) continue;
                }
                int to = c == '.' ? withItsMarks(text, i, after) : i + 1;   // "?" and "!" as before: the chat's questions are the sentences that end with "?"
                out.add(text.substring(start, to)); start = to; i = to - 1;
            }
        }
        if (start < text.length()) out.add(text.substring(start));
        return out;
    }

    /** Nothing but citation numbers: what follows a sentence's full stop when they are its own. */
    private static final Pattern ONLY_MARKS = Pattern.compile("(?:\\[[0-9]{1,3}(?:[ \\t]*[,;][ \\t]*[0-9]{1,3})*\\][ \\t]*)+");
    /** Citation numbers written after a full stop on its line: " [13]", " [21][20]", " [3, 7]". */
    private static final Pattern MARKS_AFTER_STOP = Pattern.compile("[ \\t]+\\[[0-9]{1,3}(?:[ \\t]*[,;][ \\t]*[0-9]{1,3})*\\](?:[ \\t]*\\[[0-9]{1,3}(?:[ \\t]*[,;][ \\t]*[0-9]{1,3})*\\])*");
    /** A line that ends with a full stop and the citation numbers after it. */
    private static final Pattern MARKS_AT_LINE_END = Pattern.compile("(?m)\\.[ \\t]+\\[[0-9]{1,3}(?:[ \\t]*[,;][ \\t]*[0-9]{1,3})*\\](?:[ \\t]*\\[[0-9]{1,3}(?:[ \\t]*[,;][ \\t]*[0-9]{1,3})*\\])*[ \\t]*$");

    /** Whether {@code text} writes its citation numbers after the full stop: a line of it ends with a full stop and its numbers. */
    static boolean marksAfterStops(String text) { return text != null && MARKS_AT_LINE_END.matcher(text).find(); }

    /**
     * Where the sentence that ends with the full stop at {@code stop} ends: after the citation numbers written right after the stop on its
     * line when they are that sentence's, else right after the stop (2026-12-03: three of five reports wrote "- Latency: about 1 to 3 s. [13]",
     * 147 times, and the check read none of those sentences, which had no citation before their stop). They are the sentence's when nothing
     * else follows them on the line, or a table's cell ends there; when a new sentence follows them (a capital, a number, a quotation mark) in
     * a text that writes its numbers after the full stop ({@code after}, {@link #marksAfterStops}); never when what follows uses them as words
     * of its own ("[3] found that …", "[2], [5] and …"), which is the sentence they stand in. A sentence that cites a source before its stop
     * takes the numbers after it as well, as other pages for its last claim ({@link #split}).
     */
    static int withItsMarks(String text, int stop, boolean after) {
        Matcher mk = MARKS_AFTER_STOP.matcher(text).region(stop + 1, text.length());
        if (!mk.lookingAt()) return stop + 1;
        int e = mk.end(), n = e;
        while (n < text.length() && (text.charAt(n) == ' ' || text.charAt(n) == '\t')) n++;
        if (n >= text.length() || text.charAt(n) == '\n' || text.charAt(n) == '\r' || text.charAt(n) == '|') return e;   // the line's end, or a cell's
        char c = text.charAt(n);
        if (n == e || Character.isLowerCase(c) || ",;:)".indexOf(c) >= 0) return stop + 1;   // the numbers are words of what follows
        return after ? e : stop + 1;
    }
    private static final Pattern PAREN = Pattern.compile("\\(([^()]{3,200})\\)");
    /** A parenthetical in full-width brackets, as writing that does not space its words has it: "（https://…）". */
    private static final Pattern FULL_PAREN = Pattern.compile("（([^（）()]{3,200})）");
    /**
     * "[3]", "[3][7]", "[3, 7]": the numbers the writer copied from the SOURCES list; in full-width brackets and digits too, "［3］", "【3】",
     * "［１、２］", as a writer of Japanese or Chinese puts them.
     */
    static final Pattern BRACKET = Pattern.compile("[\\[［【]([0-9０-９]{1,3}(?:\\s*[,;、，；]\\s*[0-9０-９]{1,3})*)[\\]］】]");
    /** The full stops of writing that does not space its words, and its brackets and quotation marks, which a full stop inside does not end a sentence in. */
    static final String FULL_STOPS = "。！？", FULL_OPEN = "（「『", FULL_CLOSE = "）」』";
    /** Citation marks right after a full stop. */
    private static final Pattern MARKS_AFTER = Pattern.compile("(?:\\s*[\\[［【][0-9０-９]{1,3}(?:\\s*[,;、，；]\\s*[0-9０-９]{1,3})*[\\]］】])+");

    /** The numbers inside citation brackets in plain digits and commas: "１、２" is "1, 2". */
    static String plainMarks(String inner) {
        StringBuilder b = new StringBuilder();
        for (char c : inner.toCharArray()) b.append(c >= '０' && c <= '９' ? (char) ('0' + (c - '０')) : c == '、' || c == '，' ? ',' : c == '；' ? ';' : c);
        return b.toString();
    }
    /**
     * A markdown link, {@code [words](https://…)}, as agents cite: its words, then its address, which may hold one level of parentheses
     * (a Wikipedia title's "(planet)") and run long. The parenthetical reading took a link's address only when it was short and held no
     * parenthesis.
     */
    static final Pattern MDLINK = Pattern.compile("\\[([^\\[\\]\\n]{1,300})\\]\\((https?://[^\\s()]+(?:\\([^\\s()]*\\)[^\\s()]*)*)\\)");
    /** Every citation marker in a sentence, in order: a parenthetical or a bracketed number, as the report check reads them. */
    record Marker(int start, int end, String inner) { }
    static List<Marker> markers(String sentence) { return markers(sentence, false); }

    /**
     * The same; {@code links}: a markdown link's address is read whole as well (the marker is its parentheses), as a draft check reads its
     * caller's citations. The report check reads its own as it always has: with {@code links} false a link is read as the parenthetical it
     * holds, when that is short and has no parenthesis of its own.
     */
    static List<Marker> markers(String sentence, boolean links) {
        List<Marker> out = new ArrayList<>();
        List<int[]> spans = new ArrayList<>();
        Matcher l = MDLINK.matcher(sentence);
        while (links && l.find()) { out.add(new Marker(l.start(2) - 1, l.end(), l.group(2))); spans.add(new int[]{l.start(2) - 1, l.end()}); }
        // a parenthetical inside a link's address is the address's own ("(planet)"), and a link the parenthetical reading reads too is one marker
        Matcher p = PAREN.matcher(sentence);
        while (p.find()) { int a = p.start(), z = p.end(); if (spans.stream().noneMatch(k -> a >= k[0] && z <= k[1])) out.add(new Marker(a, z, p.group(1))); }
        Matcher fp = FULL_PAREN.matcher(sentence);
        while (fp.find()) out.add(new Marker(fp.start(), fp.end(), fp.group(1)));
        Matcher b = BRACKET.matcher(sentence); while (b.find()) out.add(new Marker(b.start(), b.end(), plainMarks(b.group(1))));
        out.sort(Comparator.comparingInt(Marker::start));
        return out;
    }

    /** Where the markdown links of a sentence put their markers: the start of each link's parentheses. */
    static Set<Integer> linkStarts(String sentence) {
        Set<Integer> out = new HashSet<>();
        Matcher l = MDLINK.matcher(sentence);
        while (l.find()) out.add(l.start(2) - 1);
        return out;
    }

    /**
     * A claim without its citations, for a check that reads the claim alone: a link's words stay and its address goes, a bracketed number
     * goes, and so does a parenthetical that names a source of {@code refs} or holds an address.
     */
    static String withoutCitations(String clause, List<Ref> refs) {
        String c = MDLINK.matcher(clause).replaceAll(m -> Matcher.quoteReplacement(m.group(1)));
        c = BRACKET.matcher(c).replaceAll("");
        Matcher p = PAREN.matcher(c);
        StringBuilder b = new StringBuilder();
        while (p.find()) p.appendReplacement(b, URL.matcher(p.group(1)).find() || map(p.group(1), refs) != null ? "" : Matcher.quoteReplacement(p.group()));
        p.appendTail(b);
        String out = b.toString();
        if (out.indexOf('（') >= 0) {
            Matcher f = FULL_PAREN.matcher(out);
            StringBuilder w = new StringBuilder();
            while (f.find()) f.appendReplacement(w, URL.matcher(f.group(1)).find() || map(f.group(1), refs) != null ? "" : Matcher.quoteReplacement(f.group()));
            f.appendTail(w);
            out = w.toString();
        }
        return out.replaceAll("\\s+([.,;:!?])", "$1").replaceAll("\\s{2,}", " ").strip();
    }
    /** The references a sentence cites, in order, mapped; empty when none maps. */
    static List<Ref> citedRefs(String sentence, List<Ref> refs) {
        List<Ref> out = new ArrayList<>();
        for (Marker m : markers(sentence)) { Ref r = map(m.inner(), refs); if (r != null && !out.contains(r)) out.add(r); }
        return out;
    }
    private static final Pattern URL = Pattern.compile("https?://\\S+");

    /**
     * {@code mechanical}: clauses settled without the judge (their numbers, or an eight-word run, sit in the source);
     * {@code overruled}: the judge said unsupported but the source holds the clause's numbers and a long run of its words,
     * so the judge's verdict was set aside and counted as a false negative (judges under-reward correct citations —
     * arXiv 2607.08700 — and ours did on a true sentence, 2026-09-12); {@code unretrieved}: citations of a source no
     * worker read this run, marked and not judged. {@code declined}: the model declined to check a sentence, which stopped the check
     * there; the marks placed before it stand, and that sentence and the ones after it are unchecked. Null when it declined nothing.
     */
    public record Outcome(String text, int checked, int supported, int unsupported, int unmapped, List<String> problems, int mechanical, int overruled, int unretrieved, Declined declined) {
        public Outcome(String text, int checked, int supported, int unsupported, int unmapped, List<String> problems) { this(text, checked, supported, unsupported, unmapped, problems, 0, 0, 0); }
        public Outcome(String text, int checked, int supported, int unsupported, int unmapped, List<String> problems, int mechanical, int overruled, int unretrieved) {
            this(text, checked, supported, unsupported, unmapped, problems, mechanical, overruled, unretrieved, null);
        }
    }

    /** The numbers a clause states: two or more digits, with any decimal part; a year counts. */
    static List<String> numbers(String clause) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?<![\\d.])\\d{1,3}(?:[,.]\\d{3})+(?:\\.\\d+)?|(?<![\\d.])\\d{2,}(?:\\.\\d+)?(?![\\d.])").matcher(clause);
        while (m.find()) out.add(m.group().replace(",", ""));
        return out;
    }

    /**
     * Whether every number the clause states appears in the source (commas dropped, so 1,266 meets 1266), or the source states the same
     * number written its own way (386 258 with narrow no-break spaces, 386.258 where full stops group, 38万6258: {@link Figures}). The same
     * number only: a rounded figure is for the judge, never a pass.
     */
    static boolean numbersInSource(String clause, String source) {
        List<String> nums = numbers(Figures.plainDigits(clause, Figures.convention(clause), Figures.spaceGroups(clause)));   // each number of the clause read as one
        if (nums.isEmpty()) return false;
        String src = source.replace(",", "");
        Figures.Read read = null;
        for (String n : nums) {
            if (Pattern.compile("(?<!\\d)" + Pattern.quote(n) + "(?!\\d)").matcher(src).find()) continue;
            if (read == null) read = Figures.read(source);
            BigDecimal v;
            try { v = Figures.norm(new BigDecimal(n)); } catch (NumberFormatException e) { return false; }
            if (!read.certain().contains(v)) return false;
        }
        return true;
    }

    /** Whether some run of {@code words} consecutive words of the clause appears verbatim in the source (case and punctuation aside). */
    static boolean overlapInSource(String clause, String source, int words) {
        if (Pieces.anyUnspaced(clause)) return source != null && !wideRuns(Pieces.Norm.of(Entities.decode(source)), clause, words, 0, 1).isEmpty();
        String[] w = norm(clause).split(" ");
        if (w.length < words) return false;
        String src = norm(source);
        for (int i = 0; i + words <= w.length; i++) {
            if (src.contains(String.join(" ", Arrays.copyOfRange(w, i, i + words)))) return true;
        }
        return false;
    }

    /** Letters and digits only, in lower case; character references decoded first, so a page saved as "project&#x27;s" matches "project's". */
    static String norm(String s) { return Entities.decode(s).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip(); }

    /**
     * Strip citation markers and URLs from a clause before comparing it against source text so that
     * trailing citations like {@code [1]} or {@code (Author 2026)} do not block an exact claim match.
     */
    private static final Pattern TRAILING_CITE_PAREN = Pattern.compile("\\s*(?:\\([^()]{1,120}\\)|（[^（）()]{1,120}）)\\s*[.。！？]?\\s*$");

    static String claimTextForMatch(String clause) {
        if (clause == null) return "";
        String c = MDLINK.matcher(clause).replaceAll(m -> Matcher.quoteReplacement(m.group(1)));
        c = URL.matcher(c).replaceAll(" ");
        c = BRACKET.matcher(c).replaceAll(" ");
        c = TRAILING_CITE_PAREN.matcher(c).replaceAll("");
        return c.strip();
    }

    /**
     * Whether the whole normalized claim stands verbatim inside the normalized source (with grouped
     * number formats aligned via {@link Figures#plainDigits}). Used to certify numeric clauses
     * mechanically without letting a matching number on a different subject or inverted direction pass.
     */
    static boolean exactClaimInSource(String clause, String source) {
        if (clause == null || source == null || source.isEmpty()) return false;
        String stripped = claimTextForMatch(clause);
        if (stripped.isEmpty()) return false;
        Figures.Convention cc = Figures.convention(stripped);
        String plainClause = Figures.plainDigits(stripped, cc, Figures.spaceGroups(stripped));
        if (cc != Figures.Convention.DOT_GROUPS) plainClause = plainClause.replaceAll("(?<=\\d),(?=\\d{3}(?!\\d))", "");
        Figures.Convention sc = Figures.convention(source);
        String plainSource = Figures.plainDigits(source, sc, Figures.spaceGroups(source));
        if (sc != Figures.Convention.DOT_GROUPS) plainSource = plainSource.replaceAll("(?<=\\d),(?=\\d{3}(?!\\d))", "");
        if (Pieces.anyUnspaced(plainClause)) {
            String nc = Pieces.Norm.of(Entities.decode(plainClause)).text();
            if (nc.length() < 4) return false;
            String ns = Pieces.Norm.of(Entities.decode(plainSource)).text();
            return ns.contains(nc);
        }
        String nc = norm(plainClause);
        if (nc.isEmpty() || nc.split(" ").length < 3) return false;
        String ns = norm(plainSource);
        return (" " + ns + " ").contains(" " + nc + " ");
    }

    /**
     * The mechanical verdict for a clause against its source, before any judge: a clause with
     * two-or-more-digit numbers auto-passes only when its numbers sit in the source and the whole
     * normalized claim matches verbatim (preventing swapped-subject or inverted-direction numeric
     * claims from bypassing the judge); a non-numeric clause passes on an eight-word verbatim run.
     */
    static String mechanical(String clause, String source) {
        if (source == null || source.isEmpty()) return "";
        // the address a clause cites is not part of the claim: its digits (a video's moment, a page number in a path) are not the clause's numbers
        String withoutUrls = URL.matcher(clause).replaceAll(" ");
        List<String> nums = numbers(withoutUrls);
        if (!nums.isEmpty()) return numbersInSource(withoutUrls, source) && exactClaimInSource(clause, source) ? SUPPORTED : "";
        return overlapInSource(withoutUrls, source, 8) ? SUPPORTED : "";
    }

    /** One numbered reference: locator, resolved edition (or ""), and the words a citation might use for it. */
    public record Ref(int n, String locator, String edition, String title) {
        public Ref(int n, String locator, String edition) { this(n, locator, edition, ""); }
        Set tokens() {
            String s = (edition + " " + title + " " + locator).toLowerCase(Locale.ROOT);
            java.util.Set<String> t = new HashSet<>();
            Matcher m = Pattern.compile("[\\p{L}]{4,}|\\b(1[5-9]\\d\\d|20\\d\\d)\\b").matcher(s);
            while (m.find()) t.add(m.group());
            try { String h = URI.create(locator).getHost(); if (h != null) for (String p : h.split("\\.")) if (p.length() > 3 && !p.equals("www")) t.add(p); } catch (Exception ignored) { }
            return new Set(t);
        }
        record Set(java.util.Set<String> words) { }
    }

    private CiteCheck() { }

    /** Which reference a parenthetical names, or null. */
    static Ref map(String cite, List<Ref> refs) {
        Matcher u = URL.matcher(cite);
        if (u.find()) {
            String url = u.group().replaceAll("[)\\].,;]+$", "");
            for (Ref r : refs) if (r.locator().equals(url) || r.locator().startsWith(url) || url.startsWith(r.locator())) return r;
            // a moment in a video (watch?v=…&t=312s) cites the video the library captured, whichever moment the reference list names
            String video = VideoText.withoutMoment(url);
            if (!video.equals(url)) for (Ref r : refs) if (VideoText.withoutMoment(r.locator()).equals(video)) return r;
        }
        // a shelved file is cited by its name — "(glossary.md)", "(guardrails.md, p.2)" — one word, but an exact one
        Matcher fn = Pattern.compile("([^\\s,;()]+\\.(?:md|pdf|txt|docx|pptx|odt|epub|html?|rst|tex))", Pattern.CASE_INSENSITIVE).matcher(cite);
        while (fn.find()) {
            String name = fn.group(1).toLowerCase(Locale.ROOT);
            for (Ref r : refs) {
                String loc = r.locator().toLowerCase(Locale.ROOT);
                if (loc.endsWith("/" + name) || loc.equals(name)) return r;
            }
        }
        Matcher num = Pattern.compile("^\\s*\\[?(\\d{1,3})\\]?(?:\\s*[,;]\\s*\\d{1,3})*\\s*$").matcher(cite);
        if (num.matches()) { int n = Integer.parseInt(num.group(1)); for (Ref r : refs) if (r.n() == n) return r; }
        // an arXiv id or a DOI in the parenthetical names the work whose locator carries it — "(arXiv 2510.20168)", "(doi:10.1000/182)"
        Matcher ax = Pattern.compile("(?<![\\d.])(\\d{4}\\.\\d{4,5})(v\\d+)?(?![\\d.])").matcher(cite);
        if (ax.find()) { String id = ax.group(1); for (Ref r : refs) { String i = Citations.identify(r.locator()); if (i != null && i.toLowerCase(Locale.ROOT).contains(id)) return r; if (r.locator().contains(id)) return r; } }
        Matcher doi = Pattern.compile("(10\\.\\d{4,9}/[^\\s,;)]+)").matcher(cite);
        if (doi.find()) { String id = doi.group(1).toLowerCase(Locale.ROOT).replaceAll("[.]+$", ""); for (Ref r : refs) { String i = Citations.identify(r.locator()); if ((i != null && i.toLowerCase(Locale.ROOT).contains(id)) || r.locator().toLowerCase(Locale.ROOT).contains(id)) return r; } }
        // a source named by its site — "(soumu.go.jp)", "(the-decoder.de)", "(de.wikipedia:Belege)" — maps to the one reference on that
        // host, or to the wiki page it names (measured, I-0020: 51 parentheticals of this shape named no source)
        Matcher wiki = Pattern.compile("\\b([a-z]{2,3})\\.wikipedia:([^\\s,;()]+)").matcher(cite.toLowerCase(Locale.ROOT));
        if (wiki.find()) {
            String page = wiki.group(2).replace(' ', '_');
            for (Ref r : refs) { String loc = r.locator().toLowerCase(Locale.ROOT); if (loc.contains(wiki.group(1) + ".wikipedia.org/wiki/") && loc.contains(page)) return r; }
        }
        Matcher hostM = Pattern.compile("\\b([a-z0-9-]+(?:\\.[a-z0-9-]+)+\\.[a-z]{2,})\\b").matcher(cite.toLowerCase(Locale.ROOT));
        while (hostM.find()) {
            String h = hostM.group(1).replaceFirst("^www\\.", "");
            if (h.matches(".*\\.(md|pdf|txt|html?)$")) continue;
            Ref only = null; int hits = 0;
            for (Ref r : refs) {
                String rh = hostOf(r.locator());
                if (rh != null && (rh.equals(h) || rh.endsWith("." + h))) { hits++; only = r; }
            }
            if (hits == 1) return only;   // several references on one host: the words below must decide
        }
        Set<String> words = new HashSet<>();
        Matcher w = Pattern.compile("[\\p{L}]{4,}|\\b(1[5-9]\\d\\d|20\\d\\d)\\b").matcher(cite.toLowerCase(Locale.ROOT));
        while (w.find()) words.add(w.group());
        words.removeAll(Set.of("et al", "and", "the", "with"));
        // a token that most references share ("radiocarbon" across a radiocarbon question) identifies nothing
        Map<String, Integer> df = new HashMap<>();
        for (Ref r : refs) for (String t : r.tokens().words()) df.merge(t, 1, Integer::sum);
        Ref best = null; int bestScore = 0; boolean tie = false;
        for (Ref r : refs) {
            int score = 0;
            for (String t : r.tokens().words()) {
                if (!words.contains(t)) continue;
                if (refs.size() >= 4 && df.getOrDefault(t, 0) * 100 / refs.size() > 30) continue;
                score += t.matches("\\d{4}") ? 1 : 2;
            }
            if (score > bestScore) { bestScore = score; best = r; tie = false; }
            else if (score == bestScore && score > 0) tie = true;
        }
        // a rare word and a year, or two rare words — never one word. An acronym and a year ("SIGIR 2025") is a venue, not a work:
        // it named the wrong paper (2026-09-12), so it needs two rare words like anything else
        boolean acronymOnly = true;
        for (String tok : cite.split("[^\\p{L}]+")) if (tok.length() >= 3 && !tok.equals(tok.toUpperCase(Locale.ROOT))) { acronymOnly = false; break; }
        return bestScore >= (acronymOnly ? 4 : 3) && !tie ? best : null;
    }

    static String hostOf(String locator) {
        try { if (locator == null || !locator.contains("://")) return null; String h = URI.create(locator.strip()).getHost(); return h == null ? null : h.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", ""); }
        catch (Exception e) { return null; }
    }

    /**
     * Check {@code text} (the report's sections) against {@code refs}; returns the annotated text and the tally.
     *
     * <p>The unit read is the CLAUSE a citation closes — from the sentence's start, or the previous citation, up to the
     * parenthetical — not the whole sentence. A sentence that runs "(a) … (Read AI, 159,870 meetings); (b) no evidence
     * was found …; (c) …" cites one source for its first clause only; read whole against that source it was marked
     * unsupported for claims it never attributed to it (a test box, I-0002, 2026-09-11). A clause found unsupported is
     * marked right after its citation.
     */
    public static Outcome run(LibraryStore store, String text, List<Ref> refs, Researcher.Drive judge, Researcher.Budget budget) { return run(store, text, refs, judge, budget, Set.of()); }

    /** {@code unread}: the reference numbers no worker noted or read this run (the writer's own URLs); only those are marked "not read". */
    public static Outcome run(LibraryStore store, String text, List<Ref> refs, Researcher.Drive judge, Researcher.Budget budget, Set<Integer> unread) {
        // one clause after another: each read and decided where the check meets it, on this thread
        return check(text, refs, new Reads() {
            @Override public Read read(Clause c) { return CiteCheck.read(store, c, unread); }
            @Override public Decision decide(int k, Read r) {
                try (var lane = RunTrace.beside("check:" + k)) { return CiteCheck.decide(r.clause().claim(), r.readable(), r.sources(), judge, budget::take, false); }
            }
        });
    }

    /**
     * The same, {@code atOnce} clauses at a time ({@link #atOnce}): with more than one, the clauses are decided side by side ({@link Ahead})
     * and applied in the order of the text, so that the text with its marks, the counts and the problem lines are what they would have been
     * one after another; with one, the loop one clause after another, as before.
     */
    public static Outcome run(LibraryStore store, String text, List<Ref> refs, Researcher.Drive judge, Researcher.Budget budget, Set<Integer> unread, int atOnce) {
        if (atOnce <= 1) return run(store, text, refs, judge, budget, unread);
        try (Ahead ahead = new Ahead(store, refs, judge, budget, unread, atOnce)) {
            ahead.add(text, "");
            return ahead.run(text);
        }
    }

    /** Where the check gets a clause's sources and its decision: read and decided as it goes ({@link #run}), or from the clauses read ahead side by side ({@link Ahead}). */
    private interface Reads {
        /** What of the sources clause {@code c} cites was read this run. */
        Read read(Clause c);
        /** The decision on the {@code k}th clause the check decides, its sources as {@link #read} gave them. */
        Decision decide(int k, Read r);
        /** The check is done with its text, at its end or stopped. */
        default void done() { }
    }

    /**
     * A clause with what of the sources it cites was read this run: the ones read ({@code readable}, their texts in {@code sources}), and the
     * writer's own URLs that nobody read ({@code notRead}).
     */
    record Read(Clause clause, List<Ref> readable, List<Ref> notRead, Map<Ref, String> sources) { }

    /** Whether the check reads {@code sentence}: one of 25 characters or more with a citation in it. */
    private static boolean cites(String sentence) { return sentence.length() >= 25 && !markers(sentence).isEmpty(); }

    /**
     * The sources clause {@code c} cites that were read this run; one nobody read is noted, and the clause is marked for it only when it is
     * the writer's own URL and no alternative was read (five of six "not read" marks fell on sources with quoted evidence rows, 2026-09-12).
     */
    static Read read(LibraryStore store, Clause c, Set<Integer> unread) {
        String clause = c.claim();
        List<Ref> readable = new ArrayList<>(); List<Ref> unreadHere = new ArrayList<>(); Map<Ref, String> sources = new LinkedHashMap<>();
        for (Ref ref : c.refs()) {
            try {
                Path p = RawCapture.find(store, VideoText.withoutMoment(ref.locator()));   // a cited moment: the video's capture
                String code = p == null ? CodeTool.textOf(store, ref.locator()) : null;   // a repository's file, as read_code read it
                if (p == null && code == null) { if (unread.contains(ref.n())) unreadHere.add(ref); continue; }
                String source = code != null ? code : RawCapture.read(p)[2];
                // a claim about what is said at a moment is read against the transcript's lines around that moment: the moment the
                // sentence itself cites, else the one the reference list names for the video
                int at = -1;
                Matcher cm = URL.matcher(clause);
                if (cm.find()) at = VideoText.momentSeconds(cm.group());
                if (at < 0) at = VideoText.momentSeconds(ref.locator());
                if (at >= 0) source = VideoText.momentWindow(source, at, 90);
                readable.add(ref); sources.put(ref, source);
            } catch (Exception e) { /* this source could not be read: the others may */ }
        }
        return new Read(c, readable, unreadHere, sources);
    }

    /** The check of {@code text}: each cited sentence in order, each clause of it read and decided through {@code reads}, and what was decided applied in that order. */
    private static Outcome check(String text, List<Ref> refs, Reads reads) {
        List<String> problems = new ArrayList<>();
        int checked = 0, supported = 0, unsupported = 0, unmapped = 0, mechanical = 0, overruled = 0, unretrieved = 0;
        Map<String, String> marked = new LinkedHashMap<>();   // sentence → the sentence with its markers
        boolean stopped = false;
        int read = 0;   // the clauses decided so far: on a run's trace each is a lane of its own, check:1, check:2…
        Declined declined = null;
        try {
            for (String sentence : statements(text)) {
                if (stopped || (MAX_CHECKS > 0 && checked >= MAX_CHECKS)) break;
                if (!cites(sentence)) continue;
                // the clauses its citations close (split), each with the sources it cites; what is checked of each, and how, is this check's
                Split sp = split(sentence, refs);
                if (!sp.mapped()) { unmapped++; continue; }
                StringBuilder out = new StringBuilder();
                int copied = 0;
                for (Clause c : sp.clauses()) {
                    String clause = c.claim();
                    int markAt = c.markAt();
                    Read r = reads.read(c);
                    List<Ref> readable = r.readable(), unreadHere = r.notRead();
                    if (readable.isEmpty()) {
                        if (unreadHere.isEmpty()) { unmapped++; continue; }
                        unretrieved++;
                        problems.add("cites a source that was not read this run: " + unreadHere.get(0).locator() + " — " + Acquisitions.compress(clause, 100));
                        out.append(sentence, copied, markAt).append(" [cites a source that was not read this run]");
                        copied = markAt;
                        continue;
                    }
                    // the decision on the clause, the one every check of a cited claim makes (decide): the marks and the counts are this check's
                    // it needs the finished text and its sources, never the clause before it: beside the others on the trace (RunTrace.beside), and
                    // decided beside them on a hosted judge (Ahead). The three rules of this loop are rules of the order, not needs, and stay here:
                    // the budget's turns go to the clauses in order, a decline leaves the rest unchecked, and MAX_CHECKS keeps the first ones
                    Decision d = reads.decide(++read, r);
                    if (d.mechanical()) { checked++; supported++; mechanical++; continue; }
                    if (d.spent()) { problems.add("cite-check stopped after " + checked + " check(s): the ask's budget is spent; " + (unmapped) + " unmapped so far"); stopped = true; break; }
                    checked++;
                    problems.addAll(d.problems());
                    if (d.overruled()) overruled++;
                    if (d.declined() != null) { declined = d.declined(); stopped = true; break; }   // the marks so far stand; this sentence is unchecked
                    if (d.verdict().equals(SUPPORTED)) supported++;
                    else if (d.verdict().equals(UNSUPPORTED)) {
                        List<String> failed = d.failed();
                        unsupported++;
                        problems.add("not supported by " + String.join(" nor ", failed) + ": " + Acquisitions.compress(clause, 120));
                        out.append(sentence, copied, markAt).append(" [not supported by the cited source on check]");
                        copied = markAt;
                    }
                }
                if (copied > 0) { out.append(sentence.substring(copied)); marked.put(sentence, out.toString()); }
                // ") ." — a citation closing a sentence whose stop sits after it — has the marker right after the stop, so the old
                // shape ("(Foropoulos 2026). [not supported …]") is what a reader and the tests see
            }
        } finally { reads.done(); }
        String out = text;
        for (Map.Entry<String, String> e : marked.entrySet()) out = out.replace(e.getKey(), e.getValue());
        return new Outcome(out, checked, supported, unsupported, unmapped, problems, mechanical, overruled, unretrieved, declined);
    }

    /**
     * The clauses of one text, or of several texts checked one after another (the second checks of the revised sentences), decided side by
     * side, at most {@code most} at once, and handed to the check ({@link #run}) in the order of the texts. The check applies them as it
     * applies them one after another, so the text with its marks, the counts, the problem lines and the turns left after it come out as
     * they would have.
     *
     * <p>The three rules of the loop's order stay rules. The budget's turns: a clause is started beside the others only while the turns left
     * cover the most that it and every clause going may take (a first read, and a second read for each source it cites), so every turn a
     * clause started here asks for is one it would have had one after another; a clause the turns do not cover waits for the check to reach
     * it and is decided then, on the check's thread, one after another, and so is each clause after it until the turns cover one again. A
     * decline: no clause after one that declined is started, the ones started after it are stopped, and what was decided after it is never
     * applied, since the check stops there. MAX_CHECKS: no clause past it is read or started. The mechanical pass asks no model and takes no
     * place among the {@code most}.
     *
     * <p>A clause whose decision is never applied (the check stopped before it, or its text was passed over) is dropped: what it is still
     * reading is stopped, and the turns it took go back to the budget once it has ended, before the check goes on, so the turns left after
     * the check are the ones one clause after another leaves. Its reads were made: their tokens, their cost and their lines on the trace
     * stay, and the trace says of its lane that it was read ahead and dropped. So the reads made can pass the turn ceiling by the reads of
     * dropped clauses alone, at most the {@code most} - 1 clauses started past a decline in a text; the count of turns never passes it.
     *
     * <p>A clause one of whose reads was not sent, because the caps' hold had no room for it in time or the server refused it for its rate
     * (HTTP 429), is no cannot-tell: from then on nothing more is started, and when the check reaches it, once nothing else is being read,
     * it is decided again on the check's thread, one at a time, as the loop one after another decides it; the turns of its first attempt
     * go back first. Near a spending cap the money is spent in another order than one after another: a clause read later may have spent
     * the room an earlier one would have had, and the earlier one then meets the cap.
     *
     * <p>A clause's thread carries what the check's thread carries when the clause is started: its stop, and the job and the use it works
     * for ({@link Stopping#carried}); the run's count and the purse its calls are put in, and the phone they count against; the step a
     * decline is read against and where the notes go ({@link Declines#carried}). Its calls are kept in the job's record under a lane of their
     * own inside the check's ({@code run/check:12}), and written on the run's trace in a lane of their own beside the others ({@code check:12}),
     * in the stage of the cite-check. Its sources are read before it starts, on the check's thread, in order.
     */
    public static final class Ahead implements AutoCloseable {
        private final LibraryStore store;
        private final List<Ref> refs;
        private final Researcher.Drive judge;
        private final Researcher.Budget budget;
        private final Set<Integer> unread;
        private final int most;
        /** The lane of the run's trace the clauses' lanes are made in, beside one another; and the lane of the job's record theirs are inside. */
        private final RunTrace.Place place = RunTrace.place();
        private final String kept = Checkpoint.laneNow();
        private final List<Text> texts = new ArrayList<>();
        /** The clauses started that the check has not taken: each holds a place among the most, and turns. */
        private final List<Item> going = new ArrayList<>();
        private int st = 0, si = 0;   // the next clause looked at for a start: its text, and its place among the text's clauses
        /** A read was not sent (the caps' hold, a rate refusal): nothing more is started, and the rest is decided one at a time. */
        private volatile boolean crowded;
        private ExecutorService pool;
        private final List<Thread> threads = new CopyOnWriteArrayList<>();   // the pool's, joined at the close: none outlives the check

        /** Told the lane of a clause whose decline was seen, once the clauses after it are stopped: a test waits on it. */
        static volatile Consumer<String> DECLINE_SEEN = lane -> { };

        public Ahead(LibraryStore store, List<Ref> refs, Researcher.Drive judge, Researcher.Budget budget, Set<Integer> unread, int most) {
            this.store = store; this.refs = refs; this.judge = judge; this.budget = budget; this.unread = unread == null ? Set.of() : unread; this.most = Math.max(1, most);
        }

        /** {@code text} is checked after the texts added before it; its clauses' lanes on the trace are named after {@code prefix} ("recheck:3/" gives recheck:3/check:1). */
        public void add(String text, String prefix) { texts.add(new Text(text, prefix)); }

        /**
         * The check of {@code text}: the first text added and not yet checked that is it; a text added before it and not checked is passed
         * over, and what was started of it dropped. A text never added is checked here one clause after another.
         */
        public Outcome run(String text) {
            int at = -1;
            for (int i = 0; i < texts.size() && at < 0; i++) if (!texts.get(i).over && texts.get(i).text.equals(text)) at = i;
            if (at < 0) return CiteCheck.run(store, text, refs, judge, budget, unread);
            for (int i = 0; i < at; i++) texts.get(i).finish();
            return check(text, refs, texts.get(at));
        }

        /** Drops what is still started of every text, and waits for the threads to end, so that nothing of the check runs after it. */
        @Override public void close() {
            for (Text t : texts) t.finish();
            if (pool == null) return;
            pool.shutdown();
            boolean interrupted = false;
            while (true) {
                try { if (pool.awaitTermination(1, TimeUnit.MINUTES)) break; }   // what was dropped was stopped: each read ends at once, or within its own limit
                catch (InterruptedException e) { interrupted = true; }
            }
            for (Thread th : threads) {   // the pool is done when its last task is; its threads are gone only once each has ended
                while (th.isAlive()) { try { th.join(); } catch (InterruptedException e) { interrupted = true; } }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        /** One text: its sentences as they are met, its clauses met so far, and where the check is among them. */
        private final class Text implements Reads {
            final String text, prefix;
            private final Iterator<String> sentences;
            private List<Clause> clauses = List.of();
            private int ci = 0, k = 0, checks = 0;   // the next clause of the sentence met; the clauses with a source read, so far; those in the sentences before
            private boolean ended, over;
            private final List<Item> items = new ArrayList<>();
            /** Its clauses started, for a decline on a clause's thread to stop the ones after it. */
            private final List<Item> started = new CopyOnWriteArrayList<>();
            private int next = 0;   // the next clause the check takes
            private Item now;       // the clause the check has in hand
            private final AtomicInteger declinedAt = new AtomicInteger(Integer.MAX_VALUE);   // the first clause the model declined to check

            Text(String text, String prefix) { this.text = text; this.prefix = prefix == null ? "" : prefix; this.sentences = statements(text).iterator(); }

            /** The next clause of a cited sentence that maps to a source, its sources read; null at the end of the text, or past MAX_CHECKS. */
            private Item meet() {
                while (ci >= clauses.size()) {
                    if (ended || !sentences.hasNext() || (MAX_CHECKS > 0 && checks >= MAX_CHECKS)) { ended = true; return null; }
                    String s = sentences.next();
                    if (!cites(s)) continue;
                    Split sp = split(s, refs);
                    if (!sp.mapped()) continue;
                    clauses = sp.clauses(); ci = 0;
                }
                Read r = CiteCheck.read(store, clauses.get(ci++), unread);
                Item it = new Item(this, r, r.readable().isEmpty() ? 0 : ++k);
                if (it.k > 0) checks++;
                items.add(it);
                return it;
            }

            /** The clause at {@code i} of the text, met now if it was not yet; null past the end. */
            Item at(int i) {
                while (items.size() <= i) if (meet() == null) return null;
                return items.get(i);
            }

            @Override public Read read(Clause c) {
                fill();   // the decision before this one is applied: there is a place again, and the turns it took are known
                Item it = at(next++);
                if (it == null || !it.read.clause().equals(c)) throw new IllegalStateException("the clauses read ahead are not the text's: " + Acquisitions.compress(c.claim(), 80));
                now = it;
                return it.read;
            }

            @Override public Decision decide(int k, Read r) {
                if (now == null || now.k != k) throw new IllegalStateException("the clauses read ahead are not the text's: clause " + k);
                return take(now);
            }

            @Override public void done() { finish(); }

            /** The check is done with this text: nothing more of it is started, and what was started and not taken is dropped. */
            void finish() {
                over = true;
                List<Item> left = new ArrayList<>();
                for (Item it : going) if (it.text == this) left.add(it);
                drop(left);
            }

            /** The model declined {@code it}, on its thread: nothing after it is started, and what was started after it stops at once. */
            void declined(Item it) {
                declinedAt.accumulateAndGet(it.k, Math::min);
                for (Item o : started) if (o.k > it.k) o.stop = true;
                DECLINE_SEEN.accept(it.name());
            }
        }

        /** A clause met: its text, its sources read, and its number among the clauses the check decides ({@code k}; 0 when none of its sources was read). */
        private final class Item {
            final Text text; final int k;
            Read read;
            final boolean judged;   // its decision asks the model: some source was read, and the mechanical pass settles it with none
            final int turns;        // the most turns its decision takes: the first read, and a second read for each source it cites
            CompletableFuture<Decision> future;
            RunTrace.Lane lane;     // its lane on the run's trace, made when it is started or decided
            /** The turns it took on its own thread: given back when its decision is dropped or made again. */
            final AtomicInteger taken = new AtomicInteger();
            /** Stop what it is reading: its decision will not be applied. */
            volatile boolean stop;
            /** A read of it was not sent: the caps' hold had no room in time, or the server refused it for its rate. */
            volatile boolean notSent;

            Item(Text text, Read read, int k) {
                this.text = text; this.read = read; this.k = k;
                boolean settled = false;
                for (Ref ref : read.readable()) if (mechanical(read.clause().claim(), read.sources().get(ref)).equals(SUPPORTED)) { settled = true; break; }
                this.judged = k > 0 && !settled;
                this.turns = 1 + read.readable().size();
            }

            String name() { return text.prefix + "check:" + k; }
            /**
             * The lane of the job's record its calls are kept under, inside the check's. One after another they were kept on the check's own
             * lane: a job kept by a version before this one and taken up inside the cite-check, or taken up with the other setting (one at a
             * time, or several), finds none of them here and asks those clauses again; the call after the check on the check's lane (the
             * revision's chat) has another shape, so no kept answer is given to another question.
             */
            String keptAs() { return kept == null ? null : kept + "/" + name(); }

            /** One turn, for a read on its own thread: counted, so it can be given back. */
            boolean take() { boolean t = budget.take(); if (t) taken.incrementAndGet(); return t; }

            /** The judge, as this clause's reads on its own thread ask it: a read the caps' hold or a rate refusal kept from being sent is marked. */
            Researcher.Drive judge() {
                return new Researcher.Drive() {
                    @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { return judge.chat(m, t, x, c); }
                    @Override public int contextWindow() { return judge.contextWindow(); }
                    @Override public String model() { return judge.model(); }
                    @Override public DeclineJudge declineJudge() { return judge.declineJudge(); }
                    @Override public String classify(ArrayNode m, int x) {
                        if (notSent) return "";   // decided again on the check's thread: nothing more is asked here
                        DriveClient.forgetClassify();
                        String s = judge.classify(m, x);
                        if (s.isEmpty() && unsent()) notSent = true;
                        return s;
                    }
                };
            }
        }

        /** Whether the read just made on this thread was not sent: the caps' hold had no room for it in time (or none at all), or the server refused it for its rate. */
        private static boolean unsent() {
            Gated.Refused r = DriveClient.lastClassifyRefused();
            if (r != null) return Gated.Refused.WAITED.equals(r.kind) || Gated.Refused.CAP.equals(r.kind) || Gated.Refused.STORE.equals(r.kind);
            return DriveClient.lastClassifyUnanswered() instanceof DriveClient.ErrorStatus e && e.status == 429;
        }

        /** Starts the clauses after the ones going, in order, while there is a place among the most and the turns left cover them. */
        private void fill() {
            if (crowded) return;   // a read was not sent: the rest one at a time
            while (st < texts.size()) {
                Text t = texts.get(st);
                if (si < t.next) si = t.next;   // the check took these already
                Item it = t.over ? null : t.at(si);
                if (it == null || it.k > t.declinedAt.get()) { st++; si = 0; continue; }   // the text's end, or past a decline: nothing more of it is applied
                if (!it.judged) { si++; continue; }   // nothing to read, or settled by the mechanical pass: the check decides it, with no model
                if (going.size() >= most) return;
                if (!budget.unbounded() && budget.left() - owed() < it.turns) return;   // the turns may run out among these: decided when the check reaches it
                start(it);
                going.add(it);
                si++;
            }
        }

        /** The most turns the clauses going may still take (some of them taken already, and counted again: the side that never runs short). */
        private int owed() { int n = 0; for (Item it : going) n += it.turns; return n; }

        /** {@code it} decided on a thread of its own, with what the check's thread carries now. */
        private void start(Item it) {
            it.lane = place.beside(it.name());   // made here, in order; entered on the clause's thread
            RunTrace.Lane lane = it.lane;
            String keptAs = it.keptAs();
            Text t = it.text;
            Read r = it.read;
            DriveClient.Purse purse = DriveClient.purse();
            long[] count = DriveClient.counting();
            String phone = Spend.PHONE.get();
            Callable<Decision> work = Stopping.carried(Declines.carried(() -> {
                DriveClient.Purse hadPurse = DriveClient.useFor(purse);
                long[] hadCount = DriveClient.counting();
                String hadPhone = Spend.PHONE.get();
                DriveClient.countInto(count);
                if (phone == null) Spend.PHONE.remove(); else Spend.PHONE.set(phone);
                try (var traced = place.enter(lane); var keeps = Checkpoint.lane(keptAs); var seat = RunTrace.stage(RunTrace.CITE_CHECK)) {
                    // under the check's stop and its own: a clause dropped, or after one that declined, stops reading at once
                    return Stopping.within(() -> it.stop, () -> {
                        Decision d = decide(r.clause().claim(), r.readable(), r.sources(), it.judge(), it::take, false);
                        if (d.declined() != null) t.declined(it);
                        return d;
                    });
                } finally {
                    DriveClient.useFor(hadPurse);
                    DriveClient.countInto(hadCount);
                    if (hadPhone == null) Spend.PHONE.remove(); else Spend.PHONE.set(hadPhone);
                }
            }));
            if (pool == null) pool = Executors.newFixedThreadPool(most, task -> { Thread th = new Thread(task, "cite-check"); th.setDaemon(true); threads.add(th); return th; });
            CompletableFuture<Decision> f = new CompletableFuture<>();
            it.future = f;
            t.started.add(it);
            pool.execute(() -> { try { f.complete(work.call()); } catch (Throwable x) { f.completeExceptionally(x); } });
        }

        /** The decision on {@code it}, for the check: the one decided beside the others, or one decided now, here (a clause not started, or one a read of which was not sent). */
        private Decision take(Item it) {
            Decision d = null;
            if (it.future != null) {
                try { d = await(it.future); }
                finally { going.remove(it); }
                if (it.notSent) {
                    // a read of it was not sent: decided again here, one at a time, once nothing else is being read, its first attempt's turns given back
                    crowded = true;
                    for (Item o : going) quietly(o.future);
                    int back = it.taken.getAndSet(0);
                    budget.giveBack(back);
                    place.dropped(it.lane, back, true);
                    d = null;
                }
            }
            if (d == null) {
                if (it.lane == null) it.lane = place.beside(it.name());
                try (var traced = place.enter(it.lane); var keeps = Checkpoint.lane(it.keptAs())) {
                    d = decide(it.read.clause().claim(), it.read.readable(), it.read.sources(), judge, budget::take, false);
                }
            }
            it.read = null;   // its sources are not read again
            return d;
        }

        /**
         * Drops {@code items}: started, and their decisions never to be applied. What they are reading is stopped, they are waited for, and
         * the turns they took go back to the budget, before the check goes on; the trace says of each lane that it was read ahead and dropped.
         */
        private void drop(List<Item> items) {
            if (items.isEmpty()) return;
            for (Item o : items) o.stop = true;
            for (Item o : items) {
                quietly(o.future);
                going.remove(o);
                int back = o.taken.getAndSet(0);
                budget.giveBack(back);
                place.dropped(o.lane, back, false);
            }
        }

        /** The future's decision, waited for to its end; what the clause's thread threw is thrown here, as the loop would have met it. */
        private static Decision await(CompletableFuture<Decision> f) {
            boolean interrupted = false;
            try {
                while (true) {
                    try { return f.get(); }
                    catch (InterruptedException e) { interrupted = true; }   // the read ends within its own limit: it is waited for, and the interrupt kept
                    catch (ExecutionException e) {
                        Throwable c = e.getCause();
                        if (c instanceof RuntimeException x) throw x;
                        if (c instanceof Error x) throw x;
                        throw new IllegalStateException(c);
                    }
                }
            } finally { if (interrupted) Thread.currentThread().interrupt(); }
        }

        /** Waits for {@code f} to end, whatever it ends with; the interrupt kept. */
        private static void quietly(CompletableFuture<Decision> f) {
            if (f == null) return;
            boolean interrupted = false;
            while (true) {
                try { f.get(); break; }
                catch (InterruptedException e) { interrupted = true; }
                catch (ExecutionException | RuntimeException e) { break; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** The judge's verdicts, as {@link #judge} and {@link Decision#verdict} say them. */
    public static final String SUPPORTED = "supported", UNSUPPORTED = "unsupported", CANNOT_TELL = "cannot-tell";

    /**
     * What the check decided of one claim against the sources it cites ({@link #decide}). {@code verdict}: supported, unsupported (every
     * source read said no) or cannot-tell; "" when nothing was decided, because the budget refused the judge's first read ({@code spent})
     * or the model declined to check it ({@code declined}). {@code held}: the source that holds it; {@code mechanical}: settled with no
     * judge; {@code overruled}: the judge's no set aside by the source's own words; {@code failed}: the sources that said no, by address;
     * {@code passage}: when one was asked for, the passage of {@code held} that shows the claim, found word for word in its text by the
     * program ({@link #wordForWord}), or the source's own sentence the program matched to the model's copy or to the claim ({@link #pageOwn}),
     * else ""; {@code problems}: the lines the check says of it (an overrule, a decline); {@code copied}: the model gave a copy of a passage,
     * which tells a claim the model gave no passage for from one whose copy was not in the source.
     */
    public record Decision(String verdict, Ref held, boolean mechanical, boolean overruled, List<String> failed, String passage, List<String> problems, Declined declined, boolean spent, boolean copied) {
        public Decision(String verdict, Ref held, boolean mechanical, boolean overruled, List<String> failed, String passage, List<String> problems, Declined declined, boolean spent) {
            this(verdict, held, mechanical, overruled, failed, passage, problems, declined, spent, false);
        }
    }

    /**
     * The decision on one claim (a report's clause, a quick answer's statement, a caller's claim) against the text of each source it cites,
     * the sources being alternatives: it holds when one of them holds it. The one discipline every such check follows: the mechanical pass
     * first, against every source (the claim's numbers, or an eight-word run of it, in the source's text), at no cost; else, when
     * {@code take} gives a turn, the judge on an excerpt of each source in turn, its no set aside when the source holds the claim's numbers
     * and a five-word run of it, else, when {@code take} gives another turn, a second read that must copy the supporting passage, which
     * overrules the no when a run of its words stands in the source. A decline of the model ends the decision: unchecked, never a verdict.
     *
     * <p>{@code passage} true (a check that gives its caller the passage, not the report's): a claim that holds is given the passage of its
     * source that shows it, asked for once when the decision has none yet and {@code take} gives a turn, and given when the program finds it
     * word for word in the source's text; else the source's own sentence that the program matches to the model's copy, or to the claim
     * ({@link #pageOwn}). The verdict never rests on it: a judge's yes stands without a passage, as in a report. With {@code passage} false
     * none of this is done.
     */
    public static Decision decide(String clause, List<Ref> readable, Map<Ref, String> sources, Researcher.Drive judge, BooleanSupplier take, boolean passage) {
        List<String> problems = new ArrayList<>();
        // the mechanical pass first, against every alternative: numbers that sit in the source, or an eight-word run of the clause, settle it at no cost
        for (Ref ref : readable) if (mechanical(clause, sources.get(ref)).equals(SUPPORTED)) return held(clause, ref, sources.get(ref), true, false, null, List.of(), problems, judge, take, passage);
        if (!take.getAsBoolean()) return new Decision("", null, false, false, List.of(), "", problems, null, true);
        List<String> failed = new ArrayList<>();
        for (Ref ref : readable) {
            String source = sources.get(ref);
            String verdict, quote = null;
            boolean overruled = false;
            try { verdict = judge(judge, clause, excerpt(source, clause)); }
            catch (Declined d) { problems.add(declinedHere(clause)); return new Decision("", null, false, false, failed, "", problems, d, false); }
            if (verdict.equals(UNSUPPORTED) && !numbers(clause).isEmpty() && numbersInSource(clause, source) && exactClaimInSource(clause, source)) {
                // the judge's no against the source's own verbatim words: set aside, counted as a false negative, not marked
                overruled = true; verdict = SUPPORTED;
                problems.add("judge overruled (the source holds the clause's numbers and words): " + Acquisitions.compress(clause, 100));
            } else if (verdict.equals(UNSUPPORTED) && take.getAsBoolean()) {
                // a second opinion that must QUOTE: a paraphrase the first read missed is found by asking for the passage, and the
                // passage is checked verbatim against the source — 8 of 20 marks were wrong, 4 on text on the page (2026-09-12)
                try { quote = supportingQuote(judge, clause, excerpt(source, clause)); }
                catch (Declined d) { problems.add(declinedHere(clause)); return new Decision("", null, false, false, failed, "", problems, d, false); }   // unchecked, not marked on the first read alone
                if (!quote.isEmpty() && overlapInSource(quote, source, Math.min(5, Math.max(3, Pieces.anyUnspaced(quote) ? worth(quote)[0] : norm(quote).split(" ").length)))) {
                    overruled = true; verdict = SUPPORTED;
                    problems.add("judge overruled on a second read (the source says: \"" + Acquisitions.compress(quote, 100) + "\"): " + Acquisitions.compress(clause, 80));
                }
            }
            if (verdict.equals(SUPPORTED)) return held(clause, ref, source, false, overruled, quote, failed, problems, judge, take, passage);
            if (verdict.equals(UNSUPPORTED)) failed.add(ref.locator());
            // cannot-tell: neither counted nor marked — an excerpt can miss the passage
        }
        return new Decision(!readable.isEmpty() && failed.size() == readable.size() ? UNSUPPORTED : CANNOT_TELL, null, false, false, failed, "", problems, null, false);
    }

    /** A claim {@code ref} holds; with {@code passage}, the passage that shows it: the one asked for already ({@code asked}, null when none was), else one asked for now. */
    private static Decision held(String clause, Ref ref, String source, boolean mechanical, boolean overruled, String asked, List<String> failed, List<String> problems,
                                 Researcher.Drive judge, BooleanSupplier take, boolean passage) {
        String found = "";
        if (passage) {
            String q = asked;
            if (q == null && take.getAsBoolean()) {
                try { q = supportingQuote(judge, clause, excerpt(source, clause)); }
                catch (Declined d) { q = ""; }   // the passage is not given; the verdict stands, as a judge's yes stands in a report
            }
            if (q != null && wordForWord(q, source)) found = q.strip();
            // the model's copy not in the source word for word (a footnote mark or a parenthesis left out, two halves joined), or no copy: the
            // source's own sentence that holds the longest run of the copy's words, else of the claim's, found by the program
            else found = pageOwn(source, q, clause);
            return new Decision(SUPPORTED, ref, mechanical, overruled, failed, found, problems, null, false, q != null && !q.isBlank());
        }
        return new Decision(SUPPORTED, ref, mechanical, overruled, failed, found, problems, null, false);
    }

    /**
     * The fewest words of a run of the copy's, or of the claim's, that a passage of the source is matched to; how many of the run's words
     * have to carry something ({@link #substantial}); and the most words a passage gives.
     */
    static final int RUN_WORDS = 5, RUN_SUBSTANCE = 3, PASSAGE_WORDS = 60;

    /** Words that carry nothing by themselves, of four letters or more (the shorter ones are left out by their length). */
    private static final Set<String> FUNCTION_WORDS = Set.of("that", "this", "these", "those", "with", "from", "into", "onto", "over", "under", "were", "have", "been",
            "being", "they", "them", "their", "there", "then", "than", "which", "what", "when", "where", "while", "would", "could", "should", "about", "also", "some",
            "such", "more", "most", "other", "only", "after", "before", "between", "during", "through", "each", "both", "does", "will", "shall", "very", "just", "here");

    /**
     * Whether a run of words (in {@link #norm}'s terms) says enough for a passage to be matched to it: at least {@value #RUN_SUBSTANCE} of its
     * words are a number of two digits or more, or a word of four letters or more that is no function word. A run of little words is on every
     * page, and so is a phrase of the question that a statement about the sources repeats: of the saved answers of 2026-12-01, "The sources do
     * not state who called George and Louise 'Mr. J' and 'Mrs. J'" shared "mr j and mrs j" with a page that has the nicknames and not who
     * used them, and "is a province in the" matched a sentence to a statement by nothing it says.
     */
    static boolean substantial(String[] words, int from, int to) { return substantial(words, from, to, RUN_SUBSTANCE); }

    /** The same, for {@code least} such words. */
    static boolean substantial(String[] words, int from, int to, int least) {
        int n = 0;
        for (int i = from; i < to && n < least; i++) {
            String w = words[i];
            if (w.isEmpty()) continue;
            boolean number = w.chars().allMatch(Character::isDigit);
            if (number ? w.length() >= 2 : w.codePointCount(0, w.length()) >= 4 && !FUNCTION_WORDS.contains(w)) n++;
        }
        return n >= least;
    }

    /**
     * The source's own passage for a claim that holds, found by the program with no model: the longest run of the words of {@code copy}, the
     * passage the model copied (in {@link #norm}'s terms), that stands in the source, when it is {@value #RUN_WORDS} words or more and says
     * enough ({@link #substantial}); else the same of the claim's own words. The passage is the source's text around the run, from the start of the sentence that holds it to that
     * sentence's end, at most about {@value #PASSAGE_WORDS} words (around the run, when the sentence is longer): the source as it has it, word
     * for word by construction. Where the copy's words stand in several places, or in several runs, the passage is the one that holds the
     * most of what the claim says, and it has to hold half of it ({@link #bestAround}). "" when neither has such a run. (2026-12-01: a small hosted model's copy of a true statement's passage was
     * not in the page word for word for 13 of 78 statements, a footnote mark or a parenthesis left out of it, and the answer lost them.)
     */
    static String pageOwn(String source, String copy, String claim) {
        if (source == null || source.isEmpty()) return "";
        if (Pieces.anyUnspaced(copy) || Pieces.anyUnspaced(claim)) {
            Pieces.Norm wide = Pieces.Norm.of(source);
            String found = bestAroundWide(source, wideRuns(wide, copy, RUN_WORDS, RUN_SUBSTANCE, Aligned.MOST_RUNS), claim, 0);
            return found.isEmpty() ? bestAroundWide(source, wideRuns(wide, claim, RUN_WORDS, RUN_SUBSTANCE, Aligned.MOST_RUNS), claim, PASSAGE_COVERS) : found;
        }
        Aligned page = Aligned.of(source);
        // the model's copy points at its passage, so of the places its words stand in the one that holds the most of the claim is given;
        // the claim's own words point at nothing, so a passage matched to them has to hold half of what the claim says
        String found = bestAround(source, page.runs(copy, RUN_WORDS), claim, 0);
        return found.isEmpty() ? bestAround(source, page.runs(claim, RUN_WORDS), claim, PASSAGE_COVERS) : found;
    }

    /** How much of what a claim says a passage matched to the claim's own words has to hold: this share of its words that carry something. */
    static final double PASSAGE_COVERS = 0.5;

    /**
     * Of the source's passages around {@code runs}, the one that holds the most of what {@code claim} says, when it holds at least
     * {@code floor} of it (a share of the claim's words that carry something); "" otherwise, and for no runs. A run can stand in a heading
     * or a list of names as well as in the sentence that says the thing: of a statement that a mosque "won the 1986 Aga Khan Award for
     * Architecture" the first run found was the page's title, five words that are the award's name and nothing of the mosque or the year
     * (the confirming run of 2026-12-01).
     */
    static String bestAround(String source, List<int[]> runs, String claim, double floor) {
        Set<String> says = new HashSet<>();
        String[] cw = norm(claim == null ? "" : claim).split(" ");
        for (int i = 0; i < cw.length; i++) if (substantial(cw, i, i + 1, 1)) says.add(cw[i]);
        String best = "";
        double bestShare = -1;
        Set<String> seen = new HashSet<>();
        for (int[] run : runs) {
            String passage = around(source, run[0], run[1], PASSAGE_WORDS);
            if (!seen.add(passage)) continue;
            Set<String> has = new HashSet<>(Arrays.asList(norm(passage).split(" ")));
            int held = 0;
            for (String w : says) if (has.contains(w) || (w.length() >= 5 && has.stream().anyMatch(h -> h.length() >= 5 && h.regionMatches(0, w, 0, 5)))) held++;   // a word, or one of its forms ("designed", "design")
            double share = says.isEmpty() ? 1 : (double) held / says.size();
            if (share > bestShare) { bestShare = share; best = passage; }
        }
        return bestShare >= floor ? best : "";
    }

    /** A source's text in {@link #norm}'s terms (letters and digits in lower case, one space between words), each place mapped to the source's. */
    record Aligned(String source, String text, int[] at) {
        static Aligned of(String source) {
            StringBuilder n = new StringBuilder(" ");
            List<Integer> map = new ArrayList<>(List.of(0));
            boolean space = true;
            for (int i = 0; i < source.length(); ) {
                int cp = source.codePointAt(i);
                int type = Character.getType(cp);
                if (Character.isLetter(cp) || type == Character.DECIMAL_DIGIT_NUMBER || type == Character.LETTER_NUMBER || type == Character.OTHER_NUMBER) {
                    for (char c : new String(Character.toChars(cp)).toLowerCase(Locale.ROOT).toCharArray()) { n.append(c); map.add(i); }
                    space = false;
                } else if (!space) { n.append(' '); map.add(i); space = true; }
                i += Character.charCount(cp);
            }
            if (!space) { n.append(' '); map.add(source.length()); }
            int[] at = new int[map.size()];
            for (int k = 0; k < at.length; k++) at[k] = map.get(k);
            return new Aligned(source, n.toString(), at);
        }

        /** The most places a text's runs are looked at in: a long copy on a long page has few runs worth a passage. */
        static final int MOST_RUNS = 40;

        /**
         * Where in the source the runs of {@code words}' words stand, whole words, {@code least} of them or more and saying something
         * ({@link #substantial}): from each word of {@code words} the longest run that starts there, in every place of the source it
         * stands in, the longest runs first; each as [start, end). Empty for none.
         */
        List<int[]> runs(String words, int least) {
            List<int[]> out = new ArrayList<>();
            if (words == null || words.isBlank()) return out;
            String[] w = norm(words).split(" ");
            List<int[]> found = new ArrayList<>();   // [length in words, start, end)
            for (int s = 0; s + least <= w.length; s++) {
                for (int len = w.length - s; len >= least; len--) {
                    if (!substantial(w, s, s + len)) break;   // a run of little words matches a passage to nothing the claim says, and a shorter one from here says no more
                    String needle = " " + String.join(" ", Arrays.copyOfRange(w, s, s + len)) + " ";
                    int k = text.indexOf(needle);
                    if (k < 0) continue;
                    for (; k >= 0 && found.size() < MOST_RUNS * 4; k = text.indexOf(needle, k + 1)) {
                        int first = at[k + 1], last = at[k + needle.length() - 2];
                        found.add(new int[]{len, first, last + Character.charCount(source.codePointAt(last))});
                    }
                    break;   // the longest from this word; the shorter ones from it stand inside it
                }
            }
            found.sort((a, b) -> b[0] != a[0] ? Integer.compare(b[0], a[0]) : Integer.compare(a[1], b[1]));
            for (int[] f : found) { if (out.size() >= MOST_RUNS) break; out.add(new int[]{f[1], f[2]}); }
            return out;
        }
    }

    /** The sentence of {@code source} that holds [{@code start}, {@code end}), as the source has it; at most about {@code most} words, around the run. */
    static String around(String source, int start, int end, int most) {
        int a = start;
        while (a > 0) {
            char c = source.charAt(a - 1);
            if (c == '\n' || (Character.isWhitespace(c) && a >= 2 && ".!?".indexOf(source.charAt(a - 2)) >= 0)) break;
            a--;
        }
        int z = end;
        while (z < source.length()) {
            char c = source.charAt(z);
            if (c == '\n') break;
            z++;
            if (".!?".indexOf(c) >= 0 && (z == source.length() || Character.isWhitespace(source.charAt(z)))) break;
        }
        String sentence = source.substring(a, z);
        if (sentence.strip().split("\\s+").length <= most) return sentence.strip();
        // a long sentence: the run, and about as many words before it as after it, up to the most
        int runWords = source.substring(start, end).strip().split("\\s+").length;
        int side = Math.max(0, (most - runWords) / 2);
        int from = start;
        for (int k = 0; k < side; k++) {
            int f = from;
            while (f > a && Character.isWhitespace(source.charAt(f - 1))) f--;   // the space before the word
            if (f == a) break;
            while (f > a && !Character.isWhitespace(source.charAt(f - 1))) f--;   // the word
            from = f;
        }
        int to = end;
        for (int k = 0; k < side; k++) {
            int t = to;
            while (t < z && Character.isWhitespace(source.charAt(t))) t++;
            if (t == z) break;
            while (t < z && !Character.isWhitespace(source.charAt(t))) t++;
            to = t;
        }
        return source.substring(from, to).strip();
    }

    /** The page's head an excerpt always gives, in characters. */
    private static final int HEAD = 800;

    /** Where the sentence that holds {@code at} begins: after the full stop or the line before it, at most 300 characters back, never before {@code floor}. */
    static int sentenceStart(String source, int at, int floor) {
        int a = at;
        while (a > floor && at - a < 300) {
            char c = source.charAt(a - 1);
            if (c == '\n' || FULL_STOPS.indexOf(c) >= 0 || (Character.isWhitespace(c) && a >= 2 && ".!?".indexOf(source.charAt(a - 2)) >= 0)) break;
            a--;
        }
        return a;
    }

    /** Where the sentence that holds {@code at} ends: after its full stop, or at the line's end, at most 300 characters on. */
    static int sentenceEnd(String source, int at) {
        int z = at;
        while (z < source.length() && z - at < 300) {
            char c = source.charAt(z);
            if (c == '\n') break;
            z++;
            if (FULL_STOPS.indexOf(c) >= 0 || (".!?".indexOf(c) >= 0 && (z == source.length() || Character.isWhitespace(source.charAt(z))))) break;
        }
        return z;
    }

    /**
     * What the windows of {@link #excerptWide} look for, as each stands in a folded page ({@link Pieces.Norm}): the pieces of a stretch of
     * writing that does not space its words that hold more than kana, a number of two digits or more, and a word of five letters or more (the
     * words of an English sentence are taken from that length too), no function word, by its stem at a word's start (its last letter left
     * off; of seven letters or more, its last two), so that a Russian or French word is found in its other forms: "открыли" by " откры".
     */
    static List<String> excerptPieces(String sentence) {
        List<String> out = new ArrayList<>();
        for (Pieces.Piece p : Pieces.of(Pieces.flat(Entities.decode(sentence == null ? "" : sentence)))) {
            String w = p.text(), key = null;
            switch (p.kind()) {
                case GRAM -> key = p.content() ? w : null;
                case NUMBER -> key = w.replace(".", "").length() >= 2 ? w : null;
                case WORD -> {
                    int n = w.codePointCount(0, w.length());
                    if (n >= 5 && !FUNCTION_WORDS.contains(w)) key = " " + w.substring(0, w.offsetByCodePoints(0, n >= 7 ? n - 2 : n - 1));
                }
            }
            if (key != null && !out.contains(key)) out.add(key);
        }
        return out;
    }

    // ---- writing that does not space its words: Japanese, Chinese, Thai, and Korean, whose words carry their endings (2026-12-03) ----
    //
    // A sentence of such writing has no words for the rules above to count: the whole clause was one "word", found nowhere on its page, so
    // no passage was ever found for it and every picker gave the page's head. These rules read it by its pieces (Pieces): a run is a stretch
    // of the sentence that stands in the page as it is, cut anywhere inside a stretch of such writing and only between words elsewhere; its
    // length and what it says are counted in words' worth (Pieces#worth), so every floor above (five words to a run, three of them saying
    // something, half of what a claim says in its passage, sixty words to a passage) holds as it is. A sentence in plain English letters, or in
    // any other writing that spaces its words, never comes to these rules: the rules above read it as they always have. The excerpt for the
    // judge (excerptWide) is taken by pieces for a sentence in any script, Russian and Greek among them, whose words take endings that a
    // picker looking for each word as it is written missed; a sentence in Latin letters by pieces of its own since 2026-12-03 (latinPieces).

    /** How many words {@code text} is worth, and how many of them say something ({@link Pieces#worth}), a word saying something as {@link #substantial} counts it. */
    static int[] worth(String text) { return Pieces.worth(Pieces.flat(Entities.decode(text == null ? "" : text)), CiteCheck::says); }

    /** Whether one word says something: a number of two digits or more, or a word of four letters or more that is no function word. */
    static boolean says(String w) {
        boolean number = !w.isEmpty() && w.chars().allMatch(c -> Character.isDigit(c) || c == '.');
        return number ? w.replace(".", "").length() >= 2 : w.codePointCount(0, w.length()) >= 4 && !FUNCTION_WORDS.contains(w);
    }

    /**
     * Where in {@code page} the runs of {@code words} stand: from each place of {@code words} where a run may begin, the longest stretch of it
     * that stands in the page as it is, both ends being cuts ({@link Pieces#cut}) in the words and on the page, when it is worth {@code least}
     * words or more of which {@code saying} say something; in every place of the page it stands in, the runs worth the most first, at most
     * {@code most} of them; each as the source's [start, end). Empty for none.
     */
    static List<int[]> wideRuns(Pieces.Norm page, String words, int least, int saying, int most) {
        List<int[]> out = new ArrayList<>();
        if (words == null || words.isBlank()) return out;
        String c = " " + Pieces.flat(Entities.decode(words)) + " ", t = page.text();
        List<int[]> found = new ArrayList<>();   // [worth, start, end) in the source
        for (int s = 1; s < c.length() - 1 && found.size() < most * 4; s++) {
            if (c.charAt(s) == ' ' || !Pieces.cut(c, s)) continue;
            int lo = s, hi = c.length() - 1;   // the longest c[s, e) that stands in the page at all
            while (lo < hi) { int mid = (lo + hi + 1) >>> 1; if (t.contains(c.substring(s, mid))) lo = mid; else hi = mid - 1; }
            for (int e = lo; e > s; e--) {
                if (c.charAt(e - 1) == ' ' || !Pieces.cut(c, e)) continue;
                String needle = c.substring(s, e);
                int[] w = Pieces.worth(needle, CiteCheck::says);
                if (w[0] < least || w[1] < saying) break;   // a shorter run from here is worth no more
                boolean any = false;
                for (int k = t.indexOf(needle); k >= 0 && found.size() < most * 4; k = t.indexOf(needle, k + 1)) {
                    if (!Pieces.cut(t, k) || !Pieces.cut(t, k + needle.length())) continue;
                    int first = page.source(k), last = page.source(k + needle.length() - 1);
                    found.add(new int[]{w[0], first, last + Character.charCount(page.source().codePointAt(last))});
                    any = true;
                }
                if (any) break;   // the longest from this place; the shorter ones from it stand inside it
            }
        }
        found.sort((a, b) -> a[0] != b[0] ? Integer.compare(b[0], a[0]) : Integer.compare(a[1], b[1]));
        Set<String> seen = new HashSet<>();
        for (int[] f : found) { if (out.size() >= most) break; if (seen.add(f[1] + ":" + f[2])) out.add(new int[]{f[1], f[2]}); }
        return out;
    }

    /** What a claim says, as pieces ({@link Pieces#of}): its words that say something, its numbers of two digits or more, its pieces that hold more than kana. */
    static Set<String> sayingPieces(String text) {
        Set<String> out = new HashSet<>();
        for (Pieces.Piece p : Pieces.of(Pieces.flat(Entities.decode(text == null ? "" : text))))
            if (p.kind() == Pieces.Kind.WORD ? says(p.text()) : p.content()) out.add(p.text());
        return out;
    }

    /**
     * {@link #bestAround} for writing that does not space its words: of the source's passages around {@code runs}, the one that holds the most
     * of what {@code claim} says, in pieces ({@link #sayingPieces}; a word of five letters or more is held by one of its forms, as above),
     * when it holds at least {@code floor} of them; "" otherwise.
     */
    static String bestAroundWide(String source, List<int[]> runs, String claim, double floor) {
        Set<String> says = sayingPieces(claim);
        String best = "";
        double bestShare = -1;
        Set<String> seen = new HashSet<>();
        for (int[] run : runs) {
            String passage = aroundWide(source, run[0], run[1], PASSAGE_WORDS);
            if (!seen.add(passage)) continue;
            Set<String> has = new HashSet<>();
            for (Pieces.Piece p : Pieces.of(Pieces.flat(passage))) has.add(p.text());
            int held = 0;
            for (String w : says) if (has.contains(w) || (!Pieces.anyUnspaced(w) && w.length() >= 5 && has.stream().anyMatch(h -> h.length() >= 5 && h.regionMatches(0, w, 0, 5)))) held++;
            double share = says.isEmpty() ? 1 : (double) held / says.size();
            if (share > bestShare) { bestShare = share; best = passage; }
        }
        return bestShare >= floor ? best : "";
    }

    /**
     * {@link #around} for writing that does not space its words: the sentence of {@code source} that holds [{@code start}, {@code end}), a
     * full stop of such writing (。！？) ending one as well; at most about {@code most} words' worth ({@link #worth}), around the run.
     */
    static String aroundWide(String source, int start, int end, int most) {
        int a = start;
        while (a > 0) {
            char c = source.charAt(a - 1);
            if (c == '\n' || FULL_STOPS.indexOf(c) >= 0 || (Character.isWhitespace(c) && a >= 2 && ".!?".indexOf(source.charAt(a - 2)) >= 0)) break;
            a--;
        }
        int z = end;
        while (z < source.length()) {
            char c = source.charAt(z);
            if (c == '\n') break;
            z++;
            if (FULL_STOPS.indexOf(c) >= 0) { while (z < source.length() && FULL_CLOSE.indexOf(source.charAt(z)) >= 0) z++; break; }
            if (".!?".indexOf(c) >= 0 && (z == source.length() || Character.isWhitespace(source.charAt(z)))) break;
        }
        String sentence = source.substring(a, z);
        if (worth(sentence)[0] <= most) return sentence.strip();
        // a long sentence: the run, and about as much before it as after it, up to the most
        int side = Math.max(0, (most - worth(source.substring(start, end))[0]) / 2);
        int lo = a, hi = start;   // the earliest place from which what stands before the run is worth no more than the side
        while (lo < hi) { int mid = (lo + hi) >>> 1; if (worth(source.substring(mid, start))[0] <= side) hi = mid; else lo = mid + 1; }
        int from = lo;
        lo = end; hi = z;   // the latest place to which what stands after it is worth no more than the side
        while (lo < hi) { int mid = (lo + hi + 1) >>> 1; if (worth(source.substring(end, mid))[0] <= side) lo = mid; else hi = mid - 1; }
        return source.substring(from, lo).strip();
    }

    /**
     * {@link #excerpt} for a sentence in letters of another script than the Latin one: the page's head, then the windows of the page that hold the
     * most of the sentence's pieces ({@link #excerptPieces}), a piece that stands all over the page counting for less than a rare one, best
     * first, none overlapping another, until the excerpt is past {@code chars}; in the page's order. With short pieces a piece stands in
     * hundreds of places, so the first two places each stands in (what the words of an English sentence were given until 2026-12-03) would
     * be the page's head. A sentence in Latin letters is read the same way by its own pieces ({@link #latinPieces}).
     */
    static String excerptWide(String source, String sentence, int chars) { return excerptWide(source, chars, excerptPieces(sentence), 0); }

    /**
     * The same with the pieces given; {@code floor}: a window that holds less than this share of what the best window holds is not shown
     * (0: every window that holds a piece, until the excerpt is past {@code chars}).
     */
    static String excerptWide(String source, int chars, List<String> pieces, double floor) {
        StringBuilder sb = new StringBuilder(source.substring(0, HEAD)).append("\n…\n");
        Pieces.Norm page = Pieces.Norm.of(source);
        String t = page.text();
        List<int[]> at = new ArrayList<>();   // [place in the source, piece]
        double[] weight = new double[pieces.size()];
        for (int i = 0; i < pieces.size(); i++) {
            String p = pieces.get(i);
            int n = 0;
            for (int k = t.indexOf(p); k >= 0 && n < 400; k = t.indexOf(p, k + 1)) {
                at.add(new int[]{page.source(k + (p.startsWith(" ") ? 1 : 0)), i});
                n++;
            }
            weight[i] = n == 0 ? 0 : 1.0 / (1 + Math.log(n));
        }
        if (at.isEmpty()) return sb.toString();
        at.sort(Comparator.comparingInt(x -> x[0]));
        final int WINDOW = 900;
        // every window that starts 400 before a place a piece stands after the head (the head is given whole), scored by the pieces it
        // holds, each once
        List<double[]> windows = new ArrayList<>();   // [start, score]
        int[] count = new int[pieces.size()];
        double score = 0;
        int left = 0, right = 0;
        Set<Integer> starts = new TreeSet<>();
        for (int[] x : at) if (x[0] >= HEAD) starts.add(Math.max(HEAD, x[0] - 400));
        for (int s : starts) {
            while (right < at.size() && at.get(right)[0] < s + WINDOW) { if (count[at.get(right)[1]]++ == 0) score += weight[at.get(right)[1]]; right++; }
            while (left < right && at.get(left)[0] < s) { if (--count[at.get(left)[1]] == 0) score -= weight[at.get(left)[1]]; left++; }
            windows.add(new double[]{s, score});
        }
        windows.sort((x, y) -> x[1] != y[1] ? Double.compare(y[1], x[1]) : Double.compare(x[0], y[0]));
        double least = windows.isEmpty() ? 0 : windows.get(0)[1] * floor;   // what a window must hold to be shown
        List<int[]> chosen = new ArrayList<>();   // [start, end)
        int length = sb.length();
        for (double[] w : windows) {
            if (length > chars) break;
            if (w[1] <= 0 || w[1] < least) continue;
            // the window widened to the whole sentences the first and the last of its pieces stand in (up to 300 characters on either
            // side), so a sentence that ends with them is not cut off at its edge
            int c = (int) w[0], lo = 0, hi = at.size();
            while (lo < hi) { int mid = (lo + hi) >>> 1; if (at.get(mid)[0] < c) lo = mid + 1; else hi = mid; }
            int first = -1, last = -1;
            for (int k = lo; k < at.size() && at.get(k)[0] < c + WINDOW; k++) if (weight[at.get(k)[1]] > 0) { if (first < 0) first = at.get(k)[0]; last = at.get(k)[0]; }
            int s = first < 0 ? c : Math.min(c, sentenceStart(source, first, HEAD)), e = Math.max(Math.min(source.length(), c + WINDOW), last < 0 ? 0 : sentenceEnd(source, last));
            if (chosen.stream().anyMatch(o -> s < o[1] && o[0] < e)) continue;
            chosen.add(new int[]{s, e});
            length += e - s + 3;
        }
        chosen.sort(Comparator.comparingInt(x -> x[0]));
        for (int[] w : chosen) sb.append(source, w[0], w[1]).append("\n…\n");
        return sb.toString();
    }

    /**
     * Whether {@code quote} stands in {@code source} word for word: every word of it, in its order, case and punctuation aside ({@link #norm}),
     * at least three words. A passage a model copied is given to a caller only when this holds.
     */
    public static boolean wordForWord(String quote, String source) {
        if (quote == null || source == null || quote.isBlank()) return false;
        if (Pieces.anyUnspaced(quote)) {   // a stretch with no spaces stands in the page as it is, piece after piece
            String q = Pieces.flat(Entities.decode(quote));
            return worth(quote)[0] >= 3 && Pieces.flat(Entities.decode(source)).contains(q);
        }
        String q = norm(quote);
        return q.split(" ").length >= 3 && norm(source).contains(q);
    }

    /** The sentences of a text a check reads, stripped: no heading, nothing under a heading of sources, references, or the meta-process checked-by section, no reference line. */
    static List<String> statements(String text) {
        List<String> out = new ArrayList<>();
        boolean inSources = false;
        for (String raw : sentences(text)) {
            String sentence = raw.strip();
            if (sentence.startsWith("#")) { inSources = sentence.toLowerCase(Locale.ROOT).matches("#+\\s*(sources|references|bibliography|further reading|how each point was checked)\\b.*"); continue; }
            if (inSources) continue;
            if (sentence.matches("^\\[\\d{1,3}\\]\\s*\\S*://.*") || sentence.matches("^(\\[\\d{1,3}\\]\\s*[^|]*\\|\\s*)+.*")) continue;   // a reference line, or a "[1] url | [2] url" list
            out.add(sentence);
        }
        return out;
    }

    /**
     * One clause a citation closes: where it starts in its sentence (the joint before it included), where a mark after it goes, the claim it
     * makes (an attribution taken off it: {@link #said}), and the sources it cites, which are alternatives.
     */
    record Clause(int start, int markAt, String claim, List<Ref> refs) { }

    /** A sentence's clauses, in order; {@code mapped} false when none of its markers names a source of the references. */
    record Split(List<Clause> clauses, boolean mapped) { }

    /**
     * The clauses of one sentence, the unit every check of cited claims reads (the report check, a caller's draft): every marker that names a
     * source closes a clause, and the others are asides. Markers stacked with nothing between them ("[11][8]") are alternatives for the one
     * clause before them. The source named in an attribution ("A single page (coastal-facts.org) claims …") closes no clause there. A clause
     * that is only a framing, with nothing after the attribution to check, is not among them. As the report check reads it.
     */
    static Split split(String sentence, List<Ref> refs) { return split(sentence, refs, false); }

    /**
     * The same; {@code links}: a markdown link is read as a draft check reads it ({@link #markers(String, boolean)}), and a link inside a
     * sentence closes no clause where it stands: its page is an alternative for the clause after it. The report check passes false.
     */
    static Split split(String sentence, List<Ref> refs, boolean links) {
        List<Marker> ms = markers(sentence, links);
        Set<Integer> linked = links ? linkStarts(sentence) : Set.of();
        List<Ref> pending = new ArrayList<>();   // the pages of links inside the sentence, for the clause that follows them
        // every marker that names a source closes a clause; the others are asides. Markers stacked with nothing between them ("[11][8]") are
        // alternatives for the one clause before them: the clause holds when any of them holds it (a sentence with two stacked sources was
        // read whole against the second alone, which lacked the numbers, and marked; the writer then dropped a true sentence, 2026-10-13)
        List<int[]> spans = new ArrayList<>();   // [start of the clause, end of its last marker]
        List<List<Ref>> mapped = new ArrayList<>();
        int clauseStart = 0;
        for (int k = 0; k < ms.size(); k++) {
            Marker mk = ms.get(k);
            Ref ref = map(mk.inner(), refs);
            if (ref == null) continue;
            if (mk.end() <= clauseStart) continue;   // a marker inside one already taken, as in "(Field 1866 [3])": the outer one closed that clause; cutting from 143 to 103 lost a finished run (2026-09-17)
            int end = mk.end();
            if (linked.contains(mk.start()) && withoutCitations(sentence.substring(mk.end()), refs).matches("(?s).*[\\p{L}\\p{N}].*")) {
                // a markdown link inside a sentence names what the sentence is about, not where its claim ends: its page is an alternative
                // for the clause the next citation closes, or the one that runs to the sentence's end
                if (!pending.contains(ref)) pending.add(ref);
                continue;
            }
            if (sentence.charAt(mk.start()) == '(' && namesTheSpeaker(sentence, clauseStart, mk)) {
                // the source named in an attribution ("A single page (coastal-facts.org) claims …", "According to the museum (…), …"): what
                // follows is what it says, so it closes no clause there; the citation after it does, or the sentence's end (round G)
                boolean later = false;
                for (int q = k + 1; q < ms.size() && !later; q++) later = ms.get(q).start() >= mk.end() && map(ms.get(q).inner(), refs) != null;
                if (later) continue;
                end = sentence.length();
            }
            // the numbers written after the full stop of a sentence that cites before it ("… 1968 [1]. [2]") are other pages for its last claim,
            // as stacked ones are (withItsMarks)
            String gap = spans.isEmpty() ? "" : sentence.substring(spans.get(spans.size() - 1)[1], mk.start());
            boolean stacked = !spans.isEmpty() && (gap.isBlank() || gap.matches("\\.[ \\t]+") && ONLY_MARKS.matcher(sentence.substring(mk.start())).matches());
            if (stacked) { spans.get(spans.size() - 1)[1] = end; mapped.get(mapped.size() - 1).add(ref); }
            else { spans.add(new int[]{clauseStart, end}); mapped.add(new ArrayList<>(List.of(ref))); }
            for (Ref r : pending) if (!mapped.get(mapped.size() - 1).contains(r)) mapped.get(mapped.size() - 1).add(r);
            pending.clear();
            clauseStart = end;
        }
        if (!pending.isEmpty()) { spans.add(new int[]{clauseStart, sentence.length()}); mapped.add(new ArrayList<>(pending)); }
        if (mapped.isEmpty()) return new Split(List.of(), false);
        List<Clause> out = new ArrayList<>();
        for (int i = 0; i < mapped.size(); i++) {
            List<Ref> alts = mapped.get(i);
            int[] span = spans.get(i);
            String clause = sentence.substring(span[0], span[1]).replaceFirst("^[\\s;:,—–-]+", "").strip();   // the clause, not the joint before it
            if (clause.length() < 25 && mapped.size() > 1) clause = sentence.substring(0, span[1]).strip();   // a short clause reads with what leads to it
            // an attributed clause is judged by whether its source says what follows the attribution: the writer's framing ("A single page
            // (coastal-facts.org) claims", "three sources agree") is no claim the source makes about itself (round G, a 27B report of
            // 2026-11-19: four of five marks fell inside such framings). A framing with nothing after it to check is not judged.
            String said = said(clause, refs);
            if (said == null || !saysSomething(said, refs)) continue;   // a link or a number alone: the citation of a line, no claim of its own
            int markAt = span[1] < sentence.length() && span[1] == sentence.length() - 1 && (".!?".indexOf(sentence.charAt(span[1])) >= 0 || FULL_STOPS.indexOf(sentence.charAt(span[1])) >= 0) ? span[1] + 1 : span[1];   // the marker follows the citation; a citation that closes the sentence keeps its full stop first
            out.add(new Clause(span[0], markAt, said, alts));
        }
        return new Split(out, true);
    }

    /** The words that attribute what follows to a source: "X says", "X claims that", "three sources agree", "the page records". */
    static final String ATTRIBUTING = "(?:says?|said|claims?|claimed|states?|stated|reports?|reported|argues?|argued|writes?|wrote|asserts?|asserted|notes?|noted"
            + "|records?|recorded|agrees?|agreed|attributes?|attributed|contradicts?|contradicted|disputes?|disputed|confirms?|confirmed|describes?|described"
            + "|gives?|gave|dates?|dated|lists?|listed|shows?|showed|suggests?|suggested|mentions?|mentioned|adds?|added|puts?|places?|placed|credits?|credited"
            + "|blames?|blamed|cites?|cited|quotes?|quoted|maintains?|maintained|holds?|held|insists?|insisted|recounts?|recounted|documents?|documented"
            + "|explains?|explained|estimates?|estimated|counts?|counted|calls?|called|names?|named|identifies|identified|concludes?|concluded|finds?|found"
            + "|contends?|contended|alleges?|alleged|denies|denied|tells?|told|accounts?\\s+for|traces?|traced)";
    private static final String ADVERBS = "(?:(?:also|all|both|each|explicitly|independently|likewise|similarly|instead|only|still|consistently|further|itself|themselves|plainly|clearly)\\s+){0,2}";
    private static final Pattern AFTER_NAME = Pattern.compile("(?i)^\\s*" + ADVERBS + ATTRIBUTING + "\\b");
    private static final Pattern ACCORDING = Pattern.compile("(?i)^[\\s;:,—–-]*(?:according\\s+to|as\\s+(?:reported|stated|noted|recorded|described)\\s+(?:by|in)|per)\\b");

    /**
     * Whether the parenthetical {@code mk} names the source of an attribution rather than closing a clause it cites: a verb of saying
     * right after it ("(coastal-facts.org) claims", "(…) agree", "(…) contradict it by …"), or an "according to" before it with a comma
     * after it ("According to the museum (port-aldwin-museum.org), …").
     */
    static boolean namesTheSpeaker(String sentence, int clauseStart, Marker mk) {
        String after = sentence.substring(mk.end());
        if (AFTER_NAME.matcher(after).find()) return true;
        return ACCORDING.matcher(sentence.substring(clauseStart, mk.start())).find() && after.matches("(?s)^\\s*,.*");
    }

    /** A subject that names a source: a parenthetical, a word for a source, or words that map to a reference. */
    private static final Pattern SOURCE_WORD = Pattern.compile("(?i)\\b(?:sources?|pages?|sites?|websites?|articles?|papers?|reports?|study|studies|authors?|records?|archives?|documents?"
            + "|entry|entries|notes|books?|transcripts?|videos?|posts?|threads?|museum|society|heritage|histor(?:y|ies)|accounts?|registers?|census|newspapers?|letters?)\\b");
    private static final Pattern SUBJECT_THEN_VERB = Pattern.compile("(?i)^((?:\\([^()]{1,200}\\)\\s*|[^\\s()]+\\s+){1,12}?)" + ADVERBS + ATTRIBUTING + "\\b(?:\\s+that\\b|\\s*:)?\\s*");

    /**
     * What an attributed clause says its source says: the clause without its attribution ("According to X, …", "X claims (that) …",
     * "X (y.org) agree …" when X names a source). The clause itself when it attributes nothing; null when nothing checkable follows the
     * attribution (fewer than four words: "three sources agree on this account [1][3][4]").
     */
    static String said(String clause, List<Ref> refs) {
        String c = clause.strip(), rest = null;
        Matcher acc = Pattern.compile("(?i)^(?:according\\s+to|as\\s+(?:reported|stated|noted|recorded|described)\\s+(?:by|in)|per)\\s+[^,]{1,200}?,\\s*").matcher(c);
        if (acc.find()) rest = c.substring(acc.end());
        else {
            // the attribution after its claim ("…, as the museum's page records [3]."): the claim is what stands before it, and the citations
            // that close the clause stay with it. Read as a subject and its verb, the whole claim was taken for the subject and the judge was
            // asked about the bare citation (seen in a stand-in run, 2026-12-01)
            Matcher tail = CLAIM_THEN_ATTRIBUTION.matcher(c);
            if (tail.find() && namesASource(tail.group(2), refs)) {
                String claim = tail.group(1).strip(), cites = tail.group(3).strip();
                return checkable(claim, refs) ? (cites.isEmpty() ? claim : claim + " " + cites) : null;
            }
            Matcher sv = SUBJECT_THEN_VERB.matcher(c);
            if (sv.find() && namesASource(sv.group(1), refs)) rest = c.substring(sv.end());
        }
        if (rest == null) return c;
        return checkable(rest, refs) ? rest : null;
    }

    /** An attribution that follows its claim: the claim, "as", up to eight words that name the source, the verb, then nothing but citations. */
    private static final Pattern CLAIM_THEN_ATTRIBUTION = Pattern.compile("(?is)^(.+?)(?:[,;—–]|\\s-)\\s*as\\s+((?:\\([^()]{1,200}\\)\\s*|[^\\s()]+\\s+){1,8}?)" + ADVERBS + ATTRIBUTING
            + "\\b((?:\\s|[.,;:!?]|\\([^()]{1,300}\\)|\\[[^\\]]{1,40}\\])*)$");

    /** Whether the words before an attributing verb name a source: a parenthetical, a word for a source, or words that map to a reference. */
    private static boolean namesASource(String subject, List<Ref> refs) {
        return subject.contains("(") || SOURCE_WORD.matcher(subject).find() || map(subject, refs) != null;
    }

    /**
     * Whether a clause says something a page could hold: words of its own once its citations (a number in brackets, a parenthetical that names
     * a source or holds an address, a link's address), a list's mark and its punctuation are taken away. A link's words are the clause's own
     * when they say something themselves, four words or more as {@link #checkable} counts ("[The bridge opened in 1883](…)"); a link named for
     * its page ("[Lantern Search](…)", "[page](…)") shows where the line's claim is read and claims nothing, and a number in brackets alone
     * ("[56]", put after the full stop of the sentence it cites) says nothing. Such a clause is not checked, counted or marked, and costs no
     * call (2026-12-03: a report's judge was asked fifteen times whether a page supports a line that was only its link,
     * "[Lantern Search](https://lantern.example/products/search)"). A link's words of four words or more are named for its page too when they
     * are its title ({@link #namedForItsPage}): until 2026-12-04 the judge was asked whether a page supports its own name ("[Lantern Deep
     * Research Agent](https://blog.lantern.example/…)", three such lines of product pages in five kept reports).
     */
    static boolean saysSomething(String clause, List<Ref> refs) {
        Matcher l = MDLINK.matcher(clause);
        while (l.find()) if (checkable(l.group(1), refs) && !namedForItsPage(l.group(1), l.group(2), refs)) return true;
        String rest = withoutCitations(MDLINK.matcher(clause).replaceAll(" "), refs).replaceFirst("^(?:[-*•]|\\d{1,2}[.)])(?:\\s+|$)", "");
        return rest.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    /** The parts of an address's host that name no site: the ones every address has, and a site's sections. */
    private static final Set<String> HOST_PARTS = Set.of("www", "com", "org", "net", "edu", "gov", "int", "mil", "info", "biz", "app", "dev", "blog", "docs", "wiki", "web", "site", "html", "api");
    /** The short words a name or a title writes in small letters ("Bridge of the Year"), and the "s" of a possessive. */
    private static final Set<String> JOINING = Set.of("a", "an", "the", "of", "on", "in", "for", "to", "and", "or", "at", "by", "vs", "with", "from", "s");
    /** Words that call a link a page: up to three words, a word for a page, then nothing or what it is on ("The museum's page on the opening of the bridge"). */
    private static final Pattern CALLS_IT_A_PAGE = Pattern.compile("(?i)^(?:\\S+\\s+){0,3}?(?:web\\s?page|page|web\\s?site|homepage|home\\s+page|article|documentation|docs)(?:\\s+(?:on|about|for|of|from|at|covering|describing)\\b.*)?$");

    /**
     * Whether a link's words name the page it links to rather than say something: they call it a page ("The museum's page on the opening of
     * the bridge", "Encyclopedia article on the Brooklyn Bridge"); they are the cited page's title as the references give it, or its
     * beginning ("The Kestrel Sound Ferry, 1911-1968"); or they spell the name of its site, a part of its address's host ("Lantern" for
     * blog.lantern.example, "Oar.example" for oar.example, "Port Aldwin Museum" for port-aldwin-museum.org), with nothing beside it but words
     * written as a name writes them ("Lantern Deep Research Agent", "Port Aldwin Museum Ferry Collection"). Words that name the site and say
     * something of it in small letters ("Lantern released its first search engine in 1998") are a statement, and so is every link's words
     * this cannot tell: a link whose words are a sentence stays checked.
     */
    static boolean namedForItsPage(String name, String address, List<Ref> refs) {
        String plain = name.replaceAll("[*_`]+", " ").replaceAll("\\s+", " ").strip();
        if (CALLS_IT_A_PAGE.matcher(plain).matches()) return true;
        List<String> words = new ArrayList<>();
        for (String w : plain.split("[^\\p{L}\\p{N}]+")) if (!w.isEmpty()) words.add(w);
        if (words.isEmpty()) return false;
        String said = String.join(" ", words).toLowerCase(Locale.ROOT);
        Ref ref = map(address, refs);
        if (ref != null && !ref.title().isBlank()) {
            String title = String.join(" ", ref.title().toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")).strip();
            if (title.equals(said) || title.startsWith(said + " ")) return true;
        }
        String host = hostOf(address);
        if (host == null) return false;
        boolean[] spelt = new boolean[words.size()];
        boolean site = false;
        for (String label : host.split("\\.")) {
            String part = label.replace("-", "");
            if (part.isEmpty()) continue;
            for (int i = 0; i < words.size(); i++) {
                StringBuilder run = new StringBuilder();
                for (int j = i; j < words.size() && run.length() < part.length(); j++) {
                    run.append(words.get(j).toLowerCase(Locale.ROOT));
                    if (!run.toString().equals(part)) continue;
                    for (int k = i; k <= j; k++) spelt[k] = true;
                    if (part.length() >= 3 && !HOST_PARTS.contains(part)) site = true;
                }
            }
        }
        if (!site) return false;
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            if (!spelt[i] && !Character.isUpperCase(w.codePointAt(0)) && !Character.isDigit(w.codePointAt(0)) && !JOINING.contains(w)) return false;
        }
        return true;
    }

    /** Whether there is something to check in {@code text}: four words or more that are not its citations (a bare address is no claim). */
    private static boolean checkable(String text, List<Ref> refs) {
        if (Pieces.anyUnspaced(text)) return worth(withoutCitations(text, refs))[0] >= 4;
        String words = withoutCitations(text, refs).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return !words.isEmpty() && words.split(" ").length >= 4;
    }

    /** What the check says where the model declined to check a sentence. */
    private static String declinedHere(String clause) {
        return "the model declined to check the citation of this sentence (see Declined); it and the sentences after it are unchecked: " + Acquisitions.compress(clause, 100);
    }

    /** The passage of the source that supports the sentence, verbatim, or "" when the judge finds none. Checked against the source by the caller. */
    static String supportingQuote(Researcher.Drive judge, String sentence, String source) {
        try {
            ArrayNode msgs = M.createArrayNode();
            msgs.addObject().put("role", "user").put("content",
                    "A report sentence cites the SOURCE below. If the source states or implies the sentence, copy the ONE passage (up to 40 words) "
                    + "that shows it, exactly as written. If nothing in the source does, answer none.\n\nSENTENCE:\n" + sentence
                    + "\n\nSOURCE (excerpt):\n" + Fence.wrap("SOURCE TEXT", source) + "\n" + Fence.rule("SOURCE TEXT")
                    + "\n\nAnswer with JSON only: {\"quote\": \"<the passage, or none>\"}");
            String raw;
            try (var step = Declines.step("copy the passage of a source that supports a sentence of a report, as JSON"); var named = Checkpoint.asking("cite-passage")) { raw = judge.classify(msgs, 160); }
            int a = raw.indexOf('{'), b = raw.lastIndexOf('}');
            if (a < 0 || b <= a) return "";
            String q = M.readTree(raw.substring(a, b + 1)).path("quote").asText("").strip();
            return q.equalsIgnoreCase("none") || q.length() < 12 ? "" : q;
        } catch (Declined d) { throw d; }   // the model declined to check: said in the report, never read as "no passage"
        catch (Exception e) { return ""; }
    }

    static String judge(Researcher.Drive judge, String sentence, String source) {
        try {
            ArrayNode msgs = M.createArrayNode();
            msgs.addObject().put("role", "user").put("content",
                    "A report sentence cites the SOURCE below. Does the source support the sentence as written?\n\nSENTENCE:\n" + sentence
                    + "\n\nSOURCE (excerpt):\n" + Fence.wrap("SOURCE TEXT", source) + "\n" + Fence.rule("SOURCE TEXT")
                    + "\n\nAnswer with JSON only: {\"verdict\": \"supported|unsupported|cannot-tell\"}. supported = the source states or "
                    + "clearly implies it; unsupported = the source contradicts it or says something materially different; "
                    + "cannot-tell = the excerpt does not cover it.");
            String raw;
            try (var step = Declines.step("say whether a source supports a sentence of a report, as JSON"); var named = Checkpoint.asking("cite-support")) { raw = judge.classify(msgs, 60); }
            int a = raw.indexOf('{'), b = raw.lastIndexOf('}');
            if (a < 0 || b <= a) return verdictInProse(raw);
            JsonNode j = M.readTree(raw.substring(a, b + 1));
            String v = j.path("verdict").asText("cannot-tell").toLowerCase(Locale.ROOT).strip();
            return v.equals("supported") || v.equals("unsupported") ? v : "cannot-tell";
        } catch (Declined d) {
            throw d;   // the model declined to check: said in the report, never read as cannot-tell
        } catch (Exception e) {
            return "cannot-tell";
        }
    }

    /** The part of a long source most likely to bear on the sentence: windows around its rarest words, capped. */
    /** A judge that explained instead of answering in JSON: its last verdict word counts, when it gave one; "cannot-tell" when it did not. */
    static String verdictInProse(String raw) {
        Matcher m = Pattern.compile("\\b(unsupported|not supported|supported|cannot[- ]tell)\\b", Pattern.CASE_INSENSITIVE).matcher(raw == null ? "" : raw);
        String last = null;
        while (m.find()) last = m.group(1).toLowerCase(Locale.ROOT);
        if (last == null) return "cannot-tell";
        return last.equals("supported") ? "supported" : last.startsWith("cannot") ? "cannot-tell" : "unsupported";
    }

    static String excerpt(String source, String sentence) { return excerpt(source, sentence, EXCERPT_CHARS); }

    /**
     * The part of a long source shown for {@code sentence} (the judge's excerpt, a quick answer's passages, a draft check's), at most about
     * {@code chars}: the source whole when it is no longer; else its head and the windows that hold the most of the sentence's pieces, a
     * piece that stands all over the page counting for less than a rare one ({@link #excerptWide}). A sentence in Latin letters is read by
     * its own pieces ({@link #latinPieces}), and only the windows that hold at least half of what the best one holds are shown
     * ({@link #LATIN_FLOOR}). Until 2026-12-03 such a sentence was read by its words of five letters or more, each at the first two places
     * it stands: "When did the Brooklyn Bridge open?" was "brooklyn" and "bridge", whose first places on an encyclopedia's page are its
     * title, its menus and its infobox, and the lead that says "Opened on May 24, 1883" was never shown, so the quick answer said the
     * sources do not give the date. What counts as said (the passage rules) is not touched: this is what is shown.
     */
    static String excerpt(String source, String sentence, int chars) {
        if (source.length() <= chars) return source;
        if (Pieces.otherScript(sentence)) return excerptWide(source, sentence, chars);   // letters of another script than the Latin one: by pieces
        return excerptWide(source, chars, latinPieces(sentence), LATIN_FLOOR);
    }

    /** Of a Latin-script sentence's windows, the share of the best one's weight a window must hold to be shown. */
    static final double LATIN_FLOOR = 0.5;

    /**
     * The pieces of a sentence in Latin letters, as each stands in a folded page ({@link Pieces.Norm}, small letters, no diacritics): every
     * number, and every word of three letters or more that is no function word ({@link #LATIN_FUNCTION}), each looked for at a word's
     * start by its stem ({@link #latinStem}), so that "open" finds "opened" and "opening", and "bridges" finds "bridge". A short word that
     * says something ("open", "born", "tall", "span", "cost") is a piece; "when", "did", "the" and the like are not, in English and in the
     * other languages written in these letters. A word of one or two letters is never a piece. How much each piece weighs is the page's to
     * say: a piece that stands everywhere counts for little.
     */
    static List<String> latinPieces(String sentence) {
        List<String> out = new ArrayList<>();
        for (Pieces.Piece p : Pieces.of(Pieces.flat(Entities.decode(sentence == null ? "" : sentence)))) {
            String w = p.text(), key = null;
            if (p.kind() == Pieces.Kind.NUMBER) key = " " + w;
            else if (p.kind() == Pieces.Kind.WORD && w.codePointCount(0, w.length()) >= 3 && !LATIN_FUNCTION.contains(w)) key = " " + latinStem(w);
            if (key != null && !out.contains(key)) out.add(key);
        }
        return out;
    }

    /**
     * A word's stem for {@link #latinPieces}: an English ending taken off ("-ing" of a word of six letters or more, "-ed" of five or more,
     * a plural "-s" of five or more), then, as for the other spaced scripts, the last letter of a stem of five or six letters and the last two
     * of seven or more, so that the endings of French, German, Spanish, Portuguese and Italian words are passed over too.
     */
    static String latinStem(String w) {
        String s = w;
        if (s.endsWith("ing") && s.length() >= 6) s = s.substring(0, s.length() - 3);
        else if (s.endsWith("ed") && s.length() >= 5) s = s.substring(0, s.length() - 2);
        else if (s.endsWith("s") && !s.endsWith("ss") && s.length() >= 5) s = s.substring(0, s.length() - 1);
        int n = s.length();
        return n >= 7 ? s.substring(0, n - 2) : n >= 5 ? s.substring(0, n - 1) : s;
    }

    /**
     * The words of three letters or more that say nothing by themselves, in the languages written in Latin letters the library reads, folded:
     * articles, pronouns, the question words, the auxiliary verbs, prepositions and conjunctions. A word that is one of these in one language
     * and says something in another ("war", "die", "come", "era", "son", "hat") is not among them.
     */
    static final Set<String> LATIN_FUNCTION;
    static {
        Set<String> f = new HashSet<>(FUNCTION_WORDS);
        f.addAll(List.of(
                // English
                "the", "and", "for", "are", "was", "not", "but", "nor", "can", "could", "has", "had", "having", "his", "her", "hers", "its", "our", "ours",
                "you", "your", "yours", "who", "whom", "whose", "how", "why", "did", "doing", "done", "upon", "than", "may", "might", "must", "many", "much",
                "any", "all", "own", "same", "out", "off", "too", "via", "per", "yes", "get", "got", "let", "one", "ever", "even", "still", "yet", "whether",
                "because", "though", "although", "since", "until", "among", "against", "within", "without", "across", "along", "around", "behind", "beyond",
                // German
                "der", "das", "des", "und", "oder", "ist", "sind", "waren", "wird", "wurde", "wurden", "haben", "hatte", "ein", "eine", "einer", "eines", "einem",
                "einen", "von", "fur", "auf", "aus", "bei", "nach", "wie", "was", "wer", "wann", "warum", "welche", "welcher", "welches", "nicht", "auch", "noch",
                "sich", "dass", "als", "zum", "zur", "uber", "unter", "vor", "durch", "ohne", "gegen", "seit", "sein", "seine", "ihr", "ihre",
                // French
                "les", "une", "est", "sont", "etait", "ete", "qui", "que", "quoi", "quand", "comment", "pourquoi", "dans", "pour", "sur", "avec", "sans", "pas",
                "plus", "aux", "elle", "ils", "elles", "cette", "ces", "ses", "leur", "leurs", "mais", "donc", "car", "entre", "depuis", "avant", "apres",
                // Spanish
                "los", "las", "del", "una", "uno", "unos", "unas", "cuando", "como", "donde", "por", "para", "fue", "fueron", "esta", "este", "esto",
                "estos", "estas", "sus", "mas", "pero", "quien", "cual", "desde", "hasta", "sobre",
                // Portuguese
                "dos", "das", "uma", "onde", "com", "sem", "foi", "foram", "sao", "isso", "isto", "seu", "sua", "seus", "suas", "quem", "qual", "ate",
                // Italian
                "gli", "della", "delle", "dei", "degli", "dello", "che", "dove", "senza", "erano", "sono", "questo", "questa", "questi", "queste", "suo", "suoi",
                "sue", "piu", "non", "anche", "tra", "fra", "dalla", "nel", "nella", "sul", "sulla", "alla", "allo"));
        LATIN_FUNCTION = Set.copyOf(f);
    }
}
