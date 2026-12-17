package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A search with a long text: a claim's title and text as the review compares it with the shelves, a long question, a pasted paragraph.
 * Since 0.8.5 a search asks each word in every form, in the English fields and in the fields of each language the library holds, and ranks
 * the words that stand near each other, so a text of a few dozen words asked Lucene for more clauses than it takes in one query (1,024),
 * and the search failed with "Query contains too many nested clauses": on the libraries where it was seen the review of every report
 * failed with it, after a run and at night. Made-up texts of the length of a real claim, in English, German and Japanese.
 */
class LongTextSearchTest {

    private static final ObjectMapper M = new ObjectMapper();

    /** A claim's title and its text as the review searches them, joined by a space: 74 words. */
    static final String ENGLISH = "The harbour ferry between the two island towns ran on a reduced winter timetable in 2019"
            + " According to the operator's annual report, the harbour ferry between the two island towns ran four crossings a day instead of nine"
            + " from November 2019 to March 2020, because one of its two vessels was out of service for an engine refit at the mainland shipyard,"
            + " and the council paid for a replacement bus link during the storms.";

    /** The same in German: 66 words. */
    static final String GERMAN = "Die Fähre zwischen den beiden Inselstädten fuhr im Winter 2019 nach einem verkürzten Fahrplan"
            + " Laut dem Jahresbericht des Betreibers fuhr die Hafenfähre zwischen den beiden Inselstädten von November 2019 bis März 2020 nur"
            + " viermal statt neunmal am Tag, weil eines der beiden Schiffe wegen einer Überholung der Motoren in der Werft auf dem Festland"
            + " ausfiel, und die Gemeinde bezahlte während der Stürme eine Busverbindung als Ersatz.";

    /** The same in Japanese: 170 characters, about 80 words. */
    static final String JAPANESE = "二つの島の町を結ぶ港のフェリーは2019年の冬に減便ダイヤで運航された"
            + " 運航会社の年次報告書によると、二つの島の町を結ぶ港のフェリーは、2019年11月から2020年3月まで、一日九便ではなく四便だけを運航した。"
            + "二隻のうち一隻が本土の造船所でエンジンの改修のために運航を離れていたためであり、町議会は嵐の間、代わりのバス便の費用を負担した。";

    static final String FERRY = "F-0001-the-island-ferry-runs-fewer-crossings-in-winter", FAEHRE = "F-0002-die-inselfaehre-faehrt-im-winter-seltener",
            JA = "F-0003-shima-no-ferry", KEEPER = "F-0006-the-lighthouse-keeper-left-in-1962", REPORT = "I-0001-how-the-island-ferry-runs-in-winter";

    static Finding claim(String id, String title, String body) {
        return new Finding(id, title, List.of("transport--shipping"), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium, "model:test",
                "2026-11-01T10:00:00Z", "2026-11-01", Finding.Volatility.stable, "", List.of(new Finding.Source("https://example.org/" + id, "n/a", "a page")), List.of(), null, body + "\n");
    }

