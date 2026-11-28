package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The words of every entry in fields cut the English way (0.8.5), and a library made by an earlier version brought to them by words alone:
 * a search for "ferries" did not find a claim that says "ferry". Its claims, summaries and saved pages are written again from their
 * files with the vectors their entries held, so nothing is asked of the search model, and the fields every version reads stay as they
 * were, so an older version searches the converted index as before.
 */
class EnglishFieldsUpgradeTest {

    private static final ObjectMapper M = new ObjectMapper();
    static final String CLAIM = "F-0001-the-oldest-ferry-was-built-in-1979";

    /** A search model that counts what it is asked: two axes, ferries on the first. */
    static final class Counting implements Embeddings.Embedder {
        final AtomicInteger asked = new AtomicInteger();
        @Override public float[] embed(String t) { asked.incrementAndGet(); return t.toLowerCase().contains("ferr") ? new float[]{1, 0} : new float[]{0, 1}; }
        @Override public String modelId() { return "counting"; }
    }

    /** A library whose index an earlier version made: a claim and a saved page, their words in "text" alone, a vector each, no form. */
    static LibraryStore older(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        store.write(new Finding(CLAIM, "The oldest ferry was built in 1979", List.of("transport--shipping"), Finding.State.draft, Finding.ClaimType.extraction,
                Finding.Confidence.medium, "model:test", "2026-11-01T10:00:00Z", "2026-11-01", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://example.org/a", "n/a", "a page")), List.of(), null, "It still crosses the narrows every summer.\n"));
        Path page = RawCapture.capture(store, "https://example.org/winter-timetable", "In winter the island ferries keep two crossings a day.", "Winter timetable", "test", "");
        try (Directory dir = FSDirectory.open(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(new CJKAnalyzer()).setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            Document c = entry(CLAIM, "finding", "The oldest ferry was built in 1979", "The oldest ferry was built in 1979\ntransport--shipping\nIt still crosses the narrows every summer.");
            c.add(new KnnFloatVectorField("vec", new float[]{0.6f, 0.8f}, VectorSimilarityFunction.COSINE));
            w.addDocument(c);
            String name = page.getFileName().toString();
            w.addDocument(entry(name, "raw", "Winter timetable — https://example.org/winter-timetable", "Winter timetable\nhttps://example.org/winter-timetable"));
            Document part = entry(name + "#1", "chunk", "Winter timetable — https://example.org/winter-timetable", "From Winter timetable (example.org), part 1/1.\nIn winter the island ferries keep two crossings a day.");
            part.add(new StringField("parent", name, Field.Store.YES));
            part.add(new StoredField("snippet", "In winter the island ferries keep two crossings a day."));
            part.add(new KnnFloatVectorField("vec", new float[]{0.28f, 0.96f}, VectorSimilarityFunction.COSINE));
            w.addDocument(part);
        }
        return store;
    }

    private static Document entry(String id, String kind, String title, String text) {
        Document d = new Document();
        d.add(new StringField("id", id, Field.Store.YES));
        d.add(new StringField("kind", kind, Field.Store.YES));
        d.add(new StringField("state", "draft", Field.Store.YES));
        d.add(new StringField("title", title, Field.Store.YES));
        d.add(new TextField("text", text, Field.Store.NO));
        return d;
    }

    private static List<String> ids(JsonNode hits) { List<String> out = new ArrayList<>(); for (JsonNode h : hits) out.add(h.path("id").asText()); return out; }

    @Test
    void anOlderIndexIsBroughtToTheEnglishFieldsByWordsWithItsVectorsAndNoCallToTheModel(@TempDir Path tmp) throws Exception {
        LibraryStore store = older(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        assertFalse(ids(p.search(M.readTree("{\"query\":\"ferries\",\"kind\":\"claim\"}")).path("hits")).contains(CLAIM), "before: the claim says ferry");
        Counting model = new Counting();
        LibrarianIndex idx = new LibrarianIndex(store, model);
        assertEquals(2, idx.shape().wordsOld(), "a claim and a saved page wait: " + idx.shape());
        List<String> said = new ArrayList<>();
        assertEquals(2, idx.convertWords(said::add));
        assertEquals(0, model.asked.get(), "no call to the search model");
        assertEquals(0, idx.shape().wordsOld());
        assertTrue(said.get(said.size() - 1).contains("2 of 2"), said.toString());
        JsonNode claims = p.search(M.readTree("{\"query\":\"ferries\",\"kind\":\"claim\"}")).path("hits");
        assertEquals(List.of(CLAIM), ids(claims), "after: a word is found by its stem");
        assertEquals("words", claims.get(0).path("match").asText());
        assertEquals(1, p.search(M.readTree("{\"query\":\"ferry\",\"kind\":\"page\"}")).path("hits").size(), "the page that says ferries");
        try (Directory dir = FSDirectory.open(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            int withVectors = 0;
            for (var leaf : r.leaves()) { var v = leaf.reader().getFloatVectorValues("vec"); if (v != null) withVectors += v.size(); }
            assertEquals(2, withVectors, "the claim's vector and the page part's, carried");
            // what an older version searches, the field it reads with its analyzer: the same entries as before
            assertEquals(1, s.count(new QueryParser("text", new CJKAnalyzer()).parse("ferry")), "the claim, by \"text\" as before");
            assertEquals(3, s.count(new TermQuery(new Term("words", "1"))), "the claim, the page and its part are in the English fields");
        }
        assertEquals(0, new LibrarianIndex(store, model).convertWords(line -> { }), "a second look does nothing");
    }

    @Test
    void aReportBroughtOverByWordsKeepsItsEnglishFieldsWhenThePassGivesItsVectors(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String id = "I-0001-which-ferries-still-sail-in-winter";
        store.write(new Investigation(id, "Which ferries still sail in winter?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhich ferries still sail in winter?\n\n## Answer\n\nTwo of the six crossings keep a winter timetable, each with one ferry a day.\n"));
        Counting model = new Counting();
        LibrarianIndex idx = new LibrarianIndex(store, model);
        idx.rebuild();   // by words, the report's vectors marked as due
        int before = model.asked.get();
        idx.fillVectors(model, LibrarianIndex.Fill.toTheEnd(line -> { }));
        assertTrue(model.asked.get() > before, "the pass made the vectors: the report's entries written again by it");
        assertEquals(0, idx.shape().wordsOld(), "still in the English fields: " + idx.shape());
        JsonNode hits = new LibraryProtocol(store).search(M.readTree("{\"query\":\"winter ferry timetables\",\"kind\":\"report\"}")).path("hits");
        assertEquals(id, hits.get(0).path("id").asText(), hits.toString());
        assertEquals("words", hits.get(0).path("match").asText(), "timetables, ferry: found by their stems");
    }

    @Test
    void aReportAlreadyByQuestionAndSectionKeepsItsQuestionsVectorWhenBroughtToTheEnglishFields(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String id = "I-0001-which-ferries-still-sail-in-winter";
        Investigation inv = new Investigation(id, "Which ferries still sail in winter?", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhich ferries still sail in winter?\n\n## Answer\n\nTwo of the six crossings keep a winter timetable.\n");
        store.write(inv);
        float[] q = {0.6f, 0.8f};
        try (Directory dir = FSDirectory.open(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(new CJKAnalyzer()).setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            Document d = entry(id, "investigation", inv.title(), inv.title() + "\n" + inv.body());   // as 0.8.5 before the English fields wrote it: by question and section, its question's vector by hash
            d.add(new StringField("form", LibrarianIndex.REPORT_FORM, Field.Store.YES));
            d.add(new StoredField("hash", ReportSections.hash(ReportSections.of(inv).asked())));
            d.add(new KnnFloatVectorField("vec", q, VectorSimilarityFunction.COSINE));
            w.addDocument(d);
        }
        Counting model = new Counting();
        LibrarianIndex idx = new LibrarianIndex(store, model);
        assertEquals(1, idx.shape().wordsOld());
        assertEquals(1, idx.convertOld());
        assertEquals(0, model.asked.get(), "no call to the search model");
        assertEquals(0, idx.shape().questionsWaiting(), "the question's vector is carried, not marked as due: " + idx.shape());
        try (Directory dir = FSDirectory.open(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            int doc = s.search(new TermQuery(new Term("id", id)), 1).scoreDocs[0].doc;
            var leaf = r.leaves().get(0).reader();
            var it = leaf.getFloatVectorValues("vec").iterator();
            assertEquals(doc, it.advance(doc), "the report's own entry has a vector");
            float[] v = leaf.getFloatVectorValues("vec").vectorValue(it.index());
            assertEquals(q[0], v[0], 1e-6); assertEquals(q[1], v[1], 1e-6);
        }
    }

    @Test
    void aLinkedPageWhoseFileIsAwayKeepsItsPartsAndTheirVectors(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path file = tmp.resolve("drive").resolve("harbour-notes.txt");
        Files.createDirectories(file.getParent());
        String text = "The harbour ferries keep two crossings a day in winter.";
        Files.writeString(file, text);
        Path page = RawCapture.link(store, file, text, "Harbour notes", "test", "");
        String name = page.getFileName().toString();
        try (Directory dir = FSDirectory.open(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(new CJKAnalyzer()).setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            w.addDocument(entry(name, "raw", "Harbour notes — file://" + file, "Harbour notes\nfile://" + file));
            Document part = entry(name + "#1", "chunk", "Harbour notes — file://" + file, "From Harbour notes, part 1/1.\n" + text);
            part.add(new StringField("parent", name, Field.Store.YES));
            part.add(new StoredField("snippet", text));
            part.add(new KnnFloatVectorField("vec", new float[]{0.28f, 0.96f}, VectorSimilarityFunction.COSINE));
            w.addDocument(part);
        }
        Files.delete(file);   // its drive is away
        Counting model = new Counting();
        LibrarianIndex idx = new LibrarianIndex(store, model);
        assertEquals(1, idx.convertWords(line -> { }));
        assertEquals(0, model.asked.get());
        assertEquals(0, idx.shape().wordsOld(), "the page's own entry is brought over");
        try (Directory dir = FSDirectory.open(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            assertEquals(1, s.count(new TermQuery(new Term("id", name + "#1"))), "its part is kept as it was");
            int withVectors = 0;
            for (var leaf : r.leaves()) { var v = leaf.reader().getFloatVectorValues("vec"); if (v != null) withVectors += v.size(); }
            assertEquals(1, withVectors, "and its vector");
        }
        JsonNode hits = new LibraryProtocol(store).search(M.readTree("{\"query\":\"crossings\",\"kind\":\"page\"}")).path("hits");
        assertEquals(1, hits.size(), "still found by its text: " + hits);
    }

    @Test
    void theStatusSaysHowFarTheWordsAreAndAboutHowLongAndTheLogSaysEachKind(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        try (Directory dir = FSDirectory.open(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(new CJKAnalyzer()).setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            for (int i = 1; i <= 30; i++) {
                String id = String.format(Locale.ROOT, "F-%04d-ferry-%d", i, i);
                store.write(new Finding(id, "Ferry " + i + " crosses the narrows", List.of("transport--shipping"), Finding.State.draft, Finding.ClaimType.extraction,
                        Finding.Confidence.medium, "model:test", "2026-11-01T10:00:00Z", "2026-11-01", Finding.Volatility.stable, "",
                        List.of(new Finding.Source("https://example.org/f" + i, "n/a", "a page")), List.of(), null, "It crosses every summer.\n"));
                w.addDocument(entry(id, "finding", "Ferry " + i + " crosses the narrows", "Ferry " + i + " crosses the narrows"));
            }
        }
        IndexUpkeep.Standing before = IndexUpkeep.standing(store);
        assertTrue(before.tells(), "an index with claims not yet brought over has something to tell");
        Chrome en = Chrome.in("en");
        assertTrue(before.sentence(en).contains("0 of 30 claims, summaries and saved pages are found by every form of their words"), before.sentence(en));
        VectorPassAfterUpgradeTest.TestClock clock = new VectorPassAfterUpgradeTest.TestClock();
        LibrarianIndex.PassClock was = LibrarianIndex.CLOCK;
        LibrarianIndex.CLOCK = clock;
        List<String> midway = new ArrayList<>();
        try {
            Map<String, Integer> byKind = new LibrarianIndex(store, Embeddings.none()).convertWordsByKind(line -> {
                if (!midway.isEmpty()) return;
                clock.pass(600_000);   // the first 25 took ten minutes: the 5 left take about two
                midway.add(IndexUpkeep.standing(store).sentence(en));
            });
            assertEquals(30, byKind.get("finding"));
            assertTrue(midway.get(0).contains("25 of 30") && midway.get(0).contains("about 2 minutes left"), midway.get(0));
        } finally { LibrarianIndex.CLOCK = was; }
        assertFalse(IndexUpkeep.standing(store).tells(), "nothing to tell once they are all brought over");
        Map<String, Integer> kinds = new LinkedHashMap<>(); kinds.put("finding", 2350); kinds.put("article", 40); kinds.put("raw", 15900);
        assertEquals("search index: 2,350 claim(s), 40 summary(ies) and 15,900 saved page(s) indexed by every form of their words, in 7 min 21 s; no search model asked, every vector kept",
                IndexUpkeep.wordsLine(kinds, 441_000));
    }

    @Test
    void oneReaderServesTheCallsOfOneRequestAndNoneAfterIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = older(tmp);
        LibrarianIndex idx = new LibrarianIndex(store, Embeddings.none());
        idx.convertWords(line -> { });
        List<String> alone = idx.search("ferries", 5).stream().map(LibrarianIndex.Hit::id).toList();
        try (LibrarianIndex.OneReader one = idx.oneReader()) {
            try (LibrarianIndex.OneReader inner = idx.oneReader()) { assertEquals(alone, idx.search("ferries", 5).stream().map(LibrarianIndex.Hit::id).toList()); }
            assertEquals(alone, idx.search("ferries", 5).stream().map(LibrarianIndex.Hit::id).toList(), "the inner one closed nothing");
            assertEquals("ferry", idx.respell("ferrry").offered().get(0)[1], "the nearest word, read through the one reader (offered: searched alone, 0.8.5)");
        }
        Finding f = new Finding("F-0002-a-second-ferry-sails-at-dawn", "A second ferry sails at dawn", List.of("transport--shipping"), Finding.State.draft, Finding.ClaimType.extraction,
                Finding.Confidence.medium, "model:test", "2026-11-02T10:00:00Z", "2026-11-02", Finding.Volatility.stable, "",
                List.of(new Finding.Source("https://example.org/b", "n/a", "a page")), List.of(), null, "From the north pier.\n");
        store.write(f);
        idx.upsert(f);
        assertTrue(idx.search("ferries", 5).stream().anyMatch(h -> h.id().equals(f.id())), "after the request the index is read afresh");
    }
}
