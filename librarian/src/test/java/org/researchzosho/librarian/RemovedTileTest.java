package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The "Image removed" tile's bytes are pinned, and an address is known as removed by more than its bytes (2026-12-06, the fourth review):
 * the seven tiles are the ones pinned here, and a tile changes only by adding the old one's hashes to {@link RemovedTile#EARLIER}; an
 * address the library remembers as removed is removed whatever bytes lie there, and a file there that is no known tile is given the
 * current one; a file at a picture's name is never taken without its bytes compared; and a candidate whose bytes are the tile is not
 * kept, with a line on the run's trace that says so.
 */
class RemovedTileTest {
    String home;

    @BeforeEach void isolate(@TempDir Path tmp) { home = System.getProperty("user.home"); System.setProperty("user.home", tmp.resolve("home").toString()); Config.invalidate(); PictureStamps.CLOCK = RemovePictureTest.TIME::get; }
    @AfterEach void restore() { PictureStamps.CLOCK = System::currentTimeMillis; System.setProperty("user.home", home); Config.invalidate(); }

    /** The seven tiles of this design, by format: SHA-256 of the files under resources/…/removed/. */
    static final Map<String, String> PINNED = Map.of(
            "jpg", "fa55914a8df10d64977b7c4ab43306f87474c643ef8762facb87f43480002bf6",
            "png", "585b7ee3031945b3eea210a5c8614f8040fb0527e9477f7872e53401aa7243ef",
            "gif", "645df4344e07685adfca6075ae1dc40678efbab23969d2fc15a54030f58b966a",
            "webp", "27b038dbeb568cca585ae156e51ef4e8171aa522a38ae51cc1d5fbef76f57e5c",
            "bmp", "912c44640504debe76fac829a8e450672415a299723d47c9136c39ad91edefe4",
            "tif", "e1eb826850913090ba6f57b05167163d77b4ff2ab1f2d6228a0e1969bfdfe38c",
            "avif", "3f3f99e7fbb84b689ae7ae9790771a46d2bd10f83c46f4375ea425fd96bb5126");

    @Test void theSevenTilesAreThePinnedOnes() {
        assertEquals(PINNED, RemovedTile.current(),
                "The \"Image removed\" tiles changed. A tile may change only by ADDING the old tiles' SHA-256 and sizes to RemovedTile.EARLIER, "
                + "which reads them as tiles for ever (addresses replaced by an earlier release hold those bytes), and then pinning the new ones here. "
                + "Never edit or remove an entry of RemovedTile.EARLIER.");
        for (var e : PINNED.entrySet()) assertTrue(RemovedTile.isHash(e.getValue()) && RemovedTile.is(RemovedTile.forName("x." + e.getKey())), e.getKey());
        assertTrue(RemovedTile.EARLIER.isEmpty(), "this design is the first: no earlier one yet");
    }

    @Test void anAddressTheLibraryRemovedIsRemovedWhateverBytesLieThere(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        Images.Kept k = RemovePictureTest.keep(store, "Zatkin lighthouse at dusk", "lighthouse");
        RemovePictureTest.reportShows(store, k, "I-0001-the-lighthouse");
        assertTrue(new LibraryProtocol(store).remove(RemovePictureTest.ask(k.id(), false)).path("replaced").asBoolean());
        Path file = Images.kept(store, RemovePictureTest.fileName(k));
        // a later release's tile, or anything else, at the address: the note's mark still says it was removed
        byte[] later = ImagesTest.square("a later design of the tile");
        Files.write(file, later);
        assertFalse(RemovedTile.is(file), "bytes no tile list knows");
        assertThrows(Images.Removed.class, () -> Images.bytesOf(store, k.url(), false), "never handed out as a picture");
        assertArrayEquals(RemovedTile.forName(file.getFileName().toString()), Files.readAllBytes(file), "the next look gives the address the current tile");
        Files.write(file, later);
        assertThrows(Images.Removed.class, () -> Images.keepBytes(store, ImagesTest.square("lighthouse"), "image/png", "Again", "Again.", "https://mirror.example/l.png", "", "", Map.of(), "Brave"), "the original bytes stay removed");
        assertTrue(RemovedTile.is(file), "and the keep's look gave it the tile too");
        Files.write(file, later);
        assertTrue(Images.onShelves(store).stream().noneMatch(s -> s.file().endsWith(file.getFileName().toString())), "not listed");
        assertThrows(Images.Removed.class, () -> Images.keep(store, new Images.Found(k.url(), "", "", "shelves", 0, 0, ""), "", ""), "nor handed out by its address");
        assertTrue(RemovedTile.is(file));
    }

