package org.researchzosho.librarian;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * On PostgreSQL, a rotation's switch waits for a key being written under the current master key (stage 4a): the writer holds the current
 * row shared until its commit, the switch waits for it, and the key lands under the old one before the switch, where the pass that follows
 * finds it. Never after: no key is left under an old master key once its pass has ended. (SQLite: one writer at a time, the store's write
 * lock taken at each transaction's start.) Gates only: it waits on another connection's lock.
 */
class KeyRowsRaceTest {
    @Test
    void aSwitchWaitsForAKeyBeingWrittenUnderTheCurrentMasterKey() throws Exception {
        String where = System.getenv("RESEARCHZOSHO_TEST_POSTGRES");
        Assumptions.assumeTrue(where != null && !where.isBlank(), "no test database is named (RESEARCHZOSHO_TEST_POSTGRES)");
        byte[] r = new byte[15];
        new SecureRandom().nextBytes(r);
        String tail = HexFormat.of().formatHex(r), a = "aa" + tail, b = "bb" + tail, lib = "lib_race_" + tail;
        try (AccountStore s = AccountStore.open(where); AccountStore other = AccountStore.open(where); Connection writer = DriverManager.getConnection(AccountStore.jdbc(where))) {
            Assumptions.assumeTrue(s.master("current") == null, "a current master key of another run is in the database");
            try {
                s.masterFirst(a);
                s.masterNext(b);
                // a key being written under the current one, as addLibraryKey writes it, not committed yet
                writer.setAutoCommit(false);
                try (Statement st = writer.createStatement()) { st.execute("LOCK TABLE master_keys IN SHARE MODE"); }   // as addLibraryKey takes it
                try (Statement st = writer.createStatement(); ResultSet held = st.executeQuery("SELECT master_id FROM master_keys WHERE role = 'current'")) { assertTrue(held.next()); assertEquals(a, held.getString(1)); }
                try (PreparedStatement p = writer.prepareStatement("INSERT INTO library_keys (library_id, wrapped, master_id, made_at) VALUES (?, ?, ?, ?)")) {
                    p.setString(1, lib); p.setString(2, "AAAA"); p.setString(3, a); p.setLong(4, System.currentTimeMillis()); p.executeUpdate();
                }
                AtomicReference<Object> done = new AtomicReference<>();
                Thread sw = new Thread(() -> { try { done.set(other.masterSwitch(a, b)); } catch (Exception e) { done.set(e); } }, "the switch");
                sw.start();
                // the switch's own signal: its backend waits on a lock of master_keys
                long until = System.currentTimeMillis() + 60_000;
                while (!waiting(s, where)) { assertTrue(System.currentTimeMillis() < until, "the switch waits for the writer within a minute"); assertNull(done.get(), "the switch did not wait: " + done.get()); Thread.sleep(20); }
                assertNull(done.get(), "it waits");
                writer.commit();
                sw.join(60_000);
                assertFalse(sw.isAlive());
                assertEquals(Boolean.TRUE, done.get(), String.valueOf(done.get()));
                assertEquals(b, s.master("current"));
                assertEquals(a, s.libraryKey(lib).master(), "written under the old one before the switch: the pass after it finds it");
            } finally {
                try { writer.rollback(); } catch (Exception ignored) { }
                writer.setAutoCommit(true);
                try (PreparedStatement p = writer.prepareStatement("DELETE FROM library_keys WHERE library_id = ?")) { p.setString(1, lib); p.executeUpdate(); }
                try (PreparedStatement p = writer.prepareStatement("DELETE FROM master_keys WHERE master_id IN (?, ?)")) { p.setString(1, a); p.setString(2, b); p.executeUpdate(); }
            }
        }
    }

    /**
     * The other order: the switch holds the roles, a key is being written under the key that was current. The writer waits for the switch
     * (the table's SHARE lock against the switch's SHARE ROW EXCLUSIVE), then reads the roles as they are after it: refused, never written
     * under the old key; written under the new one when asked again.
     */
    @Test
    void aKeyWrittenWhileASwitchHoldsTheRolesWaitsAndIsRefusedUnderTheOldMasterKey() throws Exception {
        String where = System.getenv("RESEARCHZOSHO_TEST_POSTGRES");
        Assumptions.assumeTrue(where != null && !where.isBlank(), "no test database is named (RESEARCHZOSHO_TEST_POSTGRES)");
        byte[] r = new byte[15];
        new SecureRandom().nextBytes(r);
        String tail = HexFormat.of().formatHex(r), a = "aa" + tail, b = "bb" + tail, lib = "lib_race2_" + tail;
        try (AccountStore s = AccountStore.open(where); AccountStore other = AccountStore.open(where); Connection switcher = DriverManager.getConnection(AccountStore.jdbc(where))) {
            Assumptions.assumeTrue(s.master("current") == null, "a current master key of another run is in the database");
            try {
                s.masterFirst(a);
                s.masterNext(b);
                // the switch, as masterSwitch makes it, holding its transaction open
                switcher.setAutoCommit(false);
                try (Statement st = switcher.createStatement()) {
                    st.execute("LOCK TABLE master_keys IN SHARE ROW EXCLUSIVE MODE");
                    assertEquals(1, st.executeUpdate("UPDATE master_keys SET role = 'old' WHERE master_id = '" + a + "' AND role = 'current'"));
                    assertEquals(1, st.executeUpdate("UPDATE master_keys SET role = 'current' WHERE master_id = '" + b + "' AND role = 'next'"));
                }
                AtomicReference<Object> done = new AtomicReference<>();
                Thread w = new Thread(() -> { try { done.set(other.addLibraryKey(lib, new byte[108], a)); } catch (Exception e) { done.set(e); } }, "the writer");
                w.start();
                long until = System.currentTimeMillis() + 60_000;
                while (!waiting(s, where)) { assertTrue(System.currentTimeMillis() < until, "the writer waits for the switch within a minute"); assertNull(done.get(), "the writer did not wait: " + done.get()); Thread.sleep(20); }
                assertNull(done.get(), "it waits");
                switcher.commit();
                w.join(60_000);
                assertFalse(w.isAlive());
                assertTrue(done.get() instanceof AccountStore.MasterNotCurrent, String.valueOf(done.get()));
                assertEquals(b, ((AccountStore.MasterNotCurrent) done.get()).current);
                assertNull(s.libraryKey(lib), "never written under the old master key");
                assertTrue(other.addLibraryKey(lib, new byte[108], b), "under the new one, asked again");
                assertEquals(b, s.libraryKey(lib).master());
            } finally {
                try { switcher.rollback(); } catch (Exception ignored) { }
                switcher.setAutoCommit(true);
                try (PreparedStatement p = switcher.prepareStatement("DELETE FROM library_keys WHERE library_id = ?")) { p.setString(1, lib); p.executeUpdate(); }
                try (PreparedStatement p = switcher.prepareStatement("DELETE FROM master_keys WHERE master_id IN (?, ?)")) { p.setString(1, a); p.setString(2, b); p.executeUpdate(); }
            }
        }
    }

    /** Whether a backend of the database waits on a lock in a statement on master_keys. */
    private static boolean waiting(AccountStore s, String where) throws Exception {
        try (Connection c = DriverManager.getConnection(AccountStore.jdbc(where)); Statement st = c.createStatement();
             ResultSet r = st.executeQuery("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%master_keys%'")) {
            return r.next() && r.getInt(1) > 0;
        }
    }
}
