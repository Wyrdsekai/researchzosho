package org.researchzosho.librarian;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.researchzosho.Config;
import org.researchzosho.Version;
import org.researchzosho.VersionStandIns;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.researchzosho.librarian.InstallCountTest.day;

/**
 * The program updates itself unless the person says no (2026-12-16, the owner's decision). The default is auto; a check or off a person
 * set is kept. The update's turn follows every day's check, however the program is used: a service with its nights off, a stdio MCP
 * server, a command typed at a terminal; it runs in a program of its own, apart. A version that does not start is never pointed at, and
 * one that does not answer after the restart is gone back from; either is held back, and the release after it is taken. Only the update
 * setting turns any of it off. An account service, its nodes and its libraries stay as they were. Against a stand-in for the site, a
 * stand-in release server on the loopback, and an install of the test's own.
 */
@DisabledOnOs(OS.WINDOWS)   // the installs here are made in the layout of Linux and macOS
class UpdaterAutoTest {

    static final long MIN = 60_000L, HOUR = 60 * MIN;
    /**
     * The system this runs on. An update for another system's layout does not start the new version ({@link Updater#starts}), so on a Mac
     * these tests, made with Linux's, had not asked the question they are for.
     */
    static final Service.Os HERE = Service.os();

    /** The command that restarts the service: systemctl restart, or launchctl kickstart on a Mac. */
    static boolean restarts(List<String> cmd) { return cmd.contains("restart") || cmd.contains("kickstart"); }

