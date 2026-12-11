package org.researchzosho.librarian;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store's roads of encrypted libraries' keys (steps 21 and 22), the same on SQLite (always) and on PostgreSQL (where
 * {@code RESEARCHZOSHO_TEST_POSTGRES} names a database): a key added once, wrapped again only from the master key it names, counted by
 * master key, deleted (on PostgreSQL never owed: the store cannot cut its log, its documents say what stays), the master keys' roles through a
 * rotation, a key under a master key that is no longer current refused, the master keys a node reads. Every name carries a tail of its own,
 * and what the test wrote is taken away again, so a database that is not emptied takes it again.
 */
class KeyRowsStoreTest {
    @TempDir Path tmp;

    @Test
    void theKeyRowsOnSqlite() throws Exception {
        try (AccountStore s = AccountStore.open(tmp.resolve("accounts.db").toString())) { assertTrue(s.sqlite()); everything(s); }
    }

    @Test
    void theKeyRowsOnPostgres() throws Exception {
        String where = System.getenv("RESEARCHZOSHO_TEST_POSTGRES");
        Assumptions.assumeTrue(where != null && !where.isBlank(), "no test database is named (RESEARCHZOSHO_TEST_POSTGRES)");
        try (AccountStore s = AccountStore.open(where)) { assertFalse(s.sqlite()); everything(s); }
    }

    /** A made-up wrapped key's 108 bytes naming the master id {@code master} (the store keeps them as they are; nothing here opens them). */
    static byte[] wrapped(String master, int fill) {
        byte[] w = new byte[108];
        w[0] = (byte) 0x89; w[1] = 'R'; w[2] = 'Z'; w[3] = 'W';
        for (int i = 0; i < 16; i++) w[16 + i] = (byte) Integer.parseInt(master.substring(2 * i, 2 * i + 2), 16);
        for (int i = 48; i < 108; i++) w[i] = (byte) fill;
        return w;
    }

    static void everything(AccountStore s) throws Exception {
        byte[] r = new byte[15];
        new SecureRandom().nextBytes(r);
        String tail = HexFormat.of().formatHex(r);
        String a = "aa" + tail, b = "bb" + tail;
        String one = "lib_one_" + tail, two = "lib_two_" + tail, node = "node_" + tail;
        boolean mine = s.master("current") == null;   // a database another run left a current master key in: this run's rows are its own all the same
        try {
            // a key added once; a second add keeps the first
            if (mine) assertEquals(a, s.masterFirst(a));
            String current = s.master("current");
            assertTrue(s.addLibraryKey(one, wrapped(current, 1), current));
            assertFalse(s.addLibraryKey(one, wrapped(current, 2), current), "the first key is the library's");
            assertTrue(s.addLibraryKey(two, wrapped(current, 3), current));
            assertEquals(current, s.libraryKey(one).master());
            assertTrue(s.keysByMaster().getOrDefault(current, 0) >= 2);
            if (mine) {
                // a rotation: the next one, the switch, a key under the old one refused, the rows wrapped again from the old one alone, the old one forgotten
                assertEquals(b, s.masterNext(b));
                assertEquals(b, s.masterNext("cc" + a.substring(2)), "one next at a time");
                assertTrue(s.masterSwitch(a, b));
                assertFalse(s.masterSwitch(a, b), "switched once");
                assertEquals(b, s.master("current"));
                assertEquals(a, s.master("old"));
                assertNull(s.master("next"));
                AccountStore.MasterNotCurrent refused = assertThrows(AccountStore.MasterNotCurrent.class, () -> s.addLibraryKey("lib_three_" + tail, wrapped(a, 4), a));
                assertEquals(b, refused.current);
                assertNull(s.libraryKey("lib_three_" + tail));
                assertFalse(s.masterGone(a), "keys are kept under it still");
                assertTrue(s.rewrapLibraryKey(one, a, wrapped(b, 5), b));
                assertFalse(s.rewrapLibraryKey(one, a, wrapped(b, 6), b), "wrapped again only from the master key it names");
                assertTrue(s.rewrapLibraryKey(two, a, wrapped(b, 7), b));
                assertEquals(Map.of(b, 2), s.keysByMaster());
                assertTrue(s.masterGone(a));
                assertEquals(List.of(b), s.masterKeys().stream().map(AccountStore.MasterRow::id).toList());
            }
            // the master keys a node reads
            s.nodeSeen(node, "http://127.0.0.1:1", "/srv/x", "test");
            s.nodeMasters(node, a + "," + b);
            assertEquals(a + "," + b, s.nodeMasters().get(node));
            // deleted: on SQLite overwritten and the log cut; on PostgreSQL deleted, never owed (its dead row and log are out of the program's reach)
            assertEquals(AccountStore.KeyDeleted.DONE, s.deleteLibraryKey(one));
            assertEquals(AccountStore.KeyDeleted.NONE, s.deleteLibraryKey(one));
            assertTrue(s.keysOwed().isEmpty());
            assertEquals(List.of(), s.cutOwed());
        } finally {
            for (String lib : List.of(one, two, "lib_three_" + tail)) s.deleteLibraryKey(lib);
            if (mine) for (String id : List.of(a, b)) { s.masterGone(id); }
            clear(s, mine ? b : null, node);
        }
    }

    /** The current master key row and the node row this run wrote, taken away (the test's own cleaning, by its own names). */
    private static void clear(AccountStore s, String id, String node) throws Exception {
        String where = s.sqlite() ? null : System.getenv("RESEARCHZOSHO_TEST_POSTGRES");
        if (where == null) return;   // a file of the test's own: removed with its folder
        try (Connection c = DriverManager.getConnection(AccountStore.jdbc(where))) {
            if (id != null) try (PreparedStatement p = c.prepareStatement("DELETE FROM master_keys WHERE master_id = ?")) { p.setString(1, id); p.executeUpdate(); }
            try (PreparedStatement p = c.prepareStatement("DELETE FROM nodes WHERE id = ?")) { p.setString(1, node); p.executeUpdate(); }
        }
    }
}
