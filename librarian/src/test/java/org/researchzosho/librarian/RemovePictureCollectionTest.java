package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.drive.ContentJudge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A collection's copy is removed with the picture, and a removed picture is never collected again (2026-12-06, the fourth review, its
 * one HIGH finding). Through the program: collections run as jobs over the stand-ins of {@link CollectionTest}, the removal through the
 * protocol. A kept picture a collection also holds is replaced there too: its small copy becomes the tile, its row keeps its place
 * without its title, address, page or judgment, the gallery shows "Image removed" in its place, and the collection's entry on the
 * shelves loses its line. A later collection, keeping small copies or full pictures, passes over the same bytes before any model call.
 * A picture only a collection holds is removed by its gallery address, and its bytes are remembered as removed.
 */
class RemovePictureCollectionTest {
    @TempDir Path tmp;
    String home;
    Supplier<List<PicturePlaces.Place>> places; Collection.Looker looker; Collection.Eyes eyes; BiFunction<String, String, Researcher.Drive> drives;
    BiFunction<ModelEntries.Entry, Images.Fetched, ContentJudge.Reading> check;
    final CollectionTest c = new CollectionTest();

    @BeforeEach void isolate() throws IOException {
        home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate();
        places = Collection.PLACES; looker = Collection.LOOKER; eyes = Collection.EYES; drives = Collection.DRIVES; check = Images.CHECK;
        Images.CHECK = (e, got) -> new ContentJudge.Reading(ContentJudge.Verdict.NO, 0.0, "test");
        Config.set("RESEARCHZOSHO_DRIVE", "http://homebox:8212"); Config.set("RESEARCHZOSHO_MODEL", "qwen3.8-27b"); Config.set(ModelEntries.SEES, "yes"); Config.set("RESEARCHZOSHO_LIKENESS", "off");
        PictureStamps.CLOCK = RemovePictureTest.TIME::get;
    }
    @AfterEach void restore() {
        Removal.betweenPlanAndAct = null;
        PictureStamps.CLOCK = System::currentTimeMillis;
        System.setProperty("user.home", home); Config.invalidate();
        Collection.PLACES = places; Collection.LOOKER = looker; Collection.EYES = eyes; Collection.DRIVES = drives; Images.CHECK = check;
    }

    LibraryStore store() throws Exception { LibraryStore s = new LibraryStore(tmp.resolve("lib")); s.init(); return s; }

    /** The red kite, 1600×1000: the same bytes at every address that serves it. */
    static final byte[] KITE = PicturesMeasuredTest.jpg(PicturesMeasuredTest.art(1, 1, 1600, 1000), 0.9f);

    /** A collection of one picture: the kite at {@code address} titled {@code title}, judged yes; at full size or as a small copy. */
    String collect(LibraryStore store, String job, String address, String title, boolean full) throws Exception {
        c.answers.clear();
        c.answers.put("web|red kites " + job + "|1", List.of(c.pic(address, title, KITE, 0, 0, PicturePlaces.Record.NONE, "")));
        c.serve(List.of("web"));
        c.eyes(t -> "yes — a red kite in flight");
        c.seat("web|red kites " + job, "done no more found");
        return Collection.runJob(store, c.job(job, new CollectionForm("red kites", "", "", 1, 0, 0, "", "", "", "", 0, full)), "http://x", "m", x -> { }, () -> false);
    }

    static String sha16() { return Images.sha256(KITE).substring(0, 16); }

    /** What the gallery page of a collection shows, as its HTML. */
    static String gallery(LibraryStore store, String job) throws Exception { return ImagesPage.gallery(store, Patrons.Patron.OWNER_WEB, job, ""); }

