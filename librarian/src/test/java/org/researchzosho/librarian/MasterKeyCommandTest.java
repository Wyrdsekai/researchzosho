package org.researchzosho.librarian;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Keys;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code researchzosho accounts master-key [new | rotate]} (stage 4a): the status form reads only; new makes the service's master key once,
 * with its sentences; a service that encrypts does not start without it, in a sentence for each case; rotate brings a new one in while the
 * service runs, a library made between the steps and during the pass, a machine of the service without the new key holding the switch back,
 * a pass stopped after its switch and run again, a row that does not open left with the old key kept, and the files of each machine put in
 * place by the same command, the old one at .old; every library read meanwhile by the master key its row names.
 */
class MasterKeyCommandTest {
    @TempDir Path tmp;
    final List<String> set = new ArrayList<>();
    AccountStore store; AccountService svc;
    Path master;

    void setting(String key, String value) throws Exception { Config.set(key, value); set.add(key); }

    void start(String encryption) throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        setting(Encryption.SETTING, encryption);
        master = tmp.resolve("service").resolve("accounts-master.key");
        setting(LibraryKeys.MASTER, master.toString());
        SwitchHooks.seenMaster(master);
        SwitchHooks.seenMaster(LibraryKeys.nextFile());
        LibraryKeys.forget();
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
    }

    void serve() throws Exception { svc = AccountService.start(store, "127.0.0.1", 0, self -> new OperatorApiTest.Here(self)); }

    @AfterEach void stop() throws Exception {
        if (svc != null) svc.stop();
        if (store != null) store.close();
        for (String k : set) Config.set(k, "");
        LibraryKeys.forget();
    }

    static List<String> lines(String s) { return s.lines().toList(); }

    /** A library's words read through its folder by this process, its key found afresh through the store and the master keys here. */
    String read(AccountStore.Library l) throws Exception {
        Keys.letGo(MasterKey.keyIdOf(store.libraryKey(l.id()).wrapped()));
        LibraryStore ls = new LibraryStore(LibraryPlaces.library(LibraryPlaces.folder(l)));
        return Files.readString(ls.rawDir().resolve("harbour.md"));
    }

    AccountStore.Library made(String account, String title) throws Exception {
        AccountsCliTest.Ran r = title == null ? AccountsCliTest.run("add", account) : AccountsCliTest.run("library", account, title);
        assertEquals(0, r.code(), r.err());
        AccountStore.Library l = null;
        for (AccountStore.Library x : store.libraries()) if (title == null ? x.title().equals(account) : x.title().equals(title)) l = x;
        Files.writeString(new LibraryStore(LibraryPlaces.library(LibraryPlaces.folder(l))).rawDir().resolve("harbour.md"), "The harbour of " + l.title() + ".\n");
        return l;
    }

    @Test
    void newMakesItOnceAndAServiceThatEncryptsStartsWithItAloneInASentenceForEachCase() throws Exception {
        start(Encryption.REQUIRED);
        Path p = master.toAbsolutePath().normalize();
        assertEquals("This service encrypts its libraries (accounts_encryption is required), and its master key is not at " + p + ". Make it with: researchzosho accounts master-key new", MasterKeyCommand.startRefused(store, false));
        assertEquals("This service encrypts its libraries (accounts_encryption is required), and the service's master key is not at " + p + " on this machine. Copy it from the service's machine to " + p + ", readable by its owner alone, then start the node again.", MasterKeyCommand.startRefused(store, true));
        assertEquals(List.of("No master key is at " + p + ".", "  accounts_encryption is required: every library the service makes is encrypted from its birth.", "  The service does not start without it: researchzosho accounts master-key new makes it."),
                lines(AccountsCliTest.run("master-key").out()));
        AccountsCliTest.Ran refused = AccountsCliTest.run("add", "map room");
        assertEquals(1, refused.code());
        assertEquals("The library \"map room\" was not made: its key is kept under this service's master key, which is not at " + p + ". Make it with: researchzosho accounts master-key new", refused.err().strip());
        assertNull(store.accountByLogin("map room"), "the account whose library could not be made is taken away again");
        AccountsCliTest.Ran made = AccountsCliTest.run("master-key", "new");
        assertEquals(0, made.code(), made.err());
        String id = MasterKey.read(master).idHex();
        assertEquals(List.of("The service's master key is made: " + p + " (id " + id + ").",
                "  Every library this service encrypts has its key kept under it: losing this file loses every encrypted library.",
                "  Every machine that runs this service's libraries needs a copy of it, at the place its accounts_master_key_file names (unset: accounts-master.key in its settings folder).",
                "  Keep one more copy away from this machine, where only you can read it."), lines(made.out()));
        if (File.separatorChar == '/') assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(master)));
        assertEquals(id, store.master("current"));
        AccountsCliTest.Ran again = AccountsCliTest.run("master-key", "new");
        assertEquals(1, again.code());
        assertEquals("There is a master key at " + p + " already (id " + id + "); it was left as it is. researchzosho accounts master-key says what it keeps.", again.err().strip());
        assertNull(MasterKeyCommand.startRefused(store, false));
        AccountStore.Library lib = made("map room", null);
        assertTrue(RootRecord.in(LibraryPlaces.library(LibraryPlaces.folder(lib))), "made encrypted from its birth");
        assertEquals(List.of("The service's master key is at " + p + ", id " + id + ".", "  New libraries' keys are kept under the master key " + id + ", which keeps one library's key now.",
                "  accounts_encryption is required: every library the service makes is encrypted from its birth."), lines(AccountsCliTest.run("master-key").out()));
        // gone from this machine: the service does not start, and no new one is made over the libraries' keys
        Path away = Files.move(master, tmp.resolve("the copy kept away.key"));
        LibraryKeys.forget();
        assertEquals("This service's libraries' keys are kept under the master key " + id + ", which is not at " + p + " on this machine. Put back the copy you keep of it there; a new one would open none of them.", MasterKeyCommand.startRefused(store, false));
        AccountsCliTest.Ran over = AccountsCliTest.run("master-key", "new");
        assertEquals(1, over.code());
        assertEquals("This service's libraries' keys are kept under the master key " + id + ", which is not at " + p + ". Put back the copy you keep of it there; a new one would open none of them. Nothing was made.", over.err().strip());
        assertFalse(Files.exists(master));
        // another key in its place: said, by both ids
        MasterKey.make(master);
        String other = MasterKey.read(master).idHex();
        LibraryKeys.forget();
        assertEquals("The master key at " + p + " has the id " + other + "; this service's libraries' keys are kept under " + id + ". Put back the master key with the id " + id + ".", MasterKeyCommand.startRefused(store, false));
        Files.move(away, master, StandardCopyOption.REPLACE_EXISTING);
        LibraryKeys.forget();
        assertNull(MasterKeyCommand.startRefused(store, false));
        // under off with a library's key in the store, the master key is still needed
        Config.set(Encryption.SETTING, "off");
        Files.move(master, away);
        LibraryKeys.forget();
        assertEquals("This service's libraries' keys are kept under the master key " + id + ", which is not at " + p + " on this machine. Put back the copy you keep of it there; a new one would open none of them.", MasterKeyCommand.startRefused(store, false));
        Files.move(away, master);
    }

    /** The status form under a service that encrypts nothing: one line; and every status leaves the store and the key files as they were. */
    @Test
    void theStatusFormSaysOneLineWhenNothingIsEncryptedAndChangesNothingEver() throws Exception {
        start(Encryption.OFF);
        AccountsCliTest.Ran said = AccountsCliTest.run("master-key");
        assertEquals(0, said.code());
        assertEquals("This service encrypts no library (accounts_encryption is off), so it has no master key and needs none.", said.out().strip());
        if (!Keys.switchEncryptsNew()) {   // under the tests' switch every service keeps encrypted libraries, and needs its master key
            assertNull(MasterKeyCommand.startRefused(store, false));
            assertNull(MasterKeyCommand.startRefused(store, true));
        }
        Config.set(Encryption.SETTING, Encryption.REQUIRED);
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        made("map room", null);
        for (String step : List.of("before a rotation", "during a rotation")) {
            if (step.equals("during a rotation")) assertEquals(0, AccountsCliTest.run("master-key", "rotate", "--begin").code());
            store.close(); store = null;   // every write of the store's in its file
            Map<String, byte[]> before = files(tmp);
            AccountsCliTest.Ran status = AccountsCliTest.run("master-key");
            assertEquals(0, status.code(), status.err());
            Map<String, byte[]> after = files(tmp);
            assertEquals(before.keySet(), after.keySet(), step + ": no file made or removed");
            for (String f : before.keySet()) assertArrayEquals(before.get(f), after.get(f), step + ": " + f + " unchanged");
            store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        }
    }

    /** Every file under {@code dir} with its bytes, but the store's log files, which SQLite keeps as it pleases. */
    static Map<String, byte[]> files(Path dir) throws Exception {
        Map<String, byte[]> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String n = dir.relativize(p).toString();
                if (n.endsWith("-wal") || n.endsWith("-shm")) continue;
                out.put(n, Files.readAllBytes(p));
            }
        }
        return out;
    }

    @Test
    void rotateBringsANewOneInWhileTheServiceRunsStepByStepAndEachMachinePutsItsFilesInPlace() throws Exception {
        start(Encryption.REQUIRED);
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        serve();
        Path p = master.toAbsolutePath().normalize(), next = LibraryKeys.nextFile(), old = LibraryKeys.oldFile();
        String a = MasterKey.read(master).idHex();
        AccountStore.Library one = made("map room", null), two = made("chart room", null);
        // a machine of the service that answers and reads the old key alone
        store.nodeSeen("node_far", "http://127.0.0.1:1", "/srv/far", "test");
        store.nodeMasters("node_far", a);
        // the first step: the new key beside the old one, nothing else changed
        AccountsCliTest.Ran r1 = AccountsCliTest.run("master-key", "rotate", "--begin");
        assertEquals(0, r1.code(), r1.err());
        String b = MasterKey.read(next).idHex();
        assertEquals(List.of("A new master key is made at " + next + " (id " + b + "). Nothing has changed for the libraries yet: every key is still kept under the master key " + a + ".",
                "  Copy " + next + " to the same place on every machine of the service, this machine's own service included when it runs elsewhere (beside its accounts-master.key), then run: researchzosho accounts master-key rotate",
                "  Put a copy of the new master key away from this machine now, beside the copy you keep of the old one, and keep that old copy too until the rotation has ended."), lines(r1.out()));
        if (File.separatorChar == '/') assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(next)));
        assertEquals(a, store.master("current"));
        assertEquals(b, store.master("next"));
        // a library made between the steps: under the old one, the current one still
        AccountStore.Library between = made("map room", "new charts");
        assertEquals(a, store.libraryKey(between.id()).master());
        List<String> status = lines(AccountsCliTest.run("master-key").out());
        assertTrue(status.contains("  A new master key is being brought in (begun " + LocalDate.now() + "): id " + b + " at " + next + ". Libraries' keys under the old one (" + a + "): 3; under the new one: 0."), String.valueOf(status));
        assertTrue(status.contains("  The machine node_far does not have the new master key yet."), String.valueOf(status));
        // the second step held back while a machine of the service lacks the new key: nothing changed
        AccountsCliTest.Ran held = AccountsCliTest.run("master-key", "rotate");
        assertEquals(1, held.code());
        assertEquals("The machine node_far does not have the new master key " + b + " yet: copy " + next + " to the same place there, then run this again. Nothing was changed.", held.err().strip());
        assertEquals(a, store.master("current"));
        store.nodeMasters("node_far", a + "," + b);
        // stopped right after its switch, as a crash leaves it: the new one current, every row still under the old one
        assertTrue(store.masterSwitch(a, b));
        assertThrows(AccountStore.MasterNotCurrent.class, () -> store.addLibraryKey(LibraryStore.newId(), new byte[MasterKey.WRAPPED], a), "a key wrapped under the old one is refused by the store from the switch on");
        AccountStore.Library during = made("chart room", "tide tables");   // a library made during the pass: under the new one
        assertEquals(b, store.libraryKey(during.id()).master());
        for (AccountStore.Library l : List.of(one, two, between, during)) assertEquals("The harbour of " + l.title() + ".\n", read(l), "read meanwhile, by the key its row names: " + l.title());
        // run again: the pass goes on, the old one is forgotten, this machine's files are put in place
        AccountsCliTest.Ran r3 = AccountsCliTest.run("master-key", "rotate");
        assertEquals(0, r3.code(), r3.err());
        assertEquals(List.of("Every library's key is kept under the new master key " + b + " now (3 wrapped again). The rotation has ended.",
                "  On every other machine of the service run researchzosho accounts master-key rotate too: it moves its files the same way.",
                "  Put a copy of the new master key (" + p + ") where you keep the copy away from this machine, if it is not there already.",
                "  The old master key may be destroyed now: no library's key is kept under it. Destroy " + old + " and every other copy of it (the service's other machines, your backups) once you no longer need a copy of the store made before now. After that, no copy of the store made before now opens any library's key: a library removed before today cannot be read again from an old backup and a copy of its folder."), lines(r3.out()));
        assertEquals(b, MasterKey.read(master).idHex());
        assertEquals(a, MasterKey.read(old).idHex());
        assertFalse(Files.exists(next, LinkOption.NOFOLLOW_LINKS));
        assertNull(store.master("old"));
        for (AccountStore.WrappedKey w : store.libraryKeys()) assertEquals(b, w.master());
        for (AccountStore.Library l : List.of(one, two, between, during)) assertEquals("The harbour of " + l.title() + ".\n", read(l), "read after, by the new key at the master key's own name: " + l.title());
        assertTrue(lines(AccountsCliTest.run("master-key").out()).contains("  An old master key is at " + old + " (id " + a + "), and no library's key is kept under it: destroy it and every copy of it once you no longer need a copy of the store made before its rotation."));
        // rotate alone, twice on this machine and on a machine whose files were moved by hand: no rotation begins, nothing changes
        Path moved = tmp.resolve("by hand").resolve("accounts-master.key");
        Files.createDirectories(moved.getParent());
        Files.copy(master, moved, StandardCopyOption.COPY_ATTRIBUTES);
        Files.copy(old, moved.resolveSibling("accounts-master.key.old"), StandardCopyOption.COPY_ATTRIBUTES);
        for (Path m : List.of(master, master, moved)) {
            Config.set(LibraryKeys.MASTER, m.toString());
            LibraryKeys.forget();
            store.close(); store = null;
            Map<String, byte[]> filesBefore = files(tmp);
            AccountsCliTest.Ran plain = AccountsCliTest.run("master-key", "rotate");
            assertEquals(0, plain.code(), plain.err());
            assertEquals("No rotation is under way, and this machine's master key is the current one (id " + b + "). To begin one: researchzosho accounts master-key rotate --begin", plain.out().strip());
            Map<String, byte[]> filesAfter = files(tmp);
            assertEquals(filesBefore.keySet(), filesAfter.keySet(), m + ": no file made or removed");
            for (String f : filesBefore.keySet()) assertArrayEquals(filesBefore.get(f), filesAfter.get(f), m + ": " + f + " unchanged");
            store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
            assertNull(store.master("next"), "no rotation begun");
        }
        Config.set(LibraryKeys.MASTER, master.toString());
        LibraryKeys.forget();
        // a new rotation, asked for, waits until the old key is destroyed
        AccountsCliTest.Ran soon = AccountsCliTest.run("master-key", "rotate", "--begin");
        assertEquals(1, soon.code());
        assertEquals("The master key a rotation left is still at " + old + " (id " + a + "): destroy it, or move it away, before a new rotation begins. Nothing was changed.", soon.err().strip());
        // another machine of the service, whose files are the old key and the new one beside it: the same command puts them in place
        Path far = tmp.resolve("far").resolve("accounts-master.key");
        Files.createDirectories(far.getParent());
        Files.copy(old, far, StandardCopyOption.COPY_ATTRIBUTES);
        Files.copy(master, far.resolveSibling("accounts-master.key.new"), StandardCopyOption.COPY_ATTRIBUTES);
        Config.set(LibraryKeys.MASTER, far.toString());
        LibraryKeys.forget();
        AccountsCliTest.Ran tidy = AccountsCliTest.run("master-key", "rotate");
        assertEquals(0, tidy.code(), tidy.err());
        assertEquals("The master key files of this machine are in place: the service's master key (" + b + ") at " + far.toAbsolutePath().normalize() + ", the old one at " + far.resolveSibling("accounts-master.key.old").toAbsolutePath().normalize() + ".", lines(tidy.out()).get(0));
        assertEquals(b, MasterKey.read(far).idHex());
        assertEquals(a, MasterKey.read(far.resolveSibling("accounts-master.key.old")).idHex());
        // the old key destroyed as the sentence invites, in every place: every library opens with the new one alone, and a new one is made
        Files.delete(far.resolveSibling("accounts-master.key.old"));
        Files.delete(old);
        Config.set(LibraryKeys.MASTER, master.toString());
        LibraryKeys.forget();
        for (AccountStore.Library l : List.of(one, two, between, during)) assertEquals("The harbour of " + l.title() + ".\n", read(l), "with the old key gone: " + l.title());
        AccountStore.Library after = made("chart room", "a library made after");
        assertEquals(b, store.libraryKey(after.id()).master());
        assertEquals("The harbour of a library made after.\n", read(after));
    }

    @Test
    void theSameKeyAtItsNameAndAtNewIsSaidPlainlyAndNothingElseHappens() throws Exception {
        start(Encryption.REQUIRED);
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        String a = MasterKey.read(master).idHex();
        Files.copy(master, LibraryKeys.nextFile(), StandardCopyOption.COPY_ATTRIBUTES);
        AccountsCliTest.Ran r = AccountsCliTest.run("master-key", "rotate");
        assertEquals(0, r.code(), r.err());
        assertEquals("The master key at " + master.toAbsolutePath().normalize() + " and the one at " + LibraryKeys.nextFile() + " are the same key (id " + a + "), the service's: there is nothing to rotate or to put in place. Nothing was changed.", r.out().strip());
        assertFalse(r.out().contains("destroyed"));
        assertEquals(a, store.master("current"));
        assertNull(store.master("next"));
        assertFalse(Files.exists(LibraryKeys.oldFile()));
    }

    /** new on a second machine, or after its file was lost: the service's key is named, and made again only while nothing is kept under it. */
    @Test
    void newOnAnotherMachineRefusesAndMakesAgainOnlyAnUnusedKeyByItsOwnWord() throws Exception {
        start(Encryption.OPTIONAL);
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        String a = MasterKey.read(master).idHex();
        Path other = tmp.resolve("other machine").resolve("accounts-master.key");
        Config.set(LibraryKeys.MASTER, other.toString());
        LibraryKeys.forget();
        AccountsCliTest.Ran refused = AccountsCliTest.run("master-key", "new");
        assertEquals(1, refused.code());
        assertEquals("This service has a master key already (id " + a + "), made on another machine or before its file here was lost. Copy that file here, to " + other.toAbsolutePath().normalize() + ". Nothing was made. (A master key lost before any library's key was kept under it is made again with: researchzosho accounts master-key new --replace-unused)", refused.err().strip());
        assertFalse(Files.exists(other));
        assertEquals(0, AccountsCliTest.run("master-key", "new", "--replace-unused").code(), "no library's key is kept under it");
        String b = MasterKey.read(other).idHex();
        assertEquals(b, store.master("current"));
        Config.set(Encryption.SETTING, Encryption.REQUIRED);
        made("map room", null);
        Files.move(other, tmp.resolve("lost.key"));
        LibraryKeys.forget();
        AccountsCliTest.Ran kept = AccountsCliTest.run("master-key", "new", "--replace-unused");
        assertEquals(1, kept.code(), "a library's key is kept under it now");
        assertFalse(Files.exists(other));
        assertEquals(b, store.master("current"));
    }

    /** A rotation's new key lost before its switch: said, and a new one made in its place. A key file put right is read again at once. */
    @Test
    void aLostNewKeyIsMadeAgainAndAKeyFilePutRightIsReadAgainAtOnce() throws Exception {
        start(Encryption.REQUIRED);
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        made("map room", null);
        assertEquals(0, AccountsCliTest.run("master-key", "rotate", "--begin").code());
        String lost = MasterKey.read(LibraryKeys.nextFile()).idHex();
        Files.delete(LibraryKeys.nextFile());
        AccountsCliTest.Ran said = AccountsCliTest.run("master-key", "rotate");
        assertEquals(1, said.code());
        assertEquals("The new master key of this rotation (id " + lost + ") is not at " + LibraryKeys.nextFile() + " any more, and no library's key is kept under it. To make a new one in its place: researchzosho accounts master-key rotate --begin. Nothing was changed.", said.err().strip());
        assertEquals(lost, store.master("next"));
        assertFalse(Files.exists(LibraryKeys.nextFile()));
        AccountsCliTest.Ran again = AccountsCliTest.run("master-key", "rotate", "--begin");
        assertEquals(0, again.code(), again.err());
        String fresh = MasterKey.read(LibraryKeys.nextFile()).idHex();
        assertTrue(again.out().startsWith("The new master key of this rotation (id " + lost + ") is not at " + LibraryKeys.nextFile() + " any more, and no library's key is kept under it: a new one is made in its place (id " + fresh + ")."), again.out());
        assertEquals(fresh, store.master("next"));
        if (File.separatorChar != '/') return;   // the modes of Linux and macOS
        // the status names the problem of a file that is there
        Files.setPosixFilePermissions(LibraryKeys.nextFile(), PosixFilePermissions.fromString("rw-r--r--"));
        assertTrue(AccountsCliTest.run("master-key").out().contains("  The file at " + LibraryKeys.nextFile() + " cannot be used: The master key at " + LibraryKeys.nextFile() + " can be read or changed by other users of this machine."));
        Files.setPosixFilePermissions(LibraryKeys.nextFile(), PosixFilePermissions.fromString("rw-------"));
        // a master key made readable by others is refused at once by the running process, and put right, used at once: no restart
        assertNull(MasterKeyCommand.startRefused(store, false));
        Files.setPosixFilePermissions(master, PosixFilePermissions.fromString("rw-r--r--"));
        assertTrue(String.valueOf(MasterKeyCommand.startRefused(store, false)).contains("can be read or changed by other users of this machine. Make it readable by its owner alone (chmod 600 "));
        Files.setPosixFilePermissions(master, PosixFilePermissions.fromString("rw-------"));
        assertNull(MasterKeyCommand.startRefused(store, false), "put right: used again with no restart");
    }

    @Test
    void aRowThatDoesNotOpenUnderTheOldKeyIsLeftAndTheOldKeyKept() throws Exception {
        start(Encryption.REQUIRED);
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        AccountStore.Library good = made("map room", null), bad = made("chart room", null);
        String a = MasterKey.read(master).idHex();
        // the row of one library changed in the store: its seal no longer opens
        byte[] w = store.libraryKey(bad.id()).wrapped();
        w[70] ^= 1;
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + AccountService.root().resolve("accounts.db")); PreparedStatement s = c.prepareStatement("UPDATE library_keys SET wrapped = ? WHERE library_id = ?")) {
            s.setString(1, Base64.getEncoder().encodeToString(w)); s.setString(2, bad.id()); assertEquals(1, s.executeUpdate());
        }
        assertEquals(0, AccountsCliTest.run("master-key", "rotate", "--begin").code());
        AccountsCliTest.Ran r = AccountsCliTest.run("master-key", "rotate");
        assertEquals(1, r.code());
        assertEquals("1 library's key could not be wrapped again (" + bad.name() + "): they stay under the old master key " + a + ", so keep it. The service's log says why for each; run this again once they are put right.", r.err().strip());
        assertEquals(a, store.master("old"), "the old one is not forgotten");
        assertEquals(a, store.libraryKey(bad.id()).master());
        assertFalse(a.equals(store.libraryKey(good.id()).master()), "the others are wrapped again");
        assertTrue(Files.exists(LibraryKeys.nextFile()), "and no file was moved");
    }
}
