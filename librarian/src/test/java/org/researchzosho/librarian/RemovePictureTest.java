package org.researchzosho.librarian;

import org.researchzosho.files.DiskNames;
import org.researchzosho.files.OnDisk;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.lucene.store.Directory;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * remove takes a kept picture too (2026-12-06; the owner: "remove", then "a remove will show a 'image removed' image"). A picture nothing
 * shows is deleted whole: its row in the search index, its file when no other entry uses it, its entry. A picture something still shows
 * (a report, a claim, a conversation, a run still going, a place that cannot be read, a keep or a hand-out less than a minute ago, or
 * anything of these found by the look again just before the act) is replaced: its address shows the "Image removed" tile of the same
 * format, its entry is a note of the removal, its index row goes, and the library never keeps those bytes again. A removal that stops
 * part-way says what was not done, records it, and the same call finishes it. The waits on a held index and a held lock, pipes, files
 * past two gigabytes are in {@link RemovePictureGatesTest}.
 */
class RemovePictureTest {
    static final ObjectMapper M = new ObjectMapper();
    /** The stamps' clock: each picture a test keeps is kept two minutes before what follows ({@link #keep}). */
    static final AtomicLong TIME = new AtomicLong(1_800_000_000_000L);
    String home;

    @BeforeEach void isolate(@TempDir Path tmp) { home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate(); PictureStamps.CLOCK = TIME::get; }
    @AfterEach void restore() {
        Removal.betweenPlanAndAct = null; Removal.insideTheLock = null; Removal.beforeTheFile = null; PictureStamps.CLOCK = System::currentTimeMillis;
        LibrarianIndex.INLINE_MOST_BYTES = INLINE; IndexRewrites.duringRewrite = null; Removal.beforeTheIndex = null; LibrarianIndex.afterTheRow = null; Removal.beforeTheFile = null;
        Pages.STORE.remove(); Chrome.clear();
        System.setProperty("user.home", home); Config.invalidate();
    }

    /** A picture kept on the shelves, found through an engine at https://pictures.example/{@code seed}.png, titled {@code title}; then two minutes pass. */
    static Images.Kept keep(LibraryStore store, String title, String seed) throws Exception {
        Images.Kept k = Images.keepBytes(store, ImagesTest.square(seed), "image/png", title, "A picture of " + title + ".", "https://pictures.example/" + seed + ".png", "https://pictures.example/" + seed, "", Map.of(), "Brave");
        later();
        return k;
    }

    /** The bound under which a removal writes the index's files again inside its call, as the program has it. */
    static final long INLINE = LibrarianIndex.INLINE_MOST_BYTES;

    /** Two minutes on the stamps' clock: a keep or a hand-out before it is no longer "a moment ago". */
    static void later() { TIME.addAndGet(120_000); }

    static ObjectNode ask(String id, boolean dry) { ObjectNode a = M.createObjectNode().put("id", id).put("dry", dry); return RemovalTest.patron(a); }

    static boolean indexed(LibraryStore store, String words, String id) throws Exception {
        for (LibrarianIndex.Hit h : new LibrarianIndex(store).search(words, 20)) if (h.id().equals(id)) return true;
        return false;
    }

    static String fileName(Images.Kept k) { return k.file().substring(k.file().lastIndexOf('/') + 1); }

    /** The change log's last line. */
    static String lastChange(LibraryStore store) throws Exception { List<String> l = Files.readAllLines(Changes.file(store)); return l.get(l.size() - 1); }

    /** A report that shows the picture, as a run's write-up places it. */
    static void reportShows(LibraryStore store, Images.Kept k, String id) throws Exception {
        store.write(new Investigation(id, "Where is the Zatkin lighthouse?", Finding.State.accepted, "model:t", Instant.now().toString(), List.of(), List.of(),
                "## Answer\n\nIt stands on the point [1].\n\n![Zatkin lighthouse at dusk](" + k.url() + ")\n"));
    }

    static String replaced(Images.Kept k) { return "Replaced the kept picture " + k.id() + " with an \"Image removed\" picture: its address now shows \"Image removed\", and its entry is a note of the removal." + WORDS_GONE; }

    /** Where a removed picture's words are when the segments that held them were small: written out inside the call. */
    static final String WORDS_GONE = " Searches no longer find it, and its words are gone from the search index's files.";

    /** What the removal cannot reach in a report written by {@link #reportShows}: its own text names the picture's title. */
    static String titleStays(String report) { return " The text of the report " + report + " still names its title; it goes when you edit or remove it."; }

    @Test void aPictureNothingShowsIsDeletedWholeAndCanBeKeptAgain(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        assertTrue(Files.exists(k.raw()) && Images.kept(store, fileName(k)) != null && indexed(store, "Zatkin lighthouse", k.id()), "kept, on the shelves and in the index");
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode dry = p.remove(ask(k.id(), true));
        assertEquals("Delete the kept picture " + k.id() + " (Zatkin lighthouse at dusk): its entry on the shelves, its row and its words in the search index, and its file " + k.file() + ".", dry.path("plan").asText());
        assertEquals("Preview: the kept picture " + k.id() + " would be deleted, with its file. Nothing was done.", dry.path("summary").asText());
        assertFalse(dry.path("replaced").asBoolean(true)); assertTrue(dry.path("finished").asBoolean());
        assertTrue(Files.exists(k.raw()) && Images.kept(store, fileName(k)) != null && indexed(store, "Zatkin lighthouse", k.id()), "dry: nothing went");
        ObjectNode r = p.remove(ask(k.id().replaceFirst("\\.md$", ""), false));
        assertEquals("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", r.path("summary").asText());
        assertFalse(r.path("replaced").asBoolean(true)); assertTrue(r.path("finished").asBoolean());
        assertFalse(Files.exists(k.raw()), "the entry"); assertNull(Images.kept(store, fileName(k)), "the file");
        assertFalse(indexed(store, "Zatkin lighthouse", k.id()), "the index answers no more for it");
        assertTrue(lastChange(store).endsWith("\tpicture\t" + k.id() + "\tremoved\tby person; done: its row and its words in the search index, its file " + k.file() + " and its entry on the shelves"), lastChange(store));
        // nothing is remembered: the same picture is kept again later
        Images.Kept again = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        assertNotNull(again); assertTrue(Images.onShelves(store).stream().anyMatch(s -> s.id().equals(again.id())));
        // by its served address, as /images shows it
        Images.Kept other = keep(store, "Hollow Bay harbour", "harbour");
        assertEquals(List.of(other.id()), List.of(p.remove(ask(other.url(), false)).path("removed").get(0).asText()));
        assertFalse(Files.exists(other.raw()));
    }

    @Test void aPictureAReportShowsIsReplacedAndEveryPlaceStillShowsItsTile(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        reportShows(store, k, "I-0001-the-lighthouse");
        Path chat = Librarian.Session.dir(store); Files.createDirectories(chat);
        String said = "The lighthouse at dusk.\n\n![Zatkin lighthouse at dusk](" + k.url() + ")\n\nPicture: Zatkin lighthouse at dusk (kept as " + k.id() + ")";
        Files.writeString(chat.resolve("C-2026-12-01-09-30-00.jsonl"), M.createObjectNode().put("role", "assistant").put("content", said) + "\n");
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode dry = p.remove(ask(k.id(), true));
        assertEquals("Replace the kept picture " + k.id() + " (Zatkin lighthouse at dusk) with an \"Image removed\" picture: it is shown in the report I-0001-the-lighthouse and the conversation C-2026-12-01-09-30-00 (begun 2026-12-01); there it will show an \"Image removed\" picture from now on. Its entry becomes a note of the removal, and its row and its words go from the search index." + titleStays("I-0001-the-lighthouse"), dry.path("plan").asText());
        assertTrue(dry.path("replaced").asBoolean());
        assertEquals("Preview: the kept picture " + k.id() + " would be replaced by an \"Image removed\" picture, its address kept: it is shown in the report I-0001-the-lighthouse and the conversation C-2026-12-01-09-30-00 (begun 2026-12-01). Nothing was done.", dry.path("summary").asText());
        ObjectNode r = p.remove(ask(k.id(), false));
        assertEquals(replaced(k) + " This is recorded in the change log." + titleStays("I-0001-the-lighthouse"), r.path("summary").asText());
        assertTrue(r.path("replaced").asBoolean()); assertTrue(r.path("finished").asBoolean());
        // the address answers with the tile, in the format its name says
        byte[] now = Files.readAllBytes(Images.kept(store, fileName(k)));
        assertArrayEquals(RemovedTile.forName(fileName(k)), now); assertTrue(RemovedTile.is(now));
        assertEquals("png", Images.extension(null, now)); assertTrue(fileName(k).endsWith(".png"));
        // the entry is the note: none of the original's title, address, page, description or judgment
        String note = Files.readString(k.raw());
        assertTrue(note.contains("kind: " + Images.REMOVED_KIND) && note.contains("A kept picture, removed on "), note);
        for (String gone : List.of("Zatkin", "pictures.example", "A picture of", "verdict")) assertFalse(note.contains(gone), gone + " in " + note);
        // no longer listed among the kept pictures nor found by a search, after the index catches up or is built again too
        assertTrue(Images.onShelves(store).stream().noneMatch(s -> s.id().equals(k.id())), "/images lists it no more");
        assertFalse(indexed(store, "Zatkin lighthouse", k.id()));
        new LibrarianIndex(store).refresh(s -> { });
        assertFalse(indexed(store, "removed picture", k.id()), "the catch-up leaves the note out");
        new LibrarianIndex(store).rebuild();
        assertFalse(indexed(store, "removed picture", k.id()) || indexed(store, "Zatkin lighthouse", k.id()), "and so does a rebuild");
        assertTrue(lastChange(store).contains("\tpicture\t" + k.id() + "\tremoved\tby person, its address now shows 'Image removed'; it is shown in the report I-0001-the-lighthouse and the conversation C-2026-12-01-09-30-00 (begun 2026-12-01); done: its row and its words in the search index, its bytes remembered as removed, its file " + k.file() + " replaced by an \"Image removed\" picture and its entry, now a note of the removal"), lastChange(store));
        // the report's page, the conversation, the note's own page and an export still draw it: the tile, its words as text in the page's language
        Pages.STORE.set(store);
        String page = Pages.md(store.investigation("I-0001-the-lighthouse").body());
        assertTrue(page.contains("src=\"" + k.url() + "\"") && page.contains("alt=\"Image removed\"") && page.contains("<figcaption>Image removed</figcaption>"), page);
        assertTrue(Pages.md(said).contains("alt=\"Image removed\""), "the conversation");
        assertTrue(Pages.md(RawCapture.read(k.raw())[2]).contains("alt=\"Image removed\""), "the note's own page");
        Chrome.here("ja");
        assertTrue(Pages.md(store.investigation("I-0001-the-lighthouse").body()).contains("alt=\"画像は削除されました\""), "in the page's own language");
        Chrome.clear();
        ExportDoc d = ExportDoc.of("t", "en", "f", store.investigation("I-0001-the-lighthouse").body(), Map.of(), src -> Export.picture(store, src));
        ExportDoc.Image shown = (ExportDoc.Image) d.blocks.stream().filter(b -> b instanceof ExportDoc.Image).findFirst().orElseThrow();
        assertEquals("Image removed", shown.alt()); assertTrue(RemovedTile.is(shown.bytes()), "the export embeds the tile");
        // the same call again: removed already
        assertEquals(k.id() + " is a picture removed already: its address shows an \"Image removed\" picture, and its entry is a note of the removal.", assertThrows(ProtocolError.class, () -> p.remove(ask(k.id(), false))).getMessage());
    }

