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
import org.researchzosho.files.LibraryKey;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.OnDisk;
import org.researchzosho.files.RootRecord;

import java.io.FileOutputStream;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A library's key through its grace and its removal (stage 3, after the keys review): it stays while the library can be taken back, goes
 * at the sweep of the library's own removal (or with its account, when no such sweep would come), a deletion that another reader of the
 * store kept from finishing is owed and finished, this process lets go of its copy, a take undoes only the key it wrote, a release that
 * stopped part way loses its row a day later, and a library's start clears a crash's leftover and never writes a record over files.
 */
class KeyGraceTest {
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

    private int made;

    /** A new account's library with words in it; each under a name of its own. */
    AccountStore.Library library(AccountStore store) throws IOException {
        String name = List.of("Harbour Desk", "Quay Desk", "Pier Desk", "Jetty Desk").get(made++);
        AccountStore.Library lib = AccountService.newAccount(store, root, name, "", false, "the test").library();
        Files.writeString(new LibraryStore(LibraryPlaces.library(lib)).rawDir().resolve("harbour.md"), WORDS);
        return lib;
    }

    static AccountStore.Aside removal(AccountStore store, String id) throws IOException {
        return store.asides(id).stream().filter(a -> a.why().equals("removed") && a.path().endsWith("-removed")).findFirst().orElseThrow();
    }

    /** The library taken back from where its removal set it aside, and its words read there. */
    String takenBack(AccountStore store, AccountStore.Aside removal) throws IOException {
        LibraryPlaces.Taken t = new LibraryPlaces(store).take(LibraryPlaces.library(Path.of(removal.path())), null, root);
        return Files.readString(new LibraryStore(LibraryPlaces.library(t.library())).rawDir().resolve("harbour.md"));
    }

    // ---- the grace ----

