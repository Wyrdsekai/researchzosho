package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A sentence whose citation numbers the writer put after its full stop is read as the sentence it is (2026-12-03): three of five reports
 * wrote "- Latency: about 1 to 3 s. [13]", 147 times, and the cite-check read none of those sentences, which had no citation before their
 * stop. The numbers are the sentence's when nothing follows them on the line, and when a new sentence follows them in a text that writes its
 * numbers so; never when what follows uses them as words. Downstream: the check's mark goes after the numbers, a flagged sentence is the
 * sentence with them, its revision is checked again, a draft's sentence cites them, and a figure is looked for in the page they name.
 */
class CiteCheckMarksAfterStopTest {
    @TempDir Path tmp;

    static final String FERRY_PAGE = CiteCheckAttributionTest.HERITAGE;
    static final List<CiteCheck.Ref> REFS = List.of(new CiteCheck.Ref(1, FERRY_PAGE, "", "The Kestrel Sound Ferry, 1911-1968"));

    static List<String> stripped(String text) { return CiteCheck.sentences(text).stream().map(String::strip).filter(s -> !s.isEmpty()).toList(); }

    @Test
    void aFullStopsNumbersWrittenAfterItAreItsSentences() {
        assertEquals(List.of("- Latency: about 1 to 3 s. [13]", "- The agent's states: queued, running, done. [3][7]", "Plain line."),
                stripped("- Latency: about 1 to 3 s. [13]\n- The agent's states: queued, running, done. [3][7]\nPlain line."), "at the line's end, one number or several");
        // between two sentences: the text's own way decides, a line elsewhere ending with its numbers after the stop
        assertEquals(List.of("The fast tier scored 97%. [21]", "The deep tier scored 94%. [64]", "It closed in 1968. [3]"),
                stripped("The fast tier scored 97%. [21] The deep tier scored 94%. [64]\nIt closed in 1968. [3]"));
        assertEquals(List.of("It opened in 1883.", "[3] Its span is 486 m [4]."), stripped("It opened in 1883. [3] Its span is 486 m [4]."),
                "a text that cites before its stops: the number between two sentences stays as it was read");
        // the number used as a word of what follows is the sentence it stands in
        assertEquals(List.of("It opened in 1883.", "[3] found that it was the longest. [4]"), stripped("It opened in 1883. [3] found that it was the longest. [4]"));
        assertEquals(List.of("It opened in 1883.", "[2], [5] and [7] agree on the date. [9]"), stripped("It opened in 1883. [2], [5] and [7] agree on the date. [9]"));
        // as before: a question's or an exclamation's numbers, a number on the next line, an abbreviation's period, a full stop of writing that does not space its words
        assertEquals(List.of("Is the crossing still open?", "[3]"), stripped("Is the crossing still open? [3]"));
        assertEquals(List.of("It opened in 1883.", "[3] https://example.org/a"), stripped("It opened in 1883.\n[3] https://example.org/a"));
        assertEquals(List.of("Field et al. [3] measured 486 m."), stripped("Field et al. [3] measured 486 m."));
        assertEquals(List.of("白鷺海峡大橋は2003年に開通した。[1]"), stripped("白鷺海峡大橋は2003年に開通した。[1]"));
        // a sentence that cites before its stop takes the number after it as another page for its claim
        CiteCheck.Split sp = CiteCheck.split("The ferry closed in 1968 [1]. [2]", List.of(REFS.get(0), new CiteCheck.Ref(2, "https://example.org/b", "", "b")));
        assertEquals(1, sp.clauses().size(), sp.toString());
        assertEquals(List.of(1, 2), sp.clauses().get(0).refs().stream().map(CiteCheck.Ref::n).toList());
    }

    /** A judge that reads literally: supported only when every word of four letters or more and every number is in the source. */
    final List<String> judged = new CopyOnWriteArrayList<>();
    final Researcher.Drive literal = new Researcher.Drive() {
        @Override public ObjectNode chat(ArrayNode m, ArrayNode t, int x, String c) { throw new UnsupportedOperationException(); }
        @Override public String classify(ArrayNode messages, int maxTokens) {
            String prompt = messages.get(0).path("content").asText();
            if (prompt.contains("\"quote\"")) return "{\"quote\": \"none\"}";
            if (!prompt.contains("SENTENCE:\n")) return "";
            String sentence = prompt.substring(prompt.indexOf("SENTENCE:\n") + 10, prompt.indexOf("\n\nSOURCE (excerpt):"));
            String source = prompt.substring(prompt.indexOf("SOURCE (excerpt):")).toLowerCase(Locale.ROOT);
            judged.add(sentence);
            Matcher w = Pattern.compile("\\p{L}{4,}|\\d{2,}").matcher(CiteCheck.BRACKET.matcher(sentence).replaceAll(" ").toLowerCase(Locale.ROOT));
            while (w.find()) if (!source.contains(w.group())) return "{\"verdict\": \"unsupported\"}";
            return "{\"verdict\": \"supported\"}";
        }
        @Override public int contextWindow() { return 16384; }
    };

