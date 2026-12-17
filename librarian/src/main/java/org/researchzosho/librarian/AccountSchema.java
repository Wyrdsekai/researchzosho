package org.researchzosho.librarian;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * The account store's tables, as a numbered list of steps (0.8.0). A step creates a table or an index, or adds a column; a step never
 * drops, renames or rewrites anything, and a step that has been released is never edited: a change is a new step at the end. At start
 * each step not yet applied runs in one transaction that first writes its number down, so of two processes starting together one applies
 * it and the other finds it applied. The SQL is the plain kind both SQLite and PostgreSQL take: text, whole numbers, no serial columns.
 */
final class AccountSchema {
    private AccountSchema() { }

    /** One step: its statements, run in order in one transaction. */
    record Step(int number, List<String> sql) { }

    static final List<Step> STEPS = List.of(
            new Step(1, List.of(
                    "CREATE TABLE accounts (id TEXT PRIMARY KEY, name TEXT NOT NULL, login TEXT NOT NULL UNIQUE, mail TEXT NOT NULL DEFAULT '', password_hash TEXT NOT NULL DEFAULT '', admin INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'active', made_at BIGINT NOT NULL)",
                    "CREATE TABLE identities (issuer TEXT NOT NULL, subject TEXT NOT NULL, account_id TEXT NOT NULL, mail TEXT NOT NULL DEFAULT '', bound_at BIGINT NOT NULL, PRIMARY KEY (issuer, subject))",
                    "CREATE TABLE sessions (hash TEXT PRIMARY KEY, account_id TEXT NOT NULL, library_id TEXT NOT NULL DEFAULT '', label TEXT NOT NULL DEFAULT '', made_at BIGINT NOT NULL, expires_at BIGINT NOT NULL)",
                    "CREATE INDEX sessions_account ON sessions (account_id)",
                    "CREATE TABLE api_keys (id TEXT PRIMARY KEY, hash TEXT NOT NULL UNIQUE, prefix TEXT NOT NULL, account_id TEXT NOT NULL, library_id TEXT NOT NULL, level TEXT NOT NULL, label TEXT NOT NULL, made_at BIGINT NOT NULL, used_day TEXT NOT NULL DEFAULT '')",
                    "CREATE INDEX api_keys_account ON api_keys (account_id)",
                    "CREATE TABLE libraries (id TEXT PRIMARY KEY, name TEXT NOT NULL UNIQUE, title TEXT NOT NULL, owner_account_id TEXT NOT NULL, folder TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'active', address TEXT NOT NULL DEFAULT '', made_at BIGINT NOT NULL)",
                    "CREATE INDEX libraries_owner ON libraries (owner_account_id)",
                    "CREATE TABLE members (library_id TEXT NOT NULL, account_id TEXT NOT NULL, level TEXT NOT NULL, added_by TEXT NOT NULL DEFAULT '', added_at BIGINT NOT NULL, PRIMARY KEY (library_id, account_id))",
                    "CREATE INDEX members_account ON members (account_id)",
                    "CREATE TABLE invites (code_hash TEXT PRIMARY KEY, account_id TEXT NOT NULL, made_by TEXT NOT NULL DEFAULT '', made_at BIGINT NOT NULL, expires_at BIGINT NOT NULL, used_at BIGINT NOT NULL DEFAULT 0)",
                    "CREATE TABLE signing_keys (kid TEXT PRIMARY KEY, private_key TEXT NOT NULL, public_jwk TEXT NOT NULL, made_at BIGINT NOT NULL, retired_at BIGINT NOT NULL DEFAULT 0)")),
            // 0.8.0, placement: which node holds a library and until when (the lease), the count of its starts (the epoch a library and
            // every statement made for it carry), when work of its own is next due, and the day of its last night; the nodes; and the
            // duties one process of several holds at a time (the scheduler)
            new Step(2, List.of(
                    "ALTER TABLE libraries ADD COLUMN node TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE libraries ADD COLUMN epoch BIGINT NOT NULL DEFAULT 0",
                    "ALTER TABLE libraries ADD COLUMN lease_until BIGINT NOT NULL DEFAULT 0",
                    "ALTER TABLE libraries ADD COLUMN due_at BIGINT NOT NULL DEFAULT 0",
                    "ALTER TABLE libraries ADD COLUMN night_day TEXT NOT NULL DEFAULT ''",
                    "CREATE TABLE nodes (id TEXT PRIMARY KEY, address TEXT NOT NULL DEFAULT '', root TEXT NOT NULL DEFAULT '', version TEXT NOT NULL DEFAULT '', seen_at BIGINT NOT NULL DEFAULT 0)",
                    "CREATE TABLE duties (name TEXT PRIMARY KEY, holder TEXT NOT NULL, until BIGINT NOT NULL)")),
            // 0.8.0, places: when a library's copy was last brought up to date and of which start, when it was taken out of service,
            // and the folders and copies set aside, removed when their days of grace are over
            new Step(3, List.of(
                    "ALTER TABLE libraries ADD COLUMN copied_at BIGINT NOT NULL DEFAULT 0",
                    "ALTER TABLE libraries ADD COLUMN copied_epoch BIGINT NOT NULL DEFAULT 0",
                    "ALTER TABLE libraries ADD COLUMN removed_at BIGINT NOT NULL DEFAULT 0",
                    "CREATE TABLE asides (path TEXT PRIMARY KEY, library_id TEXT NOT NULL, why TEXT NOT NULL, until BIGINT NOT NULL)")),
            // 0.8.0, two processes of one service: a sign-in through the provider begun at one and ended at the other, and the count of
            // failed sign-ins, which every process reads
            new Step(4, List.of(
                    "CREATE TABLE pending_signins (state TEXT PRIMARY KEY, value TEXT NOT NULL, made_at BIGINT NOT NULL)",
                    "CREATE TABLE signin_tries (try_key TEXT NOT NULL, at BIGINT NOT NULL)",
                    "CREATE INDEX signin_tries_key ON signin_tries (try_key)")),
            // 0.8.0, stage 3, counting and caps: each use an account asked for (a research run, a chat turn, a translation, a night, a page
            // added by its address) with its estimate, its ceiling and what it came to; what was spent, one row a kind of cost; the month's
            // totals a cap is checked against, kept in the same transaction; and the caps, the service's ('*') and each account's own.
            // Dollars are whole millionths, so both stores add them up the same.
            new Step(5, List.of(
                    "CREATE TABLE uses (id TEXT PRIMARY KEY, account_id TEXT NOT NULL, library_id TEXT NOT NULL, kind TEXT NOT NULL, entry TEXT NOT NULL DEFAULT '', payer TEXT NOT NULL DEFAULT 'operator', job TEXT NOT NULL DEFAULT '', "
                            + "estimate_micros BIGINT NOT NULL DEFAULT 0, estimate_minutes BIGINT NOT NULL DEFAULT 0, ceiling_micros BIGINT NOT NULL DEFAULT 0, ceiling_minutes BIGINT NOT NULL DEFAULT 0, "
                            + "state TEXT NOT NULL, said TEXT NOT NULL DEFAULT '', opened_at BIGINT NOT NULL, closed_at BIGINT NOT NULL DEFAULT 0, actual_micros BIGINT NOT NULL DEFAULT 0)",
                    "CREATE INDEX uses_account ON uses (account_id, state)",
                    "CREATE TABLE usage (id TEXT PRIMARY KEY, at BIGINT NOT NULL, month TEXT NOT NULL, account_id TEXT NOT NULL, library_id TEXT NOT NULL, use_id TEXT NOT NULL DEFAULT '', kind TEXT NOT NULL, "
                            + "payer TEXT NOT NULL, entry TEXT NOT NULL DEFAULT '', tokens_in BIGINT NOT NULL DEFAULT 0, tokens_cached BIGINT NOT NULL DEFAULT 0, tokens_out BIGINT NOT NULL DEFAULT 0, "
                            + "quantity BIGINT NOT NULL DEFAULT 0, bytes BIGINT NOT NULL DEFAULT 0, micros BIGINT NOT NULL DEFAULT 0, estimated INTEGER NOT NULL DEFAULT 0)",
                    "CREATE INDEX usage_use ON usage (use_id)",
                    "CREATE INDEX usage_account ON usage (account_id, month)",
                    "CREATE TABLE usage_month (account_id TEXT NOT NULL, month TEXT NOT NULL, kind TEXT NOT NULL, payer TEXT NOT NULL, quantity BIGINT NOT NULL DEFAULT 0, "
                            + "tokens BIGINT NOT NULL DEFAULT 0, bytes BIGINT NOT NULL DEFAULT 0, micros BIGINT NOT NULL DEFAULT 0, estimated BIGINT NOT NULL DEFAULT 0, PRIMARY KEY (account_id, month, kind, payer))",
                    "CREATE TABLE caps (scope TEXT NOT NULL, name TEXT NOT NULL, value BIGINT NOT NULL, PRIMARY KEY (scope, name))")),
            // 0.8.0, stage 3, step 2: the service's model servers' calls at once, in two lanes, one place for every node: a row a server
            // that a taker locks, the calls going now (each a lease, gone at its end or when it runs out), and the calls waiting their turn
            new Step(6, List.of(
                    "CREATE TABLE lanes (upstream TEXT PRIMARY KEY, at BIGINT NOT NULL)",
                    "CREATE TABLE lane_slots (id TEXT PRIMARY KEY, upstream TEXT NOT NULL, lane TEXT NOT NULL, account_id TEXT NOT NULL, until BIGINT NOT NULL)",
                    "CREATE INDEX lane_slots_upstream ON lane_slots (upstream)",
                    "CREATE TABLE lane_waits (id TEXT PRIMARY KEY, upstream TEXT NOT NULL, lane TEXT NOT NULL, account_id TEXT NOT NULL, since BIGINT NOT NULL)",
                    "CREATE INDEX lane_waits_upstream ON lane_waits (upstream)")),
            // 0.8.0, stage 3, step 4: a person's own keys, sealed with the service's key that is kept outside the store (OwnKeys); and
            // what was spent, kept in order until the spending plug-in has taken it (PluginSpending)
            new Step(7, List.of(
                    "CREATE TABLE own_keys (account_id TEXT NOT NULL, host TEXT NOT NULL, kind TEXT NOT NULL, sealed TEXT NOT NULL, kek TEXT NOT NULL, made_at BIGINT NOT NULL, PRIMARY KEY (account_id, host))",
                    "CREATE TABLE outbox (seq BIGINT PRIMARY KEY, id TEXT NOT NULL, body TEXT NOT NULL, made_at BIGINT NOT NULL, tries INTEGER NOT NULL DEFAULT 0, next_at BIGINT NOT NULL DEFAULT 0, last TEXT NOT NULL DEFAULT '')")),
            // 0.8.0, stage 4, step 1: the audit log, written to and never changed (but for what a removed account's entries forget, and
            // the oldest pruned); and the day a deleted account is removed on
            new Step(8, List.of(
                    "CREATE TABLE audit (id TEXT PRIMARY KEY, at BIGINT NOT NULL, actor TEXT NOT NULL, via TEXT NOT NULL, act TEXT NOT NULL, subject TEXT NOT NULL, library TEXT NOT NULL, address TEXT NOT NULL, detail TEXT NOT NULL)",
                    "CREATE INDEX audit_at ON audit (at)",
                    "CREATE INDEX audit_subject ON audit (subject, at)",
                    "ALTER TABLE accounts ADD COLUMN remove_at BIGINT NOT NULL DEFAULT 0")),
            // 0.8.0, stage 4, step 2: the rate limits: each rare act counted against its limit's key (failed sign-ins, sign-ups and join
            // links by address, changes to a password or an own key by account), pruned within a day; and the service's processes, each
            // writing itself down every few seconds, among which the frequent limits are shared
            new Step(9, List.of(
                    "CREATE TABLE limit_marks (limit_key TEXT NOT NULL, at BIGINT NOT NULL)",
                    "CREATE INDEX limit_marks_key ON limit_marks (limit_key, at)",
                    "CREATE TABLE service_processes (id TEXT PRIMARY KEY, seen_at BIGINT NOT NULL)")),
            // 0.8.0 review, round A: whether an account's mail address was verified (the operator set it, or an identity provider said it
            // was verified); a provider's sign-in finds an account by its mail only when it was. Earlier rows are not verified.
            new Step(10, List.of(
                    "ALTER TABLE accounts ADD COLUMN mail_verified INTEGER NOT NULL DEFAULT 0")),
            // 0.8.0 review, round A (the owner's word): letting someone into a library is an invitation, a link for the library at a level,
            // named by what the keeper typed, that matches no account and makes none: the invites table carries it, with no account
            new Step(11, List.of(
                    "ALTER TABLE invites ADD COLUMN library_id TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE invites ADD COLUMN level TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE invites ADD COLUMN label TEXT NOT NULL DEFAULT ''")),
            // 0.8.0 review, round B: the node whose disk holds each library's folder (ROB 3: routing and takeover go by it, not by a
            // path, which two machines may share), and the node whose disk holds what was set aside (ROB 4: each node removes its own)
            new Step(12, List.of(
                    "ALTER TABLE libraries ADD COLUMN home_node TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE asides ADD COLUMN node TEXT NOT NULL DEFAULT ''",
                    // BILL 10: the service's settings its nodes count and cap by, written by the service, read by each node
                    "CREATE TABLE service_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
                    // BILL 11: what each call that costs has put aside against its account's month and its use's ceiling while it runs
                    "CREATE TABLE reserved (id TEXT PRIMARY KEY, account_id TEXT NOT NULL, use_id TEXT NOT NULL, micros BIGINT NOT NULL, at BIGINT NOT NULL)",
                    "CREATE INDEX reserved_account ON reserved (account_id)")),
            // 0.8.0 review, round C: how each browser signed in and when it last proved it is its person (SEC 7: a key, a key of one's own and
            // a deletion ask again after five minutes), and the provider's identity token, for signing out there too (the Keycloak test)
            new Step(13, List.of(
                    "ALTER TABLE sessions ADD COLUMN via TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE sessions ADD COLUMN id_token TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE sessions ADD COLUMN proven_at BIGINT NOT NULL DEFAULT 0",
                    // BILL 12: a spent the plug-in refused again and again, set aside for the operator so what comes after it goes on
                    "ALTER TABLE outbox ADD COLUMN parked INTEGER NOT NULL DEFAULT 0",
                    // BILL 9: a hosted model called with no prices in its entry, counted at an estimate: written down for the operator's page
                    "CREATE TABLE unpriced (origin TEXT NOT NULL, model TEXT NOT NULL, first_at BIGINT NOT NULL, PRIMARY KEY (origin, model))")),
            // 0.8.0 review, round F: a statement a library was given is good once for a change it asks the service to make for its person (S8)
            new Step(14, List.of(
                    "CREATE TABLE spent_statements (hash TEXT PRIMARY KEY, until BIGINT NOT NULL)")),
            // 0.8.5, the caps' hold: in a library of one's own the same table keeps what its calls put aside and what they cost, the month's
            // seed from the ledger, the process that holds each row, and the model entry and the phone it counts against (Holds)
            new Step(15, List.of(
                    // who holds a reservation (machine, name, boot, process, start) and when its call's own time limit ends: a live holder's
                    // reservation is never freed by its age (0.8.5); a library of one's own counts in a store of its own (CapsStore)
                    "ALTER TABLE reserved ADD COLUMN holder TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE reserved ADD COLUMN until BIGINT NOT NULL DEFAULT 0",
                    "CREATE INDEX reserved_use ON reserved (use_id)")),
            // 0.8.7, callers with no account: which account is the guest that every call with no key runs as, and its one library (a row,
            // one = 1, so two processes making it at once make one); and a day's dollars of an account, read by the moment of each row
            new Step(16, List.of(
                    "CREATE TABLE guest (one INTEGER PRIMARY KEY, account_id TEXT NOT NULL, library_id TEXT NOT NULL DEFAULT '', made_at BIGINT NOT NULL)",
                    "CREATE INDEX usage_account_at ON usage (account_id, at)")),
            // 2026-12-05, sign-in from an assistant's own app (AppSignIn): the apps that registered by request (a client metadata document is
            // fetched, never kept here); an authorization request a person is looking at, bound to their browser; the one-time codes; the
            // connections a person approved (one library, a level, the address it is for); and the tokens of each, by their hashes alone
            new Step(17, List.of(
                    "CREATE TABLE app_clients (id TEXT PRIMARY KEY, name TEXT NOT NULL, redirect_uris TEXT NOT NULL, kind TEXT NOT NULL, made_at BIGINT NOT NULL, used_at BIGINT NOT NULL DEFAULT 0)",
                    "CREATE INDEX app_clients_used ON app_clients (used_at, made_at)",
                    "CREATE TABLE app_requests (hash TEXT PRIMARY KEY, session_hash TEXT NOT NULL, body TEXT NOT NULL, made_at BIGINT NOT NULL)",
                    "CREATE TABLE app_codes (hash TEXT PRIMARY KEY, body TEXT NOT NULL, made_at BIGINT NOT NULL, used_at BIGINT NOT NULL DEFAULT 0, connection_id TEXT NOT NULL DEFAULT '')",
                    "CREATE TABLE app_connections (id TEXT PRIMARY KEY, account_id TEXT NOT NULL, library_id TEXT NOT NULL, level TEXT NOT NULL, client_id TEXT NOT NULL, client_name TEXT NOT NULL, "
                            + "site TEXT NOT NULL, resource TEXT NOT NULL, made_at BIGINT NOT NULL, used_at BIGINT NOT NULL)",
                    "CREATE INDEX app_connections_account ON app_connections (account_id)",
                    "CREATE TABLE app_tokens (hash TEXT PRIMARY KEY, connection_id TEXT NOT NULL, kind TEXT NOT NULL, state TEXT NOT NULL, expires_at BIGINT NOT NULL, made_at BIGINT NOT NULL)",
                    "CREATE INDEX app_tokens_connection ON app_tokens (connection_id)")),
            // 2026-12-05, the review of sign-in from an app: the rows every new one prunes by age, by an index (a sign-in begun is removed
            // after ten minutes on every one that begins); and of each registration by request, the mark of the address it came from (its
            // own are capped apart) and when an accepted authorization first named it (from then on the cap never takes it)
            new Step(18, List.of(
                    "CREATE INDEX pending_signins_made ON pending_signins (made_at)",
                    "CREATE INDEX app_requests_made ON app_requests (made_at)",
                    "CREATE INDEX app_codes_made ON app_codes (made_at)",
                    "ALTER TABLE app_clients ADD COLUMN address TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE app_clients ADD COLUMN asked_at BIGINT NOT NULL DEFAULT 0",
                    "CREATE INDEX app_clients_address ON app_clients (address, used_at, asked_at)")),
            // 2026-12-09, a program that runs accounts for whoever runs the service (OperatorApi): the operator's keys, kept by their hashes as
            // an account's are, each with a label of its own that the audit log names it by; and a reference of the program's own on an
            // account, one of a kind on the service where it is set
            new Step(19, List.of(
                    "CREATE TABLE operator_keys (id TEXT PRIMARY KEY, hash TEXT NOT NULL UNIQUE, prefix TEXT NOT NULL, label TEXT NOT NULL UNIQUE, made_at BIGINT NOT NULL, used_day TEXT NOT NULL DEFAULT '')",
                    "ALTER TABLE accounts ADD COLUMN ref TEXT NOT NULL DEFAULT ''",
                    "CREATE UNIQUE INDEX accounts_ref ON accounts (ref) WHERE ref <> ''")),
            // 2026-12-09, the uses readable and a notice when one ends (AccountUses, UseNotices): how each use's caller came (session, key,
            // app, the service, a caller with no account; '' before this step: not recorded), the key's or the app's id and its label then;
            // the uses read by account and by library, newest first; and the line of the outbox an entry waits in ('' the spending plug-in's,
            // 'notices' the use notices'), each sent in its own order
            new Step(20, List.of(
                    "ALTER TABLE uses ADD COLUMN via TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE uses ADD COLUMN by_id TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE uses ADD COLUMN by_label TEXT NOT NULL DEFAULT ''",
                    "CREATE INDEX uses_account_opened ON uses (account_id, opened_at)",
                    "CREATE INDEX uses_library_opened ON uses (library_id, opened_at)",
                    "ALTER TABLE outbox ADD COLUMN dest TEXT NOT NULL DEFAULT ''",
                    "CREATE INDEX outbox_dest ON outbox (dest, parked, seq)")),
            // 2026-12-10, encrypted libraries (stage 3): each encrypted library's key, wrapped under the service's master key (LibraryKeys),
            // and the id of the master key it was wrapped under; the master key itself is never in the store. Deleted at the library's
            // final removal, which is what leaves its folder and every copy of it unreadable
            new Step(21, List.of(
                    "CREATE TABLE library_keys (library_id TEXT PRIMARY KEY, wrapped TEXT NOT NULL, master_id TEXT NOT NULL, made_at BIGINT NOT NULL)",
                    // a key deleted while another program held a read of the SQLite store open: its old bytes stay in the store's log until a
                    // checkpoint cuts it, which is owed and done at the next sweep (AccountStore.deleteLibraryKey)
                    "CREATE TABLE library_keys_owed (library_id TEXT PRIMARY KEY, at BIGINT NOT NULL)")),
            // 2026-12-10, the master keys going live (stage 4a): the service's master keys by their ids, the one new keys are wrapped under
            // (current), the one a rotation brings in (next), one the rotation leaves (old); and the master keys each node reads on its
            // machine, which a rotation looks at before it switches
            new Step(22, List.of(
                    "CREATE TABLE master_keys (master_id TEXT PRIMARY KEY, role TEXT NOT NULL, at BIGINT NOT NULL)",
                    // at most one current and one next master key, by the store's own word
                    "CREATE UNIQUE INDEX master_keys_one_role ON master_keys (role) WHERE role IN ('current', 'next')",
                    "ALTER TABLE nodes ADD COLUMN master_ids TEXT NOT NULL DEFAULT ''")),
            // 2026-12-11, a library that has files encrypted or opened again in place (stage 4b): the keeper's own choice ('' none, 'on',
            // 'off'), which the service's accounts_encryption allows or not; when a library was opened again, its key kept (for the copies
            // and backups made while it was encrypted) with when; and each conversion under way, on the node that holds it, with how far it
            // has come and, when it stopped before it began, why
            new Step(23, List.of(
                    "ALTER TABLE libraries ADD COLUMN encryption_choice TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE library_keys ADD COLUMN opened_at BIGINT NOT NULL DEFAULT 0",
                    "CREATE TABLE conversions (library_id TEXT PRIMARY KEY, direction TEXT NOT NULL, node TEXT NOT NULL, files_done BIGINT NOT NULL, files BIGINT NOT NULL, bytes_done BIGINT NOT NULL, bytes BIGINT NOT NULL, began_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, stopped TEXT NOT NULL DEFAULT '')")),
            // 0.8.11, the service's settings in the store (ServiceChoices): each value the owner chose for the whole service, '' for one
            // unset (the default holds, whatever a machine's file says), with when and by whom; and one number in a row of its own (one = 1,
            // written by the first change), counted up with every change, that each process looks at every few seconds to know whether to
            // read them again. Not service_settings, which a process of an earlier version rewrites whole every minute from its own file.
            new Step(24, List.of(
                    "CREATE TABLE service_choices (key TEXT PRIMARY KEY, value TEXT NOT NULL, changed_at BIGINT NOT NULL, changed_by TEXT NOT NULL DEFAULT '')",
                    "CREATE TABLE service_choices_version (one INTEGER PRIMARY KEY, n BIGINT NOT NULL)")));