    @Test
    void anOlderAsideThatComesDueInTheGraceLeavesTheKeyAndTheLibraryComesBack() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = library(store);
            Path older = Files.createDirectories(root.resolve("aside").resolve("older-folder-moved"));   // a move's old folder, its own grace
            store.aside(older.toString(), lib.id(), "moved", System.currentTimeMillis() + 3_600_000L, "");
            assertEquals(0, AccountsCli.places(store, lib, "delete", null, false, QUIET));
            AccountStore.Aside removal = removal(store, lib.id());
            store.asideDueNow(older.toString());   // the older grace ends first
            assertEquals(1, new LibraryPlaces(store).sweep());
            assertFalse(Files.exists(older), "the older aside went");
            assertNotNull(store.libraryKey(lib.id()), "the key of a library still in its grace stays");
            assertEquals(WORDS, takenBack(store, removal));
        }
    }

    @Test
    void aMoveThenADeleteWithGraceKeepsTheKeyWhenTheMovesAsideGoes() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = library(store);
            assertEquals(0, AccountsCli.places(store, lib, "move", tmp.resolve("second-disk"), false, QUIET));
            assertTrue(store.asides(lib.id()).stream().anyMatch(a -> a.why().equals("moved")), "the move set its old folder aside");
            assertEquals(0, AccountsCli.places(store, store.library(lib.id()), "delete", null, false, QUIET));
            for (AccountStore.Aside a : store.asides(lib.id())) if (a.why().equals("moved")) store.asideDueNow(a.path());
            AccountStore.Aside removal = removal(store, lib.id());
            new LibraryPlaces(store).sweep();
            assertNotNull(store.libraryKey(lib.id()));
            assertEquals(WORDS, takenBack(store, removal));
        }
    }

    @Test
    void aLibraryDeletedWithItsGraceComesBackWithItsKey() throws Exception {   // the control: nothing older set aside
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = library(store);
            assertEquals(0, AccountsCli.places(store, lib, "delete", null, false, QUIET));
            AccountStore.Aside removal = removal(store, lib.id());
            assertEquals(0, new LibraryPlaces(store).sweep(), "nothing due yet");
            assertEquals(WORDS, takenBack(store, removal));
        }
    }

    @Test
    void theKeyGoesAtTheSweepOfTheLibrarysOwnRemoval() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = library(store);
            assertEquals(0, AccountsCli.places(store, lib, "delete", null, false, QUIET));
            AccountStore.Aside removal = removal(store, lib.id());
            Path set = Path.of(removal.path());
            for (AccountStore.Aside a : store.asides(lib.id())) store.asideDueNow(a.path());   // its grace over
            new LibraryPlaces(store).sweep();
            assertNull(store.libraryKey(lib.id()), "its key went with it");
            assertFalse(Files.exists(Layer.asItLies(set)), "and its folder");
        }
    }

    @Test
    void anAccountRemovedTakesTheKeysOfItsLibrariesOutOfService() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library moving = library(store);
            AccountStore.Account a = store.account(moving.owner());
            AccountStore.Library letGo = AccountService.newLibrary(store, root, a, "Second desk");
            // one out of service with no removal aside (stopped in a move: only its old folder set aside), one deleted with its grace
            store.libraryState(moving.id(), "moving");
            Path older = Files.createDirectories(root.resolve("aside").resolve("moving-folder-moved"));
            store.aside(older.toString(), moving.id(), "moved", System.currentTimeMillis() + 3_600_000L, "");
            assertEquals(0, AccountsCli.places(store, letGo, "delete", null, false, QUIET));
            AccountActs.remove(store, store.account(a.id()), AccountActs.By.cli());
            assertNull(store.libraryKey(moving.id()), "no sweep of a removal comes for it: destroyed with its account");
            assertNotNull(store.libraryKey(letGo.id()), "its removal's aside is due now: the sweep takes it");
            new LibraryPlaces(store).sweep();
            assertNull(store.libraryKey(letGo.id()));
            assertEquals(List.of(), store.asides(moving.id()));
        }
    }

    // ---- the deletion itself, and this process's copy ----

    @Test
    void aKeyDeletedWhileAnotherProgramReadsTheStoreIsOwedThenCutAtTheNextSweep() throws Exception {
        Path db = root.resolve("accounts.db");
        try (AccountStore store = AccountStore.open(db.toString())) {
            AccountStore.Library lib = library(store);
            byte[] form = Base64.getEncoder().encodeToString(store.libraryKey(lib.id()).wrapped()).getBytes(StandardCharsets.US_ASCII);
            ByteArrayOutputStream said = new ByteArrayOutputStream();
            try (Connection reader = DriverManager.getConnection("jdbc:sqlite:" + db)) {   // an operator's sqlite3, a backup: a read held open
                reader.setAutoCommit(false);
                try (Statement s = reader.createStatement(); ResultSet r = s.executeQuery("SELECT count(*) FROM library_keys")) { r.next(); }
                assertEquals(0, AccountsCli.places(store, lib, "delete", null, true, new PrintStream(said, true, StandardCharsets.UTF_8)));
                assertTrue(said.toString(StandardCharsets.UTF_8).contains(LibraryKeys.owedSentence(AccountStore.KeyDeleted.OWED)), said.toString(StandardCharsets.UTF_8));
                assertNull(store.libraryKey(lib.id()), "the row is deleted");
                assertEquals(List.of(lib.id()), store.keysOwed());
                assertTrue(holds(storeBytes(db), form), "what the answer says: the log keeps its old bytes for now");
                reader.rollback();
            }
            new LibraryPlaces(store).sweep();
            assertEquals(List.of(), store.keysOwed());
            assertFalse(holds(storeBytes(db), form), "cut at the sweep");
            // with no other reader, the deletion is whole at once, and the answer says nothing more
            AccountStore.Library other = library(store);
            assertEquals(AccountStore.KeyDeleted.DONE, LibraryKeys.destroy(store, other.id()));
            assertEquals("", LibraryKeys.owedSentence(AccountStore.KeyDeleted.DONE));
        }
    }

    static byte[] storeBytes(Path db) throws IOException {
        byte[] a = Files.readAllBytes(db);
        Path wal = db.resolveSibling(db.getFileName() + "-wal");
        byte[] b = Files.exists(wal) ? Files.readAllBytes(wal) : new byte[0];
        byte[] all = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }

    static boolean holds(byte[] hay, byte[] needle) {
        outer: for (int i = 0; i + needle.length <= hay.length; i++) { for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer; return true; }
        return false;
    }

    @Test
    void theProcessThatRemovesALibraryLetsGoOfItsKeyAlsoWhenAnotherDeletedTheRowFirst() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = library(store);
            LibraryStore ls = new LibraryStore(LibraryPlaces.library(lib));
            store.deleteLibraryKey(lib.id());   // another process of the service removed it a moment ago
            assertEquals(WORDS, Files.readString(ls.rawDir().resolve("harbour.md")), "this process still holds its copy");
            assertEquals(AccountStore.KeyDeleted.NONE, LibraryKeys.destroy(store, lib.id()));
            IOException gone = assertThrows(IOException.class, () -> Files.readString(ls.rawDir().resolve("harbour.md")));
            assertTrue(gone.getMessage().contains("no account service here keeps its key"), gone.getMessage());
        }
    }

    @Test
    void anArchivesTakeUndoesOnlyAKeyItWrote() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString()); AccountStore another = AccountStore.open(root.resolve("accounts.db").toString())) {
            String id = LibraryStore.newId();
            Path folder = Files.createDirectories(tmp.resolve("unpacked"));
            MasterKey m = MasterKey.read(LibraryKeys.masterFile());
            byte[] keyBytes = Keys.newKeyBytes();
            byte[] wrapped = m.wrap(id, keyBytes);
            String otherId = new LibraryKey(keyBytes).idHex();
            // another take of the same archive, on a connection of its own (another process), has written its key: this take's keyer
            // refuses, and its undo, which the unpacking calls on every failure, takes away only a row its own making wrote: none here
            another.masterFirst(m.idHex());
            assertTrue(another.addLibraryKey(id, wrapped, m.idHex()));
            LibraryArchive.Keyer keyer = LibraryArchive.service(store);
            assertThrows(KeyProblem.class, () -> keyer.key(id, folder));
            keyer.undo(id);
            assertNotNull(store.libraryKey(id), "the other take's key stays");
            assertEquals(otherId, MasterKey.keyIdOf(store.libraryKey(id).wrapped()));
            // a take that wrote its own key takes it away again
            String mine = LibraryStore.newId();
            Path second = Files.createDirectories(tmp.resolve("unpacked-second"));
            LibraryArchive.Keyer own = LibraryArchive.service(store);
            own.key(mine, second);
            own.undo(mine);
            assertNull(store.libraryKey(mine));
        }
    }

    // ---- a release that stopped ----

    @Test
    void aReleaseThatStoppedBeforeItsRowWentLosesTheRowADayLaterWhenItsKeyFileIsHere() throws Exception {
        Path db = root.resolve("accounts.db");
        try (AccountStore store = AccountStore.open(db.toString())) {
            AccountStore.Library lib = library(store);
            AccountStore.WrappedKey w = store.libraryKey(lib.id());
            Path to = tmp.resolve("released");
            assertEquals(0, AccountsCli.places(store, lib, "release", to, false, QUIET));
            assertNull(store.libraryKey(lib.id()));
            // as if it stopped after the key file and the record and before the row's deletion
            assertTrue(store.addLibraryKey(lib.id(), w.wrapped(), w.master()));
            new LibraryPlaces(store).sweep();
            assertNotNull(store.libraryKey(lib.id()), "released less than a day ago: kept");
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); PreparedStatement p = c.prepareStatement("UPDATE libraries SET removed_at = ? WHERE id = ?")) {
                p.setLong(1, System.currentTimeMillis() - 2 * 86_400_000L); p.setString(2, lib.id()); assertEquals(1, p.executeUpdate());
            }
            Path keyFile = KeyFile.of(LibraryKeys.personFolder(), lib.id());
            Path away = Files.move(keyFile, tmp.resolve("aside.key"));
            new LibraryPlaces(store).sweep();
            assertNotNull(store.libraryKey(lib.id()), "its key file is not here: the row is its only key on this machine, and stays");
            Files.move(away, keyFile);
            new LibraryPlaces(store).sweep();
            assertNull(store.libraryKey(lib.id()), "the key is in its file: the service's row goes");
            Keys.letGo(Keys.recordOf(to).keyIdHex());
            assertEquals(WORDS, Files.readString(new LibraryStore(to).rawDir().resolve("harbour.md")), "the library opens with its key file");
        }
    }

    // ---- a library's start ----

    @Test
    void aRecordsLeftoverFromACrashIsClearedAtTheStartAndNeverStopsIt() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            // the row written, then the record's writing stopped after its temporary file
            String id = LibraryStore.newId();
            Path folder = Files.createDirectories(root.resolve("libraries").resolve("crashed"));
            Path library = Files.createDirectories(folder.resolve("library"));
            MasterKey m = MasterKey.read(LibraryKeys.masterFile());
            byte[] keyBytes = Keys.newKeyBytes();
            store.masterFirst(m.idHex());
            store.addLibraryKey(id, m.wrap(id, keyBytes), m.idHex());
            Arrays.fill(keyBytes, (byte) 0);
            File leftover = new File(OnDisk.file(library), RootRecord.NAME + ".t1a2b3c");   // on the disk, by java.io: no layer between
            try (FileOutputStream o = new FileOutputStream(leftover)) { o.write(new byte[128]); }
            store.addLibrary(id, "crashed", "Crashed", AccountService.newAccount(store, root, "Lighthouse Desk", "", false, "the test", false).account().id(), folder.toString());
            LibraryKeys.ready(store, store.library(id), library);
            assertTrue(RootRecord.in(library), "the record written");
            assertFalse(leftover.exists(), "the leftover cleared");
            // and beside a record that is there
            AccountStore.Library lib = library(store);
            File other = new File(OnDisk.file(LibraryPlaces.library(lib)), RootRecord.NAME + ".t4d5e6f");
            try (FileOutputStream o = new FileOutputStream(other)) { o.write(new byte[128]); }
            LibraryKeys.ready(store, lib, LibraryPlaces.library(lib));
            assertFalse(other.exists());
        }
    }

    @Test
    void aRowThatNamesAnotherLibrarysEncryptedFolderIsNeverStarted() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = library(store);
            store.addLibrary("lib_0000000000000000", "not-hers", "Not hers", lib.owner(), lib.folder());   // a row that names her folder for another library
            AccountStore.Library wrong = store.library("lib_0000000000000000");
            IOException e = assertThrows(IOException.class, () -> new ChildLibraries(store, "http://127.0.0.1:47999").start(wrong, 1));
            assertEquals(LibraryKeys.CANNOT_OPEN, e.getMessage(), "refused before any process of its own, with no path of the machine");
            assertEquals(RootRecord.SERVICE, Keys.recordOf(LibraryPlaces.library(lib)).holder());
            assertEquals(lib.id(), Keys.recordOf(LibraryPlaces.library(lib)).id(), "her folder's record is as it was");
        }
    }

    @Test
    void aStartNeverWritesARecordIntoAFolderThatHoldsFilesAndNamesTheFileItMisses() throws Exception {
        try (AccountStore store = AccountStore.open(root.resolve("accounts.db").toString())) {
            AccountStore.Library lib = library(store);
            Path library = LibraryPlaces.library(lib);
            assertTrue(new File(OnDisk.file(library), RootRecord.NAME).delete());
            Keys.letGo(MasterKey.keyIdOf(store.libraryKey(lib.id()).wrapped()));
            IOException refused = assertThrows(IOException.class, () -> LibraryKeys.ready(store, lib, library));
            assertEquals("The library \"" + lib.title() + "\" is encrypted, and its folder at " + library + " holds files and not the file " + RootRecord.NAME
                    + " that says which key opens them, so it is not started. Put that file back from a copy of the folder. Nothing was changed.", refused.getMessage());
            assertFalse(RootRecord.in(library), "no record written over its files");
            // a folder with a record and no key kept for it: the file is named, and what to do when it is not the program's
            AccountStore.Library second = AccountService.newLibrary(store, root, store.account(lib.owner()), "Second desk");
            store.deleteLibraryKey(second.id());
            IOException noRow = assertThrows(IOException.class, () -> LibraryKeys.ready(store, second, LibraryPlaces.library(second)));
            assertTrue(noRow.getMessage().contains("holds the file " + RootRecord.NAME + ", which says so") && noRow.getMessage().contains("move it out of the folder"), noRow.getMessage());
        }
    }
}
