package org.researchzosho;

import org.researchzosho.librarian.AccountService;
import org.researchzosho.librarian.InstallCount;
import org.researchzosho.tools.Outbound;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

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
    /** The automatic check itself, and the clock it is timed by; a test stands them in. */
    static volatile Supplier<String> LATEST = () -> ask(true);
    static volatile LongSupplier NOW = System::currentTimeMillis;
    /** The version the check says it runs; a test stands in a release. */
    static volatile Supplier<String> RUNNING = Version::string;
    /** The addresses asked; a test points them at stand-ins on the loopback. */
    static volatile String SITE = SITE_LATEST, GITHUB = RELEASES;
    private static volatile Thread checker;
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

    /** A service: its pages start the day's check in the background. A command that ends soon starts none ({@link #checkAtTheEnd}). */
    public static void checksInTheBackground() { background = true; }

    /** Forgets what this process knew of its own checks, and that it is a service; for a test that plays another process or a restart. */
    static void forgetHere() { triedHere = 0; failuresHere = 0; background = false; }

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
    public static void checkAtTheEnd(long ms) {
        try {
            long now = NOW.getAsLong();
            if (!refreshes || whyNoCheck() != null || !due(now) || !CHECKING.compareAndSet(false, true)) return;
            AtomicInteger attempt = new AtomicInteger();   // 0 under way, 1 ended, 2 cut off by the command's limit
            Thread t = new Thread(() -> {
                try { refresh(now, attempt); } catch (Exception ignored) { }
                finally { CHECKING.set(false); }
            }, "version-check");
            t.setDaemon(true); checker = t; t.start();
            t.join(ms);
            synchronized (Version.class) { if (attempt.compareAndSet(0, 2)) answered(null, now); }   // no answer within the limit: a check that failed
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (RuntimeException ignored) { }
    }

    /** What the cache holds; null when nothing. */
    static String cached() {
        try {
            Path c = cache();
            String v = Files.exists(c) ? Files.readString(c, StandardCharsets.UTF_8).strip() : "";
            return v.isEmpty() ? null : v;
        } catch (IOException e) { return null; }
    }

    /** Waits for a check under way to end; for a test. */
    static void settleCheck() throws InterruptedException { Thread t = checker; if (t != null) t.join(30_000); }

    /**
     * Whether an automatic check is due: a day after the last attempt, or after a check nobody answered well the back-off (an hour, two,
     * four, eight, then a day). Read from the disk, so a service that restarts in a loop asks no more often than one that runs; and from this
     * process's memory, so a folder that cannot be written never makes every call a request. A home from before 0.8.8 has only the cache,
     * whose time is the last answer's.
     */
    static boolean due(long now) {
        long here = triedHere;
        if (here > 0 && here <= now && now - here < (failuresHere > 0 ? backOff(failuresHere) : DAY_MS + 1)) return false;
        Map<String, String> s = readState();
        long asked = millis(s.get("asked")), failed = millis(s.get("failed"));
        if (asked <= 0) { try { asked = Files.exists(cache()) ? Files.getLastModifiedTime(cache()).toMillis() : 0; } catch (IOException e) { asked = 0; } }
        if (asked <= 0 || asked > now + DAY_MS) return true;   // never asked, or a clock that was set wrong
        if (failed > 0) return now - failed >= backOff(failures(s));
        return now - asked > DAY_MS;
    }

    static int failures(Map<String, String> s) {
        try { return Math.max(1, Integer.parseInt(s.getOrDefault("failures", "1"))); } catch (NumberFormatException e) { return 1; }
    }

    /**
     * An automatic check: the question, then what it found written down, once the request has ended (an answer, an error or its own time
     * limit), or when a command's own limit has passed ({@link #checkAtTheEnd}). A program killed in the middle of a check writes nothing.
     */
    static String refresh() { return refresh(NOW.getAsLong(), null); }

    static String refresh(long now, AtomicInteger attempt) {
        triedHere = now;
        String v;
        try { v = LATEST.get(); } catch (RuntimeException e) { v = null; }
        synchronized (Version.class) {
            // after the command's limit wrote the failure, an answer that came late is written over it, and a late failure is not counted twice
            if (attempt != null && !attempt.compareAndSet(0, 1) && v == null) return null;
            return answered(v, now);
        }
    }

    /** Keeps what a check found: when it was made, whether it failed and how many times in a row, and the answer (never older than what runs). */
    private static String answered(String v, long now) {
        Map<String, String> s = readState();
        int failed = v == null ? (millis(s.get("failed")) > 0 ? failures(s) + 1 : 1) : 0;
        s.put("asked", Instant.ofEpochMilli(now).toString());
        s.put("failed", v == null ? Instant.ofEpochMilli(now).toString() : "");
        s.put("failures", failed == 0 ? "" : String.valueOf(failed));
        triedHere = now;
        failuresHere = v == null ? Math.max(failed, failuresHere + 1) : 0;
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
     * not answer. Never with the install's id. Null from the source tree, and when neither answers. The answer and the time are kept, so
     * the automatic check is not made again the same day.
     */
    public static String latest() {
        String running = RUNNING.get();
        if (!refreshes || !released(running)) return null;
        long now = NOW.getAsLong();
        return answered(ask(false), now);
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

    /** What the check file says, key by key; empty when there is none. */
    static Map<String, String> readState() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(checkFile())) return out;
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
        StringBuilder b = new StringBuilder("# ResearchZosho: when it last asked for the latest version. It asks at most once a day; after a check nobody answered well, again after an hour, two, four, eight, then a day.\n");
        for (String k : new String[]{"asked", "failed", "failures", "from", "github", "github_said"}) b.append(k).append(" = ").append(s.getOrDefault(k, "")).append('\n');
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