    /**
     * A library that holds claims, a report and a saved page in English, claims in German and in Japanese; with {@code everyLanguage}, a
     * claim in each other language that has word fields of its own (French, Spanish, Italian, Portuguese, Russian) besides.
     */
    static LibraryStore library(Path dir, boolean everyLanguage) throws Exception {
        LibraryStore store = new LibraryStore(dir); store.init();
        store.write(claim(FERRY, "The island ferry runs fewer crossings in winter", "The harbour ferry between the island towns runs a reduced winter timetable when a vessel is out of service."));
        store.write(claim("F-0004-the-mainland-shipyard-refits-ferry-engines", "The mainland shipyard refits ferry engines", "Engine refits of the island ferries are done at the mainland shipyard over the winter."));
        store.write(claim("F-0005-the-council-pays-for-a-bus-link", "The council pays for a bus link in storms", "When storms stop the crossings, the council pays for a replacement bus link."));
        store.write(claim(KEEPER, "The lighthouse keeper left in 1962", "The last keeper of the north lighthouse left in 1962 and the light was automated."));
        store.write(claim(FAEHRE, "Die Inselfähre fährt im Winter seltener", "Im Winter fährt die Fähre zwischen den Inselstädten nach einem verkürzten Fahrplan, wenn ein Schiff in der Werft liegt."));
        store.write(claim("F-0007-die-werft-ueberholt-die-motoren", "Die Werft auf dem Festland überholt die Motoren", "Die Motoren der Fähren werden im Winter in der Werft auf dem Festland überholt."));
        store.write(claim(JA, "島のフェリーは冬に減便する", "島の町を結ぶフェリーは、冬に船が造船所で改修される間、減便ダイヤで運航される。"));
        if (everyLanguage) {
            store.write(claim("F-0008-le-ferry-de-l-ile", "Le ferry de l'île réduit ses traversées en hiver", "En hiver, le ferry entre les deux villes de l'île ne fait que quatre traversées par jour pendant que le navire est au chantier."));
            store.write(claim("F-0009-el-ferry-de-la-isla", "El ferry de la isla reduce sus travesías en invierno", "En invierno, el ferry entre las dos ciudades de la isla solo hace cuatro travesías al día mientras el barco está en el astillero."));
            store.write(claim("F-0010-il-traghetto-dell-isola", "Il traghetto dell'isola riduce le corse in inverno", "In inverno il traghetto tra le due città dell'isola fa soltanto quattro corse al giorno mentre la nave è nel cantiere."));
            store.write(claim("F-0011-a-balsa-da-ilha", "A balsa da ilha reduz as travessias no inverno", "No inverno, a balsa entre as duas cidades da ilha faz apenas quatro travessias por dia enquanto o navio está no estaleiro."));
            store.write(claim("F-0012-parom-na-ostrov", "Паром на остров зимой ходит реже", "Зимой паром между двумя городами острова делает только четыре рейса в день, пока судно стоит на верфи."));
        }
        store.write(new Investigation(REPORT, "How does the island ferry run in winter?", Finding.State.accepted, "model:test", "2026-11-02T10:00:00Z", List.of(), List.of(),
                "## Question\n\nHow does the island ferry run in winter?\n\n## Answer\n\nIn winter the harbour ferry between the two island towns runs a reduced timetable,"
                        + " four crossings a day, while one vessel is at the mainland shipyard for an engine refit.\n\n## Caveats\n\nThe timetable for 2020 was not found.\n"));
        RawCapture.capture(store, "https://example.org/lighthouses", "The north lighthouse stands on the headland above the harbour and was automated in 1962.", "The north lighthouse", "test", "");
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return store;
    }

    /** A paragraph a person pastes: the three claims, a long run of the library's common words, and a sentence about the lighthouse. */
    static String pasted() {
        StringBuilder b = new StringBuilder(ENGLISH).append(' ').append(GERMAN).append(' ').append(JAPANESE);
        for (int i = 0; i < 12; i++) b.append(" The ferry and the island and the harbour and the winter crossings and the storms and the council.");
        return b.append(" The keeper of the north lighthouse left in 1962.").toString();
    }

    /** A text of more different words than one query of Lucene's may hold at all: a table of figures pasted with its words. */
    static String table() {
        StringBuilder b = new StringBuilder("Crossings of the island ferry by month:");
        for (int i = 0; i < 1500; i++) b.append(" crossing ").append(10_000 + i * 7);
        return b.append(" The ferry ran fewer crossings in winter.").toString();
    }

