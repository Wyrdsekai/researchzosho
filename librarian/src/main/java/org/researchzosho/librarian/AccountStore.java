package org.researchzosho.librarian;

import org.researchzosho.drive.Gated;
import org.researchzosho.files.Keys;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.Callable;

/**
 * The account service's store (0.8.0): the accounts, how each signs in, the browsers signed in, the keys for programs, the libraries
 * and who may read or write each, the join links, and the key the service signs its statements with. On one machine it is a file
 * (SQLite, {@code accounts.db}); across machines the same tables in PostgreSQL, named by an address. One store, the same plain SQL
 * on both ({@link AccountSchema}). Secrets are kept as their hashes, as a library keeps its own: a session's secret, a key, a join code.
 */
public final class AccountStore implements AutoCloseable {

    public record Account(String id, String name, String login, String mail, String passwordHash, boolean admin, String state, long madeAt) {
        public boolean active() { return "active".equals(state); }
        public boolean hasPassword() { return passwordHash != null && !passwordHash.isEmpty(); }
    }
    public record Library(String id, String name, String title, String owner, String folder, String state, String address, long madeAt) {
        public boolean active() { return "active".equals(state); }
        /** Out of service: let go by its keeper or taken out by whoever runs the service, or released to be a library of a machine's own. One being moved or converted is not gone. */
        public boolean gone() { return "removed".equals(state) || "released".equals(state); }
    }
    public record Member(String library, String account, String level, String addedBy, long addedAt) { }
    /** A browser signed in: its account, the library it is in, how it signed in ({@code via}: password, provider, join; the provider's identity token), and when it last proved it is its person. */
    public record Session(String account, String library, String label, long madeAt, long expiresAt, String via, String idToken, long provenAt) {
        public Session(String account, String library, String label, long madeAt, long expiresAt) { this(account, library, label, madeAt, expiresAt, "", "", madeAt); }
    }
    public record Key(String id, String prefix, String account, String library, String level, String label, long madeAt, String usedDay) {
        public boolean reads() { return "read".equals(level); }
    }
    /** A key as made: the record kept, and the secret shown once. */
    public record Minted(Key key, String secret) { }
    public record Signing(String kid, PrivateKey key, String publicJwk) { }

    private final Connection c;
    private final boolean sqlite;
    /** The SQLite store's file (null for PostgreSQL): its log is cut through a connection of its own (deleteLibraryKey). */
    private final Path file;

    private AccountStore(Connection c, boolean sqlite, Path file) { this.c = c; this.sqlite = sqlite; this.file = file; this.finder = LibraryKeys.finder(this); Keys.finder(finder); }

    /** How an encrypted library's key is found in this store while it is open (LibraryKeys): through the master key, by the library's id. */
    private final Keys.Finder finder;

    /**
     * Opens the store and brings its tables up to this version: a file's path (made when it is not there), or a PostgreSQL address
     * ({@code postgresql://user:password@host:5432/database}, or the same as JDBC writes it).
     */
    public static AccountStore open(String where) throws IOException {
        String w = where == null ? "" : where.strip();
        try {
            if (onServer(w)) {
                Connection c = DriverManager.getConnection(jdbc(w));
                AccountSchema.apply(c);
                return new AccountStore(c, false, null);
            }
            Path file = Path.of(w).toAbsolutePath().normalize();   // the service's own store, beside its libraries
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Connection c = openFile(file);
            try { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException ignored) { }
            return new AccountStore(c, true, file);
        } catch (SQLException e) { throw new IOException("The account store at " + shown(w) + " could not be opened: " + e.getMessage(), e); }
    }

    /**
     * The file opened and its tables brought up to date. Another process doing the same at the same moment (the service starting while
     * a command runs) holds the file for an instant, and SQLite then refuses at once instead of waiting; so the opening is tried again
     * for up to twenty seconds. Writes begin by taking the file's write lock, and wait their turn for it.
     */
    private static Connection openFile(Path file) throws SQLException {
        Properties p = new Properties();
        p.setProperty("busy_timeout", "20000");
        p.setProperty("transaction_mode", "IMMEDIATE");
        long until = System.currentTimeMillis() + 20_000;
        while (true) {
            Connection c = null;
            try {
                c = DriverManager.getConnection("jdbc:sqlite:" + file, p);
                // a row deleted is overwritten with zeros where it lay (an encrypted library's wrapped key, at its removal, LibraryKeys)
                try (var s = c.createStatement()) { s.execute("PRAGMA journal_mode=WAL"); s.execute("PRAGMA secure_delete=ON"); }
                AccountSchema.apply(c);
                return c;
            } catch (SQLException e) {
                if (c != null) try { c.close(); } catch (SQLException ignored) { }
                String m = e.getMessage() == null ? "" : e.getMessage();
                if (!(m.contains("SQLITE_BUSY") || m.contains("locked")) || System.currentTimeMillis() > until) throw e;
                try { Thread.sleep(25 + (long) (Math.random() * 50)); } catch (InterruptedException i) { Thread.currentThread().interrupt(); throw e; }
            }
        }
    }

    /** Whether a store is kept by a database server (an address); otherwise it is a file on this machine. */
    static boolean onServer(String where) { return where.startsWith("postgresql://") || where.startsWith("postgres://") || where.startsWith("jdbc:postgresql:"); }

    /** {@code postgresql://user:pw@host/db} as JDBC takes it; a JDBC address as it is. */
    static String jdbc(String w) {
        if (w.startsWith("jdbc:")) return w;
        String rest = w.substring(w.indexOf("://") + 3), user = "", pw = "";
        int at = rest.lastIndexOf('@');
        if (at >= 0) { String cred = rest.substring(0, at); rest = rest.substring(at + 1); int colon = cred.indexOf(':'); user = colon < 0 ? cred : cred.substring(0, colon); pw = colon < 0 ? "" : cred.substring(colon + 1); }
        return "jdbc:postgresql://" + rest + (user.isEmpty() ? "" : (rest.contains("?") ? "&" : "?") + "user=" + user + (pw.isEmpty() ? "" : "&password=" + pw));
    }

    /** The address without what signs in to it, for a sentence. */
    static String shown(String w) { return w.replaceAll("//[^@/]*@", "//").replaceAll("([?&]password=)[^&]*", "$1…"); }

    public boolean sqlite() { return sqlite; }

    @Override public synchronized void close() { Keys.noFinder(finder); try { c.close(); } catch (SQLException ignored) { } }

    // ---- small things ----