    @Test void aKeptPictureACollectionHoldsIsReplacedThereTooAndTheGalleryKeepsItsPlace() throws Exception {
        LibraryStore store = store();
        collect(store, "J-0001", "https://a.example/kite.jpg", "Zatkin red kite over the harbour", true);
        ObjectNode m = Collection.manifest(store, "J-0001");
        JsonNode row = m.path("passed").get(0);
        String entry = row.path("entry").asText(), thumb = row.path("thumb").asText();
        assertFalse(entry.isEmpty(), "kept at full size: an entry on the shelves");
        assertEquals(sha16() + ".jpg", thumb);
        String shelf = m.path("entry").asText();
        assertTrue(Files.readString(store.rawDir().resolve(shelf)).contains("1. Zatkin red kite over the harbour"), "the collection's own entry lists it");
        assertTrue(RemovePictureTest.indexed(store, "Zatkin", shelf), "and the search finds the entry by the picture's words");
        RemovePictureTest.later();
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode dry = p.remove(RemovePictureTest.ask(entry, true));
        assertTrue(dry.path("plan").asText().startsWith("Replace the kept picture " + entry + " (Zatkin red kite over the harbour) with an \"Image removed\" picture: it is shown in the collection J-0001; there it will show an \"Image removed\" picture from now on."), dry.path("plan").asText());
        assertTrue(dry.path("plan").asText().contains(" In the collection J-0001 its row loses its title, address, page and judgment."), dry.path("plan").asText());
        assertEquals("[\"J-0001\"]", dry.path("picture").path("collections").toString());
        ObjectNode r = p.remove(RemovePictureTest.ask(entry, false));
        assertTrue(r.path("replaced").asBoolean() && r.path("finished").asBoolean(), r.toString());
        assertTrue(r.path("summary").asText().contains(" In the collection J-0001 its small copy shows \"Image removed\" too, and its row there no longer holds its title, address, page or judgment."), r.path("summary").asText());
        // the small copy is the tile, served at the gallery's address
        Path copy = Collection.file(store, "J-0001", thumb);
        assertNotNull(copy); assertTrue(RemovedTile.is(copy), "the collection's small copy is the tile");
        // the row keeps its place and number, and none of the picture's words
        ObjectNode after = Collection.manifest(store, "J-0001");
        assertEquals(1, after.path("passed").size(), "the count holds");
        JsonNode gone = after.path("passed").get(0);
        assertTrue(gone.path("removed").asBoolean());
        assertEquals(1, gone.path("n").asInt()); assertEquals(thumb, gone.path("thumb").asText());
        for (String k : List.of("title", "image", "page", "why", "entry", "source")) assertTrue(gone.path(k).isMissingNode(), k + " in " + gone);
        assertFalse(after.toString().contains("Zatkin") || after.path("passed").toString().contains("a.example"), after.toString());
        // the gallery: the tile with "Image removed", in its place; in the page's language
        String page = gallery(store, "J-0001");
        assertTrue(page.contains("src=\"/images/collections/J-0001/" + thumb + "\" alt=\"Image removed\"") && page.contains("<b>1. Image removed</b>"), page);
        assertFalse(page.contains("Zatkin"), "nothing of its words");
        Chrome.here("ja");
        try { assertTrue(gallery(store, "J-0001").contains("<b>1. 画像は削除されました</b>")); } finally { Chrome.clear(); }
        // the collection's entry on the shelves names it no more, and the search does not find it by its words
        String listed = Files.readString(store.rawDir().resolve(shelf));
        assertTrue(listed.contains("\n1. Image removed") && !listed.contains("Zatkin") && !listed.contains("a.example/kite.jpg"), listed);
        assertFalse(RemovePictureTest.indexed(store, "Zatkin", shelf), "the collection's entry no longer answers to the picture's words");
        // what a reply under a chat shows of the collection: not the removed picture
        assertEquals(0, ChatShown.collection(after, "J-0001").path("pictures").size());
    }

    @Test void aLaterCollectionPassesOverTheRemovedBytesInEachModeBeforeAnyModelCall() throws Exception {
        LibraryStore store = store();
        collect(store, "J-0001", "https://a.example/kite.jpg", "Zatkin red kite over the harbour", true);
        String entry = Collection.manifest(store, "J-0001").path("passed").get(0).path("entry").asText();
        assertTrue(new LibraryProtocol(store).remove(RemovePictureTest.ask(entry, false)).path("replaced").asBoolean());
        for (boolean full : new boolean[]{false, true}) {
            String job = full ? "J-0003" : "J-0002";
            int asked = c.questions.size();
            collect(store, job, "https://b.example/kite-again-" + job + ".jpg", "The same kite", full);
            ObjectNode m = Collection.manifest(store, job);
            assertEquals(0, m.path("passed").size(), (full ? "at full size" : "small copies") + ": nothing passed");
            assertEquals(asked, c.questions.size(), "the model that sees was never asked about it");
            JsonNode aside = m.path("turned_down").get(0);
            assertEquals("removed", aside.path("reason").asText());
            assertEquals(Collection.REMOVED_WHY, aside.path("why").asText());
            assertEquals("", aside.path("image").asText(), "its address is not written down again");
            assertEquals(1, m.path("counts").path("removed").asInt(), m.path("counts").toString());
            assertTrue(Collection.told(m, Chrome.ENGLISH).contains(Collection.REMOVED_WHY + ": 1"), Collection.told(m, Chrome.ENGLISH));
            try (var files = Files.list(Collection.dir(store, job))) { assertEquals(List.of("manifest.json"), files.map(f -> f.getFileName().toString()).filter(n -> !n.startsWith(".")).sorted().toList(), "no copy of it in the folder"); }
        }
        Chrome.here("de");
        try { assertTrue(Collection.told(Collection.manifest(store, "J-0002"), Chrome.now()).contains("vom Besitzer aus der Bibliothek entfernt; wird nicht erneut gesammelt: 1"), "in the page's language"); }
        finally { Chrome.clear(); }
    }

