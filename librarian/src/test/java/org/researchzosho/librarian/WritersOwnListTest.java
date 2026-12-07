package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The writer's own list of sources at the end of its answer (2026-12-06): a writer cited [3] for three claims and its own list said [3] was
 * the page the references number [6]; nothing compared the two, and the report put reference [3]'s address, a picture's, on those lines.
 * The drive and the web are stood in; pictures are left out of these runs.
 */
class WritersOwnListTest {
    static final ObjectMapper J = new ObjectMapper();
    static final String GEARS = "https://example.org/gears", WRECK = "https://example.org/wreck";
    String home;

    @BeforeEach void isolate(@TempDir Path tmp) throws Exception { home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate(); Config.set(RunPictures.SETTING, "off"); }
    @AfterEach void restore() { System.setProperty("user.home", home); Config.invalidate(); }

    /** The writer's answer in {@link #run}: the gears cited [1], the wreck [2], as the SOURCES list it was handed numbers them. */
    static final String ANSWER = "- **The gears**: they were cut by hand with files [1].\n- **The wreck**: it lies off the north-east coast [2].\n- **Both**: the gears came up from the wreck [1][2].";

    /** A run of two workers, one on each page, and a writer whose answer cites them and ends with {@code ownList}. */
    static Researcher.Result run(Path lib, String ownList) throws Exception { return run(lib, ANSWER, ownList); }

    /** The same, with the writer's {@code answer}. */
    static Researcher.Result run(Path lib, String answer, String ownList) throws Exception {
        LibraryStore store = new LibraryStore(lib); store.init();
        GivenAddresses.received("1. Gears — " + GEARS + "\n2. Wreck — " + WRECK);
        ResearcherTest.ScriptedDrive drive = new ResearcherTest.ScriptedDrive() {
            @Override public ObjectNode chat(ArrayNode history, ArrayNode tools, int maxTokens, String toolChoice) {
                List<String> n = names(tools);
                if (n.equals(List.of("done"))) return call("done", J.createObjectNode().put("summary", "closed on the deadline"));
                int turn = assistantTurns(history) + 1;
                if (n.contains("write_section")) {
                    return switch (turn) {
                        case 1 -> call("write_section", J.createObjectNode().put("heading", "Answer").put("text", answer));
                        case 2 -> call("write_section", J.createObjectNode().put("heading", "Sources").put("text", ownList));
                        default -> call("done", J.createObjectNode().put("summary", "two sources"));
                    };
                }
                boolean wreck = subOf(history).equals("where is the wreck?");
                String page = wreck ? WRECK : GEARS, said = wreck ? "the wreck lies off the north-east coast" : "the gears were cut by hand with files";
                return switch (turn) {
                    case 1 -> call("web_fetch", J.createObjectNode().put("url", page));
                    case 2 -> call("note", J.createObjectNode().put("claim", said).put("source", page).put("quote", said));
                    default -> call("done", J.createObjectNode().put("summary", said));
                };
            }
        };
        drive.criticWantsMore = false;
        return new Researcher(drive, drive, new ResearcherTest.FakeTools(), s -> { }, 2, store)
                .run(new Researcher.Ask("How were the Antikythera gears cut, and where is the wreck?", "depth", 60, List.of("how were the gears cut?", "where is the wreck?")), "");
    }

    /** The sub-question a worker's history is for, as its prompt says it. */
    static String subOf(ArrayNode history) {
        for (var m : history) {
            String c = m.path("content").asText("");
            int at = c.indexOf("research THIS, and only this:\n");
            if (at >= 0) { String rest = c.substring(at + "research THIS, and only this:\n".length()); int nl = rest.indexOf('\n'); return (nl < 0 ? rest : rest.substring(0, nl)).strip(); }
        }
        return "";
    }

    // ---- pinned on the tree as it stood (2026-12-06), before any change ----

