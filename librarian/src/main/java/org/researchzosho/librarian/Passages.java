package org.researchzosho.librarian;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The passages of a text that hold a search's words, each with the section it is in (0.8.5). A report is one long text, and the search
 * finds the report as a whole: what a person asking "what did my reports say about X" needs is the paragraph that says it, and the heading
 * it sits under, so that the report can be opened at that section. The words are cut as the search index cuts them ({@link CJKAnalyzer}:
 * Latin words as they are, lower case, and Chinese, Japanese and Korean in pairs of characters), so a passage is found by the same words
 * the search found the report by. A paragraph scores by the words of the search it holds, a word rare in the text counting more than one on
 * every line, and by how many of the words it holds; the section that repeats the question, and the lists of sources and searches, are
 * the last place a passage is taken from.
 */
final class Passages {
    private Passages() { }

    /** One passage: the heading of its section ("" before the first heading), its words, how well it matched, where it begins. */
    record Passage(String section, String text, double score, int at) { }

    /** The longest passage given; a longer paragraph is cut to a window around its first matching word. */
    static final int MAX_CHARS = 480;

    /** The sections whose words are the question asked, never a passage of the answer. */
    private static final Set<String> QUESTION = Set.of("question");

    /** The sections that list where the run looked: a passage is taken from them only when nothing else holds the words. */
    private static final List<String> LISTS = List.of("sources", "references", "sources cited", "web search", "languages of the sources", "source requests", "cite-check", "coverage check", "archived copies");

    /**
     * The sections the run adds around the write-up: what its workers and its sources said, how it checked itself. A passage there counts
     * at {@link #AROUND} of the same passage in the write-up's own sections, so the report's own words come first.
     */
    private static final List<String> RUN_ADDS = List.of("evidence", "worker findings", "found and not in the answer above", "how each point was checked", "revision after the checks", "answer (as submitted");
    static final double AROUND = 0.6;

    private static final Analyzer ANALYZER = new CJKAnalyzer();