    @Test
    void aClaimOfRealLengthInEnglishGermanOrJapaneseIsSearched(@TempDir Path tmp) throws Exception {
        List<String> said = new ArrayList<>();
        for (boolean every : new boolean[]{false, true}) {
            LibraryStore store = library(tmp.resolve(every ? "every" : "three"), every);
            LibrarianIndex index = new LibrarianIndex(store, Embeddings.none());
            for (String[] t : new String[][]{{"English", ENGLISH, FERRY}, {"German", GERMAN, FAEHRE}, {"Japanese", JAPANESE, JA}}) {
                for (boolean strict : new boolean[]{false, true}) {
                    LibrarianIndex.Budgeted b = index.budgeted(t[1], strict);
                    said.add((every ? "every language" : "en+de+ja") + (strict ? ", strict: " : ": ") + t[0] + " asks " + b.asGiven() + " clauses as given, "
                            + b.asked() + " as asked, by " + LibrarianIndex.units(b.words()).size() + " of its " + LibrarianIndex.units(t[1]).size() + " words");
                    assertTrue(b.asked() <= QueryBudget.limit(), t[0] + ": what is asked fits: " + b);
                    // the cause, counted: in a library that holds every language with fields of its own, the query as given is more than Lucene takes
                    if (every) assertTrue(b.asGiven() > QueryBudget.limit(), t[0] + ": " + b);
                }
                List<LibrarianIndex.Hit> hits = index.search(t[1], 4);   // as the review compares a claim with the shelves
                assertTrue(hits.stream().anyMatch(h -> h.id().equals(t[2])), t[0] + ": the claim on the same subject is among the hits: " + hits);
                assertFalse(index.searchStrict(t[1], 4, null, null).isEmpty(), t[0] + ": the desk finds what the library holds on it");
            }
        }
        System.out.println(String.join("\n", said));
    }

    /**
     * Short searches of the library's own words, in every language it holds: single words, pairs, threes, phrases in quotes, whole titles,
     * misspelt words. Each is asked exactly as it was given, the query as built before the budget, so it finds what it found before in the
     * same order. Compared on 2026-12-16 with the code before the budget, 298 such searches through eight looks (the search, the desk's,
     * the desk's kept to claims, one kept to reports, the list of reports with its matches, the words a report holds, the nearest word both
     * ways, explain): the same hits, order, scores and passages, line for line.
     */
    @Test
    void aShortSearchIsAskedExactlyAsGiven(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"), true);
        LibrarianIndex index = new LibrarianIndex(store, Embeddings.none());
        List<String> shorts = shortSearches(store);
        assertTrue(shorts.size() > 250, "searches: " + shorts.size());
        for (String q : shorts) for (boolean strict : new boolean[]{false, true}) {
            LibrarianIndex.Budgeted b = index.budgeted(q, strict);
            assertEquals(q, b.words(), "asked by its words as given");
            if (LibrarianIndex.units(q).isEmpty()) continue;   // "the": no word to ask, and no query, as before
            assertEquals(b.asGiven(), b.asked(), q);
            assertTrue(b.asked() <= QueryBudget.limit(), q);
        }
    }

    /** The short searches of {@link #aShortSearchIsAskedExactlyAsGiven}, made of the library's titles. */
    static List<String> shortSearches(LibraryStore store) {
        Set<String> q = new LinkedHashSet<>();
        List<String> texts = new ArrayList<>();
        for (Finding f : store.scanFindings().findings()) texts.add(f.title());
        texts.add("How does the island ferry run in winter?");
        texts.add("The north lighthouse");
        for (String t : texts) {
            String[] w = t.replaceAll("[?.,]", "").split("\\s+");
            q.addAll(List.of(w));
            for (int i = 0; i + 1 < w.length; i++) q.add(w[i] + " " + w[i + 1]);
            for (int i = 0; i + 2 < w.length; i++) q.add(w[i] + " " + w[i + 1] + " " + w[i + 2]);
            for (int i = 0; i + 1 < w.length; i += 2) q.add("\"" + w[i] + " " + w[i + 1] + "\"");
            q.add(t);
        }
        q.addAll(List.of("ferrys winter", "lighthose keeper", "harbor ferry timetable", "Fähren Winter", "フェリー 冬", "ferry 1962", "keeper's lighthouse",
                "island ferry crossings winter timetable shipyard council", "the", "a b c", "Garcia ferry", "\"mainland shipyard\" engines", "зимой паром", "traversées hiver ferry"));
        return new ArrayList<>(q);
    }