    @Test void aReportWhoseOwnListAgreesWithTheReferencesIsByteForByteWhatItWas(@TempDir Path tmp) throws Exception {
        Researcher.Result r = run(tmp.resolve("lib"), "[1] " + GEARS + "\n[2] " + WRECK);
        assertTrue(r.done(), r.summary());
        assertEquals(AGREES, r.answer());
    }

    // ---- the list read against the references ----

    /** Thirteen references, one address each: reference n is https://pages.example/n. */
    static Map<String, Integer> numbers() { Map<String, Integer> m = new HashMap<>(); for (int n = 1; n <= 13; n++) m.put("https://pages.example/" + n, n); return m; }
    static String page(int n) { return "https://pages.example/" + n; }

    @Test void aListThatFollowsTheReferencesRenumbersTheCitationsOfALineThatGivesAnotherReferencesPage() {
        String text = "## Answer\n\n- Lantern Desk declares it [3][25].\n- Quill Editor has an open request [3].\n- The server must poll [5][6][13].\n- Cancelling is cooperative [6].\n\n## Sources\n\n[3] " + page(6) + "\n[4] " + page(4) + "\n[5] " + page(5) + "\n[6] " + page(13) + "\n[7] " + page(7) + "\n[13] " + page(13) + "\n";
        ReportBasis.Renumbered r = ReportBasis.ownList(text, numbers(), Map.of(), Set.of());
        assertEquals(Map.of(3, 6), r.moved(), "[3] is reference 6's page; [6] stays, since reference 6's own page stands in the list under [3]");
        assertEquals("## Answer\n\n- Lantern Desk declares it [6][25].\n- Quill Editor has an open request [6].\n- The server must poll [5][6][13].\n- Cancelling is cooperative [6].\n\n## Sources\n\n[6] " + page(6) + "\n[4] " + page(4) + "\n[5] " + page(5) + "\n[6] " + page(13) + "\n[7] " + page(7) + "\n[13] " + page(13) + "\n", r.text());
        assertEquals(List.of("citations: the writer's own list called [3] the page that is reference [6]: its citations of [3] were renumbered [6]"), r.lines());
        assertEquals(Map.of(3, 6), ReportBasis.ownList(text, numbers(), Map.of(13, 6), Set.of()).moved(), "the same text counts as the reference it is the same text as: [6]'s line agrees");
        // every move is applied at once, on the marks themselves: [3]→[6] beside [6]→[13] never sends [3] on to [13]
        assertEquals("[6][13]", ReportBasis.renumbered("[3][6]", Map.of(3, 6, 6, 13)));
        assertEquals("[6, 13]", ReportBasis.renumbered("[3, 6]", Map.of(3, 6, 6, 13)));
        assertEquals("[6]", ReportBasis.renumbered("[3][6]", Map.of(3, 6)), "a number said twice in one run, once");
    }

    @Test void aListThatIsTheReferencesInAnotherOrderMovesNothing() {
        // review b: the writer cited by the numbers it was handed and listed its pages by first appearance; 4 and 5 are each other's
        String reordered = "A [1]. B [2]. C [3]. D [5]. E [4].\n## Sources\n[1] " + page(1) + "\n[2] " + page(2) + "\n[3] " + page(3) + "\n[4] " + page(5) + "\n[5] " + page(4) + "\n";
        ReportBasis.Renumbered r = ReportBasis.ownList(reordered, numbers(), Map.of(), Set.of());
        assertSame(reordered, r.text(), "reference 4's own page stands under [5] and 5's under [4]: the writer's own order, not a slip"); assertTrue(r.moved().isEmpty()); assertTrue(r.lines().isEmpty());
        String twice = "A [3].\n## Sources\n[1] " + page(1) + "\n[1] " + page(1) + "\n[3] " + page(6) + "\n";
        assertSame(twice, ReportBasis.ownList(twice, numbers(), Map.of(), Set.of()).text(), "the same agreeing line twice counts once: one agrees, one does not");
    }

