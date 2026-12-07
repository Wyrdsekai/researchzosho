package org.researchzosho.librarian;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.researchzosho.Config;
import org.researchzosho.drive.PageGuard;

/**
 * A guard model the library finds by itself (2026-12-03), with no page_guard setting: the page check's first screen ({@link PageGuard}).
 * In this order, the first that has one wins: the model server of the run, then the library's own, when it is this machine's (its config
 * file names the guard: {@code model install} put it there) or another machine of the person's own network (its list of models names
 * {@link PageGuard#FOUND_MODEL}); this machine's model server beside a hosted model ({@code model install --guard}); the helpers machine,
 * which passes {@code /guard} on to the model server there, when it answers and lists the guard among what it serves.
 *
 * <p>{@link #account} is what is so of the library's guard (off, set, found, or none and what is known of why), which the three commands
 * that speak of it each say in their own place.
 *
 * <p>A look never waits on a server and never runs on a run's path: this machine's model server is read from its config file, with no
 * request; another machine and the helpers machine are asked in the background, at most once in five minutes each ({@link #KEPT_MS}),
 * and {@link #find} answers with what is known now. A server that hangs, refuses or answers nonsense is "no guard" until it answers. A
 * hosted service is never asked, and neither is a server of this machine other than this program's own. A run's page judge asks for the
 * guard at each page, so a guard found while the run goes is used from the next page on.
 */
public final class GuardFound {
    private GuardFound() { }

    /** Where a guard was found: beside the run's or the library's model, on this machine's model server, on the helpers machine. */
    public static final String ON_MODEL_SERVER = "model", ON_THIS_MACHINE = "here", ON_HELPERS = "helpers";

    /** How long a look is kept. */
    static final long KEPT_MS = 300_000;

    /** The clock of the looks; a test moves it. */
    static volatile LongSupplier NOW = System::currentTimeMillis;

    /** What a server lists; a test gives its own (the model server's own look, {@link ModelServer#servedAt}, bounded to seconds). */
    static volatile Function<String, ModelServer.Served> LIST = base -> ModelServer.servedAt.apply(base);

    /**
     * What one look found: the guard's address there ("" for none), and what the place said: it lists a guard, it answered and lists
     * none, it did not answer, or there was nothing to ask (no helpers machine; a look not made yet).
     */
    public record Seen(String at, String said) {
        public static final String LISTS = "lists", LISTS_NONE = "lists none", NO_ANSWER = "no answer", NOT_ASKED = "not asked";
        static Seen none(String said) { return new Seen("", said); }
    }

    /** The helpers machine's guard, when it serves one; a test gives its own ({@link #helpersLook}, with the helpers' own bounds). */
    static volatile Supplier<Seen> HELPERS = GuardFound::helpersLook;

    /**
     * The helpers machine's guard (2026-12-04): found only when that machine answers and lists the guard as one it serves. Until then this
     * was {@link Helpers#address}, which also names a machine that does not answer at all: right for the other helpers (the work says the
     * helper did not answer, rather than starting one here), wrong for the guard, whose address is the claim that a guard was found;
     * `status` said a guard screened the pages while that machine was down, and each page's first question went to it.
     */
    static Seen helpersLook() {
        String base = Helpers.base();
        if (base == null) return Seen.none(Seen.NOT_ASKED);
        Map<String, String> serves = Helpers.SERVES.apply(base);
        if (serves == null) return Seen.none(Seen.NO_ANSWER);
        return Helpers.serving(serves.get(Helpers.Helper.GUARD.path)) ? new Seen(base + "/" + Helpers.Helper.GUARD.path, Seen.LISTS) : Seen.none(Seen.LISTS_NONE);
    }

    /** Whether a model server is another machine of the person's own network, which may be asked; a test names its stand-in one. */
    static volatile Predicate<String> ANOTHER_MACHINE = base -> {
        String host;
        try { host = URI.create(base).getHost(); } catch (IllegalArgumentException e) { return false; }
        if (host == null) return false;
        host = host.replaceAll("^\\[|]$", "").toLowerCase(Locale.ROOT);
        return !Helpers.loopbackHost(host) && Helpers.personsMachine(host);
    };

