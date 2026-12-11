package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Layer;
import org.researchzosho.files.OnDisk;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a library writes in its own folder is the library's, and the service reads it as such (round F, the second review, S1, S5 and
 * S16, each proved on c8e057ed): a folder whose name holds a line break wrote lines of its own into the copy's list, and the next copy
 * pass removed the absolute path one of them named; a folder swapped for a link after the walk saw it was read through into the copy;
 * a lease file naming another machine kept the library from ever being taken out of service, and a link to /dev/zero there was read
 * for ever.
 */
class PlacesFolderTrustTest {
    @TempDir Path tmp;
    AccountStore store;

    @AfterEach void down() throws Exception { Config.set(LibraryPlaces.COPIES, ""); if (store != null) store.close(); }

    @Test
    void aNameWithALineBreakIsNotCopiedAndTheListNeverNamesAPlaceOutsideTheCopy() throws Exception {
        Config.set(LibraryPlaces.COPIES, tmp.resolve("copies").toString());
        store = AccountStore.open(tmp.resolve("accounts.db").toString());
        AccountStore.Account a = store.createAccount("Mal Example", "mal@example.org", false);
        Path victim = Files.createDirectories(tmp.resolve("another-library/library/catalog")).resolve("library.md");
        Files.writeString(victim, "another account's library\n");
        Path folder = tmp.resolve("root/libraries/mal"), lib = folder.resolve("library");
        Files.createDirectories(lib.resolve("catalog"));
        Files.writeString(lib.resolve("catalog/library.md"), "id: lib_mal\nname: mal\n");
        Path p = lib.resolve("x\n-1\t0\t");
        for (Path part : victim.getParent()) p = p.resolve(part.toString());
        Files.createDirectories(p);
        Files.writeString(p.resolve("library.md"), "decoy");
        store.addLibrary("lib_mal", "mal", "Mal", a.id(), folder.toString());
        LibraryPlaces places = new LibraryPlaces(store);
        places.bringUp(store.library("lib_mal"), 1, false);
        String manifest = Files.readString(tmp.resolve("copies/lib_mal/manifest.tsv"));
        assertFalse(manifest.contains(victim.toString()) || manifest.contains("x\n"), "nothing of the name is in the list: " + manifest);
        assertTrue(manifest.contains("catalog/library.md"), "the library's own files are: " + manifest);
        // a list that names a place outside the copy, as an older pass could have written it: the pass removes nothing outside
        Files.writeString(tmp.resolve("copies/lib_mal/manifest.tsv"), manifest + "12\t0\t" + victim + "\n12\t0\t../../another-library/library/catalog/library.md\n");
        places.bringUp(store.library("lib_mal"), 1, false);
        assertTrue(Files.exists(victim), "a file outside the library and its copy stays");
        assertEquals("another account's library\n", Files.readString(victim));
        for (String bad : new String[]{"/etc/passwd", "../x", "a/../../x", "a//b", "./a", "a\nb", "a\tb", "C:/x", "a\\b"}) assertFalse(LibraryPlaces.safeRel(bad), bad);
        assertTrue(LibraryPlaces.safeRel("catalog/library.md"));
    }

    @Test
    void aFolderSwappedForALinkIsNotReadThrough() throws Exception {
        Path outside = Files.createDirectories(tmp.resolve("host-secrets"));
        Files.writeString(outside.resolve("own-keys.key"), "THE-SEALING-KEY\n");
        Path lib = Files.createDirectories(tmp.resolve("lib/library"));
        Files.createSymbolicLink(lib.resolve("evil"), outside);   // what a container swaps in after the walk saw a folder there
        Path copy = tmp.resolve("copy/files/library/evil/own-keys.key");
        assertThrows(LibraryPlaces.LinkOnTheWay.class, () -> LibraryPlaces.putFrom(lib, "evil/own-keys.key", copy, System.currentTimeMillis()));
        assertFalse(Files.exists(copy, LinkOption.NOFOLLOW_LINKS), "nothing of the outside file is in the copy");
        // a file named as a link itself is not read either; a plain file is
        Files.createSymbolicLink(lib.resolve("key-link"), outside.resolve("own-keys.key"));
        assertThrows(IOException.class, () -> LibraryPlaces.putFrom(lib, "key-link", tmp.resolve("copy/files/key-link"), 0));
        Files.createDirectories(lib.resolve("catalog"));
        Files.writeString(lib.resolve("catalog/library.md"), "id: lib_x\n");
        LibraryPlaces.putFrom(lib, "catalog/library.md", tmp.resolve("copy/files/catalog/library.md"), 1_000);
        assertEquals("id: lib_x\n", Files.readString(tmp.resolve("copy/files/catalog/library.md")));
    }