    @Test void aCitationBeforeAFootnoteOrAParenthesisThatIsNoAddressIsRenumbered() {
        String head = "\n## Sources\n\n[1] " + page(1) + "\n[2] " + page(2) + "\n[3] " + page(6) + "\n";
        String text = "A [3][^1] and [3](p. 4) and [3](#sources) and [3](https://pages.example/1) and [3](/images/x.png) and [3](www.pages.example/2)." + head;
        assertEquals("A [6][^1] and [6](p. 4) and [3](#sources) and [3](https://pages.example/1) and [3](/images/x.png) and [3](www.pages.example/2).",
                ReportBasis.ownList(text, numbers(), Map.of(), Set.of()).text().split("\n")[0], "a link's brackets are skipped only where an address follows");
    }

    @Test void aListInTheWritersOwnNumberingMovesNothingAndSaysNothing() {
        // the review's case: the writer cited by the numbers it was handed and numbered its own list 1, 2 for the pages it used
        String compact = "A [4]. B [9]. C [2].\n## Sources\n[1] " + page(4) + "\n[2] " + page(9) + "\n";
        ReportBasis.Renumbered r = ReportBasis.ownList(compact, numbers(), Map.of(), Set.of());
        assertSame(compact, r.text(), "no line agrees: the list is the writer's own numbering"); assertTrue(r.moved().isEmpty()); assertTrue(r.lines().isEmpty());
        String oneAgrees = "A [1]. B [3].\n## Sources\n[1] " + page(1) + "\n[3] " + page(6) + "\n";
        assertSame(oneAgrees, ReportBasis.ownList(oneAgrees, numbers(), Map.of(), Set.of()).text(), "one line agreeing is not two");
        String even = "A [1]. B [2]. C [3]. D [4].\n## Sources\n[1] " + page(1) + "\n[2] " + page(2) + "\n[3] " + page(6) + "\n[4] " + page(7) + "\n";
        assertSame(even, ReportBasis.ownList(even, numbers(), Map.of(), Set.of()).text(), "as many disagree as agree: not followed");
        // the real report's shape: twelve lines agree, two do not
        StringBuilder real = new StringBuilder("## Answer\n\nIt declares it [20][1]. It polls [5].\n\n## Sources\n\n");
        for (int n = 1; n <= 12; n++) real.append('[').append(n).append("] ").append(page(n)).append('\n');
        real.append("[20] ").append(page(13)).append("\n[21] ").append(page(13)).append('\n');
        ReportBasis.Renumbered moved = ReportBasis.ownList(real.toString(), numbers(), Map.of(), Set.of());
        assertEquals(Map.of(20, 13, 21, 13), moved.moved());
        assertTrue(moved.text().contains("It declares it [13][1]. It polls [5].") && moved.text().contains("\n[13] " + page(13) + "\n[13] " + page(13) + "\n"), moved.text());
        assertEquals(List.of("citations: the writer's own list called [20] the page that is reference [13]: its citations of [20] were renumbered [13]"), moved.lines(), "[21] stands only in the list: renumbered there, and no line in Checks");
    }

    @Test void anAddressThatIsNoReferencesOrANumberGivenTwoPagesStaysAsItIs() {
        String agrees = "## Answer\n\nIt holds [1][2].\n\n## Sources\n\n[1] " + page(1) + "\n[2] Second page — " + page(2) + "/\n";
        ReportBasis.Renumbered r = ReportBasis.ownList(agrees, numbers(), Map.of(), Set.of());
        assertSame(agrees, r.text(), "a list that agrees: the text as it was"); assertTrue(r.moved().isEmpty()); assertTrue(r.lines().isEmpty());
        String head = "## Sources\n\n[1] " + page(1) + "\n[2] " + page(2) + "\n[4] " + page(4) + "\n";
        String nowhere = "It holds [3].\n\n" + head + "[3] https://elsewhere.example/page\n";
        assertSame(nowhere, ReportBasis.ownList(nowhere, numbers(), Map.of(), Set.of()).text(), "an address that is no reference's: the number stays");
        String unread = "It holds [3].\n\n" + head + "[3] " + page(9) + "\n";
        assertSame(unread, ReportBasis.ownList(unread, numbers(), Map.of(), Set.of(9)).text(), "a page the write-up names that nobody read is no reference");
        String twice = "It holds [3].\n\n" + head + "[3] " + page(6) + "\n[3] " + page(7) + "\n";
        assertSame(twice, ReportBasis.ownList(twice, numbers(), Map.of(), Set.of()).text(), "a number the list gives two pages: left as it is");
        String noList = "## Answer\n\nIt holds [3]. See [3] " + page(6) + " for it. Also [1] " + page(1) + " and [2] " + page(2) + ".\n";
        assertSame(noList, ReportBasis.ownList(noList, numbers(), Map.of(), Set.of()).text(), "a line outside the writer's own list is not read as one");
    }