    @Test void aFileAtAPicturesNameIsNeverTakenWithoutItsBytesCompared(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        byte[] bytes = ImagesTest.square("harbour");
        String name = Images.sha256(bytes).substring(0, 16) + ".png";
        Path file = Images.imagesDir(store).resolve(name);
        Files.createDirectories(file.getParent());
        Files.write(file, ImagesTest.square("something else entirely"));   // other bytes at the name the picture will have
        Images.Kept k = Images.keepBytes(store, bytes, "image/png", "Hollow Bay harbour", "The harbour.", "https://pictures.example/harbour.png", "", "", Map.of(), "Brave");
        assertArrayEquals(bytes, Files.readAllBytes(Images.kept(store, RemovePictureTest.fileName(k))), "the picture's own bytes are written over what lay there");
        // an entry whose file was changed under it: handed back with its own bytes written again
        Files.write(file, ImagesTest.square("changed under it"));
        Images.Kept again = Images.keepBytes(store, bytes, "image/png", "The same", "Again.", "https://mirror.example/harbour.png", "", "", Map.of(), "Brave");
        assertEquals(k.id(), again.id());
        assertArrayEquals(bytes, Files.readAllBytes(file), "what is handed out is the picture");
    }

    @Test void aCandidateThatIsTheTileItselfIsNotKeptAndTheTraceSaysSo(@TempDir Path tmp) throws Exception {
        LibraryStore store = new LibraryStore(tmp.resolve("lib")); store.init();
        byte[] tile = RemovedTile.forName("x.png");
        Images.Removed r = assertThrows(Images.Removed.class, () -> Images.keepBytes(store, tile, "image/png", "Fetched back", "", "https://mirror.example/removed.png", "", "", Map.of(), "Brave"));
        assertEquals(Images.TILE_SAID, r.getMessage());
        assertEquals(Images.TILE_SAID, assertThrows(Images.Removed.class, () -> Images.keep(store, new Images.Found("https://mirror.example/removed.webp", "", "x", "Brave", 0, 0, ""), new Images.Fetched(RemovedTile.forName("x.webp"), "image/webp"), "", "", null)).getMessage());
        assertTrue(Images.onShelves(store).isEmpty());
        // a run meets it among its candidates: passed over before any call, on its trace
        ImagesTest.seeingDefault();
        Images.Fetcher was = Images.FETCHER;
        Images.FETCHER = url -> new Images.Fetched(tile, "image/png");
        List<ObjectNode> events = new ArrayList<>();
        try {
            RunPictures pictures = new RunPictures(store, l -> { }, (t, o) -> { if (t.equals("picture")) events.add(o); });
            List<RunPictures.Looked> looked = pictures.judgeAll("a lighthouse", List.of(new Images.Found("https://mirror.example/removed.png", "https://mirror.example/", "A lighthouse", "Brave", 0, 0, "")), pictures.new Pass("a lighthouse"), l -> { });
            assertEquals(Images.TILE_SAID, looked.get(0).skipped()); assertNull(looked.get(0).judged());
            assertTrue(events.stream().anyMatch(o -> o.path("skipped").asText().equals(Images.TILE_SAID)), events.toString());
        } finally { Images.FETCHER = was; }
    }
}
