package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Names that sound alike (0.8.5, {@link NameSounds}): a name typed in a search, of five letters or more, finds the entries that hold the
 * same name spelt another way, given apart from the hits, three names at most, the commonest first, each as the library writes it; only
 * what has the same first letter and the same sound or spelling, and only a word the library itself writes as a name. Made-up names.
 */
class NameSoundsTest {
    private static final ObjectMapper M = new ObjectMapper();

    static final String STEVENSON = "F-0001-the-stevenson-lighthouses", ENGINE = "F-0002-the-heron-engine-and-its-lighthouse-lamp", LINE = "F-0003-the-marsh-lane-line",
            BOTH = "F-0004-two-engineers", PIGMENT = "F-0005-grinding-pigment", DAVIES = "F-0013-ruth-davies-of-cardiff", DAVID = "F-0014-david-the-mason",
            BARKER = "F-0015-ann-barker-of-york", LETTERS = "F-0016-letters-between-the-engineers", RAILWAY = "I-0001-who-built-the-first-railway";

    @TempDir static Path home;
    /** The library the tests that only read share, made once. */
    private static LibraryStore shared;

    @BeforeAll
    static void build() throws Exception { shared = library(home.resolve("shared")); }

    static LibraryStore library(Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        claim(store, STEVENSON, "The Stevenson lighthouses", "Alder Stevenson kept the Kestrel Point light. The Stevenson family kept lighthouses for a century.");
        claim(store, ENGINE, "The Heron engine and its lighthouse lamp", "Wren Stephenson built the Heron engine; Corin Stephenson, her son, fitted a lighthouse lamp to it.");
        claim(store, LINE, "The Marsh Lane line", "Wren Stephenson and Corin Stephenson built the Marsh Lane line.", "engineering--rail");
        claim(store, BOTH, "Two engineers", "Stevenson built lighthouses and Stephenson built railways.");
        claim(store, PIGMENT, "Grinding pigment", "Grind the pigment with a glass muller; the muller is moved in circles.");
        claim(store, "F-0006-letters-of-karl-meier", "Letters of Karl Meier", "Karl Meier wrote to Anna Meier.");
        claim(store, "F-0007-the-mill-at-bonn", "The mill at Bonn", "The mill of Otto Meier, sold by Hans Meier.");
        claim(store, "F-0008-a-farm-by-the-river", "A farm by the river", "Paul Meier farmed it; Eva Meier kept it.");
        claim(store, "F-0009-the-bakery", "The bakery", "Jakob Mayer baked; Lena Mayer sold.");
        claim(store, "F-0010-the-printer", "The printer", "Franz Mayer printed it; Rosa Mayer bound it.");
        claim(store, "F-0011-the-inn", "The inn", "Georg Maier kept it with Ida Maier.");
        claim(store, "F-0012-a-ledger", "A ledger", "John Myer kept it with Ann Myer.");
        claim(store, DAVIES, "Ruth Davies of Cardiff", "Ruth Davies wrote; Tom Davies replied.");
        claim(store, DAVID, "The mason", "Old David cut stone; young David carved it.");
        claim(store, BARKER, "Ann Barker of York", "Ann Barker and Joe Barker kept the shop.");
        claim(store, LETTERS, "Letters between the engineers", "Stevenson wrote to Stephenson; Stephenson answered Stevenson.");
        for (int i = 1; i <= 3; i++) page(store, "https://example.org/letters/" + i, "Letters " + i, "Stevenson wrote to Stephenson; Stephenson answered Stevenson in letter " + i + ".");
        page(store, "https://example.org/heron", "The Heron engine", "Wren Stephenson built the Heron engine with Corin Stephenson.");
        store.write(new Investigation(RAILWAY, "Who built the first railway?", Finding.State.draft, "model:test", "2026-11-05T10:00:00Z", List.of(), List.of(),
                "## Question\n\nWho built the first railway?\n\n## Answer\n\nWren Stephenson, with her son Corin Stephenson.\n"));
        new LibrarianIndex(store, Embeddings.none()).rebuild();
        return store;
    }