    @TempDir Path dir;
    Path home, work, root;
    String realHome;
    InstallCountTest.StandIn sites;
    HttpServer releases;
    final AtomicLong now = new AtomicLong(day(0));
    final Map<String, String> env = new HashMap<>();
    final List<List<String>> apart = new CopyOnWriteArrayList<>();
    final List<String> said = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        home = Files.createDirectories(dir.resolve("home")); work = dir.resolve("work");
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Config.invalidate();
        InstallCount.forget();
        sites = new InstallCountTest.StandIn();
        sites.siteBody = "{\"latest\":\"0.8.9\"}";
        VersionStandIns.use("0.8.8", now::get, sites.site(), sites.github());
        InstallCount.NOW = now::get;
        InstallCount.ENV = env::get;
        InstallCount.TERMINAL = () -> false;
        InstallCount.SAY = said::add;
        UpdaterTest.release(work, "0.8.9", false);
        UpdaterTest.release(work, "0.8.10", false);
        releases = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        Updater.BASE = UpdaterTest.serve(work.resolve("release"), releases);
        root = work.resolve("share").resolve("researchzosho");
        UpdaterTest.fakeRoot(root, "0.8.8");
        Updater.ROOT = () -> root;
        Updater.APART = apart::add;
    }

    @AfterEach
    void tearDown() throws Exception {
        VersionStandIns.settle();
        VersionStandIns.reset();
        Updater.ROOT = Updater::root;
        Updater.APART = Updater::startApart;
        Updater.BASE = null;
        Updater.STARTS = Updater::starts;
        Updater.ANSWER_WAIT_MS = 600_000;
        Service.EXEC = Service::execNow;
        InstallCount.NOW = System::currentTimeMillis;
        InstallCount.ENV = System::getenv;
        InstallCount.TERMINAL = Interaction::interactive;
        InstallCount.SAY = InstallCount::onTheTerminal;
        InstallCount.forget();
        sites.close();
        releases.stop(0);
        System.setProperty("user.home", realHome);
        Config.invalidate();
    }

    List<String> autoCommand(String version) { return List.of(root.resolve("bin").resolve("researchzosho").toString(), "update", "now", version, "--auto"); }

    /** A release whose program does not start: its launcher says what Java says of a missing class, and ends with 1. */
    void brokenRelease(String version) throws Exception {
        Path stage = work.resolve("stage-broken-" + version);
        UpdaterTest.fakeRoot(stage.resolve("researchzosho"), version);
        Files.writeString(stage.resolve("researchzosho").resolve("bin").resolve("researchzosho"), "#!/bin/sh\necho 'Error: Could not find or load main class org.researchzosho.Main' >&2\nexit 1\n");
        Files.setPosixFilePermissions(stage.resolve("researchzosho").resolve("bin").resolve("researchzosho"), PosixFilePermissions.fromString("rwxr-xr-x"));
        Path release = work.resolve("release"), asset = release.resolve("researchzosho-" + version + ".tar.gz");
        assertEquals(0, new ProcessBuilder("tar", "czf", asset.toString(), "-C", stage.toString(), "researchzosho").inheritIO().start().waitFor());
        Files.writeString(release.resolve("SHA256SUMS"), Updater.sha256(asset) + "  " + asset.getFileName() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    // ── the default, and the word a person gave ─────────────────────────────────────────────────────────────────────

    @Test
    void theDefaultIsAutoAndCheckOrOffAPersonSetIsKeptAlsoByAnInstallFromBefore() throws Exception {
        assertFalse(Updater.modeSet());
        assertEquals("auto", Updater.mode(), "never set: auto");
        assertTrue(Updater.modeLine().startsWith("auto (the default): "), Updater.modeLine());
        Files.createDirectories(Config.userConfigPath().getParent());
        Files.writeString(Config.userConfigPath(), "RESEARCHZOSHO_UPDATE=check\n");   // the settings file as an install from before wrote it
        Config.invalidate();
        assertEquals("check", Updater.mode(), "check, set by the person before this version: kept");
        Files.writeString(Config.userConfigPath(), "RESEARCHZOSHO_UPDATE=off\n");
        Config.invalidate();
        assertEquals("off", Updater.mode());
        Files.writeString(Config.userConfigPath(), "");
        Config.invalidate();
        PrintStream realOut = System.out;
        try {
            System.setOut(new PrintStream(new ByteArrayOutputStream()));
            assertEquals(0, LibrarianCli.run(new String[]{"librarian", "update", "auto", "off"}, "http://127.0.0.1:9", "a model"));
        } finally { System.setOut(realOut); }
        Config.invalidate();
        assertEquals("check", Updater.mode(), "update auto off: check, for good");
        assertTrue(Updater.modeSet());
        assertEquals("", Updater.autoTurn("0.8.9"));
        assertEquals(List.of(), apart, "nothing started");
    }

    @Test
    void anAccountServiceItsNodesAndItsLibrariesStayAsTheyWere() throws Exception {
        Config.set(AccountService.SETTING, "on"); Config.invalidate();
        assertEquals("check", Updater.mode(), "the account service: its operator decides");
        assertEquals("", Updater.autoTurn("0.8.9"));
        Config.set(AccountService.SETTING, ""); Config.set(AccountService.SERVICE, "http://192.0.2.2:4649"); Config.invalidate();
        assertEquals("check", Updater.mode(), "a node of one");
        assertEquals("", Updater.autoTurn("0.8.9"));
        Config.set(AccountService.SERVICE, ""); Config.set(Updater.SETTING, "off"); Config.invalidate();   // as each library under a service is started
        assertNotNull(Version.whyNoCheck());
        assertEquals("", Updater.autoTurn("0.8.9"));
        assertEquals(List.of(), apart);
        Config.set(AccountService.SETTING, "on"); Config.set(Updater.SETTING, "auto"); Config.invalidate();
        assertEquals("auto", Updater.mode(), "an operator who sets auto has it");
    }

    // ── every way the program is used takes its turn ──────────────────────────────────────────────────────────────

    /** A clock that the own checks sleep on, to {@code until}, where it waits to be stopped. */
    final class Sleeps implements Version.Sleeper {
        final long until;
        final CountDownLatch parked = new CountDownLatch(1);
        Sleeps(long until) { this.until = until; }
        @Override public void sleep(long ms) throws InterruptedException {
            if (now.get() + ms > until) { parked.countDown(); Thread.sleep(Long.MAX_VALUE); }
            now.addAndGet(ms);
        }
    }

    /** A service with its nights off makes its own day's check, and its turn after it: the release is taken, apart. */
    void aServiceDay(LibraryStore store) throws Exception {
        now.set(day(0));
        Sleeps sleeps = new Sleeps(day(0) + 2 * HOUR);
        VersionStandIns.sleeps(sleeps, 10_000);
        Version.checksOnItsOwn(0, latest -> Updater.maybeAuto(store, latest));   // as serve starts it with --no-crews
        assertTrue(sleeps.parked.await(60, TimeUnit.SECONDS));
        VersionStandIns.restart();
    }

    /** The day's check made by a page that was opened, with nights off: the update has its turn all the same, once for the day. */
    @Test
    void aCheckAPageMadeIsFollowedByTheUpdateToo(@TempDir Path lib) throws Exception {
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        now.set(day(0));
        VersionStandIns.service();
        Version.latestCached();   // what the foot of a page asks
        VersionStandIns.settle();
        assertEquals(1, sites.site.size(), "the instrument: the page made the day's check");
        aServiceDay(store);
        assertEquals(1, sites.site.size(), "the service makes no second one");
        assertEquals(List.of(autoCommand("0.8.9")), apart, "and takes the release the page's check found");
        apart.clear();
        aServiceDay(store);
        assertEquals(List.of(), apart, "one turn for one check, after a restart too");
    }

    @Test
    void aServiceWithItsNightsOffTakesTheReleaseAndNothingButTheSettingStopsIt(@TempDir Path lib) throws Exception {
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        aServiceDay(store);
        assertEquals(List.of(autoCommand("0.8.9")), apart, "nights off: the day's check, then the update apart");
        assertTrue(Files.readString(store.root().resolve("catalog").resolve("crews.log")).contains("auto: installing 0.8.9 beside 0.8.8 in a program of its own"));
        // none of these turns it off: each made as the program makes it, each a day of its own
        String[][] sides = {{ResearchSettings.PAUSE, "on"}, {"RESEARCHZOSHO_AUTO_MAX_DOLLARS", "0"}, {InstallCount.SETTING, "off"}, {"RESEARCHZOSHO_DRIVE", "http://127.0.0.1:9"}, {"RESEARCHZOSHO_MODEL", "none"}};
        for (String[] side : sides) {
            apart.clear(); InstallCount.forget(); Files.deleteIfExists(Config.home().resolve("version-check"));
            Config.set(side[0], side[1]); Config.invalidate();
            aServiceDay(store);
            assertEquals(List.of(autoCommand("0.8.9")), apart, side[0] + "=" + side[1] + " does not stop the update");
            Config.set(side[0], ""); Config.invalidate();
        }
        apart.clear(); InstallCount.forget(); Files.deleteIfExists(Config.home().resolve("version-check"));
        env.put("DO_NOT_TRACK", "1");
        aServiceDay(store);
        assertEquals(List.of(autoCommand("0.8.9")), apart, "DO_NOT_TRACK does not stop the update");
        env.remove("DO_NOT_TRACK");
        apart.clear(); Files.deleteIfExists(Config.home().resolve("version-check"));
        aServiceDay(null);
        assertEquals(List.of(autoCommand("0.8.9")), apart, "no library: the update all the same");
        apart.clear(); Files.deleteIfExists(Config.home().resolve("version-check"));
        Config.set(Updater.SETTING, "check"); Config.invalidate();
        aServiceDay(store);
        assertEquals(List.of(), apart, "the update setting alone stops it");
        assertEquals(9, sites.site.size(), "the instrument: each day's check was made");
    }

    @Test
    void aStdioMcpServerStartsTheUpdateApartAndItsProgramInstallsBesideTheRunningOne() throws Exception {
        now.set(day(0));
        Sleeps sleeps = new Sleeps(day(0) + 2 * HOUR);
        VersionStandIns.sleeps(sleeps, 10_000);
        InstallCount.servesMcp();
        assertTrue(sleeps.parked.await(60, TimeUnit.SECONDS));
        VersionStandIns.restart();
        assertEquals(List.of(autoCommand("0.8.9")), apart, "the day's check, then the update apart: the server answers on");
        // the program apart, as the launcher runs it: beside the running version, nothing restarted (no service here), its words in its log
        PrintStream realOut = System.out, realErr = System.err;
        ByteArrayOutputStream stray = new ByteArrayOutputStream();
        int rc;
        try {
            System.setOut(new PrintStream(stray)); System.setErr(new PrintStream(stray));
            rc = Updater.autoNow("0.8.9", null);
        } finally { System.setOut(realOut); System.setErr(realErr); }
        assertEquals(0, rc, Files.readString(Updater.updateLog()));
        assertEquals("", stray.toString(), "nothing on stdout or stderr");
        Updater.Layout l = new Updater.Layout(root, HERE);
        assertEquals("0.8.9", l.current(), "the host's next start runs it");
        assertTrue(Files.isDirectory(root.resolve("versions").resolve("0.8.8").resolve("lib")), "the running version's files stay");
        assertTrue(Files.readString(Updater.updateLog()).contains("updated to 0.8.9"), Files.readString(Updater.updateLog()));
    }

    /** The service's own file is there, and its person stopped it: the new version is installed beside, and the service is not started. */
    @Test
    @EnabledOnOs(OS.LINUX)   // the unit file and systemctl's words
    void aServiceItsPersonStoppedStaysStopped() throws Exception {
        Path unit = home.resolve(".config").resolve("systemd").resolve("user").resolve(Service.NAME + ".service");
        Files.createDirectories(unit.getParent()); Files.writeString(unit, "[Service]\n");
        List<String> ran = new CopyOnWriteArrayList<>();
        Service.EXEC = (cmd, o) -> { ran.add(String.join(" ", cmd)); if (cmd.contains("is-active")) { o.println("inactive"); return 3; } return 0; };
        assertEquals(0, Updater.autoNow("0.8.9", null), Files.readString(Updater.updateLog()));
        assertEquals("0.8.9", new Updater.Layout(root, Service.Os.linux).current(), "installed, for the next start");
        assertTrue(ran.stream().noneMatch(c -> c.contains("restart " + Service.NAME)), "not started: " + ran);
        // the control: one that runs is restarted onto it
        ran.clear();
        Updater.ANSWER_WAIT_MS = 0;
        Service.EXEC = (cmd, o) -> { ran.add(String.join(" ", cmd)); if (cmd.contains("is-active")) o.println("active"); return 0; };
        Updater.autoNow("0.8.10", null);
        assertTrue(ran.stream().anyMatch(c -> c.contains("restart " + Service.NAME)), "a service that runs restarts: " + ran);
    }

    @Test
    void aCommandTypedAtATerminalTakesTheTurnAtItsEndAndAProgramsOutputIsLeftAlone() throws Exception {
        InstallCount.TERMINAL = () -> true;
        now.set(day(0));
        Updater.atTheEnd(new String[]{"ask", "--json", "what"});
        Updater.atTheEnd(new String[]{"mcp"});
        assertEquals(0, sites.site.size(), "--json and the stdio server: nothing at their end");
        Updater.atTheEnd(new String[]{"ask", "what is the saros"});
        assertEquals(1, sites.site.size(), "a command at a terminal: the day's check at its end");
        assertEquals(List.of(autoCommand("0.8.9")), apart, "and the update apart");
        apart.clear(); InstallCount.TERMINAL = () -> false;
        now.set(day(1)); VersionStandIns.restart();
        Updater.atTheEnd(new String[]{"ask", "what"});
        assertEquals(1, sites.site.size(), "not at a terminal, not status: none");
        Updater.atTheEnd(new String[]{"status"});
        assertEquals(2, sites.site.size(), "status: as before");
        assertEquals(List.of(autoCommand("0.8.9")), apart);
    }

    // ── a version that does not start, or does not answer ───────────────────────────────────────────────────────────

    @Test
    void aVersionThatDoesNotStartIsNeverPointedAtAndTheReleaseAfterItIsTaken() throws Exception {
        brokenRelease("0.8.11");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Updater.Outcome o = Updater.install(HERE, root, "0.8.8", "0.8.11", Updater.BASE, false, UpdaterTest.places(work), new PrintStream(out, true), cmd -> { }, null);
        assertFalse(o.updated(), o.toString());
        assertEquals(Updater.Result.FAILED, o.result());
        assertTrue(o.note().startsWith("0.8.11 did not start (exit 1: Error: Could not find or load main class org.researchzosho.Main), so 0.8.8 runs on as it was"), o.note());
        assertEquals("0.8.8 a", UpdaterTest.run(root.resolve("bin").resolve("researchzosho"), "a"), "the version before runs on");
        assertFalse(Files.exists(root.resolve("versions").resolve("0.8.11")), "the version that did not start is not kept");
        assertEquals("0.8.11", Updater.held());
        assertTrue(Updater.autoTurn("0.8.11").contains("0.8.11 is held back"), "the automatic update does not take it again");
        assertEquals(List.of(), apart);
        release12();
        assertEquals(List.of(), apart);
        assertTrue(Updater.autoTurn("0.8.12").startsWith("auto: installing 0.8.12"), "the release after it, it takes");
    }

    void release12() throws Exception { UpdaterTest.release(work, "0.8.12", false); }

    @Test
    void aServiceThatDoesNotAnswerAfterItsRestartGoesBackByItself() throws Exception {
        List<List<String>> ran = new ArrayList<>();
        Service.EXEC = (cmd, out) -> { ran.add(cmd); return 0; };   // the service restarts, and the new version never says it answers
        Updater.ANSWER_WAIT_MS = 2_000;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Updater.Outcome o = Updater.install(HERE, root, "0.8.8", "0.8.9", Updater.BASE, true, UpdaterTest.places(work), new PrintStream(out, true), cmd -> { }, null);
        assertFalse(o.updated(), o.toString());
        assertTrue(o.note().startsWith("0.8.9 did not answer within 2 seconds after the restart, so 0.8.8 runs again"), o.note());
        assertEquals("0.8.8", new Updater.Layout(root, HERE).current(), "the pointer is back");
        assertEquals(2, ran.stream().filter(UpdaterAutoTest::restarts).count(), "restarted onto 0.8.9, then onto 0.8.8: " + ran);
        assertEquals("0.8.9", Updater.held(), "held back");
        assertEquals(0, sites.withId(), "the update was not told: it did not stand");
        // the control: a new version that answers stands
        Updater.unhold();
        Service.EXEC = (cmd, o2) -> { if (restarts(cmd)) Files.writeString(Config.home().resolve("service-answering"), "0.8.10 " + System.currentTimeMillis() + "\n"); return 0; };
        Updater.ANSWER_WAIT_MS = 10_000;
        Updater.Outcome ok = Updater.install(HERE, root, "0.8.8", "0.8.10", Updater.BASE, true, UpdaterTest.places(work), new PrintStream(out, true), cmd -> { }, null);
        assertTrue(ok.updated(), ok.toString());
        assertEquals("0.8.10", new Updater.Layout(root, HERE).current());
    }

    // ── update back holds back the one version ───────────────────────────────────────────────────────────────────

    @Test
    void updateBackHoldsBackOnlyTheVersionGoneBackFromAndSaysSo() throws Exception {
        Updater.install(HERE, root, "0.8.8", "0.8.9", Updater.BASE, false, UpdaterTest.places(work), new PrintStream(new ByteArrayOutputStream()), cmd -> { }, null);
        Updater.Outcome back = Updater.backLocked(HERE, root, false, UpdaterTest.places(work), new PrintStream(new ByteArrayOutputStream()), cmd -> { });
        assertTrue(back.note().contains("the automatic update leaves 0.8.9 alone and takes the release after it"), back.note());
        assertEquals("0.8.9", Updater.held());
        assertTrue(Updater.autoTurn("0.8.9").contains("0.8.9 is held back"));
        assertEquals(List.of(), apart);
        assertTrue(Updater.autoTurn("0.8.10").startsWith("auto: installing 0.8.10"), "a later one is taken");
        assertEquals(List.of(autoCommand("0.8.10")), apart);
    }

    // ── what cannot replace itself, and the words a person reads once ───────────────────────────────────────────────

    @Test
    void aCopyThatCannotReplaceItselfSaysHowItIsUpdatedAndDoesNothingElse() throws Exception {
        env.put(InstallCount.IMAGE_MARK, "image");
        assertTrue(Updater.autoTurn("0.8.9").contains("this is the container image"), Updater.autoTurn("0.8.9"));
        Updater.Outcome o = Updater.now("0.8.9", true, new PrintStream(new ByteArrayOutputStream()));
        assertEquals(Updater.Result.NOT_HERE, o.result());
        assertTrue(o.note().startsWith("this is the container image"), o.note());
        env.remove(InstallCount.IMAGE_MARK);
        Path npm = Files.createDirectories(home.resolve(".researchzosho").resolve("launcher").resolve("researchzosho-0.8.8").resolve("researchzosho"));
        Updater.ROOT = () -> npm;
        assertTrue(Updater.autoTurn("0.8.9").contains("fetched by the npm launcher"), Updater.autoTurn("0.8.9"));
        VersionStandIns.running("0.8.8 (source tree)");
        assertEquals("", Updater.autoTurn("0.8.8"), "nothing newer: nothing said");
        assertEquals(List.of(), apart, "none of them is touched");
        assertFalse(Updater.tellDue(), "nor told that it updates itself");
    }

    @Test
    void aPersonIsToldOnceAtTheTerminalAndOnThePagesWithTheCommandThatTurnsItOff(@TempDir Path lib) throws Exception {
        InstallCount.TERMINAL = () -> true;
        Updater.atStart(new String[]{"settings", "set", "update", "check"});
        assertEquals(List.of(), said, "nothing before the command that sets it");
        Updater.atStart(new String[]{"status"});
        Updater.atStart(new String[]{"status"});
        assertEquals(1, said.size(), "once");
        assertTrue(said.get(0).startsWith("ResearchZosho now updates itself:") && said.get(0).contains("To update only by hand: researchzosho update auto off."), said.get(0));
        Files.delete(Config.home().resolve("update-told"));
        LibraryStore store = new LibraryStore(lib.resolve("lib")); store.init();
        InstallCount.told("terminal");   // the install count's band put away: the update's band shows
        String page = Pages.page(store, Patrons.Patron.OWNER_WEB, "Keep", "", 0, null);
        assertTrue(page.contains("ResearchZosho now updates itself:") && page.contains("<code>researchzosho update auto off</code>") && page.contains("name=\"what\" value=\"update\""), "the band, to the person");
        assertFalse(Pages.page(store, Patrons.Patron.WEB, "Keep", "", 0, null).contains("now updates itself"), "not to someone in the browser");
        Updater.told("pages");
        assertFalse(Pages.page(store, Patrons.Patron.OWNER_WEB, "Keep", "", 0, null).contains("now updates itself"), "put away");
        Files.delete(Config.home().resolve("update-told"));
        Config.set(Updater.SETTING, "auto"); Config.invalidate();
        assertFalse(Updater.tellDue(), "a person who set it knows");
    }
}
