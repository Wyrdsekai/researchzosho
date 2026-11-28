package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The words of an entry written in German, French, Spanish, Italian, Portuguese or Russian in fields of that language (0.8.5, WordForms), and
 * an index this version's English change made brought to them while the library answers: each entry looked at for its language from its
 * file; one in those languages written again with its vectors carried, every other one marked in place and not written again; nothing
 * asked of the search model; the fields every version reads as they were.
 */
class LanguageFieldsUpgradeTest {

    private static final ObjectMapper M = new ObjectMapper();
    static final String GERMAN = "F-0002-die-seiten-der-chronik", ENGLISH = "F-0001-the-oldest-ferry-was-built-in-1979",
            REPORT = "I-0001-skolko-mayakov-ostalos";

    /** A library whose index the English change made: every entry in the English fields, its language never looked at, a vector each. */
    static LibraryStore english(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(claim(ENGLISH, "The oldest ferry was built in 1979", "It still crosses the narrows every summer."));
        store.write(claim(GERMAN, "Die Seiten der Chronik", "Die Seiten der Chronik wurden im Archiv der Stadt gefunden und sind nun wieder gebunden."));
        Path page = RawCapture.capture(store, "https://example.org/de/buch", "Jede Seite des Buches wurde von Hand gebunden und liegt heute im Archiv der Stadt.", "Ein altes Buch", "test", "");
        Investigation inv = new Investigation(REPORT, "Сколько маяков осталось на северном побережье?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nСколько маяков осталось на северном побережье?\n\n## Answer\n\nНа северном побережье осталось три маяка, и все они работают без смотрителей.\n");
        store.write(inv);
        Analyzer english = LibrarianIndex.english();
        Analyzer an = new PerFieldAnalyzerWrapper(new CJKAnalyzer(), Map.of("text2", english, "title2", english, "qtext2", english, "stext2", english));
        try (Directory dir = FSDirectory.open(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(an).setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            for (String[] c : new String[][]{{ENGLISH, "The oldest ferry was built in 1979", "It still crosses the narrows every summer."},
                    {GERMAN, "Die Seiten der Chronik", "Die Seiten der Chronik wurden im Archiv der Stadt gefunden und sind nun wieder gebunden."}}) {
                Document d = entry(c[0], "finding", c[1], c[1] + "\n" + c[2]);
                d.add(new KnnFloatVectorField("vec", new float[]{0.6f, 0.8f}, VectorSimilarityFunction.COSINE));
                w.addDocument(d);
            }
            String name = page.getFileName().toString(), text = "Jede Seite des Buches wurde von Hand gebunden und liegt heute im Archiv der Stadt.";
            w.addDocument(entry(name, "raw", "Ein altes Buch — https://example.org/de/buch", "Ein altes Buch\nhttps://example.org/de/buch"));
            Document part = entry(name + "#1", "chunk", "Ein altes Buch — https://example.org/de/buch", "From Ein altes Buch (example.org), part 1/1.\n" + text);
            part.add(new StringField("parent", name, Field.Store.YES));
            part.add(new StoredField("snippet", text));
            part.add(new KnnFloatVectorField("vec", new float[]{0.28f, 0.96f}, VectorSimilarityFunction.COSINE));
            w.addDocument(part);
            ReportSections.Cut cut = ReportSections.of(inv);
            Document r = entry(REPORT, "investigation", inv.title(), inv.title() + "\n" + inv.body());
            r.add(new StringField("form", LibrarianIndex.REPORT_FORM, Field.Store.YES));
            r.add(new TextField("qtext", cut.title() + "\n" + cut.question(), Field.Store.NO));
            r.add(new TextField("qtext2", cut.title() + "\n" + cut.question(), Field.Store.NO));
            r.add(new StoredField("hash", ReportSections.hash(cut.asked())));
            r.add(new KnnFloatVectorField("vec", new float[]{0.8f, 0.6f}, VectorSimilarityFunction.COSINE));
            w.addDocument(r);
        }
        return store;
    }

    private static Finding claim(String id, String title, String body) {
        return new Finding(id, title, List.of("history--archives"), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium, "model:test",
                "2026-11-01T10:00:00Z", "2026-11-01", Finding.Volatility.stable, "", List.of(new Finding.Source("https://example.org/" + id, "n/a", "a page")), List.of(), null, body + "\n");
    }

    /** An entry as the English change wrote it: the old fields, the English ones, marked as in them. */
    private static Document entry(String id, String kind, String title, String text) {
        Document d = new Document();
        d.add(new StringField("id", id, Field.Store.YES));
        d.add(new StringField("kind", kind, Field.Store.YES));
        d.add(new StringField("state", "draft", Field.Store.YES));
        d.add(new StringField("title", title, Field.Store.YES));
        d.add(new TextField("text", text, Field.Store.NO));
        d.add(new TextField("text2", text, Field.Store.NO));
        d.add(new StringField("words", "1", Field.Store.YES));
        return d;
    }

    private static int vectors(LibraryStore store) throws Exception {
        try (Directory dir = FSDirectory.open(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            int n = 0;
            for (var leaf : r.leaves()) for (String f : List.of("vec", "svec")) { var v = leaf.reader().getFloatVectorValues(f); if (v != null) n += v.size(); }
            return n;
        }
    }

    private static List<String> ids(JsonNode hits) { List<String> out = new ArrayList<>(); for (JsonNode h : hits) out.add(h.path("id").asText()); return out; }

    @Test
    void anIndexInTheEnglishFieldsIsBroughtToEachEntrysLanguageWithItsVectorsAndNoCallToTheModel(@TempDir Path tmp) throws Exception {
        LibraryStore store = english(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        assertTrue(ids(p.search(M.readTree("{\"query\":\"Seiten\",\"kind\":\"page\"}")).path("hits")).isEmpty(), "before: the page says Seite");
        int vectorsBefore = vectors(store);
        EnglishFieldsUpgradeTest.Counting model = new EnglishFieldsUpgradeTest.Counting();
        LibrarianIndex idx = new LibrarianIndex(store, model);
        assertEquals(4, idx.shape().languagesOld(), "two claims, a page and a report wait to be looked at: " + idx.shape());
        assertTrue(idx.shape().wordsWait());
        List<String> said = new ArrayList<>();
        Map<String, Integer> byLang = idx.convertLanguages(said::add);
        assertEquals(Map.of("de", 2, "ru", 1, "", 1), byLang, "the German claim and page and the Russian report written again; the English claim only marked");
        assertEquals(0, model.asked.get(), "no call to the search model");
        assertEquals(vectorsBefore, vectors(store), "every vector carried, none made");
        assertEquals(0, idx.shape().languagesOld());
        assertFalse(idx.shape().wordsWait(), idx.shape().toString());
        assertTrue(said.get(said.size() - 1).contains("4 of 4"), said.toString());
        JsonNode pages = p.search(M.readTree("{\"query\":\"Seiten\",\"kind\":\"page\"}")).path("hits");
        assertEquals(1, pages.size(), "after: Seiten finds the page that says Seite, by its German stem: " + pages);
        assertEquals("Seite", pages.get(0).path("word_forms").get(0).path("held").asText(), "and says which form it holds: " + pages);
        JsonNode reports = p.search(M.readTree("{\"query\":\"маяки\",\"kind\":\"report\"}")).path("hits");
        assertEquals(List.of(REPORT), ids(reports), "маяки finds the report that says маяков, маяка");
        assertTrue(reports.get(0).path("snippet").asText().contains("маяк"), "its passage holds the form it holds: " + reports);
        assertEquals(List.of(ENGLISH), ids(p.search(M.readTree("{\"query\":\"ferries\",\"kind\":\"claim\"}")).path("hits")), "the English claim still by its English stem");
        try (Directory dir = FSDirectory.open(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            assertEquals(1, s.count(new QueryParser("text", new CJKAnalyzer()).parse("seite")), "what an older version searches is as it was: the page's part");
            assertEquals(3, s.count(new TermQuery(new Term("words", "de"))), "the German claim, the page and its part in the German fields");
            assertEquals(0, s.count(new TermQuery(new Term("text2", "seite"))), "and not in the English ones");
        }
        assertTrue(new LibrarianIndex(store, model).convertLanguages(line -> { }).isEmpty(), "a second look does nothing");
    }

    @Test
    void theStatusSaysHowFarTheLookIsAndAboutHowLongAndTheLogSaysEachLanguage(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        try (Directory dir = FSDirectory.open(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(new CJKAnalyzer()).setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            for (int i = 1; i <= 30; i++) {
                String id = String.format(Locale.ROOT, "F-%04d-ferry-%d", i, i);
                store.write(claim(id, "Ferry " + i + " crosses the narrows", "It crosses every summer."));
                w.addDocument(entry(id, "finding", "Ferry " + i + " crosses the narrows", "Ferry " + i + " crosses the narrows"));
            }
        }
        Chrome en = Chrome.in("en");
        IndexUpkeep.Standing before = IndexUpkeep.standing(store);
        assertTrue(before.tells());
        assertTrue(before.sentence(en).contains("0 of 30 reports, claims, summaries and saved pages have been looked at for the language they are written in"), before.sentence(en));
        VectorPassAfterUpgradeTest.TestClock clock = new VectorPassAfterUpgradeTest.TestClock();
        LibrarianIndex.PassClock was = LibrarianIndex.CLOCK;
        LibrarianIndex.CLOCK = clock;
        List<String> midway = new ArrayList<>();
        try {
            Map<String, Integer> byLang = new LibrarianIndex(store, Embeddings.none()).convertLanguages(line -> {
                if (!midway.isEmpty()) return;
                clock.pass(600_000);   // the first 25 took ten minutes: the 5 left take about two
                midway.add(IndexUpkeep.standing(store).sentence(en));
            });
            assertEquals(Map.of("en", 1, "", 29), byLang, "English claims: looked at and marked, none written again but the first, which brings the mark in");
            assertTrue(midway.get(0).contains("25 of 30") && midway.get(0).contains("about 2 minutes left"), midway.get(0));
        } finally { LibrarianIndex.CLOCK = was; }
        assertFalse(IndexUpkeep.standing(store).tells(), "nothing to tell once each has been looked at");
        Map<String, Integer> langs = new LinkedHashMap<>(); langs.put("de", 12); langs.put("ru", 3); langs.put("", 18275);
        langs.put("en", 1);
        assertEquals("search index: 18,291 entries looked at for the language they are written in, in 1 min 5 s; written again in their language's fields: 12 German, 3 Russian; no search model asked, every vector kept",
                IndexUpkeep.languagesLine(langs, 65_000));
    }

    @Test
    void aRussianWordNoEntryHoldsIsOfferedAsTheNearestOneButANumberNever(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(claim("F-0001-smotritel-mayaka", "Смотритель маяка на северном мысе", "Смотритель маяка жил при маяке с 1901 года, и его семья жила там же."));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode misspelt = p.search(M.readTree("{\"query\":\"смотрителъ\",\"kind\":\"claim\"}"));
        assertEquals("смотритель", misspelt.path("offered").get(0).path("offered").asText(), "a misspelt Russian word: the nearest the library holds, offered: " + misspelt);
        assertFalse(misspelt.has("instead"), "searched alone, it is offered and not used (0.8.5)");
        JsonNode beside = p.search(M.readTree("{\"query\":\"смотрителъ маяка\",\"kind\":\"claim\"}"));
        assertEquals("смотритель", beside.path("instead").get(0).path("used").asText(), "beside a word the claim holds with it, it is used: " + beside);
        assertEquals(1, beside.path("hits").size());
        JsonNode seven = p.search(M.readTree("{\"query\":\"семь\",\"kind\":\"claim\"}"));
        assertEquals(0, seven.path("instead").size() + seven.path("offered").size(), "семь (seven) is a word of the language, never searched as семья (family) nor offered it: " + seven);
        assertEquals(0, seven.path("hits").size());
    }

    @Test
    void aReportFoundByAnotherFormShowsThePassageThatHoldsIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String id = "I-0001-wie-wird-ein-buch-gebunden";
        store.write(new Investigation(id, "Wie wird ein Buch von Hand gebunden?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWie wird ein Buch von Hand gebunden?\n\n## Answer\n\nZuerst werden die Bögen gefalzt und zu Lagen gelegt, die der Buchbinder mit Leinenzwirn heftet."
                        + "\n\nDann wird der Buchblock geleimt, beschnitten und in die Decke gehängt.\n\nZum Schluss prüft man jede Seite auf saubere Falze und gerade Ränder.\n", "de"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        JsonNode hits = new LibraryProtocol(store).search(M.readTree("{\"query\":\"Seiten\",\"kind\":\"report\"}")).path("hits");
        assertEquals(List.of(id), ids(hits), "Seiten finds the report that says Seite: " + hits);
        assertTrue(hits.get(0).path("snippet").asText().contains("Seite"), "its passage is the one that holds Seite, not the section's opening: " + hits);
        assertEquals("Seite", hits.get(0).path("word_forms").get(0).path("held").asText());
    }

    @Test
    void theReportsLineSaysWhatHappenedToTheirVectors() {
        assertEquals("search index: 271 report(s) indexed by their question and their sections, in 24 s; no search model asked, every vector kept",
                IndexUpkeep.reportsLine(271, 24_400, false, 0, 0), "every vector kept: nothing is made next");
        assertEquals("search index: 30 report(s) indexed by their question and their sections, in 3 s; their search by meaning is made next (140 vectors), while the library answers (researchzosho status says how far it is)",
                IndexUpkeep.reportsLine(30, 3_000, false, 10, 150));
        assertEquals("search index: 30 report(s) indexed by their question and their sections, in 3 s; with no search model set, they are searched by words",
                IndexUpkeep.reportsLine(30, 3_000, true, 0, 0));
    }
}