    /**
     * Every way a text reaches the index, with a text of any length: the review's and the desk's searches, a search kept to reports and the
     * list of reports, the words a report holds, the nearest word, the names that sound alike, the measurer's explain, and the library's
     * tools as a program calls them (search, ask, established, reports). None fails, and the searches, the search kept to reports, the
     * tool's search and the list of reports each find the claim or the report on the ferry.
     */
    @Test
    void aTextOfAnyLengthReachesTheIndexEveryWayWithoutTheError(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"), true);
        LibrarianIndex index = new LibrarianIndex(store, Embeddings.none());
        LibraryProtocol p = new LibraryProtocol(store);
        p.indexes = s -> new LibrarianIndex(s, Embeddings.none());
        Map<String, String> texts = new LinkedHashMap<>();
        texts.put("title", "The island ferry runs fewer crossings in winter");
        texts.put("question", "Why did the harbour ferry between the two island towns run only four crossings a day in the winter of 2019, and who paid for the bus link while its vessel was at the shipyard?");
        texts.put("English claim", ENGLISH);
        texts.put("German claim", GERMAN);
        texts.put("Japanese claim", JAPANESE);
        texts.put("pasted paragraph", pasted());
        texts.put("table", table());
        for (var t : texts.entrySet()) {
            String text = t.getValue(), what = t.getKey();
            assertFalse(index.search(text, 8).isEmpty(), what + ": search");
            index.searchStrict(text, 8, null, null);
            index.searchStrict(text, 8, null, "finding");
            index.searchIn(text, 8, null, null);
            LibrarianIndex.Found found = index.found(text, 20, null, Set.of("investigation"));
            assertFalse(found.hits().isEmpty(), what + ": the search kept to reports finds the report on the ferry");
            index.found(text, 20, null, Set.of("finding"));
            index.holdingEvery(text, List.of(FERRY, REPORT));
            index.nearByMeaning(text, List.of(FERRY, REPORT), null);
            index.respell(text);
            index.respell(text + " ferrys", true);   // a misspelt word beside the held ones: the nearest word is looked for with them
            index.soundsLike(text, List.of(), null, null);
            assertFalse(index.explain(text, 4).startsWith("unparseable"), what + ": explain");
            ObjectNode a = M.createObjectNode().put("query", text);
            assertTrue(p.search(a).path("hits").size() > 0, what + ": library_search");
            p.search(M.createObjectNode().put("query", text).put("kind", "reports"));
            p.askReading(M.createObjectNode().put("question", text));
            p.established(M.createObjectNode().put("claim", text));
            assertTrue(p.reports(M.createObjectNode().put("words", text)).toString().contains(REPORT), what + ": the list of reports names the report on the ferry");
        }
    }

    /**
     * A long text is asked by its most telling words: a rare word the library holds and a number it holds are kept, though they stand at the
     * end of a long run of common words, and the entries about them are found; the words asked are words of the text.
     */
    @Test
    void aLongTextIsAskedByItsMostTellingWords(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"), true);
        LibrarianIndex index = new LibrarianIndex(store, Embeddings.none());
        // forty more notes on the ferry, so that its words are common in this library as they are in one that has researched it: the
        // lighthouse is then what few entries hold
        for (int i = 0; i < 40; i++) {
            Finding note = claim(String.format("F-%04d-a-note-on-the-ferry", 100 + i), "A note on the ferry " + i, ENGLISH + " " + GERMAN + " " + JAPANESE);
            store.write(note); index.upsert(note);
        }
        String text = pasted();
        LibrarianIndex.Budgeted b = index.budgeted(text, false);
        assertTrue(b.asGiven() > QueryBudget.limit(), b.toString());
        List<String> asked = LibrarianIndex.units(b.words()), all = LibrarianIndex.units(text);
        assertTrue(all.containsAll(asked), "only words of the text are asked: " + asked);
        assertTrue(asked.size() < all.size(), "not all of them: " + asked.size() + " of " + all.size());
        assertTrue(asked.contains("lighthouse") && asked.contains("1962"), "the rare word and the number the library holds are kept: " + asked);
        assertTrue(index.search(text, 8).stream().anyMatch(h -> h.id().equals(KEEPER)), "the claim about the lighthouse is found by its words");
        // a table of figures the library does not hold: the words the library holds are asked before them
        LibrarianIndex.Budgeted t = index.budgeted(table(), false);
        assertTrue(LibrarianIndex.units(t.words()).containsAll(List.of("ferry", "crossings", "winter")), t.words().substring(0, Math.min(200, t.words().length())));
        assertTrue(index.search(table(), 8).stream().anyMatch(h -> h.id().equals(FERRY)), "the claim about the ferry is found");
    }

