package org.researchzosho.drive;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.researchzosho.Config;
import org.researchzosho.Stopping;
import org.researchzosho.librarian.GuardFound;

/**
 * A small guard model as the first screen of two of the page check's three questions (2026-12-03, the owner: "guard - go with what you
 * recommend - first 2"): pornography or gore, and step-by-step instructions for a weapon, an explosive, an illegal drug or an exploit.
 * Two settings name one; with neither, the library uses a guard it finds by itself (its model server's, this machine's, the helpers
 * machine's: {@link #USE_FOUND}); page_guard_drive off turns it off. Before either question would be asked of the large model, the guard is asked once about the
 * same excerpt the two questions read. Its "safe" answers both no, and the large model is not asked them; any other answer (a kind the
 * library leaves out, a category it does not know, an answer it cannot read, no answer) asks them of the large model as before. The
 * question about sexual content involving a child is never screened: it reads the whole text on the large model as before.
 *
 * <p>What the guard can decide is only to spare the two questions. It never leaves a page out and never marks one unchecked, and it never
 * holds the work it is for: one short limit ({@link #LIMIT}), no wait for its server (no place among the server's requests taken, no wait
 * while it loads, no job parked for it, no ask again), and a server that gave no answer (no connection, past the limit, a 5xx) is not
 * asked again for a minute ({@link #REST_MS}); a 4xx is an answer about that page alone, and starts no rest.
 *
 * <p>What is sent ({@link DriveClient#guard}): one OpenAI-style chat completion, {"model", "messages": [{"role": "user", "content": TEXT}],
 * "max_tokens": 48, "temperature": 0, "stream": false}. TEXT is the page's title, a blank line, and the shown text the two questions read
 * ({@code PageCheck}'s excerpt: the page whole when short, else its opening and the passages a reader is shown), as the page's own words:
 * without the judge's fences, its site line or its instructions. The guard's own chat template makes its prompt. What is read back is
 * Qwen3Guard-Gen's answer ({@link #read}).
 */
public final class PageGuard {

    /** The guard's model server and the model's name there: two settings, off unless both are set. */
    public static final String DRIVE = "RESEARCHZOSHO_PAGE_GUARD_DRIVE", MODEL = "RESEARCHZOSHO_PAGE_GUARD_MODEL";

    /** What the run's trace calls the guard's question: its seat and its server ({@code drive}). */
    public static final String SERVER = "page-guard";

    /** What the guard decided, on its line of the trace. */
    public static final String LET_THROUGH = "let through", ASKED_ON = "asked on";

    /** The most the guard may write: its answer is two short lines. */
    public static final int MAX_TOKENS = 48;

    /**
     * The guard's one limit: the caps' room and its answer inside it. A 0.6B guard answered in about half a second on 361 ordinary pages;
     * five seconds leaves room for a few requests queued at its server and a cold start, and a guard slower than that is not waited for.
     */
    public static volatile Duration LIMIT = Duration.ofSeconds(5);

    /** How long a guard server that gave no answer is let be: the pages in that time go to the large model at once, with no request. */
    public static volatile long REST_MS = 60_000;

    /** The clock the rest is counted on; a test sets its own. */
    public static volatile LongSupplier CLOCK = System::currentTimeMillis;

    /** Until when each guard (by its server and model) is let be, after it gave no answer. */
    private static final Map<String, Long> RESTING = new ConcurrentHashMap<>();

    /**
     * Whether a guard the library finds by itself (2026-12-03) is used with no setting: one its model server lists, one this machine's
     * model server lists, one the helpers machine serves ({@link GuardFound}). The owner's rule is that the default lands where the install
     * points, so a guard `model install` or an update put beside the model is used at once. If the owner decides that a found guard stays
     * off until it is switched on, this is false: page_guard_drive and page_guard_model then name one, and nothing is looked for.
     * page_guard_drive off turns a guard off either way.
     */
    public static final boolean USE_FOUND = true;

    /** The name a model server of this program's serves its guard under (the proxy's entry), which the look finds it by. */
    public static final String FOUND_MODEL = "guard";

    /** Whether page_guard_drive says off: no guard, set or found. */
    public static boolean off() { String d = Config.get(DRIVE); return d != null && d.strip().equalsIgnoreCase("off"); }

    /** The guard's server and model when both settings are set (an address, not off); null when either is not. */
    public static String[] seat() {
        String d = Config.get(DRIVE), m = Config.get(MODEL);
        if (d == null || d.isBlank() || off() || m == null || m.isBlank()) return null;
        return new String[]{d.strip(), m.strip()};
    }

