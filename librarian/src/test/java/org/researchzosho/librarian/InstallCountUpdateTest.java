package org.researchzosho.librarian;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.HangingServer;
import org.researchzosho.Version;
import org.researchzosho.VersionStandIns;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.researchzosho.librarian.InstallCountTest.day;
import static org.researchzosho.librarian.InstallCountTest.lastWhy;
import static org.researchzosho.librarian.InstallCountTest.line;

/**
 * The install count around an update, and the day's check of the processes that live long (2026-12-16). The site's log showed no
 * update ever counted: an update by hand asks for the latest version by hand, which put off the one check that carries the id by a day,
 * and again at every update after. Now the update itself tells the site of the version it put in place, at once; a check by hand no
 * longer puts off the automatic one; every night makes its check; and a stdio MCP server makes its own. Against the stand-ins of
 * InstallCountTest for researchzosho.org and GitHub, a made-up clock, and releases built here and served on the loopback.
 */
@DisabledOnOs(OS.WINDOWS)   // the updates here are made in the Linux layout, where a link names the version that runs
class InstallCountUpdateTest {

    static final long MIN = 60_000L, HOUR = 60 * MIN, DAY = 24 * HOUR;

    @TempDir Path dir;
    Path home, work, root;
    String realHome;
    InstallCountTest.StandIn sites;
    HttpServer releases;
    String base;
    final AtomicLong now = new AtomicLong(day(0));
    final Map<String, String> env = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        home = Files.createDirectories(dir.resolve("home")); work = dir.resolve("work");
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        InstallCount.forget();
        sites = new InstallCountTest.StandIn();
        VersionStandIns.use("0.8.8", now::get, sites.site(), sites.github());
        InstallCount.NOW = now::get;
        InstallCount.ENV = env::get;
        InstallCount.TERMINAL = () -> false;
        InstallCount.SAY = s -> { };
        for (String v : List.of("0.8.9", "0.8.10")) UpdaterTest.release(work, v, false);
        releases = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        base = UpdaterTest.serve(work.resolve("release"), releases);
        root = work.resolve("share").resolve("researchzosho");
        UpdaterTest.fakeRoot(root, "0.8.8");
    }

    @AfterEach
    void tearDown() throws Exception {
        VersionStandIns.settle();
        VersionStandIns.reset();
        InstallCount.NOW = System::currentTimeMillis;
        InstallCount.ENV = System::getenv;
        InstallCount.TERMINAL = Interaction::interactive;
        InstallCount.SAY = InstallCount::onTheTerminal;
        InstallCount.CURRENT = InstallCount::installedNow;
        InstallCount.forget();
        Updater.sleeper = Thread::sleep;
        Updater.nightRandom = new Random();
        sites.close();
        releases.stop(0);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    String id() throws IOException { return Files.readString(Config.home().resolve("install-id"), StandardCharsets.UTF_8).strip(); }

    /** The day's automatic check at day {@code n}; what the site was asked then, or null. */
    String checkOn(int n) {
        now.set(day(n));
        int before = sites.site.size();
        Version.checkIfDue();
        return sites.site.size() > before ? sites.site.get(sites.site.size() - 1) : null;
    }

    /** The requests the site got since the {@code from}th. */
    List<String> since(int from) { return List.copyOf(sites.site.subList(from, sites.site.size())); }

    /** An update put in place as the updater makes it, to {@code to}, with no service restarted; its own lines go to {@code said}. */
    Updater.Outcome update(String have, String to, ByteArrayOutputStream said) throws Exception {
        return Updater.install(Service.Os.linux, root, have, to, base, false, UpdaterTest.places(work), new PrintStream(said, true, StandardCharsets.UTF_8), cmd -> { }, null);
    }

    /** {@code researchzosho update now}, as nowLocked makes it: the latest asked by hand, then the update to what it said. */
    Updater.Outcome updateByHand(String have, String to, ByteArrayOutputStream said) throws Exception {
        sites.siteBody = "{\"latest\":\"" + to + "\"}";
        assertEquals(to, Version.latest(), "the instrument: the site names the release");
        return update(have, to, said);
    }

    // ── point 1: the update tells the site of the version it put in place ────────────────────────────────────────────────

    @Test
    void anUpdateByHandSendsOneIdWithTheNewVersionAndASecondUpdateTheSameDaySendsNone() throws Exception {
        assertEquals("install", lastWhy(checkOn(0)), "the install's id, accepted");
        String id = id();
        now.set(day(1));
        int before = sites.site.size();
        ByteArrayOutputStream said = new ByteArrayOutputStream(), stray = new ByteArrayOutputStream();
        PrintStream realOut = System.out, realErr = System.err;
        Updater.Outcome o;
        try {
            System.setOut(new PrintStream(stray, true, StandardCharsets.UTF_8)); System.setErr(new PrintStream(stray, true, StandardCharsets.UTF_8));
            o = updateByHand("0.8.8", "0.8.9", said);
        } finally { System.setOut(realOut); System.setErr(realErr); }
        assertTrue(o.updated(), o.toString());
        assertEquals("0.8.9", new Updater.Layout(root, Service.Os.linux).current(), "the instrument: the update is in place");
        assertEquals(List.of(line("0.8.8", null, null), line("0.8.9", id, "update")), since(before),
                "the latest asked by hand, with no id; then the update's own check: the new version, the id, update. Nothing else");
        assertEquals(0, sites.github.size(), "never GitHub");
        assertEquals("", stray.toString(StandardCharsets.UTF_8), "nothing on stdout or stderr");
        for (String l : said.toString(StandardCharsets.UTF_8).split("\n"))
            assertTrue(l.startsWith("researchzosho: ") && !l.contains("researchzosho.org") && !l.contains("count"), "only the update's own lines: " + l);
        InstallCount.Record r = InstallCount.read();
        assertEquals(List.of(id, "0.8.9", "update", day(1), day(1)), List.of(r.id(), r.version(), r.why(), r.sent(), r.tried()), "written down as accepted, as the automatic check writes it");

        // a second update the same day, by the program of 0.8.9: its update asks by hand, and makes no request of its own
        VersionStandIns.running("0.8.9");
        now.set(day(1) + HOUR);
        before = sites.site.size();
        assertTrue(updateByHand("0.8.9", "0.8.10", new ByteArrayOutputStream()).updated());
        assertEquals(List.of(line("0.8.9", null, null)), since(before), "an id went today: no second, and no request for it");
        assertEquals("0.8.9", InstallCount.read().version(), "the id for 0.8.10 is owed");

        // 0.8.10 runs: its first automatic check a day after the id was tried carries it; after that, none
        VersionStandIns.running("0.8.10");
        assertEquals(line("0.8.10", id, "update"), checkOn(2));
        assertEquals(line("0.8.10", null, null), checkOn(3));
        assertEquals(2, sites.site.stream().filter(s -> s.contains("why=update")).count(), "two updates, each counted once");
    }

    @Test
    void theUpdatesCheckKeepsToEveryRuleOfTheCount() throws Exception {
        assertEquals("install", lastWhy(checkOn(0)));
        int before = sites.site.size();
        now.set(day(2));
        Config.set(InstallCount.SETTING, "off"); Config.invalidate();
        Version.afterUpdate("0.8.9");
        assertEquals(List.of(), since(before), "install_count off: no request at all");
        Config.set(InstallCount.SETTING, ""); Config.invalidate();
        env.put("DO_NOT_TRACK", "1");
        Version.afterUpdate("0.8.9");
        assertEquals(List.of(), since(before), "DO_NOT_TRACK");
        env.remove("DO_NOT_TRACK");
        Settings.set(Settings.named("install_count"), "on"); Config.invalidate();   // takes back what DO_NOT_TRACK wrote down for the install
        VersionStandIns.running("0.8.8 (source tree)");
        Version.afterUpdate("0.8.9");
        assertEquals(List.of(), since(before), "a run from the source tree");
        VersionStandIns.running("0.8.8");
        Config.set("RESEARCHZOSHO_UPDATE", "off"); Config.invalidate();
        Version.afterUpdate("0.8.9");
        assertEquals(List.of(), since(before), "updates off: the count says none from here");
        Config.set("RESEARCHZOSHO_UPDATE", ""); Config.invalidate();
        Path blocked = Config.home().resolve("install-count.tmp");
        Files.createDirectories(blocked);   // the mark that the id is tried cannot be written
        Version.afterUpdate("0.8.9");
        assertEquals(List.of(), since(before), "no mark, no id, and no request");
        Files.delete(blocked);
        Version.afterUpdate("0.8.9");
        assertEquals(List.of(line("0.8.9", id(), "update")), since(before), "the instrument: with every rule kept, it goes");
        assertEquals(0, sites.github.size(), "never GitHub");
    }

    @Test
    void aSiteThatDoesNotAnswerLeavesTheUpdateDoneWithinTwoSecondsAndTheIdOwed() throws Exception {
        assertEquals("install", lastWhy(checkOn(0)));
        String id = id();
        Updater.Outcome o;
        long ms;
        try (HangingServer hanging = new HangingServer(HangingServer.Mode.SILENT)) {
            now.set(day(1));
            VersionStandIns.use("0.8.8", now::get, hanging.url() + "/v1/latest", sites.github());
            long t0 = System.nanoTime();
            o = update("0.8.8", "0.8.9", new ByteArrayOutputStream());   // as the auto mode makes it: the version given, nothing asked by hand
            ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(hanging.awaitHung(10), "the update's check reached the site");
            assertEquals(List.of(line("0.8.9", id, "update")), hanging.hung.stream().map(HangingServer.Request::line).toList());
        }
        VersionStandIns.settle();
        assertTrue(o.updated(), o.toString());
        assertEquals("0.8.9", new Updater.Layout(root, Service.Os.linux).current(), "the update is done");
        assertTrue(ms < VersionStandIns.updateCheckMs() + 1_500, "the update waited two seconds at most for the site: " + ms + " ms");
        InstallCount.Record r = InstallCount.read();
        assertEquals(List.of("0.8.8", day(1)), List.of(r.version(), r.tried()), "not taken: the id is owed, tried today");
        assertEquals(0, sites.github.size(), "never GitHub");
        VersionStandIns.use("0.8.9", now::get, sites.site(), sites.github());   // 0.8.9 runs, and the site answers again
        assertEquals(line("0.8.9", id, "update"), checkOn(2), "the first automatic check a day later carries it");
        assertEquals(line("0.8.9", null, null), checkOn(3));
    }

    /** Update back is a change of version too: told the same way, with the version that runs again, and not again by that version. */
    @Test
    void updateBackIsToldAtOnceWithTheVersionThatRunsAgain() throws Exception {
        checkOn(0);
        String id = id();
        now.set(day(1));
        assertTrue(updateByHand("0.8.8", "0.8.9", new ByteArrayOutputStream()).updated());
        VersionStandIns.running("0.8.9");
        now.set(day(3));
        int before = sites.site.size();
        Updater.Outcome back = Updater.backLocked(Service.Os.linux, root, false, UpdaterTest.places(work), new PrintStream(new ByteArrayOutputStream()), cmd -> { });
        assertTrue(back.updated() && back.to().equals("0.8.8"), back.toString());
        assertEquals(List.of(line("0.8.8", id, "update")), since(before), "the way back, told at once with the version that runs again");
        VersionStandIns.running("0.8.8");   // the service restarted onto it
        assertNull(lastWhy(checkOn(4)), "its own first check owes nothing: the change was told");
    }

    /** A program of the version before that still runs after an update (an MCP server its host keeps) checks, and sends no id. */
    @Test
    void anOlderProgramThatStillRunsAfterAnUpdateSendsNoId() throws Exception {
        checkOn(0);
        String id = id();
        InstallCount.CURRENT = () -> "0.8.9";   // the install's pointer names 0.8.9; this program is 0.8.8
        assertEquals(line("0.8.8", null, null), checkOn(1), "it still checks, without the id: it would say the install went back");
        VersionStandIns.running("0.8.9");
        assertEquals(line("0.8.9", id, "update"), checkOn(2), "the version the install runs tells it");
        VersionStandIns.running("0.8.8");
        assertEquals(line("0.8.8", null, null), checkOn(3), "and the old one does not take it back");
    }

    // ── point 2: a check by hand no longer puts off the automatic one ──────────────────────────────────────────────────

    @Test
    void aCheckByHandEveryFewHoursNoLongerPutsOffTheAutomaticCheckThatOwesTheId() throws Exception {
        checkOn(0);
        String id = id();
        VersionStandIns.running("0.8.9");   // updated by an earlier version's code: the new version's first automatic check owes the id
        List<String> automatic = new ArrayList<>();
        List<Long> when = new ArrayList<>();
        int byHand = 0;
        for (long t = day(0) + HOUR; t < day(0) + 3 * DAY; t += HOUR) {
            now.set(t);
            if ((t - day(0)) % (3 * HOUR) == HOUR) { int b = sites.site.size(); Version.latest(); byHand += sites.site.size() - b; }   // by hand, every three hours
            int b = sites.site.size();
            Version.checkIfDue();   // the automatic check, looked for every hour
            if (sites.site.size() > b) { automatic.add(sites.site.get(sites.site.size() - 1)); when.add(t); }
        }
        assertEquals(24, byHand, "the instrument: a check by hand every three hours, each a request");
        assertFalse(automatic.isEmpty(), "the automatic check was made at all");
        assertEquals(line("0.8.9", id, "update"), automatic.get(0), "the first automatic check carries the update");
        assertEquals(day(0) + DAY + HOUR, (long) when.get(0), "on the first hour a day after the last automatic one");
        assertEquals(2, automatic.size(), "and one a day after it");
    }

    @Test
    void aMonthOfChecksOfEveryKindNeverMakesTwoAutomaticChecksWithinADay(@TempDir Path lib) throws Exception {
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        Updater.sleeper = ms -> now.addAndGet(ms);   // the night's waits pass on the made-up clock
        Updater.nightRandom = new Random(3);
        Random r = new Random(20261216L);
        List<Long> automatic = new ArrayList<>();
        int byHand = 0;
        now.set(day(0));
        while (now.get() < day(0) + 30 * DAY) {
            now.addAndGet((5 + r.nextInt(176)) * MIN);   // five minutes to three hours later
            int kind = r.nextInt(7), b = sites.site.size();
            switch (kind) {
                case 0, 1 -> Version.latest();   // by hand
                case 2 -> { VersionStandIns.restart(); InstallCount.forget(); Version.checkIfDue(); }   // another program of the install
                case 3 -> VersionStandIns.atTheEnd(5_000);   // status
                case 4 -> { VersionStandIns.service(); Version.latestCached(); VersionStandIns.settle(); }   // a page
                case 5 -> Updater.nightly(store);   // a night
                default -> Version.checkIfDue();
            }
            int made = sites.site.size() - b;
            assertTrue(made <= 1, "one request at most per call");
            if (kind <= 1) byHand += made;
            else if (made == 1) automatic.add(now.get());
        }
        assertTrue(byHand > 50, "the instrument: checks by hand were made all month: " + byHand);
        for (int i = 1; i < automatic.size(); i++)
            assertTrue(automatic.get(i) - automatic.get(i - 1) > DAY, "two automatic checks within a day: " + Instant.ofEpochMilli(automatic.get(i - 1)) + " and " + Instant.ofEpochMilli(automatic.get(i)));
        assertTrue(automatic.size() >= 24, "about one a day, in thirty days: " + automatic.size());
    }

    // ── nights: every night makes its check ────────────────────────────────────────────────────────────────────────

    @Test
    void everyNightMakesItsCheckAMonthLongAndNoTwoLieWithinADay(@TempDir Path lib) throws Exception {
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        Updater.sleeper = ms -> now.addAndGet(ms);
        Updater.nightRandom = new Random(5);
        Random scheduler = new Random(11);
        long night = Instant.parse("2026-03-02T03:00:00Z").toEpochMilli();
        List<Integer> perNight = new ArrayList<>();
        List<Long> at = new ArrayList<>(), firstWaits = new ArrayList<>();
        List<Long> waits = new ArrayList<>();
        Updater.sleeper = ms -> { waits.add(ms); now.addAndGet(ms); };
        for (int n = 0; n < 31; n++) {
            waits.clear();
            // the night's start at 03:00, its scheduler up to a second early or late; summer time from the tenth night (a night 23 hours
            // after the one before) and winter time again from the twentieth (25 hours)
            long start = night + n * DAY + (n >= 10 && n < 20 ? -HOUR : 0) + scheduler.nextInt(2_001) - 1_000;
            now.set(start);
            int b = sites.site.size();
            Updater.nightly(store);
            perNight.add(sites.site.size() - b);
            if (sites.site.size() > b) at.add(now.get());
            firstWaits.add(waits.get(0));
            assertTrue(now.get() - start <= Updater.NIGHT_SPREAD_MS + Updater.NIGHT_SLACK_MS, "night " + n + " waited " + (now.get() - start) + " ms");
        }
        assertEquals(Collections.nCopies(31, 1), perNight, "one check each night, none skipped");
        for (int i = 1; i < at.size(); i++) assertTrue(at.get(i) - at.get(i - 1) > DAY, "two checks within a day, nights " + (i - 1) + " and " + i);
        assertEquals(1, firstWaits.stream().distinct().count(), "the install's own wait, the same every night: " + firstWaits);
        assertTrue(firstWaits.get(0) <= Updater.NIGHT_SPREAD_MS);
    }

    // ── a stdio MCP server makes its own check ───────────────────────────────────────────────────────────────────────

    /** A clock that the own checks sleep on: each sleep moves it on, until {@code until}, where the sleeper waits to be stopped. */
    final class Sleeps implements Version.Sleeper {
        volatile long until;
        volatile CountDownLatch parked = new CountDownLatch(1);
        Sleeps(long until) { this.until = until; }
        @Override public void sleep(long ms) throws InterruptedException {
            if (now.get() + ms > until) { parked.countDown(); Thread.sleep(Long.MAX_VALUE); }
            now.addAndGet(ms);
        }
        /** Runs on from where it waits, to {@code until}. */
        void runTo(long until) { this.until = until; parked = new CountDownLatch(1); }
    }

    @Test
    void aStdioSessionThatOpensNoPageAndCallsNoHelpMakesItsOneCheckAndSaysNothing() throws Exception {
        now.set(day(0));
        Sleeps sleeps = new Sleeps(day(0) + 20 * HOUR);   // a session of twenty hours
        VersionStandIns.sleeps(sleeps, 10_000);
        PipedOutputStream host = new PipedOutputStream();
        InputStream realIn = System.in; PrintStream realOut = System.out, realErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        Thread server;
        try {
            System.setIn(new PipedInputStream(host)); System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8)); System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            server = new Thread(() -> LibrarianCli.run(new String[]{"librarian", "mcp"}, "http://127.0.0.1:9", "a model"), "the host's server");
            server.start();
            assertTrue(sleeps.parked.await(60, TimeUnit.SECONDS), "the session ran its twenty hours");
            host.close();   // the host ends the session
            server.join(60_000);
        } finally { System.setIn(realIn); System.setOut(realOut); System.setErr(realErr); }
        assertFalse(server.isAlive());
        assertEquals(List.of(line("0.8.8", id(), "install")), sites.site, "one check, made on its own, with the install's id");
        assertEquals("", out.toString(StandardCharsets.UTF_8), "nothing on the protocol's stream");
        assertEquals(List.of(), err.toString(StandardCharsets.UTF_8).lines().filter(l -> !l.startsWith("[researchzosho-mcp] ")).toList(), "nothing on stderr but the server's own lines");
    }

    @Test
    void aServerTheHostStartsManyTimesADayChecksOnceADayAndOneThatLivesForDaysOnceEachDay() throws Exception {
        long start = day(0);
        for (int k = 0; k < 24; k++) {   // twelve sessions a day for two days, each of half an hour
            VersionStandIns.restart(); InstallCount.forget();
            now.set(start + k * 2 * HOUR);
            Sleeps sleeps = new Sleeps(now.get() + 30 * MIN);
            VersionStandIns.sleeps(sleeps, 10_000);
            InstallCount.servesMcp();
            assertTrue(sleeps.parked.await(60, TimeUnit.SECONDS), "session " + k);
        }
        VersionStandIns.restart();
        assertEquals(2, sites.site.size(), "24 sessions over two days: one check each day: " + sites.site);
        assertEquals("install", lastWhy(sites.site.get(0)));
        // one session that lives three and a half days
        InstallCount.forget();
        now.set(start + 3 * DAY);
        Sleeps sleeps = new Sleeps(now.get() + 3 * DAY + 12 * HOUR);
        VersionStandIns.sleeps(sleeps, 10_000);
        InstallCount.servesMcp();
        assertTrue(sleeps.parked.await(60, TimeUnit.SECONDS));
        VersionStandIns.restart();
        assertEquals(6, sites.site.size(), "four more: when it began, and once each day it lived: " + sites.site);
        assertEquals(1, sites.withId(), "the install's id once: nothing else was owed");
    }
}