    @Test void theSameBytesMetAgainAfterAReplacementAreNeverKeptAgain(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        reportShows(store, k, "I-0001-the-lighthouse");
        assertTrue(new LibraryProtocol(store).remove(ask(k.id(), false)).path("replaced").asBoolean());
        byte[] bytes = ImagesTest.square("lighthouse");
        // a run, a document read in, the person's own picture: none keeps it
        Images.Removed byBytes = assertThrows(Images.Removed.class, () -> Images.keepBytes(store, bytes, "image/png", "The same", "Again.", "https://mirror.example/lighthouse.png", "https://mirror.example/", "", Map.of(), "Brave"));
        assertEquals(Images.REMOVED_SAID, byBytes.getMessage());
        assertThrows(Images.Removed.class, () -> Images.keepGiven(store, bytes, "image/png", "mine", "", ""));
        assertThrows(Images.Removed.class, () -> Images.keep(store, new Images.Found("https://mirror.example/x.png", "https://mirror.example/", "x", "Brave", 0, 0, ""), new Images.Fetched(bytes, "image/png"), "", "", null));
        assertThrows(Images.Removed.class, () -> Images.keep(store, new Images.Found(k.url(), "", "", "shelves", 0, 0, ""), "", ""), "nor handed out by its address");
        assertThrows(Images.Removed.class, () -> Images.bytesOf(store, k.url(), false), "its bytes are never read out as a picture's: a candidate, a reference");
        assertThrows(Images.Removed.class, () -> new RunPictures(store, l -> { }, (t, o) -> { }).referenceFor(k.id()), "nor named as a run's reference");
        // another picture from the same address the same day: that day's entry is the note, so it is not kept, and no file is left behind
        byte[] other = ImagesTest.square("another");
        assertThrows(Images.Removed.class, () -> Images.keepBytes(store, other, "image/png", "Other", "Other.", "https://pictures.example/lighthouse.png", "https://pictures.example/lighthouse", "", Map.of(), "Brave"));
        assertNull(Images.kept(store, Images.sha256(other).substring(0, 16) + ".png"), "no file left behind");
        // a run meets it among its candidates: passed over before any call, on its trace
        ImagesTest.seeingDefault();
        Images.Fetcher was = Images.FETCHER;
        Images.FETCHER = url -> new Images.Fetched(bytes, "image/png");
        List<ObjectNode> events = new ArrayList<>();
        try {
            RunPictures pictures = new RunPictures(store, l -> { }, (t, o) -> { if (t.equals("picture")) events.add(o); });
            List<RunPictures.Looked> looked = pictures.judgeAll("a lighthouse", List.of(new Images.Found("https://mirror.example/lighthouse.png", "https://mirror.example/", "A lighthouse", "Brave", 0, 0, "")), pictures.new Pass("a lighthouse"), l -> { });
            assertEquals(Images.REMOVED_SAID, looked.get(0).skipped()); assertNull(looked.get(0).judged());
            assertTrue(events.stream().anyMatch(o -> o.path("skipped").asText().equals(Images.REMOVED_SAID)), events.toString());
        } finally { Images.FETCHER = was; }
    }