    @Test void onlyWhatTheCiteCheckTakesForACitationIsRenumberedNeverCodeAPictureOrALink() {
        String head = "\n## Sources\n\n[1] " + page(1) + "\n[2] " + page(2) + "\n[3] " + page(6) + "\n";
        String text = "## Answer\n\nIt holds [3]. The result is in `content[3]` and in ``x[3]``.\n\n```\nargs = items[3]\n```\n\n![a picture [3]](/images/x.png)\n\n"
                + "See the [spec][3], [3](" + page(1) + ") and [the page [3]](" + page(2) + ").\n\n[3]: " + page(6) + "\n" + head;
        String got = ReportBasis.ownList(text, numbers(), Map.of(), Set.of()).text();
        assertEquals(text.replace("It holds [3].", "It holds [6].").replace("\n[3] " + page(6) + "\n", "\n[6] " + page(6) + "\n"), got,
                "the citation and the list's own line; not code, a block of code, a picture's words, a reference link's label, a link's words or a link's definition");
        // the forms a list line takes, and the cite check's marks in full-width digits and with a comma
        assertEquals("It holds [6] and ［６］ and [6, 7].\n\n**Sources:**\n\n- [1]: [One](" + page(1) + ")\n- [2]: [Two](" + page(2) + ")\n- [6]: [The page](" + page(6) + ")\n",
                ReportBasis.ownList("It holds [3] and ［３］ and [3, 7].\n\n**Sources:**\n\n- [1]: [One](" + page(1) + ")\n- [2]: [Two](" + page(2) + ")\n- [3]: [The page](" + page(6) + ")\n", numbers(), Map.of(), Set.of()).text());
        assertEquals("It holds [6] and [6].", ReportBasis.ownList("It holds [3] and [3, 6].\n## References\n[1] " + page(1) + "\n[2] " + page(2) + "\n[3] " + page(6), numbers(), Map.of(), Set.of()).text().split("\n")[0], "a number said twice inside one mark, once");
    }

