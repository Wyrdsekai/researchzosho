package org.researchzosho.librarian;

import org.researchzosho.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

/**
 * Callers with no account (0.8.7): when the service gives free calls ({@code accounts_free on}), a request with no key and no session is
 * not refused outright. It runs in one shared library that keeps nothing, kept by one built-in account, the guest, which nobody signs in
 * as. Such a caller may use the tools that keep nothing ({@code accounts_free_tools}: the quick answer, unless the draft check is named
 * too) and nothing else, as many times as {@code limit.free} lets one address and {@code limit.free_total} lets every address together, in
 * any 24 hours, and within the guest's day's dollars ({@code accounts caps --free}). Off unless turned on, and then every answer of the
 * service is what it was.
 *
 * <p>The service's door sends such a request on with a statement of its own kind ({@link Statement#FREE}) that names the free tools, the
 * caller's address as the service counts it, and where to sign in; the library reads what is free from that statement and from nothing
 * else. A call is counted when its use starts at the service, never at the door: a call refused for its arguments, a list of the tools or
 * an MCP greeting costs nothing.
 */
final class FreeCalls {
    private FreeCalls() { }

    private static final Logger LOG = LoggerFactory.getLogger(FreeCalls.class);

    /** The settings: whether callers with no account get free calls, and which tools they may use. */
    static final String SETTING = "RESEARCHZOSHO_ACCOUNTS_FREE", TOOLS = "RESEARCHZOSHO_ACCOUNTS_FREE_TOOLS";
    /** The tools that keep nothing: the only ones a caller with no account may be given. */
    static final List<String> KEEP_NOTHING = List.of("library_quick", "library_verify");
    /** The free tools when the setting names none. */
    static final List<String> UNSET_TOOLS = List.of("library_quick");
    /** The caller with no account as a library knows it: an id no account has (an account's is "a" and hex), its name, its runtime. */
    static final String DID = Hosted.DID + "free", NAME = "a caller with no account", RUNTIME = "free";
    /** The guest's name, wherever accounts are listed. */
    static final String GUEST_NAME = "Callers with no account";
    /** The wait a free call is told when what refused it has no wait of its own (other free calls in flight, a job's own limit): two minutes, longer than a free call takes. */
    static final long BUSY_S = 120;
    /** The keys its counts are kept under in the store: an address's (by its mark, never the address itself), and every address's together. */
    static final String ADDRESS_KEY = "free|addr|", POOL_KEY = "free_total|all";

    /** Whether the service gives free calls: the setting, read live, on only when it says on. */
    static boolean on() { String v = Config.live(SETTING); return v != null && v.strip().equalsIgnoreCase("on"); }

    private static final Map<String, Boolean> WARNED = new ConcurrentHashMap<>();

    /** The tools a caller with no account may use, as the setting names them now; library_quick when it names none, or when it cannot be read (said once). */
    static List<String> tools() {
        String v = Config.live(TOOLS);
        if (v == null || v.isBlank()) return UNSET_TOOLS;
        List<String> t = parse(v);
        if (t != null) return t;
        if (WARNED.putIfAbsent(v.strip(), Boolean.TRUE) == null) LOG.warn("The setting accounts_free_tools reads \"{}\", which names a tool that keeps something or none at all; library_quick holds.", v.strip());
        return UNSET_TOOLS;
    }

    /** The tools a value names, in its order, each once; null when it names none, or one that is not a tool that keeps nothing. */
    static List<String> parse(String v) {
        List<String> out = new ArrayList<>();
        for (String w : (v == null ? "" : v).strip().toLowerCase(Locale.ROOT).split("[\\s,]+")) {
            if (w.isEmpty()) continue;
            if (!KEEP_NOTHING.contains(w)) return null;
            if (!out.contains(w)) out.add(w);
        }
        return out.isEmpty() ? null : out;
    }

    /** Why a value cannot be accounts_free_tools', in a sentence; "" when it can. */
    static String refuseTools(String shortName, String v) {
        if (v == null || v.isBlank() || parse(v) != null) return "";
        return shortName + " names the tools a caller with no account may use: library_quick, library_verify, or both with a comma. Those two keep nothing; no other tool can be given.";
    }

    /** The protocol's route of a tool: library_quick at /v1/quick. */
    static String route(String tool) { return "/v1/" + tool.substring("library_".length()); }

    /**
     * Whether a request of a caller with no account goes on: a POST to a free tool's route, or anything at either MCP address, /rpc or the
     * agents' /mcp (its own door decides there, and /mcp lists and takes only the free tools that are also the agents').
     */
    static boolean opens(List<String> tools, String method, String path) {
        if ("/rpc".equals(path) || AgentTools.PATH.equals(path)) return true;
        if (!"POST".equals(method)) return false;
        for (String t : tools) if (path.equals(route(t))) return true;
        return false;
    }

    // ---- what a caller with no account is told ----

    static final String NEEDS_ACCOUNT = "That needs an account. Sign in at {0}, or send a key a signed-in person made: Authorization: Bearer rz_… Without an account this service answers: {1}.";
    static final String ADDRESS_USED = "This address has used its free calls. Sign in at {0} to go on, or ask again in {1}.";
    static final String POOL_USED = "This service has given all its free calls for now. Sign in at {0} to go on, or ask again in {1}.";
    static final String OWN_MODEL = "A caller with no account is answered by this service's own model. Leave out model, or sign in at {0}.";
    /** The offer of a research run, to a caller with no account; in English, as the offer's own sentence is ({@link QuickAnswer#DEEPER_SAID}). */
    static final String DEEPER_SAID = "A research run reads many more sources and checks every figure. It needs an account: sign in at {0}.";

