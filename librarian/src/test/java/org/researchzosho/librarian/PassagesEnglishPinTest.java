package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * English does not change: every passage picker and passage rule, given a sentence, a quote or terms in plain English letters, returns
 * character for character what it returned before the pickers and rules learned the languages that do not space their words. The outputs
 * of a corpus of pages and sentences of the test's own making (made-up places and facts) are hashed, and each hash is the one the code
 * gave before that change (dev feac21d0): one character of any output that differs fails the test, and names the function and the case.
 *
 * <p>One picker changed on purpose (2026-12-03): what a sentence in Latin letters is shown of a long page ({@link CiteCheck#excerpt}) is
 * taken by its pieces, as for the other scripts, and no longer by its words of five letters or more at the first two places each stands.
 * Its cases left the pin; in their place, pages where the old picker missed what was asked for and the new one shows it, and the corpus's
 * facts that the old one showed, which the new one shows too. Every other function and case is pinned as it was.
 */
class PassagesEnglishPinTest {
    static final ObjectMapper J = new ObjectMapper();

    /** A long page: the lead, sections, a table, abbreviations, parentheses, a sentence of more than sixty words, the opening date far from the head. */
    static final String BRIDGE;
    static {
        StringBuilder b = new StringBuilder();
        b.append("The Calder Strait Bridge is a suspension bridge that crosses the Calder Strait between the port of Westmere and the island of Holm. ")
         .append("It has a total length of 3,911 metres and a central span of 1,991 metres, the longest of its kind in the region.\n\n")
         .append("== Name ==\n\n")
         .append("The bridge is often called the Pearl Bridge, a name chosen by a public vote in the province (e.g. on posters and timetables). ")
         .append("The operator does not use the name in its own documents.\n\n");
        for (int i = 1; i <= 6; i++)
            b.append("== Section ").append(i).append(" ==\n\nThe strait carries heavy shipping traffic, approx. ").append(1000 + i * 137)
             .append(" vessels a day, and the currents reach 4.5 knots at the narrows. Fog closes the crossing on some winter mornings, and the wind ")
             .append("gauges on the towers report gusts above 30 metres per second during the autumn storms. Section ").append(i)
             .append(" of the survey describes the sea floor, the anchorages and the cable saddles in detail.\n\n");
        b.append("== Construction ==\n\n")
         .append("Construction began in May 1988 after a decade of surveys, and the two main towers rose to 298.3 metres above the sea. ")
         .append("An earthquake in January 1995 moved the towers apart and lengthened the central span by about one metre, which is why the span is now 1,991 metres rather than the 1,990 metres in the design, ")
         .append("and the engineers who measured the shift after the earthquake recorded it in the survey of the following spring, together with the readings of the strain gauges on the cables, the anchorage settlement and the deck camber at the quarter points of the span.\n\n")
         .append("Year | Event | Cost\n1988 | Construction begins | 120 billion\n1995 | Earthquake moves the towers | 15 billion\n1998 | Opening | 500 billion\n\n")
         .append("== Opening ==\n\n")
         .append("The bridge was opened to traffic on 5 April 1998, after nearly ten years of construction. The toll for a car was 2,300 at first and has been lowered twice since. ")
         .append("Dr. Ames of the harbour board (who is not named elsewhere) said the opening changed the island's trade.\n\n")
         .append("== Effects ==\n\n")
         .append("Since the opening, fresh fish from the island reaches the morning markets of Westmere, and the ferry services across the strait have been reduced from forty sailings a day to six.\n");
        BRIDGE = b.toString();
    }

    /** A page of middle length with a list and a quotation. */
    static final String MILL = "The Harrow Mill is a tide mill on the estuary of the river Lune, built in 1764 and worked until 1911.\n\n"
            + "The mill wheel is 6.1 metres across and drove four pairs of stones. The miller's ledger records 2,140 sacks of flour in the year 1801, "
            + "the most in any year of its working life.\n\n"
            + "- The pond holds water from the rising tide.\n- A sluice gate closes at high water.\n- The wheel turns as the tide falls.\n\n"
            + "A visitor wrote in 1832 that \"the whole building trembles when the wheel turns at full speed\", and the mill trust quotes it on its boards. "
            + "The trust restored the wheel between 1998 and 2004 at a cost of 340,000, and the mill grinds flour again on summer weekends.\n\n"
            + "In 1911 a storm broke the sluice gate, and the owners closed the mill rather than repair it. The building stood empty until the trust bought it in 1987.";

    /** A page with headings, a sentence that ends in an abbreviation, and numbers written several ways. */
    static final String CANAL;
    static {
        StringBuilder b = new StringBuilder("The Fenwick Canal joins the river Tame to the coast at Saltby. It is 42 km long and has 17 locks.\n\n");
        for (int i = 0; i < 12; i++)
            b.append("Lock ").append(i + 1).append(" lifts boats by ").append(2 + i % 4).append(".").append(i % 10).append(" metres. Its keepers' cottage was built of local stone, ")
             .append("and its gates were renewed in ").append(1950 + i * 5).append(". The towpath beside it is open to walkers and cyclists all year.\n");
        b.append("\nThe canal carried 1.2 million tonnes of coal in 1890, its busiest year. Traffic fell after the railway reached Saltby in 1901, ")
         .append("and the last commercial boat passed in 1963. The canal society reopened the top six locks in 2012, cf. the society's annual report, vol. 12, pp. 4-9.\n\n")
         .append("Today the canal is used by pleasure boats; about 3 400 boats pass through the lowest lock each summer.");
        CANAL = b.toString();
    }

    static final String SHORT = "The Orme lighthouse stands on a cliff 92 metres above the sea. It was first lit in 1862, and its light can be seen 21 nautical miles away.";

    static final Map<String, String> PAGES = new LinkedHashMap<>();
    static { PAGES.put("bridge", BRIDGE); PAGES.put("mill", MILL); PAGES.put("canal", CANAL); PAGES.put("short", SHORT); }

    /** Sentences and claims: copies, paraphrases, numbers on the page and not, topic only, unrelated, with citations. */
    static final List<String> SENTENCES = List.of(
            "The Calder Strait Bridge has a central span of 1,991 metres.",
            "The bridge was opened to traffic on 5 April 1998, after nearly ten years of construction.",
            "When did the Calder Strait Bridge open, and how long is its central span?",
            "The bridge opened in 1998 [1].",
            "An earthquake in January 1995 moved the towers apart and lengthened the central span by about one metre (https://example.org/calder).",
            "The Calder Strait Bridge is painted green and was designed by a famous engineer.",
            "The ferry services across the strait have been reduced from forty sailings a day to six [2].",
            "The mill wheel is 6.1 metres across and drove four pairs of stones.",
            "The Harrow Mill was built in 1764 and worked until 1911 [1][3].",
            "A visitor wrote that the whole building trembles when the wheel turns at full speed.",
            "The canal carried 1.2 million tonnes of coal in 1890, its busiest year.",
            "About 3,400 boats pass through the lowest lock each summer.",
            "The Fenwick Canal is 42 km long and has 17 locks; the canal society reopened the top six locks in 2012.",
            "According to the harbour board (example.org), the opening changed the island's trade.",
            "The Orme lighthouse was first lit in 1862.",
            "Lighthouses guide ships at night.",
            "The strait carries heavy shipping traffic and fog closes the crossing on some winter mornings.",
            "the the the and of in on at",
            "The bridge links the port of Westmore to the island of Holm.");

    /** What a model might copy as a passage: word for word, with a mark or a bracket left out, joined halves, made up. */
    static final List<String> QUOTES = List.of(
            "The bridge was opened to traffic on 5 April 1998",
            "It has a total length of 3,911 metres and a central span of 1,991 metres",
            "which is why the span is now 1,991 metres rather than the 1,990 metres in the design",
            "Dr. Ames of the harbour board said the opening changed the island's trade",
            "The bridge was opened to traffic on 5 April 1998. The toll for a car was 2,300 at first",
            "the whole building trembles when the wheel turns at full speed",
            "The miller's ledger records 2,140 sacks of flour in the year 1801",
            "the bridge was finished in the spring of 1999 by a team of divers",
            "Year | Event | Cost",
            "none",
            "");

    static final List<String> TERMS = List.of("calder strait bridge opening date", "central span length", "Harrow Mill ledger flour 1801", "coal tonnes 1890",
            "lowest lock boats summer", "what is the toll", "the of and", "fenwick canal");

    static final List<CiteCheck.Ref> REFS = List.of(new CiteCheck.Ref(1, "https://example.org/calder", "", "Calder Strait Bridge"),
            new CiteCheck.Ref(2, "https://example.net/ferries", "", "Ferries of the strait"), new CiteCheck.Ref(3, "https://example.com/mill", "", "Harrow Mill"));

    /** Report-like texts: headings, a sources list, abbreviations, citations of every kind, markdown links. */
    static final List<String> TEXTS = List.of(
            "## Answer\n\nThe bridge opened on 5 April 1998 (https://example.org/calder). Its central span is 1,991 metres [1]. "
                    + "According to the harbour board (example.org), the opening changed trade, e.g. the fish markets. The ferries were cut to six a day [2][1].\n\n"
                    + "## Sources\n\n[1] https://example.org/calder\n[2] https://example.net/ferries",
            "The mill was built in 1764 [3]. It is a tide mill on the Lune, cf. the trust's guide. Dr. Ames said so. "
                    + "The [mill's page](https://example.com/mill) says it ground flour until 1911. Was it rebuilt? Yes! In 2004 [3].",
            "- The canal is 42 km long [1].\n- It has 17 locks (Fenwick Canal Society, 2012).\n\nOne line with no citation at all.\n[1] https://example.org/canal");

    /** What a writer model might write for the quick answer, and what a proposal might be. */
    static final List<String> RAWS = List.of(
            "The Calder Strait Bridge opened on 5 April 1998 [1].\nIts central span is 1,991 metres [1][2].\n- The total length is 3,911 metres [2].\nOpen: the sources do not give the toll today [1].",
            "**The mill was built in 1764 [3].**\n1. It worked until 1911 [3].\nShort [1].\nSources:\nOpen: none",
            "Calder bridge opening 1998\nCalder Strait Bridge central span\nWhen did the Calder Strait Bridge open?\n- bridge\n\"strait crossing history toll fares\"");

    static final List<String> DRAFTS = List.of(
            "The bridge opened on 5 April 1998 [1]. Its central span is 1,991 metres [2].\nA label\n\nSources:\n[1] https://example.org/calder\n2. https://example.net/ferries",
            "The mill ground flour until 1911 ([trust page](https://example.com/mill)). The wheel is 6.1 metres across (https://example.com/mill).\nIt has four pairs of stones.");

    /** Every output of every picker and rule on the corpus, by function and case, as text. */
    static Map<String, String> outputs() throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        Method web = Class.forName("org.researchzosho.tools.WebFetchTool").getDeclaredMethod("excerpt", String.class, String.class);
        web.setAccessible(true);
        for (Map.Entry<String, String> p : PAGES.entrySet()) {
            String page = p.getValue(), pn = p.getKey();
            for (int s = 0; s < SENTENCES.size(); s++) {
                String sentence = SENTENCES.get(s), k = pn + "#s" + s;
                for (int n : new int[]{3, 5, 8}) out.put("overlapInSource|" + k + "|" + n, String.valueOf(CiteCheck.overlapInSource(sentence, page, n)));
                out.put("mechanical|" + k, CiteCheck.mechanical(sentence, page));
                out.put("numbersInSource|" + k, String.valueOf(CiteCheck.numbersInSource(sentence, page)));
                out.put("pageOwn(claim)|" + k, CiteCheck.pageOwn(page, null, sentence));
                List<int[]> runs = CiteCheck.Aligned.of(page).runs(sentence, CiteCheck.RUN_WORDS);
                List<String> rs = new ArrayList<>();
                for (int[] r : runs) rs.add(Arrays.toString(r));
                out.put("runs|" + k, rs.toString());
                out.put("bestAround|" + k, CiteCheck.bestAround(page, runs, sentence, CiteCheck.PASSAGE_COVERS) + "|" + CiteCheck.bestAround(page, runs, sentence, 0));
                for (int q = 0; q < QUOTES.size(); q++) out.put("pageOwn|" + k + "#q" + q, CiteCheck.pageOwn(page, QUOTES.get(q), sentence));
            }
            for (int q = 0; q < QUOTES.size(); q++) {
                String k = pn + "#q" + q;
                out.put("wordForWord|" + k, String.valueOf(CiteCheck.wordForWord(QUOTES.get(q), page)));
                for (int n : new int[]{3, 5}) out.put("overlapInSource(quote)|" + k + "|" + n, String.valueOf(CiteCheck.overlapInSource(QUOTES.get(q), page, n)));
            }
            for (int t = 0; t < TERMS.size(); t++) out.put("webExcerpt|" + pn + "#t" + t, page.length() < 900 ? "short" : (String) web.invoke(null, page + "\n\n" + page + "\n\n" + page, TERMS.get(t)));
            for (String phrase : List.of("1,991 metres", "5 April 1998", "four pairs", "17 locks", "nautical")) {
                int at = page.indexOf(phrase);
                if (at >= 0) for (int most : new int[]{8, 60}) out.put("around|" + pn + "|" + phrase + "|" + most, CiteCheck.around(page, at, at + phrase.length(), most));
            }
            List<ClaimCheck.Source> cited = List.of(new ClaimCheck.Source(1, "https://example.org/" + pn, pn, page));
            for (int s = 0; s < SENTENCES.size(); s++) {
                out.put("nearMiss|" + pn + "#s" + s, String.valueOf(ClaimCheck.nearMiss(SENTENCES.get(s), cited)));
                out.put("unbacked|" + pn + "#s" + s, String.valueOf(ClaimCheck.unbacked(SENTENCES.get(s), cited)));
            }
        }
        for (int s = 0; s < SENTENCES.size(); s++) {
            String sentence = SENTENCES.get(s);
            out.put("numbers|s" + s, CiteCheck.numbers(sentence).toString());
            out.put("markers|s" + s, CiteCheck.markers(sentence, false) + "|" + CiteCheck.markers(sentence, true));
            out.put("withoutCitations|s" + s, CiteCheck.withoutCitations(sentence, REFS));
            out.put("said|s" + s, String.valueOf(CiteCheck.said(sentence, REFS)));
            out.put("split|s" + s, CiteCheck.split(sentence, REFS) + "|" + CiteCheck.split(sentence, REFS, true));
            out.put("statements|s" + s, CiteCheck.statements(sentence).toString());
            out.put("wordForWord(self)|s" + s, String.valueOf(CiteCheck.wordForWord(sentence, sentence)));
        }
        for (int t = 0; t < TEXTS.size(); t++) {
            String text = TEXTS.get(t);
            out.put("sentences|t" + t, CiteCheck.sentences(text).toString());
            out.put("statements|t" + t, CiteCheck.statements(text).toString());
            for (String sentence : CiteCheck.sentences(text)) out.put("split|t" + t + "|" + sentence.strip(), CiteCheck.split(sentence.strip(), REFS) + "|" + CiteCheck.split(sentence.strip(), REFS, true));
        }
        for (int r = 0; r < RAWS.size(); r++) {
            out.put("parse|r" + r, QuickAnswer.parse(RAWS.get(r), 3).toString());
            out.put("proposals|r" + r, QuickAnswer.proposals(RAWS.get(r), "When did the Calder Strait Bridge open?").toString());
        }
        for (int d = 0; d < DRAFTS.size(); d++) out.put("draft|d" + d, Verify.read(DRAFTS.get(d), null).toString());
        ArrayNode given = J.createArrayNode(); given.add("https://example.org/calder"); given.add("https://example.net/ferries");
        out.put("draft(given)|d0", Verify.read(DRAFTS.get(0), given).toString());
        return out;
    }

    static String hash(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
    }

    /** The hashes the code gave before the change, by function and case: one line each, "function|case=hash". */
    static final String BEFORE = "passages-english-before.txt";

    @Test
    void everyPickerAndRuleGivesEnglishWhatItGaveBefore() throws Exception {
        Map<String, String> before = new LinkedHashMap<>();
        try (InputStream in = PassagesEnglishPinTest.class.getResourceAsStream(BEFORE)) {
            assertNotNull(in, BEFORE);
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).strip().split("\n")) { int at = line.lastIndexOf('='); before.put(line.substring(0, at), line.substring(at + 1)); }
        }
        Map<String, String> now = outputs();
        assertEquals(before.keySet(), now.keySet(), "the same cases");
        List<String> differ = new ArrayList<>();
        for (Map.Entry<String, String> e : now.entrySet()) if (!hash(e.getValue()).equals(before.get(e.getKey()))) differ.add(e.getKey());
        assertEquals(List.of(), differ, "outputs that differ from before, by function and case");
        assertTrue(now.size() > 1500, "a corpus of some size: " + now.size());
    }

    // ---- the picker for a sentence in Latin letters (2026-12-03) ----

    /** The picker as it was until 2026-12-03 for a sentence in Latin letters (dev e54cae50), word for word: the instrument the cases below are read against. */
    static String before(String source, String sentence, int chars) {
        if (source.length() <= chars) return source;
        List<String> words = new ArrayList<>();
        Matcher w = Pattern.compile("[\\p{L}\\p{N}]{5,}").matcher(sentence.toLowerCase(Locale.ROOT));
        while (w.find()) words.add(w.group());
        String lower = source.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(source.substring(0, 800)).append("\n…\n");
        Set<Integer> starts = new TreeSet<>();
        for (String word : words) {
            int i = lower.indexOf(word);
            int hits = 0;
            while (i >= 0 && hits++ < 2) { starts.add(Math.max(0, i - 400)); i = lower.indexOf(word, i + 1); }
        }
        int last = -1;
        for (int s : starts) {
            if (s < last) continue;
            sb.append(source, s, Math.min(source.length(), s + 900)).append("\n…\n");
            last = s + 900;
            if (sb.length() > chars) break;
        }
        return sb.toString();
    }

    /**
     * An encyclopedia's page as the library reads it once its HTML is text: the title, the page's tools and a note, the infobox as rows of
     * cells ({@code rows}), the lead ({@code lead}), then sections that name the bridge again and again ({@code sections}, each with
     * {@code extra} in its middle when given).
     */
    static String encyclopedia(List<String> rows, String lead, int sections, Map<Integer, String> extra) {
        StringBuilder b = new StringBuilder("Calder Strait Bridge\n\n38 languages\n\nArticle Talk\n\nRead Edit View history\n\nTools\n\nFrom the encyclopedia\n\n")
                .append("For other uses, see Calder Strait Bridge (disambiguation).\n\nCalder Strait Bridge | \n[picture: The Calder Strait Bridge from the Westmere shore] | \n");
        for (String r : rows) b.append(r).append(" | \n");
        b.append("\n").append(lead).append("\n\n");
        for (int i = 1; i <= sections; i++) {
            b.append("== Part ").append(i).append(" ==\n\nThe Calder Strait Bridge carries the Westmere Expressway across the Calder Strait. Engineers of the Calder Strait Bridge ")
             .append("survey its cables, its towers and its deck every spring, and the bridge authority publishes the readings. ");
            if (extra.containsKey(i)) b.append(extra.get(i)).append(' ');
            b.append("Traffic on the bridge is heavy on summer weekends, and the strait below the bridge is one of the busiest shipping lanes of the region.\n\n");
        }
        return b.toString();
    }

    static final List<String> ROWS = List.of("Coordinates | 34°37′N 135°01′E", "Carries | Six lanes of the Westmere Expressway", "Crosses | Calder Strait", "Locale | Westmere and Holm",
            "Official name | Calder Strait Bridge", "Maintained by | Calder Bridge Authority", "Design | Suspension bridge", "Material | Steel", "Total length | 3,911 metres",
            "Width | 35.5 metres", "Height | 298.3 metres (towers)", "Longest span | 1,991 metres", "Clearance below | 65.7 metres", "Designer | Calder Bridge Authority engineers",
            "Construction start | May 1988", "Construction end | March 1998", "Construction cost | 500 billion", "Daily traffic | 23,000 vehicles", "Toll | 2,300 for a car");

    /** One case: what is asked, the page, what of it answers. */
    record Asked(String name, String sentence, String page, String needle) { }

    static List<Asked> asked() {
        String lead = "The Calder Strait Bridge is a suspension bridge across the Calder Strait between the port of Westmere and the island of Holm. "
                + "Opened on 5 April 1998, the Calder Strait Bridge had the longest central span of any suspension bridge for twenty-four years.";
        String plainLead = "The Calder Strait Bridge is a suspension bridge across the Calder Strait between the port of Westmere and the island of Holm.";
        List<String> withOpened = new ArrayList<>(ROWS); withOpened.add("Opened | 5 April 1998"); withOpened.add("Replaces | The Westmere ferry");
        String q = "When did the Calder Strait Bridge open?";
        return List.of(
                // the lead says it, after the page's tools and an infobox that names the bridge (the Brooklyn Bridge's page, 2026-12-03)
                new Asked("the lead, after a menu", q, encyclopedia(ROWS, lead, 20, Map.of()), "Opened on 5 April 1998"),
                // a section far down says it
                new Asked("far down", q, encyclopedia(ROWS, plainLead, 20, Map.of(17, "The Calder Strait Bridge was opened to traffic on 5 April 1998, after ten years of work.")), "opened to traffic on 5 April 1998"),
                // a row of the infobox says it, and nothing else does
                new Asked("a table row", q, encyclopedia(withOpened, plainLead, 20, Map.of()), "Opened | 5 April 1998"),
                // a sentence that shares only a short word with the question says it: "open"
                new Asked("a short word only", q, encyclopedia(ROWS, plainLead, 20, Map.of(12, "It was opened on 5 April 1998.")), "It was opened on 5 April 1998"));
    }

    @Test
    void whatIsAskedForIsShownWhereTheOldPickerMissedIt() {
        List<String> faults = new ArrayList<>();
        for (Asked a : asked()) {
            assertTrue(a.page().length() > 8000, a.name() + ": a long page: " + a.page().length());
            for (int chars : new int[]{8000, 6000}) {   // what a quick answer keeps of a page; what a local judge reads
                String old = before(a.page(), a.sentence(), chars), now = CiteCheck.excerpt(a.page(), a.sentence(), chars);
                if (old.contains(a.needle())) faults.add(a.name() + " at " + chars + ": the old picker showed it already, so the case shows nothing");
                if (!now.contains(a.needle())) faults.add(a.name() + " at " + chars + ": not shown: " + now);
                // only the windows that hold at least half of what the best one holds: the head and the passage, not a page's worth of near misses
                if (now.length() > 3000) faults.add(a.name() + " at " + chars + ": " + now.length() + " characters shown");
            }
        }
        assertEquals(List.of(), faults);
        // the pieces: a short word that says something counts, a function word does not, a number does, an ending is passed over
        assertEquals(List.of(" calde", " strai", " bridg", " open"), CiteCheck.latinPieces("When did the Calder Strait Bridge open?"));
        assertEquals(List.of(" towe", " 298", " metr", " tall"), CiteCheck.latinPieces("Are the towers 298 metres tall?"));
        assertEquals(List.of(" open", " 1998"), CiteCheck.latinPieces("It was opened in 1998."));
        assertEquals(List.of(" pont", " ouver"), CiteCheck.latinPieces("Quand le pont a-t-il été ouvert ?").subList(0, 2), "French: quand, le, il, ete are none");
        assertEquals(List.of(), CiteCheck.latinPieces("the the the and of in on at"));
    }

    @Test
    void whatTheOldPickerShowedOfTheCorpusTheNewOneShowsToo() {
        // each sentence of the corpus with the fact of its page it is about, where there is one
        Map<Integer, String> fact = Map.ofEntries(Map.entry(0, "a central span of 1,991 metres"), Map.entry(1, "opened to traffic on 5 April 1998"), Map.entry(2, "5 April 1998"),
                Map.entry(3, "5 April 1998"), Map.entry(4, "An earthquake in January 1995 moved the towers apart"), Map.entry(6, "reduced from forty sailings a day to six"),
                Map.entry(7, "The mill wheel is 6.1 metres across"), Map.entry(8, "built in 1764 and worked until 1911"), Map.entry(10, "1.2 million tonnes of coal in 1890"),
                Map.entry(11, "about 3 400 boats"), Map.entry(12, "reopened the top six locks in 2012"), Map.entry(14, "It was first lit in 1862"),
                Map.entry(16, "Fog closes the crossing on some winter mornings"), Map.entry(18, "the port of Westmere and the island of Holm"));
        List<String> lost = new ArrayList<>();
        int shownBefore = 0;
        for (Map.Entry<String, String> p : PAGES.entrySet())
            for (Map.Entry<Integer, String> f : fact.entrySet())
                for (int chars : new int[]{2000, 3000, 6000}) {
                    String page = p.getValue(), sentence = SENTENCES.get(f.getKey());
                    if (!page.contains(f.getValue()) || !before(page, sentence, chars).contains(f.getValue())) continue;
                    shownBefore++;
                    if (!CiteCheck.excerpt(page, sentence, chars).contains(f.getValue())) lost.add(p.getKey() + " #s" + f.getKey() + " at " + chars);
                }
        assertTrue(shownBefore > 20, "the old picker showed facts of the corpus to read against: " + shownBefore);
        assertEquals(List.of(), lost, "facts the old picker showed and the new one does not");
    }

    /** The hashes of now, one line each, as the resource file {@link #BEFORE} holds them: what the file was made with, from the code before the change. */
    public static void main(String[] a) throws Exception {
        for (Map.Entry<String, String> e : outputs().entrySet()) System.out.println(e.getKey() + "=" + hash(e.getValue()));
    }
}