    static String id(String prefix) { byte[] b = new byte[9]; new SecureRandom().nextBytes(b); return prefix + HexFormat.of().formatHex(b); }
    static String secret(int bytes) { byte[] b = new byte[bytes]; new SecureRandom().nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    static long now() { return System.currentTimeMillis(); }

    private interface Reader<T> { T read(ResultSet r) throws SQLException; }

    private synchronized <T> List<T> query(String sql, Reader<T> reader, Object... args) throws IOException {
        try (PreparedStatement p = c.prepareStatement(sql)) {
            bind(p, args);
            List<T> out = new ArrayList<>();
            try (ResultSet r = p.executeQuery()) { while (r.next()) out.add(reader.read(r)); }
            return out;
        } catch (SQLException e) { throw new IOException("The account store could not be read: " + e.getMessage(), e); }
    }

    private <T> T one(String sql, Reader<T> reader, Object... args) throws IOException { List<T> l = query(sql, reader, args); return l.isEmpty() ? null : l.get(0); }

    private synchronized int update(String sql, Object... args) throws IOException {
        try (PreparedStatement p = c.prepareStatement(sql)) { bind(p, args); return p.executeUpdate(); }
        catch (SQLException e) { throw new IOException("The account store could not be written: " + e.getMessage(), e); }
    }

    private static void bind(PreparedStatement p, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a instanceof Long l) p.setLong(i + 1, l); else if (a instanceof Integer n) p.setInt(i + 1, n); else if (a instanceof Boolean b) p.setInt(i + 1, b ? 1 : 0); else p.setString(i + 1, a == null ? "" : a.toString());
        }
    }

    // ---- accounts ----

    private static final String ACCOUNT = "SELECT id, name, login, mail, password_hash, admin, state, made_at FROM accounts";
    private static Account account(ResultSet r) throws SQLException { return new Account(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getInt(6) != 0, r.getString(7), r.getLong(8)); }

    /**
     * A new account by its name; the name a person signs in with is taken once, whatever its case and spacing. {@code mail} is an address
     * that was verified: the operator typed it, or an identity provider said it was verified. Nobody else's typing is ever an account's
     * mail, since a provider's sign-in finds an account by it.
     */
    public synchronized Account createAccount(String name, String mail, boolean admin) throws IOException { return createAccount(name, mail, admin, ""); }

    /**
     * The same, with a reference of a program's own ({@code ref}, "" for none; OperatorApi): one of a kind on the service, so of two
     * accounts made at once with the same reference the store keeps one and refuses the other before anything else is made for it.
     */
    public synchronized Account createAccount(String name, String mail, boolean admin, String ref) throws IOException {
        String r = ref == null ? "" : ref;
        if (accountByRef(r) != null) throw new RefTaken(r);
        String n = name == null ? "" : name.strip().replaceAll("\\s+", " ");
        if (n.isEmpty()) throw new IOException("An account needs the person's name.");
        if (n.length() > 120) throw new IOException("Keep the name under 120 characters.");
        if (accountByLogin(n) != null) throw new IOException("Someone signs in here as \"" + n + "\" already; choose another name.");
        String m = mail == null ? "" : mail.strip().toLowerCase(Locale.ROOT);
        if (!m.isEmpty() && accountByMail(m) != null) throw new IOException("An account with the mail address " + m + " is here already.");
        String id = id("a");
        try { update("INSERT INTO accounts (id, name, login, mail, password_hash, admin, state, made_at, mail_verified, ref) VALUES (?, ?, ?, ?, '', ?, 'active', ?, ?, ?)", id, n, Accounts.login(n), m, admin, now(), m.isEmpty() ? 0 : 1, r); }
        catch (IOException e) { if (accountByRef(r) != null) throw new RefTaken(r); throw e; }   // another process of the service made one with this ref a moment ago
        return account(id);
    }

    /** An account with this reference is there already: made by another request, never by the one that is told this. */
    public static final class RefTaken extends IOException {
        public RefTaken(String ref) { super("An account has the ref " + ref + " already."); }
    }

    /**
     * An account made a moment ago taken away again, because what it needed could not be made with it (its library): its row, its join
     * link, and a library row written for it. Nothing else refers to it yet.
     */
    public synchronized void discardAccount(String account) throws IOException {
        update("DELETE FROM invites WHERE account_id = ?", account);
        update("DELETE FROM libraries WHERE owner_account_id = ?", account);
        update("DELETE FROM accounts WHERE id = ?", account);
    }

    /** The reference a program gave an account when it made it (OperatorApi); "" when it has none. */
    public String accountRef(String account) throws IOException { String r = one("SELECT ref FROM accounts WHERE id = ?", x -> x.getString(1), account); return r == null ? "" : r; }

    /** The account a program made with this reference, while it is not removed; null when none. ({@code ref <> ''} lets the store use its index of refs.) */
    public Account accountByRef(String ref) throws IOException { return ref == null || ref.isEmpty() ? null : one(ACCOUNT + " WHERE ref = ? AND ref <> '' AND state <> 'removed'", AccountStore::account, ref); }

    /**
     * The accounts a program of the operator's sees (OperatorApi): those that do not run the service and are not the callers with no
     * account, in the order they were made, after the one made at {@code madeAt} with the id {@code id}; at most {@code limit}.
     */
    public List<Account> accountsAfter(long madeAt, String id, int limit) throws IOException {
        return query(ACCOUNT + " WHERE state <> 'removed' AND admin = 0 AND id NOT IN (SELECT account_id FROM guest) AND (made_at > ? OR (made_at = ? AND id > ?)) ORDER BY made_at, id LIMIT " + Math.max(1, limit),
                AccountStore::account, madeAt, madeAt, id == null ? "" : id);
    }

    public Account account(String id) throws IOException { return id == null || id.isBlank() ? null : one(ACCOUNT + " WHERE id = ?", AccountStore::account, id); }
    public Account accountByLogin(String name) throws IOException { String l = Accounts.login(name); return l.isEmpty() ? null : one(ACCOUNT + " WHERE login = ? AND state <> 'removed'", AccountStore::account, l); }
    public Account accountByMail(String mail) throws IOException { String m = mail == null ? "" : mail.strip().toLowerCase(Locale.ROOT); return m.isEmpty() ? null : one(ACCOUNT + " WHERE mail = ? AND state <> 'removed'", AccountStore::account, m); }
    /** The account whose mail is this address and was verified (by the operator, or by an identity provider); null when none. */
    public Account accountByVerifiedMail(String mail) throws IOException { String m = mail == null ? "" : mail.strip().toLowerCase(Locale.ROOT); return m.isEmpty() ? null : one(ACCOUNT + " WHERE mail = ? AND mail_verified = 1 AND state <> 'removed'", AccountStore::account, m); }
    /** The account's own mail address said verified: an identity provider said so at a sign-in into it. */
    public void mailVerified(String account) throws IOException { update("UPDATE accounts SET mail_verified = 1 WHERE id = ?", account); }
    public List<Account> accounts() throws IOException { return query(ACCOUNT + " WHERE state <> 'removed' ORDER BY made_at, id", AccountStore::account); }

    public void setPassword(String account, String hash) throws IOException { notTheGuest(account, null); update("UPDATE accounts SET password_hash = ? WHERE id = ?", hash, account); }

    /** The account closed: it signs in nowhere, its browsers are signed out, its keys and memberships are gone. Its own libraries stay on disk. */
    public synchronized void removeAccount(String account) throws IOException {
        update("UPDATE accounts SET state = 'removed', login = ?, mail = '', ref = '' WHERE id = ?", "removed:" + account, account);
        update("DELETE FROM sessions WHERE account_id = ?", account);
        update("DELETE FROM api_keys WHERE account_id = ?", account);
        appEndOf(account, null);
        update("DELETE FROM members WHERE account_id = ?", account);
        update("DELETE FROM identities WHERE account_id = ?", account);
        update("DELETE FROM invites WHERE made_by = ? AND library_id <> '' AND used_at = 0", account);   // its open invitations to its libraries
        update("UPDATE libraries SET state = 'closed' WHERE owner_account_id = ?", account);
        forgetGuest(account);
    }

    // ---- an account's states (0.8.0, stage 4): active, suspended, deleting (on its removal day), removed ----

    /** The account suspended (frozen, nothing deleted), or let back (active); false when it was neither active nor suspended. */
    public synchronized boolean setState(String account, String from, String to) throws IOException {
        return update("UPDATE accounts SET state = ?, remove_at = 0 WHERE id = ? AND state = ?", to, account, from) == 1;
    }

    /** The account to be removed on {@code at}: deleting, and frozen as a suspended one is until then. */
    public synchronized boolean deleting(String account, long at) throws IOException {
        return update("UPDATE accounts SET state = 'deleting', remove_at = ? WHERE id = ? AND state IN ('active', 'suspended', 'deleting')", at, account) == 1;
    }

    /** The day a deleting account is removed on; 0 for one that is not deleting. */
    public long removeAt(String account) throws IOException { Long v = one("SELECT remove_at FROM accounts WHERE id = ? AND state = 'deleting'", r -> r.getLong(1), account); return v == null ? 0 : v; }

    /** The deleting accounts whose day has come. */
    public List<Account> dueForRemoval(long now) throws IOException { return query(ACCOUNT + " WHERE state = 'deleting' AND remove_at <= ? ORDER BY remove_at, id", AccountStore::account, now); }

    /**
     * What a removed account leaves behind, and nothing more: its id, the day it was made, its uses (without the labels of the keys and
     * apps they were made with), its usage rows and its month's
     * totals (the operator's bills and the plug-in's records refer to them; they hold no name and no address). Its name, sign-in name,
     * mail, password, sessions, keys, own keys, join links, sign-ins through a provider, sign-in tries, caps and places in other
     * libraries go; its audit entries keep their act, day and id, and lose their address and their detail. The libraries it kept are
     * removed by the caller before this.
     */
    public synchronized void forgetAccount(String account) throws IOException {
        Account a = account(account);
        if (a != null && !a.login().startsWith("removed:")) {   // its name's tries, from every address (SEC 11 counts them by name and address)
            String key = "svc:" + a.login();
            update("DELETE FROM signin_tries WHERE try_key = ? OR substr(try_key, 1, " + (key.length() + 1) + ") = ?", key, key + "|");
        }
        update("UPDATE accounts SET state = 'removed', name = ?, login = ?, mail = '', password_hash = '', admin = 0, remove_at = 0, ref = '' WHERE id = ?", DELETED_NAME, "removed:" + account, account);   // its ref is free again
        update("DELETE FROM sessions WHERE account_id = ?", account);
        update("DELETE FROM api_keys WHERE account_id = ?", account);
        appEndOf(account, null);
        update("DELETE FROM members WHERE account_id = ?", account);
        update("DELETE FROM identities WHERE account_id = ?", account);
        update("DELETE FROM invites WHERE account_id = ?", account);
        update("DELETE FROM invites WHERE made_by = ? AND library_id <> ''", account);   // the invitations it made, with the names it gave them
        update("DELETE FROM own_keys WHERE account_id = ?", account);
        update("DELETE FROM caps WHERE scope = ?", account);
        update("DELETE FROM limit_marks WHERE limit_key = ? OR limit_key = ?", "signup|acct|" + account, "changes|acct|" + account);   // the counts that held its limits (stage 4, step 2)
        update("UPDATE audit SET address = '', detail = '' WHERE subject = ? OR actor = ?", account, account);
        update("UPDATE uses SET by_label = '' WHERE account_id = ?", account);   // the labels of its keys and apps its uses were made with (2026-12-09)
        // its libraries, removed with it, keep their ids for what was counted under them, and nothing of its name (BILL 7)
        // and the ones it let go, released or was moving: every library it owned that is not in service (round F, the second review)
        update("UPDATE libraries SET name = 'removed-' || id, title = '', folder = '' WHERE owner_account_id = ? AND state <> 'active'", account);
        for (Outgoing o : query("SELECT seq, id, body, made_at, tries, next_at, last FROM outbox", r -> new Outgoing(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getInt(5), r.getLong(6), r.getString(7)))) {
            if (!o.body().contains("\"" + account + "\"")) continue;   // what waits for the plug-in keeps the id, not the name
            update("UPDATE outbox SET body = ? WHERE seq = ?", o.body().replaceAll("\"account_name\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"", "\"account_name\":\"" + DELETED_NAME + "\""), o.seq());
        }
        forgetGuest(account);
    }

    /** What a removed account is called wherever it is still named. */
    public static final String DELETED_NAME = "a deleted account";

    /** A library handed to another keeper, one of its people: they keep it from now on, and are no longer one of its members. */
    public synchronized void handOver(String library, String to) throws IOException {
        notTheGuest(to, library);
        update("UPDATE libraries SET owner_account_id = ? WHERE id = ?", to, library);
        update("DELETE FROM members WHERE library_id = ? AND account_id = ?", library, to);
    }

    // ---- the audit log (0.8.0, stage 4): one row an act, written once ----

    /** One act: when, who did it (an account's id, or "the command line", "the service"), how (session, key, cli, service), what, to whom, in which library, from where, and its detail. */
    public record Audit(String id, long at, String actor, String via, String act, String subject, String library, String address, String detail) { }

    /** An act written down. Nothing else writes to the log but {@link #forgetAccount} and the pruning of the oldest. */
    public void audit(String actor, String via, String act, String subject, String library, String address, String detail) throws IOException {
        update("INSERT INTO audit (id, at, actor, via, act, subject, library, address, detail) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", id("au"), now(),
                actor == null ? "" : actor, via == null ? "" : via, act, subject == null ? "" : subject, library == null ? "" : library, address == null ? "" : address, detail == null ? "" : detail);
    }

    /** The log since a moment, the newest first: all of it, or what an account did and what was done to it; at most {@code limit} rows. */
    public List<Audit> audits(String account, long since, int limit) throws IOException {
        String sql = "SELECT id, at, actor, via, act, subject, library, address, detail FROM audit WHERE at >= ?" + (account == null ? "" : " AND (subject = ? OR actor = ?)") + " ORDER BY at DESC, id DESC LIMIT " + Math.max(1, limit);
        return account == null ? query(sql, AccountStore::audit, since) : query(sql, AccountStore::audit, since, account, account);
    }

    /** The log filtered as the operator's page asks (stage 4): an account (subject or actor) or all, an act or all, from a moment until another, the newest first. */
    public List<Audit> audits(String account, String act, long since, long before, int limit) throws IOException {
        List<Object> args = new ArrayList<>(List.of(since, before));
        String sql = "SELECT id, at, actor, via, act, subject, library, address, detail FROM audit WHERE at >= ? AND at < ?";
        if (account != null && !account.isEmpty()) { sql += " AND (subject = ? OR actor = ?)"; args.add(account); args.add(account); }
        if (act != null && !act.isEmpty()) { sql += " AND act = ?"; args.add(act); }
        return query(sql + " ORDER BY at DESC, id DESC LIMIT " + Math.max(1, limit), AccountStore::audit, args.toArray());
    }

    /** The acts the log holds, each once. */
    public List<String> auditActs() throws IOException { return query("SELECT DISTINCT act FROM audit ORDER BY act", r -> r.getString(1)); }

    private static Audit audit(ResultSet r) throws SQLException { return new Audit(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9)); }

    /** The entries older than a moment removed; how many. */
    public int auditPrune(long before) throws IOException { return update("DELETE FROM audit WHERE at < ?", before); }

    /**
     * An act written down under an id of the caller's, once: false when an entry with that id is there already (another process of the
     * service wrote it). A limit reached is written so, once a minute an account.
     */
    public boolean auditOnce(String id, String actor, String via, String act, String subject, String library, String address, String detail) throws IOException {
        if (one("SELECT 1 FROM audit WHERE id = ?", r -> r.getInt(1), id) != null) return false;
        try {
            update("INSERT INTO audit (id, at, actor, via, act, subject, library, address, detail) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", id, now(),
                    actor == null ? "" : actor, via == null ? "" : via, act, subject == null ? "" : subject, library == null ? "" : library, address == null ? "" : address, detail == null ? "" : detail);
            return true;
        } catch (IOException e) {
            if (one("SELECT 1 FROM audit WHERE id = ?", r -> r.getInt(1), id) != null) return false;   // the other process's row went in first
            throw e;
        }
    }

    // ---- the rate limits (0.8.0, stage 4): the rare acts counted here, and the service's processes that share the others ----

    /** A rare act counted against a limit's key (a limit and an address or an account), now. */
    public void mark(String key) throws IOException { update("INSERT INTO limit_marks (limit_key, at) VALUES (?, ?)", key, now()); }

    /** When each act counted against a key since a moment was, the oldest first. */
    public List<Long> marks(String key, long since) throws IOException {
        return query("SELECT at FROM limit_marks WHERE limit_key = ? AND at >= ? ORDER BY at", r -> r.getLong(1), key, since);
    }

    /** The counts older than a moment removed; how many. */
    public int marksPrune(long before) throws IOException { return update("DELETE FROM limit_marks WHERE at < ?", before); }

    /** A process of the service says it is there, now. */
    public synchronized void processSeen(String id, long at) throws IOException {
        if (update("UPDATE service_processes SET seen_at = ? WHERE id = ?", at, id) == 0) {
            try { update("INSERT INTO service_processes (id, seen_at) VALUES (?, ?)", id, at); }
            catch (IOException another) { update("UPDATE service_processes SET seen_at = ? WHERE id = ?", at, id); }
        }
    }

    /** How many processes of the service said they were there since a moment; those silent for a day are forgotten. */
    public int processesSince(long since) throws IOException {
        update("DELETE FROM service_processes WHERE seen_at < ?", since - 86_400_000L);
        Integer n = one("SELECT COUNT(*) FROM service_processes WHERE seen_at >= ?", r -> r.getInt(1), since);
        return n == null ? 0 : n;
    }

    /** A process of the service stopped: it shares nothing from now on. */
    public void processGone(String id) throws IOException { update("DELETE FROM service_processes WHERE id = ?", id); }

    // ---- how an account signs in through a provider ----

    /** The provider an account signs in through, when one is bound to it; null when none. */
    public String identityIssuer(String account) throws IOException { return one("SELECT issuer FROM identities WHERE account_id = ? ORDER BY bound_at LIMIT 1", r -> r.getString(1), account); }

    public String boundAccount(String issuer, String subject) throws IOException { return one("SELECT account_id FROM identities WHERE issuer = ? AND subject = ?", r -> r.getString(1), issuer, subject); }

    public synchronized void bind(String issuer, String subject, String account, String mail) throws IOException {
        notTheGuest(account, null);
        if (boundAccount(issuer, subject) == null) update("INSERT INTO identities (issuer, subject, account_id, mail, bound_at) VALUES (?, ?, ?, ?, ?)", issuer, subject, account, mail, now());
    }

    // ---- the browsers signed in ----

    /** A new session: the secret the browser keeps in its cookie, shown once; the store keeps its hash. */
    public String newSession(String account, String library, String label, int days) throws IOException { return newSession(account, library, label, days, "", ""); }

    /** The same, saying how it signed in, with the provider's identity token when it came through one; a sign-in is proof it is its person, now. */
    public String newSession(String account, String library, String label, int days, String via, String idToken) throws IOException {
        notTheGuest(account, library);
        String secret = secret(32);
        long now = now();
        update("INSERT INTO sessions (hash, account_id, library_id, label, made_at, expires_at, via, id_token, proven_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Patrons.sha256(secret), account, library, label, now, now + days * 86_400_000L, via == null ? "" : via, idToken == null ? "" : idToken, now);
        return secret;
    }

    /** The session a cookie's secret is, while it stands; null otherwise. */
    public Session session(String secret) throws IOException {
        if (secret == null || secret.isBlank()) return null;
        Session s = one("SELECT account_id, library_id, label, made_at, expires_at, via, id_token, proven_at FROM sessions WHERE hash = ?",
                r -> new Session(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5), r.getString(6), r.getString(7), r.getLong(8)), Patrons.sha256(secret.strip()));
        return s == null || s.expiresAt() < now() ? null : s;
    }

    /** When this session last proved it is its person: its password typed again, or a new sign-in at its provider (SEC 7). */
    public void sessionProvenAt(String secret, long at) throws IOException { if (secret != null && !secret.isBlank()) update("UPDATE sessions SET proven_at = ? WHERE hash = ?", at, Patrons.sha256(secret.strip())); }
    public void sessionProven(String secret) throws IOException { sessionProvenAt(secret, now()); }

    /** The library this browser is in from now on. */
    public void sessionLibrary(String secret, String library) throws IOException { update("UPDATE sessions SET library_id = ? WHERE hash = ?", library, Patrons.sha256(secret.strip())); }
    public void endSession(String secret) throws IOException { if (secret != null && !secret.isBlank()) update("DELETE FROM sessions WHERE hash = ?", Patrons.sha256(secret.strip())); }
    public void endSessions(String account) throws IOException { update("DELETE FROM sessions WHERE account_id = ?", account); }
    /** Every session of the account but the one with this secret (null: every one). */
    public void endSessionsBut(String account, String secret) throws IOException {
        if (secret == null || secret.isBlank()) { endSessions(account); return; }
        update("DELETE FROM sessions WHERE account_id = ? AND hash <> ?", account, Patrons.sha256(secret.strip()));
    }
    public int sessions(String account) throws IOException { return one("SELECT COUNT(*) FROM sessions WHERE account_id = ? AND expires_at >= ?", r -> r.getInt(1), account, now()); }

    // ---- keys for programs ----

    private static final String KEY = "SELECT id, prefix, account_id, library_id, level, label, made_at, used_day FROM api_keys";
    private static Key key(ResultSet r) throws SQLException { return new Key(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getLong(7), r.getString(8)); }

    /** A new key of this account for one library, to read it or to read and write: the secret shown once, its hash kept. */
    public synchronized Minted mintKey(String account, String library, String level, String label) throws IOException {
        if (!"read".equals(level) && !"write".equals(level)) throw new IOException("A key reads or writes; say which.");
        notTheGuest(account, library);
        String l = label == null ? "" : label.strip().replaceAll("\\s+", " ");
        if (l.isEmpty()) l = "a program";
        if (l.length() > 80) throw new IOException("Keep the label under 80 characters.");
        if (keys(account).size() >= 50) throw new IOException("You have 50 keys already. Revoke one you no longer use first.");
        String secret = ApiKeys.PREFIX + secret(32), id = "K-" + id("").substring(0, 8);
        update("INSERT INTO api_keys (id, hash, prefix, account_id, library_id, level, label, made_at, used_day) VALUES (?, ?, ?, ?, ?, ?, ?, ?, '')", id, Patrons.sha256(secret), secret.substring(0, ApiKeys.PREFIX.length() + 8), account, library, level, l, now());
        return new Minted(one(KEY + " WHERE id = ?", AccountStore::key, id), secret);
    }

    /** The key a bearer token is, or null; the day it was last used is written once a day. */
    public Key resolveKey(String secret) throws IOException {
        if (secret == null || !secret.startsWith(ApiKeys.PREFIX)) return null;
        Key k = one(KEY + " WHERE hash = ?", AccountStore::key, Patrons.sha256(secret.strip()));
        String today = LocalDate.now().toString();
        if (k != null && !today.equals(k.usedDay())) update("UPDATE api_keys SET used_day = ? WHERE id = ?", today, k.id());
        return k;
    }

    public List<Key> keys(String account) throws IOException { return query(KEY + " WHERE account_id = ? ORDER BY made_at DESC, id", AccountStore::key, account); }

    // ---- the operator's keys (2026-12-09): a program's, to make and run accounts (OperatorApi); none opens a library ----

    /** An operator key as it is kept: its id, the first letters of its secret, its label, when it was made and the day it was last used. */
    public record OperatorKey(String id, String prefix, String label, long madeAt, String usedDay) { }
    /** An operator key as made: the record kept, and the secret shown once. */
    public record OperatorMinted(OperatorKey key, String secret) { }

    private static final String OPERATOR_KEY = "SELECT id, prefix, label, made_at, used_day FROM operator_keys";
    private static OperatorKey operatorKey(ResultSet r) throws SQLException { return new OperatorKey(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5)); }

    /** What the audit log already calls someone else; an operator key is never labelled so. */
    static final List<String> NOT_A_LABEL = List.of("the command line", "the service");

    /**
     * A new operator key, labelled with what it is for: the secret shown once, its hash kept. The label is one of a kind, since the audit
     * log names whoever used the key by it.
     */
    public synchronized OperatorMinted mintOperatorKey(String label) throws IOException {
        String l = label == null ? "" : label.strip().replaceAll("\\s+", " ");
        if (l.isEmpty()) throw new IOException("Say what the key is for: it names the program in the audit log.");
        if (l.length() > 80) throw new IOException("Keep the label under 80 characters.");
        if (NOT_A_LABEL.contains(l.toLowerCase(Locale.ROOT))) throw new IOException("The audit log calls something else \"" + l + "\"; choose another label.");
        if (one(OPERATOR_KEY + " WHERE label = ?", AccountStore::operatorKey, l) != null) throw new IOException("An operator key is labelled \"" + l + "\" already; choose another label, so the audit log tells the two apart.");
        String secret = OperatorApi.PREFIX + secret(32), id = "O-" + id("").substring(0, 8);
        update("INSERT INTO operator_keys (id, hash, prefix, label, made_at, used_day) VALUES (?, ?, ?, ?, ?, '')", id, Patrons.sha256(secret), secret.substring(0, OperatorApi.PREFIX.length() + 8), l, now());
        return new OperatorMinted(one(OPERATOR_KEY + " WHERE id = ?", AccountStore::operatorKey, id), secret);
    }

    /** The operator key a bearer token is, or null; the day it was last used is written once a day. */
    public OperatorKey resolveOperatorKey(String secret) throws IOException {
        if (secret == null || !secret.startsWith(OperatorApi.PREFIX)) return null;
        OperatorKey k = one(OPERATOR_KEY + " WHERE hash = ?", AccountStore::operatorKey, Patrons.sha256(secret.strip()));
        String today = LocalDate.now().toString();
        if (k != null && !today.equals(k.usedDay())) update("UPDATE operator_keys SET used_day = ? WHERE id = ?", today, k.id());
        return k;
    }

    public List<OperatorKey> operatorKeys() throws IOException { return query(OPERATOR_KEY + " ORDER BY made_at, id", AccountStore::operatorKey); }

    /** An operator key revoked, by its id or the first letters of its secret: the key it was; null when there is no such key. */
    public synchronized OperatorKey revokeOperatorKey(String idOrPrefix) throws IOException {
        String want = idOrPrefix == null ? "" : idOrPrefix.strip();
        for (OperatorKey k : operatorKeys()) {
            if (k.id().equals(want) || k.prefix().equals(want) || (want.startsWith(OperatorApi.PREFIX) && want.startsWith(k.prefix()))) return update("DELETE FROM operator_keys WHERE id = ?", k.id()) > 0 ? k : null;
        }
        return null;
    }

    /** Revokes a key of this account by its id or its prefix; false when the account has no such key. */
    /**
     * Whether a statement (by its hash) is used here for the first time; it is written down until {@code until}, after which it has run out
     * anyway. A change a library asks the service to make for its person is made once for each statement the person's request brought
     * (round F, the second review: a library could reuse a visitor's statement for 70 seconds).
     */
    public boolean once(String hash, long until) throws IOException {
        try {
            return inTransaction(() -> {
                update("DELETE FROM spent_statements WHERE until < ?", now());
                if (one("SELECT 1 FROM spent_statements WHERE hash = ?", r -> r.getInt(1), hash) != null) return false;
                update("INSERT INTO spent_statements (hash, until) VALUES (?, ?)", hash, until);
                return true;
            });
        } catch (IOException another) { return false; }   // another process wrote it a moment before: used
    }

    /**
     * One more use started under a statement (by its hash), while fewer than {@code most} were: written down until {@code until}. A library
     * starts each use with its request's statement, and one request starts at most so many (round F: a library could reuse a visitor's
     * statement to open uses charged to them).
     */
    public boolean oneMoreUse(String hash, int most, long until) throws IOException {
        try {
            return inTransaction(() -> {
                update("DELETE FROM spent_statements WHERE until < ?", now());
                Long n = one("SELECT COUNT(*) FROM spent_statements WHERE hash LIKE ?", r -> r.getLong(1), "uses:" + hash + ":%");
                long had = n == null ? 0 : n;
                if (had >= most) return false;
                update("INSERT INTO spent_statements (hash, until) VALUES (?, ?)", "uses:" + hash + ":" + (had + 1), until);
                return true;
            });
        } catch (IOException another) { return false; }
    }

    public boolean revokeKey(String account, String idOrPrefix) throws IOException {
        String want = idOrPrefix == null ? "" : idOrPrefix.strip();
        for (Key k : keys(account)) if (k.id().equals(want) || k.prefix().equals(want) || (want.startsWith(ApiKeys.PREFIX) && want.startsWith(k.prefix()))) return update("DELETE FROM api_keys WHERE id = ?", k.id()) > 0;
        return false;
    }

    // ---- the libraries, and who may read or write each ----

    private static final String LIBRARY = "SELECT id, name, title, owner_account_id, folder, state, address, made_at FROM libraries";
    private static Library library(ResultSet r) throws SQLException { return new Library(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getLong(8)); }

    /** A library written down: its own id, the short name it is filed under, its title, the account that keeps it, and its folder. */
    public void addLibrary(String id, String name, String title, String owner, String folder) throws IOException {
        if (!LibraryPlaces.idOk(id)) throw new IOException(LibraryPlaces.notAnId(id));   // paths are made from it: its copy, its sockets
        Guest g = guestNow();
        if (g != null && g.account().equals(owner) && !g.library().isEmpty()) throw new IOException(GUEST_ONE_LIBRARY);   // the callers with no account keep one library
        update("INSERT INTO libraries (id, name, title, owner_account_id, folder, state, address, made_at) VALUES (?, ?, ?, ?, ?, 'active', '', ?)", id, name, title, owner, folder, now());
    }

    public Library library(String id) throws IOException { return id == null || id.isBlank() ? null : one(LIBRARY + " WHERE id = ?", AccountStore::library, id); }

    /** When a library was taken out of service (removed or let go); 0 while it is in service, or when there is no such library. */
    public long libraryRemovedAt(String id) throws IOException { Long t = one("SELECT removed_at FROM libraries WHERE id = ?", r -> r.getLong(1), id); return t == null ? 0L : t; }
    public Library libraryByName(String name) throws IOException { return name == null || name.isBlank() ? null : one(LIBRARY + " WHERE name = ?", AccountStore::library, name.strip().toLowerCase(Locale.ROOT)); }
    public List<Library> libraries() throws IOException { return query(LIBRARY + " ORDER BY made_at, id", AccountStore::library); }
    /** Every library the account owns, in any state: active, let go, released, moving, removed. */
    public List<Library> librariesOwnedBy(String account) throws IOException { return query(LIBRARY + " WHERE owner_account_id = ? ORDER BY made_at, id", AccountStore::library, account); }
    public List<Library> librariesKeptBy(String account) throws IOException { return query(LIBRARY + " WHERE owner_account_id = ? AND state IN ('active', 'converting') ORDER BY made_at, id", AccountStore::library, account); }
    public void libraryAddress(String id, String address) throws IOException { update("UPDATE libraries SET address = ? WHERE id = ?", address, id); }

    // ---- placement (0.8.0): who holds a library, and until when ----

    /**
     * Where a library is: the node that holds it, the count of its starts (its epoch), until when the node holds it, the address it
     * answers at, when work of its own is next due (0: nothing), and the day of its last night. It is awake while {@code leaseUntil}
     * is ahead of the store's clock.
     */
    public record Placement(String id, String node, long epoch, long leaseUntil, String address, long dueAt, String nightDay, long copiedAt) { }

    private static final String PLACEMENT = "SELECT id, node, epoch, lease_until, address, due_at, night_day, copied_at FROM libraries";
    private static Placement placement(ResultSet r) throws SQLException { return new Placement(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getString(5), r.getLong(6), r.getString(7), r.getLong(8)); }

    public Placement placement(String id) throws IOException { return one(PLACEMENT + " WHERE id = ?", AccountStore::placement, id); }
    /** Every library that may run, in the order they were made. */
    public List<Placement> placements() throws IOException { return query(PLACEMENT + " WHERE state = 'active' ORDER BY made_at, id", AccountStore::placement); }

    /**
     * The store's own clock, in milliseconds: the one clock leases are read by, so machines whose clocks differ agree on who holds
     * what. A file on this machine has this machine's clock; a database server has its own.
     */
    public long clock() throws IOException {
        if (sqlite) return System.currentTimeMillis();
        Long t = one("SELECT CAST(EXTRACT(EPOCH FROM clock_timestamp()) * 1000 AS BIGINT)", r -> r.getLong(1));
        return t == null ? System.currentTimeMillis() : t;
    }

    /**
     * Takes a library's lease for a node: given when nobody holds it (the last lease ran out or was given back), or when this same
     * node holds it (it starts the library again). Each take is the library's next epoch, which is returned; -1 when another node
     * holds it. One statement decides: of two nodes taking together, one changes the row.
     */
    public synchronized long take(String id, String node, long leaseMs) throws IOException {
        long now = clock();
        int n = update("UPDATE libraries SET node = ?, epoch = epoch + 1, lease_until = ?, address = '' WHERE id = ? AND state = 'active' AND (lease_until < ? OR node = ?)", node, now + leaseMs, id, now, node);
        if (n != 1) return -1;
        Long e = one("SELECT epoch FROM libraries WHERE id = ? AND node = ?", r -> r.getLong(1), id, node);
        return e == null ? -1 : e;
    }

    /** The lease held on: true while the row still names this node and this epoch. False means it is somebody else's now, or the library was removed. */
    public boolean renew(String id, String node, long epoch, long leaseMs) throws IOException {
        return update("UPDATE libraries SET lease_until = ? WHERE id = ? AND node = ? AND epoch = ? AND state = 'active'", clock() + leaseMs, id, node, epoch) == 1;
    }

    /** The lease given back: the library is asleep, and whoever asks for it next takes it. */
    public void release(String id, String node, long epoch) throws IOException {
        update("UPDATE libraries SET lease_until = 0, address = '' WHERE id = ? AND node = ? AND epoch = ?", id, node, epoch);
    }

    // ---- places (0.8.0): where a library's folder is, its copy, what is set aside ----

    /** A library's state: {@code active} (served), {@code moving} (out of service while its folder is moved or brought back), {@code removed}, {@code released}. */
    public void libraryState(String id, String state) throws IOException {
        update("UPDATE libraries SET state = ?, removed_at = ? WHERE id = ?", state, state.equals("removed") || state.equals("released") ? now() : 0L, id);
    }

    /** The same, but never over a conversion under way: false when the library is being encrypted or opened (that finishes first, stage 4b). */
    public boolean libraryStateUnlessConverting(String id, String state) throws IOException {
        return update("UPDATE libraries SET state = ?, removed_at = ? WHERE id = ? AND state <> 'converting'", state, state.equals("removed") || state.equals("released") ? now() : 0L, id) == 1;
    }

    /** The folder a library is kept in, after a move. */
    public void libraryFolder(String id, String folder) throws IOException { update("UPDATE libraries SET folder = ? WHERE id = ?", folder, id); }

    /** The node whose disk holds the library's folder, as written down when it was made, brought or taken in there; "" when not known (a row from before). */
    public String libraryHome(String id) throws IOException { String v = one("SELECT home_node FROM libraries WHERE id = ?", r -> r.getString(1), id); return v == null ? "" : v; }
    public void libraryHome(String id, String node) throws IOException { update("UPDATE libraries SET home_node = ? WHERE id = ?", node == null ? "" : node, id); }

    /** The library's copy is whole as of {@code at}, made from its start {@code epoch}. */
    public void copied(String id, long at, long epoch) throws IOException { update("UPDATE libraries SET copied_at = ?, copied_epoch = ? WHERE id = ?", at, epoch, id); }

    /** A folder or a copy set aside, to be removed when {@code until} has passed. */
    public record Aside(String path, String library, String why, long until) { }

    public void aside(String path, String library, String why, long until) throws IOException {
        if (update("UPDATE asides SET library_id = ?, why = ?, until = ? WHERE path = ?", library, why, until, path) == 0)
            update("INSERT INTO asides (path, library_id, why, until) VALUES (?, ?, ?, ?)", path, library, why, until);
    }

    /** What was set aside and is due to go by {@code at}. */
    /** What was set aside on the node {@code node}'s disk ("" for a machine that runs none) and whose grace is over. */
    public List<Aside> asidesDue(long at, String node) throws IOException { return query("SELECT path, library_id, why, until FROM asides WHERE until <= ? AND node = ? ORDER BY until, path", r -> new Aside(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)), at, node == null ? "" : node); }

    /** A folder set aside, its grace ended now: the machine whose disk holds it removes it at its next sweep. */
    public void asideDueNow(String path) throws IOException { update("UPDATE asides SET until = ? WHERE path = ?", now(), path); }

    public List<Aside> asidesDue(long at) throws IOException { return query("SELECT path, library_id, why, until FROM asides WHERE until <= ? ORDER BY until, path", r -> new Aside(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)), at); }

    public List<Aside> asides(String library) throws IOException { return query("SELECT path, library_id, why, until FROM asides WHERE library_id = ? ORDER BY until, path", r -> new Aside(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)), library); }

    public void asideGone(String path) throws IOException { update("DELETE FROM asides WHERE path = ?", path); }

    /** The same, written down for the node whose disk holds it ("" for this machine's when it runs no node). */
    public void aside(String path, String library, String why, long until, String node) throws IOException {
        aside(path, library, why, until);
        update("UPDATE asides SET node = ? WHERE path = ?", node == null ? "" : node, path);
    }

    // ---- the service's settings for its nodes (0.8.0 review, BILL 10) ----

    /** The service's settings its nodes count and cap by, written whole: what is not in {@code values} goes. */
    public synchronized void serviceSettings(Map<String, String> values) throws IOException {
        inTransaction(() -> {
            update("DELETE FROM service_settings");
            for (Map.Entry<String, String> e : values.entrySet()) update("INSERT INTO service_settings (key, value) VALUES (?, ?)", e.getKey(), e.getValue());
            return true;
        });
    }

    public Map<String, String> serviceSettings() throws IOException {
        Map<String, String> m = new TreeMap<>();
        for (String[] kv : query("SELECT key, value FROM service_settings ORDER BY key", r -> new String[]{r.getString(1), r.getString(2)})) m.put(kv[0], kv[1]);
        return m;
    }

    // ---- the service's settings as its owner chose them (0.8.11, ServiceChoices) ----

    /** A setting of the whole service as the store keeps it: its value ("" when it was unset: the default holds), when and by whom it was last changed. */
    public record Choice(String key, String value, long changedAt, String changedBy) { }

    /** The number counted up with every change of the service's settings: a process reads them again only when it moved (0 before the first). */
    public long choicesVersion() throws IOException { Long n = one("SELECT n FROM service_choices_version WHERE one = 1", r -> r.getLong(1)); return n == null ? 0 : n; }

    /** Every setting of the service the store keeps, by its key. */
    public Map<String, Choice> choices() throws IOException {
        Map<String, Choice> m = new TreeMap<>();
        for (Choice ch : query("SELECT key, value, changed_at, changed_by FROM service_choices ORDER BY key", r -> new Choice(r.getString(1), r.getString(2), r.getLong(3), r.getString(4)))) m.put(ch.key(), ch);
        return m;
    }

    /**
     * One setting of the service written ("" unsets it), and the number counted up, in one step; the value it had before, null when the
     * store had none. The number is counted up first: in PostgreSQL that locks its row, so of two changes at once the second waits for
     * the first and reads its value as the one before (a file store takes its write lock at the start of the step anyway).
     */
    public synchronized String choose(String key, String value, String by) throws IOException {
        return inTransaction(() -> {
            counted();
            String before = one("SELECT value FROM service_choices WHERE key = ?", r -> r.getString(1), key);
            if (before == null) update("INSERT INTO service_choices (key, value, changed_at, changed_by) VALUES (?, ?, ?, ?)", key, value, now(), by);
            else update("UPDATE service_choices SET value = ?, changed_at = ?, changed_by = ? WHERE key = ?", value, now(), by, key);
            return before;
        });
    }

    /**
     * The settings a process of the service brings at its start, each written only when the store has no word for it yet, all in one step:
     * of two processes starting together, the first one's values stand and the second's go in only where the first had none (the number,
     * counted up first, holds the second back until the first is done, as in {@link #choose}). The keys written, in order.
     */
    public synchronized List<String> chooseWhereNone(Map<String, String> values, String by) throws IOException {
        if (values.isEmpty()) return List.of();
        return inTransaction(() -> {
            counted();
            List<String> written = new ArrayList<>();
            for (Map.Entry<String, String> e : values.entrySet()) {
                if (one("SELECT 1 FROM service_choices WHERE key = ?", r -> r.getInt(1), e.getKey()) != null) continue;
                update("INSERT INTO service_choices (key, value, changed_at, changed_by) VALUES (?, ?, ?, ?)", e.getKey(), e.getValue(), now(), by);
                written.add(e.getKey());
            }
            return written;
        });
    }

    /** The number counted up; its row is written by the first change (two first changes at once: one is refused, and its step is tried again). */
    private void counted() throws IOException {
        if (update("UPDATE service_choices_version SET n = n + 1 WHERE one = 1") == 0) update("INSERT INTO service_choices_version (one, n) VALUES (1, 1)");
    }

    /** What was set aside at this path; null when nothing is written down there. */
    public Aside asideAt(String path) throws IOException { return one("SELECT path, library_id, why, until FROM asides WHERE path = ?", r -> new Aside(r.getString(1), r.getString(2), r.getString(3), r.getLong(4)), path); }

    /** The node a folder set aside is on; "" when none is written down. */
    public String asideNode(String path) throws IOException { String v = one("SELECT node FROM asides WHERE path = ?", r -> r.getString(1), path); return v == null ? "" : v; }

    /** When work of the library's own is next due (0: nothing): a sleeping library is started then. */
    public void due(String id, long at) throws IOException { update("UPDATE libraries SET due_at = ? WHERE id = ? AND due_at <> ?", at, id, at); }

    /** The day (yyyy-mm-dd, the service's) the library's night was last started. */
    public void nightStarted(String id, String day) throws IOException { update("UPDATE libraries SET night_day = ? WHERE id = ?", day, id); }

    /** A node says it is there: its address, the folder its libraries are under, and its version, at the store's clock. */
    public synchronized void nodeSeen(String id, String address, String root, String version) throws IOException {
        long now = clock();
        if (update("UPDATE nodes SET address = ?, root = ?, version = ?, seen_at = ? WHERE id = ?", address, root, version, now, id) == 0) {
            try { update("INSERT INTO nodes (id, address, root, version, seen_at) VALUES (?, ?, ?, ?, ?)", id, address, root, version, now); }
            catch (IOException another) { update("UPDATE nodes SET address = ?, root = ?, version = ?, seen_at = ? WHERE id = ?", address, root, version, now, id); }
        }
    }

    // ---- what every process of the service reads: sign-ins begun, failed tries ----

    /** A sign-in through the provider begun: what its end needs, kept until it ends or ten minutes pass. */
    public void pendingPut(String state, String value) throws IOException {
        update("DELETE FROM pending_signins WHERE made_at < ?", now() - 10 * 60_000L);
        update("INSERT INTO pending_signins (state, value, made_at) VALUES (?, ?, ?)", state, value, now());
    }

    /** The sign-in begun with {@code state}, taken: by one process only, once. Null when there is none (or another took it). */
    public synchronized String pendingTake(String state) throws IOException {
        String v = one("SELECT value FROM pending_signins WHERE state = ? AND made_at >= ?", r -> r.getString(1), state, now() - 10 * 60_000L);
        if (v == null) return null;
        return update("DELETE FROM pending_signins WHERE state = ?", state) == 1 ? v : null;
    }

    /** What is kept under {@code state} and not yet taken, within its ten minutes; null when nothing is (0.8.12: a change prepared in the chat, looked at). */
    public String pendingPeek(String state) throws IOException {
        return one("SELECT value FROM pending_signins WHERE state = ? AND made_at >= ?", r -> r.getString(1), state, now() - 10 * 60_000L);
    }

    public void tried(String key) throws IOException { update("INSERT INTO signin_tries (try_key, at) VALUES (?, ?)", key, now()); }
    public int tries(String key, long since) throws IOException {
        update("DELETE FROM signin_tries WHERE at < ?", since);
        Integer n = one("SELECT COUNT(*) FROM signin_tries WHERE try_key = ? AND at >= ?", r -> r.getInt(1), key, since);
        return n == null ? 0 : n;
    }
    public void triesCleared(String key) throws IOException { update("DELETE FROM signin_tries WHERE try_key = ?", key); }

    /** Who holds a duty now, and until when by the store's clock; null when nobody ever took it. */
    public record Duty(String name, String holder, long until) { }
    public Duty duty(String name) throws IOException { return one("SELECT name, holder, until FROM duties WHERE name = ?", r -> new Duty(r.getString(1), r.getString(2), r.getLong(3)), name); }

    /** A node as it last wrote itself down: where its own calls are answered, the folder its libraries are under, its version, when. */
    public record NodeRow(String id, String address, String root, String version, long seenAt) { }

    public List<NodeRow> nodes() throws IOException { return query("SELECT id, address, root, version, seen_at FROM nodes ORDER BY id", r -> new NodeRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5))); }

    /**
     * A duty one process of several holds at a time (the scheduler): true when this holder has it for the next {@code ms}, because it
     * had it already, nobody had it, or the last holder's time ran out.
     */
    public synchronized boolean duty(String name, String holder, long ms) throws IOException {
        long now = clock();
        if (update("UPDATE duties SET holder = ?, until = ? WHERE name = ? AND (holder = ? OR until < ?)", holder, now + ms, name, holder, now) == 1) return true;
        if (one("SELECT holder FROM duties WHERE name = ?", r -> r.getString(1), name) != null) return false;
        try { return update("INSERT INTO duties (name, holder, until) VALUES (?, ?, ?)", name, holder, now + ms) == 1; }
        catch (IOException another) { return false; }   // two took it together and the other one's row is in
    }

    /** A duty let go by its holder at once, so another may take it now; a duty another holds is left as it is. */
    public synchronized void dutyGone(String name, String holder) throws IOException { update("DELETE FROM duties WHERE name = ? AND holder = ?", name, holder); }

    /** A library row written a moment ago taken away again, because what had to follow it could not be written (AccountService.newLibrary). */
    public synchronized void discardLibrary(String id) throws IOException { update("DELETE FROM libraries WHERE id = ?", id); }

    // ---- encrypted libraries' keys (stage 3): wrapped under the service's master key, which is not in the store (LibraryKeys) ----

    /**
     * An encrypted library's key as the store keeps it: wrapped (the 108 bytes of MasterKey's record), never the key. Not a record: it is
     * never shown, and nothing names its bytes but {@link #wrapped}.
     */
    public static final class WrappedKey {
        private final String library, master; private final byte[] wrapped; private final long madeAt;
        WrappedKey(String library, byte[] wrapped, String master, long madeAt) { this.library = library; this.wrapped = wrapped; this.master = master; this.madeAt = madeAt; }
        public String library() { return library; }
        public byte[] wrapped() { return wrapped.clone(); }
        public String master() { return master; }
        public long madeAt() { return madeAt; }
        @Override public String toString() { return "the wrapped key of " + library + " (master key " + master + ")"; }
    }

    private static WrappedKey wrappedKey(ResultSet r) throws SQLException {
        byte[] w;
        try { w = Base64.getDecoder().decode(r.getString(2)); } catch (IllegalArgumentException notOne) { w = new byte[0]; }
        return new WrappedKey(r.getString(1), w, r.getString(3), r.getLong(4));
    }

    /** The library's wrapped key; null when the library is not encrypted (it never was, or it was opened again: {@link #libraryKeyKept}). */
    public WrappedKey libraryKey(String library) throws IOException {
        return library == null || library.isBlank() ? null : one("SELECT library_id, wrapped, master_id, made_at FROM library_keys WHERE library_id = ? AND opened_at = 0", AccountStore::wrappedKey, library);
    }

    /**
     * The library's wrapped key, also when the library was opened again in place (stage 4b): kept for the copies and backups made while it
     * was encrypted, and used again when it is encrypted again. Null when it never had one.
     */
    public WrappedKey libraryKeyKept(String library) throws IOException {
        return library == null || library.isBlank() ? null : one("SELECT library_id, wrapped, master_id, made_at FROM library_keys WHERE library_id = ?", AccountStore::wrappedKey, library);
    }

    /** The library's key marked as that of a library opened again ({@code at} > 0), or of one encrypted again (0). */
    public void libraryKeyOpened(String library, long at) throws IOException { update("UPDATE library_keys SET opened_at = ? WHERE library_id = ?", at, library); }

    // ---- a library encrypted or opened again in place (step 23, stage 4b) ----

    /** The keeper's own choice for a library's encryption: "" (none), "on" or "off". */
    public String encryptionChoice(String library) throws IOException { String v = one("SELECT encryption_choice FROM libraries WHERE id = ?", r -> r.getString(1), library); return v == null ? "" : v; }
    public void encryptionChoice(String library, String choice) throws IOException { update("UPDATE libraries SET encryption_choice = ? WHERE id = ?", choice == null ? "" : choice, library); }

    /** A conversion under way: which way ("encrypt", "open"), on which node, how far it has come, since when, and why it stopped ("" when it did not). */
    public record Conversion(String library, String direction, String node, long filesDone, long files, long bytesDone, long bytes, long beganAt, long updatedAt, String stopped) { }

    private static final String CONVERSION = "SELECT library_id, direction, node, files_done, files, bytes_done, bytes, began_at, updated_at, stopped FROM conversions";
    private static Conversion conversion(ResultSet r) throws SQLException { return new Conversion(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7), r.getLong(8), r.getLong(9), r.getString(10)); }

    public Conversion conversion(String library) throws IOException { return one(CONVERSION + " WHERE library_id = ?", AccountStore::conversion, library); }
    public List<Conversion> conversions() throws IOException { return query(CONVERSION + " ORDER BY began_at, library_id", AccountStore::conversion); }

    /**
     * A conversion begun by {@code node}: the library taken out of service as {@code converting} (start, renew and take refuse it), only
     * when it is active and asleep (nobody holds its lease), or already converting on this node (a conversion that stopped, gone on with);
     * its row written. False when the library is awake, held, or not there.
     */
    public synchronized boolean conversionBegin(String library, String direction, String node) throws IOException {
        long now = clock();
        return inTransaction(() -> {
            int n = update("UPDATE libraries SET state = 'converting' WHERE id = ? AND (state = 'active' AND lease_until < ? OR state = 'converting')", library, now);
            if (n != 1) return false;
            Conversion c = conversion(library);
            if (c == null) update("INSERT INTO conversions (library_id, direction, node, files_done, files, bytes_done, bytes, began_at, updated_at, stopped) VALUES (?, ?, ?, 0, 0, 0, 0, ?, ?, '')", library, direction, node, now(), now());
            else update("UPDATE conversions SET direction = ?, node = ?, stopped = '', updated_at = ? WHERE library_id = ?", direction, node, now(), library);
            return true;
        });
    }

    /** How far a conversion has come. */
    public void conversionProgress(String library, long filesDone, long files, long bytesDone, long bytes) throws IOException {
        update("UPDATE conversions SET files_done = ?, files = ?, bytes_done = ?, bytes = ?, updated_at = ? WHERE library_id = ?", filesDone, files, bytesDone, bytes, now(), library);
    }

    /** A conversion that stopped before it changed anything ({@code why}, a sentence): the library served again as it was, the row kept to say why. */
    public void conversionStopped(String library, String why) throws IOException {
        inTransaction(() -> {
            update("UPDATE conversions SET stopped = ?, updated_at = ? WHERE library_id = ?", why, now(), library);
            update("UPDATE libraries SET state = 'active' WHERE id = ? AND state = 'converting'", library);
            return null;
        });
    }

    /** A conversion finished: the library served again, its row gone. */
    public void conversionEnd(String library) throws IOException {
        inTransaction(() -> {
            update("DELETE FROM conversions WHERE library_id = ?", library);
            update("UPDATE libraries SET state = 'active' WHERE id = ? AND state = 'converting'", library);
            return null;
        });
    }

    /**
     * A conversion that stopped before it began, its row forgotten (the keeper or the operator changed something: the next look tries again).
     * Not one that began: its library is out of service as converting, and its row is what goes on with it.
     */
    public void conversionForget(String library) throws IOException {
        update("DELETE FROM conversions WHERE library_id = ? AND stopped <> '' AND library_id NOT IN (SELECT id FROM libraries WHERE state = 'converting')", library);
    }

    /**
     * A conversion that began and stopped ({@code why}, a sentence that names entries by their paths on the disk only): the library stays out
     * of service as converting and its node goes on with it at its next look; the row says why until then.
     */
    public void conversionHeldUp(String library, String why) throws IOException { update("UPDATE conversions SET stopped = ?, updated_at = ? WHERE library_id = ?", why, now(), library); }

    /** Every wrapped key, for a new master key's wrapping of them all. */
    public List<WrappedKey> libraryKeys() throws IOException { return query("SELECT library_id, wrapped, master_id, made_at FROM library_keys ORDER BY library_id", AccountStore::wrappedKey); }

    /**
     * A library's wrapped key written down, when it has none: true. False when it has one already (another process made it a moment ago),
     * which is then the library's key, never replaced by this one.
     */
    public synchronized boolean addLibraryKey(String library, byte[] wrapped, String master) throws IOException {
        if (libraryKey(library) != null) return false;
        try {
            return inTransaction(() -> {
                // written only under the master key SEEN as the service's current one in this transaction, which nothing changes before its
                // commit: SQLite takes the store's write lock at the transaction's start; on PostgreSQL the table's SHARE lock waits for a
                // switch in progress (its UPDATE holds ROW EXCLUSIVE until it commits) and holds off the next until this commits, and the
                // SELECT after it reads the roles as they are then. No current key seen: refused, the maker writes the first one and asks again
                masterLock("SHARE");
                String current = one("SELECT master_id FROM master_keys WHERE role = 'current'", r -> r.getString(1));
                if (current == null || !current.equals(master)) throw new MasterNotCurrent(current);
                if (libraryKey(library) != null) return false;
                update("INSERT INTO library_keys (library_id, wrapped, master_id, made_at) VALUES (?, ?, ?, ?)", library, Base64.getEncoder().encodeToString(wrapped), master, now());
                return true;
            });
        }
        catch (MasterNotCurrent another) { throw another; }
        catch (IOException e) { if (libraryKey(library) != null) return false; throw e; }
    }

    /** A key wrapped under a master key that is not the service's current one (a rotation switched meanwhile): wrapped again under {@link #current}. */
    public static final class MasterNotCurrent extends IOException {
        public final String current;
        MasterNotCurrent(String current) { super(current == null ? "The service has no current master key written down yet." : "The service's master key is " + current + " now."); this.current = current; }
    }

    /**
     * On PostgreSQL, the table of master keys locked for the rest of this transaction in {@code mode}: SHARE for a key's writing (many at
     * once), SHARE ROW EXCLUSIVE for a change of the master keys' roles (one at a time, and none while a key is being written). SQLite: one
     * writer at a time already.
     */
    private void masterLock(String mode) throws IOException { if (!sqlite) update("LOCK TABLE master_keys IN " + mode + " MODE"); }

    // ---- the service's master keys by their ids (step 22): which one new keys are wrapped under, and the one a rotation brings in ----

    /** A master key the service knows, by its id: {@code current} (new keys are wrapped under it), {@code next} (a rotation brings it in), {@code old}. */
    public record MasterRow(String id, String role, long at) { }

    public List<MasterRow> masterKeys() throws IOException { return query("SELECT master_id, role, at FROM master_keys ORDER BY at, master_id", r -> new MasterRow(r.getString(1), r.getString(2), r.getLong(3))); }

    /** The id of the master key with this role; null when there is none. */
    public String master(String role) throws IOException { return one("SELECT master_id FROM master_keys WHERE role = ? ORDER BY at LIMIT 1", r -> r.getString(1), role); }

    /** {@code id} written down as the current master key when the service has none yet. The current one's id, this one or the one before it. */
    public synchronized String masterFirst(String id) throws IOException {
        return inTransaction(() -> {
            masterLock("SHARE ROW EXCLUSIVE");
            String now = one("SELECT master_id FROM master_keys WHERE role = 'current'", r -> r.getString(1));
            if (now != null) return now;
            update("INSERT INTO master_keys (master_id, role, at) VALUES (?, 'current', ?)", id, now());
            return id;
        });
    }

    /**
     * {@code id} written down as the service's current master key in place of one no library's key is kept under (made again when its file
     * was lost before it kept anything); refused when a library's key is kept under the one there.
     */
    public synchronized void masterNew(String id) throws IOException {
        inTransaction(() -> {
            masterLock("SHARE ROW EXCLUSIVE");
            if (one("SELECT COUNT(*) FROM library_keys", x -> x.getInt(1)) > 0) throw new IOException("Libraries' keys are kept under the service's master key.");
            for (MasterRow r : masterKeys()) {
                Integer under = one("SELECT COUNT(*) FROM library_keys WHERE master_id = ?", x -> x.getInt(1), r.id());
                if (under != null && under > 0) throw new IOException("Libraries' keys are kept under the master key " + r.id() + ".");
            }
            update("DELETE FROM master_keys");
            update("INSERT INTO master_keys (master_id, role, at) VALUES (?, 'current', ?)", id, now());
            return null;
        });
    }

    /** {@code id} written down as the master key a rotation brings in, when there is none. The next one's id, this one or the one before it. */
    public synchronized String masterNext(String id) throws IOException {
        return inTransaction(() -> {
            masterLock("SHARE ROW EXCLUSIVE");
            String now = one("SELECT master_id FROM master_keys WHERE role = 'next'", r -> r.getString(1));
            if (now != null) return now;
            update("INSERT INTO master_keys (master_id, role, at) VALUES (?, 'next', ?)", id, now());
            return id;
        });
    }

    /** A rotation's switch, in one transaction: {@code from} old and {@code to} current. Whether it was made here (false: done before). */
    public synchronized boolean masterSwitch(String from, String to) throws IOException {
        return inTransaction(() -> {
            masterLock("SHARE ROW EXCLUSIVE");   // waits for every key being written, and holds off the next until the switch commits
            if (update("UPDATE master_keys SET role = 'old', at = ? WHERE master_id = ? AND role = 'current'", now(), from) != 1) return false;
            if (update("UPDATE master_keys SET role = 'current', at = ? WHERE master_id = ? AND role = 'next'", now(), to) != 1) throw new IOException("The master key " + to + " is not the one the rotation brings in.");
            return true;
        });
    }

    /** An old master key no library's key is kept under any more, forgotten (the store names it nowhere). Whether it was. */
    public synchronized boolean masterGone(String id) throws IOException {
        return inTransaction(() -> {
            masterLock("SHARE ROW EXCLUSIVE");   // no key is written meanwhile: the count is the truth at the commit
            Integer under = one("SELECT COUNT(*) FROM library_keys WHERE master_id = ?", r -> r.getInt(1), id);
            if (under != null && under > 0) return false;
            return update("DELETE FROM master_keys WHERE master_id = ? AND role = 'old'", id) == 1;
        });
    }

    /**
     * A rotation's next master key whose file was lost before its switch, replaced by {@code id}: only while it is {@code next} and no
     * library's key is kept under it. Whether it was.
     */
    public synchronized boolean masterNextAgain(String lost, String id) throws IOException {
        return inTransaction(() -> {
            masterLock("SHARE ROW EXCLUSIVE");
            Integer under = one("SELECT COUNT(*) FROM library_keys WHERE master_id = ?", r -> r.getInt(1), lost);
            if (under != null && under > 0) return false;
            if (update("DELETE FROM master_keys WHERE master_id = ? AND role = 'next'", lost) != 1) return false;
            update("INSERT INTO master_keys (master_id, role, at) VALUES (?, 'next', ?)", id, now());
            return true;
        });
    }

    /** The libraries whose keys the store keeps, by id. */
    public List<String> keysByLibrary() throws IOException { return query("SELECT library_id FROM library_keys ORDER BY library_id", r -> r.getString(1)); }

    /** How many libraries' keys are kept under each master key, by its id. */
    public Map<String, Integer> keysByMaster() throws IOException {
        Map<String, Integer> out = new TreeMap<>();
        for (String[] r : query("SELECT master_id, COUNT(*) FROM library_keys GROUP BY master_id", r -> new String[]{r.getString(1), String.valueOf(r.getInt(2))})) out.put(r[0], Integer.parseInt(r[1]));
        return out;
    }

    /** The master keys a node reads on its machine (their ids, comma-separated), as it said with its last heartbeat. */
    public void nodeMasters(String id, String ids) throws IOException { update("UPDATE nodes SET master_ids = ? WHERE id = ? AND master_ids <> ?", ids, id, ids); }

    /** Every node's master keys as it last said them, by the node's id. */
    public Map<String, String> nodeMasters() throws IOException {
        Map<String, String> out = new TreeMap<>();
        for (String[] r : query("SELECT id, master_ids FROM nodes", r -> new String[]{r.getString(1), r.getString(2)})) out.put(r[0], r[1]);
        return out;
    }

    /** The library's key wrapped again under another master key: only where it is still wrapped under {@code fromMaster}. Whether it was. */
    public synchronized boolean rewrapLibraryKey(String library, String fromMaster, byte[] wrapped, String toMaster) throws IOException {
        return update("UPDATE library_keys SET wrapped = ?, master_id = ? WHERE library_id = ? AND master_id = ?", Base64.getEncoder().encodeToString(wrapped), toMaster, library, fromMaster) == 1;
    }

    /** What a key's deletion did: there was none; it was deleted; it was deleted and the store's log still holds its old bytes (owed). */
    public enum KeyDeleted { NONE, DONE, OWED }

    /**
     * The library's key deleted: what leaves its folder, its copies and every backup of them unreadable, as far as this store goes. In SQLite
     * the row's bytes are overwritten where it lay ({@code secure_delete}) and the write-ahead log is emptied into the store and cut to
     * nothing. That cut waits for every other reader of the store to let go of what it reads; when another program (an operator's sqlite3,
     * a backup) holds a read for longer than {@link #CUT_WAIT_MS}, the log keeps the key's old bytes, the deletion is written down as OWED,
     * and the next sweep cuts the log ({@link #cutOwed}). The file system may still hold old blocks. In PostgreSQL the row stays a dead row
     * until VACUUM, and in the write-ahead log and whatever archives and copies of the store are kept, out of the program's reach.
     */
    public synchronized KeyDeleted deleteLibraryKey(String library) throws IOException {
        if (update("DELETE FROM library_keys WHERE library_id = ?", library) != 1) return KeyDeleted.NONE;
        if (!sqlite || cut()) return KeyDeleted.DONE;
        update("INSERT INTO library_keys_owed (library_id, at) VALUES (?, ?) ON CONFLICT (library_id) DO NOTHING", library, now());
        return KeyDeleted.OWED;
    }

    /** The libraries whose key's deletion still owes the cut of the store's log. */
    public List<String> keysOwed() throws IOException { return query("SELECT library_id FROM library_keys_owed ORDER BY library_id", r -> r.getString(1)); }

    /** The cut owed by earlier deletions made now, when no other reader holds the log: the libraries still owed (none when it was made). */
    public synchronized List<String> cutOwed() throws IOException {
        List<String> owed = keysOwed();
        if (owed.isEmpty()) return owed;
        if (sqlite && !cut()) return owed;
        update("DELETE FROM library_keys_owed");
        return List.of();
    }

    /** How long the cut of the log waits for another reader of the store before it is owed. */
    static final long CUT_WAIT_MS = 2_000;

    /**
     * The SQLite store's write-ahead log emptied into the store and cut to nothing: whether it was (false: another program holds a read of
     * it). Through a connection of its own, which waits {@link #CUT_WAIT_MS} at most, so the store's own connection keeps its longer wait.
     */
    private boolean cut() throws IOException {
        Properties p = new Properties();
        p.setProperty("busy_timeout", String.valueOf(CUT_WAIT_MS));
        try (Connection k = DriverManager.getConnection("jdbc:sqlite:" + file, p); var st = k.createStatement(); ResultSet r = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            return r.next() && r.getInt(1) == 0;   // its first column: 1 when another reader kept it from finishing
        } catch (SQLException e) { throw new IOException("The account store could not be written: " + e.getMessage(), e); }
    }

    /** The libraries an account can open: the ones it keeps, then the ones it is a member of. */
    public List<Library> librariesOf(String account) throws IOException {
        List<Library> out = new ArrayList<>(librariesKeptBy(account));
        out.addAll(query(LIBRARY + " WHERE state IN ('active', 'converting') AND id IN (SELECT library_id FROM members WHERE account_id = ?) ORDER BY made_at, id", AccountStore::library, account));
        return out;
    }

    /** What an account may do in a library: keeper, write, read, or null when it may not open it. */
    public String level(Library lib, String account) throws IOException {
        if (lib == null || !lib.active() && !lib.state().equals("converting") || account == null) return null;   // being converted: still its keeper's and its members', and every request for it waits (AccountService)
        if (lib.owner().equals(account)) return Statement.KEEPER;
        return one("SELECT level FROM members WHERE library_id = ? AND account_id = ?", r -> r.getString(1), lib.id(), account);
    }

    public List<Member> members(String library) throws IOException {
        return query("SELECT library_id, account_id, level, added_by, added_at FROM members WHERE library_id = ? ORDER BY added_at, account_id", r -> new Member(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5)), library);
    }

    /** A member put in, or their level changed: read or write. */
    /** A member's level changed; false when they are not a member, who is let in only by taking an invitation (round F, S10). */
    public synchronized boolean changeMemberLevel(String library, String account, String level) throws IOException {
        if (!"read".equals(level) && !"write".equals(level)) throw new IOException("A member reads, or reads and writes; say which.");
        return update("UPDATE members SET level = ? WHERE library_id = ? AND account_id = ?", level, library, account) > 0;
    }

    public synchronized void setMember(String library, String account, String level, String by) throws IOException {
        if (!"read".equals(level) && !"write".equals(level)) throw new IOException("A member reads, or reads and writes; say which.");
        notTheGuest(account, library);
        if (update("UPDATE members SET level = ? WHERE library_id = ? AND account_id = ?", level, library, account) == 0)
            update("INSERT INTO members (library_id, account_id, level, added_by, added_at) VALUES (?, ?, ?, ?, ?)", library, account, level, by, now());
    }

    /** A member taken out, with the keys they had for this library; false when they were not a member. */
    public synchronized boolean removeMember(String library, String account) throws IOException {
        update("DELETE FROM api_keys WHERE library_id = ? AND account_id = ?", library, account);
        appEndOf(account, library);   // and the apps they connected to it (2026-12-05), as their keys
        update("UPDATE sessions SET library_id = '' WHERE library_id = ? AND account_id = ?", library, account);
        return update("DELETE FROM members WHERE library_id = ? AND account_id = ?", library, account) > 0;
    }

    // ---- join links ----

    /** A join link's code for an account, good once and for {@code days}: shown once, its hash kept. An earlier unused link of the account is withdrawn. */
    public synchronized String newInvite(String account, String by, int days) throws IOException {
        notTheGuest(account, null);
        update("DELETE FROM invites WHERE account_id = ? AND used_at = 0", account);
        String code = secret(24);
        update("INSERT INTO invites (code_hash, account_id, made_by, made_at, expires_at, used_at) VALUES (?, ?, ?, ?, ?, 0)", Patrons.sha256(code), account, by, now(), now() + days * 86_400_000L);
        return code;
    }

    /** The account a join code is for, while the link stands and was not used; null otherwise. {@code use}: the link is used up. */
    public synchronized String invited(String code, boolean use) throws IOException {
        if (code == null || code.isBlank()) return null;
        String h = Patrons.sha256(code.strip());
        String account = one("SELECT account_id FROM invites WHERE code_hash = ? AND library_id = '' AND used_at = 0 AND expires_at >= ?", r -> r.getString(1), h, now());   // an invitation to a library is no account's
        if (account != null && use) update("UPDATE invites SET used_at = ? WHERE code_hash = ?", now(), h);
        return account;
    }

    // ---- invitations to a library (0.8.0 review, round A) ----

    /**
     * An invitation into a library: its id (the hash of its code, which never shows the code), the library, what the person may do there,
     * the name the keeper gave it, who made it, and when it was made and runs out. It names no account: whoever opens it is let in.
     */
    public record Invitation(String id, String library, String level, String label, String by, long madeAt, long expiresAt) { }

    private static final String INVITATION = "SELECT code_hash, library_id, level, label, made_by, made_at, expires_at FROM invites";
    private static Invitation invitation(ResultSet r) throws SQLException { return new Invitation(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6), r.getLong(7)); }

    /** An invitation into a library, good once and for {@code days}: its code, shown once; its hash kept. */
    public synchronized String newInvitation(String library, String level, String label, String by, int days) throws IOException {
        notTheGuest(null, library);
        String code = secret(24);
        update("INSERT INTO invites (code_hash, account_id, made_by, made_at, expires_at, used_at, library_id, level, label) VALUES (?, '', ?, ?, ?, 0, ?, ?, ?)",
                Patrons.sha256(code), by, now(), now() + days * 86_400_000L, library, level, label);
        return code;
    }

    /** The invitation a code is, while it stands (not used, not run out, not withdrawn); null otherwise, and for an account's join link. */
    public Invitation invitation(String code) throws IOException {
        if (code == null || code.isBlank()) return null;
        return one(INVITATION + " WHERE code_hash = ? AND library_id <> '' AND used_at = 0 AND expires_at >= ?", AccountStore::invitation, Patrons.sha256(code.strip()), now());
    }

    /** The invitation used up, when it still stood: true once, for one taker, however many ask at the same moment. */
    public synchronized boolean takeInvitation(String code) throws IOException {
        if (code == null || code.isBlank()) return false;
        return update("UPDATE invites SET used_at = ? WHERE code_hash = ? AND library_id <> '' AND used_at = 0 AND expires_at >= ?", now(), Patrons.sha256(code.strip()), now()) == 1;
    }

    /** An invitation given back after its taker could not be let in (the account could not be made): it stands again. */
    public void untakeInvitation(String code) throws IOException { update("UPDATE invites SET used_at = 0 WHERE code_hash = ? AND library_id <> ''", Patrons.sha256(code.strip())); }

    /** A library's invitations that stand, the oldest first. */
    public List<Invitation> invitations(String library) throws IOException {
        return query(INVITATION + " WHERE library_id = ? AND used_at = 0 AND expires_at >= ? ORDER BY made_at, code_hash", AccountStore::invitation, library, now());
    }

    /** An invitation of a library withdrawn: it opens nothing from now on. False when there was none that stood. */
    public boolean withdrawInvitation(String library, String id) throws IOException {
        return update("DELETE FROM invites WHERE code_hash = ? AND library_id = ? AND used_at = 0", id, library) == 1;
    }

    // ---- the guest: the account every call with no account runs as (0.8.7) ----

    /**
     * The guest: the account every call with no key runs as when the service gives free calls, its one library ("" while it is being
     * made), and when its library was last taken in hand to be made (0: never). It is the guest by this row, never by its name.
     */
    public record Guest(String account, String library, long madeAt) { }

    /** What a person is told who tries to sign in as the guest, or to let it or anyone into its library. */
    static final String NOBODY_AS_GUEST = "Nobody signs in as the callers with no account, and nobody is let into their library.";
    /** What is told when a second library would be made for the guest. */
    static final String GUEST_ONE_LIBRARY = "The callers with no account keep one library.";

    /** What the store last said of the guest, and when: read together, so an answer is never taken for newer than it is. */
    private record GuestSeen(Guest guest, long at) { }
    private volatile GuestSeen guestSeen;

    /**
     * The guest, as the store says it; null when there is none. What was read in the last ten seconds is not asked for again, whether it was
     * a guest with its library or none at all: every request and every call a gate counts asks this, on a service that gives no free calls
     * too, and those must not each cost a question of the store. What must never be done to the guest is checked against the store itself
     * ({@link #guestNow}).
     */
    public Guest guest() throws IOException {
        GuestSeen seen = guestSeen;
        if (seen != null && System.currentTimeMillis() - seen.at() < 10_000 && (seen.guest() == null || !seen.guest().library().isEmpty())) return seen.guest();
        return guestNow();
    }

    /** The guest as the store says it now. */
    public Guest guestNow() throws IOException {
        Guest g = one("SELECT account_id, library_id, made_at FROM guest WHERE one = 1", r -> new Guest(r.getString(1), r.getString(2), r.getLong(3)));
        guestSeen = new GuestSeen(g, System.currentTimeMillis());
        return g;
    }

    /** Whether this account is the guest. */
    public boolean isGuest(String account) throws IOException { if (account == null || account.isBlank()) return false; Guest g = guest(); return g != null && g.account().equals(account); }

    /** Whether this library is the guest's. */
    public boolean isGuestLibrary(String library) throws IOException { if (library == null || library.isBlank()) return false; Guest g = guest(); return g != null && g.library().equals(library); }

    /**
     * The guest made: an account nobody signs in as (no password, no mail, never an admin, a sign-in name no person's name gives), written
     * down as the guest in the same step. When another process made one first, that one.
     */
    public synchronized Guest makeGuest(String name) throws IOException {
        try {
            inTransaction(() -> {
                if (one("SELECT account_id FROM guest WHERE one = 1", r -> r.getString(1)) != null) return false;
                String id = id("a");
                update("INSERT INTO accounts (id, name, login, mail, password_hash, admin, state, made_at, mail_verified) VALUES (?, ?, ?, '', '', 0, 'active', ?, 0)", id, name, "guest:" + id, now());
                update("INSERT INTO guest (one, account_id, library_id, made_at) VALUES (1, ?, '', 0)", id);
                return true;
            });
        } catch (IOException e) {
            Guest made = guestNow();   // another process of the service wrote its row at the same moment, and this one's was refused: that guest stands
            if (made == null) throw e;
            return made;
        }
        return guestNow();
    }

    /** Whether this process makes the guest's library now: none is written down, and no process took it in hand in the last two minutes (one that stopped halfway). */
    public boolean takeGuestLibrary() throws IOException { return update("UPDATE guest SET made_at = ? WHERE one = 1 AND library_id = '' AND made_at < ?", now(), now() - 120_000L) == 1; }

    /** The guest's library written down, once it is made. */
    public void guestLibrary(String library) throws IOException { update("UPDATE guest SET library_id = ? WHERE one = 1", library); guestSeen = null; }

    /** An account removed: when it was the guest, the guest is gone with it, and the next call with no account makes another. */
    private void forgetGuest(String account) throws IOException { update("DELETE FROM guest WHERE account_id = ?", account); guestSeen = null; }

    /** Refuses an act that would let someone sign in as the guest, or anyone into its library. */
    private void notTheGuest(String account, String library) throws IOException {
        Guest g = guestNow();   // from the store itself: a guest another process made a moment ago is the guest here too
        if (g == null) return;
        if (account != null && g.account().equals(account) || library != null && !g.library().isEmpty() && g.library().equals(library)) throw new IOException(NOBODY_AS_GUEST);
    }

    /** The accounts people hold: every account but the guest. */
    public List<Account> people() throws IOException {
        Guest g = guest();
        List<Account> out = new ArrayList<>(accounts());
        if (g != null) out.removeIf(a -> a.id().equals(g.account()));
        return out;
    }

    /** One count a free call takes: a limit's key, the moment its window starts, and how many it holds in that window. */
    public record Mark(String key, long since, long most) { }

    /**
     * A free call's counts, taken in one step under the account's row (the guest's): the first key whose count since its moment is at its
     * most, and nothing written; else null, and one more counted against each key now. Inside a transaction already (a use being started
     * under the built-in caps), it is part of that one.
     */
    public synchronized String takeMarks(String account, List<Mark> marks) throws IOException {
        boolean within;
        try { within = !c.getAutoCommit(); } catch (SQLException e) { within = false; }
        Work<String> work = () -> {
            if (!sqlite) query("SELECT id FROM accounts WHERE id = ? FOR UPDATE", r -> r.getString(1), account);
            for (Mark m : marks) { Long n = one("SELECT COUNT(*) FROM limit_marks WHERE limit_key = ? AND at >= ?", r -> r.getLong(1), m.key(), m.since()); if (n != null && n >= m.most()) return m.key(); }
            long at = now();
            for (Mark m : marks) update("INSERT INTO limit_marks (limit_key, at) VALUES (?, ?)", m.key(), at);
            return null;
        };
        return within ? work.run() : inTransaction(work);
    }

    // ---- the key the service signs with ----

    /** The signing key in use: the newest not retired; made the first time it is asked for. */
    public synchronized Signing signing() throws IOException {
        Signing s = one("SELECT kid, private_key, public_jwk FROM signing_keys WHERE retired_at = 0 ORDER BY made_at DESC, kid", r -> { try { return new Signing(r.getString(1), Statement.privateKey(r.getString(2)), r.getString(3)); } catch (IOException e) { throw new SQLException(e.getMessage()); } });
        if (s != null) return s;
        KeyPair pair = Statement.newKey();
        String kid = id("k");
        update("INSERT INTO signing_keys (kid, private_key, public_jwk, made_at, retired_at) VALUES (?, ?, ?, ?, 0)", kid, Statement.privateText(pair.getPrivate()), Statement.jwk(pair.getPublic(), kid).toString(), now());
        return signing();
    }

    /** Every published key, as the lines of a key file: the one in use and the retired ones a statement in flight may still name. */
    public List<String> publicJwks() throws IOException { return query("SELECT public_jwk FROM signing_keys ORDER BY made_at DESC, kid", r -> r.getString(1)); }

    // ---- use and caps (0.8.0, stage 3) ----

    /**
     * A use an account asked for (a research run, a chat turn, a translation, a night, a page added by its address): what it is, who
     * pays for it ({@code operator}, or {@code own} when the person's own key does the work), its estimate and its ceiling, and once
     * it is closed what it came to. Dollars are whole millionths.
     */
    public record Use(String id, String account, String library, String kind, String entry, String payer, String job, long estimateMicros, long estimateMinutes,
                      long ceilingMicros, long ceilingMinutes, String state, String said, long openedAt, long closedAt, long actualMicros) {
        public boolean open() { return "open".equals(state); }
    }

    private static final String USE = "SELECT id, account_id, library_id, kind, entry, payer, job, estimate_micros, estimate_minutes, ceiling_micros, ceiling_minutes, state, said, opened_at, closed_at, actual_micros FROM uses";
    private static Use use(ResultSet r) throws SQLException {
        return new Use(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getLong(8), r.getLong(9), r.getLong(10), r.getLong(11),
                r.getString(12), r.getString(13), r.getLong(14), r.getLong(15), r.getLong(16));
    }

    /** A use written down as it was answered: {@code open} (it may spend), or {@code refused} with the sentence the person was told. */
    public void addUse(Use u) throws IOException { addUse(u, null); }

    /**
     * Who made a use, as the service's statement for the request said it (2026-12-09): how the caller came ({@code via}: session, key,
     * key-read, app, app-read, service, free) and, for a key or an app, its id and its label at that moment. "" for each when not said.
     */
    public record UseBy(String via, String id, String label) {
        public UseBy { via = via == null ? "" : via; id = id == null ? "" : id; label = label == null ? "" : label; }
        static final UseBy NONE = new UseBy("", "", "");
    }

    /** The same, with who made it ({@code by}; null: not said). */
    public void addUse(Use u, UseBy by) throws IOException {
        UseBy b = by == null ? UseBy.NONE : by;
        update("INSERT INTO uses (id, account_id, library_id, kind, entry, payer, job, estimate_micros, estimate_minutes, ceiling_micros, ceiling_minutes, state, said, opened_at, closed_at, actual_micros, via, by_id, by_label) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?, ?)", u.id(), u.account(), u.library(), u.kind(), u.entry(), u.payer(), u.job(), u.estimateMicros(), u.estimateMinutes(),
                u.ceilingMicros(), u.ceilingMinutes(), u.state(), u.said(), u.openedAt(), b.via(), b.id(), b.label());
    }

    /** A use with who made it, as the uses are read back (AccountUses). */
    public record SeenUse(Use use, UseBy by) { }

    /** Who made a use, as it was written down; {@link UseBy#NONE} for a use there is not. */
    public UseBy useBy(String id) throws IOException {
        UseBy b = one("SELECT via, by_id, by_label FROM uses WHERE id = ?", r -> new UseBy(r.getString(1), r.getString(2), r.getString(3)), id);
        return b == null ? UseBy.NONE : b;
    }

    /**
     * The uses a person sees (2026-12-09): every use of a library {@code account} keeps, whoever made it, and every use charged to
     * {@code account} in a library it does not keep; begun at or after {@code since}, and before the place {@code (beforeAt, beforeId)}
     * (a cursor; {@code beforeAt} Long.MAX_VALUE for the first page), the newest first, at most {@code limit}. Two reads, each by its own
     * index (the account's uses, the kept libraries' uses), made one: a use in both is one row.
     */
    public List<SeenUse> usesSeen(String account, long since, long beforeAt, String beforeId, int limit) throws IOException {
        String row = USE.replace(" FROM uses", ", via, by_id, by_label FROM uses"), page = " AND opened_at >= ? AND (opened_at < ? OR (opened_at = ? AND id < ?))";
        String before = beforeId == null ? "" : beforeId;
        return query(row + " WHERE account_id = ?" + page
                        + " UNION " + row + " WHERE library_id IN (SELECT id FROM libraries WHERE owner_account_id = ?)" + page
                        + " ORDER BY 14 DESC, 1 DESC LIMIT " + Math.max(1, limit),
                r -> new SeenUse(use(r), new UseBy(r.getString(17), r.getString(18), r.getString(19))),
                account, since, beforeAt, beforeAt, before, account, since, beforeAt, beforeAt, before);
    }

    /**
     * The uses begun before {@code before} and ended before {@code endedBefore} removed (a refused one never ran: it ended at 0), as the
     * audit log's oldest are; how many. A use that ended after it is kept, so what is counted under it late is still told (the review of
     * 2026-12-09, L1). What was counted under them stays.
     */
    public int usesPrune(long before, long endedBefore) throws IOException { return update("DELETE FROM uses WHERE state <> 'open' AND opened_at < ? AND closed_at < ?", before, endedBefore); }


    public Use use(String id) throws IOException { return id == null || id.isBlank() ? null : one(USE + " WHERE id = ?", AccountStore::use, id); }

    /** An account's uses still open: the work it has going now. */
    public List<Use> openUses(String account) throws IOException { return query(USE + " WHERE account_id = ? AND state = 'open' ORDER BY opened_at, id", AccountStore::use, account); }

    /** An account's uses since a moment, the newest first. */
    public List<Use> uses(String account, long since) throws IOException { return query(USE + " WHERE account_id = ? AND opened_at >= ? ORDER BY opened_at DESC, id", AccountStore::use, account, since); }

    /** What was spent under a use, in millionths of a dollar. */
    public long useSpent(String id) throws IOException { Long v = one("SELECT COALESCE(SUM(micros), 0) FROM usage WHERE use_id = ?", r -> r.getLong(1), id); return v == null ? 0 : v; }

    /** A use closed as {@code state} (done, stopped, failed), with what it came to; false when it was not open. */
    public boolean closeUse(String id, String state) throws IOException { return closeUse(id, state, null); }

    /** What is done in the same transaction as a change to a use, with the use as it is after the change; its failure undoes the change. */
    public interface WithUse { void run(Use u) throws IOException; }

    /**
     * A use closed as {@code state}, and {@code told} (what it came to written to the spending plug-in's outbox) in the same transaction:
     * both happen, or neither, and the use stays open for its end to be taken again. False when it was not open.
     */
    public synchronized boolean closeUse(String id, String state, WithUse told) throws IOException {
        return inTransaction(() -> {
            if (update("UPDATE uses SET state = ?, closed_at = ?, actual_micros = (SELECT COALESCE(SUM(micros), 0) FROM usage WHERE use_id = ?) WHERE id = ? AND state = 'open'", state, now(), id, id) != 1) return false;
            if (told != null) told.run(use(id));
            return true;
        });
    }

    /**
     * The uses nobody will end: open, and either not a job's and opened before {@code requestBefore} (a chat turn, a page's call, a page
     * added: minutes of work, whose library was stopped in the middle), or a job's, opened before {@code jobBefore}, with nothing counted
     * under it since {@code quietSince} (a job whose record is gone). A job whose library stopped goes on from its record under the same use.
     */
    public List<Use> staleUses(long requestBefore, long jobBefore, long quietSince) throws IOException {
        return query(USE + " WHERE state = 'open' AND ((job = '' AND opened_at < ?) OR (job <> '' AND opened_at < ? AND NOT EXISTS (SELECT 1 FROM usage WHERE usage.use_id = uses.id AND usage.at >= ?))) ORDER BY opened_at, id",
                AccountStore::use, requestBefore, jobBefore, quietSince);
    }

    /** The uses closed since {@code since} under which more was counted after they closed (a call that began before): what they came to has changed. */
    public List<Use> lateUses(long since) throws IOException {
        return query(USE + " WHERE state IN ('done', 'stopped', 'capped', 'failed') AND closed_at >= ? AND actual_micros <> (SELECT COALESCE(SUM(micros), 0) FROM usage WHERE usage.use_id = uses.id) ORDER BY closed_at, id",
                AccountStore::use, since);
    }

    /** A closed use's whole written again from its rows, when it is still {@code was}, and {@code told} in the same transaction; false when another did it. */
    public synchronized boolean useCameTo(String id, long was, WithUse told) throws IOException {
        return inTransaction(() -> {
            if (update("UPDATE uses SET actual_micros = (SELECT COALESCE(SUM(micros), 0) FROM usage WHERE use_id = ?) WHERE id = ? AND state <> 'open' AND actual_micros = ?", id, id, was) != 1) return false;
            if (told != null) told.run(use(id));
            return true;
        });
    }

    private interface Work<T> { T run() throws IOException; }

    /** Work in one transaction, tried again (five times at most) when the store refused it because another process wrote at the same time. */
    private synchronized <T> T inTransaction(Work<T> work) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                c.setAutoCommit(false);
                T t = work.run();
                c.commit();
                return t;
            } catch (IOException | SQLException | RuntimeException e) {
                try { c.rollback(); } catch (SQLException ignored) { }
                boolean store = e instanceof SQLException || e.getCause() instanceof SQLException;
                if (!store || attempt >= 4) {
                    if (e instanceof IOException io) throw io;
                    if (e instanceof RuntimeException r) throw r;
                    throw new IOException("The account store could not be written: " + e.getMessage(), e);
                }
            } finally { try { c.setAutoCommit(true); } catch (SQLException ignored) { } }
        }
    }

    /**
     * One kind of cost: a model's calls (tokens; dollars at the entry's prices then), searches, fetches, minutes of speech, a helper's
     * seconds, storage. {@code quantity} is the count of the kind (calls, searches, requests, seconds, megabyte-days); {@code estimated}
     * when it was worked out from sizes because the reply said nothing of it.
     */
    public record Usage(long at, String account, String library, String use, String kind, String payer, String entry, long tokensIn, long tokensCached, long tokensOut,
                        long quantity, long bytes, long micros, boolean estimated) { }

    /** A month's totals of one kind, for one payer. */
    public record MonthTotal(String kind, String payer, long quantity, long tokens, long bytes, long micros, long estimated) { }

    /** The month an instant falls in, by this service's clock: 2026-11. */
    /** The month a moment counts in, in UTC on every machine: a service and its nodes never count the same moment in two months (round F, money 10). */
    public static String month(long at) { return Instant.ofEpochMilli(at).atZone(ZoneOffset.UTC).toLocalDate().toString().substring(0, 7); }

    /** What was spent written down, and added to each account's month in the same transaction: a cap is checked against the month. */
    public synchronized void addUsage(List<Usage> rows) throws IOException {
        if (rows.isEmpty()) return;
        try {
            c.setAutoCommit(false);
            for (Usage u : rows) {
                String month = month(u.at());
                exec("INSERT INTO usage (id, at, month, account_id, library_id, use_id, kind, payer, entry, tokens_in, tokens_cached, tokens_out, quantity, bytes, micros, estimated) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id("u"), u.at(), month, u.account(), u.library(), u.use(), u.kind(), u.payer(), u.entry(),
                        u.tokensIn(), u.tokensCached(), u.tokensOut(), u.quantity(), u.bytes(), u.micros(), u.estimated());
                exec("INSERT INTO usage_month (account_id, month, kind, payer, quantity, tokens, bytes, micros, estimated) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (account_id, month, kind, payer) DO UPDATE SET quantity = usage_month.quantity + excluded.quantity, tokens = usage_month.tokens + excluded.tokens, "
                        + "bytes = usage_month.bytes + excluded.bytes, micros = usage_month.micros + excluded.micros, estimated = usage_month.estimated + excluded.estimated",
                        u.account(), month, u.kind(), u.payer(), u.quantity(), u.tokensIn() + u.tokensCached() + u.tokensOut(), u.bytes(), u.micros(), u.estimated() ? 1L : 0L);
            }
            c.commit();
        } catch (SQLException e) {
            try { c.rollback(); } catch (SQLException ignored) { }
            throw new IOException("The account store could not be written: " + e.getMessage(), e);
        } finally { try { c.setAutoCommit(true); } catch (SQLException ignored) { } }
    }

    private void exec(String sql, Object... args) throws SQLException { try (PreparedStatement p = c.prepareStatement(sql)) { bind(p, args); p.executeUpdate(); } }

    /** An account's month, by kind and payer. */
    public List<MonthTotal> month(String account, String month) throws IOException {
        return query("SELECT kind, payer, quantity, tokens, bytes, micros, estimated FROM usage_month WHERE account_id = ? AND month = ? ORDER BY kind, payer",
                r -> new MonthTotal(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7)), account, month);
    }

    /** The start of the day a moment falls in, in UTC as the month is: a service and its nodes never count the same moment in two days. */
    public static long dayStart(long at) { return at - Math.floorMod(at, 86_400_000L); }

    /** What the operator spent for an account since a moment (the start of its day), in millionths of a dollar. */
    public long daySpent(String account, long since) throws IOException {
        Long v = one("SELECT COALESCE(SUM(micros), 0) FROM usage WHERE account_id = ? AND payer = 'operator' AND at >= ?", r -> r.getLong(1), account, since);
        return v == null ? 0 : v;
    }

    /** What the operator paid for every account together since a moment (the start of a day), in millionths of a dollar (0.8.12, the chat's day). */
    public long operatorSpentSince(long since) throws IOException {
        Long v = one("SELECT COALESCE(SUM(micros), 0) FROM usage WHERE payer = 'operator' AND at >= ?", r -> r.getLong(1), since);
        return v == null ? 0 : v;
    }

    /** What the operator paid for every account together in a month, in millionths of a dollar. */
    public long operatorMonth(String month) throws IOException {
        Long v = one("SELECT COALESCE(SUM(micros), 0) FROM usage_month WHERE month = ? AND payer = 'operator'", r -> r.getLong(1), month);
        return v == null ? 0 : v;
    }

    /** How many accounts started a use since a moment: a chat turn, a run, a quick answer, a night (0.8.12, the chat's day). */
    public int accountsWithUsesSince(long since) throws IOException {
        Long v = one("SELECT COUNT(DISTINCT account_id) FROM uses WHERE opened_at >= ?", r -> r.getLong(1), since);
        return v == null ? 0 : v.intValue();
    }

    /** What the calls in flight hold now, every account together, in millionths of a dollar: put aside before each call, given back once it is written. */
    public long heldNow() throws IOException {
        Long v = one("SELECT COALESCE(SUM(micros), 0) FROM reserved WHERE use_id NOT LIKE 'count:%'", r -> r.getLong(1));
        return v == null ? 0 : v;
    }

    /** What was spent under a use by one payer, in millionths of a dollar: the operator's is what a use's ceiling holds. */
    public long useSpentBy(String id, String payer) throws IOException { Long v = one("SELECT COALESCE(SUM(micros), 0) FROM usage WHERE use_id = ? AND payer = ?", r -> r.getLong(1), id, payer); return v == null ? 0 : v; }

    // ---- what calls in flight have put aside (0.8.0 review, BILL 11) ----

    /** How long a call's reservation stands when its end never came (its node stopped): longer than a call may take. */
    static volatile long RESERVED_MS = 35 * 60_000L;

    /**
     * The process that puts a row aside: its machine (the machine id where the system keeps one, else its host name, read once and only
     * when first needed: never at the class's load, where a name server could keep it waiting), the machine's name (containers made from
     * one image share a machine id, never a name), the machine's boot, its id and when it started. Fields kept apart by "|".
     */
    private static volatile String holder;

    static String holder() {
        String h = holder;
        if (h != null) return h;
        ProcessHandle me = ProcessHandle.current();
        h = clean(machine()) + "|" + clean(host()) + "|" + clean(boot()) + "|" + me.pid() + "|" + me.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
        holder = h;
        return h;
    }

    private static String clean(String s) { return s == null ? "" : s.strip().replace('|', '/'); }

    /** This machine: its machine id (Linux), else its host name as the system gives it. */
    static String machine() {
        for (String f : List.of("/etc/machine-id", "/var/lib/dbus/machine-id")) {
            try { String id = Files.readString(Path.of(f)).strip(); if (!id.isEmpty()) return id; } catch (IOException | RuntimeException none) { /* another system */ }
        }
        String env = System.getenv("COMPUTERNAME") != null ? System.getenv("COMPUTERNAME") : System.getenv("HOSTNAME");
        if (env != null && !env.isBlank()) return env;
        try { return InetAddress.getLocalHost().getHostName(); } catch (IOException e) { return ""; }
    }

    /** This machine's name, as the system gives it ("" when it gives none). */
    static String host() {
        String env = System.getenv("COMPUTERNAME") != null ? System.getenv("COMPUTERNAME") : System.getenv("HOSTNAME");
        if (env != null && !env.isBlank()) return env;
        try { String n = Files.readString(Path.of("/proc/sys/kernel/hostname")).strip(); if (!n.isEmpty()) return n; } catch (IOException | RuntimeException none) { /* another system */ }
        try { return InetAddress.getLocalHost().getHostName(); } catch (IOException e) { return ""; }
    }

    /** This machine's boot: the boot id (Linux), else when the first process of the system started; "" when neither can be read. */
    static String boot() {
        try { String id = Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).strip(); if (!id.isEmpty()) return id; } catch (IOException | RuntimeException none) { /* another system */ }
        return ProcessHandle.of(1).flatMap(p -> p.info().startInstant()).map(i -> String.valueOf(i.toEpochMilli())).orElse("");
    }

    /** What a holder's process is, seen from this one: still running, certainly ended, or not to be told from here (another machine's). */
    enum Holder { ALIVE, ENDED, UNKNOWN }

    /**
     * Whether the process that put a row aside still runs. The same machine (its id and its name) and boot: by its id and its start (an id
     * taken again later is another process). The same machine after another boot: ended. Another machine (another id, or the same id under
     * another name: a container of the same image), or a row that names none: not to be told from here. Its start is the JDK's reading of
     * the process's start against the wall clock: a wall clock stepped since could read a live process as ended (a named gap), which
     * frees its hold and never writes anything.
     */
    static Holder holderState(String holder) {
        String[] h = holder == null ? new String[0] : holder.split("\\|", -1);
        String[] me = holder().split("\\|", -1);
        if (h.length != 5 || h[0].isEmpty() || !h[0].equals(me[0]) || !h[1].equals(me[1])) return Holder.UNKNOWN;
        if (!h[2].isEmpty() && !me[2].isEmpty() && !h[2].equals(me[2])) return Holder.ENDED;   // the machine started again since
        try {
            long pid = Long.parseLong(h[3]), started = Long.parseLong(h[4]);
            if (started == 0) return Holder.UNKNOWN;
            return ProcessHandle.of(pid).map(p -> p.info().startInstant().map(Instant::toEpochMilli).orElse(0L) == started ? Holder.ALIVE : Holder.ENDED).orElse(Holder.ENDED);
        } catch (NumberFormatException e) { return Holder.UNKNOWN; }
    }

    /** What is added to a hold's own time limit before a hold of a process that cannot be told from here is freed. */
    static final long UNTIL_MARGIN_MS = 10 * 60_000L;

    /**
     * Frees the holds no call holds any more (0.8.5): a hold of a process of this machine that has ended (a terminal closed in the middle of
     * a call, a process killed, a machine started again) at once; one of a process that cannot be told from here (another machine's) once
     * its call's own time limit and a margin have passed ({@code until}; a row from before 0.8.5, after {@link #RESERVED_MS}). A hold of a
     * process that runs here is never freed by its age. What any call spent is never freed: it is money spent.
     */
    private void freeHolds() throws IOException {
        long now = now();
        for (String h : query("SELECT DISTINCT holder FROM reserved", r -> r.getString(1))) {
            Holder state = holderState(h);
            if (state == Holder.ENDED) update("DELETE FROM reserved WHERE holder = ?", h);
            else if (state == Holder.UNKNOWN) update("DELETE FROM reserved WHERE holder = ? AND ((until > 0 AND until + ? < ?) OR (until = 0 AND at < ?))", h, UNTIL_MARGIN_MS, now, now - RESERVED_MS);
        }
    }

    /**
     * {@code micros}, the most one call of the use {@code use} of {@code account} may cost, put aside while it runs (0.8.5, the caps' hold).
     * The check and the putting aside are one step, so calls made at once see each other. The rule, for the use's ceiling and the account's
     * month (the operator's dollars; -1: no limit): what was spent and this call's most must be within the limit, or the answer is
     * {@code "!use"} or {@code "!month"} and the work stops at its cap; within it, but not with what other calls in flight hold too, the
     * answer is {@code "~use"} or {@code "~month"}: not now, and the caller waits and asks again. Otherwise the reservation's id. So nothing
     * passes a cap, and a work is stopped no more than one call's most below it. {@code untilMs}: when the call's own time limit ends.
     */
    public synchronized String reserve(String account, String use, long micros, long useLimit, long monthLimit, String month) throws IOException {
        return reserve(account, use, micros, useLimit, monthLimit, month, 0);
    }

    public synchronized String reserve(String account, String use, long micros, long useLimit, long monthLimit, String month, long untilMs) throws IOException {
        return reserve(account, use, micros, useLimit, monthLimit, month, untilMs, -1, 0);
    }

    /**
     * The same, held to a day's dollars as well ({@code dayLimit}, -1: none; the free pool's, 0.8.7), what was spent since {@code daySince}:
     * the answer at that cap is {@code "!day"}, and {@code "~day"} while other calls hold what is left of it.
     */
    public synchronized String reserve(String account, String use, long micros, long useLimit, long monthLimit, String month, long untilMs, long dayLimit, long daySince) throws IOException {
        return inTransaction(() -> {
            if (!sqlite) query("SELECT id FROM accounts WHERE id = ? FOR UPDATE", r -> r.getString(1), account);   // one account's calls one after another, whatever process
            freeHolds();
            long mine = Math.max(0, micros);
            long forUse = one("SELECT COALESCE(SUM(micros), 0) FROM reserved WHERE use_id = ?", r -> r.getLong(1), use);
            long forAccount = one("SELECT COALESCE(SUM(micros), 0) FROM reserved WHERE account_id = ?", r -> r.getLong(1), account);
            // the caps' one rule (Caps.room), as a library of one's own asks it of its own store
            if (useLimit >= 0) {
                Caps.Room r = Caps.room(useSpentBy(use, "operator"), forUse, mine, useLimit);
                if (r != Caps.Room.START) return r == Caps.Room.CAPPED ? "!use" : "~use";
            }
            if (monthLimit >= 0) {
                Long s = one("SELECT COALESCE(SUM(micros), 0) FROM usage_month WHERE account_id = ? AND month = ? AND payer = 'operator'", r -> r.getLong(1), account, month);
                Caps.Room r = Caps.room(s == null ? 0 : s, forAccount, mine, monthLimit);
                if (r != Caps.Room.START) return r == Caps.Room.CAPPED ? "!month" : "~month";
            }
            if (dayLimit >= 0) {
                Caps.Room r = Caps.room(daySpent(account, daySince), forAccount, mine, dayLimit);
                if (r != Caps.Room.START) return r == Caps.Room.CAPPED ? "!day" : "~day";
            }
            String id = id("r_");
            update("INSERT INTO reserved (id, account_id, use_id, micros, at, holder, until) VALUES (?, ?, ?, ?, ?, ?, ?)", id, account, use, mine, now(), holder(), untilMs);
            return id;
        });
    }

    /**
     * One more of a month's counted calls ({@code kind}, the operator's: searches) put aside while it runs, as dollars are: calls made at once
     * see each other, so a fan-out of searches does not pass the cap together (round F, money 10). The reservation's id, or "!" at the cap.
     */
    public synchronized String reserveCount(String account, String kind, long cap, String month) throws IOException {
        return inTransaction(() -> {
            if (!sqlite) query("SELECT id FROM accounts WHERE id = ? FOR UPDATE", r -> r.getString(1), account);
            freeHolds();
            Long done = one("SELECT COALESCE(SUM(quantity), 0) FROM usage_month WHERE account_id = ? AND month = ? AND kind = ? AND payer = 'operator'", r -> r.getLong(1), account, month, kind);
            Long held = one("SELECT COUNT(*) FROM reserved WHERE account_id = ? AND use_id = ?", r -> r.getLong(1), account, "count:" + kind);
            if ((done == null ? 0 : done) + (held == null ? 0 : held) >= cap) return "!";
            String id = id("r_");
            update("INSERT INTO reserved (id, account_id, use_id, micros, at) VALUES (?, ?, ?, 0, ?)", id, account, "count:" + kind, now());
            return id;
        });
    }

    /** A model of a hosted API called with no prices in its entry (BILL 9): counted at an estimate, said on the operator's page until priced. */
    public record Unpriced(String origin, String model, long firstAt) { }
    public List<Unpriced> unpriced() throws IOException { return query("SELECT origin, model, first_at FROM unpriced ORDER BY first_at", r -> new Unpriced(r.getString(1), r.getString(2), r.getLong(3))); }
    public void unpricedSeen(String origin, String model) throws IOException {
        if (one("SELECT 1 FROM unpriced WHERE origin = ? AND model = ?", r -> r.getInt(1), origin, model) == null) {
            try { update("INSERT INTO unpriced (origin, model, first_at) VALUES (?, ?, ?)", origin, model, now()); } catch (IOException another) { /* another process wrote it a moment before */ }
        }
    }
    public void unpricedGone(String origin, String model) throws IOException { update("DELETE FROM unpriced WHERE origin = ? AND model = ?", origin, model); }

    /**
     * {@code work} with the account's row held (BILL 8): the jobs going counted and a new one written in one step, one start after
     * another for an account, in this process and, on PostgreSQL, in every process of the service.
     */
    public synchronized <T> T holdingAccount(String account, Callable<T> work) throws IOException {
        return inTransaction(() -> {
            if (!sqlite) query("SELECT id FROM accounts WHERE id = ? FOR UPDATE", r -> r.getString(1), account);
            try { return work.call(); }
            catch (IOException | RuntimeException e) { throw e; }
            catch (Exception e) { throw new IOException(e.getMessage(), e); }
        });
    }

    /** A call's reservation given back: what it cost is written, or it was not made. */
    public void unreserve(String id) throws IOException { if (id != null && !id.startsWith("!") && !id.startsWith("?") && !id.startsWith("~")) update("DELETE FROM reserved WHERE id = ?", id); }

    /** A use's rows, oldest first. */
    public List<Usage> usageOfUse(String id) throws IOException {
        return query("SELECT at, account_id, library_id, use_id, kind, payer, entry, tokens_in, tokens_cached, tokens_out, quantity, bytes, micros, estimated FROM usage WHERE use_id = ? ORDER BY at, id",
                r -> new Usage(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getLong(8), r.getLong(9), r.getLong(10),
                        r.getLong(11), r.getLong(12), r.getLong(13), r.getInt(14) != 0), id);
    }

    /** A use's totals by kind and payer, from its rows. */
    public List<MonthTotal> useTotals(String id) throws IOException {
        return query("SELECT kind, payer, COALESCE(SUM(quantity), 0), COALESCE(SUM(tokens_in + tokens_cached + tokens_out), 0), COALESCE(SUM(bytes), 0), COALESCE(SUM(micros), 0), COALESCE(SUM(estimated), 0) "
                + "FROM usage WHERE use_id = ? GROUP BY kind, payer ORDER BY kind, payer", r -> new MonthTotal(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7)), id);
    }

    // ---- a person's own keys (stage 3, step 4): sealed; the key that opens them is not in the store ----

    /** A person's own key for a host (a model's API, or a paid search place by its name): sealed, and the id of the key that sealed it. */
    public record OwnKey(String account, String host, String kind, String sealed, String kek, long madeAt) { }

    public OwnKey ownKey(String account, String host) throws IOException {
        return one("SELECT account_id, host, kind, sealed, kek, made_at FROM own_keys WHERE account_id = ? AND host = ?", r -> new OwnKey(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6)), account, host);
    }

    public List<OwnKey> ownKeys(String account) throws IOException {
        return query("SELECT account_id, host, kind, sealed, kek, made_at FROM own_keys WHERE account_id = ? ORDER BY kind, host", r -> new OwnKey(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6)), account);
    }

    public synchronized void setOwnKey(String account, String host, String kind, String sealed, String kek) throws IOException {
        if (update("UPDATE own_keys SET kind = ?, sealed = ?, kek = ?, made_at = ? WHERE account_id = ? AND host = ?", kind, sealed, kek, now(), account, host) == 0)
            update("INSERT INTO own_keys (account_id, host, kind, sealed, kek, made_at) VALUES (?, ?, ?, ?, ?, ?)", account, host, kind, sealed, kek, now());
    }

    public boolean removeOwnKey(String account, String host) throws IOException { return update("DELETE FROM own_keys WHERE account_id = ? AND host = ?", account, host) == 1; }

    // ---- the spending plug-in's outbox (stage 3, step 4): what was spent, in the order it was written, until the plug-in has taken it ----

    /**
     * One entry of the outbox: its place in the order, its id (the use's), what is told, how its sending has gone, and its line ({@code dest}:
     * "" the spending plug-in's, {@link UseNotices#DEST} the use notices'), each line sent in its own order (2026-12-09).
     */
    public record Outgoing(long seq, String id, String body, long madeAt, int tries, long nextAt, String last, String dest) {
        public Outgoing(long seq, String id, String body, long madeAt, int tries, long nextAt, String last) { this(seq, id, body, madeAt, tries, nextAt, last, ""); }
    }

    private static final String OUTGOING = "SELECT seq, id, body, made_at, tries, next_at, last, dest FROM outbox";
    private static Outgoing outgoing(ResultSet r) throws SQLException { return new Outgoing(r.getLong(1), r.getString(2), r.getString(3), r.getLong(4), r.getInt(5), r.getLong(6), r.getString(7), r.getString(8)); }

    /** The highest number this process gave an outbox entry: never given again, though the entry was taken and the table is empty. */
    private static final AtomicLong OUTBOX_ISSUED = new AtomicLong();

    /** An entry written at the end of the spending plug-in's line of the outbox. */
    public void outboxAdd(String id, String body) throws IOException { outboxAdd("", id, body); }

    /** An entry written at the end of the outbox, in the line {@code dest}. Every line's entries take their numbers from one order. */
    public synchronized void outboxAdd(String dest, String id, String body) throws IOException {
        boolean within;
        try { within = !c.getAutoCommit(); } catch (SQLException e) { within = false; }
        for (int attempt = 0; ; attempt++) {
            Long last = one("SELECT MAX(seq) FROM outbox", r -> r.getObject(1) == null ? 0L : r.getLong(1));
            // never a number an entry taken a moment ago had: a sender still holding it would take this one (round F, money 10); the clock in
            // millionths goes up whatever was taken, and the last number plus one keeps the order within a millisecond
            long seq = Math.max(Math.max((last == null ? 0 : last) + 1, System.currentTimeMillis() * 1000), OUTBOX_ISSUED.get() + 1);
            OUTBOX_ISSUED.accumulateAndGet(seq, Math::max);
            try { update("INSERT INTO outbox (seq, id, body, made_at, tries, next_at, last, dest) VALUES (?, ?, ?, ?, 0, 0, '', ?)", seq, id, body, now(), dest == null ? "" : dest); return; }
            catch (IOException taken) { if (within || attempt >= 5) throw taken; }   // another process of the service wrote the same place a moment ago (in a transaction: the whole is tried again)
        }
    }

    /** The first entry of the spending plug-in's line not set aside; null when there is none. */
    public Outgoing outboxHead() throws IOException { return outboxHead(""); }

    /** The first entry of the line {@code dest} not set aside; null when there is none. */
    public Outgoing outboxHead(String dest) throws IOException {
        return one(OUTGOING + " WHERE dest = ? AND parked = 0 ORDER BY seq LIMIT 1", AccountStore::outgoing, dest);
    }

    /** The entries a receiver refused again and again, of every line, set aside for the operator (BILL 12): sent again only when the operator says so. */
    public List<Outgoing> outboxParked() throws IOException {
        return query(OUTGOING + " WHERE parked = 1 ORDER BY seq", AccountStore::outgoing);
    }
    public void outboxPark(long seq, String last) throws IOException { update("UPDATE outbox SET parked = 1, tries = tries + 1, last = ? WHERE seq = ?", last.length() > 300 ? last.substring(0, 300) : last, seq); }
    /** A parked entry put back in the line, at its place, to be sent again. */
    public boolean outboxRetry(long seq) throws IOException { return update("UPDATE outbox SET parked = 0, tries = 0, next_at = 0 WHERE seq = ? AND parked = 1", seq) == 1; }

    public void outboxTaken(long seq) throws IOException { update("DELETE FROM outbox WHERE seq = ?", seq); }

    /**
     * What a use came to, told whole, was taken at {@code seq}: written down for 90 days, so that an older whole of the same use, sent again
     * from the parked ones, is dropped and never overwrites it at the plug-in (round F, money 8).
     */
    public void outboxTakenFor(String use, long seq) throws IOException { outboxTakenFor("", use, seq); }

    /** The same in the line {@code dest}: each line keeps its own. */
    public void outboxTakenFor(String dest, String use, long seq) throws IOException { update("INSERT INTO spent_statements (hash, until) VALUES (?, ?)", sentMark(dest) + use + ":" + seq, now() + 90L * 86_400_000L); }

    /** How a whole taken is written down: "sent:" in the spending plug-in's line, as before there were lines; the line's name in another. */
    private static String sentMark(String dest) { return dest == null || dest.isEmpty() ? "sent:" : dest + ":"; }

    /** Whether a newer whole of the same use was taken, or waits, after {@code seq}. */
    public boolean outboxNewerFor(String use, long seq) throws IOException { return outboxNewerFor("", use, seq); }

    /** The same in the line {@code dest}. */
    public boolean outboxNewerFor(String dest, String use, long seq) throws IOException {
        for (String h : query("SELECT hash FROM spent_statements WHERE hash LIKE ?", r -> r.getString(1), sentMark(dest) + use + ":%"))
            try { if (Long.parseLong(h.substring(h.lastIndexOf(':') + 1)) > seq) return true; } catch (NumberFormatException skip) { }
        Long waiting = one("SELECT COUNT(*) FROM outbox WHERE dest = ? AND seq > ? AND (id = ? OR id LIKE ?)", r -> r.getLong(1), dest == null ? "" : dest, seq, use, use + "~%");
        return waiting != null && waiting > 0;
    }

    public void outboxFailed(long seq, long nextAt, String last) throws IOException { update("UPDATE outbox SET tries = tries + 1, next_at = ?, last = ? WHERE seq = ?", nextAt, last.length() > 300 ? last.substring(0, 300) : last, seq); }

    /** How many entries of the spending plug-in's line wait, not set aside. */
    public long outboxSize() throws IOException { return outboxSize(""); }

    /** How many entries of the line {@code dest} wait, not set aside. */
    public long outboxSize(String dest) throws IOException { Long v = one("SELECT COUNT(*) FROM outbox WHERE dest = ? AND parked = 0", r -> r.getLong(1), dest); return v == null ? 0 : v; }

    /** A library's last measure of its folder: {when, bytes}; null when it has none. */
    public long[] lastStorage(String libraryId) throws IOException {
        return one("SELECT at, bytes FROM usage WHERE library_id = ? AND kind = 'storage' ORDER BY at DESC LIMIT 1", r -> new long[]{r.getLong(1), r.getLong(2)}, libraryId);
    }

    /** What the libraries an account keeps hold, in bytes, each as last measured. */
    public long storedBytes(String account) throws IOException {
        long n = 0;
        for (Library l : librariesKeptBy(account)) { long[] s = lastStorage(l.id()); if (s != null) n += s[1]; }
        return n;
    }

    /** The accounts with anything spent in a month. */
    public List<String> accountsWithUse(String month) throws IOException { return query("SELECT DISTINCT account_id FROM usage_month WHERE month = ? ORDER BY account_id", r -> r.getString(1), month); }

    /** A cap: {@code scope} '*' for the service's, else an account's id; null when it is not set there. */
    public Long cap(String scope, String name) throws IOException { return one("SELECT value FROM caps WHERE scope = ? AND name = ?", r -> r.getLong(1), scope, name); }

    public synchronized void setCap(String scope, String name, long value) throws IOException {
        if (update("UPDATE caps SET value = ? WHERE scope = ? AND name = ?", value, scope, name) == 0) update("INSERT INTO caps (scope, name, value) VALUES (?, ?, ?)", scope, name, value);
    }

    public void unsetCap(String scope, String name) throws IOException { update("DELETE FROM caps WHERE scope = ? AND name = ?", scope, name); }

    // ---- the lanes of the service's model servers (0.8.0, stage 3, step 2) ----

    /** A call waiting its turn at a server: written when it begins to wait, gone when it has its slot or gives up. */
    public void laneWait(String id, String upstream, String lane, String account) throws IOException {
        update("INSERT INTO lane_waits (id, upstream, lane, account_id, since) VALUES (?, ?, ?, ?, ?)", id, upstream, lane, account, now());
    }

    public void laneWaitGone(String id) throws IOException { update("DELETE FROM lane_waits WHERE id = ?", id); }

    /**
     * A slot at a server for the waiting call {@code wait}, when it is its turn; its id, or null to wait on. Decided in one transaction
     * that first locks the server's row, so of the nodes taking at once one decides at a time. The waiting lane (a person who waits)
     * takes any free slot; the background lane leaves {@code reserved} slots for it, an account holds at most {@code perAccount} of the
     * background's, and among the background's waiting calls the account with the fewest slots goes first, then the one that waited
     * longest, and none while a person's call waits for a slot. A slot is held until {@code leaseMs} has passed, if its call never says it ended.
     */
    public synchronized String laneTake(String wait, String upstream, String lane, String account, int capacity, int reserved, int perAccount, long leaseMs) throws IOException {
        long now = now();
        try {
            c.setAutoCommit(false);
            if (sqlite) exec("INSERT OR IGNORE INTO lanes (upstream, at) VALUES (?, ?)", upstream, now);
            else exec("INSERT INTO lanes (upstream, at) VALUES (?, ?) ON CONFLICT (upstream) DO NOTHING", upstream, now);
            exec("UPDATE lanes SET at = ? WHERE upstream = ?", now, upstream);   // the server's row, locked till the end of this
            exec("DELETE FROM lane_slots WHERE upstream = ? AND until < ?", upstream, now);
            exec("DELETE FROM lane_waits WHERE upstream = ? AND since < ?", upstream, now - 3_600_000L);
            int total = count("SELECT COUNT(*) FROM lane_slots WHERE upstream = ?", upstream);
            boolean take;
            if (Gated.WAITING.equals(lane)) {
                take = total < capacity && first("SELECT id FROM lane_waits WHERE upstream = ? AND lane = ? ORDER BY since, id", upstream, lane).equals(wait);
            } else {
                int background = count("SELECT COUNT(*) FROM lane_slots WHERE upstream = ? AND lane = ?", upstream, Gated.BACKGROUND);
                int mine = count("SELECT COUNT(*) FROM lane_slots WHERE upstream = ? AND lane = ? AND account_id = ?", upstream, Gated.BACKGROUND, account);
                int people = count("SELECT COUNT(*) FROM lane_waits WHERE upstream = ? AND lane = ?", upstream, Gated.WAITING);   // a person who waits goes first
                take = people == 0 && total < capacity && background < Math.max(1, capacity - reserved) && mine < perAccount && wait.equals(nextBackground(upstream, perAccount));
            }
            String slot = null;
            if (take) {
                slot = id("slot_");
                exec("INSERT INTO lane_slots (id, upstream, lane, account_id, until) VALUES (?, ?, ?, ?, ?)", slot, upstream, lane, account, now + leaseMs);
                exec("DELETE FROM lane_waits WHERE id = ?", wait);
            }
            c.commit();
            return slot;
        } catch (SQLException e) {
            try { c.rollback(); } catch (SQLException ignored) { }
            throw new IOException("The account store could not be written: " + e.getMessage(), e);
        } finally { try { c.setAutoCommit(true); } catch (SQLException ignored) { } }
    }

    /** The background's waiting call whose turn it is: of the accounts below their share, the one with the fewest slots, then the longest wait. */
    private String nextBackground(String upstream, int perAccount) throws SQLException {
        String best = ""; long bestSlots = Long.MAX_VALUE, bestSince = Long.MAX_VALUE;
        try (PreparedStatement p = c.prepareStatement("SELECT w.id, w.since, (SELECT COUNT(*) FROM lane_slots s WHERE s.upstream = w.upstream AND s.lane = w.lane AND s.account_id = w.account_id) "
                + "FROM lane_waits w WHERE w.upstream = ? AND w.lane = ?")) {
            bind(p, upstream, Gated.BACKGROUND);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    long slots = r.getLong(3), since = r.getLong(2);
                    if (slots >= perAccount) continue;
                    if (slots < bestSlots || (slots == bestSlots && since < bestSince)) { best = r.getString(1); bestSlots = slots; bestSince = since; }
                }
            }
        }
        return best;
    }

    private int count(String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) { bind(p, args); try (ResultSet r = p.executeQuery()) { return r.next() ? r.getInt(1) : 0; } }
    }

    private String first(String sql, Object... args) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(sql)) { bind(p, args); try (ResultSet r = p.executeQuery()) { return r.next() ? r.getString(1) : ""; } }
    }

    /** A slot given back: its call ended. */
    public void laneGiveBack(String slot) throws IOException { update("DELETE FROM lane_slots WHERE id = ?", slot); }

    /** The calls going at a server now, by lane: {waiting, background}. */
    public int[] laneNow(String upstream) throws IOException {
        Integer w = one("SELECT COUNT(*) FROM lane_slots WHERE upstream = ? AND lane = ? AND until >= ?", r -> r.getInt(1), upstream, Gated.WAITING, now());
        Integer b = one("SELECT COUNT(*) FROM lane_slots WHERE upstream = ? AND lane = ? AND until >= ?", r -> r.getInt(1), upstream, Gated.BACKGROUND, now());
        return new int[]{w == null ? 0 : w, b == null ? 0 : b};
    }

    // ---- apps signed in from an assistant (2026-12-05, AppSignIn) ----

    /** An app that registered by request: its id, the name it gave, its redirect addresses as a JSON list, its kind, when it came and when it was first used (0: never). */
    public record AppClient(String id, String name, String redirectUris, String kind, long madeAt, long usedAt) { }
    /** A connection a person approved: one library, a level, the app, the site it sends the person back to, the address its tokens are for. */
    public record AppConnection(String id, String account, String library, String level, String client, String name, String site, String resource, long madeAt, long usedAt) { }
    /** A token of a connection, by its hash: an access token or a refresh token, live or used (a refresh token that was turned in). */
    public record AppToken(String hash, String connection, String kind, String state, long expiresAt, long madeAt) { }
    /** A one-time code, by its hash: what it was made for (JSON), when, when it was turned in (0: not yet), and the connection that made. */
    public record AppCode(String hash, String body, long madeAt, long usedAt, String connection) { }

    private static final String APP_CONNECTION = "SELECT id, account_id, library_id, level, client_id, client_name, site, resource, made_at, used_at FROM app_connections";
    private static AppConnection appConnection(ResultSet r) throws SQLException { return new AppConnection(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getLong(9), r.getLong(10)); }

    /**
     * An app registered by request, kept, from the address whose mark is {@code address}. First the never-used ones older than
     * {@code unusedMs} go. Then only registrations nobody has asked with are given up, the oldest first: while that address keeps
     * {@code perAddress} of them, its own; while the service keeps {@code most}, anyone's. A registration an accepted authorization request
     * has named ({@link #appClientAsked}) is never given up for room, so a flood can delay a new app's registration but cannot take away one
     * whose person is signing in.
     */
    public synchronized void appClientAdd(String id, String name, String redirectUris, String kind, String address, long now, int most, int perAddress, long unusedMs) throws IOException {
        inTransaction(() -> {
            update("DELETE FROM app_clients WHERE used_at = 0 AND made_at < ?", now - unusedMs);
            giveUp(" AND address = ?", perAddress, address);
            giveUp("", most);
            update("INSERT INTO app_clients (id, name, redirect_uris, kind, made_at, used_at, address, asked_at) VALUES (?, ?, ?, ?, ?, 0, ?, 0)", id, name, redirectUris, kind, now, address == null ? "" : address);
            return null;
        });
    }

    /** The oldest registrations nobody has asked with or used given up while {@code most} or more are kept ({@code where} narrows them); inside a transaction. */
    private void giveUp(String where, int most, Object... args) throws IOException {
        Long n = one("SELECT COUNT(*) FROM app_clients WHERE used_at = 0 AND asked_at = 0" + where, r -> r.getLong(1), args);
        for (long over = (n == null ? 0 : n) - most + 1; over > 0; over--) {
            String oldest = one("SELECT id FROM app_clients WHERE used_at = 0 AND asked_at = 0" + where + " ORDER BY made_at, id LIMIT 1", r -> r.getString(1), args);
            if (oldest == null) break;
            update("DELETE FROM app_clients WHERE id = ?", oldest);
        }
    }

    /** A registration an accepted authorization request named, now: from then on the cap never gives it up. */
    public void appClientAsked(String id, long now) throws IOException { update("UPDATE app_clients SET asked_at = ? WHERE id = ? AND asked_at = 0", now, id); }

    public AppClient appClient(String id) throws IOException {
        return id == null || id.isBlank() ? null : one("SELECT id, name, redirect_uris, kind, made_at, used_at FROM app_clients WHERE id = ?", r -> new AppClient(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6)), id);
    }

    /** How many apps that registered by request nobody has asked with or used: the ones the cap may give up. */
    public long appClientsUnused() throws IOException { Long n = one("SELECT COUNT(*) FROM app_clients WHERE used_at = 0 AND asked_at = 0", r -> r.getLong(1)); return n == null ? 0 : n; }

    /** An authorization request a person is shown, kept for the approval that follows: bound to the hash of their browser's session. */
    public void appRequestPut(String hash, String sessionHash, String body, long now, long lifeMs) throws IOException {
        update("DELETE FROM app_requests WHERE made_at < ?", now - lifeMs);
        update("INSERT INTO app_requests (hash, session_hash, body, made_at) VALUES (?, ?, ?, ?)", hash, sessionHash, body, now);
    }

    /** The request by its hash, while it stands, and only for the session it was shown to: its body; null otherwise. Taken: by one approval, once. */
    public synchronized String appRequestTake(String hash, String sessionHash, long now, long lifeMs) throws IOException {
        String body = appRequest(hash, sessionHash, now, lifeMs);
        if (body == null) return null;
        return update("DELETE FROM app_requests WHERE hash = ? AND session_hash = ?", hash, sessionHash) == 1 ? body : null;
    }

    /** The same, read and left in place (the proof page comes between the request and its approval). */
    public String appRequest(String hash, String sessionHash, long now, long lifeMs) throws IOException {
        if (hash == null || hash.isBlank() || sessionHash == null || sessionHash.isBlank()) return null;
        return one("SELECT body FROM app_requests WHERE hash = ? AND session_hash = ? AND made_at >= ?", r -> r.getString(1), hash, sessionHash, now - lifeMs);
    }

    /** A one-time code kept by its hash, with what it was made for; codes older than a day go. */
    public void appCodePut(String hash, String body, long now) throws IOException {
        update("DELETE FROM app_codes WHERE made_at < ?", now - 86_400_000L);
        update("INSERT INTO app_codes (hash, body, made_at, used_at, connection_id) VALUES (?, ?, ?, 0, '')", hash, body, now);
    }

    public AppCode appCode(String hash) throws IOException {
        return hash == null || hash.isBlank() ? null : one("SELECT hash, body, made_at, used_at, connection_id FROM app_codes WHERE hash = ?", r -> new AppCode(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getString(5)), hash);
    }

    /**
     * A code turned in, in one step: true when it had not been, and then the connection and its two tokens are written with it; false
     * when it had been (another turned it in first: the caller ends what that one made). The app's registration is marked used.
     */
    public synchronized boolean appCodeRedeem(String hash, AppConnection c, String accessHash, long accessUntil, String refreshHash, long now) throws IOException {
        return inTransaction(() -> {
            if (update("UPDATE app_codes SET used_at = ?, connection_id = ? WHERE hash = ? AND used_at = 0", now, c.id(), hash) != 1) return false;
            update("INSERT INTO app_connections (id, account_id, library_id, level, client_id, client_name, site, resource, made_at, used_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    c.id(), c.account(), c.library(), c.level(), c.client(), c.name(), c.site(), c.resource(), now, now);
            update("INSERT INTO app_tokens (hash, connection_id, kind, state, expires_at, made_at) VALUES (?, ?, 'access', 'live', ?, ?)", accessHash, c.id(), accessUntil, now);
            update("INSERT INTO app_tokens (hash, connection_id, kind, state, expires_at, made_at) VALUES (?, ?, 'refresh', 'live', 0, ?)", refreshHash, c.id(), now);
            update("UPDATE app_clients SET used_at = ? WHERE id = ?", now, c.client());
            return true;
        });
    }

    public AppToken appToken(String hash) throws IOException {
        return hash == null || hash.isBlank() ? null : one("SELECT hash, connection_id, kind, state, expires_at, made_at FROM app_tokens WHERE hash = ?", r -> new AppToken(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6)), hash);
    }

    /**
     * A refresh token turned in for a new pair, in one step: the old one marked used (kept, so that showing it again is seen), the new
     * access and refresh tokens written, the connection used now, its access tokens that ran out gone. False when the old one was not
     * live (another turned it in first): the caller ends the connection.
     */
    public synchronized boolean appRotate(String oldHash, String connection, String accessHash, long accessUntil, String refreshHash, long now, long keepUsedMs) throws IOException {
        return inTransaction(() -> {
            // a refresh token turned in keeps, in expires_at, the moment it was: shown again within keepUsedMs it ends the connection; older, it is forgotten
            if (update("UPDATE app_tokens SET state = 'used', expires_at = ? WHERE hash = ? AND kind = 'refresh' AND state = 'live' AND connection_id = ?", now, oldHash, connection) != 1) return false;
            update("DELETE FROM app_tokens WHERE connection_id = ? AND kind = 'refresh' AND state = 'used' AND expires_at < ?", connection, now - keepUsedMs);
            update("DELETE FROM app_tokens WHERE connection_id = ? AND kind = 'access' AND expires_at < ?", connection, now);
            update("INSERT INTO app_tokens (hash, connection_id, kind, state, expires_at, made_at) VALUES (?, ?, 'access', 'live', ?, ?)", accessHash, connection, accessUntil, now);
            update("INSERT INTO app_tokens (hash, connection_id, kind, state, expires_at, made_at) VALUES (?, ?, 'refresh', 'live', 0, ?)", refreshHash, connection, now);
            update("UPDATE app_connections SET used_at = ? WHERE id = ?", now, connection);
            return true;
        });
    }

    public AppConnection appConnection(String id) throws IOException { return id == null || id.isBlank() ? null : one(APP_CONNECTION + " WHERE id = ?", AccountStore::appConnection, id); }

    /** An account's connections, the latest first. */
    public List<AppConnection> appConnections(String account) throws IOException { return query(APP_CONNECTION + " WHERE account_id = ? ORDER BY made_at DESC, id", AccountStore::appConnection, account); }

    /** Every connection, by account and the latest first: what the operator's list shows. */
    public List<AppConnection> appConnectionsAll() throws IOException { return query(APP_CONNECTION + " ORDER BY account_id, made_at DESC, id", AccountStore::appConnection); }

    /** A connection used now, written at most once a minute. */
    public void appUsed(String connection, long now) throws IOException { update("UPDATE app_connections SET used_at = ? WHERE id = ? AND used_at < ?", now, connection, now - 60_000L); }

    /** How many tokens a connection has, by kind and state ({@code kind:state}, a test's and the review's). */
    public Map<String, Long> appTokenCounts(String connection) throws IOException {
        Map<String, Long> out = new TreeMap<>();
        for (String[] r : query("SELECT kind, state, COUNT(*) FROM app_tokens WHERE connection_id = ? GROUP BY kind, state", r -> new String[]{r.getString(1), r.getString(2), String.valueOf(r.getLong(3))}, connection)) out.put(r[0] + ":" + r[1], Long.parseLong(r[2]));
        return out;
    }

    /** A connection ended, with its tokens: what it was, or null when there was none. */
    public synchronized AppConnection appEnd(String connection) throws IOException {
        AppConnection c = appConnection(connection);
        update("DELETE FROM app_tokens WHERE connection_id = ?", connection);
        update("DELETE FROM app_connections WHERE id = ?", connection);
        return c;
    }

    /** The connections not used since a moment: those an unused while ends. */
    public List<AppConnection> appIdle(long usedBefore) throws IOException { return query(APP_CONNECTION + " WHERE used_at < ? ORDER BY used_at, id", AccountStore::appConnection, usedBefore); }

    /**
     * The registrations nobody will use: never used and older than {@code unusedMs}; or with no connection left and none made with them for
     * {@code forgottenMs} (an app keeps its registration and may sign in with it again after its connection ended).
     */
    public int appClientsPrune(long now, long unusedMs, long forgottenMs) throws IOException {
        return update("DELETE FROM app_clients WHERE (used_at = 0 AND made_at < ?) OR (used_at <> 0 AND used_at < ? AND id NOT IN (SELECT client_id FROM app_connections))", now - unusedMs, now - forgottenMs);
    }

    /** Every connection of an account to a library ended, with its tokens (taken out of the library); null library: to any. */
    private void appEndOf(String account, String library) throws IOException {
        String where = library == null ? "account_id = ?" : "account_id = ? AND library_id = ?";
        Object[] args = library == null ? new Object[]{account} : new Object[]{account, library};
        update("DELETE FROM app_tokens WHERE connection_id IN (SELECT id FROM app_connections WHERE " + where + ")", args);
        update("DELETE FROM app_connections WHERE " + where, args);
    }
}
