package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Three things a search says since 0.8.5 that it did not say before. Of three words or more, an entry that holds all but one of them
 * is marked {@code holds: "all but one"} and comes after the matches, before the entries that hold fewer: a short report that says
 * "schedule" four times ranked above a long one that holds "pottery" and "kiln". A word no entry holds is searched as the nearest
 * word one does, and the answer says so: "bookbindng" found nothing. And the list's first line says how many reports are about the
 * words and how many more mention them, where it said they all "hold" them, which a report found by meaning does not.
 */
class AllButOneAndInsteadTest {

    private static final ObjectMapper M = new ObjectMapper();

    static final String ALL = "I-0001-how-is-a-pottery-kiln-fired-on-a-schedule", TWO = "I-0002-how-hot-should-a-pottery-kiln-get",
            ONE = "I-0003-what-schedule-do-the-night-buses-keep", BINDING = "I-0004-which-tools-for-bookbinding", HAIL = "I-0005-the-hail-of-1844";

    static LibraryStore library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        report(store, ALL, "How is a pottery kiln fired on a schedule?", "## Answer\n\nA firing schedule ramps the kiln slowly to its peak.\n");
        report(store, TWO, "How hot should a pottery kiln get?", "## Answer\n\nStoneware glazes mature between 1,200 and 1,300 degrees. An electric one reaches that in eight to ten hours; "
                + "the last hundred degrees are climbed slowly, and it is left closed while it cools so that the glaze does not craze.\n\n## Loading\n\n"
                + "Pieces stand a finger's width apart, on shelves washed against drips, with the tallest at the back.\n");
        report(store, ONE, "What schedule do the night buses keep?", "## Answer\n\nThe winter schedule runs every forty minutes; the summer schedule every twenty; the holiday schedule hourly.\n");
        report(store, BINDING, "Which tools does a beginner need for bookbinding?", "## Answer\n\nA bone folder, an awl and linen thread.\n");
        report(store, HAIL, "What did the hail of 1844 break?", "## Answer\n\nEvery pane of glass on the north side of the valley, and the roof of the brick kiln.\n");
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return store;
    }

    private static void report(LibraryStore store, String id, String question, String body) throws Exception {
        store.write(new Investigation(id, question, Finding.State.draft, "model:test", "2026-11-0" + id.charAt(5) + "T10:00:00Z", List.of(), List.of(),
                "## Question\n\n" + question + "\n\n" + body));
    }

    private static List<String> ids(JsonNode array) { List<String> out = new ArrayList<>(); for (JsonNode n : array) out.add(n.path("id").asText()); return out; }

    @Test
    void ofThreeWordsWhatHoldsAllButOneComesAfterTheMatchesAndBeforeTheRest(@TempDir Path tmp) throws Exception {
        LibraryProtocol p = new LibraryProtocol(library(tmp));
        JsonNode hits = p.search(M.readTree("{\"query\":\"pottery kiln schedule\",\"kind\":\"report\"}")).path("hits");
        assertEquals(List.of(ALL, TWO), ids(hits).subList(0, 2), hits.toString());
        assertTrue(ids(hits).indexOf(ONE) > 1, "one word of three after: " + hits);
        assertEquals("words", hits.get(0).path("match").asText());
        assertEquals("partly", hits.get(1).path("match").asText(), "match is as it was: anything that holds only some of the words");
        assertEquals("all but one", hits.get(1).path("holds").asText(), hits.get(1).toString());
        assertFalse(hits.get(ids(hits).indexOf(ONE)).has("holds"), "one word of three: " + hits);
        JsonNode list = p.reports(M.readTree("{\"words\":\"pottery kiln schedule\"}"));
        assertEquals(List.of(ALL), ids(list.path("reports")));
        assertEquals(TWO, ids(list.path("partly")).get(0), "all but one first among those that hold only some: " + list.path("partly"));
        assertTrue(ids(list.path("partly")).contains(ONE));
        assertEquals("all but one", list.path("partly").get(0).path("holds").asText());
        // two words: every word or partly, no tier between
        for (JsonNode h : p.search(M.readTree("{\"query\":\"kiln schedule\",\"kind\":\"report\"}")).path("hits")) assertFalse(h.has("holds"), h.toString());
    }

    @Test
    void aWordNoEntryHoldsIsSearchedAsTheNearestOneThatOneDoesAndTheAnswerSaysSo(@TempDir Path tmp) throws Exception {
        LibraryProtocol p = new LibraryProtocol(library(tmp));
        JsonNode r = p.search(M.readTree("{\"query\":\"bookbindng tools\",\"kind\":\"report\"}"));
        assertEquals(BINDING, r.path("hits").get(0).path("id").asText(), r.toString());
        assertEquals("words", r.path("hits").get(0).path("match").asText());
        assertEquals("bookbindng", r.path("instead").get(0).path("asked").asText());
        assertEquals("bookbinding", r.path("instead").get(0).path("used").asText());
        assertEquals("other words", r.path("instead").get(0).path("by").asText(), "what says it is the word meant: an entry holds it with the search's other word");
        assertEquals("No entry holds “bookbindng”: searched for “bookbinding” instead, which goes with your other words.", r.path("instead_said").asText());
        JsonNode list = p.reports(M.readTree("{\"words\":\"bookbindng tools\"}"));
        assertEquals(List.of(BINDING), ids(list.path("reports")), list.toString());
        assertEquals("bookbindng tools", list.path("words").asText(), "the words as asked");
        assertEquals(r.path("instead_said").asText(), list.path("instead_said").asText(), "the list says it as the search does");
        // a word some entry holds is never replaced; a word of three letters, or not of Latin letters, is not either
        for (String q : List.of("hail", "kln", "гончар")) assertFalse(p.search(M.readTree("{\"query\":\"" + q + "\"}")).has("instead"), q);
        assertEquals(1, LibrarianIndex.edits("schedlue", "schedule"), "two letters swapped are one edit");
        assertEquals(1, LibrarianIndex.edits("sourdogh", "sourdough"));
    }

    @Test
    void besideWordsThatFindEntriesAWordIsSearchedAsAnotherOnlyWhenAnEntryHoldsThemTogether(@TempDir Path tmp) throws Exception {
        LibraryProtocol p = new LibraryProtocol(library(tmp));
        // "grass" is in no entry and one letter from "glass", which only the report on the hail holds, and that report does not say "schedule":
        // searched as "glass" it would bring an entry the other word does not go with ("raising" as "rising" brought bread into a search on rents)
        JsonNode r = p.search(M.readTree("{\"query\":\"grass schedule\"}"));
        assertFalse(r.has("instead"), "left as asked: " + r);
        assertFalse(p.reports(M.readTree("{\"words\":\"grass schedule\"}")).has("instead"), "the list as the search");
        // beside a word the hail report holds too, it is searched as the nearest word, and the answer says so; alone (0.8.5) nothing checks
        // the nearest word, so it is only offered and the search goes on as typed ("medieval" had been searched as "medical")
        assertEquals("glass", p.search(M.readTree("{\"query\":\"grass valley\"}")).path("instead").get(0).path("used").asText());
        JsonNode alone = p.search(M.readTree("{\"query\":\"grass\"}"));
        assertFalse(alone.has("instead"), alone.toString());
        assertEquals("glass", alone.path("offered").get(0).path("offered").asText(), alone.toString());
        assertEquals("No entry holds “grass”. Did you mean “glass”?", alone.path("offered_said").asText());
        // the desk too, said in its answer: a question's word beside at least half of its other words in one entry
        JsonNode desk = p.ask(M.readTree("{\"question\":\"which tools for bookbindng\"}"));
        assertEquals("bookbinding", desk.path("instead").get(0).path("used").asText(), desk.toString());
        assertEquals("No entry holds “bookbindng”: searched for “bookbinding” instead, which goes with your other words.", desk.path("instead_said").asText());
        assertEquals(BINDING, desk.path("entries").get(0).path("id").asText(), desk.toString());
        assertFalse(p.ask(M.readTree("{\"question\":\"which grass schedule\"}")).has("instead"), "a word that goes with none of the others is left as asked");
    }

    @Test
    void aWordOnlyOfferedIsOneStepFromItsSearchOnEveryWayIn(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode r = p.search(M.readTree("{\"query\":\"grass\",\"kind\":\"report\"}"));
        assertEquals("glass", LibraryProtocol.withOffered("grass", r.path("offered")));
        // the Search page and the Reports page: the sentence and a link that makes the search with the word offered
        String page = Pages.offeredHtml(r, "/search?q=", "grass", "&kind=report");
        assertTrue(page.contains("No entry holds “grass”. Did you mean “glass”?") && page.contains("href=\"/search?q=glass&kind=report\""), page);
        String reports = Pages.offeredHtml(p.reports(M.readTree("{\"words\":\"grass\"}")), ReportsPage.PATH + "?q=", "grass", "");
        assertTrue(reports.contains("href=\"" + ReportsPage.PATH + "?q=glass\""), reports);
        assertEquals("", Pages.offeredHtml(p.search(M.readTree("{\"query\":\"glass\"}")), "/search?q=", "glass", ""), "nothing offered for a word held");
        // the terminal: the sentence and the command to type
        assertTrue(terminal(store, "search", "grass").contains("No entry holds “grass”. Did you mean “glass”? To search for it: researchzosho search glass"), terminal(store, "search", "grass"));
        assertTrue(terminal(store, "reports", "grass").contains("To list by it: researchzosho reports glass"), terminal(store, "reports", "grass"));
        // the chat's model: told it may search the word offered and must say so
        Librarian lib = new Librarian(store, LibrarianChatTest.scripted(List.of(LibrarianChatTest.say("ok")), new ArrayList<>()), Librarian.person(), Librarian.Session.open(store));
        assertTrue(lib.systemPrompt().contains("I searched Y, which the library offered"), "the chat's instructions say how to take an offer");
    }

    @Test
    void theListSaysHowManyReportsAreAboutTheWordsAndHowManyMoreMentionThem(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        String both = terminal(store, "reports", "kiln");
        assertTrue(both.contains("2 reports are about \"kiln\", 1 more mentions it"), "two questions hold kiln, and one more report's answer: " + both);
        LibraryProtocol p = new LibraryProtocol(store);
        JsonNode list = p.reports(M.readTree("{\"words\":\"kiln\"}"));
        assertEquals(2, list.path("about_total").asInt(), list.toString());
        assertEquals(1, list.path("mentions_total").asInt());
        // only the half there is: "schedule" is in two questions and no other report; "glaze" in one report's answer only
        JsonNode schedule = p.reports(M.readTree("{\"words\":\"schedule\"}")), glaze = p.reports(M.readTree("{\"words\":\"glaze\"}"));
        assertEquals("2 reports are about \"schedule\"", Remote.aboutAndMentions(schedule.path("about_total").asInt(), schedule.path("mentions_total").asInt(), "schedule"));
        assertEquals("1 report mentions \"glaze\"", Remote.aboutAndMentions(glaze.path("about_total").asInt(), glaze.path("mentions_total").asInt(), "glaze"));
        assertEquals("2 reports are about “kiln”; 1 more mentions it.", ReportsPage.aboutAndMentions(2, 1, "kiln"));
    }

    @Test
    void wordsThatStandTogetherRankAboveTheSameWordsApart(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        claim(store, "F-0001-a-north-roof-gives-less", "A north roof gives less", "A solar panel on a north roof gives a third less in winter than one on a south roof.");
        claim(store, "F-0002-output-in-winter", "Output in winter", "Solar output falls in winter. Solar gain through a window helps less than one panel would.");
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        JsonNode hits = new LibraryProtocol(store).search(M.readTree("{\"query\":\"solar panel\",\"kind\":\"claim\"}")).path("hits");
        assertEquals(List.of("F-0001-a-north-roof-gives-less", "F-0002-output-in-winter"), ids(hits), "both hold the two words; one holds them side by side: " + hits);
    }

    private static void claim(LibraryStore store, String id, String title, String body) throws Exception {
        store.write(new Finding(id, title, List.of("energy--solar"), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium, "model:test",
                "2026-11-05T10:00:00Z", "2026-11-05", Finding.Volatility.stable, "", List.of(new Finding.Source("https://example.org/a", "n/a", "a page")), List.of(), null, body + "\n"));
    }

    private static String terminal(LibraryStore store, String... words) {
        String[] a = new String[words.length + 1]; a[0] = "researchzosho"; System.arraycopy(words, 0, a, 1, words.length);
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        Remote.run(a, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8), Remote.local(store));
        return o.toString(StandardCharsets.UTF_8) + e.toString(StandardCharsets.UTF_8);
    }
}