    /** What each look found, by its key (a server's address, or {@link #HELPERS_KEY}): when, and what it saw there ({@link Seen}). */
    private static final Map<String, Object[]> LOOKED = new ConcurrentHashMap<>();
    /** The looks under way, by key and the forget they belong to: one at a time for each. */
    private static final Map<String, CompletableFuture<Void>> UNDER_WAY = new ConcurrentHashMap<>();
    private static final String HELPERS_KEY = "helpers";

    /**
     * Which forget the looks belong to: a look started before a {@link #forget} keeps nothing it finds afterwards, and the next look of
     * its key does not wait for it (2026-12-03: one such look's "none", written after the forget, was kept for five minutes).
     */
    private static final AtomicLong GENERATION = new AtomicLong();

    /** Forget every look, and every look under way; for tests, and for a command that just set a guard up. */
    public static void forget() { GENERATION.incrementAndGet(); LOOKED.clear(); UNDER_WAY.clear(); }

    /** The guard found for a run on {@code drive} (the library's own model server when blank), as known now; null when none is. Never waits. */
    public static PageGuard.Found find(String drive) { return find(drive, false); }

    /**
     * The same, the looks that are due made before it answers, each within its own bounds: for a command a person waits on
     * ({@code researchzosho status}), never for a run.
     */
    public static PageGuard.Found findNow(String drive) { return find(drive, true); }

    private static PageGuard.Found find(String drive, boolean now) { return look(drive, now).found(); }

    /**
     * What the looks for a run on {@code drive} found: the guard ({@code found}, null for none); and when none, the model server that was
     * asked over the network ({@code asked}, null when none was) with what it said, and what the helpers machine said.
     */
    record Looked(PageGuard.Found found, String asked, Seen model, Seen helpers) { }

    private static Looked look(String drive, boolean now) {
        String own = Config.get("RESEARCHZOSHO_DRIVE");
        String run = base(drive == null || drive.isBlank() ? own : drive), lib = base(own);
        String asked = null;
        Seen said = null;
        for (String b : run != null && run.equals(lib) ? new String[]{run} : new String[]{run, lib}) {
            if (b == null) continue;
            if (b.equals(ModelServer.URL)) { if (hasEntry()) return new Looked(new PageGuard.Found(b, PageGuard.FOUND_MODEL, ON_MODEL_SERVER, null), null, null, null); continue; }
            if (ModelsAwake.hosted(b) || !ANOTHER_MACHINE.test(b)) continue;   // a hosted service, or a server of this machine not this program's: never asked
            Seen s = known(b, now, () -> {
                ModelServer.Served listed = LIST.apply(b);
                return listed == null ? Seen.none(Seen.NO_ANSWER) : listed.ids().contains(PageGuard.FOUND_MODEL) ? new Seen(b, Seen.LISTS) : Seen.none(Seen.LISTS_NONE);
            });
            if (!s.at().isEmpty()) return new Looked(new PageGuard.Found(s.at(), PageGuard.FOUND_MODEL, ON_MODEL_SERVER, null), null, null, null);
            if (asked == null) { asked = b; said = s; }
        }
        if (hasEntry()) return new Looked(new PageGuard.Found(ModelServer.URL, PageGuard.FOUND_MODEL, ON_THIS_MACHINE, null), null, null, null);
        Seen h = known(HELPERS_KEY, now, () -> HELPERS.get());
        if (h.at().isEmpty()) return new Looked(null, asked, said, h);
        String secret = Config.get(Helpers.SECRET_NAME, "").strip();
        return new Looked(new PageGuard.Found(h.at(), PageGuard.FOUND_MODEL, ON_HELPERS, secret.isEmpty() ? null : secret), null, null, null);
    }