    @Test void aPictureOnlyACollectionHoldsIsRemovedByItsGalleryAddress() throws Exception {
        LibraryStore store = store();
        collect(store, "J-0001", "https://a.example/kite.jpg", "Zatkin red kite over the harbour", false);
        String thumb = Collection.manifest(store, "J-0001").path("passed").get(0).path("thumb").asText();
        assertTrue(Images.onShelves(store).isEmpty(), "small copies only: no entry on the shelves");
        String address = "/images/collections/J-0001/" + thumb;
        LibraryProtocol p = new LibraryProtocol(store);
        ObjectNode dry = p.remove(RemovePictureTest.ask(address, true));
        assertEquals("Replace the picture " + address + " (Zatkin red kite over the harbour), which only the collection J-0001 holds, with an \"Image removed\" picture: there its small copy shows \"Image removed\" from now on, and its row loses its title, address, page and judgment."
                + " Its bytes are remembered as removed, so no run and no collection keeps them again: an \"Image removed\" picture is written at catalog/images/" + sha16() + ".jpg, the name a kept picture of them has, and a note of the removal on the shelves.", dry.path("plan").asText());
        assertTrue(dry.path("replaced").asBoolean() && dry.path("picture").path("collection_only").asBoolean());
        assertEquals("Preview: the picture " + address + ", which only the collection J-0001 holds, would be replaced by an \"Image removed\" picture and its bytes remembered as removed. Nothing was done.", dry.path("summary").asText());
        assertTrue(RemovedTile.is(KITE) == false && !RemovedTile.is(Collection.file(store, "J-0001", thumb)), "dry: nothing changed");
        ObjectNode r = p.remove(RemovePictureTest.ask(address, false));
        assertEquals("Replaced the picture " + address + " with an \"Image removed\" picture in the collection J-0001: there its small copy shows \"Image removed\", and its row no longer holds its title, address, page or judgment. Its bytes are remembered as removed, so no run and no collection keeps them again. Searches no longer find it, and its words are gone from the search index's files. This is recorded in the change log.", r.path("summary").asText());
        assertTrue(r.path("finished").asBoolean() && r.path("replaced").asBoolean());
        assertTrue(RemovedTile.is(Collection.file(store, "J-0001", thumb)));
        assertTrue(Collection.manifest(store, "J-0001").path("passed").get(0).path("removed").asBoolean());
        // remembered as the library remembers a kept picture's replacement: the mark, the tile at the bytes' own name, a note on the shelves
        assertTrue(Images.removedSha(store, Images.sha256(KITE)));
        assertTrue(RemovedTile.is(Images.kept(store, sha16() + ".jpg")));
        Path note = Removal.noteOf(store, sha16());
        assertNotNull(note); assertTrue(Files.readString(note).contains("kind: " + Images.REMOVED_KIND) && !Files.readString(note).contains("Zatkin"), Files.readString(note));
        assertTrue(Images.onShelves(store).isEmpty(), "the note is no kept picture");
        // the same bytes are not kept, collected or handed out again, from any address
        assertEquals(Images.REMOVED_SAID, assertThrows(Images.Removed.class, () -> Images.keepBytes(store, KITE, "image/jpeg", "Again", "", "https://c.example/k.jpg", "", "", Map.of(), "Brave")).getMessage());
        collect(store, "J-0002", "https://c.example/kite-third.jpg", "Yet another kite", false);
        assertEquals(0, Collection.manifest(store, "J-0002").path("passed").size());
        // a second call: removed already
        assertEquals(address + " is a picture removed already: its address shows an \"Image removed\" picture, and the library remembers its bytes as removed.",
                assertThrows(ProtocolError.class, () -> p.remove(RemovePictureTest.ask(address, false))).getMessage());
        assertEquals("No entry has the id /images/collections/J-0001/0000000000000000.jpg.", assertThrows(ProtocolError.class, () -> p.remove(RemovePictureTest.ask("/images/collections/J-0001/0000000000000000.jpg", false))).getMessage(), "an address no collection has");
        assertEquals("No entry has the id /images/collections/J-0001/manifest.json.", assertThrows(ProtocolError.class, () -> p.remove(RemovePictureTest.ask("/images/collections/J-0001/manifest.json", false))).getMessage());
    }

