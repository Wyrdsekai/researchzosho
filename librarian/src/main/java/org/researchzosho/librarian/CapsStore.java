package org.researchzosho.librarian;

import org.researchzosho.files.Layer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * The caps' count of a library of one's own (0.8.5), in a file beside its spending ledger that every process of the library opens. It
 * keeps ONE running total for each (month, model entry) and each (month, phone): its first value is the month's seed (what the ledger
 * held of it when the count began), and each send that ends adds what it cost, in the same step that takes its hold away. Its only other
 * rows are the holds of the sends in flight. So it does not grow with the library's age, and every statement on a send's path finds its
 * rows by a key or an index.
 *
 * <p>It never waits for the file: SQLite's busy wait is off, and each step is one short transaction that fails at once while another
 * process writes. The caller decides whether to try again and for how long ({@link Holds}): a send under a cap for two seconds at most,
 * outside every monitor; an uncapped send and a settle once, never holding up an answer. The rule a hold answers by is {@link Caps#room}.
 */
final class CapsStore implements AutoCloseable {
    static final String ENTRY = "entry", PHONE = "phone";
    static final int VERSION = 1;

    private final Connection c;
    private CapsStore(Connection c) { this.c = c; }

    /** The store in {@code f}, made when there is none; one that is not a store fails here, with SQLite's own words. */
    static CapsStore open(Path f) throws IOException {
        Properties p = new Properties();
        p.setProperty("busy_timeout", "0");   // never waits for the file: whoever asks decides how long to try again
        p.setProperty("transaction_mode", "IMMEDIATE");
        Connection c = null;
        try {
            Path at = Layer.textExit(f);   // exit, stage 3: SQLite opens its file by its text, round any layer (layer-outside.txt)
            if (at.getParent() != null) Files.createDirectories(at.getParent());
            c = DriverManager.getConnection("jdbc:sqlite:" + at, p);   // exit, stage 3: SQLite opens its file by its text, round any layer (layer-outside.txt)
            try (Statement s = c.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
                // the write-ahead file folded into the store every 200 pages and cut back to a megabyte after: the files never grow with the library's age
                s.execute("PRAGMA wal_autocheckpoint = 200");
                s.execute("PRAGMA journal_size_limit = 1048576");
                int v;
                try (ResultSet r = s.executeQuery("PRAGMA user_version")) { v = r.next() ? r.getInt(1) : 0; }
                if (v < VERSION) {
                    c.setAutoCommit(false);
                    try {
                        s.execute("CREATE TABLE IF NOT EXISTS totals (month TEXT NOT NULL, kind TEXT NOT NULL, name TEXT NOT NULL, micros INTEGER NOT NULL, most INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (month, kind, name))");
                        s.execute("CREATE TABLE IF NOT EXISTS holds (id TEXT PRIMARY KEY, entry TEXT NOT NULL, phone TEXT NOT NULL, micros INTEGER NOT NULL, holder TEXT NOT NULL, until INTEGER NOT NULL, at INTEGER NOT NULL)");
                        s.execute("CREATE INDEX IF NOT EXISTS holds_entry ON holds (entry)");
                        s.execute("CREATE INDEX IF NOT EXISTS holds_phone ON holds (phone)");
                        s.execute("CREATE INDEX IF NOT EXISTS holds_holder ON holds (holder)");
                        s.execute("PRAGMA user_version = " + VERSION);
                        c.commit();
                    } catch (SQLException e) { c.rollback(); throw e; }
                    finally { c.setAutoCommit(true); }
                }
                try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM holds")) { r.next(); }   // read once: a file that is no store says so here
            }
            try { Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException ignored) { }
            return new CapsStore(c);
        } catch (SQLException e) {
            if (c != null) try { c.close(); } catch (SQLException ignored) { }
            throw new IOException("The caps' store " + f + " could not be opened: " + e.getMessage(), e);
        }
    }

    /** What the store holds of a month for an entry or a phone: whether it is seeded, what was spent, what sends in flight hold, the largest most a send of it held. */
    record Month(boolean seeded, long spent, long holding, long largestMost) { }

    synchronized Month month(String kind, String name, String month) throws IOException {
        try { return monthHere(kind, name, month); } catch (SQLException e) { throw io(e); }
    }

    Month entryMonth(String entry, String month) throws IOException { return month(ENTRY, entry, month); }
    Month phoneMonth(String phone, String month) throws IOException { return month(PHONE, phone, month); }

    private Month monthHere(String kind, String name, String month) throws SQLException {
        long[] t = null;
        try (PreparedStatement p = c.prepareStatement("SELECT micros, most FROM totals WHERE month = ? AND kind = ? AND name = ?")) {
            p.setString(1, month); p.setString(2, kind); p.setString(3, name);
            try (ResultSet r = p.executeQuery()) { if (r.next()) t = new long[]{r.getLong(1), r.getLong(2)}; }
        }
        long holding;
        try (PreparedStatement p = c.prepareStatement("SELECT COALESCE(SUM(micros), 0) FROM holds WHERE " + (kind.equals(PHONE) ? "phone" : "entry") + " = ?")) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) { r.next(); holding = r.getLong(1); }
        }
        return new Month(t != null, t == null ? 0 : t[0], holding, t == null ? 0 : t[1]);
    }

    /** The month's seed for an entry or a phone: written once; a second process that read the ledger at the same time finds it written and adds none. */
    synchronized void seed(String kind, String name, String month, long micros) throws IOException {
        try (PreparedStatement p = c.prepareStatement("INSERT OR IGNORE INTO totals (month, kind, name, micros, most) VALUES (?, ?, ?, ?, 0)")) {
            p.setString(1, month); p.setString(2, kind); p.setString(3, name); p.setLong(4, Math.max(0, micros));
            p.executeUpdate();
        } catch (SQLException e) { throw io(e); }
    }

    /**
     * {@code micros}, the most one send may cost, put aside against the month of the entry {@code entry} (its cap {@code entryCap}, -1 for
     * none) and of the phone {@code phone} ("" for none; its cap {@code phoneCap}) by the caps' rule ({@link Caps#room}), against the
     * month's totals (their seeds and every send since): the ledger is not read here. The hold's id; {@code "!entry"} or {@code "!phone"}
     * when this send's most would pass that cap; {@code "~entry"} or {@code "~phone"} when only other sends' holds leave no room now. The
     * check and the putting aside are one step, so sends made at once, in any process, see each other.
     */
    synchronized String reserve(String entry, long entryCap, String phone, long phoneCap, long micros, String month, long untilMs) throws IOException {
        return inStep(() -> {
            freeHolds();
            long mine = Math.max(0, micros);
            if (entryCap >= 0 && !entry.isEmpty()) {
                Month m = monthHere(ENTRY, entry, month);
                Caps.Room r = Caps.room(m.spent(), m.holding(), mine, entryCap);
                if (r != Caps.Room.START) return r == Caps.Room.CAPPED ? "!entry" : "~entry";
            }
            if (phoneCap >= 0 && !phone.isEmpty()) {
                Month m = monthHere(PHONE, phone, month);
                Caps.Room r = Caps.room(m.spent(), m.holding(), mine, phoneCap);
                if (r != Caps.Room.START) return r == Caps.Room.CAPPED ? "!phone" : "~phone";
            }
            String id = AccountStore.id("h_");
            try (PreparedStatement p = c.prepareStatement("INSERT INTO holds (id, entry, phone, micros, holder, until, at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                p.setString(1, id); p.setString(2, entry); p.setString(3, phone); p.setLong(4, mine); p.setString(5, AccountStore.holder()); p.setLong(6, untilMs); p.setLong(7, System.currentTimeMillis());
                p.executeUpdate();
            }
            return id;
        });
    }

    /** What one send cost: its hold ({@code holdId}, null when it took none) given back and its cost added to its month's totals, in one step. */
    record Settle(String holdId, String entry, String phone, String month, long micros, long most) { }

    /** The sends' costs, each as {@link Settle} says, in one step; a total that was never seeded takes none (its seed, read later from the ledger, holds it). */
    synchronized void settle(List<Settle> all) throws IOException {
        if (all.isEmpty()) return;
        inStep(() -> {
            for (Settle s : all) {
                if (s.holdId() != null) try (PreparedStatement p = c.prepareStatement("DELETE FROM holds WHERE id = ?")) { p.setString(1, s.holdId()); p.executeUpdate(); }
                for (String[] k : new String[][]{{ENTRY, s.entry()}, {PHONE, s.phone()}}) {
                    if (k[1] == null || k[1].isEmpty()) continue;
                    try (PreparedStatement p = c.prepareStatement("UPDATE totals SET micros = micros + ?, most = MAX(most, ?) WHERE month = ? AND kind = ? AND name = ?")) {
                        p.setLong(1, Math.max(0, s.micros())); p.setLong(2, Math.max(0, s.most())); p.setString(3, s.month()); p.setString(4, k[0]); p.setString(5, k[1]);
                        p.executeUpdate();
                    }
                }
            }
            return null;
        });
    }

    /** A hold given back with nothing spent: a send that never left the machine. */
    synchronized void release(String holdId) throws IOException {
        if (holdId == null) return;
        try (PreparedStatement p = c.prepareStatement("DELETE FROM holds WHERE id = ?")) { p.setString(1, holdId); p.executeUpdate(); }
        catch (SQLException e) { throw io(e); }
    }

    /** Every row the store keeps: its totals and its holds in flight (a test reads that settles leave it as it was). */
    synchronized long rows() throws IOException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT (SELECT COUNT(*) FROM totals) + (SELECT COUNT(*) FROM holds)")) { r.next(); return r.getLong(1); }
        catch (SQLException e) { throw io(e); }
    }

    /**
     * Frees the holds no send holds any more: one of a process of this machine that has ended (a terminal closed in the middle of a send,
     * a process killed, the machine started again) at once; one of a process that cannot be told from here (another machine's, another
     * container's) once its send's own time limit and a margin have passed. A hold of a process that runs here is never freed by its age.
     * The holds are the sends in flight: a few, whatever the library's age.
     */
    private void freeHolds() throws SQLException {
        long now = System.currentTimeMillis();
        List<String> holders;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT DISTINCT holder FROM holds")) {
            List<String> h = new ArrayList<>();
            while (r.next()) h.add(r.getString(1));
            holders = h;
        }
        for (String h : holders) {
            AccountStore.Holder state = AccountStore.holderState(h);
            if (state == AccountStore.Holder.ALIVE) continue;
            try (PreparedStatement p = c.prepareStatement(state == AccountStore.Holder.ENDED ? "DELETE FROM holds WHERE holder = ?" : "DELETE FROM holds WHERE holder = ? AND until + ? < ?")) {
                p.setString(1, h);
                if (state != AccountStore.Holder.ENDED) { p.setLong(2, AccountStore.UNTIL_MARGIN_MS); p.setLong(3, now); }
                p.executeUpdate();
            }
        }
    }

    private interface Work<T> { T run() throws SQLException; }

    /** One step, one transaction; it fails at once, rolled back, while another process writes the file. */
    private <T> T inStep(Work<T> w) throws IOException {
        try {
            c.setAutoCommit(false);
            T t = w.run();
            c.commit();
            return t;
        } catch (SQLException e) {
            try { c.rollback(); } catch (SQLException ignored) { }
            throw io(e);
        } finally { try { c.setAutoCommit(true); } catch (SQLException ignored) { } }
    }

    private static IOException io(SQLException e) { return new IOException("The caps' store could not be asked: " + e.getMessage(), e); }

    @Override public synchronized void close() { try { c.close(); } catch (SQLException ignored) { } }
}
