package org.researchzosho;

import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** The check for a newer version's stand-ins, for the tests of other packages: a release that runs, a clock, the sites asked. */
public final class VersionStandIns {
    private VersionStandIns() { }

    /** The program runs as this version; its checks are made, at the clock given, of the addresses given. */
    public static void use(String running, LongSupplier now, String site, String github) {
        Version.forgetHere();
        Version.RUNNING = () -> running;
        Version.NOW = now;
        Version.SITE = site;
        Version.GITHUB = github;
        Version.refreshes = true;
    }

    public static void running(String v) { Version.RUNNING = () -> v; }

    /** Whether this process checks in the background. */
    public static boolean inTheBackground() { return Version.inTheBackground(); }

    /** This process is a service: its pages start the check in the background. */
    public static void service() { Version.checksInTheBackground(); }

    /** Another process, or the same one started again: nothing of its own checks is remembered in memory. */
    public static void restart() { Version.forgetHere(); }

    /** The check a short command makes at its end, waited for {@code ms} at most. */
    public static void atTheEnd(long ms) { Version.checkAtTheEnd(ms); }

    /** The automatic check's question itself, stood in; null puts the real one back. */
    public static void question(Supplier<String> q) { Version.LATEST = q == null ? () -> Version.ask(true) : q; }

    /** How a process that checks on its own waits, and how long after it began it first looks; null puts the real wait back. */
    public static void sleeps(Version.Sleeper s, long firstLookMs) { Version.SLEEPER = s == null ? Thread::sleep : s; Version.FIRST_LOOK_MS = firstLookMs; }

    /** The longest a process that checks on its own sleeps between two looks. */
    public static long longestLook() { return Version.LOOK_MAX_MS; }

    /** Two seconds: the longest an update waits for the check that tells the site of it. */
    public static long updateCheckMs() { return Version.UPDATE_CHECK_MS; }

    /** What the check's file says now, as a program of another version would read it. */
    public static Map<String, String> state() { return Version.readState(); }

    /** Waits for a check under way in the background to end. */
    public static void settle() throws InterruptedException { Version.settleCheck(); }

    /** Whether an automatic check is due at {@code now}. */
    public static boolean due(long now) { return Version.due(now); }

    /** An automatic check now, as the background one makes it (the attempt written first). */
    public static String refresh() { return Version.refresh(); }

    /** Everything back as the suite has it: no checks at all (NoLiveChecks), the real addresses, clock and version. */
    public static void reset() {
        Version.refreshes = false;
        Version.RUNNING = Version::string;
        Version.NOW = System::currentTimeMillis;
        Version.SITE = Version.SITE_LATEST;
        Version.GITHUB = Version.RELEASES;
        Version.LATEST = () -> Version.ask(true);
        Version.noChecksHere(null);
        Version.SLEEPER = Thread::sleep;
        Version.FIRST_LOOK_MS = 10_000;
        Version.forgetHere();
    }

    public static String parse(String body) { return Version.parseLatest(body); }
    public static String os(String name) { return Version.os(name); }
    public static String arch(String name) { return Version.arch(name); }
    public static String newest(String a, String b) { return Version.newest(a, b); }
}
