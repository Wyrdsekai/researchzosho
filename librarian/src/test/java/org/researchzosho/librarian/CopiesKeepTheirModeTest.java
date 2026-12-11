package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Layer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A library's files keep their mode, and their times, when an act on its folder copies them (stage 3, after the file-system review): as
 * the platform's own copy gave them before the copies went through a reader of their own. A file the program made the owner's alone (a
 * library's database passwords, its spending caps, a setting written by settings set) stays so after a move, a take-in from another disk,
 * a bringing-back and in the library's copy.
 */
class CopiesKeepTheirModeTest {
    @TempDir Path tmp;

    /** Modes are Linux's and macOS's: Windows keeps an access list and attributes in their place (what the layer's copies keep there: SealedDifferentialTest). */
    @BeforeEach void modes() { Assumptions.assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"), "the modes of Linux and macOS (Windows keeps access lists in their place)"); }

    @AfterEach void back() throws IOException { Config.set(AccountService.ROOT, ""); LibraryPlaces.OPEN_FOLDERS = true; }

    static final Map<String, String> MODES = Map.of("databases.json", "rw-------", "notes.md", "rw-r--r--", "run.sh", "rwxr-xr-x", "shared.txt", "rw-r-----");

    static String mode(Path p) throws Exception { return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS)); }

    /** The files of {@link #MODES} in {@code dir}, each with its mode and a time of its own. */
    static void made(Path dir) throws Exception {
        Files.createDirectories(dir);
        long t = 1_700_000_000_000L;
        for (Map.Entry<String, String> e : MODES.entrySet()) {
            Path f = Files.writeString(dir.resolve(e.getKey()), "the content of " + e.getKey());
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(e.getValue()));
            Files.setLastModifiedTime(f, FileTime.fromMillis(t += 60_000));
        }
    }

    @Test
    void aCopyTreeGivesEachFileTheModeAndTheTimeThePlatformsCopyGives() throws Exception {
        Path from = tmp.resolve("from").resolve("home");
        made(from);
        Path dev = Files.createDirectories(tmp.resolve("dev"));
        LibraryPlaces.copyTree(tmp.resolve("from"), tmp.resolve("to"), rel -> true);
        for (String name : MODES.keySet()) {
            Path copy = dev.resolve(name);
            Files.copy(from.resolve(name), copy, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);   // what dev's put did
            Path now = tmp.resolve("to").resolve("home").resolve(name);
            assertEquals(mode(copy), mode(now), name);
            assertEquals(Files.getLastModifiedTime(from.resolve(name)), Files.getLastModifiedTime(now), name);
        }
        assertEquals("rw-------", mode(tmp.resolve("to").resolve("home").resolve("databases.json")));
    }

    @Test
    void theCopyPassReaderGivesTheModeOnBothItsRoads() throws Exception {
        Path root = tmp.resolve("library");
        made(root.resolve("catalog"));
        Path dev = Files.createDirectories(tmp.resolve("dev"));
        for (String name : MODES.keySet()) Files.copy(root.resolve("catalog").resolve(name), dev.resolve(name), LinkOption.NOFOLLOW_LINKS);   // the platform's copy, this machine's umask taking its part
        for (boolean open : new boolean[]{true, false}) {
            LibraryPlaces.OPEN_FOLDERS = open;
            Path to = tmp.resolve("copy-" + open);
            for (String name : MODES.keySet()) {
                Path t = to.resolve("catalog").resolve(name);
                LibraryPlaces.putFrom(root, "catalog/" + name, t, 1_700_000_000_000L);
                assertEquals(mode(dev.resolve(name)), mode(t), name + (open ? " through the open folders" : " by looking at each part"));
                assertEquals(FileTime.fromMillis(1_700_000_000_000L), Files.getLastModifiedTime(t));
            }
        }
    }

    @Test
    void aLibraryMovedByItsKeeperKeepsAFileItMadeOwnerOnly() throws Exception {
        Path accounts = tmp.resolve("accounts");
        Config.set(AccountService.ROOT, accounts.toString());
        try (AccountStore store = AccountStore.open(accounts.resolve("accounts.db").toString())) {
            AccountStore.Library lib = AccountService.newAccount(store, accounts, "Harbour Desk", "", false, "the test").library();
            LibraryStore ls = new LibraryStore(LibraryPlaces.library(lib));
            Path own = Files.writeString(ls.root().resolve("catalog").resolve("passwords.json"), "{\"a\": \"the password of a database\"}");
            Files.setPosixFilePermissions(own, PosixFilePermissions.fromString("rw-------"));
            Path open = Files.writeString(ls.rawDir().resolve("harbour.md"), "The harbour was built in stages.\n");
            Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rw-r--r--"));
            PrintStream quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
            assertEquals(0, AccountsCli.places(store, lib, "move", tmp.resolve("second-disk"), false, quiet));
            LibraryStore moved = new LibraryStore(LibraryPlaces.library(store.library(lib.id())));
            assertEquals("rw-------", mode(moved.root().resolve("catalog").resolve("passwords.json")), "owner-only after the move");
            Path ref = Files.writeString(tmp.resolve("reference.md"), "a reference");
            Files.setPosixFilePermissions(ref, PosixFilePermissions.fromString("rw-r--r--"));
            assertEquals(mode(Files.copy(ref, tmp.resolve("reference-copy.md"))), mode(moved.rawDir().resolve("harbour.md")), "as the platform's copy gives it here");
            assertEquals(Layer.encrypted(ls.root()), Layer.encrypted(moved.root()));
        }
    }
}