    /**
     * What the look {@code key} found ({@link Seen}: the guard's address, "" for none). A look not made yet, or older than {@link #KEPT_MS},
     * is made: in the background, while the last one's answer (none, when there was none) stands; or here, when {@code now}. Any failure of
     * the look is none, as a place that did not answer.
     */
    static Seen known(String key, boolean now, Supplier<Seen> look) {
        Object[] kept = LOOKED.get(key);
        if (kept != null && NOW.getAsLong() - (long) kept[0] < KEPT_MS) return (Seen) kept[1];
        long generation = GENERATION.get();
        Runnable made = () -> {
            Seen at;
            try { at = look.get(); } catch (RuntimeException e) { at = Seen.none(Seen.NO_ANSWER); }
            if (GENERATION.get() == generation) LOOKED.put(key, new Object[]{NOW.getAsLong(), at == null ? Seen.none(Seen.NOT_ASKED) : at});
        };
        if (now) { made.run(); Object[] got = LOOKED.get(key); return got == null ? Seen.none(Seen.NOT_ASKED) : (Seen) got[1]; }
        // the look's place is taken before it starts, and the look itself gives it up when it ends: a look that ends at once (nothing to
        // ask) never changes the map inside its own putting (until 2026-12-03 that threw, and left its key held for as long as the program ran)
        String under = key + "#" + generation;
        CompletableFuture<Void> mine = new CompletableFuture<>();
        if (UNDER_WAY.putIfAbsent(under, mine) == null)
            Thread.ofVirtual().name("guard-look").start(() -> { try { made.run(); } finally { UNDER_WAY.remove(under, mine); mine.complete(null); } });
        return kept == null ? Seen.none(Seen.NOT_ASKED) : (Seen) kept[1];
    }

    // ---- what is so of the library's guard, said by three commands (2026-12-04) ----

    /** The account's states: off by the setting, named by the two settings, found, none. */
    public static final String OFF = "off", SET = "set", FOUND = "found", NONE = "none";
    /** Why there is none: half a setting; this machine's model server, the library's, has no room or took it out; the library's model server lists none; a place did not answer. */
    public static final String HALF = "half", NO_ROOM = "no-room", TAKEN_OUT = "taken-out", LISTS_NONE = "lists none", NOT_KNOWN = "not known";

    /**
     * The library's guard as it stands: the one account that `researchzosho status`, `researchzosho model` and `researchzosho helpers
     * status` each say in their own place. Until 2026-12-04 each said something else (the library's guard; this machine's model server; the
     * helpers), none said which, and two of them ended in a statement about the library that was false.
     *
     * <p>{@code state}: {@link #OFF}; {@link #SET} (the guard {@code model} at {@code at}); {@link #FOUND} (at {@code at}, {@code where}:
     * {@link #ON_MODEL_SERVER}, {@link #ON_THIS_MACHINE} or {@link #ON_HELPERS}); {@link #NONE}, with {@code why}: {@link #HALF}
     * (page_guard_drive names {@code server} and page_guard_model no model), {@link #NO_ROOM} or {@link #TAKEN_OUT} (this machine's model
     * server recorded it, on {@code tried}, and it is the library's: its model is that server, or that server serves the guard alone),
     * {@link #LISTS_NONE} (the library's model server {@code server}, on another machine, answered and lists none), {@link #NOT_KNOWN} (a
     * place that could serve one did not answer: {@code server}, when {@code serverSilent}; the helpers machine {@code helpers}, when
     * {@code helpersSilent}), or "" (nothing is known of why). {@code here}: for none, this machine's own model server's reason for having
     * none ({@link #NO_ROOM}, {@link #TAKEN_OUT}) when it is not already {@code why}: a second fact, about this machine, not the library's
     * reason. {@code libraryHere}: the library's model is this machine's model server, or this machine serves the guard alone.
     */
    public record Account(String state, String where, String at, String model, String why, String server, boolean serverSilent,
                          String helpers, boolean helpersSilent, String here, String tried, boolean libraryHere) {
        static Account of(String state, String where, String at, String model, boolean libraryHere) { return new Account(state, where, at, model, "", "", false, "", false, "", "", libraryHere); }

        /** Whether the library's guard, or its having none, is this machine's model server's own: a guard at its address, or none with the library's model there. */
        public boolean thisMachines() {
            return (state.equals(FOUND) || state.equals(SET)) && ModelServer.URL.equals(Config.driveBase(at)) || state.equals(NONE) && libraryHere && !why.equals(HALF);
        }

        /** For {@link #NOT_KNOWN}, in the English of the model's and the helpers' status: what did not answer, and that whether it serves one is not known. */
        public String silentSaid() {
            if (serverSilent && helpersSilent) return "the model server at " + server + " and the helpers machine at " + helpers + " do not answer, so whether either serves one is not known";
            return serverSilent ? "the model server at " + server + " does not answer, so whether it serves one is not known"
                    : "the helpers machine at " + helpers + " does not answer, so whether it serves one is not known";
        }
    }