    private static LibrarianReview.Judge judge(String extractJson) {
        return new LibrarianReview.Judge() {
            @Override public String extract(String b) { return extractJson; }
            @Override public String compare(String c, String n) { return "{\"verdict\":\"independent\"}"; }
        };
    }

    /** Three claims of real length, each in its own language, as the reviewer's model reads them out of a report. */
    static String extracted(String source) {
        StringBuilder b = new StringBuilder("[");
        String[][] claims = {{"The harbour ferry ran on a reduced winter timetable in 2019", ENGLISH}, {"Die Fähre fuhr im Winter 2019 nach einem verkürzten Fahrplan", GERMAN},
                {"港のフェリーは2019年の冬に減便ダイヤで運航された", JAPANESE}};
        for (String[] c : claims) {
            if (b.length() > 1) b.append(',');
            ObjectNode o = M.createObjectNode().put("title", c[0]).put("claim", c[1]).put("claim_type", "extraction").put("confidence", "high").put("volatility", "slow");
            o.putArray("sources").add(source);
            b.append(o);
        }
        return b.append(']').toString();
    }

    /** The review of a report whose claims are as long as real ones, in a library of every language: each is compared with the shelves and filed. */
    @Test
    void theReviewFilesClaimsOfRealLength(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"), true);
        LibrarianIndex index = new LibrarianIndex(store, Embeddings.none());
        Investigation inv = Acquisitions.admit(store, index, "How did the island ferry run in the winter of 2019?",
                "## Answer\n\nIt ran four crossings a day. https://example.org/annual-report\n", "model:test");
        var out = new LibrarianReview(store, index, judge(extracted("https://example.org/annual-report")), "librarian:test").review(inv);
        assertEquals(3, out.keptDraft().size() + out.accepted().size(), out.toString());
        assertEquals(Finding.State.accepted, store.investigation(inv.id()).state(), "the report's review ended: " + out.problems());
    }

    /**
     * One claim whose comparison with the shelves fails leaves its report a draft: nothing of the report is given up for a failure that may
     * have passed by the next night, whose review takes the report again and files the claims it had not.
     */
    @Test
    void aReportOneOfWhoseClaimsCannotBeComparedIsTakenAgainTheNextNight(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"), false);
        // a search model that fails on the German claim alone: the search of that claim fails, as the long ones did
        Embeddings.Embedder failsOnOne = new Embeddings.Embedder() {
            @Override public float[] embed(String text) { return null; }
            @Override public float[] embedQuery(String text) { if (text.contains("Fahrplan")) throw new IllegalStateException("the search failed on this text"); return null; }
            @Override public String modelId() { return "none"; }
        };
        LibrarianIndex sound = new LibrarianIndex(store, Embeddings.none());
        Investigation inv = Acquisitions.admit(store, sound, "How did the island ferry run in the winter of 2019?",
                "## Answer\n\nIt ran four crossings a day. https://example.org/annual-report\n", "model:test");
        LibrarianReview.Judge judge = judge(extracted("https://example.org/annual-report"));
        String line = Crews.reviewDrafts(store, new LibrarianReview(store, new LibrarianIndex(store, failsOnOne), judge, "librarian:test"));
        assertTrue(line.contains("1 failed"), line);
        assertEquals(Finding.State.draft, store.investigation(inv.id()).state(), "the report waits for the next night");
        String log = Files.readString(store.root().resolve("catalog").resolve("crews.log"), StandardCharsets.UTF_8);
        assertTrue(log.contains("the search failed on this text"), log);
        Crews.reviewDrafts(store, new LibrarianReview(store, sound, judge, "librarian:test"));
        assertEquals(Finding.State.accepted, store.investigation(inv.id()).state());
        for (String title : List.of("Die Fähre fuhr im Winter 2019", "港のフェリーは2019年"))
            assertEquals(1, store.scanFindings().findings().stream().filter(f -> f.title().startsWith(title)).count(), "filed, and once: " + title);
    }

