package org.researchzosho.librarian;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.researchzosho.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.WeakHashMap;

/**
 * The account service's own settings, kept in its store (0.8.11): who may make an account, the free calls, the rate limits, the
 * assistants' sign-in, the libraries' sleep and nights, the model the libraries use with its entries and prices, and the rest of
 * {@link #NAMES}. With two processes of the service behind a router, each with a settings file of its own, a change made in one file held
 * in one process, and the two could differ without anybody seeing it. Now each process of the service and each node reads these from the
 * store at its start and again within seconds of a change, by looking at one number every {@link #EVERY_MS} ({@link AccountStore#choicesVersion}),
 * and goes by them before its own environment and settings file ({@link Config#choose}). A change made on any machine of the service
 * (settings set, models add, the operator's page) holds in every process. What is the machine's own (its folders, addresses and ports, the
 * store's address, its key files, sockets, memory and processors, the proxy in front of it) and every secret stay in its file, and a
 * secret never reaches the store, the log, the audit log or a message.
 *
 * <p>The single-person program never comes here: none of it runs with accounts off.
 */
final class ServiceChoices {
    private ServiceChoices() { }

    private static final Logger LOG = LoggerFactory.getLogger(ServiceChoices.class);

    /**
     * The settings that are the whole service's, by name. The model entries' fields other than their keys ({@code entry.<name>.prices} and
     * the rest, {@link #ENTRY_FIELDS}) and the paid search places' prices ({@code search_price.<place>}) are the service's too ({@link #is}).
     */
    static final List<String> NAMES;
    static {
        List<String> n = new ArrayList<>(List.of(
                AccountService.SIGNUP, Oidc.ALLOWED_DOMAIN, AccountService.ADDRESS, Accounts.SESSION_DAYS,
                FreeCalls.SETTING, FreeCalls.TOOLS, HouseRules.LET_IN, HouseRules.UPLOADS, AccountPages.TERMS, AccountPages.PRIVACY));
        for (RateLimits.Limit l : RateLimits.Limit.values()) n.add(l.setting());
        n.addAll(List.of(AppSignIn.SETTING, AppSignIn.IDLE_DAYS, AppSignIn.SITES, AppSignIn.REGISTER,
                Node.SLEEP_AFTER, Scheduler.NIGHTS, Scheduler.AT_ONCE, Nodes.TAKEOVER_AFTER, LibraryPlaces.COPY_AFTER,
                AccountActs.DELETE_DAYS, AccountActs.AUDIT_DAYS, LogWords.SETTING, AgentTools.SETTING,
                PluginSpending.SETTING, UseNotices.SETTING, Encryption.SETTING,
                Settings.DRIVE, "RESEARCHZOSHO_MODEL", ModelEntries.SEES));
        NAMES = List.copyOf(n);
    }

    /** The fields of a model entry that are the service's: what it is, what it costs, and its calls at once at its server. Its key is not. */
    static final List<String> ENTRY_FIELDS;
    static {
        List<String> f = new ArrayList<>(ServiceSettings.ENTRY_FIELDS);
        f.addAll(List.of("CALLS", "KEPT"));
        ENTRY_FIELDS = List.copyOf(f);
    }

    /** The settings the operator's page changes, in its order: who may make an account, the free calls, the rate limits, the assistants' sign-in. */
    static final List<String> ON_THE_PAGE;
    static {
        List<String> p = new ArrayList<>(List.of(AccountService.SIGNUP, Oidc.ALLOWED_DOMAIN, FreeCalls.SETTING, FreeCalls.TOOLS));
        for (RateLimits.Limit l : RateLimits.Limit.values()) p.add(l.setting());
        p.addAll(List.of(AppSignIn.SETTING, AppSignIn.IDLE_DAYS, AppSignIn.SITES, AppSignIn.REGISTER));
        ON_THE_PAGE = List.copyOf(p);
    }

    /** How often each process looks whether the service's settings changed; tests shorten it. */
    static volatile long EVERY_MS = 2_000;

