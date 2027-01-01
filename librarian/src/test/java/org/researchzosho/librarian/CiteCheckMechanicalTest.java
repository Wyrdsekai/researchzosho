package org.researchzosho.librarian;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.io.TempDir;
/** The cite-check's mechanical pass: numbers and word runs that sit in the source settle a clause before any judge. */
class CiteCheckMechanicalTest {
    @Test
    void numbersOfAClause() {
        assertEquals(List.of("1266", "92.2"), CiteCheck.numbers("BrowseComp has 1,266 questions and the best scores 92.2%."));
        assertEquals(List.of("2026"), CiteCheck.numbers("released in 2026 by 3 teams"));
        assertTrue(CiteCheck.numbersInSource("BrowseComp has 1,266 questions.", "The benchmark holds 1266 questions in total"));
        assertFalse(CiteCheck.numbersInSource("BrowseComp has 1,266 questions.", "The benchmark holds 1200 questions"));
    }

    @Test
    void overlapAndTheMechanicalVerdict() {
        String source = "The Navigator holds a shared evidence graph and dispatches Searchers for the missing pieces, keeping its own context under 21.5K tokens.";
        assertTrue(CiteCheck.overlapInSource("Argus's navigator holds a shared evidence graph and dispatches searchers for the missing pieces (Argus).", source, 8));
        assertEquals("supported", CiteCheck.mechanical("keeping its own context under 21.5K tokens (Argus).", source), "verbatim numeric claim auto-passes");
        assertEquals("", CiteCheck.mechanical("Argus keeps its navigator context under 21.5K tokens (Argus).", source), "paraphrased numeric claim goes to the judge");
        assertEquals("", CiteCheck.mechanical("Argus keeps its navigator context under 12K tokens (Argus).", source), "a number the source lacks goes to the judge, never a pass");
        assertEquals("", CiteCheck.mechanical("Argus is a very different design from ours (Argus).", source), "no numbers and no eight-word run: the judge reads it");
    }

    @Test
    void strictNumericPassRejectsSwappedSubjectInvertedSignAndSubstringNumbers() {
        String source = "Company B revenue rose by 15% to 340,000 dollars in 2025 after launching Step 1 of the modular pipeline across three offices.";
        assertEquals("", CiteCheck.mechanical("Company A revenue rose by 15% in 2025 [1].", source), "swapped subject with matching numbers must go to judge");
        assertEquals("", CiteCheck.mechanical("Company B revenue fell by 15% in 2025 [1].", source), "inverted sign with matching numbers must go to judge");
        assertFalse(CiteCheck.numbersInSource("About 3,400 boats passed.", source), "3400 must not match inside 340000");
        assertEquals("supported", CiteCheck.mechanical("Company B revenue rose by 15% to 340,000 dollars in 2025 [1].", source), "exact numeric claim auto-passes");
        // Single-digit labels like "Step 1" or "GPT-4" are not multi-digit figures, so they still take the 8-word overlap path.
        assertEquals("supported", CiteCheck.mechanical("launching Step 1 of the modular pipeline across three offices [1].", source), "single-digit label takes word-overlap path");
    }

