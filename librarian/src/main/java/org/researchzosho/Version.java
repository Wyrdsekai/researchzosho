package org.researchzosho;

import org.researchzosho.librarian.AccountService;
import org.researchzosho.librarian.InstallCount;
import org.researchzosho.librarian.ProjectNotice;
import org.researchzosho.tools.Outbound;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/**
 * The release version: the jar's manifest says it; a run from the source tree says so instead. And the check for a newer release
 * (0.8.8): researchzosho.org first, GitHub when the site does not answer and once a week besides, at most once a day, never from a run
 * of the source tree, a library under an account service, a node of one, or an install whose updates are off.
 */
public final class Version {
    private Version() { }
    private static final HttpClient HTTP = Outbound.client(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    /** The site's own client: HTTP/1.1, so the request is the one line and the two headers the site's log shows; a redirect is not followed, so the id goes nowhere else. */
    private static final HttpClient SITE_HTTP = Outbound.client(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());

    public static String string() {
        String v = Version.class.getPackage() == null ? null : Version.class.getPackage().getImplementationVersion();
        if (v != null && !v.isBlank()) return v;
        String n = number();
        return n == null ? "dev (from the source tree)" : n + " (source tree)";
    }

    /** The version number alone: from the jar's manifest, else from the resource the build writes; null when neither says. */
    public static String number() {
        String v = Version.class.getPackage() == null ? null : Version.class.getPackage().getImplementationVersion();
        if (v != null && !v.isBlank()) return v.strip();
        try (InputStream in = Version.class.getResourceAsStream("/org/researchzosho/version.txt")) {
            if (in == null) return null;
            String r = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
            return r.isEmpty() ? null : r;
        } catch (IOException e) { return null; }
    }

    /** Whether this is a release build (a number), not a run from the source tree. */
    public static boolean isRelease() { return released(string()); }

    static boolean released(String v) { return v != null && v.matches("\\d+\\.\\d+\\.\\d+"); }

    static final String RELEASES = "https://api.github.com/repos/Wyrdsekai/researchzosho/releases/latest";
    /** Where the check asks first: a small file of the site, {"latest":"X.Y.Z"}. */
    public static final String SITE_LATEST = "https://researchzosho.org/v1/latest";
    static Path cache() { return Config.home().resolve("latest-version.txt"); }
    /** When this install last asked, beside the answer: so that no install asks more than once a day, across restarts too (0.8.8). */
    static Path checkFile() { return Config.home().resolve("version-check"); }
    /** The file a program holds locked while it makes the day's check, so two programs of one install never make it together. */
    static Path lockFile() { return Config.home().resolve("version-check.lock"); }
    /** One check at a time (0.8.4): two pages at once each started one. */
    private static final AtomicBoolean CHECKING = new AtomicBoolean();
    /** How long after a check nobody answered no other is made: an offline machine started one at every page. An hour, as a day is the usual wait. */
    static final long FAILED_WAIT_MS = 3_600_000;
    static final long DAY_MS = 24L * 3600 * 1000, WEEK_MS = 7 * DAY_MS;

    /** The wait after {@code failures} checks in a row that nobody answered well: an hour, two, four, eight, then a day (0.8.8). */
    static long backOff(int failures) { return failures <= 0 || failures >= 5 ? DAY_MS : FAILED_WAIT_MS << (failures - 1); }

    /**
     * This process's own last attempt, a floor in memory whatever the disk says (a full disk, a read-only folder): when it began, and how
     * many in a row had failed when it ended.
     */
    private static volatile long triedHere;
    private static volatile int failuresHere;
    /** Whether the check behind the pages may run in the background: a service's (whose life is long), never a command's that ends soon. */
    private static volatile boolean background;
    /** This install's own wait before the night's check, as this process last read or drew it; -1 before. */
    private static volatile long waitHere = -1;
    /** The thread of a process that makes its checks on its own; null when none runs. */
    private static volatile Thread onItsOwn;
    /** How a process that checks on its own waits: a test stands in a clock that moves. */
    public interface Sleeper { void sleep(long ms) throws InterruptedException; }
    static volatile Sleeper SLEEPER = Thread::sleep;
    /** How long after it began such a process first looks: its host's first questions are answered before it asks anything. */
    static volatile long FIRST_LOOK_MS = 10_000;
    static final long LOOK_MIN_MS = 60_000, LOOK_MAX_MS = 3_600_000;
    /** How long an update waits at most for the check that tells the site of it. */
    static final long UPDATE_CHECK_MS = 2_000;
    /** The automatic check itself, and the clock it is timed by; a test stands them in. */
    static volatile Supplier<String> LATEST = () -> ask(true);
    static volatile LongSupplier NOW = System::currentTimeMillis;
    /** The version the check says it runs; a test stands in a release. */
    static volatile Supplier<String> RUNNING = Version::string;
    /** The addresses asked; a test points them at stand-ins on the loopback. */
    static volatile String SITE = SITE_LATEST, GITHUB = RELEASES;
    private static volatile Thread checker, counting, noticing;
    /** Why this process makes no automatic check, set by a library's own process and by a node; null when it makes them. */
    private static volatile String held;
    /**
     * Whether the cache is refreshed at all. The suite turns it off for every test (NoLiveChecks): a test that makes a home of its own
     * started a check there, a request to GitHub from a test, and the answer was written into that home after the test had ended, while
     * its folder was being taken away (the public CI of 0.8.1; of 0.6.3 before it, when QuietHome was made for the tests that knew to call it).
     */
    static volatile boolean refreshes = true;

    /** The version the check says this is: the release's number, or the source tree's words. */
    public static String running() { return RUNNING.get(); }

    /** Whether what runs is a release (a number), as the check and the update see it. */
    public static boolean releaseRunning() { return released(RUNNING.get()); }

    /** A service: its pages start the day's check in the background. A command that ends soon starts none ({@link #checkAtTheEnd}). */
    public static void checksInTheBackground() { background = true; }

    /** Forgets what this process knew of its own checks, and that it is a service; for a test that plays another process or a restart. */
    static void forgetHere() { triedHere = 0; failuresHere = 0; background = false; waitHere = -1; stopOnItsOwn(); }

    /** Ends the checks a process makes on its own ({@link #checksOnItsOwn}); a test's, so none outlives it. */
    static void stopOnItsOwn() { Thread t = onItsOwn; onItsOwn = null; if (t != null) t.interrupt(); }

    /** Whether this process checks in the background (a service, the stdio MCP server); for a test. */
    static boolean inTheBackground() { return background; }

    /** A process that never checks: a library under an account service and a node of one (the service checks for them, with one id). */
    public static void noChecksHere(String why) { held = why; }

    /**
     * Why this process makes no automatic check for a newer version, in words for a person; null when it makes one. A run from the
     * source tree, a library under an account service or a node of one, updates turned off, and a machine that is a node of an account
     * service (its settings name the service and it is not the service) make none. Before 0.8.8 the check behind the pages ignored all
     * but the first, so each library under a service, whose updates are off, asked GitHub once a day.
     */
    public static String whyNoCheck() {
        if (!released(RUNNING.get())) return "this is a run from the source tree";
        String h = held;
        if (h != null) return h;
        if (Config.get("RESEARCHZOSHO_UPDATE", "check").strip().equalsIgnoreCase("off")) return "updates are off (researchzosho settings set update check turns the check on again)";
        String service = Config.get(AccountService.SERVICE);
        if (service != null && !service.isBlank() && !AccountService.on()) return "this machine is a node of an account service, which checks for it";
        return null;
    }

    /**
     * The latest released version, from a cache that a service refreshes in the background at most once a day; null until the first refresh
     * has happened. Never blocks the caller, never throws. In a command that ends soon nothing starts: a check cut off by the end of the
     * program asked for nothing it kept, and once wrote that it had (0.8.8).
     */
    public static String latestCached() {
        try {
            if (background && refreshes && whyNoCheck() == null && due(NOW.getAsLong()) && CHECKING.compareAndSet(false, true)) {
                Thread t = new Thread(() -> {
                    try { refresh(); } catch (Exception ignored) { }
                    finally { CHECKING.set(false); }
                }, "version-check");
                t.setDaemon(true); checker = t; t.start();
            }
            return cached();
        } catch (Exception e) { return null; }
    }

    /**
     * The day's check, made now in this thread when it is due (the nightly road and the account service's daily check); otherwise, or
     * when another check is under way, the cached answer. Never throws.
     */
    public static String checkIfDue() {
        try {
            if (refreshes && whyNoCheck() == null && due(NOW.getAsLong()) && CHECKING.compareAndSet(false, true)) {
                try { String v = refresh(); if (v != null) return v; }
                finally { CHECKING.set(false); }
            }
            return cached();
        } catch (Exception e) { return null; }
    }

    /**
     * At the end of a command a person runs to see how things stand (status), after its output: the day's check when it is due, waited for
     * {@code ms} at most. A slow site never holds the command longer. When the limit passes with no answer, that is a check that failed: its
     * mark is written before the command ends, and every process keeps to the back-off as after any other failure, so a site that is slow
     * (when it is in trouble) is not asked again by each command. Should the answer still come while the program lives, it is written over
     * the mark. A machine with no service still learns of a release this way, and is counted.
     */
    public static boolean checkAtTheEnd(long ms) {
        try {
            long now = NOW.getAsLong();
            if (!refreshes || whyNoCheck() != null || !due(now) || !CHECKING.compareAndSet(false, true)) return false;
            AtomicInteger attempt = new AtomicInteger();   // 0 under way, 1 ended, 2 cut off by the command's limit
            Thread t = new Thread(() -> {
                try { refresh(now, attempt); } catch (Exception ignored) { }
                finally { CHECKING.set(false); }
            }, "version-check");
            long began = System.nanoTime();
            t.setDaemon(true); checker = t; t.start();
            t.join(ms);
            synchronized (Version.class) { if (attempt.compareAndSet(0, 2)) answered(null, now, true); }   // no answer within the limit: a check that failed
            // the project's message, fetched after the check was written down, within what is left of the same limit: never longer than before
            long left = ms - (System.nanoTime() - began) / 1_000_000;
            Thread n = noticing;
            if (n != null && left > 0) n.join(left);
            return true;
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (RuntimeException ignored) { }
        return false;
    }

    /** What the cache holds; null when nothing. */
    static String cached() {
        try {
            Path c = cache();
            String v = Files.exists(c) ? Files.readString(c, StandardCharsets.UTF_8).strip() : "";
            return v.isEmpty() ? null : v;
        } catch (IOException e) { return null; }
    }

    /** Waits for a check under way to end, and for an update's own check; for a test. */
    static void settleCheck() throws InterruptedException {
        Thread t = checker; if (t != null) t.join(30_000);
        Thread u = counting; if (u != null) u.join(30_000);
        Thread n = noticing; if (n != null) n.join(30_000);
    }

    /**
     * Whether an automatic check is due: a day after the last attempt, or after a check nobody answered well the back-off (an hour, two,
     * four, eight, then a day). Read from the disk, so a service that restarts in a loop asks no more often than one that runs; and from this
     * process's memory, so a folder that cannot be written never makes every call a request.
     */
    static boolean due(long now) { return dueAt(now) <= now; }

    /**
     * When the next automatic check is due; {@code now} or earlier when it is due now. Only automatic checks count: one asked by hand is
     * written apart ({@link #latest}). Until 2026-12-16 it was written as the day's check, so an install updated by hand every day (whose
     * update asks by hand) put off the one check that carries the id, and its update was never counted.
     */
    static long dueAt(long now) {
        long at = Long.MIN_VALUE;
        long here = triedHere;
        if (here > 0 && here <= now) at = here + (failuresHere > 0 ? backOff(failuresHere) : DAY_MS + 1);
        Map<String, String> s = readState();
        long asked = millis(s.get("asked")), failed = millis(s.get("failed"));
        if (asked <= 0 || asked > now + DAY_MS) return at;   // never asked, or a clock that was set wrong
        return Math.max(at, failed > 0 ? failed + backOff(failures(s)) : asked + DAY_MS + 1);
    }

    /** How long until the day's check is due, in milliseconds; 0 when it is due now. */
    public static long dueIn() {
        long now = NOW.getAsLong(), at = dueAt(now);
        return at <= now ? 0 : at - now;
    }

    static int failures(Map<String, String> s) {
        try { return Math.max(1, Integer.parseInt(s.getOrDefault("failures", "1"))); } catch (NumberFormatException e) { return 1; }
    }

    /**
     * An automatic check: the question, then what it found written down, once the request has ended (an answer, an error or its own time
     * limit), or when a command's own limit has passed ({@link #checkAtTheEnd}). A program killed in the middle of a check writes nothing.
     * It is made holding the lock of the check's file, and only when it is still due once the lock is had: two programs of one install
     * started together (a host that starts the MCP server twice) make one check, the second finding the first's written. Another program
     * holding the lock makes this one no check at all, and nothing is written.
     */
    static String refresh() { return refresh(NOW.getAsLong(), null); }

    static String refresh(long now, AtomicInteger attempt) {
        AtomicReference<String> found = new AtomicReference<>();
        AtomicBoolean made = new AtomicBoolean();
        underLock(0, () -> {
            if (!due(now)) return;   // another program of this install made it while this one got ready
            made.set(true);
            triedHere = now;
            String v;
            try { v = LATEST.get(); } catch (RuntimeException e) { v = null; }
            synchronized (Version.class) {
                // after the command's limit wrote the failure, an answer that came late is written over it, and a late failure is not counted twice
                if (attempt != null && !attempt.compareAndSet(0, 1) && v == null) return;
                found.set(answered(v, now, true));
            }
        });
        if (!made.get() && attempt != null) attempt.compareAndSet(0, 1);   // no check made: the command's limit has nothing to write down
        return found.get();
    }

    /**
     * Runs {@code work} while this program holds the lock of the check's file, waited for {@code waitMs} at most; false when it was not had.
     * The system lets go of the lock when a program ends however it ends, so a program killed in the middle of a check holds off no other.
     * Where no lock can be made (a folder that cannot be written, a file system without locks) the work runs all the same, and this
     * program's memory keeps the day.
     */
    static boolean underLock(long waitMs, Runnable work) {
        FileChannel ch = null;
        FileLock held = null;
        try {
            boolean noLock = false;
            try {
                Files.createDirectories(lockFile().getParent());
                ch = FileChannel.open(lockFile(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            } catch (IOException | RuntimeException e) { noLock = true; }
            long until = System.nanoTime() + waitMs * 1_000_000L;
            while (!noLock && held == null) {
                try { held = ch.tryLock(); }
                catch (OverlappingFileLockException inThisProgram) { held = null; }   // another thread of this program holds it
                catch (IOException e) { noLock = true; }
                if (held == null && !noLock) {
                    if (System.nanoTime() - until >= 0) return false;
                    Thread.sleep(25);
                }
            }
            work.run();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            try { if (held != null) held.release(); } catch (IOException ignored) { }
            try { if (ch != null) ch.close(); } catch (IOException ignored) { }
        }
    }

    /**
     * Keeps what a check found, and the answer (never older than what runs). An automatic check writes when it was made, whether it failed
     * and how many times in a row: the day's check and its back-off are timed by these alone. A check by hand writes only its own time.
     */
    private static String answered(String v, long now, boolean automatic) {
        Map<String, String> s = readState();
        if (automatic) {
            int failed = v == null ? (millis(s.get("failed")) > 0 ? failures(s) + 1 : 1) : 0;
            s.put("asked", Instant.ofEpochMilli(now).toString());
            s.put("failed", v == null ? Instant.ofEpochMilli(now).toString() : "");
            s.put("failures", failed == 0 ? "" : String.valueOf(failed));
            triedHere = now;
            failuresHere = v == null ? Math.max(failed, failuresHere + 1) : 0;
        } else s.put("byhand", Instant.ofEpochMilli(now).toString());
        writeState(s);
        if (v == null) return null;
        String latest = newest(v, RUNNING.get());
        Path c = cache();
        try {
            Files.createDirectories(c.getParent());
            Files.writeString(c, latest, StandardCharsets.UTF_8);
        } catch (IOException e) { InstallCount.writeFailed(c, e); }
        return latest;
    }

    /**
     * The latest released version, asked now because a person (or a program for one) asked: researchzosho.org, then GitHub when it does
     * not answer. Never with the install's id. Null from the source tree, and when neither answers. The answer is kept; the time is kept
     * apart from the automatic check's, which a check by hand does not put off.
     */
    public static String latest() {
        String running = RUNNING.get();
        if (!refreshes || !released(running)) return null;
        long now = NOW.getAsLong();
        String v = answered(ask(false), now, false);
        // the project's message, which the site's answer began to fetch: waited for as an update's own check is, two seconds at most
        try { Thread n = noticing; if (n != null) n.join(UPDATE_CHECK_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return v;
    }

    /**
     * The check that belongs to an update just put in place ({@code researchzosho update now}, the auto mode, {@code update back}):
     * researchzosho.org is told the version that now runs, with the id and why, as the first automatic check of that version would tell
     * it; made at once, because that check is a day off and can be put off further. Only when the count is on, an id is owed for that
     * version and one may go today ({@link InstallCount#toSend}): otherwise no request at all. Never to GitHub. Waited for two seconds at
     * most; it says nothing and never throws, so an update is never slower by more than that, nor failed by it. An answer that comes later,
     * while the program still runs, is written down all the same; a site that does not take it leaves the id owed, to the next automatic
     * check a day later.
     */
    public static void afterUpdate(String to) {
        try {
            if (!refreshes || !released(to) || whyNoCheck() != null) return;
            long now = NOW.getAsLong();
            Thread t = new Thread(() -> {
                InstallCount.quiet();   // nothing on the terminal, nor in the log a person reads the update in
                underLock(UPDATE_CHECK_MS, () -> {
                    InstallCount.Sending send = InstallCount.toSend(to, now);
                    if (send == null) return;
                    Answer a = askSite(to, send);
                    if (a.status() >= 200 && a.status() < 300) InstallCount.accepted(send, to, now);
                });
            }, "update-count");
            t.setDaemon(true);
            counting = t;
            t.start();
            t.join(UPDATE_CHECK_MS);
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (RuntimeException ignored) { }
    }

    /**
     * A process that lives long (the stdio MCP server an agent host starts, a service): it makes the day's check itself, in the background,
     * a little after it began, and again whenever the check is due while it lives (once a day, or sooner to try again after a check that
     * failed). The file on disk keeps the day for every program of the install, so a host that starts the server many times a day still
     * makes one check a day. Nothing is written on stdout or stderr, and no answer waits on it. {@code grace}: how much later than the day
     * it waits, so that a service's own night makes the check and this one only catches a day the night missed (a machine that is off at
     * night); 0 for a process that has no night. Before 2026-12-16 such a process only set {@link #checksInTheBackground}, and a check
     * started only when a page or the help was read, which an agent host does next to never. The thread ends when the program does.
     */
    public static void checksOnItsOwn(long grace) { checksOnItsOwn(grace, latest -> { }); }

    /** As above; {@code after} is given the latest version once after each check this install made ({@link #turn}; the update's own turn, 2026-12-16). */
    public static void checksOnItsOwn(long grace, Consumer<String> after) {
        background = true;
        Thread t = new Thread(() -> {
            InstallCount.quiet();
            try {
                SLEEPER.sleep(FIRST_LOOK_MS);
                while (!Thread.currentThread().isInterrupted()) {
                    long next = LOOK_MAX_MS;
                    try {
                        long now = NOW.getAsLong();
                        if (dueAt(now) + grace <= now) checkIfDue();
                        String latest = turn();   // also for a check a page or another program of this install made
                        if (latest != null) after.accept(latest);
                        next = nextLook(grace);
                    } catch (RuntimeException e) { /* the next look tries again */ }
                    SLEEPER.sleep(next);
                }
            } catch (InterruptedException ended) { }
        }, "version-check-daily");
        t.setDaemon(true);
        stopOnItsOwn();
        onItsOwn = t;
        t.start();
    }

    /**
     * The turn that follows a day's check, whoever made it (a page, the service, an MCP server, a command): the latest version, once for
     * each check that was answered, for the first program of this install that asks; null when the last check has had its turn, failed, or
     * there was none. Kept beside the check ({@code turned}). Tied to the program that made the check, a service with its nights off whose
     * page was opened every morning never had a turn, as the page's check was the day's (seen on a Mac, 2026-12-16).
     */
    public static String turn() {
        String[] latest = {null};
        underLock(0, () -> {
            synchronized (Version.class) {
                Map<String, String> s = readState();
                String asked = s.getOrDefault("asked", "");
                if (asked.isBlank() || !s.getOrDefault("failed", "").isBlank() || asked.equals(s.get("turned"))) return;
                latest[0] = cached();
                if (latest[0] == null) return;
                s.put("turned", asked);
                writeState(s);
            }
        });
        return latest[0];
    }

    /** When a process that checks on its own looks again: when the check is due, a minute at least and an hour at most. */
    static long nextLook(long grace) {
        if (!refreshes || whyNoCheck() != null) return LOOK_MAX_MS;   // a setting may change while it lives
        long now = NOW.getAsLong(), at = dueAt(now);
        if (at != Long.MIN_VALUE) at += grace;
        return at <= now ? LOOK_MIN_MS : Math.min(LOOK_MAX_MS, Math.max(LOOK_MIN_MS, at - now));
    }

    /**
     * This install's own wait before the night's check, from none to {@code most}: drawn once with {@code draw} and kept beside the check's
     * record, so that it is the same every night and the nights' checks lie a day apart. Each night drew a new wait before 2026-12-16, and a
     * night whose wait was shorter than the night before's found the day not over and made no check.
     */
    public static long nightWait(long most, LongSupplier draw) {
        synchronized (Version.class) {
            Map<String, String> s = readState();
            try { long w = Long.parseLong(s.getOrDefault("wait", "")); if (w >= 0 && w <= most) { waitHere = w; return w; } }
            catch (NumberFormatException none) { }
            long w = waitHere >= 0 && waitHere <= most ? waitHere : Math.max(0, Math.min(most, draw.getAsLong()));
            waitHere = w;
            s.put("wait", Long.toString(w));
            writeState(s);
            return w;
        }
    }

    /** What the site answered: the status (-1 when it did not answer at all) and the version, null unless a 200 said one well. */
    record Answer(int status, String latest) { }

    /**
     * The question: researchzosho.org, with the id on the three occasions when {@code automatic} ({@link InstallCount}); GitHub, without the
     * id, when the site gives no version, and on the first automatic check a week after GitHub was last asked. The newer of the site's
     * answer and GitHub's of the last week: a site whose file is late with a release does not hide it for more than a week.
     */
    static String ask(boolean automatic) {
        long now = NOW.getAsLong();
        String running = RUNNING.get();
        InstallCount.Sending send = automatic ? InstallCount.toSend(running, now) : null;
        Answer site = askSite(running, send);
        if (send != null && site.status() >= 200 && site.status() < 300) InstallCount.accepted(send, running, now);
        if (site.latest() != null) fetchNotice();   // the site answered: the project's message, beside it
        Map<String, String> s = readState();
        long github = millis(s.get("github"));
        boolean weekly = automatic && github > 0 && now - github >= WEEK_MS;
        if (site.latest() == null || weekly) {
            String g = askGitHub(running);
            if (g != null) { s.put("github", Instant.ofEpochMilli(now).toString()); s.put("github_said", g); }
        } else if (automatic && github <= 0) {
            s.put("github", Instant.ofEpochMilli(now).toString());   // the week is counted from the first check the site answered
            s.remove("github_said");
        }
        s.put("from", site.latest() != null ? "site" : "github");
        writeState(s);
        String recent = s.get("github_said") != null && now - millis(s.get("github")) < WEEK_MS + DAY_MS ? s.get("github_said") : null;
        return newest(site.latest(), recent);
    }

    /** Where the project's message is: the check's own address with notice in place of latest, so a test's stand-in serves both. */
    public static String noticeAddress() { return SITE.replaceFirst("/latest$", "/notice"); }

    /**
     * The project's message (0.8.11), fetched once the site has answered a check: on a thread of its own, so the check is written down
     * whatever the message's request does, and it never makes the check slower. Not from a process that makes no check, nor with updates
     * off; a check by hand with updates off makes none either. The request carries nothing about the install ({@link ProjectNotice#fetch}).
     */
    static void fetchNotice() {
        if (!refreshes || whyNoCheck() != null) return;
        String address = noticeAddress();
        Thread t = new Thread(() -> { InstallCount.quiet(); ProjectNotice.fetch(address); }, "project-notice");
        t.setDaemon(true);
        noticing = t;
        t.start();
    }

    /** The site's question, whole: the version, the system, and the id with its reason when it is sent. Nothing else. */
    static String siteRequest(String running, InstallCount.Sending send) {
        return SITE + "?v=" + running + "&os=" + os(System.getProperty("os.name", "")) + "&arch=" + arch(System.getProperty("os.arch", ""))
                + (send == null ? "" : "&id=" + send.id() + "&why=" + send.why());
    }

    static Answer askSite(String running, InstallCount.Sending send) {
        try {
            HttpRequest q = HttpRequest.newBuilder(URI.create(siteRequest(running, send))).timeout(Duration.ofSeconds(5))
                    .header("User-Agent", "ResearchZosho/" + running).GET().build();
            HttpResponse<InputStream> r = SITE_HTTP.send(q, HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = r.body()) { body = in.readNBytes(1024); }
            return new Answer(r.statusCode(), r.statusCode() == 200 ? parseLatest(new String(body, StandardCharsets.UTF_8)) : null);
        } catch (Exception e) { return new Answer(-1, null); }
    }

    private static final Pattern SITE_ANSWER = Pattern.compile("\\s*\\{\\s*\"latest\"\\s*:\\s*\"(\\d+\\.\\d+\\.\\d+)\"\\s*}\\s*");

    /** The version in the site's answer, {"latest":"X.Y.Z"} and nothing else; null for anything other. */
    static String parseLatest(String body) {
        Matcher m = SITE_ANSWER.matcher(body);
        return m.matches() ? m.group(1) : null;
    }

    /** The latest release as GitHub says it; null when it cannot be reached. */
    static String askGitHub(String running) {
        try {
            var r = HTTP.send(HttpRequest.newBuilder(URI.create(GITHUB)).timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "ResearchZosho/" + running).header("Accept", "application/vnd.github+json").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return null;
            var m = Pattern.compile("\"tag_name\"\\s*:\\s*\"v?(\\d+\\.\\d+\\.\\d+)\"").matcher(r.body());
            return m.find() ? m.group(1) : null;
        } catch (Exception e) { return null; }
    }

    /** The system as the check names it: linux, macos, windows, or other. */
    static String os(String osName) {
        String n = osName.toLowerCase(Locale.ROOT);
        return n.startsWith("linux") ? "linux" : n.startsWith("mac") || n.contains("darwin") ? "macos" : n.startsWith("windows") ? "windows" : "other";
    }

    /** The processor as the check names it: x64, arm64, or other. */
    static String arch(String osArch) {
        String a = osArch.toLowerCase(Locale.ROOT);
        return a.equals("amd64") || a.equals("x86_64") || a.equals("x64") ? "x64" : a.equals("aarch64") || a.equals("arm64") ? "arm64" : "other";
    }

    /** The newer of two versions, either of which may be null. */
    static String newest(String a, String b) {
        if (!released(a)) return released(b) ? b : null;
        if (!released(b)) return a;
        return compare(a, b) >= 0 ? a : b;
    }

    /**
     * What the check file says, key by key; empty when there is none. A home from before 0.8.8 has only the cache, whose time is the last
     * answer's: it is read as the last check, and written as one by the first check that writes the file.
     */
    static Map<String, String> readState() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(checkFile())) {
                if (Files.isRegularFile(cache())) out.put("asked", Files.getLastModifiedTime(cache()).toInstant().toString());
                return out;
            }
            for (String line : Files.readAllLines(checkFile(), StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (line.startsWith("#") || eq < 0) continue;
                String k = line.substring(0, eq).strip(), v = line.substring(eq + 1).strip();
                if (!v.isEmpty()) out.put(k, v);
            }
        } catch (IOException | RuntimeException unreadable) { }
        return out;
    }

    static void writeState(Map<String, String> s) {
        StringBuilder b = new StringBuilder("# ResearchZosho: when it last asked for the latest version on its own (asked), at most once a day; after a check nobody answered well, again after an hour, two, four, eight, then a day.\n"
                + "# turned: the check the automatic update has had its turn for. byhand: when a person last asked (researchzosho update), which does not move the day's check. wait: this install's own wait after the night's start.\n");
        for (String k : new String[]{"asked", "failed", "failures", "turned", "byhand", "from", "github", "github_said", "wait"}) b.append(k).append(" = ").append(s.getOrDefault(k, "")).append('\n');
        Path f = checkFile(), tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            Files.createDirectories(f.getParent());
            Files.writeString(tmp, b.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) { InstallCount.writeFailed(f, e); }
    }

    static long millis(String iso) {
        if (iso == null || iso.isBlank()) return 0;
        try { return Instant.parse(iso.strip()).toEpochMilli(); } catch (RuntimeException e) { return 0; }
    }

    /** "a.b.c" against "x.y.z": positive when the first is newer. */
    public static int compare(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length && !x[i].isEmpty() ? Integer.parseInt(x[i]) : 0, q = i < y.length && !y[i].isEmpty() ? Integer.parseInt(y[i]) : 0;
            if (p != q) return p - q;
        }
        return 0;
    }

    /** One line when a newer release exists than this one, from the cache; "" otherwise or when unknown. Nothing is asked from the source tree. */
    public static String updateNotice() {
        if (!isRelease()) return "";
        String latest = latestCached();
        if (latest == null || compare(latest, string()) <= 0) return "";
        return "ResearchZosho " + latest + " is available (this is " + string() + "). Update: curl -fsSL https://researchzosho.org/install | sh  (Windows: irm https://researchzosho.org/install.ps1 | iex); the library and settings stay.";
    }
}