    @Test void aGalleryAddressOfAPictureTheShelvesKeepIsThatKeptPicturesRemoval() throws Exception {
        LibraryStore store = store();
        collect(store, "J-0001", "https://a.example/kite.jpg", "Zatkin red kite over the harbour", true);
        JsonNode row = Collection.manifest(store, "J-0001").path("passed").get(0);
        ObjectNode r = new LibraryProtocol(store).remove(RemovePictureTest.ask("/images/collections/J-0001/" + row.path("thumb").asText(), false));
        assertEquals(row.path("entry").asText(), r.path("id").asText(), "the kept picture's own removal");
        assertTrue(Files.readString(store.rawDir().resolve(row.path("entry").asText())).contains("kind: " + Images.REMOVED_KIND));
    }

    @Test void aRemovalWhileTheCollectionRunsStaysInWhatItWritesAfter() throws Exception {
        LibraryStore store = store();
        byte[] second = PicturesMeasuredTest.jpg(PicturesMeasuredTest.art(2, 2, 1600, 1000), 0.9f);
        c.answers.clear();
        c.answers.put("web|red kites|1", List.of(c.pic("https://a.example/kite.jpg", "Zatkin red kite over the harbour", KITE, 0, 0, PicturePlaces.Record.NONE, ""),
                c.pic("https://a.example/kite2.jpg", "A second kite", second, 0, 0, PicturePlaces.Record.NONE, "")));
        c.serve(List.of("web"));
        LibraryProtocol p = new LibraryProtocol(store);
        String address = "/images/collections/J-0001/" + sha16() + ".jpg";
        // the model that sees, asked about the second picture, while the first is already in the collection: the owner removes the first
        Collection.EYES = (e, jpeg, q) -> {
            if (q.contains("A second kite")) {
                try { assertTrue(p.remove(RemovePictureTest.ask(address, false)).path("finished").asBoolean()); } catch (IOException x) { throw new UncheckedIOException(x); }
            }
            return "yes — a red kite in flight";
        };
        c.seat("web|red kites", "done no more found");
        Collection.runJob(store, c.job("J-0001", new CollectionForm("red kites", "", "", 2, 0, 0, "", "", "", "", 0, false)), "http://x", "m", x -> { }, () -> false);
        ObjectNode m = Collection.manifest(store, "J-0001");
        assertEquals(2, m.path("passed").size());
        assertTrue(m.path("passed").get(0).path("removed").asBoolean(), "the collection's own saves keep the row removed: " + m.path("passed").get(0));
        assertFalse(m.toString().contains("Zatkin"), m.toString());
        assertTrue(RemovedTile.is(Collection.file(store, "J-0001", sha16() + ".jpg")));
        assertFalse(RemovedTile.is(Collection.file(store, "J-0001", Images.sha256(second).substring(0, 16) + ".jpg")), "the other picture stays");
        String shelf = m.path("entry").asText();
        String listed = Files.readString(store.rawDir().resolve(shelf));
        assertTrue(listed.contains("\n1. Image removed") && listed.contains("2. A second kite") && !listed.contains("Zatkin"), "the entry it shelves at the end: " + listed);
    }