    @Test
    void theCopyPassReadsALibraryWorkedThroughTheLayerAsItLiesOnBothRoads() throws Exception {
        // a library's folder as the service hands it to the copy pass (marked for that act), its library also worked through the layer
        Path folder = tmp.resolve("root/libraries/ann"), lib = folder.resolve("library");
        LibraryStore store = new LibraryStore(lib); store.init();
        Files.writeString(lib.resolve("catalog/library.md"), "id: lib_ann\n");
        Path outside = Files.createDirectories(tmp.resolve("host-secrets"));
        Files.writeString(outside.resolve("own-keys.key"), "THE-SEALING-KEY\n");
        Files.createSymbolicLink(lib.resolve("catalog/link.md"), lib.resolve("catalog/library.md").getFileName());
        Files.createSymbolicLink(lib.resolve("evil"), outside);
        Path act = Layer.asItLies(folder);
        // the pass is handed the names of its own listing, which are the library's names on disk: an encrypted library's sealed under its key
        LibraryPlaces.Names names = LibraryPlaces.Names.of(act);
        String link = names.inFolder("library/catalog/link.md"), beyond = names.inFolder("library/evil/own-keys.key"), catalog = names.inFolder("library/catalog/library.md");
        boolean was = LibraryPlaces.OPEN_FOLDERS;
        try {
            for (boolean openFolders : new boolean[]{true, false}) {
                LibraryPlaces.OPEN_FOLDERS = openFolders;   // false: the road of a system with no open folders
                String road = openFolders ? "open folders" : "a name at a time";
                Path copy = tmp.resolve("copy-" + openFolders);
                assertThrows(LibraryPlaces.LinkOnTheWay.class, () -> LibraryPlaces.putFrom(act, link, copy.resolve("link.md"), 0), "a file that is a link: " + road);
                assertThrows(LibraryPlaces.LinkOnTheWay.class, () -> LibraryPlaces.putFrom(act, beyond, copy.resolve("own-keys.key"), 0), "a folder that is a link: " + road);
                LibraryPlaces.putFrom(act, catalog, copy.resolve("library.md"), 1_000);
                if (names.sealed()) { try (InputStream disk = new FileInputStream(OnDisk.file(names.at(Layer.asItLies(lib), "catalog/library.md")))) { assertArrayEquals(disk.readAllBytes(), Files.readAllBytes(copy.resolve("library.md")), road + ": the file as it lies, sealed"); } }
                else assertEquals("id: lib_ann\n", Files.readString(copy.resolve("library.md")), road);
                assertFalse(Files.exists(copy.resolve("own-keys.key"), LinkOption.NOFOLLOW_LINKS), road);
            }
        } finally { LibraryPlaces.OPEN_FOLDERS = was; }
    }

    @Test
    void aCopyPassWritesItsCopyAsItLiesWhenTheCopysOwnLibraryIsWorkedThroughTheLayer() throws Exception {
        Config.set(LibraryPlaces.COPIES, tmp.resolve("copies").toString());
        store = AccountStore.open(tmp.resolve("accounts.db").toString());
        AccountStore.Account a = store.createAccount("Ann Example", "ann@example.org", false);
        Path folder = tmp.resolve("root/libraries/ann"), lib = folder.resolve("library");
        Files.createDirectories(lib.resolve("catalog"));
        Files.writeString(lib.resolve("catalog/library.md"), "id: lib_ann\nname: ann\n");
        store.addLibrary("lib_ann", "ann", "Ann", a.id(), folder.toString());
        LibraryPlaces places = new LibraryPlaces(store);
        places.bringUp(store.library("lib_ann"), 1, false);
        new LibraryStore(tmp.resolve("copies/lib_ann/files/library"));   // the copy's library opened, as packing a held library opens it
        Files.writeString(lib.resolve("catalog/more.md"), "more\n");
        Files.delete(lib.resolve("catalog/library.md"));
        Files.writeString(lib.resolve("catalog/library.md"), "id: lib_ann\nname: ann again\n");
        places.bringUp(store.library("lib_ann"), 1, false);   // the next pass writes into that copy as it lies
        assertEquals("more\n", Files.readString(tmp.resolve("copies/lib_ann/files/library/catalog/more.md")));
        assertEquals("id: lib_ann\nname: ann again\n", Files.readString(tmp.resolve("copies/lib_ann/files/library/catalog/library.md")));
    }

    @Test
    void aLeaseFileInTheLibrarysFolderDecidesNothingForTheService() throws Exception {
        store = AccountStore.open(tmp.resolve("accounts.db").toString());
        AccountStore.Account a = store.createAccount("Ann Example", "ann@example.org", false);
        Path folder = tmp.resolve("root/libraries/ann");
        Files.createDirectories(folder.resolve("library/catalog"));
        Files.writeString(folder.resolve("library/catalog/serve.lock"), "1\tsome-other-host\t9999-01-01T00:00:00Z\n");
        store.addLibrary("lib_ann", "ann", "Ann's", a.id(), folder.toString());
        long was = LibraryPlaces.STOP_WAIT_MS;
        LibraryPlaces.STOP_WAIT_MS = 800;
        try {
            new LibraryPlaces(store).outOfService(store.library("lib_ann"), "removed");
            assertEquals("removed", store.library("lib_ann").state(), "taken out of service by the store's own lease");
        } finally { LibraryPlaces.STOP_WAIT_MS = was; }
        // a lease file that is a link, to a device that never ends, is no holder, and is not read
        Path zero = Path.of("/dev/zero");
        assumeTrue(Files.exists(zero));
        LibraryStore own = new LibraryStore(tmp.resolve("own")); own.init();
        Path lock = own.root().resolve("catalog/serve.lock");
        Files.deleteIfExists(lock);
        Files.createSymbolicLink(lock, zero);
        assertNull(Lease.holder(own));
    }
}
