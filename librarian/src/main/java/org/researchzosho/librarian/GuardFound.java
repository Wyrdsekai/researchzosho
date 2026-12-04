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
 * which passes {@code /guard} on to the model server there.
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

    /** The helpers machine's guard, when it serves one; a test gives its own ({@link Helpers#address}, with the helpers' own bounds). */
    static volatile Supplier<String> HELPERS = () -> Helpers.address(Helpers.Helper.GUARD);

    /** Whether a model server is another machine of the person's own network, which may be asked; a test names its stand-in one. */
    static volatile Predicate<String> ANOTHER_MACHINE = base -> {
        String host;
        try { host = URI.create(base).getHost(); } catch (IllegalArgumentException e) { return false; }
        if (host == null) return false;
        host = host.replaceAll("^\\[|]$", "").toLowerCase(Locale.ROOT);
        return !Helpers.loopbackHost(host) && Helpers.personsMachine(host);
    };

    /** What each look found, by its key (a server's address, or {@link #HELPERS_KEY}): when, and the guard's address there or "" for none. */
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

    private static PageGuard.Found find(String drive, boolean now) {
        String own = Config.get("RESEARCHZOSHO_DRIVE");
        String run = base(drive == null || drive.isBlank() ? own : drive), lib = base(own);
        for (String b : run != null && run.equals(lib) ? new String[]{run} : new String[]{run, lib}) {
            if (b == null) continue;
            if (b.equals(ModelServer.URL)) { if (hasEntry()) return new PageGuard.Found(b, PageGuard.FOUND_MODEL, ON_MODEL_SERVER, null); continue; }
            if (ModelsAwake.hosted(b) || !ANOTHER_MACHINE.test(b)) continue;   // a hosted service, or a server of this machine not this program's: never asked
            String at = known(b, now, () -> { ModelServer.Served s = LIST.apply(b); return s != null && s.ids().contains(PageGuard.FOUND_MODEL) ? b : ""; });
            if (!at.isEmpty()) return new PageGuard.Found(at, PageGuard.FOUND_MODEL, ON_MODEL_SERVER, null);
        }
        if (hasEntry()) return new PageGuard.Found(ModelServer.URL, PageGuard.FOUND_MODEL, ON_THIS_MACHINE, null);
        String at = known(HELPERS_KEY, now, () -> { String a = HELPERS.get(); return a == null ? "" : a; });
        if (at.isEmpty()) return null;
        String secret = Config.get(Helpers.SECRET_NAME, "").strip();
        return new PageGuard.Found(at, PageGuard.FOUND_MODEL, ON_HELPERS, secret.isEmpty() ? null : secret);
    }

    /**
     * What the look {@code key} found: the guard's address, or "" for none. A look not made yet, or older than {@link #KEPT_MS}, is made:
     * in the background, while the last one's answer (none, when there was none) stands; or here, when {@code now}. Any failure of the
     * look is none.
     */
    static String known(String key, boolean now, Supplier<String> look) {
        Object[] kept = LOOKED.get(key);
        if (kept != null && NOW.getAsLong() - (long) kept[0] < KEPT_MS) return (String) kept[1];
        long generation = GENERATION.get();
        Runnable made = () -> {
            String at;
            try { at = look.get(); } catch (RuntimeException e) { at = ""; }
            if (GENERATION.get() == generation) LOOKED.put(key, new Object[]{NOW.getAsLong(), at == null ? "" : at});
        };
        if (now) { made.run(); Object[] got = LOOKED.get(key); return got == null ? "" : (String) got[1]; }
        // the look's place is taken before it starts, and the look itself gives it up when it ends: a look that ends at once (nothing to
        // ask) never changes the map inside its own putting (until 2026-12-03 that threw, and left its key held for as long as the program ran)
        String under = key + "#" + generation;
        CompletableFuture<Void> mine = new CompletableFuture<>();
        if (UNDER_WAY.putIfAbsent(under, mine) == null)
            Thread.ofVirtual().name("guard-look").start(() -> { try { made.run(); } finally { UNDER_WAY.remove(under, mine); mine.complete(null); } });
        return kept == null ? "" : (String) kept[1];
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
