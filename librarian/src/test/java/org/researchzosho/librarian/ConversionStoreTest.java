package org.researchzosho.librarian;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store's step 23 (stage 4b), the same on SQLite (always) and on PostgreSQL (where {@code RESEARCHZOSHO_TEST_POSTGRES} names a database):
 * a keeper's choice kept; a conversion begun only for a library that is active and asleep, which takes it out of service (taken, renewed by
 * nobody), its progress, a stop before it began (served again, its reason kept), its end; a key row of a library opened again, kept and not
 * counted as encrypted, and counted again once it is encrypted again. Every name carries a tail of its own, and what the test wrote is taken
 * away again.
 */
class ConversionStoreTest {
    @TempDir Path tmp;

    @Test
    void stepTwentyThreeOnSqlite() throws Exception {
        try (AccountStore s = AccountStore.open(tmp.resolve("accounts.db").toString())) { assertTrue(s.sqlite()); everything(s); }
    }

    @Test
    void stepTwentyThreeOnPostgres() throws Exception {
        String where = System.getenv("RESEARCHZOSHO_TEST_POSTGRES");
        Assumptions.assumeTrue(where != null && !where.isBlank(), "no test database is named (RESEARCHZOSHO_TEST_POSTGRES)");
        try (AccountStore s = AccountStore.open(where)) { assertFalse(s.sqlite()); everything(s); }
    }

    static void everything(AccountStore s) throws Exception {
        byte[] r = new byte[10];
        new SecureRandom().nextBytes(r);
        String tail = HexFormat.of().formatHex(r), lib = "lib_conv_" + tail;
        AccountStore.Account a = s.createAccount("conversion store " + tail, "", false);
        try {
            s.addLibrary(lib, "conv-" + tail, "a library converted", a.id(), "/home/user/accounts/libraries/conv-" + tail);
            // the keeper's choice
            assertEquals("", s.encryptionChoice(lib));
            s.encryptionChoice(lib, "on");
            assertEquals("on", s.encryptionChoice(lib));
            // a conversion begun while the library is held by a node: refused; asleep: begun, and the library out of service
            long epoch = s.take(lib, "node_a_" + tail, 60_000);
            assertTrue(epoch > 0);
            assertFalse(s.conversionBegin(lib, "encrypt", "node_a_" + tail), "awake: not begun");
            s.release(lib, "node_a_" + tail, epoch);
            assertTrue(s.conversionBegin(lib, "encrypt", "node_a_" + tail));
            assertEquals("converting", s.library(lib).state());
            assertEquals(-1, s.take(lib, "node_b_" + tail, 60_000), "nobody starts it meanwhile");
            assertTrue(s.conversionBegin(lib, "encrypt", "node_a_" + tail), "the same node goes on with one a stop left half done");
            s.conversionProgress(lib, 12, 40, 1200, 4000);
            AccountStore.Conversion c = s.conversion(lib);
            assertEquals("encrypt", c.direction());
            assertEquals(12, c.filesDone()); assertEquals(40, c.files()); assertEquals(1200, c.bytesDone()); assertEquals(4000, c.bytes());
            assertEquals("", c.stopped());
            assertTrue(s.librariesKeptBy(a.id()).stream().anyMatch(l -> l.id().equals(lib)), "its keeper still sees it");
            // a stop before it began: served again, why kept; forgotten when something changes
            s.conversionStopped(lib, "a link points out of it");
            assertEquals("active", s.library(lib).state());
            assertEquals("a link points out of it", s.conversion(lib).stopped());
            s.conversionForget(lib);
            assertNull(s.conversion(lib));
            // begun again and ended
            assertTrue(s.conversionBegin(lib, "open", "node_a_" + tail));
            s.conversionEnd(lib);
            assertNull(s.conversion(lib));
            assertEquals("active", s.library(lib).state());
            // a key row of a library opened again: kept, not counted as encrypted; encrypted again: counted
            String current = s.master("current");
            if (current == null) current = s.masterFirst("cd" + tail + "0000000000000000000000".substring(0, 30 - tail.length()));
            assertTrue(s.addLibraryKey(lib, KeyRowsStoreTest.wrapped(current, 7), current));
            assertNotNull(s.libraryKey(lib));
            s.libraryKeyOpened(lib, System.currentTimeMillis());
            assertNull(s.libraryKey(lib), "opened again: not encrypted");
            assertNotNull(s.libraryKeyKept(lib), "its key kept for what was copied while it was");
            s.libraryKeyOpened(lib, 0);
            assertNotNull(s.libraryKey(lib));
        } finally {
            s.deleteLibraryKey(lib);
            s.conversionEnd(lib);
            s.libraryState(lib, "removed");
            s.forgetAccount(a.id());
        }
    }
}
