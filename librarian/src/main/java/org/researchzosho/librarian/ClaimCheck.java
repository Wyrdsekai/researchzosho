package org.researchzosho.librarian;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One claim read against the text of the sources it cites, by the discipline a research report's cited sentences are read with, for a
 * caller that gets the claim's verdict back rather than a marked report: the quick answer ({@link QuickAnswer}) checks each of its
 * statements here, and a caller's own claims are to be checked here too. The mechanical checks of a report's write-up come first
 * ({@link WriteupChecks}: a figure, a licence or a CVE id, or a quotation, that the cited sources do not hold), with no model; then the
 * report check's own decision on the claim ({@link CiteCheck#decide}: its mechanical pass, the judge, the passage the model copies),
 * with the passage asked for, so a claim that holds comes back with the words of its source that show it, found there word for word.
 *
 * <p>The sources a claim cites are alternatives: it stands when one of them holds it. A source's text is held by the caller (nothing of
 * it need be on the shelves), and it reaches a model only inside the fence, as in the report check.
 */
public final class ClaimCheck {
    private ClaimCheck() { }

    /** What a check makes of a claim, as a caller reads it. */
    public static final String SUPPORTED = "supported", UNSUPPORTED = "unsupported", CANNOT_TELL = "cannot_tell", UNCITED = "uncited", NOT_CHECKED = "not_checked";

    /** Every verdict word, in the order a count of them is given. */
    public static final List<String> CHECKS = List.of(SUPPORTED, UNSUPPORTED, CANNOT_TELL, UNCITED, NOT_CHECKED);

    /** A source a claim cites: its number, its address, its title, and the text the claim is read against. */
    public record Source(int n, String url, String title, String text) { }

    /**
     * The verdict on a claim: {@code check}, one of {@link #CHECKS}; {@code quote}, the passage of source {@code quoteSource} that shows a
     * supported claim, found word for word in its text by the program ("" and 0 when none was); {@code heldBy}, the number of the source
     * that holds a supported claim (0 otherwise); {@code why}, for a claim that did not stand, the reason in a few plain words ("" when the
     * verdict says it all).
     */
    public record Verdict(String check, String quote, int quoteSource, int heldBy, String why) {
        static Verdict of(String check, String why) { return new Verdict(check, "", 0, 0, why); }
    }

    /** What is said of a claim the time ran out on, or that a turn was not given for. */
    static final String TIME_RAN_OUT = "the time ran out before it was checked";
    /** What is said of a claim the model declined to check. */
    static final String DECLINED = "the model declined to check it";
    /**
     * What is said of a claim judged supported for which no passage of its page could be shown: the model gave none, and none of the page's
     * own sentences shares five words in a row with the claim; or the passage the model gave is not in the page, and none of the page's own
     * sentences could be matched to it or to the claim.
     */
    static final String NO_COPY = "the model gave no passage of its page for it", UNMATCHED = "the passage the model gave for it is not in its page, and none of the page's own sentences could be matched to it";

    /**
     * {@code claim} (the statement, without its source numbers) against {@code cited}; {@code take} gives each model call its turn (false:
     * the time or the budget is spent, and the claim is not checked).
     */
    public static Verdict check(String claim, List<Source> cited, Researcher.Drive judge, BooleanSupplier take) {
        if (cited == null || cited.isEmpty()) return Verdict.of(UNCITED, "it names no source that was read");
        String unbacked = unbacked(claim, cited);
        if (unbacked != null) return Verdict.of(UNSUPPORTED, unbacked);
        String nearMiss = nearMiss(claim, cited);
        if (nearMiss != null) return Verdict.of(CANNOT_TELL, nearMiss);
        List<CiteCheck.Ref> refs = new ArrayList<>();
        Map<CiteCheck.Ref, String> texts = new LinkedHashMap<>();
        for (Source s : cited) {
            CiteCheck.Ref r = new CiteCheck.Ref(s.n(), s.url(), "", s.title() == null ? "" : s.title());
            refs.add(r);
            texts.put(r, s.text() == null ? "" : s.text());
        }
        CiteCheck.Decision d = CiteCheck.decide(claim, refs, texts, judge, take, true);
        if (d.spent()) return Verdict.of(NOT_CHECKED, TIME_RAN_OUT);
        if (d.declined() != null) return Verdict.of(NOT_CHECKED, DECLINED);
        return switch (d.verdict()) {
            case CiteCheck.SUPPORTED -> new Verdict(SUPPORTED, d.passage(), d.passage().isEmpty() ? 0 : d.held().n(), d.held().n(), !d.passage().isEmpty() ? "" : d.copied() ? UNMATCHED : NO_COPY);
            case CiteCheck.UNSUPPORTED -> Verdict.of(UNSUPPORTED, cited.size() == 1 ? "the cited page does not say it" : "none of the cited pages says it");
            default -> Verdict.of(CANNOT_TELL, "the cited page" + (cited.size() == 1 ? " neither says it nor says otherwise" : "s neither say it nor say otherwise") + " in what was read of it");
        };
    }

