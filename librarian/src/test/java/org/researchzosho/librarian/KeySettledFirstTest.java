package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.KeyFile;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A take and a release settle the key before anything moves (stage 3, after the keys review): the master key read and the key wrapped
 * into the store, or the person's key file written and the record saying so, and only then the folder moved. Whatever stops them leaves
 * the library where it was, under the key it had, and says so.
 */
class KeySettledFirstTest {
    @TempDir Path tmp;
    Path root;

    @BeforeEach void keys() throws IOException {
        root = tmp.resolve("accounts");
        Config.set(AccountService.ROOT, root.toString());
        LiveKeys.on(tmp);
    }

    @AfterEach void back() throws IOException {
        LiveKeys.off();
        Config.set(AccountService.ROOT, "");
        LibraryKeys.forget();
    }

    static final String WORDS = "The harbour was built in stages.\n";
    static final PrintStream QUIET = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

    /** A person's own encrypted library with words in it: its id. */
    static String own(Path lib) throws IOException {
        Files.createDirectories(lib);
        String id = LibraryStore.newId();
        LiveKeys.own(lib, id);
        LibraryStore ls = new LibraryStore(lib); ls.mint(id); ls.init(); ls.setName("Harbour notes");
        Files.writeString(ls.rawDir().resolve("harbour.md"), WORDS);
        return id;
    }

    static List<String> under(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) { return s.map(p -> p.getFileName().toString()).sorted().toList(); }
    }

    @Test
    void aTakeWithNoMasterKeyMovesNothingAndSaysSo() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Account keeper = AccountService.newAccount(store, root, "Harbour Desk", "", false, "the test", false).account();
            Path own = tmp.resolve("own-library");
            String id = own(own);
            List<String> rootBefore = under(root);
            Path keyFile = KeyFile.of(LibraryKeys.personFolder(), id);
            Files.delete(LibraryKeys.masterFile());
            LibraryKeys.forget();
            KeyProblem refused = assertThrows(KeyProblem.class, () -> new LibraryPlaces(store).take(own, keeper, root, null, keyFile));
            assertTrue(refused.getMessage().endsWith(" Nothing was taken in: the library is where it was, at " + own.toRealPath() + "."), refused.getMessage());
            assertTrue(Files.isDirectory(Layer.asItLies(own)), "the person's folder stays where it was");
            assertEquals(rootBefore, under(root), "nothing made under the accounts' root");
            assertNull(store.library(id));
            assertNull(store.libraryKey(id));
            assertEquals(RootRecord.PERSON, Keys.recordOf(own).holder());
            Keys.letGo(Keys.recordOf(own).keyIdHex());
            assertEquals(WORDS, Files.readString(new LibraryStore(own).rawDir().resolve("harbour.md")), "it opens with its key file as before");
        }
    }

    @Test
    void aTakeStoppedAfterItsKeyWasWrittenTakesThatRowAwayAndTheLibraryStaysThePersons() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Account keeper = AccountService.newAccount(store, root, "Harbour Desk", "", false, "the test", false).account();
            Path own = tmp.resolve("own-library");
            String id = own(own);
            Path keyFile = KeyFile.of(LibraryKeys.personFolder(), id);
            try (Lease served = Lease.acquire(new LibraryStore(own))) {   // served by a process of the person's: the take stops after the key is in the store
                IOException stopped = assertThrows(IOException.class, () -> new LibraryPlaces(store).take(own, keeper, root, null, keyFile));
                assertTrue(stopped.getMessage().contains("is being served"), stopped.getMessage());
            }
            assertNull(store.libraryKey(id), "the row it wrote is taken away");
            assertNull(store.library(id));
            assertEquals(RootRecord.PERSON, Keys.recordOf(own).holder(), "its record still says the person holds it");
            // and once nothing serves it, the take is whole
            LibraryPlaces.Taken t = new LibraryPlaces(store).take(own, keeper, root, null, keyFile);
            assertNotNull(store.libraryKey(id));
            Path at = LibraryPlaces.library(t.library());
            assertEquals(RootRecord.SERVICE, Keys.recordOf(at).holder());
            assertEquals(WORDS, Files.readString(new LibraryStore(at).rawDir().resolve("harbour.md")));
        }
    }

    @Test
    void aReleaseThatCannotMoveLeavesTheLibraryWithTheServiceUnderItsKeyAsItWas() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = AccountService.newAccount(store, root, "Harbour Desk", "", false, "the test").library();
            Path library = LibraryPlaces.library(lib);
            Files.writeString(new LibraryStore(library).rawDir().resolve("harbour.md"), WORDS);
            Path blocked = Files.writeString(tmp.resolve("a-file"), "not a folder");   // where the library is to go lies under a file: the move fails
            IOException stopped = assertThrows(IOException.class, () -> AccountsCli.places(store, lib, "release", blocked.resolve("released"), false, QUIET));
            assertTrue(stopped.getMessage().startsWith("The library \"" + lib.title() + "\" was not let go: ") && stopped.getMessage().endsWith(" It is where it was."), stopped.getMessage());
            assertFalse(Files.exists(KeyFile.of(LibraryKeys.personFolder(), lib.id())), "the key file it wrote is gone again");
            assertEquals(RootRecord.SERVICE, Keys.recordOf(library).holder(), "its record says the service holds it again");
            assertNotNull(store.libraryKey(lib.id()));
            assertEquals("active", store.library(lib.id()).state());
            Keys.letGo(Keys.recordOf(library).keyIdHex());
            assertEquals(WORDS, Files.readString(new LibraryStore(library).rawDir().resolve("harbour.md")), "found again through the store");
        }
    }

    @Test
    void aReleaseWhoseKeyFileCannotBeWrittenMovesNothing() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = AccountService.newAccount(store, root, "Harbour Desk", "", false, "the test").library();
            Path library = LibraryPlaces.library(lib);
            Files.createDirectories(LibraryKeys.personFolder().getParent());
            Files.writeString(LibraryKeys.personFolder(), "a file where the key folder goes");
            Path to = tmp.resolve("released");
            assertThrows(IOException.class, () -> AccountsCli.places(store, lib, "release", to, false, QUIET));
            assertFalse(Files.exists(to), "nothing moved");
            assertEquals(RootRecord.SERVICE, Keys.recordOf(library).holder());
            assertNotNull(store.libraryKey(lib.id()));
        }
    }
}