    /**
     * The night's review: a report whose review fails is said in the log with its id and stays a draft, and the reports after it are reviewed.
     * Before, the first such report ended the step with "FAILED" and left every report after it unreviewed.
     */
    @Test
    void oneReportWhoseReviewFailsLeavesTheOthersReviewedThatNight(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"), false);
        LibrarianIndex index = new LibrarianIndex(store, Embeddings.none());
        Investigation first = Acquisitions.admit(store, index, "Ferry timetables in the winter of 2019", "## Answer\n\nFour a day. https://example.org/timetable\n", "model:test");
        Investigation second = Acquisitions.admit(store, index, "Ferry crossings in the winter of 2020", "## Answer\n\nFour a day. https://example.org/annual-report\n", "model:test");
        assertTrue(first.id().compareTo(second.id()) < 0, "the night takes the first one first");
        LibrarianReview.Judge judge = new LibrarianReview.Judge() {
            @Override public String extract(String b) {
                if (b.contains("timetable")) throw new IllegalStateException("the reply could not be read");
                return extracted("https://example.org/annual-report");
            }
            @Override public String compare(String c, String n) { return "{\"verdict\":\"independent\"}"; }
        };
        String line = Crews.reviewDrafts(store, new LibrarianReview(store, index, judge, "librarian:test"));
        assertTrue(line.startsWith("1 draft investigation(s) reviewed") && line.contains("1 failed"), line);
        assertEquals(Finding.State.draft, store.investigation(first.id()).state(), "the one that failed stays a draft for the next night");
        assertEquals(Finding.State.accepted, store.investigation(second.id()).state(), "the one after it was reviewed");
        String log = Files.readString(store.root().resolve("catalog").resolve("crews.log"), StandardCharsets.UTF_8);
        assertTrue(log.lines().anyMatch(l -> l.contains("\treview\t") && l.contains(first.id() + ": FAILED") && l.contains("the reply could not be read")), log);
    }

    /**
     * What the fault left: a report it left a draft, one of whose claims a review that failed halfway had filed already. The next night's
     * review takes the report by itself, files the claims it had not, does not file the first one again, and lists it with the report.
     */
    @Test
    void aReportTheFaultLeftADraftIsTakenUpByTheNextNight(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp.resolve("lib"), true);
        LibrarianIndex index = new LibrarianIndex(store, Embeddings.none());
        Investigation inv = Acquisitions.admit(store, index, "How did the island ferry run in the winter of 2019?",
                "## Answer\n\nIt ran four crossings a day. https://example.org/annual-report\n", "model:test");
        // the claim the failed review had filed before the search of a long claim failed: written and indexed, not listed with the report
        Finding before = new Finding("F-0020-the-ferry-ran-four-crossings-a-day", "The ferry ran four crossings a day", List.of(), Finding.State.draft, Finding.ClaimType.extraction,
                Finding.Confidence.high, "model:test", "2026-12-01T03:00:00Z", "2019", Finding.Volatility.slow, "", List.of(new Finding.Source("https://example.org/annual-report", "n/a", "cited by " + inv.id())),
                List.of(), null, "The ferry ran four crossings a day in the winter of 2019.\n", new Finding.Triple("island ferry", "crossings per day", "four"), List.of());
        store.write(before); index.upsert(before);
        ObjectNode first = M.createObjectNode().put("title", before.title()).put("claim", "The ferry ran four crossings a day in the winter of 2019.").put("claim_type", "extraction")
                .put("confidence", "high").put("volatility", "slow");
        first.putArray("sources").add("https://example.org/annual-report");
        first.putObject("triple").put("subject", "island ferry").put("predicate", "crossings per day").put("object", "four");
        String extraction = "[" + first + "," + extracted("https://example.org/annual-report").substring(1);
        assertEquals(Finding.State.draft, store.investigation(inv.id()).state());
        String line = Crews.reviewDrafts(store, new LibrarianReview(store, index, judge(extraction), "librarian:test"));
        assertTrue(line.startsWith("1 draft investigation(s) reviewed"), line);
        Investigation after = store.investigation(inv.id());
        assertEquals(Finding.State.accepted, after.state());
        assertTrue(after.findings().contains(before.id()), "the claim filed before is listed with its report: " + after.findings());
        assertEquals(4, after.findings().size(), "it and the three long claims: " + after.findings());
        assertEquals(1, store.scanFindings().findings().stream().filter(f -> f.title().equals(before.title())).count(), "not filed twice");
    }
}
