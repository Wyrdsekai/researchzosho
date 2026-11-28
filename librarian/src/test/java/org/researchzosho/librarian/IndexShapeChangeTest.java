package org.researchzosho.librarian;

import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The upgrade path of the search index (0.8.5): a library whose index an older version made holds each report as one entry, its whole text
 * and one vector of its first 6,000 characters. Its reports are brought to this version's form by themselves, once: by words at once and
 * with no search model; searches answer in the middle, never empty and never with a section as a hit; an interruption goes on from where it
 * was, and a second start does nothing; an older version reading the new index sees what it always saw; an entry it writes again in its
 * own form is converted again; and nothing of a removed report can be found afterwards, by words, by meaning or by a vector kept for reuse.
 *
 * <p>The index of the older shape is made here by {@link #olderUpsert}, the way 0.8.4 wrote a report (450ac41f's
 * {@code LibrarianIndex.upsert(Investigation)}, field for field), and read by {@link #olderSearch}, the way 0.8.4 searched it: a recorded
 * index would be a binary that says nothing of what made it, where this says it in twenty lines. The released 0.8.4 itself was run against
 * an index this version made by hand (the hand-back says how).
 */
class IndexShapeChangeTest {

    static final String GRID = "I-0001-why-the-texas-grid-failed", SHIPS = "I-0002-how-cable-ships-mend-cables", HUB = "I-0003-which-usb-c-hub";

    /** Axes: the grid, cables at sea, hubs; each embedded text counted. */
    static class Stand implements Embeddings.Embedder {
        final AtomicInteger calls = new AtomicInteger(), texts = new AtomicInteger();
        final List<String> seen = new ArrayList<>();
        @Override public synchronized float[] embed(String t) { calls.incrementAndGet(); texts.incrementAndGet(); seen.add(t); return v(t); }
        @Override public synchronized List<float[]> embedAll(List<String> ts) { calls.incrementAndGet(); List<float[]> out = new ArrayList<>(); for (String t : ts) { texts.incrementAndGet(); seen.add(t); out.add(v(t)); } return out; }
        static float[] v(String t) {
            String l = t.toLowerCase(Locale.ROOT);
            float a = l.contains("grid") || l.contains("blackout") ? 1 : 0, b = l.contains("cable") || l.contains("seabed") ? 1 : 0, c = l.contains("hub") ? 1 : 0;
            if (a + b + c == 0) return new float[]{0.05f, 0.05f, 0.05f, 1};
            float n = (float) Math.sqrt(a * a + b * b + c * c);
            return new float[]{a / n, b / n, c / n, 0};
        }
        @Override public String modelId() { return "stand-in"; }
    }

    static Investigation grid() {
        return new Investigation(GRID, "Why the Texas grid failed", Finding.State.draft, "model:test", "2026-11-01T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhy did the Texas grid fail in February 2021?\n\n## Answer\n\nThe gas plants froze, and the wind turbines iced up in the same storm that week.\n\n## Demand\n\nHeating drove demand to a record, higher than any winter before it in that state.\n\n## Worker findings (fan sub-investigations, verbatim)\n\nWorker 1 read the regulator's report on the grid and its list of the plants that tripped.\n");
    }
    static Investigation ships() {
        return new Investigation(SHIPS, "How cable ships mend cables", Finding.State.draft, "model:test", "2026-11-02T10:00:00Z", List.of(), List.of(),
                "## Question\n\nHow does a ship mend a broken telegraph cable?\n\n## Answer\n\nIt grapples the cable from the sea floor, lifts it aboard and splices it on deck.\n\n## Worker findings (fan sub-investigations, verbatim)\n\nWorker 2 found the grapnel's drawings in the company's archive of the 1860s.\n");
    }
    static Investigation hub() {
        return new Investigation(HUB, "Which USB-C hub", Finding.State.draft, "model:test", "2026-11-03T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWhich USB-C hub should I buy?\n\n## Answer\n\nOne with power pass-through and a short cable, since a long one may not carry the current.\n");
    }

    /** A library whose index 0.8.4 made: its reports one entry each, with the vector of their opening. */
    static LibraryStore olderLibrary(Path tmp, Stand older) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        for (Investigation inv : List.of(grid(), ships(), hub())) { store.write(inv); olderUpsert(store, inv, older); }
        return store;
    }

    /** How 0.8.4 wrote a report into the index (450ac41f, LibrarianIndex.upsert(Investigation)). */
    static void olderUpsert(LibraryStore store, Investigation inv, Embeddings.Embedder e) throws Exception {
        try (Directory dir = FSDirectory.open(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(new CJKAnalyzer()))) {
            Document d = new Document();
            d.add(new StringField("id", inv.id(), Field.Store.YES));
            d.add(new StringField("kind", "investigation", Field.Store.YES));
            d.add(new StringField("state", inv.state().name(), Field.Store.YES));
            d.add(new StringField("title", inv.title(), Field.Store.YES));
            d.add(new TextField("text", inv.title() + "\n" + inv.body(), Field.Store.NO));
            String t = inv.title() + "\n" + inv.body();
            float[] v = e.embed(t.length() > Embeddings.MAX_CHARS ? t.substring(0, Embeddings.MAX_CHARS) : t);
            if (v != null) d.add(new KnnFloatVectorField("vec", v, VectorSimilarityFunction.COSINE));
            w.updateDocument(new Term("id", inv.id()), d);
        }
    }

    /** How 0.8.4 searched the index: its words in "text", its vectors in "vec", a saved page's parts folded into the page; the ids and kinds it would show. */
    static List<String> olderSearch(LibraryStore store, String query, float[] qv) throws Exception {
        List<String> out = new ArrayList<>();
        try (Directory dir = FSDirectory.open(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            StoredFields stored = s.storedFields();
            List<ScoreDoc> all = new ArrayList<>(List.of(s.search(new QueryParser("text", new CJKAnalyzer()).parse(QueryParser.escape(query)), 30).scoreDocs));
            if (qv != null) all.addAll(List.of(s.search(new KnnFloatVectorQuery("vec", qv, 30), 30).scoreDocs));
            for (ScoreDoc sd : all) {
                Document d = stored.document(sd.doc);
                String kind = d.get("kind"), id = "chunk".equals(kind) ? d.get("parent") : d.get("id");
                String one = id + " " + ("chunk".equals(kind) ? "raw" : kind);
                if (!out.contains(one)) out.add(one);
            }
        }
        return out;
    }

    static int count(LibraryStore store, String field, String value) throws Exception {
        try (Directory dir = FSDirectory.open(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) { return new IndexSearcher(r).count(new TermQuery(new Term(field, value))); }
    }

    @Test
    void anOlderIndexIsBroughtOverOnceByWordsAtOnceAndSearchesAnswerInTheMiddle(@TempDir Path tmp) throws Exception {
        Stand older = new Stand();
        LibraryStore store = olderLibrary(tmp, older);
        LibrarianIndex before = new LibrarianIndex(store, Embeddings.none());
        assertEquals(3, before.shape().oldForm(), "the older index's reports are of the older form");
        // before the change: the older entries answer, as before
        assertEquals(GRID, before.search("gas plants froze", 5).get(0).id());
        Stand now = new Stand();
        LibrarianIndex idx = new LibrarianIndex(store, now);
        assertEquals(3, idx.convertOld(), "the reports converted");
        assertEquals(0, now.calls.get(), "the words need no search model");
        assertEquals(0, idx.convertOld(), "a second start does nothing");
        LibrarianIndex.Shape mid = idx.shape();
        assertEquals(0, mid.oldForm());
        assertEquals(3, mid.questionsWaiting(), mid.toString());
        assertTrue(mid.vectorsWait());
        // in the middle: by words through the question and the sections; by meaning through the vector the older entry held, carried
        assertEquals(GRID, idx.search("gas plants froze", 5).get(0).id());
        List<LibrarianIndex.Hit> meaning = idx.search("seabed", 5);
        assertEquals(SHIPS, meaning.get(0).id(), "the carried vector answers while the sections wait: " + meaning);
        for (String q : List.of("grid", "cable", "seabed", "hub", "worker"))
            for (LibrarianIndex.Hit h : idx.search(q, 20)) assertFalse(h.id().contains("#"), "never a section as a hit: " + h);
        // the vectors: questions first, then the write-ups' own sections newest report first, then the run's prose; each text once
        int searched = now.seen.size();   // the searches' own questions above
        LibrarianIndex.Filled f = idx.fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { }));
        assertEquals("", f.stopped());
        assertFalse(idx.shape().vectorsWait(), idx.shape().toString());
        List<String> order = new ArrayList<>(now.seen.subList(searched, now.seen.size()));
        int lastQuestion = -1, firstOwn = Integer.MAX_VALUE, lastOwn = -1, firstProse = Integer.MAX_VALUE;
        for (int i = 0; i < order.size(); i++) {
            String t = order.get(i);
            if (!t.contains("\n")) lastQuestion = i;   // a question goes alone
            else if (t.contains("Worker")) firstProse = Math.min(firstProse, i);
            else { firstOwn = Math.min(firstOwn, i); lastOwn = i; }
        }
        assertTrue(lastQuestion < firstOwn && lastOwn < firstProse, "questions, then own sections, then prose: " + order);
        assertTrue(order.indexOf(order.stream().filter(t -> t.contains("USB-C hub should I buy?\nAnswer")).findFirst().orElseThrow())
                < order.indexOf(order.stream().filter(t -> t.contains("Texas grid fail in February 2021?\nAnswer")).findFirst().orElseThrow()), "the newest report's sections first: " + order);
        assertEquals(order.size(), order.stream().distinct().count(), "no text embedded twice: " + order);
        assertEquals(0, count(store, "sclass", "carry"), "the carried vectors go once the sections have theirs");
        assertEquals(0, new LibrarianIndex(store, now).fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { })).made(), "nothing is made twice");
    }

    @Test
    void theStatusSaysWhereTheChangeStandsAndCountsReportsNeverSections(@TempDir Path tmp) throws Exception {
        LibraryStore store = olderLibrary(tmp, new Stand());
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode during = p.status(new ObjectMapper().createObjectNode());
        assertEquals(3, during.path("index").path("reports").asInt(), during.toString());
        assertEquals(0, during.path("index").path("by_question_and_section").asInt());
        assertTrue(during.path("index").path("note").asText().contains("while the library answers"), during.path("index").toString());
        assertEquals(3, during.path("counts").path("investigation").asInt());
        new LibrarianIndex(store, Embeddings.none()).convertOld();
        JsonNode after = p.status(new ObjectMapper().createObjectNode());
        assertEquals(3, after.path("index").path("by_question_and_section").asInt(), after.path("index").toString());
        assertEquals(3, after.path("counts").path("investigation").asInt(), "a report's sections are never counted as reports");
        assertFalse(after.path("index").has("note"), "nothing to tell once the words are over and no search model waits: " + after.path("index"));
    }

    @Test
    void aRebuildByTheSameModelKeepsTheReportsVectors(@TempDir Path tmp) throws Exception {
        Stand now = new Stand();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        for (Investigation inv : List.of(grid(), ships(), hub())) store.write(inv);
        LibrarianIndex idx = new LibrarianIndex(store, now);
        idx.rebuild();
        idx.fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { }));
        int before = now.texts.get();
        idx.rebuild();   // the monthly rebuild, or a person's: the files read again
        assertFalse(idx.shape().vectorsWait(), "nothing waits: the vectors of text that did not change are kept " + idx.shape());
        assertEquals(0, now.texts.get() - before, "nothing is asked of the model again");
        // another model: nothing is kept
        Stand other = new Stand() { @Override public String modelId() { return "another"; } };
        LibrarianIndex o = new LibrarianIndex(store, other);
        o.rebuild();
        assertTrue(o.shape().vectorsWait(), "vectors of another model are made again");
    }

    @Test
    void anInterruptedPassGoesOnFromWhereItWas(@TempDir Path tmp) throws Exception {
        LibraryStore store = olderLibrary(tmp, new Stand());
        Stand now = new Stand();
        new LibrarianIndex(store, now).convertOld();
        int all = new LibrarianIndex(store, now).shape().questionsWaiting() + new LibrarianIndex(store, now).shape().partsWaiting();
        AtomicInteger allowed = new AtomicInteger(2);   // the machine is switched off after two calls
        LibrarianIndex.Filled first = new LibrarianIndex(store, now).fillVectors(now, new LibrarianIndex.Fill(Long.MAX_VALUE, false, () -> allowed.getAndDecrement() > 0, false, line -> { }));
        assertFalse(first.stopped().isEmpty());
        assertTrue(first.made() > 0 && first.made() < all, first.toString());
        int madeBefore = now.texts.get();
        LibrarianIndex.Filled rest = new LibrarianIndex(store, now).fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { }));
        assertEquals(all, first.made() + rest.made(), "the second pass makes only what the first did not");
        assertEquals(all, madeBefore + rest.made(), "no text sent twice");
        assertFalse(new LibrarianIndex(store, now).shape().vectorsWait());
    }

    @Test
    void withNoSearchModelTheWordsAreAllThereIsAndNothingWaits(@TempDir Path tmp) throws Exception {
        LibraryStore store = olderLibrary(tmp, new Stand());
        LibrarianIndex idx = new LibrarianIndex(store, Embeddings.none());
        assertEquals(3, idx.convertOld());
        LibrarianIndex.Shape s = idx.shape();
        assertEquals(0, s.oldForm());
        assertFalse(s.vectorsWait(), "nothing waits for a model that is not set: " + s);
        assertEquals(HUB, idx.search("power pass-through", 5).get(0).id());
        assertEquals("no search model is set", idx.fillVectors(Embeddings.none(), LibrarianIndex.Fill.toTheEnd(line -> { })).stopped());
    }

    @Test
    void anOlderVersionReadsTheNewIndexAsItsOwnAndWhatItRewritesIsConvertedAgain(@TempDir Path tmp) throws Exception {
        Stand now = new Stand();
        LibraryStore store = olderLibrary(tmp, new Stand());
        LibrarianIndex idx = new LibrarianIndex(store, now);
        idx.convertOld();
        idx.fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { }));
        // 0.8.4's search of the new index: the reports, by their words and their question's vector; never a section
        for (String q : List.of("gas plants froze", "cable", "worker", "hub", "grapnel")) {
            List<String> seen = olderSearch(store, q, Stand.v(q));
            for (String one : seen) assertFalse(one.contains("#") || one.contains("section"), q + ": " + seen);
        }
        assertTrue(olderSearch(store, "gas plants froze", null).contains(GRID + " investigation"), "the older version finds a report by its whole text, as before");
        assertTrue(olderSearch(store, "blackout", Stand.v("blackout")).contains(GRID + " investigation"), "and by its question's vector");
        // 0.8.4 writes a report again in its own form (its refresh after the file changed): the next look converts it again, fresh
        Investigation changed = new Investigation(GRID, grid().title(), Finding.State.draft, "model:test", grid().recordedAt(), List.of(), List.of(),
                grid().body().replace("The gas plants froze,", "The gas wellheads froze,"));
        store.write(changed);
        olderUpsert(store, changed, now);
        assertEquals(1, idx.shape().oldForm());
        assertEquals(1, idx.convertOld());
        assertEquals(GRID, idx.search("wellheads", 5).get(0).id());
        assertTrue(idx.search("gas plants froze", 5).stream().noneMatch(h -> h.id().equals(GRID) && h.snippet().contains("plants froze")), "the old section's words are gone");
    }

    @Test
    void aRemovedReportLeavesNothingAndARewrittenOneKeepsOnlyWhatItStillSays(@TempDir Path tmp) throws Exception {
        Stand now = new Stand();
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex idx = new LibrarianIndex(store, now);
        for (Investigation inv : List.of(grid(), ships())) { store.write(inv); idx.upsert(inv); }
        idx.fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { }));
        // written again under the same id with a section taken out and one changed: the unchanged ones keep their vectors
        int before = now.texts.get();
        Investigation again = new Investigation(GRID, grid().title(), Finding.State.accepted, "model:test", grid().recordedAt(), List.of(), List.of(),
                "## Question\n\nWhy did the Texas grid fail in February 2021?\n\n## Answer\n\nThe gas plants froze, and the wind turbines iced up in the same storm that week.\n\n## Worker findings (fan sub-investigations, verbatim)\n\nWorker 1 read the regulator's report on the grid and its list of the plants that tripped, twice.\n");
        store.write(again);
        idx.upsert(again);
        idx.fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { }));
        assertEquals(1, now.texts.get() - before, "only the changed section is embedded again");
        assertTrue(idx.search("heating record demand", 5).stream().noneMatch(h -> h.id().equals(GRID)), "the section taken out is not found");
        // removed: nothing of it by words or by meaning, and its vectors are not there to be reused
        idx.remove(GRID);
        assertTrue(idx.search("gas plants froze", 5).stream().noneMatch(h -> h.id().equals(GRID)));
        assertTrue(idx.search("blackout", 5).stream().noneMatch(h -> h.id().equals(GRID)));
        assertEquals(0, count(store, "parent", GRID));
        int beforeNew = now.texts.get();
        Investigation same = new Investigation("I-0009-the-grid-again", grid().title(), Finding.State.draft, "model:test", "2026-11-09T10:00:00Z", List.of(), List.of(), grid().body());
        store.write(same);
        idx.upsert(same);
        idx.fillVectors(now, LibrarianIndex.Fill.toTheEnd(line -> { }));
        assertTrue(now.texts.get() - beforeNew >= 4, "a new report with a removed one's text gets vectors of its own: " + (now.texts.get() - beforeNew));
    }
}
