package org.researchzosho.librarian;

import org.researchzosho.files.Layer;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.StopFilter;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.FilteringTokenFilter;
import org.apache.lucene.analysis.cjk.CJKBigramFilter;
import org.apache.lucene.analysis.cjk.CJKWidthFilter;
import org.apache.lucene.analysis.en.EnglishPossessiveFilter;
import org.apache.lucene.analysis.en.KStemFilter;
import org.apache.lucene.analysis.miscellaneous.ASCIIFoldingFilter;
import org.apache.lucene.analysis.miscellaneous.KeywordRepeatFilter;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.miscellaneous.RemoveDuplicatesTokenFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.KeywordAttribute;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import org.apache.lucene.queries.intervals.IntervalQuery;
import org.apache.lucene.queries.intervals.Intervals;
import org.apache.lucene.queries.intervals.IntervalsSource;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.FieldExistsQuery;
import org.apache.lucene.search.FuzzyQuery;
import org.apache.lucene.search.SynonymQuery;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.FloatVectorValues;
import org.apache.lucene.index.KnnVectorValues;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.FieldInfos;
import org.apache.lucene.index.ConcurrentMergeScheduler;
import org.apache.lucene.index.FilterMergePolicy;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.SegmentReader;
import org.apache.lucene.index.FilterLeafReader;
import org.apache.lucene.index.MergePolicy;
import org.apache.lucene.index.MergeTrigger;
import org.apache.lucene.index.SegmentCommitInfo;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.index.TieredMergePolicy;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.TermStatistics;
import org.apache.lucene.search.CollectionStatistics;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.NIOFSDirectory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.index.MultiTerms;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.store.LockObtainFailedException;
import org.apache.lucene.util.BytesRef;
import org.researchzosho.Config;
/**
 * The library's search index — Lucene BM25 over the corpus, IN from v1 (not an escalation):
 * at the operator's research rate the corpus reaches thousands of findings within months, past where
 * a pushed INDEX.md or a grep stays honest. Derived and rebuildable; the markdown is always
 * the source of truth (`.index/` can be deleted at any time and rebuilt from the shelves).
 *
 * <p>Analyzer is {@link CJKAnalyzer}: JA sources are first-class in this library, and
 * StandardAnalyzer mangles CJK text into near-useless unigrams — the analyzer choice is
 * deliberate, not defaulted (the architecture notes). CJKAnalyzer bigrams CJK runs and
 * tokenizes Latin normally, so mixed EN/JA entries search from both sides.
 *
 * <p>Writers are opened per operation and closed immediately: write rates here are human-scale
 * (findings per day, not per millisecond), and a short-lived writer means no daemon holds
 * {@code write.lock} against a rebuild — the stale-write.lock trap is already on record for
 * the ocean index.
 */
public final class LibrarianIndex {
    /** The index's folder opened: memory-mapped where it is a plain folder, as always; read by position through the file layer ({@link Layer}), which maps nothing. */
    static Directory openDir(Path p) throws IOException {
        // Lucene opens every file of the index by the folder's real path: an index folder that is a link out of an encrypted library would
        // be written in the clear beyond it
        Path out = Layer.outsideItsLibrary(p);
        if (out != null) throw new IOException("The search index's folder " + p + " is a link to " + out + ", outside the encrypted library, which does not follow such a link, so the index is not opened there. Remove the link, then run researchzosho rebuild to build the index inside the library.");
        return Layer.wrapped(p) ? new NIOFSDirectory(p) : FSDirectory.open(p);
    }


    private static final String F_ID = "id";        // StringField — exact, stored
    private static final String F_KIND = "kind";    // finding | investigation | article
    private static final String F_STATE = "state";  // StringField — filterable, stored
    private static final String F_TITLE = "title";  // stored for display
    private static final String F_TEXT = "text";    // analyzed: title + subjects + body
    private static final String F_SUBJECT = "subject"; // StringField, multi-valued — exact filter/facet
    private static final String F_VEC = "vec";      // KnnFloatVectorField — the dense half (HNSW)
    private static final String F_PARENT = "parent"; // chunk → the raw file it belongs to
    private static final String F_SNIPPET = "snippet"; // stored chunk text, for the desk
    private static final String F_COLLECTION = "collection"; // StringField — a raw capture's corpus, exact filter

    // ---- a report by its question and its sections (0.8.5, ReportSections) ----
    // A report's own entry keeps the two fields every version searches, text (its title and whole body) and vec (now its question's
    // vector), so an older version reads it as it read its own; what this version searches a report by is in fields an older one never
    // searches: the question's words (qtext), each section's words (stext, on an entry of kind section) and the parts' vectors (svec, on
    // entries of kind section-part). So an older version never shows a section as a hit, and starts on an index this one wrote.
    private static final String F_FORM = "form";       // StringField, stored — the form of a report's entries: none = 1 (one entry), 2 = by question and section
    private static final String F_QTEXT = "qtext";     // analyzed — a report's title and question
    private static final String F_STEXT = "stext";     // analyzed — a section's words, with its report's title and question beside them
    private static final String F_SVEC = "svec";       // KnnFloatVectorField — a part's vector (the question, the heading, the part)
    private static final String F_HEADING = "heading"; // stored — a section's heading
    private static final String F_SCLASS = "sclass";   // StringField, stored — a section's kind (ReportSections.Kind), or "carry"
    private static final String F_SECNO = "secno";     // stored — a section's number in its report
    private static final String F_WAIT = "wait";       // StringField, stored — what a vector is due for: q (a report's question), own, prose
    private static final String F_HASH = "hash";       // stored — the hash of the text a vector is (or is to be) made of
    private static final String F_AT = "at";           // stored — the report's recorded_at, for newest first
    private static final String F_ETEXT = "etext";     // stored on a part that waits — the text its vector is to be made of

    /** The form of a report's entries this version writes; a report without it is converted ({@link #convertOld}). The next change of shape raises it. */
    static final String REPORT_FORM = "2";

    // the words cut the English way (0.8.5): fields beside the ones every version reads, which an older version never searches
    static final String F_TEXT2 = "text2", F_QTEXT2 = "qtext2", F_STEXT2 = "stext2", F_TITLE2 = "title2";
    /** StringField, stored: the entry's words are also in the fields cut the English way, of this form. An entry without it is brought over. */
    static final String F_WORDS = "words";
    static final String WORDS_FORM = "1";

    // the words cut the way of their language (0.8.5): an entry written in German, French, Spanish, Italian, Portuguese or Russian, by a
    // clear guess of its language, has its words in fields of that language (text_de, qtext_de, stext_de, title_de …, WordForms) in place
    // of the English ones, and F_WORDS is its language's code; an older version reads such an entry by the fields every version reads
    /** The four kinds of word fields: an entry's text, a report's question, a section's words, an entry's title. */
    static final List<String> WORD_FIELDS = List.of("text", "qtext", "stext", "title");
    /** The field of {@code base} (text, qtext, stext, title) for a language: the English one for "", else its language's. */
    static String wordField(String base, String lang) { return lang == null || lang.isEmpty() ? base + "2" : base + "_" + lang; }
    /** What F_WORDS holds on an entry whose words are in the English fields or in a language's own. */
    static final List<String> WORDS_NOW = words();
    private static List<String> words() { List<String> w = new ArrayList<>(); w.add(WORDS_FORM); w.addAll(WordForms.LANGUAGES); return List.copyOf(w); }
    /**
     * Doc values, numeric: the entry's language has been looked at by this version (0.8.5), so an entry in the English fields that is in no
     * language of its own is marked without being written again; an entry without it, of an index the English way only, is looked at.
     */
    static final String F_LANGS = "langs";
    static final long LANGS_FORM = 1;
    static final String K_SECTION = "section";
    static final String K_PART = "section-part";
    /** The carried part: the vector an older version made of a report's first 6,000 characters, kept until the report's own sections have theirs. */
    private static final String CARRY = "carry";

    /** Chunk budget (tokens by script) — the survey's sentence/structure chunks, no overlap, well
     *  under the ~2.5k-token "context cliff" (arXiv 2601.14123). */
    static final int CHUNK_TOKENS = 600;

    /** RRF weight by kind: the reviewed atomic unit outranks a long raw capture at equal rank. */
    private static double kindWeight(String kind) {
        // RRF discards score magnitudes, so a weight is worth "ranks": 1/(60+r) shifts ~1.6% per
        // rank. 0.92 on raw = a raw hit must lead a finding by ~5 ranks to outrank it — the
        // reviewed unit's prior over unreviewed material, measured by the bench, not a guess.
        return switch (kind == null ? "" : kind) {
            case "finding", "investigation", "article", K_SECTION, K_PART -> 1.0;   // a report's section counts as its report, by the section's kind (sectionWeight)
            default -> 0.92;   // raw / chunk
        };
    }

    private final LibraryStore store;

    LibraryStore store() { return store; }
    private final Analyzer analyzer = ANALYZER;

    /** One for the process: an analyzer is safe to share, and each one made anew builds its cutters again for every field (0.8.5). */
    private static final Analyzer ANALYZER = analyzer();

    /**
     * The index's analyzer: CJKAnalyzer for the fields every version reads, and the English way for the fields beside them that this one
     * reads ({@link #english}). One analyzer for writing and for searching, field by field.
     */
    static Analyzer analyzer() {
        Analyzer english = english();
        Map<String, Analyzer> fields = new HashMap<>(Map.of(F_TEXT2, english, F_QTEXT2, english, F_STEXT2, english, F_TITLE2, english));
        for (String lang : WordForms.LANGUAGES) for (String base : WORD_FIELDS) fields.put(wordField(base, lang), WordForms.of(lang));
        return new PerFieldAnalyzerWrapper(new CJKAnalyzer(), fields);
    }

    /**
     * The words cut the English way (0.8.5), as the measurement of 2026-11-27 chose: as CJKAnalyzer cuts them (full-width letters as
     * half-width, lower case, Chinese, Japanese and Korean characters in pairs, a few English words left out), with the possessive taken
     * off ("landlord's" is "landlord"), accents folded with the accented word kept ("García" is also "garcia"), and each word kept beside
     * its stem by KStem ("ferries" is also "ferry", "recalled" "recall"), a stem of fewer than three letters not kept ("elys" is not "e").
     * Not Porter or Snowball: they join "us" and "use", "university" and "universe", "Williams" and "William".
     */
    static Analyzer english() {
        return new Analyzer() {
            @Override protected TokenStreamComponents createComponents(String field) {
                Tokenizer source = new StandardTokenizer();
                TokenStream ts = new CJKWidthFilter(source);
                ts = new EnglishPossessiveFilter(ts);
                ts = new LowerCaseFilter(ts);
                ts = new CJKBigramFilter(ts);
                ts = new StopFilter(ts, CJKAnalyzer.getDefaultStopSet());
                ts = new ASCIIFoldingFilter(ts, true);
                ts = new KeywordRepeatFilter(ts);
                ts = new KStemFilter(ts);
                ts = new ShortStems(ts);
                ts = new RemoveDuplicatesTokenFilter(ts);
                return new TokenStreamComponents(source, ts);
            }
        };
    }

    /** Drops a stem of fewer than three letters; the word itself, kept beside it, stays. */
    private static final class ShortStems extends FilteringTokenFilter {
        private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
        private final KeywordAttribute keyword = addAttribute(KeywordAttribute.class);
        ShortStems(TokenStream in) { super(in); }
        @Override protected boolean accept() { return keyword.isKeyword() || term.length() >= 3; }
    }

    /**
     * The words of an entry in {@code field}: as every version reads them, and beside them (0.8.5) in the field of the same name with "2" on
     * the end, cut the English way ({@link #english}), or, for an entry written in one of the languages with fields of their own
     * ({@code lang}, WordForms), in that language's field, cut its way; the entry is marked as having those ({@link #F_WORDS}, the language's
     * code or {@link #WORDS_FORM}) and as looked at for its language ({@link #F_LANGS}).
     */
    private static void words(Document d, String field, String text, String lang) {
        d.add(new TextField(field, text, Field.Store.NO));
        d.add(new TextField(wordField(field, lang), text, Field.Store.NO));
        if (d.getField(F_WORDS) == null) {
            d.add(new StringField(F_WORDS, lang == null || lang.isEmpty() ? WORDS_FORM : lang, Field.Store.YES));
            d.add(new NumericDocValuesField(F_LANGS, LANGS_FORM));
        }
    }

    /** An entry's title in the words field of its language (the English one for ""). */
    private static void title(Document d, String title, String lang) { d.add(new TextField(wordField("title", lang), title, Field.Store.NO)); }

    /**
     * The language whose fields an entry's words go in: one of {@link WordForms#LANGUAGES} when the program's guess of the text's language
     * ({@link Languages#of}) is one of them and either clear or, by the function words, at least {@link Languages#CLEAR_MARGIN} ahead of the
     * next with one such word or more; else "" (the English fields, as for every other language). Measured on 2026-11-27 on the program's own
     * strings in seven languages (about 3,800 each, half to choose and half to check, a wrong language counted three times a missed one):
     * "clear" alone gave 3,407 strings their own language's fields and 28 another's, and Russian strings only 288 of 1,927; this rule 6,140
     * and 140 (Russian 750, none wrong; English strings given another language's 5 of 1,927); on the other half 6,272 and 145.
     */
    static String languageOf(String text) {
        Languages.Guess g = Languages.of(text);
        if (!WordForms.LANGUAGES.contains(g.code())) return "";
        boolean sure = g.clear() || (Languages.Guess.WORDS.equals(g.by()) && g.margin() >= Languages.CLEAR_MARGIN && g.evidence() >= 1);
        return sure ? g.code() : "";
    }

    /** A report's: the language recorded as the one it was written in, when there is one; else its text's. */
    static String languageOf(Investigation inv) {
        String said = inv.language() == null ? "" : inv.language().strip().toLowerCase(Locale.ROOT);
        if (!said.isEmpty()) return WordForms.LANGUAGES.contains(said) ? said : "";
        return languageOf(inv.title() + "\n" + inv.body());
    }
    private final Embeddings.Embedder embedder;
    private Reranker.Scorer reranker = Reranker.configured();

    /** Override the reranker (tests; the bench's arms). */
    public LibrarianIndex reranker(Reranker.Scorer r) { this.reranker = r == null ? Reranker.none() : r; return this; }

    /**
     * Who the searches of this index are for ({@link HeldBack}): a receiver that lets nothing in unless told, so a search leaves out the
     * reports, claims and saved pages of runs that let in what it does not, and their sections and parts with them. The reader counts what
     * it was not given, for the line its caller says.
     */
    private volatile HeldBack.Reader reader;
    public LibrarianIndex reader(HeldBack.Reader r) { this.reader = r; return this; }
    /** The reader this index searches for: the one it was given, else one that lets nothing in. */
    public HeldBack.Reader reader() { HeldBack.Reader r = reader; if (r == null) { r = HeldBack.ordinary(store); reader = r; } return r; }

    /** Cosine floor for a dense hit to count in plain search. RESEARCHZOSHO_EMBED_MIN overrides (per embedder). */
    static final double MIN_COSINE = Double.parseDouble(
            Config.get("RESEARCHZOSHO_EMBED_MIN", "0.47"));

    /**
     * The DESK's cosine floor (strict search: ask, established, the prompt push). Measured on the
     * live index 2026-09-03 with Qwen3-Embedding-0.6B AFTER chunking + generated contexts (which
     * raised every English query's baseline): junk questions top out at 0.46–0.52 ("zebra
     * crossings on the moon in 1740" → DeepSearchQA chunks at 0.52), while the weakest REAL
     * question's gold sits at 0.63 (JA claim → EN finding) and typical ones at 0.68–0.87. 0.58
     * splits them with margin on both sides. It is per embedder AND per index state — the old
     * 0.47 was right before chunking and wrong after. Re-run `librarian probe` on junk and gold
     * whenever the embedder or the chunking changes. RESEARCHZOSHO_EMBED_MIN_STRICT overrides.
     */
    static final double MIN_COSINE_STRICT = Double.parseDouble(
            Config.get("RESEARCHZOSHO_EMBED_MIN_STRICT", "0.58"));

    /**
     * The floors of a report's match by meaning (0.8.5): its question's vector over {@link #MIN_COSINE_QUESTION} makes it ABOUT the
     * words, one of its parts' over {@link #MIN_COSINE_SECTION} makes it MENTION them. PLACEHOLDERS at the desk's floor: they are to be
     * calibrated with the query's instruction in front of the query (a bare query sits near any short text), which is not this change's.
     */
    static final double MIN_COSINE_QUESTION = MIN_COSINE_STRICT;
    static final double MIN_COSINE_SECTION = MIN_COSINE_STRICT;

    /**
     * The same floors for a query sent with its model's instruction ({@link Embeddings.Embedder#instructsQueries}, 0.8.5): the floors above
     * were measured with bare queries, and an instructed query's cosines fall differently. A bare query sits near any very short text
     * ("N/A", a mark, a claim's title with no body: 0.41 to 0.70 for ten two-word searches), which is how unrelated claims passed the desk's
     * floor by meaning; an instructed one does not (0.08 to 0.35 over 122 searches). Measured on 2026-11-27 on a library of 6 reports, 46
     * claims and 76 saved pages (Qwen3-Embedding-0.6B), each floor chosen on half of the searches and counted on the other: plain search's
     * dense arm {@link #MIN_COSINE_INSTRUCTED} (above every search about nothing; 2 of 21 searches on a subject have their best entry under
     * it, against 8 of 21 bare under 0.53); the desk {@link #MIN_COSINE_STRICT_INSTRUCTED}, the same 0.58 (questions the library holds the
     * answer to 0.665 and over, questions about nothing 0.430 at most); a claim's or a summary's match by meaning
     * ({@link #MIN_COSINE_MATCH_INSTRUCTED}), whose two-word searches sit lower than questions (no search about nothing reaches it, three on
     * a subject fall under it and are left to their words); and a report's part ({@link #MIN_COSINE_SECTION_INSTRUCTED}: on 132 parts of 6
     * reports, every search about nothing under it, 4 of 21 on a subject left to their words). A model sent bare queries keeps the floors
     * above. RESEARCHZOSHO_EMBED_MIN_INSTRUCTED, …_STRICT_INSTRUCTED, …_MATCH_INSTRUCTED and …_SECTION_INSTRUCTED override.
     */
    static final double MIN_COSINE_INSTRUCTED = Double.parseDouble(Config.get("RESEARCHZOSHO_EMBED_MIN_INSTRUCTED", "0.43"));
    static final double MIN_COSINE_STRICT_INSTRUCTED = Double.parseDouble(Config.get("RESEARCHZOSHO_EMBED_MIN_STRICT_INSTRUCTED", "0.58"));
    static final double MIN_COSINE_MATCH_INSTRUCTED = Double.parseDouble(Config.get("RESEARCHZOSHO_EMBED_MIN_MATCH_INSTRUCTED", "0.445"));
    static final double MIN_COSINE_SECTION_INSTRUCTED = Double.parseDouble(Config.get("RESEARCHZOSHO_EMBED_MIN_SECTION_INSTRUCTED", "0.51"));

    /** The floor a query's vector is held to: plain search's or the desk's, the instructed one when the embedder instructs its queries. */
    double minCosine(boolean strict) {
        boolean instructed = embedder.instructsQueries();
        return strict ? (instructed ? MIN_COSINE_STRICT_INSTRUCTED : MIN_COSINE_STRICT) : (instructed ? MIN_COSINE_INSTRUCTED : MIN_COSINE);
    }

    /** The floor of a claim's or a summary's match by meaning ({@link #nearByMeaning}): the desk's for a bare query, its own for an instructed one. */
    double matchCosine() { return embedder.instructsQueries() ? MIN_COSINE_MATCH_INSTRUCTED : MIN_COSINE_STRICT; }

    /** The floor of a report's part's match by meaning: {@link #MIN_COSINE_SECTION} for a bare query, its own for an instructed one. */
    double sectionCosine() { return embedder.instructsQueries() ? MIN_COSINE_SECTION_INSTRUCTED : MIN_COSINE_SECTION; }

    /**
     * Where one report's question stands for a search by meaning (0.8.5): its cosine with the search's words, its place among the
     * library's report questions (1 is the nearest) and how many there are, how far it stands above the next one, and above the MEDIAN
     * of the cosines of all the library's questions for this search. A short search is near most short texts alike, so one fixed floor
     * told the reports about it from the others by about 0.01 (two-word searches: off-subject up to 0.342, on-subject 0.30 to 0.37);
     * the median says how near the search is to every question, and a question about it stands above that. {@link #about} is the rule;
     * {@code explain} prints these.
     */
    public record QuestionStanding(String id, double cosine, int place, int of, double aboveNext, double median) {
        public double aboveMedian() { return cosine - median; }
    }

    /**
     * The rule's numbers, measured 2026-11-27 with the query's instruction in front of the query on 142 report questions and 71 labelled
     * searches, chosen on half and counted on the other half; three bands by the search's words. A whole question ({@link #ABOUT_LONG_WORDS}
     * words or more): no report wrongly about it and none missed, on either half and at 16 to 142 questions. Four or five words
     * ({@link #ABOUT_MID_WORDS}; 13 searches on the subject and 13 off it): the stricter of the two the measurement offered, 1 report
     * wrongly about it in 26 searches and 2 missed, against 3 wrongly and none missed, because the owner asked for "the reports that deal
     * with that and that only": a report missed as about the words is still found as one that mentions them, and a wrong report listed as
     * about them is the fault he named. One to three words: matched by words first; by meaning few wrongly about it, flat as the library
     * grows, and about four in ten of the reports about it that its words miss too are missed. A margin over the next question was tried
     * and failed when two reports are on one subject. Without the query's instruction none of these hold.
     */
    static final int ABOUT_LONG_WORDS = 6, ABOUT_MID_WORDS = 4;
    static final double ABOUT_FLOOR_LONG = 0.46, ABOUT_MARGIN_LONG = 0.34;
    static final double ABOUT_FLOOR_MID = 0.59, ABOUT_MARGIN_MID = 0.40;
    static final double ABOUT_FLOOR_SHORT = 0.40, ABOUT_MARGIN_SHORT = 0.29;
    /** With fewer report questions than this having their vectors (a small library, or one whose vectors are still being made), no report is about a search by meaning: there is no middle to stand above. My placeholder. */
    static final int ABOUT_FEWEST = 5;

    /**
     * Whether a report is ABOUT a search by its question's vector: its cosine is at least the floor, and that cosine minus the median of
     * the cosines of all the library's questions for the search is at least the margin, both by the search's length
     * ({@link #ABOUT_LONG_WORDS}). Two questions level with each other stand alike above the median, so both are about it or neither. With
     * fewer than {@link #ABOUT_FEWEST} questions there is no median to stand above, and no report is about the search by meaning.
     */
    static boolean about(QuestionStanding q, int searchWords) {
        if (q.of() < ABOUT_FEWEST) return false;
        return q.cosine() >= floorFor(searchWords) && q.aboveMedian() >= marginFor(searchWords);
    }

    /**
     * The floor and the margin of a search none of whose words any entry holds in any form (0.8.5): a search in one language of reports
     * written in another ("ヒートポンプ 寒冷地" of a report asking how well heat pumps work in very cold climates), decided by meaning alone.
     * Measured on 2026-11-27 with the query's instruction, by a rule written before the count: 114 searches of one to three words in
     * Japanese, Chinese, Korean, German, French and Spanish of a library of 9 reports (8 in English, 1 in Japanese), and English ones of the
     * same reports' questions put in Japanese, German and Spanish, each as the search asks it (a word no entry holds first put as the
     * nearest one some entry does); 70 of them held no word in any form. Chosen on half among floors 0.30 to 0.50 and margins 0.10 to
     * 0.29, a wrong report about a search counted three times a right one: 17 of 22 searches on a subject found their report and none a
     * wrong one (the short band's 0.40 and 0.29 found 14); on the other half 19 of 21 and none wrong (17). Under a margin of 0.25 a second
     * report on one subject was taken too (the library's two on the same ferries). Searches about nothing the library holds reached 0.26
     * at most, 0.15 above the median. Nine questions are few: the median of nine moves with each one, and a larger library
     * has near subjects these searches did not meet.
     */
    static final double ABOUT_FLOOR_UNHELD = 0.35, ABOUT_MARGIN_UNHELD = 0.25;

    /** Whether a report is about a search none of whose words is held, by {@link #ABOUT_FLOOR_UNHELD} and {@link #ABOUT_MARGIN_UNHELD}. */
    static boolean aboutUnheld(QuestionStanding q) {
        return q.of() >= ABOUT_FEWEST && q.cosine() >= ABOUT_FLOOR_UNHELD && q.aboveMedian() >= ABOUT_MARGIN_UNHELD;
    }

    /** The floor and the margin of a search of this many words. */
    static double floorFor(int words) { return words >= ABOUT_LONG_WORDS ? ABOUT_FLOOR_LONG : words >= ABOUT_MID_WORDS ? ABOUT_FLOOR_MID : ABOUT_FLOOR_SHORT; }
    static double marginFor(int words) { return words >= ABOUT_LONG_WORDS ? ABOUT_MARGIN_LONG : words >= ABOUT_MID_WORDS ? ABOUT_MARGIN_MID : ABOUT_MARGIN_SHORT; }

    /** A search's length in words, as the rule counts it: the words between spaces, a run of Chinese, Japanese or Korean characters a word for every two. */
    static int searchWords(String words) {
        int n = 0;
        for (String w : (words == null ? "" : words).strip().split("\\s+")) {
            if (w.isEmpty()) continue;
            int cjk = 0; for (int i = 0; i < w.length(); i++) { char c = w.charAt(i); if ((c >= 0x3040 && c <= 0x30ff) || (c >= 0x4e00 && c <= 0x9fff) || (c >= 0xac00 && c <= 0xd7af)) cjk++; }
            n += cjk >= 2 ? (cjk + 1) / 2 + (w.length() > cjk ? 1 : 0) : 1;
        }
        return n;
    }