    @Test
    void swappedNumericClaimIsNotOverruledAgainstJudge() {
        String source = "Company B revenue rose by 15% across all regions in the first quarter.";
        CiteCheck.Ref ref = new CiteCheck.Ref(1, "https://example.org/earnings", "", "Earnings");
        Researcher.Drive judge = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                if (messages.get(0).path("content").asText().contains("\"quote\"")) return "{\"quote\": \"none\"}";
                return "{\"verdict\": \"unsupported\"}";
            }
            @Override public int contextWindow() { return 16384; }
        };
        CiteCheck.Decision d = CiteCheck.decide(
                "Company A revenue rose by 15% across all regions in the first quarter.",
                List.of(ref), Map.of(ref, source), judge, () -> true, false);
        assertEquals(CiteCheck.UNSUPPORTED, d.verdict(), "swapped subject must not be mechanically overruled");
        assertFalse(d.overruled());
    }

    @Test
    void statementsSkipsHowEachPointWasCheckedMetaSection() {
        String report = "## Answer\n\nSolid-state cells reach 350 Wh/kg in prototypes [1].\n\n"
                + "## How each point was checked\n\n"
                + "- Energy density: read in the article description [1]; no instrument teardown was available.\n"
                + "- Cycle life: read in the review [2], not checked by lab test.\n\n"
                + "## Conflicts and uncertainty\n\n"
                + "Pilot costs remain uncertain at $370/kWh [3].\n\n"
                + "## Sources\n\n[1] https://example.org/a\n";
        List<String> stmts = CiteCheck.statements(report);
        assertTrue(stmts.stream().anyMatch(s -> s.contains("350 Wh/kg")), stmts.toString());
        assertTrue(stmts.stream().anyMatch(s -> s.contains("$370/kWh")), stmts.toString());
        assertTrue(stmts.stream().noneMatch(s -> s.contains("no instrument teardown")), "checked-by meta bullets must not be cite-checked: " + stmts);
        assertTrue(stmts.stream().noneMatch(s -> s.contains("not checked by lab test")), "checked-by meta bullets must not be cite-checked: " + stmts);
    }
}

class CiteCheckMappingTest {
    static final List<CiteCheck.Ref> REFS = List.of(
            new CiteCheck.Ref(1, "https://arxiv.org/abs/2510.20168", "", "Tongyi DeepResearch report"),
            new CiteCheck.Ref(2, "https://doi.org/10.1000/xyz123", "", "A paper"),
            new CiteCheck.Ref(3, "https://example.org/post", "", "A post"));

    @Test
    void bracketedNumbersAndIdsMapToTheirReferences() {
        assertEquals(3, CiteCheck.map("3", REFS).n());
        assertEquals(3, CiteCheck.map("3, 1", REFS).n(), "a list takes its first number");
        assertEquals(1, CiteCheck.map("arXiv 2510.20168", REFS).n());
        assertEquals(1, CiteCheck.map("arXiv:2510.20168v2, Oct 2025", REFS).n());
        assertEquals(2, CiteCheck.map("doi:10.1000/xyz123", REFS).n());
        assertNull(CiteCheck.map("June 23, 2026", REFS), "a date alone names nothing");
    }

    @Test
    void markersFindBracketsOutsideParentheses() {
        String sentence = "The report scores 92.2% on BrowseComp [1] and was posted in October (arXiv 2510.20168), unlike the post [3].";
        var ms = CiteCheck.markers(sentence);
        assertEquals(3, ms.size(), ms.toString());
        assertEquals("1", ms.get(0).inner()); assertEquals("arXiv 2510.20168", ms.get(1).inner()); assertEquals("3", ms.get(2).inner());
        assertEquals(List.of(1, 3), CiteCheck.citedRefs(sentence, REFS).stream().map(CiteCheck.Ref::n).toList());
    }
}

class CiteCheckSecondOpinionTest {
    @TempDir Path tmp;

