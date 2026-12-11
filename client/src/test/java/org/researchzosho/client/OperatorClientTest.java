package org.researchzosho.client;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.librarian.AccountService;
import org.researchzosho.librarian.AccountStore;
import org.researchzosho.librarian.LibraryRunner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java client of the operator routes, against the real account service in-process: every act as a method, and the refusals as
 * {@link LibraryException}s with the protocol's codes. No library runs here; the archive is what the service's runner writes.
 */
class OperatorClientTest {
    AccountStore store; AccountService svc;

    @AfterEach void stop() throws Exception {
        if (svc != null) svc.stop();
        if (store != null) store.close();
        Config.set(AccountService.ROOT, ""); Config.set("RESEARCHZOSHO_LIMIT_OPERATOR", "");
    }

    @Test
    void everyActAsAMethodAndTheRefusalsWithTheirCodes(@TempDir Path tmp) throws Exception {
        Config.set(AccountService.ROOT, tmp.resolve("accounts").toString());
        store = AccountStore.open(AccountService.root().resolve("accounts.db").toString());
        svc = AccountService.start(store, "127.0.0.1", 0, self -> new LibraryRunner() {
            @Override public String ensure(AccountStore.Library library) throws IOException { throw new IOException("No library runs in this test."); }
            @Override public void lost(String libraryId) { }
            @Override public void stopAll() { }
            @Override public void archive(AccountStore.Library lib, OutputStream out, String from) throws IOException { out.write(("PK the archive of " + lib.id()).getBytes(StandardCharsets.UTF_8)); }
        });
        OperatorClient op = new OperatorClient(URI.create(svc.url()), store.mintOperatorKey("a program").secret());

        JsonNode made = op.makeAccount(null, null, "user-1");
        assertFalse(made.get("existed").asBoolean());
        String id = made.get("account").get("id").asText(), library = made.get("account").get("libraries").get(0).get("id").asText();
        assertEquals("user-1", made.get("account").get("name").asText());
        JsonNode again = op.makeAccount("Another Name", "other@mail.example", "user-1");
        assertTrue(again.get("existed").asBoolean()); assertEquals(made.get("account"), again.get("account"));
        assertEquals(id, op.account(id).get("id").asText()); assertEquals(id, op.accountByRef("user-1").get("id").asText());
        op.makeAccount("Ann Example", "ann@mail.example", null);
        JsonNode first = op.accounts(1, null);
        assertEquals(1, first.get("accounts").size()); assertTrue(first.get("next_cursor").isTextual());
        assertEquals(2, op.allAccounts().size());

        JsonNode key = op.makeKey(id, "write", "the app", null);
        assertTrue(key.get("secret").asText().startsWith("rz_"));
        assertEquals("write", key.get("key").get("level").asText()); assertEquals(library, key.get("key").get("library").asText());
        assertEquals(1, op.keys(id).size());
        op.revokeKey(id, key.get("key").get("id").asText());
        assertEquals(0, op.keys(id).size());

        assertEquals("5.00", op.setCaps(id, Map.of("month_dollars", "5.00")).get("caps").get("month_dollars").asText());
        assertEquals("month_dollars", op.caps(id).get("own").get(0).asText());
        assertEquals(id, op.usage(id).get("account").asText());
        long t0 = System.currentTimeMillis();
        for (int i = 0; i < 3; i++)   // the uses its person sees: a page, every page, and since
            store.addUse(new AccountStore.Use("use_client" + i, id, library, "research", "", "operator", "J-000" + i, 0, 0, -1, -1, "open", "", t0 - i * 1000L, 0, 0), new AccountStore.UseBy("key", "key_x", "the script"));
        JsonNode uses = op.uses(id, null, 2, null);
        assertEquals(2, uses.get("uses").size()); assertEquals("use_client0", uses.get("uses").get(0).get("id").asText()); assertTrue(uses.get("next_cursor").isTextual());
        assertEquals("key", uses.get("uses").get(0).get("by").get("how").asText()); assertEquals("the script", uses.get("uses").get(0).get("by").get("label").asText());
        assertEquals(3, op.allUses(id, null).size());
        assertEquals(0, op.allUses(id, "2999-01-01").size());

        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        long n = op.archive(id, null, zip);
        assertEquals("PK the archive of " + library, zip.toString(StandardCharsets.UTF_8)); assertEquals(zip.size(), n);

        assertEquals("suspended", op.suspend(id).get("state").asText());
        assertEquals("active", op.unsuspend(id).get("state").asText());
        JsonNode graced = op.remove(id, true);
        assertFalse(graced.get("removed").asBoolean()); assertEquals("deleting", graced.get("account").get("state").asText());
        assertEquals("active", op.keep(id).get("state").asText());
        assertTrue(op.remove(id, false).get("removed").asBoolean());

        LibraryException gone = assertThrows(LibraryException.class, () -> op.account(id));
        assertEquals("not_found", gone.code); assertEquals(404, gone.status);
        LibraryException noArchive = assertThrows(LibraryException.class, () -> op.archive(id, null, new ByteArrayOutputStream()));
        assertEquals("not_found", noArchive.code);
        LibraryException wrong = assertThrows(LibraryException.class, () -> new OperatorClient(URI.create(svc.url()), "rzop_" + "x".repeat(43)).accounts(10, null));
        assertEquals("forbidden", wrong.code); assertEquals(403, wrong.status);
        LibraryException taken = assertThrows(LibraryException.class, () -> op.makeAccount("ann example", null, null));
        assertEquals("invalid_args", taken.code);
        Config.set("RESEARCHZOSHO_LIMIT_OPERATOR", "1 per hour");
        op.allAccounts();
        LibraryException over = assertThrows(LibraryException.class, () -> op.allAccounts());
        assertEquals("rate_limited", over.code); assertEquals(429, over.status);
        assertTrue(over.error.get("retry_after").asLong() > 0, over.error.toString());
    }
}
