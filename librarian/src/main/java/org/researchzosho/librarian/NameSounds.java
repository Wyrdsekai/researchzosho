package org.researchzosho.librarian;

import org.apache.commons.codec.EncoderException;
import org.apache.commons.codec.language.bm.BeiderMorseEncoder;
import org.apache.commons.codec.language.bm.NameType;
import org.apache.commons.codec.language.bm.RuleType;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Names that sound alike (0.8.5). A search's word typed as a name (a capital first letter, not all capitals, five letters or more, all of
 * them Latin) and a word an entry holds are spellings of one name when they start with the same letter (accents aside) and either their
 * Beider-Morse codes (generic names, the exact rules) have one in common (Ellis and Elys, Davis and Davies, Kestrele and Kestrelle) or a
 * language's way of writing names in Latin letters makes them one ({@link NameSpellings}: Müller and Mueller, Stephenson and Stevenson,
 * Brontë and Bronte). The word must also be one the library itself writes as a name ({@link #writtenAsName}).
 *
 * <p>Measured 2026-11-28 on 299 names read by hand on three libraries, half of them to choose and half to check: on the check half this
 * lists 26 spellings of the name asked and 10 other names or words (Pete for Peter, Baker for Barker, Boot for Booth). The approximate
 * Beider-Morse rules listed 64 and 69 (Leeds: leads; Booth: both; Parker: Barker and Baker); with the library's own writing as a filter 41
 * and 47; the exact rules without the spellings of names 17 and 8. A name of four letters was 31 and 15, and is not looked up; a name typed
 * in small letters is not taken for a name (the library's writing would have caught 12 of 25 such names and let in 11 ordinary words).
 * What is found so is given apart from the search's hits, never among them.
 */
final class NameSounds {
    private NameSounds() { }

    /** The fewest letters of a name looked up. */
    static final int SHORTEST = 5;

    /** How many names sounding like one asked are listed: the commonest in the library first. */
    static final int LISTED = 3;

    private static final Pattern WORD = Pattern.compile("(?<![\\p{L}\\p{N}])\\p{L}[\\p{L}'’]*(?![\\p{L}\\p{N}])");

    private static final BeiderMorseEncoder BM = new BeiderMorseEncoder();
    static { BM.setNameType(NameType.GENERIC); BM.setRuleType(RuleType.EXACT); BM.setConcat(true); }

    /**
     * The words of a search typed as names, in their order, each once: a capital first letter, not all capitals (an abbreviation, NATO or
     * USB), {@link #SHORTEST} letters or more, every letter Latin.
     */
    static List<String> names(String query) {
        List<String> out = new ArrayList<>();
        Matcher m = WORD.matcher(query == null ? "" : query);
        while (m.find()) {
            String w = m.group();
            if (!Character.isUpperCase(w.codePointAt(0)) || w.equals(w.toUpperCase(Locale.ROOT))) continue;
            if (w.codePoints().filter(Character::isLetter).count() < SHORTEST) continue;
            if (!w.codePoints().allMatch(c -> !Character.isLetter(c) || Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN)) continue;
            if (!out.contains(w)) out.add(w);
        }
        return out;
    }

    /** Whether {@code word} (as the index holds it, in lower case) is the name {@code name} written another way: the same first letter, and the sound or a language's spelling of names. */
    static boolean alike(String name, String word) { return alike(name, word, NameSpellings.all()); }

    /** {@link #alike(String, String)} with the languages' spellings of names read once for many words. */
    static boolean alike(String name, String word, List<NameSpellings.Language> spellings) { return alikeTo(name, spellings).test(word); }

    /** {@link #alike(String, String)} for one name and many words: the name's first letter, its forms in each language and its codes made once. */
    static Predicate<String> alikeTo(String name, List<NameSpellings.Language> spellings) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.isEmpty()) return word -> false;
        String f = first(n);
        List<String> keys = new ArrayList<>();
        for (NameSpellings.Language l : spellings) keys.add(l.key(n));
        Set<String> sound = codes(n);
        return word -> {
            String w = word.toLowerCase(Locale.ROOT);
            if (w.isEmpty() || w.equals(n) || !first(w).equals(f)) return false;
            for (int i = 0; i < keys.size(); i++) if (!keys.get(i).isEmpty() && keys.get(i).equals(spellings.get(i).key(w))) return true;
            Set<String> y = codes(w);
            y.retainAll(sound);
            return !y.isEmpty();
        };
    }

    /**
     * Whether texts write a word as a name: in them, with a capital not at a sentence's start more often than in lower case, and at least
     * twice ("Ellis, Ruth, wife" is at a sentence's start; "son of Sam Hale" is not). A word in an address (a link's path, a file's name) is
     * not counted, being in lower case whatever it names.
     */
    static boolean writtenAsName(String word, List<String> texts) { return writtenAs(word, texts) != null; }

    /** How texts write a word as a name ({@link #writtenAsName}): the commonest form (Stephenson, McDonald), one in capitals only when no other is written; null when they do not write it as a name. */
    static String writtenAs(String word, List<String> texts) {
        Pattern p = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])" + Pattern.quote(word) + "(?![\\p{L}\\p{N}])");
        int capital = 0, lower = 0;
        Map<String, Integer> forms = new LinkedHashMap<>();
        for (String t : texts) {
            Matcher m = p.matcher(t);
            while (m.find()) {
                if (inAddress(t, m.start(), m.end())) continue;
                if (Character.isLowerCase(m.group().codePointAt(0))) { lower++; continue; }
                int i = m.start() - 1;
                while (i >= 0 && (t.charAt(i) == ' ' || t.charAt(i) == '\t')) i--;
                boolean start = i < 0 || ".!?:\n\"“«(".indexOf(t.charAt(i)) >= 0;
                if (!start) { capital++; forms.merge(m.group(), 1, Integer::sum); }
            }
        }
        if (capital < 2 || capital <= lower) return null;
        String best = null;   // the commonest form, one not all in capitals before one that is (Smith before SMITH)
        for (var e : forms.entrySet()) {
            if (best == null) { best = e.getKey(); continue; }
            boolean caps = allCapitals(e.getKey()), bestCaps = allCapitals(best);
            if (caps != bestCaps ? bestCaps : e.getValue() > forms.get(best)) best = e.getKey();
        }
        return best;
    }

    private static boolean allCapitals(String w) { return w.length() > 1 && w.equals(w.toUpperCase(Locale.ROOT)); }

    /** Whether the word at {@code start..end} is part of an address: joined without a space to - _ / @ # = before or after it, or to a dot and a letter or digit after it. */
    private static boolean inAddress(String t, int start, int end) {
        if (start > 0 && "-_/@#=".indexOf(t.charAt(start - 1)) >= 0) return true;
        if (end >= t.length()) return false;
        char c = t.charAt(end);
        return "-_/@#=".indexOf(c) >= 0 || c == '.' && end + 1 < t.length() && Character.isLetterOrDigit(t.charAt(end + 1));
    }

    /** A word's first letter, its accent left out: Ü is U. */
    private static String first(String w) {
        return Normalizer.normalize(new String(Character.toChars(w.codePointAt(0))), Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }

    /** A word's Beider-Morse codes (generic names, the exact rules): one or more. */
    static Set<String> codes(String w) {
        try { return new HashSet<>(Arrays.asList(BM.encode(w).split("\\|"))); } catch (EncoderException | RuntimeException e) { return new HashSet<>(); }
    }
}
