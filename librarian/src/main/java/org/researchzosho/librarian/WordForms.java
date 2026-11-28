package org.researchzosho.librarian;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.FilteringTokenFilter;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.TokenFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.cjk.CJKBigramFilter;
import org.apache.lucene.analysis.cjk.CJKWidthFilter;
import org.apache.lucene.analysis.de.GermanAnalyzer;
import org.apache.lucene.analysis.de.GermanLightStemFilter;
import org.apache.lucene.analysis.es.SpanishAnalyzer;
import org.apache.lucene.analysis.es.SpanishLightStemFilter;
import org.apache.lucene.analysis.fr.FrenchAnalyzer;
import org.apache.lucene.analysis.fr.FrenchLightStemFilter;
import org.apache.lucene.analysis.it.ItalianAnalyzer;
import org.apache.lucene.analysis.it.ItalianLightStemFilter;
import org.apache.lucene.analysis.miscellaneous.ASCIIFoldingFilter;
import org.apache.lucene.analysis.miscellaneous.RemoveDuplicatesTokenFilter;
import org.apache.lucene.analysis.pt.PortugueseAnalyzer;
import org.apache.lucene.analysis.pt.PortugueseLightStemFilter;
import org.apache.lucene.analysis.ru.RussianAnalyzer;
import org.apache.lucene.analysis.ru.RussianLightStemFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.FlagsAttribute;
import org.apache.lucene.analysis.tokenattributes.KeywordAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The words of an entry written in German, French, Spanish, Italian, Portuguese or Russian, cut the way of its language (0.8.5): each word
 * as written, and beside it its forms, marked so that they are never taken for another word: the word with its accents folded and the
 * word's stem by the language's light stemmer, folded ("Seiten" is seiten, ~seiten and ~seit; "Seite" is seite, ~seite and ~seit; the
 * two meet on ~seit). A form of fewer than three letters is not written. Russian ё is read as е first.
 *
 * <p>Some words are written as themselves alone, so that each matches only itself and no other word's form meets it: the language's stop
 * words as Lucene ships them, its number words (the number "семь", seven, is never found by a page that says "семья", family, though the
 * light stemmer cuts both to "сем"), and a measured list ({@code forms/<code>.txt}, beside the numbers): of the 200 commonest pairs of
 * words the stemmer gives a form in common, the pairs read by hand that are two different words ("sicher", safe, is not "sich"; "schwer",
 * heavy, is not "Schwester", sister). That list is not complete: about one pair in twenty of those read was two different words, and they
 * do not thin out further down. What holds instead is that the word itself comes first: an entry that holds the word as asked matches it
 * and its forms, and ranks above one that holds only another word with the same form.
 *
 * <p>Why the forms are marked: with a stem written as a plain word beside the word, as the English fields do, the stem of "Seite" is the
 * word "seit", and no list could keep the two apart without also parting "Seite" from "Seiten".
 */
final class WordForms {
    private WordForms() { }

    /** The languages with fields of their own, by code. */
    static final List<String> LANGUAGES = List.of("de", "fr", "es", "it", "pt", "ru");

    /** What a form starts with: no word a person types or a text holds is cut with it. */
    static final String MARK = "~";

    /** The fewest letters a form keeps, the mark not counted. */
    static final int SHORTEST = 3;

    private static final int WORD = 0, FOLDED = 1, STEM = 2;

    private static final Map<String, Analyzer> CHAINS = new LinkedHashMap<>();
    private static final Set<String> KEPT = new HashSet<>();
    static { for (String c : LANGUAGES) { Set<String> k = kept(c); KEPT.addAll(k); CHAINS.put(c, chain(c, k)); } }

    /** Whether some language keeps this word (lower case) as it is: a word of that language, which the search never takes for a misspelling. */
    static boolean keeps(String word) { return KEPT.contains(word.replace('ё', 'е')); }

    /** The chain of a language with its list of words kept as they are; null for a language without fields of its own. One for the process. */
    static Analyzer of(String code) { return CHAINS.get(code); }

    /** The chain of a language with this list of words kept as they are (the list's own scan passes an empty one). */
    static Analyzer chain(String code, Set<String> keep) {
        CharArraySet kept = new CharArraySet(keep, false);
        boolean russian = "ru".equals(code);
        return new Analyzer() {
            @Override protected TokenStreamComponents createComponents(String field) {
                Tokenizer source = new StandardTokenizer();
                TokenStream ts = new CJKWidthFilter(source);
                ts = new LowerCaseFilter(ts);
                ts = new CJKBigramFilter(ts);
                ts = new Repeat(ts, kept, russian);
                ts = switch (code) {
                    case "de" -> new GermanLightStemFilter(ts);
                    case "fr" -> new FrenchLightStemFilter(ts);
                    case "es" -> new SpanishLightStemFilter(ts);
                    case "it" -> new ItalianLightStemFilter(ts);
                    case "pt" -> new PortugueseLightStemFilter(ts);
                    case "ru" -> new RussianLightStemFilter(ts);
                    default -> throw new IllegalArgumentException(code);
                };
                ts = new Marked(ts);
                ts = new RemoveDuplicatesTokenFilter(ts);
                return new TokenStreamComponents(source, ts);
            }
        };
    }