    /**
     * What is so of the library's guard now, for a command a person waits on: the looks that are due made now, each within its own bounds
     * (never for a run). Which guard is used is {@link #find}'s, unchanged; this only adds what is known of why there is none.
     */
    public static Account account() {
        String lib = base(Config.get("RESEARCHZOSHO_DRIVE"));
        boolean libraryHere = ModelServer.URL.equals(lib) || ModelServer.guardOnly();
        if (PageGuard.off()) return Account.of(OFF, "", "", "", libraryHere);
        String[] seat = PageGuard.seat();
        if (seat != null) return Account.of(SET, "", seat[0], seat[1], libraryHere);
        Map<String, String> recorded = ModelServer.guardState(ModelServer.dir());
        String own = ownReason(recorded), tried = own.isEmpty() ? "" : recorded.getOrDefault("guard_tried", "?");
        String named = Config.get(PageGuard.DRIVE);
        if (named != null && !named.isBlank()) return new Account(NONE, "", "", "", HALF, named.strip(), false, "", false, "", "", libraryHere);
        if (!PageGuard.USE_FOUND) return new Account(NONE, "", "", "", "", "", false, "", false, own, tried, libraryHere);
        Looked l = look(null, true);
        if (l.found() != null) return Account.of(FOUND, l.found().where(), Config.driveBase(l.found().base()), l.found().model(), libraryHere);
        boolean serverSilent = l.model() != null && l.model().said().equals(Seen.NO_ANSWER), helpersSilent = l.helpers() != null && l.helpers().said().equals(Seen.NO_ANSWER);
        String helpers = helpersSilent ? Objects.toString(Helpers.base(), "") : "";
        String why = serverSilent || helpersSilent ? NOT_KNOWN
                : l.model() != null && l.model().said().equals(Seen.LISTS_NONE) ? LISTS_NONE
                : libraryHere ? own : "";
        String here = why.equals(own) ? "" : own;
        return new Account(NONE, "", "", "", why, l.asked() == null ? "" : l.asked(), serverSilent, helpers, helpersSilent, here, tried, libraryHere);
    }

    /**
     * Why this machine's own model server has no guard, as it recorded it ({@link #NO_ROOM}, {@link #TAKEN_OUT}): only while there is such a
     * server (its config) and it has no guard in it; "" otherwise. Only this program records it, and never for another program's server.
     */
    static String ownReason(Map<String, String> recorded) {
        if (!Files.isRegularFile(ModelServer.dir().resolve("config.yaml")) || hasEntry()) return "";
        String g = recorded.getOrDefault("guard", "");
        return g.equals(NO_ROOM) || g.equals(TAKEN_OUT) ? g : "";
    }

    /** Waits for the looks under way, at most {@code most}: for tests, which read what a look found. Whether they all ended in time. */
    static boolean settle(Duration most) {
        List<CompletableFuture<Void>> all = new ArrayList<>(UNDER_WAY.values());
        try { CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(most.toMillis(), TimeUnit.MILLISECONDS); return true; } catch (Exception notInTime) { return false; }
    }

    /** Whether this machine's model server has a guard in its config ({@code model install} put it there), read from the file alone. */
    static boolean hasEntry() {
        try {
            Path cfg = ModelServer.dir().resolve("config.yaml");
            return Files.isRegularFile(cfg) && Files.readString(cfg, StandardCharsets.UTF_8).contains("\n  \"" + ModelServer.GUARD_NAME + "\":\n");
        } catch (Exception e) { return false; }
    }

    /** A drive as the server it names: its address without a trailing /v1; null for none. */
    static String base(String drive) { return drive == null || drive.isBlank() ? null : ModelsAwake.base(drive); }

    /** A drive as the server to ask over the network: another machine of the person's own network, never hosted; else null. */
    static String askable(String drive) {
        String b = base(drive);
        return b == null || ModelsAwake.hosted(b) || !ANOTHER_MACHINE.test(b) ? null : b;
    }
}
