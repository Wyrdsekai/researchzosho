package org.researchzosho.librarian;

import org.researchzosho.tools.Fetch;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The basis every report has, under any field: the claims with their marks, the disputes, the checks, the cites and the sources as
 * before, and three things the writer is asked for and the library checks mechanically — a link on the line of every named thing that
 * has a page, a line per asked point saying how it was checked, and a section of what was left for later. The writer gets {@link
 * #RULES}; {@link #check} reads the finished write-up and puts the link on a cited line that lacks one, says which lines of the answer
 * carry no source, and marks a checked-by line that does not say how.
 */
public final class ReportBasis {
    private ReportBasis() { }

    public static final String CHECKED_HEADING = "How each point was checked";
    public static final String OPEN_HEADING = "Open questions and sub-goals";

    /** The writer's rules, positive, with one literal example of a line with its link and one of a checked-by line. */
    public static final String RULES = " THE REPORT'S BASIS, under every field. Every thing the answer names that has a page of its own, a home, a "
            + "video, a product, a filing, an opening, a person's public page, carries that page's link ON ITS OWN LINE, written as [name](url) with the "
            + "address from the SOURCES list, and the Sources section lists the address again; a footnote number alone is never the link. For example: "
            + "- [108 Example St, Cambridge](https://example.org/listing/108) — 4 bedrooms, $1,670,000 [50]. "
            + "After the answer, write a section '" + CHECKED_HEADING + "': one line per feature or requirement the ask named, saying how it was "
            + "checked, by an instrument that looked (the frames at a second, the transcript, the records, a catalogue) or only read in a page's "
            + "description. For example: - An inside pocket: checked by looking at the frames at 4:12 [3]. - Silent, no voiceover: read in the "
            + "description, not checked. A point no instrument checked says 'not checked' in those words. Questions you leave for later, and "
            + "parts of the ask you followed as a sub-question of their own, go in a section '" + OPEN_HEADING + "', one a line with the reason.";

    /** The write-up after the check, the check's lines for the report's Checks section, and the counts. */
    public record Check(String text, List<String> lines, int linked, int added, int unlinked, boolean checkedSection, int unsaid) { }

    private static final Pattern LIST = Pattern.compile("^\\s*(?:[-*•]|\\d+[.)])\\s+(.*)$");
    private static final Pattern CITE = Pattern.compile("\\[(\\d+)\\]");
    private static final Pattern CHECKED_WORDS = Pattern.compile("(?i)checked by|not checked|read in|the records say|the catalogue says|by looking|by reading");

    /**
     * The write-up read for the basis. {@code locators} maps a source number to its address. A list line of the Answer that cites a
     * source with an address and carries no link gets the address as a link at its end; a list line of the Answer that cites nothing and
     * links nothing is counted and named; the checked-by section is looked for, and a line in it that does not say how it was checked
     * is marked so. The Sources and References sections are left as they are.
     */
    public static Check check(String text, Map<Integer, String> locators) {
        String[] lines = text.split("\n", -1);
        boolean inSources = false, inAnswer = false, inChecked = false, checkedSection = false;
        int linked = 0, added = 0, unlinked = 0, unsaid = 0;
        List<String> noSource = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            if (l.startsWith("#")) {
                String h = l.replaceFirst("^#+\\s*", "").strip().toLowerCase(Locale.ROOT);
                inSources = h.startsWith("sources") || h.startsWith("references") || h.startsWith("cite-check") || h.startsWith("checks");
                inAnswer = h.equals("answer");
                inChecked = h.equals(CHECKED_HEADING.toLowerCase(Locale.ROOT));
                if (inChecked) checkedSection = true;
                continue;
            }
            if (inSources) continue;
            Matcher li = LIST.matcher(l);
            if (!li.matches()) continue;
            String item = li.group(1);
            if (inChecked) {
                if (!CHECKED_WORDS.matcher(item).find()) { lines[i] = l + " (how it was checked is not said)"; unsaid++; }
                continue;
            }
            if (item.contains("](http")) { linked++; continue; }
            String url = null;
            Matcher c = CITE.matcher(item);
            while (c.find()) {
                String loc = locators == null ? null : locators.get(Integer.parseInt(c.group(1)));
                if (loc != null && loc.startsWith("http")) { url = loc; break; }
            }
            if (url != null) { lines[i] = l + " — [page](" + url + ")"; linked++; added++; }
            else if (inAnswer) { unlinked++; if (noSource.size() < 3) noSource.add(Acquisitions.compress(item, 80)); }
        }
        List<String> out = new ArrayList<>();
        if (added > 0) out.add("link: " + added + " line" + (added == 1 ? "" : "s") + " of the answer named a thing with a source and no link; the source's address is now the link on the line");
        if (unlinked > 0) out.add("link: " + unlinked + " line" + (unlinked == 1 ? "" : "s") + " of the answer name something with no source and no link: " + String.join("; ", noSource.stream().map(s -> "\"" + s + "\"").toList()));
        if (!checkedSection) out.add("checked-by: the report has no section '" + CHECKED_HEADING + "', so what it says of the ask's points is as read, not as looked at");
        if (unsaid > 0) out.add("checked-by: " + unsaid + " line" + (unsaid == 1 ? "" : "s") + " of '" + CHECKED_HEADING + "' do" + (unsaid == 1 ? "es" : "") + " not say how the point was checked, and " + (unsaid == 1 ? "is" : "are") + " marked so");
        return new Check(String.join("\n", lines), out, linked, added, unlinked, checkedSection, unsaid);
    }

    // ---- the writer's own list of sources (2026-12-06) ----

    /** The write-up with its citations renumbered by the writer's own list, the numbers moved (n → m, in order), and a Checks line for each. */
    public record Renumbered(String text, Map<Integer, Integer> moved, List<String> lines) {
        /** Nothing moved: the write-up as it was. */
        static Renumbered none(String text) { return new Renumbered(text, Map.of(), List.of()); }
    }

    /** The heading of the writer's own list: Sources, References, Sources cited, Works cited, Bibliography; a heading or a label line. */
    static final Pattern OWN_LIST = Pattern.compile("(?i)^\\s*(?:#{1,6}\\s*)?\\**\\s*(?:sources|references|sources cited|works cited|bibliography)\\s*\\**\\s*:?\\s*\\**\\s*$");
    /** A line of it: "[n] <address>", "[n] Title — <address>", "- [n]: [Title](<address>)". */
    static final Pattern OWN_LINE = Pattern.compile("^\\s*(?:[-*•]\\s+)?[\\[［【]([0-9０-９]{1,3})[\\]］】]:?\\s+(.+)$");
    /** A fence that opens or closes a block of code. */
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(?:```|~~~)");
    /** A span of code in a line, between runs of backticks of one length. */
    private static final Pattern CODE_SPAN = Pattern.compile("(`+)(?:(?!\\1)[^\\n])+?\\1");
    /** A picture, its words and its address: "![words [3]](/images/x.png)". */
    private static final Pattern PICTURE = Pattern.compile("!\\[(?:[^\\[\\]\\n]|\\[[^\\[\\]\\n]*\\])*\\]\\([^)\\n]*\\)");
    /** The start of an address: a scheme, a leading "/", "#" or "www.". */
    private static final String ADDRESS = "(?:[A-Za-z][A-Za-z0-9+.-]*://|mailto:|tel:|/|#|www\\.)";
    /** A link, its own brackets and its target, where the target is an address: "[the spec](https://…)". "[3](p. 4)" is no link. */
    private static final Pattern LINK = Pattern.compile("\\[(?:[^\\[\\]\\n]|\\[[^\\[\\]\\n]*\\])*\\]\\(" + ADDRESS + "[^)\\n]*\\)");
    private static final Pattern AN_ADDRESS = Pattern.compile(ADDRESS);
    /** A link's definition at the start of a line: "[3]: https://…". */
    private static final Pattern DEFINITION = Pattern.compile("(?m)^ {0,3}\\[[^\\]\\n]+\\]:[ \\t]*(?:<|[^\\s\\[])");
    private static final Pattern NUMBER = Pattern.compile("[0-9０-９]{1,3}");

    /**
     * The writer's own numbered list of sources at the end of its answer, read against the references: where a line "[n] &lt;address&gt;"
     * gives an address that is not reference n's and is the address of exactly one other reference m (compared as the references are:
     * {@code numberOf} holds every address of every reference and its one spelling, {@link Fetch#canonical}; a reference that is the same
     * text as another, {@code sameAs}, counts as that other), the write-up's citations of [n] become [m], the list's own line with them, so
     * the list then agrees with the references. Believed only when the list as a whole follows the references' numbering: of its lines
     * that give a reference's address, more agree with the references than not, and two at least; a list numbered 1, 2, 3 for the pages
     * the writer used is its own numbering, and nothing is moved or said. All moves are applied together, never one after another: [3]→[6]
     * beside [6]→[13] sends [3] to [6]. An address that is no reference's, or one of {@code notReferences} (a page the write-up names and
     * nobody read), leaves its number as it is; so does a number the list gives two different pages, and a number n whose own reference's
     * address stands in the list under another number (the list is the references in the writer's own order: "[4] p5, [5] p4" swaps
     * nothing). The same line twice counts once. What is renumbered is what the cite check takes for a citation mark ({@link
     * CiteCheck#BRACKET}), never inside code, a picture, or a link's own brackets and its address. A
     * Checks line is written for a moved number the answer cites outside its own list. A list that agrees changes nothing: the text comes
     * back as it was.
     */
    public static Renumbered ownList(String text, Map<String, Integer> numberOf, Map<Integer, Integer> sameAs, Set<Integer> notReferences) {
        if (text == null || text.isEmpty() || numberOf == null || numberOf.isEmpty()) return Renumbered.none(text == null ? "" : text);
        Map<Integer, Set<Integer>> said = new TreeMap<>();   // n → the references its lines give, n itself for a line that agrees
        Map<Integer, Set<Integer>> listedAs = new TreeMap<>();   // reference m → the numbers the list gives its own address under
        List<int[]> listLines = new ArrayList<>();           // where the list's lines stand in the text
        Set<String> agreeing = new HashSet<>(), disagreeing = new HashSet<>();   // the lines, each once
        int at = 0;
        boolean inList = false;
        for (String l : text.split("\n", -1)) {
            int from = at; at += l.length() + 1;
            if (OWN_LIST.matcher(l).matches()) { inList = true; continue; }
            if (l.startsWith("#")) { inList = false; continue; }
            if (!inList) continue;
            listLines.add(new int[]{from, from + l.length()});
            Matcher li = OWN_LINE.matcher(l);
            if (!li.matches()) continue;
            int n = Integer.parseInt(CiteCheck.plainMarks(li.group(1)));
            List<String> urls = Acquisitions.urls(li.group(2));
            if (urls.isEmpty()) continue;
            String address = urls.get(0).replaceAll("[)\\]*.,;:'\"]+$", "");
            Integer m = numberOf.get(address);
            if (m == null && address.startsWith("http")) m = numberOf.get(Fetch.canonical(address));
            if (m == null || (notReferences != null && notReferences.contains(m))) continue;   // no reference's address: the number stays as written
            int headN = sameAs == null ? n : sameAs.getOrDefault(n, n), headM = sameAs == null ? m : sameAs.getOrDefault(m, m);
            (headN == headM ? agreeing : disagreeing).add(n + " " + address);
            said.computeIfAbsent(n, k -> new TreeSet<>()).add(headN == headM ? n : m);
            listedAs.computeIfAbsent(m, k -> new TreeSet<>()).add(n);
        }
        int agree = agreeing.size(), disagree = disagreeing.size();
        if (agree <= disagree || agree < 2) return Renumbered.none(text);   // the writer's own numbering, not the references': as it was
        Map<Integer, Integer> moved = new LinkedHashMap<>();
        for (Map.Entry<Integer, Set<Integer>> e : said.entrySet()) {
            int n = e.getKey();
            if (e.getValue().size() != 1 || e.getValue().contains(n)) continue;
            // reference n's own address stands in the list under another number: the list is the writer's own order, not a slip
            if (listedAs.getOrDefault(n, Set.of()).stream().anyMatch(k -> k != n)) continue;
            moved.put(n, e.getValue().iterator().next());
        }
        if (moved.isEmpty()) return Renumbered.none(text);
        Set<Integer> cited = new TreeSet<>();
        String out = renumberedMarks(text, moved, listLines, cited);
        List<String> lines = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : moved.entrySet())
            if (cited.contains(e.getKey()))
                lines.add("citations: the writer's own list called [" + e.getKey() + "] the page that is reference [" + e.getValue() + "]: its citations of [" + e.getKey() + "] were renumbered [" + e.getValue() + "]");
        return new Renumbered(out, moved, lines);
    }

    /**
     * The text with the moved numbers put in the cite check's own marks ({@link CiteCheck#BRACKET}), and in no bracket that is code (a
     * fenced block, a span between backticks), a picture's words or address, a link's own brackets or its address, a reference link's label
     * ("[spec][3]") or a link's definition ("[3]: https://…"); a mark before a footnote ("[3][^1]") or a parenthesis that is no address
     * ("[3](p. 4)") is a citation. Marks side by side ("[3][6]") are one run, a number said twice in a run
     * once; a number is written in the digits it was written in. {@code cited} gets each moved number found outside {@code listLines}.
     */
    static String renumberedMarks(String text, Map<Integer, Integer> moved, List<int[]> listLines, Set<Integer> cited) {
        boolean[] off = new boolean[text.length() + 1];
        int pos = 0; boolean fenced = false;
        for (String l : text.split("\n", -1)) {
            boolean fence = FENCE.matcher(l).find();
            if (fence || fenced) for (int i = pos; i < pos + l.length(); i++) off[i] = true;
            if (fence) fenced = !fenced;
            pos += l.length() + 1;
        }
        for (Pattern p : List.of(CODE_SPAN, PICTURE, LINK, DEFINITION)) { Matcher m = p.matcher(text); while (m.find()) for (int i = m.start(); i < m.end(); i++) off[i] = true; }
        List<int[]> marks = new ArrayList<>();
        Matcher b = CiteCheck.BRACKET.matcher(text);
        while (b.find()) {
            int s = b.start(), e = b.end();
            if (off[s]) continue;
            boolean afterMark = !marks.isEmpty() && marks.get(marks.size() - 1)[1] == s;
            if (s > 0 && text.charAt(s - 1) == ']' && !afterMark) continue;   // "[spec][3]": a reference link's label
            if (e + 1 < text.length() && text.charAt(e) == '(' && AN_ADDRESS.matcher(text).region(e + 1, text.length()).lookingAt()) continue;   // "[3](https://…)": a link's words
            if (e + 1 < text.length() && text.charAt(e) == '[' && text.charAt(e + 1) != '^' && !CiteCheck.BRACKET.matcher(text).region(e, text.length()).lookingAt()) continue;   // "[3][spec]": a link's words; "[3][^1]" is a citation and a footnote
            marks.add(new int[]{s, e});
        }
        StringBuilder out = new StringBuilder();
        int copied = 0, i = 0;
        while (i < marks.size()) {
            int j = i;
            while (j + 1 < marks.size() && text.substring(marks.get(j)[1], marks.get(j + 1)[0]).matches("[ \\t]*")) j++;
            int s = marks.get(i)[0], e = marks.get(j)[1];
            boolean inList = false; for (int[] r : listLines) if (s >= r[0] && s <= r[1]) inList = true;
            String run = text.substring(s, e), now = renumbered(run, moved);
            if (!inList && !now.equals(run)) { Matcher n = NUMBER.matcher(run); while (n.find()) { int v = Integer.parseInt(CiteCheck.plainMarks(n.group())); if (moved.containsKey(v)) cited.add(v); } }
            out.append(text, copied, s).append(now);
            copied = e; i = j + 1;
        }
        return out.append(text.substring(copied)).toString();
    }

    /** One run of citation marks with the moved numbers put in their place, written in the digits they were written in; a number said twice in the run once. */
    static String renumbered(String marks, Map<Integer, Integer> moved) {
        boolean any = false;
        Matcher nm = NUMBER.matcher(marks);
        while (nm.find()) if (moved.containsKey(Integer.parseInt(CiteCheck.plainMarks(nm.group())))) { any = true; break; }
        if (!any) return marks;
        Set<Integer> seen = new HashSet<>();
        StringBuilder out = new StringBuilder();
        Matcher one = CiteCheck.BRACKET.matcher(marks);
        int last = 0;
        while (one.find()) {
            String inner = one.group(1), between = marks.substring(last, one.start());
            String open = marks.substring(one.start(), one.start(1)), close = marks.substring(one.end(1), one.end());
            Matcher sep = SEPARATOR.matcher(inner);
            String joiner = sep.find() ? sep.group() : ", ";
            List<String> kept = new ArrayList<>();
            Matcher n = NUMBER.matcher(inner);
            while (n.find()) {
                int was = Integer.parseInt(CiteCheck.plainMarks(n.group())), now = moved.getOrDefault(was, was);
                if (seen.add(now)) kept.add(n.group().chars().anyMatch(c -> c >= '０' && c <= '９') ? wide(now) : String.valueOf(now));
            }
            if (!kept.isEmpty()) out.append(out.isEmpty() ? "" : between).append(open).append(String.join(joiner, kept)).append(close);
            last = one.end();
        }
        return out.toString();
    }

    private static final Pattern SEPARATOR = Pattern.compile("\\s*[,;、，；]\\s*");

    /** A number in full-width digits, as a writer of Japanese or Chinese writes it. */
    static String wide(int n) { StringBuilder b = new StringBuilder(); for (char c : String.valueOf(n).toCharArray()) b.append((char) ('０' + (c - '0'))); return b.toString(); }

    /** The section of what the library left for later, written by the library: each sub-question the run could not afford, with the reason. */
    public static String openSection(List<String> open, boolean headingAlready) { return openSection(open, List.of(), headingAlready); }

    /**
     * The section's lines: the sub-goals pursued now first ("pursued now as home: …"), then every question left for later, each with
     * its reason — an entry that carries its own (filed for later, for you to answer, pursued late) stands as it is, the rest were the
     * sub-questions the budget could not afford.
     */
    public static String openSection(List<String> open, List<String> pursuedNow, boolean headingAlready) {
        StringBuilder b = new StringBuilder();
        if (!headingAlready) b.append("## ").append(OPEN_HEADING).append("\n\nQuestions this run left for later, each with why.\n\n");
        else b.append("The library adds the sub-questions the run could not afford:\n\n");
        for (String q : pursuedNow) b.append("- ").append(q).append("\n");
        for (String q : open) b.append("- ").append(q).append(saysWhy(q) ? "" : " — not researched this run: the budget ran out before it.").append("\n");
        return b.toString().stripTrailing();
    }

    /** An open question written with its own reason by the brain's decisions. */
    static boolean saysWhy(String q) {
        String l = q.toLowerCase(Locale.ROOT);
        return l.startsWith("filed for later:") || l.startsWith("for you to answer:") || l.startsWith("pursued late");
    }
}