    /** Applies every step not yet applied; how many it applied. */
    static int apply(Connection c) throws SQLException {
        boolean auto = c.getAutoCommit();
        c.setAutoCommit(true);
        try (Statement s = c.createStatement()) { s.execute("CREATE TABLE IF NOT EXISTS schema_steps (step INTEGER PRIMARY KEY, applied_at BIGINT NOT NULL)"); }
        int applied = 0;
        for (Step step : STEPS) {
            if (done(c, step.number())) continue;
            c.setAutoCommit(false);
            try {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO schema_steps (step, applied_at) VALUES (?, ?)")) { p.setInt(1, step.number()); p.setLong(2, System.currentTimeMillis()); p.executeUpdate(); }
                for (String sql : step.sql()) try (Statement s = c.createStatement()) { s.execute(sql); }
                c.commit();
                applied++;
            } catch (SQLException e) {
                c.rollback();
                c.setAutoCommit(true);
                if (!done(c, step.number())) throw e;   // not another process's doing: the step itself failed
            } finally { c.setAutoCommit(true); }
        }
        c.setAutoCommit(auto);
        return applied;
    }

    private static boolean done(Connection c, int step) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT 1 FROM schema_steps WHERE step = ?")) {
            p.setInt(1, step);
            try (ResultSet r = p.executeQuery()) { return r.next(); }
        }
    }
}