    @Test void aPlaceThatCannotBeReadARunStillGoingOrAKeepAMomentAgoEachEndInTheReplacement(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibraryProtocol p = new LibraryProtocol(store);
        // kept a moment ago
        Images.Kept fresh = Images.keepBytes(store, ImagesTest.square("fresh"), "image/png", "Fresh", "Fresh.", "https://pictures.example/fresh.png", "", "", Map.of(), "Brave");
        assertEquals("Replace the kept picture " + fresh.id() + " (Fresh) with an \"Image removed\" picture: it was kept or handed out less than a minute ago, and something may be using it. Its entry becomes a note of the removal, and its row and its words go from the search index.", p.remove(ask(fresh.id(), true)).path("plan").asText());
        later();
        assertTrue(p.remove(ask(fresh.id(), true)).path("plan").asText().startsWith("Delete "), "a minute later, deleted");
        // handed to a run as its reference: in use again for a minute
        new RunPictures(store, l -> { }, (t, o) -> { }).referenceFor(fresh.id());
        assertTrue(p.remove(ask(fresh.id(), true)).path("plan").asText().contains("it was kept or handed out less than a minute ago"), "a hand-out is a stamp too");
        later();
        // a run still going that names it in its trace
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Path active = store.root().resolve("catalog").resolve("jobs").resolve("active"); Files.createDirectories(active);
        Files.writeString(active.resolve("J-0007.json"), "{\"job_id\":\"J-0007\",\"kind\":\"research\",\"state\":\"running\"}");
        Path trace = RunTrace.fileFor(store, "J-0007"); Files.createDirectories(trace.getParent());
        Files.writeString(trace, "{\"capture\":\"picture\",\"kept\":\"" + k.id() + "\",\"url\":\"" + k.url() + "\"}\n");
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().contains(": it is shown in the run J-0007, which may still be going: it is taken up again when the library's service next starts; there it will show"), "no service holds the library: it cannot be told");
        Files.delete(active.resolve("J-0007.json"));
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().startsWith("Delete "), "a run that ended and wrote no report holds nothing back");
        // a run that is no job, by its hold
        PictureStamps.Hold hold = PictureStamps.hold(store);
        hold.hold(k.id());
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().contains(": it is shown in a run that is still going (started "));
        hold.release();
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().startsWith("Delete "));
        // a place that cannot be read
        Files.createDirectories(store.findingsDir());
        Path claim = store.findingsDir().resolve("F-0009-the-locked-claim.md");
        Files.writeString(claim, "---\nid: F-0009-the-locked-claim\n---\n\nThe harbour has two piers.\n");
        assertTrue(OnDisk.file(claim).setReadable(false, false));
        try {
            assumeFalse(Files.isReadable(claim), "a process that reads every file (root) cannot be kept from one");
            String trace7 = " The trace of the run J-0007 (in catalog/traces) still names it, with what the run was told about it; the newest 50 traces are kept, so it goes as newer runs are traced, or when you delete its file.";
            assertEquals("Replace the kept picture " + k.id() + " (Zatkin lighthouse at dusk) with an \"Image removed\" picture: the claim F-0009-the-locked-claim could not be read (permission was refused), and it may show the picture. Its entry becomes a note of the removal, and its row and its words go from the search index." + trace7, p.remove(ask(k.id(), true)).path("plan").asText());
            ObjectNode r = p.remove(ask(k.id(), false));
            assertEquals(replaced(k) + " This is recorded in the change log." + trace7, r.path("summary").asText());
            assertTrue(r.path("finished").asBoolean() && r.path("replaced").asBoolean());
            assertEquals("[{\"kind\":\"claim\",\"id\":\"F-0009-the-locked-claim\",\"why\":\"permission was refused\"}]", r.path("picture").path("unreadable").toString());
        } finally { OnDisk.file(claim).setReadable(true, false); }
    }

    @Test void aHandOutOrANewPlaceBetweenThePlanAndTheActEndsInTheReplacement(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibraryProtocol p = new LibraryProtocol(store);
        // A1: a run keeps the same bytes from another address, and is handed the same entry
        Images.Kept a = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Removal.betweenPlanAndAct = () -> { try { Images.keepBytes(store, ImagesTest.square("lighthouse"), "image/png", "The same", "Again.", "https://mirror.example/lighthouse.png", "https://mirror.example/", "", Map.of(), "Brave"); } catch (IOException e) { throw new UncheckedIOException(e); } };
        ObjectNode r;
        try { r = p.remove(ask(a.id(), false)); } finally { Removal.betweenPlanAndAct = null; }
        assertEquals(replaced(a) + " It was replaced rather than deleted because it was kept or handed out again while the removal ran. This is recorded in the change log.", r.path("summary").asText());
        assertTrue(RemovedTile.is(Files.readAllBytes(Images.kept(store, fileName(a)))));
        // A2: the same picture from the same address the same day, through the keep a run's and the chat's pictures take
        Images.Kept b = keep(store, "Hollow Bay harbour", "harbour");
        Removal.betweenPlanAndAct = () -> { try { Images.keep(store, new Images.Found("https://pictures.example/harbour.png", "https://pictures.example/harbour", "Hollow Bay harbour", "Brave", 0, 0, ""), new Images.Fetched(ImagesTest.square("harbour"), "image/png"), "", "", null); } catch (IOException e) { throw new UncheckedIOException(e); } };
        try { r = p.remove(ask(b.id(), false)); } finally { Removal.betweenPlanAndAct = null; }
        assertTrue(r.path("replaced").asBoolean(), r.toString());
        // A3: a report that shows it is written (a run finishing)
        Images.Kept c = keep(store, "The ferry at the pier", "ferry");
        Removal.betweenPlanAndAct = () -> { try { reportShows(store, c, "I-0008-the-ferry"); } catch (Exception e) { throw new RuntimeException(e); } };
        try { r = p.remove(ask(c.id(), false)); } finally { Removal.betweenPlanAndAct = null; }
        assertEquals(replaced(c) + " It was replaced rather than deleted because since the removal began, it is shown in the report I-0008-the-ferry. This is recorded in the change log.", r.path("summary").asText(), "its report's text names another title: nothing of this picture's stays in it");
        // and after the index row went, just before the file
        Images.Kept d = keep(store, "The pier at noon", "pier");
        Removal.beforeTheFile = () -> { try { reportShows(store, d, "I-0009-the-pier"); } catch (Exception e) { throw new RuntimeException(e); } };
        try { r = p.remove(ask(d.id(), false)); } finally { Removal.beforeTheFile = null; }
        assertTrue(r.path("replaced").asBoolean() && r.path("summary").asText().contains("because since the removal began, it is shown in the report I-0009-the-pier"), r.toString());
        assertTrue(RemovedTile.is(Files.readAllBytes(Images.kept(store, fileName(d)))));
    }

    @Test void twoEntriesOnOneFile(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Path twin = store.rawDir().resolve("2026-12-05-0123456789ab.md");
        Files.copy(k.raw(), twin);   // a second entry that holds the same file, as one kept before the hash was read would
        LibraryProtocol p = new LibraryProtocol(store);
        assertEquals("Delete the kept picture " + k.id() + " (Zatkin lighthouse at dusk): its entry on the shelves and its row and its words in the search index. Its file " + k.file() + " stays: 2026-12-05-0123456789ab.md uses it too.", p.remove(ask(k.id(), true)).path("plan").asText());
        ObjectNode r = p.remove(ask(k.id(), false));
        assertEquals("Deleted the kept picture " + k.id() + "; its file stays, since another entry uses it. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", r.path("summary").asText());
        assertNotNull(Images.kept(store, fileName(k))); assertTrue(Files.exists(twin)); assertFalse(Files.exists(k.raw()));
        // the other entry, shown in a report while a third uses the file too: its entry goes, the bytes stay
        reportShows(store, k, "I-0001-the-lighthouse");
        Path third = store.rawDir().resolve("2026-12-04-0123456789ac.md");
        Files.copy(twin, third);
        String plan = p.remove(ask("2026-12-05-0123456789ab.md", true)).path("plan").asText();
        assertTrue(plan.startsWith("Replace ") && plan.endsWith(" Its file " + k.file() + " stays as it is: 2026-12-04-0123456789ac.md uses it too, and its address shows the picture until the last entry that uses the file is removed." + titleStays("I-0001-the-lighthouse")), plan);
        r = p.remove(ask("2026-12-05-0123456789ab.md", false));
        assertEquals("Replaced the kept picture 2026-12-05-0123456789ab.md: its entry is a note of the removal, and its file stays as it is, since another entry uses it. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log." + titleStays("I-0001-the-lighthouse"), r.path("summary").asText());
        assertFalse(RemovedTile.is(Files.readAllBytes(Images.kept(store, fileName(k)))), "the bytes stay while an entry uses them");
        assertFalse(Files.readString(twin).contains("/images/"), "the note names no address that still shows the picture");
        // the last entry that uses them: the bytes are replaced with it
        r = p.remove(ask("2026-12-04-0123456789ac.md", false));
        assertEquals("Replaced the kept picture 2026-12-04-0123456789ac.md with an \"Image removed\" picture: its address now shows \"Image removed\", and its entry is a note of the removal. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log." + titleStays("I-0001-the-lighthouse"), r.path("summary").asText());
        assertTrue(RemovedTile.is(Files.readAllBytes(Images.kept(store, fileName(k)))), "the last entry's removal replaces the bytes");
    }

    @Test void aPartWayReplacementIsFinishedByTheSameCall(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        reportShows(store, k, "I-0001-the-lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        Path shelves = store.rawDir();
        assertTrue(OnDisk.file(shelves).setWritable(false, false));
        ObjectNode r;
        try {
            assumeFalse(Files.isWritable(shelves), "a process that writes every folder (root) cannot be kept from one");
            r = p.remove(ask(k.id(), false));
        } finally { OnDisk.file(shelves).setWritable(true, false); }
        assertEquals("The kept picture " + k.id() + " was not fully replaced. Done: its row and its words in the search index, its bytes remembered as removed and its file " + k.file() + " replaced by an \"Image removed\" picture. Not done: its entry on the shelves, to be made a note of the removal (permission was refused). Run the same call again once that is put right. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log." + titleStays("I-0001-the-lighthouse"), r.path("summary").asText());
        assertFalse(r.path("finished").asBoolean(true)); assertTrue(r.path("replaced").asBoolean());
        assertTrue(RemovedTile.is(Files.readAllBytes(Images.kept(store, fileName(k)))) && Files.readString(k.raw()).contains("kind: image\n"));
        assertTrue(lastChange(store).contains("\tpartly removed\t"), lastChange(store));
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().contains(": its replacement by an \"Image removed\" picture was begun and not finished; it is shown in the report I-0001-the-lighthouse;"), "the plan says the replacement is finished");
        ObjectNode again = p.remove(ask(k.id(), false));
        assertEquals(replaced(k) + " This is recorded in the change log." + titleStays("I-0001-the-lighthouse"), again.path("summary").asText());
        assertTrue(Files.readString(k.raw()).contains("kind: " + Images.REMOVED_KIND));
        assertTrue(lastChange(store).contains("its file " + k.file() + " already showed \"Image removed\""), lastChange(store));
    }

    @Test void anIndexThatRefusesLeavesEverythingAndTheSameCallThenFinishesIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        Path index = store.luceneDir();
        assertTrue(OnDisk.file(index).setWritable(false, false) && OnDisk.file(index).setExecutable(false, false));
        ObjectNode r;
        try {
            assumeFalse(Files.isWritable(index), "a process that writes every folder (root) cannot be kept from one");
            r = p.remove(ask(k.id(), false));
        } finally { OnDisk.file(index).setExecutable(true, false); OnDisk.file(index).setWritable(true, false); }
        String said = r.path("summary").asText();
        assertTrue(said.startsWith("The kept picture " + k.id() + " was not removed: its row in the search index could not be removed (") && said.endsWith("), and nothing was done. Run the same call again once that is put right."), said);
        assertFalse(r.toString().contains("Exception"), "no exception's name: " + r);
        assertEquals("index_refused", r.path("stopped").asText()); assertFalse(r.path("finished").asBoolean(true));
        assertTrue(Files.exists(k.raw()) && Images.kept(store, fileName(k)) != null && indexed(store, "Zatkin lighthouse", k.id()), "the entry, the file and the row are all there");
        assertFalse(Files.exists(Changes.file(store)), "no change line: nothing was done");
        assertEquals("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", p.remove(ask(k.id(), false)).path("summary").asText(), "the same call finishes it");
    }

    @Test void aFileFolderThatRefusesIsSaidRecordedAndFinishedByTheSameCall(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        Path images = Images.kept(store, fileName(k)).getParent();
        assertTrue(OnDisk.file(images).setWritable(false, false));
        ObjectNode r;
        try {
            assumeFalse(Files.isWritable(images), "a process that writes every folder (root) cannot be kept from one");
            r = p.remove(ask(k.id(), false));
        } finally { OnDisk.file(images).setWritable(true, false); }
        assertEquals("The kept picture " + k.id() + " was not fully removed. Done: its row and its words in the search index. Not done: its file " + k.file() + " (permission was refused); its entry on the shelves, kept so that the same call can finish the rest. Run the same call again once that is put right. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", r.path("summary").asText());
        assertTrue(Files.exists(k.raw()) && Images.kept(store, fileName(k)) != null);
        assertTrue(lastChange(store).endsWith("\tpicture\t" + k.id() + "\tpartly removed\tby person; done: its row and its words in the search index; not done: its file " + k.file() + " (permission was refused); its entry on the shelves, kept so that the same call can finish the rest"), lastChange(store));
        assertEquals("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", p.remove(ask(k.id(), false)).path("summary").asText());
    }

    @Test void anEntryThatCannotBeDeletedIsSaidAndTheSameCallFinishesSayingTheFileWasNotThere(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        Path shelves = store.rawDir();
        assertTrue(OnDisk.file(shelves).setWritable(false, false));
        ObjectNode r;
        try {
            assumeFalse(Files.isWritable(shelves), "a process that writes every folder (root) cannot be kept from one");
            r = p.remove(ask(k.id(), false));
        } finally { OnDisk.file(shelves).setWritable(true, false); }
        assertEquals("The kept picture " + k.id() + " was not fully removed. Done: its row and its words in the search index and its file " + k.file() + ". Not done: its entry on the shelves (permission was refused). Run the same call again once that is put right. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", r.path("summary").asText());
        ObjectNode dry = p.remove(ask(k.id(), true));
        assertEquals("Delete the kept picture " + k.id() + " (Zatkin lighthouse at dusk): its entry on the shelves and its row and its words in the search index. Its file " + k.file() + " is not there any more.", dry.path("plan").asText());
        ObjectNode again = p.remove(ask(k.id(), false));
        assertEquals("Deleted the kept picture " + k.id() + "; its file was not there. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", again.path("summary").asText());
        assertTrue(lastChange(store).endsWith("\tremoved\tby person; done: its row and its words in the search index and its entry on the shelves; its file " + k.file() + " was not there"), lastChange(store));
    }

    @Test void theFilesUsersAreReadOnceMoreJustBeforeItGoes(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Path twin = store.rawDir().resolve("2026-12-05-0123456789ab.md");
        Removal.beforeTheFile = () -> { try { Files.copy(k.raw(), twin); } catch (IOException e) { throw new UncheckedIOException(e); } };
        ObjectNode r;
        try { r = new LibraryProtocol(store).remove(ask(k.id(), false)); } finally { Removal.beforeTheFile = null; }
        assertEquals("Deleted the kept picture " + k.id() + "; its file stays, since another entry uses it. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", r.path("summary").asText());
        assertNotNull(Images.kept(store, fileName(k)), "the file another entry took up meanwhile stays");
        assertTrue(lastChange(store).endsWith("; its file " + k.file() + " stays: 2026-12-05-0123456789ab.md uses it"), lastChange(store));
    }

    @Test void aChangeLogThatCannotBeWrittenIsSaidAndNotClaimed(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Files.createDirectories(Changes.file(store));   // a folder where the log's file would be: no line can be written
        ObjectNode r = new LibraryProtocol(store).remove(ask(k.id(), false));
        assertEquals("Deleted the kept picture " + k.id() + " and its file." + WORDS_GONE + " The change log could not be written, so this is not recorded there.", r.path("summary").asText());
        assertTrue(Files.isDirectory(Changes.file(store)), "every other writer of the log is as it was: it says nothing and goes on");
    }

    @Test void aSecondRemovalFindsTheFirstsWorkDoneAndSaysSoWithNoChangeLine(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode[] other = {null};
        Removal.betweenPlanAndAct = () -> { Removal.betweenPlanAndAct = null; try { other[0] = p.remove(ask(k.id(), false)); } catch (IOException e) { throw new UncheckedIOException(e); } };
        ObjectNode r;
        try { r = p.remove(ask(k.id(), false)); } finally { Removal.betweenPlanAndAct = null; }
        assertEquals("Deleted the kept picture " + k.id() + " and its file. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", other[0].path("summary").asText());
        assertEquals("The kept picture " + k.id() + " was already removed; nothing was left to do.", r.path("summary").asText());
        assertEquals("already_removed", r.path("stopped").asText()); assertTrue(r.path("finished").asBoolean());
        assertEquals(1, Files.readAllLines(Changes.file(store)).stream().filter(l -> l.contains("\tpicture\t" + k.id() + "\tremoved\t")).count(), "one change line");
    }

    @Test void anAddressEndsWhereTheOwnersRuleSays(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = Images.keepBytes(store, ImagesTest.square("short"), "image/png", "Short", "A picture.", "https://x.example/1", "https://x.example/page", "", Map.of(), "Brave");
        later();
        LibraryProtocol p = new LibraryProtocol(store);
        Files.createDirectories(store.findingsDir());
        Path c = store.findingsDir().resolve("F-0101-other.md");
        String u = "https://x.example/1";
        // the reviewer's 25 forms (REVIEW-PEOPLE-c, probe W), each with the way it must go (true: the claim shows the picture), and two more
        Object[][] forms = {
                {"another address it is a prefix of", "source: https://x.example/10/report.html | 2026 | why", false},
                {"a claim's source line", "source: " + u + " | 2026-12-06 | the picture", true},
                {"a Markdown link", "[the picture](" + u + ")", true},
                {"a Markdown image", "![the picture](" + u + ")", true},
                {"a reference line", "[1]: " + u + "\n", true},
                {"a reference line with a title", "[1]: " + u + " \"the picture\"\n", true},
                {"an angle-bracket link", "<" + u + ">", true},
                {"a JSON string", "{\"url\":\"" + u + "\"}", true},
                {"end of sentence", "It was kept from " + u + ".", true},
                {"end of file, no newline", u, true},
                {"a trailing slash", u + "/", true},
                {"a fragment", u + "#top", true},
                {"a query", u + "?w=200", true},
                {"bold", "**" + u + "**", true},
                {"a table cell, no space", "|" + u + "|", true},
                {"a semicolon", u + "; and more", true},
                {"a colon", u + ": the source", true},
                {"an exclamation", u + "! yes", true},
                {"full-width parentheses", "出典（" + u + "）を参照。", true},
                {"a Japanese full stop", "出典は " + u + "。", true},
                {"a non-breaking space", u + " and more", true},
                {"invalid UTF-8 after", null, true},
                {"invalid UTF-8 before, space after", null, true},
                {"an HTML entity", "&lt;" + u + "&gt;", true},
                {"a comma, then more of an address", u + ",w_200/x.png", true},
                {"a full stop into a name", u + ".html", false},
                {"a slash into a path", u + "/report.html", false},
        };
        List<String> wrong = new ArrayList<>();
        for (Object[] f : forms) {
            String name = (String) f[0];
            if (f[1] != null) Files.writeString(c, "---\nid: F-0101-other\n---\n" + f[1]);
            else if (name.startsWith("invalid UTF-8 after")) Files.write(c, concat(("---\nid: F-0101-other\n---\nsee " + u).getBytes(StandardCharsets.UTF_8), new byte[]{(byte) 0xff, (byte) 0xfe, ' ', 'x'}));
            else Files.write(c, concat(concat("---\nid: F-0101-other\n---\n".getBytes(StandardCharsets.UTF_8), new byte[]{(byte) 0xc3, (byte) 0x28, (byte) 0xff}), (u + " x").getBytes(StandardCharsets.UTF_8)));
            boolean shown = p.remove(ask(k.id(), true)).path("plan").asText().contains("it is shown in the claim F-0101-other");
            if (shown != (Boolean) f[2]) wrong.add(name + ": " + (shown ? "shown" : "not shown"));
        }
        assertEquals(List.of(), wrong);
    }

    static byte[] concat(byte[] a, byte[] b) { byte[] o = Arrays.copyOf(a, a.length + b.length); System.arraycopy(b, 0, o, a.length, b.length); return o; }

    @Test void aNeedleAcrossAChunksEdgeIsFoundAndAnAddressEndIsReadAcrossIt(@TempDir Path tmp) throws Exception {
        Path f = tmp.resolve("long.md");
        // a scan reads CHUNK bytes and the few it carries over (the needle's length and two more): every place around the ends of the
        // first two reads, a needle starting before, across and after each
        String needle = "/images/0123456789abcdef.png";
        int carry = needle.length() + 2;
        for (int edge : new int[]{Removal.CHUNK + carry, 2 * Removal.CHUNK + carry}) {
            for (int start = edge - needle.length() - 2; start <= edge + 2; start++) {
                byte[] b = new byte[3 * Removal.CHUNK]; Arrays.fill(b, (byte) 'x');
                System.arraycopy(needle.getBytes(StandardCharsets.UTF_8), 0, b, start, needle.length());
                Files.write(f, b);
                assertTrue(Removal.holds(f, List.of(Removal.Needle.of(needle, false))), "starting at " + start + ", the edge at " + edge);
            }
        }
        byte[] none = new byte[3 * Removal.CHUNK]; Arrays.fill(none, (byte) 'x'); Files.write(f, none);
        assertFalse(Removal.holds(f, List.of(Removal.Needle.of(needle, false))));
        // an address that ends at or near an edge: what follows it is read with it, whichever read it falls in
        String web = "https://pictures.example/1.png";
        int webCarry = web.length() + 2;
        for (String after : List.of("0", " ", ".x", ". ", ".", "/", "/x", "#", "。")) {
            boolean whole = !after.equals("0") && !after.equals(".x") && !after.equals("/x");
            for (int edge : new int[]{Removal.CHUNK + webCarry, 2 * Removal.CHUNK + webCarry}) {
                for (int end = edge - 3; end <= edge + 1; end++) {
                    byte[] b = new byte[3 * Removal.CHUNK]; Arrays.fill(b, (byte) ' ');
                    int at = end - web.length();
                    System.arraycopy(web.getBytes(StandardCharsets.UTF_8), 0, b, at, web.length());
                    byte[] a = after.getBytes(StandardCharsets.UTF_8);
                    System.arraycopy(a, 0, b, end, a.length);
                    Files.write(f, after.equals(".") ? Arrays.copyOf(b, end + 1) : b);   // "." alone: the file ends there
                    assertEquals(whole, Removal.holds(f, List.of(Removal.Needle.of(web, true))), "followed by \"" + after + "\", ending at " + end + ", the edge at " + edge);
                }
            }
        }
        // and through a removal's plan: a claim whose /images/ line lies across the edge
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Files.createDirectories(store.findingsDir());
        Files.writeString(store.findingsDir().resolve("F-0300-long.md"), "x".repeat(Removal.CHUNK - 12) + "![the lighthouse](" + k.url() + ")\n");
        assertTrue(new LibraryProtocol(store).remove(ask(k.id(), true)).path("plan").asText().contains("it is shown in the claim F-0300-long"));
    }

    @Test void anIdThatIsNoKeptPictureIsRefusedAndAPageStays(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Path page = RawCapture.capture(store, "https://pages.example/lighthouse", "The lighthouse on the point was lit in 1911.", "The lighthouse", "test", "");
        String id = page.getFileName().toString();
        LibraryProtocol p = new LibraryProtocol(store);
        String said = id + " is a page or a document kept on the shelves, not a kept picture. remove takes a report (I-…), a claim (F-…) or a kept picture; what the shelves hold from the web or from a file stays, since a claim may rest on it.";
        assertEquals(said, assertThrows(ProtocolError.class, () -> p.remove(ask(id, false))).getMessage());
        String bare = id.replaceFirst("\\.md$", "");
        assertEquals(said.replaceFirst("^" + id, bare), assertThrows(ProtocolError.class, () -> p.remove(ask(bare, false))).getMessage(), "given without its .md, the same sentence");
        assertTrue(Files.exists(page), "the page stays");
        assertEquals("No entry has the id 2026-01-01-000000000000.md.", assertThrows(ProtocolError.class, () -> p.remove(ask("2026-01-01-000000000000.md", false))).getMessage());
        assertEquals("No entry has the id 2026-01-01-000000000000[2J.md.", assertThrows(ProtocolError.class, () -> p.remove(ask("2026-01-01-\u0000000000000000\u001b[2J.md", false))).getMessage(), "a NUL and an escape taken out");
        assertEquals("No entry has the id I-9999-ab.", assertThrows(ProtocolError.class, () -> p.remove(ask("I-9999-a\nb", false))).getMessage());
    }

    @Test void theCommandLineEndsWithZeroForADeletionOrAReplacementAndOneWhenSomethingWasNotDone(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        assertEquals(0, cli(store, k.id())[0]);
        assertFalse(Files.exists(k.raw()));
        // replaced: 0
        Images.Kept shown = keep(store, "Hollow Bay harbour", "harbour");
        reportShows(store, shown, "I-0001-the-harbour");
        Object[] r = cli(store, shown.id());
        assertEquals(0, r[0], (String) r[1]);
        assertTrue(((String) r[1]).startsWith("Replace the kept picture " + shown.id()) && ((String) r[1]).contains("Replaced the kept picture " + shown.id()), (String) r[1]);
        // nothing done (the removals' lock cannot be had: a folder where its file goes): 1
        Images.Kept stuck = keep(store, "The ferry at the pier", "ferry");
        Path lock = store.root().resolve("catalog").resolve(".lock-remove-picture");
        Files.deleteIfExists(lock); Files.createDirectories(lock);
        r = cli(store, stuck.id());
        assertEquals(1, r[0], (String) r[1]);
        assertTrue(((String) r[1]).contains("The kept picture " + stuck.id() + " was not removed: the lock that keeps two removals apart could not be taken ("), (String) r[1]);
        assertTrue(Files.exists(stuck.raw()));
        Files.delete(lock);
        // a part not done: 1
        Path images = Images.kept(store, fileName(stuck)).getParent();
        assertTrue(OnDisk.file(images).setWritable(false, false));
        try {
            assumeFalse(Files.isWritable(images), "a process that writes every folder (root) cannot be kept from one");
            r = cli(store, stuck.id());
        } finally { OnDisk.file(images).setWritable(true, false); }
        assertEquals(1, r[0], (String) r[1]);
        assertTrue(((String) r[1]).contains("The kept picture " + stuck.id() + " was not fully removed."), (String) r[1]);
    }

    @Test void whatTheRemovalCannotReachIsSaidAndAListOfPicturesFoundLosesItsWords(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        String web = "https://pictures.example/lighthouse.png";
        reportShows(store, k, "I-0001-the-lighthouse");   // names its title
        Files.createDirectories(store.findingsDir());
        Files.writeString(store.findingsDir().resolve("F-0005-the-light.md"), "---\nid: F-0005-the-light\n---\n\nThe light is white.\n\nsource: " + web + " | 2026-12-06 | the picture\n");   // names its address
        // the nightly backups: two hold it, the oldest does not
        Path backups = Backup.dir(store); Files.createDirectories(backups);
        for (String day : List.of("2026-12-03", "2026-12-04", "2026-12-05")) {
            try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(backups.resolve("lib-" + day + ".zip")))) {
                // by the names the library's backup writes: an encrypted library's on disk, sealed (DiskNames: the clear names of a plain one)
                z.putNextEntry(new ZipEntry(DiskNames.of(store.root()).disk(day.equals("2026-12-03") ? "raw/2026-12-01-000000000000.md" : "raw/" + k.id()))); z.write("x".getBytes(StandardCharsets.UTF_8)); z.closeEntry();
            }
        }
        // a run's trace that names it
        Path trace = RunTrace.fileFor(store, "J-0003"); Files.createDirectories(trace.getParent());
        Files.writeString(trace, "{\"capture\":\"picture\",\"image\":\"" + web + "\",\"title\":\"Zatkin lighthouse at dusk\"}\n");
        // a conversation's list of pictures found, the picture second of two
        Path chat = Librarian.Session.dir(store); Files.createDirectories(chat);
        Path list = chat.resolve("C-2026-12-01-09-30-00.jsonl.images");
        Files.writeString(list, "[{\"image\":\"https://pictures.example/other.png\",\"page\":\"https://pictures.example/other\",\"title\":\"Hollow Bay harbour\",\"source\":\"Brave\"},"
                + "{\"image\":\"" + web + "\",\"page\":\"https://pictures.example/lighthouse\",\"title\":\"Zatkin lighthouse at dusk\",\"source\":\"Brave\",\"caption\":\"The lighthouse\"}]");
        LibraryProtocol p = new LibraryProtocol(store);
        String rowSaid = "the list of pictures found in the conversation C-2026-12-01-09-30-00 (begun 2026-12-01)";
        String backupsSaid = "The library's nightly backups of 2026-12-04 and 2026-12-05 still hold the picture (in " + backups + "); 7 backups are kept, one a night, so the last of them goes on 2026-12-12, or now if you delete those files; a library restored from one of them has the picture again.";
        String textSaid = "The text of the report I-0001-the-lighthouse and the claim F-0005-the-light still name its title or its web address; they go when you edit or remove those.";
        String traceSaid = "The trace of the run J-0003 (in catalog/traces) still names it, with what the run was told about it; the newest 50 traces are kept, so it goes as newer runs are traced, or when you delete its file.";
        ObjectNode dry = p.remove(ask(k.id(), true));
        assertEquals("Replace the kept picture " + k.id() + " (Zatkin lighthouse at dusk) with an \"Image removed\" picture: it is shown in the report I-0001-the-lighthouse and the claim F-0005-the-light; there it will show an \"Image removed\" picture from now on. Its entry becomes a note of the removal, and its row and its words go from the search index."
                + " Its row in " + rowSaid + " is written again without its title and address. " + backupsSaid + " " + textSaid + " " + traceSaid, dry.path("plan").asText());
        assertEquals(List.of(backupsSaid, textSaid, traceSaid), M.convertValue(dry.path("picture").path("remains"), List.class));
        assertTrue(Files.readString(list).contains("Zatkin"), "dry: nothing written");
        ObjectNode r = p.remove(ask(k.id(), false));
        assertEquals(replaced(k) + " This is recorded in the change log. Its row in " + rowSaid + " was written again without its title and address. " + backupsSaid + " " + textSaid + " " + traceSaid, r.path("summary").asText());
        // the list keeps its order and the other picture, and holds nothing of this one
        JsonNode rows = M.readTree(Files.readString(list));
        assertEquals(2, rows.size());
        assertEquals("Hollow Bay harbour", rows.get(0).path("title").asText());
        assertTrue(rows.get(1).path("removed").asBoolean() && rows.get(1).path("image").asText().isEmpty(), rows.get(1).toString());
        assertFalse(rows.get(1).toString().contains("Zatkin") || rows.get(1).toString().contains("pictures.example/lighthouse"), rows.get(1).toString());
        // a later removal's plan says none of these that hold nothing of it: a picture nothing names anywhere
        Images.Kept other = keep(store, "Hollow Bay harbour at noon", "harbour");
        assertEquals("Delete the kept picture " + other.id() + " (Hollow Bay harbour at noon): its entry on the shelves, its row and its words in the search index, and its file " + other.file() + ".", p.remove(ask(other.id(), true)).path("plan").asText());
    }

    @Test void theIndexsFilesHoldNoneOfARemovedPicturesWordsWhenTheCallReturns(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        List<Images.Kept> others = new ArrayList<>();
        // nine others: one picture's row is a tenth of the segment, under the share of deleted rows at which Lucene merges a segment by itself
        for (String seed : List.of("harbour", "ferry", "pier", "dock", "quay", "buoy", "jetty", "slipway", "breakwater")) others.add(keep(store, "Hollow Bay " + seed, seed));
        // one segment holds them all, as an index that has been written for a while does
        try (Directory dir = LibrarianIndex.openDir(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(LibrarianIndex.analyzer()))) { w.forceMerge(1); }
        assertTrue(storedRows(store.luceneDir(), k.id()) > 0);
        // the control: a deletion alone leaves the row's stored words in the segment (on a copy)
        Path copy = tmp.resolve("index-copy"); Files.createDirectories(copy);
        try (var files = Files.list(store.luceneDir())) { for (Path f : files.toList()) if (!f.getFileName().toString().equals("write.lock")) Files.copy(f, copy.resolve(f.getFileName())); }
        try (Directory dir = LibrarianIndex.openDir(copy); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(LibrarianIndex.analyzer()))) { w.deleteDocuments(new Term("id", k.id()), new Term("parent", k.id())); }
        assertTrue(storedRows(copy, k.id()) > 0, "a deleted row's stored words stay in its segment until it is merged");
        // the removal: none of them when the call returns, and the others' rows stay
        ObjectNode removed = new LibraryProtocol(store).remove(ask(k.id(), false));
        assertEquals("Deleted the kept picture " + k.id() + " and its file." + WORDS_GONE + " This is recorded in the change log.", removed.path("summary").asText());
        assertEquals("gone", removed.path("index_words").asText(), "a small segment: written again inside the call");
        assertFalse(IndexRewrites.owed(store, k.id()), "and nothing is owed");
        assertEquals(0, storedRows(store.luceneDir(), k.id()), "no segment holds its row, deleted or not");
        for (Images.Kept o : others) assertTrue(indexed(store, o.found().title(), o.id()), "the others' rows stay: " + o.id());
        // the purge the probe times, on the copy whose row was deleted and not merged: a later removal finds and merges that segment too
        LibrarianIndex.purgeIn(copy, LibrarianIndex.analyzer(), k.id(), 5_000);
        assertEquals(0, IndexPurgeProbe.rows(copy, k.id()));
        for (Images.Kept o : others) assertEquals(1, IndexPurgeProbe.rows(copy, o.id()) > 0 ? 1 : 0, "the others stay in the copy: " + o.id());
    }

    /**
     * Ten more pictures kept and the index merged into one segment, as an index written for a while is: a row deleted from it stays in
     * its segment's files until the segment is written again (a segment that held one picture alone is dropped whole when it goes).
     */
    static void oneSegmentOfMany(LibraryStore store) throws Exception {
        for (String seed : List.of("dock", "quay", "buoy", "jetty", "slipway", "breakwater", "beacon", "mooring", "pontoon", "wharf")) keep(store, "Hollow Bay " + seed, seed);
        try (Directory dir = LibrarianIndex.openDir(store.luceneDir()); IndexWriter w = new IndexWriter(dir, new IndexWriterConfig(LibrarianIndex.analyzer()))) { w.forceMerge(1); }
    }

    /** The documents of an index folder, deleted or not, whose stored id or parent is {@code id}: what its files still hold of that row. */
    static int storedRows(Path folder, String id) throws Exception {
        int n = 0;
        try (Directory dir = LibrarianIndex.openDir(folder); DirectoryReader r = DirectoryReader.open(dir)) {
            for (LeafReaderContext leaf : r.leaves()) {
                StoredFields stored = leaf.reader().storedFields();
                for (int i = 0; i < leaf.reader().maxDoc(); i++) { Document d = stored.document(i); if (id.equals(d.get("id")) || id.equals(d.get("parent"))) n++; }
            }
        }
        return n;
    }

    @Test void aReplacementStoppedPartWayIsFinishedAsAReplacementAndIsNoKeptPictureMeanwhile(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");   // nothing shows it
        // a replacement stopped after its index row and its file: the entry still says it is a kept picture
        new LibrarianIndex(store).purge(k.id(), 5_000);
        Path file = Images.kept(store, fileName(k));
        Files.write(file, RemovedTile.forName(fileName(k)));
        assertTrue(OnDisk.file(k.raw()).setLastModified(System.currentTimeMillis() + 5_000), "the entry newer than the index: a catch-up would read it");
        assertTrue(Images.onShelves(store).isEmpty(), "not listed among the kept pictures");
        assertNull(Images.entryFor(store, k.url())); assertNull(Images.byHash(store, Images.sha256(ImagesTest.square("lighthouse"))));
        assertThrows(Images.Removed.class, () -> Images.bytesOf(store, k.id(), false), "not handed out by its entry");
        assertThrows(Images.Removed.class, () -> Images.keep(store, new Images.Found(k.url(), "", "", "shelves", 0, 0, ""), "", ""), "nor by its address");
        new LibrarianIndex(store).refresh(x -> { });
        assertFalse(indexed(store, "Zatkin lighthouse", k.id()), "not indexed by a catch-up");
        new LibrarianIndex(store).rebuild();
        assertFalse(indexed(store, "Zatkin lighthouse", k.id()), "nor by a rebuild");
        // the plan finishes it as a replacement, though nothing shows it
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode dry = p.remove(ask(k.id(), true));
        assertEquals("Replace the kept picture " + k.id() + " (Zatkin lighthouse at dusk) with an \"Image removed\" picture: its replacement by an \"Image removed\" picture was begun and not finished. Its entry becomes a note of the removal, and its row and its words go from the search index.", dry.path("plan").asText());
        assertTrue(dry.path("replaced").asBoolean());
        ObjectNode r = p.remove(ask(k.id(), false));
        assertEquals(replaced(k) + " This is recorded in the change log.", r.path("summary").asText());
        assertTrue(Files.readString(k.raw()).contains("kind: " + Images.REMOVED_KIND));
        assertTrue(RemovedTile.is(file), "its address keeps the tile");
        assertThrows(Images.Removed.class, () -> Images.keepBytes(store, ImagesTest.square("lighthouse"), "image/png", "Again", "", "https://mirror.example/l.png", "", "", Map.of(), "Brave"), "and the bytes stay removed");
    }

    /** A live service's lease and a hold naming this live process are in {@link RemovePictureGatesTest}: they name this process by its id. */
    @Test void aRunCountsAsGoingByTheLibrarysOwnTestAndAHoldByItsMachineAndItsStart(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibraryProtocol p = new LibraryProtocol(store);
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        // a job in the list, named by its trace: going while the library's service holds its lease, which is the library's own test
        Path active = store.root().resolve("catalog").resolve("jobs").resolve("active"); Files.createDirectories(active);
        Files.writeString(active.resolve("J-0007.json"), "{\"job_id\":\"J-0007\",\"kind\":\"research\",\"state\":\"running\"}");
        Path trace = RunTrace.fileFor(store, "J-0007"); Files.createDirectories(trace.getParent());
        Files.writeString(trace, "{\"capture\":\"picture\",\"kept\":\"" + k.id() + "\"}\n");
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().contains(": it is shown in the run J-0007, which may still be going: it is taken up again when the library's service next starts;"));
        Path lease = Lease.file(store);
        Files.writeString(lease, "1\t" + Lease.hostName() + "\t" + Instant.now().minusSeconds(5) + "\n");
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().contains("which may still be going"), "a lease that ran out is no live service");
        Files.delete(active.resolve("J-0007.json")); Files.delete(lease);
        Path holds = PictureStamps.holdsDir(store); Files.createDirectories(holds);
        Path hold = holds.resolve("run-1-" + System.currentTimeMillis() + "-1.txt");
        // a hold written on another machine: counted while it is younger than a day, and said as may still be going
        Files.writeString(hold, "pid 1 1700000000000 elsewhere\n" + k.id() + "\n");
        String plan = p.remove(ask(k.id(), true)).path("plan").asText();
        assertTrue(plan.contains(": it is shown in a run on elsewhere that may still be going (started "), plan);
        assertTrue(OnDisk.file(hold).setLastModified(System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000));
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().startsWith("Delete "), "two days old: it holds nothing");
        Files.delete(hold);
        // a stamp from the future (a clock that was ahead) counts as written now: in use for one minute, not for hours
        Path stamp = PictureStamps.stampsDir(store).resolve(k.id());
        Files.writeString(stamp, Long.toString(TIME.get() + 10L * 60 * 60 * 1000));
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().contains("it was kept or handed out less than a minute ago"));
        assertEquals(TIME.get(), PictureStamps.stampOf(store, k.id()), "written again as now");
        later();
        assertTrue(p.remove(ask(k.id(), true)).path("plan").asText().startsWith("Delete "), "a minute later, as any stamp");
    }

    @Test void aTileIsWrittenAndAFileDeletedOnlyAtAPicturesName(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibraryProtocol p = new LibraryProtocol(store);
        Path images = Images.imagesDir(store); Files.createDirectories(images);
        byte[] keys = "{\"key\":\"not a picture\"}".getBytes(StandardCharsets.UTF_8);
        for (String name : List.of("keys.json", "notes.md")) {
            Files.write(images.resolve(name), keys);
            for (boolean shown : new boolean[]{true, false}) {
                // a forged entry whose image line names a file of the images folder that is no picture's
                String id = "2026-12-0" + (shown ? "1" : "2") + "-" + (name.startsWith("k") ? "0123456789ab" : "0123456789ac") + ".md";
                Files.writeString(store.rawDir().resolve(id), "---\nurl: https://pictures.example/forged.png\ntitle: Forged\nkind: image\nimage: catalog/images/" + name + "\n---\nForged.\n");
                if (shown) store.write(new Investigation("I-0002-forged", "Which one?", Finding.State.accepted, "model:t", Instant.now().toString(), List.of(), List.of(), "## Answer\n\nSee " + id + ".\n"));
                else Files.deleteIfExists(store.investigationsDir().resolve("I-0002-forged.md"));
                ObjectNode r = p.remove(ask(id, false));
                assertArrayEquals(keys, Files.readAllBytes(images.resolve(name)), name + (shown ? ", replaced" : ", deleted") + ": the file is not touched");
                assertTrue(r.path("finished").asBoolean(), r.toString());
                assertEquals(shown ? "Replaced the kept picture " + id + ": its entry is a note of the removal, and its file was not there. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log."
                        : "Deleted the kept picture " + id + "; its file was not there. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", r.path("summary").asText());
                assertTrue(lastChange(store).endsWith("; its file catalog/images/" + name + " was not there"), lastChange(store));
                if (shown) assertFalse(Files.readString(store.rawDir().resolve(id)).contains("image:"), "the note names no address");
            }
        }
    }

    @Test void theCommandLineAsksAndSaysWhatItWillDoAndDid(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept shown = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        reportShows(store, shown, "I-0001-the-lighthouse");
        Object[] r = cliAsked(store, shown.id(), "n");
        assertTrue(((String) r[1]).contains("Replace this picture with an \"Image removed\" picture? This cannot be undone. [y/N] Nothing was done."), (String) r[1]);
        assertFalse(((String) r[1]).contains("Delete"), (String) r[1]);
        assertTrue(Files.readString(shown.raw()).contains("kind: image\n"), "nothing was done");
        r = cliAsked(store, shown.id(), "y");
        assertEquals(0, r[0], (String) r[1]);
        assertTrue(((String) r[1]).contains("[y/N]   replaced " + shown.id() + "\n") && !((String) r[1]).contains("deleted"), (String) r[1]);
        Images.Kept clean = keep(store, "Hollow Bay harbour", "harbour");
        r = cliAsked(store, clean.id(), "n");
        assertTrue(((String) r[1]).contains("Delete this picture? This cannot be undone. [y/N] Nothing was done."), (String) r[1]);
        r = cliAsked(store, clean.id(), "y");
        assertTrue(((String) r[1]).contains("[y/N]   deleted " + clean.id() + "\n"), (String) r[1]);
    }

    /** The command line's remove without --yes, answering {@code answer} to its question: what it ends with and what it printed. */
    static Object[] cliAsked(LibraryStore store, String id, String answer) throws Exception {
        PrintStream out0 = System.out; InputStream in0 = System.in; ByteArrayOutputStream out = new ByteArrayOutputStream();
        int rc;
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8)); System.setIn(new ByteArrayInputStream((answer + "\n").getBytes(StandardCharsets.UTF_8)));
            rc = LibrarianCli.remove(store, new String[]{"researchzosho", "remove", id});
        } finally { System.setOut(out0); System.setIn(in0); }
        return new Object[]{rc, out.toString(StandardCharsets.UTF_8)};
    }

    @Test void aPageCapturedAtTheReplacedAddressTheSameDayIsNeverHandedTheNote(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        reportShows(store, k, "I-0001-the-lighthouse");
        assertTrue(new LibraryProtocol(store).remove(ask(k.id(), false)).path("replaced").asBoolean());
        String note = Files.readString(k.raw());
        Path page = RawCapture.capture(store, "https://pictures.example/lighthouse.png", "A page about the lighthouse, read at the picture's address.", "The lighthouse page", "test", "");
        assertNull(page, "no capture is handed the removal's note");
        assertEquals(RawCapture.REMOVED_NOTE, RawCapture.refused());
        assertEquals(note, Files.readString(k.raw()), "the note is as it was");
    }

    @Test void aReportsExportDrawsTheTileForAReplacedPictureWhateverItsFormat(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        byte[] webp = concat(concat("RIFF".getBytes(StandardCharsets.US_ASCII), new byte[]{40, 0, 0, 0}), concat("WEBPVP8 ".getBytes(StandardCharsets.US_ASCII), new byte[32]));
        byte[] avif = concat(new byte[]{0, 0, 0, 28}, concat("ftypavif".getBytes(StandardCharsets.US_ASCII), new byte[32]));
        Images.Kept w = Images.keepBytes(store, webp, "image/webp", "Zatkin lighthouse in WebP", "", "https://pictures.example/l.webp", "", "", Map.of(), "Brave");
        Images.Kept a = Images.keepBytes(store, avif, "image/avif", "Hollow Bay harbour in AVIF", "", "https://pictures.example/h.avif", "", "", Map.of(), "Brave");
        Images.Kept j = keep(store, "The ferry in PNG", "ferry");
        assertTrue(fileName(w).endsWith(".webp") && fileName(a).endsWith(".avif"));
        store.write(new Investigation("I-0003-three-pictures", "Three pictures", Finding.State.accepted, "model:t", Instant.now().toString(), List.of(), List.of(),
                "## Answer\n\nThe light [1].\n\n![Zatkin lighthouse in WebP](" + w.url() + ")\n\nThe harbour.\n\n![Hollow Bay harbour in AVIF](" + a.url() + ")\n\nThe ferry.\n\n![The ferry in PNG](" + j.url() + ")\n"));
        // before: the PNG drawn; the WebP and the AVIF, which Java cannot read, are their captions
        Export.Made pdf = Export.report(store, "I-0003-three-pictures", "pdf", "");
        assertEquals(1, imagesIn(pdf.file().bytes()), "one picture drawn: the WebP and the AVIF are their captions");
        String text = pdfText(pdf.file().bytes());
        assertTrue(text.contains("Zatkin lighthouse in WebP") && text.contains("Hollow Bay harbour in AVIF"), text);
        assertEquals(1, mediaIn(Export.report(store, "I-0003-three-pictures", "docx", "").file().bytes()));
        // the two replaced: each drawn as the tile, captioned "Image removed", its title gone from the export
        LibraryProtocol p = new LibraryProtocol(store);
        assertTrue(p.remove(ask(w.id(), false)).path("replaced").asBoolean() && p.remove(ask(a.id(), false)).path("replaced").asBoolean());
        pdf = Export.report(store, "I-0003-three-pictures", "pdf", "");
        assertEquals(3, imagesIn(pdf.file().bytes()), "the two tiles drawn as PNG, and the PNG");
        text = pdfText(pdf.file().bytes());
        assertTrue(text.contains("Image removed") && !text.contains("Zatkin lighthouse in WebP") && !text.contains("Hollow Bay harbour in AVIF"), text);
        assertEquals(3, mediaIn(Export.report(store, "I-0003-three-pictures", "docx", "").file().bytes()));
        assertTrue(Export.report(store, "I-0003-three-pictures", "md", "").file().bytes().length > 0, "the Markdown keeps the report's own lines, which the plan names");
    }

    static int imagesIn(byte[] pdf) throws Exception {
        int n = 0;
        try (PDDocument d = Loader.loadPDF(pdf)) {
            for (PDPage page : d.getPages()) for (COSName x : page.getResources().getXObjectNames()) if (page.getResources().isImageXObject(x)) n++;
        }
        return n;
    }

    static String pdfText(byte[] pdf) throws Exception { try (PDDocument d = Loader.loadPDF(pdf)) { return new PDFTextStripper().getText(d); } }

    static int mediaIn(byte[] docx) throws Exception {
        int n = 0;
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(docx))) { for (ZipEntry e; (e = z.getNextEntry()) != null; ) if (e.getName().startsWith("word/media/")) n++; }
        return n;
    }

    @Test void aHandOutUnderAReplyAndALooksReferenceAreStampedAndAKeepWithoutTheLockIsOnTheTrace(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        long kept = PictureStamps.stampOf(store, k.id());
        assertNotNull(ChatShown.of(store, "The lighthouse at dusk: " + k.url()));
        assertEquals(TIME.get(), PictureStamps.stampOf(store, k.id()), "shown under a reply: stamped");
        assertNotEquals(kept, TIME.get());
        later();
        // the removals' lock cannot be had (a folder where its file goes): the keep goes on, and its trace line says so
        List<ObjectNode> events = new ArrayList<>();
        RunPictures pictures = new RunPictures(store, l -> { }, (t, o) -> { if (t.equals("picture")) events.add(o); });
        Images.Found f = new Images.Found("https://pictures.example/ferry.png", "https://pictures.example/ferry", "The ferry", "Brave", 0, 0, "");
        assertNotNull(pictures.keep(new Images.Judged(f, Images.Verdict.YES, "the ferry at the pier", "m", "a ferry"), new Images.Fetched(ImagesTest.square("ferry"), "image/png"), "the ferry", "asked"));
        assertTrue(events.get(0).path("removals_lock").isMissingNode(), "with the lock: nothing to say");
        Path lock = store.root().resolve("catalog").resolve(".lock-remove-picture");
        Files.deleteIfExists(lock); Files.createDirectories(lock);
        try {
            Images.Found g = new Images.Found("https://pictures.example/pier.png", "https://pictures.example/pier", "The pier", "Brave", 0, 0, "");
            assertNotNull(pictures.keep(new Images.Judged(g, Images.Verdict.YES, "the pier", "m", "a pier"), new Images.Fetched(ImagesTest.square("pier"), "image/png"), "the pier", "asked"), "kept all the same");
            assertTrue(events.get(1).path("removals_lock").asText().startsWith("kept without the removals' lock: the removals' lock could not be taken ("), events.get(1).toString());
        } finally { Files.delete(lock); }
        // library_images judge with the kept picture as its reference, over stand-ins for the model that sees and the fetch
        ImagesTest.seeingDefault();
        Config.set("RESEARCHZOSHO_LIKENESS", "off");
        Images.Fetcher was = Images.FETCHER; BiFunction<String, String, Researcher.Drive> drives = Vision.DRIVES;
        Images.FETCHER = url -> new Images.Fetched(ImagesTest.square("candidate"), "image/png");
        Vision.DRIVES = (d, m) -> ImagesTest.eyes("yes — a lighthouse on a point", new ArrayList<>());
        try {
            ObjectNode judge = ImagesTest.person().put("op", "judge").put("criteria", "a lighthouse").put("reference", k.id());
            judge.putArray("images").add("https://x.example/b.png");
            try { new LibraryProtocol(store).images(judge); } catch (ProtocolError | IOException whateverTheModelSays) { /* the stamp is what is asked here */ }
        } finally { Images.FETCHER = was; Vision.DRIVES = drives; }
        assertEquals(TIME.get(), PictureStamps.stampOf(store, k.id()), "handed out as a reference: stamped");
    }

    @Test void theCommandLineWaitsForTheRewriteOfTheIndexsFilesAndSaysSo(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex.INLINE_MOST_BYTES = 0;   // every segment past the bound: the rewrite is the background's, as on a large library
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        oneSegmentOfMany(store);
        boolean[] atTheFile = {false, true};
        Removal.beforeTheFile = () -> { atTheFile[0] = IndexRewrites.owed(store, k.id()); try { atTheFile[1] = indexed(store, "Zatkin lighthouse", k.id()); } catch (Exception e) { throw new RuntimeException(e); } };
        Object[] r = cli(store, k.id());
        assertTrue(atTheFile[0], "the record of the rewrite owed is written before the row goes, and is there when the act goes on");
        assertFalse(atTheFile[1], "the row is out and committed at once: no search finds it");
        String out = (String) r[1];
        assertEquals(0, r[0], out);
        assertTrue(out.contains("Deleted the kept picture " + k.id() + " and its file. " + Removal.WORDS_BEING_WRITTEN_OUT + " This is recorded in the change log.\n"), out);
        assertTrue(out.contains("\nWaiting while its words are written out of the search index's files. Ctrl-C leaves that to the library's service or the next removal.\nIts words are out of the search index's files now.\n"), out);
        assertFalse(IndexRewrites.owed(store, k.id()), "the record goes when the rewrite is done");
        assertEquals(0, storedRows(store.luceneDir(), k.id()), "and the index's files hold none of its words");
        assertTrue(lastChange(store).endsWith("\tindex\t" + k.id() + "\twords removed\tits words are out of the search index's files"), lastChange(store));
        assertTrue(Files.readString(store.root().resolve("catalog").resolve("crews.log")).contains("the words of " + k.id() + " written out of the search index's files"));
    }

    @Test void aRewriteThatFailsLeavesItsRecordSaysWhyAndTheNextRemovalDoesIt(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex.INLINE_MOST_BYTES = 0;
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        Images.Kept other = keep(store, "Hollow Bay harbour", "harbour");
        oneSegmentOfMany(store);
        LibraryProtocol p = new LibraryProtocol(store);
        IndexRewrites.duringRewrite = () -> { throw new IllegalStateException("the disk refused it"); };
        ObjectNode r = p.remove(ask(k.id(), false));
        assertEquals("being_rewritten", r.path("index_words").asText());
        assertTrue(r.path("finished").asBoolean(), "the picture is removed: only the rewrite is owed");
        assertEquals("the disk refused it", IndexRewrites.awaitIdle(store, 60_000));
        assertTrue(IndexRewrites.owed(store, k.id()), "a rewrite that failed leaves its record");
        assertTrue(storedRows(store.luceneDir(), k.id()) > 0, "its words are still in the files");
        assertFalse(indexed(store, "Zatkin lighthouse", k.id()), "and no search finds it");
        assertTrue(Files.readString(store.root().resolve("catalog").resolve("crews.log")).contains("the words of " + k.id() + " could not be written out of the search index's files (the disk refused it); the records stay in catalog/index-rewrites, and the service's next start or the next removal tries again"));
        // the next removal does both
        IndexRewrites.duringRewrite = null;
        assertEquals("being_rewritten", p.remove(ask(other.id(), false)).path("index_words").asText());
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));
        assertFalse(IndexRewrites.owed(store, k.id()) || IndexRewrites.owed(store, other.id()));
        assertEquals(0, storedRows(store.luceneDir(), k.id()) + storedRows(store.luceneDir(), other.id()));
    }

    @Test void aPicturesValidatorIsReadFromTheFileSystemAndChangesWhenItIsReplacedWithinTheSameMoment(@TempDir Path tmp) throws Exception {
        assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "a file's own key is the system's");
        Path f = tmp.resolve("0123456789abcdef.png");
        byte[] a = ImagesTest.square("one");
        Files.write(f, a);
        FileTime when = Files.getLastModifiedTime(f);
        String before = Pages.validator(Files.readAttributes(f, BasicFileAttributes.class));
        assertEquals(before, Pages.validator(Files.readAttributes(f, BasicFileAttributes.class)), "the same file: the same validator, nothing of it read");
        // replaced as the library replaces a file, by one written beside it and moved over: the same length, the same moment
        byte[] b = a.clone(); b[b.length - 1] ^= 1;
        AtomicWrite.bytes(f, b);
        Files.setLastModifiedTime(f, when);
        assertEquals(a.length, Files.size(f));
        assertNotEquals(before, Pages.validator(Files.readAttributes(f, BasicFileAttributes.class)), "another file, though its size and its time are the same");
        // and a tile written within the same moment as the original
        AtomicWrite.bytes(f, RemovedTile.forName(f.getFileName().toString()));
        Files.setLastModifiedTime(f, when);
        assertNotEquals(before, Pages.validator(Files.readAttributes(f, BasicFileAttributes.class)));
    }

    @Test void aRemovalWhoseProgramEndedAfterItsRowLeftTheIndexIsHiddenThenFinishedByTheServicesStart(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex.INLINE_MOST_BYTES = 0;
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");   // nothing shows it: the plan is a deletion
        oneSegmentOfMany(store);
        // its program ends between the row going and the rest of the removal: the act stops there, as a process that is killed stops
        Removal.beforeTheFile = () -> { throw new IllegalStateException("the program ended here"); };
        assertThrows(IllegalStateException.class, () -> new LibraryProtocol(store).remove(ask(k.id(), false)));
        Removal.beforeTheFile = null;
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000), "the words owed are written out meanwhile");
        // the record still names the removal: the entry is an unfinished replacement's meanwhile
        assertTrue(IndexRewrites.actPending(store, k.id()));
        assertTrue(Files.readString(k.raw()).contains("kind: image\n") && Images.kept(store, fileName(k)) != null, "its entry and its file as they were");
        assertTrue(Images.onShelves(store).stream().noneMatch(s -> s.id().equals(k.id())), "not listed among the kept pictures");
        assertThrows(Images.Removed.class, () -> Images.bytesOf(store, k.id(), false), "not handed out by its entry");
        assertThrows(Images.Removed.class, () -> Images.bytesOf(store, k.url(), false), "nor by its address");
        new LibrarianIndex(store).refresh(x -> { });
        assertFalse(indexed(store, "Zatkin lighthouse", k.id()), "not indexed by a catch-up");
        new LibrarianIndex(store).rebuild();
        assertFalse(indexed(store, "Zatkin lighthouse", k.id()), "nor by a rebuild");
        // the service's start finishes it, as a replacement, with its change line, and the log says so
        IndexRewrites.resume(store);
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));
        assertTrue(Files.readString(k.raw()).contains("kind: " + Images.REMOVED_KIND), "its entry is the note");
        assertTrue(RemovedTile.is(Images.kept(store, fileName(k))), "its address shows the tile");
        assertFalse(IndexRewrites.actPending(store, k.id()) || IndexRewrites.owed(store, k.id()), "and nothing is recorded of it any more");
        assertTrue(lastChange(store).contains("\tpicture\t" + k.id() + "\tremoved\tby the library's service, finishing a removal that stopped part-way, its address now shows 'Image removed'"), lastChange(store));
        assertTrue(Files.readString(store.root().resolve("catalog").resolve("crews.log")).contains("the removal of " + k.id() + " stopped after its row left the search index, and its program ended; finished now: replaced by an \"Image removed\" picture"));
        assertEquals(0, storedRows(store.luceneDir(), k.id()));
    }

    @Test void aRewriteThatFailsSaysSoInOneLineAndPrintsNoStackTrace(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        LibrarianIndex.INLINE_MOST_BYTES = 0;
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        oneSegmentOfMany(store);
        Path index = store.luceneDir();
        // the index's folder cannot be written once the rewrite's writer is open: its merge fails in Lucene's own thread
        IndexRewrites.duringRewrite = () -> OnDisk.file(index).setWritable(false, false);
        PrintStream err0 = System.err; ByteArrayOutputStream err = new ByteArrayOutputStream();
        String failed;
        try {
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            new LibraryProtocol(store).remove(ask(k.id(), false));
            failed = IndexRewrites.awaitIdle(store, 60_000);
        } finally { System.setErr(err0); OnDisk.file(index).setWritable(true, false); IndexRewrites.duringRewrite = null; }
        assumeFalse(failed.isEmpty() && Files.isWritable(index) && !IndexRewrites.owed(store, k.id()), "a process that writes every folder (root) writes this one too");
        assertFalse(failed.isEmpty(), "the rewrite failed");
        String said = err.toString(StandardCharsets.UTF_8);
        assertFalse(said.contains("Exception") || said.contains("\tat "), "no stack trace on the error output: " + said);
        List<String> lines = Files.readAllLines(store.root().resolve("catalog").resolve("crews.log")).stream().filter(l -> l.contains("could not be written out of the search index's files")).toList();
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(IndexRewrites.owed(store, k.id()), "its record stays");
    }

    @Test void anythingThrownBeforeTheRowGoesTakesTheRecordBackAndNothingIsDone(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibraryProtocol p = new LibraryProtocol(store);
        Removal.beforeTheIndex = () -> { throw new IllegalStateException("a failure no one planned"); };   // after the removal is named, before its row goes
        ObjectNode r = p.remove(ask(k.id(), false));
        Removal.beforeTheIndex = null;
        assertEquals("index_refused", r.path("stopped").asText(), r.toString());
        assertEquals("The kept picture " + k.id() + " was not removed: its row in the search index could not be removed (a failure no one planned), and nothing was done. Run the same call again once that is put right.", r.path("summary").asText());
        assertFalse(IndexRewrites.actPending(store, k.id()) || IndexRewrites.owed(store, k.id()), "the record as it was: none");
        assertTrue(Images.onShelves(store).stream().anyMatch(x -> x.id().equals(k.id())) && indexed(store, "Zatkin lighthouse", k.id()), "listed and found, as before");
        IndexRewrites.resume(store);   // a start finds nothing to finish
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));
        assertTrue(Files.readString(k.raw()).contains("kind: image\n") && Images.kept(store, fileName(k)) != null);
    }

    @Test void anythingThrownAfterTheRowHasGoneLeavesItsWordsOwedAndTheRemovalGoesOn(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        LibrarianIndex.afterTheRow = () -> { throw new IllegalStateException("a failure after the row"); };
        ObjectNode r;
        try { r = new LibraryProtocol(store).remove(ask(k.id(), false)); }
        finally { LibrarianIndex.afterTheRow = null; }
        assertTrue(r.path("finished").asBoolean() && r.path("summary").asText().startsWith("Deleted the kept picture " + k.id() + " and its file.") && r.path("index_words").asText().equals("being_rewritten"), r.toString());
        assertFalse(Files.exists(k.raw()) || indexed(store, "Zatkin lighthouse", k.id()));
        assertFalse(IndexRewrites.actPending(store, k.id()), "its own work ended");
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));   // its words, owed, written out after
        assertFalse(IndexRewrites.owed(store, k.id()));
    }

    /** A removal stopped after its row went and before the rest (its program gone), as a kill leaves it: the hook throws there. */
    static void cutAfterTheRow(LibraryStore store, Images.Kept k) throws Exception {
        Removal.beforeTheFile = () -> { throw new IllegalStateException("the program ended here"); };
        try { assertThrows(IllegalStateException.class, () -> new LibraryProtocol(store).remove(ask(k.id(), false))); }
        finally { Removal.beforeTheFile = null; }
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));
        assertTrue(IndexRewrites.cut(store, k.id()));
    }

    @Test void aBegunRemovalIsSaidAsBegunAndARemoveOfItAgainFinishesItAsAReplacement(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");   // nothing shows it: planned as a deletion
        cutAfterTheRow(store, k);
        // said as begun, never as removed: handed out, kept from another address, met by a run
        assertEquals(IndexRewrites.BEGUN_SAID, assertThrows(Images.Removed.class, () -> Images.bytesOf(store, k.url(), false)).getMessage());
        assertEquals(IndexRewrites.BEGUN_SAID, assertThrows(Images.Removed.class, () -> Images.keepBytes(store, ImagesTest.square("lighthouse"), "image/png", "The same", "", "https://mirror.example/l.png", "", "", Map.of(), "Brave")).getMessage());
        assertEquals(1, Files.list(store.rawDir()).count(), "no second entry for its bytes");
        // status says it in a line, and how it is finished
        String said = "A removal of the kept picture " + k.id() + " was begun and is not finished: the next command that writes to the library, the library's service when it starts, or remove of it again finishes it, as a replacement by an \"Image removed\" picture.";
        assertEquals(said, IndexRewrites.unfinishedSaid(store));
        assertEquals(said, new LibraryProtocol(store).status(ask(k.id(), true)).path("removals_unfinished").asText());
        // remove of it again: a replacement, never the deletion that was planned
        ObjectNode dry = new LibraryProtocol(store).remove(ask(k.id(), true));
        assertTrue(dry.path("replaced").asBoolean() && dry.path("plan").asText().contains(": a removal of it was begun and is not finished, its row already out of the search index."), dry.path("plan").asText());
        ObjectNode r = new LibraryProtocol(store).remove(ask(k.id(), false));
        assertTrue(r.path("replaced").asBoolean() && r.path("finished").asBoolean(), r.toString());
        assertTrue(Files.readString(k.raw()).contains("kind: " + Images.REMOVED_KIND) && RemovedTile.is(Images.kept(store, fileName(k))));
        assertEquals("", IndexRewrites.unfinishedSaid(store));
    }

    @Test void theStartOfACommandThatWritesFinishesACutRemovalAndOneThatOnlyReadsDoesNot(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("home").resolve("researchzosho-library")); store.init();   // the library the command line finds in this home
        Images.Kept k = keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        cutAfterTheRow(store, k);
        String real = System.getProperty("user.home");
        PrintStream out0 = System.out, err0 = System.err; ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        try {
            System.setProperty("user.home", tmp.resolve("home").toString());
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8)); System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            assertEquals(0, LibrarianCli.dispatch(new String[]{"researchzosho", "status"}, "http://127.0.0.1:1", "m"));
            assertTrue(IndexRewrites.cut(store, k.id()) && err.size() == 0, "a command that only reads finishes nothing");
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("\n  A removal of the kept picture " + k.id() + " was begun and is not finished: the next command that writes to the library"), "and status says it");
            assertEquals(0, LibrarianCli.dispatch(new String[]{"researchzosho", "name", "The", "harbour", "library"}, "http://127.0.0.1:1", "m"));
        } finally { System.setOut(out0); System.setErr(err0); System.setProperty("user.home", real); }
        assertEquals("The removal of the kept picture " + k.id() + ", begun earlier and not finished, was finished now: replaced by an \"Image removed\" picture.", err.toString(StandardCharsets.UTF_8).strip());
        assertTrue(Files.readString(k.raw()).contains("kind: " + Images.REMOVED_KIND));
        assertEquals("The harbour library", store.identity().name(), "and the command did its own work after");
        // the MCP server's start: in the background, so it answers at once
        Images.Kept other = keep(store, "Hollow Bay harbour", "harbour");
        cutAfterTheRow(store, other);
        LibrarianCli.finishCuts(store, "mcp");
        assertEquals("", IndexRewrites.awaitIdle(store, 60_000));
        assertTrue(Files.readString(other.raw()).contains("kind: " + Images.REMOVED_KIND));
    }

    /** The command line's remove with --yes: what it ends with and what it printed. */
    static Object[] cli(LibraryStore store, String id) throws Exception {
        PrintStream out0 = System.out; ByteArrayOutputStream out = new ByteArrayOutputStream();
        int rc;
        try { System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8)); rc = LibrarianCli.remove(store, new String[]{"researchzosho", "remove", id, "--yes"}); }
        finally { System.setOut(out0); }
        return new Object[]{rc, out.toString(StandardCharsets.UTF_8)};
    }
}
