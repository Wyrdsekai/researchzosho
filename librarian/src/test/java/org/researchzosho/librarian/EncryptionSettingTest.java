package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.KeyProblem;
import org.researchzosho.files.Keys;
import org.researchzosho.files.Layer;
import org.researchzosho.files.MasterKey;
import org.researchzosho.files.RootRecord;
import org.researchzosho.files.SwitchHooks;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * accounts_encryption's four values (stage 4a), each through the service's surfaces: whether a library it makes is encrypted from its birth
 * (a new account's at the command line and over the operator's API, accounts library), what accounts lists, the operator's API reads and
 * serve says for each library, whether the service and a node of it start without the master key, what a take of a plain folder and of an
 * encrypted one says, and the setting shared with the nodes. A library that exists keeps how it is whatever the value.
 */
class EncryptionSettingTest {
    @TempDir Path tmp;
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final List<String> set = new ArrayList<>();
    AccountStore store; AccountService svc;

    void setting(String key, String value) throws Exception { Config.set(key, value); set.add(key); }

    @AfterEach void stop() throws Exception {
        if (svc != null) svc.stop();
        if (store != null) store.close();
        for (String k : set) Config.set(k, "");
        Keys.personFolder(null);
        LibraryKeys.forget();
    }

    JsonNode account(String op, AccountStore.Account a) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(svc.url() + OperatorApi.ROOT + "accounts/" + a.id())).header("Authorization", "Bearer " + op).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return Statement.M.readTree(r.body()).path("account");
    }

    JsonNode madeOverTheApi(String op, String name) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(svc.url() + OperatorApi.ROOT + "accounts")).header("Authorization", "Bearer " + op).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"" + name + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, r.statusCode(), r.body());
        return Statement.M.readTree(r.body()).path("account");
    }

    boolean encrypted(AccountStore.Library l) throws Exception { return store.libraryKey(l.id()) != null && RootRecord.in(LibraryPlaces.library(LibraryPlaces.folder(l))); }

    @Test
    void eachValueMakesNewLibrariesAsItSaysLeavesTheOldOnesAndSaysWhichIsWhich() throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        Path master = tmp.resolve("service").resolve("accounts-master.key");
        setting(LibraryKeys.MASTER, master.toString());
        SwitchHooks.seenMaster(master);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new OperatorApiTest.Here(self));
        String op = OperatorApiTest.operatorKey("the encryption test");
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        // made before any value: plain, and stays so
        assertEquals(0, AccountsCliTest.run("add", "reading room").code());
        AccountStore.Library before = store.librariesOf(store.accountByLogin("reading room").id()).get(0);
        if (!Keys.switchEncryptsNew()) assertEquals(List.of(), AccountsCliTest.run("list").out().lines().filter(l -> l.contains("encrypted")).toList(), "off, no library encrypted: the list as before");
        for (String value : Encryption.VALUES) {
            setting(Encryption.SETTING, value);
            boolean encrypts = value.equals(Encryption.DEFAULT) || value.equals(Encryption.REQUIRED);
            assertEquals(encrypts || Keys.switchEncryptsNew(), Encryption.forService(), value);
            assertEquals(value, ServiceSettings.shared().get(Encryption.SETTING), value + ": shared with the nodes");
            // a new account's library over the command line and over the operator's API, and another library of an account's
            assertEquals(0, AccountsCliTest.run("add", "map room " + value).code());
            AccountStore.Account cli = store.accountByLogin("map room " + value);
            JsonNode api = madeOverTheApi(op, "chart room " + value);
            assertEquals(0, AccountsCliTest.run("library", "map room " + value, "old charts " + value).code());
            List<AccountStore.Library> made = new ArrayList<>(store.librariesOf(cli.id()));
            made.addAll(store.librariesOf(api.path("id").asText()));
            assertEquals(3, made.size());
            for (AccountStore.Library l : made) assertEquals(encrypts || Keys.switchEncryptsNew(), encrypted(l), value + ": " + l.title());
            assertEquals(Keys.switchEncryptsNew(), encrypted(before), value + ": a library made before is left as it was");
            // what is said of each
            boolean pends = value.equals(Encryption.REQUIRED) || value.equals(Encryption.DEFAULT);   // a library made before is encrypted at its next idle time (stage 4b, Q1)
            String plainWord = pends ? EncryptionWords.WORD_PENDING : "not encrypted", plainApi = pends ? "pending" : "plain";
            String listed = AccountsCliTest.run("list").out().replace("\r\n", "\n");
            boolean shown = !value.equals(Encryption.OFF) || Keys.switchEncryptsNew();   // off with no library encrypted: said as before, with no word
            assertTrue(listed.contains("    " + before.name() + "  \"" + before.title() + "\"  keeps it" + (shown ? "  " + (Keys.switchEncryptsNew() ? "encrypted" : plainWord) : "") + "\n"), value + ":\n" + listed);
            for (AccountStore.Library l : made) assertTrue(listed.contains("    " + l.name() + "  \"" + l.title() + "\"  keeps it" + (shown ? "  " + (encrypted(l) ? "encrypted" : plainWord) : "") + "\n"), value + ":\n" + listed);
            JsonNode read = account(op, store.account(api.path("id").asText()));
            assertEquals(encrypts || Keys.switchEncryptsNew() ? "encrypted" : plainApi, read.path("libraries").get(0).path("encryption").asText(), value + ": the API says it whatever the value");
            String line = MasterKeyCommand.startedLine(store);
            if (!shown) { assertEquals("", line, value); continue; }
            assertTrue(line.startsWith("  Encryption: " + (encrypts || Keys.switchEncryptsNew() ? "every library made from now on is encrypted" : "new libraries are made plain") + " (accounts_encryption is " + value + "); "), line);
            assertTrue(line.endsWith(" " + plainWord + ". The master key is at " + master.toAbsolutePath().normalize() + "."), line);
            assertNull(MasterKeyCommand.startRefused(store, false), value + ": its master key is here");
        }
        // a take: a plain folder under required is taken in plain, and said so
        setting(Encryption.SETTING, Encryption.REQUIRED);
        Path own = tmp.resolve("own-library");
        LibraryStore ls = new LibraryStore(Layer.asItLies(own));
        ls.init();
        ls.identity();
        AccountsCliTest.Ran taken = AccountsCliTest.run("take", own.toString(), "--for", "reading room");
        assertEquals(0, taken.code(), taken.err());
        if (!Keys.switchEncryptsNew()) assertTrue(taken.out().replace("\r\n", "\n").contains("\n  " + Encryption.TAKEN_NOT_YET + "\n"), taken.out());
    }

    @Test
    void underOffAServiceTakesNoEncryptedLibraryInAndAKeyFileGoesWithAFolderOnly() throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        Path keys = tmp.resolve("person").resolve("keys");
        Keys.personFolder(() -> keys);
        SwitchHooks.seen(keys);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        AccountStore.Account keeper = AccountService.newAccount(store, AccountService.root(), "reading room", "", false, "the test", false).account();
        Path own = tmp.resolve("own-library");
        LiveKeys.own(own, LibraryStore.newId());
        new LibraryStore(own).identity();
        Keys.letGo(Keys.recordOf(own).keyIdHex());
        if (!Keys.switchEncryptsNew()) {   // under the switch every service keeps encrypted libraries
            KeyProblem off = assertThrows(KeyProblem.class, () -> new LibraryPlaces(store).take(own, keeper, AccountService.root(), null, null));
            assertEquals("The library at " + own.toRealPath() + " is encrypted, and this service takes no encrypted library in while accounts_encryption is off. Nothing was taken in.", off.getMessage());
            assertTrue(Files.isDirectory(own) && store.libraryKey(new LibraryStore(own).identity().id()) == null, "nothing moved, nothing kept");
        }
        Path archive = Files.writeString(tmp.resolve("a.rzlib.zip"), "not opened");
        AccountsCliTest.Ran withKey = AccountsCliTest.run("take", archive.toString(), "--for", "reading room", "--key-file", tmp.resolve("x.key").toString());
        assertEquals(1, withKey.code());
        assertEquals("--key-file goes with an encrypted library's folder; an archive is not encrypted, and is taken in without it. Nothing was taken in.", withKey.err().strip());
    }

    /** A value that is none of the four, from the settings or the environment, is refused by name everywhere: never taken for off. */
    @Test
    void aValueThatIsNoneOfTheFourIsRefusedNeverTakenForOff() throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        for (String typo : List.of("require", "yes", "encrypted")) {
            setting(Encryption.SETTING, typo);
            String said = "accounts_encryption is set to \"" + typo + "\", which is not one of off, optional, default, required, so nothing was done. Set it to one of them: researchzosho settings set accounts_encryption <value> (or where the service's environment sets it).";
            assertEquals(said, MasterKeyCommand.startRefused(store, false), typo + ": serve");
            assertEquals(said, MasterKeyCommand.startRefused(store, true), typo + ": a node");
            for (String[] cmd : List.of(new String[]{"list"}, new String[]{"add", "map room"}, new String[]{"master-key"})) {
                AccountsCliTest.Ran r = AccountsCliTest.run(cmd);
                assertEquals(1, r.code(), typo + " " + cmd[0]);
                assertEquals(said, r.err().strip(), typo + " " + cmd[0]);
            }
            assertThrows(KeyProblem.class, Encryption::forService);
        }
        assertTrue(store.libraries().isEmpty(), "nothing made");
    }

    /**
     * A service whose libraries run on its nodes, under required: a node that reads no master key (a released version, or no copy) is not
     * asked, and with no other the make is refused naming it; a node whose answer says it made a plain library is undone, never written down.
     */
    @Test
    void aNodeThatCannotEncryptMakesNoLibraryAndAPlainAnswerIsUndone() throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        setting(Node.OWN, "off");
        setting(AccountService.SERVICE, "http://127.0.0.1:1");
        setting(Encryption.SETTING, Encryption.REQUIRED);
        Path master = tmp.resolve("service").resolve("accounts-master.key");
        setting(LibraryKeys.MASTER, master.toString());
        SwitchHooks.seenMaster(master);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        assertEquals(0, AccountsCliTest.run("master-key", "new").code());
        String current = MasterKey.read(master).idHex();
        // a stand-in of a released node: it makes the library it is asked for, plain, and its answer says nothing of encryption
        List<String> asked = new ArrayList<>();
        HttpServer old = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        old.createContext("/node/make", x -> {
            asked.add(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = "{\"library_id\":\"lib_00000000000000ab\",\"folder\":\"/home/user/accounts/libraries/map-room\"}".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        old.start();
        try {
            String at = "http://127.0.0.1:" + old.getAddress().getPort();
            store.nodeSeen("node_released", at, "/home/user/accounts", "0.8.7");
            AccountsCliTest.Ran none = AccountsCliTest.run("add", "map room");
            assertEquals(1, none.code());
            assertEquals("The library \"map room\" was not made: this service encrypts the libraries it makes, and no machine of it that answers can make one encrypted: node_released reads no master key (update it to this version, and copy the service's master key there).", none.err().strip());
            assertTrue(asked.isEmpty(), "the node that cannot is not asked");
            // the same node saying it reads the current key, and answering as the released version does: undone
            store.nodeMasters("node_released", current);
            AccountsCliTest.Ran plain = AccountsCliTest.run("add", "map room");
            assertEquals(1, plain.code());
            assertEquals("The library \"map room\" was not made: the machine node_released made it plain, where this service encrypts the libraries it makes; update it to this version. What it made is removed at its next sweep.", plain.err().strip());
            assertEquals(1, asked.size());
            assertTrue(asked.get(0).contains("\"encrypted\":true"), "the request says what is asked: " + asked.get(0));
            assertTrue(store.libraries().isEmpty() && store.library("lib_00000000000000ab") == null, "never written down");
            assertEquals("removed", store.asideAt("/home/user/accounts/libraries/map-room").why(), "its folder goes at that node's next sweep");
        } finally { old.stop(0); }
    }

    /** A node of a service: under any value but off it does not start without its copy of the master key; under off with no key it starts. */
    @Test
    void aNodeStartsWithoutTheMasterKeyOnlyUnderOffWithNoKeyInTheStore() throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        Path master = tmp.resolve("node").resolve("accounts-master.key");
        setting(LibraryKeys.MASTER, master.toString());
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        for (String value : Encryption.VALUES) {
            setting(Encryption.SETTING, value);
            String said = MasterKeyCommand.startRefused(store, true);
            if (value.equals(Encryption.OFF) && !Keys.switchEncryptsNew()) assertNull(said, value);
            else assertEquals((value.equals(Encryption.OFF) ? "This service keeps encrypted libraries" : value.equals(Encryption.OPTIONAL) ? "This service makes its libraries plain and keeps the keys of encrypted ones under its master key (accounts_encryption is optional)" : "This service encrypts its libraries (accounts_encryption is " + value + ")") + ", and the service's master key is not at " + master.toAbsolutePath().normalize()
                    + " on this machine. Copy it from the service's machine to " + master.toAbsolutePath().normalize() + ", readable by its owner alone, then start the node again.", said, value);
        }
        MasterKey.make(master);
        LibraryKeys.forget();
        for (String value : Encryption.VALUES) { setting(Encryption.SETTING, value); assertNull(MasterKeyCommand.startRefused(store, true), value); }
        assertFalse(Encryption.VALUES.contains(""), "unset is off");
    }
}