    @Test
    void aNameFindsTheEntriesThatHoldItSpeltAnotherWayGivenApartFromTheHits() throws Exception {
        LibraryProtocol p = new LibraryProtocol(shared);
        JsonNode r = p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"claim\"}"));
        assertEquals(List.of(STEVENSON, BOTH, LETTERS), sorted(ids(r.path("hits"))), r.toString());
        JsonNode s = r.path("sounds_like").get(0);
        assertEquals("Stevenson", s.path("asked").asText());
        assertEquals(List.of("Stephenson"), texts(s.path("names")), "the name as the library writes it");
        assertEquals(List.of(ENGINE, LINE), sorted(ids(s.path("entries"))), "what holds Stephenson and not Stevenson, apart: " + r);
        assertEquals("Names that sound like “Stevenson”, given apart: Stephenson.", s.path("said").asText());
        assertEquals(s.path("said").asText(), r.path("sounds_like_said").asText());
        // an entry among the hits is never given apart too: with "lighthouse" the Heron engine holds a word of the search and is a hit
        JsonNode two = p.search(M.readTree("{\"query\":\"Stevenson lighthouse\",\"kind\":\"claim\"}"));
        assertTrue(ids(two.path("hits")).contains(ENGINE), two.toString());
        assertEquals(List.of(LINE), ids(two.path("sounds_like").get(0).path("entries")), two.toString());
        assertFalse(p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"claim\",\"cursor\":\"1\"}")).has("sounds_like"), "given with the first page only");
        // an entry that holds the name as typed is never given apart, on the first page of the hits or not
        JsonNode one = p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"claim\",\"k\":1}"));
        assertEquals(List.of(ENGINE, LINE), sorted(ids(one.path("sounds_like").get(0).path("entries"))), one.toString());
        JsonNode pages = p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"page\",\"k\":1}"));   // the hits of saved pages are cut to the page asked for
        assertEquals(List.of(pageName("https://example.org/heron")), ids(pages.path("sounds_like").get(0).path("entries")), pages.toString());
        // kept to the subject searched in, as the hits are
        JsonNode in = p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"claim\",\"subject\":\"people--names\"}"));
        assertEquals(List.of(ENGINE), ids(in.path("sounds_like").get(0).path("entries")), in.toString());
        JsonNode report = p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"report\"}"));
        assertEquals(List.of(RAILWAY), ids(report.path("sounds_like").get(0).path("entries")), "kept to the kind asked: " + report);
    }

    @Test
    void theSameFirstLetterAndTheExactSoundOrASpellingAndNothingElse() throws Exception {
        LibraryProtocol p = new LibraryProtocol(shared);
        // Davies is Davis spelt another way; David is another name, which only the approximate rules join to Davis
        JsonNode davis = p.search(M.readTree("{\"query\":\"Davis\",\"kind\":\"claim\"}"));
        assertEquals(List.of("Davies"), texts(davis.path("sounds_like").get(0).path("names")), davis.toString());
        assertEquals(List.of(DAVIES), ids(davis.path("sounds_like").get(0).path("entries")));
        // Barker is Parker by a spelling of names that writes b and p alike; another first letter is another name
        assertFalse(p.search(M.readTree("{\"query\":\"Parker\",\"kind\":\"claim\"}")).has("sounds_like"));
        assertTrue(NameSounds.alike("Ellis", "elys") && NameSounds.alike("Mueller", "muller") && NameSounds.alike("Stephenson", "stevenson") && NameSounds.alike("Kestrele", "kestrelle"));
        assertFalse(NameSounds.alike("Parker", "barker") || NameSounds.alike("Allen", "ellen") || NameSounds.alike("Davis", "david") || NameSounds.alike("Hale", "hail"));
    }

    @Test
    void onlyAWordTheLibraryWritesAsANameIsListedThreeAtMostTheCommonestFirst() throws Exception {
        LibraryProtocol p = new LibraryProtocol(shared);
        // a muller is a tool here, in small letters every time: not a spelling of Mueller
        assertFalse(p.search(M.readTree("{\"query\":\"Mueller\",\"kind\":\"claim\"}")).has("sounds_like"));
        // four spellings of Meyer, in three, two, one and one claims: the three commonest, the tie by spelling
        JsonNode meyer = p.search(M.readTree("{\"query\":\"Meyer\",\"kind\":\"claim\"}"));
        assertEquals(List.of("Meier", "Mayer", "Maier"), texts(meyer.path("sounds_like").get(0).path("names")), meyer.toString());
        assertEquals(LibrarianIndex.SOUNDS_ENTRIES, meyer.path("sounds_like").get(0).path("entries").size());
        // a link's path is in small letters whatever it names
        assertTrue(NameSounds.writtenAsName("stevenson", List.of("see example.org/alder-stevenson-house and alder-stevenson-house/plan", "Alder Stevenson wrote. Then Mary Stevenson left.")));
        assertFalse(NameSounds.writtenAsName("stevenson", List.of("Stevenson wrote. Then Mary Stevenson left the stevenson house.")), "once not at a sentence's start, once in small letters");
        assertEquals("Stevenson", NameSounds.writtenAs("stevenson", List.of("ALDER STEVENSON, ANN STEVENSON, JOHN STEVENSON; the son of Alder Stevenson")), "a form not all in capitals first");
    }

    @Test
    void onlyANameOfFiveLettersOrMoreTypedWithACapitalIsSoundedOut() {
        assertEquals(List.of("Ellis", "Stevenson", "Müller"), NameSounds.names("Ellis elys Elys USB Stevenson stevenson NATO Müller Ellis"));
        assertEquals(List.of(), NameSounds.names("Hale Hail Стивенсон 山田"), "four letters, and names in other alphabets, are not sounded out");
    }

    @Test
    void ordinarySearchGivesTheSameNamesWithTheFamilyModuleOff(@TempDir Path tmp) throws Exception {
        LibraryStore store = library(tmp);
        LibraryProtocol p = new LibraryProtocol(store);
        String on = p.search(M.readTree("{\"query\":\"Stevenson Meyer\",\"kind\":\"claim\"}")).path("sounds_like").toString();
        Profiles.disable(store, "genealogy");
        String off = new LibraryProtocol(store).search(M.readTree("{\"query\":\"Stevenson Meyer\",\"kind\":\"claim\"}")).path("sounds_like").toString();
        assertTrue(on.contains("Stephenson") && on.contains("Meier"), on);
        assertEquals(on, off);
    }

    @Test
    void theNamesThatSoundAlikeAreGivenOnEveryWayIn() throws Exception {
        LibraryStore store = shared;
        LibraryProtocol p = new LibraryProtocol(store);
        // the Search page, of one kind and of every kind in turn: one sentence for the name, each entry once, a link to it
        JsonNode claims = p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"claim\"}")), reports = p.search(M.readTree("{\"query\":\"Stevenson\",\"kind\":\"report\"}"));
        String page = Pages.soundsHtml(List.of(reports, claims, claims));
        assertEquals(1, page.split("Names that sound like “Stevenson”, given apart: Stephenson.", -1).length - 1, page);
        assertEquals(1, page.split("href=\"/entry/" + LINE + "\"", -1).length - 1, page);
        assertEquals("", Pages.soundsHtml(List.of(p.search(M.readTree("{\"query\":\"Parker\"}")))));
        JsonNode a = M.readTree("{\"sounds_like\":[{\"asked\":\"Meyer\",\"said\":\"s\",\"entries\":[{\"id\":\"F-1\"},{\"id\":\"F-2\"},{\"id\":\"F-3\"},{\"id\":\"F-4\"}]}]}"),
                b = M.readTree("{\"sounds_like\":[{\"asked\":\"Meyer\",\"said\":\"s\",\"entries\":[{\"id\":\"F-4\"},{\"id\":\"I-5\"},{\"id\":\"I-6\"}]}]}");
        assertEquals(List.of("F-1", "F-2", "F-3", "F-4", "I-5"), new ArrayList<>(LibraryProtocol.soundsLike(List.of(a, b)).get(0).entries().keySet()), "every kind's, each once, five at most");
        for (var q : List.of(Map.of("q", "Stevenson"), Map.of("q", "Stevenson", "kind", "claim"))) {
            String whole = Pages.search(store, p, Patrons.Patron.OWNER_WEB, q);
            assertTrue(whole.contains("Names that sound like “Stevenson”, given apart: Stephenson.") && whole.contains("href=\"/entry/" + LINE + "\""), q + ": " + whole);
            assertEquals(q.containsKey("kind") ? 0 : 1, whole.split("href=\"/entry/" + RAILWAY + "\"", -1).length - 1, q.toString());
        }
        // the terminal, with a kind and without
        for (String out : List.of(terminal(store, "search", "--claims", "Stevenson"), terminal(store, "search", "Stevenson"))) {
            assertTrue(out.contains("Names that sound like “Stevenson”, given apart: Stephenson.") && out.contains("- [" + LINE + "] The Marsh Lane line (finding)"), out);
            assertEquals(1, out.split(LINE, -1).length - 1, out);
        }
        // the chat's model: the tool's answer is the search's own, and its instructions say how to give the names
        Librarian lib = new Librarian(store, LibrarianChatTest.scripted(List.of(LibrarianChatTest.say("ok")), new ArrayList<>()), Librarian.person(), Librarian.Session.open(store));
        assertTrue(lib.systemPrompt().contains("sounds_like") && lib.systemPrompt().contains("whether one is the same person is for the person to judge"));
    }

    private static void claim(LibraryStore store, String id, String title, String body) throws Exception { claim(store, id, title, body, "people--names"); }

    private static void claim(LibraryStore store, String id, String title, String body, String subject) throws Exception {
        store.write(new Finding(id, title, List.of(subject), Finding.State.draft, Finding.ClaimType.extraction, Finding.Confidence.medium, "model:test",
                "2026-11-05T10:00:00Z", "2026-11-05", Finding.Volatility.stable, "", List.of(new Finding.Source("https://example.org/a", "n/a", "a page")), List.of(), null, body + "\n"));
    }

    /** A saved page as a capture writes it (its head, its name). */
    private static void page(LibraryStore store, String url, String title, String body) throws Exception {
        Path p = store.rawDir().resolve(pageName(url));
        Files.createDirectories(p.getParent());
        Files.writeString(p, "---\nurl: " + url + "\ntitle: " + title + "\nfetched_at: 2026-11-05T10:00:00Z\nfetched_by: test\n---\n" + body + "\n", StandardCharsets.UTF_8);
    }

    private static String pageName(String url) throws Exception {
        return "2026-11-05-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8)), 0, 6) + ".md";
    }

    private static List<String> ids(JsonNode array) { List<String> out = new ArrayList<>(); for (JsonNode n : array) out.add(n.path("id").asText()); return out; }

    private static List<String> texts(JsonNode array) { List<String> out = new ArrayList<>(); for (JsonNode n : array) out.add(n.asText()); return out; }

    private static List<String> sorted(List<String> l) { List<String> s = new ArrayList<>(l); s.sort(null); return s; }

    private static String terminal(LibraryStore store, String... words) {
        String[] a = new String[words.length + 1]; a[0] = "researchzosho"; System.arraycopy(words, 0, a, 1, words.length);
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        Remote.run(a, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8), Remote.local(store));
        return o.toString(StandardCharsets.UTF_8) + e.toString(StandardCharsets.UTF_8);
    }
}
