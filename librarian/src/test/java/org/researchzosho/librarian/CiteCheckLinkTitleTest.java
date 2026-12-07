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
 * A clause that is only a link whose words are a title, four words or more ("[The museum's page on the opening of the bridge](…) [3]",
 * "[Lantern Deep Research Agent](https://blog.lantern.example/…)", as three lines of product pages in kept reports of 2026-12-03), is no statement: its words name the page, and the
 * judge was asked whether the page supports its own name. A link whose words say something stays a statement, and so does a sentence with
 * words of its own around a link: the claim carried in a link's words ("The bridge [opened on 24 May 1883](…) [3]."), a sentence that names
 * a page and says something of it.
 */
class CiteCheckLinkTitleTest {
    @TempDir Path tmp;

    static final String HERITAGE = CiteCheckAttributionTest.HERITAGE, MUSEUM = CiteCheckAttributionTest.MUSEUM;
    static final List<CiteCheck.Ref> REFS = List.of(new CiteCheck.Ref(1, HERITAGE, "", "The Kestrel Sound Ferry, 1911-1968"), new CiteCheck.Ref(2, MUSEUM, "", "Port Aldwin Museum: the Merrow ferry"));

    /** Pinned before the change of 2026-12-04: each of these says something, as it did. */
    @Test
    void whatSaysSomethingStaysAStatement() {
        for (String some : List.of(
                "The bridge [opened on 24 May 1883](https://bridge-history.example/opening) [2].",
                "[The museum's page on the opening of the bridge](https://bridge-history.example/opening) dates the opening to 24 May 1883 [2].",
                "[The bridge opened to traffic in 1883](https://example.org/bridge)",
                "[The ferry was withdrawn when the causeway opened to cars](" + MUSEUM + ") [2]",
                "[The museum was founded in 1911 by the harbour board](" + MUSEUM + ")",
                "[Lantern released its first search engine in 1998](https://blog.lantern.example/company-history)",
                "[Brooklyn Bridge Opens To Traffic After Fourteen Years](https://news.example/1883/bridge)",
                "[The page lists the opening as 24 May 1883](https://bridge-history.example/opening)",
                "- [The bridge spans the East River](https://encyclopedia.example/brooklyn-bridge) [2]",
                "[The Kestrel Sound ferry ran from 1911 to 1968](" + HERITAGE + ") [1]"))
            assertTrue(CiteCheck.saysSomething(some, REFS), "words of its own, or a link whose words say something: " + some);
    }

    /** What the judge reads of a report: every statement above, and none of the titles. */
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

    static final String REPORT = String.join("\n",
            "## Answer",
            "",
            "The last ferry [sailed across Kestrel Sound in 1968](" + MUSEUM + ") [2].",
            "[The ferry was withdrawn when the causeway opened to cars](" + MUSEUM + ") [2]",
            "[The museum's page on the ferry](" + MUSEUM + ") records the last sailing in 1968 [2].",
            "",
            "## The pages on the ferry",
            "",
            "- [The museum's page on the ferry's last sailing](" + MUSEUM + ") [2]",
            "- [Port Aldwin Museum Ferry Collection](" + MUSEUM + ")",
            "- [The Kestrel Sound Ferry, 1911-1968](" + HERITAGE + ") [1]",
            "",
            "## Sources",
            "",
            "[1] " + HERITAGE,
            "[2] " + MUSEUM);

    @Test
    void aReportsStatementsAreCheckedAndItsTitlesCostNothing() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        RawCapture.capture(store, HERITAGE, CiteCheckAttributionTest.FERRY, "The Kestrel Sound Ferry, 1911-1968", "test", "");
        RawCapture.capture(store, MUSEUM, "For fifty-seven years, islanders reached the mainland by the steam packet company's ferry across Kestrel Sound. "
                + "The museum's ticket collection shows the last sailing in 1968. That year the Merrow causeway was opened to cars, and the ferry was withdrawn.", "Port Aldwin Museum: the Merrow ferry", "test", "");
        // what the check reads of each line: a clause for each statement, none for a title
        List<String> lines = CiteCheck.statements(REPORT);
        assertEquals(6, lines.size(), "the check reads every line of the answer and of the writer's list of pages: " + lines);
        for (String statement : lines.subList(0, 3)) assertEquals(1, CiteCheck.split(statement, REFS).clauses().size(), "a statement: " + statement);
        for (String title : lines.subList(3, 6)) assertEquals(List.of(), CiteCheck.split(title, REFS).clauses(), "a title: " + title);
        Researcher.Budget budget = new Researcher.Budget(60);
        CiteCheck.Outcome out = CiteCheck.run(store, REPORT, REFS, judge, budget);
        assertEquals(3, out.checked(), "the three statements, read against the page or by the judge: " + judged + " " + out.problems());
        assertEquals(0, out.unmapped(), "a title is no aside either: it is counted nowhere");
        assertTrue(judged.contains("[The ferry was withdrawn when the causeway opened to cars](" + MUSEUM + ") [2]"), "a link whose words are a sentence reaches the judge: " + judged);
        for (String j : judged) assertFalse(j.contains("ferry's last sailing") || j.contains("Ferry Collection") || j.contains("1911-1968"), "no title reaches the judge: " + j);
        assertEquals(judged.size(), budget.used(), "a turn of the budget for each question the judge was asked, none for a title");
        assertEquals(REPORT, out.text(), "the report's text as the writer left it");
    }

    @Test
    void aTitleIsNoStatement() {
        for (String none : List.of(
                "[The museum's page on the opening of the bridge](https://bridge-history.example/opening) [2]",
                "[Lantern Deep Research Agent](https://blog.lantern.example/products/deep-research)",
                "[Oar.example Research API](https://oar.example/resources/research-api)",
                "[research.example (Deep Search Bench)](https://research.example/table)",
                "- [Port Aldwin Museum Ferry Collection](" + MUSEUM + ")",
                "- [The Kestrel Sound Ferry, 1911-1968](" + HERITAGE + ") [1]",
                "[Encyclopedia article on the Brooklyn Bridge](https://encyclopedia.example/brooklyn-bridge)",
                "1. [Official documentation for the bridge authority's records](https://bridge-authority.example/docs)"))
            assertFalse(CiteCheck.saysSomething(none, REFS), "a link named for its page says nothing: " + none);
    }

    @Test
    void aQuickAnswersLineThatIsOnlyATitledLinkIsNoStatement() {
        QuickAnswer.Written w = QuickAnswer.parse(String.join("\n",
                "The Brooklyn Bridge opened on May 24, 1883 [1].",
                "- [Lantern Deep Research Agent](https://blog.lantern.example/products/deep-research) [2]",
                "- [The encyclopedia's article on the bridge](https://encyclopedia.example/brooklyn-bridge) [3]",
                "- [The bridge spans the East River](https://encyclopedia.example/brooklyn-bridge) [3]"), 3);
        assertEquals(List.of("The Brooklyn Bridge opened on May 24, 1883 [1].", "[The bridge spans the East River](https://encyclopedia.example/brooklyn-bridge) [3]"),
                w.statements().stream().map(QuickAnswer.Statement::text).toList());
    }
}