    /** Whether a setting (its key as the file normalises it) is the whole service's: one of {@link #NAMES}, a model entry's field other than its key, or a search place's price. Never a secret. */
    static boolean is(String key) {
        if (key == null || ServiceSettings.secret(key)) return false;
        if (NAMES.contains(key)) return true;
        if (key.startsWith(Settings.SEARCH_PRICE)) return Settings.named(key) != null;   // a paid place's price: a place the program knows
        if (key.startsWith(ModelEntries.PREFIX)) {
            int cut = key.lastIndexOf('_');
            return cut > ModelEntries.PREFIX.length() && ENTRY_FIELDS.contains(key.substring(cut + 1));
        }
        return false;
    }

    /** A setting's name as a person writes it: {@code limit.api} as {@code limit_api}, an entry's field as {@code entry_deepseek_prices}. */
    static String name(String key) {
        Settings.Setting s = Settings.named(key);
        return s != null ? s.shortName() : key.replaceFirst("^RESEARCHZOSHO_", "").toLowerCase(Locale.ROOT);
    }

    /** A value as it may be shown: without the password an address carries. The service's settings hold no secret. */
    static String shown(String key, String value) {
        if (value == null || value.isBlank()) return "";
        Settings.Setting s = Settings.named(key);
        return s != null ? Settings.shown(s, value) : Settings.withoutPasswords(value);
    }

    /** A value as it is kept: as the settings file would have it written. */
    static String written(String key, String value) {
        Settings.Setting s = Settings.named(key);
        return s != null ? Settings.written(s, value) : value == null ? "" : value.strip();
    }

    /** Why a value of a setting of the service's may not go into its store, in a sentence; "" when it may. A password stays in each machine's file. */
    static String refusePassword(String key, String value) {
        String v = value == null ? "" : value;
        return Settings.withoutPasswords(v).equals(v) ? "" : name(key) + " would carry a password, and a password never goes into the service's store: give the address without it.";
    }

    // ---- reading ----

    /** The number each store's settings were last read at in this process, so the watch begun after a read at the start misses no change made between. */
    private static final Map<AccountStore, Long> READ_AT = new WeakHashMap<>();

    /** The service's settings read from the store, and gone by in this process from now on; the number they were read at. */
    static long read(AccountStore store) throws IOException {
        long n = store.choicesVersion();
        Map<String, String> m = new TreeMap<>();
        for (AccountStore.Choice c : store.choices().values()) if (is(c.key())) m.put(c.key(), c.value());   // a row that names no setting of the service's (a later version's) is left alone
        Config.choose(m);
        synchronized (READ_AT) { READ_AT.put(store, n); }
        return n;
    }

    /**
     * One process's watch of the store: the number it last read the settings at (the start's read, when there was one) and whether the
     * store answered the last look. A look reads one row; the settings are read again only when that number moved.
     */
    static final class Watch {
        private final AccountStore store;
        private long at;
        private boolean failing;

        Watch(AccountStore store) throws IOException {
            this.store = store;
            Long was;
            synchronized (READ_AT) { was = READ_AT.get(store); }
            this.at = was != null ? was : store.choicesVersion();
        }

        /** One look: true when the settings were read again. A store that cannot be reached is said once, and the last values read hold until it answers. */
        boolean look() {
            try {
                boolean moved = store.choicesVersion() != at;
                if (moved) at = read(store);
                if (failing) LOG.info("The service's store answers again; its settings are read from it as before.");
                failing = false;
                return moved;
            } catch (IOException | RuntimeException e) {
                if (!failing) LOG.warn("The service's settings could not be read from its store; the last ones read hold: {}", e.getMessage());
                failing = true;
                return false;
            }
        }
    }

    /**
     * A service stopped in a process that goes on (a test's): what it read from its store is forgotten, so the next service there starts
     * from its own store and settings. A process that ends with its service forgets it anyway.
     */
    static void stopped(AccountStore store) {
        boolean read;
        synchronized (READ_AT) { read = READ_AT.remove(store) != null; }
        if (read) Config.choose(Map.of());
    }