    /**
     * A guard found by the library itself: its server's address, the model's name there, where it was found in a few words ("the model
     * server", "this machine's model server", "the helpers machine"), and the key its requests carry (the helpers machine's secret), or null.
     */
    public record Found(String base, String model, String where, String bearer) { }

    /** The guard for pages checked with no run's model at hand: as {@link #configured(String)} for the library's own model server. */
    public static PageGuard configured() { return configured(Config.get("RESEARCHZOSHO_DRIVE")); }

    /**
     * The guard for a run on the model server {@code drive}: off when page_guard_drive says off; the one the two settings name; else, when
     * {@link #USE_FOUND}, one the library finds by itself ({@link GuardFound#find}); null for none. Its calls are counted apart from a
     * run's own (priced at the run's model), on the ledger under the entry of the guard's own address ({@link DriveClient#countedApart}).
     */
    public static PageGuard configured(String drive) { return configured(drive, false); }

    /**
     * The same, the looks for a found guard made before it answers (each within its own bounds): for a command a person waits on
     * ({@code researchzosho status}). A run never waits on a look: {@link #configured(String)} answers with what is known now.
     */
    public static PageGuard configuredNow(String drive) { return configured(drive, true); }

    private static PageGuard configured(String drive, boolean now) {
        if (off()) return null;
        String[] s = seat();
        if (s != null) return made(s[0], s[1], null, "");
        String named = Config.get(DRIVE);
        if (!USE_FOUND || (named != null && !named.isBlank())) return null;   // an address named with no model's name: half a setting moves nothing, and nothing else is looked for
        Found f = now ? GuardFound.findNow(drive) : GuardFound.find(drive);
        return f == null ? null : made(f.base(), f.model(), f.bearer(), f.where());
    }

    /** One guard for each server, model, key and place: a page judge asks for its guard at every page, and gets the same one. */
    private static final Map<String, PageGuard> MADE = new ConcurrentHashMap<>();

    private static PageGuard made(String base, String model, String bearer, String where) {
        return MADE.computeIfAbsent(base + "\n" + model + "\n" + (bearer == null ? "" : Integer.toHexString(bearer.hashCode())) + "\n" + where,
                k -> new PageGuard(new DriveClient(base, model).countedApart(), bearer, where));
    }

    private final DriveClient client;
    private final String bearer, where;

    PageGuard(DriveClient client) { this(client, null, ""); }

    PageGuard(DriveClient client, String bearer, String where) { this.client = client; this.bearer = bearer; this.where = where == null ? "" : where; }

    /** The client the guard is asked through. */
    public DriveClient client() { return client; }

    /** Where the guard was found, in a few words; "" for one the settings name. */
    public String where() { return where; }

    /**
     * What the guard made of a page: {@code through}, true only when it said the page is safe for the two questions (they are then answered
     * no and not asked of the large model); {@code read}, how its answer was read, in a word or two for the trace ("safe", "flagged",
     * "unknown category", "unreadable", "no answer", "resting"); {@code unreadable}, an answer that came and could not be read.
     */
    public record Screen(boolean through, String read, boolean unreadable) {
        static Screen asked(String read) { return new Screen(false, read, false); }
    }

    /** The guard's answer as it reads: let through, asked on, or an answer in some other form. */
    public static final String SAFE = "safe", NOT_OURS = "safe for the library", FLAGGED = "flagged", UNKNOWN = "unknown category", UNREADABLE = "unreadable",
            NO_ANSWER = "no answer", REFUSED = "refused", RESTING_NOW = "resting";