    /**
     * The words of a language kept as they are: its stop words as Lucene ships them, and the first column of {@code forms/<code>.txt} (its
     * number words and the measured list, a reason beside each; lines starting with # are notes).
     */
    static Set<String> kept(String code) {
        Set<String> out = new LinkedHashSet<>();
        CharArraySet stops = switch (code) {
            case "de" -> GermanAnalyzer.getDefaultStopSet();
            case "fr" -> FrenchAnalyzer.getDefaultStopSet();
            case "es" -> SpanishAnalyzer.getDefaultStopSet();
            case "it" -> ItalianAnalyzer.getDefaultStopSet();
            case "pt" -> PortugueseAnalyzer.getDefaultStopSet();
            case "ru" -> RussianAnalyzer.getDefaultStopSet();
            default -> CharArraySet.EMPTY_SET;
        };
        for (Object w : stops) out.add((w instanceof char[] c ? new String(c) : w.toString()).replace('ё', 'е'));
        try (InputStream in = WordForms.class.getResourceAsStream("forms/" + code + ".txt")) {
            if (in == null) return out;
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String l = line.strip();
                if (l.isEmpty() || l.startsWith("#")) continue;
                out.add(l.split("\t", 2)[0].strip().replace('ё', 'е'));
            }
        } catch (IOException e) { /* the list ships with the program */ }
        return out;
    }

    /**
     * Each word as written, then, unless the word is kept as it is or is no word of letters (a number, a pair of Chinese characters), two
     * copies at its place: one to be folded, one for the stemmer (which leaves alone what is marked a keyword). Russian ё as е first.
     */
    private static final class Repeat extends TokenFilter {
        private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
        private final KeywordAttribute keyword = addAttribute(KeywordAttribute.class);
        private final FlagsAttribute flags = addAttribute(FlagsAttribute.class);
        private final PositionIncrementAttribute inc = addAttribute(PositionIncrementAttribute.class);
        private final CharArraySet kept;
        private final boolean russian;
        private State saved;
        private int left;

        Repeat(TokenStream in, CharArraySet kept, boolean russian) { super(in); this.kept = kept; this.russian = russian; }

        @Override public boolean incrementToken() throws IOException {
            if (left > 0) {
                restoreState(saved);
                inc.setPositionIncrement(0);
                keyword.setKeyword(left == 2);
                flags.setFlags(left == 2 ? FOLDED : STEM);
                left--;
                return true;
            }
            if (!input.incrementToken()) return false;
            char[] b = term.buffer();
            if (russian) for (int i = 0; i < term.length(); i++) { if (b[i] == 'ё') b[i] = 'е'; else if (b[i] == 'Ё') b[i] = 'Е'; }
            keyword.setKeyword(true);
            flags.setFlags(WORD);
            if (letters(b, term.length()) && !kept.contains(b, 0, term.length())) { saved = captureState(); left = 2; }
            return true;
        }

        @Override public void reset() throws IOException { super.reset(); saved = null; left = 0; }

        private static boolean letters(char[] b, int n) {
            if (n == 0) return false;
            for (int i = 0; i < n; i++) {
                char c = b[i];
                if (!Character.isLetter(c)) return false;
                Character.UnicodeScript s = Character.UnicodeScript.of(c);
                if (s == Character.UnicodeScript.HAN || s == Character.UnicodeScript.HIRAGANA || s == Character.UnicodeScript.KATAKANA || s == Character.UnicodeScript.HANGUL) return false;
            }
            return true;
        }
    }

    /** The copies made forms: folded, marked, and dropped when shorter than {@link #SHORTEST} letters. */
    private static final class Marked extends FilteringTokenFilter {
        private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
        private final FlagsAttribute flags = addAttribute(FlagsAttribute.class);
        private char[] out = new char[64];

        Marked(TokenStream in) { super(in); }

        @Override protected boolean accept() {
            if (flags.getFlags() == WORD) return true;
            int n = term.length();
            if (out.length < 4 * n + 1) out = new char[4 * n + 1];
            out[0] = MARK.charAt(0);
            int len = ASCIIFoldingFilter.foldToASCII(term.buffer(), 0, out, 1, n);
            if (len - 1 < SHORTEST) return false;
            term.copyBuffer(out, 0, len);
            return true;
        }
    }
}