    /** Each process's watch on a thread of its own, a look every few seconds, so a change made anywhere holds here within seconds. */
    static Thread watching(AccountStore store) throws IOException {
        Watch w = new Watch(store);
        return Thread.ofPlatform().daemon().name("service-choices").start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try { Thread.sleep(EVERY_MS); } catch (InterruptedException e) { return; }
                w.look();
            }
        });
    }

    // ---- the first start of a process with this version, and every start after ----

    /**
     * What this machine's environment and settings file set of the service's settings, each taken into the store where it has no word for
     * it yet (said in the log, by name, and in the audit log), so that from the first start of this version one value holds everywhere. A
     * value the store has already is left as it is: of two processes starting together, the first one's values stand. The keys taken in.
     */
    static List<String> takeIn(AccountStore store) throws IOException {
        Map<String, String> bring = new TreeMap<>();
        Map<String, Boolean> fromEnvironment = new TreeMap<>();
        for (String key : ownKeys()) {
            Config.Own o = Config.own(key);
            if (o == null || o.value().isBlank()) continue;
            Settings.Setting s = Settings.named(key);
            String why = s != null ? Settings.refuse(s, o.value()) : "";
            if (why.isEmpty()) why = refusePassword(key, o.value());
            if (!why.isEmpty()) { LOG.warn("The setting {} that this machine's {} sets is not taken into the service's store: {} This machine goes by it until it is set for the whole service.", name(key), o.environment() ? "environment" : "settings file", why); continue; }
            bring.put(key, written(key, o.value()));
            fromEnvironment.put(key, o.environment());
        }
        List<String> taken = store.chooseWhereNone(bring, AccountActs.By.service().actor());
        for (String key : taken) {
            boolean env = fromEnvironment.getOrDefault(key, false);
            LOG.info("The setting {} that this machine's {} sets is now the whole service's, kept in its store.", name(key), env ? "environment" : "settings file");
            AccountActs.audit(store, AccountActs.By.service(), ACT, "", "", AccountActs.detail().put("setting", name(key)).put("before", "").put("after", shown(key, bring.get(key))).put("taken_from", env ? "environment" : "file"));
        }
        return taken;
    }

    /** The keys of the service's settings this machine's environment or settings file may set: every name, and the families' keys found in either. */
    private static Set<String> ownKeys() {
        Set<String> keys = new LinkedHashSet<>(NAMES);
        Set<String> found = new TreeSet<>();
        for (String prefix : List.of(ModelEntries.PREFIX, Settings.SEARCH_PRICE)) {
            found.addAll(Config.storedWithPrefix(prefix).keySet());
            for (String k : System.getenv().keySet()) if (k.startsWith(prefix)) found.add(k);
        }
        for (String k : found) if (is(k)) keys.add(k);
        return keys;
    }

    /** What a process of the service does at its start: this machine's values taken in where the store has none, then the store's read (what it overrules, serve's lines say). */
    static void atStart(AccountStore store) throws IOException {
        takeIn(store);
        read(store);
    }

    /**
     * Each of the service's settings that this machine's environment or settings file sets otherwise than the store: one sentence each,
     * for status and for the log at a start. Empty when they agree, or when this process read nothing from the store.
     */
    static List<String> overruled() {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : Config.chosen().entrySet()) {
            Config.Own o = Config.own(e.getKey());
            if (o == null || o.value().isBlank()) continue;
            String mine = written(e.getKey(), o.value()), theirs = e.getValue();
            if (same(e.getKey(), mine, theirs)) continue;
            out.add(name(e.getKey()) + ": this machine's " + (o.environment() ? "environment" : "settings file") + " says " + shown(e.getKey(), mine) + ", and the whole service's setting, "
                    + (theirs.isBlank() ? "unset" : shown(e.getKey(), theirs)) + ", holds. researchzosho settings set " + name(e.getKey()) + " changes it for the service.");
        }
        return out;
    }

    /**
     * Each of the service's settings that this machine's environment or settings file sets and the store has no word for: what a node says
     * at its start. A node brings nothing into the store (a service's process does), so it goes by these alone, and says so.
     */
    static List<String> ownOnly() {
        List<String> out = new ArrayList<>();
        for (String key : ownKeys()) {
            if (Config.chosen().containsKey(key)) continue;
            Config.Own o = Config.own(key);
            String goesBy = Config.explicit(key);
            if (o == null || o.value().isBlank() || goesBy == null || !same(key, goesBy, o.value())) continue;   // what the service hands its nodes otherwise holds
            out.add(name(key) + ": this machine's " + (o.environment() ? "environment" : "settings file") + " says " + shown(key, o.value().strip()) + ", and the whole service has no value of its own, so this machine goes by it. researchzosho settings set "
                    + name(key) + " on the service makes it the whole service's.");
        }
        return out;
    }

    private static boolean same(String key, String a, String b) {
        if (key.endsWith("_DRIVE")) return Config.driveBase(a).equals(Config.driveBase(b));
        return a.strip().equalsIgnoreCase(b.strip());
    }

    // ---- writing ----

    /** What the audit log calls a change of one of the service's settings. */
    static final String ACT = "setting_changed";

    /** A change asked for: done (with the value before and after, as they may be shown), or refused with the reason in a sentence. */
    record Change(boolean done, String key, String name, String before, String after, String said) {
        static Change refused(String said) { return new Change(false, "", "", "", "", said); }
    }

    /**
     * One setting of the service changed by name, as a person or a program of whoever runs the service asks it ({@code by}: who, and how):
     * the one place the operator's page, and an assistant that runs the service later, change one through. The same checks as settings set;
     * a blank value unsets it, and the default holds. Written to the store, said in the audit log, and gone by in this process at once.
     */
    static Change change(AccountStore store, String name, String value, AccountActs.By by) { return change(store, name, value, by, null); }

    /** The same, with more for the audit log's entry ({@code more}: the chat's mark, 0.8.12); null for nothing more. */
    static Change change(AccountStore store, String name, String value, AccountActs.By by, ObjectNode more) {
        Change checked = preview(name, value);
        if (!checked.said().isEmpty()) return checked;
        Settings.Setting s = Settings.named(checked.key());
        try {
            String w = checked.after(), before = keep(store, s.key(), w, by, more);
            return new Change(true, s.key(), s.shortName(), shown(s.key(), before), shown(s.key(), w), said(s.shortName(), w));
        } catch (IOException e) { return Change.refused("The service's store could not be written, so " + s.shortName() + " is as it was: " + e.getMessage()); }
    }

    /**
     * A change looked at and nothing written (0.8.12, the chat prepares one this way): the same checks as {@link #change}, and the value this
     * process goes by now beside the value as it would be kept, both as they are kept ({@code before} "" for the default). Refused, the reason.
     */
    static Change preview(String name, String value) {
        Settings.Setting s = Settings.named(name);
        if (s == null) return Change.refused("No setting is named " + name + ".");
        if (s.kind() == Settings.Kind.secret || ServiceSettings.secret(s.key())) return Change.refused(s.shortName() + " is a key, and a key stays in each machine's own settings file: it never goes into the service's store.");
        if (!is(s.key())) return Change.refused(s.shortName() + " is a setting of each machine, kept in its own settings file: researchzosho settings set " + s.shortName() + " <value> on that machine.");
        String v = value == null ? "" : value;
        if (CommandValue.fileForm(v)) return Change.refused(CommandValue.onlyOnTheCommandLine("researchzosho settings set " + s.shortName() + " --file <path>"));
        String why = Settings.refuse(s, v);
        if (why.isEmpty()) why = refusePassword(s.key(), v);
        if (!why.isEmpty()) return Change.refused(why);
        String now = Config.get(s.key());
        return new Change(false, s.key(), s.shortName(), now == null ? "" : now.strip(), written(s.key(), v), "");
    }

    /** The sentence a change done is told by: that it holds for the whole service. */
    static String said(String name, String written) {
        Settings.Setting s = Settings.named(name);
        return (written.isBlank() ? name + " is unset for the whole service, and its default holds" : name + " is set for the whole service") + ": every process of it goes by it within seconds."
                + HouseRules.fromItsNextStart(s == null ? "" : s.key());
    }

    /**
     * A value already checked written to the store (a blank one unsets it), said in the audit log once with what it was before and who changed
     * it how, and gone by in this process at once. The value before, "" when there was none; nothing is written when it is already so.
     */
    static String keep(AccountStore store, String key, String value, AccountActs.By by) throws IOException { return keep(store, key, value, by, null); }

    /** The same, with more for the audit log's entry; null for nothing more. */
    static String keep(AccountStore store, String key, String value, AccountActs.By by, ObjectNode more) throws IOException {
        String why = refusePassword(key, value);
        if (!why.isEmpty()) throw new IOException(why);
        AccountStore.Choice now = store.choices().get(key);
        if (now != null && now.value().equals(value)) return value;
        String before = store.choose(key, value, by.actor());
        ObjectNode d = AccountActs.detail().put("setting", name(key)).put("before", shown(key, before)).put("after", shown(key, value));
        if (more != null) d.setAll(more);
        AccountActs.audit(store, by, ACT, "", "", d);
        Map<String, String> m = new TreeMap<>(Config.chosen());
        m.put(key, value);
        Config.choose(m);
        return before == null ? "" : before;
    }

    // ---- a command on a machine with accounts on ----

    /** What a command holds while it runs: the store, its settings read, and the writes of them sent there. Closing gives every write back to the file. */
    static final class Held implements AutoCloseable {
        private final AccountStore store;
        private final boolean installed;
        private int written;
        private Held(AccountStore store, boolean installed) { this.store = store; this.installed = installed; }
        /** Whether this command wrote a setting of the service's into its store. */
        boolean wrote() { return written > 0; }
        @Override public void close() {
            if (!installed) return;
            Config.route(null);
            Config.choose(Map.of());
            if (store != null) store.close();
            if (HELD == this) HELD = null;
        }
    }

    private static final Held NONE = new Held(null, false);
    private static volatile Held HELD;

    /**
     * For {@code settings}, {@code models}, {@code status} and {@code accounts} on a machine where accounts are on: the service's settings read from its store,
     * and a write of one of them sent there instead of this machine's file. A store that cannot be reached is said; then a write of one of
     * them is refused, never written to the file, where the store would overrule it. Nothing for any other command, and nothing at all with
     * accounts off.
     */
    static Held forCommand(String[] args) {
        if (args.length < 2 || !Set.of("settings", "models", "status", "accounts").contains(args[1]) || Remote.connected() || Hosted.any() || !AccountService.on()) return NONE;
        String op = args.length > 2 ? args[2].toLowerCase(Locale.ROOT) : "";
        boolean writes = args[1].equals("settings") ? op.equals("set") || op.equals("unset") : args[1].equals("models") && Set.of("add", "set", "remove").contains(op);
        AccountStore store = null;
        String unreachable = null;
        try {
            Path file = fileStore();
            if (file != null && !Files.exists(file) && !writes) return NONE;   // a service that never started has no store yet, and a look makes none
            store = AccountService.openStore();
            read(store);
        } catch (IOException | RuntimeException e) {
            if (store != null) store.close();
            store = null;
            unreachable = e.getMessage();
            System.err.println("The service's store could not be reached, so this command goes by this machine's own settings file: " + unreachable);
        }
        Held h = new Held(store, true);
        AccountStore s = store;
        String gone = unreachable;
        Config.route(new Config.Router() {
            @Override public boolean takes(String key) { return is(key); }
            @Override public void write(String key, String value) throws IOException {
                if (s == null) throw new IOException("The service's store could not be reached, so " + name(key) + " was not changed: it is the whole service's, kept in its store. (" + gone + ")");
                keep(s, key, value, AccountActs.By.cli());
                h.written++;
            }
        });
        HELD = h;
        return h;
    }

    /** The store's file when the store is a file on this machine; null for a PostgreSQL address. */
    private static Path fileStore() {
        String s = Config.get(AccountService.STORE);
        if (s != null && !s.isBlank()) { String w = s.strip(); return AccountStore.onServer(w) ? null : Path.of(w); }
        return AccountService.root().resolve("accounts.db");
    }

    /** The sentence a command adds after a write it sent to the store; "" when it wrote none there. */
    static String heldSaid() {
        Held h = HELD;
        return h != null && h.wrote() ? " This holds for the whole service: every process of it goes by it within seconds." : "";
    }

    /** Whether this command reads and writes the whole service's settings in its store. */
    static boolean held() { Held h = HELD; return h != null && h.installed; }

    /** Whether a setting is written to the service's store in this command. */
    static boolean routed(String key) { return held() && is(key); }

    /**
     * What settings adds after a setting in this command: the whole service's, or the whole service's that only this machine's file or
     * environment sets for now (a start of the service, or settings set, puts it in the store); "" for this machine's own.
     */
    static String marker(String key) {
        if (!routed(key)) return "";
        Config.Own o = Config.chosen().containsKey(key) ? null : Config.own(key);
        return o == null || o.value().isBlank() ? "  (the whole service's)" : "  (the whole service's, from this machine's " + (o.environment() ? "environment" : "settings file") + " for now)";
    }
}
