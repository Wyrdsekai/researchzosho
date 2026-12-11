package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.Conversion;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A library under an account service encrypted or opened again in place (stage 4b), as the service's accounts_encryption and its keeper's
 * choice say: the table of the four values; a keeper's on and off from the account's page, and from the library's own process carried to
 * the store by its node; a conversion run as a node runs it once the library is asleep, its key wrapped in the store, the library and its
 * home's parts encrypted, read back through its key, opened again with its key kept and used again; under required every pending library
 * converted and nobody turning it off; under off an encrypted library staying and its keeper opening it; under default the old ones
 * converted unless their keeper said off; a conversion that cannot begin saying why and the library served as it was; and while one runs,
 * the library out of service, every act on it waiting, what every surface says.
 */
class ServiceEncryptionTest {
    static final ObjectMapper M = new ObjectMapper();
    @TempDir Path tmp;
    final List<String> set = new ArrayList<>();
    AccountStore store;

    void setting(String key, String value) throws IOException { Config.set(key, value); set.add(key); }

    @BeforeEach void service() throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        set.add(Encryption.SETTING); set.add(LibraryKeys.MASTER);
        LiveKeys.on(tmp, Encryption.OPTIONAL);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
    }

    @AfterEach void stop() throws Exception {
        SwitchHooks.converting = null;
        ServiceEncryption.CLOCK = System::currentTimeMillis;
        if (store != null) store.close();
        for (String k : set) Config.set(k, "");
        Keys.personFolder(null);
        LibraryKeys.forget();
    }

    /** A library of an account of its own, plain, with a saved page and a recall in its home's parts. */
    AccountStore.Library library(String name) throws Exception {
        assertEquals(0, AccountsCliTest.run("add", name).code());
        AccountStore.Library l = store.librariesOf(store.accountByLogin(name).id()).get(0);
        LibraryStore ls = new LibraryStore(LibraryPlaces.library(l));
        Files.createDirectories(ls.rawDir());
        Files.writeString(ls.rawDir().resolve("lamp.md"), "the harbour lamp of " + name, StandardCharsets.UTF_8);
        Path recalls = LibraryPlaces.home(LibraryPlaces.folder(l)).resolve("recalls");
        Files.createDirectories(recalls);
        Files.writeString(recalls.resolve("walk.md"), "a walk", StandardCharsets.UTF_8);
        return l;
    }

    boolean converted() { return ServiceEncryption.convertOne(store, "node_test", id -> true, () -> false); }

    String page(AccountStore.Library l) throws IOException { return Files.readString(new LibraryStore(LibraryPlaces.library(l)).rawDir().resolve("lamp.md")); }
    boolean onDisk(AccountStore.Library l) { return RootRecord.in(LibraryPlaces.library(l)); }

    @Test
    void theTableOfTheFourValues() {
        Conversion.Way E = Conversion.Way.ENCRYPT, O = Conversion.Way.OPEN;
        String[] values = {Encryption.OFF, Encryption.OPTIONAL, Encryption.DEFAULT, Encryption.REQUIRED}, choices = {"", "on", "off"};
        // value × choice × encrypted now → the way, or none: never opened but on its keeper's word
        Conversion.Way[][][] want = {
                {{null, null}, {null, null}, {null, O}},   // off: nothing new encrypted; a keeper's off opens one
                {{null, null}, {E, null}, {null, O}},      // optional: off unless the keeper turns it on
                {{E, null}, {E, null}, {null, O}},         // default: on unless the keeper turns it off
                {{E, null}, {E, null}, {E, null}}};        // required: on for all, a keeper's off set aside
        for (int v = 0; v < 4; v++) for (int c = 0; c < 3; c++) for (int e = 0; e < 2; e++)
            assertEquals(want[v][c][e], ServiceEncryption.target(values[v], choices[c], e == 1), values[v] + ", choice '" + choices[c] + "', " + (e == 1 ? "encrypted" : "plain"));
    }

    @Test
    void aKeeperTurnsItOnAndOffUnderOptionalAndTheNodeConvertsItAsleep() throws Exception {
        AccountStore.Library l = library("reading room");
        Path captions = LibraryPlaces.home(LibraryPlaces.folder(l)).resolve("video").resolve("captions");   // a caption track kept in its home
        Files.createDirectories(captions);
        Files.writeString(captions.resolve("lanternwalk.en.json3"), "the harbour lantern", StandardCharsets.UTF_8);
        Path video = captions.getParent(), thumbs = video.resolve("thumbs"), storyboards = video.resolve("storyboards");   // a small picture and a storyboard kept in its home
        Files.createDirectories(thumbs);
        Files.writeString(thumbs.resolve("lanternwalk.jpg"), "a small picture of the lantern", StandardCharsets.UTF_8);
        Files.createDirectories(storyboards.resolve("lanternwalk"));
        Files.writeString(storyboards.resolve("lanternwalk").resolve("first.webp"), "the first sheet of the lantern", StandardCharsets.UTF_8);
        AtomicBoolean heldOut = new AtomicBoolean();
        Set<String> heldOutIn = ConcurrentHashMap.newKeySet();
        SwitchHooks.converting = step -> {   // while a video part carries the conversion's mark, no copy, move or backup is made of the folder
            if (!step.equals("write")) return;
            for (Path part : List.of(captions, thumbs, storyboards))
                if (Files.exists(part.resolve(Conversion.MARK)) && LibraryPlaces.converting(LibraryPlaces.folder(l))) heldOutIn.add(part.getFileName().toString());
            heldOut.set(heldOutIn.contains("captions"));
        };
        assertEquals(Encryption.PLAIN, Encryption.word(store, l));
        assertEquals("on", ServiceEncryption.offered(store, l));
        String told = ServiceEncryption.keeperPage(store, l, "on");
        assertTrue(told.startsWith("Your library will be encrypted once nobody has used it for ten minutes. It takes less than a minute"), told);
        assertEquals(Pages.t(EncryptionWords.WORD_PENDING), Encryption.word(store, l));
        assertEquals("pending", Encryption.apiWord(store, l));
        assertTrue(converted());
        assertNotNull(store.libraryKey(l.id()), "its key wrapped in the store");
        assertTrue(onDisk(l) && RootRecord.in(LibraryPlaces.home(LibraryPlaces.folder(l)).resolve("recalls")), "the library and its home's parts");
        assertTrue(RootRecord.in(captions), "the captions' part too");
        assertTrue(RootRecord.in(thumbs) && RootRecord.in(storyboards), "and the small pictures' and the storyboards'");
        assertTrue(heldOut.get(), "the library out of service while its captions' part was converted");
        assertEquals(Set.of("captions", "thumbs", "storyboards"), heldOutIn, "and while each other video part was");
        SwitchHooks.converting = null;
        assertEquals("the harbour lamp of reading room", page(l), "read through its key");
        assertEquals(Encryption.ENCRYPTED, Encryption.word(store, l));
        assertEquals("encrypted", Encryption.apiWord(store, l));
        assertEquals("active", store.library(l.id()).state());
        assertNull(store.conversion(l.id()));
        assertFalse(converted(), "nothing more to do");
        String keyId = Keys.recordOf(LibraryPlaces.library(l)).keyIdHex();
        // off: opened at its next idle time, its key kept
        assertEquals("off", ServiceEncryption.offered(store, l));
        assertTrue(ServiceEncryption.keeperPage(store, l, "off").startsWith("Your library will be opened (its files written back unencrypted) once nobody has used it for ten minutes"));
        assertEquals(Pages.t(EncryptionWords.WORD_OPEN_NEXT), Encryption.word(store, l));
        assertTrue(converted());
        assertFalse(onDisk(l));
        assertNull(store.libraryKey(l.id()));
        assertNotNull(store.libraryKeyKept(l.id()), "kept for what was copied while it was encrypted");
        assertEquals("the harbour lamp of reading room", Files.readString(LibraryPlaces.library(l).resolve("raw").resolve("lamp.md")), "plain on the disk");
        assertFalse(RootRecord.in(captions));
        assertEquals("the harbour lantern", Files.readString(captions.resolve("lanternwalk.en.json3")), "the captions' part opened with it");
        assertFalse(RootRecord.in(thumbs) || RootRecord.in(storyboards));
        assertEquals("a small picture of the lantern", Files.readString(thumbs.resolve("lanternwalk.jpg")), "the small pictures' part opened with it");
        assertEquals("the first sheet of the lantern", Files.readString(storyboards.resolve("lanternwalk").resolve("first.webp")), "and the storyboards'");
        // on again: the same key
        ServiceEncryption.keeperPage(store, l, "on");
        assertTrue(converted());
        assertEquals(keyId, Keys.recordOf(LibraryPlaces.library(l)).keyIdHex(), "its kept key, used again");
    }

    /**
     * The operator's page says a library's encryption as accounts and the account's page do: a library waiting to be encrypted, or an
     * encrypted one waiting to be opened, is said with what comes next, never as "not encrypted".
     */
    @Test
    void theOperatorsPageSaysWhatComesNextAsAccountsDoes() throws Exception {
        AccountStore.Library l = library("chart room");
        if (!Keys.switchEncryptsNew()) {   // a plain library first; under the switch every library is encrypted from its making
            assertEquals(Pages.t(Encryption.PLAIN), OperatorPages.said(store, l));
            ServiceEncryption.keeperPage(store, l, "on");
            assertEquals(Pages.t(EncryptionWords.WORD_PENDING), OperatorPages.said(store, l), "to be encrypted, said so");
            assertTrue(converted());
        }
        assertEquals(Pages.t(Encryption.ENCRYPTED), OperatorPages.said(store, l));
        ServiceEncryption.keeperPage(store, l, "off");
        assertEquals(Pages.t(EncryptionWords.WORD_OPEN_NEXT), OperatorPages.said(store, l), "encrypted until it is opened, never \"not encrypted\"");
        assertEquals(Encryption.word(store, l), OperatorPages.said(store, l), "as accounts says it");
    }

    @Test
    void underRequiredEveryPendingLibraryIsConvertedAndNobodyTurnsItOff() throws Exception {
        AccountStore.Library l = library("map room");
        Config.set(Encryption.SETTING, Encryption.REQUIRED);
        assertEquals("pending", Encryption.apiWord(store, l));
        assertEquals("", ServiceEncryption.offered(store, l), "nothing to offer its keeper: it is on for all");
        assertEquals(Pages.t(EncryptionWords.KEEPER_REQUIRED), ServiceEncryption.keeperPage(store, l, "off"));
        assertTrue(converted(), "without anyone asking");
        assertEquals(Encryption.ENCRYPTED, Encryption.word(store, l));
        assertEquals(Pages.t(EncryptionWords.KEEPER_REQUIRED), ServiceEncryption.keeperPage(store, l, "off"));
        assertFalse(converted());
    }

    /** A keeper's earlier "off" under default is cleared once the service requires encryption, so going back to default opens nothing (A-L8). */
    @Test
    void anEarlierOffIsClearedUnderRequiredAndGoingBackOpensNothing() throws Exception {
        AccountStore.Library l = library("map room");
        Config.set(Encryption.SETTING, Encryption.DEFAULT);
        ServiceEncryption.keeperPage(store, l, "off");
        assertEquals("plain", Encryption.apiWord(store, l), "default, and its keeper said off");
        Config.set(Encryption.SETTING, Encryption.REQUIRED);
        assertTrue(converted(), "encrypted under required");
        assertEquals(ServiceEncryption.CLEARED, store.encryptionChoice(l.id()), "the old off set aside, and the keeper's page says so");
        Config.set(Encryption.SETTING, Encryption.DEFAULT);
        assertNull(ServiceEncryption.target(store, store.library(l.id())), "back to default: nothing opens it on the strength of the old off");
        assertFalse(converted());
        assertEquals("encrypted", Encryption.apiWord(store, l));
    }

    @Test
    void underOffAnEncryptedLibraryStaysAndItsKeeperMayOpenIt() throws Exception {
        AccountStore.Library l = library("chart room");
        ServiceEncryption.keeperPage(store, l, "on");
        assertTrue(converted());
        Config.set(Encryption.SETTING, Encryption.OFF);
        assertEquals(Encryption.ENCRYPTED, Encryption.word(store, l), "stays as it is");
        assertFalse(converted());
        assertEquals(Pages.t(EncryptionWords.KEEPER_SERVICE_OFF), ServiceEncryption.keeperPage(store, l, "on"));
        assertEquals("off", ServiceEncryption.offered(store, l));
        ServiceEncryption.keeperPage(store, l, "off");
        assertTrue(converted());
        assertFalse(onDisk(l));
        assertEquals(Encryption.PLAIN, Encryption.word(store, l));
    }

    @Test
    void underDefaultTheOldOnesAreConvertedUnlessTheirKeeperSaidOff() throws Exception {
        AccountStore.Library a = library("map room one"), b = library("map room two");
        ServiceEncryption.keeperPage(store, b, "off");
        Config.set(Encryption.SETTING, Encryption.DEFAULT);
        assertEquals("pending", Encryption.apiWord(store, a));
        assertEquals("plain", Encryption.apiWord(store, b), "its keeper said off");
        assertTrue(converted());
        assertFalse(converted());
        assertTrue(onDisk(a));
        assertFalse(onDisk(b));
    }

    @Test
    void aConversionThatCannotBeginSaysWhyAndTheLibraryIsServedAsItWas() throws Exception {
        AccountStore.Library l = library("reading room");
        Files.createSymbolicLink(LibraryPlaces.library(l).resolve("raw").resolve("out"), tmp);
        ServiceEncryption.keeperPage(store, l, "on");
        assertTrue(converted());
        assertFalse(onDisk(l));
        assertEquals("active", store.library(l.id()).state(), "served again as it was");
        assertNull(store.libraryKey(l.id()), "no key counts it as encrypted");
        String word = Encryption.word(store, l);
        assertTrue(word.startsWith(Encryption.NOT_YET + ": The library holds 1 links that point outside it, such as raw/out"), word);
        assertFalse(converted(), "not tried again until something changes");
        Files.delete(LibraryPlaces.library(l).resolve("raw").resolve("out"));
        ServiceEncryption.keeperPage(store, l, "on");
        assertTrue(converted());
        assertTrue(onDisk(l));
    }

    /**
     * Under required, a conversion that stopped before it began (here a link out of the library, whoever runs the service's to put right)
     * is tried again by itself a day after it stopped, with no switch of its keeper's (under required there is none to press). Every
     * surface that says why it stopped says when it is tried again; before the day has passed it is not tried.
     */
    @Test
    void underRequiredAConversionThatStoppedBeforeItBeganIsTriedAgainByItselfADayLater() throws Exception {
        AccountStore.Library l = library("reading room");
        Path out = LibraryPlaces.library(l).resolve("raw").resolve("out");
        Files.createSymbolicLink(out, tmp);
        Config.set(Encryption.SETTING, Encryption.REQUIRED);
        assertTrue(converted(), "tried");
        assertFalse(onDisk(l));
        assertEquals("active", store.library(l.id()).state(), "served as it was");
        AccountStore.Conversion c = store.conversion(l.id());
        assertFalse(c.stopped().isEmpty());
        String when = ServiceEncryption.moment(c.updatedAt() + ServiceEncryption.RETRY_MS);
        assertEquals(Encryption.NOT_YET + ": " + c.stopped() + " " + Pages.t(EncryptionWords.WORD_TRIED_AGAIN, when), Encryption.word(store, l), "why, and when it is tried again");
        assertTrue(when.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} UTC"), when);
        assertEquals(Encryption.word(store, l), OperatorPages.said(store, l), "the operator's page says the same");
        ObjectNode o = ServiceEncryption.conversionJson(store, l, M.createObjectNode());
        assertEquals(c.stopped(), o.path("conversion").path("stopped").asText());
        assertEquals(c.updatedAt() + ServiceEncryption.RETRY_MS, o.path("conversion").path("next_try").asLong(), o.toString());
        assertEquals("", ServiceEncryption.offered(store, l), "its keeper has no switch to press under required");
        Files.delete(out);   // put right
        ServiceEncryption.CLOCK = () -> c.updatedAt() + ServiceEncryption.RETRY_MS - 1;
        assertFalse(ServiceEncryption.wanted(store, l.id()), "not before the day has passed");
        assertFalse(converted());
        ServiceEncryption.CLOCK = () -> c.updatedAt() + ServiceEncryption.RETRY_MS;
        assertTrue(ServiceEncryption.wanted(store, l.id()), "due: put to sleep for it once nobody uses it");
        assertTrue(converted(), "tried again by itself");
        assertTrue(onDisk(l), "and encrypted");
        assertNull(store.conversion(l.id()));
        assertEquals(Encryption.ENCRYPTED, Encryption.word(store, l));
    }

    /**
     * A conversion that stops after it began (here a folder a page is dropped into at every file the conversion writes, until it gives up on
     * it as one that keeps changing) stays out
     * of service, and wherever whoever runs the service reads its state it says why and that it is tried again within a minute. A keeper's
     * word meanwhile does not drop it; its node's next look goes on with it and ends it, with nothing lost.
     */
    @Test
    void aConversionThatStopsAfterItBeganSaysWhyAndGoesOnAtTheNextLook() throws Exception {
        AccountStore.Library l = library("map room");
        Path raw = Layer.asItLies(LibraryPlaces.library(l).resolve("raw"));
        AtomicInteger dropped = new AtomicInteger();
        SwitchHooks.converting = step -> {   // as a program still writing there: a new plain page in the plain folder at every file written
            if (!step.equals("write") || !Files.isDirectory(raw) || dropped.get() >= 40) return;
            try { Files.writeString(raw.resolve("dropped-" + dropped.incrementAndGet() + ".md"), "a page dropped in meanwhile", StandardCharsets.UTF_8); } catch (IOException e) { throw new AssertionError(e); }
        };
        ServiceEncryption.keeperPage(store, l, "on");
        assertTrue(converted());
        AccountStore.Library now = store.library(l.id());
        assertEquals("converting", now.state(), "it began: out of service");
        AccountStore.Conversion c = store.conversion(l.id());
        assertTrue(c.stopped().contains("kept changing while it was being converted"), c.stopped());
        String word = Encryption.word(store, now);
        assertEquals(Pages.t(EncryptionWords.WORD_ENCRYPTING, c.filesDone(), c.files()) + ". " + Pages.t(EncryptionWords.WORD_HELD_UP, c.stopped()), word);
        assertEquals(word, OperatorPages.said(store, now), "the operator's page says the same");
        assertEquals("converting", Encryption.apiWord(store, now));
        ObjectNode o = ServiceEncryption.conversionJson(store, now, M.createObjectNode());
        assertEquals(c.stopped(), o.path("conversion").path("stopped").asText(), o.toString());
        assertEquals(c.updatedAt() + Node.CONVERT_LOOK_MS, o.path("conversion").path("next_try").asLong(), o.toString());
        ServiceEncryption.keeperPage(store, now, "on");   // a keeper's word meanwhile
        assertNotNull(store.conversion(l.id()), "what goes on with it is not dropped");
        SwitchHooks.converting = null;
        assertTrue(converted(), "its next look goes on with it");
        assertTrue(onDisk(l));
        assertEquals("active", store.library(l.id()).state());
        assertNull(store.conversion(l.id()));
        assertEquals("the harbour lamp of map room", page(l), "read through its key");
        assertEquals("a page dropped in meanwhile", Files.readString(new LibraryStore(LibraryPlaces.library(l)).rawDir().resolve("dropped-1.md")), "nothing lost of what was written meanwhile");
    }

    @Test
    void whileItIsConvertedTheLibraryIsOutOfServiceAndEveryActWaits() throws Exception {
        AccountStore.Library l = library("reading room");
        ServiceEncryption.keeperPage(store, l, "on");
        AtomicBoolean looked = new AtomicBoolean();
        setting(LibraryPlaces.COPIES, tmp.resolve("copies").toString());
        LibraryPlaces places = new LibraryPlaces(store);
        SwitchHooks.converting = step -> {   // at the first file written inside the library's own root (its home's parts go first)
            if (!step.equals("write") || !Files.exists(LibraryPlaces.library(l).resolve(Conversion.MARK)) || looked.getAndSet(true)) return;
            try {
                AccountStore.Library now = store.library(l.id());
                assertEquals("converting", now.state());
                assertEquals("converting", Encryption.apiWord(store, now));
                ObjectNode o = ServiceEncryption.conversionJson(store, now, M.createObjectNode());
                assertEquals("encrypted", o.path("conversion").path("to").asText(), o.toString());
                assertEquals("node_test", o.path("conversion").path("node").asText());
                assertTrue(ServiceEncryption.busySaid(store, now).startsWith("The library reading room is being encrypted ("), ServiceEncryption.busySaid(store, now));
                IOException waits = assertThrows(IOException.class, () -> places.outOfService(now, "moving"));
                assertTrue(waits.getMessage().startsWith("The library reading room is being encrypted or opened ("), waits.getMessage());
                assertTrue(LibraryPlaces.converting(LibraryPlaces.folder(now)), "a copy, a move, a backup of it waits");
                IOException copy = assertThrows(IOException.class, () -> places.bringUp(now, 1, true));
                assertEquals(LibraryPlaces.convertingSaid(now), copy.getMessage(), "no copy carries the mark");
                IOException backup = assertThrows(IOException.class, () -> Backup.run(new LibraryStore(LibraryPlaces.library(now)), tmp.resolve("backups"), 7));
                assertTrue(backup.getMessage().startsWith("The library is in the middle of being encrypted or opened, so no backup was made"), backup.getMessage());
                assertFalse(Files.exists(LibraryPlaces.copy(now.id()).resolve("files")), "nothing copied");
                assertEquals(-1, store.take(l.id(), "node_other", 60_000), "no node starts it meanwhile");
            } catch (IOException e) { throw new AssertionError(e); }
        };
        assertTrue(converted());
        assertTrue(looked.get());
        assertFalse(LibraryPlaces.converting(LibraryPlaces.folder(l)));
        assertEquals("active", store.library(l.id()).state());
    }

    @Test
    void aKeepersChoiceInTheLibrarysOwnProcessReachesTheStoreThroughItsNode() throws Exception {
        AccountStore.Library l = library("reading room");
        setting(ServiceEncryption.SERVICE_VALUE, Encryption.OPTIONAL);
        LibraryStore inside = new LibraryStore(LibraryPlaces.library(l));
        ObjectNode r = ServiceEncryption.keeperSet(inside, "on", M.createObjectNode());
        assertTrue(r.path("note").asText().startsWith("Your library will be encrypted once nobody has used it for ten minutes"), r.toString());
        assertTrue(r.path("set").asBoolean(), "set: it was written down");
        assertEquals("on\n", Files.readString(Config.home().resolve(ServiceEncryption.ASKED_FILE)), "written down in the library's own settings folder");
        assertEquals("on", ServiceEncryption.takeAsked(), "carried once with the library's next answer to its node");
        assertNull(ServiceEncryption.takeAsked());
        ServiceEncryption.asked(store, l.id(), "on");
        assertEquals("on", store.encryptionChoice(l.id()));
        // the library's process ended before its next answer: its node finds the choice in the library's settings folder all the same
        store.encryptionChoice(l.id(), "");
        Path home = LibraryPlaces.home(LibraryPlaces.folder(l));
        ServiceEncryption.writeAsked(home, "on");
        Config.set(ServiceEncryption.SERVICE_VALUE, Encryption.OPTIONAL);
        ServiceEncryption.convertOne(store, "node_none", id -> false, () -> false);   // the node's next look takes it up (and converts nothing on a node that holds nothing)
        assertEquals("on", store.encryptionChoice(l.id()));
        assertFalse(Files.exists(home.resolve(ServiceEncryption.ASKED_FILE)), "taken up once");
        // off is the keeper's own, on their account page: never an agent's tool's or a key's, whatever the service allows
        for (String value : List.of(Encryption.OPTIONAL, Encryption.DEFAULT, Encryption.OFF, Encryption.REQUIRED)) {
            Config.set(ServiceEncryption.SERVICE_VALUE, value);
            ProtocolError e = assertThrows(ProtocolError.class, () -> ServiceEncryption.keeperSet(inside, "off", M.createObjectNode()));
            assertEquals(Pages.t(EncryptionWords.KEEPER_OFF_WHERE), e.getMessage());
        }
        Config.set(ServiceEncryption.SERVICE_VALUE, Encryption.OFF);
        ProtocolError e = assertThrows(ProtocolError.class, () -> ServiceEncryption.keeperSet(inside, "on", M.createObjectNode()));
        assertEquals(Pages.t(EncryptionWords.KEEPER_SERVICE_OFF), e.getMessage());
        assertNull(ServiceEncryption.takeAsked(), "a refused choice is not carried");
        assertTrue(Layer.asItLies(LibraryPlaces.library(l)).toString().endsWith("library"));
    }
}