    /**
     * Where the library's report questions stand for the query vector {@code qv}, nearest first: every question's cosine is computed (an
     * exact search over the questions, one dot product each: about 0.3 M multiplications at 300 reports, 10 M at 10,000), so the median
     * is of all of them; the ids are read for the questions at or above {@code from} only. A question whose vector is still due is not
     * among them.
     */
    List<QuestionStanding> questionStandings(IndexSearcher searcher, float[] qv, double from) throws IOException {
        Query questions = new BooleanQuery.Builder().add(new TermQuery(new Term(F_KIND, "investigation")), BooleanClause.Occur.FILTER)
                .add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.FILTER).build();
        int n = searcher.count(questions);
        if (n == 0) return List.of();
        ScoreDoc[] all = searcher.search(new KnnFloatVectorQuery(F_VEC, qv, n, questions), n).scoreDocs;   // those with a vector
        double[] cos = new double[all.length];
        for (int i = 0; i < all.length; i++) cos[i] = 2.0 * all[i].score - 1.0;   // Lucene's COSINE score is (1 + cos) / 2
        double[] sorted = cos.clone(); Arrays.sort(sorted);
        double median = sorted.length == 0 ? 0 : sorted.length % 2 == 1 ? sorted[sorted.length / 2] : (sorted[sorted.length / 2 - 1] + sorted[sorted.length / 2]) / 2;
        StoredFields stored = searcher.storedFields();
        List<QuestionStanding> out = new ArrayList<>();
        for (int i = 0; i < all.length && cos[i] >= from; i++)
            out.add(new QuestionStanding(stored.document(all[i].doc, Set.of(F_ID)).get(F_ID), cos[i], i + 1, all.length, i + 1 < all.length ? cos[i] - cos[i + 1] : 0, median));
        return out;
    }

    /** The standings of questions given nearest first with their cosines (a test's), as {@link #questionStandings} makes them. */
    static List<QuestionStanding> standings(List<String> ids, List<Double> cos) {
        double[] sorted = new double[cos.size()]; for (int i = 0; i < sorted.length; i++) sorted[i] = cos.get(i);
        Arrays.sort(sorted);
        double median = sorted.length == 0 ? 0 : sorted.length % 2 == 1 ? sorted[sorted.length / 2] : (sorted[sorted.length / 2 - 1] + sorted[sorted.length / 2]) / 2;
        List<QuestionStanding> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) out.add(new QuestionStanding(ids.get(i), cos.get(i), i + 1, ids.size(), i + 1 < ids.size() ? cos.get(i) - cos.get(i + 1) : 0, median));
        return out;
    }

    /** A word's forms, as a match by words takes them: the one place a word's other forms (its singular and plural) are put in. The word alone today. */
    static Set<String> forms(String word) {
        Set<String> had = FORMS.get(word);
        if (had != null) return had;
        Set<String> out = new LinkedHashSet<>(); out.add(word);
        try (TokenStream ts = ENGLISH.tokenStream(F_TEXT2, word)) {   // since 0.8.5: its stem by KStem, its letters without accents, without the possessive
            CharTermAttribute t = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) out.add(t.toString());
            ts.end();
        } catch (IOException impossible) { /* a string in memory */ }
        if (FORMS.size() > 20_000) FORMS.clear();
        FORMS.put(word, Collections.unmodifiableSet(out));
        return out;
    }

    private static final Analyzer ENGLISH = english();

    /**
     * A word's forms in a language's fields (0.8.5, WordForms): the word as cut, its folded form and its stem, marked; the word alone when
     * the language keeps it as it is. The English ones ({@link #forms}) for "".
     */
    static Set<String> forms(String lang, String word) {
        if (lang == null || lang.isEmpty()) return forms(word);
        String key = lang + "\u0000" + word;
        Set<String> had = FORMS.get(key);
        if (had != null) return had;
        Set<String> out = new LinkedHashSet<>();
        try (TokenStream ts = WordForms.of(lang).tokenStream(wordField("text", lang), word)) {
            CharTermAttribute t = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) out.add(t.toString());
            ts.end();
        } catch (IOException impossible) { /* a string in memory */ }
        if (out.isEmpty()) out.add(word);
        if (FORMS.size() > 20_000) FORMS.clear();   // a search asks the same few words' forms in every field, many times
        FORMS.put(key, Collections.unmodifiableSet(out));
        return out;
    }

    /** The forms of the words asked lately, by language and word: one search cuts each of its words in six chains for every field it asks. */
    private static final Map<String, Set<String>> FORMS = new ConcurrentHashMap<>();

    /** The languages whose word fields this index holds (0.8.5): the search asks those as well as the English ones. */
    static List<String> languagesIn(IndexReader r) throws IOException {
        List<String> out = new ArrayList<>();
        for (String lang : WordForms.LANGUAGES) if (r.docFreq(new Term(F_WORDS, lang)) > 0) out.add(lang);
        return out;
    }

    /** F_WORDS is one of {@link #WORDS_NOW}: the entry's words are in the English fields or in its language's. */
    private static Query wordsNow() {
        List<BytesRef> v = new ArrayList<>(); for (String w : WORDS_NOW) v.add(new BytesRef(w));
        return new TermInSetQuery(F_WORDS, v);
    }

    /** How many entries have their words in the English fields or in a language's. */
    private static int wordsNowCount(IndexReader r) throws IOException { int n = 0; for (String w : WORDS_NOW) n += r.docFreq(new Term(F_WORDS, w)); return n; }


    public LibrarianIndex(LibraryStore store) {
        this(store, Embeddings.configured());
    }

    public LibrarianIndex(LibraryStore store, Embeddings.Embedder embedder) {
        this.store = store;
        this.embedder = embedder == null ? Embeddings.none() : embedder;
    }

    /** Whether a search here went by words because its embeddings server, stopped while unused, is being started: what the search's answer says. */
    private volatile boolean byWordsWhileStarting;
    public boolean byWordsWhileStarting() { return byWordsWhileStarting; }

    /**
     * Whether a search here went by words because its embeddings server is set and gave no vector, and is not being started: one behind
     * llama-swap whose container could not start, one on another machine that is away. Said too, so a search never goes by words in silence.
     */
    private volatile boolean byWordsNoAnswer;

    /** Whether a search here held none of its words in any entry, in any form, and went by meaning alone (0.8.5): what its answer says. */
    private volatile boolean byMeaningAlone;

    /**
     * What a search's answer says of how it went: by words although search by meaning is set, or (0.8.5) by meaning alone because no entry
     * holds any of its words in any form (a search in one language of a library written in another); null when there is nothing to say.
     */
    public String byWordsSaid() {
        if (byWordsWhileStarting) return Pages.t("Searched by words this time: search by meaning is starting.");
        if (byWordsNoAnswer) return Pages.t("Searched by words this time: search by meaning did not answer.");
        if (byMeaningAlone) return Pages.t("Searched by meaning alone: no entry holds these words in any form.");
        return null;
    }

    /** Whether no entry holds any word of {@code words} in any form (0.8.5): the words cut as the index cuts them, each looked up as held() does. */
    static boolean noneHeld(IndexReader r, String words) throws IOException {
        List<String> terms = Passages.terms(Asked.of(words).loose() + " " + String.join(" ", Asked.of(words).phrases()));
        if (terms.isEmpty()) return false;
        for (String t : terms) if (held(r, t)) return false;
        return true;
    }

    /**
     * Open a writer, WAITING for the lock: the abstracting crew and a rebuild ran in two JVMs at
     * once (2026-09-03) and the second died on "Lock held by another program". A rebuild holds
     * the lock for minutes; a crew waits its turn instead of failing the article it just wrote.
     */
    private static IndexWriter openWriter(Directory dir, Analyzer analyzer) throws IOException { return openWriter(dir, analyzer, null); }

    /** The same with {@code merges} as the writer's merge policy (null: Lucene's own). */
    private static IndexWriter openWriter(Directory dir, Analyzer analyzer, MergePolicy merges) throws IOException { return openWriter(dir, analyzer, merges, WRITER_LOCK_WAIT_MS); }

    /** The same, waiting at most {@code waitMs} for another writer's lock. */
    private static IndexWriter openWriter(Directory dir, Analyzer analyzer, MergePolicy merges, long waitMs) throws IOException {
        long deadline = System.currentTimeMillis() + waitMs;
        while (true) {
            try {
                IndexWriterConfig c = new IndexWriterConfig(analyzer);
                if (merges != null) c.setMergePolicy(merges);
                if (merges instanceof OnlyThose) c.setMergeScheduler(quietMerges());   // a removal's rewrite: its failure is said once, by its caller
                return new IndexWriter(dir, c);
            } catch (LockObtainFailedException e) {
                if (System.currentTimeMillis() > deadline) throw e;
                try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw e; }
            }
        }
    }

    /** How long a writer waits for another process's lock before giving up (a rebuild ≈ 10 min). */
    static long WRITER_LOCK_WAIT_MS = 15 * 60 * 1000L;

    /** This thread's one reader of this index while {@link #oneReader} is open (0.8.5). */
    private final ThreadLocal<Shared> shared = new ThreadLocal<>();

    private static final class Shared { Directory dir; DirectoryReader reader; }

    /** What {@link #oneReader} gives: closing it closes the reader it opened. */
    public interface OneReader extends AutoCloseable { @Override void close() throws IOException; }

    /**
     * While this is open, the search, the match and the word used instead of one request on this thread share one reader of the index,
     * opened at the first of them and closed with this (0.8.5): a search without a kind opened about nine, each 8 to 10 ms on a library of
     * 500 MB. Inside an open one it does nothing; outside it every call opens its own reader as before.
     */
    public OneReader oneReader() {
        if (shared.get() != null) return () -> { };
        Shared s = new Shared();
        shared.set(s);
        return () -> {
            shared.remove();
            try { if (s.reader != null) s.reader.close(); } finally { if (s.dir != null) s.dir.close(); }
        };
    }

    /** A reader for one call: the one shared on this thread while {@link #oneReader} is open (closing it then leaves it open), else one of its own. */
    private Reading reading(Directory dir) throws IOException {
        Shared s = shared.get();
        if (s == null) { DirectoryReader r = DirectoryReader.open(dir); PRESENT.set(languagesIn(r)); return new Reading(r, true); }
        if (s.reader == null) { s.dir = openDir(store.luceneDir()); s.reader = DirectoryReader.open(s.dir); }
        PRESENT.set(languagesIn(s.reader));
        return new Reading(s.reader, false);
    }

    /** The languages whose word fields the reader this thread last opened holds (0.8.5): a match asks those of them only. */
    private static final ThreadLocal<List<String>> PRESENT = new ThreadLocal<>();

    private static List<String> present() { List<String> p = PRESENT.get(); return p == null ? WordForms.LANGUAGES : p; }

    private record Reading(DirectoryReader reader, boolean own) implements AutoCloseable {
        @Override public void close() throws IOException { if (own) reader.close(); }
    }

    /** The largest segment a conversion's writers merge (0.8.5). */
    static final double CONVERT_SEGMENT_MB = 64;

    /**
     * The merges of a conversion's writers (0.8.5): new segments up to {@link #CONVERT_SEGMENT_MB} are merged among themselves, and a larger
     * segment, which holds the entries being written again, is left as it is (it is dropped whole when its last entry is). With Lucene's own
     * merges each writer's close waited while the large segment was written again, holding mostly entries about to be replaced: a library of
     * 18,560 entries (456 MB) took over twelve minutes, waiting for merges in every sample taken (2026-11-27).
     */
    static MergePolicy convertingMerges() {
        TieredMergePolicy tiers = new TieredMergePolicy();
        tiers.setMaxMergedSegmentMB(CONVERT_SEGMENT_MB);
        long most = (long) (CONVERT_SEGMENT_MB * 1024 * 1024);
        return new FilterMergePolicy(tiers) {
            @Override public MergeSpecification findMerges(MergeTrigger trigger, SegmentInfos infos, MergeContext context) throws IOException {
                MergeSpecification all = super.findMerges(trigger, infos, context);
                if (all == null) return null;
                MergeSpecification small = new MergeSpecification();
                for (OneMerge m : all.merges) {
                    boolean fits = true;
                    for (SegmentCommitInfo s : m.segments) if (s.sizeInBytes() > most) { fits = false; break; }
                    if (fits) small.add(m);
                }
                return small.merges.isEmpty() ? null : small;
            }
        };
    }

    /** After a conversion: Lucene's own merges once, on the caller's thread, so a person's next write does not wait for them. */
    private void settle(Directory dir) throws IOException {
        try (IndexWriter w = openWriter(dir, analyzer)) { w.maybeMerge(); }
    }

    /**
     * The instrument behind a puzzling answer: each arm's raw view of a query — the sparse
     * top-k with BM25 scores (plain and strict), the dense top-k with cosines and whether each
     * clears the floor. `librarian probe <query>` prints it. Built 2026-09-03 when the desk
     * returned DeepSearchQA for "zebra crossings on the moon in 1740" and a by-hand cosine
     * said it could not have.
     */
    /** Whether a raw capture's text is in the index (chunks under its name) — false for a linked file that was indexed while its drive was away. */
    public boolean hasChunks(String fileName) throws IOException {
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return false;
            try (DirectoryReader r = DirectoryReader.open(dir)) {
                return new IndexSearcher(r).count(new TermQuery(new Term(F_PARENT, fileName))) > 0;
            }
        }
    }

    public String explain(String query, int k) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return "(no index)";
            try (DirectoryReader r = DirectoryReader.open(dir)) {
                IndexSearcher searcher = new OneLibrary(r);
                StoredFields stored = searcher.storedFields();
                sb.append("query: ").append(query);
                // a text whose query Lucene does not take whole is asked by its most telling words, as the search asks it (QueryBudget)
                String words = query;
                if (!QueryBudget.fits(searcher, QueryBudget.built(u -> explainArm(query, true), null))) {
                    words = QueryBudget.text(QueryBudget.fitting(searcher, units(query), query, t -> heldCount(r, t), u -> explainArm(QueryBudget.text(u), true)));
                    sb.append("\ntoo long for one query; asked by its most telling words: ").append(words);
                }
                Query plain = new QueryParser(F_TEXT, analyzer).parse(QueryParser.escape(words));
                sb.append("\nparsed: ").append(plain).append("\nstrict: ").append(atLeastHalf(plain)).append('\n');
                for (String arm : new String[]{"sparse", "sparse-strict"}) {
                    Query q = explainArm(words, arm.equals("sparse-strict"));
                    ScoreDoc[] hits = searcher.search(q, k).scoreDocs;
                    sb.append(arm).append(" (").append(hits.length).append("):\n");
                    for (ScoreDoc sd : hits) {
                        Document d = stored.document(sd.doc);
                        sb.append(String.format("  %7.3f  %-6s %s%n", sd.score, d.get(F_KIND), "chunk".equals(d.get(F_KIND)) ? d.get(F_PARENT) + " #chunk" : K_SECTION.equals(d.get(F_KIND)) ? d.get(F_PARENT) + " ## " + d.get(F_HEADING) : d.get(F_ID)));
                    }
                }
                float[] qv = embedder.embedQuery(query);
                if (qv == null) { sb.append("dense: (no embedder)\n"); return sb.toString(); }
                double minScore = (1.0 + minCosine(false)) / 2.0, minStrict = (1.0 + minCosine(true)) / 2.0;
                List<QuestionStanding> qs = questionStandings(searcher, qv, -1);   // ABOUT by meaning: the rule's inputs, for the measurer
                int length = searchWords(query);
                sb.append("report questions by meaning (").append(qs.isEmpty() ? 0 : qs.get(0).of()).append(" with vectors; median ").append(qs.isEmpty() ? "-" : String.format(Locale.ROOT, "%.3f", qs.get(0).median()))
                        .append("; the search is ").append(length).append(" word(s): about at a cosine of ").append(floorFor(length))
                        .append(" or more and ").append(marginFor(length)).append(" above the median, with ").append(ABOUT_FEWEST).append(" questions or more):\n");
                for (QuestionStanding q : qs.subList(0, Math.min(k, qs.size())))
                    sb.append(String.format(Locale.ROOT, "  cos %.3f place %d of %d above-next %.3f above-median %.3f %-6s %s%n", q.cosine(), q.place(), q.of(), q.aboveNext(), q.aboveMedian(), about(q, length) ? "ABOUT" : "-", q.id()));
                for (String field : new String[]{F_VEC, F_SVEC}) {
                    TopDocs dense = searcher.search(new KnnFloatVectorQuery(field, qv, k), k);
                    sb.append(field.equals(F_VEC) ? "dense" : "dense, report sections").append(" (search floor cosine ").append(minCosine(false)).append(", desk floor ").append(minCosine(true)).append(embedder.instructsQueries() ? ", the query instructed" : "").append("):\n");
                    for (ScoreDoc sd : dense.scoreDocs) {
                        Document d = stored.document(sd.doc);
                        String verdict = sd.score >= minStrict ? "PASS desk" : sd.score >= minScore ? "search-only" : "below";
                        sb.append(String.format("  score %.3f cos %.3f %-11s %-6s %s%n", sd.score, 2 * sd.score - 1, verdict,
                                d.get(F_KIND), "chunk".equals(d.get(F_KIND)) ? d.get(F_PARENT) + " #chunk" : K_PART.equals(d.get(F_KIND)) ? d.get(F_PARENT) + " ## " + d.get(F_HEADING) : d.get(F_ID)));
                    }
                }
            } catch (ParseException e) {
                return "unparseable query: " + e.getMessage();
            }
        }
        return sb.toString();
    }

    /** One arm of {@link #explain}, as the search asked before 0.8.5: a report in this form by its question and sections, any other entry by its text. */
    private Query explainArm(String words, boolean strict) throws ParseException {
        Query plain = new QueryParser(F_TEXT, analyzer).parse(QueryParser.escape(words));
        Query question = new QueryParser(F_QTEXT, analyzer).parse(QueryParser.escape(words)), sections = new QueryParser(F_STEXT, analyzer).parse(QueryParser.escape(words));
        return new BooleanQuery.Builder()
                .add(new BooleanQuery.Builder().add(strict ? atLeastHalf(plain) : plain, BooleanClause.Occur.MUST).add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.MUST_NOT).build(), BooleanClause.Occur.SHOULD)
                .add(strict ? atLeastHalf(question) : question, BooleanClause.Occur.SHOULD).add(strict ? atLeastHalf(sections) : sections, BooleanClause.Occur.SHOULD)
                .setMinimumNumberShouldMatch(1).build();
    }

    /**
     * The desk's sparse rule — how many of a question's terms a document must carry to count as
     * a holding. MEASURED 2026-09-03 on the shelf's 28 agent questions (BM25-only, top-10 / top-3
     * miss): plain search 50.0 / 82.1; "half the terms" 96.4 / 100 — agent questions run 20–40
     * terms and no document carries half of them; 25% 57.1 / 82.1; a fixed 2 or 3, or half capped
     * at 3, all 50.0 / 82.1 — identical to plain search, i.e. the floor costs NOTHING on real
     * questions while "zebra crossings on the moon in 1740" (one matching term) still returns
     * nothing. Default {@code cap:3}: half the terms for short queries, three for long ones.
     * RESEARCHZOSHO_DESK_MSM = half | pct:N | cap:N | N.
     */
    static final String DESK_MSM = Config.get("RESEARCHZOSHO_DESK_MSM", "cap:3");

    /**
     * The strict rule with the index at hand: {@code rare:N[:P]} keeps the minimum of N (half, capped) AND requires at least one
     * matched term to be rare on this shelf — in at most P percent of its documents (default 10). Three common words of a
     * 25-word question ("model", "video", "human") are enough for {@code cap:3}, so the desk never said "holds nothing" to a
     * long question (2026-10-03); a rare word shared is what makes a document about the question.
     */
    static Query atLeastHalf(Query parsed, IndexReader reader) throws IOException {
        String rule = DESK_MSM.toLowerCase(Locale.ROOT).strip();
        if (!rule.startsWith("rare:") || !(parsed instanceof BooleanQuery bq)) return atLeastHalf(parsed);
        String[] parts = rule.split(":");
        int cap = Integer.parseInt(parts[1]);
        double pct = parts.length > 2 ? Integer.parseInt(parts[2]) : 10;
        int should = 0;
        var rare = new BooleanQuery.Builder();
        int rareTerms = 0, maxDoc = Math.max(1, reader.maxDoc());
        for (var c : bq.clauses()) {
            if (c.occur() != BooleanClause.Occur.SHOULD) continue;
            should++;
            if (c.query() instanceof TermQuery tq) {
                int df = reader.docFreq(tq.getTerm());
                if (df >= 1 && 100.0 * df / maxDoc <= pct) { rare.add(tq, BooleanClause.Occur.SHOULD); rareTerms++; }
            } else if (c.query() instanceof SynonymQuery sq) {   // a word and its stem in the English fields (0.8.5): rare when any of its forms is
                for (Term t : sq.getTerms()) {
                    int df = reader.docFreq(t);
                    if (df >= 1 && 100.0 * df / maxDoc <= pct) { rare.add(sq, BooleanClause.Occur.SHOULD); rareTerms++; break; }
                }
            }
        }
        if (should <= 1) return parsed;
        var b = new BooleanQuery.Builder();
        for (var c : bq.clauses()) b.add(c);
        b.setMinimumNumberShouldMatch(Math.min(should, Math.min(cap, (should + 1) / 2)));
        if (rareTerms == 0) return new MatchNoDocsQuery("no rare term of the question is on this shelf");
        b.add(rare.setMinimumNumberShouldMatch(1).build(), BooleanClause.Occur.MUST);
        return b.build();
    }

    /**
     * The desk's COVERAGE floor: the share of a question's rarity-weighted words (BM25 idf mass) a document must carry to count
     * as a holding; 0 turns it off. A minimum number of matched words cannot tell a holding from a long captured page that
     * has three common words of a 25-word question, nor can "one rare word shared" — a long page has nearly any word once
     * (measured 2026-10-03 on 303 agent questions and 10 long questions about nothing on the shelf: cap:3 108 hits and 10 of 10
     * junk answered; rare:3:5 117 hits and 10 of 10). Words the shelf lacks entirely count toward the mass a document must
     * carry: a question about things the shelf holds nothing on is covered by nothing. RESEARCHZOSHO_DESK_COVER.
     */
    static final double DESK_COVER = Double.parseDouble(Config.get("RESEARCHZOSHO_DESK_COVER", "0.4"));

    /**
     * The kinds the coverage floor applies to: the long texts — captured documents and their chunks, investigations, articles —
     * which have most words once; a finding is one claim and is judged by the minimum-match rule alone. RESEARCHZOSHO_DESK_COVER_KINDS.
     */
    private static final Set<String> COVERED_KINDS = Set.of(Config.get("RESEARCHZOSHO_DESK_COVER_KINDS", "raw,chunk,investigation,article").split("\\s*,\\s*"));

    /**
     * The sparse hits that count: a shelf entry (finding, investigation, article — a short text about one thing) on the
     * minimum-match rule alone; a captured document or its chunk only when it carries at least {@link #DESK_COVER} of the
     * question's idf mass. Measured 2026-10-03 on the live shelf: the floor on everything at 0.4 took the shelf's own
     * questions from 108 to 28 hits of 303; on captured pages alone it leaves them at 108 and answers 0 of 10 junk questions.
     */
    private static ScoreDoc[] covered(IndexSearcher searcher, IndexReader reader, Query asked, ScoreDoc[] hits) throws IOException {
        StoredFields stored = searcher.storedFields();
        List<Term> terms = new ArrayList<>();
        if (asked instanceof TermQuery tq) terms.add(tq.getTerm());
        else if (asked instanceof BooleanQuery bq) for (var c : bq.clauses()) if (c.query() instanceof TermQuery tq) terms.add(tq.getTerm());
        if (terms.isEmpty()) return hits;
        int n = Math.max(1, reader.maxDoc());
        double all = 0;
        double[] idf = new double[terms.size()];
        int[] df = new int[terms.size()];
        for (int i = 0; i < terms.size(); i++) {
            df[i] = reader.docFreq(terms.get(i));
            idf[i] = Math.log(1 + (n - df[i] + 0.5) / (df[i] + 0.5));
            all += idf[i];
        }
        if (all == 0) return hits;
        List<ScoreDoc> keep = new ArrayList<>();
        for (ScoreDoc sd : hits) {
            Document d = stored.document(sd.doc, RANKED);
            String kind = d.get(F_KIND);
            // a report's question is a short text, judged as a claim is; a section is a long one, with its report's question beside it (0.8.5)
            boolean question = "investigation".equals(kind) && REPORT_FORM.equals(d.get(F_FORM));
            if (question || !(COVERED_KINDS.contains(kind) || K_SECTION.equals(kind))) { keep.add(sd); continue; }
            String field = K_SECTION.equals(kind) ? F_STEXT : F_TEXT;
            double have = 0;
            for (int i = 0; i < terms.size(); i++) {
                if (df[i] > 0 && searcher.explain(new TermQuery(new Term(field, terms.get(i).bytes())), sd.doc).isMatch()) have += idf[i];
            }
            if (have / all >= DESK_COVER) keep.add(sd);
        }
        return keep.toArray(ScoreDoc[]::new);
    }

    /** A parsed OR-of-terms query rewritten to require a minimum number of its clauses. */
    static Query atLeastHalf(Query parsed) {
        if (!(parsed instanceof BooleanQuery bq)) return parsed;
        var b = new BooleanQuery.Builder();
        int should = 0;
        for (var c : bq.clauses()) {
            b.add(c);
            if (c.occur() == BooleanClause.Occur.SHOULD) should++;
        }
        if (should > 1) b.setMinimumNumberShouldMatch(Math.min(should, minimumMatch(should)));
        return b.build();
    }

    static int minimumMatch(int terms) {
        String rule = DESK_MSM.toLowerCase(Locale.ROOT).strip();
        if (rule.equals("half")) return (terms + 1) / 2;
        if (rule.startsWith("pct:")) return Math.max(1, (int) Math.ceil(terms * Integer.parseInt(rule.substring(4)) / 100.0));
        if (rule.startsWith("cap:")) return Math.min(Integer.parseInt(rule.substring(4)), (terms + 1) / 2);   // half, capped
        if (rule.startsWith("rare:")) return Math.min(Integer.parseInt(rule.split(":")[1]), (terms + 1) / 2);   // half, capped; the rarity needs the index
        try { return Math.max(1, Integer.parseInt(rule)); } catch (NumberFormatException e) { return (terms + 1) / 2; }
    }

    /**
     * Why a rebuild must NOT run right now, or null. An embedder that is configured but not
     * answering would rebuild the index WITHOUT vectors — the desk silently drops to BM25-only
     * (measured: 50% vs 43% top-10 miss) until someone re-embeds. Keeping the old index is the
     * right failure. Written the day the Ada was released for other work (2026-09-04).
     */
    public static String rebuildBlocker(Embeddings.Embedder embedder) {
        if (embedder == null || "none".equals(embedder.modelId())) return null;
        float[] v;
        try { v = embedder.embed("ping"); } catch (Exception e) { v = null; }
        return v == null ? "embedder " + embedder.modelId() + " is configured but not answering — keeping the existing index (rebuild when it is back, or RESEARCHZOSHO_EMBED=off for a sparse-only index)" : null;
    }

    /** Add the dense vector when an embedder is configured; silently BM25-only otherwise. */
    private void addVector(Document d, String text) {
        float[] v = embedder.embed(text);
        if (v != null && v.length > 0) d.add(new KnnFloatVectorField(F_VEC, v, VectorSimilarityFunction.COSINE));
    }

    /** One search hit — enough to cite and to fetch the full entry by id. */
    /**
     * One search hit — enough to cite and to fetch the full entry by id. For a report (0.8.5), {@code section} is the heading of the section
     * that matched best and {@code snippet} its passage, read from the index; "" for a report in an older form, whose passage is found in its text.
     */
    public record Hit(String id, String kind, String state, String title, float score, String snippet, String section) {
        public Hit(String id, String kind, String state, String title, float score) {
            this(id, kind, state, title, score, "", "");
        }
        public Hit(String id, String kind, String state, String title, float score, String snippet) {
            this(id, kind, state, title, score, snippet, "");
        }
    }

    /** Add or replace one finding in the index (keyed by id — idempotent). */
    public synchronized void upsert(Finding f) throws IOException {
        Document d = toDoc(f);
        writing(WRITER_LOCK_WAIT_MS, w -> w.updateDocument(new Term(F_ID, f.id()), d));
    }

    /** What a writer of this index does, on whichever writer it is handed. */
    @FunctionalInterface interface Writing { void on(IndexWriter w) throws IOException; }

    /**
     * {@code work} on a writer of this index: the one a rewrite of the index's files holds in this process while it runs, committed
     * at once ({@link IndexRewrites}, 2026-12-06: a rewrite holds the index for a minute or more on a large library, and no writer of the
     * process waits behind it); else one opened for it, waiting at most {@code waitMs} for another program's lock.
     */
    void writing(long waitMs, Writing work) throws IOException {
        long deadline = System.currentTimeMillis() + waitMs;
        while (true) {
            // asked again at each try: a rewrite that began meanwhile in this process is gone through, never waited for
            if (IndexRewrites.onTheRewritesWriter(store.luceneDir(), work)) return;
            try (Directory dir = openDir(store.luceneDir());
                 IndexWriter w = openWriter(dir, analyzer, null, -1)) {   // one try: the loop waits, asking for the rewrite's writer between tries
                work.on(w);
                return;
            } catch (LockObtainFailedException busy) {
                if (System.currentTimeMillis() > deadline) throw busy;
                try { Thread.sleep(250); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw busy; }
            }
        }
    }

    /** One entry and its chunks out of the index, by id. */
    public synchronized void remove(String id) throws IOException { remove(id, WRITER_LOCK_WAIT_MS); }

    /** The same, waiting at most {@code waitMs} for another writer's lock (a removal the person waits for: {@link Removal#INDEX_WAIT_MS}). */
    public synchronized void remove(String id, long waitMs) throws IOException {
        writing(waitMs, w -> w.deleteDocuments(new Term(F_ID, id), new Term(F_PARENT, id)));
    }

    /** For a test: run in {@link #deleteNow} once the entries are out of the index, before their words are written out of its files. */
    static volatile Runnable afterTheRow;

    /** At most this many bytes on disk, the segments that hold an entry are written again inside a removal's call; past it, in the background. */
    static volatile long INLINE_MOST_BYTES = 4L * 1024 * 1024;

    /**
     * Entries and their chunks out of the index at once, committed, so that no search finds them (2026-12-06): a kept picture's removal.
     * Their words stay in the index's files until the segments that hold them are written again; when those segments are small (together
     * at most {@link #INLINE_MOST_BYTES} on disk, measured before anything is done) and no rewrite runs in this process, they are written
     * again here and the answer is true: nothing of the entries is in the files. Otherwise false: the rewrite is owed
     * ({@link IndexRewrites}). Waits at most {@code waitMs} for another program's lock. Throws {@link Unmerged} when the entries are out
     * but the rewrite here failed: it is owed then too.
     */
    public synchronized boolean deleteNow(List<String> ids, long waitMs) throws IOException {
        Term[] terms = terms(ids);
        long deadline = System.currentTimeMillis() + waitMs;
        while (true) {
            if (IndexRewrites.onTheRewritesWriter(store.luceneDir(), w -> w.deleteDocuments(terms))) return false;   // a rewrite runs here: this one is owed, after it
            Set<String> holding = new HashSet<>();
            boolean out = false;
            try (Directory dir = openDir(store.luceneDir());
                 IndexWriter w = openWriter(dir, analyzer, onlyThose(holding), -1)) {
                long bytes = holdingBytes(w, terms, holding);
                w.deleteDocuments(terms);
                w.commit();
                out = true;   // the entries are out of the index: whatever is thrown after this (the rewrite, the writer's close) leaves the rewrite owed
                Runnable hook = afterTheRow;
                if (hook != null) hook.run();
                if (holding.isEmpty()) return true;   // no segment holds them: nothing of them is on disk
                if (bytes > INLINE_MOST_BYTES) return false;
                w.forceMergeDeletes(true); w.commit();
                return true;
            } catch (LockObtainFailedException busy) {
                if (System.currentTimeMillis() > deadline) throw busy;
                try { Thread.sleep(250); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw busy; }
            } catch (IOException | RuntimeException | Error e) {
                if (!out || e instanceof Unmerged) throw e;
                throw new Unmerged(e instanceof IOException io ? io : new IOException(e.getMessage(), e));
            }
        }
    }

    /**
     * The index's files written again for entries already out of the index or written again since, here and now, when the segments that
     * hold their old words are small (together at most {@link #INLINE_MOST_BYTES}) and no rewrite runs in this process; whether it was
     * done. Otherwise the rewrite stays owed, for the background ({@link IndexRewrites}).
     */
    public synchronized boolean rewriteIfSmall(List<String> ids, long waitMs) throws IOException {
        if (IndexRewrites.runningHere(store)) return false;
        try (Rewrite rw = Rewrite.open(store.luceneDir(), analyzer, ids, waitMs)) {
            if (!rw.holding.isEmpty() && rw.bytes > INLINE_MOST_BYTES) return false;
            rw.run();
            return true;
        }
    }

    /** The id and parent terms of entries: the entry's own row and its chunks. */
    static Term[] terms(List<String> ids) {
        List<Term> t = new ArrayList<>();
        for (String id : ids) { t.add(new Term(F_ID, id)); t.add(new Term(F_PARENT, id)); }
        return t.toArray(new Term[0]);
    }

    /**
     * A merge policy that, asked to merge deletions away, writes again only the segments named in {@code holding} (filled before it is
     * asked), each on its own, so the cost is theirs and not the whole index's.
     */
    static MergePolicy onlyThose(Set<String> holding) { return new OnlyThose(holding); }

    private static final class OnlyThose extends FilterMergePolicy {
        private final Set<String> holding;
        OnlyThose(Set<String> holding) { super(new TieredMergePolicy()); this.holding = holding; }
        @Override public MergeSpecification findForcedDeletesMerges(SegmentInfos infos, MergeContext context) {
            MergeSpecification spec = new MergeSpecification();
            for (SegmentCommitInfo s : infos) if (holding.contains(s.info.name) && !context.getMergingSegments().contains(s)) spec.add(new OneMerge(List.of(s)));
            return spec.merges.isEmpty() ? null : spec;
        }
    }

    /**
     * The merges of a removal's rewrite, run as Lucene runs them, except that a merge that fails does not print its stack trace to the
     * program's error output (2026-12-07, the sixth review: some thirty lines at each try on an index that cannot be written). The
     * failure reaches the rewrite's caller all the same, which says it in one line.
     */
    static ConcurrentMergeScheduler quietMerges() {
        return new ConcurrentMergeScheduler() { @Override protected void handleMergeException(Throwable exc) { /* said by the caller, once */ } };
    }

    /** The segments of a writer's index that hold any of the terms, deleted documents too (postings do not skip them), into {@code holding}; their bytes on disk together. */
    static long holdingBytes(IndexWriter w, Term[] terms, Set<String> holding) throws IOException {
        long bytes = 0;
        try (DirectoryReader r = DirectoryReader.open(w)) {
            for (LeafReaderContext leaf : r.leaves()) {
                if (!(FilterLeafReader.unwrap(leaf.reader()) instanceof SegmentReader seg)) continue;
                for (Term t : terms) {
                    PostingsEnum pe = leaf.reader().postings(t);
                    if (pe != null && pe.nextDoc() != DocIdSetIterator.NO_MORE_DOCS) {
                        if (holding.add(seg.getSegmentName())) bytes += seg.getSegmentInfo().sizeInBytes();
                        break;
                    }
                }
            }
        }
        return bytes;
    }

    /**
     * A rewrite of an index folder's files for entries already out of the index (2026-12-06, {@link IndexRewrites}): the writer, opened
     * waiting at most {@code waitMs} for another program's lock, and the segments that hold any of the entries. {@link #run} writes
     * those segments again; the writer is the index's for as long as this is open, and others of the process write through it.
     */
    static final class Rewrite implements AutoCloseable {
        final Directory dir; final IndexWriter writer; final Set<String> holding; final long bytes;
        private Rewrite(Directory dir, IndexWriter writer, Set<String> holding, long bytes) { this.dir = dir; this.writer = writer; this.holding = holding; this.bytes = bytes; }
        static Rewrite open(Path folder, Analyzer analyzer, List<String> ids, long waitMs) throws IOException {
            Directory dir = openDir(folder);
            Set<String> holding = new HashSet<>();
            IndexWriter w;
            try { w = openWriter(dir, analyzer, onlyThose(holding), waitMs); } catch (IOException | RuntimeException e) { dir.close(); throw e; }
            try {
                long bytes = holdingBytes(w, terms(ids), holding);   // an entry written again since (a collection's) stays: only its old segments' words go
                return new Rewrite(dir, w, holding, bytes);
            } catch (IOException | RuntimeException e) { try { w.close(); } finally { dir.close(); } throw e; }
        }
        void run() throws IOException { if (!holding.isEmpty()) { writer.forceMergeDeletes(true); writer.commit(); } }
        @Override public void close() throws IOException { try { writer.close(); } finally { dir.close(); } }
    }

    /**
     * One entry and its chunks out of the index and out of the index's files: the segments that held it are rewritten, so that nothing
     * of its text stays on disk. For what must not be kept at all; an ordinary removal is {@link #remove}.
     */
    public synchronized void purge(String id) throws IOException { purge(id, WRITER_LOCK_WAIT_MS); }

    /**
     * The same, waiting at most {@code waitMs} for another writer's lock: a kept picture's removal (2026-12-06; a deleted row's stored
     * words stay in the index's files until its segment is merged, and an archive carries the index). Readers go on meanwhile, on the
     * index as it was; another writer waits for this one, as for any writer. Throws {@link Unmerged} when the row is out of the index
     * but the segments could not be written again: the next purge of the same id finds them and does it.
     */
    public synchronized void purge(String id, long waitMs) throws IOException { purgeIn(store.luceneDir(), analyzer, id, waitMs); }

    /** The row is out of the index, but its words are still in the index's files: rewriting the segments that hold them failed. */
    public static final class Unmerged extends IOException { Unmerged(IOException cause) { super(cause.getMessage(), cause); } }

    /**
     * The purge on an index folder: the segments holding the row or its chunks found (deleted already or not: a deleted row's words stay
     * in its segment), the row and its chunks deleted and committed, and then only those segments written again, each on its own, so
     * the cost is theirs and not the whole index's.
     */
    static void purgeIn(Path folder, Analyzer analyzer, String id, long waitMs) throws IOException {
        Set<String> holding = new HashSet<>();
        Term[] terms = terms(List.of(id));
        try (Directory dir = openDir(folder);
             IndexWriter w = openWriter(dir, analyzer, onlyThose(holding), waitMs)) {
            holdingBytes(w, terms, holding);
            w.deleteDocuments(terms);
            w.commit();
            try { w.forceMergeDeletes(true); w.commit(); }
            catch (IOException e) { throw new Unmerged(e); }
        }
    }

    /**
     * A report into the index by its question and its sections (0.8.5, {@link ReportSections}): its entries are written again whole, the
     * vectors of text that did not change kept (by the hash of the text they were made of), the question's vector made now when the
     * search model answers, and the parts' vectors left to the vectors' pass ({@link #fillVectors}), which a person's search never waits on.
     */
    public synchronized void upsert(Investigation inv) throws IOException {
        try (Directory dir = openDir(store.luceneDir())) {
            Kept kept = DirectoryReader.indexExists(dir) ? kept(dir, Set.of(inv.id())).getOrDefault(inv.id(), Kept.NONE) : Kept.NONE;
            ReportSections.Cut cut = ReportSections.of(inv);
            float[] q = kept.vectors().get(ReportSections.hash(cut.asked()));
            if (q == null && !"none".equals(embedder.modelId())) q = embedder.embed(cut.asked());   // one short call: the report is ABOUT its question by meaning at once
            try (IndexWriter w = openWriter(dir, analyzer)) {
                w.deleteDocuments(new Term(F_ID, inv.id()), new Term(F_PARENT, inv.id()));
                w.addDocuments(reportDocs(inv, cut, kept, q));
            }
        }
    }

    /** What a report's entries in the index hold that its entries written again keep: vectors by the hash of their text, and a carried vector. */
    record Kept(Map<String, float[]> vectors, float[] carry) {
        static final Kept NONE = new Kept(Map.of(), null);
    }

    /**
     * The vectors the entries of these reports hold, read before the entries are written again. A report in an older version's form gives
     * its one vector (of its first 6,000 characters) as the carry; a report in this form gives its question's and its parts' by hash, and
     * the carry it still holds. Read only from the report's own entries: nothing of another report, or of a removed one, is ever reused.
     */
    private Map<String, Kept> kept(Directory dir, Set<String> ids) throws IOException {
        Map<String, Kept> out = new HashMap<>();
        try (DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            StoredFields stored = s.storedFields();
            for (String id : ids) {
                Map<String, float[]> byHash = new HashMap<>();
                float[] carry = null;
                var q = new BooleanQuery.Builder().add(new TermQuery(new Term(F_ID, id)), BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term(F_PARENT, id)), BooleanClause.Occur.SHOULD).build();
                for (ScoreDoc sd : s.search(q, 10_000).scoreDocs) {
                    Document d = stored.document(sd.doc);
                    String kind = d.get(F_KIND);
                    if ("investigation".equals(kind)) {
                        float[] v = vectorAt(r, sd.doc, F_VEC);
                        if (v == null) continue;
                        if (REPORT_FORM.equals(d.get(F_FORM))) { if (d.get(F_HASH) != null) byHash.put(d.get(F_HASH), v); }
                        else carry = v;   // an older version's one vector of the report
                    } else if (K_PART.equals(kind)) {
                        float[] v = vectorAt(r, sd.doc, F_SVEC);
                        if (v == null) continue;
                        if (CARRY.equals(d.get(F_SCLASS))) carry = v;
                        else if (d.get(F_HASH) != null) byHash.put(d.get(F_HASH), v);
                    }
                }
                out.put(id, new Kept(byHash, carry));
            }
        }
        return out;
    }

    /** The vector a document holds in {@code field}, or null. */
    private static float[] vectorAt(IndexReader r, int doc, String field) throws IOException {
        List<LeafReaderContext> leaves = r.leaves();
        LeafReaderContext ctx = leaves.get(ReaderUtil.subIndex(doc, leaves));
        FloatVectorValues values = ctx.reader().getFloatVectorValues(field);
        if (values == null) return null;
        KnnVectorValues.DocIndexIterator it = values.iterator();
        int local = doc - ctx.docBase;
        if (it.advance(local) != local) return null;
        return values.vectorValue(it.index()).clone();
    }

    /**
     * A report's entries: its own entry (kind investigation, the fields an older version searches, and its question), one entry for each
     * section's words (kind section), one for each part's vector (kind section-part), and the carried vector while parts wait. {@code q} is
     * the question's vector, null when it waits. A vector that waits is marked, when a search model is set: the pass makes it.
     */
    private List<Document> reportDocs(Investigation inv, ReportSections.Cut cut, Kept kept, float[] q) {
        boolean model = !"none".equals(embedder.modelId());
        String id = inv.id(), state = inv.state().name(), at = inv.recordedAt() == null ? "" : inv.recordedAt();
        List<Document> docs = new ArrayList<>();
        Document d = new Document();
        d.add(new StringField(F_ID, id, Field.Store.YES));
        d.add(new StringField(F_KIND, "investigation", Field.Store.YES));
        d.add(new StringField(F_STATE, state, Field.Store.YES));
        d.add(new StringField(F_TITLE, inv.title(), Field.Store.YES));
        d.add(new StringField(F_FORM, REPORT_FORM, Field.Store.YES));
        d.add(new StringField(F_AT, at, Field.Store.YES));
        d.add(new TextField(F_TEXT, inv.title() + "\n" + inv.body(), Field.Store.NO));   // for an older version, which searches this alone; this one does not
        String lang = languageOf(inv);
        words(d, F_QTEXT, cut.title() + "\n" + cut.question(), lang);
        d.add(new StoredField(F_HASH, ReportSections.hash(cut.asked())));
        if (q != null && q.length > 0) d.add(new KnnFloatVectorField(F_VEC, q, VectorSimilarityFunction.COSINE));
        else if (model) d.add(new StringField(F_WAIT, "q", Field.Store.YES));
        docs.add(d);
        for (ReportSections.Section s : cut.sections()) {
            Document e = sectionDoc(id + "#s" + s.number(), id, K_SECTION, state, inv.title(), s, at);   // its words; what it says is read from the report's file
            words(e, F_STEXT, cut.words(s), lang);
            docs.add(e);
        }
        boolean ownWaits = false;
        for (ReportSections.Part p : cut.parts()) {
            String text = cut.embedded(p), hash = ReportSections.hash(text);
            if (!model && !kept.vectors().containsKey(hash)) continue;   // with no search model set a part is for nothing: the sections' words entries hold its words
            Document e = sectionDoc(id + "#s" + p.section().number() + "." + p.number(), id, K_PART, state, inv.title(), p.section(), at);
            e.add(new StoredField(F_HASH, hash));
            float[] v = kept.vectors().get(hash);
            if (v != null) e.add(new KnnFloatVectorField(F_SVEC, v, VectorSimilarityFunction.COSINE));
            else if (model) { e.add(new StringField(F_WAIT, p.section().kind().word, Field.Store.YES)); e.add(new StoredField(F_ETEXT, text)); ownWaits |= p.section().kind() == ReportSections.Kind.OWN; }
            docs.add(e);
        }
        if (ownWaits && kept.carry() != null) {   // until the write-up's own sections have vectors, the report is found by meaning as before
            ReportSections.Section first = cut.sections().isEmpty() ? new ReportSections.Section(0, "", ReportSections.Kind.OWN, "") : cut.sections().get(0);
            Document c = new Document();
            c.add(new StringField(F_ID, id + "#0", Field.Store.YES));
            c.add(new StringField(F_PARENT, id, Field.Store.YES));
            c.add(new StringField(F_KIND, K_PART, Field.Store.YES));
            c.add(new StringField(F_STATE, state, Field.Store.YES));
            c.add(new StringField(F_TITLE, inv.title(), Field.Store.YES));
            c.add(new StringField(F_SCLASS, CARRY, Field.Store.YES));
            c.add(new StoredField(F_HEADING, first.heading()));
            c.add(new StoredField(F_SECNO, Integer.toString(first.number())));
            c.add(new StringField(F_AT, at, Field.Store.YES));
            c.add(new KnnFloatVectorField(F_SVEC, kept.carry(), VectorSimilarityFunction.COSINE));
            docs.add(c);
        }
        return docs;
    }

    private static Document sectionDoc(String id, String parent, String kind, String state, String title, ReportSections.Section s, String at) {
        Document e = new Document();
        e.add(new StringField(F_ID, id, Field.Store.YES));
        e.add(new StringField(F_PARENT, parent, Field.Store.YES));
        e.add(new StringField(F_KIND, kind, Field.Store.YES));
        e.add(new StringField(F_STATE, state, Field.Store.YES));
        e.add(new StringField(F_TITLE, title, Field.Store.YES));
        e.add(new StringField(F_SCLASS, s.kind().word, Field.Store.YES));
        e.add(new StoredField(F_HEADING, s.heading()));
        e.add(new StoredField(F_SECNO, Integer.toString(s.number())));
        e.add(new StringField(F_AT, at, Field.Store.YES));
        return e;
    }

    // ---- the change of shape: reports of an older form brought to this one, and the vectors that wait ----

    /** How many reports one writer converts before it lets go of the index: a search or another writer waits at most a moment. */
    static final int CONVERT_BATCH = 25;

    /**
     * Brings every report whose entries are of an older form (an index an older version made, or an entry it wrote again since) to this
     * one: by words at once, with no call to the search model; the vector its older entry held is carried until the report's sections have
     * theirs. Each batch is one commit, so a search sees a report either as it was or as it is now, never both and never neither; an
     * interruption loses at most the batch it was in, and the next start goes on from there. Returns how many reports were converted.
     */
    public synchronized int convertOld() throws IOException { return convertOld(say -> { }); }

    public synchronized int convertOld(Consumer<String> say) throws IOException {
        int n = 0;
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return 0;
            List<String> old = oldReports(dir);
            for (int from = 0; from < old.size(); from += CONVERT_BATCH) {
                List<String> batch = old.subList(from, Math.min(old.size(), from + CONVERT_BATCH));
                Map<String, Kept> kept = kept(dir, new HashSet<>(batch));
                List<Object[]> todo = new ArrayList<>();   // {id, investigation} of those whose file reads
                for (String id : batch) {
                    Path p = store.investigationsDir().resolve(id + ".md");
                    try { todo.add(new Object[]{id, Investigation.parse(Files.readString(p, StandardCharsets.UTF_8))}); }
                    catch (IOException | RuntimeException unreadable) { /* gone or unreadable: the refresh drops a gone one; an unreadable one keeps its old entry */ }
                }
                try (IndexWriter w = openWriter(dir, analyzer, convertingMerges())) {
                    for (Object[] t : todo) {
                        Investigation inv = (Investigation) t[1];
                        Kept k = kept.getOrDefault((String) t[0], Kept.NONE);
                        ReportSections.Cut cut = ReportSections.of(inv);
                        w.deleteDocuments(new Term(F_ID, inv.id()), new Term(F_PARENT, inv.id()));
                        // a report already by question and section (brought to the English fields, 0.8.5) keeps its question's vector, by its hash
                        w.addDocuments(reportDocs(inv, cut, k, k.vectors().get(ReportSections.hash(cut.asked()))));
                        n++;
                    }
                }
                say.accept("search index: " + Math.min(old.size(), from + CONVERT_BATCH) + " of " + old.size() + " reports indexed by their question and their sections");
            }
            if (n > 0) settle(dir);
        }
        return n;
    }

    /** The reports whose own entry is of an older form than this version writes. */
    private static List<String> oldReports(Directory dir) throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            var current = new BooleanQuery.Builder().add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.FILTER)
                    .add(wordsNow(), BooleanClause.Occur.FILTER).build();   // by question and section, and in the English fields or its language's (0.8.5)
            var q = new BooleanQuery.Builder().add(new TermQuery(new Term(F_KIND, "investigation")), BooleanClause.Occur.FILTER)
                    .add(current, BooleanClause.Occur.MUST_NOT).build();
            int n = Math.max(1, s.count(q));
            StoredFields stored = s.storedFields();
            for (ScoreDoc sd : s.search(q, n).scoreDocs) out.add(stored.document(sd.doc).get(F_ID));
        }
        out.sort(Comparator.reverseOrder());   // the newest first: a report's number grows with the library
        return out;
    }

    /** The kinds whose entries are brought to the English fields by {@link #convertWords}: claims, summaries, saved pages (by their page entry). */
    private static final List<String> WORD_KINDS = List.of("finding", "article", "raw");

    /** The entries of {@link #WORD_KINDS} whose words are not yet in the English fields: {kind, id}, the newest first. */
    private static List<String[]> oldEntries(Directory dir) throws IOException {
        List<String[]> out = new ArrayList<>();
        try (DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            var kinds = new BooleanQuery.Builder();
            for (String k : WORD_KINDS) kinds.add(new TermQuery(new Term(F_KIND, k)), BooleanClause.Occur.SHOULD);
            var q = new BooleanQuery.Builder().add(kinds.setMinimumNumberShouldMatch(1).build(), BooleanClause.Occur.FILTER)
                    .add(wordsNow(), BooleanClause.Occur.MUST_NOT).build();
            int n = Math.max(1, s.count(q));
            StoredFields stored = s.storedFields();
            for (ScoreDoc sd : s.search(q, n).scoreDocs) { Document d = stored.document(sd.doc, Set.of(F_KIND, F_ID)); out.add(new String[]{d.get(F_KIND), d.get(F_ID)}); }
        }
        out.sort((a, b) -> b[1].compareTo(a[1]));
        return out;
    }

    /**
     * Brings every claim, summary and saved page whose words are not yet in the English fields to them (0.8.5), by words alone, from their
     * files, twenty-five a commit like the reports ({@link #convertOld}). The vectors their entries hold are carried as they are: a claim's and
     * a summary's its own, each part of a saved page the vector of the part of the same text. Nothing is asked of the search model, so
     * nothing is made with another model than the one that made the index's vectors (a library whose search model now gives other vectors
     * keeps the old ones until it is rebuilt, as it would without this). An entry whose file is gone or unreadable is left as it is.
     */
    public synchronized int convertWords(Consumer<String> say) throws IOException {
        int n = 0;
        for (int c : convertWordsByKind(say).values()) n += c;
        return n;
    }

    /**
     * The same, saying how many of each kind it brought over (finding, article, raw). While it works, how far it is and since when is kept
     * for this process's status ({@link #converting}).
     */
    public synchronized Map<String, Integer> convertWordsByKind(Consumer<String> say) throws IOException {
        Map<String, Integer> byKind = new LinkedHashMap<>();
        for (String k : WORD_KINDS) byKind.put(k, 0);
        Path key = store.luceneDir().toAbsolutePath();
        int n = 0;
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return byKind;
            List<String[]> old = oldEntries(dir);
            DirectoryReader r = old.isEmpty() ? null : DirectoryReader.open(dir);
            long began = CLOCK.millis();
            if (!old.isEmpty()) CONVERTING.put(key, new long[]{began, 0});
            try {
                for (int from = 0; from < old.size(); from += CONVERT_BATCH) {
                    List<String[]> batch = old.subList(from, Math.min(old.size(), from + CONVERT_BATCH));
                    List<Object[]> todo = new ArrayList<>();   // {id, what is carried, kind}
                    IndexSearcher searcher = new IndexSearcher(r);
                    for (String[] e : batch) {
                        try {
                            Carried c = switch (e[0]) {
                                case "finding" -> carriedClaim(e[1], r, searcher);
                                case "article" -> carriedArticle(e[1], r, searcher);
                                default -> carriedPage(e[1], r, searcher);
                            };
                            if (c != null) todo.add(new Object[]{e[1], c, e[0]});
                        } catch (IOException | RuntimeException unreadable) { /* its file is unreadable: its entry stays as it is */ }
                    }
                    if (!todo.isEmpty()) {
                        try (IndexWriter w = openWriter(dir, analyzer, convertingMerges())) {
                            for (Object[] t : todo) {
                                String id = (String) t[0];
                                Carried c = (Carried) t[1];
                                if (c.partsKept()) w.deleteDocuments(new Term(F_ID, id));
                                else w.deleteDocuments(new Term(F_ID, id), new Term(F_PARENT, id));
                                w.addDocuments(c.docs());
                                byKind.merge((String) t[2], 1, Integer::sum);
                                n++;
                            }
                        }
                        DirectoryReader again = DirectoryReader.openIfChanged(r);   // the next batch reads what this one wrote, reusing the segments it did not touch
                        if (again != null) { r.close(); r = again; }
                    }
                    CONVERTING.put(key, new long[]{began, from + batch.size()});
                    say.accept("search index: " + Math.min(old.size(), from + CONVERT_BATCH) + " of " + old.size() + " claims, summaries and saved pages indexed by the forms of their words");
                }
            } finally {
                if (r != null) r.close();
                CONVERTING.remove(key);
            }
            if (n > 0) settle(dir);
        }
        return byKind;
    }

    /** The kinds whose entries are looked at for their language (0.8.5): a report by its own entry, a claim, a summary, a saved page by its page entry. */
    private static final List<String> LANGUAGE_KINDS = List.of("investigation", "finding", "article", "raw");

    /** Those of {@link #LANGUAGE_KINDS} in the fields of some language now: the English ones or a language's own. */
    private static Query languageKindsNow() {
        var kinds = new BooleanQuery.Builder();
        for (String k : LANGUAGE_KINDS) kinds.add(new TermQuery(new Term(F_KIND, k)), BooleanClause.Occur.SHOULD);
        return new BooleanQuery.Builder().add(kinds.setMinimumNumberShouldMatch(1).build(), BooleanClause.Occur.FILTER).add(wordsNow(), BooleanClause.Occur.FILTER).build();
    }

    /** Of those, the ones in the English fields not yet looked at for their language (an index brought to the English fields before 0.8.5's languages). */
    private static Query unlooked() {
        var kinds = new BooleanQuery.Builder();
        for (String k : LANGUAGE_KINDS) kinds.add(new TermQuery(new Term(F_KIND, k)), BooleanClause.Occur.SHOULD);
        return new BooleanQuery.Builder().add(kinds.setMinimumNumberShouldMatch(1).build(), BooleanClause.Occur.FILTER)
                .add(new TermQuery(new Term(F_WORDS, WORDS_FORM)), BooleanClause.Occur.FILTER)
                .add(new FieldExistsQuery(F_LANGS), BooleanClause.Occur.MUST_NOT).build();
    }

    /**
     * Brings the entries whose words are in the English fields and whose language was never looked at (an index this version's English
     * change made) to their language (0.8.5): each one's text is read from its file and its language guessed; one written in German, French,
     * Spanish, Italian, Portuguese or Russian is written again with its words in that language's fields, its vectors carried as they are
     * (nothing is asked of the search model); every other one is only marked as looked at, in place, without being written again, so a
     * library in English is looked at and not rewritten. Twenty-five a commit, as the other conversions, the newest first; an interruption
     * goes on from where it was. Returns how many were written again in each language ("en" for one in the English fields, the first one
     * written when the index has no mark yet), and under "" how many were only marked.
     */
    public synchronized Map<String, Integer> convertLanguages(Consumer<String> say) throws IOException {
        Map<String, Integer> byLang = new LinkedHashMap<>();
        Path key = store.luceneDir().toAbsolutePath();
        int written = 0;
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return byLang;
            List<String[]> old = new ArrayList<>();
            boolean exists;
            DirectoryReader r = DirectoryReader.open(dir);
            try {
                IndexSearcher s = new IndexSearcher(r);
                int n = s.count(unlooked());
                if (n == 0) return byLang;
                StoredFields stored = s.storedFields();
                for (ScoreDoc sd : s.search(unlooked(), n).scoreDocs) { Document d = stored.document(sd.doc, Set.of(F_KIND, F_ID)); old.add(new String[]{d.get(F_KIND), d.get(F_ID)}); }
                old.sort((a, b) -> b[1].compareTo(a[1]));
                exists = FieldInfos.getMergedFieldInfos(r).fieldInfo(F_LANGS) != null;
                long began = CLOCK.millis();
                LOOKING.put(key, new long[]{began, 0});
                for (int from = 0; from < old.size(); from += CONVERT_BATCH) {
                    List<String[]> batch = old.subList(from, Math.min(old.size(), from + CONVERT_BATCH));
                    IndexSearcher searcher = new IndexSearcher(r);
                    List<Object[]> write = new ArrayList<>();   // {id, docs, whether a page's parts are kept, language}
                    List<String> mark = new ArrayList<>();
                    List<String> reports = new ArrayList<>();
                    for (String[] e : batch) {
                        try {
                            String lang;
                            switch (e[0]) {
                                case "finding" -> { Finding f = store.finding(e[1]); if (f == null) continue; lang = languageOf(f.title() + "\n" + f.body()); }
                                case "article" -> { Path p = store.articlesDir().resolve(e[1] + ".md"); if (!Files.exists(p)) continue; String[] tp = articleParts(Files.readString(p, StandardCharsets.UTF_8), e[1].substring(2)); lang = languageOf(tp[0] + "\n" + tp[1]); }
                                case "raw" -> { Path p = store.rawDir().resolve(e[1]); if (!Files.exists(p)) continue; String[] page = RawCapture.read(p); lang = RawCapture.isUnreachable(page[2]) ? "" : languageOf(page[2]); }
                                default -> { Path p = store.investigationsDir().resolve(e[1] + ".md"); if (!Files.exists(p)) continue; lang = languageOf(Investigation.parse(Files.readString(p, StandardCharsets.UTF_8))); }
                            }
                            if (lang.isEmpty() && (exists || !write.isEmpty() || !reports.isEmpty())) { mark.add(e[1]); continue; }   // the first one written brings the mark's field into the index
                            if (e[0].equals("investigation")) { reports.add(e[1]); continue; }
                            Carried c = switch (e[0]) {
                                case "finding" -> carriedClaim(e[1], r, searcher);
                                case "article" -> carriedArticle(e[1], r, searcher);
                                default -> carriedPage(e[1], r, searcher);
                            };
                            if (c != null) write.add(new Object[]{e[1], c, lang.isEmpty() ? "en" : lang});
                        } catch (IOException | RuntimeException unreadable) { mark.add(e[1]); /* its file cannot be read: its words stay as they are */ }
                    }
                    Map<String, Kept> kept = reports.isEmpty() ? Map.of() : kept(dir, new HashSet<>(reports));
                    try (IndexWriter w = openWriter(dir, analyzer, convertingMerges())) {
                        for (Object[] t : write) {
                            String id = (String) t[0];
                            Carried c = (Carried) t[1];
                            if (c.partsKept()) w.deleteDocuments(new Term(F_ID, id));
                            else w.deleteDocuments(new Term(F_ID, id), new Term(F_PARENT, id));
                            w.addDocuments(c.docs());
                            byLang.merge((String) t[2], 1, Integer::sum);
                            written++;
                        }
                        for (String id : reports) {
                            Investigation inv = Investigation.parse(Files.readString(store.investigationsDir().resolve(id + ".md"), StandardCharsets.UTF_8));
                            Kept k = kept.getOrDefault(id, Kept.NONE);
                            ReportSections.Cut cut = ReportSections.of(inv);
                            w.deleteDocuments(new Term(F_ID, id), new Term(F_PARENT, id));
                            w.addDocuments(reportDocs(inv, cut, k, k.vectors().get(ReportSections.hash(cut.asked()))));
                            byLang.merge(languageOf(inv).isEmpty() ? "en" : languageOf(inv), 1, Integer::sum);
                            written++;
                        }
                        for (String id : mark) w.updateNumericDocValue(new Term(F_ID, id), F_LANGS, LANGS_FORM);
                        byLang.merge("", mark.size(), Integer::sum);
                    }
                    exists = true;
                    DirectoryReader again = DirectoryReader.openIfChanged(r);
                    if (again != null) { r.close(); r = again; }
                    LOOKING.put(key, new long[]{began, from + batch.size()});
                    say.accept("search index: " + Math.min(old.size(), from + CONVERT_BATCH) + " of " + old.size() + " entries looked at for the language they are written in");
                }
            } finally {
                r.close();
                LOOKING.remove(key);
            }
            if (written > 0) settle(dir);
        }
        return byLang;
    }

    /** A look at the entries' languages under way in this process (0.8.5): by index folder, {when it began, entries looked at}. */
    private static final Map<Path, long[]> LOOKING = new ConcurrentHashMap<>();

    /** How far this process's look at this library's entries' languages is: {when it began, entries looked at}, or null when none is under way here. */
    static long[] looking(LibraryStore store) { return LOOKING.get(store.luceneDir().toAbsolutePath()); }

    /** A conversion by words under way in this process (0.8.5): by index folder, {when it began, entries looked at}. */
    private static final Map<Path, long[]> CONVERTING = new ConcurrentHashMap<>();

    /** How far this process's conversion of this library by words is: {when it began, entries looked at}, or null when none is under way here. */
    static long[] converting(LibraryStore store) { return CONVERTING.get(store.luceneDir().toAbsolutePath()); }

    /** The vector of the entry {@code id} of the index ({@code field} F_VEC), or null. */
    private static float[] vectorOf(IndexReader r, IndexSearcher s, String id) throws IOException {
        ScoreDoc[] d = s.search(new TermQuery(new Term(F_ID, id)), 1).scoreDocs;
        return d.length == 0 ? null : vectorAt(r, d[0].doc, F_VEC);
    }

    /** An entry written again for the English fields: its documents, and whether its parts are kept as they are (a saved page whose text cannot be read now). */
    private record Carried(List<Document> docs, boolean partsKept) { }

    private Carried carriedClaim(String id, IndexReader r, IndexSearcher s) throws IOException {
        Finding f = store.finding(id);
        if (f == null) return null;
        Document d = findingDoc(f);
        float[] v = vectorOf(r, s, id);
        if (v != null) d.add(new KnnFloatVectorField(F_VEC, v, VectorSimilarityFunction.COSINE));
        return new Carried(List.of(d), false);
    }

    private Carried carriedArticle(String id, IndexReader r, IndexSearcher s) throws IOException {
        Path p = store.articlesDir().resolve(id + ".md");
        if (!Files.exists(p)) return null;
        String[] tp = articleParts(Files.readString(p, StandardCharsets.UTF_8), id.substring(2));
        Document d = articleDoc(id.substring(2), tp[0], tp[1]);
        float[] v = vectorOf(r, s, id);
        if (v != null) d.add(new KnnFloatVectorField(F_VEC, v, VectorSimilarityFunction.COSINE));
        return new Carried(List.of(d), false);
    }

    /**
     * A saved page from its file, each part with the vector of the part of the same text. A linked file that cannot be read now (its drive
     * is away) gives the page's own entry only, and its parts are kept as they are, searched as before: written from nothing they would
     * hold no words and no vector until the file was read again.
     */
    private Carried carriedPage(String fileName, IndexReader r, IndexSearcher s) throws IOException {
        Path p = store.rawDir().resolve(fileName);
        if (!Files.exists(p)) return null;
        String[] page = RawCapture.read(p);
        if (RawCapture.isUnreachable(page[2])) {
            List<Document> own = rawDocs(fileName, page[1], page[0], "", Map.of());
            String coll = RawCapture.collectionOf(p);
            if (!coll.isBlank()) for (Document d : own) d.add(new StringField(F_COLLECTION, coll, Field.Store.YES));
            return new Carried(own, true);
        }
        Map<String, float[]> carried = new HashMap<>();   // a part's id and text, and its text alone, to its vector
        StoredFields stored = s.storedFields();
        Query parts = new BooleanQuery.Builder().add(new TermQuery(new Term(F_PARENT, fileName)), BooleanClause.Occur.FILTER)
                .add(new TermQuery(new Term(F_KIND, "chunk")), BooleanClause.Occur.FILTER).build();
        int n = s.count(parts);
        if (n > 0) for (ScoreDoc sd : s.search(parts, n).scoreDocs) {
            float[] v = vectorAt(r, sd.doc, F_VEC);
            Document d = stored.document(sd.doc, Set.of(F_ID, F_SNIPPET));
            String snippet = d.get(F_SNIPPET);
            if (v == null || snippet == null) continue;
            carried.put(d.get(F_ID) + "\n" + snippet, v);
            carried.putIfAbsent(snippet, v);
        }
        String coll = RawCapture.collectionOf(p);
        List<Document> docs = rawDocs(fileName, page[1], page[0], page[2], carried);
        if (!coll.isBlank()) for (Document d : docs) d.add(new StringField(F_COLLECTION, coll, Field.Store.YES));
        return new Carried(docs, false);
    }

    /** Where the change of shape stands: the reports, those still of an older form, and those whose vectors wait, by what waits. */
    public record Shape(int reports, int oldForm, int questionsWaiting, int ownWaiting, int proseWaiting, int partsWaiting, int wordsOld, int others, int othersOld, int languages, int languagesOld) {
        /** Without the entries whose words wait for the English fields (0.8.5): what the index's own tests and an older caller give. */
        public Shape(int reports, int oldForm, int questionsWaiting, int ownWaiting, int proseWaiting, int partsWaiting) { this(reports, oldForm, questionsWaiting, ownWaiting, proseWaiting, partsWaiting, 0, 0, 0); }
        /** Without the look at the entries' languages (0.8.5). */
        public Shape(int reports, int oldForm, int questionsWaiting, int ownWaiting, int proseWaiting, int partsWaiting, int wordsOld, int others, int othersOld) { this(reports, oldForm, questionsWaiting, ownWaiting, proseWaiting, partsWaiting, wordsOld, others, othersOld, 0, 0); }
        /** Of the reports, claims, summaries and saved pages in the word fields ({@code languages}), those whose language has been looked at. */
        public int languagesDone() { return Math.max(0, languages - languagesOld); }
        /** The claims, summaries and saved pages in the index, and of them those not yet in the English fields (0.8.5). */
        public int othersDone() { return Math.max(0, others - othersOld); }
        /** Whether anything waits to be brought over by words: a report of an older form, or an entry of any kind not in the English fields. */
        public boolean wordsWait() { return oldForm > 0 || wordsOld > 0 || languagesOld > 0; }
        public boolean vectorsWait() { return questionsWaiting + ownWaiting + proseWaiting > 0; }
        /** The reports whose own sections or the run's prose still wait for their vectors. */
        public int reportsWaiting() { return Math.max(ownWaiting, proseWaiting); }
    }

    public Shape shape() throws IOException {
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return new Shape(0, 0, 0, 0, 0, 0);
            try (DirectoryReader r = DirectoryReader.open(dir)) {
                IndexSearcher s = new IndexSearcher(r);
                int reports = s.count(new TermQuery(new Term(F_KIND, "investigation")));
                int old = reports - s.count(new BooleanQuery.Builder().add(new TermQuery(new Term(F_KIND, "investigation")), BooleanClause.Occur.FILTER)
                        .add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.FILTER).build());
                int q = s.count(new TermQuery(new Term(F_WAIT, "q")));
                Set<String> own = new HashSet<>(), prose = new HashSet<>();
                int parts = 0;
                StoredFields stored = s.storedFields();
                for (String w : List.of(ReportSections.Kind.OWN.word, ReportSections.Kind.PROSE.word)) {
                    TermQuery tq = new TermQuery(new Term(F_WAIT, w));
                    int c = s.count(tq);
                    parts += c;
                    if (c == 0) continue;
                    for (ScoreDoc sd : s.search(tq, c).scoreDocs) (w.equals("own") ? own : prose).add(stored.document(sd.doc).get(F_PARENT));
                }
                var kinds = new BooleanQuery.Builder();   // the claims, summaries and saved pages, and of them those not yet in the English fields
                for (String k : WORD_KINDS) kinds.add(new TermQuery(new Term(F_KIND, k)), BooleanClause.Occur.SHOULD);
                Query others = kinds.setMinimumNumberShouldMatch(1).build();
                Query notInWords = wordsNow();
                int othersAll = s.count(others);
                int othersOld = s.count(new BooleanQuery.Builder().add(others, BooleanClause.Occur.FILTER).add(notInWords, BooleanClause.Occur.MUST_NOT).build());
                int reportsOld = s.count(new BooleanQuery.Builder().add(new TermQuery(new Term(F_KIND, "investigation")), BooleanClause.Occur.FILTER).add(notInWords, BooleanClause.Occur.MUST_NOT).build());
                return new Shape(reports, old, q, own.size(), prose.size(), parts, reportsOld + othersOld, othersAll, othersOld, s.count(languageKindsNow()), s.count(unlooked()));
            }
        }
    }

    /**
     * How a pass of the vectors goes: until when; whether it waits while a person searches; whether it may go on (the model still awake
     * for a person's searches); whether it runs beside a person's use, where a slow model is not used at all ({@code onlyFast}); what it
     * says; and who hears how far it is after each of its calls ({@code progress}: the service's upkeep keeps a fast model awake by it,
     * and writes down where the pass stands for the status).
     */
    public record Fill(long untilMillis, boolean yieldToSearches, BooleanSupplier mayGoOn, boolean onlyFast, Consumer<String> say, Consumer<Progress> progress) {
        public Fill(long untilMillis, boolean yieldToSearches, BooleanSupplier mayGoOn, boolean onlyFast, Consumer<String> say) { this(untilMillis, yieldToSearches, mayGoOn, onlyFast, say, p -> { }); }
        /** A command a person runs: to the end, saying how far it is. */
        public static Fill toTheEnd(Consumer<String> say) { return toTheEnd(say, p -> { }); }
        public static Fill toTheEnd(Consumer<String> say, Consumer<Progress> progress) { return new Fill(Long.MAX_VALUE, false, () -> true, false, say, progress); }
    }

    /**
     * How far a pass is after one of its calls: the vectors made and those it set out to make, the tokens still to send by the estimate,
     * the seconds a token takes by the pass's warm calls (by the kept measure before one; -1 with neither), and whether that is fast.
     */
    public record Progress(int made, int total, long tokensLeft, double secondsPerToken, boolean fast) {
        /** About how long the rest takes at this speed, in seconds; -1 when the speed is not known. */
        public double secondsLeft() { return secondsPerToken > 0 ? tokensLeft * secondsPerToken : -1; }
    }

    /**
     * What a pass did: the vectors it made, the tokens and seconds of its calls, the seconds a token took (median of its warm calls), its
     * largest call, why it stopped ("" when it ran out of work); what it found worth a line in the library's log ({@code notes}: a call
     * the model refused, a model that moved); the tokens of what still waits, by the estimate; and whether it stopped for a reason that
     * stops the next pass too ({@code blocked}: the model refuses the calls, the index was made by another model), which the status says.
     */
    public record Filled(int made, long tokens, double seconds, double secondsPerToken, int largestBatch, String stopped, List<String> notes, long tokensLeft, boolean blocked) {
        public Filled(int made, long tokens, double seconds, double secondsPerToken, int largestBatch, String stopped) { this(made, tokens, seconds, secondsPerToken, largestBatch, stopped, List.of(), 0, false); }
    }

    /** How long a pass that yields waits after a person's search embedded its question before it sends another call. */
    static volatile long QUIET_MS = 20_000;
    /** When this process last embedded a person's search's question. */
    static volatile long lastQueryMs;
    /** How many vectors a pass writes in one commit, at most. */
    static final int FILL_COMMIT = 32;
    /**
     * The longest a call of the pass should take, in seconds: a person's question that comes in the middle waits behind one call at most
     * (the servers answer in order), so the parts of one call are as many as fit in this.
     */
    static volatile double CALL_SECONDS = 1.0;
    /**
     * The most parts in one call: the embeddings client sends at most this many in a request ({@link Embeddings#BATCH}); the program's
     * servers take them as one batch (text-embeddings-inference up to 128 inputs and 65,536 tokens on a card, 2,048 tokens and four
     * inputs at a time on a processor; llama.cpp up to its 8,192-token batch, more in turns within the call).
     */
    static final int MAX_BATCH = Embeddings.BATCH;
    /** A model is fast when a part of the usual size takes at most this many seconds: then the pass runs beside a person's use. */
    static volatile double FAST_PART_SECONDS = 1.0;
    /** The tokens of a part of the usual size, with its question beside it. */
    static final int PART_TOKENS = CHUNK_TOKENS + 100;
    /**
     * A call is measured for the model's speed when it sent at least this many tokens: in a shorter one the round trip decides the time,
     * not the model (a sentence of 22 tokens is a part's 700 at 1/32 of the time, so 31 ms of a container's network read as a model too
     * slow for a card).
     */
    static volatile int MEASURE_TOKENS = 200;
    /** How long a measure that says slow keeps the looks beside a person's use from trying the model again; then it is measured again. */
    static volatile long RECHECK_MS = 3_600_000;
    /** The tokens a report's question is taken to have, for how much is left: questions are short, and read only when embedded. */
    static final int QUESTION_TOKENS = 60;
    /** The longer sentence of the speed's probe: the probe's sentence four times, so the difference of the two times is the model's own. */
    static final String PROBE_LONG = String.join(" ", Collections.nCopies(4, LibrarianIndex.PROBE_TEXT));

    /**
     * The pass's time: now in milliseconds, a moment in nanoseconds for what a call took, and a wait. The real one is the machine's; a test
     * hands in its own, whose stand-in model says how long each call took, so a verdict on speed in a test is the stand-in's and never the
     * load of the machine it runs on.
     */
    interface PassClock {
        long millis();
        long nanos();
        void sleep(long ms) throws InterruptedException;
        PassClock REAL = new PassClock() {
            @Override public long millis() { return System.currentTimeMillis(); }
            @Override public long nanos() { return System.nanoTime(); }
            @Override public void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
        };
    }

    /** The clock of the pass and of the upkeep's looks; a test sets its own. */
    static volatile PassClock CLOCK = PassClock.REAL;

    /**
     * The vectors' pass: makes the vectors that wait, in the order that brings what matters first: every report's question, then every
     * report's own sections, newest report first, then the prose the run adds (the workers' findings and the like). Its calls are sized by
     * what it measures: one part a call while a part is slow (on four CPU cores the server already uses every core for one part, and four
     * parts in one call took four times as long); while calls stay well under {@link #CALL_SECONDS}, twice as many parts in the next, up to
     * {@link #MAX_BATCH} and as many as fit in that time at the measured speed; half as many when a call takes longer (the card taken by
     * another program), and never again as many as the model refused in one call. One call in flight. A pass that yields sends nothing
     * while a person's search embedded its question within {@link #QUIET_MS}; one that runs beside a person's use ({@code onlyFast}) tries
     * a model with no measure by a probe first ({@link Pass#probe}) and stops when its last warm calls are slow. An index that names
     * another search model is taken as this one's when the two give the same vectors ({@link #takeAsItsOwn}). Stops at
     * {@code untilMillis}, when {@code mayGoOn} says no, or when the model gives no vector; what it made is committed every
     * {@link #FILL_COMMIT} vectors, so an interruption loses at most those. A vector is made only by the model the index was built with.
     */
    public Filled fillVectors(Embeddings.Embedder model, Fill fill) throws IOException {
        Pass pass = new Pass(fill);
        pass.modelOf = model == null ? "" : model.modelId();
        if (model == null || "none".equals(model.modelId())) return pass.done("no search model is set");
        Shape before = shape();
        pass.total = before.questionsWaiting() + before.partsWaiting();
        if (pass.total == 0) { dropCarries(); return pass.done(""); }
        pass.tokensLeft = tokensWaiting(before);
        Speed kept = speed(model.modelId());
        pass.prior = kept != null && kept.fast() ? kept.secondsPerToken() : -1;
        String built = indexedWith();
        if (!built.isEmpty() && !"none".equals(built) && !built.equals(model.modelId())) {   // the index names another search model, or this one at another address
            String why = takeAsItsOwn(model, built, pass);
            if (why != null) return pass.done(why);
        }
        if (fill.onlyFast() && (kept == null || !kept.fast())) {   // beside a person's use, a model with no measure (or a slow one, an hour on) is tried by sentences, never a part
            String why = pass.probe(model);
            if (why != null) return pass.done(why);
        }
        // the reports whose question waits: each written again with its question's vector
        List<String> questions = waiting("q");
        for (int i = 0; i < questions.size() && pass.stopped.isEmpty(); ) {
            List<String> ids = questions.subList(i, Math.min(questions.size(), i + pass.batch));
            List<Investigation> invs = new ArrayList<>(); List<String> texts = new ArrayList<>();
            for (String id : ids) {
                try { Investigation inv = Investigation.parse(Files.readString(store.investigationsDir().resolve(id + ".md"), StandardCharsets.UTF_8)); invs.add(inv); texts.add(ReportSections.of(inv).asked()); }
                catch (IOException | RuntimeException gone) { /* a removed report: the refresh drops it */ }
            }
            i += ids.size();
            if (texts.isEmpty()) continue;
            List<float[]> vs = pass.call(model, texts, QUESTION_TOKENS * texts.size());
            if (vs == null) break;
            for (int j = 0; j < invs.size(); j++) {
                if (vs.get(j) == null) continue;   // refused alone: it waits, and the log says why
                Investigation inv = invs.get(j);
                synchronized (this) {
                    try (Directory dir = openDir(store.luceneDir())) {
                        Kept k = kept(dir, Set.of(inv.id())).getOrDefault(inv.id(), Kept.NONE);
                        try (IndexWriter w = openWriter(dir, analyzer)) {
                            w.deleteDocuments(new Term(F_ID, inv.id()), new Term(F_PARENT, inv.id()));
                            w.addDocuments(reportDocs(inv, ReportSections.of(inv), k, vs.get(j)));
                        }
                    }
                }
            }
        }
        // then the parts: the write-up's own sections of every report, then the run's prose
        for (String kind : List.of(ReportSections.Kind.OWN.word, ReportSections.Kind.PROSE.word)) {
            if (!pass.stopped.isEmpty()) break;
            List<String[]> parts = waitingParts(kind);   // {id, parent, hash, text, at}
            List<Object[]> pending = new ArrayList<>();   // {id, hash, vector}
            for (int i = 0; i < parts.size(); ) {
                List<String[]> slice = parts.subList(i, Math.min(parts.size(), i + pass.fit(parts, i)));
                List<String> texts = new ArrayList<>(); for (String[] p : slice) texts.add(p[3] == null ? "" : p[3]);
                List<float[]> vs = pass.call(model, texts, -1);
                if (vs == null) break;
                for (int j = 0; j < slice.size(); j++) if (vs.get(j) != null) pending.add(new Object[]{slice.get(j)[0], slice.get(j)[2], vs.get(j)});
                i += slice.size();
                if (pending.size() >= FILL_COMMIT) { writeVectors(pending); pending.clear(); }
            }
            if (!pending.isEmpty()) writeVectors(pending);
            if (kind.equals(ReportSections.Kind.OWN.word)) dropCarries();   // a report whose write-up has its vectors no longer needs the old one
        }
        dropCarries();
        return pass.done(pass.stopped);
    }

    /** The tokens of what waits, by the estimate: each waiting part's text as it is sent, and {@link #QUESTION_TOKENS} for each question. */
    private long tokensWaiting(Shape s) throws IOException {
        long tokens = (long) s.questionsWaiting() * QUESTION_TOKENS;
        if (s.partsWaiting() == 0) return tokens;
        try (Directory dir = openDir(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher searcher = new IndexSearcher(r);
            StoredFields stored = searcher.storedFields();
            for (String w : List.of(ReportSections.Kind.OWN.word, ReportSections.Kind.PROSE.word)) {
                TermQuery tq = new TermQuery(new Term(F_WAIT, w));
                int c = searcher.count(tq);
                if (c > 0) for (ScoreDoc sd : searcher.search(tq, c).scoreDocs) tokens += estTokens(stored.document(sd.doc).get(F_ETEXT));
            }
        }
        return tokens;
    }

    /**
     * The index names another search model than the one set now: its name or its address changed (a container given a new network, a
     * server moved to another machine, the same model served by another program). The one set now is asked the probe's sentence, and when
     * its vector is the one kept beside the index (the same weights give it back alike past {@link #SAME_MODEL}), the index is taken as
     * this model's, said once, and the pass goes on. Otherwise nothing is made, since the vectors of two models must not meet in one index,
     * and why is returned with what to run. Before this, the pass made nothing here and said nothing, and the status promised the night.
     */
    private String takeAsItsOwn(Embeddings.Embedder model, String built, Pass pass) throws IOException {
        float[] then = keptProbe();
        if (then == null) {
            pass.blocked = true;
            return "the index was made with the search model at " + where(built) + ", and nothing of it was kept to compare the one set now ("
                    + where(model.modelId()) + ") with: researchzosho refresh compares the two while both answer, and builds the index again if they differ";
        }
        float[] v = pass.ask(model, PROBE_TEXT);
        if (v == null) return pass.stopped;
        double c = cosine(then, v);
        if (c >= SAME_MODEL) {
            synchronized (this) { Files.writeString(embedderFile(), model.modelId(), StandardCharsets.UTF_8); writeProbe(v); }
            pass.note("the search model moved from " + where(built) + " to " + where(model.modelId()) + " and gives the same vectors (" + String.format(Locale.ROOT, "%.4f", c) + "), so the index is kept as its own");
            return null;
        }
        pass.blocked = true;
        return "the index was made with the search model at " + where(built) + ", and the one set now (" + where(model.modelId())
                + ") gives other vectors: researchzosho rebuild makes the index again with it";
    }

    /** One pass's calls: how many parts go in the next, what they cost, and why the pass stops. */
    private final class Pass {
        final Fill fill;
        String modelOf = "";
        int batch = 1, largest = 0, made = 0, total = 0, calls = 0, ceiling = MAX_BATCH, refusedInARow = 0;
        long tokens = 0, tokensLeft = 0; double seconds = 0;
        /** The kept measure when it says fast, or the probe's: the speed before the pass's own warm calls; -1 with none. */
        double prior = -1;
        /** The probe's estimate, fast or slow: kept when no warm call measured the model, so the next look need not ask its sentences again. */
        double probeSaid = -1;
        /** The seconds the last call of {@link #ask} took, by the pass's clock. */
        double lastSeconds = 0;
        final List<Double> perToken = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        String stopped = "";
        boolean blocked = false;
        Pass(Fill fill) { this.fill = fill; }

        /**
         * The speed now: the least of the last three warm calls (a pause of the machine, a collector or a busy core only adds to a call's
         * time, so the least is the server's); before one, the prior; -1 with neither.
         */
        double rate() {
            if (perToken.isEmpty()) return prior;
            double least = Double.MAX_VALUE;
            for (int k = Math.max(0, perToken.size() - 3); k < perToken.size(); k++) least = Math.min(least, perToken.get(k));
            return least;
        }
        boolean fastNow() { double r = rate(); return r > 0 && r * PART_TOKENS <= FAST_PART_SECONDS; }

        /** Whether the last two warm calls were both slow: one call never decides, as one pause can make any call slow. */
        boolean turnedSlow() {
            int n = perToken.size();
            return n >= 2 && Math.min(perToken.get(n - 1), perToken.get(n - 2)) * PART_TOKENS > FAST_PART_SECONDS;
        }

        void note(String line) { if (!notes.contains(line)) notes.add(line); }

        /** How many of the parts from {@code from} go in the next call: the batch's size, cut to what fits in {@link #CALL_SECONDS} at the speed now. */
        int fit(List<String[]> parts, int from) {
            int n = Math.min(batch, parts.size() - from);
            double r = rate();
            if (r <= 0) return Math.max(1, n);
            long tk = 0;
            for (int k = 0; k < n; k++) {
                tk += estTokens(parts.get(from + k)[3]);
                if (k > 0 && tk * r > CALL_SECONDS) return k;
            }
            return Math.max(1, n);
        }

        /** One text's vector, or null (and why in {@link #stopped}); counted as one of the pass's calls. */
        float[] ask(Embeddings.Embedder model, String text) {
            if (!stopped.isEmpty()) return null;
            String why = stop(fill);
            if (why != null) { stopped = why; return null; }
            calls++;
            long t0 = CLOCK.nanos();
            float[] v = model.embed(text);
            lastSeconds = (CLOCK.nanos() - t0) / 1e9;
            if (v != null && v.length > 0) return v;
            String refused = model.refused();
            if (!refused.isEmpty()) { blocked = true; stopped = "the search model refused the call: " + refused; }
            else stopped = "the search model did not answer";
            return null;
        }

        /**
         * Beside a person's use, a model with no measure is tried by sentences before any part: the probe's sentence, then the same four times
         * over. The difference of the two is the model's own time for the extra tokens and the shorter one bounds the round trip, so a part of
         * the usual size takes about the shorter time and the extra time for {@link #PART_TOKENS}; slow beyond {@link #FAST_PART_SECONDS}.
         * One round never says slow: a cold first call (a server just started, a card warming) or one pause of the machine makes a call
         * slow, so a slow first round is followed by a second, and the least time of each sentence decides. On four processor cores the
         * two rounds take about three seconds, and a person's search waits behind one sentence at most. Null to go on, else why the pass stops.
         */
        String probe(Embeddings.Embedder model) {
            int k1 = estTokens(PROBE_TEXT), k4 = estTokens(PROBE_LONG);
            double t1 = Double.MAX_VALUE, t4 = Double.MAX_VALUE, part = 0;
            for (int round = 0; round < 2; round++) {
                if (ask(model, PROBE_TEXT) == null) return stopped;
                t1 = Math.min(t1, lastSeconds);
                if (ask(model, PROBE_LONG) == null) return stopped;
                t4 = Math.min(t4, lastSeconds);
                part = t1 + Math.max(0, t4 - t1) / Math.max(1, k4 - k1) * Math.max(0, PART_TOKENS - k1);
                if (part <= FAST_PART_SECONDS) { prior = Math.max(1e-9, part / PART_TOKENS); probeSaid = prior; return null; }
            }
            probeSaid = part / PART_TOKENS;
            return stopped = "the search model is slow (about " + String.format(Locale.ROOT, "%.1f", part) + " s a part)";
        }

        /**
         * The vectors of these texts in one call, or null (and why in {@link #stopped}) when the pass stops before or because of it. A text
         * the model refused on its own has null in its place, and the pass goes on without it; three refused in a row stop the pass.
         * {@code tokensOf} is what the texts count for in what is left (-1: their estimate).
         */
        List<float[]> call(Embeddings.Embedder model, List<String> texts, long tokensOf) {
            if (!stopped.isEmpty()) return null;   // said slow (or stopped) after its last call
            String why = stop(fill);
            if (why != null) { stopped = why; return null; }
            int tk = 0; for (String t : texts) tk += estTokens(t);
            long t0 = CLOCK.nanos();
            calls++;
            List<float[]> vs = texts.size() == 1 ? Collections.singletonList(model.embed(texts.get(0))) : model.embedAll(texts);
            double dt = (CLOCK.nanos() - t0) / 1e9;
            boolean whole = vs != null && vs.size() == texts.size();
            if (whole) for (float[] v : vs) if (v == null || v.length == 0) { whole = false; break; }
            if (!whole) {
                String refused = model.refused();
                if (texts.size() > 1) {   // a large call refused or timed out: one at a time, and never again so many in one call
                    batch = 1; ceiling = Math.max(1, Math.min(ceiling, texts.size() / 2));
                    if (!refused.isEmpty()) note("the search model refused a call of " + texts.size() + " texts (" + refused + "); the pass sends at most " + ceiling + " a call");
                    return retryOneByOne(model, texts, tokensOf);
                }
                if (refused.isEmpty()) { stopped = "the search model did not answer"; return null; }
                note("the search model refused a text of " + tk + " tokens (" + refused + "); its part waits");
                if (++refusedInARow >= 3) { blocked = true; stopped = "the search model refused the calls: " + refused; return null; }
                return Collections.singletonList(null);
            }
            refusedInARow = 0;
            tokens += tk; seconds += dt; made += texts.size(); largest = Math.max(largest, texts.size());
            tokensLeft = Math.max(0, tokensLeft - (tokensOf >= 0 ? tokensOf : tk));
            double spt = dt / Math.max(1, tk);
            if (tk >= MEASURE_TOKENS) perToken.add(spt);   // a call long enough that the model, not the round trip, decides its time
            if (made % 200 < texts.size()) fill.say().accept("search by meaning: " + made + " of " + total + " vectors made");
            // the next call's size: while a part is fast, twice as many parts while a call is well within its time, half as many when it is
            // not; a model slow by the token goes one part at a time, as a part of the usual size would take it longer than a call should
            double r = rate() > 0 ? rate() : spt;
            boolean fastPart = r * PART_TOKENS <= FAST_PART_SECONDS;
            if (fastPart && dt <= CALL_SECONDS / 2 && batch < ceiling) batch = Math.min(ceiling, batch * 2);
            else if ((!fastPart || dt > CALL_SECONDS) && batch > 1) batch = Math.max(1, batch / 2);
            if (fill.onlyFast() && turnedSlow()) stopped = "the search model is slow (" + String.format(Locale.ROOT, "%.1f", rate() * PART_TOKENS) + " s a part)";
            fill.progress().accept(new Progress(made, total, tokensLeft, rate(), fastNow()));
            return vs;
        }

        private List<float[]> retryOneByOne(Embeddings.Embedder model, List<String> texts, long tokensOf) {
            List<float[]> out = new ArrayList<>();
            for (String t : texts) {
                List<float[]> one = call(model, List.of(t), tokensOf < 0 ? -1 : tokensOf / texts.size());
                if (one == null) return null;
                out.add(one.get(0));
            }
            return out;
        }

        /**
         * The pass's end. The speed kept is the least of its measured calls; a single call is kept only when it says fast, as one pause can
         * make a call slow and noise never makes one fast. With no call measured, the probe's estimate is kept.
         */
        Filled done(String why) {
            double least = Double.MAX_VALUE; for (double x : perToken) least = Math.min(least, x);
            boolean measured = !perToken.isEmpty() && least > 0 && (perToken.size() >= 2 || least * PART_TOKENS <= FAST_PART_SECONDS);
            if (measured) keepSpeed(modelOf, least, perToken.size());
            else if (probeSaid > 0) keepSpeed(modelOf, probeSaid, 0);
            return new Filled(Math.max(0, made), tokens, seconds, measured ? least : 0, largest, why, List.copyOf(notes), tokensLeft, blocked);
        }
    }

    /** The file that keeps how fast the search model made the pass's vectors: its name, the seconds a token took, when, and over how many calls. */
    Path speedFile() { return store.luceneDir().resolve("embedder-speed"); }

    /**
     * The search model's speed as the last pass that measured it found it: the seconds a token took over its warm calls, how many calls
     * (0: the probe's sentences alone), and when.
     */
    public record Speed(double secondsPerToken, int calls, Instant at) {
        /** Whether a part of the usual size takes at most {@link #FAST_PART_SECONDS}. */
        public boolean fast() { return secondsPerToken > 0 && secondsPerToken * PART_TOKENS <= FAST_PART_SECONDS; }
        /** Whether the looks beside a person's use leave the model alone: slow by a measure younger than {@link #RECHECK_MS}. */
        public boolean slowForNow() { return !fast() && CLOCK.millis() - at.toEpochMilli() < RECHECK_MS; }
    }

    /** The kept speed of the search model {@code modelId}; null when no pass measured it (or measured another model). */
    public Speed speed(String modelId) {
        try {
            if (!Files.exists(speedFile())) return null;
            String[] f = Files.readString(speedFile(), StandardCharsets.UTF_8).strip().split("\t");
            if (f.length < 2 || !f[0].equals(modelId)) return null;
            double spt = Double.parseDouble(f[1]);
            if (spt <= 0) return null;
            Instant at = f.length >= 3 ? Instant.parse(f[2]) : Instant.EPOCH;
            return new Speed(spt, f.length >= 4 ? Integer.parseInt(f[3]) : 1, at);
        } catch (IOException | RuntimeException e) { return null; }
    }

    /** The seconds a token took the search model {@code modelId} in the last pass that measured it; -1 when no pass did (or for another model). */
    public double secondsPerToken(String modelId) { Speed s = speed(modelId); return s == null ? -1 : s.secondsPerToken(); }

    /** Whether the search model makes a part of the usual size within {@link #FAST_PART_SECONDS}, by the last pass that measured it; false when none did. */
    public boolean fast(String modelId) { Speed s = speed(modelId); return s != null && s.fast(); }

    private void keepSpeed(String modelId, double secondsPerToken, int calls) {
        if (modelId == null || modelId.isEmpty()) return;
        try { Files.createDirectories(store.luceneDir()); Files.writeString(speedFile(), modelId + "\t" + secondsPerToken + "\t" + Instant.ofEpochMilli(CLOCK.millis()) + "\t" + calls + "\n", StandardCharsets.UTF_8); }
        catch (IOException e) { /* measured again by the next pass */ }
    }

    /** Why a pass stops now, or null: its time is up, or it may not go on; a pass that yields waits while a person searches. */
    private static String stop(Fill fill) {
        while (true) {
            if (CLOCK.millis() >= fill.untilMillis()) return "its time was up";
            if (!fill.mayGoOn().getAsBoolean()) return "the search model is not awake for a person's searches";
            if (!fill.yieldToSearches() || CLOCK.millis() - lastQueryMs >= QUIET_MS) return null;
            try { CLOCK.sleep(Math.min(1000, QUIET_MS)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return "it was stopped"; }
        }
    }

    /** The reports whose question's vector waits, newest first. */
    private List<String> waiting(String what) throws IOException {
        List<String[]> rows = new ArrayList<>();
        try (Directory dir = openDir(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            TermQuery tq = new TermQuery(new Term(F_WAIT, what));
            int c = s.count(tq);
            if (c == 0) return List.of();
            StoredFields stored = s.storedFields();
            for (ScoreDoc sd : s.search(tq, c).scoreDocs) { Document d = stored.document(sd.doc); rows.add(new String[]{d.get(F_ID), String.valueOf(d.get(F_AT))}); }
        }
        rows.sort(Comparator.comparing((String[] x) -> x[1]).thenComparing(x -> x[0]).reversed());
        List<String> out = new ArrayList<>(); for (String[] x : rows) out.add(x[0]);
        return out;
    }

    /** The parts of this kind whose vectors wait, newest report first, each report's in their order: {id, parent, hash, text}. */
    private List<String[]> waitingParts(String kind) throws IOException {
        List<String[]> rows = new ArrayList<>();
        try (Directory dir = openDir(store.luceneDir()); DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            TermQuery tq = new TermQuery(new Term(F_WAIT, kind));
            int c = s.count(tq);
            if (c == 0) return List.of();
            StoredFields stored = s.storedFields();
            for (ScoreDoc sd : s.search(tq, c).scoreDocs) {
                Document d = stored.document(sd.doc);
                rows.add(new String[]{d.get(F_ID), d.get(F_PARENT), d.get(F_HASH), d.get(F_ETEXT), String.valueOf(d.get(F_AT))});
            }
        }
        rows.sort(Comparator.comparing((String[] x) -> x[4]).reversed().thenComparing(x -> x[1], Comparator.reverseOrder()).thenComparing(x -> partOrder(x[0])));
        return rows;
    }

    /** A part's place in its report: its section's number, then its own (#s3.2 → 3·10000 + 2). */
    private static long partOrder(String id) {
        int at = id.indexOf("#s");
        if (at < 0) return 0;
        String[] n = id.substring(at + 2).split("\\.");
        try { return Long.parseLong(n[0]) * 10_000 + (n.length > 1 ? Long.parseLong(n[1]) : 0); } catch (NumberFormatException e) { return 0; }
    }

    /**
     * The vectors a pass made, into the index: each part's entry written again with its vector, when the entry is still the one the vector
     * was made for (the same hash, still waiting); a report written again meanwhile has new entries, and its vectors are made for those.
     */
    private synchronized void writeVectors(List<Object[]> made) throws IOException {
        try (Directory dir = openDir(store.luceneDir())) {
            List<Document> docs = new ArrayList<>();
            try (DirectoryReader r = DirectoryReader.open(dir)) {
                IndexSearcher s = new IndexSearcher(r);
                StoredFields stored = s.storedFields();
                for (Object[] m : made) {
                    ScoreDoc[] hit = s.search(new TermQuery(new Term(F_ID, (String) m[0])), 1).scoreDocs;
                    if (hit.length == 0) continue;
                    Document d = stored.document(hit[0].doc);
                    if (!String.valueOf(m[1]).equals(d.get(F_HASH)) || d.get(F_WAIT) == null) continue;
                    Document e = new Document();
                    for (String f : List.of(F_ID, F_PARENT, F_KIND, F_STATE, F_TITLE, F_SCLASS, F_AT)) if (d.get(f) != null) e.add(new StringField(f, d.get(f), Field.Store.YES));
                    for (String f : List.of(F_HEADING, F_SECNO, F_SNIPPET, F_HASH)) if (d.get(f) != null) e.add(new StoredField(f, d.get(f)));
                    e.add(new KnnFloatVectorField(F_SVEC, (float[]) m[2], VectorSimilarityFunction.COSINE));
                    docs.add(e);
                }
            }
            if (docs.isEmpty()) return;
            try (IndexWriter w = openWriter(dir, analyzer)) {
                for (Document e : docs) w.updateDocument(new Term(F_ID, e.get(F_ID)), e);
            }
        }
    }

    /** The carried vectors of reports whose own sections all have their vectors now: out of the index. */
    private synchronized void dropCarries() throws IOException {
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return;
            List<String> done = new ArrayList<>();
            try (DirectoryReader r = DirectoryReader.open(dir)) {
                IndexSearcher s = new IndexSearcher(r);
                TermQuery carries = new TermQuery(new Term(F_SCLASS, CARRY));
                int c = s.count(carries);
                if (c == 0) return;
                StoredFields stored = s.storedFields();
                for (ScoreDoc sd : s.search(carries, c).scoreDocs) {
                    String parent = stored.document(sd.doc).get(F_PARENT);
                    var waits = new BooleanQuery.Builder().add(new TermQuery(new Term(F_PARENT, parent)), BooleanClause.Occur.FILTER)
                            .add(new TermQuery(new Term(F_WAIT, ReportSections.Kind.OWN.word)), BooleanClause.Occur.FILTER).build();
                    if (s.count(waits) == 0) done.add(parent);
                }
            }
            if (done.isEmpty()) return;
            try (IndexWriter w = openWriter(dir, analyzer)) { for (String p : done) w.deleteDocuments(new Term(F_ID, p + "#0")); }
        }
    }

    /** A shelf article: kind=article, id=A-<subject>, searchable like everything else. */
    public synchronized void upsertArticle(String subject, String title, String prose) throws IOException {
        try (Directory dir = openDir(store.luceneDir());
             IndexWriter w = openWriter(dir, analyzer)) {
            Document d = articleDoc(subject, title, prose);
            addVector(d, title + "\n" + prose);
            w.updateDocument(new Term(F_ID, "A-" + subject), d);
        }
    }

    /** A raw capture joins the catalog: title + locator stored, full text searchable. The id is
     *  the raw filename; the title field carries "title — locator" so a hit is citable as-is. */
    public synchronized void upsertRaw(String fileName, String title, String locator, String text) throws IOException {
        upsertRaw(fileName, title, locator, text, "");
    }

    public synchronized void upsertRaw(String fileName, String title, String locator, String text, String collection) throws IOException {
        upsertRaw(fileName, title, locator, text, collection, WRITER_LOCK_WAIT_MS);
    }

    /** The same, waiting at most {@code waitMs} for another writer's lock (a removal's rewrite of a collection's entry: {@link Removal#INDEX_WAIT_MS}). */
    public synchronized void upsertRaw(String fileName, String title, String locator, String text, String collection, long waitMs) throws IOException {
        List<Document> docs = rawDocs(fileName, title, locator, text);   // made before the writer is asked for: it is held no longer than the writing
        for (Document d : docs) if (collection != null && !collection.isBlank()) d.add(new StringField(F_COLLECTION, collection, Field.Store.YES));
        writing(waitMs, w -> {
            w.deleteDocuments(new Term(F_ID, fileName), new Term(F_PARENT, fileName));
            for (Document d : docs) w.addDocument(d);
        });
    }

    /**
     * A raw capture becomes one PARENT doc (its identity: title + locator) and N CHUNK docs —
     * the survey's structured chunking (I-0005): paragraph/sentence boundaries, ~{@value #CHUNK_TOKENS}
     * tokens by script, no overlap. Each chunk carries a mechanical CONTEXT PREFIX ("From <title>
     * (<host>), part i/N") — the cheap half of contextual retrieval; the generated half is the
     * extracts crew's job later, gated on the bench. Before this a 20k-char paper was one
     * head-truncated vector.
     */
    private List<Document> rawDocs(String fileName, String title, String locator, String text) { return rawDocs(fileName, title, locator, text, null); }

    /**
     * The same; with {@code carried} (a part's text to the vector its entry held), nothing is embedded: each part keeps the vector of the
     * part of the same text, and a part that had none has none (0.8.5, the change to the English fields by words alone).
     */
    private List<Document> rawDocs(String fileName, String title, String locator, String text, Map<String, float[]> carried) {
        List<Document> docs = new ArrayList<>();
        String t = title == null || title.isBlank() ? locator : title;
        Document parent = new Document();
        parent.add(new StringField(F_ID, fileName, Field.Store.YES));
        parent.add(new StringField(F_KIND, "raw", Field.Store.YES));
        parent.add(new StringField(F_STATE, "captured", Field.Store.YES));
        parent.add(new StringField(F_TITLE, t + " — " + locator, Field.Store.YES));
        String lang = languageOf(text == null ? "" : text);
        words(parent, F_TEXT, t + "\n" + locator, lang);
        title(parent, t, lang);
        docs.add(parent);
        List<String> chunks = chunk(text, CHUNK_TOKENS);
        String host = locator;
        try { String h = URI.create(locator).getHost(); if (h != null) host = h; } catch (Exception ignored) { }
        // Generated contexts (the extracts crew). RESEARCHZOSHO_ENRICH: off | dense | both. Measured
        // 2026-09-03 on the live shelf: 'both' put the situating sentences into BM25 text too and
        // the top-3 miss rate went 57% → 71% — the extra words make raw chunks crowd the findings.
        // The dense arm ticked UP, so 'dense' feeds the context to the vector only.
        String mode = Config.get("RESEARCHZOSHO_ENRICH", "dense").toLowerCase(Locale.ROOT);
        Map<String, String> generated = "off".equals(mode) ? Map.of() : Enrichment.load(store, fileName);
        List<String> prefixes = new ArrayList<>();   // what BM25 sees in front of the chunk
        List<String> texts = new ArrayList<>();      // what the embedder sees
        for (int i = 0; i < chunks.size(); i++) {
            String g = generated.get(Enrichment.chunkKey(chunks.get(i)));
            String mech = "From " + t + " (" + host + "), part " + (i + 1) + "/" + chunks.size() + ".\n";
            String withCtx = (g == null ? "" : g + "\n") + mech;
            prefixes.add("both".equals(mode) ? withCtx : mech);
            texts.add(withCtx + chunks.get(i));
        }
        List<float[]> vectors = carried != null ? null : "none".equals(embedder.modelId()) ? null : embedder.embedAll(texts);
        for (int i = 0; i < chunks.size(); i++) {
            String ctx = prefixes.get(i);
            Document c = new Document();
            c.add(new StringField(F_ID, fileName + "#" + (i + 1), Field.Store.YES));
            c.add(new StringField(F_PARENT, fileName, Field.Store.YES));
            c.add(new StringField(F_KIND, "chunk", Field.Store.YES));
            c.add(new StringField(F_STATE, "captured", Field.Store.YES));
            c.add(new StringField(F_TITLE, t + " — " + locator, Field.Store.YES));
            c.add(new StoredField(F_SNIPPET, chunks.get(i)));
            words(c, F_TEXT, ctx + chunks.get(i), lang);
            float[] v = carried != null ? carried.getOrDefault(fileName + "#" + (i + 1) + "\n" + chunks.get(i), carried.get(chunks.get(i))) : vectors == null ? null : vectors.get(i);   // the part of the same place and text, else of the same text
            if (v != null && v.length > 0) c.add(new KnnFloatVectorField(F_VEC, v, VectorSimilarityFunction.COSINE));
            docs.add(c);
        }
        return docs;
    }

    /** Structure-aware chunking: paragraphs accumulate under the budget; an oversize paragraph
     *  splits at sentence ends (. ! ? 。！？); never mid-sentence unless a sentence alone exceeds it. */
    static List<String> chunk(String text, int maxTokens) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        StringBuilder cur = new StringBuilder();
        for (String para : text.split("\\n\\s*\\n")) {
            String p = para.strip();
            if (p.isEmpty()) continue;
            List<String> units = estTokens(p) > maxTokens ? sentences(p) : List.of(p);
            for (String u : units) {
                if (cur.length() > 0 && estTokens(cur.toString()) + estTokens(u) > maxTokens) {
                    out.add(cur.toString().strip());
                    cur.setLength(0);
                }
                if (cur.length() > 0) cur.append("\n\n");
                cur.append(u);
                if (estTokens(cur.toString()) > maxTokens * 2) {   // a single monstrous sentence
                    out.add(cur.toString().strip());
                    cur.setLength(0);
                }
            }
        }
        if (cur.length() > 0) out.add(cur.toString().strip());
        return out;
    }

    private static List<String> sentences(String p) {
        List<String> out = new ArrayList<>();
        var m = Pattern.compile("[^.!?。！？]+[.!?。！？]+\\s*|[^.!?。！？]+$").matcher(p);
        while (m.find()) { String s = m.group().strip(); if (!s.isEmpty()) out.add(s); }
        return out.isEmpty() ? List.of(p) : out;
    }

    /** Tokens by script: CJK ≈ 1 per char, else ≈ 4 chars per token (the fan budget's estimate). */
    static int estTokens(String s) {
        if (s == null) return 0;
        int cjk = 0, other = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x3040 && c <= 0x30ff) || (c >= 0x4e00 && c <= 0x9fff) || (c >= 0xac00 && c <= 0xd7af)) cjk++;
            else other++;
        }
        return cjk + other / 4;
    }

    /** Wipe and re-index everything the store can parse. The recovery path for any index doubt. */
    /** Marker files: when the index was last written from disk, and by which embedder. */
    Path lastIndexedFile() { return store.luceneDir().resolve("last-indexed"); }
    Path embedderFile() { return store.luceneDir().resolve("embedder"); }

    /** The embedder the index on disk was built with ("" when unknown). */
    public String indexedWith() {
        try { return Files.exists(embedderFile()) ? Files.readString(embedderFile(), StandardCharsets.UTF_8).strip() : ""; }
        catch (IOException e) { return ""; }
    }

    /** When the index was last written from disk, or EPOCH. */
    public Instant lastIndexed() {
        try { return Files.exists(lastIndexedFile()) ? Instant.parse(Files.readString(lastIndexedFile(), StandardCharsets.UTF_8).strip()) : Instant.EPOCH; }
        catch (Exception e) { return Instant.EPOCH; }
    }

    private void stamp(Instant at) throws IOException { stamp(at, true); }

    /** The stamp; {@code withEmbedder} false leaves the embedder's name and probe as they are, for a refresh that kept an index built by another one. */
    private void stamp(Instant at, boolean withEmbedder) throws IOException {
        Files.createDirectories(store.luceneDir());
        Files.writeString(lastIndexedFile(), at.toString(), StandardCharsets.UTF_8);
        if (!withEmbedder) return;
        String id = embedder.modelId();
        boolean changed = !id.equals(indexedWith());
        Files.writeString(embedderFile(), id, StandardCharsets.UTF_8);
        if ("none".equals(id)) { Files.deleteIfExists(probeFile()); return; }
        if (changed || !Files.exists(probeFile())) {   // once for an index, and again when its embedder changes
            float[] v = probe(embedder);
            if (v != null) writeProbe(v); else if (changed) Files.deleteIfExists(probeFile());
        }
    }

    // ---- the embedder an index was built with, and one that takes its place ----

    /**
     * One sentence's vector tells one embedding model from another: the same weights behind another address, or served by another
     * program, give it back alike past 0.99, and two models do not come near. It is kept beside the index (0.7.4), so an embeddings
     * server that moves, to a machine that serves the helpers or to another port, is known for the same model and the index is kept.
     */
    static final String PROBE_TEXT = "The library keeps what it read, and this sentence tells one embedding model from another.";
    static final double SAME_MODEL = 0.98;

    Path probeFile() { return store.luceneDir().resolve("embedder-probe"); }

    private static float[] probe(Embeddings.Embedder e) {
        try { float[] v = e.embed(PROBE_TEXT); return v == null || v.length == 0 ? null : v; } catch (Exception x) { return null; }
    }

    private void writeProbe(float[] v) throws IOException {
        StringBuilder b = new StringBuilder();
        for (float x : v) b.append(b.length() == 0 ? "" : " ").append(x);
        Files.writeString(probeFile(), b.toString(), StandardCharsets.UTF_8);
    }

    /**
     * The probe's vector under the embedder the index was built with: the one kept beside the index; for an index built before that
     * was kept, asked of the address that built it ("embed@http://…"), when it still answers. Null when neither gives it.
     */
    private float[] probeThen(String builtWith) {
        float[] kept = keptProbe();
        if (kept != null) return kept;
        int at = builtWith.indexOf('@');
        if (at <= 0 || !builtWith.substring(at + 1).matches("(?i)https?://.+")) return null;
        return probe(Embeddings.http(builtWith.substring(at + 1), builtWith.substring(0, at)));
    }

    /** The probe's vector kept beside the index, by the embedder that built it; null when none was kept. */
    private float[] keptProbe() {
        try {
            if (Files.exists(probeFile())) {
                String[] parts = Files.readString(probeFile(), StandardCharsets.UTF_8).strip().split("\\s+");
                float[] v = new float[parts.length];
                for (int i = 0; i < v.length; i++) v[i] = Float.parseFloat(parts[i]);
                if (v.length > 1) return v;
            }
        } catch (IOException | NumberFormatException ignored) { }
        return null;
    }

    private static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return -1;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
        return na == 0 || nb == 0 ? -1 : dot / Math.sqrt(na * nb);
    }

    /** An embedder as a person reads it: its address, or its name when it has none. */
    private static String where(String id) { int at = id.indexOf('@'); return at > 0 ? id.substring(at + 1) : id; }

    /** What the last refresh has to say beside its count, when the embedder is not the one the index was built with; "" otherwise. */
    private volatile String said = "";
    public String said() { return said; }

    /** What a refresh does with an index built by another embedder than the one set now. */
    private enum Moved { SAME, KEEP, REBUILD }

    /**
     * An index built by another embedder than the one set now. Before 0.7.4 any difference in the name, the address included, built the
     * whole index again with no word of it, and with the new server not answering built it again with no vectors at all and named the
     * new server as its builder, so search by meaning was gone until a full rebuild. Now: an embedder that gives the same vectors is
     * the same model and the index is kept; one that does not answer, or none at all, leaves the index and its vectors as they are;
     * only a different model, or one that cannot be compared, builds it again, and says so first.
     */
    private Moved moved(String built) {
        String now = embedder.modelId();
        if ("none".equals(now)) {
            if (built.isEmpty() || "none".equals(built)) return Moved.SAME;
            said = "No embeddings server is set now. The index keeps the vectors it was built with (" + where(built) + "), and searches go by words until one is set; researchzosho rebuild makes an index of words alone.";
            return Moved.KEEP;
        }
        float[] v = probe(embedder);
        if (v == null) {
            said = "The embeddings server set now, " + where(now) + ", does not answer, so the index stays as " + (built.isEmpty() || "none".equals(built) ? "it is" : where(built) + " built it") + " and only what changed was indexed. Run researchzosho refresh again when it answers.";
            return Moved.KEEP;
        }
        if (built.isEmpty() || "none".equals(built)) {
            said = "An embeddings server is set now (" + where(now) + ") and the index holds no vectors yet: every entry is indexed again, about twenty minutes for a thousand entries.";
            return Moved.REBUILD;
        }
        float[] then = probeThen(built);
        if (cosine(then, v) >= SAME_MODEL) {
            said = "The embeddings moved from " + where(built) + " to " + where(now) + " and give the same vectors, so the index is kept.";
            return Moved.SAME;
        }
        said = "The index was built with the embeddings at " + where(built) + ", and the server set now, " + where(now) + ", "
                + (then == null ? "cannot be compared with it (the old one no longer answers)" : "gives different vectors (another model)")
                + ": every entry is indexed again, about twenty minutes for a thousand entries.";
        return Moved.REBUILD;
    }

    /**
     * INCREMENTAL: index only what changed on disk since the last rebuild or refresh — findings,
     * investigations, articles and raw captures newer than the stamp. A full rebuild re-embeds
     * every chunk (13 minutes nightly on the live shelf, 77 with enrichment); most nights a few
     * files changed. Returns how many entries were re-indexed. Falls back to a full rebuild when
     * there is no index, or the embedder set now is another model than the one that built it ({@link #moved}).
     */
    public synchronized int refresh() throws IOException { return refresh(line -> { }); }

    /** The same; {@code say} hears, before the work, what is done about an index built by another embedder ({@link #said} holds it after). */
    public synchronized int refresh(Consumer<String> say) throws IOException {
        said = "";
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return rebuild();
        }
        int converted = convertOld(say);   // reports in an older form (an older version made the index, or wrote an entry since): by question and section
        convertWords(say);   // claims, summaries and saved pages not yet in the English fields (0.8.5): by words, their vectors carried
        convertLanguages(say);   // and the entries in the English fields looked at for their language (0.8.5)
        boolean keepStamp = false;
        String built = indexedWith();
        if (!built.equals(embedder.modelId())) {
            Moved m = moved(built);
            if (!said.isEmpty()) say.accept(said);
            if (m == Moved.REBUILD) return rebuild();
            keepStamp = m == Moved.KEEP;
        }
        Instant since = lastIndexed();
        Instant now = Instant.now();
        int n = 0;
        for (Finding f : store.scanFindings().findings()) {
            Path p = store.findingsDir().resolve(f.id() + ".md");
            if (Files.exists(p) && Files.getLastModifiedTime(p).toInstant().isAfter(since)) { upsert(f); n++; }
        }
        if (Files.isDirectory(store.investigationsDir())) {
            try (var files = Files.list(store.investigationsDir())) {
                for (Path p : files.toList()) {
                    if (!p.toString().endsWith(".md") || !Files.getLastModifiedTime(p).toInstant().isAfter(since)) continue;
                    try { upsert(Investigation.parse(Files.readString(p, StandardCharsets.UTF_8))); n++; } catch (Exception ignored) { }
                }
            }
        }
        if (Files.isDirectory(store.articlesDir())) {
            try (var files = Files.list(store.articlesDir())) {
                for (Path p : files.toList()) {
                    if (!p.toString().endsWith(".md") || !Files.getLastModifiedTime(p).toInstant().isAfter(since)) continue;
                    var meta = LibraryProtocol.articleMeta(p);
                    String text = Files.readString(p, StandardCharsets.UTF_8);
                    int b = text.indexOf("\n---\n", 4);
                    String subject = meta.getOrDefault("subject", p.getFileName().toString().replaceFirst("^A-", "").replace(".md", ""));
                    upsertArticle(subject, meta.getOrDefault("title", subject), b < 0 ? text : text.substring(b + 5));
                    n++;
                }
            }
        }
        if (Files.isDirectory(store.rawDir())) {
            try (var files = Files.list(store.rawDir())) {
                for (Path p : files.toList()) {
                    if (!p.toString().endsWith(".md") || !Files.getLastModifiedTime(p).toInstant().isAfter(since)) continue;
                    if (Images.removedEntry(store, p)) continue;   // a removed picture's note, or a replacement not finished: never searched (2026-12-06)
                    String[] r = RawCapture.read(p);
                    if (RawCapture.looksBinary(r[2])) continue;
                    // a linked file that is not reachable now: findable by its title, its text when the drive is back
                    upsertRaw(p.getFileName().toString(), r[1], r[0], RawCapture.isUnreachable(r[2]) ? "" : r[2], RawCapture.collectionOf(p));
                    n++;
                }
            }
        }
        n += dropGone();
        stamp(now, !keepStamp);
        return n + converted;
    }

    /**
     * Forget entries whose files are gone: a claim or write-up removed by hand, a raw capture deleted. Part of every
     * refresh, so a file-level edit reaches the search without the full rebuild (20 minutes on the live shelf, all of it
     * waiting on the embedder). Chunks go with their parent. Returns how many entries were dropped.
     */
    synchronized int dropGone() throws IOException {
        int gone = 0;
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return 0;
            List<String> missing = new ArrayList<>();
            try (DirectoryReader r = DirectoryReader.open(dir)) {
                var ids = MultiTerms.getTerms(r, F_ID);
                if (ids != null) {
                    var te = ids.iterator();
                    for (BytesRef b = te.next(); b != null; b = te.next()) {
                        String id = b.utf8ToString();
                        if (id.contains("#")) continue;   // a chunk: its parent decides
                        if (!fileFor(id)) missing.add(id);
                    }
                }
            }
            if (missing.isEmpty()) return 0;
            try (IndexWriter w = openWriter(dir, analyzer)) {
                for (String id : missing) { w.deleteDocuments(new Term(F_ID, id), new Term(F_PARENT, id)); gone++; }
            }
        }
        return gone;
    }

    /** Whether the file an index entry came from is still there. */
    private boolean fileFor(String id) {
        Path p;
        if (id.startsWith("F-")) p = store.findingsDir().resolve(id + ".md");
        else if (id.startsWith("I-")) p = store.investigationsDir().resolve(id + ".md");
        else if (id.startsWith("A-")) p = store.articlesDir().resolve(id + ".md");
        else p = store.rawDir().resolve(id);
        return Files.exists(p);
    }

    public synchronized int rebuild() throws IOException {
        Instant started = Instant.now();
        int n = rebuildAll();
        stamp(started);
        return n;
    }

    private synchronized int rebuildAll() throws IOException {
        // a report's vectors are kept when the search model is the one that made them: a rebuild re-reads the files, and a report's text
        // that did not change is not embedded again (on a CPU a report's sections take a minute and a half)
        Map<String, Kept> kept = new HashMap<>();
        try (Directory dir = openDir(store.luceneDir())) {
            if (DirectoryReader.indexExists(dir) && !"none".equals(embedder.modelId()) && embedder.modelId().equals(indexedWith()) && Files.isDirectory(store.investigationsDir())) {
                Set<String> ids = new HashSet<>();
                try (var files = Files.list(store.investigationsDir())) { for (Path p : files.toList()) { String f = p.getFileName().toString(); if (f.endsWith(".md")) ids.add(f.substring(0, f.length() - 3)); } }
                kept = kept(dir, ids);
            }
        }
        try (Directory dir = openDir(store.luceneDir());
             IndexWriter w = openWriter(dir, analyzer)) {
            w.deleteAll();
            int n = 0;
            for (Finding f : store.scanFindings().findings()) {
                w.addDocument(toDoc(f));
                n++;
            }
            if (Files.isDirectory(store.investigationsDir())) {
                try (var files = Files.list(store.investigationsDir())) {
                    for (var p : files.toList()) {
                        if (!p.getFileName().toString().endsWith(".md")) continue;
                        try {
                            Investigation inv = Investigation.parse(Files.readString(p));
                            Kept k = kept.getOrDefault(inv.id(), Kept.NONE);
                            ReportSections.Cut cut = ReportSections.of(inv);
                            // by its question and sections; the vectors not kept are made by the pass, which the command that rebuilds runs
                            w.addDocuments(reportDocs(inv, cut, k, k.vectors().get(ReportSections.hash(cut.asked()))));
                            n++;
                        } catch (Exception ignored) {
                            // malformed files are the scan's problem list, not the index's
                        }
                    }
                }
            }
            if (Files.isDirectory(store.articlesDir())) {
                try (var files = Files.list(store.articlesDir())) {
                    for (var p : files.toList()) {
                        String name = p.getFileName().toString();
                        if (!name.startsWith("A-") || !name.endsWith(".md")) continue;
                        try {
                            String text = Files.readString(p);
                            String subject = name.substring(2, name.length() - 3);
                            String[] tp = articleParts(text, subject);
                            Document d = articleDoc(subject, tp[0], tp[1]);
                            addVector(d, tp[0] + "\n" + tp[1]);
                            w.addDocument(d);
                            n++;
                        } catch (Exception ignored) { }
                    }
                }
            }
            if (Files.isDirectory(store.rawDir())) {
                try (var files = Files.list(store.rawDir())) {
                    for (var p : files.toList()) {
                        if (!p.getFileName().toString().endsWith(".md")) continue;
                        if (Images.removedEntry(store, p)) continue;   // a removed picture's note, or a replacement not finished: never searched (2026-12-06)
                        try {
                            String[] r = RawCapture.read(p);
                            String coll = RawCapture.collectionOf(p);
                            for (Document d : rawDocs(p.getFileName().toString(), r[1], r[0], RawCapture.isUnreachable(r[2]) ? "" : r[2])) {
                                if (!coll.isBlank()) d.add(new StringField(F_COLLECTION, coll, Field.Store.YES));
                                w.addDocument(d);
                            }
                            n++;
                        } catch (Exception ignored) {
                            // an unreadable raw file is not the index's problem
                        }
                    }
                }
            }
            return n;
        }
    }

    /**
     * BM25 search. The query is ESCAPED before parsing — patron text is data, and a stray
     * {@code AND(} from a model must not become query syntax (untrusted-text rule).
     */
    public List<Hit> search(String query, int k) throws IOException {
        return search(query, k, null);
    }

    /**
     * HYBRID search: BM25 over the text field and, when an embedder is configured, KNN over the
     * HNSW vectors — fused by reciprocal rank fusion (RRF, k=60), so a hit that only one side
     * finds still ranks and a hit both find rises. Dense catches what shares no vocabulary
     * (a JA entry for an EN question; "politeness" for a keigo finding); sparse keeps exact
     * names and ids sharp. {@code subject} (nullable) restricts to entries carrying that subject.
     */
    public List<Hit> search(String query, int k, String subject) throws IOException {
        return search(query, k, subject, null);
    }

    /**
     * {@code kind} (nullable) restricts to one tier. The established-verdict needs FINDINGS: on the
     * live shelf an accepted finding ranked below two articles, an investigation and a raw
     * document for its own claim, and the verdict read "not_established" (2026-09-03).
     */
    public List<Hit> search(String query, int k, String subject, String kind) throws IOException {
        return search(query, k, subject, kind, false);
    }

    /**
     * The RELEVANCE-FLOORED search the desk answers from. RRF scores carry rank, not relevance: a
     * document matching one word of a six-word question is rank 1 for the sparse arm and scores
     * exactly like a perfect hit, so {@code library_ask} could never say holds_nothing on a
     * non-empty shelf (Wyrdsekai's conformance suite, 2026-09-03: "zebra crossings on the moon
     * in 1740" returned two entries). Strict = the sparse arm must match a minimum of the query's
     * terms ({@link #DESK_MSM}: half, capped at three — measured), a long text (a captured page, an
     * investigation, an article) carries {@link #DESK_COVER} of the question's rarity-weighted words
     * besides, and the dense arm clears the desk's cosine floor. Plain search keeps weak hits — scores
     * are comparable within one call.
     */
    public List<Hit> searchStrict(String query, int k, String subject, String kind) throws IOException {
        return search(query, k, subject, kind, true);
    }

    /** Search scoped to one collection (a person's corpus); {@code kind} and {@code collection} may be null. */
    public List<Hit> searchIn(String query, int k, String kind, String collection) throws IOException {
        return search(query, k, null, kind == null || kind.isBlank() ? null : Set.of(kind), false, collection);
    }

    /**
     * Search kept to the entries of these kinds (0.8.5): a saved page is two kinds in the index, the page ({@code raw}) and its parts
     * ({@code chunk}), and a search kept to pages takes both. {@code strict} is {@link #searchStrict}'s floor.
     */
    public List<Hit> searchKinds(String query, int k, String subject, Set<String> kinds, boolean strict) throws IOException {
        return search(query, k, subject, kinds == null || kinds.isEmpty() ? null : kinds, strict, null);
    }

    private List<Hit> search(String query, int k, String subject, String kind, boolean strict) throws IOException {
        return search(query, k, subject, kind == null || kind.isBlank() ? null : Set.of(kind), strict, null);
    }

    private List<Hit> search(String query, int k, String subject, Set<String> kinds, boolean strict, String collection) throws IOException {
        if (query == null || query.isBlank()) return List.of();
        HeldBack.Reader reading = reader();
        Set<String> held = reading.notGivenIds();
        List<Hit> found = searchOf(query, k, subject, kinds, strict, collection, held);
        if (held.isEmpty()) return found;
        List<Hit> out = new ArrayList<>();
        for (Hit h : found) if (!held.contains(h.id())) out.add(h);   // the report a search by its question's meaning adds, as every other
        if (reading.listening()) countLeftOut(query, k, subject, kinds, strict, collection, held);
        return out;
    }

    /**
     * The entries a search left out for its reader, counted as not given ({@link HeldBack.Reader#notGiven}): those of them the same words
     * find when nothing is left out, so a run is told what it was not given when it was looking for it, and not of every held entry. Only
     * for a reader that says it ({@link HeldBack.Reader#listening}): the search is made twice.
     */
    private void countLeftOut(String query, int k, String subject, Set<String> kinds, boolean strict, String collection, Set<String> held) {
        try {
            for (Hit h : searchOf(query, k, subject, kinds, strict, collection, Set.of())) if (held.contains(h.id())) reader().notGiven(h.id());
        } catch (IOException | RuntimeException ignored) { }
    }

    private List<Hit> searchOf(String query, int k, String subject, Set<String> kinds, boolean strict, String collection, Set<String> held) throws IOException {
        int want = Math.max(1, k);
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return List.of();
            try (Reading reading = reading(dir)) {
                DirectoryReader r = reading.reader();
                IndexSearcher searcher = new OneLibrary(r);
                Set<String> kindsIn = withReportEntries(kinds);
                Query filter = null;
                {
                    var fb = new BooleanQuery.Builder();
                    int clauses = 0;
                    if (subject != null && !subject.isBlank()) {
                        fb.add(new TermQuery(new Term(F_SUBJECT, subject)), BooleanClause.Occur.FILTER); clauses++;
                    }
                    if (kindsIn != null && kindsIn.size() == 1) {
                        fb.add(new TermQuery(new Term(F_KIND, kindsIn.iterator().next())), BooleanClause.Occur.FILTER); clauses++;
                    } else if (kindsIn != null && !kindsIn.isEmpty()) {   // any of them
                        var any = new BooleanQuery.Builder();
                        for (String one : kindsIn) any.add(new TermQuery(new Term(F_KIND, one)), BooleanClause.Occur.SHOULD);
                        fb.add(any.setMinimumNumberShouldMatch(1).build(), BooleanClause.Occur.FILTER); clauses++;
                    }
                    if (collection != null && !collection.isBlank()) {
                        fb.add(new TermQuery(new Term(F_COLLECTION, collection)), BooleanClause.Occur.FILTER); clauses++;
                    }
                    if (!held.isEmpty()) {   // what this search's reader is not given, and every section and part of it (HeldBack)
                        List<BytesRef> ids = new ArrayList<>(); for (String id : held) ids.add(new BytesRef(id));
                        fb.add(new TermInSetQuery(F_ID, ids), BooleanClause.Occur.MUST_NOT);
                        fb.add(new TermInSetQuery(F_PARENT, ids), BooleanClause.Occur.MUST_NOT);
                        if (clauses == 0) fb.add(new MatchAllDocsQuery(), BooleanClause.Occur.FILTER);
                        clauses++;
                    }
                    if (clauses > 0) filter = fb.build();
                }
                // the words searched (QueryBudget); the search by meaning reads the whole text
                ByWords by = byWords(query, strict, searcher, r, filter);
                String words = by.words();
                Query sparseQuery = by.query();
                if (sparseQuery == null) return List.of();
                Query asked = new QueryParser(F_TEXT, analyzer).parse(QueryParser.escape(words));   // every word, a phrase's too: what the desk's floor weighs
                StoredFields stored = searcher.storedFields();
                // each arm ranks a report once, by its best entry: a report's sections do not take the places of other entries (a saved page's
                // parts still do, as before); the fused score of a report adds its best entry of each arm, and its hit shows the best of them
                Map<String, Fused> fused = new LinkedHashMap<>();
                int pool = want * 3;
                ScoreDoc[] sparse = searcher.search(sparseQuery, pool * 5).scoreDocs;
                if (strict && DESK_COVER > 0) sparse = covered(searcher, r, asked, sparse);
                rankInto(fused, sparse, stored, pool);
                float[] qv = vectorOf(query);
                if (qv == null && embedder.starting()) byWordsWhileStarting = true;
                boolean unheld = qv != null && sparse.length == 0 && noneHeld(r, query);
                if (unheld) byMeaningAlone = true;   // said in the answer (0.8.5)
                else if (qv == null && !"none".equals(embedder.modelId())) byWordsNoAnswer = true;
                if (qv != null) {
                    // KNN always has k nearest neighbours — a query about harpsichords still gets
                    // the four "closest" keigo findings — so a dense hit counts only above a
                    // similarity floor, or the desk's "holds NOTHING" would never be true again.
                    // Lucene's COSINE score is (1 + cos) / 2. Calibrated 2026-09-02 on
                    // Qwen3-Embedding-0.6B: related queries 0.48-0.58 cosine, unrelated 0.29-0.47.
                    double minScore = (1.0 + minCosine(strict)) / 2.0;
                    List<ScoreDoc> dense = new ArrayList<>(List.of(searcher.search(new KnnFloatVectorQuery(F_VEC, qv, pool, filter), pool).scoreDocs));
                    if (kindsIn == null || kindsIn.contains(K_PART))   // the parts' vectors: a report's sections by meaning
                        dense.addAll(List.of(searcher.search(new KnnFloatVectorQuery(F_SVEC, qv, pool * 3, filter), pool * 3).scoreDocs));
                    dense.sort((a, b) -> Float.compare(b.score, a.score));
                    List<ScoreDoc> above = new ArrayList<>();
                    for (ScoreDoc sd : dense) if (sd.score >= minScore) above.add(sd);
                    // no word held in any form (0.8.5): a report whose question is about the search by meaning alone is a hit, though its cosine
                    // be under the plain search's floor, as the rule for this case measured it
                    if (unheld && (kindsIn == null || kindsIn.contains("investigation")) && (subject == null || subject.isBlank()) && (collection == null || collection.isBlank())) {
                        Set<Integer> have = new HashSet<>(); for (ScoreDoc sd : above) have.add(sd.doc);
                        for (QuestionStanding q : questionStandings(searcher, qv, ABOUT_FLOOR_UNHELD)) {
                            if (!aboutUnheld(q)) continue;
                            ScoreDoc[] d = searcher.search(new BooleanQuery.Builder().add(new TermQuery(new Term(F_ID, q.id())), BooleanClause.Occur.FILTER)
                                    .add(new TermQuery(new Term(F_KIND, "investigation")), BooleanClause.Occur.FILTER).build(), 1).scoreDocs;
                            if (d.length > 0 && have.add(d[0].doc)) above.add(new ScoreDoc(d[0].doc, (float) ((1.0 + q.cosine()) / 2.0)));
                        }
                        above.sort((a, b) -> Float.compare(b.score, a.score));
                    }
                    rankInto(fused, above.toArray(ScoreDoc[]::new), stored, pool);
                }
                // usage heat: what patrons were given lately ranks a little higher (cold entries unchanged)
                Map<String, Integer> heat = Heat.load(store);
                if (!heat.isEmpty()) {
                    for (Fused f : fused.values()) {
                        Document d = stored.document(f.best, RANKED);
                        String kind = d.get(F_KIND);
                        String hid = "chunk".equals(kind) || K_SECTION.equals(kind) || K_PART.equals(kind) ? d.get(F_PARENT) : d.get(F_ID);
                        f.score *= Heat.boost(heat, hid);
                    }
                }
                List<Fused> ranked = new ArrayList<>(fused.values());
                ranked.sort((a, b) -> Double.compare(b.score, a.score));
                // COLLAPSE chunks onto their parent: one hit per raw document, carrying the best
                // chunk as its snippet — the desk shows the passage that matched, not the head.
                // A report's entries are one hit already: its id, its title, the section that matched best and that section's passage.
                Map<String, Hit> byId = new LinkedHashMap<>();
                List<String> terms = Passages.terms(words);
                for (Fused f : ranked) {
                    Document d = stored.document(f.best, RANKED);
                    String kind = d.get(F_KIND);
                    boolean isChunk = "chunk".equals(kind), ofReport = K_SECTION.equals(kind) || K_PART.equals(kind);
                    String id = isChunk || ofReport ? d.get(F_PARENT) : d.get(F_ID);
                    if (byId.containsKey(id)) continue;
                    Hit h;
                    if (isChunk) h = new Hit(id, "raw", d.get(F_STATE), d.get(F_TITLE), (float) f.score, stored.document(f.best, Set.of(F_SNIPPET)).get(F_SNIPPET), "");
                    else if (ofReport || "investigation".equals(kind)) {
                        int secDoc = ofReport ? f.best : f.section;   // a hit on the question shows the section that matched best besides
                        Document sec = secDoc < 0 ? null : stored.document(secDoc, RANKED);
                        String heading = sec == null || sec.get(F_HEADING) == null ? "" : sec.get(F_HEADING);
                        // the passage is worked out for the hits a page shows; a hit further down keeps its section's heading alone
                        String passage = sec == null || byId.size() >= PASSAGES ? "" : passageOf(sectionText(id, sec.get(F_SECNO)), terms);
                        h = new Hit(id, "investigation", d.get(F_STATE), d.get(F_TITLE), (float) f.score, passage, sec == null ? "" : heading);
                    } else h = new Hit(id, kind, d.get(F_STATE), d.get(F_TITLE), (float) f.score, "", "");
                    byId.put(id, h);
                    if (byId.size() >= pool) break;
                }
                List<Hit> pooled = new ArrayList<>(byId.values());
                List<Hit> reranked = asWrittenFirst(searcher, r, words, rerank(query, pooled));
                return reranked.size() > want ? new ArrayList<>(reranked.subList(0, want)) : reranked;
            } catch (ParseException e) {
                return List.of(); // an unparseable (escaped!) query matches nothing, loudly nothing
            }
        }
    }

    /** The words a search asks by, and its query by words of them; a null query when the text holds no word. */
    private record ByWords(String words, Query query) { }

    /**
     * The words a search of {@code query} asks by (QueryBudget): the text as it was given, when its query fits in one query of Lucene's;
     * else as many of its most telling words as fit, without the ranking of words that stand near each other, which a few words picked
     * out of a long text do not do.
     */
    private ByWords byWords(String query, boolean strict, IndexSearcher searcher, IndexReader r, Query filter) throws IOException, ParseException {
        Query asGiven = QueryBudget.built(u -> sparse(query, true, strict, r, filter), null);
        List<String> units = units(query);
        if (units.isEmpty() || QueryBudget.fits(searcher, asGiven)) return new ByWords(query, asGiven);   // no word at all: no query, as before
        List<String> telling = QueryBudget.fitting(searcher, units, query, t -> heldCount(r, t), u -> sparse(QueryBudget.text(u), false, strict, r, filter));
        String words = QueryBudget.text(telling);
        return new ByWords(words, telling.isEmpty() ? null : sparse(words, false, strict, r, filter));
    }

    /** A test's look at a search by words of {@code query}: the clauses of its query as given, those of the query it asks, and the words it asks by. */
    record Budgeted(int asGiven, int asked, String words) { }

    Budgeted budgeted(String query, boolean strict) throws IOException, ParseException {
        try (Directory dir = openDir(store.luceneDir()); Reading reading = reading(dir)) {
            DirectoryReader r = reading.reader();
            IndexSearcher searcher = new OneLibrary(r);
            ByWords by = byWords(query, strict, searcher, r, null);
            return new Budgeted(QueryBudget.clauses(searcher, QueryBudget.built(u -> sparse(query, true, strict, r, null), null)), QueryBudget.clauses(searcher, by.query()), by.words());
        }
    }

    /**
     * The search's query by words of {@code words}, kept to {@code filter} when there is one; null when the words hold no word at all. A
     * report by its question and its sections (0.8.5): those words are searched in their own fields, and a report in this form is not
     * searched by the whole text it keeps for an older version; a report in an older form is, as before. A quoted phrase must be held as
     * a phrase, and with {@code nearRanked} words that stand near each other rank above the same words apart (0.8.5).
     */
    private Query sparse(String words, boolean nearRanked, boolean strict, IndexReader r, Query filter) throws IOException, ParseException {
        Asked typed = Asked.of(words);
        Query text = fieldQuery(F_TEXT, typed, strict, r, false), question = fieldQuery(F_QTEXT, typed, strict, r, false), sections = fieldQuery(F_STEXT, typed, strict, r, false);
        if (text == null) return null;
        Query text2 = fieldQuery(F_TEXT2, typed, strict, r, nearRanked), question2 = fieldQuery(F_QTEXT2, typed, strict, r, nearRanked), sections2 = fieldQuery(F_STEXT2, typed, strict, r, nearRanked),
                title2 = fieldQuery(F_TITLE2, typed, strict, r, nearRanked);
        Query asBefore = new BooleanQuery.Builder()
                .add(new BooleanQuery.Builder().add(text, BooleanClause.Occur.MUST).add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.MUST_NOT).build(), BooleanClause.Occur.SHOULD)
                .add(question, BooleanClause.Occur.SHOULD)
                .add(sections, BooleanClause.Occur.SHOULD)
                .setMinimumNumberShouldMatch(1).build();
        // the English fields (0.8.5): the same three, and an entry's title on its own, each scored by its own field and the scores added
        var englishB = new BooleanQuery.Builder()
                .add(new BooleanQuery.Builder().add(text2, BooleanClause.Occur.MUST).add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.MUST_NOT).build(), BooleanClause.Occur.SHOULD)
                .add(question2, BooleanClause.Occur.SHOULD)
                .add(sections2, BooleanClause.Occur.SHOULD);
        if (title2 != null) englishB.add(title2, BooleanClause.Occur.SHOULD);
        for (String lang : languagesIn(r)) {   // and each language's fields the library holds (0.8.5): an entry is in the English ones or in its language's, never both
            Query t = fieldQuery(wordField("text", lang), typed, strict, r, nearRanked), q = fieldQuery(wordField("qtext", lang), typed, strict, r, nearRanked),
                    sx = fieldQuery(wordField("stext", lang), typed, strict, r, nearRanked), ti = fieldQuery(wordField("title", lang), typed, strict, r, nearRanked);
            if (t != null) englishB.add(new BooleanQuery.Builder().add(t, BooleanClause.Occur.MUST).add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.MUST_NOT).build(), BooleanClause.Occur.SHOULD);
            if (q != null) englishB.add(q, BooleanClause.Occur.SHOULD);
            if (sx != null) englishB.add(sx, BooleanClause.Occur.SHOULD);
            if (ti != null) englishB.add(ti, BooleanClause.Occur.SHOULD);
        }
        Query english = englishB.setMinimumNumberShouldMatch(1).build();
        Query brought = wordsNow();
        // an entry brought to the English fields or its language's by them; one not yet brought over as before (asked only while there is one)
        boolean olderEntries = r.getDocCount(F_TEXT) > wordsNowCount(r);
        Query sparseQuery = !olderEntries ? english : new BooleanQuery.Builder()
                .add(new BooleanQuery.Builder().add(english, BooleanClause.Occur.MUST).add(brought, BooleanClause.Occur.FILTER).build(), BooleanClause.Occur.SHOULD)
                .add(new BooleanQuery.Builder().add(asBefore, BooleanClause.Occur.MUST).add(brought, BooleanClause.Occur.MUST_NOT).build(), BooleanClause.Occur.SHOULD)
                .setMinimumNumberShouldMatch(1).build();
        if (filter != null) {
            sparseQuery = new BooleanQuery.Builder()
                    .add(sparseQuery, BooleanClause.Occur.MUST)
                    .add(filter, BooleanClause.Occur.FILTER).build();
        }
        return sparseQuery;
    }

    /** How many entries hold a word, cut as the index cuts it: as written, else in its forms in the English fields or a language's; 0 when none does. */
    private static int heldCount(IndexReader r, String w) throws IOException {
        int n = r.docFreq(new Term(F_TEXT, w));
        if (n > 0) return n;
        for (String form : forms(w)) n = Math.max(n, r.docFreq(new Term(F_TEXT2, form)));
        for (String lang : languagesIn(r)) for (String form : forms(lang, w)) n = Math.max(n, r.docFreq(new Term(wordField("text", lang), form)));
        return n;
    }

    /**
     * A searcher that weighs a report's question and sections by the library's words (0.8.5): a word's rarity and a text's length are
     * read off the text every entry has, so a word common in the library is common in a section too. With each field's own counts a word
     * rare among the few sections and common among the pages scored as rare, and a section that held two words of four outranked the
     * pages that held all four.
     */
    private static final class OneLibrary extends IndexSearcher {
        private final IndexReader reader;
        OneLibrary(IndexReader r) { super(r); this.reader = r; }
        private static boolean reports(String field) { return F_STEXT.equals(field) || F_QTEXT.equals(field); }
        @Override public TermStatistics termStatistics(Term term, int docFreq, long totalTermFreq) throws IOException {
            if (reports(term.field())) {
                Term t = new Term(F_TEXT, term.bytes());
                int df = reader.docFreq(t); long ttf = reader.totalTermFreq(t);
                if (df > 0 && ttf >= df) return new TermStatistics(term.bytes(), df, ttf);
            }
            return super.termStatistics(term, docFreq, totalTermFreq);
        }
        @Override public CollectionStatistics collectionStatistics(String field) throws IOException {
            if (reports(field)) {
                CollectionStatistics text = super.collectionStatistics(F_TEXT);
                if (text != null) return new CollectionStatistics(field, text.maxDoc(), text.docCount(), text.sumTotalTermFreq(), text.sumDocFreq());
            }
            return super.collectionStatistics(field);
        }
    }

    /** The fields a ranking reads of each hit: never a section's or a part's text, which is read only for the passages shown. */
    private static final Set<String> RANKED = Set.of(F_ID, F_KIND, F_PARENT, F_SCLASS, F_STATE, F_TITLE, F_HEADING, F_FORM, F_SECNO);

    /** A report's section's text, read from the report's file: the index says which section matched, the file what it says. "" when it is gone. */
    String sectionText(String reportId, String number) {
        try {
            int n = Integer.parseInt(number == null ? "" : number);
            ReportSections.Cut cut = cuts.get(reportId);
            if (cut == null) {
                Investigation inv = store.investigation(reportId);
                if (inv == null) return "";
                cut = ReportSections.of(inv);
                if (cuts.size() < 64) cuts.put(reportId, cut);
            }
            for (ReportSections.Section s : cut.sections()) if (s.number() == n) return s.text();
        } catch (IOException | RuntimeException gone) { /* the file was removed or cannot be read: no passage */ }
        return "";
    }

    /** The reports this index object read for passages, by id: one request asks several searches of the same reports. */
    private final Map<String, ReportSections.Cut> cuts = new ConcurrentHashMap<>();

    /** How many hits of a search get their section's passage: what a page or a tool's answer shows of them. */
    static final int PASSAGES = 10;

    /** One entry, or one report, in the fused ranking: its score, its best document, and for a report the best of its sections' documents. */
    private static final class Fused {
        double score, bestShare = -1, sectionShare = -1;
        int best = -1, section = -1;
    }

    /**
     * One arm's hits into the fused ranking, by reciprocal rank (k=60) times the kind's weight (and a section's kind's): a report takes ONE
     * place in the arm, at its best entry; the others of its entries are passed over, so they do not push other entries out of the pool.
     */
    private static void rankInto(Map<String, Fused> fused, ScoreDoc[] hits, StoredFields stored, int pool) throws IOException {
        Set<String> rankedReports = new HashSet<>();
        int rank = 0;
        for (ScoreDoc sd : hits) {
            if (rank >= pool) break;
            Document d = stored.document(sd.doc, RANKED);
            String kind = d.get(F_KIND);
            boolean ofReport = K_SECTION.equals(kind) || K_PART.equals(kind);
            String key = ofReport ? "r:" + d.get(F_PARENT) : "investigation".equals(kind) ? "r:" + d.get(F_ID) : "d:" + sd.doc;
            if (key.startsWith("r:") && !rankedReports.add(key)) continue;
            rank++;
            double share = kindWeight(kind) * (ofReport ? sectionWeight(d.get(F_SCLASS)) : 1.0) / (60 + rank);
            Fused f = fused.computeIfAbsent(key, x -> new Fused());
            f.score += share;
            if (share > f.bestShare) { f.bestShare = share; f.best = sd.doc; }
            if (ofReport && share > f.sectionShare) { f.sectionShare = share; f.section = sd.doc; }
        }
    }

    /** A section's weight in the ranking, by its kind: the write-up's own 1, the prose and the evidence the run adds 0.92, the lists 0.85 (ReportSections.Kind). */
    private static double sectionWeight(String sclass) {
        return sclass == null || CARRY.equals(sclass) ? 1.0 : ReportSections.Kind.of(sclass).weight;
    }

    /** The kinds a search kept to reports takes: the reports' own entries, their sections' and their parts'. Null for every kind. */
    private static Set<String> withReportEntries(Set<String> kinds) {
        if (kinds == null || !kinds.contains("investigation")) return kinds;
        Set<String> out = new HashSet<>(kinds); out.add(K_SECTION); out.add(K_PART);
        return out;
    }

    /**
     * The hits that hold every telling word of the search as written (in the fields every version reads: no accent folded, no stem) before
     * the others, each part in the search's order (0.8.5): for a search for "Seiten" a page that says "Seiten" comes before one that says only
     * "Seite", however many times, in its title too. The telling words are those {@link #matching} asks for; with none held as written by any
     * hit, the order is the search's.
     */
    private List<Hit> asWrittenFirst(IndexSearcher searcher, IndexReader r, String query, List<Hit> hits) throws IOException {
        if (hits.size() < 2) return hits;
        List<String> words = new ArrayList<>();
        Set<String> particles = koreanParticlePairs(query);
        int n = Math.max(1, r.getDocCount(F_TEXT));
        for (String t : Passages.terms(query)) {
            if (words.contains(t) || HIRAGANA.matcher(t).find() || particles.contains(t)) continue;
            if (n < COMMON_FROM || r.docFreq(new Term(F_TEXT, t)) <= COMMON_SHARE * n) words.add(t);
        }
        if (words.isEmpty()) return hits;
        List<Hit> first = new ArrayList<>(), rest = new ArrayList<>();
        for (Hit h : hits) {
            Query entry = new BooleanQuery.Builder().add(new TermQuery(new Term(F_ID, h.id())), BooleanClause.Occur.SHOULD)
                    .add(new TermQuery(new Term(F_PARENT, h.id())), BooleanClause.Occur.SHOULD).setMinimumNumberShouldMatch(1).build();
            boolean all = true;
            for (String w : words) {
                Query asWritten = new BooleanQuery.Builder().add(new TermQuery(new Term(F_TEXT, w)), BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term(F_QTEXT, w)), BooleanClause.Occur.SHOULD).add(new TermQuery(new Term(F_STEXT, w)), BooleanClause.Occur.SHOULD)
                        .setMinimumNumberShouldMatch(1).build();
                if (searcher.count(new BooleanQuery.Builder().add(entry, BooleanClause.Occur.FILTER).add(asWritten, BooleanClause.Occur.FILTER).build()) == 0) { all = false; break; }
            }
            (all ? first : rest).add(h);
        }
        if (first.isEmpty() || rest.isEmpty()) return hits;
        first.addAll(rest);
        return first;
    }

    /**
     * Of the search's words ({@code asked}, cut as the index cuts them), those a text does not hold as written but holds in another form, each
     * with the word the text holds (0.8.5): "seiten" → "Seite" in a text that says "Seite". Read the English way, then each language's way with
     * fields of its own, the first that finds a form; the word as the text writes it. Empty when the text holds every word as written.
     */
    static Map<String, String> heldAs(List<String> asked, String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text == null || text.isBlank() || asked == null || asked.isEmpty()) return out;
        List<String> words = Passages.terms(text);
        Set<String> as = new HashSet<>(words);
        List<String> missing = new ArrayList<>();
        for (String w : asked) if (!as.contains(w) && !missing.contains(w)) missing.add(w);
        if (missing.isEmpty()) return out;
        Set<String> starts = new HashSet<>();   // a word's forms begin as it does (a stem cuts its end): only the text's words that begin alike are cut
        for (String w : missing) starts.add(start(w));
        List<String> near = new ArrayList<>();
        for (String t : new LinkedHashSet<>(words)) if (starts.contains(start(t))) near.add(t);
        if (near.isEmpty()) return out;
        List<String> chains = new ArrayList<>(); chains.add(""); chains.addAll(WordForms.LANGUAGES);   // the English way, then each language's: the first that finds a form
        for (String chain : chains) {
            Map<String, String> formToWord = new HashMap<>();
            for (String t : near) for (String f : forms(chain, t)) formToWord.putIfAbsent(f, t);
            for (String w : missing) {
                if (out.containsKey(w)) continue;
                for (String f : forms(chain, w)) { String t = formToWord.get(f); if (t != null && !t.equals(w)) { out.put(w, written(text, t)); break; } }
            }
        }
        return out;
    }

    /** A word's first two letters without their accents (ё as е): where its forms and the words that share them begin. */
    private static String start(String w) {
        char[] out = new char[8 * Math.min(2, w.length()) + 4];
        int n = ASCIIFoldingFilter.foldToASCII(w.substring(0, Math.min(2, w.length())).replace('ё', 'е').toCharArray(), 0, out, 0, Math.min(2, w.length()));
        return new String(out, 0, Math.min(n, 2)).toLowerCase(Locale.ROOT);
    }

    /** A word as a text writes it (its first place, its letters' case and accents), found by the word cut as the index cuts it. */
    private static String written(String text, String cut) {
        var m = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])" + Pattern.quote(cut) + "(?![\\p{L}\\p{N}])").matcher(text);
        return m.find() ? m.group() : cut;
    }

    /** The passage of a section's text that holds the words best; the section's opening when none does (a match by meaning alone). */
    static String passageOf(String text, List<String> terms) {
        if (text == null || text.isBlank()) return "";
        List<String> all = new ArrayList<>(terms);   // and a word the text holds only in another form, so the passage holds that form (0.8.5)
        for (String held : heldAs(terms, text).values()) for (String t : Passages.terms(held)) if (!all.contains(t)) all.add(t);
        terms = all;
        List<Passages.Passage> ps = Passages.bestOf(text, terms, 1);
        return ps.isEmpty() ? Passages.window(text.split("\\n\\s*\\n")[0], terms) : ps.get(0).text();
    }

    /**
     * A word in more than this share of the index's documents does not tell one entry from another: a match need not hold it (0.8.5).
     * Read off a library of 8 reports, 60 claims and 93 saved pages (1,950 documents, 2026-11-27): "can" 26 %, "also" 31 %, "new" 29 %,
     * "energy" 33 %, while every word of a subject asked about there was under 19 %.
     */
    static final double COMMON_SHARE = 0.25;

    /**
     * The fewest documents an index needs for {@link #COMMON_SHARE} to weigh a word: in a small library the subject's own words are in most
     * documents (a test library about telegraph cables: "telegraph" in 52 % of its 21, "cable" in 62 %), so below this every word is needed.
     */
    static volatile int COMMON_FROM = 1000;

    /** Hiragana: in Japanese the particles (の, は, を…) and the endings of words, which the index pairs with the characters beside them. */
    static final Pattern HIRAGANA = Pattern.compile("[\\u3040-\\u309f]");   // not a setting: only a test changes it (and puts it back), to take a small index as a large one

    /**
     * How an entry matched a search's words (0.8.5): {@code how} is {@code words} or {@code meaning}; {@code in} is {@code question} (a
     * report ABOUT the words: its question holds every telling word, or its question's vector is clearly near), {@code section} (a report
     * that MENTIONS them: one section holds every telling word with its report's question beside it, or one part's vector is clearly near;
     * {@code section} names it and {@code passage} is its passage), or {@code text} (any other entry, and a report in an older form).
     */
    public record Match(String how, String in, String section, Supplier<String> sectionText, List<String> terms) {
        Match(String how, String in) { this(how, in, "", null, List.of()); }
        public boolean about() { return "question".equals(in); }
        /** The passage of the section that holds the words best, read and worked out when it is shown: "" for a match that is no section's. */
        public String passage() { return sectionText == null ? "" : passageOf(sectionText.get(), terms); }
        /** Which of two matches says more: about before mentions before any other, and by words before by meaning. */
        int rank() { return ("question".equals(in) ? 4 : "section".equals(in) ? 2 : 0) + ("words".equals(how) ? 1 : 0); }
    }

    /**
     * The entries among {@code ids} whose text holds every telling word of {@code words} (0.8.5): every word, cut as the index cuts it,
     * except, in an index of {@link #COMMON_FROM} documents or more, one in more than {@link #COMMON_SHARE} of them, and a pair of
     * Japanese characters that holds hiragana ("日本の年金" needs 日本 and 年金, not 本の and の年); when every word is that common, all of them. A report that holds
     * "cable" does not hold "telegraph cable"; nor does a report that holds "telegraph" in one section and "cable" in another (a report
     * holds the words in its question, or in one section with its question beside it). What is held is read off the index, so it is the
     * same words the search found the entry by.
     */
    public Set<String> holdingEvery(String words, Collection<String> ids) throws IOException {
        return new HashSet<>(matching(words, ids, null, false).keySet());
    }

    /**
     * The entries among {@code ids} that search by meaning puts clearly near {@code words} (0.8.5): a cosine of at least the desk's floor,
     * {@link #matchCosine} (the desk's floor for a bare query; its own for an instructed one, and {@link #sectionCosine} for a report's part). Empty when
     * no embedder answers. {@code kinds} keeps the look to those kinds.
     */
    public Set<String> nearByMeaning(String words, Collection<String> ids, Set<String> kinds) throws IOException {
        Set<String> out = new HashSet<>();
        for (var e : matching(words, ids, kinds, true).entrySet()) if ("meaning".equals(e.getValue().how())) out.add(e.getKey());
        return out;
    }

    /**
     * How each of {@code ids} matches {@code words}, for those that do: by words ({@link #holdingEvery}'s rule), and with {@code byMeaning}
     * by meaning too ({@link #nearByMeaning}'s floor); where both say something, the one that says more ({@link Match#rank}).
     */
    public Map<String, Match> matching(String words, Collection<String> ids, Set<String> kinds, boolean byMeaning) throws IOException {
        return matching(words, ids, kinds, byMeaning, null);
    }

    /**
     * The same; {@code nearly}, when given, gets the entries among {@code ids} that do not match but hold all but one of three telling
     * words or more (0.8.5), by the same looks: the next tier after the matches, listed before the rest.
     */
    public Map<String, Match> matching(String words, Collection<String> ids, Set<String> kinds, boolean byMeaning, Set<String> nearly) throws IOException {
        Map<String, Match> out = new HashMap<>();
        List<String> terms = Passages.terms(words);
        if (ids.isEmpty() || words == null || words.isBlank()) return out;
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return out;
            try (Reading reading = reading(dir)) {
                DirectoryReader r = reading.reader();
                IndexSearcher searcher = new OneLibrary(r);
                StoredFields stored = searcher.storedFields();
                if (!terms.isEmpty()) {
                    // what must be held: each quoted phrase as a phrase (a unit written "…"), and each other word
                    List<String> all = units(words), telling = new ArrayList<>();
                    Set<String> particles = koreanParticlePairs(words);
                    int n = Math.max(1, r.getDocCount(F_TEXT));   // the entries that have words of their own: a report's sections are counted as their report
                    for (String t : all) {
                        if (t.startsWith("\"")) { telling.add(t); continue; }   // a phrase is always asked for
                        if (HIRAGANA.matcher(t).find()) continue;   // 本の, の年: a pair of characters holding a particle or a word's ending, as Japanese is cut
                        if (particles.contains(t)) continue;   // 금을 of 국민연금을: the pair a Korean particle makes with the word before it
                        if (n < COMMON_FROM || r.docFreq(new Term(F_TEXT, t)) <= COMMON_SHARE * n) telling.add(t);
                    }
                    if (telling.isEmpty()) telling = all;
                    if (telling.isEmpty()) return out;
                    List<BytesRef> idTerms = new ArrayList<>(); for (String id : ids) idTerms.add(new BytesRef(id));
                    Query mine = new TermInSetQuery(F_ID, idTerms), theirs = new TermInSetQuery(F_PARENT, idTerms);
                    // as many of them as one query of Lucene's takes, the most telling first (QueryBudget): the largest look below is one section
                    // that holds every one of them, all of them within one passage
                    telling = QueryBudget.fitting(searcher, telling, words, t -> heldCount(r, t), u -> inOneSection(theirs, u, u));
                    // three looks for all of them at once: a report's question; one section of a report, with its question beside it (the best
                    // section by the words' weight first); any other entry's text, a report in an older form among them
                    for (ScoreDoc sd : searcher.search(every(mine, F_QTEXT, telling), ids.size()).scoreDocs)
                        put(out, stored.document(sd.doc).get(F_ID), new Match("words", "question"));
                    // one section of a report with its question beside it, the words its question does not hold within one passage of it: the
                    // reports grouped by the words left to them, so that each group is one look
                    Map<String, Set<String>> asked = new HashMap<>();   // each report's telling words its question holds
                    if (telling.size() > 1) for (String t : telling)
                        for (ScoreDoc sd : searcher.search(every(mine, F_QTEXT, List.of(t)), ids.size()).scoreDocs)
                            asked.computeIfAbsent(stored.document(sd.doc, Set.of(F_ID)).get(F_ID), x -> new HashSet<>()).add(t);
                    Map<List<String>, List<BytesRef>> byLeft = new LinkedHashMap<>();
                    for (String id : ids) {
                        if (out.containsKey(id)) continue;   // its question holds them all
                        List<String> left = new ArrayList<>(telling); left.removeAll(asked.getOrDefault(id, Set.of()));
                        byLeft.computeIfAbsent(left, x -> new ArrayList<>()).add(new BytesRef(id));
                    }
                    for (var group : byLeft.entrySet()) {
                        List<String> left = group.getKey();
                        Query inOne = inOneSection(new TermInSetQuery(F_PARENT, group.getValue()), telling, left);
                        int sections = searcher.count(inOne);
                        if (sections > 0) for (ScoreDoc sd : searcher.search(inOne, sections).scoreDocs) {
                            Document sec = stored.document(sd.doc);
                            String parent = sec.get(F_PARENT);
                            if (out.containsKey(parent)) continue;   // its question, or a better section of it, came first
                            String no = sec.get(F_SECNO);
                            put(out, parent, new Match("words", "section", sec.get(F_HEADING) == null ? "" : sec.get(F_HEADING), () -> windowOf(sectionText(parent, no), left), terms));
                        }
                    }
                    Query text = new BooleanQuery.Builder().add(every(mine, F_TEXT, telling), BooleanClause.Occur.MUST)
                            .add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.MUST_NOT).build();
                    for (ScoreDoc sd : searcher.search(text, ids.size()).scoreDocs) put(out, stored.document(sd.doc).get(F_ID), new Match("words", "text"));
                    if (nearly != null && telling.size() >= 3) {   // all but one, by the same three looks
                        int need = telling.size() - 1;
                        for (ScoreDoc sd : searcher.search(atLeast(mine, F_QTEXT, telling, need), ids.size()).scoreDocs) nearly.add(stored.document(sd.doc, Set.of(F_ID)).get(F_ID));
                        for (var group : byLeft.entrySet()) {
                            List<String> left = group.getKey();
                            int some = left.size() - 1;   // the question holds the rest
                            if (some < 1) continue;
                            var b = new BooleanQuery.Builder().add(atLeast(new TermInSetQuery(F_PARENT, group.getValue()), F_STEXT, left, some), BooleanClause.Occur.MUST)
                                    .add(new TermQuery(new Term(F_KIND, K_SECTION)), BooleanClause.Occur.FILTER);
                            if (some > 1) b.add(within(F_STEXT, left, some, WINDOW), BooleanClause.Occur.FILTER);
                            Query q = b.build();
                            int found = searcher.count(q);
                            if (found > 0) for (ScoreDoc sd : searcher.search(q, found).scoreDocs) nearly.add(stored.document(sd.doc, Set.of(F_PARENT)).get(F_PARENT));
                        }
                        Query rest = new BooleanQuery.Builder().add(atLeast(mine, F_TEXT, telling, need), BooleanClause.Occur.MUST)
                                .add(new TermQuery(new Term(F_FORM, REPORT_FORM)), BooleanClause.Occur.MUST_NOT).build();
                        for (ScoreDoc sd : searcher.search(rest, ids.size()).scoreDocs) nearly.add(stored.document(sd.doc, Set.of(F_ID)).get(F_ID));
                        nearly.removeAll(out.keySet());
                        nearly.retainAll(ids instanceof Set<?> ? ids : new HashSet<>(ids));
                    }
                }
                if (!byMeaning) return out;
                float[] qv = vectorOf(words);
                if (qv == null) return out;
                Set<String> kindsIn = withReportEntries(kinds);
                Query filter = null;
                if (kindsIn != null && !kindsIn.isEmpty()) {
                    var any = new BooleanQuery.Builder();
                    for (String k : kindsIn) any.add(new TermQuery(new Term(F_KIND, k)), BooleanClause.Occur.SHOULD);
                    filter = any.setMinimumNumberShouldMatch(1).build();
                }
                double floor = (1.0 + matchCosine()) / 2.0;   // Lucene's COSINE score is (1 + cos) / 2
                double ofSection = (1.0 + sectionCosine()) / 2.0;
                int k = Math.max(50, ids.size() * 2);
                for (ScoreDoc sd : searcher.search(new KnnFloatVectorQuery(F_VEC, qv, k, filter), k).scoreDocs) {
                    if (sd.score < floor) continue;
                    Document d = stored.document(sd.doc, RANKED);
                    if ("investigation".equals(d.get(F_KIND)) && REPORT_FORM.equals(d.get(F_FORM))) continue;   // a report's question: by the rule below
                    String id = "chunk".equals(d.get(F_KIND)) ? d.get(F_PARENT) : d.get(F_ID);
                    if (!ids.contains(id)) continue;
                    put(out, id, new Match("meaning", "text"));
                }
                if (kindsIn == null || kindsIn.contains("investigation")) {   // ABOUT by meaning: where each question stands among the library's questions
                    int length = searchWords(words);
                    boolean unheld = noneHeld(r, words);   // no word held in any form: decided by meaning alone, by its own floor and margin (0.8.5)
                    if (unheld) byMeaningAlone = true;
                    double from = Math.min(ABOUT_FLOOR_UNHELD, Math.min(ABOUT_FLOOR_SHORT, Math.min(ABOUT_FLOOR_MID, ABOUT_FLOOR_LONG)));
                    for (QuestionStanding q : questionStandings(searcher, qv, from)) if (ids.contains(q.id()) && (unheld ? aboutUnheld(q) : about(q, length))) put(out, q.id(), new Match("meaning", "question"));
                }
                if (kindsIn == null || kindsIn.contains(K_PART)) {
                    int kp = Math.max(100, ids.size() * 10);
                    for (ScoreDoc sd : searcher.search(new KnnFloatVectorQuery(F_SVEC, qv, kp, filter), kp).scoreDocs) {
                        if (sd.score < ofSection) continue;
                        Document d = stored.document(sd.doc);
                        String id = d.get(F_PARENT);
                        if (!ids.contains(id)) continue;
                        String no = d.get(F_SECNO);
                        put(out, id, new Match("meaning", "section", d.get(F_HEADING) == null ? "" : d.get(F_HEADING), () -> sectionText(id, no), terms));
                    }
                }
            }
        }
        return out;
    }

    /** A search's words with each word no entry holds put in place of the nearest one some entry does ({@link #respell}); {@code instead} pairs asked and used. */
    public record Respelled(String query, List<String[]> instead, List<String[]> offered) {
        public Respelled(String query, List<String[]> instead) { this(query, instead, List.of()); }
    }

    /**
     * A search's words, a word that no entry of the library holds replaced by the nearest word that one does (0.8.5): one letter off for a
     * word of four to seven letters, two for a longer one (a letter left out, added, changed, or two swapped), the fewest first, then the
     * commonest. Only a word of four letters or more, all Latin, all Cyrillic or all Greek (the nearest word in the same script): a shorter one
     * is too near too many words. The rule was measured on words of Latin letters (a misspelt "bookbindng", "intermitent", "lighthose"), and
     * opened to Cyrillic and Greek by a rule written before its count (2026-11-27, a library of the program's Russian strings, half to choose):
     * 23 of 25 Russian misspellings were restored and 5 of 25 common words no string held were replaced (правда as правка; будем as будет), on
     * the other half 24 and 3. A word some entry holds is never replaced, however rare, nor a word a language keeps as written (its numbers,
     * its stop words: "семь" is not searched as "семья"). Beside words some entry holds, the nearest word is used only when an entry holds it together with them (one entry's own text or
     * question, or one section of a report): measured 2026-11-27 on two copied libraries' labelled searches, this kept every right entry and
     * took out "raising" as "rising", "hardcover" as "handover", "bowl" as "boil", "sailings" as "savings". With no other word some entry holds
     * (a word searched alone, or a search none of whose words is held, such as one in another language), the nearest word is only OFFERED
     * ({@link Respelled#offered}) and the search goes on as typed: measured 2026-11-27 on 113 such words, nothing told a misspelling from
     * another word, not even meaning (the search's vector and the corrected search's: "sourdogh" and "sourdough" 0.57, "agnostic" and
     * "diagnostic" 0.90; at the best threshold one misspelling in three was left and one other word in four used). The search goes by the
     * words used, and its answer says which word it used for which, and which it offers.
     */
    public Respelled respell(String query) throws IOException { return respell(query, false); }

    /**
     * The same for the desk ({@code half}): beside the question's other held words, the nearest word is used when an entry holds it with at
     * least half of them, as the desk's search itself asks at least half of a question's words.
     */
    public Respelled respell(String query, boolean half) throws IOException {
        List<String[]> instead = new ArrayList<>(), offered = new ArrayList<>();
        if (query == null || query.isBlank()) return new Respelled(query, instead);
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return new Respelled(query, instead);
            try (Reading reading = reading(dir)) {
                DirectoryReader r = reading.reader();
                IndexSearcher searcher = new IndexSearcher(r);
                List<String> words = new ArrayList<>();
                List<int[]> where = new ArrayList<>();
                try (TokenStream ts = analyzer.tokenStream(F_TEXT, query)) {
                    CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
                    OffsetAttribute off = ts.addAttribute(OffsetAttribute.class);
                    ts.reset();
                    while (ts.incrementToken()) { words.add(term.toString()); where.add(new int[]{off.startOffset(), off.endOffset()}); }
                    ts.end();
                }
                List<String> heldWords = new ArrayList<>();
                for (String w : words) if (held(r, w)) heldWords.add(w);
                StringBuilder out = new StringBuilder();
                int at = 0;
                for (int i = 0; i < words.size(); i++) {
                    String w = words.get(i);
                    if (!respellable(w) || heldWords.contains(w) || WordForms.keeps(w)) continue;   // a word a language keeps as written is a word of it (0.8.5)
                    String near = nearest(searcher, r, w);
                    if (near == null) continue;
                    // with no other word some entry holds, nothing says the nearest word is the one meant (2026-11-27: "medieval" was searched as
                    // "medical", "Burgen" as "burden", "masa madre" as "mass made"; their meaning tells them from a misspelling no better): it is
                    // offered, never used, and the search goes on with the words as typed
                    if (heldWords.isEmpty()) { offered.add(new String[]{query.substring(where.get(i)[0], where.get(i)[1]), near}); continue; }
                    // beside other words some entry holds, the nearest word is used only when an entry holds it together with them, as a search
                    // engine checks a corrected search against its index before it offers it: "raising", held by no entry, had been searched as
                    // "rising" in a search about rents, and brought entries about bread
                    // of a long text, its most telling held words, as many as one query of Lucene's takes beside the nearest word (QueryBudget)
                    List<String> beside = QueryBudget.fitting(searcher, heldWords, query, t -> heldCount(r, t), u -> together(near, u, half ? (u.size() + 1) / 2 : u.size()));
                    if (searcher.count(together(near, beside, half ? (beside.size() + 1) / 2 : beside.size())) == 0) continue;
                    out.append(query, at, where.get(i)[0]).append(near);
                    at = where.get(i)[1];
                    instead.add(new String[]{query.substring(where.get(i)[0], where.get(i)[1]), near});
                }
                out.append(query.substring(Math.min(at, query.length())));
                return new Respelled(instead.isEmpty() ? query : out.toString(), instead, offered);
            }
        }
    }

    /** A name of a search, the names the library holds that sound like it, and the entries that hold them ({@link #soundsLike}): given apart from the search's hits. */
    public record SoundsLike(String asked, List<String> names, List<Hit> entries) { }

    /** How many entries are given for the names that sound like one asked: a short list beside the hits. */
    static final int SOUNDS_ENTRIES = 5;

    /** How many texts holding a word are read to tell whether the library writes it as a name. */
    private static final int SOUNDS_TEXTS = 20;

    /**
     * The names that sound like the search's names (0.8.5, {@link NameSounds}): for each word typed as a name, the words the index holds
     * within two letters of it that are the same name written another way ("Elys" for "Ellis", "Mueller" for "Müller") and that the library
     * writes as names, the commonest first, at most {@link NameSounds#LISTED}, each as the library writes it; and the entries that hold them,
     * none of {@code shown} (the search's own hits) and none that holds the name as typed. Kept to {@code kinds} and to {@code subject}, as the
     * search's hits are, when given.
     */
    public List<SoundsLike> soundsLike(String query, Collection<String> shown, Set<String> kinds, String subject) throws IOException {
        List<String> names = NameSounds.names(query);
        if (names.isEmpty()) return List.of();
        Set<String> held = reader().notGivenIds();
        List<SoundsLike> out = new ArrayList<>();
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return out;
            try (Reading reading = reading(dir)) {
                DirectoryReader r = reading.reader();
                IndexSearcher searcher = new IndexSearcher(r);
                StoredFields stored = searcher.storedFields();
                List<NameSpellings.Language> spellings = NameSpellings.all();
                for (String name : names) {
                    String low = name.toLowerCase(Locale.ROOT);
                    Set<Term> near = new HashSet<>();
                    searcher.rewrite(new FuzzyQuery(new Term(F_TEXT, low), 2, 0, 50, true)).visit(QueryVisitor.termCollector(near));
                    Map<Term, Integer> freq = new HashMap<>();
                    Predicate<String> alikeName = NameSounds.alikeTo(name, spellings);
                    for (Term t : near) if (alikeName.test(t.text())) freq.put(t, r.docFreq(t));
                    List<Term> alike = new ArrayList<>(freq.keySet());
                    alike.sort(Comparator.comparing((Term t) -> -freq.get(t)).thenComparing(Term::text));   // the commonest first; a tie by spelling
                    List<Term> listed = new ArrayList<>();
                    List<String> spelt = new ArrayList<>();   // each as the library writes it: Stephenson, McDonald
                    for (Term t : alike) {
                        if (listed.size() >= NameSounds.LISTED) break;
                        String as = NameSounds.writtenAs(t.text(), textsHolding(searcher, t.text(), SOUNDS_TEXTS));
                        if (as != null) { listed.add(t); spelt.add(as); }
                    }
                    if (listed.isEmpty()) continue;
                    var any = new BooleanQuery.Builder();
                    for (Term t : listed) any.add(new TermQuery(t), BooleanClause.Occur.SHOULD);
                    var qb = new BooleanQuery.Builder().add(any.setMinimumNumberShouldMatch(1).build(), BooleanClause.Occur.MUST)
                            .add(new TermQuery(new Term(F_TEXT, low)), BooleanClause.Occur.MUST_NOT);
                    if (subject != null && !subject.isBlank()) qb.add(new TermQuery(new Term(F_SUBJECT, subject)), BooleanClause.Occur.FILTER);
                    Query q = qb.build();
                    Map<String, Hit> found = new LinkedHashMap<>();
                    for (ScoreDoc sd : searcher.search(q, 50).scoreDocs) {
                        Document d = stored.document(sd.doc, RANKED);
                        String kind = d.get(F_KIND);
                        boolean part = "chunk".equals(kind) || K_SECTION.equals(kind) || K_PART.equals(kind);
                        String id = part ? d.get(F_PARENT) : d.get(F_ID), shownKind = "chunk".equals(kind) ? "raw" : part ? "investigation" : kind;
                        if (id == null || shown.contains(id) || found.containsKey(id) || held.contains(id)) continue;   // a name only a held entry holds is not offered
                        if (kinds != null && !kinds.isEmpty() && !kinds.contains(shownKind)) continue;
                        found.put(id, new Hit(id, shownKind, d.get(F_STATE), d.get(F_TITLE), sd.score));
                        if (found.size() >= SOUNDS_ENTRIES) break;
                    }
                    if (found.isEmpty()) continue;
                    out.add(new SoundsLike(name, spelt, new ArrayList<>(found.values())));
                }
            }
        }
        return out;
    }

    /**
     * The texts of up to {@code most} entries that hold {@code word} as the index cuts it: a saved page's part as stored, a section of a
     * report from its file, a claim's title and text: what tells whether the library writes the word as a name ({@link NameSounds#writtenAsName}).
     */
    private List<String> textsHolding(IndexSearcher searcher, String word, int most) throws IOException {
        List<String> out = new ArrayList<>();
        Query q = new BooleanQuery.Builder().add(new TermQuery(new Term(F_TEXT, word)), BooleanClause.Occur.SHOULD).add(new TermQuery(new Term(F_STEXT, word)), BooleanClause.Occur.SHOULD)
                .setMinimumNumberShouldMatch(1).build();
        StoredFields stored = searcher.storedFields();
        for (ScoreDoc sd : searcher.search(q, most * 2).scoreDocs) {
            Document d = stored.document(sd.doc, Set.of(F_ID, F_KIND, F_PARENT, F_SECNO, F_SNIPPET));
            String kind = d.get(F_KIND);
            try {
                if ("chunk".equals(kind) && d.get(F_SNIPPET) != null) out.add(d.get(F_SNIPPET));
                else if (K_SECTION.equals(kind)) out.add(sectionText(d.get(F_PARENT), d.get(F_SECNO)));
                else if ("finding".equals(kind)) { Finding f = store.finding(d.get(F_ID)); if (f != null) out.add(f.title() + "\n" + f.body()); }
            } catch (IOException | RuntimeException unreadable) { /* not counted */ }
            if (out.size() >= most) break;
        }
        return out;
    }

    /** {@code word} and at least {@code need} of {@code others}, each in any of its forms, in one entry: its own text or question, or one section of a report. */
    private Query together(String word, List<String> others, int need) {
        var b = new BooleanQuery.Builder().add(anywhere(word), BooleanClause.Occur.FILTER);
        if (need <= 0 || others.isEmpty()) return b.build();
        var rest = new BooleanQuery.Builder();
        for (String w : others) rest.add(anywhere(w), BooleanClause.Occur.SHOULD);
        return b.add(rest.setMinimumNumberShouldMatch(Math.min(need, others.size())).build(), BooleanClause.Occur.FILTER).build();
    }

    /** One word in any of its forms in an entry's own text, a report's question, or a section. */
    private Query anywhere(String w) {
        return new BooleanQuery.Builder().add(unit(F_TEXT, w), BooleanClause.Occur.SHOULD).add(unit(F_QTEXT, w), BooleanClause.Occur.SHOULD)
                .add(unit(F_STEXT, w), BooleanClause.Occur.SHOULD).setMinimumNumberShouldMatch(1).build();
    }

    /** Whether a word may be replaced: four letters or more, every one of them a letter of one script, Latin, Cyrillic (0.8.5) or Greek (0.8.5). */
    static boolean respellable(String w) {
        if (w.codePointCount(0, w.length()) < 4) return false;
        Character.UnicodeScript script = scriptOf(w);
        return script == Character.UnicodeScript.LATIN || script == Character.UnicodeScript.CYRILLIC || script == Character.UnicodeScript.GREEK;
    }

    /** The one script every letter of a word is written in; null when it has a sign that is no letter, or letters of two scripts. */
    static Character.UnicodeScript scriptOf(String w) {
        Character.UnicodeScript one = null;
        for (int i = 0; i < w.length(); ) {
            int c = w.codePointAt(i); i += Character.charCount(c);
            if (!Character.isLetter(c)) return null;
            Character.UnicodeScript s = Character.UnicodeScript.of(c);
            if (one == null) one = s; else if (one != s) return null;
        }
        return one;
    }

    private static boolean held(IndexReader r, String w) throws IOException {
        for (String f : new String[]{F_TEXT, F_QTEXT, F_STEXT}) if (r.docFreq(new Term(f, w)) > 0) return true;
        for (String form : forms(w)) for (String f : new String[]{F_TEXT2, F_QTEXT2, F_STEXT2}) if (r.docFreq(new Term(f, form)) > 0) return true;   // a form of it: its stem, its letters without accents
        for (String lang : languagesIn(r))   // in a language's own fields (0.8.5)
            for (String form : forms(lang, w)) for (String base : new String[]{"text", "qtext", "stext"}) if (r.docFreq(new Term(wordField(base, lang), form)) > 0) return true;
        return false;
    }

    /** The word some entry holds that is nearest {@code w}: within one edit at four to seven letters, two at eight or more; null when none. */
    private static String nearest(IndexSearcher searcher, IndexReader r, String w) throws IOException {
        int edits = w.codePointCount(0, w.length()) >= 8 ? 2 : 1;
        Set<Term> near = new HashSet<>();
        searcher.rewrite(new FuzzyQuery(new Term(F_TEXT, w), edits, 0, 50, true)).visit(QueryVisitor.termCollector(near));
        String best = null; int bestEdits = Integer.MAX_VALUE, bestFreq = -1;
        for (Term t : near) {
            String c = t.text();
            if (!respellable(c) || scriptOf(c) != scriptOf(w)) continue;
            int d = edits(w, c), f = r.docFreq(t);
            if (d > edits) continue;
            if (d < bestEdits || d == bestEdits && (f > bestFreq || f == bestFreq && c.compareTo(best) < 0)) { best = c; bestEdits = d; bestFreq = f; }
        }
        return best;
    }

    /** Edits between two words: a letter left out, added or changed, or two side by side swapped, each one. */
    static int edits(String a, String b) {
        int[] x = a.codePoints().toArray(), y = b.codePoints().toArray();
        int[][] d = new int[x.length + 1][y.length + 1];
        for (int i = 0; i <= x.length; i++) d[i][0] = i;
        for (int j = 0; j <= y.length; j++) d[0][j] = j;
        for (int i = 1; i <= x.length; i++) for (int j = 1; j <= y.length; j++) {
            d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + (x[i - 1] == y[j - 1] ? 0 : 1));
            if (i > 1 && j > 1 && x[i - 1] == y[j - 2] && x[i - 2] == y[j - 1]) d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
        }
        return d[x.length][y.length];
    }

    /** A search kept to some kinds and how each of its hits matches its words: {@link #found}. */
    public record Found(List<Hit> hits, Map<String, Match> matches, Set<String> allButOne) { }

    /**
     * The first {@code want} hits of a search kept to {@code kinds}, and how each of them matches {@code words}, by words and by meaning
     * ({@link #matching}) (0.8.5). The one call a search kept to a kind and the list of reports both make, so that the two cannot
     * disagree on which report is about the words, which mentions them, where, and which holds only some of them: the list went by words
     * alone and called partial a report the search found by meaning on its question. Asks the search model for one vector, once.
     */
    public Found found(String words, int want, String subject, Set<String> kinds) throws IOException {
        List<Hit> hits = searchKinds(words, want, subject, kinds, false);
        List<String> ids = new ArrayList<>(); for (Hit h : hits) ids.add(h.id());
        Set<String> nearly = new HashSet<>();
        Map<String, Match> matches = matching(words, ids, kinds, true, nearly);
        return new Found(hits, matches, nearly);
    }

    /** Keeps the match that says more. */
    private static void put(Map<String, Match> out, String id, Match m) {
        Match had = out.get(id);
        if (had == null || m.rank() > had.rank()) out.put(id, m);
    }

    /** {@code scope} and every one of {@code terms} in {@code field}: a word in any of its forms, a phrase (written "…") as a phrase. */
    private Query every(Query scope, String field, List<String> terms) {
        var b = new BooleanQuery.Builder().add(scope, BooleanClause.Occur.FILTER);
        for (String t : terms) b.add(unit(field, t), BooleanClause.Occur.MUST);
        return b.build();
    }

    /** {@code scope} and at least {@code need} of {@code terms} in {@code field}, as {@link #every} takes each of them. */
    private Query atLeast(Query scope, String field, List<String> terms, int need) {
        var any = new BooleanQuery.Builder();
        for (String t : terms) any.add(unit(field, t), BooleanClause.Occur.SHOULD);
        return new BooleanQuery.Builder().add(scope, BooleanClause.Occur.FILTER).add(any.setMinimumNumberShouldMatch(need).build(), BooleanClause.Occur.MUST).build();
    }

    /** A section of a report among {@code parents} that holds every one of {@code telling}, and the words of {@code left} within one passage of each other. */
    private Query inOneSection(Query parents, List<String> telling, List<String> left) {
        var b = new BooleanQuery.Builder().add(every(parents, F_STEXT, telling), BooleanClause.Occur.MUST)
                .add(new TermQuery(new Term(F_KIND, K_SECTION)), BooleanClause.Occur.FILTER);
        if (left.size() > 1) b.add(within(F_STEXT, left, WINDOW), BooleanClause.Occur.FILTER);
        return b.build();
    }

    /** One word in any of its forms, or one phrase as a phrase, in {@code field}. */
    private Query unit(String field, String t) {
        var any = new BooleanQuery.Builder();   // in the field every version reads, or (0.8.5) in the one beside it cut the English way, or its language's
        List<String> fields = new ArrayList<>(List.of(field, field + "2")), langs = new ArrayList<>(List.of("", ""));
        for (String lang : present()) { fields.add(wordField(field, lang)); langs.add(lang); }
        for (int i = 0; i < fields.size(); i++) {
            String f = fields.get(i);
            if (t.startsWith("\"")) {
                try { any.add(new QueryParser(f, analyzer).parse("\"" + QueryParser.escape(t.substring(1, t.length() - 1)) + "\""), BooleanClause.Occur.SHOULD); }
                catch (ParseException e) { /* an unreadable phrase matches nothing */ }
                continue;
            }
            for (String form : forms(langs.get(i), t)) any.add(new TermQuery(new Term(f, form)), BooleanClause.Occur.SHOULD);
        }
        return any.setMinimumNumberShouldMatch(1).build();
    }

    /** The words of a phrase unit ("…"), cut as the index cuts them; a word unit is its own word. */
    static List<String> wordsOf(String t) { return t.startsWith("\"") ? Passages.terms(t.substring(1, t.length() - 1)) : List.of(t); }

    /** What a text asks to be held, in its order: each quoted phrase of two words or more as a phrase (a unit written "…"), and each other word, cut as the index cuts it. */
    static List<String> units(String words) {
        Asked typed = Asked.of(words);
        List<String> all = new ArrayList<>();
        for (String ph : typed.phrases()) { List<String> pt = Passages.terms(ph); if (pt.size() > 1) all.add("\"" + ph + "\""); else for (String t : pt) if (!all.contains(t)) all.add(t); }
        for (String t : Passages.terms(typed.loose())) if (!all.contains(t)) all.add(t);
        return all;
    }

    /**
     * The last pair of each Korean word of three syllables or more whose last syllable is a particle (은 는 이 가 을 를 에 의 로 와 과 도 만):
     * "국민연금을" is cut into 국민, 민연, 연금, 금을, and a text that says "국민연금은" holds the first three. As the hiragana pairs are for
     * Japanese, these pairs are not asked for (0.8.5).
     */
    static Set<String> koreanParticlePairs(String words) {
        Set<String> out = new HashSet<>();
        var m = HANGUL_WORD.matcher(words == null ? "" : words);
        while (m.find()) {
            String w = m.group();
            if (w.length() >= 3 && KOREAN_PARTICLES.indexOf(w.charAt(w.length() - 1)) >= 0) out.add(w.substring(w.length() - 2));
        }
        return out;
    }

    private static final Pattern HANGUL_WORD = Pattern.compile("[\\uac00-\\ud7af]+");
    private static final String KOREAN_PARTICLES = "은는이가을를에의로와과도만";

    /**
     * A search as a person typed it (0.8.5): the phrases in quotes ("tip-over switch", “heat pump”, „Wärme“, «maison», 「国民年金」) and the
     * other words. Nothing else a person types is an operator: a quote left open is no phrase, and every other sign is a word's or nothing.
     */
    record Asked(List<String> phrases, String loose) {
        private static final String OPEN = "\"“„«「", CLOSE = "\"”“»」";

        static Asked of(String query) {
            List<String> phrases = new ArrayList<>();
            StringBuilder loose = new StringBuilder();
            String q = query == null ? "" : query;
            int i = 0;
            while (i < q.length()) {
                char c = q.charAt(i);
                int kind = OPEN.indexOf(c);
                int end = -1;
                if (kind >= 0) for (int j = i + 1; j < q.length() && end < 0; j++) if (closes(OPEN.charAt(kind), q.charAt(j))) end = j;
                if (end > i + 1 && !q.substring(i + 1, end).isBlank()) { phrases.add(q.substring(i + 1, end).strip()); loose.append(' '); i = end + 1; continue; }
                loose.append(kind >= 0 ? ' ' : c);
                i++;
            }
            return new Asked(phrases, loose.toString().strip());
        }

        private static boolean closes(char open, char c) {
            return switch (open) { case '"' -> c == '"'; case '“' -> c == '”' || c == '"'; case '„' -> c == '“' || c == '”'; case '«' -> c == '»'; default -> c == '」'; };
        }
    }

    /**
     * A search's query on one field: its phrases each required as a phrase, its other words any of them (at least half for the desk), and,
     * for two words or more, the words standing within five places of each other ranked up. Null when the search holds no word at all.
     */
    private Query fieldQuery(String field, Asked typed, boolean strict, IndexReader r) throws IOException, ParseException { return fieldQuery(field, typed, strict, r, true); }

    /** The same; {@code nearRanked} false leaves out the ranking of words that stand near each other (the fields of entries not yet brought over). */
    private Query fieldQuery(String field, Asked typed, boolean strict, IndexReader r, boolean nearRanked) throws IOException, ParseException {
        QueryParser parser = new QueryParser(field, analyzer);
        List<String> looseTerms = Passages.terms(typed.loose());
        Query loose = looseTerms.isEmpty() ? null : parser.parse(QueryParser.escape(typed.loose()));
        if (loose != null && strict) loose = atLeastHalf(loose, r);
        List<Query> phrases = new ArrayList<>();
        for (String ph : typed.phrases()) if (!Passages.terms(ph).isEmpty()) phrases.add(parser.parse("\"" + QueryParser.escape(ph) + "\""));
        Query near = nearRanked && looseTerms.size() > 1 ? parser.parse("\"" + QueryParser.escape(typed.loose()) + "\"~" + NEAR) : null;
        if (phrases.isEmpty() && near == null) return loose;
        var b = new BooleanQuery.Builder();
        for (Query ph : phrases) b.add(ph, BooleanClause.Occur.MUST);
        if (loose != null) b.add(loose, phrases.isEmpty() ? BooleanClause.Occur.MUST : BooleanClause.Occur.SHOULD);
        if (near != null) b.add(near, BooleanClause.Occur.SHOULD);
        return b.build();
    }

    /** How far apart, in places, words may stand to rank as near each other (0.8.5): chosen on the labelled searches (a sloppy phrase of 5). */
    static final int NEAR = 5;

    /**
     * The most positions apart the words of a search may stand in one section of a report for the report to mention them (0.8.5), the
     * words its question holds left out: about a passage a person reads as one. A position is a word (a word left out of the index, such as
     * "the", counts; a pair of Chinese or Japanese characters counts one). A long section that holds the words hundreds of words apart, in
     * a timeline or a dossier, is not about them: a question about a cable across the Atlantic breaking down brought a novelist's dossier
     * that held the three words in one section of several thousand words (2026-11-27). Chosen among 100, 200 and 400 on half of 58 labelled
     * searches of two words or more over two copies of real libraries (6 and 23 reports), by a rule written before the count: all three
     * took the same two wrong matches away and lost no right one, and on a tie the larger was to be taken; on the other half all three lost
     * one right match (a report whose five words stood 800 words apart) and took no wrong one away. Not a setting: only a test changes it.
     */
    static volatile int WINDOW = 400;

    /** Every one of {@code terms} (a word in any of its forms, a phrase as a phrase) within {@code width} positions of each other in {@code field}. */
    private static Query within(String field, List<String> terms, int width) { return within(field, terms, terms.size(), width); }

    /** At least {@code need} of {@code terms} within {@code width} positions of each other in {@code field}. */
    private static Query within(String field, List<String> terms, int need, int width) {
        IntervalsSource near = near(terms, need, width, "");
        var b = new BooleanQuery.Builder().add(new IntervalQuery(field, near), BooleanClause.Occur.SHOULD)   // the field every version reads, and the English one
                .add(new IntervalQuery(field + "2", near), BooleanClause.Occur.SHOULD);
        for (String lang : present()) b.add(new IntervalQuery(wordField(field, lang), near(terms, need, width, lang)), BooleanClause.Occur.SHOULD);   // and each language's the index holds, with its forms (0.8.5)
        return b.setMinimumNumberShouldMatch(1).build();
    }

    /** At least {@code need} of {@code terms}, each in any of its forms in the fields of {@code lang}, within {@code width} positions. */
    private static IntervalsSource near(List<String> terms, int need, int width, String lang) {
        List<IntervalsSource> each = new ArrayList<>();
        for (String t : terms) {
            List<IntervalsSource> words = new ArrayList<>();
            for (String w : wordsOf(t)) {
                List<IntervalsSource> fs = new ArrayList<>();
                for (String f : forms(lang, w)) fs.add(Intervals.term(f));
                words.add(fs.size() == 1 ? fs.get(0) : Intervals.or(fs.toArray(new IntervalsSource[0])));
            }
            each.add(words.size() == 1 ? words.get(0) : Intervals.maxwidth(words.size() + 2, Intervals.ordered(words.toArray(new IntervalsSource[0]))));   // a phrase: its words in order, a left-out word between them allowed
        }
        IntervalsSource[] all = each.toArray(new IntervalsSource[0]);
        return Intervals.maxwidth(width, need >= all.length ? Intervals.unordered(all) : Intervals.atLeast(need, all));
    }

    /**
     * The part of a section's text that holds {@code terms} closest together, from the start of the paragraph its first word is in to the end
     * of the paragraph its last word is in: where the passage shown is taken from. The whole text when the words are not all in it (one of
     * them in the heading), or when one word or none is asked for.
     */
    String windowOf(String text, List<String> units) {
        List<String> terms = new ArrayList<>();
        for (String u : units) for (String w : wordsOf(u)) if (!terms.contains(w)) terms.add(w);
        if (text == null || text.isBlank() || terms.size() < 2) return text == null ? "" : text;
        Map<String, String> formOf = new HashMap<>();   // a word's form, cut as the index cuts it, to the word
        for (String t : terms) for (String f : forms(t)) formOf.put(f, t);
        List<int[]> seen = new ArrayList<>();   // {position, the word's number, start offset, end offset}
        try (TokenStream ts = analyzer.tokenStream(F_STEXT, text)) {
            CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
            PositionIncrementAttribute inc = ts.addAttribute(PositionIncrementAttribute.class);
            OffsetAttribute off = ts.addAttribute(OffsetAttribute.class);
            ts.reset();
            int pos = -1;
            while (ts.incrementToken()) {
                pos += inc.getPositionIncrement();
                String t = formOf.get(term.toString());
                if (t != null) seen.add(new int[]{pos, terms.indexOf(t), off.startOffset(), off.endOffset()});
            }
            ts.end();
        } catch (IOException impossible) { return text; }
        int[] count = new int[terms.size()];
        int have = 0, from = 0, bestFrom = -1, bestTo = -1, bestWidth = Integer.MAX_VALUE;
        for (int to = 0; to < seen.size(); to++) {   // the narrowest stretch that holds every word
            if (count[seen.get(to)[1]]++ == 0) have++;
            while (have == terms.size()) {
                int width = seen.get(to)[0] - seen.get(from)[0];
                if (width < bestWidth) { bestWidth = width; bestFrom = from; bestTo = to; }
                if (--count[seen.get(from)[1]] == 0) have--;
                from++;
            }
        }
        if (bestFrom < 0) return text;
        int first = seen.get(bestFrom)[2], last = seen.get(bestTo)[3], start = 0, end = text.length();
        for (var m = PARAGRAPH_BREAK.matcher(text); m.find(); ) {   // the paragraphs the stretch begins and ends in
            if (m.end() <= first) start = m.end();
            else if (m.start() >= last) { end = m.start(); break; }
        }
        return text.substring(start, end).strip();
    }

    private static final Pattern PARAGRAPH_BREAK = Pattern.compile("\\n\\s*\\n");

    /** The last query this index embedded, and its vector (null when the embedder gave none): a search kept to several kinds in turn asks once. */
    private String embeddedQuery;
    private float[] embeddedVector;

    private float[] vectorOf(String query) {
        if (query.equals(embeddedQuery)) return embeddedVector;
        lastQueryMs = System.currentTimeMillis();   // a pass of the vectors that yields waits while a person searches
        float[] v = embedder.embedQuery(query);
        embeddedQuery = query; embeddedVector = v;
        return v;
    }

    /**
     * The cross-encoder pass over the fused pool. Text per candidate: a finding's title + body,
     * an investigation's title + head, a raw hit's matching chunk. A scorer that is absent or
     * down leaves the fused order untouched.
     */
    private List<Hit> rerank(String query, List<Hit> pool) {
        if (pool.size() < 2 || "none".equals(reranker.modelId())) return pool;
        List<String> texts = new ArrayList<>();
        for (Hit h : pool) {
            String t = h.title();
            try {
                if ("finding".equals(h.kind())) { Finding f = store.finding(h.id()); if (f != null) t = f.title() + "\n" + f.body(); }
                else if ("investigation".equals(h.kind()) && !h.snippet().isBlank()) t = h.title() + "\n" + h.section() + "\n" + h.snippet();   // the section that matched (0.8.5)
                else if ("investigation".equals(h.kind())) { Investigation inv = store.investigation(h.id()); if (inv != null) t = inv.title() + "\n" + inv.body(); }
                else if (!h.snippet().isBlank()) t = h.title() + "\n" + h.snippet();
            } catch (Exception ignored) { }
            texts.add(t);
        }
        List<Double> scores = reranker.score(query, texts);
        if (scores == null || scores.size() != pool.size()) return pool;
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < pool.size(); i++) order.add(i);
        order.sort((a, b) -> Double.compare(scores.get(b), scores.get(a)));
        List<Hit> out = new ArrayList<>();
        for (int i : order) { Hit h = pool.get(i); out.add(new Hit(h.id(), h.kind(), h.state(), h.title(), scores.get(i).floatValue(), h.snippet())); }
        return out;
    }

    /** Entries carrying a subject, by count — the facet. */
    public Map<String, Integer> subjectCounts() throws IOException {
        Map<String, Integer> counts = new TreeMap<>();
        try (Directory dir = openDir(store.luceneDir())) {
            if (!DirectoryReader.indexExists(dir)) return counts;
            try (DirectoryReader r = DirectoryReader.open(dir)) {
                var terms = MultiTerms.getTerms(r, F_SUBJECT);
                if (terms == null) return counts;
                var it = terms.iterator();
                while (it.next() != null) counts.put(it.term().utf8ToString(), it.docFreq());
            }
        }
        Set<String> held = reader().notGivenIds();   // a claim its reader is not given is not counted under its subjects (HeldBack)
        if (!held.isEmpty()) for (Finding f : store.scanFindings().findings()) if (held.contains(f.id())) for (String sub : f.subjects()) counts.computeIfPresent(sub, (k, n) -> n > 1 ? n - 1 : null);
        return counts;
    }

    private Document toDoc(Finding f) {
        Document d = findingDoc(f);
        addVector(d, f.title() + "\n" + f.body());
        return d;
    }

    /** A summary's entry without its vector. */
    private static Document articleDoc(String subject, String title, String prose) {
        Document d = new Document();
        d.add(new StringField(F_ID, "A-" + subject, Field.Store.YES));
        d.add(new StringField(F_KIND, "article", Field.Store.YES));
        d.add(new StringField(F_STATE, "generated", Field.Store.YES));
        d.add(new StringField(F_TITLE, title, Field.Store.YES));
        d.add(new StringField(F_SUBJECT, subject, Field.Store.YES));
        String lang = languageOf(title + "\n" + prose);
        words(d, F_TEXT, subject + "\n" + title + "\n" + prose, lang);
        title(d, title, lang);
        return d;
    }

    /** A summary's file as its title and its prose. */
    static String[] articleParts(String text, String subject) {
        var tm = Pattern.compile("(?m)^title: (.*)$").matcher(text);
        String title = tm.find() ? tm.group(1).strip() : subject;
        int body = text.indexOf("\n---\n", 4);
        return new String[]{title, body < 0 ? text : text.substring(body + 5)};
    }

    /** A claim's entry without its vector. */
    private static Document findingDoc(Finding f) {
        Document d = new Document();
        d.add(new StringField(F_ID, f.id(), Field.Store.YES));
        d.add(new StringField(F_KIND, "finding", Field.Store.YES));
        d.add(new StringField(F_STATE, f.state().name(), Field.Store.YES));
        d.add(new StringField(F_TITLE, f.title(), Field.Store.YES));
        for (String sub : f.subjects()) d.add(new StringField(F_SUBJECT, sub, Field.Store.YES));
        String text = f.title() + "\n" + String.join(" ", f.subjects()) + "\n" + f.body();
        String lang = languageOf(f.title() + "\n" + f.body());
        words(d, F_TEXT, text, lang);
        title(d, f.title(), lang);
        return d;
    }
}
