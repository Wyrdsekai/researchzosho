package org.researchzosho.librarian;

import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.util.automaton.ByteRunAutomaton;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What one query may ask of the index. Lucene refuses a query that holds more clauses than {@link IndexSearcher#getMaxClauseCount}
 * (1,024), counted over the whole query: every word of every field, every set of forms, every phrase. Since 0.8.5 a search asks each
 * word in the English fields and in the fields of each language the library holds, every form of it, and the words that stand near each
 * other besides, so a text of a few dozen words went past the limit and the search failed ("Query contains too many nested clauses"):
 * a claim the review compared with the shelves, a long question, a pasted paragraph. A 74-word claim asked 373 clauses of a library in
 * English alone, 878 of one that also holds German, and 3,403 of one that holds all six languages with fields of their own.
 *
 * <p>Every query the index builds from a text of any length goes through here: the search (and with it the desk, the review, the list
 * of reports), the words a report holds, the nearest word, explain. A query that fits is asked exactly as it was built, so a short
 * search finds what it found before and in the same order. One that does not fit is built again of the text's most telling words, as
 * many as fit: the phrases asked in quotes, then names and numbers, then the words fewest entries hold; each word kept is asked in every
 * form and every field, as any word is; a pair of Japanese characters with a particle in it comes after the words, and a word no entry
 * holds after every word some entry does.
 *
 * <p>The limit is not raised: no limit holds every text (a pasted page of a thousand different words asks tens of thousands of clauses
 * of a library in six languages), and each clause is one more list of entries the search walks.
 */
final class QueryBudget {
    private QueryBudget() { }

    /** A query built of some units of a text: words cut as the index cuts them, and phrases written in quotes. {@code E}: what else building it may throw, such as the query parser's ParseException. */
    interface Build<E extends Exception> { Query of(List<String> units) throws IOException, E; }

    /** How many entries hold a word, cut as the index cuts it, in any form; 0 when none does. */
    interface Held { int count(String term) throws IOException; }

    /** The most clauses one query may hold: Lucene's limit, read each time, as a test or a program may set it. */
    static int limit() { return IndexSearcher.getMaxClauseCount(); }

    /**
     * The clauses of {@code q} as IndexSearcher counts them before it searches: the query rewritten as the search rewrites it, then one
     * for each leaf query, each set of terms and each pattern of terms in it. {@link Integer#MAX_VALUE} for a query that could not be
     * built or rewritten within the limit.
     */
    static int clauses(IndexSearcher s, Query q) throws IOException {
        if (q == null) return Integer.MAX_VALUE;
        Query rewritten = q;
        try {
            for (Query next = rewritten.rewrite(s); next != rewritten; next = rewritten.rewrite(s)) rewritten = next;
        } catch (IndexSearcher.TooManyClauses tooMany) {
            return Integer.MAX_VALUE;
        }
        int[] n = {0};
        rewritten.visit(new QueryVisitor() {
            @Override public QueryVisitor getSubVisitor(BooleanClause.Occur occur, Query parent) { return this; }   // a clause left out (MUST_NOT) counts too, as Lucene counts it
            @Override public void visitLeaf(Query query) { n[0]++; }
            @Override public void consumeTerms(Query query, Term... terms) { n[0]++; }
            @Override public void consumeTermsMatching(Query query, String field, Supplier<ByteRunAutomaton> automaton) { n[0]++; }
        });
        return n[0];
    }

    /** Whether Lucene takes {@code q} in one query; a query that could not be built (null) does not fit. */
    static boolean fits(IndexSearcher s, Query q) throws IOException { return clauses(s, q) <= limit(); }

    /**
     * The query {@code build} makes of {@code units}, or null when building it went past the limit already: one list of clauses longer
     * than the limit is refused as it is built, by Lucene's own builder, or by the query parser, which says so as a ParseException.
     */
    static <E extends Exception> Query built(Build<E> build, List<String> units) throws IOException, E {
        try {
            return build.of(units);
        } catch (IndexSearcher.TooManyClauses tooMany) {
            return null;
        } catch (Exception e) {
            if (e instanceof ParseException && e.getCause() instanceof IndexSearcher.TooManyClauses) return null;
            throw e;
        }
    }

    /**
     * Of {@code units} (in the order the text gives them), those a query is built of: all of them when their query fits; else the most
     * telling of them whose query fits ({@link #ranked}), in the text's order. A phrase too long to be asked as a phrase within the limit
     * is asked as its words. Empty only when not one unit fits, which a word alone never fails to.
     */
    static <E extends Exception> List<String> fitting(IndexSearcher s, List<String> units, String text, Held held, Build<E> build) throws IOException, E {
        if (units.isEmpty() || fits(s, built(build, units))) return units;
        List<String> ranked = ranked(units, text, held);
        int lo = 0, hi = Math.min(ranked.size(), limit());   // every unit costs one clause at least
        while (lo < hi) {   // the longest run of the ranked units whose query fits; a unit more never asks fewer clauses
            int mid = (lo + hi + 1) / 2;
            if (fits(s, built(build, inOrder(ranked.subList(0, mid), units)))) lo = mid; else hi = mid - 1;
        }
        if (lo < ranked.size() && ranked.get(lo).startsWith("\"")) {   // the phrase that did not fit: its words, ranked as words
            String phrase = ranked.get(lo);
            List<String> apart = new ArrayList<>();
            for (String u : units) {
                if (!u.equals(phrase)) { if (!apart.contains(u)) apart.add(u); continue; }
                for (String w : LibrarianIndex.wordsOf(phrase)) if (!apart.contains(w)) apart.add(w);
            }
            return fitting(s, apart, text, held, build);
        }
        return inOrder(ranked.subList(0, lo), units);
    }

    /** {@code some} of {@code units}, in the order of {@code units}. */
    private static List<String> inOrder(List<String> some, List<String> units) {
        Set<String> keep = new HashSet<>(some);
        List<String> out = new ArrayList<>();
        for (String u : units) if (keep.contains(u)) out.add(u);
        return out;
    }

    /**
     * {@code units} in the order they are kept when not all of them fit: first the phrases a person wrote in quotes; then the names and
     * numbers of the text; then the other words; then the pairs of Japanese characters that hold a particle or a word's ending and the pairs
     * a Korean particle makes with the word before it, which are no word of their own. Within each, the word fewer entries hold first, then
     * the text's order. A word no entry holds in any form finds nothing by words, so it comes after every word some entry holds, in the same
     * order: a pasted table of numbers the library does not hold does not take the places of the words it does.
     */
    static List<String> ranked(List<String> units, String text, Held held) throws IOException {
        Set<String> named = named(text);
        Set<String> particles = LibrarianIndex.koreanParticlePairs(text);
        Map<String, int[]> key = new HashMap<>();
        for (int i = 0; i < units.size(); i++) {
            String u = units.get(i);
            if (u.startsWith("\"")) { key.put(u, new int[]{0, 0, 0, i}); continue; }
            int group = LibrarianIndex.HIRAGANA.matcher(u).find() || particles.contains(u) ? 3 : named.contains(u) ? 1 : 2;
            int n = held.count(u);
            key.put(u, new int[]{n == 0 ? 1 : 0, group, n, i});
        }
        List<String> out = new ArrayList<>(units);
        out.sort(Comparator.comparingInt((String u) -> key.get(u)[0]).thenComparingInt(u -> key.get(u)[1]).thenComparingInt(u -> key.get(u)[2]).thenComparingInt(u -> key.get(u)[3]));
        return out;
    }

    /**
     * The words of a text, cut as the index cuts them, that are names or numbers: a word with a digit; a word with a capital after its first
     * letter (NASA, McDonald); a word with a capital first that does not begin a sentence.
     */
    static Set<String> named(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) return out;
        Matcher m = WORD.matcher(text);
        while (m.find()) {
            String w = m.group();
            boolean number = w.chars().anyMatch(Character::isDigit);
            boolean name = w.codePoints().skip(1).anyMatch(Character::isUpperCase) || Character.isUpperCase(w.codePointAt(0)) && !beginsSentence(text, m.start());
            if (!number && !name) continue;
            for (String t : Passages.terms(w)) if (name || t.chars().anyMatch(Character::isDigit)) out.add(t);
        }
        return out;
    }

    /** Whether the word at {@code at} begins the text or a sentence: nothing before it but quotes and brackets back to a full stop, a line's end or the start. */
    private static boolean beginsSentence(String text, int at) {
        for (int i = at - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '\n' || ".!?:;…。！？".indexOf(c) >= 0) return true;
            if (Character.isWhitespace(c) || "\"'“”„«»‘’([{「『".indexOf(c) >= 0) continue;
            return false;
        }
        return true;
    }

    /**
     * The units as the text of a search: the words between spaces, each phrase in quotes. A quote mark inside a phrase (one written in „…“
     * can hold a "…") becomes a space, so the text read again holds the same phrases.
     */
    static String text(List<String> units) {
        List<String> out = new ArrayList<>();
        for (String u : units) {
            boolean phrase = u.startsWith("\"") && u.length() > 1;
            String inner = phrase ? u.substring(1, u.length() - 1) : u;
            for (char q : QUOTES.toCharArray()) inner = inner.replace(q, ' ');
            out.add(phrase ? "\"" + inner + "\"" : inner);
        }
        return String.join(" ", out);
    }

    private static final String QUOTES = "\"“”„«»「」";
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}\\p{M}'’]*");
}
