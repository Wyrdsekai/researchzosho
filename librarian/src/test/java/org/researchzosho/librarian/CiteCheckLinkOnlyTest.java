package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A clause that is only a link or a number in brackets is no statement (2026-12-03): a report listed the pages it named, one a line,
 * "- [Lantern Search](https://lantern.example/products/search) — search API for agents", and its judge was asked fifteen times whether a page
 * supports its own link; a writer who put "[56]" after the full stop of the sentence it cites had the judge asked about "[56]". Such a
 * clause is not checked, counted or marked, and costs no call; a link whose words say something ("[The ferry was withdrawn when the
 * causeway opened to cars](…)") is a statement as any other. The same holds for a quick answer's lines and a draft's clauses.
 */
class CiteCheckLinkOnlyTest {
    @TempDir Path tmp;

    static final String HERITAGE = CiteCheckAttributionTest.HERITAGE, MUSEUM = CiteCheckAttributionTest.MUSEUM;

    /** A judge that says every sentence it reads is supported, and writes down each one. */
    final List<String> judged = new CopyOnWriteArrayList<>();
    final Researcher.Drive judge = new Researcher.Drive() {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            String prompt = messages.get(0).path("content").asText();
            if (prompt.contains("\"quote\"")) return "{\"quote\": \"none\"}";
            judged.add(prompt.substring(prompt.indexOf("SENTENCE:\n") + 10, prompt.indexOf("\n\nSOURCE (excerpt):")));
            return "{\"verdict\": \"supported\"}";
        }
        @Override public int contextWindow() { return 16384; }
    };

    @Test
    void aLineThatIsOnlyALinkOrANumberIsNotCheckedAndCostsNothing() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        RawCapture.capture(store, HERITAGE, CiteCheckAttributionTest.FERRY, "The Kestrel Sound Ferry, 1911-1968", "test", "");
        RawCapture.capture(store, MUSEUM, "For fifty-seven years, islanders reached the mainland by the steam packet company's ferry across Kestrel Sound. "
                + "The museum's ticket collection shows the last sailing in 1968. That year the Merrow causeway was opened to cars, and the ferry was withdrawn.", "Port Aldwin Museum: the Merrow ferry", "test", "");
        List<CiteCheck.Ref> refs = List.of(new CiteCheck.Ref(1, HERITAGE, "", "The Kestrel Sound Ferry, 1911-1968"), new CiteCheck.Ref(2, MUSEUM, "", "Port Aldwin Museum: the Merrow ferry"));
        String text = String.join("\n",
                "## Answer",
                "",
                "Islanders reached the mainland by the company's ferry across the sound [2].",
                "- [Kestrel Sound Ferry](" + HERITAGE + ") — the ferry's own history",
                "- The last sailing was in the year the causeway opened [2] — [page](" + MUSEUM + ")",
                "The service ran until the causeway was opened to cars. [2] Cited by the island's museum.",
                "- [The ferry was withdrawn when the causeway opened to cars](" + MUSEUM + ")",
                "",
                "## Sources",
                "",
                "[1] " + HERITAGE,
                "[2] " + MUSEUM);
        Researcher.Budget budget = new Researcher.Budget(60);
        CiteCheck.Outcome out = CiteCheck.run(store, text, refs, judge, budget);
        assertEquals(List.of("Islanders reached the mainland by the company's ferry across the sound [2]", "The last sailing was in the year the causeway opened [2]",
                "[The ferry was withdrawn when the causeway opened to cars](" + MUSEUM + ")"), List.copyOf(judged),
                "the judge reads the three statements, a link that says something among them, and never a link or a number alone");
        assertEquals(3, out.checked(), out.problems().toString());
        assertEquals(3, out.supported());
        assertEquals(0, out.unmapped(), "a line that is only its link is no aside either: it is counted nowhere");
        assertEquals(3, budget.used(), "a turn of the budget for each statement judged, none for the links");
        assertEquals(text, out.text(), "the report's text as the writer left it: each link where it was put");
    }

    @Test
    void whatSaysSomethingOnceItsCitationsAreTakenAway() {
        List<CiteCheck.Ref> refs = List.of(new CiteCheck.Ref(1, HERITAGE, "", "The Kestrel Sound Ferry"), new CiteCheck.Ref(56, MUSEUM, "", "Port Aldwin Museum"));
        for (String none : List.of("[page](" + MUSEUM + ")", "[Lantern Search](https://lantern.example/products/search)", "[56]", "[56][1]", "**[Harbor Agent](https://harbor.example/docs/agent/quickstart)**",
                "1. [page](" + MUSEUM + ")", "— [page](" + MUSEUM + ").", "(" + HERITAGE + ")", "[Kestrel Sound Ferry](" + HERITAGE + ") [1]"))
            assertFalse(CiteCheck.saysSomething(none, refs), "a link or a number alone says nothing: " + none);
        for (String some : List.of("[The bridge opened to traffic in 1883](https://example.org/bridge)", "The ferry closed in 1968 [1]", "Founded 1911 [1]",
                "The [Kestrel Sound Ferry](" + HERITAGE + ") ran until 1968", "[56] Cited by the island's museum."))
            assertTrue(CiteCheck.saysSomething(some, refs), "words of its own, or a link whose words say something: " + some);
        // a reference line given to the split alone (the check itself never gives it one: statements() leaves it out) is a number and an
        // address, no claim: no clause. PassagesEnglishPinTest's three such cases give this now, on purpose (passages-english-before.txt)
        assertEquals(List.of(), CiteCheck.split("[1] " + HERITAGE, refs).clauses());
        assertTrue(CiteCheck.split("[1] " + HERITAGE, refs).mapped(), "its number names a source: no aside either");
    }

    @Test
    void aQuickAnswersLineOfNumbersOrALinkAloneIsNoStatement() {
        QuickAnswer.Written w = QuickAnswer.parse(String.join("\n",
                "The Brooklyn Bridge opened on May 24, 1883 [1].",
                "[1] [2] [3]",
                "- [1] — [page](https://encyclopedia.example/brooklyn-bridge)",
                "- [The bridge spans the East River](https://encyclopedia.example/brooklyn-bridge) [2]"), 3);
        assertEquals(List.of("The Brooklyn Bridge opened on May 24, 1883 [1].", "[The bridge spans the East River](https://encyclopedia.example/brooklyn-bridge) [2]"),
                w.statements().stream().map(QuickAnswer.Statement::text).toList());
    }

    @Test
    void aDraftsLineThatIsOnlyItsLinkIsNoStatement() {
        Verify.Draft d = Verify.read(String.join("\n",
                "The Kestrel Sound ferry ran from 1911 to 1968 [1].",
                "- [Kestrel Sound Ferry](" + HERITAGE + ")",
                "The service closed in 1968. [1] Cited by the island's museum.",
                "",
                "[1] " + HERITAGE), null);
        assertEquals(List.of("The Kestrel Sound ferry ran from 1911 to 1968 [1].", "The service closed in 1968."),
                d.statements().stream().map(Verify.Statement::text).toList(), "a line that is only its link, and a number left after a full stop, are no statements");
    }
}