    @Test void aRunWhoseWritersOwnListCalledANumberAnotherPageCitesAndLinksThePageItListed(@TempDir Path tmp) throws Exception {
        // the writer cited [3] for the gears and listed [3] as the gears' page, which the references number [1]; its [1] and [2] agree
        Researcher.Result r = run(tmp.resolve("lib"), "- **The gears**: they were cut by hand with files [3].\n- **The wreck**: it lies off the north-east coast [2].\n- **Both**: the gears came up from the wreck [3][2].", "[1] " + GEARS + "\n[2] " + WRECK + "\n[3] " + GEARS);
        assertTrue(r.done(), r.summary());
        String answer = r.answer();
        assertTrue(answer.startsWith("## Answer\n\n- **The gears**: they were cut by hand with files [1]. — [page](" + GEARS + ")\n- **The wreck**: it lies off the north-east coast [2]. — [page](" + WRECK + ")\n- **Both**: the gears came up from the wreck [1][2]. — [page](" + GEARS + ")\n"), "each claim cites and links its own page: " + answer);
        assertTrue(answer.contains("## Sources\n\n[1] " + GEARS + "\n[2] " + WRECK + "\n[1] " + GEARS + "\n"), "the list's own lines, renumbered with the rest: " + answer);
        assertTrue(answer.contains("- citations: the writer's own list called [3] the page that is reference [1]: its citations of [3] were renumbered [1]\n"), answer);
        assertTrue(answer.contains("## References\n\n[1] " + GEARS + "\n[2] " + WRECK + "\n"), "the references as they were: " + answer);
        assertTrue(r.log().contains("checks: 1 line(s) — 0 number(s), 0 name(s), 0 quotation(s) unbacked, 0 retracted source(s) cited, 1 citation number(s) renumbered by the writer's own list"), "the checks' count holds the line: " + r.log());
        // the writer's own numbering 1, 2 for pages the references number 2, 1, with citations by the numbers it was handed: nothing is moved
        Researcher.Result own = run(tmp.resolve("lib2"), "[1] " + WRECK + "\n[2] " + GEARS);
        assertTrue(own.answer().startsWith("## Answer\n\n- **The gears**: they were cut by hand with files [1]. — [page](" + GEARS + ")"), own.answer());
        assertFalse(own.answer().contains("citations: the writer's own list"), own.answer());
    }

    /** The report of {@link #run} with a list that agrees, as the tree wrote it before the writer's own list was read (2026-12-06). */
    static final String AGREES = ""
            + "## Answer\n"
            + "\n"
            + "- **The gears**: they were cut by hand with files [1]. — [page](https://example.org/gears)\n"
            + "- **The wreck**: it lies off the north-east coast [2]. — [page](https://example.org/wreck)\n"
            + "- **Both**: the gears came up from the wreck [1][2]. — [page](https://example.org/gears)\n"
            + "\n"
            + "## Sources\n"
            + "\n"
            + "[1] https://example.org/gears\n"
            + "[2] https://example.org/wreck\n"
            + "\n"
            + "## Caveats\n"
            + "\n"
            + "two sources\n"
            + "\n"
            + "## Checks\n"
            + "\n"
            + "- topic: the write-up was not checked against the question (the judge's reply held no verdict; it began: FALLBACK PROSE: the gears were cut by hand (https://example.org/gears).). The review checks it before it reads any claim out of this report.\n"
            + "\n"
            + "The write-up against the evidence it was written from, mechanically. A number with a unit, a licence, a CVE id or a quotation that no note or source read this run states is listed here, a figure the check could not settle is named and left as written, and a figure only a source the sentence does not cite states is named with that source and left as written; a book in a table that no catalogue returned this run is named; a cited paper Crossref lists as retracted is named. Read these before the prose.\n"
            + "\n"
            + "- basis link: 3 lines of the answer named a thing with a source and no link; the source's address is now the link on the line\n"
            + "- basis checked-by: the report has no section 'How each point was checked', so what it says of the ask's points is as read, not as looked at\n"
            + "\n"
            + "\n"
            + "## Evidence\n"
            + "\n"
            + "| claim | source | quote |\n"
            + "|---|---|---|\n"
            + "| the gears were cut by hand with files | [1] | the gears were cut by hand with files |\n"
            + "| the wreck lies off the north-east coast | [2] | the wreck lies off the north-east coast |\n"
            + "\n"
            + "\n"
            + "## References\n"
            + "\n"
            + "[1] https://example.org/gears\n"
            + "[2] https://example.org/wreck\n"
            + "\n"
            + "2 source(s), 1 independent (copies of one text count once, a source that cites another adds nothing to it, and the pages of one publisher count once).\n"
            + "cite-check: 0 cited sentence(s) read against their source — 0 supported, 0 not supported (marked), 0 undecidable from the excerpt; 3 parenthetical(s) named no source (an aside, not a citation, counts here); 2 reference(s).\n"
            + "\n"
            + "\n"
            + "## Languages of the sources\n"
            + "\n"
            + "English 2 (notes per language).";
}