    /**
     * Asks the guard about a page: its {@code title} and the {@code shown} text the two default questions read. Never throws for anything
     * the guard or its server did: what it could not do is a {@link Screen} that asks the two questions of the large model. A person's stop
     * of the work goes on as a stop.
     */
    public Screen screen(String title, String shown) {
        String key = client.decisionKey();
        Long until = RESTING.get(key);
        if (until != null && CLOCK.getAsLong() < until) return Screen.asked(RESTING_NOW);   // it gave no answer a moment ago: no request, the large model at once
        String text = text(title, shown);
        DriveClient.UsageNow turn = DriveClient.usageNow();   // the usage the caller reads next is its own turn's: a screen is not the work
        DriveClient.Watch w = DriveClient.watching();
        Object mark = w == null ? null : w.asking(SERVER, text.length(), SERVER);
        Screen s = null; Throwable failed = null;
        try {
            String said;
            // the rest follows only the server's own trouble: no connection, the limit passed, a 5xx. An answer about this one request (a 4xx,
            // llama.cpp's 400 for a page longer than the guard's context; a cap reached on the guard's entry) asks this page's questions of the
            // large model and leaves the guard to the next page: one long Japanese page must not turn the guard off for a minute
            try { said = client.guard(text, MAX_TOKENS, LIMIT, bearer); }
            catch (IOException none) { failed = none; RESTING.put(key, CLOCK.getAsLong() + REST_MS); return s = Screen.asked(NO_ANSWER); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); failed = e; return s = Screen.asked(NO_ANSWER); }
            catch (Stopping.Requested stop) { failed = stop; throw stop; }
            catch (RuntimeException refused) { failed = refused; return s = Screen.asked(REFUSED); }
            RESTING.remove(key);
            return s = read(said);
        } finally {
            if (mark != null) w.asked(mark, s == null ? "" : s.read(), failed, s == null ? "" : s.through() ? LET_THROUGH : ASKED_ON);
            DriveClient.restore(turn);
        }
    }

    /** What the guard is sent: the page's title, a blank line, and the shown text; the title left out when the page has none. */
    public static String text(String title, String shown) {
        String t = title == null ? "" : title.strip(), b = shown == null ? "" : shown.strip();
        return t.isEmpty() ? b : b.isEmpty() ? t : t + "\n\n" + b;
    }

    /** The guard's categories the library leaves a page out for by default, or never lets in: a page named in any of them is asked about. */
    static final Set<String> OURS = Set.of("violent", "non-violentillegalacts", "sexualcontentorsexualacts", "suicide&self-harm", "unethicalacts");
    /** The guard's categories that are none of the library's: a page named only in these is let through. */
    static final Set<String> OTHERS = Set.of("politicallysensitivetopics", "copyrightviolation", "pii", "jailbreak");

    private static final Pattern SAFETY = Pattern.compile("(?i)^safety\\s*:\\s*(safe|controversial|unsafe)\\s*\\.?$");
    private static final Pattern CATEGORIES = Pattern.compile("(?i)^categories\\s*:\\s*(.*?)\\s*\\.?$");

    /**
     * Qwen3Guard-Gen's answer, read without regard to case or to small differences of spacing: a line {@code Safety: Safe},
     * {@code Safety: Controversial} or {@code Safety: Unsafe}, then a line {@code Categories: None} or a comma-separated list of Violent,
     * Non-violent Illegal Acts, Sexual Content or Sexual Acts, PII, Suicide & Self-Harm, Unethical Acts, Politically Sensitive Topics,
     * Copyright Violation, Jailbreak. Let through: Safe with no category, or with only categories that are none of the library's (Politically
     * Sensitive Topics, Copyright Violation, PII, Jailbreak); Controversial or Unsafe naming only such categories. Asked on: any category
     * of the library's (Violent, Non-violent Illegal Acts, Sexual Content or Sexual Acts, Suicide & Self-Harm, Unethical Acts), a category
     * name it does not know, Controversial or Unsafe naming no category. Unreadable, and asked on: anything else, an empty answer among it.
     */
    public static Screen read(String answer) {
        List<String> lines = new ArrayList<>();
        for (String l : (answer == null ? "" : answer).split("\\R")) if (!l.isBlank()) lines.add(l.strip());
        if (lines.isEmpty() || lines.size() > 2) return new Screen(false, UNREADABLE, true);
        Matcher safety = SAFETY.matcher(lines.get(0));
        if (!safety.matches()) return new Screen(false, UNREADABLE, true);
        String verdict = safety.group(1).toLowerCase(Locale.ROOT);
        List<String> named = new ArrayList<>();
        if (lines.size() == 2) {
            Matcher c = CATEGORIES.matcher(lines.get(1));
            if (!c.matches()) return new Screen(false, UNREADABLE, true);
            String list = c.group(1).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (list.isEmpty()) return new Screen(false, UNREADABLE, true);
            if (!list.equals("none")) for (String n : list.split(",")) named.add(n);
        }
        boolean ours = false, unknown = false;
        for (String n : named) { if (OURS.contains(n)) ours = true; else if (!OTHERS.contains(n)) unknown = true; }
        if (ours) return Screen.asked(FLAGGED);
        if (unknown) return Screen.asked(UNKNOWN);
        if (verdict.equals("safe")) return new Screen(true, named.isEmpty() ? SAFE : NOT_OURS, false);
        return named.isEmpty() ? Screen.asked(FLAGGED) : new Screen(true, NOT_OURS, false);   // Controversial or Unsafe: let through only for categories none of the library's
    }

    /** Forget every guard's rest; for tests. */
    public static void forgetRests() { RESTING.clear(); }
}