    LibraryStore store() throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        RawCapture.capture(store, FERRY_PAGE, CiteCheckAttributionTest.FERRY, "The Kestrel Sound Ferry, 1911-1968", "test", "");
        return store;
    }

    static final String REPORT = String.join("\n",
            "## Answer",
            "",
            "- The ferry ran between Port Aldwin and Merrow Island. [1]",
            "- The ferry carried up to 900 passengers and twelve cars. [1]",
            "The service closed in 1968, the year the causeway opened. [1] Its crew numbered forty sailors. [1]",
            "",
            "## Sources",
            "",
            "[1] " + FERRY_PAGE);

    @Test
    void theCheckReadsTheSentenceAndMarksItAfterItsNumbers() throws Exception {
        LibraryStore store = store();
        Researcher.Budget budget = new Researcher.Budget(60);
        CiteCheck.Outcome out = CiteCheck.run(store, REPORT, REFS, literal, budget);
        assertEquals(4, out.checked(), out.problems().toString());
        assertEquals(2, out.unsupported(), out.problems().toString());
        assertTrue(out.text().contains("- The ferry carried up to 900 passengers and twelve cars. [1] [not supported by the cited source on check]\n"),
                "the mark after the numbers, never between the stop and them: " + out.text());
        assertTrue(out.text().contains("the year the causeway opened. [1] Its crew numbered forty sailors. [1] [not supported by the cited source on check]\n"), out.text());
        assertTrue(out.text().contains("- The ferry ran between Port Aldwin and Merrow Island. [1]\n"), "a sentence that holds stands as written: " + out.text());
        assertEquals(REPORT.replace(" twelve cars. [1]", " twelve cars. [1] [not supported by the cited source on check]")
                .replace("forty sailors. [1]", "forty sailors. [1] [not supported by the cited source on check]"), out.text(), "nothing else of the text moves");
        // side by side, the same text and counts
        CiteCheck.Outcome ahead = CiteCheck.run(store, REPORT, REFS, literal, new Researcher.Budget(60), Set.of(), 3);
        assertEquals(out.text(), ahead.text());
        assertEquals(List.of(out.checked(), out.supported(), out.unsupported()), List.of(ahead.checked(), ahead.supported(), ahead.unsupported()));
    }

    @Test
    void aFlaggedSentenceIsTheSentenceWithItsNumbersAndItsRevisionIsCheckedAgain() throws Exception {
        LibraryStore store = store();
        String marked = String.join("\n",
                "## Answer",
                "",
                "- The ferry carried up to 900 passengers and twelve cars. [1] [not supported by the cited source on check]",
                "The fast tier scored 97%. [1] [not supported by the cited source on check] The deep tier scored 94%. [1]",
                "That is all.");
        List<Researcher.Flag> flags = Researcher.flagged(marked);
        assertEquals(List.of("- The ferry carried up to 900 passengers and twelve cars. [1]", "The fast tier scored 97%. [1]"), flags.stream().map(Researcher.Flag::sentence).toList());
        assertTrue(marked.substring(flags.get(1).end()).startsWith(" The deep tier scored 94%. [1]"), "the next sentence is not in the span: " + marked.substring(flags.get(1).end()));
        List<ObjectNode> revisions = List.of(
                RevisionAfterChecksTest.J.createObjectNode().put("n", 1).put("revised", "- The motor vessel MV Corrie, which carried up to 220 passengers and twelve cars. [1]").put("why", "the page says 220"),
                RevisionAfterChecksTest.J.createObjectNode().put("n", 2).put("revised", "").put("why", "nothing supports it"));
        Researcher.Drive d = RevisionAfterChecksTest.drive(revisions);
        Researcher r = new Researcher(d, d, new ResearcherTest.FakeTools(), s -> { }, 1, store);
        Map<Integer, String> textByRef = new HashMap<>(Map.of(1, CiteCheckAttributionTest.FERRY));
        Researcher.Revision rev = r.revise(marked, "", REFS, textByRef, Set.of(), new Researcher.Budget(0), new ArrayList<>());
        assertEquals(2, rev.changed(), rev.changes().toString());
        assertEquals(String.join("\n", "## Answer", "", "- The motor vessel MV Corrie, which carried up to 220 passengers and twelve cars. [1]", " The deep tier scored 94%. [1]", "That is all.").replace("\n ", "\n"),
                rev.text().replace("\n ", "\n"), "the revision in the flagged sentence's place, checked again against its page; the sentence after it as written");
    }

    @Test
    void aDraftsSentenceCitesTheNumberAfterItsStop() {
        Verify.Draft d = Verify.read("The ferry ran from 1911 to 1968. [1]\n\n[1] " + FERRY_PAGE, null);
        assertEquals(1, d.statements().size(), d.toString());
        assertEquals("The ferry ran from 1911 to 1968. [1]", d.statements().get(0).text());
        assertEquals(List.of(1), d.statements().get(0).sources());
        assertEquals("", d.statements().get(0).uncited());
    }

    @Test
    void aFigureIsLookedForInThePageItsNumberAfterTheStopNames() {
        List<WriteupChecks.Unbacked> off = WriteupChecks.numbersUnbackedAt("- The ferry carried up to 220 passengers. [1]\n", "", REFS, Map.of(1, CiteCheckAttributionTest.FERRY));
        assertEquals(List.of(), off, "the page the sentence cites states 220");
    }

    @Test
    void aQuickAnswersLineHadNoGap() {
        QuickAnswer.Written w = QuickAnswer.parse("The Calder Strait Bridge was opened to traffic on 5 April 1998. [1]", 3);
        assertEquals(List.of(1), w.statements().get(0).sources(), "a quick answer's statement is its line, its numbers wherever they stand");
        assertEquals("The Calder Strait Bridge was opened to traffic on 5 April 1998.", w.statements().get(0).claim());
    }
}
