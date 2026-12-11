package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.files.RootRecord;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With accounts_encryption unset or off, and no library's key in the store, the account service is the program before encryption,
 * byte for byte: what accounts lists, what serve says as it starts, the operator's page and the account's page, and an account as the
 * operator's API reads it, which carries one field more, always there ("encryption": plain). Written before stage 4a changed any of
 * them, and run against the program before the change (the field and the pages added in the review's round).
 */
class EncryptionOffIsTodayTest {
    final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final List<String> set = new ArrayList<>();
    AccountStore store; AccountService svc;

    void setting(String key, String value) throws Exception { Config.set(key, value); set.add(key); }

    @AfterEach void stop() throws Exception {
        if (svc != null) svc.stop();
        if (store != null) store.close();
        for (String k : set) Config.set(k, "");
    }

    void start(Path tmp, String encryption) throws Exception {
        setting(AccountService.ROOT, tmp.resolve("accounts").toString());
        setting(AccountService.SETTING, "on");
        setting("RESEARCHZOSHO_ACCOUNTS_ENCRYPTION", encryption);
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new OperatorApiTest.Here(self));
    }

    @Test
    void unsetAndOffListStartAndReadAnAccountAsBefore(@TempDir Path tmp) throws Exception {
        for (String encryption : List.of("", "off")) {
            Path at = Files.createDirectories(tmp.resolve(encryption.isEmpty() ? "unset" : encryption));
            start(at, encryption);
            assertEquals(0, AccountsCliTest.run("add", "reading room", "--admin").code());
            assertEquals(0, AccountsCliTest.run("add", "map room").code());
            assertEquals(0, AccountsCliTest.run("library", "map room", "old charts").code());
            // accounts: each account, then each of its libraries, as before
            StringBuilder want = new StringBuilder();
            for (AccountStore.Account a : store.accounts()) {
                want.append(a.name()).append(a.admin() ? "  (runs the service)" : "").append("  (has not chosen a password yet)").append('\n');
                for (AccountStore.Library l : store.librariesOf(a.id())) want.append("    ").append(l.name()).append("  \"").append(l.title()).append("\"  keeps it\n");
            }
            AccountsCliTest.Ran listed = AccountsCliTest.run("list");
            assertEquals(0, listed.code(), listed.err());
            assertEquals(want.toString(), listed.out(), encryption);
            // serve's first words
            List<String> said = AccountsCli.started(svc, "http://127.0.0.1:1");
            assertEquals(List.of(
                    "The account service is at " + svc.address() + ". People sign in there, and each account has a library of its own.",
                    "  2 accounts, 3 libraries, kept under " + AccountService.root() + ".",
                    "  New accounts: you make them (researchzosho accounts add \"<name>\" prints the link to send).",
                    "  Sign-in: with a name and a password. No identity provider is set (" + Oidc.ISSUER + " names one)."), said.subList(0, 4), encryption);
            assertTrue(said.stream().noneMatch(l -> l.contains("ncrypt") || l.contains("master key")), "nothing of encryption: " + said);
            // an account as a program reads it
            String op = OperatorApiTest.operatorKey("the pin " + (encryption.isEmpty() ? "unset" : encryption));
            AccountStore.Account map = store.accountByLogin("map room");
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(svc.url() + OperatorApi.ROOT + "accounts/" + map.id())).header("Authorization", "Bearer " + op).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            JsonNode account = Statement.M.readTree(r.body()).path("account");
            assertEquals(List.of("id", "name", "mail", "ref", "state", "made_at", "libraries"), names(account), encryption);
            // its libraries as before, and one field more, always there: plain under off
            for (JsonNode l : account.path("libraries")) { assertEquals(List.of("id", "name", "title", "level", "encryption"), names(l), encryption); assertEquals("plain", l.path("encryption").asText()); }
            // the operator's page and the account's page say nothing of encryption under off
            StringBuilder page = new StringBuilder();
            OperatorPages.libraries(page, svc);
            assertFalse(page.toString().toLowerCase().contains("crypt"), "the operator's page: " + page);
            String mine = AccountPages.accountPage(svc, new AccountService.Who(map, "session", null, "a session of the test's"), null, null);
            assertFalse(mine.toLowerCase().contains("crypt"), "the account's page");
            // and every library is plain: no record in its folder, no key in the store
            for (AccountStore.Library l : store.libraries()) assertFalse(Files.exists(LibraryPlaces.library(LibraryPlaces.folder(l)).resolve(RootRecord.NAME)), l.name());
            assertTrue(store.libraryKeys().isEmpty());
            svc.stop(); svc = null; store.close(); store = null;
            for (String k : set) Config.set(k, "");
            set.clear();
        }
    }

    static List<String> names(JsonNode o) { List<String> out = new ArrayList<>(); for (Iterator<String> i = o.fieldNames(); i.hasNext(); ) out.add(i.next()); return out; }
}