    /** What a caller with no account is told of anything that is not a free tool. */
    static String needsAccount(String signIn, List<String> tools) { return Pages.t(NEEDS_ACCOUNT, signIn, String.join(", ", tools)); }
    /** What it is told when its address has used its free calls; {@code seconds} until one ages out. */
    static String addressSaid(String signIn, long seconds) { return Pages.t(ADDRESS_USED, signIn, RateLimits.in(seconds)); }
    /** What it is told when the service's free calls are given (their count, the day's dollars, or any other cap of the guest's). */
    static String poolSaid(String signIn, long seconds) { return Pages.t(POOL_USED, signIn, RateLimits.in(seconds)); }
    /** What it is told when it names a model. */
    static String ownModelSaid(String signIn) { return Pages.t(OWN_MODEL, signIn); }
    /** The offer of a research run's sentence. */
    static String deeperSaid(String signIn) { return DEEPER_SAID.replace("{0}", signIn); }

    /** Where people sign in: the address they reach the service at, and /login. */
    static String signIn(String address) { return address.strip().replaceAll("/+$", "") + "/login"; }

    /** The address the service listens on in this process (set when it starts): a node's gate says where to sign in by it when no setting names one. */
    static volatile String SELF;

    /** Where people sign in, where only the settings are at hand (a node's gate): accounts_address, else the service's own address. */
    static String signInHere() {
        String a = Config.get(AccountService.ADDRESS);
        if (a == null || a.isBlank()) { String self = SELF; a = AccountService.issuer(self == null ? "" : self); }
        return signIn(a);
    }

    /** The seconds until the next UTC day, when the day's dollars start again. */
    static long toNextDay(long now) { return Math.max(1, (AccountStore.dayStart(now) + 86_400_000L - now + 999) / 1000); }

    /** The seconds until the next UTC month, when a month's cap starts again. */
    static long toNextMonth(long now) {
        long next = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        return Math.max(1, (next - now + 999) / 1000);
    }

    // ---- the counts ----

    /** A free use asked for: the caller's address as counted (told to a spending plug-in), where to sign in, and the counts it takes once it may start. */
    record Asked(String address, String signIn, Take take) { }

    /** The counts of a free call taken: null when taken, else what the caller is told. */
    interface Take { String take() throws IOException; }

    /** The counts a free call takes, as the limits read now: the address's, then every address's (a limit that is off: none). */
    static List<AccountStore.Mark> marks(String addressMark, long now) {
        List<AccountStore.Mark> m = new ArrayList<>();
        RateLimits.Rule a = RateLimits.rule(RateLimits.Limit.FREE), p = RateLimits.rule(RateLimits.Limit.FREE_TOTAL);
        if (a != null) m.add(new AccountStore.Mark(ADDRESS_KEY + addressMark, now - a.periodMs(), a.n()));
        if (p != null) m.add(new AccountStore.Mark(POOL_KEY, now - p.periodMs(), p.n()));
        return m;
    }

    private static volatile long prunedAt;

    /** Why a free call from this address may not start now, as its caller is told: the address's count first, then the pool's; null when both let it. Counts nothing. */
    static String full(AccountStore store, String addressMark, String signIn) throws IOException {
        long now = System.currentTimeMillis();
        if (now - prunedAt >= 3_600_000L) { prunedAt = now; store.marksPrune(now - RateLimits.longest()); }   // older counts hold nothing back
        for (AccountStore.Mark m : marks(addressMark, now)) {
            List<Long> at = store.marks(m.key(), m.since());
            if (at.size() >= m.most()) return said(m, at, signIn, now);
        }
        return null;
    }

    /** The counts taken for a free call, in one step under the guest's row; when one is reached nothing is taken, and the caller is told which. */
    static String take(AccountStore store, String guest, String addressMark, String signIn) throws IOException {
        long now = System.currentTimeMillis();
        List<AccountStore.Mark> marks = marks(addressMark, now);
        String reached = store.takeMarks(guest, marks);
        if (reached == null) return null;
        for (AccountStore.Mark m : marks) if (m.key().equals(reached)) return said(m, store.marks(m.key(), m.since()), signIn, now);
        return poolSaid(signIn, BUSY_S);
    }

    /** The sentence of a count that is reached, with the wait until its oldest call in the window ages out. */
    private static String said(AccountStore.Mark m, List<Long> at, String signIn, long now) {
        long period = now - m.since();
        int i = (int) Math.max(0, Math.min(at.size() - 1, at.size() - m.most()));
        long seconds = at.isEmpty() ? 1 : Math.max(1, (at.get(i) + period - now + 999) / 1000);
        return m.key().startsWith(ADDRESS_KEY) ? addressSaid(signIn, seconds) : poolSaid(signIn, seconds);
    }

    // ---- the guest ----

    private static final Object MAKING = new Object();

    /**
     * The guest with its library, made when there is none: the first call with no account once free calls are on makes it. Null while
     * another process of the service makes its library.
     */
    static AccountStore.Guest guest(AccountStore store, Path root) throws IOException {
        AccountStore.Guest g = store.guest();
        if (g != null && !g.library().isEmpty()) return g;
        synchronized (MAKING) {
            g = store.guestNow();
            if (g == null) g = store.makeGuest(GUEST_NAME);
            if (!g.library().isEmpty()) return g;
            if (!store.takeGuestLibrary()) return null;   // another process makes it now
            AccountStore.Account a = store.account(g.account());
            AccountStore.Library lib = AccountService.newLibrary(store, root, a, GUEST_NAME);
            store.guestLibrary(lib.id());
            AccountActs.audit(store, AccountActs.By.service(), "account_made", g.account(), lib.id(), null);
            return store.guestNow();
        }
    }
}