    @Test
    void aParaphraseTheFirstReadMissedIsRescuedByAQuoteTheSourceHolds() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        String url = "https://cellcog.example/what-is-muse-code";
        String page = "Muse Code beta. Parallel sessions can now pass messages to each other, and transport is a Unix socket on the local machine, so nothing crosses the network. " + "filler text ".repeat(40);
        RawCapture.capture(store, url, page, "What is Muse Code", "test", "");
        var refs = List.of(new CiteCheck.Ref(1, url, "", "What is Muse Code"));
        AtomicInteger calls = new AtomicInteger();
        Researcher.Drive judge = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                calls.incrementAndGet();
                String prompt = messages.get(0).path("content").asText();
                if (prompt.contains("\"quote\"")) return "{\"quote\": \"Parallel sessions can now pass messages to each other, and transport is a Unix socket\"}";
                return "{\"verdict\": \"unsupported\"}";   // the first read misses the paraphrase
            }
            @Override public int contextWindow() { return 16384; }
        };
        String text = "Muse Code runs parallel local sessions that hand context to one another over Unix-socket transport [1].";
        var out = CiteCheck.run(store, text, refs, judge, new Researcher.Budget(20));
        assertEquals(1, out.checked()); assertEquals(1, out.supported()); assertEquals(0, out.unsupported());
        assertEquals(1, out.overruled(), out.problems().toString());
        assertFalse(out.text().contains("[not supported"), out.text());
        assertEquals(2, calls.get(), "the first verdict, then the second read with a quote");

        // a second opinion that quotes words the source does not hold changes nothing
        Researcher.Drive liar = new Researcher.Drive() {
            @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
            @Override public String classify(ArrayNode messages, int maxTokens) {
                return messages.get(0).path("content").asText().contains("\"quote\"") ? "{\"quote\": \"sessions share memory over the network by default\"}" : "{\"verdict\": \"unsupported\"}";
            }
            @Override public int contextWindow() { return 16384; }
        };
        var out2 = CiteCheck.run(store, text, refs, liar, new Researcher.Budget(20));
        assertEquals(1, out2.unsupported()); assertEquals(0, out2.overruled());
    }

    @Test
    void referenceListsAreNotCitingSentencesAndAYearAloneMapsNothing() {
        var refs = List.of(new CiteCheck.Ref(1, "https://sigir.example/paper-2025", "", "A SIGIR 2025 paper on retrieval"), new CiteCheck.Ref(2, "https://other.example/x", "", "Another paper"));
        assertNull(CiteCheck.map("SIGIR 2025", refs), "one word and a year name nothing");
        assertTrue(CiteCheck.sentences("## Sources\n[1] https://sigir.example/paper-2025 | [2] https://other.example/x\n").size() >= 2);
    }

    @Test
    void aJudgeThatExplainedInsteadOfAnsweringInJsonIsReadByItsLastVerdictWord() {
        // Claude answered the cite-check's JSON ask in prose on 2026-10-15, and every such answer read as cannot-tell
        assertEquals("supported", CiteCheck.verdictInProse("The source names the Chatelaine and the Seneschal, so the sentence is supported."));
        assertEquals("unsupported", CiteCheck.verdictInProse("The source says 16, the sentence says 18: unsupported."));
        assertEquals("unsupported", CiteCheck.verdictInProse("Not supported: the source says nothing of loaner gear."));
        assertEquals("cannot-tell", CiteCheck.verdictInProse("The excerpt covers membership only; cannot tell."));
        assertEquals("cannot-tell", CiteCheck.verdictInProse("It is supported in part, but the excerpt does not cover the rest, so: cannot-tell."), "the last verdict word is the verdict");
        assertEquals("cannot-tell", CiteCheck.verdictInProse("")); assertEquals("cannot-tell", CiteCheck.verdictInProse(null));
    }

    @Test
    void theExcerptIsAsLongAsTheSettingSays() {
        String page = "x".repeat(10_000) + " rattan handbook " + "y".repeat(10_000);
        assertEquals(page, CiteCheck.excerpt(page, "the rattan handbook says", 30_000), "a judge with a big window reads the whole page");
        String cut = CiteCheck.excerpt(page, "the rattan handbook says", 6_000);
        assertTrue(cut.length() < page.length() && cut.contains("rattan handbook"), "a local judge gets the head and the passage around the sentence's words: " + cut.length());
        assertTrue(CiteCheck.EXCERPT_CHARS >= 2_000);
        assertEquals(6_000, CiteCheck.excerptFor("http://localhost:8080")); assertEquals(6_000, CiteCheck.excerptFor(""));
        assertEquals(24_000, CiteCheck.excerptFor("https://api.anthropic.com")); assertEquals(24_000, CiteCheck.excerptFor("https://openrouter.ai/api/v1")); assertEquals(24_000, CiteCheck.excerptFor("https://api.openai.com"));
    }
}