    @Test void aRemovedPicturesAddressStaysInWhatACollectionHasSeenOnlyAsItsHashAndIsNotFetchedAgain() throws Exception {
        LibraryStore store = store();
        String address = "https://a.example/kite.jpg";
        collect(store, "J-0001", address, "Zatkin red kite over the harbour", true);
        assertTrue(Collection.manifest(store, "J-0001").path("seen").toString().contains("a.example/kite.jpg"), "seen, by its address, as a list written before this keeps it");
        String entry = Collection.manifest(store, "J-0001").path("passed").get(0).path("entry").asText();
        assertTrue(new LibraryProtocol(store).remove(RemovePictureTest.ask(entry, false)).path("finished").asBoolean());
        ObjectNode m = Collection.manifest(store, "J-0001");
        assertFalse(m.toString().contains("a.example/kite"), "its address is nowhere in the collection's list: " + m);
        assertTrue(m.path("seen").toString().contains(Collection.seenAs(Images.imageKey(address))), m.path("seen").toString());
        // the same collection run again meets the address: passed over as seen, never fetched
        List<String> fetched = new ArrayList<>();
        c.answers.clear();
        c.answers.put("web|red kites again|1", List.of(c.pic(address, "The same kite", KITE, 0, 0, PicturePlaces.Record.NONE, "")));
        c.serve(List.of("web"));
        Collection.Looker served = Collection.LOOKER;
        Collection.LOOKER = (url, peek, goOn, most) -> { fetched.add(url); return served.get(url, peek, goOn, most); };
        c.eyes(t -> "yes — a red kite in flight");
        c.seat("web|red kites again", "done no more found");
        ObjectNode job = c.job("J-0001", new CollectionForm("red kites", "", "", 2, 0, 0, "", "", "", "", 0, true));
        Collection.runJob(store, job, "http://x", "m", x -> { }, () -> false);
        assertFalse(fetched.contains(address), "not fetched again: " + fetched);
        assertTrue(Collection.manifest(store, "J-0001").path("counts").path("seen").asInt(0) >= 1, Collection.manifest(store, "J-0001").path("counts").toString());
    }

    @Test void aCollectionWhoseListCannotBeReadIsAPartNotDoneUntilItCanBe() throws Exception {
        LibraryStore store = store();
        collect(store, "J-0001", "https://a.example/kite.jpg", "Zatkin red kite over the harbour", true);
        collect(store, "J-0002", "https://b.example/kite-again.jpg", "Zatkin kite again", false);
        String entry = Collection.manifest(store, "J-0001").path("passed").get(0).path("entry").asText();
        Path list = Collection.manifestFile(store, "J-0002");
        String good = Files.readString(list);
        Files.writeString(list, good.substring(0, good.length() / 2));   // cut: not valid JSON
        LibraryProtocol p = new LibraryProtocol(store);
        assertTrue(p.remove(RemovePictureTest.ask(entry, true)).path("plan").asText().contains("the collection J-0002"), "a collection whose list cannot be read, with a copy of the bytes, may show it");
        ObjectNode r = p.remove(RemovePictureTest.ask(entry, false));
        assertFalse(r.path("finished").asBoolean(true));
        assertTrue(r.path("summary").asText().contains("Not done: its small copy and its row in the collection J-0002 (its list of pictures, manifest.json, is not valid JSON)"), r.path("summary").asText());
        assertTrue(RemovedTile.is(Collection.file(store, "J-0002", sha16() + ".jpg")), "its copy is the tile already: it is served no more");
        assertTrue(Files.readString(list).contains("Zatkin"), "and its list still names it, which the summary says");
        // the same call while the list still cannot be read: still not done, and said
        assertTrue(p.remove(RemovePictureTest.ask(entry, false)).path("summary").asText().contains("(its list of pictures, manifest.json, is not valid JSON)"));
        // once it can be read, the same call finishes it
        Files.writeString(list, good);
        ObjectNode again = p.remove(RemovePictureTest.ask(entry, false));
        assertTrue(again.path("finished").asBoolean(), again.toString());
        assertFalse(Files.readString(list).contains("Zatkin"), Files.readString(list));
    }

    @Test void aLinkPlantedInACollectionsFolderIsNoPictureOfIt() throws Exception {
        assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"), "a link");
        LibraryStore store = store();
        collect(store, "J-0001", "https://a.example/kite.jpg", "Zatkin red kite over the harbour", false);
        Path keys = store.root().resolve("catalog").resolve("keys.json");
        Files.writeString(keys, "{\"key\":\"not a picture\"}");
        Path link = Files.createSymbolicLink(Collection.dir(store, "J-0001").resolve("0123456789abcdef.jpg"), keys);
        assertNull(Collection.file(store, "J-0001", link.getFileName().toString()), "not served");
        assertEquals("No entry has the id /images/collections/J-0001/0123456789abcdef.jpg.", assertThrows(ProtocolError.class, () -> new LibraryProtocol(store).remove(RemovePictureTest.ask("/images/collections/J-0001/0123456789abcdef.jpg", false))).getMessage());
        assertTrue(Collection.holding(store, "0123456789abcdef").isEmpty());
        assertEquals("{\"key\":\"not a picture\"}", Files.readString(keys));
    }
}