    /**
     * A name the claim gives that its pages give spelt another way, with no model: a capitalised word of five letters or more (its diacritics
     * folded, a possessive ending taken off) that stands on none of the cited pages as a whole word, while one of them holds a word that begins
     * with the same three letters, ends with the same two, is within two edits of it, and is neither a beginning of it nor begun by it (a
     * longer or shorter form of one word, as a plural or an inflection is, is the same word). Such a claim may be about another thing than the
     * page is (2026-12-01: "Hiraka Train Station is served by the Nara Line", cited to a page about Hiraoka Station, which a judge and a passage
     * found word for word let through, the passage holding what was said of it and not its name). The reason, naming both spellings; null
     * when there is no such name.
     */
    static String nearMiss(String claim, List<Source> cited) {
        Map<String, String> pageWords = new LinkedHashMap<>();   // a page's word, folded and in lower case, to the word as the page writes it
        for (Source s : cited) for (String w : words(s.text())) { String bare = unpossessed(w); pageWords.putIfAbsent(fold(bare).toLowerCase(Locale.ROOT), bare); }
        for (String raw : words(claim)) {
            if (!Character.isUpperCase(raw.codePointAt(0))) continue;
            String name = unpossessed(raw);
            String f = fold(name).toLowerCase(Locale.ROOT);
            if (f.codePointCount(0, f.length()) < 5 || pageWords.containsKey(f)) continue;
            for (Map.Entry<String, String> e : pageWords.entrySet()) {
                String p = e.getKey();
                if (!p.startsWith(f.substring(0, 3)) || !p.endsWith(f.substring(f.length() - 2))) continue;
                if (p.startsWith(f) || f.startsWith(p)) continue;
                if (edits(f, p, 2) > 2) continue;
                return (cited.size() == 1 ? "the cited page writes \"" : "a cited page writes \"") + e.getValue() + "\" where the statement says \"" + name + "\"";
            }
        }
        return null;
    }

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}]+(?:['’][\\p{L}\\p{M}]+)*['’]?");

    /** The words of a text, letters and the apostrophes within them. */
    static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = WORD.matcher(text == null ? "" : text);
        while (m.find()) out.add(m.group());
        return out;
    }

    /** A word without a possessive ending: "Hiraoka's" is "Hiraoka". */
    static String unpossessed(String w) { return w.replaceAll("(?:['’]s|['’])$", ""); }

    /** A word with its diacritics taken off: "Kōbe" is "Kobe". */
    static String fold(String w) { return Normalizer.normalize(w, Normalizer.Form.NFD).replaceAll("\\p{M}+", ""); }

    /** The edits (a letter put in, taken out or changed) from {@code a} to {@code b}, counted up to {@code most} and one more. */
    static int edits(String a, String b, int most) {
        if (Math.abs(a.length() - b.length()) > most) return most + 1;
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            int low = cur[0];
            for (int j = 1; j <= b.length(); j++) {
                cur[j] = Math.min(Math.min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                low = Math.min(low, cur[j]);
            }
            if (low > most) return most + 1;
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length()];
    }

    /**
     * The mechanical checks of a report's write-up on one claim, scoped to the sources it cites: a figure with a unit (or a count of thousands)
     * that none of them states, a licence name or a CVE id none of them names, a quotation of five words or more that stands in none of them.
     * The reason in a few words, or null when none of them finds anything. No model.
     */
    static String unbacked(String claim, List<Source> cited) {
        List<CiteCheck.Ref> refs = new ArrayList<>();
        Map<Integer, String> textByRef = new LinkedHashMap<>();
        List<String> texts = new ArrayList<>();
        StringBuilder marks = new StringBuilder();
        for (Source s : cited) {
            refs.add(new CiteCheck.Ref(s.n(), s.url(), "", s.title() == null ? "" : s.title()));
            textByRef.put(s.n(), s.text() == null ? "" : s.text());
            texts.add(s.text() == null ? "" : s.text());
            marks.append(" [").append(s.n()).append(']');
        }
        // each sentence of the claim carries the source numbers, so each is read against the cited sources and not against no evidence at all
        StringBuilder scoped = new StringBuilder();
        for (String s : CiteCheck.sentences(claim)) {
            String t = s.strip();
            if (t.isEmpty()) continue;
            String stop = t.matches("(?s).*[.!?]$") ? t.substring(t.length() - 1) : ".";
            if (t.matches("(?s).*[.!?]$")) t = t.substring(0, t.length() - 1);
            scoped.append(t).append(marks).append(stop).append(' ');
        }
        String text = scoped.toString().strip();
        String which = cited.size() == 1 ? "the cited page does not state " : "none of the cited pages states ";
        List<WriteupChecks.Unbacked> figures = WriteupChecks.numbersUnbackedAt(text, "", refs, textByRef);
        if (!figures.isEmpty()) return which + figures.get(0).what();
        List<String> names = WriteupChecks.namesUnbacked(text, "", refs, textByRef);
        if (!names.isEmpty()) return which + names.get(0).substring(0, names.get(0).indexOf(" — ") > 0 ? names.get(0).indexOf(" — ") : names.get(0).length());
        if (!WriteupChecks.quotesUnbacked(claim, texts).isEmpty()) return cited.size() == 1 ? "its quotation is not in the cited page" : "its quotation is in none of the cited pages";
        return null;
    }
}
