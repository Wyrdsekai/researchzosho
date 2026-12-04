package org.researchzosho.tools;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Text matched by pieces, for writing that does not set its words apart (2026-12-03). The passage pickers and the passage rules match a
 * sentence to a page by its words, and a Japanese, Chinese or Thai sentence has none: the whole clause was one "word", which stands nowhere
 * on its page. Here such text is cut as the library's own search index cuts it (Lucene's CJK analyzer): a stretch of Han, kana or Hangul
 * in pieces of two characters, overlapping ("明石海峡" is 明石, 石海, 海峡), and a stretch of Thai, Lao, Khmer or Myanmar in pieces of three
 * letters, a letter's vowel and tone marks going with it. A number is one piece, its grouping commas taken out ("1,991" and "1991" are one
 * piece "1991"; "1998年" holds the piece "1998"). A word of the scripts that space their words (Latin, Cyrillic, Greek and the others) is
 * one piece, in lower case, the diacritics of Latin, Greek and Cyrillic letters taken off ("Zürich" is "zurich"). A piece of kana that holds
 * no kanji or katakana ("した", "には") is grammar, not what a sentence is about: it is a piece, and it carries nothing ({@link Piece#content}).
 *
 * <p>Hangul is cut the same way although Korean spaces its words: a Korean word carries its endings ("대교는", "대교가"), and the pieces
 * of two syllables match one form to another where the whole word does not.
 */
public final class Pieces {
    private Pieces() { }

    /** What kind of piece: a word of a spaced script, a number, or a piece of an unspaced stretch. */
    public enum Kind { WORD, NUMBER, GRAM }

    /** One piece, in the folded form ({@link #norm}); {@code content}: it says something by itself (see {@link Pieces}). */
    public record Piece(String text, Kind kind, boolean content) { }

    /** How the characters of a text are cut. */
    enum Cls { NONE, DIGIT, SPACED, HAN, HIRAGANA, HANGUL, THAI, MARK }

    static Cls cls(int cp) {
        if (cp == 'ー' || cp == 'ｰ') return Cls.HAN;   // the katakana long-vowel mark: part of a katakana word
        int type = Character.getType(cp);
        if (type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK) return Cls.MARK;
        if (type == Character.DECIMAL_DIGIT_NUMBER) return Cls.DIGIT;
        if (!Character.isLetter(cp) && type != Character.LETTER_NUMBER && type != Character.OTHER_NUMBER) return Cls.NONE;
        Character.UnicodeScript s = Character.UnicodeScript.of(cp);
        return switch (s) {
            case HAN, KATAKANA -> Cls.HAN;
            case HIRAGANA -> Cls.HIRAGANA;
            case HANGUL -> Cls.HANGUL;
            case THAI, LAO, KHMER, MYANMAR -> Cls.THAI;
            default -> Cls.SPACED;
        };
    }

    /** Whether a character is of writing that does not space its words, or Hangul (see {@link Pieces}). */
    public static boolean unspaced(int cp) {
        Cls c = cls(cp);
        if (c == Cls.MARK) {
            Character.UnicodeScript s = Character.UnicodeScript.of(cp);
            return s == Character.UnicodeScript.THAI || s == Character.UnicodeScript.LAO || s == Character.UnicodeScript.KHMER || s == Character.UnicodeScript.MYANMAR;
        }
        return c == Cls.HAN || c == Cls.HIRAGANA || c == Cls.HANGUL || c == Cls.THAI;
    }

    /** Whether {@code s} holds a character of writing that does not space its words, or Hangul: the text the pieces are for. */
    public static boolean anyUnspaced(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); ) { int cp = s.codePointAt(i); if (unspaced(cp)) return true; i += Character.charCount(cp); }
        return false;
    }

    /**
     * Whether {@code s} holds a letter of another script than the Latin one (Cyrillic, Greek, Han, kana, Hangul, Thai and the others): a
     * sentence in Latin letters, with or without diacritics, is one the pickers that take words of five letters or more have always read.
     */
    public static boolean otherScript(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (Character.isLetter(cp) && Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    /** Whether every letter of {@code s} is a plain English letter, a to z: such text is read exactly as it always was. */
    public static boolean plainLetters(String s) {
        if (s == null) return true;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (Character.isLetter(cp) && !(cp < 128)) return false;
            i += Character.charCount(cp);
        }
        return true;
    }

    /**
     * A text folded for matching, each place mapped to the source's: letters, digits and marks in lower case, a full-width letter or digit
     * as its plain form, the diacritics of Latin, Greek and Cyrillic letters taken off, the comma between two digits taken out and the full
     * stop between two digits kept, and one space for every run of anything else. {@code text} starts with a space, and ends with one when
     * the source ends in a letter or a digit; {@code at[k]} is the source's place of {@code text}'s character k.
     */
    public record Norm(String source, String text, int[] at) {
        public static Norm of(String source) {
            StringBuilder n = new StringBuilder(" ");
            List<Integer> map = new ArrayList<>(List.of(0));
            boolean space = true;
            Character.UnicodeScript base = null;   // the script of the letter a mark goes with
            for (int i = 0; i < source.length(); ) {
                int cp = source.codePointAt(i);
                int len = Character.charCount(cp);
                if (cp >= 0xFF01 && cp <= 0xFF5E) cp -= 0xFEE0;   // full-width forms: Ｂ, １, ，
                Cls c = cls(cp);
                if ((cp == ',' || cp == '.') && i > 0 && i + len < source.length() && isDigitAt(source, i - 1) && isDigitAt(source, i + len)) {
                    if (cp == '.') { n.append('.'); map.add(i); }
                    i += len;
                    continue;
                }
                if (c == Cls.MARK) {
                    if (!space && base != null && !folded(base)) { n.append(Character.toChars(cp)); for (int k = 0; k < Character.charCount(cp); k++) map.add(i); }
                    i += len;
                    continue;
                }
                if (c != Cls.NONE) {
                    Character.UnicodeScript s = Character.UnicodeScript.of(cp);
                    String ch = new String(Character.toChars(cp));
                    if (folded(s)) ch = bare(ch);
                    for (char x : ch.toLowerCase(Locale.ROOT).toCharArray()) { n.append(x); map.add(i); }
                    base = s;
                    space = false;
                } else if (!space) { n.append(' '); map.add(i); space = true; base = null; }
                i += len;
            }
            if (!space) { n.append(' '); map.add(source.length()); }
            int[] at = new int[map.size()];
            for (int k = 0; k < at.length; k++) at[k] = map.get(k);
            return new Norm(source, n.toString(), at);
        }

        /** The source's place where the folded text's place {@code k} begins. */
        public int source(int k) { return at[Math.max(0, Math.min(at.length - 1, k))]; }
    }

    private static boolean isDigitAt(String s, int i) { return Character.isDigit(s.charAt(i)); }

    private static boolean folded(Character.UnicodeScript s) {
        return s == Character.UnicodeScript.LATIN || s == Character.UnicodeScript.GREEK || s == Character.UnicodeScript.CYRILLIC;
    }

    /** A letter without its diacritics: "é" is "e", "ё" is "е"; one that has none stays. */
    private static String bare(String ch) {
        String d = Normalizer.normalize(ch, Normalizer.Form.NFD);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < d.length(); ) { int cp = d.codePointAt(i); if (cls(cp) != Cls.MARK) b.appendCodePoint(cp); i += Character.charCount(cp); }
        return b.isEmpty() ? ch : b.toString();
    }

    /** {@code s} folded ({@link Norm}), with no space at either end. */
    public static String flat(String s) { return s == null ? "" : Norm.of(s).text().strip(); }

    /** Whether a cut between {@code t}'s places {@code p - 1} and {@code p} parts no word: at a space or an end, or beside a character of an unspaced stretch. */
    public static boolean cut(String t, int p) {
        if (p <= 0 || p >= t.length()) return true;
        char before = t.charAt(p - 1), after = t.charAt(p);
        if (before == ' ' || after == ' ') return true;
        int a = t.codePointAt(p);
        if (cls(a) == Cls.MARK) return false;   // a mark goes with the letter before it
        return unspaced(t.codePointBefore(p)) || unspaced(a);
    }

    /** How many letters long a piece of an unspaced stretch is: two characters of Han, kana or Hangul; three letters of Thai, Lao, Khmer, Myanmar. */
    static int size(Cls c) { return c == Cls.THAI ? 3 : 2; }

    /** The pieces of a folded text ({@link #flat}), in order (see {@link Pieces}). */
    public static List<Piece> of(String flat) {
        List<Piece> out = new ArrayList<>();
        if (flat == null) return out;
        for (String tok : flat.strip().split(" ")) {
            if (tok.isEmpty()) continue;
            int i = 0;
            while (i < tok.length()) {
                int cp = tok.codePointAt(i);
                Cls c = cls(cp);
                int j = i;
                if (c == Cls.DIGIT || cp == '.') {
                    while (j < tok.length() && (cls(tok.codePointAt(j)) == Cls.DIGIT || tok.charAt(j) == '.')) j += Character.charCount(tok.codePointAt(j));
                    String num = tok.substring(i, j).replaceAll("^\\.+|\\.+$", "");
                    if (!num.isEmpty()) out.add(new Piece(num, Kind.NUMBER, num.replace(".", "").length() >= 2));
                } else if (unspaced(cp) || c == Cls.MARK) {
                    // the unspaced stretch, its letters each with the marks that follow it
                    List<String> letters = new ArrayList<>();
                    Cls kind = c == Cls.MARK ? Cls.THAI : c;
                    while (j < tok.length()) {
                        int x = tok.codePointAt(j);
                        Cls xc = cls(x);
                        if (xc == Cls.MARK && !letters.isEmpty()) { letters.set(letters.size() - 1, letters.get(letters.size() - 1) + new String(Character.toChars(x))); j += Character.charCount(x); continue; }
                        if (!unspaced(x)) break;
                        if (xc == Cls.THAI) kind = Cls.THAI;
                        letters.add(new String(Character.toChars(x)));
                        j += Character.charCount(x);
                    }
                    int n = size(kind);
                    if (letters.size() <= n) out.add(gram(letters, 0, letters.size()));
                    else for (int k = 0; k + n <= letters.size(); k++) out.add(gram(letters, k, k + n));
                } else {
                    while (j < tok.length()) {
                        int x = tok.codePointAt(j);
                        Cls xc = cls(x);
                        if (xc != Cls.SPACED && xc != Cls.MARK && xc != Cls.NONE) break;
                        j += Character.charCount(x);
                    }
                    if (j == i) j += Character.charCount(cp);
                    String w = tok.substring(i, j);
                    out.add(new Piece(w, Kind.WORD, w.codePointCount(0, w.length()) >= 4));
                }
                i = j;
            }
        }
        return out;
    }

    private static Piece gram(List<String> letters, int from, int to) {
        StringBuilder b = new StringBuilder();
        boolean content = false;
        for (int k = from; k < to; k++) {
            String l = letters.get(k);
            b.append(l);
            if (cls(l.codePointAt(0)) != Cls.HIRAGANA) content = true;
        }
        return new Piece(b.toString(), Kind.GRAM, content);
    }

    /**
     * How many words a folded text is worth, and how many of them say something: a word of a spaced script is one (it says something when
     * {@code says} holds for it); a number is one (two digits or more say something); in a stretch of Han and katakana every two characters
     * are one, and say something; of hiragana every two are one, and say nothing; of Hangul every three syllables are one, and say
     * something; of Thai, Lao, Khmer or Myanmar every four letters are one, and say something. Two characters are about a Japanese or
     * Chinese word (Chinese words are 1.6 characters on average, Japanese ones a little more), so a floor set in words is, if anything,
     * stricter on them; a Korean word is some three syllables with its ending, and a Thai word some four letters.
     */
    public static int[] worth(String flat, Predicate<String> says) {
        int units = 0, sub = 0;
        for (String tok : flat.strip().split(" ")) {
            if (tok.isEmpty()) continue;
            if (!anyUnspaced(tok)) { units++; if (says.test(tok)) sub++; continue; }
            int i = 0;
            while (i < tok.length()) {
                int cp = tok.codePointAt(i);
                Cls c = cls(cp);
                int j = i, letters = 0;
                Cls run = c == Cls.MARK ? Cls.THAI : c;
                while (j < tok.length()) {
                    int x = tok.codePointAt(j);
                    Cls xc = cls(x);
                    boolean same = xc == run || (xc == Cls.MARK && run != Cls.DIGIT) || (run == Cls.DIGIT && x == '.');
                    if (!same) break;
                    if (xc != Cls.MARK && x != '.') letters++;
                    j += Character.charCount(x);
                }
                if (j == i) { j += Character.charCount(cp); letters = 1; }
                switch (run) {
                    case DIGIT -> { units++; if (letters >= 2) sub++; }
                    case HAN -> { int n = (letters + 1) / 2; units += n; sub += n; }
                    case HANGUL -> { int n = (letters + 2) / 3; units += n; sub += n; }
                    case HIRAGANA -> units += (letters + 1) / 2;
                    case THAI -> { int n = (letters + 3) / 4; units += n; sub += n; }
                    default -> { units++; String w = tok.substring(i, j); if (says.test(w)) sub++; }
                }
                i = j;
            }
        }
        return new int[]{units, sub};
    }
}