    /** The search's words, cut as the index cuts them, each once, in order. */
    static List<String> terms(String words) {
        Set<String> out = new LinkedHashSet<>();
        if (words == null || words.isBlank()) return new ArrayList<>(out);
        try (TokenStream ts = ANALYZER.tokenStream("text", words)) {
            CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) out.add(term.toString());
            ts.end();
        } catch (IOException impossible) { /* a string in memory */ }
        return new ArrayList<>(out);
    }

    /** How often each word occurs in a text, cut as the index cuts it. */
    static Map<String, Integer> counts(String text) {
        Map<String, Integer> out = new HashMap<>();
        if (text == null || text.isBlank()) return out;
        try (TokenStream ts = ANALYZER.tokenStream("text", text)) {
            CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) out.merge(term.toString(), 1, Integer::sum);
            ts.end();
        } catch (IOException impossible) { /* a string in memory */ }
        return out;
    }

    /** The share of the search's words a text holds, 0 to 1. */
    static double share(String text, List<String> terms) {
        if (terms.isEmpty()) return 0;
        Map<String, Integer> c = counts(text);
        int have = 0;
        for (String t : terms) if (c.containsKey(t)) have++;
        return have / (double) terms.size();
    }

    /** The passages of {@code body} that hold the words, best first, at most {@code max}. */
    static List<Passage> best(String body, String words, int max) {
        List<Passage> all = all(body, terms(words));
        all.sort(Comparator.comparingDouble(Passage::score).reversed().thenComparingInt(Passage::at));
        return all.size() > max ? new ArrayList<>(all.subList(0, max)) : all;
    }

    /** The same, with the words already cut as the index cuts them. */
    static List<Passage> bestOf(String body, List<String> terms, int max) {
        List<Passage> all = all(body, terms);
        all.sort(Comparator.comparingDouble(Passage::score).reversed().thenComparingInt(Passage::at));
        return all.size() > max ? new ArrayList<>(all.subList(0, max)) : all;
    }

    /** The passages of {@code body} that hold the words, in the order of the text, at most {@code max}: what a find inside one report shows. */
    static List<Passage> inOrder(String body, String words, int max) {
        List<Passage> all = all(body, terms(words));
        if (all.size() > max) {   // the best of them, then back in the order of the text
            all.sort(Comparator.comparingDouble(Passage::score).reversed().thenComparingInt(Passage::at));
            all = new ArrayList<>(all.subList(0, max));
        }
        all.sort(Comparator.comparingInt(Passage::at));
        return all;
    }

    /** Every paragraph that holds at least one of the words, scored. */
    private static List<Passage> all(String body, List<String> terms) {
        List<Passage> out = new ArrayList<>();
        if (body == null || body.isBlank() || terms.isEmpty()) return out;
        List<String[]> paragraphs = new ArrayList<>();   // {section, text, offset}
        int pos = 0;
        for (String part : body.split("(?m)^(?=## )")) {
            String heading = "", rest = part;
            if (part.startsWith("## ")) {
                int nl = part.indexOf('\n');
                heading = (nl < 0 ? part : part.substring(0, nl)).substring(3).strip();
                rest = nl < 0 ? "" : part.substring(nl + 1);
            }
            int base = pos + (part.length() - rest.length());
            int from = 0;
            for (String para : rest.split("\\n\\s*\\n")) {
                int at = rest.indexOf(para, from);
                if (at < 0) at = from;
                from = at + para.length();
                if (para.isBlank()) continue;
                // a table or a list is many lines in one block: each line is a passage of its own, as it is read
                String[] lines = para.split("\\n");
                boolean rows = lines.length > 2 && Arrays.stream(lines).filter(l -> l.strip().startsWith("|") || l.strip().matches("^([-*+]|\\d+[.)]) .*")).count() * 2 > lines.length;
                if (!rows) { paragraphs.add(new String[]{heading, para.strip(), Integer.toString(base + at)}); continue; }
                int lf = 0;
                for (String line : lines) {
                    int la = para.indexOf(line, lf); if (la < 0) la = lf; lf = la + line.length();
                    if (!line.isBlank() && !line.strip().matches("^\\|?[\\s|:-]+\\|?$")) paragraphs.add(new String[]{heading, line.strip(), Integer.toString(base + at + la)});   // not the row of dashes under a table's head
                }
            }
            pos += part.length();
        }
        if (paragraphs.isEmpty()) return out;
        List<Map<String, Integer>> tfs = new ArrayList<>();
        Map<String, Integer> df = new HashMap<>();
        for (String[] p : paragraphs) {
            Map<String, Integer> c = counts(p[1]);
            tfs.add(c);
            for (String t : terms) if (c.containsKey(t)) df.merge(t, 1, Integer::sum);
        }
        int n = paragraphs.size();
        double avg = 0; for (String[] p : paragraphs) avg += p[1].length(); avg = Math.max(1, avg / n);
        boolean beyondLists = false;
        List<Passage> fromLists = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String[] p = paragraphs.get(i);
            String h = p[0].toLowerCase(Locale.ROOT);
            if (QUESTION.contains(h)) continue;
            Map<String, Integer> c = tfs.get(i);
            double s = 0; int have = 0;
            for (String t : terms) {
                Integer tf = c.get(t);
                if (tf == null) continue;
                have++;
                double norm = 1.2 * (0.25 + 0.75 * p[1].length() / avg);   // a word's count weighed against the passage's length, as the index weighs it (BM25, k1 1.2, b 0.75)
                s += Math.log(1.0 + n / (double) df.get(t)) * tf * 2.2 / (tf + norm);
            }
            if (have == 0) continue;
            s *= have / (double) terms.size();
            if (addedByTheRun(h)) s *= AROUND;
            Passage passage = new Passage(p[0], window(p[1], terms), s, Integer.parseInt(p[2]));
            if (isList(h)) fromLists.add(passage);
            else { out.add(passage); beyondLists = true; }
        }
        if (!beyondLists) out.addAll(fromLists);
        return out;
    }

    /** Whether a heading (lower case) is one of the lists of where the run looked. */
    static boolean isList(String heading) {
        for (String l : LISTS) if (heading.equals(l) || heading.startsWith(l + " ") || heading.startsWith(l + " (")) return true;
        return false;
    }

    /** Whether a heading (lower case) is one of the sections the run adds around the write-up ({@link #RUN_ADDS}). */
    static boolean addedByTheRun(String heading) {
        for (String a : RUN_ADDS) if (heading.equals(a) || heading.startsWith(a + " ") || heading.startsWith(a + " (") || a.endsWith("(") && heading.startsWith(a)) return true;
        return false;
    }

    /** A paragraph as given: whole when short, else a window around its first matching word, cut at spaces, marked where it is cut. */
    static String window(String para, List<String> terms) {
        String flat = para.replaceAll("\\s*\\n\\s*", " ").strip();
        if (flat.length() <= MAX_CHARS) return flat;
        String low = flat.toLowerCase(Locale.ROOT);
        int first = -1;
        for (String t : terms) { int i = low.indexOf(t); if (i >= 0 && (first < 0 || i < first)) first = i; }
        if (first < 0) first = 0;
        int start = Math.max(0, first - MAX_CHARS / 3);
        int end = Math.min(flat.length(), start + MAX_CHARS);
        start = Math.max(0, end - MAX_CHARS);
        if (start > 0) { int sp = flat.indexOf(' ', start); if (sp > 0 && sp < first) start = sp + 1; }
        if (end < flat.length()) { int sp = flat.lastIndexOf(' ', end); if (sp > start + MAX_CHARS / 2) end = sp; }
        return (start > 0 ? "… " : "") + flat.substring(start, end).strip() + (end < flat.length() ? " …" : "");
    }
}
